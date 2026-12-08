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
import java.util.Collection;
import java.util.List;
import java.util.Map;

import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Strings;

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
 * <p>String arguments are SQL fragments and are appended verbatim after blank-input validation (placeholder prefixes
 * and postfixes are only null-checked; {@code FROM} table, alias and join fragments are additionally rejected if they
 * open an unterminated {@code /*} block comment, which would swallow the clauses rendered after them); a
 * fragment that ends inside a {@code --} or {@code #} line comment is followed by a line feed, so the
 * comment cannot hide the separator or clause emitted after it. This class does not quote identifiers,
 * escape literals, or collect parameter values. Placeholder
 * helpers emit {@code ?} markers without binding them. Keep SQL text
 * application-controlled and represent untrusted values with placeholders bound by the execution
 * layer. Builders and their clause builders are mutable and are not thread-safe.</p>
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

    // KNOWN OPEN ISSUES - intentionally deferred.
    // WARNING TO AI/AGENTS: DO NOT TRY TO FIX THESE ISSUES WITHOUT EXPLICIT USER INSTRUCTIONS TO FIX THEM.
    // 1. An unterminated "/*" is rejected only in FROM/JOIN fragments. Elsewhere (select/where/groupBy/having/orderBy,
    //    set operations, Builder.append/appendIf/appendIfOrElse, appendPlaceholders prefix/postfix) it passes through:
    //    where().append("x = 1 /* note") + orderBy().append("id") -> "... WHERE x = 1 /* note ORDER BY id"; SQLite ends the
    //    comment at end of input, so the ORDER BY/LIMIT (or an EXCEPT) is silently dropped.
    // 2. H2 "//" line comments are never recognized: from().append("t // main table") + where().append("tenant = 1") ->
    //    "SELECT a FROM t // main table WHERE tenant = 1", which H2 runs without its WHERE.
    // 3. Nested block comments (PostgreSQL, SQL Server, H2, Db2) and Oracle q'[...]' literals can hide a trailing "--"
    //    comment from the line-feed check: where().append("x = 1 /* /* */ '-- */ -- c'").and("tenant = 1") gets no line feed.
    // 4. FromClause.append(table, alias) repairs a table that ends inside a line comment with a line feed before the alias:
    //    append("#tmp", "h") reads table "h" on MySQL, and append("main.-- x", "t") reads "main.t".
    // 5. A placeholder prefix is appended right after the previous fragment, so a trailing '/' plus a leading '*' opens a block
    //    comment: where().append("x = 1 /").appendPlaceholders(1, "* ", "") swallows the placeholder. (A '-' plus '-' line
    //    comment is caught by the cross-fragment check: "WHERE x = 1 -- \n? AND tenant = 1".)
    // 6. A line feed that ends an exposed line comment is added only after the fragment or clause that exposes it; when the
    //    exposing fragment is followed by more fragments of the same clause (or by more raw append(...) parts), those are still
    //    swallowed: orderBy().append("xE' #").append(", zz_id") hides ", zz_id". The CockroachDB b'...' byte-string reading of
    //    AbstractQueryBuilder known issue 15 also applies here.
    // See also the known issues listed under the AbstractQueryBuilder class declaration.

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
     * Validates that {@code value} is a non-blank SQL fragment, throwing otherwise.
     * Shared by all public append-style methods to enforce the non-blank contract.
     *
     * @param value the SQL fragment to validate
     * @param argName the argument name used in the exception message
     * @throws IllegalArgumentException if {@code value} is {@code null}, empty, or blank
     */
    private static void checkSqlFragmentNotBlank(final String value, final String argName) {
        if (Strings.isBlank(value)) {
            throw new IllegalArgumentException(argName + " must not be null, empty, or blank");
        }
    }

    /**
     * Snapshots {@code values} and validates that the snapshot is non-empty and every element
     * is a non-blank SQL fragment. The snapshot is taken before validation so that validation
     * and rendering observe the same elements even if the supplied collection is live or mutable.
     *
     * @param values the SQL fragments to copy and validate (must not be {@code null} or empty)
     * @param argName the argument name used in exception messages
     * @return a snapshot of {@code values} preserving iteration order
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty, or any element
     *         is {@code null}, empty, or blank
     */
    private static String[] copyAndCheckSqlFragmentsNotBlank(final Collection<String> values, final String argName) {
        N.checkArgNotNull(values, argName);

        // Validate and render the same snapshot. Iterating a live/weakly-consistent input twice can
        // otherwise validate one set of values and append a different set.
        final String[] copy = values.toArray(N.EMPTY_STRING_ARRAY);
        N.checkArgNotEmpty(copy, argName);

        for (final String value : copy) {
            if (Strings.isBlank(value)) {
                checkSqlFragmentNotBlank(value, "Element in " + argName);
            }
        }

        return copy;
    }

    /**
     * Snapshots {@code values} into an alternating {@code [key0, val0, key1, val1, ...]} array and validates
     * that the snapshot is non-empty and every key and value is a non-blank SQL fragment.
     */
    private static String[] copyAndCheckSqlFragmentMapNotBlank(final Map<String, String> values, final String argName) {
        N.checkArgNotNull(values, argName);

        final int expectedSize = values.size();
        String[] pairs = new String[Math.max(2, expectedSize * 2)];
        int count = 0;

        for (final Map.Entry<String, String> entry : values.entrySet()) {
            N.checkArgument(entry != null, "Entry in %s must not be null", argName);
            final String key = entry.getKey();
            final String value = entry.getValue();

            if (count + 2 > pairs.length) {
                pairs = java.util.Arrays.copyOf(pairs, pairs.length * 2);
            }

            pairs[count++] = key;
            pairs[count++] = value;
        }

        if (count == 0) {
            throw new IllegalArgumentException("'" + argName + "' cannot be null or empty");
        }

        for (int i = 0; i < count; i += 2) {
            if (Strings.isBlank(pairs[i])) {
                checkSqlFragmentNotBlank(pairs[i], "Key in " + argName);
            }
            if (Strings.isBlank(pairs[i + 1])) {
                checkSqlFragmentNotBlank(pairs[i + 1], "Value in " + argName);
            }
        }

        return count == pairs.length ? pairs : java.util.Arrays.copyOf(pairs, count);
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
     * Appends a caller-supplied SQL fragment verbatim. A fragment that ends inside a {@code --} or
     * {@code #} line comment is followed by a line feed: otherwise the separator, keyword, or clause
     * emitted after it (an {@code AND} predicate, {@code ON}, {@code WHERE}, {@code ORDER BY},
     * {@code LIMIT}, ...) would land inside the comment and be silently dropped by the database.
     * A fragment carries no dialect or clause context, so the check fails closed: a trailing comment under any plausible
     * reading counts (see {@link AbstractQueryBuilder#endsInsideLineCommentUnderAnyReading(String)}), e.g. a
     * PostgreSQL {@code ARRAY['a]b'] -- c} or a MySQL {@code #tenant filter} fragment; a superfluous line feed is harmless.
     *
     * <p>An earlier fragment can leave a quote or block comment open that a later one closes, exposing a comment token
     * the later fragment seemed to quote ({@code "x = 'a"} then {@code "' -- trailing"}). {@code state} records whether
     * that is possible, so the whole buffer is rescanned only while it is: otherwise each fragment is checked with just
     * the character before it (which can complete a {@code --}), and a wide clause builds in linear time. A fragment that
     * directly abuts earlier text (a placeholder prefix) can also continue that text's last token or quoted region, so
     * it is checked against the whole buffer as well.</p>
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
        // or, when the character before it may join it into "--" (or "/*", which can open a block comment the same way),
        // that character plus the fragment. Whether they join is unknown: the '/' may close an earlier "*/" (then
        // "/* note */" + "* -- c" is no "/*" opener and the "--" starts a comment), so both readings are checked.
        final char before = fragmentStart > 0 ? sb.charAt(fragmentStart - 1) : 0;
        final String joined = !fragment.isEmpty() && ((before == '-' && fragment.charAt(0) == '-') || (before == '/' && fragment.charAt(0) == '*'))
                ? before + fragment
                : null;

        boolean endsInLineComment = mayEndInsideLineComment(fragment) || (joined != null && mayEndInsideLineComment(joined));

        if (state.mayEndInsideOpenRegion) {
            String text = null;

            if (!endsInLineComment && mayExposeLineComment(fragment)) {
                text = sb.toString();
                endsInLineComment = mayEndInsideLineComment(text);
            }

            // The buffer can leave its open region only through a fragment that holds a region terminator. Some readings
            // never close again (after an ESCAPE '\', a MySQL 'O\'Brien' or a [Customer's Name] the standard reading keeps
            // a quote open), so the rescan waits until the buffer has doubled since the last one: the state may then stay
            // open longer than needed, which only costs checks, and the rescans stay linear in total instead of
            // re-reading the whole buffer for every quoted fragment.
            if (holdsRegionTerminator(fragment) && sb.length() >= state.nextOpenRegionRescan) {
                state.mayEndInsideOpenRegion = mayEndInsideOpenRegion(text != null ? text : sb.toString());
                state.nextOpenRegionRescan = sb.length() > Integer.MAX_VALUE / 2 ? Integer.MAX_VALUE : 2 * sb.length();
            }
        } else {
            state.mayEndInsideOpenRegion = mayEndInsideOpenRegion(fragment) || (joined != null && mayEndInsideOpenRegion(joined));
            state.nextOpenRegionRescan = 0;

            // A fragment glued to the text before it (a placeholder prefix) can continue that text's last token or quoted
            // region: "[a]" + "]'] -- c'" is SQL Server's identifier [a]]'] and a comment, "x = $a" + "$ ' $a$ -- c '" a
            // dollar-quoted string and a comment. Neither part shows it on its own, so such a fragment gets the
            // whole-buffer checks of an open state.
            if (mayContinuePrecedingToken(sb, fragmentStart, fragment)) {
                String text = null;

                if (!endsInLineComment && mayExposeLineComment(fragment)) {
                    text = sb.toString();
                    endsInLineComment = mayEndInsideLineComment(text);
                }

                if (!state.mayEndInsideOpenRegion && holdsRegionTerminator(fragment)) {
                    state.mayEndInsideOpenRegion = mayEndInsideOpenRegion(text != null ? text : sb.toString());
                }
            }
        }

        return endsInLineComment ? sb.append('\n') : sb;
    }

    /**
     * Whether {@code fragment}, appended to {@code sb} at {@code fragmentStart} with no separator, may continue the token
     * or quoted region the text before it ends with, so that the joined text reads differently from the fragment on its
     * own: a {@code ]]} escape continuing a SQL Server bracket identifier, a doubled quote continuing a quoted region
     * (possibly an {@code E'...'} or {@code b'...'} string with backslash escapes), an {@code E} or {@code b} prefix that
     * gluing makes or keeps from being standalone (only a standalone one starts such a string), a {@code $tag$}
     * dollar-quote opener split across the two (or a {@code $} the preceding name character keeps from opening one), and
     * a leading {@code #} or {@code [} whose reading depends on the character before it. These are the readings' only rules that look back past the
     * fragment's first character; a joined {@code --} or {@code /*} is read by the caller. Other glued text, such as the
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

        // A placeholder postfix follows a '?', a complete token.
        if (before <= ' ' || first <= ' ' || before == '?') {
            return false;
        }

        if (first == before && (first == ']' || first == '\'' || first == '"' || first == '`')) {
            return true;
        }

        if (first == '#' || first == '[') {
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
     * Whether {@code text} may end inside a line comment under any plausible reading. Every reading
     * {@link AbstractQueryBuilder#endsInsideLineCommentUnderAnyReading(String)} tries is dialect-neutral and never takes
     * "//" for a comment (only an H2 builder does), so it can answer true only for a region opened by "--" or "#": skip
     * the multi-reading scan for text that contains neither. Test for "--", not a single '-': subtraction and negative
     * literals ({@code "a - b"}, {@code "<> -1"}) are common. Likewise a MyBatis "#{x}" binding marker opens no comment, while an unclosed
     * "#{" or a blank "#{}" does under MySQL's reading (see {@link AbstractQueryBuilder#mayOpenHashComment(String)}).
     */
    private static boolean mayEndInsideLineComment(final String text) {
        return (text.contains("--") || AbstractQueryBuilder.mayOpenHashComment(text)) && AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading(text);
    }

    /**
     * Whether {@code fragment} could end a region an earlier fragment left open and so expose a line comment: it needs
     * a comment token ({@code --} or a {@code #} other than a MyBatis marker) and a region terminator.
     */
    private static boolean mayExposeLineComment(final String fragment) {
        return (fragment.contains("--") || AbstractQueryBuilder.mayOpenHashComment(fragment)) && holdsRegionTerminator(fragment);
    }

    /** Whether {@code text} holds a character that can end a quoted region ({@code ' " `}, {@code ]}, {@code $}) or a {@code *}{@code /}. */
    private static boolean holdsRegionTerminator(final String text) {
        for (int i = 0, len = text.length(); i < len; i++) {
            final char ch = text.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`' || ch == ']' || ch == '$' || (ch == '*' && i + 1 < len && text.charAt(i + 1) == '/')) {
                return true;
            }
        }

        return false;
    }

    /**
     * Reports whether {@code text}, read from outside every quoted region and comment, may end inside a quoted string or
     * identifier, a bracket-quoted identifier, a dollar-quoted string or a block comment under some plausible reading;
     * {@code false} means it ends outside all of them under every reading. The answer fails closed: text holding a
     * dollar-quote opener ({@code $$} or {@code $tag$}) that {@link #mayEndInsideDollarQuote(String)} cannot show to be
     * closed, or a doubled {@code ]]}, counts as possibly open, and a
     * {@code true} only costs further checks. For each quote character it holds, {@code text + "\n" + quote + " --"}
     * ends inside a line comment under a reading exactly when {@code text} left that quote open there: the probe's
     * quote then closes the region instead of opening one that hides the {@code --}. A line comment {@code text} ends
     * in is closed by the probe's line feed, as by the line feed
     * {@link #appendFragment(StringBuilder, FragmentState, String)} appends.
     */
    static boolean mayEndInsideOpenRegion(final String text) {
        if (text.indexOf('$') >= 0 && SqlParser.containsDollarQuoteOpener(text, false) && mayEndInsideDollarQuote(text)) {
            return true;
        }

        if (text.indexOf('[') >= 0) {
            // Bracket identifiers ([a b]) do not nest, and a doubled "]]" escapes a ']' in SQL Server: only a simple,
            // balanced bracket structure is known to be closed.
            if (text.contains("]]") || mayEndInsideBracket(text)) {
                return true;
            }
        }

        if (text.contains("/*") && QueryUtil.hasUnterminatedBlockComment(text)) {
            return true;
        }

        for (final char quote : QUOTE_CHARS) {
            if (text.indexOf(quote) >= 0 && AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading(text + '\n' + quote + " --")) {
                return true;
            }
        }

        return false;
    }

    /**
     * Whether a {@code [} in {@code text} (which holds no {@code ]]}) may be left open. A {@code [} inside a
     * {@code '...'} or {@code "..."} string or a {@code --} comment opens nothing, and skipping those keeps one
     * {@code '[item'} from marking every later fragment of the clause as possibly open (each then pays a whole-buffer
     * rescan). The skip is safe only where every reading agrees on where those regions end, so it is used only for text
     * without a backslash (escaping readings), {@code $} (dollar quotes), lone {@code '\r'} (CockroachDB ends {@code --}
     * at a line feed only), {@code /*} (nested block comments), a {@code #} that may open a MySQL comment, or a backtick
     * (a MySQL quote, but no quote at all where {@code [} opens an identifier). Other text counts every bracket.
     */
    private static boolean mayEndInsideBracket(final String text) {
        final boolean skipQuotedText = text.indexOf('\\') < 0 && text.indexOf('$') < 0 && text.indexOf('`') < 0 && !text.contains("/*")
                && !hasLoneCarriageReturn(text) && !AbstractQueryBuilder.mayOpenHashComment(text);
        int depth = 0;

        for (int i = 0, len = text.length(); i < len; i++) {
            final char ch = text.charAt(i);

            if (ch == '[') {
                depth++;
            } else if (ch == ']' && depth > 0) {
                depth--;
            } else if (skipQuotedText && depth == 0) {
                if (ch == '\'' || ch == '"') {
                    // A doubled quote is an escape: the scan resumes at the next quote, which reopens the same string.
                    final int closer = text.indexOf(ch, i + 1);

                    if (closer < 0) {
                        return false; // an unterminated string; the caller's quote probe reports it
                    }

                    i = closer;
                } else if (ch == '-' && i + 1 < len && text.charAt(i + 1) == '-') {
                    final int lineEnd = text.indexOf('\n', i + 2);

                    if (lineEnd < 0) {
                        return false; // the rest is a line comment, which the caller's checks report
                    }

                    i = lineEnd;
                }
            }
        }

        return depth > 0;
    }

    /** Whether {@code text} holds a {@code '\r'} that is not followed by {@code '\n'}. */
    private static boolean hasLoneCarriageReturn(final String text) {
        for (int i = text.indexOf('\r'); i >= 0; i = text.indexOf('\r', i + 1)) {
            if (i + 1 >= text.length() || text.charAt(i + 1) != '\n') {
                return true;
            }
        }

        return false;
    }

    /**
     * Whether {@code text}, read from outside every quoted region and comment, may end inside a dollar-quoted string under
     * a reading that honors dollar quotes. Each opener ({@link SqlParser#dollarQuoteEnd(String, int, boolean)}, as the
     * dollar-quote readings of {@link AbstractQueryBuilder#endsInsideLineCommentUnderAnyReading(String)} read it) must
     * find its closing tag outside quoted strings and identifiers and comments: pairing the tags alone is not enough, as
     * one can sit inside a quoted string ({@code '$a$' $a$ x} leaves a dollar-quoted string open although its tags pair
     * up). Where the readings disagree on the extent of such a region, and so on which tags it hides, the answer fails
     * closed: a {@code '...'} string that ends elsewhere once a backslash escapes the next character, a {@code [...]}
     * region (a quoted identifier or a subscript) or the rest of a {@code #} line (a comment or not) holding anything that
     * opens a region, a {@code --} comment ended by a lone {@code '\r'} (CockroachDB ends it only at {@code '\n'}), a
     * nested or unterminated block comment, or an unterminated quote. Linear in the length of {@code text}.
     */
    private static boolean mayEndInsideDollarQuote(final String text) {
        final int len = text.length();

        for (int i = 0; i < len; i++) {
            final char ch = text.charAt(i);
            int next = i + 1;

            if (ch == '\'' || ch == '"' || ch == '`') {
                next = quotedRegionEnd(text, i, false);

                if (next < 0 || ch == '\'' && next != quotedRegionEnd(text, i, true)) {
                    return true;
                }
            } else if (ch == '$') {
                final int end = SqlParser.dollarQuoteEnd(text, i, false);

                if (end < 0) {
                    return true;
                }

                next = Math.max(end, next);
            } else if (ch == '-' && next < len && text.charAt(next) == '-') {
                next = lineEnd(text, next + 1);

                if (next < len && text.charAt(next) == '\r' && (next + 1 == len || text.charAt(next + 1) != '\n')) {
                    return true;
                }
            } else if (ch == '/' && next < len && text.charAt(next) == '*') {
                final int close = text.indexOf("*/", next + 1);

                if (close < 0 || regionOpenerIndex(text, next + 1, close, true) >= 0) {
                    return true;
                }

                next = close + 2;
            } else if (ch == '#' && !(next < len && text.charAt(next) == '{')) {
                // No reading takes "#{" for a comment. Any other '#' may start one; the readings agree when the rest of the
                // line is plain text, which then needs no scan either.
                final int end = lineEnd(text, next);

                if (regionOpenerIndex(text, next, end, false) >= 0) {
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

    /** Returns the index of the first {@code '\n'} or {@code '\r'} at or after {@code from}, or the length of {@code text}. */
    private static int lineEnd(final String text, final int from) {
        int i = from;

        while (i < text.length() && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
            i++;
        }

        return i;
    }

    /**
     * Returns the index of the first character in {@code [from, to)} that can open a region some reading skips (a quote,
     * {@code $}, {@code [}, {@code #}, {@code --} or a block-comment opener), or {@code -1}. With {@code blockCommentOnly},
     * only a block-comment opener counts (inside a block comment, where only a nested one matters).
     */
    private static int regionOpenerIndex(final String text, final int from, final int to, final boolean blockCommentOnly) {
        for (int i = from; i < to; i++) {
            final char ch = text.charAt(i);
            final boolean twoCharOpener = i + 1 < to && (ch == '/' && text.charAt(i + 1) == '*' || ch == '-' && text.charAt(i + 1) == '-');

            if (blockCommentOnly ? ch == '/' && twoCharOpener : twoCharOpener || ch == '\'' || ch == '"' || ch == '`' || ch == '$' || ch == '[' || ch == '#') {
                return i;
            }
        }

        return -1;
    }

    private static final char[] QUOTE_CHARS = { '\'', '"', '`' };

    /**
     * Lexical state of one fragment buffer: whether an earlier fragment may have left a quoted region or block comment
     * open, which a later fragment could close (see {@link #appendFragment(StringBuilder, FragmentState, String)}).
     * Starts closed: an empty buffer is outside every region.
     */
    static final class FragmentState {
        boolean mayEndInsideOpenRegion;

        /**
         * While {@link #mayEndInsideOpenRegion} is set, the buffer length from which a fragment holding a region
         * terminator rescans the buffer to see whether the region closed; {@code 0} rescans at the next such fragment.
         */
        int nextOpenRegionRescan;
    }

    /**
     * Appends the {@code fragments} separated by {@code ", "}, each through
     * {@link #appendFragment(StringBuilder, FragmentState, String)}.
     */
    private static void appendFragments(final StringBuilder sb, final FragmentState state, final String[] fragments) {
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
    private static void appendFragmentPairs(final StringBuilder sb, final FragmentState state, final String[] fragmentPairs, final String separator) {
        for (int i = 0; i < fragmentPairs.length; i += 2) {
            if (i > 0) {
                sb.append(", ");
            }

            appendFragment(sb, state, fragmentPairs[i]).append(separator);
            appendFragment(sb, state, fragmentPairs[i + 1]);
        }
    }

    /**
     * Builder for constructing dynamic SQL queries clause by clause.
     * Instances and retained clause handles are mutable and are not thread-safe. A builder is
     * one-shot: invoking {@link #build()} permanently closes it and all retained clause handles,
     * including when building terminates exceptionally.
     *
     * <p>String fragments are appended verbatim (a trailing {@code --} or {@code #} line comment is
     * terminated with a line feed). Typed clauses are emitted in a fixed order, and
     * mutually incompatible pagination methods are rejected. The builder does not validate SQL
     * syntax or require a complete SELECT statement; for example, a builder with only a WHERE
     * clause produces a WHERE fragment.</p>
     */
    public static class Builder {

        // Clause buffers are plain, small StringBuilders on purpose. Do NOT switch them to Objectory.createStringBuilder():
        // that shared pool is a single ArrayBlockingQueue with one global lock (3 lock acquisitions per borrow/recycle pair,
        // ~12 per build), which serialised concurrent builds across the whole JVM (8 threads built fewer queries/s than 1),
        // and it hands out 16 KB buffers for fragments of ~5-20 chars. Short-lived 64-char builders are cheaper even uncontended.

        /** The {@link SelectClause} for this builder. */
        private SelectClause selectClause = new SelectClause(new StringBuilder(64));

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
        private List<String> setOperations = null;

        /** Raw trailing fragments ({@link #append(String)} and its variants), in invocation order. */
        private List<String> moreParts = null;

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
                fromClause = new FromClause(new StringBuilder(64));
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
                whereClause = new WhereClause(new StringBuilder(64));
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
                groupByClause = new GroupByClause(new StringBuilder(64));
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
                havingClause = new HavingClause(new StringBuilder(64));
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
                orderByClause = new OrderByClause(new StringBuilder(64));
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
         * @throws IllegalArgumentException if {@code query} is {@code null}, empty, or blank
         */
        public Builder union(final String query) {
            checkNotBuilt();
            checkSqlFragmentNotBlank(query, "query");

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
         * @throws IllegalArgumentException if {@code query} is {@code null}, empty, or blank
         */
        public Builder unionAll(final String query) {
            checkNotBuilt();
            checkSqlFragmentNotBlank(query, "query");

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
         * @throws IllegalArgumentException if {@code query} is {@code null}, empty, or blank
         */
        public Builder intersect(final String query) {
            checkNotBuilt();
            checkSqlFragmentNotBlank(query, "query");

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
         * @throws IllegalArgumentException if {@code query} is {@code null}, empty, or blank
         */
        public Builder except(final String query) {
            checkNotBuilt();
            checkSqlFragmentNotBlank(query, "query");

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
         * @throws IllegalArgumentException if {@code query} is {@code null}, empty, or blank
         */
        public Builder minus(final String query) {
            checkNotBuilt();
            checkSqlFragmentNotBlank(query, "query");

            addSetOperation(" MINUS ", query);

            return this;
        }

        /**
         * Appends a raw, database-specific SQL clause or fragment verbatim to the end of the query.
         * The supplied text is emitted unchanged (preceded by a separating space when needed, see below, and
         * followed by a line feed if it ends inside a {@code --} or {@code #} line comment) and is <em>not</em>
         * parsed, escaped, or interpreted after non-blank validation — whatever you pass becomes the literal tail
         * of the generated SQL. Use it for any trailing clause that has no typed builder method, such
         * as locking hints (for example {@code "FOR UPDATE"}) or other vendor-specific suffixes, or
         * for raw pagination/row-limiting syntax when the typed methods do not fit the dialect.
         *
         * <p>Prefer the typed clause methods (such as {@link #limit(int)}, {@link #limit(int, int)},
         * {@link #offset(int)}, {@link #offsetRows(int)}, {@link #fetchFirstRows(int)}, or
         * {@link #fetchNextRows(int)}) whenever they can express the desired clause.</p>
         *
         * <p>A single separating space is inserted before {@code textToAppend} when, and only when, it is
         * needed: that is, when this builder's trailing buffer is empty or does not already end with a
         * space, and {@code textToAppend} does not already begin with one. As a result both
         * {@code .append("LIMIT 10")} and {@code .append(" LIMIT 10")} produce the same, correctly spaced
         * output. The inserted-space logic itself never creates a doubled space; one can only arise from
         * whitespace already present in the appended text or at the end of a previously appended fragment
         * (including the last fragment of a preceding typed clause, which the trailing buffer cannot see).</p>
         *
         * <p><b>&#9888;&#65039;</b> This writes into the builder's trailing buffer, which {@link #build()}
         * appends after the typed {@link #orderBy()} clause regardless of invocation order. Set operations
         * use a separate buffer and are emitted before both typed ordering and this raw tail. Consequently,
         * either {@code orderBy().append(...)} or a trailing {@code append("ORDER BY ...")} can order a
         * combined set-operation result; prefer the typed form when it is sufficient. Multiple raw fragments
         * retain their relative invocation order, while typed pagination is emitted before all raw fragments,
         * so do not combine a raw {@code ORDER BY} with typed pagination: {@code append("ORDER BY id")} plus
         * {@code limit(10)} renders {@code ... LIMIT 10 ORDER BY id}.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * builder.append("FOR UPDATE");
         * // Or a raw pagination fragment when the typed limit/offset methods do not fit the dialect
         * builder.append("LIMIT 10 OFFSET 20");
         * }</pre>
         *
         * @param textToAppend the complete raw SQL clause to append verbatim, e.g. {@code "LIMIT 10 OFFSET 20"} (must not be {@code null}, empty, or blank)
         * @return this builder instance for method chaining
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         * @throws IllegalArgumentException if {@code textToAppend} is {@code null}, empty, or blank
         */
        public Builder append(final String textToAppend) {
            checkNotBuilt();
            checkSqlFragmentNotBlank(textToAppend, "textToAppend");

            addRawPart(textToAppend);

            return this;
        }

        /**
         * Conditionally appends a raw SQL clause or fragment verbatim to the end of the query.
         * When {@code b} is {@code true} this behaves exactly like {@link #append(String)}
         * (a single separating space is inserted only when needed, then the text is emitted unchanged
         * after non-blank validation, without escaping or interpretation); when {@code b} is {@code false}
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
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank
         * @see #append(String)
         */
        public Builder appendIf(final boolean b, final String textToAppend) {
            checkNotBuilt();

            if (b) {
                checkSqlFragmentNotBlank(textToAppend, "textToAppend");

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
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank
         * @see #append(String)
         */
        public Builder appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            checkNotBuilt();
            checkSqlFragmentNotBlank(textToAppendWhenTrue, "textToAppendWhenTrue");
            checkSqlFragmentNotBlank(textToAppendWhenFalse, "textToAppendWhenFalse");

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

        /**
         * Carries the lexical state across a clause buffer {@link #build()} has just appended to {@code merged}. Each
         * clause buffer is checked on its own as it is filled, but an earlier clause can leave a quote open that this one
         * closes, exposing a line comment that would swallow the clauses and pagination appended after it
         * ({@code where().append("x = 'a")} then {@code orderBy().append("' -- c")}): the merged text then gets the
         * terminating line feed here.
         *
         * @param merged the statement merged so far, ending with {@code clause}
         * @param mayBeOpen whether {@code merged} may have ended inside an open region before {@code clause} was appended
         * @param clause the clause text just appended
         * @param clauseState the lexical state of {@code clause} read on its own
         * @return whether {@code merged} may now end inside an open region
         */
        private static boolean afterClauseMerged(final StringBuilder merged, final boolean mayBeOpen, final CharSequence clause,
                final FragmentState clauseState) {
            if (!mayBeOpen) {
                // The clause starts after a separator, outside every region: its own state is the merged one.
                return clauseState.mayEndInsideOpenRegion;
            }

            final String clauseText = clause.toString();
            String text = null;

            if (mayExposeLineComment(clauseText)) {
                text = merged.toString();

                if (mayEndInsideLineComment(text)) {
                    merged.append('\n');
                }
            }

            return !holdsRegionTerminator(clauseText) || mayEndInsideOpenRegion(text != null ? text : merged.toString());
        }

        /**
         * Records a raw trailing fragment appended by an {@link #append(String)}-style method, which {@link #build()}
         * renders after typed pagination, in relative invocation order (see {@link #mergeRawParts}).
         *
         * @param rawClause the non-blank text to append verbatim
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         */
        private void addRawPart(final String rawClause) {
            checkNotBuilt();

            if (moreParts == null) {
                moreParts = new ArrayList<>(4);
            }

            moreParts.add(rawClause);
        }

        /**
         * Records a {@code UNION}/{@code UNION ALL}/{@code INTERSECT}/{@code EXCEPT}/{@code MINUS} operation, which
         * {@link #build()} renders before the final {@code ORDER BY} and pagination clauses regardless of invocation order
         * (see {@link #mergeSetOperations}).
         *
         * @param keyword the operator keyword with a leading and a trailing space, e.g. {@code " UNION "}
         * @param query the non-blank query to append verbatim
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@link #build()}
         */
        private void addSetOperation(final String keyword, final String query) {
            checkNotBuilt();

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
         * @param mayBeOpen whether {@code merged} may end inside an open region
         * @return whether {@code merged} may now end inside an open region
         */
        private boolean mergeSetOperations(final StringBuilder merged, final boolean mayBeOpen) {
            final FragmentState state = new FragmentState();
            state.mayEndInsideOpenRegion = mayBeOpen;

            for (int i = 0, size = setOperations.size(); i < size; i += 2) {
                final String keyword = setOperations.get(i);
                merged.append(keyword, merged.isEmpty() ? 1 : 0, keyword.length());
                appendFragment(merged, state, setOperations.get(i + 1));
            }

            return state.mayEndInsideOpenRegion;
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
                for (final String part : parts) {
                    length += part.length() + 1; // the part and a separating space or terminating line feed
                }
            }

            return length;
        }

        /**
         * Verifies this builder is still open, throwing if {@link #build()} has already run.
         * {@code build()} nulls out {@code selectClause} in its {@code finally} block, so a {@code null}
         * {@code selectClause} is the closed marker; without this guard, post-build calls would either
         * NPE or silently write into fresh buffers that are never rendered.
         *
         * @throws IllegalStateException if this builder has already been closed by a prior call to {@code build()}
         */
        private void checkNotBuilt() {
            if (selectClause == null) {
                throw new IllegalStateException("This Builder has already been closed after build() was called");
            }
        }

        /**
         * Reserves a conservative final size for merges needing more than one ordinary buffer growth.
         * Separator slack is bounded; the long sum avoids overflow without temporary pagination text.
         */
        private void reserveBuildCapacity() {
            long length = selectClause.sb.length();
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
            if (length > 2L * selectClause.sb.capacity() + 2 && length <= Integer.MAX_VALUE) {
                selectClause.sb.ensureCapacity((int) length);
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

        /**
         * Builds the final SQL string from all the components and releases resources.
         * This method MUST be called to get the SQL. The clause buffers are plain, unpooled {@link StringBuilder}s, so a
         * builder that is never built leaks nothing.
         * After calling {@code build()}, this builder is closed and must not be reused: any subsequent
         * call to a builder method (including {@code build()} itself) throws {@link IllegalStateException}.
         *
         * <p>The method combines the primary clauses, set operations, the final {@code ORDER BY},
         * typed pagination, and raw trailing fragments in SQL grammar order and returns the complete statement.
         * A clause that ends inside a line comment once read together with the clauses before it (its quote closes one an
         * earlier clause left open, as in {@code where().append("x = 'a")} with {@code orderBy().append("' -- c")}) is
         * followed by a line feed, like a single fragment; so is each set-operation query and raw trailing fragment, before
         * the next one is appended.
         * Internal {@link StringBuilder} objects are released so that retained clause handles do not
         * pin them.</p>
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
         */
        public String build() {
            try {
                checkNotBuilt();
                reserveBuildCapacity();

                // Whether the merged text may end inside a quote or block comment an earlier clause left open, which a
                // later clause can close to expose a line comment (see afterClauseMerged).
                boolean open = selectClause.fragmentState.mayEndInsideOpenRegion;

                if (fromClause != null && !fromClause.sb.isEmpty()) {
                    if (!selectClause.sb.isEmpty()) {
                        selectClause.sb.append(' ');
                    }

                    selectClause.sb.append(fromClause.sb);
                    open = afterClauseMerged(selectClause.sb, open, fromClause.sb, fromClause.fragmentState);
                }

                if (whereClause != null && !whereClause.sb.isEmpty()) {
                    if (!selectClause.sb.isEmpty()) {
                        selectClause.sb.append(' ');
                    }

                    selectClause.sb.append(whereClause.sb);
                    open = afterClauseMerged(selectClause.sb, open, whereClause.sb, whereClause.fragmentState);
                }

                if (groupByClause != null && !groupByClause.sb.isEmpty()) {
                    if (!selectClause.sb.isEmpty()) {
                        selectClause.sb.append(' ');
                    }

                    selectClause.sb.append(groupByClause.sb);
                    open = afterClauseMerged(selectClause.sb, open, groupByClause.sb, groupByClause.fragmentState);
                }

                if (havingClause != null && !havingClause.sb.isEmpty()) {
                    if (!selectClause.sb.isEmpty()) {
                        selectClause.sb.append(' ');
                    }

                    selectClause.sb.append(havingClause.sb);
                    open = afterClauseMerged(selectClause.sb, open, havingClause.sb, havingClause.fragmentState);
                }

                if (setOperations != null) {
                    open = mergeSetOperations(selectClause.sb, open);
                }

                if (orderByClause != null && !orderByClause.sb.isEmpty()) {
                    if (!selectClause.sb.isEmpty()) {
                        selectClause.sb.append(' ');
                    }

                    selectClause.sb.append(orderByClause.sb);
                    open = afterClauseMerged(selectClause.sb, open, orderByClause.sb, orderByClause.fragmentState);
                }

                // Typed pagination holds no quote or comment delimiter, so the state carries over to the raw parts.
                appendPagination(selectClause.sb);

                if (moreParts != null) {
                    mergeRawParts(selectClause.sb, open);
                }

                final String sql = selectClause.sb.toString();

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
                    whereClause.close();
                    whereClause = null;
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
                    selectClause.close();
                    selectClause = null;
                }
            }
        }

    }

    /**
     * Base class for the typed clause builders ({@link SelectClause}, {@link FromClause},
     * {@link WhereClause}, {@link GroupByClause}, {@link HavingClause}, and {@link OrderByClause}).
     * Holds the shared clause buffer and the closed-state tracking used to release the buffer
     * once the owning {@link Builder#build()} completes.
     */
    static abstract class ClauseBuilder {
        /** The buffer holding this clause's SQL fragments; released (cleared to {@code null}) by {@link #close()}. */
        StringBuilder sb;

        /** Lexical state of {@link #sb} across appended fragments. */
        final FragmentState fragmentState = new FragmentState();

        /** Closed-state marker; set by {@link #close()} when the owning {@link Builder#build()} releases this clause's buffer. */
        private boolean isClosed;

        /**
         * Creates a new clause builder wrapping the given buffer.
         *
         * @param sb the buffer holding this clause's SQL fragments
         */
        ClauseBuilder(final StringBuilder sb) {
            this.sb = sb;
        }

        /**
         * Verifies this clause builder is still open, throwing if it has already been closed.
         *
         * @throws IllegalStateException if this clause builder has already been closed by
         *         {@link Builder#build()} (via {@link #close()})
         */
        final void assertNotClosed() {
            if (isClosed) {
                throw new IllegalStateException("Clause builder has already been closed by build()");
            }
        }

        /**
         * Appends {@code placeholderCount} comma-separated {@code ?} placeholders, with no surrounding
         * prefix/postfix. Shared by the {@code appendPlaceholders(...)} overloads of the clause
         * builders that support placeholders.
         *
         * @param placeholderCount the number of {@code ?} placeholders to append
         */
        final void appendPlaceholderSequence(final int placeholderCount) {
            appendPlaceholderSequence(placeholderCount, 0);
        }

        final void appendPlaceholderSequence(final int placeholderCount, final int trailingCapacity) {
            if (placeholderCount <= 0) {
                return;
            }

            if (placeholderCount <= 30 || placeholderCount == 100 || placeholderCount == 200 || placeholderCount == 300 || placeholderCount == 500
                    || placeholderCount == 1000) {
                final String cached = QueryUtil.placeholders(placeholderCount);

                if (trailingCapacity > 0) {
                    final long needed = (long) sb.length() + cached.length() + trailingCapacity;

                    if (needed <= Integer.MAX_VALUE) {
                        sb.ensureCapacity((int) needed);
                    }
                }

                sb.append(cached);
                return;
            }

            // Pre-grow the buffer once for large non-cached sequences ("?" plus (n - 1) copies of ", ?")
            // plus any immediately following postfix so appending the postfix does not trigger a second resize.
            final long needed = sb.length() + 1L + 3L * (placeholderCount - 1) + trailingCapacity;

            if (needed <= Integer.MAX_VALUE) {
                sb.ensureCapacity((int) needed);
            }

            int remaining = placeholderCount;

            if (remaining >= 1000) {
                final String chunk1000 = QueryUtil.placeholders(1000);
                sb.append(chunk1000);
                remaining -= 1000;

                while (remaining >= 1000) {
                    sb.append(", ").append(chunk1000);
                    remaining -= 1000;
                }

                if (remaining == 0) {
                    return;
                }

                sb.append(", ");
            }

            if (remaining <= 30) {
                sb.append(QueryUtil.placeholders(remaining));
                return;
            }

            sb.append('?');

            for (int i = 1; i < remaining; i++) {
                sb.append(", ?");
            }
        }

        final void appendFramedPlaceholders(final String clauseName, final int placeholderCount, final String prefix, final String postfix) {
            assertNotClosed();
            requireInitializedForPlaceholders(clauseName);
            N.checkArgNotNegative(placeholderCount, cs.placeholderCount);
            N.checkArgNotNull(prefix, cs.prefix);
            N.checkArgNotNull(postfix, cs.postfix);

            if (placeholderCount > 0) {
                appendFragment(sb, fragmentState, prefix);
                appendPlaceholderSequence(placeholderCount, postfix.length() + (postfix.indexOf('-') >= 0 || postfix.indexOf('#') >= 0 ? 1 : 0));
                appendFragment(sb, fragmentState, postfix);
            }
        }

        /**
         * Verifies this clause already holds a first fragment before {@code ?} placeholders are
         * appended, throwing otherwise. Shared by the {@code appendPlaceholders(...)} overloads of the
         * clause builders that support placeholders; {@code clauseName} customizes the error message.
         *
         * @param clauseName the clause keyword used in the error message (e.g. {@code "WHERE"} or {@code "HAVING"})
         * @throws IllegalStateException if this clause has not been initialized by a prior call that
         *         actually appended a condition (e.g. {@code append(...)}, {@code and(...)}, or {@code or(...)})
         */
        final void requireInitializedForPlaceholders(final String clauseName) {
            if (sb.isEmpty()) {
                throw new IllegalStateException(
                        clauseName + " clause must be initialized by append(...), and(...), or or(...) before placeholders can be appended");
            }
        }

        /**
         * Closes this clause builder and releases its buffer.
         * Idempotent: subsequent calls have no effect. After closing, any append operation
         * throws {@link IllegalStateException}.
         */
        final void close() {
            if (isClosed) {
                return;
            }

            isClosed = true;
            // Retained clause handles must not pin the (possibly large) buffer after build().
            sb = null;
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
    public static class SelectClause extends ClauseBuilder {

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
         * @throws IllegalArgumentException if {@code column} is {@code null}, empty, or blank
         */
        public SelectClause append(final String column) {
            assertNotClosed();
            checkSqlFragmentNotBlank(column, "column");

            startClauseFragment(sb, "SELECT ", ", ");

            appendFragment(sb, fragmentState, column);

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
         * @throws IllegalArgumentException if {@code column} or {@code alias} is {@code null}, empty, or blank
         */
        public SelectClause append(final String column, final String alias) {
            assertNotClosed();
            checkSqlFragmentNotBlank(column, "column");
            checkSqlFragmentNotBlank(alias, "alias");

            startClauseFragment(sb, "SELECT ", ", ");

            appendFragment(sb, fragmentState, column).append(" AS ");
            appendFragment(sb, fragmentState, alias);

            return this;
        }

        /**
         * Appends multiple columns to the {@code SELECT} clause.
         * Columns are separated by commas. If the collection is empty, this method does nothing.
         * A non-empty collection is snapshotted before validation and rendering, so both phases
         * observe the same elements even if the supplied collection is live or mutable.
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
         * @throws IllegalArgumentException if a non-empty input yields an empty snapshot, or any
         *                                  snapshotted element is {@code null}, empty, or blank
         */
        public SelectClause append(final Collection<String> columns) {
            assertNotClosed();

            if (N.isEmpty(columns)) {
                return this;
            }

            final String[] columnsSnapshot = copyAndCheckSqlFragmentsNotBlank(columns, "columns");

            startClauseFragment(sb, "SELECT ", ", ");

            appendFragments(sb, fragmentState, columnsSnapshot);

            return this;
        }

        /**
         * Appends multiple columns with their aliases to the {@code SELECT} clause.
         * Each entry in the map represents a column-alias pair. If the map is empty, this method does nothing.
         * Columns are emitted in the map's iteration order, so use a {@link java.util.LinkedHashMap}
         * if a stable column order matters.
         * A non-empty map is snapshotted before validation and rendering.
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
         * @throws IllegalArgumentException if a non-empty input yields an empty snapshot, or any
         *                                  snapshotted key or value is {@code null}, empty, or blank
         */
        public SelectClause append(final Map<String, String> columnAliases) {
            assertNotClosed();

            if (N.isEmpty(columnAliases)) {
                return this;
            }

            final String[] columnAliasesSnapshot = copyAndCheckSqlFragmentMapNotBlank(columnAliases, "columnAliases");

            startClauseFragment(sb, "SELECT ", ", ");

            appendFragmentPairs(sb, fragmentState, columnAliasesSnapshot, " AS ");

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
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank
         */
        public SelectClause appendIf(final boolean b, final String textToAppend) {
            assertNotClosed();

            if (b) {
                checkSqlFragmentNotBlank(textToAppend, "textToAppend");

                startClauseFragment(sb, "SELECT ", ", ");

                appendFragment(sb, fragmentState, textToAppend);
            }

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
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank
         */
        public SelectClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            assertNotClosed();
            checkSqlFragmentNotBlank(textToAppendWhenTrue, "textToAppendWhenTrue");
            checkSqlFragmentNotBlank(textToAppendWhenFalse, "textToAppendWhenFalse");

            startClauseFragment(sb, "SELECT ", ", ");

            if (b) {
                appendFragment(sb, fragmentState, textToAppendWhenTrue);
            } else {
                appendFragment(sb, fragmentState, textToAppendWhenFalse);
            }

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
     * <p>A table, alias or join fragment that opens a {@code /*} block comment without closing it is rejected with
     * {@link IllegalArgumentException}, as is one whose quotes pair with a quote an earlier fragment left open so that
     * the composed clause would end inside a block comment ({@code append("t 'a")} then {@code join("u 'b /*'", "1 = 1")});
     * a rejected call leaves the clause unchanged.</p>
     *
     * <p>Once the owning {@link Builder#build()} completes, this clause is closed: its internal buffer is
     * released and any subsequent operation on it throws {@link IllegalStateException}.</p>
     */
    public static class FromClause extends ClauseBuilder {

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
         * @throws IllegalArgumentException if {@code table} is {@code null}, empty, or blank, or contains an unterminated
         *         block comment
         */
        public FromClause append(final String table) {
            assertNotClosed();
            checkSqlFragmentNotBlank(table, "table");
            checkNoUnterminatedBlockComment(table, "table");

            final int mark = sb.length();
            startClauseFragment(sb, "FROM ", ", ");
            appendFragment(sb, fragmentState, table);
            checkComposedNoUnterminatedBlockComment(mark);

            return this;
        }

        /**
         * Appends a table with an alias to the {@code FROM} clause.
         * The alias can be used to reference the table in other clauses.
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
         *         an unterminated block comment
         */
        public FromClause append(final String table, final String alias) {
            assertNotClosed();
            checkSqlFragmentNotBlank(table, "table");
            checkSqlFragmentNotBlank(alias, "alias");
            checkNoUnterminatedBlockComment(table, "table");
            checkNoUnterminatedBlockComment(alias, "alias");

            final int mark = sb.length();
            startClauseFragment(sb, "FROM ", ", ");
            appendFragment(sb, fragmentState, table).append(' ');
            appendFragment(sb, fragmentState, alias);
            checkComposedNoUnterminatedBlockComment(mark);

            return this;
        }

        /**
         * Appends multiple tables to the {@code FROM} clause.
         * Tables are separated by commas (creating a cross join). If the collection is empty, this method does nothing.
         * A non-empty collection is snapshotted before validation and rendering.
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
         * @throws IllegalArgumentException if a non-empty input yields an empty snapshot, or any
         *                                  snapshotted element is {@code null}, empty, or blank, or contains an
         *                                  unterminated block comment
         */
        public FromClause append(final Collection<String> tables) {
            assertNotClosed();

            if (N.isEmpty(tables)) {
                return this;
            }

            final String[] tablesSnapshot = copyAndCheckSqlFragmentsNotBlank(tables, "tables");

            for (final String table : tablesSnapshot) {
                checkNoUnterminatedBlockComment(table, "Element in tables");
            }

            final int mark = sb.length();
            startClauseFragment(sb, "FROM ", ", ");
            appendFragments(sb, fragmentState, tablesSnapshot);
            checkComposedNoUnterminatedBlockComment(mark);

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
         * @throws IllegalArgumentException if {@code joinExpr} or {@code expr} is {@code null}, empty, or blank, or contains an
         *         unterminated block comment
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
         * @throws IllegalArgumentException if {@code joinExpr} or {@code expr} is {@code null}, empty, or blank, or contains an
         *         unterminated block comment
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
         * @throws IllegalArgumentException if {@code joinExpr} or {@code expr} is {@code null}, empty, or blank, or contains an
         *         unterminated block comment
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
         * @throws IllegalArgumentException if {@code joinExpr} or {@code expr} is {@code null}, empty, or blank, or contains an
         *         unterminated block comment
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
         * @throws IllegalArgumentException if {@code joinExpr} or {@code expr} is {@code null}, empty, or blank, or contains an
         *         unterminated block comment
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
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains an unterminated block comment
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
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains an unterminated block comment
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
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains an unterminated block comment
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
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains an unterminated block comment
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
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains an unterminated block comment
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
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains an unterminated block comment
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
         * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, or contains an unterminated block comment
         */
        public FromClause naturalJoin(final String joinExpr) {
            return appendSingleArgJoin(" NATURAL JOIN ", joinExpr);
        }

        private FromClause appendJoinWithOn(final String joinKeyword, final String joinExpr, final String expr) {
            assertNotClosed();
            requireFromInitialized();
            checkSqlFragmentNotBlank(joinExpr, "joinExpr");
            checkSqlFragmentNotBlank(expr, "expr");
            checkNoUnterminatedBlockComment(joinExpr, "joinExpr");
            checkNoUnterminatedBlockComment(expr, "expr");

            final int mark = sb.length();
            sb.append(joinKeyword);
            appendFragment(sb, fragmentState, joinExpr).append(" ON ");
            appendFragment(sb, fragmentState, expr);
            checkComposedNoUnterminatedBlockComment(mark);

            return this;
        }

        private FromClause appendSingleArgJoin(final String joinKeyword, final String joinExpr) {
            assertNotClosed();
            requireFromInitialized();
            checkSqlFragmentNotBlank(joinExpr, "joinExpr");
            checkNoUnterminatedBlockComment(joinExpr, "joinExpr");

            final int mark = sb.length();
            sb.append(joinKeyword);
            appendFragment(sb, fragmentState, joinExpr);
            checkComposedNoUnterminatedBlockComment(mark);

            return this;
        }

        /**
         * Rolls back the buffer to {@code mark} and rejects a composed {@code FROM} clause when quote pairing
         * across adjacent fragments exposes a {@code /*} opener that neither fragment left unclosed on its own.
         */
        private void checkComposedNoUnterminatedBlockComment(final int mark) {
            // Every fragment was checked on its own, so the composed clause can end inside a block comment only when the
            // recorded state says it may end inside an open region (which covers block comments): skip rescanning the
            // whole clause otherwise, so a FROM holding a "/*" comment does not re-read the buffer on every join.
            if (fragmentState.mayEndInsideOpenRegion && sb.indexOf("/*") >= 0 && QueryUtil.hasUnterminatedBlockComment(sb.toString())) {
                sb.setLength(mark);
                // The rolled-back fragments may have changed the recorded state: derive it again from what remains.
                fragmentState.mayEndInsideOpenRegion = mayEndInsideOpenRegion(sb.toString());
                fragmentState.nextOpenRegionRescan = 0;
                throw new IllegalArgumentException("FROM clause must not contain an unterminated block comment");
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
         * Rejects a table, alias or join fragment that opens a {@code /*} block comment without closing it, as the query
         * builder's {@code from(...)} and {@code join(String)} methods do: {@code appendFragment} terminates only a
         * trailing line comment, so an open block comment would swallow the {@code ON} connector and every clause
         * rendered after the fragment.
         *
         * @param value the non-blank fragment
         * @param argName the argument name used in the exception message
         * @throws IllegalArgumentException if {@code value} contains an unterminated block comment
         */
        private static void checkNoUnterminatedBlockComment(final String value, final String argName) {
            if (QueryUtil.hasUnterminatedBlockComment(value)) {
                throw new IllegalArgumentException(argName + " must not contain an unterminated block comment: " + value);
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
         *         or contains an unterminated block comment
         */
        public FromClause appendIf(final boolean b, final String textToAppend) {
            assertNotClosed();

            if (b) {
                checkSqlFragmentNotBlank(textToAppend, "textToAppend");
                checkNoUnterminatedBlockComment(textToAppend, "textToAppend");

                final int mark = sb.length();
                startClauseFragment(sb, "FROM ", ", ");
                appendFragment(sb, fragmentState, textToAppend);
                checkComposedNoUnterminatedBlockComment(mark);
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
         *         or contains an unterminated block comment (both are checked, whichever is appended)
         */
        public FromClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            assertNotClosed();
            checkSqlFragmentNotBlank(textToAppendWhenTrue, "textToAppendWhenTrue");
            checkSqlFragmentNotBlank(textToAppendWhenFalse, "textToAppendWhenFalse");
            checkNoUnterminatedBlockComment(textToAppendWhenTrue, "textToAppendWhenTrue");
            checkNoUnterminatedBlockComment(textToAppendWhenFalse, "textToAppendWhenFalse");

            final int mark = sb.length();
            startClauseFragment(sb, "FROM ", ", ");
            appendFragment(sb, fragmentState, b ? textToAppendWhenTrue : textToAppendWhenFalse);
            checkComposedNoUnterminatedBlockComment(mark);

            return this;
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
    public static class WhereClause extends ClauseBuilder {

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
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank
         */
        public WhereClause append(final String expr) {
            assertNotClosed();
            checkSqlFragmentNotBlank(expr, "expr");

            startClauseFragment(sb, "WHERE ", " ");

            appendFragment(sb, fragmentState, expr);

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
         * @throws IllegalArgumentException if {@code placeholderCount} is negative
         */
        public WhereClause appendPlaceholders(final int placeholderCount) {
            assertNotClosed();
            requireInitializedForPlaceholders("WHERE");
            N.checkArgNotNegative(placeholderCount, cs.placeholderCount);

            appendPlaceholderSequence(placeholderCount);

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
         * @throws IllegalArgumentException if {@code placeholderCount} is negative, or if {@code prefix} or {@code postfix} is {@code null}
         */
        public WhereClause appendPlaceholders(final int placeholderCount, final String prefix, final String postfix) {
            appendFramedPlaceholders("WHERE", placeholderCount, prefix, postfix);

            return this;
        }

        /**
         * Adds an {@code AND} condition to the {@code WHERE} clause.
         * If no condition has been appended yet (by {@link #append(String)} or any other method), this acts as the
         * first condition and emits {@code WHERE cond} with no leading {@code AND}.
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
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank
         */
        public WhereClause and(final String expr) {
            assertNotClosed();
            checkSqlFragmentNotBlank(expr, "expr");

            if (sb.isEmpty()) {
                sb.append("WHERE ");
            } else {
                sb.append(" AND ");
            }

            appendFragment(sb, fragmentState, expr);

            return this;
        }

        /**
         * Adds an {@code OR} condition to the {@code WHERE} clause.
         * If no condition has been appended yet (by {@link #append(String)} or any other method), this acts as the
         * first condition and emits {@code WHERE cond} with no leading {@code OR}.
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
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank
         */
        public WhereClause or(final String expr) {
            assertNotClosed();
            checkSqlFragmentNotBlank(expr, "expr");

            if (sb.isEmpty()) {
                sb.append("WHERE ");
            } else {
                sb.append(" OR ");
            }

            appendFragment(sb, fragmentState, expr);

            return this;
        }

        /**
         * Conditionally appends a string to the {@code WHERE} clause based on a boolean condition.
         * The string is only appended if the condition is true.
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
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank
         */
        public WhereClause appendIf(final boolean b, final String textToAppend) {
            assertNotClosed();

            if (b) {
                checkSqlFragmentNotBlank(textToAppend, "textToAppend");

                startClauseFragment(sb, "WHERE ", " ");

                appendFragment(sb, fragmentState, textToAppend);
            }

            return this;
        }

        /**
         * Appends one of two strings to the {@code WHERE} clause based on a boolean condition.
         * Always appends something, choosing between two options based on the condition.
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
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank
         */
        public WhereClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            assertNotClosed();
            checkSqlFragmentNotBlank(textToAppendWhenTrue, "textToAppendWhenTrue");
            checkSqlFragmentNotBlank(textToAppendWhenFalse, "textToAppendWhenFalse");

            startClauseFragment(sb, "WHERE ", " ");

            if (b) {
                appendFragment(sb, fragmentState, textToAppendWhenTrue);
            } else {
                appendFragment(sb, fragmentState, textToAppendWhenFalse);
            }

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
    public static class GroupByClause extends ClauseBuilder {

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
         * @param propOrColumnName the property or column name to group by (must not be {@code null}, empty, or blank)
         * @return this {@link GroupByClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, or blank
         */
        public GroupByClause append(final String propOrColumnName) {
            assertNotClosed();
            checkSqlFragmentNotBlank(propOrColumnName, "propOrColumnName");

            startClauseFragment(sb, "GROUP BY ", ", ");

            appendFragment(sb, fragmentState, propOrColumnName);

            return this;
        }

        /**
         * Appends multiple columns to the {@code GROUP BY} clause.
         * Columns are separated by commas. If the collection is empty, this method does nothing.
         * A non-empty collection is snapshotted before validation and rendering.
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
         * @throws IllegalArgumentException if a non-empty input yields an empty snapshot, or any
         *                                  snapshotted element is {@code null}, empty, or blank
         */
        public GroupByClause append(final Collection<String> columns) {
            assertNotClosed();

            if (N.isEmpty(columns)) {
                return this;
            }

            final String[] columnsSnapshot = copyAndCheckSqlFragmentsNotBlank(columns, "columns");

            startClauseFragment(sb, "GROUP BY ", ", ");

            appendFragments(sb, fragmentState, columnsSnapshot);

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
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank
         */
        public GroupByClause appendIf(final boolean b, final String textToAppend) {
            assertNotClosed();

            if (b) {
                checkSqlFragmentNotBlank(textToAppend, "textToAppend");

                startClauseFragment(sb, "GROUP BY ", ", ");

                appendFragment(sb, fragmentState, textToAppend);
            }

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
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank
         */
        public GroupByClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            assertNotClosed();
            checkSqlFragmentNotBlank(textToAppendWhenTrue, "textToAppendWhenTrue");
            checkSqlFragmentNotBlank(textToAppendWhenFalse, "textToAppendWhenFalse");

            startClauseFragment(sb, "GROUP BY ", ", ");

            if (b) {
                appendFragment(sb, fragmentState, textToAppendWhenTrue);
            } else {
                appendFragment(sb, fragmentState, textToAppendWhenFalse);
            }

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
    public static class HavingClause extends ClauseBuilder {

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
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank
         */
        public HavingClause append(final String expr) {
            assertNotClosed();
            checkSqlFragmentNotBlank(expr, "expr");

            startClauseFragment(sb, "HAVING ", " ");

            appendFragment(sb, fragmentState, expr);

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
         * @throws IllegalArgumentException if {@code placeholderCount} is negative
         */
        public HavingClause appendPlaceholders(final int placeholderCount) {
            assertNotClosed();
            requireInitializedForPlaceholders("HAVING");
            N.checkArgNotNegative(placeholderCount, cs.placeholderCount);

            appendPlaceholderSequence(placeholderCount);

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
         * @throws IllegalArgumentException if {@code placeholderCount} is negative, or if {@code prefix} or {@code postfix} is {@code null}
         */
        public HavingClause appendPlaceholders(final int placeholderCount, final String prefix, final String postfix) {
            appendFramedPlaceholders("HAVING", placeholderCount, prefix, postfix);

            return this;
        }

        /**
         * Adds an {@code AND} condition to the {@code HAVING} clause.
         * If no condition has been appended yet (by {@link #append(String)} or any other method), this acts as the
         * first condition and emits {@code HAVING cond} with no leading {@code AND}.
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
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank
         */
        public HavingClause and(final String expr) {
            assertNotClosed();
            checkSqlFragmentNotBlank(expr, "expr");

            if (sb.isEmpty()) {
                sb.append("HAVING ");
            } else {
                sb.append(" AND ");
            }

            appendFragment(sb, fragmentState, expr);

            return this;
        }

        /**
         * Adds an {@code OR} condition to the {@code HAVING} clause.
         * If no condition has been appended yet (by {@link #append(String)} or any other method), this acts as the
         * first condition and emits {@code HAVING cond} with no leading {@code OR}.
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
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank
         */
        public HavingClause or(final String expr) {
            assertNotClosed();
            checkSqlFragmentNotBlank(expr, "expr");

            if (sb.isEmpty()) {
                sb.append("HAVING ");
            } else {
                sb.append(" OR ");
            }

            appendFragment(sb, fragmentState, expr);

            return this;
        }

        /**
         * Conditionally appends a string to the {@code HAVING} clause based on a boolean condition.
         * The string is only appended if the condition is true.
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
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank
         */
        public HavingClause appendIf(final boolean b, final String textToAppend) {
            assertNotClosed();

            if (b) {
                checkSqlFragmentNotBlank(textToAppend, "textToAppend");

                startClauseFragment(sb, "HAVING ", " ");

                appendFragment(sb, fragmentState, textToAppend);
            }

            return this;
        }

        /**
         * Appends one of two strings to the {@code HAVING} clause based on a boolean condition.
         * Always appends something, choosing between two options based on the condition.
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
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank
         */
        public HavingClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            assertNotClosed();
            checkSqlFragmentNotBlank(textToAppendWhenTrue, "textToAppendWhenTrue");
            checkSqlFragmentNotBlank(textToAppendWhenFalse, "textToAppendWhenFalse");

            startClauseFragment(sb, "HAVING ", " ");

            if (b) {
                appendFragment(sb, fragmentState, textToAppendWhenTrue);
            } else {
                appendFragment(sb, fragmentState, textToAppendWhenFalse);
            }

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
    public static class OrderByClause extends ClauseBuilder {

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
         * @param propOrColumnName the property or column name with optional {@code ASC}/{@code DESC} (must not be {@code null}, empty, or blank)
         * @return this {@link OrderByClause} instance for method chaining
         * @throws IllegalStateException if this clause builder has already been closed by {@code build()}
         * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, or blank
         */
        public OrderByClause append(final String propOrColumnName) {
            assertNotClosed();
            checkSqlFragmentNotBlank(propOrColumnName, "propOrColumnName");

            startClauseFragment(sb, "ORDER BY ", ", ");

            appendFragment(sb, fragmentState, propOrColumnName);

            return this;
        }

        /**
         * Appends multiple columns to the {@code ORDER BY} clause.
         * Columns are separated by commas. Sort direction can be included with each column.
         * If the collection is empty, this method does nothing.
         * A non-empty collection is snapshotted before validation and rendering.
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
         * @throws IllegalArgumentException if a non-empty input yields an empty snapshot, or any
         *                                  snapshotted element is {@code null}, empty, or blank
         */
        public OrderByClause append(final Collection<String> columns) {
            assertNotClosed();

            if (N.isEmpty(columns)) {
                return this;
            }

            final String[] columnsSnapshot = copyAndCheckSqlFragmentsNotBlank(columns, "columns");

            startClauseFragment(sb, "ORDER BY ", ", ");

            appendFragments(sb, fragmentState, columnsSnapshot);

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
         * @throws IllegalArgumentException if {@code b} is {@code true} and {@code textToAppend} is {@code null}, empty, or blank
         */
        public OrderByClause appendIf(final boolean b, final String textToAppend) {
            assertNotClosed();

            if (b) {
                checkSqlFragmentNotBlank(textToAppend, "textToAppend");

                startClauseFragment(sb, "ORDER BY ", ", ");

                appendFragment(sb, fragmentState, textToAppend);
            }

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
         * @throws IllegalArgumentException if {@code textToAppendWhenTrue} or {@code textToAppendWhenFalse} is {@code null}, empty, or blank
         */
        public OrderByClause appendIfOrElse(final boolean b, final String textToAppendWhenTrue, final String textToAppendWhenFalse) {
            assertNotClosed();
            checkSqlFragmentNotBlank(textToAppendWhenTrue, "textToAppendWhenTrue");
            checkSqlFragmentNotBlank(textToAppendWhenFalse, "textToAppendWhenFalse");

            startClauseFragment(sb, "ORDER BY ", ", ");

            if (b) {
                appendFragment(sb, fragmentState, textToAppendWhenTrue);
            } else {
                appendFragment(sb, fragmentState, textToAppendWhenFalse);
            }

            return this;
        }
    }
}
