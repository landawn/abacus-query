/*
 * Copyright (C) 2018 HaiYang Li
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package com.landawn.abacus.query;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.util.N;

/**
 * Entry point for fluently creating dynamic SQL queries programmatically.
 * This utility class exposes {@link #builder()}, which returns a {@link Builder} that provides
 * a fluent and lightweight way to construct SQL SELECT statements with support for joins,
 * conditions, grouping, ordering, set operations, pagination, and raw trailing fragments.
 *
 * <p>Clause accessors return the corresponding clause builder, whose append methods can be chained;
 * pagination, set-operation, and trailing-fragment methods return the main {@link Builder}.
 * The main SQL components are built in grammar order regardless
 * of the order in which their typed clause builders are requested: SELECT → FROM → WHERE →
 * GROUP BY → HAVING → set operations → ORDER BY → pagination → raw trailing fragments.
 * Typed pagination is modeled as a clause, so its SQL grammar order does not depend on method-call
 * order. Raw trailing fragments are always emitted after typed pagination.</p>
 *
 * <p><b>Important:</b> Always call {@link Builder#build()} to generate the final SQL string and
 * release resources. A builder is one-shot: {@code build()} closes it and every retained clause handle.</p>
 *
 * <p>Keep SQL text application-controlled. The builder copies identifiers and literals as supplied.
 * Placeholder helpers emit {@code ?} markers. Bind the values separately in the order in which the markers
 * appear in the assembled SQL, even if you built the clauses in a different order.</p>
 *
 * <p>Fragments must contain more than ASCII controls and whitespace (including non-breaking spaces).
 * Placeholder prefixes and postfixes may be empty or blank. Each fragment is checked individually and
 * {@link Builder#build()} checks the assembled text because delimiters can span fragments.</p>
 * <ul>
 * <li>A line feed terminates a detected trailing {@code --}, {@code #} or H2 {@code //} comment so that
 * the next fragment remains visible. Keep each quoted literal together. A URL split across fragments
 * can otherwise acquire a line feed after an apparent {@code //} comment.</li>
 * <li>An unterminated {@code /*} block comment is rejected. The builder considers multiple dialects,
 * including Oracle alternative quotes and BigQuery triple quotes. For example, an apostrophe in
 * {@code [Customer's Name]} can make a later {@code 'text/*'} look like an open comment under another
 * dialect. Bind such values as parameters.</li>
 * <li>Ambiguous MyBatis <code>#{...}</code> markers and backslash-escaped <code>\#{</code> are rejected.
 * A quote, comment delimiter or escape in the marker body can change where a quote or comment ends when
 * MyBatis replaces the marker with {@code ?}. An OGNL index key such as {@code #{map['k']}} is accepted.</li>
 * </ul>
 * <p>These checks do not validate SQL grammar. Builders and their clause builders are mutable and are
 * not thread-safe.</p>
 *
 * <h2>Example usage:</h2>
 * <pre>{@code
 * Builder builder = DynamicQuery.builder();
 * builder.select().append("id", "user_id").append("name");
 * builder.from().append("users", "u");
 * builder.where().append("u.active = ?").and("u.age > ?");
 * builder.orderBy().append("u.name ASC");
 * builder.limit(10);
 * String sql = builder.build();
 * // Result: "SELECT id AS user_id, name FROM users u WHERE u.active = ? AND u.age > ? ORDER BY u.name ASC LIMIT 10"
 * }</pre>
 */
@SuppressWarnings("java:S1192")
public final class DynamicQuery {

    /** Internal logger; emits a debug message with the length of the built SQL when {@link Builder#build()} completes and debug logging is enabled. */
    static final Logger logger = LoggerFactory.getLogger(DynamicQuery.class);

    /**
     * Private constructor to prevent instantiation of this utility class.
     * Use {@link #builder()} to create a {@link Builder}.
     */
    private DynamicQuery() {
        // utility/wrapper class.
    }

    /**
     * Creates a new {@link Builder} instance for constructing a dynamic SQL query.
     *
     * <p>Each call returns a fresh, independent {@link Builder}. Always finish with
     * {@link Builder#build()} to obtain the SQL and release the builder's resources.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Builder builder = DynamicQuery.builder();
     * builder.select().append("*");
     * builder.from().append("users");
     * builder.where().append("active = true");
     * String sql = builder.build();
     * // Returns: "SELECT * FROM users WHERE active = true"
     *
     * // Each call returns a new, independent builder
     * Builder another = DynamicQuery.builder();   // not the same instance as 'builder'
     * }</pre>
     *
     * @return a new {@link Builder} instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Validates a single fragment or both alternatives before modifying the clause. For pairs, preserve
     * the existing validation order by checking both arguments for blank text first.
     */
    private static void checkSqlFragment(final String value, final String argName) {
        AbstractQueryBuilder.checkSqlFragmentNotBlank(value, argName);
        AbstractQueryBuilder.checkNoUnterminatedBlockComment(argName, value);
    }

    private static void checkSqlFragments(final String first, final String firstName, final String second, final String secondName) {
        AbstractQueryBuilder.checkSqlFragmentNotBlank(first, firstName);
        AbstractQueryBuilder.checkSqlFragmentNotBlank(second, secondName);
        AbstractQueryBuilder.checkNoUnterminatedBlockComment(firstName, first);
        AbstractQueryBuilder.checkNoUnterminatedBlockComment(secondName, second);
    }

    /**
     * Snapshots {@code values} and validates every element before rendering. A null or empty
     * collection contributes no fragments.
     *
     * @param values the SQL fragments to copy and validate
     * @param argName the argument name used in exception messages
     * @param elementName the diagnostic label for an individual element
     * @return a snapshot of {@code values} preserving iteration order
     * @throws IllegalArgumentException if any captured element is not a string, is null, empty or blank,
     *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
     */
    private static String[] copyAndCheckSqlFragments(final Collection<String> values, final String argName, final String elementName) {
        // The collection may grow or shrink immediately after toArray(). Only the
        // captured elements determine whether there is anything to append.
        final String[] copy = QueryUtil.snapshotStrings(values, argName);
        if (copy == null || copy.length == 0) {
            return N.EMPTY_STRING_ARRAY;
        }

        for (final String value : copy) {
            AbstractQueryBuilder.checkSqlFragmentNotBlank(value, elementName);
        }
        for (final String value : copy) {
            AbstractQueryBuilder.checkNoUnterminatedBlockComment(elementName, value);
        }

        return copy;
    }

    /**
     * Snapshots {@code values} into an alternating {@code [key0, val0, key1, val1, ...]} list and validates each key and
     * value. A null or empty snapshot contributes no pairs.
     */
    private static List<String> copyAndCheckColumnAliases(final Map<String, String> values) {
        if (values == null) {
            return List.of();
        }

        // Snapshot through entrySet() once so AbstractMap subclasses that inherit size() from entrySet()
        // are not queried twice, and so a live view whose reported size is stale (0 -> non-empty) is still rendered.
        final Set<Map.Entry<String, String>> entries = values.entrySet();
        final List<String> pairs = new ArrayList<>(QueryUtil.mapSnapshotSizeHint(entries) * 2);

        for (final Map.Entry<?, ?> entry : entries) {
            N.checkArgument(entry != null, "Entry in columnAliases must not be null");
            final Object key = entry.getKey();
            final Object value = entry.getValue();
            N.checkArgument(key == null || key instanceof String, "Key in columnAliases must be a string");
            N.checkArgument(value == null || value instanceof String, "Value in columnAliases must be a string");
            pairs.add((String) key);
            pairs.add((String) value);
        }

        for (int i = 0; i < pairs.size(); i += 2) {
            AbstractQueryBuilder.checkSqlFragmentNotBlank(pairs.get(i), "Key in columnAliases");
            AbstractQueryBuilder.checkSqlFragmentNotBlank(pairs.get(i + 1), "Value in columnAliases");
        }
        for (int i = 0; i < pairs.size(); i += 2) {
            AbstractQueryBuilder.checkNoUnterminatedBlockComment("Key in columnAliases", pairs.get(i));
            AbstractQueryBuilder.checkNoUnterminatedBlockComment("Value in columnAliases", pairs.get(i + 1));
        }

        return pairs;
    }

    /**
     * Emits the leading token for a clause fragment: the clause {@code keyword} when the buffer is
     * still empty (the first fragment), otherwise the inter-fragment {@code separator}. Shared by all
     * clause builders to keep the "first vs subsequent fragment" decision in one place.
     *
     * @param sb the clause buffer
     * @param keyword the clause keyword to start with (e.g. {@code "SELECT "})
     * @param separator the separator placed between fragments (e.g. {@code ", "})
     */
    private static void startClauseFragment(final StringBuilder sb, final String keyword, final String separator) {
        if (sb.isEmpty()) {
            sb.append(keyword);
        } else {
            sb.append(separator);
        }
    }

    /**
     * Appends a caller-supplied SQL fragment verbatim. A fragment that ends inside a {@code --},
     * {@code #} or H2 {@code //} line comment is followed by a line feed: otherwise the separator, keyword, or clause
     * emitted after it (an {@code AND} predicate, {@code ON}, {@code WHERE}, {@code ORDER BY},
     * {@code LIMIT}, ...) would land inside the comment and be silently dropped by the database.
     * A fragment carries no dialect or clause context, so the check fails closed: a trailing comment under any plausible
     * reading counts (see {@link AbstractQueryBuilder#endsInsideLineCommentUnderAnyReading(String)}), e.g. a
     * PostgreSQL {@code ARRAY['a]b'] -- c} or a MySQL {@code #tenant filter} fragment.
     *
     * <p>An earlier fragment can leave a quote or block comment open that a later one closes, exposing a comment token
     * the later fragment seemed to quote ({@code "x = 'a"} then {@code "' -- trailing"}). {@code state} records whether
     * that is possible, so the whole buffer is rescanned only while it is: otherwise each fragment is checked with just
     * the character before it (which can complete a {@code --} or {@code //}). Even when readings disagree about
     * an open quote, repeated simple literals can share a prefix check as described by
     * {@link #quotedCommentMarker(CharSequence, int, int)}. Past {@link #EXACT_COMMENT_SCAN_LENGTH} those whole-buffer
     * checks are spaced geometrically, and a fragment in between gets a fail-closed line feed. A fragment that directly abuts earlier text
     * (a placeholder prefix) can continue its last token or quoted region and may need a new check.</p>
     *
     * @param sb the buffer to append to
     * @param state the lexical state of {@code sb}, updated here
     * @param fragment the non-null SQL fragment (may be empty or blank for placeholder prefixes and postfixes)
     * @return {@code sb}
     */
    private static StringBuilder appendFragment(final StringBuilder sb, final FragmentState state, final String fragment) {
        final int fragmentStart = sb.length();
        sb.append(fragment);

        // The text this fragment continues from a state outside every quoted region and comment is the fragment itself,
        // or, when the character before it may join it into "--", "//" or "/*",
        // that character plus the fragment. Whether they join is unknown: the '/' may close an earlier "*/" (then
        // "/* note */" + "* -- c" is no "/*" opener and the "--" starts a comment), so both readings are checked.
        final char before = fragmentStart > 0 ? sb.charAt(fragmentStart - 1) : 0;
        final int flags = scanFragmentFlags(fragment, before);
        if (!state.mayHaveOpenMyBatisMarker && (flags & FLAG_MYBATIS_UNCLOSED) != 0) {
            state.mayHaveOpenMyBatisMarker = true;
        }
        if (!state.mayHaveMyBatisMarker && (flags & FLAG_MYBATIS_OPEN) != 0) {
            state.mayHaveMyBatisMarker = true;
        }
        if ((flags & FLAG_MYBATIS_CONTEXT_SENSITIVE) != 0) {
            state.mayHaveContextSensitiveMyBatisMarker = true;
            state.pendingMarkerCheck = true;
        }
        if (!state.mayHaveMyBatisContext && (flags & (FLAG_REGION_DELIMITER | FLAG_BACKSLASH)) != 0) {
            state.mayHaveMyBatisContext = true;
        }
        if (!state.mayEndInsideOpenRegion && (flags & FLAG_REGION_DELIMITER) == 0) {
            state.previousQuotedMarker = 0;
            return sb;
        }
        // A balanced, independent block cannot cover a later marker, even if the quote
        // state changes at merge time. Keep rescanning only for ambiguous delimiters.
        if (!state.mayHaveOpenBlock) {
            state.mayHaveOpenBlock = before == '/' && fragment.startsWith("*")
                    || (flags & FLAG_BLOCK_OPEN) != 0 && !QueryUtil.hasIndependentBlockClosers(fragment, fragment.indexOf("/*"));
        }
        final String joined = (before == '-' && fragment.startsWith("-")) || (before == '/' && (fragment.startsWith("*") || fragment.startsWith("/")))
                ? before + fragment
                : null;

        final boolean canOpenComment = (flags & (FLAG_DOUBLE_DASH | FLAG_DOUBLE_SLASH)) != 0
                || (flags & FLAG_HASH) != 0 && AbstractQueryBuilder.mayOpenHashComment(fragment);
        final boolean hasTerminator = (flags & FLAG_REGION_TERMINATOR_MASK) != 0;
        boolean endsInLineComment = canOpenComment && AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading(fragment)
                || joined != null && mayEndInsideLineComment(joined);
        // A fragment can expose a comment hidden by an earlier opener only if it can also close the region.
        final boolean mayExposeComment = !endsInLineComment && canOpenComment && hasTerminator;
        final byte quotedMarker = state.mayEndInsideOpenRegion && mayExposeComment && before == ' ' ? quotedCommentMarker(fragment, 0, fragment.length()) : 0;

        if (state.mayEndInsideOpenRegion) {
            String text = null;

            if (mayExposeComment && (quotedMarker == 0 || quotedMarker != state.previousQuotedMarker)) {
                if (state.takeCommentScan(sb.length())) {
                    text = sb.toString();
                    endsInLineComment = mayEndInsideLineComment(text);
                } else {
                    // Between the spaced whole-buffer scans (see EXACT_COMMENT_SCAN_LENGTH) the comment is not proven
                    // either way, so the fragment fails closed and gets the line feed that ends a possible comment.
                    endsInLineComment = true;
                }
            }

            // The buffer can leave its open region only through a fragment that holds a region terminator. Some readings
            // never close again (after an ESCAPE '\', a MySQL 'O\'Brien' or a [Customer's Name] the standard reading keeps
            // a quote open), so the rescan waits until the buffer has doubled since the last one: the state may then stay
            // open longer than needed, which only costs checks, and the rescans stay linear in total instead of
            // re-reading the whole buffer for every quoted fragment.
            if (hasTerminator && sb.length() >= state.nextOpenRegionRescan) {
                final String prefix = text != null ? text : sb.toString();
                // A single fragment containing ]] is ambiguous. On a full rescan we can establish
                // whether SQL Server and SQLite are both outside the identifier, e.g. after [a]]b].
                final int prefixFlags = scanFragmentFlags(prefix, (char) 0);
                if ((prefixFlags & FLAG_DOUBLE_RBRACKET) != 0) {
                    state.mayEndInsideOpenRegion = !closedUnderAllReadings(prefix, prefixFlags);
                    state.recheckAtMerge = true;
                } else {
                    state.mayEndInsideOpenRegion = mayEndInsideOpenRegion(prefix, prefixFlags, false);
                }
                state.nextOpenRegionRescan = sb.length() > Integer.MAX_VALUE / 2 ? Integer.MAX_VALUE : 2 * sb.length();
            }
        } else {
            state.mayEndInsideOpenRegion = mayEndInsideOpenRegion(fragment, flags, false) || (joined != null && mayEndInsideOpenRegion(joined));
            state.nextOpenRegionRescan = 0;
            // Reaching a closed state already took a whole-buffer rescan, so a new open state may start with an exact check.
            state.commentScanShift = 0;

            // A fragment glued to the text before it (a placeholder prefix) can continue that text's last token or quoted
            // region: "[a]" + "]'] -- c'" is SQL Server's identifier [a]]'] and a comment, "x = $a" + "$ ' $a$ -- c '" a
            // dollar-quoted string and a comment. Neither part shows it on its own, so such a fragment gets the
            // whole-buffer checks of an open state.
            if (mayContinuePrecedingToken(sb, fragmentStart, fragment)) {
                String text = null;

                if (mayExposeComment) {
                    text = sb.toString();
                    endsInLineComment = mayEndInsideLineComment(text);
                }

                if (!state.mayEndInsideOpenRegion && hasTerminator) {
                    state.mayEndInsideOpenRegion = mayEndInsideOpenRegion(text != null ? text : sb.toString());
                }
            }
        }

        state.previousQuotedMarker = quotedMarker;
        if (state.mayEndInsideOpenRegion) {
            state.spansFragments = true;
        }

        if (endsInLineComment) {
            sb.append('\n');
        } else if (state.trackBoundaries && mayExposeComment) {
            // A quote opened in an earlier clause can make this comment visible only at build time.
            // Remember the exact boundary, so an AND, JOIN, or placeholder in this clause survives too.
            state.recordBoundary(sb.length());
        }

        return sb;
    }

    /**
     * Whether {@code fragment}, appended to {@code sb} at {@code fragmentStart} with no separator, may continue the token
     * or quoted region the text before it ends with, so that the joined text reads differently from the fragment on its
     * own: a {@code ]]} escape continuing a SQL Server bracket identifier, a doubled quote continuing a quoted region
     * (possibly an {@code E'...'} or {@code b'...'} string with backslash escapes), an {@code E} or {@code b} prefix that
     * gluing makes or keeps from being standalone (only a standalone one starts such a string), a {@code $tag$}
     * dollar-quote opener split across the two (or a {@code $} the preceding name character keeps from opening one), and
     * a leading {@code #} or {@code [} whose reading depends on the character before it. These are the readings' only rules that look back past the
     * fragment's first character; a joined {@code --}, {@code //} or {@code /*} is read by the caller. Other glued text, such as the
     * common {@code "name LIKE"} + {@code "'%' || "} or {@code "id IN"} + {@code "("}, reads the same joined or not:
     * answering {@code true} for it too would rescan the whole buffer for every such placeholder prefix, and a clause of
     * many of them would build in quadratic time.
     */
    static boolean mayContinuePrecedingToken(final StringBuilder sb, final int fragmentStart, final String fragment) {
        if (fragmentStart == 0 || fragment.isEmpty()) {
            return false;
        }

        final char before = sb.charAt(fragmentStart - 1);
        final char first = fragment.charAt(0);

        // A placeholder postfix follows a '?', a complete token, except that "?#" is also PostgreSQL's operator: there the
        // '#' opens no comment, and a quote after it ("?" + "#'\' ...") is read differently than in the postfix alone.
        if (before == '?' && first == '#') {
            return true;
        }

        if (before <= ' ' || first <= ' ' || before == '?') {
            return false;
        }

        if (first == before && (first == ']' || first == '\'' || first == '"' || first == '`')) {
            return true;
        }

        if (first == '#' || first == '[') {
            return true;
        }

        // A prefix can form (or stop being) an Oracle alternative literal across a glued boundary.
        if (first == '\'' && (before == 'q' || before == 'Q') || fragment.startsWith("q'") || fragment.startsWith("Q'")
                || fragment.regionMatches(true, 0, "nq'", 0, 3)) {
            return true;
        }

        // Only a standalone E, one not glued to a name or a '$', prefixes an E-string (the rule of the readings), so
        // gluing can add one ("x = E" + "'\' -- c'") or remove one ("x" + "E'\' -- c'"); "LIKE'%'" holds none either way.
        // CockroachDB's b'...' byte string honors backslash escapes the same way.
        if (first == '\'' && isEscapingStringPrefix(before)) {
            return fragmentStart < 2 || !(isNameChar(sb.charAt(fragmentStart - 2)) || sb.charAt(fragmentStart - 2) == '$');
        }

        if (isEscapingStringPrefix(first) && fragment.length() > 1 && fragment.charAt(1) == '\'' && (before == '$' || isNameChar(before))) {
            return true;
        }

        if (before == '$' || isNameChar(before)) {
            // The fragment may complete a "$tag$" opener the text before it started ("$a" + "$"), or its own leading
            // '$' may be glued to a name ("a" + "$x$"), which keeps it from opening a dollar quote.
            int i = 0;

            while (i < fragment.length() && isNameChar(fragment.charAt(i))) {
                i++;
            }

            return i < fragment.length() && fragment.charAt(i) == '$';
        }

        return false;
    }

    /** Whether {@code ch} prefixes a backslash-escaping string when standalone: PostgreSQL {@code E'...'}, CockroachDB {@code b'...'}. */
    private static boolean isEscapingStringPrefix(final char ch) {
        return ch == 'E' || ch == 'e' || ch == 'B' || ch == 'b';
    }

    /** Whether {@code ch} can continue a name (or a dollar-quote tag): an ASCII letter or digit, {@code _}, or any non-ASCII character. */
    private static boolean isNameChar(final char ch) {
        return ch >= 0x80 || ch == '_' || ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9';
    }

    /**
     * Skip the full scan for ordinary arithmetic and MyBatis markers. A raw fragment can target H2,
     * so a double slash outside quoted text can hide the following predicate just like a double dash.
     */
    private static boolean mayOpenLineComment(final String text) {
        return text.contains("--") || text.contains("//") || AbstractQueryBuilder.mayOpenHashComment(text);
    }

    private static final int FLAG_SINGLE_QUOTE = 1;
    private static final int FLAG_DOUBLE_QUOTE = 1 << 1;
    private static final int FLAG_BACKTICK = 1 << 2;
    private static final int FLAG_LBRACKET = 1 << 3;
    private static final int FLAG_RBRACKET = 1 << 4;
    private static final int FLAG_DOLLAR = 1 << 5;
    private static final int FLAG_HASH = 1 << 6;
    private static final int FLAG_BACKSLASH = 1 << 7;
    private static final int FLAG_DOUBLE_DASH = 1 << 8;
    private static final int FLAG_DOUBLE_SLASH = 1 << 9;
    private static final int FLAG_BLOCK_OPEN = 1 << 10;
    private static final int FLAG_BLOCK_CLOSE = 1 << 11;
    private static final int FLAG_DOUBLE_RBRACKET = 1 << 12;
    private static final int FLAG_DIALECT_QUOTE = 1 << 13;
    private static final int FLAG_REGION_DELIMITER = 1 << 14;
    private static final int FLAG_MYBATIS_UNCLOSED = 1 << 15;
    private static final int FLAG_MYBATIS_OPEN = 1 << 16;
    private static final int FLAG_MYBATIS_CONTEXT_SENSITIVE = 1 << 17;
    private static final int FLAG_REGION_TERMINATOR_MASK = FLAG_SINGLE_QUOTE | FLAG_DOUBLE_QUOTE | FLAG_BACKTICK | FLAG_RBRACKET | FLAG_DOLLAR
            | FLAG_BLOCK_CLOSE;

    // Single-pass lexical pre-scan over one fragment: replaces ~20 separate indexOf/contains checks in
    // appendFragment and mayEndInsideOpenRegion with O(1) bit tests while tracking MyBatis #{ openers.
    private static int scanFragmentFlags(final CharSequence text, final char before) {
        final int len = text.length();
        int flags = 0;
        boolean openMyBatis = false;
        if (len > 0) {
            final char first = text.charAt(0);
            if (before == '/' && first == '*') {
                flags |= FLAG_REGION_DELIMITER;
            } else if (before == '#' && first == '{') {
                // Split "#{" across two fragments was not checked as a marker on its own; mark unclosed so
                // composed checks inspect it even if it closes within this fragment.
                flags |= FLAG_REGION_DELIMITER | FLAG_MYBATIS_OPEN | FLAG_MYBATIS_UNCLOSED | FLAG_MYBATIS_CONTEXT_SENSITIVE;
                openMyBatis = true;
            } else if (before == '\\' && first == '#' && len > 1 && text.charAt(1) == '{') {
                // Split "\#{" across two fragments is always ambiguous.
                flags |= FLAG_REGION_DELIMITER | FLAG_MYBATIS_OPEN | FLAG_MYBATIS_UNCLOSED | FLAG_MYBATIS_CONTEXT_SENSITIVE;
            }
        }
        char prev = 0;
        int quoteRun = 0;
        for (int i = 0; i < len; i++) {
            final char ch = text.charAt(i);
            if (ch == '\'' || ch == '"') {
                if (openMyBatis) {
                    flags |= FLAG_MYBATIS_CONTEXT_SENSITIVE;
                }
                quoteRun = ch == prev ? quoteRun + 1 : 1;
                if (quoteRun >= 3) {
                    flags |= FLAG_DIALECT_QUOTE;
                }
                if (ch == '\'') {
                    flags |= FLAG_SINGLE_QUOTE | FLAG_REGION_DELIMITER;
                    if (prev == 'q' || prev == 'Q' || prev == 'b' || prev == 'B' || prev == 'e' || prev == 'E' || prev == '\\') {
                        flags |= FLAG_DIALECT_QUOTE;
                    }
                } else {
                    flags |= FLAG_DOUBLE_QUOTE | FLAG_REGION_DELIMITER;
                }
            } else {
                quoteRun = 0;
                switch (ch) {
                    case '`':
                        flags |= FLAG_BACKTICK | FLAG_REGION_DELIMITER;
                        break;
                    case '[':
                        flags |= FLAG_LBRACKET | FLAG_REGION_DELIMITER;
                        break;
                    case ']':
                        flags |= FLAG_RBRACKET | FLAG_REGION_DELIMITER;
                        if (prev == ']') {
                            flags |= FLAG_DOUBLE_RBRACKET;
                        }
                        if (openMyBatis) {
                            flags |= FLAG_MYBATIS_CONTEXT_SENSITIVE;
                        }
                        break;
                    case '$':
                        flags |= FLAG_DOLLAR | FLAG_REGION_DELIMITER;
                        if (openMyBatis) {
                            flags |= FLAG_MYBATIS_CONTEXT_SENSITIVE;
                        }
                        break;
                    case '\n':
                        if (openMyBatis) {
                            flags |= FLAG_MYBATIS_CONTEXT_SENSITIVE;
                        }
                        break;
                    case '#':
                        flags |= FLAG_HASH | FLAG_REGION_DELIMITER;
                        break;
                    case '\\':
                        flags |= FLAG_BACKSLASH;
                        break;
                    case '-':
                        flags |= FLAG_REGION_DELIMITER;
                        if (prev == '-') {
                            flags |= FLAG_DOUBLE_DASH;
                        }
                        break;
                    case '/':
                        flags |= FLAG_REGION_DELIMITER;
                        if (prev == '/') {
                            flags |= FLAG_DOUBLE_SLASH;
                        } else if (prev == '*') {
                            flags |= FLAG_BLOCK_CLOSE;
                        }
                        break;
                    case '*':
                        if (prev == '/') {
                            flags |= FLAG_BLOCK_OPEN;
                        }
                        break;
                    case '{':
                        if (prev == '#') {
                            flags |= FLAG_MYBATIS_OPEN;
                            openMyBatis = true;
                        }
                        break;
                    case '}':
                        openMyBatis = false;
                        break;
                    default:
                        break;
                }
            }
            prev = ch;
        }
        if (openMyBatis) {
            flags |= FLAG_MYBATIS_UNCLOSED;
        }
        return flags;
    }

    private static boolean mayEndInsideLineComment(final String text) {
        return mayOpenLineComment(text) && AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading(text);
    }

    /**
     * Text shorter than this always gets the exact whole-buffer line-comment check, so short clauses render exactly as the
     * readings decide. Beyond it, while some reading may still be inside a quote, the checks are spaced geometrically.
     *
     * <p>Why: some readings never close again ({@code [Customer's Name]}, a MySQL {@code 'O\'Brien'} or an
     * {@code ESCAPE '\'} keep a standard quote open), and then every later fragment holding a quote and a comment marker
     * that {@link #quotedCommentMarker(CharSequence, int, int)} cannot show to repeat (say {@code c = 'a#b'}) would re-read
     * the whole buffer under every reading: {@code where().append("[Customer's Name] = ?")} plus a few thousand such
     * {@code or(...)} predicates took tens of seconds. Between the spaced scans such a fragment is followed by the line
     * feed a detected comment would get (failing closed), without proving it. That line feed only differs from the exact
     * result where no reading sees a comment, and it is placed at a fragment boundary, where the next separator, keyword,
     * placeholder or clause starts: whitespace there unless the true reading is inside a quoted literal at that boundary,
     * i.e. unless one literal spans fragments, which the class documentation already advises against (it would hold the
     * generated separator too, and the exact check adds the same line feed whenever any reading sees a comment).</p>
     */
    static final int EXACT_COMMENT_SCAN_LENGTH = 4096;

    /** Whether a whole-buffer line-comment check of a buffer of {@code length} is due under the spacing stored as {@code shift}. */
    private static boolean commentScanDue(final int length, final int shift) {
        return length < EXACT_COMMENT_SCAN_LENGTH || shift < 31 && length >= 1 << shift;
    }

    /** The spacing after a scan of {@code length} characters: the next one waits for the smallest power of two above {@code 2 * length}. */
    private static byte nextCommentScanShift(final int length) {
        return (byte) Math.min(31, 33 - Integer.numberOfLeadingZeros(length));
    }

    private static final byte QUOTED_SLASHES = 1;
    private static final byte QUOTED_DASHES = 2;
    private static final byte QUOTED_COMPACT_DASHES = 3;
    private static final byte QUOTED_HASH = 4;
    private static final byte QUOTED_HASH_NAME = 5;
    private static final byte QUOTE_AFTER_EQUALS = 8;

    /**
     * Identifies consecutive fragments containing ordinary literals with the same kind of comment marker.
     * The first fragment gets a full check. In a reading with an open single quote the first apostrophe closes
     * it. If the marker opens a comment, the appended newline ends it. Otherwise the marker is inert in that
     * reading on every repetition. This avoids copying the entire prefix for each predicate even if, for
     * example, H2 still sees an unclosed dollar string. Zero requires a fresh scan.
     *
     * <p>A {@code #} directly after the opening apostrophe and before a name character ({@code '#FF0000'}) is its own
     * kind. Where that apostrophe closed an open quote, every reading classifies the {@code #name} the same way on each
     * repetition, because only the apostrophe precedes it. It is either a comment, which the first full check ends with a
     * line feed, or a SQL Server temporary name, after which the second apostrophe reopens the same quote.
     * This repeats for any number of such literals with the same opening context in one fragment.</p>
     *
     * <p>Only an Oracle alternative quote can also close on this alphabet. Its closing delimiter must precede
     * an apostrophe, so require the same character before the first apostrophe throughout the run. Closing at
     * the second one cannot expose the marker. Only H2 recognizes {@code //}, so URLs need no such restriction.
     * The punctuation {@code @ ! ~ ^ | < > ;} opens and closes nothing in any reading, so it is allowed anywhere.
     * A {@code (} before an apostrophe counts as a space: no Oracle literal closes at it (the closer of {@code q'(} is
     * {@code )}), so {@code color IN ('#FF0000', '#00FF00')} repeats like {@code color = '#FF0000'}.</p>
     *
     * <p>Outside the literals, a {@code "name"} or {@code `name`} identifier of name characters, with no name character or
     * quote on either side, is allowed too ({@code "color" = '#FF0000'}). Where an earlier fragment left that quote open,
     * the first one closes it and the second reopens it, so only the name is read outside and the rest stays inert; it
     * cannot double into an escape or a BigQuery triple quote, and an Oracle {@code q'"} literal, which closes only at
     * {@code "'}, cannot close at it.</p>
     */
    private static byte quotedCommentMarker(final CharSequence text, final int start, final int end) {
        int quotes = 0;
        int openingQuote = -1;
        char beforeQuote = ' ';
        byte marker = 0;
        for (int i = start; i < end; i++) {
            final char ch = text.charAt(i);
            if (ch == '\'') {
                quotes++;
                if ((quotes & 1) != 0) {
                    // Each extra literal must begin with the same '#name' form. A different prefix
                    // could close an Oracle alternative quote and expose a new comment on repetition.
                    if (quotes > 1 && (marker != QUOTED_HASH_NAME || quotePredecessorClass(text.charAt(i - 1)) != beforeQuote || i + 2 >= end
                            || text.charAt(i + 1) != '#' || !isNameChar(text.charAt(i + 2)))) {
                        return 0;
                    }
                    openingQuote = i;
                }
                // A q' or b' anywhere in the input can activate another dialect's reading of the prefix.
                if (i > start) {
                    final char before = text.charAt(i - 1);
                    if (before == 'q' || before == 'Q' || before == 'b' || before == 'B') {
                        return 0;
                    }
                    if (quotes == 1) {
                        beforeQuote = quotePredecessorClass(before);
                    }
                }
            } else if ((quotes & 1) != 0 && (ch == '/' || ch == '-' || ch == '#')) {
                final byte kind;
                if (ch == '#') {
                    // Exclude temporary tables, operators, and bindings whose reading depends on context. A '#name'
                    // directly after the opening apostrophe has no context but that apostrophe.
                    if (i + 1 >= end) {
                        return 0;
                    } else if (text.charAt(i + 1) == ' ' && text.charAt(i - 1) != '?') {
                        kind = QUOTED_HASH;
                    } else if (i == openingQuote + 1 && isNameChar(text.charAt(i + 1))) {
                        kind = QUOTED_HASH_NAME;
                    } else {
                        return 0;
                    }
                } else if (i + 1 >= end || text.charAt(i + 1) != ch) {
                    continue;
                } else if (ch == '/') {
                    kind = QUOTED_SLASHES;
                } else {
                    // MySQL treats --x as arithmetic and -- x as a comment. Other whitespace is excluded below.
                    kind = i + 2 < end && text.charAt(i + 2) == ' ' ? QUOTED_DASHES : QUOTED_COMPACT_DASHES;
                }
                if (marker != 0 && marker != kind) {
                    return 0;
                }
                marker = kind;
            } else if ((ch == '"' || ch == '`') && (quotes & 1) == 0) {
                // A quoted identifier outside the literals: "name" or `name`, see above.
                int close = i + 1;
                while (close < end && isNameChar(text.charAt(close))) {
                    close++;
                }
                if (close == i + 1 || close >= end || text.charAt(close) != ch || i > start && !isIdentifierQuoteNeighbor(text.charAt(i - 1))
                        || close + 1 < end && !isIdentifierQuoteNeighbor(text.charAt(close + 1))) {
                    return 0;
                }
                i = close;
            } else if (!(isNameChar(ch) || ch == ' ' || ch == '=' || ch == ':' || ch == '.' || ch == '?' || ch == ',' || ch == '(' || ch == ')' || ch == '@'
                    || ch == '!' || ch == '~' || ch == '^' || ch == '|' || ch == '<' || ch == '>' || ch == ';'
                    || (quotes & 1) != 0 && (ch == '&' || ch == '%' || ch == '+'))) {
                return 0;
            }
        }
        if ((quotes & 1) != 0 || marker == 0) {
            return 0;
        }
        if (marker == QUOTED_SLASHES || beforeQuote == ' ') {
            return marker;
        }
        return beforeQuote == '=' ? (byte) (marker | QUOTE_AFTER_EQUALS) : 0;
    }

    /** The character before an opening apostrophe, with {@code (} (which closes no Oracle literal) counted as a space. */
    private static char quotePredecessorClass(final char ch) {
        return ch == '(' ? ' ' : ch;
    }

    /** Whether {@code ch} may border a quoted identifier accepted by {@link #quotedCommentMarker(CharSequence, int, int)}. */
    private static boolean isIdentifierQuoteNeighbor(final char ch) {
        return !isNameChar(ch) && ch != '\'' && ch != '"' && ch != '`';
    }

    /** Only a complete buffer can establish that all dialects start the next fragment outside a quote or comment. */
    private static boolean closedUnderAllReadings(final String text) {
        return closedUnderAllReadings(text, scanFragmentFlags(text, (char) 0));
    }

    private static boolean closedUnderAllReadings(final String text, final int flags) {
        return !mayEndInsideOpenRegion(text, flags, true) && QueryUtil.isClosedUnderDialectReadings(text);
    }

    /**
     * Reports whether {@code text}, read from outside every quoted region and comment, may end inside a quoted string or
     * identifier, a bracket-quoted identifier, a dollar-quoted string or a block comment under some plausible reading;
     * {@code false} means it ends outside all of them under every reading. The answer fails closed: text holding a
     * dollar-quote opener ({@code $$} or {@code $tag$}) that {@link #mayEndInsideDollarQuote(String, boolean)} cannot show to be
     * closed, or a doubled {@code ]]}, counts as possibly open, and a
     * {@code true} only costs further checks. Ordinary quoted text needs just one scan. When dialects can disagree,
     * for each quote character it holds, {@code text + "\n" + quote + " --"}
     * ends inside a line comment under a reading exactly when {@code text} left that quote open there: the probe's
     * quote then closes the region instead of opening one that hides the {@code --}. A line comment {@code text} ends
     * in is closed by the probe's line feed, as by the line feed
     * {@link #appendFragment(StringBuilder, FragmentState, String)} appends.
     */
    static boolean mayEndInsideOpenRegion(final String text) {
        return mayEndInsideOpenRegion(text, scanFragmentFlags(text, (char) 0), false);
    }

    private static boolean mayEndInsideOpenRegion(final String text, final int flags, final boolean checkEscapedBrackets) {
        // H2 sees only the untagged form. A tagged span can hide an open H2 dollar string.
        final boolean hasDollar = (flags & FLAG_DOLLAR) != 0;
        if (hasDollar && (SqlParser.containsDollarQuoteOpener(text, false) && mayEndInsideDollarQuote(text, false)
                || SqlParser.containsDollarQuoteOpener(text, true) && mayEndInsideDollarQuote(text, true))) {
            return true;
        }

        final boolean hasBracket = (flags & FLAG_LBRACKET) != 0;
        if (hasBracket && (!checkEscapedBrackets && (flags & FLAG_DOUBLE_RBRACKET) != 0 || mayEndInsideBracket(text))) {
            return true;
        }

        final boolean hasBlock = (flags & FLAG_BLOCK_OPEN) != 0;
        if (hasBlock && QueryUtil.hasUnterminatedBlockComment(text)) {
            return true;
        }

        if ((flags & FLAG_MYBATIS_OPEN) != 0 && (flags & (FLAG_SINGLE_QUOTE | FLAG_DOUBLE_QUOTE | FLAG_BACKTICK)) != 0
                && (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) && mayEndInsideQuoteWithMyBatisAsHashComment(text)) {
            // QueryUtil.hasUnterminatedBlockComment reads "#{...}" as a MySQL '#' line comment whenever a later "/*"
            // appears, so a quote hidden before a line break can leave an unmatched quote after it (e.g. "#{id} '\n'").
            return true;
        }

        if ((flags & (FLAG_SINGLE_QUOTE | FLAG_DOUBLE_QUOTE)) != 0) {
            // A lone apostrophe cannot close an Oracle alternative quote or a triple-quoted literal.
            if ((flags & FLAG_DIALECT_QUOTE) != 0 && QueryUtil.endsInDialectQuote(text)) {
                return true;
            }

            // After the special literals above, ordinary single and double quotes follow the
            // same rules in every remaining reading here. Avoid copying the fragment for probes.
            final boolean hasLineCommentOpener = (flags & (FLAG_DOUBLE_DASH | FLAG_DOUBLE_SLASH)) != 0
                    || (flags & FLAG_HASH) != 0 && AbstractQueryBuilder.mayOpenHashComment(text);
            if (!hasDollar && !hasBracket && !hasBlock && (flags & (FLAG_BACKSLASH | FLAG_BACKTICK)) == 0 && !hasLineCommentOpener) {
                return QueryUtil.endsInPostgresQuote(text);
            }
        }

        if (((flags & FLAG_SINGLE_QUOTE) != 0 && AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading(text + "\n' --"))
                || ((flags & FLAG_DOUBLE_QUOTE) != 0 && AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading(text + "\n\" --"))) {
            return true;
        }
        if ((flags & FLAG_BACKTICK) != 0 && AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading(text + "\n` --")) {
            return true;
        }

        return false;
    }

    /**
     * Checks whether {@code text} can end inside a single-, double-, or backtick-quoted region when every {@code '#'}
     * (including a MyBatis {@code #{...}} marker, matching {@link QueryUtil#hasUnterminatedBlockComment(String)}'s
     * hash-comment reading) starts a line comment.
     */
    private static boolean mayEndInsideQuoteWithMyBatisAsHashComment(final String text) {
        return endsInQuoteUnderHashComments(text, false, false) || endsInQuoteUnderHashComments(text, true, false)
                || endsInQuoteUnderHashComments(text, false, true) || endsInQuoteUnderHashComments(text, true, true);
    }

    private static boolean endsInQuoteUnderHashComments(final String text, final boolean backslashEscapes, final boolean crEndsLine) {
        char openQuote = 0;

        for (int i = 0, len = text.length(); i < len; i++) {
            final char ch = text.charAt(i);
            if (openQuote != 0) {
                if (backslashEscapes && openQuote != '`' && ch == '\\') {
                    i++;
                } else if (ch == openQuote) {
                    if (i + 1 < len && text.charAt(i + 1) == openQuote) {
                        i++;
                    } else {
                        openQuote = 0;
                    }
                }
            } else if (ch == '\'' || ch == '"' || ch == '`') {
                openQuote = ch;
            } else if (ch == '#') {
                while (i + 1 < len && text.charAt(i + 1) != '\n' && !(crEndsLine && text.charAt(i + 1) == '\r')) {
                    i++;
                }
            } else if (ch == '-' && i + 1 < len && text.charAt(i + 1) == '-' && (i + 2 >= len || text.charAt(i + 2) <= ' ' || text.charAt(i + 2) == 0x7F)) {
                i++;
                while (i + 1 < len && text.charAt(i + 1) != '\n' && !(crEndsLine && text.charAt(i + 1) == '\r')) {
                    i++;
                }
            } else if (ch == '/' && i + 1 < len && text.charAt(i + 1) == '*') {
                final int close = text.indexOf("*/", i + 2);
                if (close < 0) {
                    return false;
                }
                i = close + 1;
            }
        }

        return openQuote != 0;
    }

    /**
     * Whether a {@code [} in {@code text} may be left open. A {@code [} inside a
     * {@code '...'} or {@code "..."} string or a {@code --} comment opens nothing, and skipping those keeps one
     * {@code '[item'} from marking every later fragment of the clause as possibly open (each then pays a whole-buffer
     * rescan). The skip is safe only where every reading agrees on where those regions end, so it is used only for text
     * without a backslash (escaping readings), {@code $} (dollar quotes), lone {@code '\r'} (CockroachDB ends {@code --}
     * at a line feed only), {@code /*} (nested block comments), a non-MyBatis {@code #}
     * (MySQL hash comments; a {@code #{...}} marker still allows skipping when no {@code [} occurs at or after it), or a
     * backtick (a MySQL quote, but no quote at all where {@code [} opens an identifier). An H2 {@code //} line comment fails
     * closed when any region opener appears on the remainder of its line. Other text tracks non-nesting SQL
     * Server / SQLite bracket state directly.
     */
    private static boolean mayEndInsideBracket(final String text) {
        final boolean skipQuotedText = text.indexOf('\\') < 0 && text.indexOf('$') < 0 && text.indexOf('`') < 0 && !text.contains("/*")
                && !QueryUtil.hasLoneCarriageReturn(text, text.length()) && !AbstractQueryBuilder.mayOpenHashComment(text);
        // SQL Server and SQLite bracket identifiers never nest: '[' inside '[...]' is literal text.
        boolean inBracket = false;

        for (int i = 0, len = text.length(); i < len; i++) {
            final char ch = text.charAt(i);

            if (inBracket) {
                if (ch == ']') {
                    if (i + 1 < len && text.charAt(i + 1) == ']') {
                        // SQL Server reads [a]]b] as one identifier. SQLite closes it earlier, so the
                        // remaining text must be free of openers before both readings are known to agree.
                        if (!skipQuotedText) {
                            return true;
                        }

                        final int end = bracketRegionEnd(text, i);
                        if (end < 0 || regionOpenerIndex(text, i + 2, end - 1, false) >= 0) {
                            return true;
                        }
                        i = end - 1;
                    }

                    inBracket = false;
                }
            } else if (ch == '[') {
                inBracket = true;
            } else if (skipQuotedText) {
                if (ch == '\'' || ch == '"') {
                    // A doubled quote is an escape: the scan resumes at the next quote, which reopens the same string.
                    final int closer = text.indexOf(ch, i + 1);

                    if (closer < 0) {
                        return false; // an unterminated string; the caller's quote probe reports it
                    }

                    i = closer;
                } else if (ch == '-' && i + 1 < len && text.charAt(i + 1) == '-') {
                    final int lineEnd = text.indexOf('\n', i + 2);
                    final int end = lineEnd < 0 ? len : lineEnd;
                    // Compact dashes (--x) are arithmetic in MySQL, so an opener on the rest of the line can
                    // still open a region under that reading.
                    if (i + 2 < end && text.charAt(i + 2) > ' ' && text.charAt(i + 2) != 0x7F && regionOpenerIndex(text, i + 2, end, false) >= 0) {
                        return true;
                    }

                    if (lineEnd < 0) {
                        return false; // the rest is a line comment, which the caller's checks report
                    }

                    i = lineEnd;
                } else if (ch == '/' && i + 1 < len && text.charAt(i + 1) == '/') {
                    // H2 reads "//" as a line comment while other dialects read division; any opener on the rest of
                    // the line (such as "'" before a later "[") can cause readings to diverge on quote/bracket state.
                    final int lineEnd = text.indexOf('\n', i + 2);
                    final int end = lineEnd < 0 ? len : lineEnd;
                    if (regionOpenerIndex(text, i + 2, end, false) >= 0) {
                        return true;
                    }

                    if (lineEnd < 0) {
                        return false;
                    }

                    i = lineEnd;
                } else if (ch == '#') {
                    // QueryUtil.hasUnterminatedBlockComment treats even "#{...}" as a MySQL hash comment,
                    // which can shift quote/bracket state for any '[' at or after this '#'.
                    return text.indexOf('[', i) >= 0;
                }
            }
        }

        return inBracket;
    }

    /**
     * Whether {@code text}, read from outside every quoted region and comment, may end inside a dollar-quoted string under
     * a reading that honors dollar quotes. Each opener ({@link SqlParser#dollarQuoteEnd(String, int, boolean)}, as the
     * dollar-quote readings of {@link AbstractQueryBuilder#endsInsideLineCommentUnderAnyReading(String)} read it) must
     * find its closing tag outside quoted strings and identifiers and comments: pairing the tags alone is not enough, as
     * one can sit inside a quoted string ({@code '$a$' $a$ x} leaves a dollar-quoted string open although its tags pair
     * up). Where the readings disagree on the extent of such a region, and so on which tags it hides, the answer fails
     * closed: a single-, double- or backtick-quoted region whose end depends on backslash escaping, a {@code [...]}
     * region (a quoted identifier or a subscript) or the rest of a {@code #} line (a comment or not) holding anything that
     * opens a region or ending at a lone {@code '\r'}, a {@code --} comment ended by a lone {@code '\r'} (CockroachDB ends it only at {@code '\n'}), a
     * compact {@code --x} that MySQL reads as arithmetic, an H2 {@code //} comment, a nested or unterminated
     * block comment, or an unterminated quote. Linear in the length of {@code text}.
     */
    private static boolean mayEndInsideDollarQuote(final String text, final boolean h2) {
        final int len = text.length();

        for (int i = 0; i < len; i++) {
            final char ch = text.charAt(i);
            int next = i + 1;

            if (ch == '\'' || ch == '"' || ch == '`') {
                next = quotedRegionEnd(text, i, false);

                if (next < 0 || next != quotedRegionEnd(text, i, true)) {
                    return true;
                }
            } else if (ch == '$') {
                final int end = SqlParser.dollarQuoteRunEnd(text, i, h2);

                if (end < 0) {
                    return true;
                }

                next = Math.max(end, next);
            } else if (ch == '-' && next < len && text.charAt(next) == '-' || h2 && text.startsWith("//", i)) {
                next = QueryUtil.lineEnd(text, next + 1);
                // Compact dashes are arithmetic on MySQL. An opener on that line can still
                // change the interpretation of the following fragment.
                if (ch == '-' && i + 2 < next && text.charAt(i + 2) > ' ' && text.charAt(i + 2) != 0x7F && regionOpenerIndex(text, i + 2, next, false) >= 0) {
                    return true;
                }

                if (next < len && text.charAt(next) == '\r' && (next + 1 == len || text.charAt(next + 1) != '\n')) {
                    return true;
                }
            } else if (ch == '/' && next < len && text.charAt(next) == '*') {
                final int close = text.indexOf("*/", next + 1);

                // Scan through close + 1 so an overlapping "/*/" opener immediately before "*/" is caught.
                if (close < 0 || regionOpenerIndex(text, next + 1, close + 1, true) >= 0) {
                    return true;
                }

                next = close + 2;
            } else if (ch == '#') {
                // Any '#' (including "#{", which QueryUtil.hasUnterminatedBlockComment reads as a MySQL hash comment)
                // may start a comment; the readings agree when the rest of the line has no openers.
                final int end = QueryUtil.lineEnd(text, next);

                if (regionOpenerIndex(text, next, end, false) >= 0
                        || end < len && text.charAt(end) == '\r' && (end + 1 == len || text.charAt(end + 1) != '\n')) {
                    return true;
                }

                next = end;
            } else if (ch == '[') {
                final int end = bracketRegionEnd(text, next);

                if (end < 0 || regionOpenerIndex(text, next, end - 1, false) >= 0) {
                    return true;
                }

                next = end;
            }

            i = next - 1;
        }

        return false;
    }

    /**
     * Returns the index just past the {@code '...'}, {@code "..."} or {@code `...`} region opened at {@code start}, a
     * doubled quote character escaping one, or {@code -1} if it is not closed. With {@code backslashEscapes}, a
     * backslash also escapes the character after it.
     */
    private static int quotedRegionEnd(final String text, final int start, final boolean backslashEscapes) {
        final char quote = text.charAt(start);

        for (int i = start + 1, len = text.length(); i < len; i++) {
            final char ch = text.charAt(i);

            if (ch == quote) {
                if (i + 1 < len && text.charAt(i + 1) == quote) {
                    i++;
                } else {
                    return i + 1;
                }
            } else if (backslashEscapes && ch == '\\') {
                i++;
            }
        }

        return -1;
    }

    /**
     * Returns the index just past the {@code ']'} that closes a bracket region whose content starts at {@code from}
     * ({@code "]]"} escaping one), or {@code -1}.
     */
    private static int bracketRegionEnd(final String text, final int from) {
        for (int i = from, len = text.length(); i < len; i++) {
            if (text.charAt(i) == ']') {
                if (i + 1 < len && text.charAt(i + 1) == ']') {
                    i++;
                } else {
                    return i + 1;
                }
            }
        }

        return -1;
    }

    /**
     * Returns the index of the first character in {@code [from, to)} that can open a region some reading skips (a quote,
     * {@code $}, {@code [}, {@code #}, {@code --}, {@code //} or a block-comment opener), or {@code -1}. With {@code blockCommentOnly},
     * only a block-comment opener counts (inside a block comment, where only a nested one matters).
     */
    private static int regionOpenerIndex(final String text, final int from, final int to, final boolean blockCommentOnly) {
        for (int i = from; i < to; i++) {
            final char ch = text.charAt(i);
            final boolean twoCharOpener = i + 1 < to && (ch == '/' && text.charAt(i + 1) == '*' || ch == '-' && text.charAt(i + 1) == '-');

            if (blockCommentOnly ? ch == '/' && twoCharOpener
                    : ch == '/' && i + 1 < to && text.charAt(i + 1) == '/' || twoCharOpener || ch == '\'' || ch == '"' || ch == '`' || ch == '$' || ch == '['
                            || ch == '#') {
                return i;
            }
        }

        return -1;
    }

    /**
     * Lexical state of one fragment buffer: whether an earlier fragment may have left a quoted region or block comment
     * open, which a later fragment could close (see {@link #appendFragment(StringBuilder, FragmentState, String)}).
     * Starts closed: an empty buffer is outside every region.
     */
    static class FragmentState {
        boolean mayEndInsideOpenRegion;

        /**
         * While {@link #mayEndInsideOpenRegion} is set, the buffer length from which a fragment holding a region
         * terminator rescans the buffer to see whether the region closed; {@code 0} rescans at the next such fragment.
         */
        int nextOpenRegionRescan;

        boolean trackBoundaries;
        boolean mayHaveOpenBlock;
        boolean mayHaveOpenMyBatisMarker;
        boolean mayHaveMyBatisMarker;
        boolean mayHaveMyBatisContext;
        boolean mayHaveContextSensitiveMyBatisMarker;
        // Merge needs the history of the whole clause. Local checks only need new markers
        // since the last successful placeholder boundary, which ends in a generated '?'.
        boolean pendingMarkerCheck;
        boolean spansFragments;
        private byte previousQuotedMarker;
        // The next whole-buffer line-comment check of an open state waits for a buffer of 1 << commentScanShift
        // characters (0: the next one is due); see EXACT_COMMENT_SCAN_LENGTH.
        private byte commentScanShift;
        // An escaped bracket can be resolved for this buffer alone. Another clause may
        // have been assembled independently while a different dialect reading was active.
        private boolean recheckAtMerge;
        private int[] boundaries;
        private int boundaryCount;

        final boolean mayContinueIntoNextClause() {
            return mayEndInsideOpenRegion || recheckAtMerge;
        }

        /** Whether the whole-buffer line-comment check of a buffer of {@code length} is due; if so, spaces the next one. */
        boolean takeCommentScan(final int length) {
            if (!commentScanDue(length, commentScanShift)) {
                return false;
            }
            if (length >= EXACT_COMMENT_SCAN_LENGTH) {
                commentScanShift = nextCommentScanShift(length);
            }
            return true;
        }

        void clearBoundaries() {
            boundaries = null;
            boundaryCount = 0;
        }

        void recordBoundary(final int end) {
            if (boundaries == null) {
                boundaries = new int[4];
            } else if (boundaryCount == boundaries.length) {
                boundaries = Arrays.copyOf(boundaries, boundaryCount * 2);
            }

            boundaries[boundaryCount++] = end;
        }

        // A negative entry marks the boundary immediately before a generated marker. A
        // later postfix can close the comment and make the final SQL look balanced.
        void recordPlaceholders(final int offset) {
            pendingMarkerCheck = false;
            previousQuotedMarker = 0;
            if (trackBoundaries) {
                recordBoundary(~offset);
            }
        }

        /** Captures the mutable lexical flags into a primitive bit-packed snapshot for zero-allocation rollback. */
        long snapshot() {
            final int flags = (mayEndInsideOpenRegion ? 1 : 0) | (mayHaveOpenBlock ? 2 : 0) | (spansFragments ? 4 : 0) | (recheckAtMerge ? 8 : 0)
                    | (previousQuotedMarker << 4) | (commentScanShift << 8) | (mayHaveOpenMyBatisMarker ? (1 << 13) : 0)
                    | (mayHaveMyBatisMarker ? (1 << 14) : 0) | (mayHaveMyBatisContext ? (1 << 15) : 0) | (mayHaveContextSensitiveMyBatisMarker ? (1 << 16) : 0)
                    | (pendingMarkerCheck ? (1 << 17) : 0);
            return (((long) flags) << 32) | (nextOpenRegionRescan & 0xFFFFFFFFL);
        }

        void rollback(final int mark, final long snapshot) {
            final int flags = (int) (snapshot >>> 32);
            mayEndInsideOpenRegion = (flags & 1) != 0;
            mayHaveOpenBlock = (flags & 2) != 0;
            spansFragments = (flags & 4) != 0;
            recheckAtMerge = (flags & 8) != 0;
            previousQuotedMarker = (byte) ((flags >>> 4) & 0xF);
            commentScanShift = (byte) ((flags >>> 8) & 0x1F);
            mayHaveOpenMyBatisMarker = (flags & (1 << 13)) != 0;
            mayHaveMyBatisMarker = (flags & (1 << 14)) != 0;
            mayHaveMyBatisContext = (flags & (1 << 15)) != 0;
            mayHaveContextSensitiveMyBatisMarker = (flags & (1 << 16)) != 0;
            pendingMarkerCheck = (flags & (1 << 17)) != 0;
            nextOpenRegionRescan = (int) snapshot;
            while (boundaryCount > 0 && (boundaries[boundaryCount - 1] < 0 ? ~boundaries[boundaryCount - 1] : boundaries[boundaryCount - 1]) > mark) {
                boundaryCount--;
            }
        }
    }

    /**
     * Appends the {@code fragments} separated by {@code ", "}, each through
     * {@link #appendFragment(StringBuilder, FragmentState, String)}.
     */
    private static void appendFragments(final StringBuilder sb, final FragmentState state, final String[] fragments) {
        if (fragments.length > 1) {
            long required = sb.length() + (fragments.length - 1) * 2L;
            for (final String fragment : fragments) {
                required += fragment.length();
            }
            if (required > sb.capacity() && required <= Integer.MAX_VALUE) {
                sb.ensureCapacity((int) required);
            }
        }

        for (int i = 0; i < fragments.length; i++) {
            if (i > 0) {
                sb.append(", ");
            }

            appendFragment(sb, state, fragments[i]);
        }
    }

    /**
     * Appends each alternating {@code [key, value]} pair as {@code key + separator + value}, entries separated
     * by {@code ", "}, each fragment through {@link #appendFragment(StringBuilder, FragmentState, String)}.
     */
    private static void appendFragmentPairs(final StringBuilder sb, final FragmentState state, final List<String> fragmentPairs, final String separator) {
        final int size = fragmentPairs.size();
        if (size > 2) {
            final int pairCount = size / 2;
            long required = sb.length() + (pairCount - 1) * 2L + (long) pairCount * separator.length();
            for (int i = 0; i < size; i++) {
                required += fragmentPairs.get(i).length();
            }
            if (required > sb.capacity() && required <= Integer.MAX_VALUE) {
                sb.ensureCapacity((int) required);
            }
        }

        for (int i = 0; i < size; i += 2) {
            if (i > 0) {
                sb.append(", ");
            }

            appendFragment(sb, state, fragmentPairs.get(i)).append(separator);
            appendFragment(sb, state, fragmentPairs.get(i + 1));
        }
    }

    /**
     * Builder for constructing dynamic SQL queries clause by clause.
     * Instances and retained clause handles are mutable and are not thread-safe. A builder is
     * one-shot: invoking {@link #build()} permanently closes it and all retained clause handles,
     * including when building terminates exceptionally.
     *
     * <p>String fragments are appended verbatim (a trailing {@code --}, {@code #} or H2 {@code //} line comment is
     * terminated with a line feed). Typed clauses are emitted in a fixed order, and
     * mutually incompatible pagination methods are rejected. The builder does not validate SQL
     * syntax or require a complete SELECT statement; for example, a builder with only a WHERE
     * clause produces a WHERE fragment.</p>
     */
    public static final class Builder {

        // SELECT receives the complete statement when present and WHERE can grow with the number of bindings.
        // Allocate clause buffers lazily so abandoned builders or non-SELECT builders do not evict pooled buffers.

        /** Whether {@link #build()} has been invoked and permanently closed this builder. */
        private boolean built;

        /** The {@link SelectClause} for this builder, created lazily on first {@link #select()} call. */
        private SelectClause selectClause;

        /** The {@link FromClause} for this builder. */
        private FromClause fromClause;

        /** The {@link WhereClause} for this builder. */
        private WhereClause whereClause;

        /** The {@link GroupByClause} for this builder. */
        private GroupByClause groupByClause;

        /** The {@link HavingClause} for this builder. */
        private HavingClause havingClause;

        /** The {@link OrderByClause} for this builder. */
        private OrderByClause orderByClause;

        // Set operations and raw trailing parts are kept as the caller's strings and only merged by build(): each part's
        // line-comment check must see the whole statement before it, as a part can close a quote that an earlier clause
        // left open (where().append("x = 'a") then append("' -- c")), exposing a comment that swallows the next part.

        /**
         * Set operations rendered before the final ORDER BY and pagination clauses: alternating operator keywords
         * ({@code " UNION "}, ...) and their verbatim queries, in invocation order.
         */
        private List<String> setOperations;

        /** Raw trailing fragments ({@link #append(String)} and its variants), in invocation order. */
        private List<String> moreParts;

        /** Mutually exclusive SQL pagination families supported by the typed methods. */
        private enum PaginationSyntax {
            NONE, LIMIT, FETCH
        }

        /** Which typed pagination family has been selected; {@code NONE} until a typed pagination method is called. */
        private PaginationSyntax paginationSyntax = PaginationSyntax.NONE;

        /** {@code LIMIT} row count; {@code -1} until {@link #limit(int)} / {@link #limit(int, int)} is called. */
        private int limitCount = -1;

        /** Plain {@code OFFSET} value; {@code -1} until set. Zero is recorded but not rendered. */
        private int plainOffset = -1;

        /** SQL:2008 {@code OFFSET n ROWS} value; {@code -1} until {@link #offsetRows(int)} is called. Zero is rendered. */
        private int rowsOffset = -1;

        /** SQL:2008 {@code FETCH} row count; {@code -1} until a fetch method is called. */
        private int fetchCount = -1;

        /** {@code true} renders {@code FETCH FIRST}, {@code false} renders {@code FETCH NEXT}; meaningful only when {@code fetchCount >= 0}. */
        private boolean fetchFirst;

        /**
         * Private constructor; obtain an instance via {@link DynamicQuery#builder()}.
         */
        private Builder() {

        }

        /**
         * Returns the {@link SelectClause} builder for defining columns to retrieve.
         * Multiple calls to this method return the same instance.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Builder builder = DynamicQuery.builder();
         * builder.select().append("id").append("name", "user_name");
         * // Generates: SELECT id, name AS user_name
         * }</pre>
         *
         * @return the {@link SelectClause} builder for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         */
        public SelectClause select() {
            checkNotBuilt();

            if (selectClause == null) {
                selectClause = new SelectClause(QueryUtil.borrowSqlBuffer());
            }

            return selectClause;
        }

        /**
         * Returns the {@link FromClause} builder for defining tables and joins.
         * Multiple calls to this method return the same instance.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Builder builder = DynamicQuery.builder();
         * builder.from().append("users", "u").leftJoin("orders o", "u.id = o.user_id");
         * // Generates: FROM users u LEFT JOIN orders o ON u.id = o.user_id
         * }</pre>
         *
         * @return the {@link FromClause} builder for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         */
        public FromClause from() {
            checkNotBuilt();

            if (fromClause == null) {
                fromClause = new FromClause(new StringBuilder(32));
            }

            return fromClause;
        }

        /**
         * Returns the {@link WhereClause} builder for defining query conditions.
         * Creates a new instance on the first call and returns the same instance on subsequent calls.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Builder builder = DynamicQuery.builder();
         * builder.where().append("status = ?").and("created_date > ?");
         * // Generates: WHERE status = ? AND created_date > ?
         * }</pre>
         *
         * @return the {@link WhereClause} builder for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         */
        public WhereClause where() {
            checkNotBuilt();

            if (whereClause == null) {
                whereClause = new WhereClause(QueryUtil.borrowSqlBuffer());
            }

            return whereClause;
        }

        /**
         * Returns the {@link GroupByClause} builder for defining grouping columns.
         * Creates a new instance on the first call and returns the same instance on subsequent calls.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Builder builder = DynamicQuery.builder();
         * builder.groupBy().append("department").append("year");
         * // Generates: GROUP BY department, year
         * }</pre>
         *
         * @return the {@link GroupByClause} builder for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         */
        public GroupByClause groupBy() {
            checkNotBuilt();

            if (groupByClause == null) {
                groupByClause = new GroupByClause(new StringBuilder(32));
            }

            return groupByClause;
        }

        /**
         * Returns the {@link HavingClause} builder for defining conditions on grouped results.
         * Creates a new instance on the first call and returns the same instance on subsequent calls.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Builder builder = DynamicQuery.builder();
         * builder.having().append("COUNT(*) > ?").and("SUM(amount) < ?");
         * // Generates: HAVING COUNT(*) > ? AND SUM(amount) < ?
         * }</pre>
         *
         * @return the {@link HavingClause} builder for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         */
        public HavingClause having() {
            checkNotBuilt();

            if (havingClause == null) {
                havingClause = new HavingClause(new StringBuilder(32));
            }

            return havingClause;
        }

        /**
         * Returns the {@link OrderByClause} builder for defining result ordering.
         * Creates a new instance on the first call and returns the same instance on subsequent calls.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Builder builder = DynamicQuery.builder();
         * builder.orderBy().append("created_date DESC").append("name ASC");
         * // Generates: ORDER BY created_date DESC, name ASC
         * }</pre>
         *
         * @return the {@link OrderByClause} builder for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         */
        public OrderByClause orderBy() {
            checkNotBuilt();

            if (orderByClause == null) {
                orderByClause = new OrderByClause(new StringBuilder(32));
            }

            return orderByClause;
        }

        /**
         * Adds a {@code LIMIT} clause to restrict the number of rows returned.
         * Generates: {@code LIMIT n}
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Builder builder = DynamicQuery.builder();
         * builder.select().append("*");
         * builder.from().append("users");
         * builder.limit(10);
         * // Generates: SELECT * FROM users LIMIT 10
         * }</pre>
         *
         * @param count the maximum number of rows to return (must not be negative)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()},
         *         a limit count was already specified, or SQL:2008 pagination was selected
         * @throws IllegalArgumentException if {@code count} is negative
         */
        public Builder limit(final int count) {
            checkNotBuilt();
            checkPaginationSyntax(PaginationSyntax.LIMIT);
            checkPaginationPartUnset(limitCount, "LIMIT count");
            N.checkArgNotNegative(count, cs.count);

            paginationSyntax = PaginationSyntax.LIMIT;
            limitCount = count;

            return this;
        }

        /**
         * Adds a {@code LIMIT} clause with count and offset for pagination.
         * Generates: {@code LIMIT count OFFSET offset}; the {@code OFFSET} portion is
         * omitted when {@code offset} is {@code 0}, emitting just {@code LIMIT count}. A zero
         * {@code offset} still counts as a specified plain offset, so a later {@link #offset(int)}
         * call throws {@link IllegalStateException}; use {@link #limit(int)} when the offset should
         * remain open.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Builder builder = DynamicQuery.builder();
         * builder.select().append("*");
         * builder.from().append("users");
         * builder.limit(10, 20);  // count=10, offset=20
         * // Generates: SELECT * FROM users LIMIT 10 OFFSET 20 (skip 20 rows, return next 10)
         * }</pre>
         *
         * @param count the maximum number of rows to return (must not be negative)
         * @param offset the number of rows to skip (must not be negative)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()},
         *         a limit or plain offset was already specified, or SQL:2008 pagination was selected
         * @throws IllegalArgumentException if {@code count} or {@code offset} is negative
         * @see #offsetRows(int)
         * @see #fetchNextRows(int)
         * @see #fetchFirstRows(int)
         */
        public Builder limit(final int count, final int offset) {
            checkNotBuilt();
            checkPaginationSyntax(PaginationSyntax.LIMIT);
            checkPaginationPartUnset(limitCount, "LIMIT count");
            checkPaginationPartUnset(plainOffset, "plain OFFSET");
            N.checkArgNotNegative(count, cs.count);
            N.checkArgNotNegative(offset, cs.offset);

            paginationSyntax = PaginationSyntax.LIMIT;
            limitCount = count;
            plainOffset = offset;

            return this;
        }

        /**
         * Adds a plain {@code OFFSET} clause to skip the given number of leading rows.
         * Generates: {@code OFFSET n} (without the trailing {@code ROWS} keyword). When {@code offset}
         * is {@code 0}, the offset remains semantically specified but is omitted from the generated SQL.
         *
         * <p>Use {@link #offsetRows(int)} instead when you need the SQL:2008 {@code OFFSET n ROWS}
         * form (typically paired with {@link #fetchNextRows(int)} or {@link #fetchFirstRows(int)}).</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.limit(10).offset(20);
         * // Generates: LIMIT 10 OFFSET 20
         * }</pre>
         *
         * @param offset the number of rows to skip (must not be negative)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()},
         *         a plain offset was already specified (by this method or by {@link #limit(int, int)}, including
         *         with a zero offset), or SQL:2008 pagination was selected
         * @throws IllegalArgumentException if {@code offset} is negative
         * @see #offsetRows(int)
         */
        public Builder offset(final int offset) {
            checkNotBuilt();
            checkPaginationSyntax(PaginationSyntax.LIMIT);
            checkPaginationPartUnset(plainOffset, "plain OFFSET");
            N.checkArgNotNegative(offset, cs.offset);

            paginationSyntax = PaginationSyntax.LIMIT;
            plainOffset = offset;

            return this;
        }

        /**
         * Adds an {@code OFFSET} clause for SQL:2008 standard pagination.
         * Typically used with {@link #fetchNextRows(int)} or {@link #fetchFirstRows(int)}.
         * An explicitly supplied zero is rendered as {@code OFFSET 0 ROWS}; this is useful when the
         * target dialect requires an offset before {@code FETCH NEXT}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.offsetRows(20).fetchNextRows(10);
         * // Generates: OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY
         * }</pre>
         *
         * @param offset the number of rows to skip (must not be negative)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()},
         *         an {@code OFFSET ... ROWS} value was already specified, or LIMIT-style pagination was selected
         * @throws IllegalArgumentException if {@code offset} is negative
         */
        public Builder offsetRows(final int offset) {
            checkNotBuilt();
            checkPaginationSyntax(PaginationSyntax.FETCH);
            checkPaginationPartUnset(rowsOffset, "OFFSET ... ROWS");
            N.checkArgNotNegative(offset, cs.offset);

            paginationSyntax = PaginationSyntax.FETCH;
            rowsOffset = offset;

            return this;
        }

        /**
         * Adds a {@code FETCH NEXT} clause for SQL:2008 standard result limiting.
         * Typically used after {@link #offsetRows(int)}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.offsetRows(100).fetchNextRows(25);
         * // Generates: OFFSET 100 ROWS FETCH NEXT 25 ROWS ONLY
         * }</pre>
         *
         * @param count the number of rows to fetch (must not be negative)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()},
         *         a fetch count was already specified, or LIMIT-style pagination was selected
         * @throws IllegalArgumentException if {@code count} is negative
         */
        public Builder fetchNextRows(final int count) {
            checkNotBuilt();
            checkPaginationSyntax(PaginationSyntax.FETCH);
            checkPaginationPartUnset(fetchCount, "FETCH count");
            N.checkArgNotNegative(count, cs.count);

            paginationSyntax = PaginationSyntax.FETCH;
            fetchCount = count;
            fetchFirst = false;

            return this;
        }

        /**
         * Adds a {@code FETCH FIRST} clause for SQL:2008 standard result limiting.
         * This is an alternative to {@code FETCH NEXT} with the same functionality.
         * Typically used after {@link #offsetRows(int)}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.fetchFirstRows(10);
         * // Generates: FETCH FIRST 10 ROWS ONLY
         * }</pre>
         *
         * @param count the number of rows to fetch (must not be negative)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()},
         *         a fetch count was already specified, or LIMIT-style pagination was selected
         * @throws IllegalArgumentException if {@code count} is negative
         * @see #offsetRows(int)
         */
        public Builder fetchFirstRows(final int count) {
            checkNotBuilt();
            checkPaginationSyntax(PaginationSyntax.FETCH);
            checkPaginationPartUnset(fetchCount, "FETCH count");
            N.checkArgNotNegative(count, cs.count);

            paginationSyntax = PaginationSyntax.FETCH;
            fetchCount = count;
            fetchFirst = true;

            return this;
        }

        /**
         * Adds a {@code UNION} operator to combine results with another query.
         * {@code UNION} removes duplicate rows from the combined result set.
         *
         * <p>The query string is appended verbatim and is <em>not</em> validated as a {@code SELECT}
         * sub-query (unlike {@code SqlBuilder}'s {@code union(String)}) — raw by design.</p>
         *
         * <p>Set operations are rendered after the primary query's {@code HAVING} clause and before
         * the final {@link #orderBy()} and pagination clauses, regardless of method-call order. Thus
         * {@code orderBy()} orders the combined result.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.union("SELECT id, name FROM archived_users");
         * // Appends: UNION SELECT id, name FROM archived_users
         * }</pre>
         *
         * @param query the complete SQL query to union with (must not be {@code null}, empty, or blank)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public Builder union(final String query) {
            checkNotBuilt();
            checkSqlFragment(query, "query");

            addSetOperation(" UNION ", query);

            return this;
        }

        /**
         * Adds a {@code UNION ALL} operator to combine results with another query.
         * {@code UNION ALL} keeps all rows including duplicates.
         *
         * <p>The query string is appended verbatim and is <em>not</em> validated as a {@code SELECT}
         * sub-query (unlike {@code SqlBuilder}'s {@code unionAll(String)}) — raw by design.</p>
         *
         * <p>Set operations are rendered after the primary query's {@code HAVING} clause and before
         * the final {@link #orderBy()} and pagination clauses, regardless of method-call order. Thus
         * {@code orderBy()} orders the combined result.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.unionAll("SELECT id, name FROM temp_users");
         * // Appends: UNION ALL SELECT id, name FROM temp_users
         * }</pre>
         *
         * @param query the complete SQL query to union with (must not be {@code null}, empty, or blank)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public Builder unionAll(final String query) {
            checkNotBuilt();
            checkSqlFragment(query, "query");

            addSetOperation(" UNION ALL ", query);

            return this;
        }

        /**
         * Adds an {@code INTERSECT} operator to find common rows between queries.
         * Returns only rows that appear in both result sets.
         *
         * <p>The query string is appended verbatim and is <em>not</em> validated as a {@code SELECT}
         * sub-query (unlike {@code SqlBuilder}'s {@code intersect(String)}) — raw by design.</p>
         *
         * <p>Set operations are rendered after the primary query's {@code HAVING} clause and before
         * the final {@link #orderBy()} and pagination clauses, regardless of method-call order. Thus
         * {@code orderBy()} orders the combined result.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.intersect("SELECT user_id FROM premium_users");
         * // Appends: INTERSECT SELECT user_id FROM premium_users
         * }</pre>
         *
         * @param query the complete SQL query to intersect with (must not be {@code null}, empty, or blank)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public Builder intersect(final String query) {
            checkNotBuilt();
            checkSqlFragment(query, "query");

            addSetOperation(" INTERSECT ", query);

            return this;
        }

        /**
         * Adds an {@code EXCEPT} operator to find rows in the first query but not in the second.
         * This is the SQL standard operator (used by PostgreSQL, SQL Server).
         *
         * <p>The query string is appended verbatim and is <em>not</em> validated as a {@code SELECT}
         * sub-query (unlike {@code SqlBuilder}'s {@code except(String)}) — raw by design.</p>
         *
         * <p>Set operations are rendered after the primary query's {@code HAVING} clause and before
         * the final {@link #orderBy()} and pagination clauses, regardless of method-call order. Thus
         * {@code orderBy()} orders the combined result.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.except("SELECT user_id FROM blocked_users");
         * // Appends: EXCEPT SELECT user_id FROM blocked_users
         * }</pre>
         *
         * @param query the complete SQL query whose result rows are subtracted from the current result set (must not be {@code null}, empty, or blank)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public Builder except(final String query) {
            checkNotBuilt();
            checkSqlFragment(query, "query");

            addSetOperation(" EXCEPT ", query);

            return this;
        }

        /**
         * Adds a {@code MINUS} operator to find rows in the first query but not in the second.
         * This is Oracle's equivalent of {@code EXCEPT}.
         *
         * <p>The query string is appended verbatim and is <em>not</em> validated as a {@code SELECT}
         * sub-query (unlike {@code SqlBuilder}'s {@code minus(String)}) — raw by design.</p>
         *
         * <p>Set operations are rendered after the primary query's {@code HAVING} clause and before
         * the final {@link #orderBy()} and pagination clauses, regardless of method-call order. Thus
         * {@code orderBy()} orders the combined result.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.minus("SELECT user_id FROM inactive_users");
         * // Appends: MINUS SELECT user_id FROM inactive_users
         * }</pre>
         *
         * @param query the complete SQL query whose result rows are subtracted from the current result set (must not be {@code null}, empty, or blank)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public Builder minus(final String query) {
            checkNotBuilt();
            checkSqlFragment(query, "query");

            addSetOperation(" MINUS ", query);

            return this;
        }

        /**
         * Appends a raw, database-specific SQL clause or fragment verbatim to the end of the query.
         * The supplied text is emitted unchanged (preceded by a separating space when needed, see below, and
         * followed by a line feed if it ends inside a detected {@code --}, {@code #} or H2 {@code //} line comment).
         * Validation rejects blank text, unterminated block comments and ambiguous MyBatis <code>#{...}</code> markers (a marker whose body holds a quote, comment or escape character; see the class documentation). Use this method for
         * any trailing clause that has no typed builder method, such
         * as locking hints (for example {@code "FOR UPDATE"}) or other vendor-specific suffixes, or
         * for raw pagination/row-limiting syntax when the typed methods do not fit the dialect.
         *
         * <p>Prefer the typed clause methods (such as {@link #limit(int)}, {@link #limit(int, int)},
         * {@link #offset(int)}, {@link #offsetRows(int)}, {@link #fetchFirstRows(int)}, or
         * {@link #fetchNextRows(int)}) whenever they can express the desired clause.</p>
         *
         * <p>A single separating space is inserted before {@code textToAppend} when, and only when, it is
         * needed: when the statement before it is empty, no space is inserted (and a single leading space on
         * {@code textToAppend} is stripped); when the statement is non-empty, a space is inserted before the
         * first trailing fragment if {@code textToAppend} does not already begin with one, and before later
         * trailing fragments when neither the previous fragment ends with a space nor {@code textToAppend}
         * begins with one. As a result both {@code .append("LIMIT 10")} and {@code .append(" LIMIT 10")}
         * produce the same, correctly spaced output. The inserted-space logic itself never creates a doubled
         * space; one can only arise from whitespace already present in the appended text or at the end of a
         * preceding typed clause.</p>
         *
         * <p><b>&#9888;&#65039;</b> Raw fragments are emitted by {@link #build()} after the typed
         * {@link #orderBy()} clause and typed pagination, regardless of invocation order. Set operations
         * come before all of these. Consequently,
         * either {@code orderBy().append(...)} or a trailing {@code append("ORDER BY ...")} can order a
         * combined set-operation result; prefer the typed form when it is sufficient. Multiple raw fragments
         * retain their relative invocation order, while typed pagination is emitted before all raw fragments,
         * so do not combine a raw {@code ORDER BY} with typed pagination: {@code append("ORDER BY id")} plus
         * {@code limit(10)} renders {@code ... LIMIT 10 ORDER BY id}.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.append("FOR UPDATE");
         * }</pre>
         *
         * @param textToAppend the complete raw SQL clause to append verbatim, e.g. {@code "LIMIT 10 OFFSET 20"} (must not be {@code null}, empty, or blank)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         * @throws IllegalArgumentException if {@code textToAppend} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public Builder append(final String textToAppend) {
            checkNotBuilt();
            checkSqlFragment(textToAppend, "textToAppend");

            addRawPart(textToAppend);

            return this;
        }

        /**
         * Conditionally appends a raw SQL clause or fragment verbatim to the end of the query.
         * When {@code b} is {@code true} this behaves exactly like {@link #append(String)}
         * (a single separating space is inserted only when needed, then the text is emitted unchanged
         * after fragment validation, without escaping or interpretation); when {@code b} is {@code false}
         * the builder is left unchanged and {@code textToAppend} is not inspected.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.appendIf(paged, "LIMIT 10 OFFSET 20")
         *        .appendIf(locked, "FOR UPDATE");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppend the raw SQL clause to append verbatim if {@code b} is {@code true}
         *                  (must not be {@code null}, empty, or blank when {@code b} is {@code true})
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         * @see #append(String)
         */
        public Builder appendIf(final boolean b, final String textToAppend) {
            checkNotBuilt();

            if (b) {
                checkSqlFragment(textToAppend, "textToAppend");

                addRawPart(textToAppend);
            }

            return this;
        }

        /**
         * Appends one of two raw SQL clauses verbatim to the end of the query based on a boolean condition.
         * Always appends something, choosing between the two options; the chosen text is emitted exactly
         * as {@link #append(String)} would emit it (a single separating space is inserted only when needed,
         * without SQL parsing, escaping, or interpretation). Both alternatives must be non-blank,
         * including the alternative that is not selected.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.appendIfOrElse(smallPage, "LIMIT 10", "LIMIT 100");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppendWhenTrue the raw SQL clause to append if condition is true (must not be {@code null}, empty, or blank)
         * @param textToAppendWhenFalse the raw SQL clause to append if condition is false (must not be {@code null}, empty, or blank)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         * @see #append(String)
         */
        public Builder appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            checkNotBuilt();
            checkSqlFragments(textToAppendWhenTrue, "textToAppendWhenTrue", textToAppendWhenFalse, "textToAppendWhenFalse");

            addRawPart(b ? textToAppendWhenTrue : textToAppendWhenFalse);

            return this;
        }

        /**
         * Rejects attempts to combine grammatically incompatible {@code LIMIT/OFFSET} and
         * {@code OFFSET ... ROWS/FETCH} clauses. Validation only: the caller records the selected
         * family in {@code paginationSyntax} after all of its validation has passed.
         *
         * @param requested the typed pagination family the caller is about to select
         * @throws IllegalStateException if a different typed pagination family was already selected by a prior
         *         pagination call
         */
        private void checkPaginationSyntax(final PaginationSyntax requested) {
            if (paginationSyntax != PaginationSyntax.NONE && paginationSyntax != requested) {
                throw new IllegalStateException("Cannot combine " + requested + " pagination with " + paginationSyntax + " pagination");
            }
        }

        /**
         * Rejects duplicate typed pagination components before any pagination value is recorded.
         *
         * @param currentValue the currently recorded pagination value ({@code -1} when unset)
         * @param partName the pagination component name used in the error message
         * @throws IllegalStateException if {@code currentValue} is non-negative (unset components hold {@code -1}), that is,
         *         the pagination component named by {@code partName} was already specified
         */
        private static void checkPaginationPartUnset(final int currentValue, final String partName) {
            if (currentValue >= 0) {
                throw new IllegalStateException(partName + " has already been specified");
            }
        }

        /**
         * Renders typed pagination once, in SQL grammar order. Keeping values as state instead of appending
         * fragments eagerly prevents call order from producing clauses such as {@code OFFSET ... LIMIT ...}.
         */
        private void appendPagination(final StringBuilder sb) {
            if (paginationSyntax == PaginationSyntax.LIMIT) {
                if (limitCount >= 0) {
                    appendSpaceIfNeeded(sb);
                    sb.append("LIMIT ").append(limitCount);
                }

                if (plainOffset > 0) {
                    appendSpaceIfNeeded(sb);
                    sb.append("OFFSET ").append(plainOffset);
                }
            } else if (paginationSyntax == PaginationSyntax.FETCH) {
                if (rowsOffset >= 0) {
                    appendSpaceIfNeeded(sb);
                    sb.append("OFFSET ").append(rowsOffset).append(" ROWS");
                }

                if (fetchCount >= 0) {
                    appendSpaceIfNeeded(sb);
                    sb.append(fetchFirst ? "FETCH FIRST " : "FETCH NEXT ").append(fetchCount).append(" ROWS ONLY");
                }
            }
        }

        private static void appendSpaceIfNeeded(final StringBuilder sb) {
            if (!sb.isEmpty() && sb.charAt(sb.length() - 1) != ' ') {
                sb.append(' ');
            }
        }

        private static final int MERGE_OPEN = 1;
        private static final int MERGE_MYBATIS = 2;
        private static final int MERGE_MYBATIS_CONTEXT = 4;
        private static final int MERGE_OPEN_MYBATIS = 8;
        private static final int MERGE_MYBATIS_MASK = MERGE_MYBATIS | MERGE_MYBATIS_CONTEXT | MERGE_OPEN_MYBATIS;

        private static int clauseMergeFlags(final FragmentState state) {
            return (state.mayContinueIntoNextClause() ? MERGE_OPEN : 0) | (state.mayHaveMyBatisMarker ? MERGE_MYBATIS : 0)
                    | (state.mayHaveMyBatisContext ? MERGE_MYBATIS_CONTEXT : 0) | (state.mayHaveOpenMyBatisMarker ? MERGE_OPEN_MYBATIS : 0);
        }

        // A generated '?' separates successive prefixes. Without block comments, a checked
        // marker cannot change meaning unless a new marker opens or a previously open one closes.
        // Keep the full check for blocks whose interpretation can depend on a later delimiter.
        private static int checkMergedPlaceholderPrefix(final StringBuilder merged, final int checkedThrough) {
            if (checkedThrough == 0 || merged.indexOf("#{", checkedThrough) >= 0 || merged.indexOf("}", checkedThrough) >= 0
                    || merged.indexOf("/*", checkedThrough) >= 0) {
                AbstractQueryBuilder.checkNoUnterminatedBlockComment("SQL before placeholders", merged.toString());
                if (merged.indexOf("/*") >= 0) {
                    return 0;
                }
            }
            return merged.length();
        }

        /**
         * Appends a nonempty clause and carries the lexical state across the separator.
         * An earlier clause can leave a quote open that this one closes, exposing a line comment
         * that would swallow later clauses or pagination. In that case a line feed ends the comment.
         * Also replays placeholder boundaries when prior clauses carried a MyBatis marker or context
         * that can expose an unterminated block comment or ambiguous marker before a placeholder postfix closes it.
         *
         * @param merged the destination buffer accumulating the assembled statement
         * @param mergeFlags bitmask carrying open-region and prior MyBatis state across clauses
         * @param clause the clause to append, or {@code null} if never accessed
         * @return updated merge bitmask for subsequent clauses
         */
        private static int mergeClause(final StringBuilder merged, final int mergeFlags, final ClauseBuilder clause) {
            if (clause == null || clause.sb.isEmpty()) {
                return mergeFlags;
            }
            if (clause.sb == merged) {
                // The first clause already occupies the target. Its final quote and MyBatis state still affect the next clause.
                return clauseMergeFlags(clause);
            }
            if (!merged.isEmpty()) {
                merged.append(' ');
            }

            final FragmentState state = clause;
            int checkedThrough = 0;
            final int priorMyBatisBits = mergeFlags & MERGE_MYBATIS_MASK;
            final int combinedMyBatisBits = priorMyBatisBits | (clauseMergeFlags(state) & MERGE_MYBATIS_MASK);
            if ((mergeFlags & MERGE_OPEN) == 0) {
                // Even when no quote or comment is open at the end of merged, an earlier MyBatis marker (which
                // hasUnterminatedBlockComment reads as a '#' comment) or MyBatis context ($tag$, backtick, etc.) can
                // expose an unterminated block comment or ambiguous marker at a placeholder boundary before a postfix closes it.
                final boolean checkPriorMyBatisPlaceholders = state.boundaryCount > 0
                        && ((mergeFlags & MERGE_OPEN_MYBATIS) != 0 || (mergeFlags & MERGE_MYBATIS) != 0 && state.mayHaveOpenBlock
                                || (mergeFlags & MERGE_MYBATIS_CONTEXT) != 0 && state.mayHaveContextSensitiveMyBatisMarker);
                if (!checkPriorMyBatisPlaceholders) {
                    merged.append(clause.sb);
                    return (state.mayContinueIntoNextClause() ? MERGE_OPEN : 0) | combinedMyBatisBits;
                }

                int start = 0;
                for (int i = 0; i < state.boundaryCount; i++) {
                    if (state.boundaries[i] < 0) {
                        final int end = ~state.boundaries[i];
                        merged.append(clause.sb, start, end);
                        checkedThrough = checkMergedPlaceholderPrefix(merged, checkedThrough);
                        start = end;
                    }
                }
                merged.append(clause.sb, start, clause.sb.length());
                return (state.mayContinueIntoNextClause() ? MERGE_OPEN : 0) | combinedMyBatisBits;
            }

            // The previous clause left a quote or comment open. Replay only ambiguous boundaries.
            // Checking just the final character of the clause is too late if several fragments follow.
            int start = 0;
            int nextRescan = 0;
            byte commentScanShift = 0;
            byte previousQuotedMarker = 0;
            int checkBlocks = -1; // lazily resolved only if this clause records placeholder boundaries
            for (int i = 0; i < state.boundaryCount; i++) {
                final boolean placeholders = state.boundaries[i] < 0;
                final int end = placeholders ? ~state.boundaries[i] : state.boundaries[i];
                merged.append(clause.sb, start, end);
                if (placeholders) {
                    previousQuotedMarker = 0;
                    if (checkBlocks < 0) {
                        checkBlocks = state.mayHaveOpenBlock || state.mayHaveOpenMyBatisMarker || state.mayHaveMyBatisMarker
                                || state.mayHaveContextSensitiveMyBatisMarker || priorMyBatisBits != 0
                                || !QueryUtil.hasIndependentBlockClosers(merged, merged.indexOf("/*")) || merged.indexOf("#{") >= 0 ? 1 : 0;
                    }
                    if (checkBlocks == 1) {
                        checkedThrough = checkMergedPlaceholderPrefix(merged, checkedThrough);
                    }
                    start = end;
                    continue;
                }

                // Comma-separated clauses (FROM, GROUP BY, ORDER BY) separate fragments with ", ", so boundaries
                // after the first begin at ',' followed by ' ' rather than directly at ' '.
                final int markerStart = start == 0 || clause.sb.charAt(start) == ' ' ? start
                        : clause.sb.charAt(start) == ',' && start + 1 < end && clause.sb.charAt(start + 1) == ' ' ? start + 1 : -1;
                final byte quotedMarker = markerStart >= 0 ? quotedCommentMarker(clause.sb, markerStart, end) : 0;
                final boolean skipCommentScan = quotedMarker != 0 && quotedMarker == previousQuotedMarker;
                previousQuotedMarker = quotedMarker;
                // The whole-statement checks are spaced as in appendFragment (see EXACT_COMMENT_SCAN_LENGTH): a previous
                // clause that never closes under some reading would otherwise make every boundary re-read the statement.
                final boolean scan = !skipCommentScan && commentScanDue(merged.length(), commentScanShift);
                if (scan && merged.length() >= EXACT_COMMENT_SCAN_LENGTH) {
                    commentScanShift = nextCommentScanShift(merged.length());
                }
                final String prefix = scan ? merged.toString() : null;
                final boolean needsLineFeed = scan ? mayEndInsideLineComment(prefix) : !skipCommentScan;
                if (needsLineFeed) {
                    merged.append('\n');
                }

                // Once both prefixes are outside all quoted regions and comments, later boundaries have
                // exactly the meaning they had when the clause was built. Reuse that work. If the state
                // remains ambiguous, space the extra probes geometrically, just as appendFragment does.
                if (!state.spansFragments && i + 1 < state.boundaryCount && merged.length() >= nextRescan) {
                    if (closedUnderAllReadings(prefix == null || needsLineFeed ? merged.toString() : prefix)) {
                        // Still check any remaining placeholder boundaries if prior MyBatis state can trigger them.
                        int tailStart = end;
                        if (priorMyBatisBits != 0) {
                            for (int j = i + 1; j < state.boundaryCount; j++) {
                                if (state.boundaries[j] < 0) {
                                    final int pEnd = ~state.boundaries[j];
                                    merged.append(clause.sb, tailStart, pEnd);
                                    checkedThrough = checkMergedPlaceholderPrefix(merged, checkedThrough);
                                    tailStart = pEnd;
                                }
                            }
                        }
                        merged.append(clause.sb, tailStart, clause.sb.length());
                        return (state.mayContinueIntoNextClause() ? MERGE_OPEN : 0) | combinedMyBatisBits;
                    }

                    nextRescan = merged.length() > Integer.MAX_VALUE / 2 ? Integer.MAX_VALUE : 2 * merged.length();
                }

                start = end;
            }

            merged.append(clause.sb, start, clause.sb.length());
            final boolean stillOpen = (scanFragmentFlags(clause.sb, (char) 0) & FLAG_REGION_TERMINATOR_MASK) == 0 || mayEndInsideOpenRegion(merged.toString());
            return (stillOpen ? MERGE_OPEN : 0) | combinedMyBatisBits;
        }

        /**
         * Records a raw trailing fragment appended by an {@link #append(String)}-style method, which {@link #build()}
         * renders after typed pagination, in relative invocation order (see {@link #mergeRawParts}).
         * Callers must already have checked {@link #checkNotBuilt()}.
         *
         * @param rawClause the non-blank text to append verbatim
         */
        private void addRawPart(final String rawClause) {
            if (moreParts == null) {
                moreParts = new ArrayList<>(4);
            }

            moreParts.add(rawClause);
        }

        /**
         * Records a {@code UNION}/{@code UNION ALL}/{@code INTERSECT}/{@code EXCEPT}/{@code MINUS} operation, which
         * {@link #build()} renders before the final {@code ORDER BY} and pagination clauses regardless of invocation order
         * (see {@link #mergeSetOperations}). Callers must already have checked {@link #checkNotBuilt()}.
         *
         * @param keyword the operator keyword with a leading and a trailing space, e.g. {@code " UNION "}
         * @param query the non-blank query to append verbatim
         */
        private void addSetOperation(final String keyword, final String query) {
            if (setOperations == null) {
                setOperations = new ArrayList<>(4);
            }

            setOperations.add(keyword);
            setOperations.add(query);
        }

        /**
         * Appends the recorded set operations to {@code merged}, each query verbatim through
         * {@link #appendFragment(StringBuilder, FragmentState, String)} with the lexical state of the statement before it,
         * so that a query closing a quote an earlier clause or set operation left open gets its exposed line comment
         * terminated before the next set operation. An empty statement drops the first operator's leading space.
         *
         * @param merged the statement merged so far
         * @param mergeFlags bitmask carrying open-region and prior MyBatis state across clauses
         * @return the flags for {@code merged} after the set operations
         */
        private int mergeSetOperations(final StringBuilder merged, final int mergeFlags) {
            final FragmentState state = new FragmentState();
            state.mayEndInsideOpenRegion = (mergeFlags & MERGE_OPEN) != 0;

            for (int i = 0, size = setOperations.size(); i < size; i += 2) {
                final String keyword = setOperations.get(i);
                merged.append(keyword, merged.isEmpty() ? 1 : 0, keyword.length());
                appendFragment(merged, state, setOperations.get(i + 1));
            }

            return (mergeFlags & MERGE_MYBATIS_MASK) | clauseMergeFlags(state);
        }

        /**
         * Appends the recorded raw trailing fragments to {@code merged}, each verbatim through
         * {@link #appendFragment(StringBuilder, FragmentState, String)} with the lexical state of the statement before it
         * (see {@link #mergeSetOperations}). A single separating space is inserted before a fragment only when it does not
         * already begin with one and, for a later fragment, the text before it does not already end with one. The first
         * fragment always gets one in a non-empty statement, since it normally follows a clause that does not end with a
         * space (a caller-supplied fragment such as {@code from().append("t ")} can, in which case the merged SQL contains
         * a doubled space); in an empty statement it gets none, and its own leading space is dropped.
         *
         * @param merged the statement merged so far
         * @param mayBeOpen whether {@code merged} may end inside an open region
         */
        private void mergeRawParts(final StringBuilder merged, final boolean mayBeOpen) {
            final FragmentState state = new FragmentState();
            state.mayEndInsideOpenRegion = mayBeOpen;

            for (int i = 0, size = moreParts.size(); i < size; i++) {
                String rawClause = moreParts.get(i);

                if (rawClause.charAt(0) != ' ') {
                    if (i == 0 ? !merged.isEmpty() : merged.charAt(merged.length() - 1) != ' ') {
                        merged.append(' ');
                    }
                } else if (merged.isEmpty()) {
                    rawClause = rawClause.substring(1);
                }

                appendFragment(merged, state, rawClause);
            }
        }

        private static long totalLength(final List<String> parts) {
            long length = 0;

            if (parts != null) {
                for (String part : parts) {
                    length += part.length() + 1L; // the part and a separating space or terminating line feed
                }
            }

            return length;
        }

        /**
         * Verifies this builder is still open, throwing if {@link #build()} has already run.
         * {@code build()} sets {@link #built} before assembling and releases all clause buffers in its
         * {@code finally} block, so post-build calls always fail cleanly.
         *
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@code build()}
         */
        private void checkNotBuilt() {
            if (built) {
                throw new IllegalStateException("This Builder has already been closed after build() was called");
            }
        }

        /**
         * Reserves a conservative final size for merges needing more than one ordinary buffer growth.
         * Separator slack is bounded; the long sum avoids overflow without temporary pagination text.
         */
        private void reserveBuildCapacity(final StringBuilder target) {
            long length = selectClause == null ? 0 : selectClause.sb.length();
            length += mergedClauseLength(fromClause);
            length += mergedClauseLength(whereClause);
            length += mergedClauseLength(groupByClause);
            length += mergedClauseLength(havingClause);
            length += mergedClauseLength(orderByClause);
            length += totalLength(setOperations);
            length += totalLength(moreParts);

            if (limitCount >= 0) {
                length += 7 + decimalLength(limitCount); // " LIMIT " + digits
            }
            if (plainOffset > 0) {
                length += 8 + decimalLength(plainOffset); // " OFFSET " + digits
            }
            if (rowsOffset >= 0) {
                length += 13 + decimalLength(rowsOffset); // " OFFSET " + digits + " ROWS"
            }
            if (fetchCount >= 0) {
                length += (fetchFirst ? 23 : 22) + decimalLength(fetchCount);
            }

            // A single ordinary growth is already sufficient for small merges. Leave it to append,
            // avoiding a premature growth when a separator in the upper bound is not actually needed.
            if (length > 2L * target.capacity() + 2 && length <= Integer.MAX_VALUE) {
                target.ensureCapacity((int) length);
            }
        }

        private static int decimalLength(final int value) {
            int length = 1;
            for (int remaining = value; remaining >= 10; remaining /= 10) {
                length++;
            }
            return length;
        }

        private static long mergedClauseLength(final ClauseBuilder clause) {
            return clause == null || clause.sb.isEmpty() ? 0 : (long) clause.sb.length() + 1;
        }

        // A partial query can use its first clause directly, even when that clause is a large standalone WHERE.
        // ORDER BY follows set operations, so it can only supply the initial buffer when there are none.
        private ClauseBuilder initialClause() {
            if (selectClause != null) {
                return selectClause;
            }
            if (mergedClauseLength(fromClause) > 0) {
                return fromClause;
            }
            if (mergedClauseLength(whereClause) > 0) {
                return whereClause;
            }
            if (mergedClauseLength(groupByClause) > 0) {
                return groupByClause;
            }
            if (mergedClauseLength(havingClause) > 0) {
                return havingClause;
            }
            return setOperations == null ? orderByClause : null;
        }

        /**
         * Builds the final SQL string from all the components and releases resources.
         * Call this method to obtain the SQL and return reusable buffers to the bounded pool.
         * The pool holds no references to live builders or their buffers.
         * After calling {@code build()}, this builder is closed and must not be reused: any subsequent
         * call to a builder method (including {@code build()} itself) throws {@link IllegalStateException}.
         *
         * <p>The method combines the primary clauses, set operations, the final {@code ORDER BY},
         * typed pagination, and raw trailing fragments in SQL grammar order and returns the complete statement.
         * When an earlier clause changes how the next one is quoted, the builder rechecks internal
         * fragment boundaries as well as clause ends. A line feed terminates a trailing line comment
         * before the next fragment, set operation or clause.
         * Internal {@link StringBuilder} objects are released so that retained clause handles do not
         * pin them. A standalone clause is returned directly from its own buffer after the same final
         * marker and comment checks as a complete statement.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Builder builder = DynamicQuery.builder();
         * builder.select().append("*");
         * builder.from().append("users");
         * builder.where().append("active = true");
         * String sql = builder.build();
         * // Returns: "SELECT * FROM users WHERE active = true"
         * }</pre>
         *
         * @return the assembled SQL text; an empty builder returns an empty string, and partial
         *         clause builders return their fragments without checking statement completeness
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@code build()}
         * @throws IllegalArgumentException if combining the fragments exposes an unterminated block comment, or forms a MyBatis
         *         marker whose body holds a quote, comment or escape character (see the class documentation)
         */
        public String build() {
            StringBuilder borrowedMergeBuffer = null;
            try {
                checkNotBuilt();
                built = true;

                final ClauseBuilder first = initialClause();
                if (first == null) {
                    if (setOperations == null && moreParts == null && paginationSyntax == PaginationSyntax.NONE) {
                        return "";
                    }
                    borrowedMergeBuffer = QueryUtil.borrowSqlBuffer();
                }

                final StringBuilder target = first == null ? borrowedMergeBuffer : first.sb;
                int mergeFlags = selectClause != null ? clauseMergeFlags(selectClause) : 0;

                reserveBuildCapacity(target);

                // A quote, block comment, or MyBatis context may span clauses, including an intervening set operation.
                mergeFlags = mergeClause(target, mergeFlags, fromClause);
                mergeFlags = mergeClause(target, mergeFlags, whereClause);
                mergeFlags = mergeClause(target, mergeFlags, groupByClause);
                mergeFlags = mergeClause(target, mergeFlags, havingClause);

                if (setOperations != null) {
                    mergeFlags = mergeSetOperations(target, mergeFlags);
                }

                mergeFlags = mergeClause(target, mergeFlags, orderByClause);

                // Typed pagination holds no quote or comment delimiter, so the state carries over to the raw parts.
                appendPagination(target);

                if (moreParts != null) {
                    mergeRawParts(target, (mergeFlags & MERGE_OPEN) != 0);
                }

                final String sql = target.toString();

                // A quote in one clause can close a quote in another, exposing a previously quoted "/*".
                // Reuse the final String for the final check spanning all clauses and set operations.
                // A marker can also form across fragments ("a = #{b,x=" then "'} AND c = 1 -- '").
                if (!sql.isEmpty()) {
                    if (QueryUtil.hasAmbiguousMyBatisMarker(sql)) {
                        throw new IllegalArgumentException(QueryUtil.ambiguousMyBatisMarkerMessage("The assembled SQL", sql));
                    }
                    if (QueryUtil.hasUnterminatedBlockCommentAfterMarkerCheck(sql, true)) {
                        throw new IllegalArgumentException("The assembled SQL contains an unterminated block comment");
                    }
                }

                if (logger.isDebugEnabled()) {
                    logger.debug("Built dynamic SQL metadata. Length: {}", sql.length());
                }

                return sql;
            } finally {
                if (fromClause != null) {
                    fromClause.close();
                    fromClause = null;
                }

                if (whereClause != null) {
                    final StringBuilder buffer = whereClause.sb;
                    whereClause.close();
                    whereClause = null;
                    QueryUtil.recycleSqlBuffer(buffer);
                }

                if (groupByClause != null) {
                    groupByClause.close();
                    groupByClause = null;
                }

                if (havingClause != null) {
                    havingClause.close();
                    havingClause = null;
                }

                if (orderByClause != null) {
                    orderByClause.close();
                    orderByClause = null;
                }

                setOperations = null;
                moreParts = null;

                if (selectClause != null) {
                    final StringBuilder buffer = selectClause.sb;
                    selectClause.close();
                    selectClause = null;
                    QueryUtil.recycleSqlBuffer(buffer);
                }

                if (borrowedMergeBuffer != null) {
                    QueryUtil.recycleSqlBuffer(borrowedMergeBuffer);
                }
            }
        }
    }

    /**
     * Base class for the typed clause builders ({@link SelectClause}, {@link FromClause},
     * {@link WhereClause}, {@link GroupByClause}, {@link HavingClause}, and {@link OrderByClause}).
     * Holds the shared clause buffer until the owning {@link Builder#build()} completes. Each clause
     * stores its lexical state directly to avoid allocating a second object for every clause.
     */
    static abstract class ClauseBuilder extends FragmentState {
        /** The buffer holding this clause's SQL fragments; released (cleared to {@code null}) by {@link #close()}. */
        StringBuilder sb;

        /**
         * Creates a new clause builder wrapping the given buffer.
         *
         * @param sb the buffer holding this clause's SQL fragments
         */
        ClauseBuilder(final StringBuilder sb) {
            this.sb = sb;
            trackBoundaries = !(this instanceof SelectClause);
        }

        /**
         * Verifies this clause builder is still open, throwing if it has already been closed.
         *
         * @throws IllegalStateException if this clause builder has already been closed by
         *         {@link Builder#build()} (via {@link #close()})
         */
        final void assertNotClosed() {
            if (sb == null) {
                throw new IllegalStateException("Clause builder has already been closed by build()");
            }
        }

        final String[] snapshotFragments(final Collection<String> values, final String argName, final String elementName) {
            assertNotClosed();
            final String[] snapshot = copyAndCheckSqlFragments(values, argName, elementName);
            // An input collection can call build() from toArray() or iterator() and release this buffer.
            assertNotClosed();
            return snapshot;
        }

        final void appendSimple(final String keyword, final String separator, final String value, final String argName) {
            assertNotClosed();
            checkSqlFragment(value, argName);
            startClauseFragment(sb, keyword, separator);
            appendFragment(sb, this, value);
        }

        final void appendConditional(final String keyword, final String separator, final boolean b, final String textToAppend, final String argName) {
            assertNotClosed();
            if (b) {
                checkSqlFragment(textToAppend, argName);
                startClauseFragment(sb, keyword, separator);
                appendFragment(sb, this, textToAppend);
            }
        }

        final void appendConditionalOrElse(final String keyword, final String separator, final boolean b, final String whenTrue, final String trueArgName,
                final String whenFalse, final String falseArgName) {
            assertNotClosed();
            checkSqlFragments(whenTrue, trueArgName, whenFalse, falseArgName);
            startClauseFragment(sb, keyword, separator);
            appendFragment(sb, this, b ? whenTrue : whenFalse);
        }

        final void appendColumns(final String keyword, final Collection<String> values) {
            final String[] snapshot = snapshotFragments(values, "columns", "Element in columns");
            if (snapshot.length == 0) {
                return;
            }
            startClauseFragment(sb, keyword, ", ");
            appendFragments(sb, this, snapshot);
        }

        final void appendPlaceholderSequence(final String clauseName, final int placeholderCount) {
            checkPlaceholderRequest(clauseName, placeholderCount);
            if (placeholderCount > 0) {
                if ((mayEndInsideOpenRegion || mayHaveMyBatisMarker) && mayHaveOpenBlock || mayHaveOpenMyBatisMarker
                        || (spansFragments || mayEndInsideOpenRegion || mayHaveMyBatisContext) && pendingMarkerCheck) {
                    AbstractQueryBuilder.checkNoUnterminatedBlockComment("SQL before placeholders", sb.toString());
                }
                sb.ensureCapacity(QueryUtil.checkPlaceholderLength(placeholderCount, sb.length()));
                recordPlaceholders(sb.length());
                QueryUtil.appendPlaceholders(sb, placeholderCount);
            }
        }

        final void appendFramedPlaceholders(final String clauseName, final int placeholderCount, final String prefix, final String postfix) {
            checkPlaceholderRequest(clauseName, placeholderCount);
            N.checkArgNotNull(prefix, cs.prefix);
            N.checkArgNotNull(postfix, cs.postfix);

            if (placeholderCount > 0) {
                AbstractQueryBuilder.checkNoUnterminatedBlockComment(cs.prefix, prefix);
                AbstractQueryBuilder.checkNoUnterminatedBlockComment(cs.postfix, postfix);

                // A prefix may join with the previous character into a block-comment ("/*") or line-comment
                // ("--", "//") opener, finish a quote from earlier fragments, or continue the preceding token,
                // exposing an unterminated block comment. Check before appending anything, even if postfix closes it.
                final char before = sb.charAt(sb.length() - 1);
                final boolean prefixHasBlockOpener = !QueryUtil.hasIndependentBlockClosers(prefix, prefix.indexOf("/*"));
                final boolean hasAnyBlockOpener = mayHaveOpenBlock || prefixHasBlockOpener;
                final boolean joinedOpener = before == '/' && prefix.startsWith("*")
                        || hasAnyBlockOpener && (before == '-' && prefix.startsWith("-") || before == '/' && prefix.startsWith("/"));
                final boolean exposedOpener = (mayEndInsideOpenRegion || mayHaveMyBatisMarker) && hasAnyBlockOpener
                        || prefixHasBlockOpener && mayContinuePrecedingToken(sb, sb.length(), prefix);
                // Also detect cross-fragment MyBatis #{...} markers (including markers completed in earlier fragments,
                // context-dependent markers after an open/closed delimiter such as $tag$, backtick, or glued "]]"/"--"/"//",
                // or escaped '\#{' / split '#{' across prefix).
                final boolean prefixHasMyBatis = prefix.contains("#{");
                final boolean completesMyBatisMarker = mayHaveOpenMyBatisMarker || before == '\\' && prefix.startsWith("#{")
                        || before == '#' && prefix.startsWith("{")
                        || (spansFragments || mayEndInsideOpenRegion || mayHaveMyBatisContext) && (pendingMarkerCheck || prefixHasMyBatis)
                        || prefixHasMyBatis && (before == '-' && prefix.startsWith("-") || before == '/' && prefix.startsWith("/")
                                || mayContinuePrecedingToken(sb, sb.length(), prefix));
                if (joinedOpener || exposedOpener || completesMyBatisMarker) {
                    final String joined = sb.toString() + prefix;

                    if (QueryUtil.hasUnterminatedBlockComment(joined)) {
                        // The block-comment check also answers true for a MyBatis marker the prefix completes; name that cause.
                        throw new IllegalArgumentException(QueryUtil.hasAmbiguousMyBatisMarker(joined)
                                ? QueryUtil.ambiguousMyBatisMarkerMessage(
                                        prefix.isEmpty() ? "SQL before placeholders" : "SQL ending with the placeholder prefix", joined)
                                : prefix.isEmpty() ? "SQL before placeholders must not contain an unterminated block comment"
                                        : "The placeholder prefix opens an unterminated block comment");
                    }
                }

                // Validate before appending the prefix, so a rejected count leaves the clause usable.
                // Reserve a possible line feed after each fragment that could end in a line comment.
                final long surroundingLength = sb.length() + framedLength(prefix) + framedLength(postfix);
                sb.ensureCapacity(QueryUtil.checkPlaceholderLength(placeholderCount, surroundingLength));
                appendFragment(sb, this, prefix);
                recordPlaceholders(sb.length());
                QueryUtil.appendPlaceholders(sb, placeholderCount);
                appendFragment(sb, this, postfix);
            }
        }

        private static long framedLength(final String fragment) {
            return fragment.length() + (fragment.indexOf('-') >= 0 || fragment.indexOf('#') >= 0 || fragment.indexOf('/') >= 0 ? 1L : 0L);
        }

        /**
         * Checks the clause state before validating the requested number of placeholders.
         *
         * @param clauseName the clause keyword used in the error message (e.g. {@code "WHERE"} or {@code "HAVING"})
         * @param placeholderCount the number of placeholders requested
         * @throws IllegalArgumentException if {@code placeholderCount} is negative
         * @throws IllegalStateException if this clause is closed or has not been initialized by a prior call that
         *         actually appended a condition (e.g. {@code append(...)}, {@code and(...)}, or {@code or(...)})
         */
        private void checkPlaceholderRequest(final String clauseName, final int placeholderCount) {
            assertNotClosed();
            if (sb.isEmpty()) {
                throw new IllegalStateException(
                        clauseName + " clause must be initialized by append(...), and(...), or or(...) before placeholders can be appended");
            }
            N.checkArgNotNegative(placeholderCount, cs.placeholderCount);
        }

        /**
         * Closes this clause builder and releases its buffer.
         * Idempotent: subsequent calls have no effect. After closing, any append operation
         * throws {@link IllegalStateException}.
         */
        final void close() {
            // Retained clause handles must not pin the buffer or the offsets of a large projection after build().
            sb = null;
            clearBoundaries();
        }
    }

    /**
     * Builder class for constructing the {@code SELECT} clause of a SQL query.
     * Provides methods to add columns with optional aliases and conditional inclusion.
     *
     * <p>This class is not meant to be instantiated directly. Use {@link Builder#select()}
     * to get an instance.</p>
     *
     * <h2>Example usage:</h2>
     * <pre>{@code
     * builder.select()
     *     .append("id")
     *     .append("first_name", "fname")
     *     .append(Arrays.asList("email", "phone"))
     *     .appendIf(includeAge, "age");
     * }</pre>
     *
     * <p>Once the owning {@link Builder#build()} completes, this clause is closed: its internal buffer is
     * released and any subsequent operation on it throws {@link IllegalStateException}.</p>
     */
    public static final class SelectClause extends ClauseBuilder {

        /**
         * Creates a new {@code SelectClause} wrapping the given buffer.
         * For internal use by {@link Builder}; obtain an instance via {@link Builder#select()} instead.
         *
         * @param sb the buffer holding this clause's SQL fragments
         */
        SelectClause(final StringBuilder sb) {
            super(sb);
        }

        /**
         * Appends a single column to the {@code SELECT} clause.
         * Automatically adds "SELECT " prefix on first call and comma separators for subsequent columns.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * select.append("user_id").append("username");
         * // Generates: SELECT user_id, username
         * }</pre>
         *
         * @param column the column name to select (must not be {@code null}, empty, or blank)
         * @return this {@link SelectClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code column} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public SelectClause append(final String column) {
            appendSimple("SELECT ", ", ", column, "column");

            return this;
        }

        /**
         * Appends a column with an alias to the {@code SELECT} clause.
         * Generates: {@code column AS alias}
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * select.append("first_name", "fname").append("last_name", "lname");
         * // Generates: SELECT first_name AS fname, last_name AS lname
         * }</pre>
         *
         * @param column the column name to select (must not be {@code null}, empty, or blank)
         * @param alias the alias for the column (must not be {@code null}, empty, or blank)
         * @return this {@link SelectClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code column} or {@code alias} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public SelectClause append(final String column, final String alias) {
            assertNotClosed();
            checkSqlFragments(column, "column", alias, "alias");

            startClauseFragment(sb, "SELECT ", ", ");

            appendFragment(sb, this, column).append(" AS ");
            appendFragment(sb, this, alias);

            return this;
        }

        /**
         * Appends multiple columns to the {@code SELECT} clause.
         * Columns are separated by commas. If the collection is {@code null} or empty, this method does nothing.
         * Validation and rendering use a single snapshot. An empty snapshot adds no columns, even if the collection grows later.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * select.append(Arrays.asList("id", "name", "email"));
         * // Generates: SELECT id, name, email
         * }</pre>
         *
         * @param columns collection of column names to select (may be {@code null} or empty;
         *                individual elements must not be {@code null}, empty, or blank)
         * @return this {@link SelectClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if any captured element is not a string, is null, empty or blank,
         *                                  or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public SelectClause append(final Collection<String> columns) {
            appendColumns("SELECT ", columns);

            return this;
        }

        /**
         * Appends multiple columns with their aliases to the {@code SELECT} clause.
         * Each entry in the map represents a column-alias pair. If the map is {@code null} or empty, this method does nothing.
         * Columns are emitted in the map's iteration order, so use a {@link java.util.LinkedHashMap}
         * if a stable column order matters.
         * Validation and rendering use a single snapshot; an empty snapshot adds no columns, even if the map reports a nonzero size or grows later.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Map<String, String> cols = new LinkedHashMap<>();
         * cols.put("first_name", "fname");
         * cols.put("last_name", "lname");
         * select.append(cols);
         * // Generates: SELECT first_name AS fname, last_name AS lname
         * }</pre>
         *
         * @param columnAliases map where keys are column names and values are aliases (may be {@code null} or empty;
         *        individual keys and values must not be {@code null}, empty, or blank)
         * @return this {@link SelectClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code entrySet()} yields a {@code null} entry, or any
         *                                  snapshotted key or value is not a string (a raw {@code Map}), is {@code null}, empty, blank, or
         *                                  contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public SelectClause append(final Map<String, String> columnAliases) {
            assertNotClosed();
            final List<String> columnAliasesSnapshot = copyAndCheckColumnAliases(columnAliases);
            assertNotClosed();
            if (columnAliasesSnapshot.isEmpty()) {
                return this;
            }

            startClauseFragment(sb, "SELECT ", ", ");

            appendFragmentPairs(sb, this, columnAliasesSnapshot, " AS ");

            return this;
        }

        /**
         * Conditionally appends a string to the {@code SELECT} clause based on a boolean condition.
         * The string is only appended if the condition is true.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * select.appendIf(includeSalary, "salary")
         *       .appendIf(includeBonus, "bonus");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppend the string to append if condition is true (must not be {@code null}, empty, or blank when {@code b} is {@code true})
         * @return this {@link SelectClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public SelectClause appendIf(final boolean b, final String textToAppend) {
            appendConditional("SELECT ", ", ", b, textToAppend, "textToAppend");

            return this;
        }

        /**
         * Appends one of two strings to the {@code SELECT} clause based on a boolean condition.
         * Always appends something, choosing between two options based on the condition.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * select.appendIfOrElse(showFullName,
         *                      "first_name || ' ' || last_name AS full_name",
         *                      "first_name");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppendWhenTrue the string to append if condition is true (must not be {@code null}, empty, or blank)
         * @param textToAppendWhenFalse the string to append if condition is false (must not be {@code null}, empty, or blank)
         * @return this {@link SelectClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public SelectClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            appendConditionalOrElse("SELECT ", ", ", b, textToAppendWhenTrue, "textToAppendWhenTrue", textToAppendWhenFalse, "textToAppendWhenFalse");

            return this;
        }
    }

    /**
     * Builder class for constructing the {@code FROM} clause of a SQL query.
     * Supports adding tables, aliases, and various types of joins.
     *
     * <p>This class is not meant to be instantiated directly. Use {@link Builder#from()}
     * to get an instance.</p>
     *
     * <h2>Example usage:</h2>
     * <pre>{@code
     * builder.from()
     *     .append("users", "u")
     *     .leftJoin("orders o", "u.id = o.user_id")
     *     .innerJoin("products p", "o.product_id = p.id");
     * }</pre>
     *
     * <p>A table, alias or join fragment that opens a {@code /*} block comment without closing it or contains an ambiguous
     * MyBatis <code>#{...}</code> marker is rejected with {@link IllegalArgumentException}, as is one that combines with
     * earlier {@code FROM} fragments to leave a block comment unclosed ({@code append("t 'a")} then {@code join("u 'b /*'", "1 = 1")})
     * or form an ambiguous MyBatis <code>#{...}</code> marker; a rejected call leaves the clause unchanged.</p>
     *
     * <p>Once the owning {@link Builder#build()} completes, this clause is closed: its internal buffer is
     * released and any subsequent operation on it throws {@link IllegalStateException}.</p>
     */
    public static final class FromClause extends ClauseBuilder {

        /**
         * Creates a new {@code FromClause} wrapping the given buffer.
         * For internal use by {@link Builder}; obtain an instance via {@link Builder#from()} instead.
         *
         * @param sb the buffer holding this clause's SQL fragments
         */
        FromClause(final StringBuilder sb) {
            super(sb);
        }

        /**
         * Appends a table to the {@code FROM} clause.
         * Multiple tables are separated by commas (creating a cross join).
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("users").append("departments");
         * // Generates: FROM users, departments
         * }</pre>
         *
         * @param table the table name to add (must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code table} is {@code null}, empty, or blank, or contains (or forms with
         *         earlier {@code FROM} fragments) an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause append(final String table) {
            assertNotClosed();
            checkSqlFragment(table, "table");

            return appendParts(null, table, null, null);
        }

        /**
         * Appends a table with an alias to the {@code FROM} clause.
         * The alias can be used to reference the table in other clauses. The table must stand on its own
         * before the alias is appended. A comment-only table or a dangling qualifier can otherwise make
         * the alias name the table. Mixed digit-led aliases such as MySQL's {@code 1st_team} are accepted,
         * but numeric literals are rejected. For a database-specific name such as a SQL Server {@code #temp} table,
         * pass the complete table reference and alias together to {@link #append(String)}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("users", "u").append("orders", "o");
         * // Generates: FROM users u, orders o
         * }</pre>
         *
         * @param table the table name to add (must not be {@code null}, empty, or blank)
         * @param alias the alias for the table (must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code table} or {@code alias} is {@code null}, empty, or blank, or contains
         *         an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker, consists only of comments, lacks an identifier with or without
         *         an optional {@code AS}, repeats the optional {@code AS} in the alias, has an empty or unterminated
         *         quoted alias, or ends with an incomplete qualifier
         */
        public FromClause append(final String table, final String alias) {
            assertNotClosed();
            checkSqlFragments(table, "table", alias, "alias");
            AbstractQueryBuilder.checkCompleteTablePart(table, false);
            AbstractQueryBuilder.checkCompleteTablePart(alias, true);

            return appendParts(null, table, " ", alias);
        }

        /**
         * Appends multiple tables to the {@code FROM} clause.
         * Tables are separated by commas (creating a cross join). If the collection is {@code null} or empty, this method does nothing.
         * Validation and rendering use a single snapshot. An empty snapshot adds no fragments, even if the collection grows later.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append(Arrays.asList("users", "departments"));
         * // Generates: FROM users, departments
         * }</pre>
         *
         * @param tables collection of table names to add (may be {@code null} or empty;
         *               individual elements must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if any captured element is not a string, is null, empty or blank,
         *                                  or contains (or forms with earlier {@code FROM} fragments) an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause append(final Collection<String> tables) {
            final String[] tablesSnapshot = snapshotFragments(tables, "tables", "Element in tables");
            if (tablesSnapshot.length == 0) {
                return this;
            }

            final int mark = sb.length();
            final long stateSnapshot = snapshot();
            startClauseFragment(sb, "FROM ", ", ");
            appendFragments(sb, this, tablesSnapshot);
            checkComposedNoUnterminatedBlockComment(mark, stateSnapshot);

            return this;
        }

        /**
         * Adds a {@code JOIN} clause (implicit {@code INNER JOIN}) with the specified table and join condition.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("users u").join("orders o", "u.id = o.user_id");
         * // Generates: FROM users u JOIN orders o ON u.id = o.user_id
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @param expr the join condition (must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} or {@code expr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an
         *         unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause join(final String joinExpr, final String expr) {
            return appendJoinWithOn(" JOIN ", joinExpr, expr);
        }

        /**
         * Adds an {@code INNER JOIN} clause with the specified table and join condition.
         * Returns only rows that have matching values in both tables.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("users u").innerJoin("orders o", "u.id = o.user_id");
         * // Generates: FROM users u INNER JOIN orders o ON u.id = o.user_id
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @param expr the join condition (must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} or {@code expr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an
         *         unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause innerJoin(final String joinExpr, final String expr) {
            return appendJoinWithOn(" INNER JOIN ", joinExpr, expr);
        }

        /**
         * Adds a {@code LEFT JOIN} clause with the specified table and join condition.
         * Returns all rows from the left table and matched rows from the right table.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("users u").leftJoin("orders o", "u.id = o.user_id");
         * // Generates: FROM users u LEFT JOIN orders o ON u.id = o.user_id
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @param expr the join condition (must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} or {@code expr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an
         *         unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause leftJoin(final String joinExpr, final String expr) {
            return appendJoinWithOn(" LEFT JOIN ", joinExpr, expr);
        }

        /**
         * Adds a {@code RIGHT JOIN} clause with the specified table and join condition.
         * Returns all rows from the right table and matched rows from the left table.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("orders o").rightJoin("users u", "o.user_id = u.id");
         * // Generates: FROM orders o RIGHT JOIN users u ON o.user_id = u.id
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @param expr the join condition (must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} or {@code expr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an
         *         unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause rightJoin(final String joinExpr, final String expr) {
            return appendJoinWithOn(" RIGHT JOIN ", joinExpr, expr);
        }

        /**
         * Adds a {@code FULL JOIN} clause with the specified table and join condition.
         * Returns all rows from both tables, with {@code NULL}s on either side where there
         * is no matching row in the other table.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("employees e").fullJoin("departments d", "e.dept_id = d.id");
         * // Generates: FROM employees e FULL JOIN departments d ON e.dept_id = d.id
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @param expr the join condition (must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} or {@code expr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an
         *         unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause fullJoin(final String joinExpr, final String expr) {
            return appendJoinWithOn(" FULL JOIN ", joinExpr, expr);
        }

        /**
         * Adds a {@code JOIN} clause (implicit {@code INNER JOIN}) with the specified table and no
         * separate connector step. Any required {@code ON}/{@code USING} connector must be included
         * in {@code joinExpr} itself; this overload may also be used for dialect-specific conditionless joins.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("users u").join("orders o USING (user_id)");
         * // Generates: FROM users u JOIN orders o USING (user_id)
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause join(final String joinExpr) {
            return appendSingleArgJoin(" JOIN ", joinExpr);
        }

        /**
         * Adds an {@code INNER JOIN} clause with the specified table and no separate connector step.
         * Any required {@code ON}/{@code USING} connector must be included in {@code joinExpr} itself;
         * this overload may also be used for dialect-specific conditionless joins.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("users u").innerJoin("orders o USING (user_id)");
         * // Generates: FROM users u INNER JOIN orders o USING (user_id)
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause innerJoin(final String joinExpr) {
            return appendSingleArgJoin(" INNER JOIN ", joinExpr);
        }

        /**
         * Adds a {@code LEFT JOIN} clause with the specified table and no separate connector step.
         * Any required {@code ON}/{@code USING} connector must be included in {@code joinExpr} itself;
         * this overload may also be used for dialect-specific conditionless joins.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("users u").leftJoin("orders o USING (user_id)");
         * // Generates: FROM users u LEFT JOIN orders o USING (user_id)
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause leftJoin(final String joinExpr) {
            return appendSingleArgJoin(" LEFT JOIN ", joinExpr);
        }

        /**
         * Adds a {@code RIGHT JOIN} clause with the specified table and no separate connector step.
         * Any required {@code ON}/{@code USING} connector must be included in {@code joinExpr} itself;
         * this overload may also be used for dialect-specific conditionless joins.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("orders o").rightJoin("users u USING (user_id)");
         * // Generates: FROM orders o RIGHT JOIN users u USING (user_id)
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause rightJoin(final String joinExpr) {
            return appendSingleArgJoin(" RIGHT JOIN ", joinExpr);
        }

        /**
         * Adds a {@code FULL JOIN} clause with the specified table and no separate connector step.
         * Any required {@code ON}/{@code USING} connector must be included in {@code joinExpr} itself;
         * this overload may also be used for dialect-specific conditionless joins.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("employees e").fullJoin("departments d USING (dept_id)");
         * // Generates: FROM employees e FULL JOIN departments d USING (dept_id)
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause fullJoin(final String joinExpr) {
            return appendSingleArgJoin(" FULL JOIN ", joinExpr);
        }

        /**
         * Adds a {@code CROSS JOIN} clause with the specified table. A cross join produces the
         * Cartesian product of the two tables and takes no {@code ON} condition.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("users u").crossJoin("colors c");
         * // Generates: FROM users u CROSS JOIN colors c
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause crossJoin(final String joinExpr) {
            return appendSingleArgJoin(" CROSS JOIN ", joinExpr);
        }

        /**
         * Adds a {@code NATURAL JOIN} clause with the specified table. A natural join matches rows on
         * all columns with the same name in both tables, so it takes no {@code ON} condition.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.append("users u").naturalJoin("user_profiles");
         * // Generates: FROM users u NATURAL JOIN user_profiles
         * }</pre>
         *
         * @param joinExpr the table or entity to join (can include alias; must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code FROM} clause has not been initialized by a prior call that actually appended a table
         *         (e.g. {@code append(...)}, {@code appendIf(...)} with a {@code true} condition, or {@code appendIfOrElse(...)})
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains (or forms with earlier {@code FROM} fragments) an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause naturalJoin(final String joinExpr) {
            return appendSingleArgJoin(" NATURAL JOIN ", joinExpr);
        }

        private FromClause appendJoinWithOn(final String joinKeyword, final String joinExpr, final String expr) {
            assertNotClosed();
            requireFromInitialized();
            checkSqlFragments(joinExpr, "joinExpr", expr, "expr");

            return appendParts(joinKeyword, joinExpr, " ON ", expr);
        }

        private FromClause appendSingleArgJoin(final String joinKeyword, final String joinExpr) {
            assertNotClosed();
            requireFromInitialized();
            checkSqlFragment(joinExpr, "joinExpr");

            return appendParts(joinKeyword, joinExpr, null, null);
        }

        /**
         * Appends {@code first}, and {@code between} and {@code second} if the latter is not {@code null}, after
         * {@code lead}. The caller has validated each fragment; a combination of them with the clause's earlier fragments
         * that forms an unterminated block comment is rejected here and leaves the clause unchanged.
         *
         * @param lead the join keyword, or {@code null} for the {@code FROM} keyword or the comma before a further table
         */
        private FromClause appendParts(final String lead, final String first, final String between, final String second) {
            final int mark = sb.length();
            final long stateSnapshot = snapshot();

            if (lead == null) {
                startClauseFragment(sb, "FROM ", ", ");
            } else {
                sb.append(lead);
            }

            appendFragment(sb, this, first);

            if (second != null) {
                sb.append(between);
                appendFragment(sb, this, second);
            }

            checkComposedNoUnterminatedBlockComment(mark, stateSnapshot);

            return this;
        }

        /**
         * Rolls back the buffer to {@code mark} and restores the lexical state to {@code stateSnapshot},
         * rejecting a composed {@code FROM} clause when adjacent fragments expose an unterminated {@code /*}
         * block comment or form an ambiguous MyBatis <code>#{...}</code> marker that neither fragment showed on its own.
         */
        private void checkComposedNoUnterminatedBlockComment(final int mark, final long stateSnapshot) {
            final boolean checkBlock = mayHaveOpenBlock && (mayEndInsideOpenRegion || mayHaveMyBatisMarker);
            // Also re-check when an unclosed MyBatis #{ marker is paired with a '}' in the newly appended text,
            // when a prior delimiter context ($tag$, backtick, bracket, etc.) interacts with a context-sensitive
            // #{...} marker, or when '\#{' / '#{' straddles the fragment boundary.
            final boolean checkMyBatis = mayHaveOpenMyBatisMarker && sb.indexOf("}", mark) >= 0
                    || (spansFragments || mayEndInsideOpenRegion || mayHaveMyBatisContext)
                            && (mayHaveContextSensitiveMyBatisMarker || sb.indexOf("#{", mark) >= 0)
                    || mark > 0
                            && (sb.charAt(mark - 1) == '\\' && sb.indexOf("#{", mark) == mark || sb.charAt(mark - 1) == '#' && sb.indexOf("{", mark) == mark);
            if (checkBlock || checkMyBatis) {
                final String composed = sb.toString();

                if (QueryUtil.hasUnterminatedBlockComment(composed)) {
                    // The block-comment check also answers true for a MyBatis marker the fragments form together; name that cause.
                    final String message = QueryUtil.hasAmbiguousMyBatisMarker(composed) ? QueryUtil.ambiguousMyBatisMarkerMessage("FROM clause", composed)
                            : "FROM clause must not contain an unterminated block comment";
                    sb.setLength(mark);
                    rollback(mark, stateSnapshot);
                    throw new IllegalArgumentException(message);
                }
            }
        }

        /**
         * Verifies the {@code FROM} clause already holds a first table before a join is appended,
         * throwing otherwise.
         *
         * @throws IllegalStateException if the {@code FROM} clause has not been initialized by a prior call
         *         that actually appended a table (e.g. {@code append(...)})
         */
        private void requireFromInitialized() {
            if (sb.isEmpty()) {
                throw new IllegalStateException("FROM clause must be initialized by append(...) before join operations");
            }
        }

        /**
         * Conditionally appends a string to the {@code FROM} clause based on a boolean condition.
         * The string is only appended if the condition is true.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.appendIf(includeArchive, "archived_users");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppend the string to append if condition is true (must not be {@code null}, empty, or blank when {@code b} is {@code true})
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank,
         *         or contains (or forms with earlier {@code FROM} fragments) an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public FromClause appendIf(final boolean b, final String textToAppend) {
            assertNotClosed();

            if (b) {
                checkSqlFragment(textToAppend, "textToAppend");
                appendParts(null, textToAppend, null, null);
            }

            return this;
        }

        /**
         * Appends one of two strings to the {@code FROM} clause based on a boolean condition.
         * Always appends something, choosing between two options based on the condition.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * from.appendIfOrElse(useArchive, "archived_users", "active_users");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppendWhenTrue the string to append if condition is true (must not be {@code null}, empty, or blank)
         * @param textToAppendWhenFalse the string to append if condition is false (must not be {@code null}, empty, or blank)
         * @return this {@link FromClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank,
         *         or contains (or forms with earlier {@code FROM} fragments) an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker (both are checked, whichever is appended)
         */
        public FromClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            assertNotClosed();
            checkSqlFragments(textToAppendWhenTrue, "textToAppendWhenTrue", textToAppendWhenFalse, "textToAppendWhenFalse");

            return appendParts(null, b ? textToAppendWhenTrue : textToAppendWhenFalse, null, null);
        }
    }

    /**
     * Builder class for constructing the {@code WHERE} clause of a SQL query.
     * Supports adding conditions with {@code AND}/{@code OR} operators and parameter placeholders.
     *
     * <p>Expressions are appended without parentheses. Mixing {@code and(...)} and {@code or(...)}
     * therefore follows SQL operator precedence rather than grouping earlier calls. Include explicit
     * parentheses in the supplied expressions when a different grouping is required.</p>
     *
     * <p>This class is not meant to be instantiated directly. Use {@link Builder#where()}
     * to get an instance.</p>
     *
     * <h2>Example usage:</h2>
     * <pre>{@code
     * builder.where()
     *     .append("status = ?")
     *     .and("age >= ?")
     *     .or("vip = true")
     *     .and("city IN ").appendPlaceholders(3, "(", ")");
     * // Generates: WHERE status = ? AND age >= ? OR vip = true AND city IN (?, ?, ?)
     * }</pre>
     *
     * <p>Once the owning {@link Builder#build()} completes, this clause is closed: its internal buffer is
     * released and any subsequent operation on it throws {@link IllegalStateException}.</p>
     */
    public static final class WhereClause extends ClauseBuilder {

        /**
         * Creates a new {@code WhereClause} wrapping the given buffer.
         * For internal use by {@link Builder}; obtain an instance via {@link Builder#where()} instead.
         *
         * @param sb the buffer holding this clause's SQL fragments
         */
        WhereClause(final StringBuilder sb) {
            super(sb);
        }

        /**
         * Appends a condition to the {@code WHERE} clause.
         * Automatically adds "WHERE " prefix on first call.
         *
         * <p>Unlike {@link #and(String)}/{@link #or(String)}, this method does <em>not</em> insert a logical
         * connective — the caller must include any required {@code AND}/{@code OR} in the argument.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * where.append("active = true").append("AND deleted = false");
         * // Generates: WHERE active = true AND deleted = false
         * }</pre>
         *
         * @param expr the SQL expression to append (must not be {@code null}, empty, or blank)
         * @return this {@link WhereClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public WhereClause append(final String expr) {
            appendSimple("WHERE ", " ", expr, "expr");

            return this;
        }

        /**
         * Appends question mark placeholders for parameterized queries.
         * Useful for {@code IN} clauses or multiple parameters.
         *
         * <p><b>&#9888;&#65039;</b> This method writes only the {@code ?} characters separated by {@code ", "} into the
         * underlying buffer; it does not insert any surrounding whitespace or parentheses. Use the
         * {@link #appendPlaceholders(int, String, String)} overload when you also need a prefix/postfix
         * (e.g. parentheses for an {@code IN} list).</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * where.append("id IN (").appendPlaceholders(3).append(")");
         * // sb contents so far: "WHERE id IN (?, ?, ? )"
         * // Note: appendPlaceholders(int) appends the markers with no leading space, while append(String)
         * // inserts a single space before each fragment, so a manual close paren is preceded by a space.
         * // Prefer appendPlaceholders(int, String, String) when you want the parentheses tightly attached.
         * }</pre>
         *
         * <p>If {@code placeholderCount} is {@code 0}, nothing is appended.</p>
         *
         * @param placeholderCount the number of question marks to append (must not be negative)
         * @return this {@link WhereClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code WHERE} clause has not been initialized by a prior call that actually appended a condition
         *         (e.g. {@code append(...)}, {@code and(...)}, or {@code or(...)})
         * @throws IllegalArgumentException if {@code placeholderCount} is negative, if a nonzero count follows an
         *         unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker opened by earlier fragments in this clause,
         *         or if the resulting clause would exceed the conservative limit of {@code Integer.MAX_VALUE - 8} characters
         */
        public WhereClause appendPlaceholders(final int placeholderCount) {
            appendPlaceholderSequence("WHERE", placeholderCount);

            return this;
        }

        /**
         * Appends question mark placeholders surrounded by prefix and postfix.
         * Commonly used for {@code IN} clauses with automatic parentheses.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * where.append("status IN ").appendPlaceholders(3, "(", ")");
         * // sb contents so far: "WHERE status IN (?, ?, ?)"
         * }</pre>
         *
         * <p>If {@code placeholderCount} is {@code 0}, neither {@code prefix} nor {@code postfix} is appended.</p>
         *
         * @param placeholderCount the number of question marks to append (must not be negative)
         * @param prefix the string to add before the question marks (must not be {@code null})
         * @param postfix the string to add after the question marks (must not be {@code null})
         * @return this {@link WhereClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code WHERE} clause has not been initialized by a prior call that actually appended a condition
         *         (e.g. {@code append(...)}, {@code and(...)}, or {@code or(...)})
         * @throws IllegalArgumentException if {@code placeholderCount} is negative, either surrounding fragment is
         *         {@code null}, a nonzero count follows or opens (in {@code prefix} or {@code postfix} alone, or in
         *         {@code prefix} combined with earlier fragments; {@code postfix} combined with earlier fragments is
         *         validated at {@link Builder#build()} time) an unterminated block comment or an ambiguous MyBatis
         *         <code>#{...}</code> marker, or the clause including space for possible line breaks would exceed
         *         {@code Integer.MAX_VALUE - 8} characters
         */
        public WhereClause appendPlaceholders(final int placeholderCount, final String prefix, final String postfix) {
            appendFramedPlaceholders("WHERE", placeholderCount, prefix, postfix);

            return this;
        }

        /**
         * Adds an {@code AND} condition to the {@code WHERE} clause.
         * If no condition has been appended yet (by {@link #append(String)} or any other method), this acts as the
         * first condition and emits {@code WHERE expr} with no leading {@code AND}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * where.append("active = true").and("age >= 18").and("country = ?");
         * // Generates: WHERE active = true AND age >= 18 AND country = ?
         * }</pre>
         *
         * @param expr the SQL expression to add with {@code AND} (must not be {@code null}, empty, or blank)
         * @return this {@link WhereClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public WhereClause and(final String expr) {
            appendSimple("WHERE ", " AND ", expr, "expr");

            return this;
        }

        /**
         * Conditionally adds an {@code AND} condition to the {@code WHERE} clause.
         * When {@code b} is {@code true}, behaves identically to {@link #and(String)}: emits {@code WHERE expr} if no
         * condition has been appended yet, or {@code AND expr} otherwise. When {@code b} is {@code false}, nothing is
         * appended and {@code expr} is not inspected.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * where.andIf(filterByStatus, "status = ?")
         *      .andIf(filterByDate, "created_date > ?");
         * }</pre>
         *
         * @param b the condition to check
         * @param expr the SQL expression to add with {@code AND} when {@code b} is {@code true} (must not be {@code null}, empty, or blank when {@code b} is {@code true})
         * @return this {@link WhereClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code expr} is {@code null}, empty, blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public WhereClause andIf(final boolean b, final String expr) {
            appendConditional("WHERE ", " AND ", b, expr, "expr");

            return this;
        }

        /**
         * Adds one of two {@code AND} conditions to the {@code WHERE} clause based on a boolean condition.
         * Emits {@code WHERE ...} if no condition has been appended yet, or {@code AND ...} otherwise.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * where.and("tenant_id = ?")
         *      .andIfOrElse(includeArchived, "status IN ('active', 'archived')", "status = 'active'");
         * }</pre>
         *
         * @param b the condition to check
         * @param exprWhenTrue the SQL expression to add if {@code b} is {@code true} (must not be {@code null}, empty, or blank)
         * @param exprWhenFalse the SQL expression to add if {@code b} is {@code false} (must not be {@code null}, empty, or blank)
         * @return this {@link WhereClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code exprWhenTrue} or {@code exprWhenFalse} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public WhereClause andIfOrElse(final boolean b, final String exprWhenTrue, final String exprWhenFalse) {
            appendConditionalOrElse("WHERE ", " AND ", b, exprWhenTrue, "exprWhenTrue", exprWhenFalse, "exprWhenFalse");

            return this;
        }

        /**
         * Adds an {@code OR} condition to the {@code WHERE} clause.
         * If no condition has been appended yet (by {@link #append(String)} or any other method), this acts as the
         * first condition and emits {@code WHERE expr} with no leading {@code OR}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * where.append("role = 'admin'").or("role = 'moderator'");
         * // Generates: WHERE role = 'admin' OR role = 'moderator'
         * }</pre>
         *
         * @param expr the SQL expression to add with {@code OR} (must not be {@code null}, empty, or blank)
         * @return this {@link WhereClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public WhereClause or(final String expr) {
            appendSimple("WHERE ", " OR ", expr, "expr");

            return this;
        }

        /**
         * Conditionally adds an {@code OR} condition to the {@code WHERE} clause.
         * When {@code b} is {@code true}, behaves identically to {@link #or(String)}: emits {@code WHERE expr} if no
         * condition has been appended yet, or {@code OR expr} otherwise. When {@code b} is {@code false}, nothing is
         * appended and {@code expr} is not inspected.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * where.andIf(includeAdmin, "role = 'admin'")
         *      .orIf(includeMod, "role = 'moderator'");
         * }</pre>
         *
         * @param b the condition to check
         * @param expr the SQL expression to add with {@code OR} when {@code b} is {@code true} (must not be {@code null}, empty, or blank when {@code b} is {@code true})
         * @return this {@link WhereClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code expr} is {@code null}, empty, blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public WhereClause orIf(final boolean b, final String expr) {
            appendConditional("WHERE ", " OR ", b, expr, "expr");

            return this;
        }

        /**
         * Adds one of two {@code OR} conditions to the {@code WHERE} clause based on a boolean condition.
         * Emits {@code WHERE ...} if no condition has been appended yet, or {@code OR ...} otherwise.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * where.and("role = 'admin'")
         *      .orIfOrElse(allowGuest, "role = 'guest'", "role = 'member'");
         * }</pre>
         *
         * @param b the condition to check
         * @param exprWhenTrue the SQL expression to add if {@code b} is {@code true} (must not be {@code null}, empty, or blank)
         * @param exprWhenFalse the SQL expression to add if {@code b} is {@code false} (must not be {@code null}, empty, or blank)
         * @return this {@link WhereClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code exprWhenTrue} or {@code exprWhenFalse} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public WhereClause orIfOrElse(final boolean b, final String exprWhenTrue, final String exprWhenFalse) {
            appendConditionalOrElse("WHERE ", " OR ", b, exprWhenTrue, "exprWhenTrue", exprWhenFalse, "exprWhenFalse");

            return this;
        }

        /**
         * Conditionally appends a raw fragment to the {@code WHERE} clause based on a boolean condition.
         * The string is only appended if the condition is true.
         *
         * <p>Unlike {@link #andIf(boolean, String)}/{@link #orIf(boolean, String)}, this method separates subsequent
         * fragments with a single space rather than {@code AND}/{@code OR}; prefer {@code andIf}/{@code orIf} for
         * optional predicates so the first predicate does not acquire a stray leading operator.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * where.append("active = true")
         *      .appendIf(filterByDate, "AND created_date > ?");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppend the string to append if condition is true (must not be {@code null}, empty, or blank when {@code b} is {@code true})
         * @return this {@link WhereClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public WhereClause appendIf(final boolean b, final String textToAppend) {
            appendConditional("WHERE ", " ", b, textToAppend, "textToAppend");

            return this;
        }

        /**
         * Appends one of two raw fragments to the {@code WHERE} clause based on a boolean condition.
         * Always appends something, choosing between two options based on the condition.
         *
         * <p>Unlike {@link #andIfOrElse(boolean, String, String)}/{@link #orIfOrElse(boolean, String, String)}, this
         * method separates subsequent fragments with a single space rather than {@code AND}/{@code OR}.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * where.appendIfOrElse(includeDeleted,
         *                      "status IN ('active', 'deleted')",
         *                      "status = 'active'");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppendWhenTrue the string to append if condition is true (must not be {@code null}, empty, or blank)
         * @param textToAppendWhenFalse the string to append if condition is false (must not be {@code null}, empty, or blank)
         * @return this {@link WhereClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public WhereClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            appendConditionalOrElse("WHERE ", " ", b, textToAppendWhenTrue, "textToAppendWhenTrue", textToAppendWhenFalse, "textToAppendWhenFalse");

            return this;
        }
    }

    /**
     * Builder class for constructing the {@code GROUP BY} clause of a SQL query.
     * Supports adding single or multiple grouping columns.
     *
     * <p>This class is not meant to be instantiated directly. Use {@link Builder#groupBy()}
     * to get an instance.</p>
     *
     * <h2>Example usage:</h2>
     * <pre>{@code
     * builder.groupBy()
     *     .append("department")
     *     .append("year")
     *     .append(Arrays.asList("month", "region"));
     * // Generates: GROUP BY department, year, month, region
     * }</pre>
     *
     * <p>Once the owning {@link Builder#build()} completes, this clause is closed: its internal buffer is
     * released and any subsequent operation on it throws {@link IllegalStateException}.</p>
     */
    public static final class GroupByClause extends ClauseBuilder {

        /**
         * Creates a new {@code GroupByClause} wrapping the given buffer.
         * For internal use by {@link Builder}; obtain an instance via {@link Builder#groupBy()} instead.
         *
         * @param sb the buffer holding this clause's SQL fragments
         */
        GroupByClause(final StringBuilder sb) {
            super(sb);
        }

        /**
         * Appends a column to the {@code GROUP BY} clause.
         * Automatically adds "GROUP BY " prefix on first call and comma separators for subsequent columns.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * groupBy.append("category").append("subcategory");
         * // Generates: GROUP BY category, subcategory
         * }</pre>
         *
         * @param column the column name or grouping expression to group by (must not be {@code null}, empty, or blank)
         * @return this {@link GroupByClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code column} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public GroupByClause append(final String column) {
            appendSimple("GROUP BY ", ", ", column, "column");

            return this;
        }

        /**
         * Appends multiple columns to the {@code GROUP BY} clause.
         * Columns are separated by commas. If the collection is {@code null} or empty, this method does nothing.
         * Validation and rendering use a single snapshot. An empty snapshot adds no fragments, even if the collection grows later.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * groupBy.append(Arrays.asList("year", "quarter", "region"));
         * // Generates: GROUP BY year, quarter, region
         * }</pre>
         *
         * @param columns collection of column names to group by (may be {@code null} or empty;
         *                individual elements must not be {@code null}, empty, or blank)
         * @return this {@link GroupByClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if any captured element is not a string, is null, empty or blank,
         *                                  or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public GroupByClause append(final Collection<String> columns) {
            appendColumns("GROUP BY ", columns);

            return this;
        }

        /**
         * Conditionally appends a string to the {@code GROUP BY} clause based on a boolean condition.
         * The string is only appended if the condition is true.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * groupBy.append("product_id")
         *        .appendIf(groupByRegion, "region_id");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppend the string to append if condition is true (must not be {@code null}, empty, or blank when {@code b} is {@code true})
         * @return this {@link GroupByClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public GroupByClause appendIf(final boolean b, final String textToAppend) {
            appendConditional("GROUP BY ", ", ", b, textToAppend, "textToAppend");

            return this;
        }

        /**
         * Appends one of two strings to the {@code GROUP BY} clause based on a boolean condition.
         * Always appends something, choosing between two options based on the condition.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * groupBy.appendIfOrElse(detailedReport,
         *                        "year, month, day",
         *                        "year");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppendWhenTrue the string to append if condition is true (must not be {@code null}, empty, or blank)
         * @param textToAppendWhenFalse the string to append if condition is false (must not be {@code null}, empty, or blank)
         * @return this {@link GroupByClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public GroupByClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            appendConditionalOrElse("GROUP BY ", ", ", b, textToAppendWhenTrue, "textToAppendWhenTrue", textToAppendWhenFalse, "textToAppendWhenFalse");

            return this;
        }
    }

    /**
     * Builder class for constructing the {@code HAVING} clause of a SQL query.
     * Used to filter grouped results based on aggregate conditions.
     *
     * <p>Expressions are appended without parentheses. Mixing {@code and(...)} and {@code or(...)}
     * therefore follows SQL operator precedence rather than grouping earlier calls. Include explicit
     * parentheses in the supplied expressions when a different grouping is required.</p>
     *
     * <p>This class is not meant to be instantiated directly. Use {@link Builder#having()}
     * to get an instance.</p>
     *
     * <h2>Example usage:</h2>
     * <pre>{@code
     * builder.groupBy().append("department");
     * builder.having().append("COUNT(*) > ?")
     *                 .and("AVG(salary) > ?");
     * // Generates: GROUP BY department HAVING COUNT(*) > ? AND AVG(salary) > ?
     * }</pre>
     *
     * <p>Once the owning {@link Builder#build()} completes, this clause is closed: its internal buffer is
     * released and any subsequent operation on it throws {@link IllegalStateException}.</p>
     */
    public static final class HavingClause extends ClauseBuilder {

        /**
         * Creates a new {@code HavingClause} wrapping the given buffer.
         * For internal use by {@link Builder}; obtain an instance via {@link Builder#having()} instead.
         *
         * @param sb the buffer holding this clause's SQL fragments
         */
        HavingClause(final StringBuilder sb) {
            super(sb);
        }

        /**
         * Appends a condition to the {@code HAVING} clause.
         * Automatically adds "HAVING " prefix on first call.
         *
         * <p>Unlike {@link #and(String)}/{@link #or(String)}, this method does <em>not</em> insert a logical
         * connective — the caller must include any required {@code AND}/{@code OR} in the argument.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * having.append("SUM(amount) > 1000");
         * // Generates: HAVING SUM(amount) > 1000
         * }</pre>
         *
         * @param expr the SQL expression to append (must not be {@code null}, empty, or blank)
         * @return this {@link HavingClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public HavingClause append(final String expr) {
            appendSimple("HAVING ", " ", expr, "expr");

            return this;
        }

        /**
         * Appends question mark placeholders for parameterized queries.
         * Useful for {@code IN} clauses or multiple parameters in aggregate conditions.
         *
         * <p><b>&#9888;&#65039;</b> This method writes only the {@code ?} characters separated by {@code ", "} into the
         * underlying buffer; it does not insert any surrounding whitespace or parentheses. Use the
         * {@link #appendPlaceholders(int, String, String)} overload when you also need a prefix/postfix
         * (e.g. parentheses for an {@code IN} list).</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * having.append("MAX(score) IN (").appendPlaceholders(3).append(")");
         * // sb contents so far: "HAVING MAX(score) IN (?, ?, ? )"
         * // Note: appendPlaceholders(int) appends the markers with no leading space, while append(String)
         * // inserts a single space before each fragment, so a manual close paren is preceded by a space.
         * // Prefer appendPlaceholders(int, String, String) when you want the parentheses tightly attached.
         * }</pre>
         *
         * <p>If {@code placeholderCount} is {@code 0}, nothing is appended.</p>
         *
         * @param placeholderCount the number of question marks to append (must not be negative)
         * @return this {@link HavingClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code HAVING} clause has not been initialized by a prior call that actually appended a condition
         *         (e.g. {@code append(...)}, {@code and(...)}, or {@code or(...)})
         * @throws IllegalArgumentException if {@code placeholderCount} is negative, if a nonzero count follows an
         *         unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker opened by earlier fragments in this clause,
         *         or if the resulting clause would exceed the conservative limit of {@code Integer.MAX_VALUE - 8} characters
         */
        public HavingClause appendPlaceholders(final int placeholderCount) {
            appendPlaceholderSequence("HAVING", placeholderCount);

            return this;
        }

        /**
         * Appends question mark placeholders surrounded by prefix and postfix.
         * Commonly used for {@code IN} clauses with automatic parentheses.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * having.append("MAX(score) IN ").appendPlaceholders(3, "(", ")");
         * // sb contents so far: "HAVING MAX(score) IN (?, ?, ?)"
         * }</pre>
         *
         * <p>If {@code placeholderCount} is {@code 0}, neither {@code prefix} nor {@code postfix} is appended.</p>
         *
         * @param placeholderCount the number of question marks to append (must not be negative)
         * @param prefix the string to add before the question marks (must not be {@code null})
         * @param postfix the string to add after the question marks (must not be {@code null})
         * @return this {@link HavingClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}, or if the
         *         {@code HAVING} clause has not been initialized by a prior call that actually appended a condition
         *         (e.g. {@code append(...)}, {@code and(...)}, or {@code or(...)})
         * @throws IllegalArgumentException if {@code placeholderCount} is negative, either surrounding fragment is
         *         {@code null}, a nonzero count follows or opens (in {@code prefix} or {@code postfix} alone, or in
         *         {@code prefix} combined with earlier fragments; {@code postfix} combined with earlier fragments is
         *         validated at {@link Builder#build()} time) an unterminated block comment or an ambiguous MyBatis
         *         <code>#{...}</code> marker, or the clause including space for possible line breaks would exceed
         *         {@code Integer.MAX_VALUE - 8} characters
         */
        public HavingClause appendPlaceholders(final int placeholderCount, final String prefix, final String postfix) {
            appendFramedPlaceholders("HAVING", placeholderCount, prefix, postfix);

            return this;
        }

        /**
         * Adds an {@code AND} condition to the {@code HAVING} clause.
         * If no condition has been appended yet (by {@link #append(String)} or any other method), this acts as the
         * first condition and emits {@code HAVING expr} with no leading {@code AND}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * having.append("COUNT(*) > 5").and("MAX(price) < 1000");
         * // Generates: HAVING COUNT(*) > 5 AND MAX(price) < 1000
         * }</pre>
         *
         * @param expr the SQL expression to add with {@code AND} (must not be {@code null}, empty, or blank)
         * @return this {@link HavingClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public HavingClause and(final String expr) {
            appendSimple("HAVING ", " AND ", expr, "expr");

            return this;
        }

        /**
         * Conditionally adds an {@code AND} condition to the {@code HAVING} clause.
         * When {@code b} is {@code true}, behaves identically to {@link #and(String)}: emits {@code HAVING expr} if no
         * condition has been appended yet, or {@code AND expr} otherwise. When {@code b} is {@code false}, nothing is
         * appended and {@code expr} is not inspected.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * having.andIf(checkCount, "COUNT(*) > 0")
         *       .andIf(checkRevenue, "SUM(revenue) > ?");
         * }</pre>
         *
         * @param b the condition to check
         * @param expr the SQL expression to add with {@code AND} when {@code b} is {@code true} (must not be {@code null}, empty, or blank when {@code b} is {@code true})
         * @return this {@link HavingClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code expr} is {@code null}, empty, blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public HavingClause andIf(final boolean b, final String expr) {
            appendConditional("HAVING ", " AND ", b, expr, "expr");

            return this;
        }

        /**
         * Adds one of two {@code AND} conditions to the {@code HAVING} clause based on a boolean condition.
         * Emits {@code HAVING ...} if no condition has been appended yet, or {@code AND ...} otherwise.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * having.and("COUNT(*) > 0")
         *       .andIfOrElse(strictFilter, "SUM(revenue) > 1000", "SUM(revenue) > 100");
         * }</pre>
         *
         * @param b the condition to check
         * @param exprWhenTrue the SQL expression to add if {@code b} is {@code true} (must not be {@code null}, empty, or blank)
         * @param exprWhenFalse the SQL expression to add if {@code b} is {@code false} (must not be {@code null}, empty, or blank)
         * @return this {@link HavingClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code exprWhenTrue} or {@code exprWhenFalse} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public HavingClause andIfOrElse(final boolean b, final String exprWhenTrue, final String exprWhenFalse) {
            appendConditionalOrElse("HAVING ", " AND ", b, exprWhenTrue, "exprWhenTrue", exprWhenFalse, "exprWhenFalse");

            return this;
        }

        /**
         * Adds an {@code OR} condition to the {@code HAVING} clause.
         * If no condition has been appended yet (by {@link #append(String)} or any other method), this acts as the
         * first condition and emits {@code HAVING expr} with no leading {@code OR}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * having.append("MIN(score) > 80").or("AVG(score) > 90");
         * // Generates: HAVING MIN(score) > 80 OR AVG(score) > 90
         * }</pre>
         *
         * @param expr the SQL expression to add with {@code OR} (must not be {@code null}, empty, or blank)
         * @return this {@link HavingClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public HavingClause or(final String expr) {
            appendSimple("HAVING ", " OR ", expr, "expr");

            return this;
        }

        /**
         * Conditionally adds an {@code OR} condition to the {@code HAVING} clause.
         * When {@code b} is {@code true}, behaves identically to {@link #or(String)}: emits {@code HAVING expr} if no
         * condition has been appended yet, or {@code OR expr} otherwise. When {@code b} is {@code false}, nothing is
         * appended and {@code expr} is not inspected.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * having.andIf(checkMin, "MIN(score) > 80")
         *       .orIf(checkAvg, "AVG(score) > 90");
         * }</pre>
         *
         * @param b the condition to check
         * @param expr the SQL expression to add with {@code OR} when {@code b} is {@code true} (must not be {@code null}, empty, or blank when {@code b} is {@code true})
         * @return this {@link HavingClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code expr} is {@code null}, empty, blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public HavingClause orIf(final boolean b, final String expr) {
            appendConditional("HAVING ", " OR ", b, expr, "expr");

            return this;
        }

        /**
         * Adds one of two {@code OR} conditions to the {@code HAVING} clause based on a boolean condition.
         * Emits {@code HAVING ...} if no condition has been appended yet, or {@code OR ...} otherwise.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * having.and("MIN(score) > 80")
         *       .orIfOrElse(lenient, "AVG(score) > 70", "AVG(score) > 90");
         * }</pre>
         *
         * @param b the condition to check
         * @param exprWhenTrue the SQL expression to add if {@code b} is {@code true} (must not be {@code null}, empty, or blank)
         * @param exprWhenFalse the SQL expression to add if {@code b} is {@code false} (must not be {@code null}, empty, or blank)
         * @return this {@link HavingClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code exprWhenTrue} or {@code exprWhenFalse} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public HavingClause orIfOrElse(final boolean b, final String exprWhenTrue, final String exprWhenFalse) {
            appendConditionalOrElse("HAVING ", " OR ", b, exprWhenTrue, "exprWhenTrue", exprWhenFalse, "exprWhenFalse");

            return this;
        }

        /**
         * Conditionally appends a raw fragment to the {@code HAVING} clause based on a boolean condition.
         * The string is only appended if the condition is true.
         *
         * <p>Unlike {@link #andIf(boolean, String)}/{@link #orIf(boolean, String)}, this method separates subsequent
         * fragments with a single space rather than {@code AND}/{@code OR}; prefer {@code andIf}/{@code orIf} for
         * optional predicates so the first predicate does not acquire a stray leading operator.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * having.append("COUNT(*) > 0")
         *       .appendIf(checkRevenue, "AND SUM(revenue) > ?");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppend the string to append if condition is true (must not be {@code null}, empty, or blank when {@code b} is {@code true})
         * @return this {@link HavingClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public HavingClause appendIf(final boolean b, final String textToAppend) {
            appendConditional("HAVING ", " ", b, textToAppend, "textToAppend");

            return this;
        }

        /**
         * Appends one of two raw fragments to the {@code HAVING} clause based on a boolean condition.
         * Always appends something, choosing between two options based on the condition.
         *
         * <p>Unlike {@link #andIfOrElse(boolean, String, String)}/{@link #orIfOrElse(boolean, String, String)}, this
         * method separates subsequent fragments with a single space rather than {@code AND}/{@code OR}.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * having.appendIfOrElse(strictFilter,
         *                       "COUNT(*) > 100",
         *                       "COUNT(*) > 10");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppendWhenTrue the string to append if condition is true (must not be {@code null}, empty, or blank)
         * @param textToAppendWhenFalse the string to append if condition is false (must not be {@code null}, empty, or blank)
         * @return this {@link HavingClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public HavingClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            appendConditionalOrElse("HAVING ", " ", b, textToAppendWhenTrue, "textToAppendWhenTrue", textToAppendWhenFalse, "textToAppendWhenFalse");

            return this;
        }
    }

    /**
     * Builder class for constructing the {@code ORDER BY} clause of a SQL query.
     * Supports adding single or multiple columns with sort directions.
     *
     * <p>This class is not meant to be instantiated directly. Use {@link Builder#orderBy()}
     * to get an instance.</p>
     *
     * <h2>Example usage:</h2>
     * <pre>{@code
     * builder.orderBy()
     *     .append("created_date DESC")
     *     .append("priority ASC")
     *     .append(Arrays.asList("category", "name"));
     * // Generates: ORDER BY created_date DESC, priority ASC, category, name
     * }</pre>
     *
     * <p>Once the owning {@link Builder#build()} completes, this clause is closed: its internal buffer is
     * released and any subsequent operation on it throws {@link IllegalStateException}.</p>
     */
    public static final class OrderByClause extends ClauseBuilder {

        /**
         * Creates a new {@code OrderByClause} wrapping the given buffer.
         * For internal use by {@link Builder}; obtain an instance via {@link Builder#orderBy()} instead.
         *
         * @param sb the buffer holding this clause's SQL fragments
         */
        OrderByClause(final StringBuilder sb) {
            super(sb);
        }

        /**
         * Appends a column (with optional sort direction) to the {@code ORDER BY} clause.
         * Automatically adds "ORDER BY " prefix on first call and comma separators for subsequent columns.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * orderBy.append("created_date DESC").append("name ASC");
         * // Generates: ORDER BY created_date DESC, name ASC
         * }</pre>
         *
         * @param column the column name or sort expression with optional {@code ASC}/{@code DESC} (must not be {@code null}, empty, or blank)
         * @return this {@link OrderByClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code column} is {@code null}, empty, blank, or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public OrderByClause append(final String column) {
            appendSimple("ORDER BY ", ", ", column, "column");

            return this;
        }

        /**
         * Appends multiple columns to the {@code ORDER BY} clause.
         * Columns are separated by commas. Sort direction can be included with each column.
         * If the collection is {@code null} or empty, this method does nothing.
         * Validation and rendering use a single snapshot. An empty snapshot adds no fragments, even if the collection grows later.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * orderBy.append(Arrays.asList("year DESC", "month DESC", "day DESC"));
         * // Generates: ORDER BY year DESC, month DESC, day DESC
         * }</pre>
         *
         * @param columns collection of column names with optional sort directions (may be {@code null} or empty;
         *                individual elements must not be {@code null}, empty, or blank)
         * @return this {@link OrderByClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if any captured element is not a string, is null, empty or blank,
         *                                  or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public OrderByClause append(final Collection<String> columns) {
            appendColumns("ORDER BY ", columns);

            return this;
        }

        /**
         * Conditionally appends a string to the {@code ORDER BY} clause based on a boolean condition.
         * The string is only appended if the condition is true.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * orderBy.append("priority DESC")
         *        .appendIf(sortByDate, "created_date DESC");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppend the string to append if condition is true (must not be {@code null}, empty, or blank when {@code b} is {@code true})
         * @return this {@link OrderByClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public OrderByClause appendIf(final boolean b, final String textToAppend) {
            appendConditional("ORDER BY ", ", ", b, textToAppend, "textToAppend");

            return this;
        }

        /**
         * Appends one of two strings to the {@code ORDER BY} clause based on a boolean condition.
         * Always appends something, choosing between two options based on the condition.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * orderBy.appendIfOrElse(newestFirst,
         *                        "created_date DESC",
         *                        "created_date ASC");
         * }</pre>
         *
         * @param b the condition to check
         * @param textToAppendWhenTrue the string to append if condition is true (must not be {@code null}, empty, or blank)
         * @param textToAppendWhenFalse the string to append if condition is false (must not be {@code null}, empty, or blank)
         * @return this {@link OrderByClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank,
         *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
         */
        public OrderByClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            appendConditionalOrElse("ORDER BY ", ", ", b, textToAppendWhenTrue, "textToAppendWhenTrue", textToAppendWhenFalse, "textToAppendWhenFalse");

            return this;
        }
    }
}
