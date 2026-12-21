/*
 * Copyright (C) 2015 HaiYang Li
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
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.IntPredicate;

import com.landawn.abacus.util.IntList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * A utility class for parsing SQL statements into lexical SQL tokens.
 * This parser recognizes SQL keywords, operators, identifiers, and various SQL-specific
 * separators while preserving the structure and meaning of the SQL statement.
 *
 * <p>Tokenization details:</p>
 * <ul>
 *   <li>Single-quoted, double-quoted, backtick-quoted and square-bracket-quoted
 *       strings/identifiers are kept as a single token. Doubled-quote escapes ({@code ''},
 *       {@code ""}, {@code ``}, {@code ]]}) are recognized inside their respective quoted
 *       regions; backslash escaping is additionally recognized inside single-, double- and
 *       backtick-quoted regions, but not inside square-bracket identifiers (where only
 *       {@code ]]} escapes a bracket). Oracle alternative literals such as {@code q'[it's a test]'}
 *       and {@code NQ'!it's a test!'} end at their matching delimiter and apostrophe.
 *       A complete alternative literal takes precedence. Otherwise ordinary typed strings such as
 *       {@code q''}, {@code q'ordinary'} and {@code q'-42'} end at their closing apostrophe.</li>
 *   <li>Comments are normally stripped: line comments ({@code -- ...}), MySQL hash comments
 *       ({@code # ...}), and block comments ({@code /* ... *}{@code /}) are discarded.
 *       Exception: block comments are retained as tokens when the SQL begins
 *       (case-insensitively) with the marker {@code "-- Keep comments"}; line and hash
 *       comments are always discarded regardless of this marker.
 *       A subscript glued to an identifier (including a combining mark or supplementary letter)
 *       or MyBatis binding, such as {@code ARRAY[1, 2]} or {@code #{array}[1]}, a group continuing that
 *       subscript chain, or a standalone group beginning with a named/positional marker is emitted as one token;
 *       nested block comments and dash-line comments inside it are preserved, and their quotes and brackets do not
 *       affect the subscript's closing boundary. A chain may continue across whitespace and comments
 *       ({@code x[1] [2]}). These standalone groups follow the PostgreSQL subscript reading even though
 *       SQL Server would read them as bracket-quoted identifiers; a SQL Server identifier that begins
 *       with {@code :} or {@code ?} and contains a comment opener, such as {@code [:a/*]}, is therefore
 *       tokenized up to its matching subscript bracket rather than its first {@code ]}.
 *       A qualifying dot or a JSON entry separator keeps the bracketed identifier interpretation
 *       even across comments or whitespace ({@code t. [:a/*]}, {@code JSON_OBJECT(:key : [?--])}).
 *       Outside these subscript groups, block comments end at the first closing delimiter. PostgreSQL
 *       dollar-quoting ({@code $$...$$}) is not supported by the tokenizer at top level; inside such a subscript group
 *       a dollar-quoted literal is skipped, so its brackets do not end the group ({@code x[$$]$$]} is one token).</li>
 *   <li>With the built-in separator configuration, ASCII space, horizontal tab, line feed,
 *       carriage return, and form feed are whitespace separators. Runs of those characters between
 *       emitted tokens are collapsed into a single space token ({@code " "}); leading whitespace
 *       before the very first emitted token is dropped, while trailing whitespace after the last
 *       non-space token yields a final {@code " "} token.</li>
 *   <li>Multi-character operators (e.g. {@code >=}, {@code <>}, {@code ->>}, PostgreSQL
 *       {@code #-} and {@code @?}) are emitted
 *       as single tokens. Additional separators can be configured without global mutation by using
 *       {@link TokenizerConfig#builder()} and an instance-scoped {@link Tokenizer}.</li>
 *   <li>iBatis/MyBatis {@code #{...}} markers and configured PostgreSQL hash operators are
 *       not mistaken for hash comments. A marker retains its opening {@code #} even when
 *       adjacent to an operator, so {@code doc ?#{key}} contains a {@code ?} and a {@code #{key}}.</li>
 *   <li>{@code #} or {@code ##} that opens a hash-prefixed identifier (e.g. a SQL Server
 *       local or global temp-table name appearing
 *       after {@code FROM}, {@code JOIN}, {@code CROSS APPLY}, {@code OUTER APPLY}, {@code INTO},
 *       {@code UPDATE} or {@code TABLE}, as the source after the {@code USING} of a {@code MERGE},
 *       or in the target position after {@code INSERT}, {@code UPDATE}, {@code DELETE} or {@code MERGE} and
 *       an optional {@code TOP} clause,
 *       allowing intervening whitespace or comments and optional qualifiers such as
 *       {@code dbo.#t}, {@code tempdb..#t}, {@code .dbo.#t} or {@code [server].[db].[dbo].##t}, including as a later element of a
 *       comma-separated list governed by one of those keywords, e.g. {@code "FROM #t1, ##t2"},
 *       even when block or line comments appear within or between earlier list elements, or an earlier element ends
 *       with SQL Server table hints {@code WITH (NOLOCK)}, a {@code TABLESAMPLE (...) [REPEATABLE (...)]} clause or an alias column list)
 *       is treated as part of the identifier, not as a hash comment or separator. Any other
 *       {@code #name}, such as a temp-table-qualified column {@code #t.a} in a select list,
 *       starts a hash comment. After a joined table the list scan recognizes equalities
 *       (including {@code a.id = :id}), parenthesized predicates and combinations of these with
 *       {@code AND} or {@code OR}. Enclose other predicates in parentheses before a hash-prefixed
 *       table, as in {@code JOIN b ON (a.created < b.created), #t}.</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * String sql = "SELECT * FROM users WHERE age > 25 ORDER BY name";
 * List<String> tokens = SqlParser.tokenize(sql);
 * // Result: ["SELECT", " ", "*", " ", "FROM", " ", "users", " ", "WHERE", " ", "age", " ", ">", " ", "25", " ", "ORDER", " ", "BY", " ", "name"]
 *
 * SqlParser.Tokenizer postgresTokenizer = SqlParser.tokenizer(
 *         SqlParser.TokenizerConfig.builder().withSeparator("::").build());
 * List<String> postgresTokens = postgresTokenizer.tokenize("payload::jsonb");
 * // Result: ["payload", "::", "jsonb"]
 * }</pre>
 *
 * <p id="query-classification"><b>Query classification:</b> the {@link #isSelectQuery(String)},
 * {@link #isInsertQuery(String)}, {@link #isUpdateQuery(String)}, {@link #isDeleteQuery(String)},
 * {@link #isInsertOrReplaceQuery(String)}, {@link #isSyntacticallyReadQuery(String)} and
 * {@link #isReadOrInsertQuery(String)} predicates classify a statement as summarized below. Each cell shows
 * whether the predicate in that column returns {@code true} (Y) or {@code false} (N) for the statement
 * kind in that row. A syntactically read statement usually also qualifies as read-or-insert, but this implication
 * is not guaranteed: {@link #isReadOrInsertQuery(String)} additionally scans for upsert clauses
 * ({@code ON DUPLICATE KEY UPDATE}, {@code ON CONFLICT DO UPDATE}), for {@code INSERT OVERWRITE}/{@code INSERT OR REPLACE}/
 * {@code INSERT ... REPLACE WHERE}, and for a procedure invocation feeding an {@code INSERT}, and those scans are not restricted to statement-start
 * positions. They can therefore reject text that is not valid SQL, and also valid SQL that uses {@code INSERT} as an
 * unquoted identifier, such as PostgreSQL's {@code SELECT insert overwrite FROM t} (a column {@code insert} aliased
 * {@code overwrite}), which {@link #isSyntacticallyReadQuery(String)} accepts. Read-or-insert statements are not
 * necessarily syntactically read statements either, for example a plain {@code INSERT}.</p>
 * <table>
 * <caption>{@code SqlParser} query-classification predicates by statement kind</caption>
 * <tr>
 *   <th>Operation (leading keyword / clause)</th>
 *   <th>{@code isSelectQuery}</th>
 *   <th>{@code isInsertQuery}</th>
 *   <th>{@code isUpdateQuery}</th>
 *   <th>{@code isDeleteQuery}</th>
 *   <th>{@code isInsertOrReplaceQuery}</th>
 *   <th>{@code isSyntacticallyReadQuery}</th>
 *   <th>{@code isReadOrInsertQuery}</th>
 * </tr>
 * <tr><td>{@code SELECT}</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>Y</td><td>Y</td></tr>
 * <tr><td>{@code SELECT ... INTO}</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td></tr>
 * <tr><td>{@code SELECT ... INTO OUTFILE} / {@code INTO DUMPFILE} (MySQL, before or after {@code FROM})</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td></tr>
 * <tr><td>{@code SELECT} reading a parenthesized {@code UPDATE} / {@code DELETE} / {@code MERGE} / {@code REPLACE} (DB2/H2
 *     {@code FROM OLD|NEW|FINAL TABLE (...)}, SQL Server {@code FROM (... OUTPUT ...) AS d})</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td></tr>
 * <tr><td>{@code SELECT} reading a parenthesized {@code INSERT} (DB2/H2 {@code FROM FINAL TABLE (INSERT ...)})</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td><td>Y</td></tr>
 * <tr><td>{@code SELECT} reading a bracketed {@code UPDATE} / {@code DELETE} / {@code UPSERT} {@code ... RETURNING}, a bracketed
 *     {@code WITH} / {@code EXPLAIN} with a data-change verb, or a bracketed upsert (CockroachDB {@code FROM [DELETE ... RETURNING *]}; matched
 *     in the raw text, even inside a literal or comment)</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td></tr>
 * <tr><td>{@code SELECT} reading a bracketed {@code INSERT ... RETURNING} (CockroachDB)</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td><td>Y</td></tr>
 * <tr><td>{@code INSERT}</td><td>N</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>Y</td></tr>
 * <tr><td>{@code INSERT OR REPLACE}</td><td>N</td><td>Y</td><td>N</td><td>N</td><td>Y</td><td>N</td><td>N</td></tr>
 * <tr><td>{@code INSERT ... ON DUPLICATE KEY UPDATE}</td><td>N</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td></tr>
 * <tr><td>{@code INSERT ... ON CONFLICT ... DO UPDATE}</td><td>N</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td></tr>
 * <tr><td>{@code INSERT ... ON CONFLICT ... DO NOTHING}</td><td>N</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>Y</td></tr>
 * <tr><td>{@code INSERT OVERWRITE}</td><td>N</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td></tr>
 * <tr><td>{@code UPDATE}</td><td>N</td><td>N</td><td>Y</td><td>N</td><td>N</td><td>N</td><td>N</td></tr>
 * <tr><td>{@code DELETE}</td><td>N</td><td>N</td><td>N</td><td>Y</td><td>N</td><td>N</td><td>N</td></tr>
 * <tr><td>{@code MERGE} / {@code REPLACE} / {@code TRUNCATE} / {@code CREATE} / {@code ALTER} / {@code DROP}</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td></tr>
 * <tr><td>{@code CALL} / JDBC {@code {call ...}} / {@code EXEC} / {@code EXECUTE}</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td><td>N</td></tr>
 * </table>
 *
 * <p>Classification methods inspect SQL text only. They do not resolve functions, triggers,
 * permissions, transaction state, or vendor-specific semantics and therefore are not a security
 * boundary or a guarantee that executing accepted SQL cannot change database state. Enforce such
 * guarantees with database privileges and read-only transactions or connections.</p>
 *
 */
public final class SqlParser {

    private static final String KEEP_COMMENTS = "-- Keep comments";

    private static final char TAB = '\t';

    private static final char ENTER = '\n';

    private static final char ENTER_2 = '\r';

    private static final char FORM_FEED = '\f';

    private static final String[] hashIdentifierContextKeywords = { SK.FROM, SK.JOIN, SK.INTO, SK.UPDATE, "TABLE" };
    private static final String[] hashIdentifierDmlTargetKeywords = { "INSERT", "UPDATE", "DELETE", "MERGE" };

    private static final String[] EMPTY_STRING_ARRAY = new String[0];

    private static Set<String> defaultSeparators() {
        final Set<String> separators = new LinkedHashSet<>();

        separators.add(String.valueOf(TAB));
        separators.add(String.valueOf(ENTER));
        separators.add(String.valueOf(ENTER_2));
        separators.add(String.valueOf(FORM_FEED));
        separators.add(" ");
        separators.add("?");
        separators.add(",");
        separators.add("~");
        separators.add("!");
        separators.add("@");
        separators.add("^");
        // Registered as a separator, but a bare '#' is in practice always consumed
        // as a MySQL hash comment (or merged into a hash-prefixed identifier / #{...} marker) by the
        // scanners before the separator branch, except for an operator immediately before a binding (##{key}).
        separators.add("#");
        separators.add("!!");
        separators.add(";");
        separators.add("(");
        separators.add(")");
        separators.add("=");
        separators.add("==");
        separators.add(":=");
        separators.add("^=");
        separators.add("~=");
        separators.add("+=");
        separators.add("-=");
        separators.add("*=");
        separators.add("/=");
        separators.add("%=");
        separators.add("&=");
        separators.add("|=");
        separators.add("!=");
        separators.add("<>");
        separators.add("!<");
        separators.add("!>");
        separators.add(">");
        separators.add(">>");
        separators.add(">=");
        separators.add("@>");
        separators.add("&>");
        separators.add(">^");
        separators.add("<");
        separators.add("<<");
        separators.add("<=");
        separators.add("<@");
        separators.add("&<");
        separators.add("<^");
        separators.add("+");
        separators.add("-");
        separators.add("%");
        separators.add("/");
        separators.add("*");
        separators.add("&");
        separators.add("&&");
        separators.add("|");
        separators.add("||");
        separators.add("|/");
        separators.add("||/");
        separators.add("->");
        separators.add("#>");
        separators.add("#>>");
        separators.add("#-");
        separators.add("##");
        separators.add("@?");
        separators.add("@@");
        separators.add("@-@");
        separators.add("@@@");
        separators.add("->>");
        separators.add("<->");
        separators.add("<=>");
        separators.add(">>=");
        separators.add("<<=");
        separators.add("<<|");
        separators.add("&<|");
        separators.add("|&>");
        separators.add("|>>");
        separators.add("(+)");
        separators.add("?#");
        separators.add("?-");
        separators.add("?&");
        separators.add("?|");
        separators.add("?-|");
        separators.add("?||");
        separators.add("~*");
        separators.add("!~");
        separators.add("!~*");
        separators.add("^-=");
        separators.add("|*=");

        return separators;
    }

    private static final Map<String, String[]> compositeTokens = buildCompositeTokens();

    private static Map<String, String[]> buildCompositeTokens() {
        final Map<String, String[]> tokens = new HashMap<>(64);

        tokens.put(SK.LEFT_JOIN, new String[] { "LEFT", "JOIN" });
        tokens.put(SK.RIGHT_JOIN, new String[] { "RIGHT", "JOIN" });
        tokens.put(SK.FULL_JOIN, new String[] { "FULL", "JOIN" });
        tokens.put(SK.CROSS_JOIN, new String[] { "CROSS", "JOIN" });
        tokens.put(SK.NATURAL_JOIN, new String[] { "NATURAL", "JOIN" });
        tokens.put(SK.INNER_JOIN, new String[] { "INNER", "JOIN" });
        tokens.put(SK.GROUP_BY, new String[] { "GROUP", "BY" });
        tokens.put(SK.ORDER_BY, new String[] { "ORDER", "BY" });
        tokens.put(SK.FOR_UPDATE, new String[] { "FOR", "UPDATE" });
        tokens.put(SK.FETCH_FIRST, new String[] { "FETCH", "FIRST" });
        tokens.put(SK.FETCH_NEXT, new String[] { "FETCH", "NEXT" });
        tokens.put(SK.ROWS_ONLY, new String[] { "ROWS", "ONLY" });
        tokens.put(SK.UNION_ALL, new String[] { "UNION", "ALL" });
        tokens.put(SK.IS_NOT, new String[] { "IS", "NOT" });
        tokens.put(SK.IS_NULL, new String[] { "IS", "NULL" });
        tokens.put(SK.IS_NOT_NULL, new String[] { "IS", "NOT", "NULL" });
        tokens.put(SK.IS_EMPTY, new String[] { "IS", "EMPTY" });
        tokens.put(SK.IS_NOT_EMPTY, new String[] { "IS", "NOT", "EMPTY" });
        tokens.put(SK.IS_BLANK, new String[] { "IS", "BLANK" });
        tokens.put(SK.IS_NOT_BLANK, new String[] { "IS", "NOT", "BLANK" });
        tokens.put(SK.NOT_IN, new String[] { "NOT", "IN" });
        tokens.put(SK.NOT_EXISTS, new String[] { "NOT", "EXISTS" });
        tokens.put(SK.NOT_LIKE, new String[] { "NOT", "LIKE" });
        tokens.put(SK.PARTITION_BY, new String[] { "PARTITION", "BY" });

        final List<String> list = new ArrayList<>(tokens.keySet());

        for (String e : list) {
            e = e.toLowerCase(Locale.ROOT);

            if (!tokens.containsKey(e)) {
                tokens.put(e, splitTokenComponents(e));
            }

            e = e.toUpperCase(Locale.ROOT);

            if (!tokens.containsKey(e)) {
                tokens.put(e, splitTokenComponents(e));
            }
        }

        return Map.copyOf(tokens);
    }

    private static final TokenizerConfig DEFAULT_TOKENIZER_CONFIG = new TokenizerConfig(defaultSeparators(), false);

    private static final Tokenizer DEFAULT_TOKENIZER = new Tokenizer(DEFAULT_TOKENIZER_CONFIG);

    private SqlParser() {
    }

    /**
     * Splits a search token on every Java/SQL whitespace character rather than only a literal
     * space. Empty components are omitted so differently formatted composite keywords such as
     * {@code "ORDER  BY"}, {@code "ORDER\tBY"}, and {@code "ORDER\nBY"} are equivalent.
     * Keep the whitespace/component rule in sync with {@link #hasMultipleTokenComponents(String)}.
     */
    private static String[] splitTokenComponents(final String token) {
        final List<String> components = new ArrayList<>();
        final int length = token.length();
        int start = 0;

        while (start < length) {
            while (start < length && Character.isWhitespace(token.charAt(start))) {
                start++;
            }

            if (start >= length) {
                break;
            }

            int end = start + 1;

            while (end < length && !Character.isWhitespace(token.charAt(end))) {
                end++;
            }

            components.add(token.substring(start, end));
            start = end;
        }

        return components.toArray(EMPTY_STRING_ARRAY);
    }

    /**
     * Starts a configuration builder initialized with the built-in SQL separators.
     * Changes made through the builder are instance-scoped and do not affect the static parser.
     *
     * @return a builder initialized with the default separators
     * @deprecated use {@link TokenizerConfig#builder()}; builder creation belongs to the type being built
     */
    @Deprecated
    public static TokenizerConfig.Builder tokenizerConfigBuilder() {
        return TokenizerConfig.builder();
    }

    /**
     * Returns the immutable configuration used by the static parsing methods.
     *
     * @return the default tokenizer configuration
     */
    public static TokenizerConfig defaultTokenizerConfig() {
        return DEFAULT_TOKENIZER_CONFIG;
    }

    /**
     * Returns the default tokenizer using the built-in separator configuration.
     *
     * @return a tokenizer using {@link #defaultTokenizerConfig()}
     */
    public static Tokenizer tokenizer() {
        return DEFAULT_TOKENIZER;
    }

    /**
     * Creates an instance-scoped tokenizer. The supplied immutable configuration is retained and
     * never changes process-wide parsing behavior.
     *
     * <p><b>Usage example</b></p>
     * <pre>{@code
     * var config = SqlParser.TokenizerConfig.builder().withSeparator("+~+").build();
     * var tokenizer = SqlParser.tokenizer(config);
     * tokenizer.tokenize("a+~+b"); // ["a", "+~+", "b"]
     * SqlParser.tokenize("a+~+b"); // ["a", "+", "~", "+", "b"]
     * }</pre>
     *
     * @param tokenizerConfig the tokenizer configuration; must not be {@code null}
     * @return a tokenizer bound to the supplied configuration
     * @throws IllegalArgumentException if {@code tokenizerConfig} is {@code null}
     */
    public static Tokenizer tokenizer(final TokenizerConfig tokenizerConfig) {
        N.checkArgNotNull(tokenizerConfig, cs.tokenizerConfig);
        return new Tokenizer(tokenizerConfig);
    }

    /**
     * Creates a cursor that scans the SQL once with the default separator configuration.
     * A cursor shares lexical context between tokens and exposes their source bounds without
     * allocating their text unless {@link TokenCursor#token()} is called.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "SELECT value -- tail\nFROM #temp";
     * SqlParser.TokenCursor cursor = SqlParser.cursor(sql);
     * while (cursor.next()) {
     *     System.out.append(sql, cursor.startIndex(), cursor.endIndex()).println();   // SELECT, value, FROM and #temp on separate lines
     * }
     * }</pre>
     *
     * @param sql the SQL statement to scan; must not be {@code null}
     * @return a new cursor positioned before the first token
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     * @see Tokenizer#cursor(String)
     */
    public static TokenCursor cursor(final String sql) {
        N.checkArgNotNull(sql, cs.sql);
        return new TokenCursor(sql, DEFAULT_TOKENIZER_CONFIG);
    }

    /**
     * Immutable separator configuration for {@link Tokenizer}. Instances are created with
     * {@link #builder()} or derived with {@link #toBuilder()}, and can safely be shared between threads.
     *
     * <p>SQL lexical structure takes precedence over configured separators: quoted regions remain
     * whole tokens, comments are skipped, the {@code #} of a MyBatis {@code #{...}} parameter marker
     * never starts a comment, and a contextually recognized hash-prefixed identifier remains an
     * identifier. Separators are recognized outside those constructs, with the longest configured
     * match winning; a marker's braces are not such a construct, so a separator inside them still
     * splits the marker ({@code #{id,jdbcType=INTEGER}} yields <code>#&#123;id</code>, {@code ,},
     * {@code jdbcType}, {@code =} and <code>INTEGER&#125;</code>). Matching is a
     * literal character-sequence comparison at every position outside those constructs and does not
     * check identifier boundaries: a letter-bearing separator such as {@code "AND"} therefore also
     * splits {@code bAND} into {@code b} and {@code AND}, while {@code and} in another case is not a
     * separator at all (see {@link SqlParser#indexOfToken(String, String, int, boolean)} for the
     * case-insensitive search fallback). A configured
     * multi-character separator beginning with whitespace is emitted as a complete token before
     * ordinary whitespace skipping is considered, by tokenization, next-token scanning, token bounds
     * and token search alike; searching for such a separator requires its exact spelling, including the
     * leading whitespace. Exception: {@code nextToken}, {@code nextTokenEndIndex} and {@code indexOfToken}
     * consume the line terminator that ends a {@code --} or {@code #} line comment, so a whitespace separator
     * (or a separator beginning with one) immediately after a line comment is not reported by them, although
     * {@code tokenize} emits it.</p>
     */
    public static final class TokenizerConfig {
        private static final Comparator<String> LONGEST_SEPARATOR_FIRST = Comparator.comparingInt(String::length).reversed();
        private static final byte SINGLE_SEPARATOR = 1;
        private static final byte SPECIAL_START = 2;

        private final Set<String> separators;
        private final int maxSeparatorLength;
        // Reuse the single-character table's storage for lexical flags: ordinary ASCII characters
        // need no separator lookup, while quotes/comments remain special even if separators omit them.
        private final byte[] asciiCharacterKinds;
        private final Set<Character> nonAsciiSingleCharSeparators;
        private final String[][] asciiMultiCharSeparators;
        private final Map<Character, String[]> nonAsciiMultiCharSeparators;
        // No configured separator starts with a non-ASCII character (the built-in configuration), so every such
        // character outside quotes and comments is part of a word and the tokenizers skip the separator lookups.
        private final boolean hasNonAsciiSeparators;

        /**
         * Case-variant configured separators that can actually match as single tokens.
         * Pure-ASCII entries are stored lower-cased in {@link #asciiCaseInsensitiveSeparators} for O(1)
         * lookup; any non-ASCII case-variant entries (for example dotted/dotless I or final sigma, where
         * {@link String#CASE_INSENSITIVE_ORDER} is non-transitive) are kept in {@link #nonAsciiCaseInsensitiveSeparators}
         * and matched with {@link String#equalsIgnoreCase(String)}.
         */
        private final Set<String> asciiCaseInsensitiveSeparators;
        private final String[] nonAsciiCaseInsensitiveSeparators;

        // Split once per configuration, never once per candidate or component during a token search.
        private final Map<String, String[]> compoundSeparators;

        // Non-empty whitespace-split parts of every matchable multi-char separator containing whitespace (e.g. " BY" -> ["BY"], "order by" -> ["order", "by"]).
        private final Map<String, String[]> whitespaceSeparatorParts;

        /**
         * Whether the read gates treat a top-level statement verb that follows another statement without a
         * {@code ;} (a SQL Server batch) as the start of a new statement. Off by default.
         */
        private final boolean semicolonlessBatches;

        /**
         * Precomputed: the config is immutable, and SqlDialect.hashCode (hence every Dsl.forDialect lookup) would otherwise
         * re-hash every separator on each call.
         */
        private final int hashCode;

        private TokenizerConfig(final TokenizerConfig source, final boolean semicolonlessBatches) {
            separators = source.separators;
            maxSeparatorLength = source.maxSeparatorLength;
            asciiCharacterKinds = source.asciiCharacterKinds;
            nonAsciiSingleCharSeparators = source.nonAsciiSingleCharSeparators;
            asciiMultiCharSeparators = source.asciiMultiCharSeparators;
            nonAsciiMultiCharSeparators = source.nonAsciiMultiCharSeparators;
            hasNonAsciiSeparators = source.hasNonAsciiSeparators;
            asciiCaseInsensitiveSeparators = source.asciiCaseInsensitiveSeparators;
            nonAsciiCaseInsensitiveSeparators = source.nonAsciiCaseInsensitiveSeparators;
            compoundSeparators = source.compoundSeparators;
            whitespaceSeparatorParts = source.whitespaceSeparatorParts;
            this.semicolonlessBatches = semicolonlessBatches;
            hashCode = 31 * separators.hashCode() + Boolean.hashCode(semicolonlessBatches);
        }

        private TokenizerConfig(final Set<String> configuredSeparators, final boolean semicolonlessBatches) {
            // Both callers transfer exclusive ownership; builders copy on their next mutation.
            separators = Collections.unmodifiableSet(configuredSeparators);
            this.semicolonlessBatches = semicolonlessBatches;
            hashCode = 31 * separators.hashCode() + Boolean.hashCode(semicolonlessBatches);

            int maxLength = 1;
            final byte[] ascii = new byte[128];
            ascii['\''] = ascii['"'] = ascii['`'] = ascii['['] = ascii['-'] = ascii['/'] = ascii['#'] = SPECIAL_START;
            final int[] counts = new int[128];
            Set<Character> nonAscii = null;
            Map<Character, List<String>> nonAsciiBuckets = null;
            List<String> matchableAsciiMultiChar = null;
            Set<String> asciiCaseInsensitive = null;
            List<String> nonAsciiCaseInsensitive = null;
            Map<String, String[]> compounds = null;
            Map<String, String[]> whitespaceParts = null;

            for (final String separator : separators) {
                final char first = separator.charAt(0);
                final boolean singleChar = separator.length() == 1;
                if (singleChar) {
                    if (first < 128) {
                        ascii[first] |= SINGLE_SEPARATOR;
                    } else {
                        if (nonAscii == null) {
                            nonAscii = new LinkedHashSet<>();
                        }
                        nonAscii.add(first);
                    }
                } else {
                    if (isUnmatchableMultiCharSeparator(separator)) {
                        // Unmatchable multi-char separators (containing quotes, '[', '--', '/*', or '#{') are never
                        // emitted as single tokens; omit them from match tables and case-insensitive lookup as well.
                        continue;
                    }
                    maxLength = Math.max(maxLength, separator.length());
                    if (first < 128) {
                        counts[first]++;
                        ascii[first] |= SPECIAL_START;
                        if (matchableAsciiMultiChar == null) {
                            matchableAsciiMultiChar = new ArrayList<>();
                        }
                        matchableAsciiMultiChar.add(separator);
                    } else {
                        if (nonAsciiBuckets == null) {
                            nonAsciiBuckets = new HashMap<>();
                        }
                        nonAsciiBuckets.computeIfAbsent(first, key -> new ArrayList<>()).add(separator);
                    }

                    if (containsWhitespace(separator)) {
                        final String[] parts = splitTokenComponents(separator);
                        if (parts.length > 0) {
                            if (whitespaceParts == null) {
                                whitespaceParts = new HashMap<>();
                            }
                            whitespaceParts.put(separator, parts);

                            if (parts.length > 1 && !Character.isWhitespace(separator.charAt(0))
                                    && !Character.isWhitespace(separator.charAt(separator.length() - 1))) {
                                if (compounds == null) {
                                    compounds = new HashMap<>();
                                }
                                compounds.put(separator, parts);
                            }
                        }
                    }
                }

                final int caseKind = caseVariantKind(separator);
                if (caseKind == 1) {
                    if (asciiCaseInsensitive == null) {
                        asciiCaseInsensitive = new HashSet<>();
                    }
                    asciiCaseInsensitive.add(separator.toLowerCase(Locale.ROOT));
                } else if (caseKind == 2) {
                    if (nonAsciiCaseInsensitive == null) {
                        nonAsciiCaseInsensitive = new ArrayList<>(4);
                    }
                    nonAsciiCaseInsensitive.add(separator);
                }
            }

            maxSeparatorLength = maxLength;
            asciiCharacterKinds = ascii;
            nonAsciiSingleCharSeparators = nonAscii == null ? Collections.emptySet() : Collections.unmodifiableSet(nonAscii);
            hasNonAsciiSeparators = nonAscii != null || nonAsciiBuckets != null;

            // Count then fill exact-size buckets: no temporary map/list per ASCII operator family.
            // Quote- and comment-crossing spellings cannot match; longest remaining spelling wins in each bucket.
            asciiMultiCharSeparators = new String[128][];
            for (int i = 0; i < counts.length; i++) {
                if (counts[i] > 0) {
                    asciiMultiCharSeparators[i] = new String[counts[i]];
                }
            }
            if (matchableAsciiMultiChar != null) {
                for (final String separator : matchableAsciiMultiChar) {
                    final char first = separator.charAt(0);
                    asciiMultiCharSeparators[first][--counts[first]] = separator;
                }
            }
            for (final String[] candidates : asciiMultiCharSeparators) {
                if (candidates != null && candidates.length > 1) {
                    Arrays.sort(candidates, LONGEST_SEPARATOR_FIRST);
                }
            }
            if (nonAsciiBuckets == null) {
                nonAsciiMultiCharSeparators = Collections.emptyMap();
            } else {
                final Map<Character, String[]> nonAsciiMulti = new HashMap<>();
                for (final Map.Entry<Character, List<String>> entry : nonAsciiBuckets.entrySet()) {
                    final String[] candidates = entry.getValue().toArray(EMPTY_STRING_ARRAY);
                    Arrays.sort(candidates, LONGEST_SEPARATOR_FIRST);
                    nonAsciiMulti.put(entry.getKey(), candidates);
                }
                nonAsciiMultiCharSeparators = Collections.unmodifiableMap(nonAsciiMulti);
            }

            compoundSeparators = compounds == null ? Collections.emptyMap() : Map.copyOf(compounds);
            whitespaceSeparatorParts = whitespaceParts == null ? Collections.emptyMap() : Map.copyOf(whitespaceParts);
            asciiCaseInsensitiveSeparators = asciiCaseInsensitive == null ? Collections.emptySet() : Collections.unmodifiableSet(asciiCaseInsensitive);
            nonAsciiCaseInsensitiveSeparators = nonAsciiCaseInsensitive == null ? EMPTY_STRING_ARRAY : nonAsciiCaseInsensitive.toArray(EMPTY_STRING_ARRAY);
        }

        /**
         * Classifies whether {@code separator} has case variants: {@code 0} for none, {@code 1} for pure-ASCII
         * case variants (safe to store lower-cased in a HashSet), or {@code 2} if any non-ASCII character is
         * present alongside case variants (requiring Unicode {@link String#equalsIgnoreCase(String)} matching).
         */
        private static int caseVariantKind(final String separator) {
            boolean hasVariants = false;
            boolean hasNonAscii = false;
            for (int i = 0, len = separator.length(); i < len;) {
                final int codePoint = separator.codePointAt(i);
                if (codePoint < 128) {
                    if (codePoint >= 'A' && codePoint <= 'Z' || codePoint >= 'a' && codePoint <= 'z') {
                        hasVariants = true;
                    }
                } else {
                    hasNonAscii = true;
                    if (codePoint != Character.toUpperCase(codePoint) || codePoint != Character.toLowerCase(codePoint)) {
                        hasVariants = true;
                    }
                }
                i += Character.charCount(codePoint);
            }
            return !hasVariants ? 0 : hasNonAscii ? 2 : 1;
        }

        boolean hasCaseInsensitiveSeparators() {
            return !asciiCaseInsensitiveSeparators.isEmpty() || nonAsciiCaseInsensitiveSeparators.length > 0;
        }

        boolean matchesCaseInsensitiveSeparator(final String token) {
            if (token == null) {
                return false;
            }
            if (!asciiCaseInsensitiveSeparators.isEmpty()) {
                if (isAsciiWord(token, 0, token.length())) {
                    if (asciiCaseInsensitiveSeparators.contains(token.toLowerCase(Locale.ROOT))) {
                        return true;
                    }
                } else {
                    // Non-ASCII tokens may also fold onto ASCII separators via equalsIgnoreCase (e.g. U+017F -> 's').
                    for (final String separator : asciiCaseInsensitiveSeparators) {
                        if (separator.equalsIgnoreCase(token)) {
                            return true;
                        }
                    }
                }
            }
            for (final String separator : nonAsciiCaseInsensitiveSeparators) {
                if (separator.equalsIgnoreCase(token)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Returns whether {@code token} is spelled like a matchable configured separator, honoring the
         * caller's case sensitivity. Unmatchable multi-character separators (which can never be emitted as
         * a single token) return {@code false}. A {@code null} candidate always returns {@code false}.
         *
         * @param token the candidate separator spelling
         * @param caseSensitive whether the spelling must match exactly
         * @return {@code true} if a matchable configured separator is spelled this way
         */
        boolean isConfiguredSeparator(final String token, final boolean caseSensitive) {
            if (token == null || token.length() > 1 && isUnmatchableMultiCharSeparator(token)) {
                return false;
            }
            return separators.contains(token) || (!caseSensitive && matchesCaseInsensitiveSeparator(token));
        }

        /**
         * Starts a configuration builder initialized with the built-in SQL separators.
         * Changes made through the builder are instance-scoped and do not affect the static parser.
         *
         * @return a new builder initialized with the default separators
         */
        public static Builder builder() {
            return new Builder(DEFAULT_TOKENIZER_CONFIG);
        }

        /**
         * Creates a builder initialized with this configuration's separators and
         * {@linkplain #semicolonlessBatches() semicolon-less batch} setting.
         * Adding an existing separator or removing an absent one leaves the snapshot intact. The builder
         * copies separators on its first change, so subsequent changes do not mutate this configuration.
         *
         * @return a new builder initialized from this configuration
         */
        public Builder toBuilder() {
            return new Builder(this);
        }

        /**
         * Returns the configured separators as an immutable set.
         *
         * @return the configured separators
         */
        public Set<String> separators() {
            return separators;
        }

        /**
         * Returns whether the read gates ({@link Tokenizer#isSyntacticallyReadQuery(String)} and
         * {@link Tokenizer#isReadOrInsertQuery(String)}) split SQL Server-style batches, in which a second
         * statement follows the first without a {@code ;}. Off in the built-in configuration.
         *
         * @return {@code true} if semicolon-less batches are split at their statement verbs
         * @see Builder#withSemicolonlessBatches(boolean)
         */
        public boolean semicolonlessBatches() {
            return semicolonlessBatches;
        }

        private boolean isSingleCharSeparator(final char ch) {
            return ch < 128 ? (asciiCharacterKinds[ch] & SINGLE_SEPARATOR) != 0 : nonAsciiSingleCharSeparators.contains(ch);
        }

        /**
         * Returns the hash code of this configuration.
         * The hash code is derived from the configured separator set and the semicolon-less batch flag, so
         * configurations with equal separators and the same flag have equal hash codes.
         *
         * @return a hash code consistent with {@link #equals(Object)}
         */
        @Override
        public int hashCode() {
            return hashCode;
        }

        /**
         * Compares this configuration with another object for equality.
         * Two configurations are equal when they hold equal separator sets and the same semicolon-less batch
         * flag; the order in which separators were added does not affect equality.
         *
         * @param obj the object to compare with
         * @return {@code true} if {@code obj} is a {@code TokenizerConfig} with the same separators and flag, {@code false} otherwise
         */
        @Override
        public boolean equals(final Object obj) {
            return obj == this
                    || obj instanceof final TokenizerConfig other && semicolonlessBatches == other.semicolonlessBatches && separators.equals(other.separators);
        }

        /**
         * Returns a string representation of this configuration listing its separators and the semicolon-less batch flag.
         *
         * @return a string of the form {@code "TokenizerConfig{separators=[...], semicolonlessBatches=false}"}
         */
        @Override
        public String toString() {
            return "TokenizerConfig{" + "separators=" + separators + ", semicolonlessBatches=" + semicolonlessBatches + '}';
        }

        /**
         * Builder for immutable {@link TokenizerConfig} instances. Use {@link TokenizerConfig#builder()}
         * for the defaults or {@link TokenizerConfig#toBuilder()} to derive a modified configuration.
         */
        public static final class Builder {
            private TokenizerConfig base;
            private Set<String> separators;
            private boolean semicolonlessBatches;

            private Builder(final TokenizerConfig base) {
                this.base = base;
                semicolonlessBatches = base.semicolonlessBatches;
            }

            /**
             * Enables or disables splitting of SQL Server-style batches by the read gates
             * ({@link Tokenizer#isSyntacticallyReadQuery(String)} and {@link Tokenizer#isReadOrInsertQuery(String)}).
             * T-SQL does not require a {@code ;} between statements, so {@code SELECT 1 DELETE FROM t} is two
             * statements to SQL Server but, under the built-in configuration, one statement to the gates, which only
             * split on {@code ;}. When enabled, a top-level {@code DELETE}, {@code UPDATE}, {@code INSERT},
             * {@code MERGE}, {@code TRUNCATE}, {@code DROP}, {@code ALTER}, {@code CREATE}, {@code CALL},
             * {@code EXEC} or {@code EXECUTE} token, or one of the reserved T-SQL statement verbs {@code GRANT},
             * {@code REVOKE}, {@code DENY}, {@code KILL}, {@code SHUTDOWN}, {@code DBCC}, {@code BACKUP},
             * {@code RESTORE}, {@code BULK}, {@code WRITETEXT}, {@code UPDATETEXT}, {@code RECONFIGURE},
             * {@code CHECKPOINT}, {@code SETUSER}, {@code ADD}, {@code BEGIN}, {@code IF}, {@code WHILE},
             * {@code WAITFOR}, {@code COMMIT} or {@code ROLLBACK} (or {@code DISABLE}/{@code ENABLE} before
             * {@code TRIGGER}, {@code COPY} before {@code INTO}, {@code RENAME} before {@code OBJECT} or
             * {@code DATABASE}, {@code END} before {@code CONVERSATION}, and the Service Broker {@code RECEIVE},
             * {@code SEND} or {@code MOVE} right after a T-SQL label), that follows a statement's own verb (outside
             * parentheses, quotes, brackets and comments, and other than the {@code UPDATE} of a {@code FOR UPDATE}
             * clause) starts a new statement that is classified like one after a {@code ;}. Such a word followed by
             * {@code (} is a function call ({@code TRUNCATE(x, 2)}), except for {@code EXEC}, {@code EXECUTE},
             * {@code IF}, {@code WHILE}, {@code WAITFOR}, {@code BEGIN}, {@code COMMIT} and {@code ROLLBACK}, so
             * MySQL's {@code IF(a, b, c)} function is a split too. Clauses such as {@code ON DUPLICATE KEY UPDATE},
             * {@code ON CONFLICT DO UPDATE} and {@code WHEN MATCHED THEN DELETE} are split as well; they only occur in
             * statements (upserts, {@code MERGE}) that the read gates reject anyway. A qualified name such as
             * {@code o.update} is not a statement verb, but a verb glued to a numeric literal ({@code 1DELETE},
             * {@code 1.DELETE}) or following a T-SQL label ({@code lbl:DELETE}, also {@code x#:DELETE} and
             * {@code x@:DELETE}, as a T-SQL name may contain {@code #} and {@code @}) is, as SQL Server ends the literal or
             * label there. Enabling this also makes the read gates read an identifier-shaped {@code #name} as a
             * temp-table reference rather than a MySQL line comment, so a statement hidden behind one is still found.
             * The setting affects only the read gates: tokenization, token search and next-token scanning are unchanged.
             *
             * <p>Keep this off for dialects in which those words can be bare, unqualified column or CTE names
             * or functions. In batch mode, quote verb-like names wherever they occur, as in
             * {@code WITH [update] AS (SELECT 1 AS n) SELECT n FROM [update]}. A query such as PostgreSQL's
             * {@code SELECT delete FROM t} or MySQL's {@code SELECT IF(a, 1, 2)} can be rejected.
             * Batch splitting is off by default.</p>
             *
             * <p><b>Usage example</b></p>
             * <pre>{@code
             * var config = SqlParser.TokenizerConfig.builder().withSemicolonlessBatches(true).build();
             * var batch = SqlParser.tokenizer(config);
             * batch.isSyntacticallyReadQuery("SELECT 1 DELETE FROM orders"); // false
             * }</pre>
             *
             * @param enabled {@code true} to split semicolon-less batches at their statement verbs
             * @return this builder
             */
            public Builder withSemicolonlessBatches(final boolean enabled) {
                semicolonlessBatches = enabled;
                return this;
            }

            private Set<String> mutableSeparators() {
                if (separators == null) {
                    separators = new LinkedHashSet<>(base.separators);
                }
                return separators;
            }

            /**
             * Adds a single-character separator to this configuration.
             *
             * @param separator the separator to add
             * @return this builder
             */
            public Builder withSeparator(final char separator) {
                return withSeparator(singleCharToken(separator));
            }

            /**
             * Adds a single- or multi-character separator to this configuration.
             *
             * @param separator the separator to add; must not be {@code null} or empty
             * @return this builder
             * @throws IllegalArgumentException if {@code separator} is {@code null} or empty
             */
            public Builder withSeparator(final String separator) {
                N.checkArgNotEmpty(separator, cs.separator);
                if (separators != null || !base.separators.contains(separator)) {
                    mutableSeparators().add(separator);
                }
                return this;
            }

            /**
             * Removes a single-character separator from this configuration.
             *
             * @param separator the separator to remove
             * @return this builder
             */
            public Builder withoutSeparator(final char separator) {
                return withoutSeparator(singleCharToken(separator));
            }

            /**
             * Removes a single- or multi-character separator from this configuration.
             *
             * @param separator the separator to remove; must not be {@code null} or empty
             * @return this builder
             * @throws IllegalArgumentException if {@code separator} is {@code null} or empty
             */
            public Builder withoutSeparator(final String separator) {
                N.checkArgNotEmpty(separator, cs.separator);
                if (separators != null || base.separators.contains(separator)) {
                    mutableSeparators().remove(separator);
                }
                return this;
            }

            /**
             * Builds the immutable configuration.
             *
             * @return an immutable tokenizer configuration; an unchanged builder may reuse its previous result
             */
            public TokenizerConfig build() {
                if (separators != null) {
                    base = new TokenizerConfig(separators, semicolonlessBatches);
                    // The built configuration now owns this set. A later edit must copy it.
                    separators = null;
                } else if (semicolonlessBatches != base.semicolonlessBatches) {
                    // Reuse all precomputed separator tables when only semicolonlessBatches changed.
                    base = new TokenizerConfig(base, semicolonlessBatches);
                }
                return base;
            }
        }
    }

    /**
     * Instance-scoped, thread-safe SQL tokenizer. Its immutable {@link TokenizerConfig} replaces the
     * former process-wide separator registry.
     */
    public static final class Tokenizer {
        private final TokenizerConfig tokenizerConfig;

        private Tokenizer(final TokenizerConfig tokenizerConfig) {
            this.tokenizerConfig = tokenizerConfig;
        }

        /**
         * Returns the immutable configuration used by this tokenizer.
         *
         * @return this tokenizer's configuration
         */
        public TokenizerConfig tokenizerConfig() {
            return tokenizerConfig;
        }

        /**
         * Tokenizes a SQL statement with this tokenizer's separator configuration.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
         * List<String> tokens = tokenizer.tokenize("select id from orders");
         * // Result: ["select", " ", "id", " ", "from", " ", "orders"]
         * }</pre>
         *
         * @param sql the SQL statement to tokenize; must not be {@code null}
         * @return the lexical SQL tokens
         * @throws IllegalArgumentException if {@code sql} is {@code null}
         * @see SqlParser#tokenize(String)
         */
        public List<String> tokenize(final String sql) {
            N.checkArgNotNull(sql, cs.sql);

            return SqlParser.tokenize(sql, tokenizerConfig);
        }

        /**
         * Creates a cursor using this tokenizer's immutable separator configuration.
         * Each cursor owns its position and lexical context. Advancing one cursor leaves other
         * cursors unchanged. Use the half-open source range to read a token without copying it.
         *
         * <p><b>Usage example</b></p>
         * <pre>{@code
         * var config = SqlParser.TokenizerConfig.builder().withSeparator("+~+").build();
         * var cursor = SqlParser.tokenizer(config).cursor("a+~+b");
         * while (cursor.next()) {
         *     System.out.println(cursor.startIndex() + ".." + cursor.endIndex());
         * }
         * // Prints 0..1, 1..4 and 4..5 on separate lines.
         * }</pre>
         *
         * @param sql the SQL statement to scan; must not be {@code null}
         * @return a new cursor positioned before the first token
         * @throws IllegalArgumentException if {@code sql} is {@code null}
         * @see SqlParser#cursor(String)
         */
        public TokenCursor cursor(final String sql) {
            N.checkArgNotNull(sql, cs.sql);
            return new TokenCursor(sql, tokenizerConfig);
        }

        /**
         * Finds a token from the beginning using case-insensitive matching.
         *
         * @param sql the SQL statement to search; must not be {@code null}
         * @param token the token to find; must not be {@code null}
         * @return the token's character index, or {@code -1}
         * @throws IllegalArgumentException if {@code sql} or {@code token} is {@code null}
         * @see SqlParser#indexOfToken(String, String)
         */
        public int indexOfToken(final String sql, final String token) {
            N.checkArgNotNull(sql, cs.sql);
            N.checkArgNotNull(token, cs.token);

            return SqlParser.indexOfToken(sql, token, 0, false, tokenizerConfig);
        }

        /**
         * Finds a token from the supplied character index using case-insensitive matching.
         *
         * @param sql the SQL statement to search; must not be {@code null}
         * @param token the token to find; must not be {@code null}
         * @param fromIndex the earliest character index to return
         * @return the token's character index, or {@code -1}
         * @throws IllegalArgumentException if {@code sql} or {@code token} is {@code null}
         * @see SqlParser#indexOfToken(String, String, int)
         */
        public int indexOfToken(final String sql, final String token, final int fromIndex) {
            N.checkArgNotNull(sql, cs.sql);
            N.checkArgNotNull(token, cs.token);

            return SqlParser.indexOfToken(sql, token, fromIndex, false, tokenizerConfig);
        }

        /**
         * Finds a token using this tokenizer's configured separators.
         *
         * @param sql the SQL statement to search; must not be {@code null}
         * @param token the token to find; must not be {@code null}
         * @param fromIndex the earliest character index to return
         * @param caseSensitive whether matching is case-sensitive
         * @return the token's character index, or {@code -1}
         * @throws IllegalArgumentException if {@code sql} or {@code token} is {@code null}
         * @see SqlParser#indexOfToken(String, String, int, boolean)
         */
        public int indexOfToken(final String sql, final String token, final int fromIndex, final boolean caseSensitive) {
            N.checkArgNotNull(sql, cs.sql);
            N.checkArgNotNull(token, cs.token);

            return SqlParser.indexOfToken(sql, token, fromIndex, caseSensitive, tokenizerConfig);
        }

        /**
         * Returns the next token at or after a character index.
         *
         * <p>Use {@link #cursor(String)} for a consecutive walk that retains lexical context and exposes text and bounds together.</p>
         *
         * @param sql the SQL statement to scan; must not be {@code null}
         * @param fromIndex the starting character index
         * @return the next token, or an empty string if none remains
         * @throws IllegalArgumentException if {@code sql} is {@code null}
         * @see SqlParser#nextToken(String, int)
         * @see #cursor(String)
         */
        public String nextToken(final String sql, final int fromIndex) {
            N.checkArgNotNull(sql, cs.sql);

            return SqlParser.nextToken(sql, fromIndex, tokenizerConfig);
        }

        /**
         * Returns the index immediately after the next token.
         *
         * <p>Use {@link #cursor(String)} for consecutive bounds lookups that retain lexical context between tokens.</p>
         *
         * @param sql the SQL statement to scan; must not be {@code null}
         * @param fromIndex the starting character index
         * @return the next token's exclusive end index, or {@code sql.length()} if none remains
         * @throws IllegalArgumentException if {@code sql} is {@code null}
         * @see SqlParser#nextTokenEndIndex(String, int)
         * @see #cursor(String)
         */
        public int nextTokenEndIndex(final String sql, final int fromIndex) {
            N.checkArgNotNull(sql, cs.sql);

            return SqlParser.nextTokenEndIndex(sql, fromIndex, tokenizerConfig);
        }

        /**
         * Lexically classifies the statement as SELECT-only using this tokenizer's configured
         * separator rules and its {@linkplain TokenizerConfig#semicolonlessBatches() semicolon-less batch}
         * setting. In particular, configured hash-prefixed operators are not mistaken for
         * MySQL hash comments while scanning later statements; the additional MySQL reading, in which every
         * {@code #} starts a line comment, can only reject. This method does not resolve functions,
         * triggers, locking clauses, or other database semantics and must not be used as a security boundary.
         *
         * @param sql the SQL statement to classify; may be empty or {@code null}
         * @return {@code true} if the SQL text has an accepted SELECT-only shape, {@code false} otherwise
         * @see SqlParser#isSyntacticallyReadQuery(String)
         */
        public boolean isSyntacticallyReadQuery(final String sql) {
            return SqlParser.isSyntacticallyReadQuery(sql, tokenizerConfig);
        }

        /**
         * Legacy alias for {@link #isSyntacticallyReadQuery(String)}.
         *
         * @param sql the SQL statement to classify; may be empty or {@code null}
         * @return the lexical SELECT-only classification
         * @deprecated The name overstates what lexical SQL inspection can prove. Use
         *             {@link #isSyntacticallyReadQuery(String)} and enforce actual read-only behavior
         *             with database privileges and transaction settings.
         */
        @Deprecated
        public boolean isReadOnlyQuery(final String sql) {
            return isSyntacticallyReadQuery(sql);
        }

        /**
         * Lexically classifies the statement as SELECT-or-INSERT-only using this tokenizer's configured
         * separator rules and its {@linkplain TokenizerConfig#semicolonlessBatches() semicolon-less batch}
         * setting; otherwise identical to {@link SqlParser#isReadOrInsertQuery(String)}. This method does not
         * resolve functions, triggers or other database semantics and must not be used as a security boundary.
         *
         * @param sql the SQL statement to classify; may be empty or {@code null}
         * @return {@code true} if the SQL text has an accepted SELECT-or-INSERT-only shape, {@code false} otherwise
         * @see SqlParser#isReadOrInsertQuery(String)
         * @see #isSyntacticallyReadQuery(String)
         */
        public boolean isReadOrInsertQuery(final String sql) {
            return SqlParser.isReadOrInsertQuery(sql, tokenizerConfig);
        }
    }

    /**
     * A forward-only cursor over one SQL string. It applies the same comment, whitespace and
     * separator rules as {@link Tokenizer#nextToken(String, int)} and starts at source index zero.
     * Ordinary whitespace and comments are skipped, including block comments under the
     * {@code -- Keep comments} marker; configured multi-character whitespace-prefixed separators
     * remain complete tokens. The line terminator ending a line comment is consumed with that
     * comment, just as in the stateless next-token methods.
     *
     * <p>Call {@link #next()} before accessing the current token. Bounds refer to the original SQL;
     * token text is materialized only on the first {@link #token()} call for that position. A cursor
     * retains its source string and immutable configuration until the cursor itself is released.
     * Lexical context is released when {@link #next()} first returns {@code false}. It is mutable
     * and not thread-safe; use a separate cursor for each independent walk. The {@link Tokenizer}
     * that created it remains thread-safe.</p>
     *
     * <pre>{@code
     * SqlParser.TokenCursor cursor = SqlParser.cursor("SELECT * FROM #first, #second");
     * while (cursor.next()) {
     *     int start = cursor.startIndex();
     *     int end = cursor.endIndex();
     *     // cursor.token() is optional when only source positions are needed.
     * }
     * }</pre>
     */
    public static final class TokenCursor {
        private final String sql;
        private final TokenizerConfig tokenizerConfig;
        private HashScanMemo memo;
        private int nextIndex;
        private int startIndex = -1;
        private int endIndex = -1;
        private String token;
        private boolean exhausted;

        private TokenCursor(final String sql, final TokenizerConfig tokenizerConfig) {
            this.sql = sql;
            this.tokenizerConfig = tokenizerConfig;
        }

        /**
         * Advances to the next token, sharing previously computed lexical context.
         * Once no token remains, subsequent calls also return {@code false}.
         *
         * @return {@code true} when a current token is available, or {@code false} at the end
         */
        public boolean next() {
            if (exhausted) {
                return false;
            }
            final long bounds = nextTokenBounds(sql, nextIndex, tokenizerConfig, memo, WhitespaceMode.SKIP_SINGLE, this, false, -1);
            startIndex = (int) (bounds >>> 32);
            endIndex = (int) bounds;
            token = null;
            if (startIndex == endIndex) {
                startIndex = endIndex = -1;
                memo = null;
                exhausted = true;
                return false;
            }
            nextIndex = endIndex;
            return true;
        }

        /**
         * Returns the current token's inclusive source start without materializing token text.
         *
         * @return the current token's first character index
         * @throws IllegalStateException before the first successful {@link #next()} or after it returns {@code false}
         */
        public int startIndex() {
            checkCurrentToken();
            return startIndex;
        }

        /**
         * Returns the current token's exclusive source end without materializing token text.
         *
         * @return the index immediately after the current token
         * @throws IllegalStateException before the first successful {@link #next()} or after it returns {@code false}
         */
        public int endIndex() {
            checkCurrentToken();
            return endIndex;
        }

        /**
         * Returns the current token's text, creating it on demand and reusing it until the next advance.
         *
         * @return the current token's source text
         * @throws IllegalStateException before the first successful {@link #next()} or after it returns {@code false}
         */
        public String token() {
            checkCurrentToken();
            if (token == null) {
                token = tokenText(sql, startIndex, endIndex);
            }
            return token;
        }

        private void checkCurrentToken() {
            if (startIndex < 0) {
                throw new IllegalStateException("No current token; call next() and check its result first");
            }
        }
    }

    /**
     * Tokenizes a SQL statement into a list of lexical SQL tokens.
     * This method preserves the semantic meaning
     * of SQL constructs such as keywords, operators, identifiers, and literals.
     *
     * <p>Comments are stripped (line and hash comments are always stripped; block comments are
     * stripped unless the SQL begins case-insensitively with {@code "-- Keep comments"}, in which
     * case each block comment is emitted as its own token) and runs of built-in whitespace
     * separators (space, horizontal tab, line feed, carriage return, and form feed) are collapsed
     * into a single space token (see the class-level documentation for full tokenization rules).
     * Removing a block comment preserves token boundaries, including between operators: for example,
     * {@code 1-/* comment *}{@code /-2} is rebuilt as {@code 1- -2}, never as a line comment. Likewise,
     * {@code ?/* comment *}{@code /?} remains {@code ? ?}, rather than becoming a pgJDBC {@code ??} escape.
     * Composite keywords are <em>not</em> merged: e.g. {@code "ORDER BY"} is returned as the
     * separate tokens {@code "ORDER"}, {@code " "}, {@code "BY"}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> tokens = SqlParser.tokenize("SELECT name, age FROM users WHERE age >= 18");
     * // Result: ["SELECT", " ", "name", ",", " ", "age", " ", "FROM", " ", "users", " ", "WHERE", " ", "age", " ", ">=", " ", "18"]
     * }</pre>
     *
     * @param sql the SQL statement to tokenize (must not be {@code null})
     * @return a list of tokens representing the tokenized SQL statement
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     */
    public static List<String> tokenize(final String sql) {
        N.checkArgNotNull(sql, cs.sql);

        return tokenize(sql, DEFAULT_TOKENIZER_CONFIG);
    }

    private static List<String> tokenize(final String sql, final TokenizerConfig tokenizerConfig) {
        return tokenize(sql, tokenizerConfig, TokenMode.GENERAL);
    }

    /** Keep dialect-dependent comments and dollar-quoted strings when rebuilding SQL for execution. */
    static List<String> tokenizeForParameters(final String sql) {
        return tokenize(sql, DEFAULT_TOKENIZER_CONFIG, TokenMode.PARAMETERS);
    }

    static List<String> tokenizeForParameters(final String sql, final Tokenizer tokenizer) {
        return tokenize(sql, tokenizer.tokenizerConfig, TokenMode.PARAMETERS);
    }

    /**
     * The token stream that {@link ParsedSql} rebuilds into the statement it executes. Like
     * {@link #tokenizeForParameters(String)}, but it also keeps, verbatim, comments that are code to some database:
     * MySQL/MariaDB executable comments ({@code /*!...*}{@code /}, {@code /*M!...*}{@code /}), optimizer hints
     * ({@code /*+...*}{@code /}) and a {@code '#'} line after SQL text, which PostgreSQL reads as an operator
     * ({@code flags # 4 WHERE id = 5}). Dropping them would change what the database runs (see
     * {@link #isRetainedHashCommentToken(String)} for the shape of a kept {@code '#'} line). A kept {@code '#'} line ended
     * by a lone carriage return runs through the next line feed, as MySQL reads the comment; {@link ParsedSql} rejects
     * such a line if text follows the carriage return, which other databases read as SQL. The same holds for a
     * {@code --} comment and a {@code '#'} line before any SQL text: ended by a lone carriage return with text after it
     * on the line, the comment is kept as one token through the next line feed (MySQL, SQLite and CockroachDB end it
     * only there) instead of being dropped up to the carriage return, so {@link ParsedSql} rejects it (or, when it holds
     * the statement's leading verb, finds no data operation and keeps the SQL as written).
     */
    static List<String> tokenizeForRebuild(final String sql) {
        return tokenize(sql, DEFAULT_TOKENIZER_CONFIG, TokenMode.PARAMETERS, -1, true);
    }

    // Public tokenization and its cursor use flat block comments. SQL emitted by the renderers
    // and parameter parser must keep a complete nested block opaque, including any "--" in it.
    private enum TokenMode {
        GENERAL, EXPRESSION, POSTGRES_EXPRESSION, COMMENTED_EXPRESSION, PARAMETERS, CONTENT
    }

    static List<String> tokenizeForContent(final String sql, final Tokenizer tokenizer) {
        return tokenize(sql, tokenizer.tokenizerConfig, TokenMode.CONTENT);
    }

    static List<String> tokenizeExpression(final String sql, final Tokenizer tokenizer, final boolean postgres) {
        return tokenize(sql, tokenizer.tokenizerConfig, postgres ? TokenMode.POSTGRES_EXPRESSION : TokenMode.EXPRESSION);
    }

    static List<String> tokenizeCommentedExpression(final String sql, final Tokenizer tokenizer) {
        return tokenize(sql, tokenizer.tokenizerConfig, TokenMode.COMMENTED_EXPRESSION, 1);
    }

    static List<String> tokenizeExpressionPart(final String part, final Tokenizer tokenizer, final String source) {
        return tokenize(part, tokenizer.tokenizerConfig, TokenMode.EXPRESSION, Strings.startsWithIgnoreCase(source, KEEP_COMMENTS) ? 1 : 0);
    }

    private static List<String> tokenize(final String sql, final TokenizerConfig tokenizerConfig, final TokenMode mode) {
        return tokenize(sql, tokenizerConfig, mode, -1);
    }

    // Probe backwards from the proposed end so a comment between two dense lists
    // doesn't cut the reservation short. For a run of positional markers, look for
    // more markers: punctuation in a following literal or comment can look dense too.
    private static int denseTokenSpan(final String sql, final int index, final int limit, final TokenizerConfig config) {
        final boolean placeholders = sql.indexOf('?', index - 8, index) >= 0;
        int span = limit;
        while (span > 128) {
            // Leave one block of slack for the transition and any trailing tokens.
            final int sample = index + span - 64;
            for (int i = sample; i < sample + 8; i++) {
                final char ch = sql.charAt(i);
                if (placeholders ? ch == '?' : ch > ' ' && ch < 128 && config.asciiCharacterKinds[ch] != 0) {
                    return span;
                }
            }
            span -= 64;
        }
        return span;
    }

    private static List<String> tokenize(final String sql, final TokenizerConfig tokenizerConfig, final TokenMode mode, final int keepComments) {
        return tokenize(sql, tokenizerConfig, mode, keepComments, false);
    }

    private static List<String> tokenize(final String sql, final TokenizerConfig tokenizerConfig, final TokenMode mode, int keepComments,
            final boolean keepCodeComments) {
        final boolean forParameters = mode == TokenMode.PARAMETERS;
        final boolean hashComments = mode != TokenMode.POSTGRES_EXPRESSION;
        final boolean expression = mode == TokenMode.EXPRESSION || mode == TokenMode.POSTGRES_EXPRESSION || mode == TokenMode.COMMENTED_EXPRESSION;
        ArrayGroups arrayGroups = null;
        int afterArrayIndex = -1;
        final int sqlLength = sql.length();
        HashScanMemo memo = null;
        // Estimate density over the second half of the initial array. A long first literal
        // or discarded comment then has no effect on the estimate for the following SQL.
        final int initialCapacity = Math.min(sqlLength, Math.clamp(sqlLength / 2, 16, 128));
        final ArrayList<String> tokens = new ArrayList<>(initialCapacity);
        int sampleAt = sqlLength > 256 ? initialCapacity / 2 : Integer.MAX_VALUE;
        int previousSize = 0;
        int previousIndex = 0;
        // Long lists and predicates often repeat aliases and binding names. This small table
        // belongs to one scan and never keeps caller text alive after tokenization.
        final String[] recentWords = sqlLength > 256 ? new String[16] : null;
        int tokenStart = -1;
        int afterSubscript = -1;
        int pendingPropertyPath = -1;
        // Rebuild mode only: whether a token other than whitespace or a comment precedes the scan position (a '#' line
        // after SQL text is kept), and how many tokens were already inspected for it, so the check stays linear.
        boolean sqlTextSeen = false;
        int sqlTextScan = 0;
        int partitionCommaSize = -1;
        // Rebuild mode only: the first LF at or after the last lone CR that ended a line comment (-1: none; -2: not
        // searched yet), and the end of a line already found to hold only comments after such a CR.
        int lineFeedAfterLoneCr = -2;
        int loneCrCommentsThrough = -1;
        // TokenMode.PARAMETERS: position immediately after the last closed dollar-quoted string so adjacent
        // literals ("$$a$$$$'$$") still recognize the second opening tag even though the previous char is '$'.
        int dollarBoundary = -1;

        for (int index = 0; index < sqlLength; index++) {
            if (tokens.size() >= sampleAt) {
                final int size = tokens.size();
                if (previousSize == 0) {
                    // One iteration can emit a pending word and a separator.
                    sampleAt = initialCapacity - 1;
                } else {
                    // If the first estimate was too low, use only the tokens since the last sample.
                    // Allow 1/8 headroom, capped by the remaining input and 8192 total slots.
                    final int remaining = sqlLength - index;
                    final long estimate = (long) (size - previousSize) * remaining / (index - previousIndex);
                    final int limit = Math.min(8192 - size, remaining);
                    final long projected = estimate + estimate / 8;
                    final int extra = limit >= 512 && projected >= remaining ? denseTokenSpan(sql, index, limit, tokenizerConfig)
                            : (int) Math.min(limit, Math.max(size, projected));
                    // ArrayList already grows by half when full. Asking for just a few more
                    // slots can trigger that whole copy even when the final word still fits.
                    if (extra > size / 2) {
                        tokens.ensureCapacity(size + extra);
                    }
                    sampleAt = extra == limit ? Integer.MAX_VALUE : size + extra - 1;
                }
                previousIndex = index;
                previousSize = size;
            }

            final char ch = sql.charAt(index);
            if (forParameters && ch == '$') {
                if (memo == null && sqlLength > MAX_LOCAL_QUOTE_SCAN) {
                    memo = new HashScanMemo(sql, true, mode);
                }
                final int after = index == dollarBoundary ? parameterDollarQuoteEndAtBoundary(sql, index, memo) : parameterDollarQuoteEnd(sql, index, memo);
                if (after > 0) {
                    if (tokenStart >= 0) {
                        tokens.add(wordToken(sql, recentWords, tokenStart, index));
                        tokenStart = -1;
                    }
                    tokens.add(sql.substring(index, after));
                    dollarBoundary = after;
                    index = after - 1;
                    continue;
                }
            }
            final int kind = ch < 128 ? tokenizerConfig.asciiCharacterKinds[ch] : tokenizerConfig.hasNonAsciiSeparators ? TokenizerConfig.SPECIAL_START : 0;
            if (kind == 0) {
                if (tokenStart < 0) {
                    tokenStart = index;
                }
                continue;
            }
            // A bare single-character separator cannot open a quote, comment or longer
            // separator. This covers ordinary spaces, commas and closing parentheses.
            if (kind == TokenizerConfig.SINGLE_SEPARATOR) {
                if (tokenStart >= 0) {
                    tokens.add(wordToken(sql, recentWords, tokenStart, index));
                    tokenStart = -1;
                }
                appendSingleCharToken(tokens, ch);
                continue;
            }
            String separator = null;
            boolean hashWord = ch == '#' && index + 1 < sqlLength && sql.charAt(index + 1) == '{';
            if (forParameters && hashWord) {
                pendingPropertyPath = index + 2;
            }
            if (ch == '#' && hashComments && !hashWord && hashIdentifierPrefixStart(sql, sqlLength, index) >= 0) {
                if (memo == null) {
                    memo = new HashScanMemo(sql, true, mode);
                }
                hashWord = isLikelyHashPrefixedIdentifier(sql, sqlLength, index, tokenizerConfig, memo);
            }

            if ((ch == '-' && index + 1 < sqlLength && sql.charAt(index + 1) == '-')
                    || (ch == '#' && hashComments && !hashWord && (separator = matchMultiCharSeparator(sql, sqlLength, index, tokenizerConfig)) == null)) {
                if (tokenStart >= 0) {
                    tokens.add(wordToken(sql, recentWords, tokenStart, index));
                    tokenStart = -1;
                }
                final int end = lineCommentEnd(sql, index + 1);
                int after = end == sqlLength ? end : end + (sql.startsWith("\r\n", end) ? 2 : 1);
                if (mode == TokenMode.COMMENTED_EXPRESSION) {
                    // Keep the terminator with the comment. A stripped projection can end just before AS.
                    tokens.add(after == end ? sql.substring(index) + '\n' : sql.substring(index, after));
                    index = after - 1;
                    continue;
                }
                if (keepCodeComments && ch == '#') {
                    if (!sqlTextSeen) {
                        while (sqlTextScan < tokens.size() && !sqlTextSeen) {
                            sqlTextSeen = !isCommentOrSpaceToken(tokens.get(sqlTextScan++));
                        }
                    }

                    // PostgreSQL reads '#' as XOR ("flags # 4 WHERE id = 5", "flags#4 WHERE id = 5"): after SQL text,
                    // dropping the line can remove a write restriction, so keep its text and terminator; MySQL still
                    // reads a comment. The token must keep a shape isRetainedHashCommentToken recognizes (never a
                    // #temp-like word), so a line that ends the SQL with neither a terminator nor whitespace after
                    // its '#' ("flags#4 WHERE id = 5") gets a "\n" (dropped again by ParsedSql's trailing trim).
                    // MySQL ends a '#' comment only at LF, so a line ended by a lone CR is kept through the next LF (or the
                    // end), as MySQL reads it: collapsing the whitespace after the CR could drop that LF. ParsedSql rejects
                    // such a line if text follows the CR ("# c\r AND y = ?"), which the other readings run as SQL.
                    // At a MySQL partition-list comma there is no left operand for XOR. Drop
                    // consecutive comments without rescanning a long partition list for each one.
                    if (sqlTextSeen && (after != end + 1 || sql.charAt(end) != '\r')
                            && (partitionCommaSize == tokens.size() || afterPartitionSelectionComma(tokens))) {
                        partitionCommaSize = tokens.size();
                        index = end - 1;
                        continue;
                    }
                    if (sqlTextSeen) {
                        if (after == end + 1 && sql.charAt(end) == '\r') {
                            final int lineFeed = sql.indexOf('\n', after);
                            after = lineFeed < 0 ? sqlLength : lineFeed + 1;
                        }

                        final boolean recognizable = sql.charAt(after - 1) == '\n' || sql.charAt(after - 1) == '\r'
                                || index + 1 < sqlLength && isTokenWhitespace(sql.charAt(index + 1));
                        tokens.add(recognizable ? sql.substring(index, after) : sql.substring(index, after) + '\n');
                        index = after - 1;
                        continue;
                    }
                } else if (forParameters && ch == '-' && !tokens.isEmpty() && !isMySqlDashCommentStart(sql, sqlLength, index)) {
                    // MySQL can read "--debit WHERE ..." as arithmetic. Dropping that line can remove a write
                    // restriction, so keep its text and terminator: comment dialects still ignore it.
                    // The text after a lone CR is kept as written too, but SQLite and CockroachDB read the comment up to
                    // the next LF, which the rebuild would collapse into a space ("a --x\r OR 1 = 1\nWHERE id = ?" would lose
                    // its WHERE there). So a line ended by a lone CR with a LF after it is kept through that LF as one
                    // token, even when only whitespace or comments follow the CR ("a --x\r  \nWHERE id = ?" lost its WHERE
                    // there too); ParsedSql rejects it if other text follows. Without a later LF the comment runs to the end
                    // on SQLite and CockroachDB. ParsedSql checks for parameters in the remaining tokens.
                    int through = -1;
                    if (keepCodeComments && after == end + 1 && sql.charAt(end) == '\r') {
                        if (lineFeedAfterLoneCr != -1 && lineFeedAfterLoneCr < after) {
                            lineFeedAfterLoneCr = sql.indexOf('\n', after); // cached: "--x\r--x\r..." without a LF stays linear
                        }
                        through = lineFeedAfterLoneCr < 0 ? -1 : lineFeedAfterLoneCr + 1;
                    }
                    tokens.add(sql.substring(index, through < 0 ? after : through));
                    index = (through < 0 ? after : through) - 1;
                    continue;
                }
                int through = -1;
                if (keepCodeComments && after == end + 1 && sql.charAt(end) == '\r' && after > loneCrCommentsThrough) {
                    if (lineFeedAfterLoneCr != -1 && lineFeedAfterLoneCr < after) {
                        lineFeedAfterLoneCr = sql.indexOf('\n', after);
                    }
                    final int lineEnd = lineFeedAfterLoneCr < 0 ? sqlLength : lineFeedAfterLoneCr;
                    if (holdsOnlyCommentsUpTo(sql, after, lineEnd)) {
                        // "-- a\r-- b\n": nothing but whitespace and comments every reading ends by the LF follows the CR, so
                        // both readings agree; drop the comment as usual. Later comments of that line skip the rescan.
                        loneCrCommentsThrough = lineEnd;
                    } else {
                        through = lineFeedAfterLoneCr < 0 ? sqlLength : lineFeedAfterLoneCr + 1;
                    }
                }
                if (through >= 0) {
                    // MySQL/MariaDB, SQLite and CockroachDB end a "--" comment (MySQL also a '#' line before any SQL text) only
                    // at '\n'; other databases at this lone '\r'. Dropping the comment only up to the CR would turn its text
                    // into SQL ("id = ? -- one row\r OR 1 = 1\n" -> "id = ? OR 1 = 1"), so keep the line through the next LF
                    // as one comment token, which ParsedSql rejects (as it does a kept '#' line after SQL text).
                    tokens.add(sql.substring(index, through));
                    index = through - 1;
                    continue;
                }
                index = end - 1; // Reprocess the newline, including with custom whitespace separators.
            } else if (ch == '/' && index + 1 < sqlLength && sql.charAt(index + 1) == '*') {
                if (tokenStart >= 0) {
                    tokens.add(wordToken(sql, recentWords, tokenStart, index));
                    tokenStart = -1;
                }
                if (keepComments == -1) {
                    keepComments = Strings.startsWithIgnoreCase(sql, KEEP_COMMENTS) ? 1 : 0;
                }
                // Search after the opener: the '/' in "/*/" is not a closing delimiter.
                final int close = sql.indexOf("*/", index + 2);
                if (mode != TokenMode.GENERAL && containsNestedBlockOpener(sql, index, close)) {
                    // Share the closing delimiter with any later look-back for a #temp name.
                    if (memo == null) {
                        memo = new HashScanMemo(sql, true, mode);
                    }
                    final int after = memo.nestedCommentEnd(sql, index);
                    // A content check must not find an identifier inside an unclosed outer comment.
                    if (after < 0 && mode == TokenMode.CONTENT) {
                        break;
                    }
                    if (after > 0) {
                        tokens.add(sql.substring(index, after));
                        index = after - 1;
                        continue;
                    }
                }
                if ((keepCodeComments || expression) && keepComments == 0 && isCodeBlockComment(sql, index)) {
                    // MySQL runs the text of "/*! ... */" and "/*M! ... */", and "/*+ ... */" carries optimizer
                    // hints: dropping them would change the executed statement ("SET a = 1 /*! WHERE id = 5 */"). A rendered
                    // expression keeps them too: "a = 1 AND /*!50001 b = 2 AND */ c = 3" must not lose "b = 2 AND" on MySQL.
                    final int after = close < 0 ? sqlLength : close + 2;
                    tokens.add(sql.substring(index, after));
                    index = after - 1;
                    continue;
                }
                if (keepComments == 1) {
                    tokens.add(sql.substring(index, close < 0 ? sqlLength : close + 2));
                }
                index = close < 0 ? sqlLength : close + 1;
                if (keepComments == 0) {
                    // Boundary lookahead can be the first hash-context probe in this scan.
                    final int next = index + 1;
                    if (memo == null && next < sqlLength && sql.charAt(next) == '#' && hashIdentifierPrefixStart(sql, sqlLength, next) >= 0) {
                        memo = new HashScanMemo(sql, true, mode);
                    }
                    appendSpaceAfterSkippedBlockCommentIfNeeded(sql, sqlLength, index, tokens, tokenizerConfig, memo, forParameters, keepCodeComments,
                            hashComments);
                }
            } else if (isQuoteOpener(ch)) {
                // Retain prefixes such as N'...' in the same token. Quotes take precedence over
                // configured separators and a closing quote ends the token even before an adjacent word.
                if (tokenStart < 0) {
                    tokenStart = index;
                }
                if (forParameters && ch == '[') {
                    if (memo == null && sqlLength > MAX_LOCAL_QUOTE_SCAN) {
                        memo = new HashScanMemo(sql, true, mode);
                    }
                    // A second scan with the ordinary tokenizer can see a bracket in a top-level
                    // dollar quote or a quote in a nested comment. Follow the groups already
                    // emitted by this scan so that a later ['x] :literal', :index] stays intact.
                    final boolean chained = isGluedSubscript(sql, index) || tokenStart == index && onlyTriviaSince(tokens, afterSubscript);
                    // Non-separator Java whitespace (e.g. U+3000, '\u000B') between a skipped comment and '[' leaves
                    // tokenStart < index with only whitespace in [tokenStart, index); still check followsBracketIdentifierPrefix.
                    final boolean markerLed = !chained && isMarkerLedSubscript(sql, index)
                            && (!isJavaWhitespaceRange(sql, tokenStart, index) || !followsBracketIdentifierPrefix(tokens, tokens.size()));
                    // A MyBatis map key is a property expression. Preserve its escaped quotes
                    // through the closing ']' so the marker validator can diagnose malformed
                    // paths, including JDBC return slots. Advance the check across chained keys.
                    final boolean propertyPath = pendingPropertyPath >= 0 && sql.indexOf('}', pendingPropertyPath, index) < 0;
                    index = chained || markerLed ? subscriptEndIndex(sql, index + 1, true, memo, propertyPath)
                            : quotedTokenEndIndex(sql, index + 1, ']', false);
                    pendingPropertyPath = propertyPath ? index + 1 : -1;
                    afterSubscript = chained ? tokens.size() + 1 : -1;
                } else if (ch == '[') {
                    // A bracket after a grouped array is an index even when its first ']' occurs in a
                    // quoted value. Consume it in this scan to preserve dialect and comment handling
                    // for the remaining expression. An adjacent second index continues the same chain.
                    boolean arrayIndex = index == afterArrayIndex;
                    if (expression && index > 0 && sql.charAt(index - 1) == ')') {
                        if (arrayGroups == null) {
                            arrayGroups = new ArrayGroups();
                        }
                        arrayIndex = arrayGroups.endsWithArray(tokens, tokens.size());
                    }
                    final boolean glued = arrayIndex || isGluedSubscript(sql, index);
                    final boolean chainReset = !glued && isSubscriptChainResetLocally(sql, index);
                    if (memo == null && (sqlLength > MAX_LOCAL_QUOTE_SCAN || !glued && !chainReset)) {
                        memo = new HashScanMemo(sql, true, mode);
                    }
                    final boolean isSubscript = glued || (chainReset ? isMarkerLedSubscript(sql, index) : memo.isSubscriptBracket(index, tokenizerConfig));
                    index = isSubscript ? subscriptEndIndex(sql, index + 1, false, memo) : quotedTokenEndIndex(sql, index + 1, ']', false);
                    afterArrayIndex = arrayIndex ? index + 1 : -1;
                } else {
                    if (memo == null && needsQuoteMemo(sql, index, ch)) {
                        memo = new HashScanMemo(sql, true, mode);
                    }
                    index = parameterQuotedRegionEnd(sql, index, true, memo);
                }
                tokens.add(tokenText(sql, tokenStart, index < sqlLength ? index + 1 : sqlLength));
                tokenStart = -1;
            } else if (!hashWord && (separator != null || (separator = matchMultiCharSeparator(sql, sqlLength, index, tokenizerConfig)) != null
                    || tokenizerConfig.isSingleCharSeparator(ch))) {
                if (tokenStart >= 0) {
                    tokens.add(wordToken(sql, recentWords, tokenStart, index));
                    tokenStart = -1;
                }
                if (separator != null) {
                    tokens.add(separator);
                    index += separator.length() - 1;
                } else {
                    appendSingleCharToken(tokens, ch);
                }
            } else if (tokenStart < 0) {
                tokenStart = index;
            }
        }
        if (tokenStart >= 0) {
            tokens.add(wordToken(sql, recentWords, tokenStart, sqlLength));
        }
        return tokens;
    }

    // The public tokenizer treats brackets after ')' as delimited identifiers. Only redo its scan
    // when it actually split an index, never for a scalar function's [Bob's total] alias.
    static boolean hasSplitArrayIndex(final List<String> tokens) {
        final ArrayGroups groups = new ArrayGroups();
        boolean chain = false;
        for (int i = 1; i < tokens.size(); i++) {
            final String token = tokens.get(i);
            chain = token.startsWith("[") && (chain || ")".equals(tokens.get(i - 1)) && groups.endsWithArray(tokens, i));
            if (chain && token.endsWith("]") && subscriptEndIndex(token, 1, false) != token.length() - 1) {
                return true;
            }
        }
        return false;
    }

    // Track the result of parenthesized groups only when a glued ")[..." occurs. Resume at the
    // previous probe, so even deeply nested groups or thousands of siblings visit each token once.
    private static final class ArrayGroups {
        private final BitSet preservesArray = new BitSet();
        private int depth;
        private int next;
        private String previous = "";
        private boolean array;

        boolean endsWithArray(final List<String> tokens, final int end) {
            while (next < end) {
                final String token = tokens.get(next++);
                if (isCommentOrSpaceToken(token)) {
                    continue;
                }
                if ("(".equals(token)) {
                    final String function = previous.substring(previous.lastIndexOf(':') + 1);
                    preservesArray.set(++depth, QueryUtil.preservesArrayResult(function) || QueryUtil.isCastCall(function));
                    array = false;
                } else if (")".equals(token) && depth > 0) {
                    // A scalar function's final array argument does not make a following [alias] an index.
                    array &= preservesArray.get(depth--);
                } else {
                    array = token.endsWith("[]") || matchesAsciiKeyword(token, 0, token.length(), "ARRAY")
                            || token.endsWith("]") && (token.startsWith("[", 5) && matchesAsciiKeyword(token, 0, 5, "ARRAY") || array && token.startsWith("["));
                }
                previous = token;
            }
            return array && ")".equals(previous);
        }
    }

    // Single-character separators are immutable. Reuse their text across calls instead of allocating
    // a String and backing array for every comma, parenthesis or placeholder in token-dense SQL.
    private static final String[] ASCII_TOKENS = asciiTokens();

    private static String[] asciiTokens() {
        final String[] tokens = new String[128];
        for (int i = 0; i < tokens.length; i++) {
            tokens[i] = String.valueOf((char) i);
        }
        return tokens;
    }

    /** Whether the last SQL tokens are a MySQL PARTITION (name, ...) clause followed by a comma. */
    private static boolean afterPartitionSelectionComma(final List<String> tokens) {
        int i = tokens.size() - 1;
        while (i >= 0 && isCommentOrSpaceToken(tokens.get(i))) {
            i--;
        }
        if (i < 0 || !tokens.get(i--).equals(",")) {
            return false;
        }
        while (i >= 0 && isCommentOrSpaceToken(tokens.get(i))) {
            i--;
        }
        if (i < 0 || !tokens.get(i--).equals(")")) {
            return false;
        }
        // Partition lists contain names, never nested calls. Stop at the first parenthesis.
        while (i >= 0 && !tokens.get(i).equals("(")) {
            if (tokens.get(i--).equals(")")) {
                return false;
            }
        }
        do {
            i--;
        } while (i >= 0 && isCommentOrSpaceToken(tokens.get(i)));
        return i > 0 && "PARTITION".equalsIgnoreCase(tokens.get(i));
    }

    private static String singleCharToken(final char ch) {
        return ch < ASCII_TOKENS.length ? ASCII_TOKENS[ch] : String.valueOf(ch);
    }

    private static void appendSingleCharToken(final ArrayList<String> tokens, final char ch) {
        if (!isTokenWhitespace(ch)) {
            tokens.add(singleCharToken(ch));
        } else if (!tokens.isEmpty() && !tokens.getLast().equals(SK.SPACE)) {
            tokens.add(SK.SPACE);
        }
    }

    // Only fixed spellings are shared across calls. Never intern or retain words from a caller's SQL.
    private static final String[] COMMON_WORDS = commonWords();

    private static String[] commonWords() {
        final String[] words = { "SELECT", "FROM", "WHERE", "AND", "OR", "ORDER", "BY", "GROUP", "HAVING", "AS", "ON", "IN", "NOT", "IS", "NULL", "JOIN",
                "LEFT", "RIGHT", "INNER", "OUTER", "LIMIT", "OFFSET", "ASC", "DESC", "DISTINCT", "INSERT", "INTO", "VALUES", "UPDATE", "SET", "DELETE", "WITH",
                "UNION", "ALL", "LIKE", "BETWEEN", "COUNT", "SUM", "CASE", "WHEN", "THEN", "ELSE", "END", "TRUE", "FALSE", "EXISTS" };
        // Keep at least half the power-of-two table free after adding both spellings.
        final String[] table = new String[Integer.highestOneBit(words.length * 4 - 1) << 1];
        final int mask = table.length - 1;
        for (final String word : words) {
            for (final String spelling : List.of(word, word.toLowerCase(Locale.ROOT))) {
                int slot = wordHash(spelling, 0, spelling.length()) & mask;
                while (table[slot] != null) {
                    slot = (slot + 1) & mask;
                }
                table[slot] = spelling;
            }
        }
        return table;
    }

    private static int wordHash(final String sql, final int start, final int end) {
        return (sql.charAt(start) * 31 + end - start) * 31 + sql.charAt(end - 1);
    }

    private static String wordToken(final String sql, final String[] recent, final int start, final int end) {
        if (recent == null || end - start < 2) {
            return tokenText(sql, start, end);
        }
        final int slot = wordHash(sql, start, end) & (recent.length - 1);
        final String word = recent[slot];
        if (word != null && word.length() == end - start && sql.startsWith(word, start)) {
            return word;
        }
        final String token = tokenText(sql, start, end);
        recent[slot] = token;
        return token;
    }

    static String tokenText(final String sql, final int start, final int end) {
        final int length = end - start;
        if (length == 1) {
            return singleCharToken(sql.charAt(start));
        }
        if (length >= 2 && length <= 8 && Strings.isAsciiAlpha(sql.charAt(start)) && Strings.isAsciiAlpha(sql.charAt(start + 1))) {
            final int mask = COMMON_WORDS.length - 1;
            for (int slot = wordHash(sql, start, end) & mask; COMMON_WORDS[slot] != null; slot = (slot + 1) & mask) {
                final String word = COMMON_WORDS[slot];
                if (word.length() == length && sql.startsWith(word, start)) {
                    return word;
                }
            }
        }
        return sql.substring(start, end);
    }

    static boolean isTokenWhitespace(final char ch) {
        return ch == SK._SPACE || ch == TAB || ch == ENTER || ch == ENTER_2 || ch == FORM_FEED;
    }

    /**
     * A glued bracket opens a subscript after an identifier or a closed MyBatis marker. Use the same
     * code-point check when locating the closing bracket and when inspecting its interior for bindings.
     * A UTF-16 code unit alone can miss a supplementary letter and end the token at a quoted {@code ]}.
     */
    static boolean isGluedSubscript(final String text, final int opening) {
        if (opening <= 0) {
            return false;
        }

        final int previous = text.codePointBefore(opening);
        // Keep an unpaired surrogate on the marker-scanning path so ParsedSql can reject the malformed name.
        return previous == '$' || previous == '}' || previous == '_' || Character.isUnicodeIdentifierPart(previous) && !Character.isISOControl(previous)
                || previous >= Character.MIN_SURROGATE && previous <= Character.MAX_SURROGATE;
    }

    static boolean isCommentOrSpaceToken(final String word) {
        if (Strings.isEmpty(word)) {
            return true;
        }
        // Configured separators such as CRLF are emitted verbatim. They must preserve the
        // same subscript chains and qualification dots as a collapsed space.
        final char first = word.charAt(0);
        return first <= ' ' && isTokenWhitespaceOnly(word) || first == '-' && word.startsWith("--") || first == '/' && word.startsWith("/*")
                || first == '#' && isRetainedHashCommentToken(word);
    }

    /**
     * Whether {@code word}, which starts with {@code '#'}, is a {@code '#'} line that {@link #tokenizeForRebuild(String)}
     * kept as text: it ends with its line terminator, or whitespace follows the {@code '#'}. No other token has either
     * shape: a {@code #temp} name, a MyBatis <code>#{</code> opener and a hash operator ({@code ##}, {@code #>}, {@code #-})
     * hold no whitespace. A {@code '#'} line glued to text and ending the SQL ({@code "... #note"}) is kept with an
     * added {@code "\n"} to have the first shape.
     */
    static boolean isRetainedHashCommentToken(final String word) {
        final int len = word.length();
        if (len < 2) {
            return false;
        }
        final char last = word.charAt(len - 1);
        return last == ENTER || last == ENTER_2 || isTokenWhitespace(word.charAt(1));
    }

    /** Whether the block comment at {@code index} is code to a database: {@code /*!}, {@code /*M!} or {@code /*+}. */
    private static boolean isCodeBlockComment(final String sql, final int index) {
        final int next = index + 2;
        if (next >= sql.length()) {
            return false;
        }
        final char ch = sql.charAt(next);
        return ch == '!' || ch == '+' || (ch == 'M' || ch == 'm') && next + 1 < sql.length() && sql.charAt(next + 1) == '!';
    }

    /** Whether another block opener starts before the first closing delimiter (whose star is at {@code close}). */
    static boolean containsNestedBlockOpener(final String sql, final int opening, final int close) {
        return close >= 0 && sql.indexOf("/*", opening + 2, close + 1) >= 0;
    }

    /** A qualified name or a JSON value can be a quoted column even when its first character looks like a marker. */
    static boolean followsBracketIdentifierPrefix(final List<String> tokens, final int index) {
        for (int i = index - 1; i >= 0; i--) {
            final String previous = tokens.get(i);
            if (!isCommentOrSpaceToken(previous)) {
                // A custom separator can include the space after a qualification dot or cast.
                int end = previous.length();
                while (end > 0 && isTokenWhitespace(previous.charAt(end - 1))) {
                    end--;
                }
                return end > 0 && isBracketIdentifierPrefix(previous.charAt(end - 1));
            }
        }
        return false;
    }

    // The caller advances or clears the saved position at every bracket, so each gap is checked at most once.
    private static boolean onlyTriviaSince(final List<String> tokens, final int start) {
        if (start < 0) {
            return false;
        }
        for (int i = start; i < tokens.size(); i++) {
            if (!isCommentOrSpaceToken(tokens.get(i))) {
                return false;
            }
        }
        return true;
    }

    // Bound repeated delimiter lookahead across separate array subscripts. Small queries
    // can keep the state local to a subscript without allocating the larger scanner memo.
    private static final int MAX_LOCAL_QUOTE_SCAN = 1024;

    /** Long inputs can revisit the same bracket context, dollar tags or q/nq delimiters. */
    private static boolean needsQuoteMemo(final String sql, final int index, final char ch) {
        if (ch == '[') {
            return sql.length() > MAX_LOCAL_QUOTE_SCAN || !isGluedSubscript(sql, index) && !isSubscriptChainResetLocally(sql, index);
        }

        return sql.length() > MAX_LOCAL_QUOTE_SCAN && (ch == '$' || ch == '\'' && isOracleAlternativeQuoteStart(sql, index));
    }

    /** State for one source string. Never retain SQL or reuse a failed delimiter lookup on another input. */
    static class QuoteScanMemo {
        private int[] missingAlternativeClosers;
        private Map<Integer, Integer> unicodeClosers;
        private Map<String, Integer> lastDollarTags;
        private RawCommentSkipper nestedComments;

        // Suffix probes can enter the same nested comment from different positions.
        final int nestedCommentEnd(final String sql, final int opening) {
            if (nestedComments == null) {
                nestedComments = new RawCommentSkipper(sql, true);
            }
            return nestedComments.nestedBlockCommentEnd(opening);
        }

        // Unlike parameter tokenization, a PostgreSQL lexical check distinguishes an unclosed
        // dollar tag (-1) from a plain dollar sign (0). Reuse the per-source tag index for misses.
        final int postgresDollarEnd(final String sql, final int index, final boolean atBoundary) {
            final int tagEnd = atBoundary ? dollarQuoteTagEndAtBoundary(sql, index) : dollarQuoteTagEnd(sql, index, false);
            if (tagEnd < 0) {
                return 0;
            }
            final int after = parameterDollarQuoteEnd(sql, index, tagEnd, this);
            return after == 0 ? -1 : after;
        }

        private boolean mayHaveAlternativeCloser(final String sql, final int delimiter, final int quoteIndex) {
            if (delimiter >= 128) {
                // Non-ASCII delimiters close with the same code point. Index even supplementary characters.
                if (unicodeClosers == null) {
                    unicodeClosers = new HashMap<>();
                    for (int i = sql.indexOf('\'', 1); i >= 0; i = sql.indexOf('\'', i + 1)) {
                        final int before = sql.codePointBefore(i);
                        if (before >= 128) {
                            unicodeClosers.put(before, i);
                        }
                    }
                }
                return unicodeClosers.getOrDefault(delimiter, -1) > quoteIndex + 1 + Character.charCount(delimiter);
            }
            // A prefix pass can revisit an earlier, valid literal with the same delimiter.
            return missingAlternativeClosers == null || missingAlternativeClosers[delimiter] == 0 || quoteIndex < missingAlternativeClosers[delimiter];
        }

        private void recordMissingCloser(final int delimiter, final int quoteIndex) {
            if (missingAlternativeClosers == null) {
                missingAlternativeClosers = new int[128]; // Cache the common ASCII delimiters only.
            }
            missingAlternativeClosers[delimiter] = quoteIndex;
        }
    }

    /** Short fragments need no preprocessing or allocation. The memo only limits repeated lookahead on long inputs. */
    static QuoteScanMemo quoteMemoFor(final String token) {
        return token.length() > MAX_LOCAL_QUOTE_SCAN && (token.contains("q'") || token.contains("Q'") || token.indexOf('$') >= 0) ? new QuoteScanMemo() : null;
    }

    /** Scans that start partway through a token must avoid searching the entire token at each entry. */
    static QuoteScanMemo quoteMemoAt(final String token, final int open, final QuoteScanMemo memo) {
        return memo == null && needsQuoteMemo(token, open, token.charAt(open)) ? new QuoteScanMemo() : memo;
    }

    /** Bounds the backward walk over consecutive standalone groups before deferring to the prefix scan. */
    private static final int MAX_LOCAL_CHAIN_GROUPS = 16;

    /** {@link #previousNonWhitespaceIndex} result when a crossed line may end with a line comment. */
    private static final int UNKNOWN_PREDECESSOR = -1;

    /** {@link #previousNonWhitespaceIndex} result when only whitespace precedes the index. */
    private static final int NO_PREDECESSOR = -2;

    /**
     * Reports, without the forward prefix scan, that the group opening at {@code opening} certainly does not
     * continue a subscript chain. Mirrors {@link HashScanMemo#isSubscriptBracket}: a chain continues across
     * whitespace only after a closed group that is glued to an identifier or itself continues a chain. A
     * backward walk cannot tell whether an identifier-glued bracket is itself inside an earlier bracket-quoted
     * identifier (as in {@code [a x[1] [b]}), so a glued predecessor, a comment, a quote, a nested bracket or a
     * doubled {@code ]]} returns {@code false} and defers to the prefix scan.
     */
    private static boolean isSubscriptChainResetLocally(final String sql, int opening) {
        for (int groups = 0; groups < MAX_LOCAL_CHAIN_GROUPS; groups++) {
            final int predecessor = previousNonWhitespaceIndex(sql, opening);

            if (predecessor == NO_PREDECESSOR) {
                return true;
            }

            if (predecessor == UNKNOWN_PREDECESSOR) {
                return false;
            }

            final char ch = sql.charAt(predecessor);

            if (ch == '/') {
                // "*/" may close a comment that the forward scan treats as trivia; any other '/' is division.
                return predecessor == 0 || sql.charAt(predecessor - 1) != '*';
            }

            if (ch != ']') {
                return true;
            }

            // Walk back over a simple preceding group whose content cannot hide a bracket, quote or comment.
            int groupOpening = predecessor - 1;

            while (groupOpening >= 0 && isSimpleBracketContentChar(sql.charAt(groupOpening))) {
                groupOpening--;
            }

            if (groupOpening < 0 || sql.charAt(groupOpening) != '[' || isGluedSubscript(sql, groupOpening)) {
                return false;
            }

            // A standalone predecessor continues a chain only if it continues one itself.
            opening = groupOpening;
        }

        return false;
    }

    /**
     * Returns the index of the last non-whitespace character before {@code index}, {@link #NO_PREDECESSOR}
     * when only whitespace precedes it, or {@link #UNKNOWN_PREDECESSOR} when a crossed line may end with a
     * line comment.
     */
    private static int previousNonWhitespaceIndex(final String sql, final int index) {
        for (int i = index - 1; i >= 0; i--) {
            final char ch = sql.charAt(i);

            if (ch == ENTER || ch == ENTER_2) {
                // Scan only the preceding line: a line-comment opener there may hide the real predecessor.
                for (int k = i - 1; k >= 0 && sql.charAt(k) != ENTER && sql.charAt(k) != ENTER_2; k--) {
                    final char c = sql.charAt(k);

                    if (c == '#' || (c == '-' && k > 0 && sql.charAt(k - 1) == '-')) {
                        return UNKNOWN_PREDECESSOR;
                    }
                }
            } else if (!Character.isWhitespace(ch)) {
                return i;
            }
        }

        return NO_PREDECESSOR;
    }

    private static boolean isSimpleBracketContentChar(final char ch) {
        return ch != '[' && ch != ']' && ch != '\'' && ch != '"' && ch != '`' && ch != '$' && ch != '/' && ch != '-' && ch != '#' && ch != '*' && ch != ENTER
                && ch != ENTER_2;
    }

    /** A recognized array subscript/constructor nests, and "]]" closes two groups rather than escaping a bracket. */
    static int subscriptEndIndex(final String sql, final int fromIndex, final boolean forParameters) {
        return subscriptEndIndex(sql, fromIndex, forParameters, null);
    }

    static int subscriptEndIndex(final String sql, final int fromIndex, final boolean forParameters, final QuoteScanMemo memo) {
        return subscriptEndIndex(sql, fromIndex, forParameters, memo, false);
    }

    private static int subscriptEndIndex(final String sql, final int fromIndex, final boolean forParameters, QuoteScanMemo memo, final boolean propertyPath) {
        int depth = 1;
        for (int i = fromIndex, len = sql.length(); i < len; i++) {
            final char c = sql.charAt(i);
            if (c == SK._SINGLE_QUOTE || c == SK._DOUBLE_QUOTE || c == SK._BACKTICK) {
                memo = quoteMemoAt(sql, i, memo);
                // ParsedSql reads double- and backtick-quoted identifiers with doubled escapes
                // only. Letting a trailing backslash hide the closer here would absorb the rest
                // of the statement into this subscript before its markers are classified.
                i = parameterQuotedRegionEnd(sql, i, !forParameters || propertyPath || c == SK._SINGLE_QUOTE, memo);
            } else if (c == '$') {
                // A literal such as $$a] b$$ must not close an ARRAY row early. Both the token
                // cursor and expression renderer need the same bracket boundaries as ParsedSql.
                memo = quoteMemoAt(sql, i, memo);
                final int after = parameterDollarQuoteEnd(sql, i, memo);
                if (after > 0) {
                    i = after - 1;
                }
            } else if (c == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                // The whole subscript remains one token, including comments. Their brackets and
                // quotes are inert: exposing a commented-out closing bracket would let parameter
                // conversion read the rest of the comment as executable SQL.
                final int close = QueryUtil.nestedBlockCommentEnd(sql, i + 2);
                i = close < 0 ? len : close + 1;
            } else if (c == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i = lineCommentEnd(sql, i + 2);
            } else if (c == '[') {
                depth++;
            } else if (c == ']' && --depth == 0) {
                return i;
            }
        }
        return sql.length();
    }

    // In both t.[:name] and JSON_OBJECT(:key:[:name]), the opening bracket quotes a column.
    // Reading it as an array can let a quote or "--" in that name hide the rest of the statement.
    static boolean isBracketIdentifierPrefix(final char ch) {
        return ch == '.' || ch == ':';
    }

    /** Matches the standalone named/positional bracket exceptions used by ParsedSql, without validating names. */
    static boolean isMarkerLedSubscript(final String sql, final int opening) {
        int before = opening - 1;
        // Use Character.isWhitespace to agree with skipBackwardWhitespaceAndComments in HashScanMemo.isStandaloneMarker.
        while (before >= 0 && Character.isWhitespace(sql.charAt(before))) {
            before--;
        }
        if (before >= 0 && isBracketIdentifierPrefix(sql.charAt(before))) {
            return false;
        }
        int first = opening + 1;
        while (first < sql.length() && Character.isWhitespace(sql.charAt(first))) {
            first++;
        }
        if (first >= sql.length()) {
            return false;
        }
        final char marker = sql.charAt(first);
        if (marker == ':') {
            return first + 1 < sql.length() && isParameterIdentifierStart(sql.codePointAt(first + 1));
        }
        return marker == '?' && (first + 1 == sql.length() || !Character.isUnicodeIdentifierPart(sql.codePointAt(first + 1)));
    }

    /**
     * Returns the inclusive closing quote or {@code sql.length()} for an unterminated region. The
     * caller supplies the backslash convention for ordinary quotes. In Oracle q/nq literals a lone
     * apostrophe has no special meaning, even if it precedes a marker or a subscript delimiter.
     */
    static int parameterQuotedRegionEnd(final String sql, final int quoteIndex, final boolean backslashEscapes, final QuoteScanMemo memo) {
        final char quote = sql.charAt(quoteIndex);
        if (quote == '\'') {
            final int after = parameterAlternativeQuoteEnd(sql, quoteIndex, backslashEscapes, memo);
            if (after != 0) {
                return after < 0 ? sql.length() : after - 1;
            }
        }
        return quotedTokenEndIndex(sql, quoteIndex + 1, quote, backslashEscapes);
    }

    /**
     * Returns the exclusive end of a q/nq literal, {@code 0} for ordinary quoting or {@code -1}
     * for an unterminated alternative quote. Marker conversion and raw name rendering must agree
     * on this choice before interpreting a backslash in the literal.
     */
    static int parameterAlternativeQuoteEnd(final String sql, final int quoteIndex, final boolean backslashEscapes, final QuoteScanMemo memo) {
        // Prefer a typed empty string q'' or nq'' over an apostrophe delimiter. A later
        // empty string must not swallow intervening bindings.
        if (!isOracleAlternativeQuoteStart(sql, quoteIndex) || sql.charAt(quoteIndex + 1) == '\'') {
            return 0;
        }

        final int delimiter = sql.codePointAt(quoteIndex + 1);
        final int after = memo != null && !memo.mayHaveAlternativeCloser(sql, delimiter, quoteIndex) ? -1 : oracleAlternativeQuoteEnd(sql, quoteIndex);
        if (after >= 0) {
            return after;
        }

        // A type named q may precede any ordinary literal, including a negative number.
        // A missing alternative delimiter must not hide subsequent bindings.
        if (delimiter < 128 && memo != null) {
            memo.recordMissingCloser(delimiter, quoteIndex);
        }
        // In an unfinished q'[can't ... the apostrophe inside the word cannot end a
        // standalone typed literal. Keep such incomplete alternative literals opaque.
        if (!Character.isLetterOrDigit(delimiter) && delimiter != '_') {
            final int ordinary = quotedTokenEndIndex(sql, quoteIndex + 1, SK._SINGLE_QUOTE, backslashEscapes);
            // A short contraction such as "can't" or "it's" is ambiguous. Do not
            // mistake a following SQL keyword or longer identifier for part of that word.
            if (ordinary + 1 < sql.length() && Character.isLetter(sql.codePointBefore(ordinary))) {
                final int afterQuote = sql.codePointAt(ordinary + 1);
                if (Character.isLetter(afterQuote)) {
                    int nextAfter = ordinary + 1 + Character.charCount(afterQuote);
                    while (nextAfter < sql.length()) {
                        final int cp = sql.codePointAt(nextAfter);
                        if (!isCombiningMark(cp)) {
                            break;
                        }
                        nextAfter += Character.charCount(cp);
                    }
                    if (nextAfter == sql.length() || !isIdentifierCodePoint(sql.codePointAt(nextAfter))) {
                        return -1;
                    }
                }
            }
        }
        return 0;
    }

    /**
     * Scans an ordinary quoted region from the first character after its opener.
     * Returns the inclusive closing quote index, or {@code sql.length()} if the quote is unterminated.
     */
    static int quotedTokenEndIndex(final String sql, final int fromIndex, final char quote, final boolean backslashEscapes) {
        for (int close = sql.indexOf(quote, fromIndex); close >= 0; close = sql.indexOf(quote, close + 1)) {
            if (backslashEscapes) {
                int backslashStart = close;
                while (backslashStart > fromIndex && sql.charAt(backslashStart - 1) == '\\') {
                    backslashStart--;
                }
                // Only the consecutive run immediately before this candidate matters. Runs for
                // distinct quote candidates do not overlap, so total scanning remains linear.
                if (((close - backslashStart) & 1) != 0) {
                    continue;
                }
            }
            if (close + 1 < sql.length() && sql.charAt(close + 1) == quote) {
                close++;
            } else {
                return close;
            }
        }
        return sql.length();
    }

    /**
     * Finds the index of a specific token within a SQL statement, searching from the beginning
     * using case-insensitive matching. This is a convenience overload of
     * {@link #indexOfToken(String, String, int, boolean)} equivalent to
     * {@code indexOfToken(sql, token, 0, false)}.
     *
     * <p>Like the four-argument form, this method only reports positions where {@code token}
     * appears as a complete SQL token (or composite token such as {@code "LEFT JOIN"}), not where
     * it occurs as a substring of another identifier, and it skips matches inside line, hash and
     * block comments.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "SELECT * FROM users WHERE name = 'John' ORDER BY age";
     * int index = SqlParser.indexOfToken(sql, "ORDER BY");   // 40
     * }</pre>
     *
     * @param sql the SQL statement to search within (must not be {@code null})
     * @param token the token or composite keyword to find (must not be {@code null})
     * @return the index of the token if found, or {@code -1} if not found
     * @throws IllegalArgumentException if {@code sql} or {@code token} is {@code null}
     * @see #indexOfToken(String, String, int, boolean)
     */
    public static int indexOfToken(final String sql, final String token) {
        N.checkArgNotNull(sql, cs.sql);
        N.checkArgNotNull(token, cs.token);

        return indexOfToken(sql, token, 0, false, DEFAULT_TOKENIZER_CONFIG);
    }

    /**
     * Finds the index of a specific token within a SQL statement, searching from the given position
     * using case-insensitive matching. This is a convenience overload of
     * {@link #indexOfToken(String, String, int, boolean)} equivalent to
     * {@code indexOfToken(sql, token, fromIndex, false)}.
     *
     * <p>Like the four-argument form, this method only reports positions where {@code token}
     * appears as a complete SQL token (or composite token such as {@code "LEFT JOIN"}), not where
     * it occurs as a substring of another identifier, and it skips matches inside line, hash and
     * block comments.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "SELECT * FROM users WHERE name = 'John' ORDER BY age";
     * int whereIndex = SqlParser.indexOfToken(sql, "WHERE", 0);   // 20
     * }</pre>
     *
     * @param sql the SQL statement to search within (must not be {@code null})
     * @param token the token or composite keyword to find (must not be {@code null})
     * @param fromIndex the earliest character position at which a match may be reported (0-based); scanning still begins at the start of {@code sql} for correct tokenization, but any match starting before {@code fromIndex} is skipped; negative values are treated as {@code 0}
     * @return the index of the token if found, or {@code -1} if not found
     * @throws IllegalArgumentException if {@code sql} or {@code token} is {@code null}
     * @see #indexOfToken(String, String, int, boolean)
     */
    public static int indexOfToken(final String sql, final String token, final int fromIndex) {
        N.checkArgNotNull(sql, cs.sql);
        N.checkArgNotNull(token, cs.token);

        return indexOfToken(sql, token, fromIndex, false, DEFAULT_TOKENIZER_CONFIG);
    }

    /**
     * Finds the index of a specific token within a SQL statement starting from a given position.
     * This method is capable of finding both simple tokens and composite keywords (like "LEFT JOIN").
     * It respects SQL syntax rules, including quoted identifiers and case sensitivity options.
     *
     * <p>The method handles:</p>
     * <ul>
     *   <li>Simple tokens and operators</li>
     *   <li>Composite keywords (e.g., "GROUP BY", "LEFT JOIN"). Sub-tokens may be separated by
     *       any amount of whitespace and/or comments in the source SQL. Configured separators
     *       made entirely of SQL whitespace are also skipped between components.</li>
     *   <li>Case-sensitive and case-insensitive matching</li>
     *   <li>Quoted identifiers (the entire quoted region is matched as a single token)</li>
     *   <li>Multi-character operators</li>
     * </ul>
     *
     * <p>Unlike {@link String#indexOf(String, int)}, this method only returns a position where
     * {@code token} appears as a <em>complete</em> SQL token (or composite token), not where it
     * occurs as a substring of another identifier; matches that fall inside line/hash/block
     * comments are skipped. Leading and trailing whitespace in {@code token} is ignored, and runs
     * of whitespace inside a composite token are treated as a separator between its components, except
     * whitespace inside one of its quoted or bracketed components ({@code "BY [first name]"}). Only
     * whitespace separates components: a search string that the tokenizer would split into several tokens
     * with nothing between them ({@code "a=b"}, {@code "count(*)"}) is looked up as one token and is never
     * found; write it with blanks between its tokens ({@code "a = b"}), which also matches the unspaced source
     * text. The one exception is a {@code token} that is itself a configured separator: it is matched verbatim, so a
     * separator whose spelling begins with whitespace ({@code " ->"}) is found as the single token that
     * {@link #tokenize(String)} and {@link #nextToken(String, int)} emit for it, while its trimmed form
     * ({@code "->"}) is not found, because no such token is produced there. In a case-insensitive search,
     * a configured separator without surrounding whitespace may also match a composite token: source
     * casing or whitespace can make {@code ORDER BY} tokenize separately from a configured
     * {@code "order by"} separator. The earliest complete match of either form is returned. Within a composite token
     * ({@code "order by x"}) any whitespace-bearing configured separator is searched
     * both as the single token the tokenizer emits for it and as separate words, in a case-sensitive
     * search as well, and again the earliest match is returned. When multiple such separators occur,
     * each may independently appear as one token or as separate words. An explicit
     * search for a configured single whitespace separator matches that source character, including
     * within a whitespace run; ordinary next-token scanning still skips whitespace. Exception:
     * {@code nextToken}, {@code nextTokenEndIndex} and {@code indexOfToken} consume the line terminator that
     * ends a {@code --} or {@code #} line comment, so a whitespace separator (or a separator beginning with
     * one) immediately after a line comment is not reported by them, although {@code tokenize} emits it.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "SELECT * FROM users WHERE name = 'John' ORDER BY age";
     * int index = SqlParser.indexOfToken(sql, "ORDER BY", 0, false);
     * // Returns: 40 (the position where "ORDER BY" starts)
     *
     * int whereIndex = SqlParser.indexOfToken(sql, "WHERE", 0, false);
     * // Returns: 20 (the position where "WHERE" starts)
     * }</pre>
     *
     * @param sql the SQL statement to search within (must not be {@code null})
     * @param token the token or composite keyword to find (must not be {@code null})
     * @param fromIndex the earliest character position at which a match may be reported (0-based); scanning still begins at the start of {@code sql} for correct tokenization, but any match starting before {@code fromIndex} is skipped; negative values are treated as {@code 0}
     * @param caseSensitive whether the search should be case-sensitive
     * @return the index of the token if found, or {@code -1} if not found
     * @throws IllegalArgumentException if {@code sql} or {@code token} is {@code null}
     */
    public static int indexOfToken(final String sql, final String token, final int fromIndex, final boolean caseSensitive) {
        N.checkArgNotNull(sql, cs.sql);
        N.checkArgNotNull(token, cs.token);

        return indexOfToken(sql, token, fromIndex, caseSensitive, DEFAULT_TOKENIZER_CONFIG);
    }

    private static int indexOfToken(final String sql, final String token, final int fromIndex, final boolean caseSensitive,
            final TokenizerConfig tokenizerConfig) {
        if (token.isEmpty() || fromIndex >= sql.length() || sql.isEmpty()) {
            return N.INDEX_NOT_FOUND;
        }

        // Strip Character.isWhitespace only (not String.trim(), which also strips NUL and other non-whitespace
        // ASCII control characters that tokenize as word characters, and leaves U+3000 intact).
        final String trimmedToken = token.strip();
        String searchToken = token;
        String[] componentTokens = null;
        String[] bracketComponents = null;

        // A configured separator is searched for exactly as the tokenizer emits it, before any whitespace
        // normalization. A separator that begins with whitespace (" ->") is one token to tokenize(...) and
        // nextToken(...), so trimming it here would instead look for a "->" token that is never produced.
        if (tokenizerConfig.isConfiguredSeparator(token, caseSensitive)) {
            searchToken = token;
        } else if (!trimmedToken.isEmpty() && ((!token.equals(trimmedToken) && tokenizerConfig.isConfiguredSeparator(trimmedToken, caseSensitive))
                // A quoted ']' before whitespace in a subscript must not split the search term.
                || trimmedToken.startsWith("[") && trimmedToken.endsWith("]") && subscriptEndIndex(trimmedToken, 1, false) == trimmedToken.length() - 1
                || nextTokenBounds(trimmedToken, 0, tokenizerConfig, null, WhitespaceMode.SKIP_SINGLE) == tokenBounds(0, trimmedToken.length()))) {
            // Normalize padding before recognizing a separator in another case, too. Otherwise padded
            // " ORDER BY " cannot find the single token emitted for a configured "order by" separator.
            // Quoted tokens and configurations that remove space from the separator set also stay whole.
            searchToken = trimmedToken;
            // A subscript containing a quoted ']' may also spell two independent
            // bracket identifiers. Let the context in the source decide which one matches.
            if (trimmedToken.startsWith("[") && trimmedToken.endsWith("]") && trimmedToken.indexOf(']', 1) < trimmedToken.length() - 1) {
                bracketComponents = scanTokenComponents(trimmedToken, tokenizerConfig);
            }
        } else {
            // Skip the static compositeTokens map when custom separators contain whitespace-separated parts (e.g. " BY"),
            // so scanTokenComponents expands every whitespace-bearing separator into its component parts.
            componentTokens = !tokenizerConfig.whitespaceSeparatorParts.isEmpty() ? null : compositeTokens.get(trimmedToken);

            if (componentTokens == null) {
                componentTokens = scanTokenComponents(token, tokenizerConfig);
            }

            if (componentTokens == null) {
                componentTokens = splitTokenComponents(token);
            }
        }

        // Component splitting trims surrounding whitespace. Use the normalized single component for comparisons
        // as well; otherwise a padded target such as "  WHERE  " is classified as one token above
        // but can never match because the scanner produces "WHERE" without the padding.
        if (componentTokens != null && componentTokens.length == 1) {
            searchToken = componentTokens[0];
        }

        if (componentTokens == null || componentTokens.length <= 1) {
            final int sqlLength = sql.length();
            final int startIndex = Math.max(0, fromIndex);
            final boolean compositeFallback = !caseSensitive && searchToken.equals(trimmedToken)
                    && (tokenizerConfig.compoundSeparators.containsKey(searchToken) || tokenizerConfig.hasCaseInsensitiveSeparators()
                            && tokenizerConfig.matchesCaseInsensitiveSeparator(searchToken) && hasMultipleTokenComponents(searchToken));
            final boolean bracketFallback = bracketComponents != null && bracketComponents.length > 1;
            // Both kinds of composite fallback can need two source passes. Preserve one
            // memo for that uncommon fallback, avoiding duplicate contextual tables. Ordinary
            // searches retain lazy allocation without inspecting the unvisited source suffix.
            final HashScanMemo memo = (compositeFallback || bracketFallback) && (sql.indexOf('#') >= 0 || sql.indexOf('[') >= 0) ? new HashScanMemo(sql) : null;
            // Public fromIndex can be inside a quote/comment: scan from zero, then filter starts.
            final int result = findToken(sql, searchToken, startIndex, caseSensitive, tokenizerConfig, memo);
            // Separator recognition is case-sensitive even when search is not. A letter-bearing
            // separator such as "order by" can therefore appear as separate ORDER/BY tokens in SQL,
            // and a multi-word punctuation separator such as "- >" can appear with extra spacing.
            // Keep whitespace-prefixed separators verbatim, and avoid this extra scan for the default
            // punctuation-only configuration. A composite match must precede any whole-token match.
            if ((compositeFallback || bracketFallback) && result != startIndex) {
                String[] separatedTokens = bracketFallback ? bracketComponents : tokenizerConfig.compoundSeparators.get(searchToken);

                if (separatedTokens == null) {
                    separatedTokens = compositeTokens.get(searchToken);
                }

                if (separatedTokens == null) {
                    separatedTokens = splitTokenComponents(searchToken);
                }

                if (separatedTokens.length > 1) {
                    final int compositeResult = indexOfCompositeToken(sql, separatedTokens, fromIndex, result < 0 ? sqlLength : result, caseSensitive,
                            tokenizerConfig, memo);

                    if (compositeResult >= 0) {
                        return compositeResult;
                    }
                }
            }

            return result;
        }

        return indexOfCompositeToken(sql, componentTokens, fromIndex, sql.length(), caseSensitive, tokenizerConfig, null);
    }

    private static boolean containsWhitespace(final String text) {
        for (int i = 0, len = text.length(); i < len; i++) {
            if (Character.isWhitespace(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks the whitespace split used by configured-separator fallback without allocating its components.
     * Must equal {@code splitTokenComponents(token).length > 1}: both ignore empty components and split
     * on {@link Character#isWhitespace(char)}. This invariant controls fallback eligibility, not just allocation.
     */
    private static boolean hasMultipleTokenComponents(final String token) {
        boolean firstComponent = false;
        boolean gap = false;
        for (int i = 0; i < token.length(); i++) {
            if (Character.isWhitespace(token.charAt(i))) {
                gap = firstComponent;
            } else if (gap) {
                return true;
            } else {
                firstComponent = true;
            }
        }
        return false;
    }

    /**
     * Splits a composite search token into the tokens the scanner reads it as, so that a quoted or bracketed component
     * containing whitespace ({@code "BY [first name]"}, {@code "= 'a  b'"}) stays one component instead of being cut at
     * that whitespace. Returns {@code null}, so that the caller falls back to {@link #splitTokenComponents(String)},
     * unless every scanned component boundary is separated by whitespace (or a component itself begins or ends with
     * whitespace, such as a configured {@code " ->"} or {@code " BY"} separator), only whitespace lies between them
     * (no comment was dropped, as for a standalone {@code "#tmp t"}), every whitespace character outside a component's
     * quoted/bracketed span and outside a configured multi-character separator is a configured separator, and any
     * component holding such whitespace outside a quoted/bracketed span is itself a configured separator ({@code "order by"}
     * under a configuration that adds it). The result therefore differs from whitespace splitting only by keeping such
     * quoted or bracketed components whole while expanding whitespace-bearing configured separators into their parts,
     * which {@link #indexOfStreamingCompositeToken} matches independently against either joined or split source tokens.
     */
    private static String[] scanTokenComponents(final String token, final TokenizerConfig tokenizerConfig) {
        final List<String> components = new ArrayList<>();
        final int len = token.length();
        // Reuse prefix lookups and failed q/nq delimiter searches across all components of a long pattern.
        final HashScanMemo memo = token.indexOf('#') >= 0 || token.indexOf('[') >= 0
                || token.length() > MAX_LOCAL_QUOTE_SCAN && (token.contains("q'") || token.contains("Q'")) ? new HashScanMemo(token) : null;
        int index = 0;

        while (true) {
            final long bounds = nextTokenBounds(token, index, tokenizerConfig, memo, WhitespaceMode.SKIP_ALL);
            final int start = (int) (bounds >>> 32);
            final int end = (int) bounds;

            for (int i = index; i < start; i++) {
                if (!Character.isWhitespace(token.charAt(i))) {
                    return null;
                }
            }

            if (start == end) {
                break;
            }

            // A configured separator may itself begin or end with whitespace (" ->", "-> ", " BY"),
            // which already provides the boundary against its adjacent component.
            if ((start > 0 && !Character.isWhitespace(token.charAt(start)) && !Character.isWhitespace(token.charAt(start - 1)))
                    || (end < len && !Character.isWhitespace(token.charAt(end - 1)) && !Character.isWhitespace(token.charAt(end)))) {
                return null;
            }

            int quoteStart = -1;
            boolean hasWhitespace = false;
            boolean hasUnquotedNonSeparatorWhitespace = false;

            for (int i = start; i < end; i++) {
                final char ch = token.charAt(i);

                if (quoteStart < 0 && isQuoteOpener(ch)) {
                    quoteStart = i;
                }

                if (Character.isWhitespace(ch)) {
                    // Non-separator Java whitespace (e.g. U+3000) is kept inside a quoted/bracketed span because
                    // nextTokenBounds runs from the first quote/'[' through end; outside that span it is rejected
                    // unless the component itself is a configured separator.
                    if (quoteStart < 0 && !tokenizerConfig.isSingleCharSeparator(ch)) {
                        hasUnquotedNonSeparatorWhitespace = true;
                    }

                    hasWhitespace = true;
                }
            }

            // Only a quoted or bracketed component keeps its inner whitespace, including one whose quoted or bracketed
            // region follows a prefix (N'a b', E'a b', ARRAY[1, 2], x.[a b]), and a configured multi-character separator
            // such as "order by", " BY", or " ->" (which never holds a quote or '['), which is expanded into its parts
            // so each occurrence in the source can match independently whether emitted as one separator token or split.
            final String component = token.substring(start, end);
            if ((hasUnquotedNonSeparatorWhitespace || hasWhitespace && quoteStart < 0) && !tokenizerConfig.isConfiguredSeparator(component, true)) {
                return null;
            }

            final String[] parts = hasWhitespace ? tokenizerConfig.whitespaceSeparatorParts.get(component) : null;
            if (parts == null) {
                components.add(component);
            } else {
                Collections.addAll(components, parts);
            }
            index = end;
        }

        return components.toArray(EMPTY_STRING_ARRAY);
    }

    /** Compares source ranges without allocating the tokens preceding a match. */
    private static int findToken(final String sql, final String token, final int fromIndex, final boolean caseSensitive, final TokenizerConfig tokenizerConfig,
            HashScanMemo memo) {
        for (int index = 0; index < sql.length();) {
            long bounds = nextSearchTokenBounds(sql, index, tokenizerConfig, memo, WhitespaceMode.EMIT);
            if (bounds < 0) {
                memo = new HashScanMemo(sql);
                bounds = resumeSearchTokenBounds(sql, bounds, tokenizerConfig, memo, WhitespaceMode.EMIT);
            }
            final int start = (int) (bounds >>> 32);
            final int end = (int) bounds;
            if (start == end) {
                break;
            }
            if (start >= fromIndex && matchesToken(sql, start, end, token, caseSensitive)) {
                return start;
            }
            index = end;
        }
        return N.INDEX_NOT_FOUND;
    }

    /**
     * A search allocates context only when the scanner first needs it. Its negative response carries
     * the suspended token start and scan position; ordinary packed bounds are always nonnegative.
     */
    private static long nextSearchTokenBounds(final String sql, final int fromIndex, final TokenizerConfig tokenizerConfig, final HashScanMemo memo,
            final WhitespaceMode whitespace) {
        return nextTokenBounds(sql, fromIndex, tokenizerConfig, memo, whitespace, null, true, -1);
    }

    /**
     * The sign bit tags a suspension. start + 1 encodes the no-token-yet value -1 as zero and otherwise
     * fits in the remaining 31 bits: a token starts before the String's at-most-Integer.MAX_VALUE length.
     */
    private static long deferredSearchTokenBounds(final int start, final int index) {
        return ((long) (Integer.MIN_VALUE | (start + 1)) << 32) | index;
    }

    /** Resumes at the contextual character, retaining any token prefix without reading it again. */
    private static long resumeSearchTokenBounds(final String sql, final long deferred, final TokenizerConfig tokenizerConfig, final HashScanMemo memo,
            final WhitespaceMode whitespace) {
        final int start = ((int) (deferred >>> 32) & Integer.MAX_VALUE) - 1;
        return nextTokenBounds(sql, (int) deferred, tokenizerConfig, memo, whitespace, null, false, start);
    }

    private static boolean matchesToken(final String sql, final int start, final int end, final String token, final boolean caseSensitive) {
        return end - start == token.length() && sql.regionMatches(!caseSensitive, start, token, 0, token.length());
    }

    /**
     * Matches {@code sql[start, end)} against an uppercase ASCII SQL keyword using ASCII-only case folding.
     * Unlike {@link #matchesToken}, Unicode lookalikes such as {@code \u017F} (long s), {@code \u0130} (dotted I),
     * {@code \u0131} (dotless i), and {@code \u212A} (Kelvin sign) never fold onto ASCII letters, so accepted leading
     * statement verbs must be genuine ASCII SQL keywords while reject-only security scanners keep Unicode-folding
     * {@link #matchesToken} to fail closed.
     */
    static boolean matchesAsciiKeyword(final String sql, final int start, final int end, final String asciiUpperKeyword) {
        final int len = asciiUpperKeyword.length();
        if (end - start != len || start < 0 || end < start || end > sql.length()) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            final char c = sql.charAt(start + i);
            final char expected = asciiUpperKeyword.charAt(i);
            if (c != expected && (c < 'a' || c > 'z' || c - ('a' - 'A') != expected)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesAnyToken(final String sql, final int start, final int end, final String[] tokens) {
        for (int i = start; i < end; i++) {
            if (sql.charAt(i) > 127) {
                // Preserve ROOT-uppercase matching for hash context, which differs from Unicode
                // equalsIgnoreCase for letters such as dotted capital I. ASCII needs no copy.
                final String upper = sql.substring(start, end).toUpperCase(Locale.ROOT);
                for (final String token : tokens) {
                    if (upper.equals(token)) {
                        return true;
                    }
                }
                return false;
            }
        }
        for (final String token : tokens) {
            if (matchesToken(sql, start, end, token, false)) {
                return true;
            }
        }
        return false;
    }

    /** Finds a composite token starting before {@code toIndex}, sharing a lazy memo across candidate retries. */
    private static int indexOfCompositeToken(final String sql, final String[] componentTokens, final int fromIndex, final int toIndex,
            final boolean caseSensitive, final TokenizerConfig tokenizerConfig, HashScanMemo memo) {
        // Built-in composites contain at most three components. Keep their small, allocation-free
        // candidate loop. Long patterns and whitespace-bearing separators need the streaming matcher
        // so every separator occurrence expands independently against the source token stream.
        if (componentTokens.length > 8 || !tokenizerConfig.whitespaceSeparatorParts.isEmpty()) {
            return indexOfStreamingCompositeToken(sql, componentTokens, fromIndex, toIndex, caseSensitive, tokenizerConfig, memo);
        }

        for (int index = 0; index < sql.length();) {
            long bounds = nextSearchTokenBounds(sql, index, tokenizerConfig, memo, WhitespaceMode.SKIP_ALL);
            if (bounds < 0) {
                memo = new HashScanMemo(sql);
                bounds = resumeSearchTokenBounds(sql, bounds, tokenizerConfig, memo, WhitespaceMode.SKIP_ALL);
            }
            final int start = (int) (bounds >>> 32);
            final int end = (int) bounds;
            if (start == end || start >= toIndex) {
                break;
            }
            // On a mismatch, resume after this first token, retaining overlapping candidates.
            index = end;
            if (start < fromIndex || !matchesToken(sql, start, end, componentTokens[0], caseSensitive)) {
                continue;
            }

            int tmpIndex = end;
            boolean matched = true;

            for (int i = 1; i < componentTokens.length; i++) {
                long nextBounds = nextSearchTokenBounds(sql, tmpIndex, tokenizerConfig, memo, WhitespaceMode.SKIP_ALL);
                if (nextBounds < 0) {
                    memo = new HashScanMemo(sql);
                    nextBounds = resumeSearchTokenBounds(sql, nextBounds, tokenizerConfig, memo, WhitespaceMode.SKIP_ALL);
                }
                final int nextStart = (int) (nextBounds >>> 32);
                final int nextEnd = (int) nextBounds;
                if (nextStart == nextEnd || !matchesToken(sql, nextStart, nextEnd, componentTokens[i], caseSensitive)) {
                    matched = false;
                    break;
                }
                tmpIndex = nextEnd;
            }

            if (matched) {
                return start;
            }
        }

        return N.INDEX_NOT_FOUND;
    }

    /**
     * Matches component sequences with a failure function, so every source token is scanned once
     * even when many candidate prefixes overlap. Only source start positions, never token strings, are
     * retained in the ring. Comparisons use the same Unicode case rules as ordinary token matching.
     */
    private static int indexOfStreamingCompositeToken(final String sql, final String[] components, final int fromIndex, final int toIndex,
            final boolean caseSensitive, final TokenizerConfig tokenizerConfig, HashScanMemo memo) {
        final int count = components.length;
        final int[] fallback = new int[count];
        final int[] starts = new int[count];

        for (int i = 1, matched = 0; i < count; i++) {
            final String component = components[i];
            while (matched > 0 && !matchesToken(component, 0, component.length(), components[matched], caseSensitive)) {
                matched = fallback[matched - 1];
            }
            if (matchesToken(component, 0, component.length(), components[matched], caseSensitive)) {
                matched++;
            }
            fallback[i] = matched;
        }

        int matched = 0;
        int slot = 0;
        for (int index = 0; index < sql.length();) {
            long bounds = nextSearchTokenBounds(sql, index, tokenizerConfig, memo, WhitespaceMode.SKIP_ALL);
            if (bounds < 0) {
                memo = new HashScanMemo(sql);
                bounds = resumeSearchTokenBounds(sql, bounds, tokenizerConfig, memo, WhitespaceMode.SKIP_ALL);
            }
            final int start = (int) (bounds >>> 32);
            final int end = (int) bounds;
            if (start == end) {
                break;
            }
            index = end;
            if (start < fromIndex) {
                continue;
            }

            // Expand each whitespace-bearing configured separator independently (e.g. "order by", " BY", " NULLS", " ->").
            // Mark interior starts invalid so a suffix such as "by x" cannot match the middle of an emitted "order by" separator.
            final String separator = end - start > 1 && !tokenizerConfig.whitespaceSeparatorParts.isEmpty()
                    ? matchMultiCharSeparator(sql, sql.length(), start, tokenizerConfig)
                    : null;
            final String[] parts = separator != null && separator.length() == end - start ? tokenizerConfig.whitespaceSeparatorParts.get(separator) : null;
            final int partCount = parts == null ? 1 : parts.length;

            for (int part = 0; part < partCount; part++) {
                starts[slot] = part == 0 ? start : -1;
                final String source = parts == null ? sql : parts[part];
                final int from = parts == null ? start : 0;
                final int to = parts == null ? end : source.length();

                while (matched > 0 && !matchesToken(source, from, to, components[matched], caseSensitive)) {
                    matched = fallback[matched - 1];
                }
                if (matched == 0 && start >= toIndex) {
                    return N.INDEX_NOT_FOUND;
                }
                if (matchesToken(source, from, to, components[matched], caseSensitive)) {
                    matched++;
                }
                slot = slot + 1 == count ? 0 : slot + 1;
                if (matched == count) {
                    final int result = starts[slot];
                    if (result >= 0 && part + 1 == partCount) {
                        return result < toIndex ? result : N.INDEX_NOT_FOUND;
                    }
                    // The match cut through a separator. Keep overlapping prefixes for the next part.
                    matched = fallback[matched - 1];
                }
            }
        }

        return N.INDEX_NOT_FOUND;
    }

    /**
     * Extracts the next token from a SQL statement starting at the specified index.
     * This method skips leading whitespace separators and returns the next meaningful token,
     * which could be a keyword, identifier, operator, or separator. With the built-in
     * configuration, the whitespace separators are space, horizontal tab, line feed, carriage
     * return, and form feed.
     *
     * <p>For a consecutive walk through the same SQL, {@link #cursor(String)} retains lexical context
     * between tokens and exposes both source bounds and optional token text from each advance.</p>
     *
     * <p>The method handles:</p>
     * <ul>
     *   <li>Whitespace skipping (only between tokens; once a token has begun accumulating,
     *       a comment or whitespace ends it).</li>
     *   <li>Comment skipping when encountered before any token character (line {@code -- ...},
     *       MySQL hash {@code # ...}, and block {@code /* ... *}{@code /} comments are all skipped).</li>
     *   <li>Quoted identifiers (the entire quoted string, including the quotes, is returned).</li>
     *   <li>Multi-character operators (e.g., {@code >=}, {@code !=}).</li>
     *   <li>Single-character tokens.</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "SELECT   name,   age FROM users";
     * String token1 = SqlParser.nextToken(sql, 6);    // Returns: "name" (skips spaces after SELECT)
     * String token2 = SqlParser.nextToken(sql, 13);   // Returns: ","
     * String token3 = SqlParser.nextToken(sql, 14);   // Returns: "age" (skips spaces after comma)
     * }</pre>
     *
     * @param sql the SQL statement to extract the token from (must not be {@code null})
     * @param fromIndex the starting position for extraction (0-based); negative values are treated as {@code 0}
     * @return the next token found, or an empty string if no more tokens exist
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     * @see #cursor(String)
     */
    public static String nextToken(final String sql, final int fromIndex) {
        N.checkArgNotNull(sql, cs.sql);

        return nextToken(sql, fromIndex, DEFAULT_TOKENIZER_CONFIG);
    }

    private static String nextToken(final String sql, final int fromIndex, final TokenizerConfig tokenizerConfig) {
        final long bounds = nextTokenBounds(sql, fromIndex, tokenizerConfig, null, WhitespaceMode.SKIP_SINGLE);
        final int start = (int) (bounds >>> 32);
        final int end = (int) bounds;
        return start == end ? "" : tokenText(sql, start, end);
    }

    /**
     * Returns the position just past the next token in a SQL statement, scanning from
     * the specified index. This is the position-returning companion to
     * {@link #nextToken(String, int)}: it applies the identical scanning rules (skipping leading
     * whitespace separators and comments, treating a quoted region or multi-character operator as
     * one token) but returns the end index of that token instead of its text. With the built-in
     * configuration, the whitespace separators are space, horizontal tab, line feed, carriage
     * return, and form feed. A caller can therefore obtain the next token together with its bounds
     * without re-scanning the string with {@link String#indexOf(int)}.
     *
     * <p>The returned index is the offset of the first character <em>after</em> the next token,
     * suitable for passing back as the {@code fromIndex} of a subsequent call to advance through
     * the SQL. Equivalently, {@code sql.substring(returnedStart, nextTokenEndIndex(sql, fromIndex))}
     * spans the same token returned by {@link #nextToken(String, int)} (where {@code returnedStart}
     * is the index of that token's first character).</p>
     *
     * <p>If no further token exists (only trailing whitespace and/or comments remain), the length
     * of {@code sql} is returned, consistent with {@link #nextToken(String, int)} returning an empty
     * string in that case.</p>
     *
     * <p>For consecutive bounds lookups, {@link #cursor(String)} retains lexical context between
     * advances and materializes token text only when requested.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = "SELECT   name,   age FROM users";
     * int end1 = SqlParser.nextTokenEndIndex(sql, 6);    // 13 (just past "name")
     * int end2 = SqlParser.nextTokenEndIndex(sql, 13);   // 14 (just past ",")
     * int end3 = SqlParser.nextTokenEndIndex(sql, 14);   // 20 (just past "age")
     * }</pre>
     *
     * @param sql the SQL statement to scan (must not be {@code null})
     * @param fromIndex the starting position for scanning (0-based); negative values are treated as {@code 0}
     * @return the index immediately after the next token, or the length of {@code sql} if no further token exists
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     * @see #nextToken(String, int)
     * @see #cursor(String)
     */
    public static int nextTokenEndIndex(final String sql, final int fromIndex) {
        N.checkArgNotNull(sql, cs.sql);

        return nextTokenEndIndex(sql, fromIndex, DEFAULT_TOKENIZER_CONFIG);
    }

    private static int nextTokenEndIndex(final String sql, final int fromIndex, final TokenizerConfig tokenizerConfig) {
        return (int) nextTokenBounds(sql, fromIndex, tokenizerConfig, null, WhitespaceMode.SKIP_SINGLE);
    }

    /** Explicit searches report whitespace, cursors skip single characters, composites skip whole whitespace tokens. */
    private enum WhitespaceMode {
        EMIT, SKIP_SINGLE, SKIP_ALL
    }

    /**
     * Scans one contiguous source range. Packing start/end into a long avoids allocating a token or
     * cursor for position-only callers, and keeps nextToken and nextTokenEndIndex on identical rules.
     * A longer configured separator containing non-whitespace
     * always wins before whitespace is skipped (for example, " ->" starts at its leading blank).
     */
    private static long nextTokenBounds(final String sql, final int fromIndex, final TokenizerConfig tokenizerConfig, final HashScanMemo memo,
            final WhitespaceMode whitespace) {
        return nextTokenBounds(sql, fromIndex, tokenizerConfig, memo, whitespace, null, false, -1);
    }

    private static long nextTokenBounds(final String sql, final int fromIndex, final TokenizerConfig tokenizerConfig, HashScanMemo memo,
            final WhitespaceMode whitespace, final TokenCursor cursor, final boolean deferMemo, final int tokenStart) {
        final int len = sql.length();
        int start = tokenStart;
        for (int index = Math.max(0, fromIndex); index < len; index++) {
            final char ch = sql.charAt(index);
            if (ch < 128 ? tokenizerConfig.asciiCharacterKinds[ch] == 0 : !tokenizerConfig.hasNonAsciiSeparators) {
                if (start < 0) {
                    start = index;
                }
                continue;
            }
            String separator = null;
            boolean hashWord = ch == '#' && index + 1 < len && sql.charAt(index + 1) == '{';
            if (ch == '#' && !hashWord && hashIdentifierPrefixStart(sql, len, index) >= 0) {
                // Markers and punctuation operators need no context memo. Allocate only for a
                // possible hash-prefixed name; callers scanning several tokens can share it.
                if (memo == null) {
                    if (deferMemo) {
                        return deferredSearchTokenBounds(start, index);
                    }
                    memo = new HashScanMemo(sql);
                    if (cursor != null) {
                        cursor.memo = memo;
                    }
                }
                hashWord = isLikelyHashPrefixedIdentifier(sql, len, index, tokenizerConfig, memo);
            }
            if ((ch == '-' && index + 1 < len && sql.charAt(index + 1) == '-')
                    || (ch == '#' && !hashWord && (separator = matchMultiCharSeparator(sql, len, index, tokenizerConfig)) == null)) {
                if (start >= 0) {
                    return tokenBounds(start, index);
                }
                // Unlike tokenize, the scanners consume the line terminator with the comment.
                index = lineCommentEnd(sql, index + 1);
                // Consume both chars of a CRLF pair so "\r\n" matches single-char "\n" / "\r" behavior.
                if (index + 1 < len && sql.charAt(index) == ENTER_2 && sql.charAt(index + 1) == ENTER) {
                    index++;
                }
            } else if (ch == '/' && index + 1 < len && sql.charAt(index + 1) == '*') {
                if (start >= 0) {
                    return tokenBounds(start, index);
                }
                final int close = sql.indexOf("*/", index + 2);
                index = close < 0 ? len : close + 1;
            } else if (ch == '[') {
                final boolean glued = isGluedSubscript(sql, index);
                final boolean chainReset = !glued && isSubscriptChainResetLocally(sql, index);
                if (memo == null && (len > MAX_LOCAL_QUOTE_SCAN || !glued && !chainReset)) {
                    if (deferMemo) {
                        return deferredSearchTokenBounds(start, index);
                    }
                    memo = new HashScanMemo(sql);
                    if (cursor != null) {
                        cursor.memo = memo;
                    }
                }
                final boolean isSubscript = glued || (chainReset ? isMarkerLedSubscript(sql, index) : memo.isSubscriptBracket(index, tokenizerConfig));
                final int close = isSubscript ? subscriptEndIndex(sql, index + 1, false, memo) : quotedTokenEndIndex(sql, index + 1, ']', false);
                return tokenBounds(start < 0 ? index : start, close < len ? close + 1 : len);
            } else if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK) {
                if (memo == null && needsQuoteMemo(sql, index, ch)) {
                    if (deferMemo) {
                        return deferredSearchTokenBounds(start, index);
                    }
                    memo = new HashScanMemo(sql);
                    if (cursor != null) {
                        cursor.memo = memo;
                    }
                }
                final int close = parameterQuotedRegionEnd(sql, index, true, memo);
                return tokenBounds(start < 0 ? index : start, close < len ? close + 1 : len);
            } else if (!hashWord && (separator != null || (separator = matchMultiCharSeparator(sql, len, index, tokenizerConfig)) != null
                    || tokenizerConfig.isSingleCharSeparator(ch))) {
                if (start >= 0) {
                    return tokenBounds(start, index);
                }
                if (separator != null) {
                    if (whitespace == WhitespaceMode.SKIP_ALL && isTokenWhitespaceOnly(separator)) {
                        index += separator.length() - 1;
                        continue;
                    }
                    return tokenBounds(index, index + separator.length());
                }
                if (whitespace == WhitespaceMode.EMIT || !isTokenWhitespace(ch)) {
                    return tokenBounds(index, index + 1);
                }
            } else if (start < 0) {
                start = index;
            }
        }
        return tokenBounds(start < 0 ? len : start, len);
    }

    /** First CR or LF at or after {@code index}, or the text length if neither occurs. */
    static int lineCommentEnd(final String sql, int index) {
        // Scan both terminators together. Separate unbounded indexOf calls would repeatedly scan
        // the remaining SQL when a file uses only one newline convention, making many comments quadratic.
        while (index < sql.length()) {
            final char ch = sql.charAt(index);
            if (ch == ENTER || ch == ENTER_2) {
                break;
            }
            index++;
        }
        return index;
    }

    /**
     * Whether {@code text[from, to)} (the rest of a line after a lone carriage return that ended a line comment, up to
     * its line feed or the end of the text) holds only token whitespace and comments that every reading ends within
     * it. MySQL, SQLite and CockroachDB read all of it as the comment the carriage return did not end; other databases
     * read it as SQL, so it reads the same everywhere only if it is nothing there too ({@code -- a\r-- b\n}). Accepted:
     * a {@code --} comment MySQL also reads as one (whitespace or a control character after the dashes; it runs to the
     * next carriage return or line feed), and a block comment closed before {@code to} that holds no {@code /*} (its
     * end would depend on nesting) and is not a MySQL executable comment or optimizer hint ({@code /*!}, {@code /*M!},
     * {@code /*m!}, {@code /*+}). A {@code #} is an operator to PostgreSQL, so it is text here.
     */
    static boolean holdsOnlyCommentsUpTo(final String text, int from, final int to) {
        while (from < to) {
            final char ch = text.charAt(from);

            if (isTokenWhitespace(ch)) {
                from++;
            } else if (ch == '-' && from + 1 < to && text.charAt(from + 1) == '-' && isMySqlDashCommentStart(text, to, from)) {
                from += 2;
                while (from < to && text.charAt(from) != '\r' && text.charAt(from) != '\n') {
                    from++;
                }
            } else if (ch == '/' && from + 1 < to && text.charAt(from + 1) == '*') {
                // Apply the tokenizer's executable-comment rule here too, including both /*M! and /*m!.
                if (isCodeBlockComment(text, from)) {
                    return false;
                }

                int k = from + 2;
                while (k + 1 < to && !(text.charAt(k) == '*' && text.charAt(k + 1) == '/')) {
                    if (text.charAt(k) == '/' && text.charAt(k + 1) == '*') {
                        return false;
                    }
                    k++;
                }

                if (k + 1 >= to) {
                    return false; // not closed on this line
                }
                from = k + 2;
            } else {
                return false;
            }
        }

        return true;
    }

    private static long tokenBounds(final int start, final int end) {
        return ((long) start << 32) | end;
    }

    /**
     * Whether the character {@code ch} at {@code index} is a separator in context: a {@code '#'} that opens a
     * MyBatis <code>#{...}</code> marker or a hash-prefixed identifier ({@code #temp}, {@code ##global}) is not.
     */
    private static boolean isSeparator(final String str, final int len, final int index, final char ch, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        // for Ibatis/Mybatis
        if (ch == '#' && index < len - 1 && str.charAt(index + 1) == '{') {
            return false;
        }

        if (ch == '#' && isLikelyHashPrefixedIdentifier(str, len, index, tokenizerConfig, memo)) {
            return false;
        }

        if (tokenizerConfig.isSingleCharSeparator(ch)) {
            return true;
        }

        return matchMultiCharSeparator(str, len, index, tokenizerConfig) != null;
    }

    private static boolean isJavaWhitespaceRange(final String sql, final int start, final int end) {
        if (start < 0) {
            return true;
        }
        for (int i = start; i < end; i++) {
            if (!Character.isWhitespace(sql.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static void appendSpaceAfterSkippedBlockCommentIfNeeded(final String sql, final int sqlLength, final int commentEndIndex, final List<String> tokens,
            final TokenizerConfig tokenizerConfig, final HashScanMemo memo, final boolean forParameters, final boolean keepCodeComments,
            final boolean hashComments) {
        final int nextIndex = commentEndIndex + 1;

        if (nextIndex >= sqlLength || tokens.isEmpty() || SK.SPACE.equals(tokens.get(tokens.size() - 1))) {
            return;
        }

        final char nextChar = sql.charAt(nextIndex);

        // Only a configured whitespace separator emits its own " " token on the next iteration. Other Java whitespace
        // (VT, U+2003, U+3000, ...) is a word character to the tokenizer, so without this space it would merge with
        // the token before the comment.
        if (isTokenWhitespace(nextChar) && tokenizerConfig.isSingleCharSeparator(nextChar)) {
            return;
        }

        // If the next iteration will strip a trailing line comment, do not emit a synthetic space now (which would
        // remain as a spurious trailing " " when the line comment runs to EOF). If a newline follows the comment,
        // the newline itself will emit the separating " ".
        if (nextChar == '-' && nextIndex + 1 < sqlLength && sql.charAt(nextIndex + 1) == '-'
                && (!forParameters || isMySqlDashCommentStart(sql, sqlLength, nextIndex)) && !keepCodeComments) {
            return;
        }
        if (nextChar == '#' && hashComments && !keepCodeComments && !(nextIndex + 1 < sqlLength && sql.charAt(nextIndex + 1) == '{')
                && matchMultiCharSeparator(sql, sqlLength, nextIndex, tokenizerConfig) == null && !(hashIdentifierPrefixStart(sql, sqlLength, nextIndex) >= 0
                        && isLikelyHashPrefixedIdentifier(sql, sqlLength, nextIndex, tokenizerConfig, memo))) {
            return;
        }

        // Quote openers take precedence even when registered as separators. Without this
        // boundary "name/* gap */[alias]" would look like the subscript "name[alias]".
        if (isQuoteOpener(nextChar) || !isSeparator(sql, sqlLength, nextIndex, nextChar, tokenizerConfig, memo)
                || wouldMergeAcrossComment(tokens, sql, nextIndex, tokenizerConfig)) {
            tokens.add(SK.SPACE);
        }
    }

    /** Keeps comment removal from creating a different operator, comment opener, or pgJDBC {@code ??} escape. */
    private static boolean wouldMergeAcrossComment(final List<String> tokens, final String sql, final int nextIndex, final TokenizerConfig tokenizerConfig) {
        final int maxSuffixLength = Math.max(1, tokenizerConfig.maxSeparatorLength - 1);
        int suffixLength = 0;

        for (int i = tokens.size() - 1; i >= 0 && suffixLength < maxSuffixLength; i--) {
            final String token = tokens.get(i);

            if (SK.SPACE.equals(token)) {
                break;
            }

            for (int offset = token.length() - 1; offset >= 0 && suffixLength < maxSuffixLength; offset--) {
                final char first = token.charAt(offset);
                suffixLength++;

                if (suffixLength == 1) {
                    final char next = sql.charAt(nextIndex);
                    if (first == '-' && next == '-' || first == '/' && next == '*' || first == '?' && next == '?') {
                        return true;
                    }
                }

                final String[] candidates = first < 128 ? tokenizerConfig.asciiMultiCharSeparators[first]
                        : tokenizerConfig.nonAsciiMultiCharSeparators.get(first);
                if (candidates == null) {
                    continue;
                }

                for (final String candidate : candidates) {
                    if (candidate.length() <= suffixLength) {
                        // Buckets are longest-first; no remaining candidate reaches across the boundary.
                        break;
                    }
                    if (matchesCommentBoundarySeparator(tokens, i, offset, suffixLength, sql, nextIndex, candidate)) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    /** Compares the two sides of a removed comment without constructing their concatenation. */
    private static boolean matchesCommentBoundarySeparator(final List<String> tokens, final int tokenIndex, final int tokenOffset, final int suffixLength,
            final String sql, final int nextIndex, final String candidate) {
        final int rightLength = candidate.length() - suffixLength;
        if (rightLength > sql.length() - nextIndex || !sql.regionMatches(nextIndex, candidate, suffixLength, rightLength)) {
            return false;
        }

        // Apply the same overlapping-comment rule as matchMultiCharSeparator. A crossing candidate's
        // following character is always on the source side of the boundary.
        final int after = nextIndex + rightLength;
        final char last = candidate.charAt(candidate.length() - 1);
        if (overlapsOpener(sql, sql.length(), after, last)) {
            return false;
        }

        int candidateOffset = 0;
        for (int i = tokenIndex; i < tokens.size(); i++) {
            final String token = tokens.get(i);
            final int offset = i == tokenIndex ? tokenOffset : 0;
            final int count = token.length() - offset;
            if (!token.regionMatches(offset, candidate, candidateOffset, count)) {
                return false;
            }
            candidateOffset += count;
        }
        return true;
    }

    /**
     * Reports whether the {@code '#'} at {@code index} starts a MySQL hash comment, for scanners
     * that visit every character (the parenthesis/bracket matchers and the classification
     * scanners). A {@code '#'} covered by a configured multi-character operator that begins before
     * it (e.g. the {@code #} of PostgreSQL {@code ?#}) is never a comment here, because a token-consuming
     * scanner usually consumes that operator as a unit. The two readings differ when an earlier, overlapping
     * operator is consumed first: in {@code "a @?#c"} the token-consuming scanners consume {@code @?} and read
     * {@code #c} as a comment, while this method reports no comment at the {@code '#'}.
     */
    private static boolean isHashCommentStart(final String str, final int len, final int index, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        return isHashCommentStart(str, len, index, tokenizerConfig, memo, true);
    }

    /**
     * Character-scanner hash classification, including operators that began before this position.
     * Token-consuming scanners instead classify hashes inline in tokenize and nextTokenBounds:
     * they land on a {@code '#'} only when preceding characters were not already consumed as an
     * operator, so they must not apply the covering-operator guard used here. For example,
     * {@code "a @?#c"} consumes {@code @?} first and then drops {@code #c} as a comment.
     * Rechecking an overlapping {@code ?#} at that boundary would incorrectly expose the bare
     * {@code '#'} and {@code 'c'} as tokens. Character-by-character classification scanners do
     * need the guard because they visit the interior of an operator.
     */
    private static boolean isHashCommentStart(final String str, final int len, final int index, final TokenizerConfig tokenizerConfig, final HashScanMemo memo,
            final boolean guardCoveringOperators) {
        if (str.charAt(index) != '#') {
            return false;
        }

        // for Ibatis/Mybatis
        if (index < len - 1 && str.charAt(index + 1) == '{') {
            return false;
        }

        if (guardCoveringOperators && isInsideMultiCharSeparator(str, len, index, tokenizerConfig)) {
            return false;
        }

        final String multiCharSeparator = matchMultiCharSeparator(str, len, index, tokenizerConfig);
        if (multiCharSeparator != null) {
            return false;
        }

        return !isLikelyHashPrefixedIdentifier(str, len, index, tokenizerConfig, memo);
    }

    /**
     * Creates a per-scan matcher for the tokenizer's contextual temporary-table identifier rule.
     * The matcher shares one memo across hash positions in the same SQL fragment and is not thread-safe.
     * Internal callers supply non-null SQL/configuration and test only valid offsets pointing at {@code '#'}.
     *
     * @param sql the SQL fragment to inspect
     * @param tokenizerConfig the separators used to distinguish operators from comments
     * @return a predicate reporting whether a hash position belongs to an identifier in a table or data-modification target position
     * @throws NullPointerException if {@code sql} is {@code null}
     */
    static IntPredicate hashPrefixedIdentifierMatcher(final String sql, final TokenizerConfig tokenizerConfig) {
        final HashScanMemo memo = new HashScanMemo(sql);
        return index -> isLikelyHashPrefixedIdentifier(sql, sql.length(), index, tokenizerConfig, memo);
    }

    /**
     * Decides whether the {@code '#'} at {@code index} starts, or is the second character of, a
     * hash-prefixed identifier (e.g. a SQL Server local {@code #temp} or global {@code ##temp}
     * table) rather than a MySQL hash comment or a configured hash operator. The character following
     * the one- or two-character hash prefix must be an identifier character, and scanning backward
     * (skipping whitespace, comments and optional table-name qualifiers) must reach one of the
     * {@link #hashIdentifierContextKeywords} ({@code FROM}, {@code JOIN}, {@code INTO}, {@code UPDATE},
     * {@code TABLE}) or a {@code CROSS APPLY}/{@code OUTER APPLY} clause, or the hash must be exactly where
     * an {@code INSERT}, {@code UPDATE}, {@code DELETE} or {@code MERGE} target is expected,
     * including after an optional {@code TOP} clause, or where a {@code MERGE} source follows its {@code USING}.
     *
     * <p>A comma is treated as a list continuation: for {@code "FROM #t1, #t2"} the backward walk
     * skips the comma plus the single list element before it (a possibly qualified, quoted,
     * '#'-prefixed, or parenthesized derived table with an optional alias token, followed by optional
     * {@code WITH (...)} table hints, a {@code TABLESAMPLE (...) [REPEATABLE (...)]} clause or an alias column list) and re-checks from
     * there. A joined source may end in a supported {@code ON} predicate (see {@link #endsJoinedTableSource}). Anything else anchors
     * the decision: a context keyword means identifier, any other token or character (e.g.
     * {@code SELECT}, {@code '('}, {@code '='}) means comment, so {@code "SELECT a, #comment"}
     * remains a MySQL comment. Ambiguous shapes deliberately fall back to the comment
     * classification.</p>
     */
    private static boolean isLikelyHashPrefixedIdentifier(final String str, final int len, final int index, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        final int prefixStart = hashIdentifierPrefixStart(str, len, index);
        if (prefixStart < 0) {
            return false;
        }

        // The backward-context walk below is the expensive part and may (through the
        // parenthesis/bracket matchers) re-classify every earlier '#'. Its result depends only on
        // the string and prefixStart (so both '#' chars of "##temp" share one entry; see HashScanMemo).
        final int memoized = memo.hashIdentifierState(str, prefixStart);

        if (memoized >= 0) {
            return memoized == 1;
        }

        final boolean identifier = isHashPrefixInIdentifierContext(str, prefixStart, tokenizerConfig, memo);
        memo.rememberHashIdentifierState(str, prefixStart, identifier);

        return identifier;
    }

    /** Returns a usable hash-name prefix, or -1 when no preceding identifier context is possible. */
    private static int hashIdentifierPrefixStart(final String str, final int len, final int index) {
        if (index >= len - 1) {
            return -1;
        }

        int prefixStart = index;
        int identifierStart = index + 1;

        if (str.charAt(identifierStart) == '#') {
            // SQL Server global temp tables use a two-character prefix (##name). The prefix is an
            // identifier only in the same table/target contexts as #name; elsewhere the configured
            // ## operator must retain precedence.
            identifierStart++;
        } else if (index > 0 && str.charAt(index - 1) == '#') {
            // The forward scanners visit both '#' characters separately after the first one has
            // been classified as identifier text. Re-evaluate the pair from its real start so the
            // second '#' is appended instead of being mistaken for a new hash comment.
            if (index > 1 && str.charAt(index - 2) == '#') {
                return -1;
            }

            prefixStart--;
        }

        if (identifierStart >= len || !isTableIdentifierPart(str.codePointAt(identifierStart))) {
            return -1;
        }

        return prefixStart == 0 ? -1 : prefixStart;
    }

    /**
     * Backward-context half of {@link #isLikelyHashPrefixedIdentifier(String, int, int, TokenizerConfig, HashScanMemo)}:
     * decides whether the hash prefix starting at {@code prefixStart} (whose following character
     * is already known to be an identifier character) sits in a table/target context. Every backward step crosses
     * whitespace, block comments and line comments.
     */
    private static boolean isHashPrefixInIdentifierContext(final String str, final int prefixStart, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        final int leftBeforeTrivia = prefixStart - 1;
        // A '#' glued with zero trivia onto an identifier word ("SELECT merge#todo", "SELECT from#todo") cannot follow
        // a keyword: in SQL a keyword and its following #temp table are always separated by whitespace or a comment.
        if (leftBeforeTrivia >= 0 && isTableIdentifierPart(str.codePointBefore(prefixStart))) {
            return false;
        }

        final int left = skipBackwardHashContextTrivia(str, leftBeforeTrivia, tokenizerConfig, memo);
        if (left < 0 || str.charAt(left) != '.') {
            return isHashTableContext(str, left, tokenizerConfig, memo);
        }

        // A dot alone is insufficient. "SELECT x.#note" can still be a hash comment, while
        // "FROM tempdb..#t" must preserve the table and the rest of the statement.
        // Consecutive comment lines can all lead back to the same dot. Cache the decision
        // there as well, so a long quoted qualifier is scanned only once.
        final int known = memo.hashIdentifierState(str, left);
        if (known >= 0) {
            return known == 1;
        }

        final int qualifierEnd = skipBackwardQualificationDots(str, left, tokenizerConfig, memo);
        final int before = isBeforeLeadingDots(str, qualifierEnd, tokenizerConfig, memo) ? qualifierEnd
                : skipBackwardTableName(str, qualifierEnd, tokenizerConfig, memo, 3);
        final boolean identifier = before != NO_TABLE_NAME
                && isHashTableContext(str, skipBackwardHashContextTrivia(str, before, tokenizerConfig, memo), tokenizerConfig, memo);
        memo.rememberHashIdentifierState(str, left, identifier);
        return identifier;
    }

    /** Checks the introducer before a possibly qualified table name, including earlier comma-list elements. */
    private static boolean isHashTableContext(final String str, int left, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (isHashIdentifierDmlTargetContext(str, left, tokenizerConfig, memo) || isHashIdentifierMergeSourceContext(str, left, tokenizerConfig, memo)) {
            return true;
        }

        IntList listContexts = null;
        boolean identifierContext = false;

        // Walk backward over ","-separated list elements until something other than a list
        // continuation anchors the decision. The per-element steps skip whitespace, block comments
        // and line comments: a block-comment-only step could stop inside a line
        // comment between list elements, whose text then anchored the list ("FROM t0, -- JOIN\n t1, #t2"
        // happened to keep #t2, "SELECT -- FROM\n a, #t" took #t for a table, and "FROM t0, -- main\n
        // t1, #t2" dropped #t2). Each iteration consumes at least the comma (progress is checked), so
        // the loop terminates.
        while (left >= 0) {
            final char ch = str.charAt(left);

            if (ch == ',') {
                final int knownContext = memo.hashListContextState(str, left);

                if (knownContext >= 0) {
                    identifierContext = knownContext == 1;
                    break;
                }

                if (listContexts == null) {
                    listContexts = new IntList(2);
                }

                listContexts.add(left);
                final int beforeComma = skipBackwardHashContextTrivia(str, left - 1, tokenizerConfig, memo);
                final int beforeElement = skipBackwardListElement(str, beforeComma, tokenizerConfig, memo);

                // A marker such as '?' is a valid join operand but is not itself a table-list element.
                if (endsJoinedTableSource(str, beforeComma, beforeElement, tokenizerConfig, memo)) {
                    identifierContext = true;
                    break;
                }

                if (beforeElement >= beforeComma) {
                    break;
                }

                left = skipBackwardHashContextTrivia(str, beforeElement, tokenizerConfig, memo);
                continue;
            }

            final int tokenStart = identifierWordStart(str, left);
            identifierContext = tokenStart >= 0 && isHashContextAnchorBoundary(str, tokenStart, tokenizerConfig, memo)
                    && isHashTableIntroducer(str, tokenStart, left + 1, tokenizerConfig, memo);
            break;
        }

        // Every visited comma has the same governing keyword. Reuse that conclusion for the next
        // temp-table name instead of walking the entire FROM list again (quadratic for long lists).
        if (listContexts != null) {
            for (int i = 0, size = listContexts.size(); i < size; i++) {
                memo.rememberHashListContextState(str, listContexts.get(i), identifierContext);
            }
        }

        return identifierContext;
    }

    /**
     * Walks back over equalities and parenthesized terms joined by AND or OR. Stop at the first
     * unrelated token: searching for a distant ON could reach past a GROUP BY or ORDER BY list.
     * Every iteration crosses a full term and its connector, without recursion or a substring.
     */
    private static boolean endsJoinedTableSource(final String str, int end, int beforeValue, final TokenizerConfig config, final HashScanMemo memo) {
        while (beforeValue >= 0 && str.charAt(beforeValue) != ',') {
            final int beforeTerm;
            if (str.charAt(end) == ')' && str.charAt(beforeValue) != '=') {
                beforeTerm = findMatchingOpeningParenthesis(str, end, config, memo) - 1;
            } else {
                final int equals = joinEqualityIndex(str, end, beforeValue, config, memo);
                if (equals < 0) {
                    return false;
                }
                final int left = skipBackwardHashContextTrivia(str, equals - 1, config, memo);
                beforeTerm = skipBackwardTableName(str, left, config, memo, 4);
            }
            if (beforeTerm < 0) {
                return false;
            }

            final int wordEnd = skipBackwardHashContextTrivia(str, beforeTerm, config, memo);
            final int word = identifierWordStart(str, wordEnd);
            if (word < 0 || !isHashContextAnchorBoundary(str, word, config, memo)) {
                return false;
            }
            if (matchesAsciiKeyword(str, word, wordEnd + 1, "ON")) {
                final int tableEnd = skipBackwardHashContextTrivia(str, word - 1, config, memo);
                final int joinEnd = skipBackwardListElement(str, tableEnd, config, memo);
                final int join = identifierWordStart(str, joinEnd);
                return joinEnd < tableEnd && join >= 0 && matchesAsciiKeyword(str, join, joinEnd + 1, "JOIN")
                        && isHashContextAnchorBoundary(str, join, config, memo);
            }
            if (!matchesAsciiKeyword(str, word, wordEnd + 1, "AND") && !matchesAsciiKeyword(str, word, wordEnd + 1, "OR")) {
                return false;
            }

            end = skipBackwardHashContextTrivia(str, word - 1, config, memo);
            beforeValue = skipBackwardListElement(str, end, config, memo);
        }
        return false;
    }

    /** The list scan consumes a plain right operand, but leaves the colon in :name and all of ? or #{name}. */
    private static int joinEqualityIndex(final String str, final int end, int index, final TokenizerConfig config, final HashScanMemo memo) {
        if (index < end && str.charAt(index) == ':' || index == end && str.charAt(end) == '?') {
            index = skipBackwardHashContextTrivia(str, index - 1, config, memo);
        } else if (index == end && str.charAt(end) == '}') {
            final int marker = joinBindingStart(str, end, config, memo);
            if (marker < 0) {
                return -1;
            }
            index = skipBackwardHashContextTrivia(str, marker - 1, config, memo);
        }
        return index >= 0 && index < end && str.charAt(index) == '=' ? index : -1;
    }

    /**
     * Finds the start of a MyBatis marker ending at {@code end}. A binding can contain whitespace,
     * indexed paths of arbitrary length and options with their own commas and equals signs.
     * Stop at the preceding brace so unrelated closing braces cannot cause repeated scans of the prefix.
     */
    private static int joinBindingStart(final String str, final int end, final TokenizerConfig config, final HashScanMemo memo) {
        boolean hasBody = false;
        for (int i = end - 1; i > 0; i--) {
            final char ch = str.charAt(i);
            if (ch == '{') {
                return hasBody && str.charAt(i - 1) == '#' ? i - 1 : -1;
            }
            if (ch == '}') {
                return -1;
            }
            if (ch == '\'' || ch == '"' || ch == '`') {
                i = findOpeningQuoteBackward(str, i, ch);
            } else if (ch == ENTER || ch == ENTER_2 || ch == '/' && str.charAt(i - 1) == '*') {
                final int before = skipBackwardHashContextTrivia(str, i, config, memo);
                if (before >= i) {
                    return -1;
                }
                i = before + 1;
                continue;
            }
            hasBody |= !Character.isWhitespace(ch);
        }
        return -1;
    }

    private static boolean isHashTableIntroducer(final String str, final int start, final int end, final TokenizerConfig config, final HashScanMemo memo) {
        if (matchesAnyToken(str, start, end, hashIdentifierContextKeywords)) {
            return true;
        }

        // APPLY alone can be a column or alias followed by a MySQL hash comment. Only the two-word
        // T-SQL forms introduce a table, including when a comment separates the two keywords.
        if (!matchesAsciiKeyword(str, start, end, "APPLY")) {
            return false;
        }

        final int left = skipBackwardHashContextTrivia(str, start - 1, config, memo);
        final int modifier = identifierWordStart(str, left);
        return modifier >= 0 && (matchesAsciiKeyword(str, modifier, left + 1, "CROSS") || matchesAsciiKeyword(str, modifier, left + 1, "OUTER"))
                && isHashContextAnchorBoundary(str, modifier, config, memo);
    }

    /**
     * Returns whether {@code left} (the last character before the hash prefix, after trivia) ends an
     * INSERT/UPDATE/DELETE/MERGE target introducer, so that the hash immediately follows it.
     * Unlike {@link #hashIdentifierContextKeywords}, these operation tokens are deliberately not
     * general identifier anchors ({@code UPDATE} additionally is one): they are accepted only
     * directly before the target, optionally with a SQL Server
     * {@code TOP ( expression ) [ PERCENT ]} clause (or the legacy bare form, a single numeric or
     * other identifier-character word, e.g. {@code TOP 5}) between them; a {@code TOP} with no
     * expression at all is not recognized.
     */
    private static boolean isHashIdentifierDmlTargetContext(final String str, final int left, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        return dmlTargetVerbStart(str, left, tokenizerConfig, memo) >= 0;
    }

    /**
     * Implements {@link #isHashIdentifierDmlTargetContext(String, int, TokenizerConfig, HashScanMemo)}: returns the
     * start of the {@code INSERT}/{@code UPDATE}/{@code DELETE}/{@code MERGE} verb of the target introducer that ends at
     * {@code left}, or {@code -1} if none does.
     */
    private static int dmlTargetVerbStart(final String str, int left, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        left = skipBackwardHashContextTrivia(str, left, tokenizerConfig, memo);

        if (left < 0) {
            return -1;
        }

        int tokenStart = identifierWordStart(str, left);

        if (tokenStart >= 0 && isHashContextAnchorBoundary(str, tokenStart, tokenizerConfig, memo)
                && matchesAnyToken(str, tokenStart, left + 1, hashIdentifierDmlTargetKeywords)) {
            return tokenStart;
        }

        // TOP may end with PERCENT. Strip it before locating the parenthesized (or legacy bare)
        // expression that follows TOP.
        if (tokenStart >= 0 && matchesAsciiKeyword(str, tokenStart, left + 1, "PERCENT")) {
            left = skipBackwardHashContextTrivia(str, tokenStart - 1, tokenizerConfig, memo);
        }

        if (left < 0) {
            return -1;
        }

        if (str.charAt(left) == ')') {
            final int openingParenthesis = findMatchingOpeningParenthesis(str, left, tokenizerConfig, memo);

            if (openingParenthesis < 0) {
                return -1;
            }

            left = skipBackwardHashContextTrivia(str, openingParenthesis - 1, tokenizerConfig, memo);
        } else {
            // SQL Server documents parentheses for data-modification TOP expressions, but accepts
            // the long-standing bare numeric form too (for example, "MERGE TOP 5 #stage").
            tokenStart = identifierWordStart(str, left);

            if (tokenStart < 0) {
                return -1;
            }

            left = skipBackwardHashContextTrivia(str, tokenStart - 1, tokenizerConfig, memo);
        }

        tokenStart = identifierWordStart(str, left);

        if (tokenStart < 0 || !matchesAsciiKeyword(str, tokenStart, left + 1, "TOP")) {
            return -1;
        }

        left = skipBackwardHashContextTrivia(str, tokenStart - 1, tokenizerConfig, memo);
        tokenStart = identifierWordStart(str, left);

        return tokenStart >= 0 && isHashContextAnchorBoundary(str, tokenStart, tokenizerConfig, memo)
                && matchesAnyToken(str, tokenStart, left + 1, hashIdentifierDmlTargetKeywords) ? tokenStart : -1;
    }

    /**
     * Returns whether {@code left} (the last character before the hash prefix, after trivia) ends the {@code USING} that
     * introduces the source of a {@code MERGE}:
     * {@code MERGE [TOP (n) [PERCENT]] [INTO] target [WITH (hints)] [[AS] alias] USING #source}. Any other {@code USING} (a
     * join's column list, MySQL's multi-table {@code DELETE ... USING}) is no temp-table position: a {@code '#'} there is a
     * MySQL comment.
     */
    private static boolean isHashIdentifierMergeSourceContext(final String str, final int left, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        final int usingStart = identifierWordStart(str, left);

        if (usingStart < 0 || !isHashContextAnchorBoundary(str, usingStart, tokenizerConfig, memo)
                || !matchesAsciiKeyword(str, usingStart, left + 1, SK.USING)) {
            return false;
        }

        // Walk back over the optional alias (with its optional AS), the optional table hints and the target name, at most two
        // names in all, until the MERGE [TOP ...] [INTO] that introduces the target.
        int end = skipBackwardHashContextTrivia(str, usingStart - 1, tokenizerConfig, memo);
        int names = 0;
        boolean hintsSkipped = false;

        while (end >= 0 && names < 2) {
            if (str.charAt(end) == ')') {
                final int openingParenthesis = hintsSkipped ? -1 : findMatchingOpeningParenthesis(str, end, tokenizerConfig, memo);

                if (openingParenthesis < 0) {
                    return false;
                }

                end = skipBackwardHashContextTrivia(str, openingParenthesis - 1, tokenizerConfig, memo);
                final int withStart = identifierWordStart(str, end);

                if (withStart < 0 || !matchesAsciiKeyword(str, withStart, end + 1, "WITH")) {
                    return false;
                }

                end = skipBackwardHashContextTrivia(str, withStart - 1, tokenizerConfig, memo);
                hintsSkipped = true;
                continue;
            }

            final int asStart = names == 1 ? identifierWordStart(str, end) : -1;

            if (asStart >= 0 && matchesAsciiKeyword(str, asStart, end + 1, SK.AS)) {
                end = skipBackwardHashContextTrivia(str, asStart - 1, tokenizerConfig, memo);
                continue;
            }

            final int beforeName = skipBackwardTableName(str, end, tokenizerConfig, memo, 4);

            if (beforeName == NO_TABLE_NAME) {
                return false;
            }

            names++;
            end = skipBackwardHashContextTrivia(str, beforeName, tokenizerConfig, memo);

            final int intoStart = identifierWordStart(str, end);
            final int introducerEnd = intoStart >= 0 && matchesAsciiKeyword(str, intoStart, end + 1, SK.INTO)
                    ? skipBackwardHashContextTrivia(str, intoStart - 1, tokenizerConfig, memo)
                    : end;
            final int verbStart = dmlTargetVerbStart(str, introducerEnd, tokenizerConfig, memo);

            if (verbStart >= 0 && matchesAsciiKeyword(str, verbStart, verbStart + "MERGE".length(), "MERGE")) {
                return true;
            }
        }

        return false;
    }

    /** Result of {@link #skipBackwardTableName} when no name ends at the position. */
    private static final int NO_TABLE_NAME = Integer.MIN_VALUE;

    /**
     * Skips backward over the (possibly schema-qualified, quoted, bracket-quoted or {@code #}/{@code ##}-prefixed) table name
     * that ends at {@code left}, returning the index just before it, or {@link #NO_TABLE_NAME} if no name ends there.
     * Qualification dots may be surrounded by whitespace and comments, and intermediate qualifiers may be omitted
     * ({@code db..t}). A SQL Server name has at most four parts, or three qualifiers when the final
     * {@code #table} has already been consumed. Bounding the walk also keeps repeated {@code #a.#b.#c...}
     * prefixes linear even on malformed input.
     */
    private static int skipBackwardTableName(final String str, int left, final TokenizerConfig tokenizerConfig, final HashScanMemo memo, int remainingParts) {
        while (left >= 0 && remainingParts-- > 0) {
            final char ch = str.charAt(left);

            if (ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK || ch == ']') {
                final int quoteStart = ch == ']' ? findOpeningBracketQuotedIdentifier(str, left, tokenizerConfig, memo)
                        : findOpeningQuoteBackward(str, left, ch);

                if (quoteStart < 0) {
                    return NO_TABLE_NAME;
                }

                left = quoteStart - 1;
            } else if (isTableIdentifierPart(str.codePointBefore(left + 1))) {
                left = identifierWordStart(str, left) - 1;

                if (left >= 0 && str.charAt(left) == '#') {
                    left--;

                    if (left >= 0 && str.charAt(left) == '#') {
                        left--;
                    }
                }
            } else {
                return NO_TABLE_NAME;
            }

            final int dot = skipBackwardHashContextTrivia(str, left, tokenizerConfig, memo);

            if (dot < 0 || str.charAt(dot) != '.') {
                return left;
            }

            left = skipBackwardQualificationDots(str, dot, tokenizerConfig, memo);

            if (isBeforeLeadingDots(str, left, tokenizerConfig, memo)) {
                return left;
            }
        }

        return NO_TABLE_NAME;
    }

    // A leading dot can precede either the hash itself or a qualifier (FROM ..#t, JOIN .dbo.#t).
    // Leave the introducer for the caller to validate, including the context of a comma or USING.
    private static boolean isBeforeLeadingDots(final String str, final int left, final TokenizerConfig config, final HashScanMemo memo) {
        if (left < 0 || str.charAt(left) == ',') {
            return true;
        }
        final int start = identifierWordStart(str, left);
        return start >= 0 && isHashContextAnchorBoundary(str, start, config, memo)
                && (isHashTableIntroducer(str, start, left + 1, config, memo) || matchesAsciiKeyword(str, start, left + 1, SK.USING))
                || dmlTargetVerbStart(str, left, config, memo) >= 0;
    }

    /**
     * Returns {@code true} if the candidate anchor keyword at {@code tokenStart} is not a dot-qualified
     * column/table name ({@code t.from}, {@code t . table}), a named parameter ({@code :update}), or a
     * PostgreSQL cast ({@code x::table}). T-SQL label handling belongs to the read predicates
     * in {@link #isClassificationHashCommentStart}, independent of tokenization.
     */
    private static boolean isHashContextAnchorBoundary(final String str, final int tokenStart, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (tokenStart <= 0) {
            return true;
        }

        final char before = str.charAt(tokenStart - 1);
        // A temp table named like a keyword ("FROM #from #note") must not promote a following '#note' comment into an identifier.
        if (before == '#' || before == ':') {
            return false;
        }

        final int prev = skipBackwardHashContextTrivia(str, tokenStart - 1, tokenizerConfig, memo);
        return prev < 0 || str.charAt(prev) != '.' || isNumericLiteralDecimalPoint(str, prev);
    }

    /**
     * Returns the position before the dots and intervening trivia in a qualified name.
     * SQL Server allows omitted parts ({@code db..t}) and comments around dots. Losing the
     * table context here would turn a later {@code #temp} and the rest of its line into a comment.
     */
    private static int skipBackwardQualificationDots(final String str, int dot, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        do {
            dot = skipBackwardHashContextTrivia(str, dot - 1, tokenizerConfig, memo);
        } while (dot >= 0 && str.charAt(dot) == '.');

        return dot;
    }

    /**
     * The backward walk of a {@code '#'} classification: whitespace, block comments and line comments, under the
     * {@code '#'}-classification storage rule of the memo (see
     * {@link #skipBackwardWhitespaceAndComments(String, int, TokenizerConfig, HashScanMemo, boolean)}).
     */
    private static int skipBackwardHashContextTrivia(final String str, final int left, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        return skipBackwardWhitespaceAndComments(str, left, tokenizerConfig, memo, true);
    }

    // Both directions must agree on combining marks and supplementary characters in table names
    // and aliases. SQL Server also allows '@' here, independently of its role as an operator.
    private static boolean isTableIdentifierPart(final int codePoint) {
        return codePoint == '@' || isIdentifierCodePoint(codePoint);
    }

    private static int identifierWordStart(final String str, final int end) {
        int start = end + 1;

        while (start > 0) {
            final int codePoint = str.codePointBefore(start);
            if (!isTableIdentifierPart(codePoint)) {
                break;
            }
            start -= Character.charCount(codePoint);
        }

        return start <= end ? start : -1;
    }

    /**
     * Consumes one comma-separated list element backward, starting at {@code start} (which must
     * already be positioned on a non-whitespace character), for the list walk in
     * {@link #isLikelyHashPrefixedIdentifier}. An element is at most two whitespace-separated
     * units (a name plus an optional trailing alias, with a free {@code AS} between them) where
     * each unit is a dot-qualified chain of segments and each segment is an identifier token
     * (optionally prefixed with {@code #} or {@code ##}), a quoted/bracket-quoted identifier, or a
     * balanced parenthesized derived-table expression. Trailing groups after the alias are free as well, each kind
     * once: a SQL Server table-hint group {@code WITH (...)}, a sampling clause {@code TABLESAMPLE [SYSTEM | BERNOULLI] (...) [REPEATABLE (...)]}
     * and an alias column list ({@code AS [v](a)} or {@code (VALUES (1)) v(a)}). When a trailing alias has used one unit,
     * a function's argument list is consumed with its name as the remaining unit, including when
     * whitespace or comments (block or line) separate the name and opening parenthesis or tokens within
     * the element.
     *
     * <p>Returns the index of the first character before the consumed element (possibly
     * {@code -1}), or {@code start} unchanged if no element was recognized there. A hash-identifier
     * context keyword is never consumed: it is left in place for the caller to classify, so
     * {@code "FROM t1, #t2"} stops in front of {@code FROM} after consuming {@code t1}.</p>
     */
    private static int skipBackwardListElement(final String str, final int start, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        int left = start;
        int units = 0;
        boolean consumedName = false;
        int skippedTrailers = 0; // ELEMENT_TRAILER_* bits of the trailing groups already skipped in this element

        outer: while (left >= 0 && units < 2) {
            if (units == 0 && str.charAt(left) == ')') {
                // A SQL Server table hint or sampling clause, or an alias column list, ends an element with a parenthesized
                // group that is neither its name nor its alias ("FROM t1 [AS a] [TABLESAMPLE (10 PERCENT)] WITH (NOLOCK), #t2",
                // "FROM (VALUES (1), (2)) AS v(a), #t2"). Counted as a unit, the group used up the alias's share of the
                // budget, the walk stopped short of FROM, and the #t2 after the comma became a MySQL comment that hid the
                // rest of its line. Like AS, each kind of group is free, once per element.
                final long trailer = elementTrailer(str, left, tokenizerConfig, memo);
                final int kind = (int) (trailer >>> 32);

                if (kind != 0 && (skippedTrailers & kind) == 0) {
                    skippedTrailers |= kind;
                    left = (int) trailer - 1;
                    continue;
                }
            }

            final int unitStart = left;

            // Consume one unit: dot-joined segments, scanned backward. The guard matters for the
            // dot-qualification "continue" below: a leading '.' (e.g. ".a, #tmp") decrements left to -1,
            // and falling out of the loop lets the caller resolve the unanchored shape to "not an
            // identifier" instead of indexing past the start of the string.
            while (left >= 0) {
                final char ch = str.charAt(left);

                if (ch == ')') {
                    // A derived table may be the element before the comma: "FROM (SELECT ...) d,
                    // #tmp". Consume its balanced parenthesized body as the name unit after the
                    // alias; otherwise the walk stops at ')' and misclassifies #tmp as a comment,
                    // potentially hiding a later statement from the lexical classification checks.
                    final int openingParenthesis = findMatchingOpeningParenthesis(str, left, tokenizerConfig, memo);

                    if (openingParenthesis < 0) {
                        break outer;
                    }

                    left = openingParenthesis - 1;

                    // A table-valued function and its arguments form one name unit. Counting its
                    // arguments separately uses the alias's unit and drops a following #temp table.
                    // Without an alias the existing two-unit budget already covers name + arguments.
                    // Leave that path unchanged so VALUES/SELECT (x) keep their row-expression reading.
                    if (units > 0) {
                        // Cross line comments as well as block comments inside list elements so a comment between
                        // a name and its arguments/alias neither breaks a valid FROM list nor exposes comment text
                        // (such as "-- '") as a token or quote delimiter.
                        final int beforeArguments = skipBackwardHashContextTrivia(str, left, tokenizerConfig, memo);

                        if (beforeArguments >= 0) {
                            final char before = str.charAt(beforeArguments);

                            // A single-quoted literal cannot supply the function name in this absorption step.
                            if (isTableIdentifierPart(str.codePointBefore(beforeArguments + 1)) || before == SK._DOUBLE_QUOTE || before == SK._BACKTICK
                                    || before == ']') {
                                left = beforeArguments;
                                continue;
                            }
                        }
                    }
                } else if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK || ch == ']') {
                    // Quoted / bracket-quoted identifier segment: skip back to the opening quote.
                    final int quoteStart = ch == ']' ? findOpeningBracketQuotedIdentifier(str, left, tokenizerConfig, memo)
                            : findOpeningQuoteBackward(str, left, ch);

                    if (quoteStart < 0) {
                        break outer; // unbalanced quote -> not a recognizable element
                    }

                    left = quoteStart - 1;
                } else if (isTableIdentifierPart(str.codePointBefore(left + 1))) {
                    final int tokenStart = identifierWordStart(str, left) - 1;

                    if (isHashContextAnchorBoundary(str, tokenStart + 1, tokenizerConfig, memo)
                            && isHashTableIntroducer(str, tokenStart + 1, left + 1, tokenizerConfig, memo)) {
                        break outer; // the anchor keyword; leave it for the caller to classify
                    }

                    if (matchesAsciiKeyword(str, tokenStart + 1, left + 1, "AS") && left == unitStart) {
                        // "name AS alias": the AS keyword does not count against the unit budget.
                        left = skipBackwardHashContextTrivia(str, tokenStart, tokenizerConfig, memo);
                        continue outer;
                    }

                    left = tokenStart;

                    if (left >= 0 && str.charAt(left) == '#') {
                        left--; // '#'-prefixed segment: the '#' belongs to the identifier

                        if (left >= 0 && str.charAt(left) == '#') {
                            left--; // SQL Server global-temp prefix (##)
                        }
                    }
                } else {
                    break outer; // e.g. '(' or '=' -> not part of a list element
                }

                // A leading dot can reach FROM or a comma before the unit counter advances.
                consumedName = true;
                left = skipBackwardHashContextTrivia(str, left, tokenizerConfig, memo);

                if (left >= 0 && str.charAt(left) == '.') {
                    left = skipBackwardQualificationDots(str, left, tokenizerConfig, memo);
                    continue;
                }

                break; // unit complete
            }

            units++;

            if (left < 0 || str.charAt(left) == ',') {
                break; // element complete (next list continuation or start of input reached)
            }
        }

        // A trailing group with no name before it is no element.
        return !consumedName && skippedTrailers != 0 ? start : left;
    }

    private static final int ELEMENT_TRAILER_HINTS = 1; // WITH (NOLOCK, ...)
    private static final int ELEMENT_TRAILER_SAMPLE = 2; // TABLESAMPLE [SYSTEM | BERNOULLI] (...)
    private static final int ELEMENT_TRAILER_COLUMN_ALIASES = 4; // AS alias (c1, c2, ...)

    /**
     * Classifies the parenthesized group that closes at {@code closingParenthesis}, at the end of a comma-separated list
     * element, for {@link #skipBackwardListElement}: a SQL Server table-hint group {@code WITH (...)}, a sampling clause
     * {@code TABLESAMPLE [SYSTEM | BERNOULLI] (...) [REPEATABLE (...)]}, or the column list of a quoted or unquoted
     * alias following {@code AS} or a parenthesized source. Returns {@code 0} for any other group, or else {@link #elementTrailer(int, int)} of
     * the group's {@code ELEMENT_TRAILER_*} kind and the index of the last character before the clause (an alias column
     * list keeps its alias, so that the caller still consumes it as the alias).
     */
    private static long elementTrailer(final String str, final int closingParenthesis, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        return elementTrailer(str, closingParenthesis, tokenizerConfig, memo, true);
    }

    private static long elementTrailer(final String str, final int closingParenthesis, final TokenizerConfig tokenizerConfig, final HashScanMemo memo,
            final boolean allowRepeatable) {
        final int openingParenthesis = findMatchingOpeningParenthesis(str, closingParenthesis, tokenizerConfig, memo);

        if (openingParenthesis <= 0) {
            return 0;
        }

        final int wordEnd = skipBackwardHashContextTrivia(str, openingParenthesis - 1, tokenizerConfig, memo);
        if (wordEnd < 0) {
            return 0;
        }

        final int wordStart = switch (str.charAt(wordEnd)) {
            case ']' -> findOpeningBracketQuotedIdentifier(str, wordEnd, tokenizerConfig, memo);
            case '"', '`' -> findOpeningQuoteBackward(str, wordEnd, str.charAt(wordEnd));
            default -> identifierWordStart(str, wordEnd);
        };

        if (wordStart < 0) {
            return 0;
        }

        final int beforeWord = skipBackwardHashContextTrivia(str, wordStart - 1, tokenizerConfig, memo);

        if (matchesAsciiKeyword(str, wordStart, wordEnd + 1, "WITH")) {
            return elementTrailer(ELEMENT_TRAILER_HINTS, beforeWord);
        }

        if (matchesAsciiKeyword(str, wordStart, wordEnd + 1, "TABLESAMPLE")) {
            return elementTrailer(ELEMENT_TRAILER_SAMPLE, beforeWord);
        }

        // "TABLESAMPLE (10 PERCENT) REPEATABLE (5)" (SQL Server, PostgreSQL): the seed group belongs to the sampling clause
        // closing right before it; read on its own, it ended the walk and the "#t2" after the comma became a comment.
        // Only one REPEATABLE group per clause, so the look-back recurses once at most.
        if (matchesAsciiKeyword(str, wordStart, wordEnd + 1, "REPEATABLE")) {
            if (!allowRepeatable || beforeWord < 0 || str.charAt(beforeWord) != ')') {
                return 0;
            }

            final long sample = elementTrailer(str, beforeWord, tokenizerConfig, memo, false);

            return (int) (sample >>> 32) == ELEMENT_TRAILER_SAMPLE ? sample : 0;
        }

        // A derived table can omit AS before its alias. Require a source boundary before the
        // preceding group so INSERT INTO t(a) VALUES (1), #comment still reads VALUES as SQL.
        if (beforeWord >= 0 && str.charAt(beforeWord) == ')') {
            final int opening = findMatchingOpeningParenthesis(str, beforeWord, tokenizerConfig, memo);
            if (opening >= 0) {
                final int beforeGroup = skipBackwardHashContextTrivia(str, opening - 1, tokenizerConfig, memo);
                if (isFromListBoundary(str, beforeGroup, tokenizerConfig, memo)) {
                    return elementTrailer(ELEMENT_TRAILER_COLUMN_ALIASES, wordEnd);
                }

                // A table-valued function can also have an alias column list without AS.
                // Require the same boundary before the function name as before a derived table.
                final int beforeFunction = skipBackwardTableName(str, beforeGroup, tokenizerConfig, memo, 4);
                if (beforeFunction != NO_TABLE_NAME
                        && isFromListBoundary(str, skipBackwardHashContextTrivia(str, beforeFunction, tokenizerConfig, memo), tokenizerConfig, memo)) {
                    return elementTrailer(ELEMENT_TRAILER_COLUMN_ALIASES, wordEnd);
                }
            }
        }

        final int previousStart = identifierWordStart(str, beforeWord);

        if (previousStart >= 0) {
            if (matchesAsciiKeyword(str, previousStart, beforeWord + 1, "TABLESAMPLE")
                    && (matchesAsciiKeyword(str, wordStart, wordEnd + 1, "SYSTEM") || matchesAsciiKeyword(str, wordStart, wordEnd + 1, "BERNOULLI"))) {
                return elementTrailer(ELEMENT_TRAILER_SAMPLE, skipBackwardHashContextTrivia(str, previousStart - 1, tokenizerConfig, memo));
            }

            if (matchesAsciiKeyword(str, previousStart, beforeWord + 1, SK.AS)) {
                return elementTrailer(ELEMENT_TRAILER_COLUMN_ALIASES, wordEnd);
            }
        }

        // SQL Server's legacy table hint without WITH after an alias ("FROM Orders o (NOLOCK), #ids i"). Counted as a
        // unit, the group left no budget for the table name, the walk stopped at it, and the #ids after the comma became
        // a MySQL comment that hid the rest of its line. Keep the alias as the alias when a table name in a FROM/JOIN
        // list precedes it, as for a table-valued function's alias column list above.
        // MySQL PARTITION (p0) is a table suffix, never this alias plus hint. Treating it as one
        // turns the following # comment into a temporary table and loses the terminating newline.
        if (beforeWord >= 0 && !matchesAsciiKeyword(str, wordStart, wordEnd + 1, "PARTITION")) {
            final int beforeTable = skipBackwardTableName(str, beforeWord, tokenizerConfig, memo, 4);
            if (beforeTable != NO_TABLE_NAME
                    && isFromListBoundary(str, skipBackwardHashContextTrivia(str, beforeTable, tokenizerConfig, memo), tokenizerConfig, memo)) {
                return elementTrailer(ELEMENT_TRAILER_COLUMN_ALIASES, wordEnd);
            }
        }

        return 0;
    }

    private static boolean isFromListBoundary(final String str, final int end, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (end < 0) {
            return false;
        }
        if (str.charAt(end) == ',') {
            return true;
        }
        final int start = identifierWordStart(str, end);
        if (start < 0) {
            return false;
        }
        if (matchesAsciiKeyword(str, start, end + 1, SK.FROM) || matchesAsciiKeyword(str, start, end + 1, SK.JOIN)) {
            return true;
        }
        if (matchesAsciiKeyword(str, start, end + 1, "APPLY")) {
            final int left = skipBackwardHashContextTrivia(str, start - 1, tokenizerConfig, memo);
            final int modifier = identifierWordStart(str, left);
            return modifier >= 0 && (matchesAsciiKeyword(str, modifier, left + 1, "CROSS") || matchesAsciiKeyword(str, modifier, left + 1, "OUTER"))
                    && isHashContextAnchorBoundary(str, modifier, tokenizerConfig, memo);
        }
        return false;
    }

    /** Packs an element trailer: {@code kind} in the upper 32 bits and {@code before + 1} ({@code before >= -1}) in the lower. */
    private static long elementTrailer(final int kind, final int before) {
        return ((long) kind << 32) | (before + 1);
    }

    /**
     * Finds the opening quote paired with {@code closingQuote} while scanning a quoted identifier
     * backward. Doubled SQL quotes and backslash-escaped quotes are content, not opening delimiters.
     */
    private static int findOpeningQuoteBackward(final String str, final int closingQuote, final char quoteChar) {
        int index = closingQuote - 1;

        while (index >= 0) {
            if (str.charAt(index) != quoteChar) {
                index--;
                continue;
            }

            int backslashCount = 0;
            int beforeQuote = index - 1;

            while (beforeQuote >= 0 && str.charAt(beforeQuote) == '\\') {
                backslashCount++;
                beforeQuote--;
            }

            if ((backslashCount & 1) != 0) {
                index = beforeQuote;
            } else if (index > 0 && str.charAt(index - 1) == quoteChar) {
                index -= 2;
            } else {
                return index;
            }
        }

        return -1;
    }

    /**
     * Finds the opening bracket paired with {@code closingBracket}, or -1 if it closes no bracket-quoted identifier. A
     * forward lexical scan is necessary because an unescaped {@code '['} is legal content inside a bracket-quoted SQL
     * Server identifier, while doubled {@code "]]"} represents a literal closing bracket. The answer comes from the memo's
     * lazily extended group pass (one scan per memo instead of one per query), which defines the lexical reading (see
     * {@link HashScanMemo#groupOpenerAt}).
     */
    private static int findOpeningBracketQuotedIdentifier(final String str, final int closingBracket, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        return groupOpener(str, closingBracket, tokenizerConfig, memo);
    }

    /**
     * Finds the opening parenthesis paired with {@code closingParenthesis}, ignoring parentheses inside quoted text,
     * bracket-quoted identifiers, and SQL line/block/hash comments, or -1 if it has none; every {@code ')'} at or after the
     * first one without an opener answers -1. The answer comes from the memo's lazily extended group pass (one scan per
     * memo instead of one per query), which defines the lexical reading (see {@link HashScanMemo#groupOpenerAt}).
     */
    private static int findMatchingOpeningParenthesis(final String str, final int closingParenthesis, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        return groupOpener(str, closingParenthesis, tokenizerConfig, memo);
    }

    /**
     * The group pass answer for the {@code ')'} or {@code ']'} at {@code closing}. Every caller is a {@code '#'}
     * classification that passes the memo bound to the string it scans; a missing or foreign memo is replaced by a
     * fresh one, so that there is only one lexical reading. The pass never reports {@link HashScanMemo#UNKNOWN} for such
     * a classification, whose queries all lie before the {@code '#'} being classified (and so before the frontier);
     * should it ever, the group has no opener.
     */
    private static int groupOpener(final String str, final int closing, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        final int opener = (memo != null && memo.str == str ? memo : new HashScanMemo(str)).groupOpenerAt(closing, tokenizerConfig);

        return opener == HashScanMemo.UNKNOWN ? -1 : opener;
    }

    /**
     * Skips whitespace, block comments and (with a {@code memo}) {@code --}/{@code #} line comments backward from
     * {@code left}, returning the index of the first other character, or -1. With a {@code memo} bound to {@code str},
     * the walk reads the results that earlier walks stored there, and stores its own result only when it starts inside
     * what the memo's line-comment pass reads as a line comment and covers more than 32 characters (see the overload
     * below).
     */
    private static int skipBackwardWhitespaceAndComments(final String str, final int left, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        return skipBackwardWhitespaceAndComments(str, left, tokenizerConfig, memo, false);
    }

    /**
     * {@link #skipBackwardWhitespaceAndComments(String, int, TokenizerConfig, HashScanMemo)}, reading and recording
     * results in {@code memo} (if it is bound to {@code str}) under the storage rule of a {@code '#'} classification
     * when {@code hashClassification} is set, or of the other scanners otherwise.
     */
    private static int skipBackwardWhitespaceAndComments(final String str, int left, final TokenizerConfig tokenizerConfig, final HashScanMemo memo,
            final boolean hashClassification) {
        // The result is a pure function of (str, left) for a memo bound to str, and the walk below
        // restarts from scratch at `commentIndex - 1` after each line comment. Memoizing the result
        // per start position (and per restart position) makes a run of consecutive comment lines
        // cost one step per line in total instead of one walk over all earlier lines for every word
        // or '#' visited below them (quadratic in the number of comment lines). Every walk reads the
        // memo; which walks store (the first stored one allocates the array) depends on the caller:
        // - A '#' classification stores a walk that crossed a line comment, or one that covered more
        //   than 32 characters, whatever reached its start: repeating a shorter walk costs O(1), while
        //   a longer one may be repeated by every later '#' that reaches the same start by other means
        //   than crossing a line comment (the TOP-clause sub-walks of isHashIdentifierDmlTargetContext
        //   start before a '(' found by parenthesis matching, or before a PERCENT/TOP/bare word). Not
        //   the long walk that starts right before the '#' being classified, though: no other walk
        //   starts there, and a later walk that crosses this '#' line restarts before it and stores that.
        // - The other scanners skip line comments themselves, so their walks normally start after one
        //   and cross at most the comments right before their token, each block once. They store only a
        //   walk that starts inside what the memo's pass reads as a line comment and covers more than 32
        //   characters: then a forward scanner is visiting text that the pass reads as a comment (an
        //   identifier-shaped "#name" line in a semicolon-less batch configuration, which is SQL to the
        //   scanners), and every word of a run of such lines would otherwise walk back over all the lines
        //   (or a long gap) before it; a single such line costs no array unless more than 32 characters
        //   of whitespace or comments precede it.
        final boolean memoized = memo != null && memo.str == str && left >= 0 && left < memo.length;
        boolean crossedLineComment = false;
        boolean recordRestarts = hashClassification;

        if (memoized) {
            final int known = memo.backwardSkipResult(left);

            if (known != HashScanMemo.UNKNOWN) {
                return known;
            }
        }

        final int start = left;
        int firstRestart = -1; // the first restart position; `restarts` holds the later ones (allocated only then)
        IntList restarts = null;
        boolean skipped;
        int lastLineScanPosition = Integer.MIN_VALUE;

        do {
            skipped = false;

            final int beforeWhitespaceAndBlockComments = left;
            left = skipBackwardWhitespaceAndBlockComments(str, left, memo, tokenizerConfig);

            if (left != beforeWhitespaceAndBlockComments) {
                skipped = true;
            }

            // Is `left` covered by a "--" or "#" line comment? The memo answers from a single
            // quote-aware lexing pass over the string (extended lazily up to `left`), so a comment
            // opener that sits inside a multi-line string literal or block comment opened on an
            // earlier line is not mistaken for a comment. The answer is a pure function of
            // (str, left): only ask when `left` moved since the last lookup. (For left < 0 there is
            // trivially nothing, so it is skipped as well.)
            if (left >= 0 && left != lastLineScanPosition) {
                lastLineScanPosition = left;

                final int commentIndex = memo == null ? -1 : memo.lineCommentOpenerAt(str, left, tokenizerConfig);

                if (commentIndex >= 0) {
                    if (memoized && !crossedLineComment && !hashClassification) {
                        // The walk started inside this comment if no line break separates its start from `left`
                        // (looked up within a short stretch only, which is all that such a walk skips in practice).
                        recordRestarts = start - left <= 32 && !QueryUtil.containsLineBreak(str, left + 1, start + 1);
                    }

                    left = commentIndex - 1;
                    skipped = true;
                    crossedLineComment = true;

                    if (memoized && left >= 0) {
                        final int known = memo.backwardSkipResult(left);

                        if (known != HashScanMemo.UNKNOWN) {
                            left = known;
                            break;
                        }

                        if (recordRestarts) {
                            if (firstRestart < 0) {
                                firstRestart = left;
                            } else {
                                if (restarts == null) {
                                    restarts = new IntList(4);
                                }

                                restarts.add(left);
                            }
                        }
                    }
                }
            }
        } while (skipped);

        final boolean store = hashClassification ? crossedLineComment || start - left > 32 && (start + 1 >= str.length() || str.charAt(start + 1) != '#')
                : recordRestarts && start - left > 32;

        if (memoized && store) {
            memo.rememberBackwardSkipResult(start, left);

            if (firstRestart >= 0) {
                memo.rememberBackwardSkipResult(firstRestart, left);
            }

            if (restarts != null) {
                for (int i = 0, size = restarts.size(); i < size; i++) {
                    memo.rememberBackwardSkipResult(restarts.get(i), left);
                }
            }
        }

        return left;
    }

    /**
     * Skips whitespace and block comments backward from {@code left}: with a {@code memo} for {@code str}, a
     * {@code *}{@code /} is resolved directly from the memo's quote- and line-comment-aware forward pass so stray
     * {@code *}{@code /} pairs never jump over intervening SQL tokens (nor over already-closed or commented-out
     * {@code /*} openers). Without a {@code memo}, the walk finds the nearest {@code /*} without crossing another
     * {@code *}{@code /} and extends back only when an earlier {@code /*} provably opens the same comment (see
     * {@link #earliestCoveringBlockCommentOpenerEnd(String, int)}). Whitespace here is {@link Character#isWhitespace(char)},
     * which also crosses characters the tokenizer does not treat as separators (such as U+3000). A
     * {@code *}{@code /} that the memo's line-comment pass reads as part of a {@code --}/{@code #} line comment
     * ({@code "FROM -- *}{@code /\n#t"}) is not a block-comment closer: the walk stops there, so that the caller
     * ({@link #skipBackwardWhitespaceAndComments(String, int, TokenizerConfig, HashScanMemo, boolean)}) can skip the line
     * comment instead of jumping to an unrelated {@code /*}.
     *
     * @param str the text being scanned
     * @param left the index to start from, walking backward
     * @param memo the per-scan memo, or {@code null}
     * @param tokenizerConfig the tokenizer configuration for the line-comment lookup
     * @return the index of the first other character, or -1
     */
    private static int skipBackwardWhitespaceAndBlockComments(final String str, int left, final HashScanMemo memo, final TokenizerConfig tokenizerConfig) {
        boolean skipped;

        do {
            skipped = false;

            while (left >= 0 && Character.isWhitespace(str.charAt(left))) {
                left--;
                skipped = true;
            }

            if (left >= 1 && str.charAt(left) == '/' && str.charAt(left - 1) == '*'
                    && !(memo != null && memo.str == str && memo.lineCommentOpenerAt(str, left, tokenizerConfig) >= 0)) {
                final int closerSlash = left;

                if (memo != null && memo.str == str) {
                    // Always consult the forward pass when a memo is present: it records exact (closer, opener)
                    // pairs for both flat and nested block comments and ignores stray "*/" tokens or "/*" inside
                    // quotes/line comments.
                    final int exact = memo.blockCommentOpenerEndOfCloser(closerSlash, tokenizerConfig);
                    if (exact >= 1) {
                        left = exact - 2;
                        skipped = true;
                        continue;
                    }
                    if (exact == -1) {
                        // Stray "*/" that closes no real block comment: cannot skip past it.
                        return -1;
                    }
                    // Otherwise exact == HashScanMemo.UNKNOWN (re-entrant query while extendingPass):
                    // fall through to the bounded memo-less backward scan below.
                }

                int scan = closerSlash - 2;
                int openerEnd = -1;
                while (scan >= 1) {
                    if (str.charAt(scan) == '*' && str.charAt(scan - 1) == '/') {
                        openerEnd = scan;
                        break;
                    }
                    if (str.charAt(scan) == '/' && str.charAt(scan - 1) == '*') {
                        break; // intervening closer -> closerSlash is a stray "*/"
                    }
                    scan--;
                }

                if (openerEnd < 1) {
                    return -1;
                }

                openerEnd = earliestCoveringBlockCommentOpenerEnd(str, openerEnd);
                left = openerEnd - 2;
                skipped = true;
            }
        } while (skipped);

        return left;
    }

    /**
     * Memo-less fallback: from the block-comment opener whose {@code *} is at {@code openerEnd}, returns the {@code *}
     * of the earliest {@code /*} that provably opens the same flat comment without crossing a closer, quote, {@code ]},
     * {@code $}, overlapping {@code /*}{@code /}, or a line comment on an earlier line.
     */
    private static int earliestCoveringBlockCommentOpenerEnd(final String str, final int openerEnd) {
        int result = openerEnd;
        boolean crossedLineBreak = false;

        for (int i = openerEnd - 2; result >= 3 && i >= 1; i--) {
            final char ch = str.charAt(i);

            if (ch == '*' && str.charAt(i - 1) == '/') {
                if (str.charAt(i + 1) == '/' || crossedLineBreak && lineHasLineCommentTokenBefore(str, i - 1)) {
                    return result;
                }

                result = i;
                crossedLineBreak = false;
                i--; // skip the '/' of this opener
            } else if (ch == '*' && str.charAt(i + 1) == '/') {
                break; // a closer: any earlier opener belongs to an earlier comment
            } else if (ch == '\'' || ch == '"' || ch == '`' || ch == ']' || ch == '$') {
                return result;
            } else if (ch == '\n' || ch == '\r') {
                crossedLineBreak = true;
            }
        }

        return result;
    }

    /**
     * Returns {@code true} if a {@code --} or a {@code #} (other than a MyBatis <code>#{</code>) precedes {@code slashIndex}
     * on its line, so a {@code /*} there may sit inside a line comment.
     */
    private static boolean lineHasLineCommentTokenBefore(final String str, final int slashIndex) {
        for (int i = slashIndex - 1; i >= 0; i--) {
            final char ch = str.charAt(i);

            if (ch == '\n' || ch == '\r') {
                return false;
            } else if ((ch == '-' && i >= 1 && str.charAt(i - 1) == '-') || (ch == '#' && (i + 1 >= str.length() || str.charAt(i + 1) != '{'))) {
                return true;
            }
        }

        return false;
    }

    /**
     * Per-scan memo shared by every helper that classifies a {@code '#'} or contextual bracket while one public scan
     * ({@code tokenize}, {@code nextToken}, {@code indexOfToken}, the query-classification
     * predicates, ...) walks a single string.
     *
     * <p>Classifying a {@code '#'} walks backward and may call {@link #findMatchingOpeningParenthesis}
     * or {@link #findOpeningBracketQuotedIdentifier}, which scan forward from the start of the string
     * and classify every earlier {@code '#'} in turn. Without a memo that re-classification is
     * exponential in the number of {@code '#'} characters preceded by {@code ')'}: a MySQL
     * multi-row {@code INSERT} with a {@code #tag} comment after each row took seconds at 24 rows and
     * would take hours at 40. Every classification depends only on the string, the configuration and
     * the position, and always recurses to strictly smaller positions, so each {@code index} is classified at most
     * once.</p>
     *
     * <p>The memo also owns the line-comment lexing pass consulted by
     * {@link #skipBackwardWhitespaceAndComments}: one quote-, bracket- and block-comment-aware
     * forward pass that records, for every position, the index of the {@code --}/{@code #} line
     * comment covering it (or {@code -1}). Quote state carries across lines, so a {@code #} or
     * {@code --} that merely begins a later line of a multi-line string literal (or sits inside a
     * multi-line block comment) is not mistaken for a comment opener. The pass is extended lazily
     * and never beyond the position being queried, so a {@code '#'} is only ever classified by the
     * pass after every position before it is final; the backward helpers therefore never ask about
     * a {@code '#'} at or after the one currently being classified.</p>
     *
     * <p>Two further caches keep the backward walk linear. A group pass with the same lazy-prefix
     * discipline records, for every {@code ')'} and every {@code ']'} ending a bracket-quoted
     * identifier, the index of its opener (or -1); it is the only reading behind
     * {@link #findMatchingOpeningParenthesis} / {@link #findOpeningBracketQuotedIdentifier}. Without it each
     * {@code '#'} preceded by a {@code ')'} or {@code ']'} re-lexed the
     * string from the start (quadratic for a multi-row INSERT with a tag in every row). The group
     * and bracket passes preserve chains across quoted elements and use the caller's token mode for
     * comments and dollar quoting, regardless of which token first required the memo.
     * And a backward walk of a {@code '#'} classification that crosses a line
     * comment or more than 32 characters (except a long walk that starts right before the {@code '#'}
     * itself, which no other walk repeats) remembers its result per start and restart position, so a
     * block of consecutive comment lines, or a long gap that every later {@code '#'} walks again (such
     * as the whitespace before the {@code (} of a {@code TOP} clause), is walked once rather than once
     * per {@code '#'} below it; a shorter walk is cheap to repeat and is not stored. The other scanners'
     * backward walks read these results too, and store their own only when they start inside what the
     * line-comment pass reads as a comment (an identifier-shaped {@code #name} line in a semicolon-less
     * batch configuration is SQL to them) and cover more than 32 characters, so that every word of a run
     * of such lines is not walked back over all the lines before it.</p>
     *
     * <p>A memo is bound to one string, one {@link TokenizerConfig} and one scan (every creation site
     * pairs a fresh memo with the single configuration that scan uses; the memo does not record the
     * configuration itself) and is never shared between threads. Its arrays are allocated on first
     * use only, so a scan pays just for the caches it needs: the group pass's when a {@code '#'}
     * classification first asks for the opener of a {@code ')'} or {@code ']'}, and the backward-walk
     * results when a walk first stores a result under the rules above (for consistently lexed text, only
     * a {@code '#'} classification's walk that crosses a line comment or a long gap; the other backward
     * walks, which then only reach the previous token, merely read them).
     * The hash-classification state array also records the governing context of visited commas,
     * so later temporary-table names reuse the list prefix already classified. A separate lazy prefix
     * pass tracks bracket roles so chained subscripts share the same token
     * boundaries across tokenization and token search, without confusing a bracket-quoted root with an
     * unquoted identifier root.</p>
     */
    private static final class HashScanMemo extends QuoteScanMemo {
        private static final int SPARSE_PREFIX_CAPACITY = 256;
        private static final int LARGE_SCAN_THRESHOLD = 32 * 1024;

        private static final byte HASH_KNOWN = 1;
        private static final byte HASH_IDENTIFIER = 2;
        private static final byte LIST_CONTEXT_KNOWN = 4;
        private static final byte LIST_CONTEXT_IDENTIFIER = 8;

        private final String str;
        private final int length;
        private final boolean fullScan;
        private final TokenMode mode;

        /** Per position: classification at a hash or its qualifier dot, and comma-list context. Lazy. */
        private byte[] hashIdentifierStates;

        /** Line-comment opener covering each position (or -1); valid for {@code [0, passEnd)}. */
        private int[] lineCommentOpeners;
        private int passEnd;
        private int passOpaqueThrough = -1;
        private boolean passInBracketQuotedIdentifier;
        private boolean passSubscriptChainOpen;
        /** The {@code *} in the opening delimiter of the block comment being skipped, or -1. */
        private int passBlockCommentOpener = -1;
        /** (closer {@code /}, opener {@code *}) index pairs of the block comments the pass closed, in order; {@code null} until one. */
        private IntList passBlockComments;
        private int passLineCommentOpener = -1;
        private boolean extendingPass;
        /** Lazily: the first '#' or "--" in the unmasked text, its length if none, or -2 before the first lookup. */
        private int firstLineCommentCandidate = -2;

        /** Subscript roles at bracket openers already visited by the lazy lexical prefix scan. */
        private boolean[] subscriptBrackets;
        private int bracketPassEnd;
        private boolean bracketChainOpen;

        /** Answer of {@link #groupOpenerAt} / {@link #backwardSkipResult} when the memo has none. */
        static final int UNKNOWN = Integer.MIN_VALUE;

        /** Per {@code ')'}/{@code ']'} position: its opener or -1; valid for {@code [0, groupPassEnd)}; {@code null} until the first query. */
        private int[] groupOpeners;
        private int groupPassEnd;
        private int groupPassOpaqueThrough = -1;
        private int groupPassBracketOpener = -1;
        private boolean groupPassSubscriptChainOpen;
        private boolean groupPassInLineComment;
        private boolean groupPassUnbalanced;
        private IntList groupPassOpenParentheses;
        private boolean extendingGroupPass;

        /**
         * Per start or restart position of a {@link #skipBackwardWhitespaceAndComments} walk that stored its result (see
         * the storage rules there): that result, or {@link #UNKNOWN}; {@code null} until the first such walk.
         */
        private int[] backwardSkipResults;

        HashScanMemo(final String str) {
            this(str, false);
        }

        HashScanMemo(final String str, final boolean fullScan) {
            this(str, fullScan, TokenMode.GENERAL);
        }

        HashScanMemo(final String str, final boolean fullScan, final TokenMode mode) {
            this.str = str;
            length = str.length();
            this.fullScan = fullScan;
            this.mode = mode;
        }

        private int blockCommentThrough(final int opening) {
            final int close = str.indexOf("*/", opening + 2);
            if (mode != TokenMode.GENERAL && containsNestedBlockOpener(str, opening, close)) {
                final int after = nestedCommentEnd(str, opening);
                if (after > 0) {
                    return after - 1;
                }
            }
            return close < 0 ? length : close + 1;
        }

        private boolean isStandaloneMarker(final int opening, final TokenizerConfig config) {
            if (!isMarkerLedSubscript(str, opening)) {
                return false;
            }
            final int before = skipBackwardWhitespaceAndComments(str, opening - 1, config, this);
            return before < 0 || !isBracketIdentifierPrefix(str.charAt(before));
        }

        // Both incremental passes must ignore the same quoted text and comments as the tokenizer.
        // A lookup can pause inside either, so retain the end beyond the current prefix.
        private int quotedThrough(final int index, final char ch) {
            if (ch == '$') {
                return parameterDollarQuoteEnd(str, index, this) - 1;
            }
            return parameterQuotedRegionEnd(str, index, true, this);
        }

        /**
         * Early lookups grow with their prefix. Once the next geometric capacity would reach half
         * the source length, allocate the final size to avoid another large copy during dense scans.
         * Complete scans of large inputs first allow a small prefix: one early hash or bracket followed
         * by a large literal need not reserve tables for that literal. On overflow they promote directly
         * to the final size, adding at most one small discarded array per table on dense scans. Smaller
         * complete scans allocate the final size immediately. Tables remain lazy in either mode.
         */
        private int grownCapacity(final int oldCapacity, final int required) {
            if (fullScan) {
                return oldCapacity == 0 && length > LARGE_SCAN_THRESHOLD && required <= SPARSE_PREFIX_CAPACITY ? SPARSE_PREFIX_CAPACITY : length;
            }
            final long nextCapacity = Math.max(required, Math.max(64L, oldCapacity + (long) oldCapacity));
            return nextCapacity >= length - length / 2 ? length : (int) nextCapacity;
        }

        private int[] grow(final int[] values, final int required, final int initialValue) {
            final int oldCapacity = values == null ? 0 : values.length;
            if (oldCapacity >= required) {
                return values;
            }
            final int capacity = grownCapacity(oldCapacity, required);
            final int[] grown = values == null ? new int[capacity] : Arrays.copyOf(values, capacity);
            if (initialValue != 0) {
                Arrays.fill(grown, oldCapacity, capacity, initialValue);
            }
            return grown;
        }

        private void ensureHashStateCapacity(final int required) {
            if (hashIdentifierStates == null) {
                hashIdentifierStates = new byte[grownCapacity(0, required)];
            } else if (hashIdentifierStates.length < required) {
                hashIdentifierStates = Arrays.copyOf(hashIdentifierStates, grownCapacity(hashIdentifierStates.length, required));
            }
        }

        int backwardSkipResult(final int position) {
            return backwardSkipResults == null || position >= backwardSkipResults.length ? UNKNOWN : backwardSkipResults[position];
        }

        void rememberBackwardSkipResult(final int position, final int result) {
            backwardSkipResults = grow(backwardSkipResults, position + 1, UNKNOWN);
            backwardSkipResults[position] = result;
        }

        /**
         * Returns the opener of the {@code ')'} at {@code closing} for {@link #findMatchingOpeningParenthesis} and of the
         * bracket-quoted identifier whose {@code ']'} is at {@code closing} for {@link #findOpeningBracketQuotedIdentifier}
         * (one pass records both), -1 if there is none, or {@link #UNKNOWN} for a re-entrant query beyond the frontier,
         * which the strictly-decreasing recursion never produces.
         */
        int groupOpenerAt(final int closing, final TokenizerConfig tokenizerConfig) {
            if (closing < groupPassEnd) {
                return groupOpeners[closing];
            }

            if (extendingGroupPass) {
                return UNKNOWN;
            }

            extendGroupPass(closing, tokenizerConfig);

            return groupOpeners[closing];
        }

        /**
         * Runs the group pass from the current frontier through {@code toIndex} with these lexical rules: quoted text
         * with doubled and backslash-escaped quotes, bracket-quoted identifiers with doubled {@code ]]}, {@code --},
         * {@code /*} ... {@code *}{@code /} and {@code '#'} comments (the latter classified by
         * {@link #isHashCommentStart} with this memo), and a {@code '['} after an identifier character, a marker or
         * within a subscript chain read as a subscript rather than a bracket-quoted identifier. A query at the first
         * {@code ']'} of a doubled pair answers the opener and at the second -1, and every {@code ')'} at or after the
         * first {@code ')'} without an opener answers -1.
         */
        private void extendGroupPass(final int toIndex, final TokenizerConfig tokenizerConfig) {
            if (groupOpeners == null) {
                groupPassOpenParentheses = new IntList(8);
            }
            // A doubled delimiter or comment opener can consume one character beyond the frontier.
            groupOpeners = grow(groupOpeners, toIndex < length - 1 ? toIndex + 2 : length, 0);

            extendingGroupPass = true;

            try {
                int i = groupPassEnd;

                while (i <= toIndex) {
                    final char ch = str.charAt(i);
                    groupOpeners[i] = -1;

                    if (groupPassInLineComment) {
                        if (ch == ENTER || ch == ENTER_2) {
                            groupPassInLineComment = false;
                        }
                    } else if (i <= groupPassOpaqueThrough) {
                        final int end = Math.min(groupPassOpaqueThrough, toIndex);
                        Arrays.fill(groupOpeners, i, end + 1, -1);
                        i = end;
                    } else if (groupPassBracketOpener >= 0) {
                        if (ch == ']') {
                            groupOpeners[i] = groupPassBracketOpener;

                            if (i + 1 < length && str.charAt(i + 1) == ']') {
                                groupOpeners[++i] = -1;
                            } else {
                                groupPassBracketOpener = -1;
                            }
                        }
                    } else if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK || mode == TokenMode.PARAMETERS && ch == '$') {
                        groupPassOpaqueThrough = quotedThrough(i, ch);
                        groupPassSubscriptChainOpen = false;
                    } else if (ch == '[') {
                        final boolean identifierRoot = isGluedSubscript(str, i);
                        groupPassEnd = i;
                        if (groupPassSubscriptChainOpen || identifierRoot || isStandaloneMarker(i, tokenizerConfig)) {
                            // Skip the entire subscript atomically via subscriptEndIndex, matching tokenize/nextTokenBounds,
                            // so '#' operators, nested block comments and unbalanced parens inside a subscript never
                            // corrupt outer parenthesis-matching or line-comment state.
                            groupPassOpaqueThrough = subscriptEndIndex(str, i + 1, mode == TokenMode.PARAMETERS, this);
                            groupPassSubscriptChainOpen = groupPassOpaqueThrough < length && (identifierRoot || groupPassSubscriptChainOpen);
                        } else {
                            groupPassBracketOpener = i;
                        }
                    } else if (ch == '/' && i + 1 < length && str.charAt(i + 1) == '*') {
                        groupPassOpaqueThrough = blockCommentThrough(i);
                    } else if (ch == '-' && i + 1 < length && str.charAt(i + 1) == '-') {
                        groupOpeners[++i] = -1;
                        groupPassInLineComment = true;
                    } else if (mode != TokenMode.POSTGRES_EXPRESSION && ch == '#') {
                        // Every position before i is final; the classification below only asks
                        // about those (see the class comment), so publish the frontier first.
                        groupPassEnd = i;

                        // Preceding multi-char operators were already consumed atomically below, so classify '#'
                        // without the covering-operator guard (matching tokenize and isSubscriptBracket).
                        if (isHashCommentStart(str, length, i, tokenizerConfig, this, false)) {
                            groupPassInLineComment = true;
                        } else {
                            final String separator = matchMultiCharSeparator(str, length, i, tokenizerConfig);
                            if (separator != null) {
                                groupPassOpaqueThrough = i + separator.length() - 1;
                            }
                            groupPassSubscriptChainOpen = false;
                        }
                    } else if (ch == '(') {
                        groupPassSubscriptChainOpen = false;
                        if (!groupPassUnbalanced) {
                            groupPassOpenParentheses.add(i);
                        }
                    } else if (ch == ')') {
                        groupPassSubscriptChainOpen = false;
                        if (groupPassUnbalanced || groupPassOpenParentheses.isEmpty()) {
                            groupPassUnbalanced = true;
                        } else {
                            groupOpeners[i] = groupPassOpenParentheses.removeLast();
                        }
                    } else {
                        final String separator = matchMultiCharSeparator(str, length, i, tokenizerConfig);
                        if (separator != null) {
                            groupPassOpaqueThrough = i + separator.length() - 1;
                            if (!isTokenWhitespaceOnly(separator)) {
                                groupPassSubscriptChainOpen = false;
                            }
                        } else if (!isTokenWhitespace(ch)) {
                            groupPassSubscriptChainOpen = false;
                        }
                    }

                    i++;
                    groupPassEnd = i;
                }
            } finally {
                extendingGroupPass = false;
            }
        }

        /**
         * Resolves chained brackets with one forward prefix scan. A backward bracket count cannot
         * distinguish SQL Server's doubled closing brackets from nested array groups, and rescanning
         * the whole prefix for each group makes a long subscript chain quadratic.
         */
        boolean isSubscriptBracket(final int opening, final TokenizerConfig tokenizerConfig) {
            if (subscriptBrackets == null) {
                subscriptBrackets = new boolean[grownCapacity(0, opening + 1)];
            } else if (subscriptBrackets.length <= opening) {
                subscriptBrackets = Arrays.copyOf(subscriptBrackets, grownCapacity(subscriptBrackets.length, opening + 1));
            }

            while (bracketPassEnd <= opening) {
                final int index = bracketPassEnd;
                final char ch = str.charAt(index);

                if (ch == '[') {
                    final boolean identifierRoot = isGluedSubscript(str, index);
                    final boolean subscript = identifierRoot || bracketChainOpen || isStandaloneMarker(index, tokenizerConfig);
                    subscriptBrackets[index] = subscript;
                    final int close = subscript ? subscriptEndIndex(str, index + 1, mode == TokenMode.PARAMETERS, this)
                            : quotedTokenEndIndex(str, index + 1, ']', false);
                    bracketChainOpen = close < length && (identifierRoot || bracketChainOpen);
                    bracketPassEnd = close < length ? close + 1 : length;
                } else if (ch == '\'' || ch == '"' || ch == '`' || mode == TokenMode.PARAMETERS && ch == '$') {
                    final int close = quotedThrough(index, ch);
                    // quotedThrough returns -1 for a non-dollar-quote '$' (e.g. "$1"); never rewind bracketPassEnd.
                    bracketPassEnd = close < index ? index + 1 : close < length ? close + 1 : length;
                    bracketChainOpen = false;
                } else if (ch == '/' && index + 1 < length && str.charAt(index + 1) == '*') {
                    bracketPassEnd = blockCommentThrough(index) + 1;
                } else if (ch == '-' && index + 1 < length && str.charAt(index + 1) == '-'
                        || mode != TokenMode.POSTGRES_EXPRESSION && ch == '#' && isHashCommentStart(str, length, index, tokenizerConfig, this, false)) {
                    bracketPassEnd = lineCommentEnd(str, index + 1);
                } else {
                    // This pass decides token boundaries for tokenize/nextTokenBounds, so it reads operators the way they
                    // do: a configured operator is consumed as a unit, and a '#' it did not cover is classified without
                    // the covering-operator guard. Otherwise the '#' after a consumed "@?" would be read as part of "?#"
                    // (code), and a quote in that comment would open a phantom string for every later bracket.
                    final String separator = matchMultiCharSeparator(str, length, index, tokenizerConfig);

                    if (separator != null ? !isTokenWhitespaceOnly(separator) : !isTokenWhitespace(ch)) {
                        bracketChainOpen = false;
                    }

                    bracketPassEnd += separator == null ? 1 : separator.length();
                }
            }

            return subscriptBrackets[opening];
        }

        /**
         * Returns {@code 1} if the {@code '#'} at {@code index} was classified as (part of) a
         * hash-prefixed identifier, {@code 0} if it was classified as not being one, or {@code -1}
         * if it has not been classified yet.
         */
        int hashIdentifierState(final String scanned, final int index) {
            if (scanned != str || hashIdentifierStates == null || index < 0 || index >= hashIdentifierStates.length) {
                return -1;
            }

            final byte state = hashIdentifierStates[index];

            if ((state & HASH_KNOWN) == 0) {
                return -1;
            }

            return (state & HASH_IDENTIFIER) != 0 ? 1 : 0;
        }

        void rememberHashIdentifierState(final String scanned, final int index, final boolean identifier) {
            if (scanned != str || index < 0 || index >= length) {
                return;
            }

            ensureHashStateCapacity(index + 1);

            hashIdentifierStates[index] |= identifier ? HASH_KNOWN | HASH_IDENTIFIER : HASH_KNOWN;
        }

        int hashListContextState(final String scanned, final int comma) {
            if (scanned != str || hashIdentifierStates == null || comma >= hashIdentifierStates.length
                    || (hashIdentifierStates[comma] & LIST_CONTEXT_KNOWN) == 0) {
                return -1;
            }

            return (hashIdentifierStates[comma] & LIST_CONTEXT_IDENTIFIER) != 0 ? 1 : 0;
        }

        void rememberHashListContextState(final String scanned, final int comma, final boolean identifier) {
            if (scanned != str) {
                return;
            }

            ensureHashStateCapacity(comma + 1);

            // Spare bits share the existing per-position cache without another array.
            hashIdentifierStates[comma] |= identifier ? LIST_CONTEXT_KNOWN | LIST_CONTEXT_IDENTIFIER : LIST_CONTEXT_KNOWN;
        }

        /**
         * Returns the index of the {@code --} or {@code #} line comment that covers {@code position}
         * (a comment opener outside quoted text, bracket-quoted identifiers and block comments, on the
         * same line at or before {@code position}), or {@code -1} if the position is not inside a line comment.
         */
        int lineCommentOpenerAt(final String scanned, final int position, final TokenizerConfig tokenizerConfig) {
            if (position < 0 || position >= scanned.length()) {
                return -1;
            }

            if (scanned == str && position < passEnd) {
                return lineCommentOpeners[position];
            }

            // No line comment can be open before the first '#' or "--": a pass records an opener only at or after one.
            // This spares the quote-aware pass and its int[length] table for, e.g., the first SQL Server #temp name
            // or a dot-qualifier check in SQL whose only comment is a trailing "-- note".
            if (scanned == str) {
                if (firstLineCommentCandidate == -2) {
                    final int hash = str.indexOf('#');
                    final int limit = hash < 0 ? length : hash;
                    final int dash = str.indexOf("--", 0, limit);
                    firstLineCommentCandidate = dash < 0 ? limit : dash;
                }

                if (position < firstLineCommentCandidate) {
                    return -1;
                }
            }

            if (scanned != str || extendingPass) {
                // Another string, or a re-entrant query beyond the pass frontier (which the
                // strictly-decreasing recursion never produces): answer with a private memo.
                return new HashScanMemo(scanned, false, mode).lineCommentOpenerAt(scanned, position, tokenizerConfig);
            }

            extendLineCommentPass(position, tokenizerConfig);

            return lineCommentOpeners[position];
        }

        /**
         * Returns the {@code *} of the {@code /*} that opens the block comment which the line-comment pass closes with the
         * {@code /} at {@code closerSlash}: the pass reads the text in order, so it knows the opener that a backward walk can
         * only guess at ({@code "/* don't\n/tmp/* *}{@code /"} opens at its first {@code /*}). Returns -1 if the pass reads
         * no block comment closing there, or {@link #UNKNOWN} if it cannot reach that position now (a re-entrant query
         * beyond the frontier of a pass in progress).
         */
        int blockCommentOpenerEndOfCloser(final int closerSlash, final TokenizerConfig tokenizerConfig) {
            if (closerSlash < 1 || closerSlash >= length) {
                return -1;
            }

            if (closerSlash >= passEnd) {
                if (extendingPass) {
                    return UNKNOWN;
                }

                extendLineCommentPass(closerSlash, tokenizerConfig);
            }

            if (passBlockComments == null) {
                return -1;
            }

            int low = 0;
            int high = passBlockComments.size() / 2 - 1;

            while (low <= high) {
                final int mid = (low + high) >>> 1;
                final int closer = passBlockComments.get(2 * mid);

                if (closer < closerSlash) {
                    low = mid + 1;
                } else if (closer > closerSlash) {
                    high = mid - 1;
                } else {
                    return passBlockComments.get(2 * mid + 1);
                }
            }

            return -1;
        }

        /**
         * Runs the lexing pass from the current frontier through {@code toIndex}. Mirrors the
         * forward scanners' lexical rules: doubled quotes and (outside bracket identifiers)
         * backslash-escaped quotes stay inside a quoted region, {@code /*} consumes its {@code *} so
         * {@code /*}{@code /} does not close itself, and a {@code '#'} is a comment opener only when
         * {@link #isHashCommentStart(String, int, int, TokenizerConfig, HashScanMemo)} says so.
         */
        private void extendLineCommentPass(final int toIndex, final TokenizerConfig tokenizerConfig) {
            // Escaped delimiters and block-comment markers can consume one following character.
            lineCommentOpeners = grow(lineCommentOpeners, toIndex < length - 1 ? toIndex + 2 : length, 0);

            extendingPass = true;

            try {
                int i = passEnd;

                while (i <= toIndex) {
                    final char ch = str.charAt(i);
                    lineCommentOpeners[i] = -1;

                    if (passLineCommentOpener >= 0) {
                        if (ch == ENTER || ch == ENTER_2) {
                            passLineCommentOpener = -1;
                        } else {
                            lineCommentOpeners[i] = passLineCommentOpener;
                        }
                    } else if (i <= passOpaqueThrough) {
                        final int end = Math.min(passOpaqueThrough, toIndex);
                        Arrays.fill(lineCommentOpeners, i, end + 1, -1);
                        i = end;
                        if (passBlockCommentOpener >= 0 && end == passOpaqueThrough) {
                            if (passBlockComments == null) {
                                passBlockComments = new IntList(8);
                            }

                            passBlockComments.add(i);
                            passBlockComments.add(passBlockCommentOpener);
                            passBlockCommentOpener = -1;
                        }
                    } else if (passInBracketQuotedIdentifier) {
                        if (ch == ']') {
                            if (i + 1 < length && str.charAt(i + 1) == ']') {
                                lineCommentOpeners[++i] = -1;
                            } else {
                                passInBracketQuotedIdentifier = false;
                            }
                        }
                    } else if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK || mode == TokenMode.PARAMETERS && ch == '$') {
                        passOpaqueThrough = quotedThrough(i, ch);
                        passSubscriptChainOpen = false;
                    } else if (ch == '[') {
                        final boolean identifierRoot = isGluedSubscript(str, i);
                        passEnd = i;
                        if (passSubscriptChainOpen || identifierRoot || isStandaloneMarker(i, tokenizerConfig)) {
                            // Skip the entire subscript atomically via subscriptEndIndex, matching tokenize/nextTokenBounds,
                            // so '#' operators and nested block comments inside subscripts do not open outer line comments.
                            passOpaqueThrough = subscriptEndIndex(str, i + 1, mode == TokenMode.PARAMETERS, this);
                            passSubscriptChainOpen = passOpaqueThrough < length && (identifierRoot || passSubscriptChainOpen);
                        } else {
                            passInBracketQuotedIdentifier = true;
                        }
                    } else if (ch == '/' && i + 1 < length && str.charAt(i + 1) == '*') {
                        passOpaqueThrough = blockCommentThrough(i);
                        passBlockCommentOpener = i + 1;
                    } else if (ch == '-' && i + 1 < length && str.charAt(i + 1) == '-') {
                        passLineCommentOpener = i;
                        lineCommentOpeners[i] = i;
                    } else if (mode != TokenMode.POSTGRES_EXPRESSION && ch == '#') {
                        // Every position before i is final; the classification below only asks
                        // about those (see the class comment), so publish the frontier first.
                        passEnd = i;

                        // Preceding multi-char operators were already consumed atomically below, so classify '#'
                        // without the covering-operator guard (matching tokenize and isSubscriptBracket).
                        if (isHashCommentStart(str, length, i, tokenizerConfig, this, false)) {
                            passLineCommentOpener = i;
                            lineCommentOpeners[i] = i;
                        } else {
                            final String separator = matchMultiCharSeparator(str, length, i, tokenizerConfig);
                            if (separator != null) {
                                passOpaqueThrough = i + separator.length() - 1;
                            }
                            passSubscriptChainOpen = false;
                        }
                    } else {
                        final String separator = matchMultiCharSeparator(str, length, i, tokenizerConfig);
                        if (separator != null) {
                            passOpaqueThrough = i + separator.length() - 1;
                            if (!isTokenWhitespaceOnly(separator)) {
                                passSubscriptChainOpen = false;
                            }
                        } else if (!isTokenWhitespace(ch)) {
                            passSubscriptChainOpen = false;
                        }
                    }

                    i++;
                    passEnd = i;
                }
            } finally {
                extendingPass = false;
            }
        }
    }

    private static boolean isInsideMultiCharSeparator(final String str, final int len, final int index, final TokenizerConfig tokenizerConfig) {
        final int earliestSeparatorStart = Math.max(0, index - tokenizerConfig.maxSeparatorLength + 1);

        for (int separatorStart = earliestSeparatorStart; separatorStart < index; separatorStart++) {
            final String separator = matchMultiCharSeparator(str, len, separatorStart, tokenizerConfig);

            if (separator != null && separatorStart + separator.length() > index) {
                return true;
            }
        }

        return false;
    }

    private static boolean isIdentifierChar(final char ch) {
        return ch == '_' || ch == '$' || Character.isLetterOrDigit(ch);
    }

    private static boolean isIdentifierCodePoint(final int codePoint) {
        return codePoint == '_' || codePoint == '$' || Character.isUnicodeIdentifierPart(codePoint) && !Character.isIdentifierIgnorable(codePoint);
    }

    private static boolean isCombiningMark(final int codePoint) {
        final int type = Character.getType(codePoint);
        return type == Character.NON_SPACING_MARK || type == Character.COMBINING_SPACING_MARK;
    }

    /**
     * Returns {@code true} when {@code ch} may end the name of a T-SQL label ({@code lbl:}): an identifier character,
     * or {@code #}/{@code @}, which a T-SQL identifier may contain after its first character ({@code x#:}, {@code x@:}).
     */
    private static boolean isTsqlLabelChar(final char ch) {
        return isIdentifierChar(ch) || ch == '#' || ch == '@';
    }

    /**
     * Returns the index of the {@code :} that ends a T-SQL label starting with the {@code '#'} at {@code index} (a run of
     * label characters such as {@code #x}, {@code ##x}, or the {@code #} alone), or -1 if there is none.
     * Also check a label, including the lone {@code #}, separated from its colon by horizontal spaces or inline block
     * comments on the same line ({@code #x :}, {@code # :}). A double colon continues a cast ({@code #x::int}).
     */
    private static int tsqlHashLabelColon(final String sql, final int index) {
        final int len = sql.length();
        int colon = index + 1;

        while (colon < len) {
            final int cp = sql.codePointAt(colon);
            if (cp != '#' && cp != '@' && !isIdentifierCodePoint(cp)) {
                break;
            }
            colon += Character.charCount(cp);
        }

        // Keep the lookahead on this line. The next line may begin with a named parameter,
        // and repeatedly searching to EOF for an unclosed block comment would be quadratic.
        // The lone '#' is a label name too, so "# : DELETE ..." must expose its statement exactly like "#x : DELETE ...".
        while (colon < len) {
            final char ch = sql.charAt(colon);
            if ((Character.isWhitespace(ch) || Character.isSpaceChar(ch)) && ch != ENTER && ch != ENTER_2) {
                colon++;
            } else if (ch == '/' && sql.startsWith("/*", colon)) {
                // Labels may span nested inline comments, but never a line break.
                colon += 2;
                int depth = 1;
                while (colon < len && depth > 0) {
                    final char part = sql.charAt(colon++);
                    if (part == ENTER || part == ENTER_2) {
                        return -1;
                    } else if (part == '/' && colon < len && sql.charAt(colon) == '*') {
                        colon++;
                        depth++;
                    } else if (part == '*' && colon < len && sql.charAt(colon) == '/') {
                        colon++;
                        depth--;
                    }
                }
            } else {
                break;
            }
        }
        return colon < len && sql.charAt(colon) == ':' && (colon + 1 >= len || sql.charAt(colon + 1) != ':') ? colon : -1;
    }

    /**
     * Returns {@code true} when the letter at {@code index} starts a word, that is, it is not preceded by an
     * identifier character, by a {@code @}/{@code #}/{@code :} prefix or by a qualifying dot ({@code _exec},
     * {@code @exec}, {@code #exec}, {@code :exec} and {@code s.exec} are identifiers, variables, markers and
     * qualified column names, not the {@code EXEC} keyword). A qualifier that ends in a closing quote or
     * bracket ({@code "s".exec}) still reaches this method, so callers that must not match a qualified name
     * also consult {@link #isDotQualifiedToken(String, int, int, TokenizerConfig, HashScanMemo)}.
     */
    private static boolean isWordStart(final String sql, final int index) {
        if (index == 0) {
            return true;
        }

        final char prev = sql.charAt(index - 1);

        return !isIdentifierChar(prev) && prev != '@' && prev != '#' && prev != ':' && prev != '.';
    }

    /**
     * Length of the longest built-in separator at this position, or zero for an ordinary character.
     * The subscript scanner reuses the tokenizer's operator tables and comment precedence here.
     */
    static int defaultSeparatorLength(final String text, final int index) {
        final char ch = text.charAt(index);
        if (ch >= 128 || DEFAULT_TOKENIZER_CONFIG.asciiCharacterKinds[ch] == 0) {
            return 0;
        }

        final String separator = matchMultiCharSeparator(text, text.length(), index, DEFAULT_TOKENIZER_CONFIG);
        return separator != null ? separator.length() : DEFAULT_TOKENIZER_CONFIG.isSingleCharSeparator(ch) ? 1 : 0;
    }

    private static String matchMultiCharSeparator(final String str, final int len, final int index, final TokenizerConfig tokenizerConfig) {
        if (index >= len) {
            return null;
        }

        final char first = str.charAt(index);
        final String[] candidates = first < 128 ? tokenizerConfig.asciiMultiCharSeparators[first] : tokenizerConfig.nonAsciiMultiCharSeparators.get(first);
        if (candidates == null || index + 1 >= len) {
            return null;
        }

        // The first character is already known. Most occurrences, e.g. "?,", match no second character.
        final char second = str.charAt(index + 1);
        for (final String candidate : candidates) {
            if (candidate.charAt(1) == second && (candidate.length() == 2 || candidate.length() <= len - index && str.startsWith(candidate, index))) {
                // An operator never runs into a comment opener: "?--" is the operator "?" followed by a "--" line
                // comment and "||/*" is "||" followed by a block comment (an operator name cannot contain "--" or
                // "/*"), so a candidate whose last character forms such an opener with the next source character is
                // skipped in favour of the shorter candidates; the comment is then recognized by the caller.
                // MySQL's "#" is deliberately NOT handled here: unlike "--" and "/*" it is a legal character in a
                // PostgreSQL operator name, so "?#" is the PostgreSQL intersection operator in one dialect and a
                // placeholder plus a comment in another, with no dialect-independent rule to choose between them.
                if (overlapsOpener(str, len, index + candidate.length(), candidate.charAt(candidate.length() - 1))) {
                    // In ##{key} the first hash is an operator followed by a binding. Returning
                    // the prefix keeps the caller from discarding the entire line as a hash comment.
                    if (candidate.equals("##")) {
                        return "#";
                    }
                    continue;
                }

                return candidate;
            }
        }

        return null;
    }

    /** A separator cannot consume the start of a comment or a MyBatis marker. */
    private static boolean overlapsOpener(final String str, final int len, final int after, final char last) {
        return after < len && (last == '-' && str.charAt(after) == '-' || last == '/' && str.charAt(after) == '*' || last == '#' && str.charAt(after) == '{');
    }

    private static boolean isTokenWhitespaceOnly(final String text) {
        for (int i = 0, len = text.length(); i < len; i++) {
            if (!isTokenWhitespace(text.charAt(i))) {
                return false;
            }
        }

        return !text.isEmpty();
    }

    /**
     * Whether a configured multi-character separator can never match as a unit, so that it is left out of the match
     * tables: a quote or {@code '['} anywhere in it would reach into a quoted region, a <code>"#{"</code> opens a MyBatis
     * binding, and a {@code --} or {@code /*} opens a comment, which takes precedence over separators ({@code "<--"}
     * must not swallow the comment opener in {@code a <-- c}).
     */
    private static boolean isUnmatchableMultiCharSeparator(final String separator) {
        return crossesQuotedRegionBoundary(separator) || separator.indexOf("--") >= 0 || separator.indexOf("/*") >= 0 || separator.indexOf("#{") >= 0;
    }

    private static boolean crossesQuotedRegionBoundary(final String separator) {
        for (int i = 0, len = separator.length(); i < len; i++) {
            if (isQuoteOpener(separator.charAt(i))) {
                return true;
            }
        }

        return false;
    }

    private static boolean isQuoteOpener(final char ch) {
        return ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK || ch == '[';
    }

    /**
     * Determines if a token at a specific position in a parsed token list represents a function name.
     * A token is considered a function name if it is followed by the opening parenthesis token,
     * either immediately or after whitespace (including custom separators made entirely of SQL whitespace),
     * block-comment tokens retained by {@code "-- Keep comments"}, or retained {@code #} or {@code --}
     * line-comment tokens with a line break.
     * The check is positional only, so a keyword such as {@code IN} or {@code VALUES}, or a literal, that is
     * followed by {@code (} is reported as well. Multi-character separators that merely start with
     * {@code '('}, such as Oracle's outer-join marker {@code (+)}, are not function-call markers.
     * Empty, space, and comment tokens (including retained block and line comments),
     * the tokens {@code (}, {@code )}, {@code ,} and {@code ;}, and invalid
     * indices are never considered function names.
     *
     * <p>This method is useful for identifying SQL function calls during parsing or analysis.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> tokens = SqlParser.tokenize("SELECT COUNT(*) FROM users");
     * boolean isFunc = SqlParser.isFunctionName(tokens, 2);   // true for "COUNT"
     * boolean notFunc = SqlParser.isFunctionName(tokens, 0);  // false for "SELECT"
     * }</pre>
     *
     * @param tokens the parsed SQL tokens (typically the result of {@link #tokenize(String)}); must not be {@code null}
     * @param index the index of the token to check; invalid indices return {@code false}
     * @return {@code true} if the token at {@code index} is not empty, whitespace, a comment, or delimiter punctuation
     *         and is followed (after zero or more whitespace or retained comment tokens)
     *         by the {@code "("} token; {@code false} otherwise
     * @throws IllegalArgumentException if {@code tokens} is {@code null}
     */
    public static boolean isFunctionName(final List<String> tokens, final int index) {
        N.checkArgNotNull(tokens, cs.tokens);

        final int size = tokens.size();

        if (index < 0 || index >= size) {
            return false;
        }

        final String candidate = tokens.get(index);
        if (Strings.isEmpty(candidate) || isTokenWhitespaceOnly(candidate) || candidate.startsWith("/*") || candidate.startsWith("--")
                || isRetainedLineComment(candidate) || "(),;".indexOf(candidate.charAt(0)) >= 0) {
            return false;
        }

        for (int i = index + 1; i < size; i++) {
            final String token = tokens.get(i);
            if (SK.PARENTHESIS_L.equals(token)) {
                return true;
            } else if (token == null || !isTokenWhitespaceOnly(token) && !token.startsWith("/*") && !isRetainedLineComment(token)) {
                return false;
            }
        }

        return false;
    }

    private static boolean isRetainedLineComment(final String token) {
        return (token.startsWith("#") || token.startsWith("--")) && (token.indexOf('\n') >= 0 || token.indexOf('\r') >= 0);
    }

    /**
     * Checks if the given SQL statement is a SELECT query.
     * <p>
     * This method performs a case-insensitive check on the leading SQL keyword (after skipping
     * any leading whitespace, line comments {@code --}/{@code #} and block comments
     * {@code /}{@code * ... *}{@code /}). Any leading parentheses are skipped as well, so a
     * parenthesized query such as {@code (SELECT ...) UNION ALL (SELECT ...)} is still recognized
     * as a SELECT. For statements that start with a {@code WITH} (CTE) clause, the keyword that
     * follows the CTE definitions, including their {@code SEARCH}/{@code CYCLE} clauses, is examined instead.
     * If leading comments, parentheses or a {@code WITH} clause read differently under the supported
     * quotation (including Oracle q/nq), nested block comment and
     * line-comment conventions, so that lexically valid readings find different leading keywords, {@code false}
     * is returned.
     * </p>
     *
     * <p><b>Comparison with related methods:</b> see the
     * <a href="#query-classification">query-classification table</a> in the class documentation for how
     * this predicate relates to the other {@code is...Query} methods.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Valid SELECT queries
     * boolean result1 = SqlParser.isSelectQuery("SELECT * FROM users");
     * // result1 = true
     *
     * boolean result2 = SqlParser.isSelectQuery("select id, name from products");
     * // result2 = true
     *
     * boolean result3 = SqlParser.isSelectQuery("  SELECT count(*) FROM orders");
     * // result3 = true
     *
     * // Non-SELECT queries
     * boolean result4 = SqlParser.isSelectQuery("UPDATE users SET name = 'John'");
     * // result4 = false
     *
     * boolean result5 = SqlParser.isSelectQuery("INSERT INTO users VALUES (1, 'John')");
     * // result5 = false
     * }</pre>
     *
     * @param sql the SQL statement to check; may be empty or {@code null}
     * @return {@code true} if the SQL is a SELECT query, {@code false} otherwise
     * @see #isInsertQuery(String)
     * @see #isUpdateQuery(String)
     * @see #isDeleteQuery(String)
     * @see #isInsertOrReplaceQuery(String)
     * @see #isSyntacticallyReadQuery(String)
     * @see #isReadOrInsertQuery(String)
     */
    public static boolean isSelectQuery(final String sql) {
        return hasLeadingKeywords(sql, SELECT_VERB);
    }

    /**
     * Lexically classifies whether the given SQL text consists only of accepted SELECT-shaped
     * statements. This is an advisory syntax classifier, not proof that execution is read-only.
     * <p>
     * A statement is accepted only if its leading keyword is {@code SELECT}
     * (see {@link #isSelectQuery(String)}) <i>and</i> it contains no top-level mutation or DDL keyword
     * ({@code INSERT}, {@code UPDATE}, {@code DELETE}, {@code MERGE}, {@code UPSERT}, {@code REPLACE}, {@code TRUNCATE},
     * {@code CREATE}, {@code ALTER} or {@code DROP}), no data-change statement nested in parentheses (a DB2/H2
     * delta table such as {@code SELECT * FROM FINAL TABLE (INSERT ...)} or {@code ... FROM OLD TABLE (DELETE ...)},
     * or SQL Server composable DML such as {@code ... FROM (DELETE ... OUTPUT ...) AS d}, all of which execute the
     * nested statement), no CockroachDB statement source in square brackets (a bracketed {@code INSERT}, {@code UPDATE},
     * {@code DELETE} or {@code UPSERT} with {@code RETURNING}, such as {@code ... FROM [DELETE ... RETURNING *]},
     * a bracketed {@code WITH} list followed by or holding a data-change verb, or a bracketed {@code EXPLAIN} of one (which
     * {@code EXPLAIN ANALYZE} executes), or a bracketed row-returning statement of another kind, such as
     * {@code [CALL p(1)]}, {@code [EXPORT INTO CSV '...' FROM TABLE t]}, {@code [BACKUP INTO '...']},
     * {@code [RESTORE ... FROM ...]}, {@code [IMPORT INTO ...]}, {@code [ALTER TABLE t SPLIT AT ...]} or
     * {@code [PAUSE JOBS ...]}, recognized by its first word together with the words of that statement right after it
     * ({@code CALL name(}, {@code EXPORT INTO}, ...) so that bracketed names and tags such as {@code [Export Date]},
     * {@code [Export To Excel]} or {@code [Call Time]} stay accepted; a bracketed upsert without
     * {@code RETURNING} yields no rows and is not rejected here), no procedure
     * invocation ({@code CALL}, JDBC
     * {@code {call ...}} / {@code {? = call ...}}, {@code EXEC} or {@code EXECUTE}), and no standalone
     * {@code SELECT ... INTO ...} clause. The {@code INTO} check is limited to the SELECT list
     * before that SELECT's {@code FROM}; table names after {@code FROM} and qualified identifiers
     * such as {@code t.into} do not count as {@code SELECT ... INTO}. A target with omitted name
     * parts ({@code SELECT a INTO .t}, {@code SELECT a INTO ..t} or {@code SELECT a INTO .dbo.t}) still counts. MySQL's file-writing
     * {@code INTO OUTFILE} / {@code INTO DUMPFILE} are rejected wherever they appear, including
     * in the trailing position after {@code FROM}. Keyword matching ignores
     * occurrences inside quoted string literals, quoted identifiers, SQL comments, named parameters
     * ({@code :name} or {@code #{name}}), and larger identifier tokens, so a SELECT that merely returns
     * the literal text {@code 'DELETE'} or a column named {@code into$} is still accepted, whereas a data-changing CTE such as
     * {@code WITH t AS (...) DELETE ...} is not. The one exception is the bracketed statement source, which no lexical
     * reading below models exactly and which is therefore matched in the raw text, so even a literal such as
     * {@code '[delete x returning y]'} is rejected. For {@code ;}-separated multi-statement SQL, a later statement is
     * permitted only when it also resolves to a {@code SELECT}; a later statement with any other
     * leading verb (including an unrecognized or vendor-specific command) is rejected. This includes later
     * statements that start with a {@code WITH} clause or leading parentheses. Under the
     * built-in configuration, statements chained without a semicolon (as SQL Server batches allow) are
     * not split and are scanned as part of the preceding statement; a {@link Tokenizer} whose
     * configuration enables {@linkplain TokenizerConfig.Builder#withSemicolonlessBatches(boolean)
     * semicolon-less batches} splits them at their statement verbs. A {@code #} that the temp-table
     * heuristic cannot anchor is a MySQL line comment, except that one followed by a {@code ;} later on its line
     * ({@code #name}, {@code ##name} or a lone {@code #}) is rejected outright, because SQL Server reads that
     * {@code #} as a name and would execute what follows that semicolon; with semicolon-less batches enabled an
     * identifier-shaped {@code #name} is read as a temp table instead, so the rest of its line is scanned as SQL. The
     * mutation-keyword scan matches only statement-start positions and data-change verbs directly after a
     * {@code (}. There a verb followed by {@code ,}, {@code )}, an ordinary qualifying {@code .}, an operator, a {@code ::} cast or one of
     * {@code IS}, {@code IN}, {@code NOT}, {@code LIKE}, {@code BETWEEN}, {@code AND}, {@code OR} and {@code AS} is a
     * column name, {@code INSERT(...)}, {@code REPLACE(...)} and {@code merge(...)} are functions, and every verb but
     * {@code DELETE} counts only together with a word it cannot run without before its parenthesis closes
     * ({@code SET} for {@code UPDATE}; {@code INTO} or {@code USING} for {@code MERGE}; {@code INTO} for {@code UPSERT};
     * {@code INTO}, {@code SET} or a row source such as {@code VALUES} or {@code SELECT} for {@code INSERT} and
     * {@code REPLACE}). So the {@code REPLACE(...)}/{@code TRUNCATE(...)} SQL <i>functions</i>, a column named
     * {@code merge} in {@code (merge IS NULL)} and SQL Server's {@code OPTION (MERGE JOIN)} do not affect the
     * classification, while text such as {@code (delete later)} that some reading exposes from a comment or literal
     * still rejects (H2 runs {@code DELETE t}). The complete SQL is checked under every combination of these lexical
     * readings: backslash-escaped and doubled-quote-only string rules, varied independently for
     * {@code '}, {@code "} and {@code `} quotes (a PostgreSQL {@code E'...'} string and a CockroachDB
     * {@code b'...'} byte string are each read, independently, both as always escaping and as a plain string), SQL
     * Server bracket identifiers and PostgreSQL array brackets, PostgreSQL dollar quoting on and off, and standard and
     * MySQL {@code --} line-comment
     * rules. Because dollar quoting is also read as off (MySQL and SQL Server read {@code $} as a name character), a
     * {@code ;} inside a dollar-quoted literal ends the statement in that reading, and the text after it must then
     * itself be an accepted statement: {@code SELECT $$;$$ FROM t} is rejected (fail closed). Hash
     * comments and hash-prefixed operators follow the active tokenizer configuration. In addition, the SQL is
     * read, only to reject it, as these dialects read it: as MySQL/MariaDB, with every {@code #} (except a MyBatis
     * {@code #{...}} marker) starting a line comment, with {@code #} and {@code --} comments ending only at
     * {@code \n}, and with the statements before an unterminated quote or comment still executing; as H2, with
     * {@code //} line comments, nesting block comments and only {@code $$...$$} dollar quotes, and with
     * {@code [...]} read both as punctuation and (MSSQLServer mode) as a quoted name; as SQLite, with every
     * {@code --} comment ending only at {@code \n}, an unterminated {@code /*} commenting out the rest of the text,
     * {@code #name} as a parameter rather than a comment, a parameter's Tcl-style {@code (...)} suffix
     * ({@code :a(...)}, {@code @a(...)}) swallowing everything up to its {@code )}, a parameter that starts a
     * statement being a syntax error, and the statements before a
     * lexing error still executing; as Oracle, when the text contains an alternative-quoted literal such as
     * {@code q'[...]'}, with that literal (which may contain {@code '}) read as one; and as SQL Server, with no
     * {@code #} comments at all, so {@code #name} and a lone {@code #} are names and the rest of their line is SQL
     * (a leading {@code #} is still read as a MySQL comment by default, even when it could name a temporary
     * procedure. A potential T-SQL label such as {@code #x:}, {@code #x :}, {@code #:} or {@code # :} exposes the following statement.
     * A MySQL comment line such as {@code #TODO: delete later} that opens a statement is therefore rejected, while
     * {@code # TODO: delete later}, with a space after the {@code #}, stays a comment). For the same reason a
     * {@code #} glued to the leading verb is rejected: SQL Server reads {@code SELECT#note} as one name, so
     * {@code SELECT#note\n a FROM t} is rejected while {@code SELECT #note\n a FROM t} is accepted. The SQL is also
     * read as PostgreSQL, CockroachDB and Redshift read it, where {@code #} is an operator, never a comment, in every
     * quote combination above (so a {@code #} that the other readings take for a comment cannot hide a dollar-quoted or
     * {@code E'...'} literal, as in {@code SELECT 1 # length($a$'$a$) AS a INTO t}), and, when the text contains both
     * a {@code --} and a carriage return, as CockroachDB reads it, with every {@code --} comment ending only at
     * {@code \n}, nesting block comments and {@code #} an operator, again in every quote combination above.
     * Outside the H2, MySQL, SQLite and Oracle readings, a block comment containing a nested {@code /*} is
     * rejected, because its extent differs between dialects; such text is also read, only to reject it, in every quote
     * and comment combination above with nesting block comments (PostgreSQL, SQL Server). The H2 reading runs whenever
     * the text contains {@code //}, {@code $$} or such a nested comment. Every lexically valid interpretation must have the
     * accepted shape, so an ambiguous quote or comment cannot hide a mutation clause. MySQL/MariaDB executable
     * comments are rejected because their apparent comment body may run.
     * </p>
     *
     * <p>A {@code true} result does not account for side effects in functions, sequences, triggers,
     * vendor extensions, or locking clauses such as {@code SELECT ... FOR UPDATE}. Do not use this
     * method for authorization or as a read-only enforcement boundary; use restricted database
     * credentials and read-only transaction/connection settings for that purpose.</p>
     *
     * <p><b>Comparison with related methods:</b> see the
     * <a href="#query-classification">query-classification table</a> in the class documentation for how
     * this predicate relates to the other {@code is...Query} methods.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlParser.isSyntacticallyReadQuery("SELECT id FROM users");                // true
     * SqlParser.isSyntacticallyReadQuery("SELECT id INTO archive FROM users");   // false
     * }</pre>
     *
     * @param sql the SQL statement to check; may be empty or {@code null}
     * @return {@code true} if the SQL text has an accepted SELECT-only shape, {@code false} otherwise
     * @see #isSelectQuery(String)
     * @see #isInsertQuery(String)
     * @see #isUpdateQuery(String)
     * @see #isDeleteQuery(String)
     * @see #isInsertOrReplaceQuery(String)
     * @see #isReadOrInsertQuery(String)
     */
    public static boolean isSyntacticallyReadQuery(final String sql) {
        return isSyntacticallyReadQuery(sql, DEFAULT_TOKENIZER_CONFIG);
    }

    private static boolean isSyntacticallyReadQuery(final String sql, final TokenizerConfig tokenizerConfig) {
        if (Strings.isEmpty(sql)) {
            return false;
        }

        return isAcceptedQueryUnderEveryLexicalMode(sql, tokenizerConfig, false);
    }

    /**
     * Legacy alias for {@link #isSyntacticallyReadQuery(String)}.
     *
     * @param sql the SQL statement to classify; may be empty or {@code null}
     * @return the lexical SELECT-only classification
     * @deprecated The name overstates what lexical SQL inspection can prove. Use
     *             {@link #isSyntacticallyReadQuery(String)} and enforce actual read-only behavior
     *             with database privileges and transaction settings.
     */
    @Deprecated
    public static boolean isReadOnlyQuery(final String sql) {
        return isSyntacticallyReadQuery(sql);
    }

    /**
     * Checks if the given SQL statement is an INSERT query.
     * <p>
     * This method performs a case-insensitive check on the leading SQL keyword (after skipping
     * any leading whitespace, line comments {@code --}/{@code #} and block comments
     * {@code /}{@code * ... *}{@code /}). Any leading parentheses are skipped as well. For
     * statements that start with a {@code WITH} (CTE) clause, the keyword that follows the CTE
     * definitions is examined instead. If leading comments, parentheses or a {@code WITH} clause read
     * differently under the supported quoting (including Oracle q/nq), nested block and line comment rules, so that lexically valid readings
     * find different leading keywords, {@code false} is returned.
     * </p>
     *
     * <p><b>Comparison with related methods:</b> see the
     * <a href="#query-classification">query-classification table</a> in the class documentation for how
     * this predicate relates to the other {@code is...Query} methods.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Valid INSERT queries
     * boolean result1 = SqlParser.isInsertQuery("INSERT INTO users VALUES (1, 'John')");
     * // result1 = true
     *
     * boolean result2 = SqlParser.isInsertQuery("insert into products (name, price) values ('Widget', 9.99)");
     * // result2 = true
     *
     * boolean result3 = SqlParser.isInsertQuery("  INSERT INTO orders (order_id) VALUES (100)");
     * // result3 = true
     *
     * // Non-INSERT queries
     * boolean result4 = SqlParser.isInsertQuery("UPDATE users SET name = 'John'");
     * // result4 = false
     *
     * boolean result5 = SqlParser.isInsertQuery("SELECT * FROM users");
     * // result5 = false
     * }</pre>
     *
     * @param sql the SQL statement to check; may be empty or {@code null}
     * @return {@code true} if the SQL is an INSERT query, {@code false} otherwise
     * @see #isSelectQuery(String)
     * @see #isUpdateQuery(String)
     * @see #isDeleteQuery(String)
     * @see #isInsertOrReplaceQuery(String)
     * @see #isSyntacticallyReadQuery(String)
     * @see #isReadOrInsertQuery(String)
     */
    public static boolean isInsertQuery(final String sql) {
        return hasLeadingKeywords(sql, INSERT_VERB);
    }

    /**
     * Checks if the given SQL statement is an UPDATE query.
     * <p>
     * This method performs a case-insensitive check on the leading SQL keyword (after skipping
     * any leading whitespace, line comments {@code --}/{@code #} and block comments
     * {@code /}{@code * ... *}{@code /}). Any leading parentheses are skipped as well. For
     * statements that start with a {@code WITH} (CTE) clause, the keyword that follows the CTE
     * definitions is examined instead. If leading comments, parentheses or a {@code WITH} clause read
     * differently under the supported quoting (including Oracle q/nq), nested block and line comment rules, so that lexically valid readings
     * find different leading keywords, {@code false} is returned.
     * </p>
     *
     * <p><b>Comparison with related methods:</b> see the
     * <a href="#query-classification">query-classification table</a> in the class documentation for how
     * this predicate relates to the other {@code is...Query} methods.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Valid UPDATE queries
     * boolean result1 = SqlParser.isUpdateQuery("UPDATE users SET name = 'John'");
     * // result1 = true
     *
     * boolean result2 = SqlParser.isUpdateQuery("update products set price = 9.99 where id = 1");
     * // result2 = true
     *
     * // Non-UPDATE queries
     * boolean result3 = SqlParser.isUpdateQuery("SELECT * FROM users");
     * // result3 = false
     *
     * boolean result4 = SqlParser.isUpdateQuery("DELETE FROM users WHERE id = 1");
     * // result4 = false
     * }</pre>
     *
     * @param sql the SQL statement to check; may be empty or {@code null}
     * @return {@code true} if the SQL is an UPDATE query, {@code false} otherwise
     * @see #isSelectQuery(String)
     * @see #isInsertQuery(String)
     * @see #isDeleteQuery(String)
     * @see #isInsertOrReplaceQuery(String)
     * @see #isSyntacticallyReadQuery(String)
     * @see #isReadOrInsertQuery(String)
     */
    public static boolean isUpdateQuery(final String sql) {
        return hasLeadingKeywords(sql, UPDATE_VERB);
    }

    /**
     * Checks if the given SQL statement is a DELETE query.
     * <p>
     * This method performs a case-insensitive check on the leading SQL keyword (after skipping
     * any leading whitespace, line comments {@code --}/{@code #} and block comments
     * {@code /}{@code * ... *}{@code /}). Any leading parentheses are skipped as well. For
     * statements that start with a {@code WITH} (CTE) clause, the keyword that follows the CTE
     * definitions is examined instead. If leading comments, parentheses or a {@code WITH} clause read
     * differently under the supported quoting (including Oracle q/nq), nested block and line comment rules, so that lexically valid readings
     * find different leading keywords, {@code false} is returned.
     * </p>
     *
     * <p><b>Comparison with related methods:</b> see the
     * <a href="#query-classification">query-classification table</a> in the class documentation for how
     * this predicate relates to the other {@code is...Query} methods.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Valid DELETE queries
     * boolean result1 = SqlParser.isDeleteQuery("DELETE FROM users WHERE id = 1");
     * // result1 = true
     *
     * boolean result2 = SqlParser.isDeleteQuery("delete from products where price < 1");
     * // result2 = true
     *
     * // Non-DELETE queries
     * boolean result3 = SqlParser.isDeleteQuery("SELECT * FROM users");
     * // result3 = false
     *
     * boolean result4 = SqlParser.isDeleteQuery("UPDATE users SET name = 'John'");
     * // result4 = false
     * }</pre>
     *
     * @param sql the SQL statement to check; may be empty or {@code null}
     * @return {@code true} if the SQL is a DELETE query, {@code false} otherwise
     * @see #isSelectQuery(String)
     * @see #isInsertQuery(String)
     * @see #isUpdateQuery(String)
     * @see #isInsertOrReplaceQuery(String)
     * @see #isSyntacticallyReadQuery(String)
     * @see #isReadOrInsertQuery(String)
     */
    public static boolean isDeleteQuery(final String sql) {
        return hasLeadingKeywords(sql, DELETE_VERB);
    }

    /**
     * Checks whether the given SQL statement begins with an {@code INSERT OR REPLACE} clause
     * (the SQLite upsert form that overwrites an existing row when a uniqueness constraint is
     * violated).
     * <p>
     * Only the leading keywords are examined, after skipping any leading whitespace, line comments
     * ({@code --}/{@code #}), block comments ({@code /}{@code * ... *}{@code /}), any leading
     * parentheses and any leading {@code WITH} clause; the three keywords {@code INSERT}, {@code OR}
     * and {@code REPLACE} must appear consecutively (case-insensitively, separated only by whitespace
     * or comments) in that order at the start of the actual statement. A plain
     * {@code INSERT}, a MySQL / SQLite standalone {@code REPLACE} (as in {@code REPLACE INTO}),
     * or any other leading keyword returns {@code false}. Like {@link #isInsertQuery(String)}, the leading
     * keywords are resolved under the same quotation (including Oracle q/nq), line-comment and nested-comment rules, and all of
     * them must agree, so a quote that one convention closes and another does not (which moves where the
     * actual statement starts) makes the result {@code false}.
     * </p>
     *
     * <p><b>Comparison with related methods:</b> see the
     * <a href="#query-classification">query-classification table</a> in the class documentation for how
     * this predicate relates to the other {@code is...Query} methods.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * boolean result1 = SqlParser.isInsertOrReplaceQuery("INSERT OR REPLACE INTO t (id) VALUES (1)");
     * // result1 = true
     *
     * boolean result2 = SqlParser.isInsertOrReplaceQuery("INSERT INTO t (id) VALUES (1)");
     * // result2 = false
     * }</pre>
     *
     * @param sql the SQL statement to check; may be empty or {@code null}
     * @return {@code true} if the SQL begins with {@code INSERT OR REPLACE}, {@code false} otherwise
     * @see #isSelectQuery(String)
     * @see #isInsertQuery(String)
     * @see #isUpdateQuery(String)
     * @see #isDeleteQuery(String)
     * @see #isSyntacticallyReadQuery(String)
     * @see #isReadOrInsertQuery(String)
     */
    public static boolean isInsertOrReplaceQuery(final String sql) {
        return hasLeadingKeywords(sql, INSERT_OR_REPLACE);
    }

    /**
     * Lexically classifies whether the given SQL text consists only of SELECT-shaped statements or
     * plain INSERT-shaped statements without a recognized overwrite/upsert clause.
     * This is an advisory syntax classifier: functions and triggers can still mutate data, so a
     * {@code true} result is not a security or read-only guarantee.
     * <p>
     * A statement qualifies as read-or-insert only if its leading keyword is {@code SELECT} or
     * {@code INSERT} <i>and</i> it contains none of the following (matching outside of quoted string
     * literals and SQL comments):
     * </p>
     * <ul>
     *   <li>a top-level {@code UPDATE}, {@code DELETE}, {@code MERGE}, {@code UPSERT}, {@code REPLACE}, {@code TRUNCATE},
     *       {@code CREATE}, {@code ALTER} or {@code DROP} keyword (matched only at statement-start
     *       positions, so e.g. {@code SELECT ... FOR UPDATE} is still accepted);</li>
     *   <li>an {@code UPDATE}, {@code DELETE}, {@code MERGE}, {@code UPSERT} or {@code REPLACE} statement nested in
     *       parentheses, which DB2/H2 delta tables ({@code SELECT * FROM OLD TABLE (DELETE ...)}) and SQL Server
     *       composable DML ({@code INSERT INTO x SELECT a FROM (DELETE ... OUTPUT ...) AS d}) execute; a nested
     *       {@code INSERT} ({@code FROM FINAL TABLE (INSERT ...)}) is accepted like a top-level one;</li>
     *   <li>a CockroachDB statement source in square brackets: a bracketed {@code UPDATE}, {@code DELETE} or
     *       {@code UPSERT} with {@code RETURNING} ({@code SELECT * FROM [DELETE ... RETURNING *]}), a bracketed
     *       {@code WITH} or {@code EXPLAIN} with a data-change verb other than {@code INSERT}, a bracketed {@code INSERT}
     *       with an {@code UPDATE} word (an upsert), or a bracketed row-returning statement of another kind
     *       ({@code [CALL p(1)]}, {@code [EXPORT INTO ...]}, {@code [BACKUP INTO ...]}, {@code [RESTORE ... FROM ...]},
     *       {@code [IMPORT INTO ...]}, {@code [ALTER TABLE t SPLIT AT ...]}, {@code [PAUSE JOBS ...]}), recognized by its
     *       first word together with the words of that statement right after it ({@code CALL name(},
     *       {@code EXPORT INTO}, ...), so that bracketed names and tags such as {@code [Export Date]} or
     *       {@code [Export To Excel]} stay accepted;
     *       no lexical reading models CockroachDB exactly, so these are matched in the raw text, even inside a
     *       literal or comment;</li>
     *   <li>a procedure invocation introduced by {@code CALL}, JDBC {@code {call ...}} /
     *       {@code {? = call ...}}, {@code EXEC} or {@code EXECUTE}; or</li>
     *   <li>an upsert clause that can modify existing rows, namely {@code INSERT OR REPLACE},
     *       {@code ON DUPLICATE KEY UPDATE} (MySQL) or {@code ON CONFLICT ... DO UPDATE}
     *       (PostgreSQL/SQLite). These clauses are recognized outside quoted literals,
     *       quoted identifiers and comments; or</li>
     *   <li>a table-creating or table-overwriting clause, namely a standalone
     *       {@code SELECT ... INTO ...} (a {@code SELECT} whose select list contains the
     *       {@code INTO} keyword), an {@code INSERT OVERWRITE} (Hive), or a Databricks/Delta Lake selective overwrite
     *       {@code INSERT INTO t REPLACE WHERE ...} / {@code REPLACE USING (...)} / {@code REPLACE ON ...} (any
     *       {@code REPLACE} directly followed by {@code WHERE}, {@code USING} or {@code ON} after an {@code INSERT} in
     *       the same statement, so an alias named {@code replace} there is rejected too); or</li>
     *   <li>MySQL's file-writing {@code INTO OUTFILE} / {@code INTO DUMPFILE}, wherever it appears
     *       (an {@code INTO} directly after {@code INSERT} is a table-name slot and does not count).</li>
     * </ul>
     * <p>
     * A plain {@code INSERT}, and an {@code INSERT ... ON CONFLICT ... DO NOTHING}, are therefore
     * accepted because their SQL text contains no recognized overwrite clause. Clause and keyword scans use token
     * boundaries, so identifiers such as {@code into$}, qualified names such as {@code t.into},
     * {@code update_time}, named parameters ({@code :name} or {@code #{name}}), and bracket/quoted
     * identifiers named like keywords are ignored. A {@code null} or empty statement does not lead
     * with {@code SELECT} or {@code INSERT}, so it
     * returns {@code false}. For {@code ;}-separated multi-statement SQL, a later top-level {@code UPDATE},
     * {@code DELETE}, {@code MERGE}, {@code REPLACE}, {@code TRUNCATE}, {@code CREATE}, {@code DROP},
     * {@code ALTER}, {@code CALL}, JDBC {@code {call ...}} / {@code {? = call ...}}, {@code EXEC} or
     * {@code EXECUTE} statement makes this method return {@code false}. More generally, every
     * top-level statement must resolve to either {@code SELECT} or {@code INSERT}; an unrecognized
     * or vendor-specific command is rejected rather than assumed to be safe. Under the built-in
     * configuration, statements chained without a semicolon (as SQL Server batches allow) are not split
     * and are scanned as part of the preceding statement; {@link Tokenizer#isReadOrInsertQuery(String)}
     * with a configuration that enables {@linkplain TokenizerConfig.Builder#withSemicolonlessBatches(boolean)
     * semicolon-less batches} splits them at their statement verbs. A {@code #} that the temp-table heuristic
     * cannot anchor is a MySQL line comment, but if a {@code ;} follows it later on its line ({@code #name},
     * {@code ##name} or a lone {@code #}) the statement is rejected outright, because SQL Server reads that
     * {@code #} as a name and would execute what follows that semicolon; with semicolon-less batches enabled an
     * identifier-shaped {@code #name} is read as a temp table and the rest of its line is scanned as SQL.
     * A procedure invocation that feeds the {@code INSERT} itself
     * ({@code INSERT INTO t EXEC p}) is rejected as well; {@code exec}/{@code execute} in the target
     * table, {@code AS} alias or parenthesized target-column list are identifiers, not procedure calls.
     * The scan stops at the {@code SELECT},
     * {@code VALUES} or {@code DEFAULT} that settles the statement's source, so {@code exec} and
     * {@code execute} remain usable as ordinary column names after it. Procedure calls are
     * conservatively rejected because their effects cannot be determined from the SQL text; the keyword scan matches
     * only statement-start positions and data-change verbs directly after a {@code (}, with the same column-name,
     * function and companion-word rules as {@link #isSyntacticallyReadQuery(String)} (so {@code (merge IS NULL)} and
     * {@code OPTION (MERGE JOIN)} do not count), so the
     * {@code REPLACE(...)}/{@code TRUNCATE(...)} SQL <i>functions</i> do not affect the classification. The complete SQL
     * is checked under every
     * combination of these lexical readings: backslash-escaped and doubled-quote-only string rules, varied
     * independently for {@code '}, {@code "} and {@code `} quotes (a PostgreSQL {@code E'...'} string and a
     * CockroachDB {@code b'...'} byte string are each read, independently, both as always escaping and as a plain
     * string), SQL Server bracket identifiers and PostgreSQL array brackets, PostgreSQL dollar quoting on and off (so, as for
     * {@link #isSyntacticallyReadQuery(String)}, a {@code ;} inside a dollar-quoted literal splits the text in one
     * reading), and standard and MySQL {@code --} line-comment
     * rules. Hash comments and hash-prefixed operators follow the active tokenizer configuration. In
     * addition, the SQL is read, only to reject it, as these dialects read it: as MySQL/MariaDB, with every
     * {@code #} (except a MyBatis {@code #{...}} marker) starting a line comment, with {@code #} and {@code --}
     * comments ending only at {@code \n}, and with the statements before an unterminated quote or comment still
     * executing; as H2, with {@code //} line comments, nesting block comments and only {@code $$...$$} dollar
     * quotes, and with {@code [...]} read both as punctuation and (MSSQLServer mode) as a quoted name; as SQLite,
     * with every {@code --} comment ending only at {@code \n}, an unterminated {@code /*} commenting out the rest
     * of the text, {@code #name} as a parameter rather than a comment, a parameter's Tcl-style {@code (...)} suffix
     * ({@code :a(...)}, {@code @a(...)}) swallowing everything up to its {@code )}, a parameter that starts a
     * statement being a syntax error, and the statements before a
     * lexing error still executing; as Oracle, when the text contains an alternative-quoted literal such as
     * {@code q'[...]'}, with that literal (which may contain {@code '}) read as one; and as SQL Server, with no
     * {@code #} comments at all, so {@code #name} and a lone {@code #} are names and the rest of their line is SQL
     * (a leading {@code #} is still read as a MySQL comment by default, even when it could name a temporary
     * procedure. A potential T-SQL label such as {@code #x:}, {@code #x :}, {@code #:} or {@code # :} exposes the following statement.
     * A MySQL comment line such as {@code #TODO: delete later} that opens a statement is therefore rejected, while
     * {@code # TODO: delete later}, with a space after the {@code #}, stays a comment). For the same reason a
     * {@code #} glued to the leading verb is rejected: SQL Server reads {@code SELECT#note} as one name, so
     * {@code SELECT#note\n a FROM t} is rejected while {@code SELECT #note\n a FROM t} is accepted. The SQL is also
     * read as PostgreSQL, CockroachDB and Redshift read it, where {@code #} is an operator, never a comment, in every
     * quote combination above, and, when the text contains both a {@code --} and a carriage return, as CockroachDB
     * reads it, with every {@code --} comment ending only at {@code \n}, nesting block comments and {@code #} an
     * operator, again in every quote combination above.
     * Outside the H2, MySQL, SQLite and Oracle readings, a block comment containing a nested {@code /*} is
     * rejected, because its extent differs between dialects; such text is also read, only to reject it, in every quote
     * and comment combination above with nesting block comments (PostgreSQL, SQL Server). The H2 reading runs whenever
     * the text contains {@code //}, {@code $$} or such a nested comment. Every lexically valid interpretation must have
     * the accepted shape, so an ambiguous quote or
     * comment cannot hide an upsert or overwrite clause. MySQL/MariaDB executable comments are rejected because
     * their apparent comment body may run.
     * </p>
     *
     * <p><b>Comparison with related methods:</b> see the
     * <a href="#query-classification">query-classification table</a> in the class documentation for how
     * this predicate relates to the other {@code is...Query} methods.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlParser.isReadOrInsertQuery("INSERT INTO archive SELECT id FROM users");   // true
     * SqlParser.isReadOrInsertQuery("UPDATE archive SET id = 1");                  // false
     * }</pre>
     *
     * @param sql the SQL statement to check; may be empty or {@code null}
     * @return {@code true} for an accepted SELECT/plain-INSERT lexical shape; {@code false} otherwise,
     *         including for a {@code null} or empty statement
     * @see #isSelectQuery(String)
     * @see #isInsertQuery(String)
     * @see #isUpdateQuery(String)
     * @see #isDeleteQuery(String)
     * @see #isInsertOrReplaceQuery(String)
     * @see #isSyntacticallyReadQuery(String)
     */
    public static boolean isReadOrInsertQuery(final String sql) {
        return isReadOrInsertQuery(sql, DEFAULT_TOKENIZER_CONFIG);
    }

    private static boolean isReadOrInsertQuery(final String sql, final TokenizerConfig tokenizerConfig) {
        if (Strings.isEmpty(sql)) {
            return false;
        }

        return isAcceptedQueryUnderEveryLexicalMode(sql, tokenizerConfig, true);
    }

    /**
     * Applies the statement-shape classification under every lexically complete combination of supported quote
     * (per quote character, {@code E'...'}, {@code b'...'}, bracket and dollar-quote) and {@code --} line-comment conventions.
     * These choices are independent: MySQL with {@code NO_BACKSLASH_ESCAPES}, for example, combines
     * doubled-quote-only strings with MySQL's whitespace requirement after {@code --}. These dialect readings are
     * then classified, each only as a veto: MySQL/MariaDB ({@code #} comments, {@code #}/{@code --} comments
     * ending only at {@code \n}, statements before a lexing error still running), H2 ({@code //} comments,
     * nesting block comments, {@code $$} quotes; brackets as punctuation and as quoted names), SQLite
     * ({@code --} comments ending only at {@code \n}, unterminated block comments running to the end, no {@code #}
     * comments, Tcl-style {@code :a(...)} parameters, a statement-leading parameter being a lexing error, statements before a
     * lexing error still running), Oracle ({@code q'[...]'} literals; only when the text contains one) and SQL Server
     * ({@code #} never a comment), and, in every default quote mode once more: PostgreSQL ({@code #} an operator, never a
     * comment; when the text contains a {@code #} and a backslash, dollar, {@code E'...'} or {@code b'...'} quote axis), CockroachDB
     * ({@code --} comments ending only at {@code \n}, nesting block comments, {@code #} an operator; when the text contains
     * a {@code --} and a {@code \r}) and, when a block comment contains a nested {@code /*}, nesting block comments
     * (PostgreSQL, SQL Server). CockroachDB's bracketed statement sources are checked first,
     * on the raw text (see
     * {@link #containsBracketedDataChangeStatement}).
     */
    private static boolean isAcceptedQueryUnderEveryLexicalMode(final String sql, final TokenizerConfig tokenizerConfig, final boolean allowInsert) {
        // The leading unquoted verb is invariant across quote/comment modes. Resolve it once,
        // but keep validating the tail under every applicable mode before accepting a statement.
        int first = 0;
        boolean knownAllowedLeadingVerb = false;
        while (first < sql.length() && Character.isWhitespace(sql.charAt(first))) {
            first++;
        }
        if (first < sql.length() && Character.isLetter(sql.charAt(first))) {
            final int end = identifierEnd(sql, first);
            final boolean allowedLeadingVerb = isAllowedLeadingVerb(sql, first, end, allowInsert);
            if (!allowedLeadingVerb && !(isLeadingVerbBoundary(sql, end) && matchesAsciiKeyword(sql, first, end, "WITH"))) {
                return false;
            }
            // "SELECT#x" is already rejected by isLeadingVerbBoundary above, while "SELECT#{...}" passes it and
            // must still be checked per reading because READING_TSQL_HASH rewrites '#' to '_' when the marker is
            // multiline or non-plain. An '@' does not need this: SQL Server ends a keyword at '@' ("SELECT@@VERSION", "SELECT@x").
            knownAllowedLeadingVerb = allowedLeadingVerb && (end == sql.length() || sql.charAt(end) != '#');
        }
        boolean hasValidMode = false;
        // '#' classification on the raw text does not depend on the quote/comment mode. Reuse
        // its memo while masking and for unchanged text; an actual masked copy gets its own.
        final HashScanMemo memo = hashScanMemo(sql);
        final boolean hasHash = sql.indexOf('#') >= 0;
        final boolean hasDashDash = sql.indexOf("--") >= 0;
        // CRLF ("\r\n") ends "--" comments identically across every dialect; only a lone '\r' differs.
        final boolean hasLoneCrWithDash = hasDashDash && QueryUtil.hasLoneCarriageReturn(sql, sql.length());

        if (sql.indexOf('[') >= 0 && containsBracketedDataChangeStatement(sql, allowInsert, hasLoneCrWithDash)) {
            return false;
        }

        // Without a backslash or dash pair, that lexical choice cannot change the input.
        // Keep both independent axes when present (including NO_BACKSLASH_ESCAPES + MySQL comments).
        final int quoteAxes = lexicalAxes(sql);
        final boolean ambiguousBrackets = (quoteAxes & BRACKET_PUNCT_AXIS) != 0;
        final int commentModes = hasDashDash ? 2 : 1;
        boolean hasInvalidMode = false;
        // The latest text accepted per comment policy, and the earlier ones (a handful at most: one per mode). The common
        // single-text case allocates no set.
        String acceptedMysqlMask = null;
        String acceptedStandardMask = null;
        Set<String> earlierAcceptedMysqlMasks = null;
        Set<String> earlierAcceptedStandardMasks = null;
        boolean[] bracketsClosedOut = null;
        for (int noEscapeQuotes = 0;; noEscapeQuotes = (noEscapeQuotes - quoteAxes) & quoteAxes) {
            if (!isSkippedLexicalMode(noEscapeQuotes, quoteAxes)) {
                for (int commentMode = 0; commentMode < commentModes; commentMode++) {
                    final boolean mysqlCommentRules = commentMode == 0;
                    final boolean checkBracketsClosed = !hasValidMode && (noEscapeQuotes & BRACKET_PUNCT_AXIS) != 0;
                    if (checkBracketsClosed && bracketsClosedOut == null) {
                        bracketsClosedOut = new boolean[1];
                    }
                    final String maskedSql = maskQuotedRegionsForClassification(sql, tokenizerConfig, noEscapeQuotes, mysqlCommentRules, memo, READING_DEFAULT,
                            checkBracketsClosed ? bracketsClosedOut : null);

                    if (maskedSql == null) {
                        hasInvalidMode = true;
                        continue;
                    }

                    // Under BRACKET_PUNCT_AXIS, still run veto checks on maskedSql, but only mark the mode lexically
                    // valid when no '[' remains unclosed so unterminated bracket identifiers ("SELECT [unfinished")
                    // stay rejected while SQLite-style "[a]]" (where '[' closes at the first ']') remains accepted.
                    if (!checkBracketsClosed || bracketsClosedOut[0]) {
                        hasValidMode = true;
                    }
                    final HashScanMemo maskedMemo = maskedSql == sql ? memo : hashScanMemo(maskedSql);

                    // Masking classified each '#' on the raw text, where every "--" pair still reads as a line
                    // comment; the scanners below classify it on the masked text, where MySQL-mode masking broke
                    // non-comment "--" pairs (e.g. "--@from #t"). If that changes a '#' from comment to identifier,
                    // unmasked quotes on its line become visible and can hide a later statement: fail closed.
                    // Parameter masking can also expose a dollar-quote opener (":x$tag$"), even without '#'.
                    if (maskedSql != sql && !maskedSql
                            .equals(maskQuotedRegionsForClassification(maskedSql, tokenizerConfig, noEscapeQuotes, mysqlCommentRules, maskedMemo, false))) {
                        return false;
                    }

                    // Different modes may produce the same text, for example when their distinguishing characters
                    // occur inside a comment. Keep every mask and stability check, but classify each distinct text only
                    // once per comment policy. All other inputs are fixed here, so an accepted text stays accepted. Only
                    // remembering the latest one re-classified masks that alternate between modes (A, B, A, B, ...: a
                    // backslash-escaped quote plus unrelated quoted identifiers or "--"), up to once per mode.
                    final String latestAcceptedMask = mysqlCommentRules ? acceptedMysqlMask : acceptedStandardMask;
                    final Set<String> earlierAcceptedMasks = mysqlCommentRules ? earlierAcceptedMysqlMasks : earlierAcceptedStandardMasks;

                    if (maskedSql.equals(latestAcceptedMask) || earlierAcceptedMasks != null && earlierAcceptedMasks.contains(maskedSql)) {
                        continue;
                    }

                    if (!isAcceptedMaskedQuery(maskedSql, tokenizerConfig, allowInsert, mysqlCommentRules, maskedMemo, knownAllowedLeadingVerb)) {
                        return false;
                    }

                    if (mysqlCommentRules) {
                        earlierAcceptedMysqlMasks = withAddedMask(earlierAcceptedMysqlMasks, acceptedMysqlMask);
                        acceptedMysqlMask = maskedSql;
                    } else {
                        earlierAcceptedStandardMasks = withAddedMask(earlierAcceptedStandardMasks, acceptedStandardMask);
                        acceptedStandardMask = maskedSql;
                    }
                }
            }

            if (noEscapeQuotes == quoteAxes) {
                break;
            }
        }

        if (!hasValidMode) {
            return false;
        }

        // MySQL/MariaDB read every '#' outside quotes and comments as a line comment, including one the
        // temp-table heuristic anchored as "#name" or one a configured operator such as "?#" covered; they
        // also execute the statements before one that fails to lex. Those readings can hide a quote or
        // block-comment opener that, read as SQL, swallows a later "; DELETE ...", or run a DELETE that
        // precedes a quote left unterminated only under MySQL rules. Classify them too, only as a veto.
        // MySQL also ends "--" comments only at '\n', so a lone '\r' after one needs this reading as well.
        if (hasInvalidMode || hasHash || hasLoneCrWithDash) {
            final int backslashAxes = quoteAxes & ALL_QUOTE_AXES;
            final int bracketBit = ambiguousBrackets ? BRACKET_PUNCT_AXIS : 0;

            for (int noEscapeQuotes = 0;; noEscapeQuotes = (noEscapeQuotes - backslashAxes) & backslashAxes) {
                final String maskedSql = maskQuotedRegionsForClassification(sql, tokenizerConfig, noEscapeQuotes | bracketBit, true, memo, true);

                if (maskedSql != null && !maskedSql.equals(acceptedMysqlMask)
                        && (earlierAcceptedMysqlMasks == null || !earlierAcceptedMysqlMasks.contains(maskedSql))) {
                    if (!isAcceptedMaskedQuery(maskedSql, tokenizerConfig, allowInsert, true, maskedSql == sql ? memo : hashScanMemo(maskedSql),
                            knownAllowedLeadingVerb, true)) {
                        return false;
                    }

                    earlierAcceptedMysqlMasks = withAddedMask(earlierAcceptedMysqlMasks, acceptedMysqlMask);
                    acceptedMysqlMask = maskedSql;
                }

                if (noEscapeQuotes == backslashAxes) {
                    break;
                }
            }
        }

        // The dialect readings below never honor backslash escapes. Each is checked with "[...]" read as a
        // quoted name (SQL Server, SQLite, H2's MSSQLServer mode) and, when brackets are ambiguous, also as
        // punctuation (Oracle, H2's other modes).
        //
        // SQL Server (and H2's MSSQLServer and Oracle modes) never read '#' as a comment: "#name", "##name" and a
        // lone '#' are names there, so the rest of what MySQL reads as a '#' comment line runs as SQL (e.g.
        // "SELECT #t.c INTO x FROM #t" creates table x, "SELECT a # INTO x FROM t" too).
        // PostgreSQL, CockroachDB and Redshift never read '#' as a comment either ('#' is bitwise XOR there), and
        // additionally honor dollar quotes and E'...'/b'...'/backslash escapes. When any non-bracket quote axis is
        // active, isRejectedUnderEveryQuoteMode already covers the no-backslash-escape bracket combinations (every
        // omitted quote axis cannot change closing quotes), so run it once instead of running both helpers.
        if (hasHash && ((quoteAxes & ~BRACKET_PUNCT_AXIS) != 0
                ? isRejectedUnderEveryQuoteMode(sql, tokenizerConfig, quoteAxes, READING_TSQL_HASH, memo, allowInsert, knownAllowedLeadingVerb)
                : isRejectedUnderEveryBracketReading(sql, tokenizerConfig, READING_TSQL_HASH, memo, allowInsert, knownAllowedLeadingVerb, ambiguousBrackets))) {
            return false;
        }

        // CockroachDB ends a "--" comment only at '\n', as MySQL and SQLite do, but unlike their readings it also honors
        // dollar quotes and backslash escapes, nests block comments and reads '#' as an operator: in
        // "SELECT $a$'$a$; DELETE FROM t; SELECT 1 --x\r'\n" it runs the DELETE, while every reading above either ends the
        // comment at the '\r' or never sees the dollar quote. Only text with both a lone '\r' and a "--" can read differently.
        if (hasLoneCrWithDash && isRejectedUnderEveryQuoteMode(sql, tokenizerConfig, quoteAxes,
                READING_LF_DASH_COMMENTS | READING_NESTED_COMMENTS | (hasHash ? READING_TSQL_HASH : 0), memo, allowInsert, knownAllowedLeadingVerb)) {
            return false;
        }

        // H2 reads "//" as a line comment, reads "$$...$$" as a string even after a Unicode space (NBSP, U+3000) that the
        // PostgreSQL readings glue to a name, nests block comments, and runs every ';'-separated statement of one
        // execute; so a quote or "/*" that the readings above take as SQL can hide a later "; DELETE ..." or a nested
        // data-change statement. In its MSSQLServer and Oracle modes '#' is a name character as well.
        final boolean nestedBlockComment = containsNestedBlockCommentOpener(sql);

        if ((sql.indexOf("//") >= 0 || sql.indexOf("$$") >= 0 || nestedBlockComment)
                && (isRejectedUnderEveryBracketReading(sql, tokenizerConfig, READING_H2, memo, allowInsert, knownAllowedLeadingVerb, ambiguousBrackets)
                        || hasHash && isRejectedUnderEveryBracketReading(sql, tokenizerConfig, READING_H2 | READING_TSQL_HASH, memo, allowInsert,
                                knownAllowedLeadingVerb, ambiguousBrackets))) {
            return false;
        }

        // PostgreSQL and SQL Server nest block comments too. The readings above reject a nested "/*" (no single extent),
        // but a quote mode in which the comment lies inside a literal stays valid, and the MySQL/SQLite readings end the
        // comment at its first "*/": "x'\' ... (UPDATE t /* /* */ ) */ SET a = 0) -- '" then hides the SET. Read the
        // text in every quote and comment mode once more with nesting block comments, only as a veto.
        if (nestedBlockComment) {
            // SQL Server (and PostgreSQL, where '#' is an operator) never reads '#' as a comment either.
            final int[] readings = hasHash ? NESTED_COMMENT_AND_TSQL_HASH_READINGS : NESTED_COMMENT_READINGS;

            for (int noEscapeQuotes = 0;; noEscapeQuotes = (noEscapeQuotes - quoteAxes) & quoteAxes) {
                if (!isSkippedLexicalMode(noEscapeQuotes, quoteAxes)) {
                    for (int commentMode = 0; commentMode < commentModes; commentMode++) {
                        final boolean mysqlCommentRules = commentMode == 0;

                        for (final int reading : readings) {
                            final String maskedSql = maskQuotedRegionsForClassification(sql, tokenizerConfig, noEscapeQuotes, mysqlCommentRules, memo, reading);

                            if (maskedSql == null) {
                                continue;
                            }

                            final String latestAcceptedMask = mysqlCommentRules ? acceptedMysqlMask : acceptedStandardMask;
                            final Set<String> earlierAcceptedMasks = mysqlCommentRules ? earlierAcceptedMysqlMasks : earlierAcceptedStandardMasks;

                            if (maskedSql.equals(latestAcceptedMask) || earlierAcceptedMasks != null && earlierAcceptedMasks.contains(maskedSql)) {
                                continue;
                            }

                            if (!isAcceptedMaskedQuery(maskedSql, tokenizerConfig, allowInsert, mysqlCommentRules,
                                    maskedSql == sql ? memo : hashScanMemo(maskedSql), knownAllowedLeadingVerb, true)) {
                                return false;
                            }

                            if (mysqlCommentRules) {
                                earlierAcceptedMysqlMasks = withAddedMask(earlierAcceptedMysqlMasks, acceptedMysqlMask);
                                acceptedMysqlMask = maskedSql;
                            } else {
                                earlierAcceptedStandardMasks = withAddedMask(earlierAcceptedStandardMasks, acceptedStandardMask);
                                acceptedStandardMask = maskedSql;
                            }
                        }
                    }
                }

                if (noEscapeQuotes == quoteAxes) {
                    break;
                }
            }
        }

        // Oracle reads q'[...]' / nq'{...}' as one literal that may contain quotes, so the readings above fall out of
        // step after one; Oracle 12c's "WITH FUNCTION ... ; ... SELECT" then runs PL/SQL whose ';'s they take as string
        // content. Oracle has no '[...]' names, '#' comments, backslash escapes or backtick quotes.
        if (containsOracleAlternativeQuote(sql)) {
            final String maskedSql = maskQuotedRegionsForClassification(sql, tokenizerConfig, ALL_QUOTE_AXES | BRACKET_PUNCT_AXIS, false, memo,
                    READING_ORACLE | READING_TSQL_HASH);

            if (maskedSql != null && !isAcceptedMaskedQuery(maskedSql, tokenizerConfig, allowInsert, false, maskedSql == sql ? memo : hashScanMemo(maskedSql),
                    knownAllowedLeadingVerb, true)) {
                return false;
            }
        }

        // SQLite (sqlite3_exec, e.g. sqlite-jdbc's executeUpdate) runs each statement before lexing the next, so the
        // statements before a lexing error still run; it ends every "--" comment (no whitespace needed after the
        // dashes) only at '\n'; an unterminated "/*" comments out the rest of the text; "#name" is a parameter, not
        // a comment; and a ":a(...)"-style parameter swallows quotes up to its ')'. Each can expose a "; DELETE ..."
        // the readings above hide. Its reading differs from theirs only where one of them is invalid or for those
        // comment and parameter shapes (a MyBatis "#{...}" marker reads the same everywhere).
        return !((hasInvalidMode || hasLoneCrWithDash || hasHash && containsNonMarkerHash(sql) || containsSqliteParameterSuffix(sql))
                && isRejectedUnderEveryBracketReading(sql, tokenizerConfig, READING_SQLITE, memo, allowInsert, knownAllowedLeadingVerb, ambiguousBrackets));
    }

    /**
     * Returns {@code masks} with {@code mask} added (a new set if {@code masks} is {@code null}), or {@code masks}
     * unchanged if {@code mask} is {@code null}, so a set is allocated only once a second distinct mask is accepted.
     */
    private static Set<String> withAddedMask(final Set<String> masks, final String mask) {
        if (mask == null) {
            return masks;
        }

        final Set<String> result = masks == null ? new HashSet<>(8) : masks;
        result.add(mask);

        return result;
    }

    /**
     * CockroachDB runs a statement used as a data source in square brackets ({@code SELECT * FROM [DELETE FROM t
     * RETURNING *]}), which every other reading takes as a quoted name or an array subscript. No reading models
     * CockroachDB's lexer exactly ({@code #} is an operator there, not a comment; {@code b'...'} honors backslash escapes),
     * so this check runs on the raw text and fails closed even inside a literal or comment. It reports a {@code [} whose
     * first word (after whitespace, comments and the {@code (} of a parenthesized query; comments read both as nesting,
     * as CockroachDB reads them, and as not nesting) is
     * <ul>
     * <li>{@code UPDATE}, {@code DELETE} or {@code UPSERT} (or, unless {@code allowInsert}, {@code INSERT}) with a
     *     {@code RETURNING} word in its region: without one the statement yields no rows, which CockroachDB rejects as a
     *     data source;</li>
     * <li>{@code WITH} or {@code EXPLAIN} with a data-change verb word ({@code UPDATE}, {@code DELETE}, {@code UPSERT},
     *     {@code MERGE} or, unless {@code allowInsert}, {@code INSERT}) in its region (the statement after a CTE list, a
     *     data-modifying CTE, or the statement {@code EXPLAIN ANALYZE} executes, none of which needs {@code RETURNING});</li>
     * <li>{@code INSERT} under {@code allowInsert} with an {@code UPDATE} word in its region
     *     ({@code ON CONFLICT ... DO UPDATE}), an upsert as at the top level;</li>
     * <li>{@code CALL p(...)} (a procedure with {@code OUT} parameters returns a row), and {@code EXPORT},
     *     {@code BACKUP}, {@code RESTORE}, {@code IMPORT}, {@code ALTER}, {@code CANCEL}, {@code PAUSE}, {@code RESUME},
     *     {@code CREATE}, {@code EXPERIMENTAL}, {@code CHECK} or {@code EXECUTE} followed by the words of that statement
     *     (see {@link #isNonDmlStatementSource}): CockroachDB builds any statement that returns columns as a source
     *     ({@code [EXPORT INTO CSV '...' FROM TABLE t]}, {@code [RESTORE ... FROM ...]},
     *     {@code [ALTER TABLE t SPLIT AT ...]}, {@code [PAUSE JOBS ...]}).</li>
     * </ul>
     * Unlike the top-level allowlist this is a blocklist, because the first word alone cannot tell a statement from a
     * bracketed SQL Server/SQLite name ({@code [Order Id]}); the words right after a non-DML verb do
     * ({@code [Export Date]}, {@code [Export To Excel]}, {@code [Call Time]} and {@code [Restore Point]} stay accepted,
     * and so do such bracketed tags inside string literals and comments, {@code '[Export to CSV] failed'}).
     * The region ends at the next {@code ]} unless a quote, {@code [}, dollar quote or comment opener comes first, which
     * could hide the real end of the statement; it then runs to the end of the text. A bracketed SQL Server/SQLite name
     * such as {@code [Update Date]} or {@code [update-date]} therefore stays accepted. A word glued to a preceding numeric
     * literal counts as a word ({@code 1RETURNING}), as the main scanners read it. Comment skipping can make regions
     * overlap even when their first words differ. Their physical bounds and last word positions are cached, so
     * overlapping scans reuse covered suffixes; summaries before the current raw bracket are retired. An extended region is
     * answered from the last position of each word in the whole text, and comment ends are cached.
     */
    private static boolean containsBracketedDataChangeStatement(final String sql, final boolean allowInsert, final boolean hasLoneCrWithDash) {
        final int len = sql.length();
        final boolean hasBlockComment = sql.indexOf("/*") >= 0;
        final boolean hasComments = hasBlockComment || sql.indexOf("--") >= 0;
        // Skip RawCommentSkipper and BracketStatementMemo allocation for ordinary comment-free SQL Server bracketed
        // column/table lists (e.g. SELECT [Id], [Name] FROM [Users]).
        final RawCommentSkipper flat = hasComments ? new RawCommentSkipper(sql, false) : null;
        final RawCommentSkipper nesting = hasBlockComment ? new RawCommentSkipper(sql, true) : null;
        // CockroachDB's own reading: nesting block comments, and a "--" comment that only '\n' ends. The two readings
        // above end it at a lone '\r' too, so "[--\rSELECT 1\nDELETE ... RETURNING *]" would show them SELECT while
        // CockroachDB starts the statement at DELETE. Only text holding both a '\r' and a "--" can read differently.
        final RawCommentSkipper cockroach = hasLoneCrWithDash ? new RawCommentSkipper(sql, true, false) : null;
        BracketStatementMemo statementMemo = null;

        for (int open = sql.indexOf('['), nextOpen; open >= 0; open = nextOpen) {
            nextOpen = sql.indexOf('[', open + 1);
            if (statementMemo != null) {
                statementMemo.discardBefore(open + 1);
            }

            final int start;
            if (flat != null) {
                start = flat.skip(open + 1);
            } else {
                int s = open + 1;
                while (s < len && (sql.charAt(s) == '(' || isLenientWhitespace(sql.charAt(s)))) {
                    s++;
                }
                start = s;
            }
            final int nestedStart = nesting == null ? start : nesting.skip(open + 1);
            final int cockroachStart = cockroach == null ? nestedStart : cockroach.skip(open + 1);

            for (int reading = 0; reading < 3; reading++) {
                final int candidateStart;
                if (reading == 0) {
                    candidateStart = start;
                } else if (reading == 1) {
                    if (nestedStart == start) {
                        continue;
                    }
                    candidateStart = nestedStart;
                } else {
                    if (cockroachStart == start || cockroachStart == nestedStart) {
                        continue;
                    }
                    candidateStart = cockroachStart;
                }

                if (candidateStart >= len || !Character.isLetter(sql.charAt(candidateStart))) {
                    continue;
                }
                if (statementMemo != null && (candidateStart == statementMemo.lastStatementStart || candidateStart == statementMemo.lastRepeatedStart)) {
                    continue;
                }
                if (statementMemo != null && statementMemo.repeatedStarts != null && statementMemo.repeatedStarts.contains(candidateStart)) {
                    statementMemo.lastRepeatedStart = candidateStart;
                    continue;
                }

                final int end = identifierEnd(sql, candidateStart);
                final int vetoMask = bracketDmlVetoMask(sql, candidateStart, end, allowInsert);
                // Non-DML statements that return rows (EXPORT writes files, RESTORE/IMPORT write tables, ALTER ... SPLIT AT,
                // PAUSE JOBS ..., CALL p(...)). Their own grammar right after the verb separates them from bracketed names and
                // tags such as "[Export Date]", "[Cancel All]" or "'[Export to CSV] failed'".
                final String nonDmlVerb = vetoMask == 0 ? matchBracketNonDmlVerb(sql, candidateStart, end) : null;

                if (vetoMask == 0 && nonDmlVerb == null) {
                    if (nextOpen >= 0 && candidateStart > nextOpen) {
                        if (statementMemo == null) {
                            statementMemo = new BracketStatementMemo(sql, hasLoneCrWithDash);
                        }
                        // A start before the next '[' cannot recur. Remember comment-skipping jumps past long nonkeywords;
                        // qualifying verbs instead share region summaries, including regions whose first words differ.
                        if (statementMemo.lastRepeatedStart >= 0) {
                            if (statementMemo.repeatedStarts == null) {
                                statementMemo.repeatedStarts = new HashSet<>();
                                statementMemo.repeatedStarts.add(statementMemo.lastRepeatedStart);
                            }
                            statementMemo.repeatedStarts.add(candidateStart);
                        }
                        statementMemo.lastRepeatedStart = candidateStart;
                    }
                    continue;
                }

                if (statementMemo == null) {
                    statementMemo = new BracketStatementMemo(sql, hasLoneCrWithDash);
                }

                if (nonDmlVerb != null && statementMemo.acceptedNonDmlStarts != null && statementMemo.acceptedNonDmlStarts.contains(candidateStart)) {
                    continue;
                }

                final boolean statementSource = nonDmlVerb != null ? isNonDmlStatementSource(sql, nonDmlVerb, end, statementMemo)
                        : (statementMemo.wordKindsAfter(sql, end) & vetoMask) != 0;
                if (statementSource) {
                    return true;
                }
                if (nonDmlVerb != null && nextOpen >= 0 && candidateStart > nextOpen) {
                    // The comment readings can alternate between a few starts for every later '[' ("[--[--...\rEXPORT ...\nEXPORT"),
                    // and the words after a non-DML verb are matched without a region summary, so remember those that can recur.
                    if (statementMemo.acceptedNonDmlStarts == null) {
                        statementMemo.acceptedNonDmlStarts = new HashSet<>();
                    }
                    statementMemo.acceptedNonDmlStarts.add(candidateStart);
                }
                statementMemo.lastStatementStart = candidateStart;
            }
        }

        return false;
    }

    /** Length-dispatched DML / WITH / EXPLAIN veto mask for a bracketed first word at {@code [start, end)}. */
    private static int bracketDmlVetoMask(final String sql, final int start, final int end, final boolean allowInsert) {
        return switch (end - start) {
            case 4 -> matchesToken(sql, start, end, "WITH", false)
                    ? (1 << BRACKET_WORD_UPDATE) | (1 << BRACKET_WORD_OTHER_VERB) | (allowInsert ? 0 : 1 << BRACKET_WORD_INSERT)
                    : 0;
            case 6 -> {
                if (matchesToken(sql, start, end, "INSERT", false)) {
                    yield 1 << (allowInsert ? BRACKET_WORD_UPDATE : BRACKET_WORD_RETURNING); // an upsert, or INSERT ... RETURNING
                }
                if (matchesToken(sql, start, end, "UPDATE", false) || matchesToken(sql, start, end, "DELETE", false)
                        || matchesToken(sql, start, end, "UPSERT", false)) {
                    yield 1 << BRACKET_WORD_RETURNING;
                }
                yield 0;
            }
            case 7 -> matchesToken(sql, start, end, "EXPLAIN", false)
                    ? (1 << BRACKET_WORD_UPDATE) | (1 << BRACKET_WORD_OTHER_VERB) | (allowInsert ? 0 : 1 << BRACKET_WORD_INSERT)
                    : 0;
            default -> 0;
        };
    }

    /**
     * Length-dispatched match for the first words of CockroachDB non-DML statements that can return rows and thus run
     * as a {@code [...]} source (see {@link #isNonDmlStatementSource}).
     */
    private static String matchBracketNonDmlVerb(final String sql, final int start, final int end) {
        return switch (end - start) {
            case 4 -> matchesToken(sql, start, end, "CALL", false) ? "CALL" : matchesToken(sql, start, end, "EXEC", false) ? "EXEC" : null;
            case 5 -> matchesToken(sql, start, end, "ALTER", false) ? "ALTER"
                    : matchesToken(sql, start, end, "PAUSE", false) ? "PAUSE" : matchesToken(sql, start, end, "CHECK", false) ? "CHECK" : null;
            case 6 -> matchesToken(sql, start, end, "EXPORT", false) ? "EXPORT"
                    : matchesToken(sql, start, end, "IMPORT", false) ? "IMPORT"
                            : matchesToken(sql, start, end, "BACKUP", false) ? "BACKUP"
                                    : matchesToken(sql, start, end, "CANCEL", false) ? "CANCEL"
                                            : matchesToken(sql, start, end, "RESUME", false) ? "RESUME"
                                                    : matchesToken(sql, start, end, "CREATE", false) ? "CREATE" : null;
            case 7 -> matchesToken(sql, start, end, "RESTORE", false) ? "RESTORE" : matchesToken(sql, start, end, "EXECUTE", false) ? "EXECUTE" : null;
            case 12 -> matchesToken(sql, start, end, "EXPERIMENTAL", false) ? "EXPERIMENTAL" : null;
            default -> null;
        };
    }

    private static final class BracketStatementMemo {
        private int[] lastWords; // computed on the first region that runs to the end of the text
        private int lastStatementStart = -1; // the last qualifying first word whose region did not trigger a veto
        private int lastRepeatedStart = -1;
        private Set<Integer> repeatedStarts; // only nonkeyword starts that can recur after comment-skipping jumps
        private Set<Integer> acceptedNonDmlStarts; // non-DML verb starts that can recur and were found not to be sources
        private BracketRegion region; // one reusable summary suffices for ordinary, disjoint bracketed names
        private TreeMap<Integer, BracketRegion> regions; // keyed by physical stop; only needed for live disjoint regions
        private final int[] found = new int[BRACKET_WORD_KINDS]; // scratch: last word positions of the current scan
        private final String sql;
        private final boolean hasLoneCrWithDash;
        private RawCommentSkipper[] gapSkippers; // lazy: whitespace and comments between a non-DML verb and its words

        BracketStatementMemo(final String sql, final boolean hasLoneCrWithDash) {
            this.sql = sql;
            this.hasLoneCrWithDash = hasLoneCrWithDash;
        }

        /**
         * One skipper per comment reading of the region scan (not nesting, nesting, and CockroachDB's own when a
         * {@code --} comment may end at a lone CR); none skips parentheses. A verb's words are matched under each, so
         * the check fails closed wherever the readings disagree.
         */
        RawCommentSkipper[] gapSkippers() {
            if (gapSkippers == null) {
                final RawCommentSkipper flat = new RawCommentSkipper(sql, false, true, false);
                final RawCommentSkipper nesting = new RawCommentSkipper(sql, true, true, false);
                gapSkippers = hasLoneCrWithDash ? new RawCommentSkipper[] { flat, nesting, new RawCommentSkipper(sql, true, false, false) }
                        : new RawCommentSkipper[] { flat, nesting };
            }
            return gapSkippers;
        }

        /** Future first words cannot precede the next raw bracket, even under the nesting comment reading. */
        void discardBefore(final int fromIndex) {
            if (regions == null) {
                if (region != null && region.stop < fromIndex) {
                    region.from = -1; // Keep the object for the next ordinary region instead of allocating per bracket.
                }
                return;
            }

            while (!regions.isEmpty()) {
                final Integer first = regions.firstKey();
                if (first >= fromIndex) {
                    break;
                }
                final BracketRegion expired = regions.remove(first);
                expired.from = -1;
                region = expired;
            }

            if (regions.size() == 1) {
                region = regions.get(regions.firstKey());
                regions = null;
            } else if (regions.isEmpty()) {
                regions = null;
            }
        }

        /** Queries start at identifier ends, so overlapping scans follow the same word boundaries to the same stop. */
        int wordKindsAfter(final String sql, final int fromIndex) {
            if (region != null && region.from >= 0 && fromIndex >= region.from && fromIndex <= region.stop) {
                return region.wordKindsAfter(fromIndex);
            }

            BracketRegion suffix = region != null && region.from > fromIndex ? region : null;
            if (regions != null) {
                final Integer after = regions.ceilingKey(fromIndex);
                suffix = after == null ? null : regions.get(after);
                if (suffix != null && fromIndex >= suffix.from) {
                    region = suffix;
                    return region.wordKindsAfter(fromIndex);
                }
            }

            final int len = sql.length();
            final int limit = suffix == null ? len : suffix.from;
            final int[] last = found;
            Arrays.fill(last, -1);
            int numberEnd = -1;
            int i = fromIndex;

            while (i < limit && sql.charAt(i) != ']' && !opensRawRegion(sql, i)) {
                final char ch = sql.charAt(i);

                if (Character.isLetter(ch) && (!isIdentifierChar(sql.charAt(i - 1)) || i == numberEnd)) {
                    final int end = identifierEnd(sql, i);
                    final int kind = bracketWordKind(sql, i, end);
                    if (kind >= 0) {
                        last[kind] = i; // An ordinary identifier contributes no statement-source word.
                    }
                    i = end;
                } else if (isNumericLiteralStart(sql, i)) {
                    // A word glued to a number is its own token ("1RETURNING"), as in the main scanners. Whether a number
                    // starts here depends only on i and the two characters before it, so overlapping scans stay in step.
                    i = numberEnd = numericLiteralEnd(sql, i, false);
                } else {
                    i++;
                }
            }

            if (suffix != null && i == suffix.from) {
                // Extending the covered prefix leaves its physical stop (and any index key) unchanged.
                suffix.from = fromIndex;
                for (int kind = 0; kind < BRACKET_WORD_KINDS; kind++) {
                    suffix.last[kind] = Math.max(last[kind], suffix.last[kind]);
                }
                region = suffix;
            } else {
                if (i < len && sql.charAt(i) != ']') {
                    // A raw opener extends the word search to EOF, but only starts at or before that physical opener may
                    // share this summary. A later start can end at a ']' and must get its own bounded summary.
                    if (lastWords == null) {
                        lastWords = lastBracketWordPositions(sql);
                    }
                    System.arraycopy(lastWords, 0, last, 0, BRACKET_WORD_KINDS);
                }

                if (regions == null && region != null && region.from >= 0) {
                    regions = new TreeMap<>();
                    regions.put(region.stop, region);
                }
                if (region == null || region.from >= 0) {
                    region = new BracketRegion();
                }
                region.from = fromIndex;
                region.stop = i;
                System.arraycopy(last, 0, region.last, 0, BRACKET_WORD_KINDS);
                if (regions != null) {
                    regions.put(region.stop, region);
                }
            }

            return region.wordKindsAfter(fromIndex);
        }
    }

    /** A covered interval and its last relevant words, including words past its stop when that stop extends the reading. */
    private static final class BracketRegion {
        private int from = -1;
        private int stop;
        private final int[] last = new int[BRACKET_WORD_KINDS]; // last start position of each bracketWordKind, or -1

        int wordKindsAfter(final int fromIndex) {
            int kinds = 0;
            for (int kind = 0; kind < BRACKET_WORD_KINDS; kind++) {
                if (last[kind] >= fromIndex) {
                    kinds |= 1 << kind;
                }
            }
            return kinds;
        }
    }

    private static final int BRACKET_WORD_RETURNING = 0;
    private static final int BRACKET_WORD_UPDATE = 1;
    private static final int BRACKET_WORD_OTHER_VERB = 2; // DELETE, UPSERT, MERGE
    private static final int BRACKET_WORD_INSERT = 3;
    private static final int BRACKET_WORD_INTO_TO = 4; // INTO or TO, after BACKUP and its targets
    private static final int BRACKET_WORD_FROM = 5; // FROM, after RESTORE and its targets
    private static final int BRACKET_WORD_SPLIT = 6; // SPLIT, UNSPLIT, SCATTER, RELOCATE or EXPERIMENTAL_RELOCATE, after ALTER TABLE ...
    private static final int BRACKET_WORD_KINDS = 7;

    private static final String[] BRACKET_IMPORT_WORDS = { "INTO", "TABLE", "PGDUMP", "MYSQLDUMP" };
    private static final String[] BRACKET_ALTER_OBJECT_WORDS = { "TABLE", "INDEX", "RANGE", "PARTITION", "MATERIALIZED" };
    private static final String[] BRACKET_JOB_WORDS = { "JOB", "JOBS", "QUERY", "QUERIES", "SESSION", "SESSIONS", "SCHEDULE", "SCHEDULES" };
    private static final String[] BRACKET_SPLIT_WORDS = { "SPLIT", "UNSPLIT", "SCATTER", "RELOCATE", "EXPERIMENTAL_RELOCATE" };

    /** Whether {@code sql[start, end)} equals one of {@code words}, case-insensitively (Unicode folding, to fail closed). */
    private static boolean matchesAnyBracketWord(final String sql, final int start, final int end, final String[] words) {
        return matchingBracketWord(sql, start, end, words) != null;
    }

    /** The element of {@code words} that {@code sql[start, end)} equals as {@link #matchesAnyBracketWord} matches, or {@code null}. */
    private static String matchingBracketWord(final String sql, final int start, final int end, final String[] words) {
        for (final String word : words) {
            if (matchesToken(sql, start, end, word, false)) {
                return word;
            }
        }
        return null;
    }

    /**
     * Whether the non-DML CockroachDB statement verb {@code verb} (ending at {@code verbEnd}) is followed by that
     * statement's own grammar under any comment reading, so that the bracketed region runs as a row source. Matching
     * the next words, rather than a companion anywhere in the region, keeps bracketed names, and bracketed tags in
     * string literals and comments, accepted: {@code [Export To Excel]}, {@code [Cancel All]}, {@code [Backup To Cloud]},
     * {@code [Call's Total]}, {@code '[Export to CSV] failed'}, {@code '[Call (555) 123-4567]'}. Vetoed:
     * <ul>
     * <li>{@code EXPORT INTO}; {@code IMPORT INTO|TABLE|PGDUMP|MYSQLDUMP}; {@code CREATE CHANGEFEED|SCHEDULE};
     *     {@code EXPERIMENTAL CHANGEFEED|SCRUB};</li>
     * <li>{@code BACKUP INTO|TO} and {@code RESTORE FROM} followed by a value (a literal, placeholder, list or
     *     {@code LATEST}, not a plain word), or followed by targets ({@code BACKUP TABLE t}, {@code BACKUP t}) and a
     *     later {@code INTO}/{@code TO}, respectively {@code FROM}, in the region (any target token, {@code _t} and
     *     {@code "t"} included, to fail closed);</li>
     * <li>{@code ALTER TABLE|INDEX|RANGE|PARTITION|MATERIALIZED} with a later {@code SPLIT}, {@code UNSPLIT},
     *     {@code SCATTER}, {@code RELOCATE} or {@code EXPERIMENTAL_RELOCATE} in the region;</li>
     * <li>{@code CANCEL|PAUSE|RESUME JOB(S)|QUER(Y|IES)|SESSION(S)|SCHEDULE(S)} with an operand, and
     *     {@code CANCEL|PAUSE|RESUME ALL <type> JOBS} (any type name: {@code _x}, {@code "x"});</li>
     * <li>{@code CHECK EXTERNAL CONNECTION} followed by a value;</li>
     * <li>{@code CALL}, {@code EXECUTE} or {@code EXEC} followed by a (possibly qualified) routine name and its
     *     {@code (} (a quoted name part fails closed). {@code EXECUTE p} without arguments cannot be told from a name
     *     such as {@code [Execute Time]} and stays accepted.</li>
     * </ul>
     */
    private static boolean isNonDmlStatementSource(final String sql, final String verb, final int verbEnd, final BracketStatementMemo memo) {
        for (final RawCommentSkipper gap : memo.gapSkippers()) {
            if (isNonDmlStatementSource(sql, verb, verbEnd, gap, memo)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isNonDmlStatementSource(final String sql, final String verb, final int verbEnd, final RawCommentSkipper gap,
            final BracketStatementMemo memo) {
        final int word = gap.skip(verbEnd);

        if ("CALL".equals(verb) || "EXECUTE".equals(verb) || "EXEC".equals(verb)) {
            return startsRoutineCall(sql, word, gap);
        }

        if ("BACKUP".equals(verb) || "RESTORE".equals(verb)) {
            return isBackupOrRestoreSource(sql, "BACKUP".equals(verb), word, gap, memo);
        }

        if (word >= sql.length() || !Character.isLetter(sql.charAt(word))) {
            return false;
        }

        final int wordEnd = identifierEnd(sql, word);

        switch (verb) {
            case "EXPORT":
                return matchesToken(sql, word, wordEnd, "INTO", false);
            case "IMPORT":
                return matchesAnyBracketWord(sql, word, wordEnd, BRACKET_IMPORT_WORDS);
            case "ALTER":
                return matchesAnyBracketWord(sql, word, wordEnd, BRACKET_ALTER_OBJECT_WORDS)
                        && (memo.wordKindsAfter(sql, wordEnd) & (1 << BRACKET_WORD_SPLIT)) != 0;
            case "CANCEL", "PAUSE", "RESUME":
                if (matchesAnyBracketWord(sql, word, wordEnd, BRACKET_JOB_WORDS)) {
                    final int operand = gap.skip(wordEnd);
                    return operand < sql.length() && sql.charAt(operand) != ']';
                }
                if (matchesToken(sql, word, wordEnd, "ALL", false)) {
                    // The job type is any name, not only a letter-led word: "ALL _x JOBS", "ALL \"x\" JOBS" (fail closed).
                    final int type = gap.skip(wordEnd);
                    if (type < sql.length() && sql.charAt(type) != ']') {
                        final int jobs = gap.skip(bracketOperandEnd(sql, type, gap));
                        return jobs < sql.length() && Character.isLetter(sql.charAt(jobs)) && matchesToken(sql, jobs, identifierEnd(sql, jobs), "JOBS", false);
                    }
                }
                return false;
            case "CREATE":
                return matchesToken(sql, word, wordEnd, "CHANGEFEED", false) || matchesToken(sql, word, wordEnd, "SCHEDULE", false);
            case "EXPERIMENTAL":
                return matchesToken(sql, word, wordEnd, "CHANGEFEED", false) || matchesToken(sql, word, wordEnd, "SCRUB", false);
            case "CHECK":
                if (matchesToken(sql, word, wordEnd, "EXTERNAL", false)) {
                    final int connection = gap.skip(wordEnd);
                    if (connection < sql.length() && Character.isLetter(sql.charAt(connection))) {
                        final int connectionEnd = identifierEnd(sql, connection);
                        return matchesToken(sql, connection, connectionEnd, "CONNECTION", false) && isBracketStatementValue(sql, gap.skip(connectionEnd));
                    }
                }
                return false;
            default:
                return false;
        }
    }

    /**
     * {@code BACKUP INTO|TO <value>} or {@code RESTORE FROM <value>}, or a first target followed by a later
     * {@code INTO}/{@code TO} (respectively {@code FROM}) in the region. The target is any token but the end of the
     * region: CockroachDB names may start with {@code _} ({@code BACKUP _sales INTO 'x'}) or be quoted
     * ({@code RESTORE "t" FROM 'x'}), so requiring a letter there reopened the veto (fail closed instead).
     */
    private static boolean isBackupOrRestoreSource(final String sql, final boolean backup, final int word, final RawCommentSkipper gap,
            final BracketStatementMemo memo) {
        if (word >= sql.length() || sql.charAt(word) == ']') {
            return false;
        }

        int target = word;
        if (Character.isLetter(sql.charAt(word))) {
            final int wordEnd = identifierEnd(sql, word);
            target = gap.skip(wordEnd);
            if (backup ? matchesToken(sql, word, wordEnd, "INTO", false) || matchesToken(sql, word, wordEnd, "TO", false)
                    : matchesToken(sql, word, wordEnd, "FROM", false)) {
                return isBracketStatementValue(sql, target);
            }
        }

        // A quote anywhere in the target list can contain ']' (RESTORE TABLE a, "b]c" FROM ...).
        // Skip each quoted operand, so [Restore snapshot for "today"] stops at its own closing
        // bracket instead of borrowing FROM from the enclosing SELECT.
        final int kind = backup ? BRACKET_WORD_INTO_TO : BRACKET_WORD_FROM;
        while (target < sql.length() && sql.charAt(target) != ']') {
            final char ch = sql.charAt(target);
            if (ch == '"' || ch == '\'') {
                final int start = target;
                target = gap.skip(bracketOperandEnd(sql, start, gap));
                // A nested raw bracket can start another scan in the same text. Resume the cached
                // scan after this operand to avoid repeatedly walking an overlapping suffix.
                if (sql.indexOf('[', start + 1, target) >= 0) {
                    break;
                }
            } else if (opensRawRegion(sql, target)) {
                break;
            } else if (isNumericLiteralStart(sql, target)) {
                target = numericLiteralEnd(sql, target, false);
            } else if (isIdentifierChar(ch)) {
                final int end = identifierEnd(sql, target);
                if (bracketWordKind(sql, target, end) == kind) {
                    return true;
                }
                target = end;
            } else {
                target = ch == '(' ? gap.skip(target + 1) : target + 1;
            }
        }
        return target < sql.length() && sql.charAt(target) != ']' && (memo.wordKindsAfter(sql, target) & (1 << kind)) != 0;
    }

    /**
     * The end of the (possibly dotted) name or operand token at {@code index}, which is not the end of the text: a
     * {@code "..."} or {@code '...'} part (a doubled quote escapes; unterminated, the end of the text), a run of
     * identifier characters ({@code _x}, {@code $1}, {@code 1x}), or else the single character. Scanning a quoted part
     * stops at the first lone closing quote, so the scans from distinct starts stay linear in total.
     */
    private static int bracketOperandEnd(final String sql, int index, final RawCommentSkipper gap) {
        final int len = sql.length();

        while (true) {
            final char ch = sql.charAt(index);
            int end;

            if (ch == '"' || ch == '\'') {
                end = index + 1;
                while (end < len && (sql.charAt(end) != ch || end + 1 < len && sql.charAt(end + 1) == ch)) {
                    end += sql.charAt(end) == ch ? 2 : 1;
                }
                end = Math.min(end + 1, len);
            } else if (isIdentifierChar(ch)) {
                end = identifierEnd(sql, index);
            } else {
                end = index + 1;
            }

            final int dot = gap.skip(end);
            if (dot >= len || sql.charAt(dot) != '.') {
                return end;
            }

            final int part = gap.skip(dot + 1);
            if (part >= len || sql.charAt(part) == ']') {
                return end;
            }

            index = part;
        }
    }

    /**
     * Whether a value of a CockroachDB statement starts at {@code index}: anything but the end of the text, a
     * {@code ]} or a plain word, which only a bracketed name such as {@code [Backup To Cloud]} has there; the word
     * {@code LATEST} ({@code RESTORE FROM LATEST IN ...}) and a prefixed string ({@code e'...'}) are values.
     */
    private static boolean isBracketStatementValue(final String sql, final int index) {
        if (index >= sql.length() || sql.charAt(index) == ']') {
            return false;
        }

        if (!Character.isLetter(sql.charAt(index))) {
            return true; // a string, placeholder ($1) or parenthesized list
        }

        final int end = identifierEnd(sql, index);
        return matchesToken(sql, index, end, "LATEST", false) || end < sql.length() && sql.charAt(end) == '\'';
    }

    /**
     * Whether a routine call ({@code name(}, {@code schema.name (}) starts at {@code index}, the word after
     * {@code CALL}/{@code EXECUTE}. A name with no {@code (} after it ({@code [Call Time]}) or no name at all
     * ({@code [Call (Mobile)]}, {@code [Call's Total]}) is not one; a quoted name part fails closed.
     */
    private static boolean startsRoutineCall(final String sql, int index, final RawCommentSkipper gap) {
        while (index < sql.length()) {
            final char ch = sql.charAt(index);

            if (ch == '"') {
                return true;
            } else if (!Character.isLetter(ch) && ch != '_') {
                return false;
            }

            final int next = gap.skip(identifierEnd(sql, index));

            if (next >= sql.length() || sql.charAt(next) != '.') {
                return next < sql.length() && sql.charAt(next) == '(';
            }

            index = gap.skip(next + 1);
        }

        return false;
    }

    private static int bracketWordKind(final String sql, final int start, final int end) {
        if (matchesToken(sql, start, end, "RETURNING", false)) {
            return BRACKET_WORD_RETURNING;
        } else if (matchesToken(sql, start, end, "UPDATE", false)) {
            return BRACKET_WORD_UPDATE;
        } else if (matchesToken(sql, start, end, "DELETE", false) || matchesToken(sql, start, end, "UPSERT", false)
                || matchesToken(sql, start, end, "MERGE", false)) {
            return BRACKET_WORD_OTHER_VERB;
        } else if (matchesToken(sql, start, end, "INSERT", false)) {
            return BRACKET_WORD_INSERT;
        } else if (matchesToken(sql, start, end, "INTO", false) || matchesToken(sql, start, end, "TO", false)) {
            return BRACKET_WORD_INTO_TO;
        } else if (matchesToken(sql, start, end, "FROM", false)) {
            return BRACKET_WORD_FROM;
        } else if (matchesAnyBracketWord(sql, start, end, BRACKET_SPLIT_WORDS)) {
            return BRACKET_WORD_SPLIT;
        }

        return -1;
    }

    /** The last start position of each {@link #bracketWordKind} word in the raw text, or -1. */
    private static int[] lastBracketWordPositions(final String sql) {
        final int[] last = new int[BRACKET_WORD_KINDS];
        Arrays.fill(last, -1);
        int numberEnd = -1;
        int i = 0;

        while (i < sql.length()) {
            if (Character.isLetter(sql.charAt(i)) && (i == 0 || !isIdentifierChar(sql.charAt(i - 1)) || i == numberEnd)) {
                final int end = identifierEnd(sql, i);
                final int kind = bracketWordKind(sql, i, end);

                if (kind >= 0) {
                    last[kind] = i;
                }

                i = end;
            } else if (isNumericLiteralStart(sql, i)) {
                i = numberEnd = numericLiteralEnd(sql, i, false); // the same glued-word rule as BracketStatementMemo.wordKindsAfter
            } else {
                i++;
            }
        }

        return last;
    }

    /** A quote, {@code [}, dollar quote or comment opener: CockroachDB's {@code ]} for the bracket may lie beyond it. */
    private static boolean opensRawRegion(final String sql, final int index) {
        final char ch = sql.charAt(index);
        final char next = index + 1 < sql.length() ? sql.charAt(index + 1) : '\0';

        return ch == '\'' || ch == '"' || ch == '`' || ch == '[' || ch == '$' && (next == '$' || isDollarQuoteTagStart(next)) || ch == '/' && next == '*'
                || ch == '-' && next == '-';
    }

    /**
     * Skips whitespace (in the lenient sense of {@link #isLenientWhitespace}), opening parentheses (unless built without
     * {@code skipsParentheses}), {@code /*...*}{@code /} and {@code --}
     * comments in raw text, read independently of any dialect: line comments end at {@code \n} or {@code \r}, the
     * earliest end any dialect uses (or, without {@code crEndsLineComment}, only at {@code \n}, as CockroachDB reads
     * them), and block comments end at the first {@code *}{@code /} or, with {@code nesting},
     * where their nesting level returns to zero (CockroachDB, PostgreSQL). The end of the last comment searched for, the
     * nesting comment ends and the complete prefix result after every comment end a skip has passed are cached, so that brackets
     * inside one long comment ({@code [/*[/*...}) or a run of comments ({@code -- [\n-- [\n...}) do not each rescan it or
     * a shared run of opening parentheses after it. The first result is stored inline; further results use lazy pages
     * rather than allocating one slot for every character of an otherwise unrelated SQL tail.
     */
    private static final class RawCommentSkipper {
        private final String sql;
        private final boolean nesting;
        private final boolean crEndsLineComment;
        private final boolean skipsParentheses; // false: only whitespace and comments (the gaps between a statement's words)
        private int[] nestedOpeners; // nesting: every "/*" the left-to-right pass reads as an opener, in order
        private int[] nestedEnds; // nesting: the index just past the "*/" that closes each of them, or -1
        private int nestedCount;
        private int[] overlappingEnds;
        private int blockSearchFrom = -1;
        private int blockEnd; // sql.indexOf("*/", f) for every f in [blockSearchFrom, blockEnd] (or after it, if -1)
        private int lineSearchFrom = -1;
        private int lineEnd; // the first line end at or after every f in [lineSearchFrom, lineEnd] (or -1)
        private int firstFinalSkipIndex = -1;
        private int firstFinalSkipResult; // 1 + the complete prefix end (0: unknown)
        private int[][] finalSkips; // lazy 256-position pages of further comment-end results, encoded in the same way

        RawCommentSkipper(final String sql, final boolean nesting) {
            this(sql, nesting, true);
        }

        RawCommentSkipper(final String sql, final boolean nesting, final boolean crEndsLineComment) {
            this(sql, nesting, crEndsLineComment, true);
        }

        RawCommentSkipper(final String sql, final boolean nesting, final boolean crEndsLineComment, final boolean skipsParentheses) {
            this.sql = sql;
            this.nesting = nesting;
            this.crEndsLineComment = crEndsLineComment;
            this.skipsParentheses = skipsParentheses;
        }

        int skip(int index) {
            final int len = sql.length();
            int firstCommentEnd = -1;

            while (index < len) {
                final char ch = sql.charAt(index);

                if (ch == '(' && skipsParentheses || isLenientWhitespace(ch)) {
                    index++;
                    continue;
                } else if (ch == '/' && index + 1 < len && sql.charAt(index + 1) == '*') {
                    index = blockCommentEnd(index + 2);
                } else if (ch == '-' && index + 1 < len && sql.charAt(index + 1) == '-') {
                    index = lineCommentEnd(index + 2);
                } else {
                    break;
                }

                final int cached = finalSkipAt(index);
                if (cached != 0) {
                    index = cached - 1;
                    break;
                }

                if (firstCommentEnd < 0) {
                    firstCommentEnd = index;
                }
            }

            if (firstCommentEnd >= 0) {
                recordFinalSkip(firstCommentEnd, index);
            }

            return index;
        }

        /**
         * Records {@code result} for every comment end the walk that reached it passed from {@code commentEnd} on. A skip
         * continues from a comment end the same way however it got there, so a later walk that reaches any of them jumps
         * to the result, including intervening opening parentheses. Each comment end is walked once, which keeps a run
         * of comment lines that each hold a {@code [} ({@code "-- [\n".repeat(n)}), or brackets that jump through one
         * comment to a shared parenthesis prefix, linear instead of rescanning the suffix for every bracket.
         */
        private void recordFinalSkip(int commentEnd, final int result) {
            // Replay the walk's comment ends up to the result, or up to one recorded by an earlier walk it jumped from.
            while (finalSkipAt(commentEnd) == 0) {
                rememberFinalSkip(commentEnd, result + 1);
                int index = commentEnd;

                while (index < result && (sql.charAt(index) == '(' && skipsParentheses || isLenientWhitespace(sql.charAt(index)))) {
                    index++;
                }

                if (index >= result) {
                    break;
                }

                commentEnd = sql.charAt(index) == '/' ? blockCommentEnd(index + 2) : lineCommentEnd(index + 2);
            }
        }

        private int finalSkipAt(final int index) {
            if (index == firstFinalSkipIndex) {
                return firstFinalSkipResult;
            }
            if (finalSkips == null) {
                return 0;
            }
            final int pageIndex = index >>> 8;
            if (pageIndex >= finalSkips.length) {
                return 0;
            }
            final int[] page = finalSkips[pageIndex];
            return page == null ? 0 : page[index & 255];
        }

        private void rememberFinalSkip(final int index, final int result) {
            if (firstFinalSkipIndex < 0) {
                firstFinalSkipIndex = index;
                firstFinalSkipResult = result;
                return;
            }
            final int pageIndex = index >>> 8;
            if (finalSkips == null) {
                finalSkips = new int[Math.min((sql.length() >>> 8) + 1, Math.max(4, pageIndex + 1))][];
            } else if (pageIndex >= finalSkips.length) {
                finalSkips = Arrays.copyOf(finalSkips, Math.min((sql.length() >>> 8) + 1, Math.max(finalSkips.length * 2, pageIndex + 1)));
            }
            int[] page = finalSkips[pageIndex];
            if (page == null) {
                page = new int[(int) Math.min(256L, (long) sql.length() + 1 - ((long) pageIndex << 8))];
                finalSkips[pageIndex] = page;
            }
            page[index & 255] = result;
        }

        private int blockCommentEnd(final int from) {
            if (nesting) {
                final int end = nestedBlockCommentEnd(from - 2);
                return end < 0 ? sql.length() : end;
            }

            if (!(blockSearchFrom >= 0 && from >= blockSearchFrom && (blockEnd < 0 || from <= blockEnd))) {
                blockSearchFrom = from;
                blockEnd = sql.indexOf("*/", from);
            }

            return blockEnd < 0 ? sql.length() : blockEnd + 2;
        }

        private int lineCommentEnd(final int from) {
            if (!(lineSearchFrom >= 0 && from >= lineSearchFrom && (lineEnd < 0 || from <= lineEnd))) {
                lineSearchFrom = from;
                lineEnd = -1;

                for (int i = from; i < sql.length(); i++) {
                    if (sql.charAt(i) == ENTER || crEndsLineComment && sql.charAt(i) == ENTER_2) {
                        lineEnd = i;
                        break;
                    }
                }
            }

            return lineEnd < 0 ? sql.length() : lineEnd;
        }

        /** Exclusive end of the nesting block comment, or -1 if unclosed, from a table built in one pass on first use. */
        private int nestedBlockCommentEnd(final int opener) {
            final int len = sql.length();

            if (nestedOpeners == null) {
                nestedOpeners = new int[8];
                nestedEnds = new int[8];
                int[] open = new int[8];
                int depth = 0;
                int i = 0;

                while (i + 1 < len) {
                    if (sql.charAt(i) == '/' && sql.charAt(i + 1) == '*') {
                        if (nestedCount == nestedOpeners.length) {
                            nestedOpeners = Arrays.copyOf(nestedOpeners, nestedCount * 2);
                            nestedEnds = Arrays.copyOf(nestedEnds, nestedCount * 2);
                        }

                        if (depth == open.length) {
                            open = Arrays.copyOf(open, depth * 2);
                        }

                        nestedOpeners[nestedCount] = i;
                        nestedEnds[nestedCount] = -1;
                        open[depth++] = nestedCount++;
                        i += 2;
                    } else if (depth > 0 && sql.charAt(i) == '*' && sql.charAt(i + 1) == '/') {
                        nestedEnds[open[--depth]] = i + 2;
                        i += 2;
                    } else {
                        i++;
                    }
                }
            }

            final int k = Arrays.binarySearch(nestedOpeners, 0, nestedCount, opener);

            if (k >= 0) {
                return nestedEnds[k];
            }

            // In "*/*" the slash can close one comment or open another. Index both readings
            // on demand. A suffix ends at its first closer, skipping any complete inner block.
            // This avoids scanning to EOF for every overlapping opener in an unclosed tail.
            if (overlappingEnds == null) {
                overlappingEnds = new int[len];
                for (int i = len - 2; i >= 0; i--) {
                    if (sql.startsWith("*/", i)) {
                        overlappingEnds[i] = i + 2;
                    } else if (sql.startsWith("/*", i)) {
                        final int after = i + 2 < len ? overlappingEnds[i + 2] : 0;
                        overlappingEnds[i] = after > 0 && after < len ? overlappingEnds[after] : 0;
                    } else {
                        overlappingEnds[i] = overlappingEnds[i + 1];
                    }
                }
            }
            final int after = opener + 2 < len ? overlappingEnds[opener + 2] : 0;
            return after == 0 ? -1 : after;
        }
    }

    /**
     * Whether the raw text (quotes ignored, so it may over-report) has a {@code /*} inside a block comment, or after an
     * unterminated one: the comment's extent then depends on whether the dialect nests block comments.
     */
    static boolean containsNestedBlockCommentOpener(final String sql) {
        int open = sql.indexOf("/*");

        while (open >= 0) {
            final int next = sql.indexOf("/*", open + 2);

            if (next < 0) {
                return false;
            }

            final int close = sql.indexOf("*/", open + 2);

            if (close < 0 || next < close) {
                return true;
            }

            // next is already the first "/*" at or after close + 1 (since next >= close and sql.charAt(close) == '*').
            open = next;
        }

        return false;
    }

    /** Whether the text contains a {@code #} that does not open a MyBatis {@code #{...}} marker. */
    private static boolean containsNonMarkerHash(final String sql) {
        for (int hash = sql.indexOf('#'); hash >= 0; hash = sql.indexOf('#', hash + 1)) {
            if (hash + 1 >= sql.length() || sql.charAt(hash + 1) != '{') {
                return true;
            }
        }

        return false;
    }

    /**
     * Classifies one dialect reading (never honoring backslash escapes) as a veto, with {@code [...]} read as a quoted
     * name and, when {@code ambiguousBrackets} is {@code true}, also as punctuation. Returns {@code true} if a lexically
     * valid variant rejects the SQL.
     */
    private static boolean isRejectedUnderEveryBracketReading(final String sql, final TokenizerConfig tokenizerConfig, final int reading,
            final HashScanMemo memo, final boolean allowInsert, final boolean knownAllowedLeadingVerb, final boolean ambiguousBrackets) {
        final int lastQuoteMode = ambiguousBrackets ? ALL_QUOTE_AXES | BRACKET_PUNCT_AXIS : ALL_QUOTE_AXES;
        String acceptedMask = null;

        for (int noEscapeQuotes = ALL_QUOTE_AXES; noEscapeQuotes <= lastQuoteMode; noEscapeQuotes += BRACKET_PUNCT_AXIS) {
            final String maskedSql = maskQuotedRegionsForClassification(sql, tokenizerConfig, noEscapeQuotes, false, memo, reading);

            if (maskedSql == null || maskedSql.equals(acceptedMask)) {
                continue;
            }

            if (!isAcceptedMaskedQuery(maskedSql, tokenizerConfig, allowInsert, false, maskedSql == sql ? memo : hashScanMemo(maskedSql),
                    knownAllowedLeadingVerb, true)) {
                return true;
            }

            acceptedMask = maskedSql;
        }

        return false;
    }

    /**
     * Classifies one dialect reading as a veto in every default quote mode of {@code quoteAxes} (the backslash-escape,
     * {@code E'...'}, {@code b'...'}, bracket and dollar-quote combinations of the main classification loop), with standard {@code --}
     * comment rules. Returns {@code true} if a lexically valid mode rejects the SQL.
     */
    private static boolean isRejectedUnderEveryQuoteMode(final String sql, final TokenizerConfig tokenizerConfig, final int quoteAxes, final int reading,
            final HashScanMemo memo, final boolean allowInsert, final boolean knownAllowedLeadingVerb) {
        String latestAcceptedMask = null;
        Set<String> earlierAcceptedMasks = null;

        for (int noEscapeQuotes = 0;; noEscapeQuotes = (noEscapeQuotes - quoteAxes) & quoteAxes) {
            if (!isSkippedLexicalMode(noEscapeQuotes, quoteAxes)) {
                final String maskedSql = maskQuotedRegionsForClassification(sql, tokenizerConfig, noEscapeQuotes, false, memo, reading);

                if (maskedSql != null && !maskedSql.equals(latestAcceptedMask) && (earlierAcceptedMasks == null || !earlierAcceptedMasks.contains(maskedSql))) {
                    if (!isAcceptedMaskedQuery(maskedSql, tokenizerConfig, allowInsert, false, maskedSql == sql ? memo : hashScanMemo(maskedSql),
                            knownAllowedLeadingVerb, true)) {
                        return true;
                    }

                    earlierAcceptedMasks = withAddedMask(earlierAcceptedMasks, latestAcceptedMask);
                    latestAcceptedMask = maskedSql;
                }
            }

            if (noEscapeQuotes == quoteAxes) {
                break;
            }
        }

        return false;
    }

    /**
     * Classifies SQL whose quoted regions have already been replaced by whitespace. Keeping all
     * classification scanners on the same masked text prevents them from choosing inconsistent quote modes.
     */
    private static boolean isAcceptedMaskedQuery(final String sql, final TokenizerConfig tokenizerConfig, final boolean allowInsert,
            final boolean mysqlCommentRules, final HashScanMemo memo, final boolean knownAllowedLeadingVerb) {
        return isAcceptedMaskedQuery(sql, tokenizerConfig, allowInsert, mysqlCommentRules, memo, knownAllowedLeadingVerb, false);
    }

    /**
     * {@link #isAcceptedMaskedQuery(String, TokenizerConfig, boolean, boolean, HashScanMemo, boolean)}, optionally for a
     * reading that may only veto.
     *
     * @param sql SQL with quoted regions already masked
     * @param tokenizerConfig separator rules for the scan
     * @param allowInsert whether an ordinary {@code INSERT} is an allowed statement
     * @param mysqlCommentRules whether {@code --} must meet the MySQL comment rule
     * @param memo shared scan state for this input, or {@code null}
     * @param knownAllowedLeadingVerb whether a previous scan has already accepted the first verb
     * @param vetoOnly {@code true} when classifying an extra reading that may only reject: a first statement
     *        whose leading verb cannot be resolved there (e.g. a {@code WITH} clause cut short by a MySQL
     *        {@code #} comment, which MySQL rejects as a syntax error) is then not itself a reason to reject
     * @return whether this reading passes the requested classification checks
     */
    private static boolean isAcceptedMaskedQuery(final String sql, final TokenizerConfig tokenizerConfig, final boolean allowInsert,
            final boolean mysqlCommentRules, final HashScanMemo memo, final boolean knownAllowedLeadingVerb, final boolean vetoOnly) {
        if (!knownAllowedLeadingVerb) {
            final int leading = getLeadingQueryKeywordIndex(sql, tokenizerConfig, memo);
            if (leading < 0) {
                if (!vetoOnly) {
                    return false;
                }
            } else {
                if (!isAllowedLeadingVerb(sql, leading, identifierEnd(sql, leading), allowInsert)) {
                    return false;
                }
            }
        }

        // Masking already proved lexical completeness. Without a semicolon there cannot be a second
        // statement (unless the configuration splits semicolon-less batches at their verbs), and the
        // first statement's leading verb was validated just above.
        if (containsExecutableBlockComment(sql, tokenizerConfig, mysqlCommentRules, memo) || (sql.indexOf(';') >= 0 || tokenizerConfig.semicolonlessBatches)
                && !hasOnlyAllowedTopLevelStatements(sql, tokenizerConfig, allowInsert, memo)) {
            return false;
        }

        // Reject upserts before collecting other clause/statement keywords. Every check below is
        // a pure rejection predicate over the same masked SQL; reordering keeps the result unchanged.
        if (allowInsert && containsInsertUpdateClause(sql, tokenizerConfig, memo)) {
            return false;
        }

        // MySQL "INTO OUTFILE" / "INTO DUMPFILE" write a file on the server wherever they appear
        // (MySQL accepts them both before and after FROM), so they are rejected independently of
        // the select-list INTO heuristic below.
        if (containsIntoOutfileClause(sql, tokenizerConfig, memo)) {
            return false;
        }

        // Statement-start-only matching keeps REPLACE(...)/TRUNCATE(...) functions from
        // false-positiving while still rejecting those verbs at the start of a statement or CTE
        // (and a data-change verb nested directly inside parentheses).
        if (allowInsert) {
            return !containsStatementStartMutationVerb(sql, tokenizerConfig, memo, true) && !containsProcedureInvocation(sql, tokenizerConfig, memo)
                    && !containsSelectListIntoToken(sql, tokenizerConfig, memo) && !containsTokenSequence(sql, tokenizerConfig, memo, INSERT_OVERWRITE)
                    && !containsInsertReplaceClause(sql, tokenizerConfig, memo);
        }

        return !containsMutationQueryKeyword(sql, tokenizerConfig, memo) && !containsSelectListIntoToken(sql, tokenizerConfig, memo);
    }

    /** Masks under the default reading, or under {@code READING_MYSQL} when {@code mysqlReading}; see the {@code int} overload. */
    private static String maskQuotedRegionsForClassification(final String sql, final TokenizerConfig tokenizerConfig, final int noEscapeQuotes,
            final boolean mysqlCommentRules, final HashScanMemo memo, final boolean mysqlReading) {
        return maskQuotedRegionsForClassification(sql, tokenizerConfig, noEscapeQuotes, mysqlCommentRules, memo,
                mysqlReading ? READING_MYSQL : READING_DEFAULT);
    }

    /**
     * Replaces the contents of quoted strings and identifiers with same-length whitespace under one
     * fixed quote convention, retaining their delimiters for context-sensitive token checks.
     * Named-parameter contents are also masked so names such as {@code :into} or {@code #{insert}}
     * cannot be confused with executable SQL keywords.
     * Comments are preserved for the comment-aware classification scanners, but are skipped here
     * so quotes inside comments cannot affect lexical validity.
     *
     * <p>With {@code mysqlReading}, the text is read as MySQL/MariaDB would read it instead: brackets are
     * punctuation when {@code BRACKET_PUNCT_AXIS} is set (as the caller chooses, keeping unambiguous bracket names
     * intact), {@code $} is ordinary, {@code E'...'} has no special escape rule, block comments do not
     * nest, and every {@code #} outside quotes and comments (except a single-line MyBatis {@code #{...}}
     * marker) starts a line comment, which is blanked together with its {@code #}; so is a MySQL {@code --}
     * comment. Both end only at {@code \n}, not at a lone {@code \r}. Because MySQL executes the
     * statements before one that fails to lex, an unterminated quoted region or block comment then blanks the
     * statement containing it and all text after it instead of making the reading invalid.</p>
     *
     * <p>With {@code h2Reading}, the text is read as H2 would read it: every {@code //} outside quotes and
     * comments starts a line comment (ending at {@code \n} or {@code \r}), which is blanked; only {@code $$...$$}
     * is a dollar quote; and block comments nest. H2 lexes the whole text before running any statement, so an
     * unterminated region still makes the reading invalid.</p>
     *
     * <p>With {@code READING_NESTED_COMMENTS} (PostgreSQL, SQL Server), block comments nest as in the H2 reading and
     * are blanked; everything else follows the default reading.</p>
     *
     * <p>With {@code READING_LF_DASH_COMMENTS} (CockroachDB), every {@code --} outside quotes and comments starts a line
     * comment that ends only at {@code \n}, not at a lone {@code \r}, and is blanked, as in the SQLite reading; everything
     * else follows the other bits.</p>
     *
     * <p>With {@code sqliteReading}, the text is read as SQLite would read it (with {@code [...]} as SQLite's quoted
     * name, ending at the first {@code ]}, or as punctuation, as the caller chooses): every {@code --} outside quotes
     * and comments starts a line comment (no whitespace is needed after the dashes) that ends only at {@code \n},
     * not at a lone {@code \r}, and is blanked; block comments do not nest, and an unterminated one comments out the
     * rest of the text; {@code #} never starts a comment; and {@code :name}, {@code @name}, {@code #name} and
     * {@code $name} parameters (the name may contain {@code ::}) are blanked including a Tcl-style suffix
     * {@code (...)}, which runs to the next {@code )} across quotes and semicolons but not across whitespace.
     * Because SQLite's {@code sqlite3_exec} runs each statement before lexing the next, a token SQLite rejects (an
     * unterminated quoted region or bracket name, a stray {@code ]} after one, a parameter prefix without a name or
     * with an unterminated suffix) then blanks the statement containing it and all text after it instead of making
     * the reading invalid; so does a parameter that starts a statement, which SQLite rejects as a syntax error.</p>
     *
     * <p>With {@code oracleReading} (always combined with {@code tsqlHashReading}, as Oracle has no {@code #} comments),
     * an Oracle alternative-quoted literal {@code q'X...X'} / {@code nq'X...X'} (the closing delimiter of
     * <code>[ &#123; &lt; (</code> is <code>] &#125; &gt; )</code>) is blanked as one literal although it may contain {@code '}, block
     * comments do not nest, and a backtick is not a quote but a character that is blanked.</p>
     *
     * <p>With {@code tsqlHashReading}, no {@code #} starts a comment: SQL Server reads {@code #name},
     * {@code ##name} and even a lone {@code #} as (temp-table) names, so each {@code #} outside quotes and
     * comments normally becomes {@code _},
     * except a single-line MyBatis {@code #{...}} marker whose body is a plain parameter expression (no quote,
     * comment or statement delimiter) and a {@code #} that opens a statement, which keeps its comment reading unless
     * it names a T-SQL label ({@code #x:}, {@code #:}; see {@link #tsqlHashLabelColon(String, int)}): such a label is
     * blanked and the rest of its line is read as the statement it labels. Before a decimal the hash becomes
     * an operator to preserve the number boundary.</p>
     *
     * @param sql the source SQL
     * @param tokenizerConfig separator rules for the scan
     * @param noEscapeQuotes bit mask of quote kinds for which backslashes are ordinary characters
     * @param mysqlCommentRules whether {@code --} must meet the MySQL comment rule
     * @param memo shared scan state for this input, or {@code null}
     * @param reading {@code READING_DEFAULT} or a combination of the dialect reading bits {@code READING_MYSQL}
     *        ({@code mysqlReading}), {@code READING_H2} ({@code h2Reading}), {@code READING_SQLITE}
     *        ({@code sqliteReading}), {@code READING_ORACLE} ({@code oracleReading}), {@code READING_TSQL_HASH}
     *        ({@code tsqlHashReading}), {@code READING_NESTED_COMMENTS}, {@code READING_FLAT_COMMENTS}, and
     *        {@code READING_LF_DASH_COMMENTS}; only
     *        {@code READING_H2 | READING_TSQL_HASH} (H2's MSSQLServer and Oracle modes), {@code READING_ORACLE | READING_TSQL_HASH}
     *        (also with {@code READING_TYPED_EMPTY_LITERAL} for leading keywords),
     *        {@code READING_NESTED_COMMENTS | READING_TSQL_HASH} (SQL Server) and
     *        {@code READING_LF_DASH_COMMENTS | READING_NESTED_COMMENTS}, optionally with {@code READING_TSQL_HASH}
     *        (CockroachDB), are combined
     * @return the masked SQL, or {@code null} if a quoted region, bracket identifier, dollar quote or block
     *         comment is unterminated or a block comment contains a nested {@code /*} (never for {@code mysqlReading}
     *         or {@code sqliteReading}; nesting is allowed for {@code h2Reading} and {@code READING_NESTED_COMMENTS}
     *         and ends the comment at the first {@code *}{@code /} for {@code oracleReading})
     */
    private static String maskQuotedRegionsForClassification(final String sql, final TokenizerConfig tokenizerConfig, final int noEscapeQuotes,
            final boolean mysqlCommentRules, final HashScanMemo memo, final int reading) {
        return maskQuotedRegionsForClassification(sql, tokenizerConfig, noEscapeQuotes, mysqlCommentRules, memo, reading, null);
    }

    private static String maskQuotedRegionsForClassification(final String sql, final TokenizerConfig tokenizerConfig, final int noEscapeQuotes,
            final boolean mysqlCommentRules, final HashScanMemo memo, final int reading, final boolean[] bracketsClosedOut) {
        final boolean mysqlReading = (reading & READING_MYSQL) != 0;
        final boolean h2Reading = (reading & READING_H2) != 0;
        final boolean nestedComments = h2Reading || (reading & READING_NESTED_COMMENTS) != 0;
        final boolean flatComments = (reading & READING_FLAT_COMMENTS) != 0;
        final boolean sqliteReading = (reading & READING_SQLITE) != 0;
        final boolean oracleReading = (reading & READING_ORACLE) != 0;
        final boolean tsqlHashReading = (reading & READING_TSQL_HASH) != 0;
        final boolean lfDashComments = (reading & READING_LF_DASH_COMMENTS) != 0;
        // MySQL and SQLite execute the statements before one that fails to lex.
        final boolean statementsBeforeLexErrorRun = mysqlReading || sqliteReading;
        final boolean bracketsArePunctuation = (noEscapeQuotes & BRACKET_PUNCT_AXIS) != 0;
        char[] masked = null;
        final int len = sql.length();
        int index = 0;
        int statementStart = 0; // statementsBeforeLexErrorRun: start of the statement after the last top-level ';'
        int leadingEnd = 0; // tsqlHashReading: end of the whitespace and comments leading the current statement
        int previousBracket = -1; // bracketsArePunctuation: the last '[' masked, which bounds the look-back for its '('
        int bracketDepth = 0; // bracketsArePunctuation: tracks open '[' count outside quotes/comments when requested
        int sqliteStatementLead = -1; // sqliteReading: first token position of the current statement (-1: not yet computed)
        // Tracks the end of a closed dollar-quoted literal so immediately adjacent dollar quotes ("$$a$$$$b$$") are
        // still recognized as opening at a token boundary instead of being glued to the preceding closing '$'.
        int dollarBoundary = -1;
        SingleLineMarkerScanner markers = null;

        while (index < len) {
            final char ch = sql.charAt(index);
            int markerEnd = -1;

            if (ch == '#' && index + 1 < len && sql.charAt(index + 1) == '{') {
                if (markers == null) {
                    markers = new SingleLineMarkerScanner();
                }
                markerEnd = markers.end(sql, index + 2);
            }

            if (oracleReading && ch == '`') {
                // Oracle has no backtick-quoted names; blank the character so the scanners downstream cannot read one.
                masked = maskRange(sql, masked, index, index + 1);
            } else if (oracleReading && ch == '\'' && isOracleAlternativeQuoteStart(sql, index)
                    && ((reading & READING_TYPED_EMPTY_LITERAL) == 0 || sql.charAt(index + 1) != '\'')) {
                final int endIndex = oracleAlternativeQuoteEnd(sql, index);
                if (endIndex < 0) {
                    return null;
                }

                masked = maskRange(sql, masked, index + 1, endIndex - 1);
                index = endIndex;
                continue;
            } else if (ch == '\'' || ch == '"' || ch == '`') {
                // Each quote character follows its own escape convention (MySQL: '...' escapes, `...` never
                // does; PostgreSQL: "..." never escapes, E'...' always does), so vary them independently.
                final boolean backslashEscapes = (noEscapeQuotes & quoteAxisBit(ch)) == 0 || ch == '\'' && !mysqlReading
                        && (noEscapeQuotes & (ESCAPE_STRING_AXIS | BYTE_STRING_AXIS)) != 0 && (noEscapeQuotes & stringPrefixAxis(sql, index)) != 0;
                final int close = quotedTokenEndIndex(sql, index + 1, ch, backslashEscapes);
                if (close == len) {
                    if (statementsBeforeLexErrorRun) {
                        return new String(maskRange(sql, masked, statementStart, len));
                    }
                    return null;
                }

                final int endIndex = close + 1;
                masked = maskRange(sql, masked, index + 1, endIndex - 1);
                index = endIndex;
                continue;
            } else if ((ch == '[' || ch == ']') && bracketsArePunctuation) {
                // Hide the bracket itself so the downstream scanners cannot re-read it as a T-SQL identifier.
                masked = maskRange(sql, masked, index, index + 1);

                if (ch == '[' && followsOpeningParenthesis(sql, index, previousBracket)) {
                    // A blank would leave a name such as "([Delete Flag], 0)" reading as a statement nested in the
                    // parentheses. ',' separates tokens in every scanner and joins no operator.
                    masked[index] = ',';
                }

                if (ch == '[') {
                    bracketDepth++;
                    previousBracket = index;
                } else if (bracketDepth > 0) {
                    bracketDepth--;
                }
            } else if (mysqlReading
                    && (ch == '#' && markerEnd < 0 || ch == '-' && index + 1 < len && sql.charAt(index + 1) == '-' && isMySqlDashCommentStart(sql, len, index))
                    || (sqliteReading || lfDashComments) && ch == '-' && index + 1 < len && sql.charAt(index + 1) == '-') {
                // MySQL/MariaDB end '#' and "-- " comments, and SQLite and CockroachDB every "--" comment, only at '\n' (a
                // lone '\r' stays inside the comment), unlike the scanners downstream, so blank the whole comment here for them.
                final int start = index;

                while (index < len && sql.charAt(index) != ENTER) {
                    index++;
                }

                masked = maskRange(sql, masked, start, index);
                continue;
            } else if (h2Reading && ch == '/' && index + 1 < len && sql.charAt(index + 1) == '/') {
                final int start = index;

                while (index < len && sql.charAt(index) != ENTER && sql.charAt(index) != ENTER_2) {
                    index++;
                }

                masked = maskRange(sql, masked, start, index);
                continue;
            } else if (h2Reading && ch == '$' && index + 1 < len && sql.charAt(index + 1) == '$'
                    && (index == dollarBoundary || !continuesH2Token(sql, index))) {
                final int close = sql.indexOf("$$", index + 2);
                if (close < 0) {
                    return null;
                }

                masked = maskRange(sql, masked, index + 1, isGluedToDollarQuoteEnd(sql, close + 2) ? close + 2 : close + 1);
                index = close + 2;
                dollarBoundary = index;
                continue;
            } else if (nestedComments && ch == '/' && index + 1 < len && sql.charAt(index + 1) == '*') {
                // H2, PostgreSQL and SQL Server nest block comments. Blank the whole comment so the (non-nesting)
                // scanners downstream cannot end it at an inner "*/".
                final int start = index;
                int level = 1;
                index += 2;

                while (level > 0) {
                    if (index + 1 >= len) {
                        return null;
                    }

                    if (sql.charAt(index) == '*' && sql.charAt(index + 1) == '/') {
                        level--;
                        index += 2;
                    } else if (sql.charAt(index) == '/' && sql.charAt(index + 1) == '*') {
                        level++;
                        index += 2;
                    } else {
                        index++;
                    }
                }

                masked = maskRange(sql, masked, start, index);
                continue;
            } else if (ch == '$' && !mysqlReading && (noEscapeQuotes & DOLLAR_QUOTE_AXIS) != 0) {
                final int endIndex = index == dollarBoundary ? dollarQuoteEndAtBoundary(sql, index) : dollarQuoteEnd(sql, index);
                if (endIndex < 0) {
                    return null;
                }
                if (endIndex > 0) {
                    masked = maskRange(sql, masked, index + 1, isGluedToDollarQuoteEnd(sql, endIndex) ? endIndex : endIndex - 1);
                    index = endIndex;
                    dollarBoundary = index;
                    continue;
                }
            } else if (ch == '[') {
                // SQLite has no "]]" escape: its bracket name ends at the first ']', and a ']' right after it is an
                // illegal token.
                final int close = sqliteReading ? sql.indexOf(']', index + 1) : bracketIdentifierEndIndex(sql, index + 1);
                if (close < 0 || close == len || sqliteReading && close + 1 < len && sql.charAt(close + 1) == ']') {
                    if (sqliteReading) {
                        return new String(maskRange(sql, masked, statementStart, len));
                    }
                    return null;
                }

                final int endIndex = close + 1;
                masked = maskRange(sql, masked, index + 1, endIndex - 1);
                index = endIndex;
                continue;
            } else if (sqliteReading && (ch == ':' || ch == '@' || ch == '#' || ch == '$' && (index == 0 || !isByteLexerIdentifierChar(sql.charAt(index - 1))))
                    && !(ch == '#' && markerEnd >= 0)) {
                // SQLite reads each of these as a parameter prefix (never '#' as a comment, never "::" as a cast), and a
                // Tcl-style "(...)" suffix swallows everything up to its ')': ":a(') ; DELETE FROM t ; --'" runs the DELETE.
                if (sqliteStatementLead < 0) {
                    sqliteStatementLead = skipSqliteWhitespaceAndComments(sql, statementStart);
                }

                final int endIndex = sqliteParameterEnd(sql, index);

                // A parameter cannot start a statement: SQLite reports a syntax error there and runs nothing from that
                // statement on, so a MySQL comment such as "#fetch users" leading a statement hides nothing.
                if (endIndex < 0 || sqliteStatementLead == index) {
                    return new String(maskRange(sql, masked, statementStart, len));
                }

                // Blank the prefix too: a '#' left visible would read as a comment to the scanners downstream.
                masked = maskRange(sql, masked, index, endIndex);
                index = endIndex;
                continue;
            } else if (ch == ':'
                    && (index == 0 || sql.charAt(index - 1) != ':' && !(tokenizerConfig.semicolonlessBatches && isTsqlLabelChar(sql.charAt(index - 1))))
                    && index + 1 < len && isParameterIdentifierStart(sql.codePointAt(index + 1))) {
                // With batches on (T-SQL), "lbl:DELETE" (also "x#:DELETE") is a statement label followed by a statement,
                // not a named parameter, so a ':' glued to a preceding word does not mask the word after it.
                final int start = ++index;

                while (index < len) {
                    final int codePoint = sql.codePointAt(index);

                    // Exclude identifier-ignorable control/format characters (e.g. U+0001, U+200B, U+FEFF)
                    // so ":a\u0001INTO t" cannot swallow a following SQL keyword into the masked parameter name.
                    if (codePoint == '_' || Character.isUnicodeIdentifierPart(codePoint) && !Character.isIdentifierIgnorable(codePoint)) {
                        index += Character.charCount(codePoint);
                    } else if (codePoint == '.' && index + 1 < len && isParameterIdentifierStart(sql.codePointAt(index + 1))) {
                        index++;
                    } else {
                        break;
                    }
                }

                masked = maskRange(sql, masked, start, index);
                continue;
            } else if (ch == '#' && index + 1 < len && sql.charAt(index + 1) == '{') {
                final int endIndex = markerEnd;

                // A MySQL reader sees "#{" as a line comment that ends at the line break, so a marker
                // spanning lines must not hide the text after that break.
                // SQL Server (H2 MSSQLServer/Oracle modes) has no such markers: there '#' is a name character and
                // "{...}" plain text, so only a body that can be nothing but a parameter expression stays hidden.
                if (endIndex >= 0 && (!tsqlHashReading || isPlainMarkerBody(sql, index + 2, endIndex))) {
                    masked = maskRange(sql, masked, index + 2, endIndex);
                    index = endIndex + 1;
                    continue;
                }

                if (tsqlHashReading) {
                    if (masked == null) {
                        masked = sql.toCharArray();
                    }

                    masked[index] = '_';
                }
            } else if (ch == '-' && index + 1 < len && sql.charAt(index + 1) == '-') {
                if (!mysqlCommentRules || isMySqlDashCommentStart(sql, len, index)) {
                    index += 2;

                    while (index < len && sql.charAt(index) != ENTER && sql.charAt(index) != ENTER_2) {
                        index++;
                    }

                    continue;
                }

                // The general scanners treat every "--" as a line comment. Break a pair that is
                // not a comment under MySQL/MariaDB rules so following executable text stays visible.
                masked = maskRange(sql, masked, index, index + 1);
            } else if (ch == '#' && tsqlHashReading) {
                if (leadingEnd <= index) {
                    // Only inspect the prefix through this '#'. Scanning all later hash lines and restarting after
                    // every label made a chain of statement-leading labels quadratic.
                    leadingEnd = skipLeadingWhitespaceAndComments(sql, leadingEnd, index + 1, tokenizerConfig, memo);
                }

                if (leadingEnd > index) {
                    final int labelColon = tsqlHashLabelColon(sql, index);

                    if (labelColon >= 0) {
                        // A T-SQL name may start with '#', so a statement-leading "#x:" or "#:" is a label, and the statement
                        // after it runs ("SELECT 1; #x: DELETE FROM t"). Blank the label, leaving that statement's own
                        // leading word for the gates, and look for another label or leading '#' after it. Fail-closed:
                        // a MySQL comment line that merely looks like a label ("#todo: delete later") then exposes its
                        // text, as the gates already reject a "lbl:" or a "# (delete later)" comment that a T-SQL reading
                        // exposes.
                        masked = maskRange(sql, masked, index, labelColon + 1);
                        index = labelColon + 1;
                        leadingEnd = index;
                        continue;
                    }

                    // Keep the default MySQL interpretation of a leading hash line. Batch mode
                    // checks identifier-shaped names as SQL, including temporary procedure names.
                    do {
                        index++;
                    } while (index < len && sql.charAt(index) != ENTER && sql.charAt(index) != ENTER_2);

                    // The bounded look-ahead stopped inside this comment; resume leading-context checks after its body.
                    leadingEnd = index;
                    continue;
                }

                // An identifier character, not a blank: "a#b" stays one name and "SELECT a # INTO x" keeps its INTO.
                if (masked == null) {
                    masked = sql.toCharArray();
                }

                // A hash can also be a PostgreSQL operator. Preserve numeric and positional-parameter boundaries
                // in "a#1INTO t" and "a#$1INTO t", or the underscore used for a name would hide INTO after them.
                final boolean beforeNumericOrParam = startsDecimal(sql, index + 1)
                        || index + 1 < len && sql.charAt(index + 1) == '$' && startsDecimal(sql, index + 2);
                masked[index] = beforeNumericOrParam ? '+' : '_';
            } else if (ch == '#' && isClassificationHashCommentStart(sql, len, index, tokenizerConfig, memo)) {
                do {
                    index++;
                } while (index < len && sql.charAt(index) != ENTER && sql.charAt(index) != ENTER_2);

                continue;
            } else if (ch == '/' && index + 1 < len && sql.charAt(index + 1) == '*') {
                final int start = index;
                index += 2;

                while (index + 1 < len && !(sql.charAt(index) == '*' && sql.charAt(index + 1) == '/')) {
                    if (!(mysqlReading || sqliteReading || oracleReading || flatComments) && sql.charAt(index) == '/' && sql.charAt(index + 1) == '*') {
                        // PostgreSQL and SQL Server nest block comments, MySQL, SQLite and Oracle do not: the comment's
                        // extent is dialect-dependent, so fail closed rather than pick one reading.
                        return null;
                    }
                    index++;
                }

                if (index + 1 >= len) {
                    if (sqliteReading) {
                        // SQLite reads an unterminated block comment as a comment running to the end of the text, so
                        // the statement before it is complete and runs.
                        return new String(maskRange(sql, masked, start, len));
                    }
                    if (mysqlReading) {
                        return new String(maskRange(sql, masked, statementStart, len));
                    }
                    return null;
                }

                index += 2;
                continue;
            } else if (ch == ';') {
                statementStart = index + 1;
                leadingEnd = index + 1;
                sqliteStatementLead = -1;
            }

            index++;
        }

        if (bracketsClosedOut != null) {
            bracketsClosedOut[0] = bracketDepth == 0;
        }
        return masked == null ? sql : new String(masked);
    }

    /**
     * Whether only whitespace and block comments separate the character at {@code index} from a preceding {@code '('}.
     * The look-back stops at {@code lowerBound} (the previous bracket, exclusive), which keeps a text full of brackets
     * and comment closers linear; a line comment or an earlier stop leaves the answer {@code false} (fail closed).
     */
    private static boolean followsOpeningParenthesis(final String sql, final int index, final int lowerBound) {
        int i = index - 1;

        while (i > lowerBound) {
            final char ch = sql.charAt(i);

            if (isLenientWhitespace(ch)) {
                i--;
            } else if (ch == '/' && i - 1 > lowerBound && sql.charAt(i - 1) == '*') {
                int open = i - 3;

                while (open > lowerBound && !(sql.charAt(open) == '/' && sql.charAt(open + 1) == '*')) {
                    open--;
                }

                if (open <= lowerBound) {
                    return false;
                }

                i = open - 1;
            } else {
                return ch == '(';
            }
        }

        return false;
    }

    /** Skips SQLite whitespace and comments: {@code --} comments end only at {@code \n}, block comments do not nest. */
    private static int skipSqliteWhitespaceAndComments(final String sql, int index) {
        final int len = sql.length();

        while (index < len) {
            final char ch = sql.charAt(index);

            if (isSqliteWhitespace(ch)) {
                index++;
            } else if (ch == '-' && index + 1 < len && sql.charAt(index + 1) == '-') {
                final int end = sql.indexOf(ENTER, index + 2);
                index = end < 0 ? len : end + 1;
            } else if (ch == '/' && index + 1 < len && sql.charAt(index + 1) == '*') {
                final int end = sql.indexOf("*/", index + 2);
                index = end < 0 ? len : end + 2;
            } else {
                break;
            }
        }

        return index;
    }

    private static int quoteAxisBit(final char quote) {
        return quote == '\'' ? 1 : quote == '"' ? 2 : 4;
    }

    /**
     * Whether {@code sql[fromIndex, toIndex)} can only be a MyBatis parameter expression body
     * ({@code name}, {@code a.b[0]}, {@code  x, jdbcType=VARCHAR }): nothing that could open or close a statement,
     * quote or comment in a dialect that reads the text literally.
     */
    private static boolean isPlainMarkerBody(final String sql, final int fromIndex, final int toIndex) {
        for (int i = fromIndex; i < toIndex; i++) {
            final char ch = sql.charAt(i);

            if (!(isIdentifierChar(ch) || Character.isWhitespace(ch) || ch == '.' || ch == ',' || ch == '=' || ch == '[' || ch == ']')) {
                return false;
            }
        }

        return true;
    }

    /**
     * Finds a marker's closing '}' before any line break. Failed openers can overlap ("#{#{..."), so the next
     * delimiter or end-of-input is reused for all starts up to it instead of searching the remaining text again.
     * One instance belongs to one masking pass and its SQL string.
     */
    private static final class SingleLineMarkerScanner {
        private int searchedFrom = -1;
        private int boundary;

        int end(final String sql, final int fromIndex) {
            if (searchedFrom < 0 || fromIndex < searchedFrom || fromIndex > boundary) {
                searchedFrom = fromIndex;
                boundary = fromIndex;

                while (boundary < sql.length()) {
                    final char ch = sql.charAt(boundary);
                    if (ch == '}' || ch == ENTER || ch == ENTER_2) {
                        break;
                    }
                    boundary++;
                }
            }

            return boundary < sql.length() && sql.charAt(boundary) == '}' ? boundary : -1;
        }
    }

    /**
     * {@link #ESCAPE_STRING_AXIS} and {@link #BYTE_STRING_AXIS} only matter once {@code '...'} is read without
     * backslash escapes (PostgreSQL with standard_conforming_strings); otherwise the combination duplicates another mode.
     */
    private static boolean isSkippedLexicalMode(final int mode, final int axes) {
        return (mode & ~axes) != 0 || (mode & (ESCAPE_STRING_AXIS | BYTE_STRING_AXIS)) != 0 && (mode & 1) == 0;
    }

    /** The MySQL and standard readings of string literals differ only at an escaped single or double quote. */
    static boolean hasBackslashEscapedQuote(final String sql) {
        return (backslashQuoteAxes(sql) & (quoteAxisBit('\'') | quoteAxisBit('"'))) != 0;
    }

    /** Bits of the quote characters whose backslash-escape reading can change a closing delimiter. */
    private static int backslashQuoteAxes(final String sql) {
        int axes = 0;
        // Match quotedTokenEndIndex: only an odd backslash run immediately before a quote can
        // change its meaning. Each unnecessary bit would double the full-statement scans.
        for (int start = sql.indexOf('\\'); start >= 0 && axes != ALL_QUOTE_AXES;) {
            int end = start + 1;
            while (end < sql.length() && sql.charAt(end) == '\\') {
                end++;
            }
            if (end == sql.length()) {
                break;
            }
            final char next = sql.charAt(end);
            if (((end - start) & 1) != 0 && (next == '\'' || next == '"' || next == SK._BACKTICK)) {
                axes |= quoteAxisBit(next);
            }
            start = sql.indexOf('\\', end + 1);
        }
        return axes;
    }

    // Dialect reading bits of maskQuotedRegionsForClassification. The full-statement read checks use
    // non-default dialects only as vetoes. Leading-verb checks can also resolve a verb in these readings.
    private static final int READING_DEFAULT = 0;
    private static final int READING_MYSQL = 1;
    private static final int READING_H2 = 2;
    private static final int READING_SQLITE = 4;
    private static final int READING_TSQL_HASH = 8;
    private static final int READING_ORACLE = 16;
    private static final int READING_NESTED_COMMENTS = 32; // PostgreSQL/SQL Server: block comments nest (implied by READING_H2)
    private static final int READING_LF_DASH_COMMENTS = 64; // CockroachDB: every "--" comment ends only at '\n'
    // Leading-keyword scans agree with tokenization and CYCLE on PostgreSQL's q'' and nq''.
    // The full-statement checks still consider an apostrophe used as an Oracle delimiter.
    private static final int READING_TYPED_EMPTY_LITERAL = 128;
    // MySQL/SQLite/Oracle: block comments end at the first "*/" even when a nested "/*" appears inside.
    // Used by leading-keyword classification so flat and nesting readings can be compared for agreement.
    private static final int READING_FLAT_COMMENTS = 256;
    private static final int[] NESTED_COMMENT_READINGS = { READING_NESTED_COMMENTS };
    private static final int[] NESTED_COMMENT_AND_TSQL_HASH_READINGS = { READING_NESTED_COMMENTS, READING_NESTED_COMMENTS | READING_TSQL_HASH };

    private static final int ALL_QUOTE_AXES = 7; // backslash-escape axes of ', " and `
    private static final int BRACKET_PUNCT_AXIS = 8; // PostgreSQL ARRAY[...] / subscripts: '[' is not a quote
    private static final int DOLLAR_QUOTE_AXIS = 16; // PostgreSQL $tag$...$tag$
    // PostgreSQL E'...' always honors backslash escapes, but SQL Server and MySQL (NO_BACKSLASH_ESCAPES) read E'\' as
    // the identifier E followed by the complete string '\'; check both readings.
    private static final int ESCAPE_STRING_AXIS = 32;
    // CockroachDB b'...' (a byte string) honors backslash escapes too, but PostgreSQL's B'...' (a bit string) does not.
    // Its own axis, so that E'...' escaping while B'...' stays plain (PostgreSQL) is read as well as the reverse.
    private static final int BYTE_STRING_AXIS = 64;

    private static int lexicalAxes(final String sql) {
        final int backslashAxes = backslashQuoteAxes(sql);
        return backslashAxes | (hasAmbiguousBracketRegion(sql) ? BRACKET_PUNCT_AXIS : 0) | (sql.indexOf('$') >= 0 ? DOLLAR_QUOTE_AXIS : 0)
                | ((backslashAxes & 1) != 0 ? stringPrefixAxes(sql) : 0);
    }

    /** {@link #ESCAPE_STRING_AXIS} and/or {@link #BYTE_STRING_AXIS} for the prefixed {@code '...'} literals {@code sql} holds. */
    private static int stringPrefixAxes(final String sql) {
        int axes = 0;

        for (int quote = sql.indexOf('\''); quote >= 0 && axes != (ESCAPE_STRING_AXIS | BYTE_STRING_AXIS); quote = sql.indexOf('\'', quote + 1)) {
            axes |= stringPrefixAxis(sql, quote);
        }

        return axes;
    }

    /**
     * A T-SQL bracket identifier and a PostgreSQL array bracket end at the same ']' and hide nothing executable
     * unless the bracketed text contains a nested '[', a doubled "]]", a quote, or a comment/dollar-quote/parameter
     * delimiter, or an opening parenthesis in a subscript (including a subquery in a later ARRAY element).
     * A standalone bracket can also begin with a statement keyword and contain {@code RETURNING}, or
     * with a query keyword ({@code SELECT}, {@code WITH}, {@code VALUES}, {@code TABLE}) and contain {@code (}
     * (CockroachDB runs {@code [WITH x AS (DELETE ...) SELECT ...]} and {@code [INSERT ... RETURNING ...]} as statement
     * sources, and that reading shows their nested parts to the scanners; see also
     * {@link #containsBracketedDataChangeStatement}). Only then is the second (bracket-as-punctuation) reading worth
     * checking, which keeps plain identifiers such as [into], [delete], [Update Date] or [Update Date (UTC)] accepted
     * (in the punctuation reading the semicolon-less batch splitter would take that UPDATE for a new statement).
     */
    private static boolean hasAmbiguousBracketRegion(final String sql) {
        for (int open = sql.indexOf('['); open >= 0; open = sql.indexOf('[', open + 1)) {
            final int close = bracketIdentifierEndIndex(sql, open + 1);
            if (close >= sql.length()) {
                // An unclosed '[' is a lexical error under bracket-quoted identifiers but ordinary punctuation
                // under H2 Oracle / PostgreSQL / MySQL modes, so both readings must be checked.
                return true;
            }
            int first = open + 1;

            while (first < close && (isLenientWhitespace(sql.charAt(first)) || sql.charAt(first) == '(')) {
                first++;
            }

            final int firstEnd = first < close && Character.isLetter(sql.charAt(first)) ? identifierEnd(sql, first) : first;
            final boolean statementKeywordFirst = firstEnd > first && isBracketStatementKeyword(sql, first, firstEnd);
            // A data-change verb region is a statement source only with RETURNING (containsBracketedDataChangeStatement checks
            // it on the raw text); a query region can hide a data-modifying CTE in its parentheses.
            final boolean queryKeywordFirst = statementKeywordFirst
                    && !(matchesToken(sql, first, firstEnd, "INSERT", false) || matchesToken(sql, first, firstEnd, "UPDATE", false)
                            || matchesToken(sql, first, firstEnd, "DELETE", false) || matchesToken(sql, first, firstEnd, "UPSERT", false));

            // A standalone [(DELETE ...)] can be a delimited column name. Only expose
            // parenthesized statements here when the bracket can follow an array expression.
            int before = open - 1;
            while (before >= 0 && isLenientWhitespace(sql.charAt(before))) {
                before--;
            }
            final boolean array = QueryUtil.mayStartArrayAccess(sql, open) || before >= 0 && sql.charAt(before) == ']';
            for (int i = open + 1; i < close; i++) {
                final char ch = sql.charAt(i);

                if (ch == '(' && (queryKeywordFirst || array || startsParenthesizedQuery(sql, i + 1, close))
                        || statementKeywordFirst && (ch == 'R' || ch == 'r') && !isIdentifierChar(sql.charAt(i - 1))
                                && matchesToken(sql, i, identifierEnd(sql, i), "RETURNING", false)) {
                    return true;
                }

                switch (ch) {
                    case '[', ']', '\'', '"', '`', '$', '-', '/', '#', '{' -> {
                        return true;
                    }
                    default -> {
                    }
                }
            }
        }
        return false;
    }

    // Parenthesized queries also occur in spaced ARRAY constructors and after a closed subscript.
    private static boolean startsParenthesizedQuery(final String sql, int start, final int close) {
        while (start < close && isLenientWhitespace(sql.charAt(start))) {
            start++;
        }
        if (start >= close || !Character.isLetter(sql.charAt(start))) {
            return false;
        }
        final int end = identifierEnd(sql, start);
        return matchesToken(sql, start, end, "SELECT", false) || matchesToken(sql, start, end, "WITH", false);
    }

    /** A word that can start a statement CockroachDB runs as a {@code [...]} source, or a query hiding one. */
    private static boolean isBracketStatementKeyword(final String sql, final int start, final int end) {
        return matchesToken(sql, start, end, "SELECT", false) || matchesToken(sql, start, end, "WITH", false) || matchesToken(sql, start, end, "INSERT", false)
                || matchesToken(sql, start, end, "UPDATE", false) || matchesToken(sql, start, end, "DELETE", false)
                || matchesToken(sql, start, end, "UPSERT", false) || matchesToken(sql, start, end, "VALUES", false)
                || matchesToken(sql, start, end, "TABLE", false);
    }

    /**
     * Returns the index just past the closing {@code $tag$}, 0 if no dollar quote opens here, or -1 if unterminated.
     * The tag follows PostgreSQL's lexer ({@code dolq_start}/{@code dolq_cont}) and pgJDBC's statement splitter: an
     * ASCII letter, {@code _} or ANY non-ASCII character (not only letters: {@code $}, a euro sign and {@code $} form a
     * tag), then also ASCII digits. A {@code $} glued to a preceding identifier character continues that identifier
     * instead, and there that includes {@code $} and every non-ASCII character (a euro sign followed by {@code $$} is a
     * name, not a quote opener). The rule is applied after a digit as well, as pgJDBC's splitter does, although the
     * PostgreSQL server ends a number before {@code $} and reads {@code 1$$...$$} as a number and a dollar quote: that
     * is a syntax error, and in simple-query mode the server parses the whole string before running any of it.
     * The character at {@code index} must be a {@code $}.
     */
    static int dollarQuoteEnd(final String sql, final int index) {
        return dollarQuoteEnd(sql, index, dollarQuoteTagEnd(sql, index, false));
    }

    /** Only a complete pair delimits a literal. A lone dollar tag can be part of an identifier. */
    static int parameterDollarQuoteEnd(final String sql, final int index) {
        return parameterDollarQuoteEnd(sql, index, null);
    }

    static int parameterDollarQuoteEnd(final String sql, final int index, final QuoteScanMemo memo) {
        return parameterDollarQuoteEnd(sql, index, dollarQuoteTagEnd(sql, index, false), memo);
    }

    /**
     * {@link #parameterDollarQuoteEnd(String, int, QuoteScanMemo)} for a {@code $} known to lie at a token boundary
     * (such as immediately after the closing tag of an adjacent dollar-quoted literal).
     */
    static int parameterDollarQuoteEndAtBoundary(final String sql, final int index, final QuoteScanMemo memo) {
        return parameterDollarQuoteEnd(sql, index, dollarQuoteTagEndAtBoundary(sql, index), memo);
    }

    private static int parameterDollarQuoteEnd(final String sql, final int index, final int tagEnd, final QuoteScanMemo memo) {
        if (tagEnd < 0) {
            return 0;
        }
        if (memo == null || sql.length() <= MAX_LOCAL_QUOTE_SCAN) {
            return Math.max(0, dollarQuoteEnd(sql, index, tagEnd));
        }
        // Only index the source after a failed search. Closing tags can follow a word,
        // and adjacent candidates can share a dollar, so inspect every consecutive pair.
        if (memo.lastDollarTags == null) {
            final int end = dollarQuoteEnd(sql, index, tagEnd);
            if (end >= 0) {
                return end;
            }
            memo.lastDollarTags = new HashMap<>();
            for (int i = sql.indexOf('$'); i >= 0;) {
                final int j = sql.indexOf('$', i + 1);
                if (j < 0) {
                    break;
                }
                // Only index spans that can spell a dollar tag, avoiding copying arbitrary SQL between distant '$'.
                if (isDollarQuoteTagBody(sql, i + 1, j)) {
                    memo.lastDollarTags.put(dollarQuoteTag(sql, i, j), i);
                }
                i = j;
            }
            return 0;
        }
        final String tag = dollarQuoteTag(sql, index, tagEnd);
        return memo.lastDollarTags.getOrDefault(tag, -1) > tagEnd ? sql.indexOf(tag, tagEnd + 1) + tag.length() : 0;
    }

    private static String dollarQuoteTag(final String sql, final int index, final int tagEnd) {
        return tagEnd == index + 1 ? "$$" : sql.substring(index, tagEnd + 1);
    }

    static boolean isDollarQuoteTagBody(final String sql, final int start, final int end) {
        if (start == end) {
            return true;
        }
        if (!isDollarQuoteTagStart(sql.charAt(start))) {
            return false;
        }
        for (int k = start + 1; k < end; k++) {
            final char ch = sql.charAt(k);
            if (!isDollarQuoteTagStart(ch) && !isAsciiDigit(ch)) {
                return false;
            }
        }
        return true;
    }

    static boolean startsWithDollarQuoteOpener(final String token) {
        return token.length() >= 2 && token.charAt(0) == '$' && parameterDollarQuoteEnd(token, 0) > 0;
    }

    /** {@link #dollarQuoteEnd(String, int)} for the opening tag that ends at {@code tagEnd} ({@code -1}: no opening tag). */
    private static int dollarQuoteEnd(final String sql, final int index, final int tagEnd) {
        if (tagEnd < 0) {
            return 0;
        }
        final String tag = dollarQuoteTag(sql, index, tagEnd);
        final int close = sql.indexOf(tag, tagEnd + 1);
        return close < 0 ? -1 : close + tag.length();
    }

    /**
     * Returns the index of the {@code $} that ends the opening {@code $tag$} of a PostgreSQL dollar quote at
     * {@code index} (see {@link #dollarQuoteEnd(String, int)}), or -1 if no dollar quote opens there. Only the opener
     * is read; the closing tag is not looked for. With {@code h2Boundaries}, a {@code $} also opens a quote after a
     * non-ASCII character that cannot be part of an H2 name, such as a Unicode space: PostgreSQL glues the {@code $} to
     * the name the character belongs to, but H2 reads the character as a separator.
     */
    static int dollarQuoteTagEnd(final String sql, final int index, final boolean h2Boundaries) {
        if (index > 0 && isByteLexerIdentifierChar(sql.charAt(index - 1))) {
            final int previous = sql.codePointBefore(index);
            if (!h2Boundaries || previous < 0x80 || Character.isJavaIdentifierPart(previous)) {
                return -1;
            }
        }
        return dollarQuoteTagEndAtBoundary(sql, index);
    }

    /**
     * Reads the opening {@code $tag$} of a PostgreSQL dollar quote starting at {@code index}, assuming the caller has
     * already verified that {@code index} lies at a token boundary (for example immediately after a closing dollar tag).
     */
    static int dollarQuoteTagEndAtBoundary(final String sql, final int index) {
        if (index >= sql.length() || sql.charAt(index) != '$') {
            return -1;
        }
        int tagEnd = index + 1;
        if (tagEnd < sql.length() && isDollarQuoteTagStart(sql.charAt(tagEnd))) {
            do {
                tagEnd++;
            } while (tagEnd < sql.length() && (isDollarQuoteTagStart(sql.charAt(tagEnd)) || isAsciiDigit(sql.charAt(tagEnd))));
        }
        return tagEnd < sql.length() && sql.charAt(tagEnd) == '$' ? tagEnd : -1;
    }

    /**
     * {@link #dollarQuoteEnd(String, int)} for a {@code $} known to lie at a token boundary, such as
     * immediately after the closing tag of a preceding dollar-quoted literal.
     */
    static int dollarQuoteEndAtBoundary(final String sql, final int index) {
        return dollarQuoteEnd(sql, index, dollarQuoteTagEndAtBoundary(sql, index));
    }

    /**
     * {@link #dollarQuoteEnd(String, int, boolean)} for a {@code $} known to lie at a token boundary, such as
     * immediately after the closing tag of a preceding dollar-quoted literal.
     */
    static int dollarQuoteEndAtBoundary(final String sql, final int index, final boolean h2) {
        if (!h2) {
            return dollarQuoteEnd(sql, index, dollarQuoteTagEndAtBoundary(sql, index));
        }
        if (!sql.startsWith("$$", index)) {
            return 0;
        }
        final int close = sql.indexOf("$$", index + 2);
        return close < 0 ? -1 : close + 2;
    }

    /**
     * {@link #dollarQuoteEnd(String, int)} for the query builders: their comment, terminator and alias scanners and the
     * rendering of raw expressions, which must find every opener the target may read. With {@code h2}, H2's rules: only
     * the untagged {@code $$...$$} form, opened by a {@code $$} that does not continue an H2 name
     * ({@link #continuesH2Token}). Otherwise PostgreSQL's rules, widened to every opener H2 reads as well: a {@code $}
     * after a non-ASCII character that cannot be part of an H2 name (a Unicode space, for one) opens a quote too, which
     * PostgreSQL would glue to a name. The builders also emit such a space glued to a word as a plain space. The character
     * at {@code index} must be a {@code $}.
     *
     * @param sql the text to scan
     * @param index the index of the {@code $} that may open a dollar quote
     * @param h2 whether H2's rules apply
     * @return the index just past the closing tag, 0 if no dollar quote opens at {@code index}, or -1 if it is unterminated
     */
    static int dollarQuoteEnd(final String sql, final int index, final boolean h2) {
        if (!h2) {
            return dollarQuoteEnd(sql, index, dollarQuoteTagEnd(sql, index, true));
        }
        if (!isH2DollarQuoteOpener(sql, index)) {
            return 0;
        }
        final int close = sql.indexOf("$$", index + 2);
        return close < 0 ? -1 : close + 2;
    }

    /**
     * Whether a dollar quote opens anywhere in {@code sql} under the rules of {@link #dollarQuoteEnd(String, int, boolean)},
     * whether or not it is closed. Only the openers are read, so the check is linear in the length of {@code sql}.
     */
    static boolean containsDollarQuoteOpener(final String sql, final boolean h2) {
        for (int i = sql.indexOf('$'); i >= 0; i = sql.indexOf('$', i + 1)) {
            if (h2 ? isH2DollarQuoteOpener(sql, i) : dollarQuoteTagEnd(sql, i, true) >= 0) {
                return true;
            }
        }
        return false;
    }

    /** Whether an H2 {@code $$...$$} string opens at {@code index}: a {@code $$} that does not continue an H2 name. */
    private static boolean isH2DollarQuoteOpener(final String sql, final int index) {
        return sql.startsWith("$$", index) && !continuesH2Token(sql, index);
    }

    /** PostgreSQL {@code dolq_start}: an ASCII letter, {@code _} or any non-ASCII character. */
    private static boolean isDollarQuoteTagStart(final char ch) {
        return ch >= 0x80 || ch == '_' || ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z';
    }

    /**
     * Whether a word is glued to the dollar-quoted literal that ends just before {@code end}. Masking keeps a literal's
     * outer {@code $} characters (the scanners, such as the {@code UESCAPE} clause, rely on them), but a closing
     * {@code $} followed by a name character must be blanked: the scanners read {@code $} as a name character, so
     * {@code $$x$$INTO} would become the single name {@code $INTO} and hide PostgreSQL's {@code SELECT ... INTO}.
     */
    private static boolean isGluedToDollarQuoteEnd(final String sql, final int end) {
        return end < sql.length() && isByteLexerIdentifierChar(sql.charAt(end));
    }

    /**
     * An identifier character for the byte-oriented PostgreSQL ({@code ident_cont}) and SQLite ({@code IdChar}) lexers:
     * ASCII letters and digits, {@code _}, {@code $}, and every non-ASCII character (each of its UTF-8 bytes is
     * {@code >= 0x80}), whether or not Java considers it a letter.
     */
    private static boolean isByteLexerIdentifierChar(final char ch) {
        return isDollarQuoteTagStart(ch) || isAsciiDigit(ch) || ch == '$';
    }

    /**
     * Whether the {@code $} at {@code index} continues an H2 name token (so a {@code $$} there is not a dollar quote):
     * H2 reads every Java identifier-part character, {@code $} and currency symbols such as the euro sign included, as
     * part of a name, and the identifier-ignorable control characters up to {@code ' '} as part of a name only inside
     * one (at a token start they are whitespace). A {@code #} counts too: it continues names in H2's MSSQLServer/Oracle
     * modes and is a syntax error in the others. A digit counts as well, although H2 ends a number before {@code $}
     * ({@code SELECT 1$$a$$} is a syntax error at the {@code $$}), so the classification of what follows a number is
     * moot: H2 runs nothing after a number directly followed by a string.
     */
    private static boolean continuesH2Token(final String sql, final int index) {
        int i = index;

        while (i > 0 && sql.charAt(i - 1) <= ' ' && Character.isIdentifierIgnorable(sql.charAt(i - 1))) {
            i--;
        }

        if (i == 0) {
            return false;
        }

        final int previous = sql.codePointBefore(i);
        return previous == '#' || previous > ' ' && Character.isJavaIdentifierPart(previous);
    }

    /**
     * Returns the end of the SQLite parameter token ({@code :name}, {@code @name}, {@code #name} or {@code $name}) whose
     * prefix is at {@code index}, or -1 if SQLite rejects it as an illegal token (no name, or an unterminated suffix).
     * As in SQLite's tokenizer, the name consists of SQLite identifier characters and {@code ::} pairs, and may end
     * with a Tcl-style suffix {@code (...)} that runs to the next {@code )} (quotes, comment openers and semicolons
     * included) but not across whitespace.
     */
    private static int sqliteParameterEnd(final String sql, final int index) {
        final int len = sql.length();
        int nameLength = 0;
        int i = index + 1;

        while (i < len) {
            final char ch = sql.charAt(i);

            if (isByteLexerIdentifierChar(ch)) {
                nameLength++;
                i++;
            } else if (ch == '(' && nameLength > 0) {
                do {
                    i++;
                } while (i < len && !isSqliteWhitespace(sql.charAt(i)) && sql.charAt(i) != ')');

                return i < len && sql.charAt(i) == ')' ? i + 1 : -1;
            } else if (ch == ':' && i + 1 < len && sql.charAt(i + 1) == ':') {
                i += 2;
            } else {
                break;
            }
        }

        return nameLength > 0 ? i : -1;
    }

    /** SQLite's {@code sqlite3Isspace}: ASCII space, tab, line feed, vertical tab, form feed and carriage return. */
    private static boolean isSqliteWhitespace(final char ch) {
        return ch == ' ' || ch >= '\t' && ch <= '\r';
    }

    /**
     * Whether the text contains, anywhere, what SQLite could read as a parameter with a Tcl-style {@code (...)} suffix
     * ({@code :a(}, {@code @a(}, {@code #a(} or {@code $a(}), whose extent differs from every other reading.
     */
    private static boolean containsSqliteParameterSuffix(final String sql) {
        if (sql.indexOf('(') < 0) {
            return false;
        }

        final int len = sql.length();
        int parameterEnd = -1; // end of the last complete parameter name scanned

        for (int i = 0; i < len; i++) {
            final char ch = sql.charAt(i);

            // A ':' right after another ':' starts a SQLite token only where a parameter ended (":a::" + ":b(..."): the
            // second ':' of a PostgreSQL cast ("x::numeric(10,2)") follows a lone ':', which SQLite already rejects.
            if (ch == ':' && i > 0 && sql.charAt(i - 1) == ':' && i != parameterEnd) {
                continue;
            }

            if (ch == ':' || ch == '@' || ch == '#' || ch == '$') {
                boolean named = false;
                int j = i + 1;

                while (j < len) {
                    if (isByteLexerIdentifierChar(sql.charAt(j))) {
                        named = true;
                        j++;
                    } else if (sql.charAt(j) == ':' && j + 1 < len && sql.charAt(j + 1) == ':') {
                        j += 2;
                    } else {
                        break;
                    }
                }

                if (named && j < len && sql.charAt(j) == '(') {
                    return true;
                }

                if (named) {
                    parameterEnd = j;
                }

                // A prefix inside the run just scanned would end at the same position with a shorter name.
                i = Math.max(i, j - 1);
            }
        }

        return false;
    }

    /**
     * Whether the {@code '} at {@code quoteIndex} opens an Oracle alternative-quoted literal: it directly follows a
     * {@code q}/{@code Q} (optionally preceded by {@code n}/{@code N}) that starts a word, and is followed by a
     * delimiter other than space, tab or a line break.
     */
    static boolean isOracleAlternativeQuoteStart(final String sql, final int quoteIndex) {
        if (quoteIndex == 0 || quoteIndex + 1 >= sql.length()) {
            return false;
        }

        final char q = sql.charAt(quoteIndex - 1);
        final char delimiter = sql.charAt(quoteIndex + 1);

        if (q != 'q' && q != 'Q' || delimiter == ' ' || delimiter == '\t' || delimiter == ENTER || delimiter == ENTER_2) {
            return false;
        }

        int prefixStart = quoteIndex - 1;

        if (prefixStart > 0 && (sql.charAt(prefixStart - 1) == 'n' || sql.charAt(prefixStart - 1) == 'N')) {
            prefixStart--;
        }

        if (prefixStart == 0) {
            return true;
        }

        // A typed literal can have a type name ending in q or nq. Looking back one UTF-16 unit
        // would split a supplementary letter, and a combining mark can continue the name too.
        // Exclude identifier-ignorable characters (e.g. U+FEFF BOM, U+200B, ASCII controls) so a
        // leading BOM or zero-width space never hides an Oracle alternative-quoted literal.
        final int previous = sql.codePointBefore(prefixStart);
        return previous != '#' && previous != '$' && !(Character.isUnicodeIdentifierPart(previous) && !Character.isIdentifierIgnorable(previous));
    }

    /**
     * Returns the index just past the Oracle alternative-quoted literal whose opening {@code '} is at {@code quoteIndex}
     * (see {@link #isOracleAlternativeQuoteStart(String, int)}), or -1 if it is unterminated. The literal ends at the
     * first closing delimiter followed by {@code '}; the closing delimiter of <code>[ &#123; &lt; (</code> is <code>] &#125; &gt; )</code>, of any
     * other character that character itself.
     */
    static int oracleAlternativeQuoteEnd(final String sql, final int quoteIndex) {
        final int delimiter = sql.codePointAt(quoteIndex + 1);
        final int closingDelimiter = switch (delimiter) {
            case '[' -> ']';
            case '{' -> '}';
            case '<' -> '>';
            case '(' -> ')';
            default -> delimiter;
        };
        final int width = Character.charCount(closingDelimiter);
        for (int close = sql.indexOf(closingDelimiter, quoteIndex + 1 + width); close >= 0; close = sql.indexOf(closingDelimiter, close + width)) {
            if (close + width < sql.length() && sql.charAt(close + width) == '\'') {
                return close + width + 1;
            }
        }

        return -1;
    }

    /**
     * Whether the Oracle reading is needed: the text contains a {@code q'} that can open an alternative-quoted literal.
     * A {@code q} (or {@code nq}) right after a {@code '} does not count: it is either the content of a literal such as
     * {@code 'q'} or glued to the literal before it, where two adjacent literals are an Oracle syntax error anyway.
     */
    private static boolean containsOracleAlternativeQuote(final String sql) {
        for (int quote = sql.indexOf('\''); quote >= 0; quote = sql.indexOf('\'', quote + 1)) {
            if (isOracleAlternativeQuoteStart(sql, quote)) {
                int prefixStart = quote - 1;

                if (prefixStart > 0 && (sql.charAt(prefixStart - 1) == 'n' || sql.charAt(prefixStart - 1) == 'N')) {
                    prefixStart--;
                }

                if (prefixStart == 0 || sql.charAt(prefixStart - 1) != '\'') {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * The lexical axis of the literal prefix before the {@code '} at {@code quoteIndex}: {@link #ESCAPE_STRING_AXIS} for a
     * PostgreSQL escape-string constant {@code E'...'}, {@link #BYTE_STRING_AXIS} for a CockroachDB byte-string constant
     * {@code b'...'} (both honor backslash escapes regardless of standard_conforming_strings; {@code b'\''} is one literal
     * there, holding a quote), or {@code 0}. The prefix letter must not continue a name.
     */
    private static int stringPrefixAxis(final String sql, final int quoteIndex) {
        // PostgreSQL's byte-oriented lexer treats '$' and every non-ASCII byte as identifier
        // continuations. A type ending in $E, a combining mark plus E, etc. has no escape prefix.
        if (quoteIndex <= 0 || quoteIndex > 1 && isByteLexerIdentifierChar(sql.charAt(quoteIndex - 2))) {
            return 0;
        }

        final char prefix = sql.charAt(quoteIndex - 1);

        return prefix == 'E' || prefix == 'e' ? ESCAPE_STRING_AXIS : prefix == 'B' || prefix == 'b' ? BYTE_STRING_AXIS : 0;
    }

    /** Whether this quote follows a standalone PostgreSQL E prefix. */
    static boolean isSqlEscapeStringPrefix(final String sql, final int quoteIndex) {
        return stringPrefixAxis(sql, quoteIndex) == ESCAPE_STRING_AXIS;
    }

    /** Whether this quote follows a standalone B prefix (a byte or bit literal, depending on dialect). */
    static boolean isSqlByteStringPrefix(final String sql, final int quoteIndex) {
        return stringPrefixAxis(sql, quoteIndex) == BYTE_STRING_AXIS;
    }

    private static boolean isParameterIdentifierStart(final int codePoint) {
        return codePoint == '_' || Character.isUnicodeIdentifierStart(codePoint);
    }

    /** Allocate the masked copy only if a region actually needs hiding. */
    private static char[] maskRange(final String sql, char[] chars, final int fromIndex, final int toIndex) {
        if (fromIndex >= toIndex) {
            return chars;
        }
        int index = fromIndex;
        if (chars == null) {
            // Remasking quoted interiors commonly changes nothing. Keep the original String and null-array sentinel
            // until a character actually needs replacing; callers that immediately write a delimiter mask one here.
            while (index < toIndex && (sql.charAt(index) == ' ' || sql.charAt(index) == ENTER || sql.charAt(index) == ENTER_2)) {
                index++;
            }
            if (index == toIndex) {
                return null;
            }
            chars = sql.toCharArray();
        }
        for (; index < toIndex; index++) {
            if (chars[index] != ENTER && chars[index] != ENTER_2) {
                chars[index] = ' ';
            }
        }
        return chars;
    }

    private static HashScanMemo hashScanMemo(final String sql) {
        // A "*/" needs the memo too: it holds the block-comment opener table of skipBackwardWhitespaceAndBlockComments.
        // Without '#' or "--" its line-comment pass finds no comment, so the classification is the same as without one.
        // Classification can make several complete passes; retain exact-size lazy tables rather than repeatedly growing them.
        return sql.indexOf('#') >= 0 || sql.indexOf("--") >= 0 || sql.indexOf("*/") >= 0 ? new HashScanMemo(sql, true) : null;
    }

    /**
     * Reports whether SQL contains a MySQL/MariaDB executable block comment outside a quoted region
     * or another comment. MySQL executes {@code /*! ... *}{@code /}; MariaDB additionally executes
     * {@code /*M! ... *}{@code /}. The classification predicates reject these comments wholesale rather than
     * attempting to parse their optional version prefix and dialect-specific body. Ordinary block
     * comments and optimizer hints ({@code /*+ ... *}{@code /}) remain inert for this check.
     */
    private static boolean containsExecutableBlockComment(final String sql, final TokenizerConfig tokenizerConfig, final boolean mysqlCommentRules,
            final HashScanMemo memo) {
        // Every executable comment ("/*!" or "/*M!") contains '!' (see mayContainWordIgnoreCase for why a cheap prefilter is exact here).
        if (sql.indexOf('!') < 0) {
            return false;
        }

        for (int index = 0, len = sql.length(); index < len; index++) {
            final char ch = sql.charAt(index);

            if (ch == '\'' || ch == '"' || ch == '`') {
                index = skipQuotedLiteral(sql, index, ch) - 1;
            } else if (ch == '[') {
                index = skipBracketQuotedIdentifier(sql, index) - 1;
            } else if (ch == '-' && index + 1 < len && sql.charAt(index + 1) == '-' && (!mysqlCommentRules || isMySqlDashCommentStart(sql, len, index))) {
                index += 2;

                while (index < len && sql.charAt(index) != ENTER && sql.charAt(index) != ENTER_2) {
                    index++;
                }
            } else if (ch == '#' && isClassificationHashCommentStart(sql, len, index, tokenizerConfig, memo)) {
                do {
                    index++;
                } while (index < len && sql.charAt(index) != ENTER && sql.charAt(index) != ENTER_2);
            } else if (ch == '/' && index + 1 < len && sql.charAt(index + 1) == '*') {
                final boolean mysqlExecutable = index + 2 < len && sql.charAt(index + 2) == '!';
                final boolean mariaDbExecutable = index + 3 < len && (sql.charAt(index + 2) == 'M' || sql.charAt(index + 2) == 'm')
                        && sql.charAt(index + 3) == '!';

                if (mysqlExecutable || mariaDbExecutable) {
                    return true;
                }

                index += 2;

                while (index + 1 < len && !(sql.charAt(index) == '*' && sql.charAt(index + 1) == '/')) {
                    index++;
                }

                index = Math.min(index + 1, len);
            }
        }

        return false;
    }

    /** MySQL/MariaDB recognize {@code --} as a comment only before ASCII whitespace/control or end-of-input. */
    private static boolean isMySqlDashCommentStart(final String sql, final int len, final int index) {
        return index + 2 >= len || sql.charAt(index + 2) <= ' ' || sql.charAt(index + 2) == '\u007F';
    }

    /**
     * {@link #isHashCommentStart(String, int, int, TokenizerConfig, HashScanMemo)} for the classification scanners.
     * With semicolon-less batches (the T-SQL setting) an identifier-shaped {@code #name} or {@code ##name} is a
     * temp-table name even where the temp-table heuristic cannot anchor it ({@code WHERE #t.c = ...}), exactly as
     * {@link #hasOnlyAllowedTopLevelStatements} reads it; every scanner must agree, or a quote on that line that one
     * of them skips as comment text could hide from it what another one scans as SQL.
     */
    private static boolean isClassificationHashCommentStart(final String sql, final int len, final int index, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        // This batch rule alone decides the name case. Avoid building the hash-context memo
        // for a long list of temporary tables when no heuristic can change the result.
        return !(tokenizerConfig.semicolonlessBatches && index + 1 < len && isTsqlLabelChar(sql.charAt(index + 1)))
                && isHashCommentStart(sql, len, index, tokenizerConfig, memo);
    }

    /**
     * Verifies the leading verb of every semicolon-delimited top-level statement. This is an
     * allowlist complement to the more detailed mutation/clause scanners: an unknown command must
     * not become "safe" merely because its verb is absent from their finite mutation keyword list.
     * Semicolons inside quoted regions, comments, or bracket identifiers do not split a statement.
     * A {@code ';'} splits regardless of parenthesis depth (consistent with {@link #containsStatementStartMutationVerb}
     * and {@link #containsProcedureInvocation}): a {@code ';'} inside parentheses is never valid in
     * the modelled lexicon, so one seen there can only come from unmodelled quoting (e.g. PostgreSQL
     * dollar-quoting) or invalid SQL, and an unbalanced {@code '('} must not hide a later statement
     * such as {@code SELECT $$($$; GRANT ...} from the allowlist. Only the semicolon-less batch split
     * tracks parenthesis depth, because a statement verb inside parentheses (a subquery, a function
     * argument) does not start a new statement; every {@code ';'} resets that depth.
     */
    private static boolean hasOnlyAllowedTopLevelStatements(final String sql, final TokenizerConfig tokenizerConfig, final boolean allowInsert,
            final HashScanMemo memo) {
        final int sqlLength = sql.length();
        final boolean batchMode = tokenizerConfig.semicolonlessBatches;
        int statementStart = 0;
        int index = 0;
        // Batch-mode state (unused otherwise): parenthesis depth, whether the current statement's own verb has
        // been seen, whether a parenthesized main statement can start here, and
        // the previous top-level word for the clause carve-outs (FOR UPDATE, the MERGE join hint).
        int depth = 0;
        boolean mainVerbSeen = false;
        boolean canStartMainGroup = true;
        int previousWordStart = -1;
        int previousWordEnd = -1;
        int gluedWordStart = -1; // where a word glued to a numeric literal ("1DELETE") starts

        while (index < sqlLength) {
            final char ch = sql.charAt(index);

            if (ch == '\'' || ch == '"' || ch == '`') {
                // Classification callers normally pass pre-masked SQL. Keep this helper fail-closed
                // if it is ever called directly with an unterminated quoted region.
                final int close = quotedTokenEndIndex(sql, index + 1, ch, true);
                if (close >= sqlLength) {
                    return false;
                }

                index = close + 1;
                // A quoted token sits between any clause keyword and a following verb ("FOR [seq] DELETE").
                previousWordStart = -1;
                canStartMainGroup = false;

                continue;
            } else if (ch == '[') {
                // Same fail-closed rule as for quoted literals: an unterminated bracket identifier
                // swallows everything after it, which would equally hide a trailing "; DELETE ...".
                final int close = bracketIdentifierEndIndex(sql, index + 1);
                if (close >= sqlLength) {
                    return false;
                }

                index = close + 1;
                previousWordStart = -1;
                canStartMainGroup = false;
                continue;
            } else if (ch == '-' && index + 1 < sqlLength && sql.charAt(index + 1) == '-') {
                index += 2;

                while (index < sqlLength && sql.charAt(index) != ENTER && sql.charAt(index) != ENTER_2) {
                    index++;
                }

                continue;
            } else if (ch == '#' && isClassificationHashCommentStart(sql, sqlLength, index, tokenizerConfig, memo)) {
                // '#' opens a comment only for MySQL/MariaDB. SQL Server reads "#name"/"##name" and even a lone '#'
                // as a (temp-table) name, as do H2's MSSQLServer and Oracle modes, and they execute the rest of that
                // line, so a '#' the temp-table heuristic could not anchor must not hide a following statement: any
                // ';' on the would-be comment line fails closed, whatever follows the '#' ("# note; x" included).
                // (With batch mode on, an identifier-shaped '#' is never a comment here: see
                // isClassificationHashCommentStart. Its line is scanned as SQL, so "..., #t2 DELETE FROM x" splits.)
                do {
                    index++;

                    if (index < sqlLength && sql.charAt(index) == ';') {
                        return false;
                    }
                } while (index < sqlLength && sql.charAt(index) != ENTER && sql.charAt(index) != ENTER_2);

                continue;
            } else if (ch == '/' && index + 1 < sqlLength && sql.charAt(index + 1) == '*') {
                index += 2;

                while (index + 1 < sqlLength && !(sql.charAt(index) == '*' && sql.charAt(index + 1) == '/')) {
                    index++;
                }

                index = Math.min(index + 2, sqlLength);
                continue;
            }

            if (ch == ';') {
                if (!isAllowedTopLevelStatement(sql, statementStart, index, tokenizerConfig, allowInsert, memo)) {
                    return false;
                }

                statementStart = index + 1;
                mainVerbSeen = false;
                canStartMainGroup = true;
                previousWordStart = -1;
                depth = 0;
            } else if (batchMode) {
                if (ch == '(') {
                    // Only a leading group or one following a completed CTE can contain the main verb.
                    // A missing previous word also occurs for a quoted CTE's column list and for nested
                    // calls in its body. Neither makes the INSERT following the CTE a second statement.
                    mainVerbSeen |= canStartMainGroup;
                    depth++;
                    previousWordStart = -1;
                    canStartMainGroup = false;
                } else if (ch == ')') {
                    final boolean closedDepthZeroGroup = depth == 1;
                    if (depth > 0) {
                        depth--;
                    }

                    previousWordStart = -1;
                    canStartMainGroup = closedDepthZeroGroup;
                } else if (depth == 0 && isNumericLiteralStart(sql, index)) {
                    // SQL Server ends a numeric literal at the first character that cannot continue it, so a word glued
                    // to it ("1DELETE", "1.UPDATE", "1e1EXEC") starts there. It also reads a bare exponent marker as
                    // part of the literal ("1e" is a float): take that split when it exposes a statement verb.
                    final int end = numericLiteralEnd(sql, index, false);
                    final int bareExponentEnd = numericLiteralEnd(sql, index, true);

                    gluedWordStart = bareExponentEnd != end && bareExponentEnd < sqlLength && Character.isLetter(sql.charAt(bareExponentEnd))
                            && isBatchStatementVerb(sql, bareExponentEnd, identifierEnd(sql, bareExponentEnd), sqlLength, tokenizerConfig, memo)
                                    ? bareExponentEnd
                                    : end;
                    previousWordStart = -1;
                    canStartMainGroup = false;
                    index = gluedWordStart;
                    continue;
                } else if (depth == 0 && Character.isLetter(ch) && (isWordStart(sql, index) || index == gluedWordStart
                // A standalone money sign may itself be a literal before a batch verb.
                        || index > 0 && sql.charAt(index - 1) == '$' && isWordStart(sql, index - 1)
                        || index >= 2 && sql.charAt(index - 1) == ':' && isTsqlLabelChar(sql.charAt(index - 2)))) {
                    final int end = identifierEnd(sql, index);

                    // A recursive CTE's SEARCH/CYCLE suffix can still be followed by a parenthesized main query.
                    if (!mainVerbSeen && canStartMainGroup && isCteBodySuffixKeyword(sql, index, end)) {
                        final int afterSuffix = skipCteBodySuffix(sql, index, tokenizerConfig, memo);

                        if (afterSuffix > index) {
                            previousWordStart = -1;
                            index = afterSuffix;
                            continue;
                        }
                    }

                    canStartMainGroup = false;

                    if (isBatchStatementVerb(sql, index, end, sqlLength, tokenizerConfig, memo)
                            && !isReservedWordQualifier(sql, index, end, tokenizerConfig, memo)) {
                        // The first verb of a statement is its own verb (also after a CTE list); a later one
                        // that is not part of a clause starts the next statement of a semicolon-less batch.
                        if (mainVerbSeen && !isBatchVerbClauseContext(sql, index, end, previousWordStart, previousWordEnd, tokenizerConfig, memo)) {
                            if (!isAllowedTopLevelStatement(sql, statementStart, index, tokenizerConfig, allowInsert, memo)) {
                                return false;
                            }

                            statementStart = index;
                        }

                        mainVerbSeen = true;
                    } else if (!mainVerbSeen && matchesToken(sql, index, end, "SELECT", false)) {
                        mainVerbSeen = true;
                    }

                    previousWordStart = index;
                    previousWordEnd = end;
                    index = end;
                    continue;
                } else if (!Character.isWhitespace(ch)) {
                    // The clause carve-out has its keyword IMMEDIATELY before the verb, so any other token
                    // clears it; otherwise "FOR = UPDATE t SET a = 1" would read the UPDATE as a FOR UPDATE clause.
                    previousWordStart = -1;
                    // Keep the same whitespace rules as the CTE scan between its body and a grouped main query.
                    canStartMainGroup = canStartMainGroup && isLenientWhitespace(ch);
                }
            }

            index++;
        }

        return isAllowedTopLevelStatement(sql, statementStart, sqlLength, tokenizerConfig, allowInsert, memo);
    }

    /**
     * Returns {@code true} when the word at {@code [start, end)} is a statement verb that opens a new statement of
     * a semicolon-less batch. {@code EXEC}/{@code EXECUTE}, the T-SQL control-flow words {@code IF}, {@code WHILE},
     * {@code WAITFOR} and {@code BEGIN}, and {@code COMMIT}/{@code ROLLBACK} count even when followed by {@code (};
     * every other verb followed by {@code (} is a function call ({@code TRUNCATE(x, 2)}, also across whitespace and
     * comments) and is ignored. The non-reserved {@code DISABLE}/{@code ENABLE} count only before {@code TRIGGER},
     * {@code COPY} only before {@code INTO}, {@code RENAME} only before {@code OBJECT} or {@code DATABASE} (Azure Synapse /
     * Fabric Warehouse), and {@code END} only before {@code CONVERSATION}. The Service Broker {@code RECEIVE}, {@code SEND} and {@code MOVE},
     * which SQL Server accepts only after a {@code ;} or at the start of a batch, count only as the next token after a
     * T-SQL label ({@code lbl:RECEIVE}; whitespace and comments between the colon and the word, as well as before the
     * colon when it is not glued to the verb as in {@code lbl : RECEIVE}, are skipped, as in
     * {@code lbl: SEND ON CONVERSATION @h}).
     */
    private static boolean isBatchStatementVerb(final String sql, final int start, final int end, final int sqlLength, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        // Reserved T-SQL words that open a statement which may continue with a '(' (the condition of
        // "IF (1=1) DISABLE TRIGGER ...", the body of "WAITFOR (RECEIVE ...)"). None is a function in T-SQL, so the
        // function-call rule below must not apply to them. MySQL's IF(a, b, c) function is therefore a split too;
        // batch mode is the T-SQL setting, where that function is spelled IIF. BEGIN also opens TRY/CATCH blocks,
        // transactions and "BEGIN DIALOG". ELSE and END are deliberately absent: they also belong to CASE
        // expressions, and a statement after them follows an IF or BEGIN that is already a split.
        // The non-reserved Service Broker RECEIVE (like SEND and MOVE) is absent too (see the label rule below): SQL
        // Server requires a ';' before a RECEIVE that does not start the batch, which the ';' split already handles
        // (and WAITFOR splits "WAITFOR (RECEIVE ...)"), so splitting at every RECEIVE would only reject columns, tables
        // and aliases named receive.
        final boolean alwaysVerb = switch (end - start) {
            case 2 -> matchesToken(sql, start, end, "IF", false);
            case 4 -> matchesToken(sql, start, end, "EXEC", false);
            case 5 -> matchesToken(sql, start, end, "WHILE", false) || matchesToken(sql, start, end, "BEGIN", false);
            case 6 -> matchesToken(sql, start, end, "COMMIT", false);
            case 7 -> matchesToken(sql, start, end, "EXECUTE", false) || matchesToken(sql, start, end, "WAITFOR", false);
            case 8 -> matchesToken(sql, start, end, "ROLLBACK", false);
            default -> false;
        };

        if (alwaysVerb) {
            return true;
        }

        // DISABLE and ENABLE are not reserved (a legal alias: "SELECT 1 x DISABLE"), but the reserved TRIGGER after
        // them can only continue a DISABLE/ENABLE TRIGGER statement.
        if (end - start == 7 && matchesToken(sql, start, end, "DISABLE", false) || end - start == 6 && matchesToken(sql, start, end, "ENABLE", false)) {
            final int next = skipLeadingWhitespaceAndComments(sql, end, tokenizerConfig, memo);

            return next < sqlLength && matchesToken(sql, next, identifierEnd(sql, next), "TRIGGER", false);
        }

        // Azure Synapse / Fabric Warehouse statements on non-reserved words: COPY INTO bulk-loads a table, and
        // RENAME OBJECT / RENAME DATABASE (optionally followed by "::") rename one. The reserved INTO, and OBJECT or
        // DATABASE in that position, cannot follow a column or alias named copy/rename, so only these pairs count.
        if (end - start == 4 && matchesToken(sql, start, end, "COPY", false)) {
            final int next = skipLeadingWhitespaceAndComments(sql, end, tokenizerConfig, memo);

            return next < sqlLength && matchesToken(sql, next, identifierEnd(sql, next), "INTO", false);
        }

        if (end - start == 6 && matchesToken(sql, start, end, "RENAME", false)) {
            final int next = skipLeadingWhitespaceAndComments(sql, end, tokenizerConfig, memo);

            if (next >= sqlLength) {
                return false;
            }

            final int nextEnd = identifierEnd(sql, next);

            return matchesToken(sql, next, nextEnd, "OBJECT", false) || matchesToken(sql, next, nextEnd, "DATABASE", false);
        }

        // END closes a CASE expression (or an IF/BEGIN block that is already a split), so a bare END cannot be a verb;
        // but "END CONVERSATION @h" is the Service Broker statement. CONVERSATION is not reserved, so this rejects the
        // (contrived) alias "CASE ... END conversation" too: fail closed.
        if (end - start == 3 && matchesToken(sql, start, end, "END", false)) {
            final int next = skipLeadingWhitespaceAndComments(sql, end, tokenizerConfig, memo);

            return next < sqlLength && matchesToken(sql, next, identifierEnd(sql, next), "CONVERSATION", false);
        }

        // A T-SQL label ("lbl:") starts a statement, and whether SQL Server's ';'-before-RECEIVE rule also covers a
        // RECEIVE right after one (whitespace and comments between them are skipped) cannot be verified here, so that
        // RECEIVE opens a statement (fail-closed). The same holds for the other non-reserved Service Broker statements
        // with that ';' rule that change data: SEND (ON CONVERSATION) queues a message and MOVE (CONVERSATION) regroups
        // a conversation. The colon must follow a label character (directly, or across whitespace/comments when the colon
        // is not glued directly to the verb; see isTsqlLabelChar): "x::receive" and a glued ":receive" parameter are no labels.
        if (end - start == 7 && matchesToken(sql, start, end, "RECEIVE", false)
                || end - start == 4 && (matchesToken(sql, start, end, "SEND", false) || matchesToken(sql, start, end, "MOVE", false))) {
            final int colon = skipBackwardWhitespaceAndComments(sql, start - 1, tokenizerConfig, memo);

            if (colon >= 1 && sql.charAt(colon) == ':') {
                if (isTsqlLabelChar(sql.charAt(colon - 1))) {
                    return true;
                }

                // Spaced T-SQL label ("lbl : RECEIVE"): only when ':' is not glued directly to the verb
                // (glued ":receive" after whitespace/operator is a named parameter, not a label).
                if (colon + 1 < start) {
                    final int beforeColon = skipBackwardWhitespaceAndComments(sql, colon - 1, tokenizerConfig, memo);
                    return beforeColon >= 0 && isTsqlLabelChar(sql.charAt(beforeColon));
                }
            }

            return false;
        }

        final boolean verb = switch (end - start) {
            // CALL is a procedure invocation, which the gates reject at a statement start, so it must open a
            // statement here too; unlike EXEC it always names its procedure separately ("CALL p(1)"), so the
            // function-call rule below still applies and "CALL(x)" stays a function.
            // The other T-SQL statement verbs below are reserved keywords in T-SQL, so none can be a bare alias or
            // column name there.
            case 3 -> matchesToken(sql, start, end, "ADD", false);
            case 4 -> matchesToken(sql, start, end, "DROP", false) || matchesToken(sql, start, end, "CALL", false)
                    || matchesToken(sql, start, end, "DENY", false) || matchesToken(sql, start, end, "KILL", false)
                    || matchesToken(sql, start, end, "DBCC", false) || matchesToken(sql, start, end, "BULK", false);
            case 5 -> matchesToken(sql, start, end, "MERGE", false) || matchesToken(sql, start, end, "ALTER", false)
                    || matchesToken(sql, start, end, "GRANT", false);
            case 6 -> matchesToken(sql, start, end, "DELETE", false) || matchesToken(sql, start, end, "UPDATE", false)
                    || matchesToken(sql, start, end, "INSERT", false) || matchesToken(sql, start, end, "CREATE", false)
                    || matchesToken(sql, start, end, "REVOKE", false) || matchesToken(sql, start, end, "BACKUP", false);
            case 7 -> matchesToken(sql, start, end, "RESTORE", false) || matchesToken(sql, start, end, "SETUSER", false);
            case 8 -> matchesToken(sql, start, end, "TRUNCATE", false) || matchesToken(sql, start, end, "SHUTDOWN", false);
            case 9 -> matchesToken(sql, start, end, "WRITETEXT", false);
            case 10 -> matchesToken(sql, start, end, "UPDATETEXT", false) || matchesToken(sql, start, end, "CHECKPOINT", false);
            case 11 -> matchesToken(sql, start, end, "RECONFIGURE", false);
            default -> false;
        };

        if (!verb) {
            return false;
        }

        // Skip comments too, or "TRUNCATE /* round */ (x, 2)" would not be recognized as the function call that
        // "TRUNCATE(x, 2)" is.
        final int next = skipLeadingWhitespaceAndComments(sql, end, tokenizerConfig, memo);

        return next >= sqlLength || sql.charAt(next) != '(';
    }

    /**
     * Returns {@code true} when the statement verb at {@code [verbStart, verbEnd)} is part of a clause rather than a
     * new statement: the {@code UPDATE} of {@code FOR UPDATE} ({@code FOR} is reserved in T-SQL, so it cannot be an
     * alias there), and the {@code MERGE} of a T-SQL join hint ({@code INNER MERGE JOIN}, {@code LEFT OUTER MERGE JOIN}):
     * preceded by a reserved join-type keyword and followed by the reserved {@code JOIN}, which can never be the target
     * of a {@code MERGE} statement. These are the clauses a SELECT the gates accept can contain.
     *
     * <p>Other clauses that end in a statement verb are deliberately not carved out, because they only occur in
     * statements that both gates reject anyway: {@code ON DUPLICATE KEY UPDATE} and {@code ON CONFLICT ... DO
     * UPDATE} are upserts, {@code WHEN [NOT] MATCHED THEN UPDATE/INSERT/DELETE} belongs to {@code MERGE}, and
     * {@code ON DELETE}/{@code ON UPDATE} to DDL. Splitting there costs nothing, whereas a carve-out keyed on a
     * word that T-SQL also accepts elsewhere hid a real statement: {@code SET NOCOUNT ON DELETE FROM t}, or
     * {@code ... ON conflict = 1 WHERE x = do UPDATE t SET ...} with {@code conflict} and {@code do} as column names.</p>
     */
    private static boolean isBatchVerbClauseContext(final String sql, final int verbStart, final int verbEnd, final int previousWordStart,
            final int previousWordEnd, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (previousWordStart < 0) {
            return false;
        }

        if (matchesToken(sql, verbStart, verbEnd, "UPDATE", false)) {
            return matchesToken(sql, previousWordStart, previousWordEnd, "FOR", false);
        }

        if (matchesToken(sql, verbStart, verbEnd, "MERGE", false) && (matchesToken(sql, previousWordStart, previousWordEnd, "INNER", false)
                || matchesToken(sql, previousWordStart, previousWordEnd, "OUTER", false) || matchesToken(sql, previousWordStart, previousWordEnd, "LEFT", false)
                || matchesToken(sql, previousWordStart, previousWordEnd, "RIGHT", false)
                || matchesToken(sql, previousWordStart, previousWordEnd, "FULL", false))) {
            final int next = skipLeadingWhitespaceAndComments(sql, verbEnd, tokenizerConfig, memo);
            return next < sql.length() && matchesToken(sql, next, identifierEnd(sql, next), "JOIN", false);
        }

        return false;
    }

    private static boolean isAllowedTopLevelStatement(final String sql, final int fromIndex, final int toIndex, final TokenizerConfig tokenizerConfig,
            final boolean allowInsert, final HashScanMemo sourceMemo) {
        // The two ordinary allowed verbs are both six characters. Match them in place so a trailing
        // semicolon does not force a copy of the entire statement. WITH, wrappers and comments still
        // need a statement-local scan, which cannot read into the next statement.
        int first = fromIndex;
        while (first < toIndex && Character.isWhitespace(sql.charAt(first))) {
            first++;
        }
        if (first == toIndex || toIndex - first >= 6 && isAllowedLeadingVerb(sql, first, first + 6, allowInsert)) {
            return true;
        }

        final String statement = sql.substring(fromIndex, toIndex);
        final HashScanMemo memo = statement == sql ? sourceMemo : hashScanMemo(statement);

        if (skipLeadingWhitespaceAndComments(statement, 0, tokenizerConfig, memo) >= statement.length()) {
            return true; // Empty statement (including comments only), e.g. a trailing semicolon.
        }

        final int leading = getLeadingQueryKeywordIndex(statement, tokenizerConfig, memo);
        return leading >= 0 && isAllowedLeadingVerb(statement, leading, identifierEnd(statement, leading), allowInsert);
    }

    private static boolean isAllowedLeadingVerb(final String sql, final int start, final int end, final boolean allowInsert) {
        return isLeadingVerbBoundary(sql, end)
                && (matchesAsciiKeyword(sql, start, end, "SELECT") || allowInsert && matchesAsciiKeyword(sql, start, end, "INSERT"));
    }

    private static boolean containsMutationQueryKeyword(final String sql, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        // containsStatementStartMutationVerb matches only at statement-start positions (start of SQL, after ';', a CTE
        // body's "AS (", or a data-change verb directly inside any '('), so the REPLACE(...)/TRUNCATE(...)
        // string/numeric FUNCTIONS -- which always appear mid-statement -- cannot false-positive here.
        return containsStatementStartMutationVerb(sql, tokenizerConfig, memo, false) || containsProcedureInvocation(sql, tokenizerConfig, memo);
    }

    /**
     * Detects procedure invocations only where a statement verb may begin. Besides standard
     * {@code CALL}, this recognizes the JDBC call escapes {@code {call ...}} and
     * {@code {? = call ...}}, plus SQL Server's {@code EXEC}/{@code EXECUTE}. Quoted text,
     * quoted identifiers, comments, larger identifier tokens, and function-like tokens appearing
     * after a statement's leading verb are ignored. INSERT additionally recognizes a procedure supplying
     * its rows, excluding target names, aliases and parenthesized column lists. A statement that opens with
     * a {@code WITH} list is read from the verb after that list.
     */
    private static boolean containsProcedureInvocation(final String sql, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (Strings.isEmpty(sql) || !mayContainWordIgnoreCase(sql, "CALL") && !mayContainWordIgnoreCase(sql, "EXEC")) {
            return false;
        }

        int index = 0;
        boolean canStartStatement = true;
        boolean insertStatement = false; // T-SQL "INSERT ... EXEC proc" invokes a procedure mid-statement
        int insertDepth = 0;
        // Inside the parenthesized TOP (...) expression: a SELECT there is no source.
        boolean insertTopExpression = false;
        // After an OUTPUT word: every parenthesized item of the OUTPUT list ("OUTPUT (SELECT 1), (SELECT 2)") precedes the
        // source, so a SELECT nested in any of them must not settle it, while a top-level SELECT/VALUES/DEFAULT still does.
        boolean insertOutputList = false;
        int previousInsertWordStart = -1;
        int previousInsertWordEnd = -1;
        int gluedWordStart = -1; // where an EXEC/EXECUTE word glued to a numeric literal ("1EXEC", "1eEXEC") starts

        while (index < sql.length()) {
            index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);

            if (index >= sql.length()) {
                break;
            }

            final char ch = sql.charAt(index);

            if (ch == '\'' || ch == '"' || ch == '`') {
                index = skipQuotedLiteral(sql, index, ch);
                canStartStatement = false;
                previousInsertWordStart = -1;
                continue;
            } else if (ch == '[') {
                index = skipBracketQuotedIdentifier(sql, index);
                canStartStatement = false;
                previousInsertWordStart = -1;
                continue;
            }

            if (canStartStatement) {
                if (ch == '(') {
                    index++;
                    continue;
                }

                if (ch == '{') {
                    if (isJdbcCallEscape(sql, index, tokenizerConfig, memo)) {
                        return true;
                    }

                    canStartStatement = false;
                    index++;
                    continue;
                }

                if (Character.isLetter(ch)) {
                    final int end = identifierEnd(sql, index);

                    if (matchesToken(sql, index, end, "WITH", false)) {
                        // Only a statement's first word is read as its verb, and for a CTE-prefixed statement that word
                        // is WITH: continue at the verb after the CTE list, so "WITH c AS (...) INSERT INTO c EXEC p"
                        // is read as the INSERT it is. A list that resolves no verb before the statement ends keeps the
                        // scan here, so the jump can never pass over a following statement.
                        final int mainStatement = findKeywordIndexAfterWithClause(sql, end, tokenizerConfig, memo, true);

                        if (mainStatement >= 0) {
                            index = mainStatement;
                            continue;
                        }
                    }

                    if (matchesToken(sql, index, end, "CALL", false) || matchesToken(sql, index, end, "EXEC", false)
                            || matchesToken(sql, index, end, "EXECUTE", false)) {
                        return true;
                    }

                    insertStatement = matchesToken(sql, index, end, "INSERT", false);
                    insertDepth = 0;
                    insertTopExpression = false;
                    insertOutputList = false;
                    previousInsertWordStart = index;
                    previousInsertWordEnd = end;
                    canStartStatement = false;
                    index = end;
                    continue;
                }
            } else if (insertStatement && insertDepth == 0 && isNumericLiteralStart(sql, index)) {
                // SQL Server ends a numeric literal at the first non-continuing char ("1EXEC", "1.5EXEC", "1.EXEC", "$1EXEC")
                // and also reads a bare exponent marker ("1e") as a float ("1eEXEC"); mirror hasOnlyAllowedTopLevelStatements.
                final int end = numericLiteralEnd(sql, index, false);
                final int bareExponentEnd = numericLiteralEnd(sql, index, true);

                if (bareExponentEnd != end && bareExponentEnd < sql.length() && Character.isLetter(sql.charAt(bareExponentEnd))) {
                    final int bareWordEnd = identifierEnd(sql, bareExponentEnd);
                    gluedWordStart = matchesToken(sql, bareExponentEnd, bareWordEnd, "EXEC", false)
                            || matchesToken(sql, bareExponentEnd, bareWordEnd, "EXECUTE", false) ? bareExponentEnd : end;
                } else {
                    gluedWordStart = end;
                }
                // Keep previousInsertWordStart when a numeric prefix is glued directly to a letter (e.g.
                // "INSERT INTO 1exec VALUES (1)") so valid target names/aliases in INSERT/INTO/AS slots stay allowed.
                if (gluedWordStart >= sql.length() || !Character.isLetter(sql.charAt(gluedWordStart))) {
                    previousInsertWordStart = -1;
                }
                index = gluedWordStart;
                continue;
            } else if (insertStatement && Character.isLetter(ch) && (isWordStart(sql, index) || index == gluedWordStart
            // A standalone T-SQL money sign '$' may precede EXEC/EXECUTE ("INSERT INTO t OUTPUT $EXEC('p')").
                    || index > 0 && sql.charAt(index - 1) == '$' && isWordStart(sql, index - 1))) {
                final int end = identifierEnd(sql, index);
                final boolean gluedToLiteral = index == gluedWordStart || index > 0 && sql.charAt(index - 1) == '$';

                if (!gluedToLiteral && insertDepth == 0 && matchesToken(sql, index, end, "TOP", false) && previousInsertWordStart >= 0
                        && matchesToken(sql, previousInsertWordStart, previousInsertWordEnd, "INSERT", false)) {
                    final int next = skipLeadingWhitespaceAndComments(sql, end, tokenizerConfig, memo);
                    insertTopExpression = next < sql.length() && sql.charAt(next) == '(';
                } else if (!gluedToLiteral && insertDepth == 0 && matchesToken(sql, index, end, "OUTPUT", false) && isAsciiWord(sql, index, end)
                        && isWordBoundary(sql, end) && !followsQualifierDot(sql, index, tokenizerConfig, memo)
                        && !isInsertTargetSlotWord(sql, previousInsertWordStart, previousInsertWordEnd)) {
                    // SQL Server's OUTPUT clause precedes the query source ("INSERT INTO t (a) OUTPUT (SELECT 1) EXEC p"),
                    // so a parenthesized subquery inside OUTPUT (...) must not settle the INSERT's source. Right after
                    // INSERT, INTO or AS the word names the target table or its alias instead ("INSERT INTO output SELECT ...").
                    // Do not set insertTopExpression here: an unparenthesized OUTPUT list ("OUTPUT INSERTED.a SELECT execute FROM s")
                    // has no closing ')' to clear it, while insertOutputList already guards parenthesized subqueries (insertDepth > 0).
                    insertOutputList = true;
                } else if (!gluedToLiteral
                        && (matchesToken(sql, index, end, "SELECT", false) || matchesToken(sql, index, end, "VALUES", false)
                                || matchesToken(sql, index, end, "DEFAULT", false))
                        && !insertTopExpression && !(insertOutputList && insertDepth > 0) && isAsciiWord(sql, index, end) && isWordBoundary(sql, end)
                        && !followsQualifierDot(sql, index, tokenizerConfig, memo)) {
                    // The INSERT's source is settled, so a later EXEC/EXECUTE word cannot be the procedure this
                    // INSERT feeds from; it is an ordinary identifier (PostgreSQL allows "execute" as a column
                    // name, so "INSERT INTO t SELECT execute FROM s" must stay accepted).
                    // A nested SELECT in TOP ((SELECT ...)) or OUTPUT ((SELECT ...)) does not settle the source, while a parenthesized
                    // query source does (including a later RETURNING column named execute).
                    insertStatement = false;
                } else if (insertDepth == 0 && (matchesToken(sql, index, end, "EXEC", false) || matchesToken(sql, index, end, "EXECUTE", false))
                        && !followsQualifierDot(sql, index, tokenizerConfig, memo)) {
                    // INSERT [INTO] names the target, and AS names its alias. Those identifier slots may be
                    // called exec/execute, as may columns inside (...); only a later top-level word is a call.
                    // A '.' after the word is decided by startsProcedureReference: it does not by itself make the
                    // word a qualifier, since SQL Server names a module with omitted leading parts as "..p" / ".dbo.p".
                    if (!isInsertTargetSlotWord(sql, previousInsertWordStart, previousInsertWordEnd)
                            && startsProcedureReference(sql, index, end, tokenizerConfig, memo)) {
                        return true; // INSERT [INTO] target [(columns)] EXEC[UTE] procedure (SQL Server)
                    }
                }

                previousInsertWordStart = index;
                previousInsertWordEnd = end;
                index = end;
                continue;
            }

            if (ch == ';') {
                canStartStatement = true;
                insertStatement = false;
                insertDepth = 0;
                insertTopExpression = false;
                insertOutputList = false;
                previousInsertWordStart = -1;
            } else if (!Character.isWhitespace(ch)) {
                canStartStatement = false;
                // Keep previousInsertWordStart when '$' is glued directly to a letter (e.g. "INSERT INTO $exec VALUES (1)")
                // so a target table or alias named "$exec" stays recognized as an INSERT/INTO/AS target slot.
                if (!(insertStatement && insertDepth == 0 && ch == '$' && index + 1 < sql.length() && Character.isLetter(sql.charAt(index + 1)))) {
                    previousInsertWordStart = -1;
                }

                if (insertStatement) {
                    if (ch == '(') {
                        insertDepth++;
                    } else if (ch == ')' && insertDepth > 0) {
                        insertDepth--;

                        // insertTopExpression covers only the parenthesized TOP (...) expression;
                        // insertOutputList keeps the OUTPUT items' parenthesized subqueries from settling the source.
                        if (insertDepth == 0) {
                            insertTopExpression = false;
                        }
                    }
                }
            }

            index++;
        }

        return false;
    }

    /**
     * Whether the INSERT word at {@code [start, end)} ({@code start < 0}: none) is {@code INSERT}, {@code INTO} or
     * {@code AS}, after which the next word names the target table or its alias rather than starting a clause.
     */
    private static boolean isInsertTargetSlotWord(final String sql, final int start, final int end) {
        return start >= 0 && isAsciiWord(sql, start, end) && isWordBoundary(sql, end) && (matchesToken(sql, start, end, "INSERT", false)
                || matchesToken(sql, start, end, "INTO", false) || matchesToken(sql, start, end, "AS", false));
    }

    /**
     * Whether the text after an INSERT's {@code EXEC}/{@code EXECUTE} word at {@code wordEnd} can name what SQL Server runs
     * there: a module name, variable or parameter binding, a bracketed or quoted name, or a parenthesized command string.
     * A word that ends the text, or is followed by {@code ;}, {@code ,}, {@code )}, a symbolic or SQL Server-reserved keyword operator,
     * a {@code CASE} expression boundary, a {@code ::} cast or {@code AS}, is a column instead.
     * That keeps MariaDB's {@code INSERT top (SELECT ...) RETURNING exec}, whose target
     * table named top reads like SQL Server's {@code INSERT TOP (...)} clause, and MySQL's {@code SET exec = 1} accepted.
     * A word followed by a name stays a call ({@code RETURNING exec alias} could equally be {@code TOP (SELECT ...)}, a
     * target table named returning and {@code EXEC procedure}). A word followed by {@code .} is decided by
     * {@link #startsLeadingDotProcedureReference}.
     */
    private static boolean startsProcedureReference(final String sql, final int wordStart, final int wordEnd, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        final int next = skipLeadingWhitespaceAndComments(sql, wordEnd, tokenizerConfig, memo);

        if (next >= sql.length()) {
            return false;
        }

        final char ch = sql.charAt(next);

        if (ch == '.') {
            return startsLeadingDotProcedureReference(sql, wordStart, next, NESTED_VERB_NONE, tokenizerConfig, memo);
        }

        if (Character.isLetter(ch)) {
            return !isReservedExpressionContinuation(sql, next);
        }

        // A binding can supply the procedure name or its return-status variable. Named parameters reach this scan with
        // their names masked, so ':' alone remains a candidate; only '::' establishes a cast of an EXEC column.
        if (ch == ':') {
            return next + 1 >= sql.length() || sql.charAt(next + 1) != ':';
        }

        return ";,)=<>+-*/%|&^!".indexOf(ch) < 0;
    }

    /**
     * Whether an INSERT's {@code EXEC}/{@code EXECUTE} word at {@code wordStart}, followed by the {@code .} at {@code dot},
     * runs a module named with omitted leading parts rather than qualifying a column of a table named exec. SQL Server
     * reserves EXEC and reads an empty part as the default database or schema, so {@code EXEC ..p}, {@code EXEC .dbo.p}
     * and {@code EXEC.dbo.p} all call {@code p}; treating every following {@code .} as a qualifier passed them through.
     *
     * <p>An empty name part ({@code ..}) is never a column reference, so it is a call. For a name chain
     * ({@code exec.a}, {@code exec . "a"}), what follows the chain decides, as for an unqualified word: an operator,
     * {@code ,}, {@code )}, {@code ::} or a reserved expression word makes it a column (MySQL {@code SET exec.a = 1},
     * MariaDB {@code RETURNING exec.a AS x}), as does {@code exec.*}. The end of the text, {@code ;}, a name, a binding
     * or a sign stays a call: {@code RETURNING exec.a} at the end reads equally as SQL Server's complete
     * {@code EXEC .a}, and a procedure argument may be a signed constant ({@code EXEC .dbo.p -1}). An {@code EXEC}
     * directly after an operator or {@code ,} is an expression operand, never INSERT's procedure source.</p>
     *
     * <p>The same test decides whether a nested data-change verb ({@code (DELETE .t OUTPUT ...)}) starts a statement on
     * a name with an omitted leading part. {@code NESTED_VERB_NONE} denotes a procedure, which can take a signed
     * argument. For nested statements, signs, subscripts and PostgreSQL operators continue a column. A bracketed
     * name immediately followed by the verb's own {@code USING}, {@code SET} or {@code OUTPUT} clause is
     * conservatively treated as part of a statement target.</p>
     */
    private static boolean startsLeadingDotProcedureReference(final String sql, final int wordStart, int index, final byte nestedVerb,
            final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        final int previous = skipBackwardWhitespaceAndComments(sql, wordStart - 1, tokenizerConfig, memo);

        if (previous >= 0 && "=<>+-*/%|&^!,".indexOf(sql.charAt(previous)) >= 0) {
            return false;
        }

        final int length = sql.length();

        while (index < length && sql.charAt(index) == '.') {
            index = skipLeadingWhitespaceAndComments(sql, index + 1, tokenizerConfig, memo);

            if (index >= length || sql.charAt(index) == '.') {
                return true; // an empty name part (or a dangling '.'): only a module name omits a part
            }

            final char ch = sql.charAt(index);

            if (ch == '*') {
                return false; // "exec.*": every column of a table named exec
            } else if (ch == '"' || ch == '`') {
                index = skipQuotedLiteral(sql, index, ch);
            } else if (ch == '[') {
                index = skipBracketQuotedIdentifier(sql, index);
            } else if (isIdentifierChar(ch)) {
                index = identifierEnd(sql, index);
            } else {
                return true; // not a name part a column reference can have: stay conservative
            }

            index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);
        }

        if (index >= length) {
            // A MySQL hash comment can mask the tail of "(delete.data #> ...)". With
            // no closing group a lone qualified name cannot complete nested DML.
            return nestedVerb == NESTED_VERB_NONE;
        }

        final char ch = sql.charAt(index);

        if (Character.isLetter(ch)) {
            // MERGE can give its target an explicit AS alias before USING.
            return nestedVerb == NESTED_VERB_MERGE && matchesToken(sql, index, identifierEnd(sql, index), SK.AS, false)
                    || !isReservedExpressionContinuation(sql, index);
        }

        if (ch == ':') {
            return index + 1 >= length || sql.charAt(index + 1) != ':';
        }

        if (ch == '[' && (nestedVerb == NESTED_VERB_MERGE || nestedVerb == NESTED_VERB_UPDATE || nestedVerb == NESTED_VERB_IMMEDIATE)) {
            // SQL Server MERGE allows a bracketed target alias with no AS or intervening whitespace.
            // For UPDATE and DELETE, reject the statement shape even if the dialect disallows
            // an alias here. Only inspect the next token so a later clause in a subquery
            // cannot turn a column subscript such as merge.x[1] into a statement target.
            final String clause = nestedVerb == NESTED_VERB_MERGE ? SK.USING : nestedVerb == NESTED_VERB_UPDATE ? SK.SET : "OUTPUT";
            final int afterBracket = skipLeadingWhitespaceAndComments(sql, skipBracketQuotedIdentifier(sql, index), tokenizerConfig, memo);
            return afterBracket < length && matchesToken(sql, afterBracket, identifierEnd(sql, afterBracket), clause, false);
        }

        // These continue a qualified expression, e.g. delete.x[1], delete.x ~ 'a', delete.doc @> '{}'.
        // A procedure can instead take a parameter or a signed argument after its name.
        if (nestedVerb != NESTED_VERB_NONE && ("+-[~?".indexOf(ch) >= 0 || isOperatorPair(sql, index)
        // The SQL Server identifier reading replaces '#' in '#>' with '_'.
                || ch == '_' && sql.startsWith("_>", index) || ch == '#' && index + 1 < length && ">-#".indexOf(sql.charAt(index + 1)) >= 0)) {
            return false;
        }
        return "=<>*/%|&^!,)".indexOf(ch) < 0;
    }

    /**
     * Whether the word at {@code index} continues an expression and is reserved in SQL Server, so it can be neither an
     * unquoted procedure name nor a procedure argument. Other words (including DIV/XOR) are kept as possible references.
     */
    private static boolean isReservedExpressionContinuation(final String sql, final int index) {
        final int end = identifierEnd(sql, index);

        if (!isAsciiWord(sql, index, end) || !isWordBoundary(sql, end)) {
            return false;
        }

        return matchesToken(sql, index, end, "AS", false) || matchesToken(sql, index, end, "IS", false) || matchesToken(sql, index, end, "NOT", false)
                || matchesToken(sql, index, end, "IN", false) || matchesToken(sql, index, end, "BETWEEN", false) || matchesToken(sql, index, end, "LIKE", false)
                || matchesToken(sql, index, end, "AND", false) || matchesToken(sql, index, end, "OR", false) || matchesToken(sql, index, end, "COLLATE", false)
                || matchesToken(sql, index, end, "WHEN", false) || matchesToken(sql, index, end, "THEN", false) || matchesToken(sql, index, end, "ELSE", false)
                || matchesToken(sql, index, end, "END", false);
    }

    private static boolean isJdbcCallEscape(final String sql, final int openingBraceIndex, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        int index = skipLeadingWhitespaceAndComments(sql, openingBraceIndex + 1, tokenizerConfig, memo);

        if (index < sql.length() && sql.charAt(index) == '?') {
            index = skipLeadingWhitespaceAndComments(sql, index + 1, tokenizerConfig, memo);

            if (index >= sql.length() || sql.charAt(index) != '=') {
                return false;
            }

            index = skipLeadingWhitespaceAndComments(sql, index + 1, tokenizerConfig, memo);
        }

        return "CALL".equalsIgnoreCase(readKeyword(sql, index, tokenizerConfig, memo));
    }

    /**
     * Returns {@code false} only if {@code sql} cannot hold {@code word} (upper-case ASCII) anywhere, quoted or not, as
     * {@code String.regionMatches(true, ...)} reads it. The reject-only scanners below reach every {@code true} result
     * through such a case-insensitive keyword match ({@link #matchesToken} or {@code equalsIgnoreCase}), so they return
     * early when the keyword they need is absent instead of making a full lexical pass over text that ordinary SQL never
     * triggers. The only non-ASCII characters case-insensitive matching folds onto an ASCII letter are U+0130, U+0131,
     * U+017F and the Kelvin sign U+212A; text holding one of them is always scanned when {@code word} contains the ASCII
     * letter it folds onto ({@code I} for U+0130/U+0131, {@code S} for U+017F, {@code K} for U+212A), and is otherwise
     * prefiltered like ASCII text.
     *
     * <p>A scanner that gains a {@code true} path not ending in a match of its prefilter word must drop or widen its
     * prefilter.</p>
     */
    private static boolean mayContainWordIgnoreCase(final String sql, final String word) {
        if ((word.indexOf('I') >= 0 && (sql.indexOf('\u0130') >= 0 || sql.indexOf('\u0131') >= 0)) || (word.indexOf('S') >= 0 && sql.indexOf('\u017F') >= 0)
                || (word.indexOf('K') >= 0 && sql.indexOf('\u212A') >= 0)) {
            return true;
        }

        final int wordLength = word.length();
        final char first = word.charAt(0);

        for (int i = sql.indexOf(first); i >= 0; i = sql.indexOf(first, i + 1)) {
            if (sql.regionMatches(true, i, word, 0, wordLength)) {
                return true;
            }
        }

        final char lowerFirst = Character.toLowerCase(first);

        if (lowerFirst != first) {
            for (int i = sql.indexOf(lowerFirst); i >= 0; i = sql.indexOf(lowerFirst, i + 1)) {
                if (sql.regionMatches(true, i, word, 0, wordLength)) {
                    return true;
                }
            }
        }

        return false;
    }

    private static boolean containsInsertUpdateClause(final String sql, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (!mayContainWordIgnoreCase(sql, "UPDATE") && !mayContainWordIgnoreCase(sql, "REPLACE")) {
            return false;
        }
        return containsTokenSequence(sql, tokenizerConfig, memo, INSERT_OR_REPLACE)
                || containsTokenSequence(sql, tokenizerConfig, memo, ON_DUPLICATE_KEY_UPDATE) || containsOnConflictDoUpdateClause(sql, tokenizerConfig, memo);
    }

    /**
     * Whether a {@code REPLACE} directly followed by {@code WHERE}, {@code USING} or {@code ON} comes after an
     * {@code INSERT} in the same {@code ;}-separated statement: the Databricks/Delta Lake selective overwrite
     * ({@code INSERT INTO t REPLACE WHERE pred query}, {@code REPLACE USING (cols)}, {@code REPLACE ON cond}) deletes the
     * matching rows before inserting. An alias named {@code replace} in that position is rejected too (fail closed).
     */
    private static boolean containsInsertReplaceClause(final String sql, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (Strings.isEmpty(sql) || !mayContainWordIgnoreCase(sql, "REPLACE")) {
            return false;
        }

        int index = 0;
        boolean insertSeen = false;
        boolean afterReplace = false;

        while (index < sql.length()) {
            index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);

            if (index >= sql.length()) {
                break;
            }

            final char ch = sql.charAt(index);

            if (ch == '\'' || ch == '"' || ch == '`') {
                index = skipQuotedLiteral(sql, index, ch);
                afterReplace = false;
                continue;
            } else if (ch == '[') {
                index = skipBracketQuotedIdentifier(sql, index);
                afterReplace = false;
                continue;
            } else if (ch == ';') {
                insertSeen = false;
                afterReplace = false;
                index++;
                continue;
            } else if (ch == '@') {
                // Consume T-SQL/MySQL variable names ("@insert", "@@replace") whole without splitting "@1..." literals.
                do {
                    index++;
                } while (index < sql.length() && sql.charAt(index) == '@');
                if (index < sql.length() && !isAsciiDigit(sql.charAt(index))) {
                    index = identifierEnd(sql, index);
                }
                afterReplace = false;
                continue;
            }

            if (Character.isLetter(ch) || ch == '_') {
                final int end = identifierEnd(sql, index);

                if (afterReplace && (matchesToken(sql, index, end, "WHERE", false) || matchesToken(sql, index, end, "USING", false)
                        || matchesToken(sql, index, end, "ON", false))) {
                    return true;
                }

                afterReplace = insertSeen && matchesToken(sql, index, end, "REPLACE", false);
                insertSeen = insertSeen || matchesToken(sql, index, end, "INSERT", false);
                index = end;
                continue;
            }

            // Like containsTokenSequence, fail closed on a separator that Character.isWhitespace misses (NBSP, NEL).
            if (!isLenientWhitespace(ch)) {
                afterReplace = false;
            }

            index++;
        }

        return false;
    }

    private static boolean containsOnConflictDoUpdateClause(final String sql, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (Strings.isEmpty(sql) || !mayContainWordIgnoreCase(sql, "CONFLICT")) {
            return false;
        }

        int index = 0;
        int matched = 0; // 0: seek ON, 1: expect CONFLICT, 2: seek DO (in the conflict clause until ';'), 3: expect UPDATE.
        int conflictClauseDepth = 0;
        // In states 2 and 3: the previous token was the word ON, so a CONFLICT opens a new conflict clause.
        boolean afterOn = false;

        while (index < sql.length()) {
            index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);

            if (index >= sql.length()) {
                break;
            }

            final char ch = sql.charAt(index);

            if (isNumericLiteralStart(sql, index) || ch == '\'' || ch == '"' || ch == '`' || ch == '[' || ch == '@') {
                if (isNumericLiteralStart(sql, index)) {
                    index = numericLiteralEnd(sql, index, false);
                } else if (ch == '[') {
                    index = skipBracketQuotedIdentifier(sql, index);
                } else if (ch == '@') {
                    do {
                        index++;
                    } while (index < sql.length() && sql.charAt(index) == '@');
                    if (index < sql.length() && !isAsciiDigit(sql.charAt(index))) {
                        index = identifierEnd(sql, index);
                    }
                } else {
                    index = skipQuotedLiteral(sql, index, ch);
                }
                afterOn = false;
                if (matched == 3) {
                    matched = 2;
                } else if (matched == 1) {
                    matched = 0;
                    conflictClauseDepth = 0;
                }
                continue;
            } else if (ch == ';') {
                matched = 0;
                conflictClauseDepth = 0;
                afterOn = false;
                index++;
                continue;
            }

            if (Character.isLetter(ch) || ch == '_') {
                final int end = identifierEnd(sql, index);

                if (matched == 0) {
                    matched = matchesToken(sql, index, end, "ON", false) ? 1 : 0;
                } else if (matched == 1) {
                    if (matchesToken(sql, index, end, "CONFLICT", false)) {
                        matched = 2;
                    } else {
                        matched = matchesToken(sql, index, end, "ON", false) ? 1 : 0;
                    }

                    conflictClauseDepth = 0;
                } else if (matched == 2) {
                    if (afterOn && matchesToken(sql, index, end, "CONFLICT", false)) {
                        // A later (possibly nested) ON CONFLICT: track its DO at its own parenthesis depth.
                        conflictClauseDepth = 0;
                    } else if (conflictClauseDepth == 0 && matchesToken(sql, index, end, "DO", false)) {
                        matched = 3;
                    }
                } else if (matched == 3) {
                    if (matchesToken(sql, index, end, "UPDATE", false)) {
                        return true;
                    }

                    // Stay in the conflict clause until ';': SQLite reads a DO not followed by UPDATE as an identifier,
                    // so an index predicate such as "ON CONFLICT (a) WHERE do = 1 DO UPDATE" must still reach the real DO.
                    matched = matchesToken(sql, index, end, "DO", false) ? 3 : 2;
                }

                afterOn = matchesToken(sql, index, end, "ON", false);
                index = end;
                continue;
            }

            if (!isLenientWhitespace(ch)) {
                afterOn = false;

                // Punctuation after DO returns to the conflict clause (see above) rather than leaving it.
                if (matched == 3) {
                    matched = 2;
                }
            }

            if (matched == 2) {
                if (ch == '(') {
                    conflictClauseDepth++;
                } else if (ch == ')' && conflictClauseDepth > 0) {
                    conflictClauseDepth--;
                }
            }

            // A separator Character.isWhitespace misses (NBSP, NEL) keeps ON CONFLICT / DO UPDATE together (fail closed).
            if (matched == 1 && !isLenientWhitespace(ch)) {
                matched = 0;
                conflictClauseDepth = 0;
            }

            index++;
        }

        return false;
    }

    private static boolean containsSelectListIntoToken(final String sql, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        // Scan every SELECT in the SQL, not only when the first statement is a SELECT. The
        // read-or-insert classifier also permits a leading INSERT, and a later statement such as
        // "INSERT ...; SELECT value INTO new_table ..." must not be allowed to create a table.
        if (Strings.isEmpty(sql) || !mayContainWordIgnoreCase(sql, "INTO")) {
            return false;
        }

        // Keep the first 64 depths allocation-free, and use one bit per additional depth for deep SQL.
        long selectBeforeFromMask = 0L;
        BitSet selectBeforeFromOverflow = null;
        int index = 0;
        int depth = 0;
        boolean fromIsExpressionOrAlias = false;

        while (index < sql.length()) {
            index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);

            if (index >= sql.length()) {
                break;
            }

            final char ch = sql.charAt(index);
            if (isLenientWhitespace(ch)) {
                index++;
                continue;
            }

            final boolean ignoreFrom = fromIsExpressionOrAlias;
            fromIsExpressionOrAlias = false;

            if (isNumericLiteralStart(sql, index)) {
                index = numericLiteralTokenEnd(sql, index);
                continue;
            } else if (ch == '\'' || ch == '"' || ch == '`') {
                index = skipQuotedLiteral(sql, index, ch);
                continue;
            } else if (ch == '[') {
                index = skipBracketQuotedIdentifier(sql, index);
                continue;
            } else if (ch == '@') {
                // A T-SQL/MySQL variable ("@from", "@@rowcount") is a name: its word must not end the select list as
                // the FROM keyword would, or "SELECT @from INTO x FROM t" would hide its INTO.
                do {
                    index++;
                } while (index < sql.length() && sql.charAt(index) == '@');

                // PostgreSQL <= 14 reads "@1INTO" as the absolute-value operator, the literal 1 and INTO, so a digit
                // after the '@' run starts a literal (split like any other), not a variable name.
                index = index < sql.length() && isAsciiDigit(sql.charAt(index)) ? numericLiteralTokenEnd(sql, index) : identifierEnd(sql, index);
                continue;
            } else if (ch == '(') {
                depth++;
                index++;
                continue;
            } else if (ch == ')') {
                if (depth > 0) {
                    if (depth < 64) {
                        selectBeforeFromMask &= ~(1L << depth);
                    } else if (selectBeforeFromOverflow != null) {
                        selectBeforeFromOverflow.clear(depth - 64);
                    }

                    depth--;
                }

                index++;
                continue;
            } else if (ch == ';') {
                if (depth == 0) {
                    selectBeforeFromMask = 0L;

                    if (selectBeforeFromOverflow != null) {
                        selectBeforeFromOverflow.clear();
                    }
                }

                index++;
                continue;
            }

            if (isIdentifierChar(ch)) {
                final int end = identifierEnd(sql, index);

                if (matchesToken(sql, index, end, "SELECT", false)) {
                    if (depth < 64) {
                        selectBeforeFromMask |= 1L << depth;
                    } else {
                        if (selectBeforeFromOverflow == null) {
                            selectBeforeFromOverflow = new BitSet(depth - 63);
                        }
                        selectBeforeFromOverflow.set(depth - 64);
                    }
                } else if (matchesToken(sql, index, end, "DISTINCT", false) || matchesToken(sql, index, end, "AS", false)) {
                    fromIsExpressionOrAlias = !followsQualifierDot(sql, index, tokenizerConfig, memo);
                } else if (matchesToken(sql, index, end, "FROM", false) && !touchesNonAscii(sql, index, end) && isWordBoundary(sql, end)
                        && !isDotQualifiedToken(sql, index, end, tokenizerConfig, memo)) {
                    // A FROM glued to a non-ASCII character ("a€from") is part of an alias, so it must not end the
                    // select list and hide a following INTO.
                    // Neither "IS [NOT] DISTINCT FROM" nor an alias "AS from" closes the select list.
                    if (!ignoreFrom) {
                        if (depth < 64) {
                            selectBeforeFromMask &= ~(1L << depth);
                        } else if (selectBeforeFromOverflow != null) {
                            selectBeforeFromOverflow.clear(depth - 64);
                        }
                    }
                } else if ((matchesToken(sql, index, end, "INTO", false) || ch == '$' && matchesToken(sql, index + 1, end, "INTO", false)
                        && isWordStart(sql, index) && hasIntoTarget(sql, end, tokenizerConfig, memo))
                        && (depth < 64 ? (selectBeforeFromMask & (1L << depth)) != 0
                                : selectBeforeFromOverflow != null && selectBeforeFromOverflow.get(depth - 64))
                        && (ch != '$' || !followsQualifierDot(sql, index, tokenizerConfig, memo))
                        // The money sign of "$INTO" is itself a value before the INTO ("SELECT $INTO .t" = "SELECT $ INTO .t").
                        && !isReservedWordQualifier(sql, ch == '$' ? index + 1 : index, end, tokenizerConfig, memo)) {
                    return true;
                }

                index = end;
                continue;
            }

            index++;
        }

        return false;
    }

    /**
     * Returns the end of the numeric-literal token at {@code index}. "SELECT 1INTO t" is "SELECT 1 INTO t" to SQL Server
     * and PostgreSQL &lt;= 14, so only the literal is consumed and a word glued to it is scanned as its own token. Under the
     * other reading of a bare exponent marker ("1e" is a float to SQL Server), the split that exposes an INTO wins.
     */
    private static int numericLiteralTokenEnd(final String sql, final int index) {
        final int end = numericLiteralEnd(sql, index, false);
        final int bareExponentEnd = numericLiteralEnd(sql, index, true);

        return bareExponentEnd != end && matchesToken(sql, bareExponentEnd, identifierEnd(sql, bareExponentEnd), "INTO", false) ? bareExponentEnd : end;
    }

    // SQL Server can read a bare '$' as a money literal. Keep "$into FROM t" as a column
    // while recognizing "$INTO t FROM s" when there is a possible target after the keyword.
    private static boolean hasIntoTarget(final String sql, final int end, final TokenizerConfig config, final HashScanMemo memo) {
        final int target = skipLeadingWhitespaceAndComments(sql, end, config, memo);
        if (target >= sql.length()) {
            return false;
        }
        final char ch = sql.charAt(target);
        if (!Character.isLetter(ch)) {
            return "[\"`#@_.".indexOf(ch) >= 0;
        }
        final int targetEnd = identifierEnd(sql, target);
        return !matchesToken(sql, target, targetEnd, "FROM", false) && !matchesToken(sql, target, targetEnd, "AS", false)
                && !matchesToken(sql, target, targetEnd, "WHERE", false) && !matchesToken(sql, target, targetEnd, "ORDER", false);
    }

    private static boolean isDotQualifiedToken(final String sql, final int startIndex, final int endIndex, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        if (followsQualifierDot(sql, startIndex, tokenizerConfig, memo)) {
            return true;
        }

        final int nextIndex = skipLeadingWhitespaceAndComments(sql, endIndex, tokenizerConfig, memo);

        if (nextIndex >= sql.length() || sql.charAt(nextIndex) != '.') {
            return false;
        }

        // Allow a qualified expression such as SELECT into.schema.col. A preceding value
        // instead leaves room for a verb followed by a name with omitted leading parts.
        return !hasOmittedNamePart(sql, nextIndex, tokenizerConfig, memo) || followsOperandSlot(sql, startIndex, tokenizerConfig, memo);
    }

    /**
     * Whether the reserved word at {@code [startIndex, endIndex)} (the {@code INTO} of SELECT ... INTO or a batch
     * statement verb) is part of a qualified name ({@code into.t}, {@code x.into},
     * {@code delete.x}) rather than the keyword. Unlike {@link #isDotQualifiedToken(String, int, int, TokenizerConfig, HashScanMemo)},
     * a single dot after the word does not settle it: SQL Server reads an empty leading name part as the default
     * schema, so {@code SELECT a INTO .t FROM s} creates {@code t} just like {@code INTO ..t}, and
     * {@code SELECT a FROM s DELETE .t} is a second statement. As the word is reserved, it can only be a qualifier in
     * an operand position ({@code SELECT into.t}, {@code a, into.t}, {@code x = delete.y}); after a value
     * ({@code a INTO .t}, {@code s DELETE .t}) it is the keyword (fail closed).
     */
    private static boolean isReservedWordQualifier(final String sql, final int startIndex, final int endIndex, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        if (followsQualifierDot(sql, startIndex, tokenizerConfig, memo)) {
            return true;
        }

        final int nextIndex = skipLeadingWhitespaceAndComments(sql, endIndex, tokenizerConfig, memo);

        return nextIndex < sql.length() && sql.charAt(nextIndex) == '.' && followsOperandSlot(sql, startIndex, tokenizerConfig, memo);
    }

    /**
     * Whether the word at {@code startIndex} is in an operand position: at the start of the text, after {@code (},
     * {@code ,} or one of the operators {@code = < > + - / % | & ^ !} (deliberately not {@code *}, which is also the
     * select-list star: the {@code INTO} of {@code SELECT * INTO .t FROM s} must stay a keyword, not become the
     * qualifier of {@code into.t}), or after a keyword that a select-list or predicate operand follows ({@code SELECT},
     * {@code FROM}, {@code DISTINCT}, {@code ALL}, {@code BY}, {@code WHERE}), rather than after a value. Anything
     * else, including other keywords, is treated as a value (fail closed).
     */
    private static boolean followsOperandSlot(final String sql, final int startIndex, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        final int before = skipBackwardWhitespaceAndComments(sql, startIndex - 1, tokenizerConfig, memo);

        if (before < 0 || "(,=<>+-/%|&^!".indexOf(sql.charAt(before)) >= 0) {
            return true;
        }

        final int previous = identifierWordStart(sql, before);

        // A column, variable or temp table spelled like a keyword ("t.by", "#from") is a value, not the keyword.
        if (previous < 0 || !isWordStart(sql, previous) || followsQualifierDot(sql, previous, tokenizerConfig, memo)) {
            return false;
        }

        final int end = before + 1;

        return switch (end - previous) {
            case 2 -> matchesToken(sql, previous, end, "BY", false);
            case 3 -> matchesToken(sql, previous, end, "ALL", false);
            case 4 -> matchesToken(sql, previous, end, "FROM", false);
            case 5 -> matchesToken(sql, previous, end, "WHERE", false);
            case 6 -> matchesToken(sql, previous, end, "SELECT", false);
            case 8 -> matchesToken(sql, previous, end, "DISTINCT", false);
            default -> false;
        };
    }

    /** Distinguishes a single qualifying dot from a possible SQL Server target such as ..t or .dbo.t. */
    private static boolean hasOmittedNamePart(final String sql, final int dot, final TokenizerConfig config, final HashScanMemo memo) {
        final int start = skipLeadingWhitespaceAndComments(sql, dot + 1, config, memo);
        if (start >= sql.length()) {
            return false;
        }
        final char ch = sql.charAt(start);
        if (ch == '.') {
            return true;
        }
        final int end = switch (ch) {
            case '[' -> skipBracketQuotedIdentifier(sql, start);
            case '"', '`' -> skipQuotedLiteral(sql, start, ch);
            default -> identifierEnd(sql, start);
        };
        final int next = skipLeadingWhitespaceAndComments(sql, end, config, memo);
        return next < sql.length() && sql.charAt(next) == '.';
    }

    /** Whether the token at {@code startIndex} is a later part of a qualified name: it follows a qualifying {@code .}. */
    private static boolean followsQualifierDot(final String sql, final int startIndex, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        final int previousIndex = skipBackwardWhitespaceAndComments(sql, startIndex - 1, tokenizerConfig, memo);

        // The '.' that ends a numeric literal ("1.INTO", "1.DELETE") is a decimal point, not a qualifier.
        return previousIndex >= 0 && sql.charAt(previousIndex) == '.' && !isNumericLiteralDecimalPoint(sql, previousIndex);
    }

    /**
     * Returns {@code true} when a numeric literal starts at {@code index}: a digit (or a {@code $} money/positional
     * parameter prefix followed by one) that does not continue an identifier, a {@code @}/{@code #}/{@code :}-prefixed
     * name or a qualified name ({@code t.1x}).
     */
    private static boolean isNumericLiteralStart(final String sql, final int index) {
        final char ch = sql.charAt(index);
        final boolean dollar = ch == '$';

        if (dollar ? !startsDecimal(sql, index + 1) : !isAsciiDigit(ch)) {
            return false;
        }

        if (index == 0) {
            return true;
        }

        final char prev = sql.charAt(index - 1);

        if (isIdentifierChar(prev) || prev == '@' || prev == '#' || prev == ':') {
            return false;
        }

        // ".5" is a literal; "t.1x", "\"t\".1x" and "[t].1x" are qualified names.
        return dollar || prev != '.' || index < 2
                || !(isIdentifierChar(sql.charAt(index - 2)) || sql.charAt(index - 2) == '"' || sql.charAt(index - 2) == '`' || sql.charAt(index - 2) == ']');
    }

    /**
     * Returns the end of the numeric literal at {@code index} (see {@link #isNumericLiteralStart(String, int)}): digits
     * with an optional fraction and exponent, or a {@code 0x} hex literal. SQL Server and PostgreSQL up to 14 end the
     * literal at the first character that cannot continue it, so a word glued to it ({@code 1INTO}) is a separate
     * token. With {@code bareExponent}, an {@code e}/{@code E} without exponent digits is consumed too, as SQL Server
     * reads {@code 1e} as a float.
     */
    static int numericLiteralEnd(final String sql, final int index, final boolean bareExponent) {
        final int len = sql.length();
        int i = sql.charAt(index) == '$' ? index + 1 : index;

        if (sql.charAt(i) == '0' && i + 1 < len && (sql.charAt(i + 1) == 'x' || sql.charAt(i + 1) == 'X')) {
            i += 2;

            while (i < len && (isAsciiDigit(sql.charAt(i)) || "abcdefABCDEF".indexOf(sql.charAt(i)) >= 0)) {
                i++;
            }

            return i;
        }

        i = skipAsciiDigits(sql, i);

        if (i < len && sql.charAt(i) == '.') {
            i = skipAsciiDigits(sql, i + 1);
        }

        if (i < len && (sql.charAt(i) == 'e' || sql.charAt(i) == 'E')) {
            int exponent = i + 1;

            if (exponent + 1 < len && (sql.charAt(exponent) == '+' || sql.charAt(exponent) == '-') && isAsciiDigit(sql.charAt(exponent + 1))) {
                exponent++;
            }

            if (exponent < len && isAsciiDigit(sql.charAt(exponent))) {
                return skipAsciiDigits(sql, exponent);
            }

            if (bareExponent) {
                return i + 1;
            }
        }

        return i;
    }

    /** Returns {@code true} when the {@code '.'} at {@code dotIndex} is the trailing decimal point of a numeric literal ({@code 1.}). */
    private static boolean isNumericLiteralDecimalPoint(final String sql, final int dotIndex) {
        int start = dotIndex;

        while (start > 0 && isAsciiDigit(sql.charAt(start - 1))) {
            start--;
        }

        if (start > 0 && sql.charAt(start - 1) == '$') {
            start--;
        }

        return start < dotIndex && isNumericLiteralStart(sql, start) && numericLiteralEnd(sql, start, false) > dotIndex;
    }

    static boolean isAsciiDigit(final char ch) {
        return ch >= '0' && ch <= '9';
    }

    private static int skipAsciiDigits(final String sql, int index) {
        while (index < sql.length() && isAsciiDigit(sql.charAt(index))) {
            index++;
        }

        return index;
    }

    /** Recognizes modifiers between INSERT and its INTO table-name clause (the word at {@code [start, end)}). */
    private static boolean isInsertModifierKeyword(final String sql, final int start, final int end) {
        return switch (end - start) {
            case 2 -> matchesToken(sql, start, end, "OR", false);
            case 4 -> matchesToken(sql, start, end, "FAIL", false);
            case 5 -> matchesToken(sql, start, end, "ABORT", false);
            case 6 -> matchesToken(sql, start, end, "IGNORE", false);
            case 7 -> matchesToken(sql, start, end, "DELAYED", false) || matchesToken(sql, start, end, "REPLACE", false);
            case 8 -> matchesToken(sql, start, end, "ROLLBACK", false);
            case 12 -> matchesToken(sql, start, end, "LOW_PRIORITY", false);
            case 13 -> matchesToken(sql, start, end, "HIGH_PRIORITY", false);
            default -> false;
        };
    }

    /**
     * Reports whether the SQL contains MySQL's {@code INTO OUTFILE} or {@code INTO DUMPFILE}
     * outside quoted literals, quoted identifiers and comments. The two-keyword sequence is
     * matched both in the select list and after the final SELECT clause. An {@code INTO} following
     * {@code INSERT} and its optional modifiers introduces a table name, so
     * {@code INSERT IGNORE INTO outfile ...} does not count as file output.
     */
    private static boolean containsIntoOutfileClause(final String sql, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (Strings.isEmpty(sql) || !mayContainWordIgnoreCase(sql, "OUTFILE") && !mayContainWordIgnoreCase(sql, "DUMPFILE")) {
            return false;
        }

        int index = 0;
        // The previous two keywords as index pairs (start < 0: none), matched in place: this scanner runs on every
        // word of the text once per lexical mode, so it must not allocate a substring per word.
        int previousStart = -1;
        int previousEnd = -1;
        int beforePreviousStart = -1;
        int beforePreviousEnd = -1;

        while (index < sql.length()) {
            index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);

            if (index >= sql.length()) {
                break;
            }

            final char ch = sql.charAt(index);

            if (ch == '\'' || ch == '"' || ch == '`') {
                index = skipQuotedLiteral(sql, index, ch);
                previousStart = -1;
                continue;
            } else if (ch == '[') {
                index = skipBracketQuotedIdentifier(sql, index);
                previousStart = -1;
                continue;
            } else if (ch == '@') {
                // Consume T-SQL/MySQL variable names ("@into", "@insert") whole without splitting "@1INTO" literals.
                do {
                    index++;
                } while (index < sql.length() && sql.charAt(index) == '@');
                if (index < sql.length() && !isAsciiDigit(sql.charAt(index))) {
                    index = identifierEnd(sql, index);
                }
                previousStart = -1;
                continue;
            }

            if (Character.isLetter(ch) || ch == '_') {
                final int end = identifierEnd(sql, index);
                final boolean afterInsert = previousStart >= 0 && matchesToken(sql, previousStart, previousEnd, "INSERT", false)
                        && isAsciiWord(sql, previousStart, previousEnd);

                if ((matchesToken(sql, index, end, "OUTFILE", false) || matchesToken(sql, index, end, "DUMPFILE", false)) && previousStart >= 0
                        && matchesToken(sql, previousStart, previousEnd, "INTO", false)
                        && !(beforePreviousStart >= 0 && matchesToken(sql, beforePreviousStart, beforePreviousEnd, "INSERT", false)
                                && isAsciiWord(sql, beforePreviousStart, beforePreviousEnd))) {
                    return true;
                }

                if (afterInsert && isInsertModifierKeyword(sql, index, end)) {
                    // INSERT [IGNORE | LOW_PRIORITY | DELAYED | HIGH_PRIORITY | OR <action>] INTO outfile ...: the modifiers
                    // sit between INSERT and INTO, so keep INSERT as the previous keyword or a table genuinely named
                    // "outfile"/"dumpfile" would be mistaken for a MySQL INTO OUTFILE clause.
                    index = end;
                    continue;
                }

                beforePreviousStart = previousStart;
                beforePreviousEnd = previousEnd;
                // A dot-qualified word ("t.insert") is a column name, never the INSERT statement verb whose
                // INTO introduces a table name, so it must not exempt a following INTO OUTFILE. The decimal point
                // ending a numeric literal ("b = 1. INTO OUTFILE", MySQL's "1." literal) qualifies nothing.
                // Only the INSERT exemption takes the qualifier reading of any '.': "$1." also reads as a number
                // (T-SQL money, a PostgreSQL parameter), but in MySQL "$1" is a plain identifier, so "$1.insert" is a
                // column there and must not exempt the INTO OUTFILE after it.
                // Nor does an "insert" glued to a name ("@insert", "_insert", "1insert", "x" + NBSP + "insert"): this scanner
                // starts a word at any letter, so it must not take such a fragment for the INSERT verb.
                final boolean insert = matchesToken(sql, index, end, "INSERT", false);

                if (insert || matchesToken(sql, index, end, "INTO", false)) {
                    final int dotIndex = skipBackwardWhitespaceAndComments(sql, index - 1, tokenizerConfig, memo);
                    final boolean afterDot = dotIndex >= 0 && sql.charAt(dotIndex) == '.';
                    previousStart = insert && !isStandaloneWord(sql, index, end) || afterDot && (!isNumericLiteralDecimalPoint(sql, dotIndex) || insert) ? -1
                            : index;
                } else {
                    previousStart = index; // only an INSERT or INTO previous word is ever read
                }
                previousEnd = end;
                index = end;
                continue;
            }

            // Fail closed on a separator that some connection character set may read as whitespace (NBSP, NEL and
            // other control or space characters that Character.isWhitespace does not cover): it keeps the keyword.
            if (!isLenientWhitespace(ch)) {
                previousStart = -1;
            }

            index++;
        }

        return false;
    }

    private static boolean containsTokenSequence(final String sql, final TokenizerConfig tokenizerConfig, final HashScanMemo memo, final String... tokens) {
        if (Strings.isEmpty(sql) || tokens.length == 0 || !mayContainWordIgnoreCase(sql, tokens[tokens.length - 1])) {
            return false;
        }

        int index = 0;
        int matched = 0;

        while (index < sql.length()) {
            index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);

            if (index >= sql.length()) {
                break;
            }

            final char ch = sql.charAt(index);

            if (ch == '\'' || ch == '"' || ch == '`') {
                index = skipQuotedLiteral(sql, index, ch);
                matched = 0;
                continue;
            } else if (ch == '[') {
                index = skipBracketQuotedIdentifier(sql, index);
                matched = 0;
                continue;
            } else if (ch == '@') {
                do {
                    index++;
                } while (index < sql.length() && sql.charAt(index) == '@');
                if (index < sql.length() && !isAsciiDigit(sql.charAt(index))) {
                    index = identifierEnd(sql, index);
                }
                matched = 0;
                continue;
            }

            if (Character.isLetter(ch) || ch == '_') {
                final int end = identifierEnd(sql, index);

                if (matchesToken(sql, index, end, tokens[matched], false)) {
                    matched++;

                    if (matched == tokens.length) {
                        return true;
                    }
                } else {
                    matched = matchesToken(sql, index, end, tokens[0], false) ? 1 : 0;
                }

                index = end;
                continue;
            }

            // Like containsIntoOutfileClause, fail closed on a separator that some engine or connection character set
            // reads as whitespace although Character.isWhitespace does not ("ON<NBSP>DUPLICATE KEY UPDATE").
            if (!isLenientWhitespace(ch)) {
                matched = 0;
            }

            index++;
        }

        return false;
    }

    /**
     * Checks, in a single scan, whether any mutation verb appears at a statement-start position: the start of
     * the SQL, after a {@code ;} (outside quotes, identifiers and comments; parenthesis depth is
     * not tracked for this), or a CTE body opened by {@code AS (} or {@code MATERIALIZED (}. For a {@code WITH}
     * clause the statement verb that follows the CTE definitions is checked as well. The verb of a data-change
     * statement nested directly in any other {@code (} is checked too (see
     * {@link #matchNestedDataChangeVerb}), because DB2/H2 delta tables and SQL Server composable DML execute a
     * data-change statement nested in a query. Quoted string literals, quoted identifiers and comments are ignored.
     * Matches verbs in place without substring allocations and returns {@code true} immediately on the first
     * disallowed verb found (excluding {@code INSERT} when {@code allowInsert} is {@code true}). A character that some
     * engine reads as whitespace (NBSP, U+3000, ...) or an invisible format character (U+200B, U+FEFF, ...) between such a
     * position and the verb keeps the position a statement start (fail closed).
     *
     * <p>A {@code WITH} that opens a parenthesized group has its CTE list resolved by the same pass, one parenthesis
     * group at a time (see {@link ParenthesizedGroup}), so nested {@code (WITH} lists cost linear time; only a
     * {@code WITH} outside any group uses {@link #findKeywordIndexAfterWithClause}.</p>
     */
    private static boolean containsStatementStartMutationVerb(final String sql, final TokenizerConfig tokenizerConfig, final HashScanMemo memo,
            final boolean allowInsert) {
        if (Strings.isEmpty(sql)) {
            return false;
        }

        // One entry per open '(' (null for a group that holds nothing pending), allocated lazily on the first '(',
        // and running counts of the companion words a nested statement verb needs before its group closes (allocated
        // lazily when a pending nested verb is recorded; see matchNestedDataChangeVerb).
        List<ParenthesizedGroup> groups = null;
        int[] companionWords = null; // last slot: number of groups with a pending verb
        int index = 0;
        boolean canStartQueryKeyword = true;
        boolean afterOpeningParenthesis = false;
        boolean previousKeywordOpensCteBody = false; // the previous word was AS or MATERIALIZED

        while (index < sql.length()) {
            index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);

            if (index >= sql.length()) {
                break;
            }

            final char ch = sql.charAt(index);
            final ParenthesizedGroup group = groups == null || groups.isEmpty() ? null : groups.get(groups.size() - 1);
            // Only the words and punctuation at the group's own level take part in resolving its pending WITH list.
            final boolean cteListPending = group != null && group.cteListPending;

            if (ch == '\'' || ch == '"' || ch == '`' || ch == '[') {
                index = ch == '[' ? skipBracketQuotedIdentifier(sql, index) : skipQuotedLiteral(sql, index, ch);
                canStartQueryKeyword = false;
                afterOpeningParenthesis = false;
                // Reset so a quoted alias or type after AS (e.g. AS "alias", (REPLACE(...))) cannot leak CTE-body state.
                previousKeywordOpensCteBody = false;

                if (cteListPending) {
                    group.onCteListQuotedName();
                }

                continue;
            }

            final boolean nameSlot = cteListPending && group.expectCteName;
            final int end = cteScanWordEnd(sql, index, nameSlot);
            if (end > index) {
                if (cteListPending && group.cteBodyClosed && isCteBodySuffixKeyword(sql, index, end)) {
                    final int suffixEnd = skipCteBodySuffix(sql, index, tokenizerConfig, memo);

                    if (suffixEnd >= 0) {
                        // Suffix column names (including INSERT/UPDATE) cannot become the nested statement's verb.
                        // Keep the completed-body state so another suffix, CTE or parenthesized main query can follow.
                        index = suffixEnd;
                        continue;
                    }
                }

                if (companionWords != null && companionWords[COMPANION_WORD_KINDS] > 0) {
                    countCompanionWord(sql, index, end, companionWords);
                }

                final boolean with = matchesToken(sql, index, end, "WITH", false);

                if (canStartQueryKeyword) {
                    if (isMutationVerb(sql, index, end, allowInsert)) {
                        return true;
                    }

                    if (with) {
                        if (afterOpeningParenthesis) {
                            // "AS (WITH ...": its statement verb is resolved within this group, as the scan goes on.
                            topGroup(groups).startCteList(true);
                        } else {
                            final int queryKeywordIndex = findKeywordIndexAfterWithClause(sql, end, tokenizerConfig, memo);

                            if (queryKeywordIndex >= 0) {
                                final int keywordStart = skipLeadingWhitespaceAndComments(sql, queryKeywordIndex, tokenizerConfig, memo);

                                if (keywordStart < sql.length() && Character.isLetter(sql.charAt(keywordStart))
                                        && isMutationVerb(sql, keywordStart, identifierEnd(sql, keywordStart), allowInsert)) {
                                    return true;
                                }
                            }
                        }
                    }
                } else if (afterOpeningParenthesis) {
                    // A data-change statement can also run nested in parentheses inside a query: DB2/H2 delta tables
                    // ("SELECT * FROM OLD|NEW|FINAL TABLE (DELETE FROM t)") and SQL Server composable DML
                    // ("INSERT INTO x SELECT a FROM (DELETE FROM t OUTPUT deleted.a) AS d") execute it.
                    if (with) {
                        topGroup(groups).startCteList(false);
                    } else {
                        final byte nestedVerb = matchNestedDataChangeVerb(sql, index, end, allowInsert, tokenizerConfig, memo);

                        if (nestedVerb == NESTED_VERB_IMMEDIATE) {
                            return true;
                        } else if (nestedVerb != NESTED_VERB_NONE) {
                            if (companionWords == null) {
                                companionWords = new int[COMPANION_WORD_KINDS + 1];
                            }
                            recordPendingNestedVerb(groups, companionWords, nestedVerb);
                        }
                    }
                }

                previousKeywordOpensCteBody = !nameSlot && isCteBodyOpener(sql, index, end);
                // A '(' always pushes a new group, so a word right after one never reaches the enclosing group's list.
                if (cteListPending && group.onCteListWord(sql, index, end, previousKeywordOpensCteBody, tokenizerConfig, memo)) {
                    if (group.cteListStartsStatement) {
                        if (isMutationVerb(sql, index, end, allowInsert)) {
                            return true;
                        }
                    } else {
                        final byte nestedVerb = matchNestedDataChangeVerb(sql, index, end, allowInsert, tokenizerConfig, memo);

                        if (nestedVerb == NESTED_VERB_IMMEDIATE) {
                            return true;
                        } else if (nestedVerb != NESTED_VERB_NONE) {
                            if (companionWords == null) {
                                companionWords = new int[COMPANION_WORD_KINDS + 1];
                            }
                            recordPendingNestedVerb(groups, companionWords, nestedVerb);
                        }
                    }
                }

                canStartQueryKeyword = false;
                afterOpeningParenthesis = false;
                index = end;
                continue;
            }

            if (ch == ';') {
                canStartQueryKeyword = true;
                afterOpeningParenthesis = false;
                previousKeywordOpensCteBody = false;

                if (cteListPending) {
                    group.onCteListPunctuation();
                }
            } else if (ch == '(') {
                // The '(' after a complete CTE list wraps the main statement, which then starts in the new group
                // ("x AS (WITH c AS (SELECT 1) (DELETE FROM t))").
                final boolean opensMainStatement = cteListPending && group.onCteListOpenGroup() && group.cteListStartsStatement;

                canStartQueryKeyword = canStartQueryKeyword || opensMainStatement || previousKeywordOpensCteBody;
                // Reset after consuming into canStartQueryKeyword so "WITH c AS ((DELETE FROM t))" still propagates
                // via canStartQueryKeyword, while non-AS punctuation cannot retain stale CTE-body state.
                previousKeywordOpensCteBody = false;
                afterOpeningParenthesis = true;

                if (groups == null) {
                    groups = new ArrayList<>(4);
                }

                groups.add(null);
            } else if (ch == ')') {
                canStartQueryKeyword = false;
                afterOpeningParenthesis = false;
                previousKeywordOpensCteBody = false;

                if (groups != null && !groups.isEmpty()) {
                    if (finishNestedDataChangeVerb(groups.remove(groups.size() - 1), companionWords)) {
                        return true;
                    }

                    final ParenthesizedGroup parent = groups.isEmpty() ? null : groups.get(groups.size() - 1);

                    if (parent != null && parent.cteListPending) {
                        parent.onCteListGroupClosed();
                    }
                }
            } else if (!isLenientWhitespace(ch)) {
                // H2 reads every character up to ' ' and every Unicode space (NBSP, U+2007, U+202F) as whitespace, so
                // "(<NBSP>DELETE FROM t)" still opens a nested statement there: such characters keep both flags.
                //
                // Invisible zero-width format characters (U+200B, U+FEFF, U+180E, ...) keep every flag as well (fail closed
                // on such text): resetting the CTE-body state between AS/MATERIALIZED and '(' let
                // "WITH c AS <ZWSP>(TRUNCATE t) SELECT 1" pass the read-only gates once quotes and punctuation began clearing
                // the flag, and resetting the statement-start state hid the verb in "x IN (<ZWSP>DELETE FROM t)".
                final boolean invisibleFormatChar = Character.getType(ch) == Character.FORMAT;

                if (!invisibleFormatChar) {
                    canStartQueryKeyword = false;
                    afterOpeningParenthesis = false;
                    previousKeywordOpensCteBody = false;
                }

                if (cteListPending && !invisibleFormatChar) {
                    if (ch == ',') {
                        group.onCteListComma();
                    } else {
                        group.onCteListPunctuation();
                    }
                }
            }

            index++;
        }

        // A group left open runs to the end of the text.
        if (groups != null) {
            for (int i = groups.size() - 1; i >= 0; i--) {
                if (finishNestedDataChangeVerb(groups.get(i), companionWords)) {
                    return true;
                }
            }
        }

        return false;
    }

    /** Whether {@code sql[start, end)} is a statement-start mutation verb (excluding {@code INSERT} when {@code allowInsert}). */
    private static boolean isMutationVerb(final String sql, final int start, final int end, final boolean allowInsert) {
        return switch (end - start) {
            case 4 -> matchesToken(sql, start, end, "DROP", false);
            case 5 -> matchesToken(sql, start, end, "MERGE", false) || matchesToken(sql, start, end, "ALTER", false);
            case 6 -> (!allowInsert && matchesToken(sql, start, end, "INSERT", false)) || matchesToken(sql, start, end, "UPDATE", false)
                    || matchesToken(sql, start, end, "DELETE", false) || matchesToken(sql, start, end, "UPSERT", false)
                    || matchesToken(sql, start, end, "CREATE", false);
            case 7 -> matchesToken(sql, start, end, "REPLACE", false);
            case 8 -> matchesToken(sql, start, end, "TRUNCATE", false);
            default -> false;
        };
    }

    private static void recordPendingNestedVerb(final List<ParenthesizedGroup> groups, final int[] companionWords, final byte nestedVerb) {
        final ParenthesizedGroup group = topGroup(groups);

        // Companion words are only read while some group has a pending verb; the last slot counts those groups.
        if (group.nestedVerb == NESTED_VERB_NONE) {
            companionWords[COMPANION_WORD_KINDS]++;
        }

        group.nestedVerb = nestedVerb;
        group.companionWordsAtVerb = companionWords.clone();
    }

    private static ParenthesizedGroup topGroup(final List<ParenthesizedGroup> groups) {
        final int last = groups.size() - 1;
        ParenthesizedGroup group = groups.get(last);

        if (group == null) {
            group = new ParenthesizedGroup();
            groups.set(last, group);
        }

        return group;
    }

    /**
     * Whether a character separates tokens for some engine although {@link Character#isWhitespace(char)} rejects it: H2
     * reads every character up to {@code ' '} and every {@link Character#isSpaceChar(char) Unicode space} (NBSP, U+2007,
     * U+202F) as whitespace, and a connection character set may read NEL and other control characters as one. Scanners
     * that decide whether two tokens are adjacent treat these as whitespace to fail closed.
     */
    private static boolean isLenientWhitespace(final char ch) {
        return ch <= ' ' || ch >= 0x7F && (Character.isWhitespace(ch) || Character.isSpaceChar(ch) || Character.isISOControl(ch));
    }

    // Companion words a nested statement verb needs before its group closes; see matchNestedDataChangeVerb.
    private static final int COMPANION_SET = 0;
    private static final int COMPANION_INTO = 1;
    private static final int COMPANION_USING = 2;
    private static final int COMPANION_ROW_SOURCE = 3; // OUTPUT, VALUES, VALUE, SELECT, DEFAULT, EXEC, EXECUTE, TABLE
    private static final int COMPANION_WORD_KINDS = 4;

    // Compact codes for a nested data-change verb recorded on ParenthesizedGroup (avoiding substring allocation).
    private static final byte NESTED_VERB_NONE = 0;
    private static final byte NESTED_VERB_IMMEDIATE = -1; // DELETE (needs no companion word)
    private static final byte NESTED_VERB_UPDATE = 1;
    private static final byte NESTED_VERB_MERGE = 2;
    private static final byte NESTED_VERB_UPSERT = 3;
    private static final byte NESTED_VERB_INSERT_OR_REPLACE = 4; // INSERT (when !allowInsert) or REPLACE

    /** Counts the word at {@code [start, end)} if it is a companion word; matched in place, no substring. */
    private static void countCompanionWord(final String sql, final int start, final int end, final int[] companionWords) {
        final int kind = switch (end - start) {
            case 3 -> matchesToken(sql, start, end, "SET", false) ? COMPANION_SET : -1;
            case 4 -> matchesToken(sql, start, end, "INTO", false) ? COMPANION_INTO : matchesToken(sql, start, end, "EXEC", false) ? COMPANION_ROW_SOURCE : -1;
            case 5 -> matchesToken(sql, start, end, "USING", false) ? COMPANION_USING
                    : matchesToken(sql, start, end, "VALUE", false) || matchesToken(sql, start, end, "TABLE", false) ? COMPANION_ROW_SOURCE : -1;
            case 6 -> matchesToken(sql, start, end, "OUTPUT", false) || matchesToken(sql, start, end, "VALUES", false)
                    || matchesToken(sql, start, end, "SELECT", false) ? COMPANION_ROW_SOURCE : -1;
            case 7 -> matchesToken(sql, start, end, "DEFAULT", false) || matchesToken(sql, start, end, "EXECUTE", false) ? COMPANION_ROW_SOURCE : -1;
            default -> -1;
        };

        if (kind >= 0) {
            companionWords[kind]++;
        }
    }

    /**
     * Classifies the first word (at {@code [index, end)}) of the statement nested in an enclosing parenthesized group (for
     * a nested {@code WITH}, the verb after its CTE list). Fail closed, but do not read a column or alias that merely shares
     * a verb's name as a statement: PostgreSQL and MySQL do not reserve {@code MERGE}, {@code INSERT} or {@code UPSERT},
     * PostgreSQL not even {@code UPDATE} or {@code DELETE}, and H2 none of them, and junction rendering wraps every
     * condition in parentheses ({@code (merge IS NULL) AND (a = ?)}). So the word is not a statement verb when it is
     * followed by a dot and a qualified column continuing an expression (an omitted leading part of a statement
     * target is checked separately), {@code ,}, {@code )}, an operator (including {@code ?} and PostgreSQL's {@code @>}), a
     * {@code ':'} (a {@code ::} cast, the key separator of {@code JSON_OBJECT(delete:1)} or a named parameter) or one of
     * the keywords {@code IS},
     * {@code IN}, {@code NOT}, {@code LIKE}, {@code BETWEEN}, {@code AND}, {@code OR} and {@code AS}, which every target
     * dialect reserves, so none of them can name the statement's table, a pattern operator ({@code ILIKE},
     * {@code REGEXP}, {@code RLIKE}, {@code GLOB}, {@code SIMILAR TO}) followed by a literal or parameter, or a JSON object
     * entry's {@code VALUE} followed by anything that cannot continue a statement (see
     * {@link #isOperatorWordWithLiteralOperand}); nor for the functions
     * {@code INSERT(str, pos, len, newstr)}, {@code REPLACE(str, from, to)} and ClickHouse's {@code merge(...)}
     * ({@code UPDATE (...)} still counts: DB2 and Oracle update a parenthesized fullselect).
     *
     * <p>{@code DELETE} is then reported at once ({@link #NESTED_VERB_IMMEDIATE}): H2 runs even {@code (DELETE t)}, and SQL
     * Server's {@code (DELETE t OUTPUT ...)}. Every other verb is only reported as pending (its {@code NESTED_VERB_*} kind,
     * which the caller records on the group) and rejected by {@link #finishNestedDataChangeVerb} only if a word it cannot
     * run without occurs before its group closes: {@code SET} for {@code UPDATE}, {@code INTO} or
     * {@code USING} for {@code MERGE} (H2's {@code MERGE INTO t KEY (...) VALUES} has no {@code USING}, SQL Server's
     * {@code MERGE t USING} no {@code INTO}), {@code INTO} for {@code UPSERT}, and {@code INTO}, {@code SET} or a row
     * source ({@code VALUES}, {@code SELECT}, {@code OUTPUT}, {@code DEFAULT VALUES}, {@code EXEC}, {@code TABLE}) for
     * {@code INSERT} and MySQL's {@code REPLACE} (which H2's MySQL mode runs in a delta table). That keeps SQL Server's
     * {@code OPTION (MERGE JOIN)} and text such as {@code (update required)} that another lexical reading exposes from a
     * comment or literal accepted.</p>
     *
     * @param sql the SQL text being scanned
     * @param index the start of the word
     * @param end the end (exclusive) of the word
     * @param allowInsert whether {@code INSERT} is permitted (for {@code isReadOrInsertQuery}): if so, a nested
     *            {@code INSERT} is never reported, while {@code REPLACE} still is
     * @param tokenizerConfig the lexical rules used to skip comments and read the following keyword
     * @param memo the hash-comment scan memo, or {@code null}
     * @return {@link #NESTED_VERB_NONE} if the word is not a nested data-change verb, {@link #NESTED_VERB_IMMEDIATE} if it
     *         must be rejected at once ({@code DELETE}), or the pending verb kind ({@link #NESTED_VERB_UPDATE},
     *         {@link #NESTED_VERB_MERGE}, {@link #NESTED_VERB_UPSERT}, {@link #NESTED_VERB_INSERT_OR_REPLACE}) whose
     *         companion words decide it when the group closes
     */
    private static byte matchNestedDataChangeVerb(final String sql, final int index, final int end, final boolean allowInsert,
            final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        final byte verb;
        final boolean function;

        switch (end - index) {
            case 5 -> {
                if (matchesToken(sql, index, end, "MERGE", false)) {
                    verb = NESTED_VERB_MERGE;
                    function = true;
                } else {
                    return NESTED_VERB_NONE;
                }
            }
            case 6 -> {
                if (matchesToken(sql, index, end, "DELETE", false)) {
                    verb = NESTED_VERB_IMMEDIATE;
                    function = false;
                } else if (!allowInsert && matchesToken(sql, index, end, "INSERT", false)) {
                    verb = NESTED_VERB_INSERT_OR_REPLACE;
                    function = true;
                } else if (matchesToken(sql, index, end, "UPDATE", false)) {
                    verb = NESTED_VERB_UPDATE;
                    function = false;
                } else if (matchesToken(sql, index, end, "UPSERT", false)) {
                    verb = NESTED_VERB_UPSERT;
                    function = false;
                } else {
                    return NESTED_VERB_NONE;
                }
            }
            case 7 -> {
                if (matchesToken(sql, index, end, "REPLACE", false)) {
                    verb = NESTED_VERB_INSERT_OR_REPLACE;
                    function = true;
                } else {
                    return NESTED_VERB_NONE;
                }
            }
            default -> {
                return NESTED_VERB_NONE;
            }
        }

        final int next = skipLeadingWhitespaceAndComments(sql, end, tokenizerConfig, memo);

        if (next < sql.length()) {
            final char ch = sql.charAt(next);

            // Comments were skipped above, so a '-' or '/' here is an operator. Any character not listed (a name, a
            // quote, '[', '@', '#', a non-Java space such as NBSP) may continue a statement: T-SQL "DELETE #t", "DELETE @t".
            if (ch == '.') {
                // SQL Server reads an empty leading name part as the default database or schema, so "(DELETE .t OUTPUT ...)"
                // runs like "(DELETE ..t OUTPUT ...)". What follows the name chain tells that statement from a column of a
                // table named delete ("(delete.x = 1)", "(delete.x IS NULL)", "(delete.x)"). A MERGE target
                // may carry an AS alias, but a column operator must not leave a pending MERGE for a later USING.
                return startsLeadingDotProcedureReference(sql, index, next, verb, tokenizerConfig, memo) ? verb : NESTED_VERB_NONE;
            }

            if (ch == '(' ? function : ",)=<>!+-*/%^&|~?:".indexOf(ch) >= 0 || isOperatorPair(sql, next)) {
                return NESTED_VERB_NONE;
            }

            if (Character.isLetter(ch)) {
                // A keyword must end at a word boundary: H2 reads "is" + U+200B as one name, SQL Server "is#x".
                final String word = readKeyword(sql, next, tokenizerConfig, memo);

                if (isWordBoundary(sql, next + word.length())
                        && (isOperandFollowingKeyword(word) || isOperatorWordWithLiteralOperand(sql, next, word, verb, tokenizerConfig, memo))) {
                    return NESTED_VERB_NONE;
                }
            }
        }

        return verb;
    }

    /** Recognizes two-character operators ({@code ::}, {@code @>}) whose first character alone is not an unambiguous operator. */
    private static boolean isOperatorPair(final String sql, final int index) {
        if (index + 1 >= sql.length()) {
            return false;
        }
        final char ch = sql.charAt(index);
        final char next = sql.charAt(index + 1);
        return ch == ':' && next == ':' || ch == '@' && next == '>';
    }

    /**
     * Whether the word at {@code wordIndex} is the right-hand operator of an expression whose left operand is the verb-named
     * word before it, which is then a column, not a statement verb:
     * <ul>
     *   <li>A pattern-matching operator ({@code ILIKE}, {@code REGEXP}, {@code RLIKE}, {@code GLOB} or {@code SIMILAR TO})
     *       followed by a literal, a parameter, {@code NULL}, {@code TRUE}, {@code FALSE} or a signed number, as in
     *       {@code (delete ILIKE 'x%')}. Unlike {@link #isOperandFollowingKeyword} these words are not reserved
     *       everywhere: SQL Server accepts a table named {@code ilike} ({@code FROM (DELETE ilike OUTPUT deleted.a) AS d})
     *       and H2 runs {@code (DELETE glob)} and {@code (DELETE glob x)}, with the alias {@code x}. But no data-change
     *       statement has a literal or parameter right after its table name, so any other operand keeps the fail-closed
     *       statement reading.</li>
     *   <li>The {@code VALUE} of a JSON object entry ({@code JSON_OBJECT(delete VALUE NULL)}), followed by anything but
     *       what may continue a statement on a table named {@code value}. H2 reserves {@code VALUE}, and the only other
     *       engine that runs a data-change statement nested in a query, SQL Server, continues {@code DELETE value} only
     *       with {@code WITH}, {@code OUTPUT}, {@code FROM}, {@code WHERE} or {@code OPTION}. UPDATE and MERGE can continue with SET and USING.
     *       A {@code '.'}, {@code '('} or
     *       {@code '['} could continue its qualified name or hints, and a {@code '#'} may start a comment.</li>
     * </ul>
     */
    private static boolean isOperatorWordWithLiteralOperand(final String sql, final int wordIndex, final String word, final byte verb,
            final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (!isAsciiWord(word, 0, word.length())) {
            return false;
        }

        if ("VALUE".equalsIgnoreCase(word)) {
            // MERGE and DB2 delta-table UPDATE ("UPDATE value v SET ...", "UPDATE value AS v SET ...") may target
            // a table named value and declare an alias before USING / SET.
            return verb != NESTED_VERB_MERGE && verb != NESTED_VERB_UPDATE
                    && isJsonEntryValue(sql, skipLeadingWhitespaceAndComments(sql, wordIndex + word.length(), tokenizerConfig, memo));
        }

        final boolean similar = "SIMILAR".equalsIgnoreCase(word);

        if (!(similar || "ILIKE".equalsIgnoreCase(word) || "REGEXP".equalsIgnoreCase(word) || "RLIKE".equalsIgnoreCase(word)
                || "GLOB".equalsIgnoreCase(word))) {
            return false;
        }

        int operand = skipLeadingWhitespaceAndComments(sql, wordIndex + word.length(), tokenizerConfig, memo);

        if (similar) {
            final String toWord = readKeyword(sql, operand, tokenizerConfig, memo);
            if (!"TO".equalsIgnoreCase(toWord) || !isAsciiWord(toWord, 0, toWord.length()) || !isWordBoundary(sql, operand + toWord.length())) {
                return false;
            }

            operand = skipLeadingWhitespaceAndComments(sql, operand + toWord.length(), tokenizerConfig, memo);
        }

        if (isLiteralOrParameterStart(sql, operand) || isSignedNumberStart(sql, operand)) {
            return true;
        }

        final String keyword = readKeyword(sql, operand, tokenizerConfig, memo);

        if (!isAsciiWord(keyword, 0, keyword.length()) || !isWordBoundary(sql, operand + keyword.length())) {
            return false;
        }

        // SQL Server and DB2 do not reserve TRUE/FALSE as unaliasable, so "MERGE ilike true USING ..." and
        // "UPDATE ilike true SET ..." can alias target table "ilike" as "true".
        return "NULL".equalsIgnoreCase(keyword)
                || (verb != NESTED_VERB_MERGE && verb != NESTED_VERB_UPDATE && ("TRUE".equalsIgnoreCase(keyword) || "FALSE".equalsIgnoreCase(keyword)));
    }

    /** Whether the operand at {@code operand} after a {@code VALUE} cannot continue a statement on a table named {@code value}. */
    private static boolean isJsonEntryValue(final String sql, final int operand) {
        if (operand >= sql.length()) {
            return false;
        }

        if (isLiteralOrParameterStart(sql, operand) || isSignedNumberStart(sql, operand)) {
            return true; // a '.' that starts a number (.5) does not continue a qualified name
        }

        final char ch = sql.charAt(operand);

        if (Character.isLetter(ch)) {
            final int end = identifierEnd(sql, operand);

            // Reject keywords that continue a statement on a table named "value" (including row-source clauses
            // like VALUES/VALUE/SELECT/DEFAULT/TABLE/EXEC/EXECUTE after nested INSERT/REPLACE value ...).
            return isWordBoundary(sql, end) && !(matchesToken(sql, operand, end, "WITH", false) || matchesToken(sql, operand, end, "OUTPUT", false)
                    || matchesToken(sql, operand, end, "FROM", false) || matchesToken(sql, operand, end, "WHERE", false)
                    || matchesToken(sql, operand, end, "OPTION", false) || matchesToken(sql, operand, end, "SET", false)
                    || matchesToken(sql, operand, end, "USING", false) || matchesToken(sql, operand, end, "VALUES", false)
                    || matchesToken(sql, operand, end, "VALUE", false) || matchesToken(sql, operand, end, "SELECT", false)
                    || matchesToken(sql, operand, end, "DEFAULT", false) || matchesToken(sql, operand, end, "TABLE", false)
                    || matchesToken(sql, operand, end, "EXEC", false) || matchesToken(sql, operand, end, "EXECUTE", false));
        }

        // Note: "#{" already returned true via isLiteralOrParameterStart above, so any remaining '#' is a comment/temp prefix.
        return ch < 128 && "#.([),;".indexOf(ch) < 0;
    }

    /**
     * Whether a word ending before {@code index} ends there for every engine: at the end of the text, or before a character
     * no name continues with. That excludes {@code #} and {@code @} (SQL Server names may contain them) and every character
     * Java takes as part of an identifier, which H2 reads as part of a name: letters, digits, {@code _}, {@code $}, and the
     * ignorable characters, such as the controls U+0001 and U+0085 and the zero-width space U+200B.
     */
    private static boolean isWordBoundary(final String sql, final int index) {
        if (index >= sql.length()) {
            return true;
        }

        final int cp = sql.codePointAt(index);

        return !Character.isJavaIdentifierPart(cp) && !Character.isLetterOrDigit(cp) && cp != '#' && cp != '@';
    }

    /** A {@code '-'} or {@code '+'} directly followed by a digit, or by a {@code '.'} and a digit, at {@code index}. */
    private static boolean isSignedNumberStart(final String sql, final int index) {
        if (index + 1 >= sql.length() || sql.charAt(index) != '-' && sql.charAt(index) != '+') {
            return false;
        }

        return startsDecimal(sql, index + 1);
    }

    private static boolean startsDecimal(final String sql, final int index) {
        return index < sql.length()
                && (isAsciiDigit(sql.charAt(index)) || sql.charAt(index) == '.' && index + 1 < sql.length() && isAsciiDigit(sql.charAt(index + 1)));
    }

    /**
     * A string or numeric literal ({@code 'x'}, {@code N'x'}, {@code E'x'}, {@code X'0F'}, {@code B'1'}, {@code U&'x'},
     * {@code 12}, {@code .5}) or a parameter marker ({@code ?}, {@code :name}, {@code $1}, <code>#{name}</code>) at {@code index}. The
     * classification masks a named parameter's name to spaces, so any {@code ':'} that does not start a {@code ::} counts.
     */
    private static boolean isLiteralOrParameterStart(final String sql, final int index) {
        final int len = sql.length();

        if (index >= len) {
            return false;
        }

        final char ch = sql.charAt(index);
        final char next = index + 1 < len ? sql.charAt(index + 1) : 0;

        return switch (ch) {
            case '\'', '?' -> true;
            case ':' -> next != ':';
            case '$', '.' -> next >= '0' && next <= '9';
            case '#' -> next == '{';
            case 'N', 'n', 'E', 'e', 'X', 'x', 'B', 'b' -> next == '\'';
            case 'U', 'u' -> next == '&' && index + 2 < len && sql.charAt(index + 2) == '\'';
            default -> ch >= '0' && ch <= '9';
        };
    }

    /**
     * Whether {@code sql[start, end)} has no non-ASCII character. Case-insensitive matching folds {@code ı}/{@code İ} to
     * {@code I}, {@code ſ} to {@code S} and the Kelvin sign to {@code K}, while MySQL and PostgreSQL match keywords by ASCII
     * case only: a word that would EXEMPT a construct from rejection must be ASCII, or {@code ınsert} would hide a mutation.
     * Detection sites keep the folding reading (H2 upper-cases with English rules), which is the fail-closed one there.
     */
    static boolean isAsciiWord(final String sql, final int start, final int end) {
        for (int i = start; i < end; i++) {
            if (sql.charAt(i) >= 0x80) {
                return false;
            }
        }

        return true;
    }

    /**
     * Whether the character at {@code end} terminates a leading statement verb ({@code SELECT}, {@code INSERT},
     * {@code WITH}) in every dialect: end-of-string, ASCII SQL whitespace, or ASCII non-identifier punctuation
     * (including {@code '@'} for T-SQL {@code SELECT@x}/{@code SELECT@@VERSION}, and {@code '#'} only when it opens
     * a MyBatis {@code #{...}} marker), excluding ASCII control characters and any non-ASCII character (such as
     * {@code €}, combining marks, or zero-width spaces) that engines read as part of an identifier or implicit
     * stored-procedure name.
     */
    private static boolean isLeadingVerbBoundary(final String sql, final int end) {
        if (end >= sql.length()) {
            return true;
        }

        final char ch = sql.charAt(end);
        if (ch >= 0x80) {
            return false;
        }
        if (isTokenWhitespace(ch)) {
            return true;
        }
        if (ch == '#') {
            return end + 1 < sql.length() && sql.charAt(end + 1) == '{';
        }
        return ch > ' ' && ch != 0x7F && !isIdentifierChar(ch);
    }

    /**
     * Whether a non-ASCII character directly precedes or follows {@code sql[start, end)}. PostgreSQL, MySQL and SQLite
     * read every non-ASCII character, even NBSP, U+3000 or {@code €}, as part of an unquoted name, so a keyword glued
     * to one ({@code a€from}, {@code x€select}) is a fragment of a larger identifier there, not the keyword.
     */
    private static boolean touchesNonAscii(final String sql, final int start, final int end) {
        return start > 0 && sql.charAt(start - 1) >= 0x80 || end < sql.length() && sql.charAt(end) >= 0x80;
    }

    /**
     * Whether no dialect reads the word at {@code [start, end)} as part of a larger name: it starts a word
     * ({@link #isWordStart(String, int)}: not after {@code _}, {@code $}, a digit, {@code @}, {@code #}, {@code :} or
     * {@code .}, as in T-SQL's {@code x@select}) and touches no non-ASCII character ({@link #touchesNonAscii}). A word that
     * would END or EXEMPT a construct must be standalone, or the fragment of a name would hide what follows.
     */
    private static boolean isStandaloneWord(final String sql, final int start, final int end) {
        return isWordStart(sql, start) && !touchesNonAscii(sql, start, end);
    }

    /** Keywords reserved in every target dialect that can only follow an operand, never a statement verb. */
    private static boolean isOperandFollowingKeyword(final String word) {
        if (!isAsciiWord(word, 0, word.length())) {
            return false;
        }

        return switch (word.length()) {
            case 2 -> "IS".equalsIgnoreCase(word) || "IN".equalsIgnoreCase(word) || "OR".equalsIgnoreCase(word) || "AS".equalsIgnoreCase(word);
            case 3 -> "NOT".equalsIgnoreCase(word) || "AND".equalsIgnoreCase(word);
            case 4 -> "LIKE".equalsIgnoreCase(word);
            case 7 -> "BETWEEN".equalsIgnoreCase(word);
            default -> false;
        };
    }

    /** Returns {@code true} if the nested statement verb pending in a group that just closed (or runs to the end) saw its companion word. */
    private static boolean finishNestedDataChangeVerb(final ParenthesizedGroup group, final int[] companionWords) {
        if (group == null || group.nestedVerb == NESTED_VERB_NONE) {
            return false;
        }

        final byte verb = group.nestedVerb;
        final int[] atVerb = group.companionWordsAtVerb;
        companionWords[COMPANION_WORD_KINDS]--;
        final boolean set = companionWords[COMPANION_SET] > atVerb[COMPANION_SET];
        final boolean into = companionWords[COMPANION_INTO] > atVerb[COMPANION_INTO];

        return verb == NESTED_VERB_UPDATE ? set
                : verb == NESTED_VERB_MERGE ? into || companionWords[COMPANION_USING] > atVerb[COMPANION_USING]
                        : verb == NESTED_VERB_UPSERT ? into : into || set || companionWords[COMPANION_ROW_SOURCE] > atVerb[COMPANION_ROW_SOURCE];
    }

    /**
     * What a parenthesis group scanned by {@link #containsStatementStartMutationVerb} still has pending: the verb of a nested
     * statement waiting for its companion word, and a {@code WITH} list opened as the group's first word whose statement
     * verb is not resolved yet. The list is resolved as {@link #findKeywordIndexAfterWithClause} resolves it, from
     * the words and punctuation at the group's own level (a nested group counts as one unit), but it ends with the group.
     * One difference: a {@code SEARCH}/{@code CYCLE} clause that {@link #skipCteBodySuffix} cannot parse (malformed text)
     * leaves the top-level list unresolved, whereas a group reads that clause word by word.
     */
    private static final class ParenthesizedGroup {
        private byte nestedVerb;
        private int[] companionWordsAtVerb;

        private boolean cteListPending;
        private boolean cteListStartsStatement; // "AS (WITH": the verb is a statement start, rejected at once if it is a mutation verb, like a CTE body's first word
        private boolean expectCteName;
        private boolean atFirstToken;
        private boolean previousKeywordOpensCteBody; // the previous word at the group's level was AS or MATERIALIZED
        private boolean groupIsCteBody;
        private boolean cteBodyClosed;

        void startCteList(final boolean startsStatement) {
            cteListPending = true;
            cteListStartsStatement = startsStatement;
            expectCteName = true;
            atFirstToken = true;
            previousKeywordOpensCteBody = false;
            groupIsCteBody = false;
            cteBodyClosed = false;
        }

        /** Returns {@code true} (and ends the list) if the word at {@code [start, end)} is the statement verb. */
        boolean onCteListWord(final String sql, final int start, final int end, final boolean opensBody, final TokenizerConfig config,
                final HashScanMemo memo) {
            if (expectCteName) {
                expectCteName = atFirstToken && isRecursiveCteModifier(sql, start, end, config, memo);
            } else if (isQueryKeyword(sql, start, end) && isStandaloneWord(sql, start, end) || cteBodyClosed && !isCteBodySuffixKeyword(sql, start, end)) {
                // As in findKeywordIndexAfterWithClause, a verb glued into the CTE name is part of that name.
                cteListPending = false;
                return true;
            }

            previousKeywordOpensCteBody = opensBody;
            cteBodyClosed = false;
            atFirstToken = false;
            return false;
        }

        /** Returns {@code true} (and ends the list) if this '(' wraps the main statement after a complete CTE list. */
        boolean onCteListOpenGroup() {
            if (cteBodyClosed || expectCteName) {
                // After the list, '(' opens the main statement; in the CTE-name slot it is invalid in every dialect.
                cteListPending = false;
                return cteBodyClosed;
            }

            groupIsCteBody = previousKeywordOpensCteBody;
            return false;
        }

        void onCteListGroupClosed() {
            cteBodyClosed = groupIsCteBody;
        }

        void onCteListComma() {
            expectCteName = true;
            previousKeywordOpensCteBody = false;
            cteBodyClosed = false;
        }

        void onCteListQuotedName() {
            expectCteName = false;
            previousKeywordOpensCteBody = false;
            cteBodyClosed = false;
        }

        void onCteListPunctuation() {
            previousKeywordOpensCteBody = false;
            cteBodyClosed = false;
        }
    }

    // Share keyword lists so matching a leading clause never needs a varargs array or a substring.
    private static final String[] SELECT_VERB = { "SELECT" };
    private static final String[] INSERT_VERB = { "INSERT" };
    private static final String[] UPDATE_VERB = { "UPDATE" };
    private static final String[] DELETE_VERB = { "DELETE" };
    private static final String[] INSERT_OVERWRITE = { "INSERT", "OVERWRITE" };
    private static final String[] INSERT_OR_REPLACE = { "INSERT", "OR", "REPLACE" };
    private static final String[] ON_DUPLICATE_KEY_UPDATE = { "ON", "DUPLICATE", "KEY", "UPDATE" };

    /**
     * Every lexical mode that resolves a leading verb must agree on the entire requested clause.
     * A mode that finds no leading verb has no opinion. For example, MySQL reads {@code --x} as
     * operators while other dialects skip the line, so {@code "--x\nSELECT 1"} still resolves to
     * {@code SELECT}. If no mode accepts the text, retain the historical raw leading-token check.
     */
    private static boolean hasLeadingKeywords(final String sql, final String[] keywords) {
        if (Strings.isEmpty(sql)) {
            return false;
        }

        // Whitespace-separated initial words have the same bounds in every mode. Resolve these
        // without scanning the statement body, even when the remaining text is malformed.
        // A leading prefix of whitespace, '(' and plain block comments reads the same in every mode too, so it does
        // not force the mode loop below to mask the whole text.
        int next = plainLeadingPrefixEnd(sql);
        for (int i = 0; i < keywords.length; i++) {
            while (next < sql.length() && Character.isWhitespace(sql.charAt(next))) {
                next++;
            }
            if (next >= sql.length() || !Character.isLetter(sql.charAt(next))) {
                break;
            }
            final int end = identifierEnd(sql, next);
            if (i == 0 && isLeadingVerbBoundary(sql, end) && matchesAsciiKeyword(sql, next, end, "WITH")) {
                break; // The main statement follows a CTE list.
            }
            if (!isLeadingVerbBoundary(sql, end) || !matchesAsciiKeyword(sql, next, end, keywords[i])) {
                return false;
            }
            if (i + 1 == keywords.length) {
                if (end < sql.length() && sql.charAt(end) == '#') {
                    // "SELECT#{...}" must still run per-reading checks (e.g. Oracle / READING_TSQL_HASH turns multiline
                    // or non-plain "#{" into "_" glued onto the verb).
                    break;
                }
                return true;
            }
            next = end;
        }

        final TokenizerConfig config = DEFAULT_TOKENIZER_CONFIG;
        final HashScanMemo memo = hashScanMemo(sql);
        final int quoteAxes = lexicalAxes(sql);
        final boolean hasDashDash = sql.indexOf("--") >= 0;
        final boolean hasHash = sql.indexOf('#') >= 0;
        final boolean hasNestedComment = containsNestedBlockCommentOpener(sql);
        final boolean hasLoneCr = (hasDashDash || hasHash) && QueryUtil.hasLoneCarriageReturn(sql, sql.length());
        final int flatModes = hasDashDash ? 2 : 1;
        final int nestedModes = hasNestedComment ? 1 : 0;
        final int lfDashModes = hasLoneCr && hasDashDash ? (hasNestedComment ? 2 : 1) : 0;
        final int commentModes = flatModes + nestedModes + lfDashModes;
        boolean validMode = false;
        boolean foundVerb = false;
        String latestAcceptedMask = null;
        Set<String> earlierAcceptedMasks = null;
        for (int noEscapeQuotes = 0;; noEscapeQuotes = (noEscapeQuotes - quoteAxes) & quoteAxes) {
            if (!isSkippedLexicalMode(noEscapeQuotes, quoteAxes)) {
                for (int mode = 0; mode < commentModes; mode++) {
                    // Only the first mode requires whitespace after "--". Dialects with nested
                    // comments treat every "--" as a comment even when a word immediately follows.
                    // Also check LF-only "--" readings when a lone '\r' is present so "-- note\rSELECT 1\nDELETE ..."
                    // detects disagreement between CR-ending and LF-only dialects.
                    final int reading;
                    final boolean mysqlCommentRules;
                    if (mode < flatModes) {
                        reading = READING_DEFAULT;
                        mysqlCommentRules = mode == 0;
                    } else if (mode < flatModes + nestedModes) {
                        reading = READING_NESTED_COMMENTS;
                        mysqlCommentRules = false;
                    } else if (mode == flatModes + nestedModes) {
                        reading = READING_LF_DASH_COMMENTS;
                        mysqlCommentRules = false;
                    } else {
                        reading = READING_LF_DASH_COMMENTS | READING_NESTED_COMMENTS;
                        mysqlCommentRules = false;
                    }
                    final String masked = maskQuotedRegionsForClassification(sql, config, noEscapeQuotes, mysqlCommentRules, memo, reading);
                    if (masked == null) {
                        continue;
                    }

                    validMode = true;
                    if (masked.equals(latestAcceptedMask) || earlierAcceptedMasks != null && earlierAcceptedMasks.contains(masked)) {
                        continue;
                    }

                    final HashScanMemo maskedMemo = masked == sql ? memo : hashScanMemo(masked);
                    final int start = getLeadingQueryKeywordIndex(masked, config, maskedMemo);
                    if (start >= 0) {
                        if (!matchesLeadingKeywords(masked, start, keywords, config, maskedMemo)) {
                            return false;
                        }
                        foundVerb = true;
                    }

                    earlierAcceptedMasks = withAddedMask(earlierAcceptedMasks, latestAcceptedMask);
                    latestAcceptedMask = masked;
                }

                // When a nested "/*" appears, READING_DEFAULT returns null so valid nested comments like
                // "/* outer /* inner */ tail */ INSERT ..." still resolve via READING_NESTED_COMMENTS.
                // However, if a flat-comment dialect (MySQL/SQLite/Oracle) closes at the first "*/" and
                // exposes a DIFFERENT SQL statement verb (e.g. "/* outer /* inner */ DELETE FROM t; -- */\nSELECT 1"),
                // fail closed because flat and nesting dialects execute different statements.
                if (hasNestedComment) {
                    for (int mode = 0; mode < flatModes; mode++) {
                        final String masked = maskQuotedRegionsForClassification(sql, config, noEscapeQuotes, mode == 0, memo, READING_FLAT_COMMENTS);
                        if (masked == null) {
                            continue;
                        }
                        final HashScanMemo maskedMemo = masked == sql ? memo : hashScanMemo(masked);
                        final int start = getLeadingQueryKeywordIndex(masked, config, maskedMemo);
                        if (start >= 0) {
                            final int verbEnd = identifierEnd(masked, start);
                            if (isLeadingVerbBoundary(masked, verbEnd) && isCteStatementBoundaryKeyword(masked, start, verbEnd)
                                    && (!matchesAsciiKeyword(masked, start, verbEnd, keywords[0])
                                            || keywords.length > 1 && !hasUncommentedBlockCloseInFirstStatement(masked, start, mode == 0, config, maskedMemo)
                                                    && !matchesLeadingKeywords(masked, start, keywords, config, maskedMemo))) {
                                return false;
                            }
                        }
                    }
                }
            }

            if (noEscapeQuotes == quoteAxes) {
                break;
            }
        }

        // MySQL/MariaDB end '#' and "-- " comments only at '\n' (not at a lone '\r'). Check that reading as a veto so
        // "# note\rSELECT 1\nDELETE FROM t" rejects leading-keyword disagreement across dialects.
        if (hasLoneCr && (hasHash || hasDashDash)) {
            final int backslashAxes = quoteAxes & ALL_QUOTE_AXES;
            final int bracketBit = (quoteAxes & BRACKET_PUNCT_AXIS) != 0 ? BRACKET_PUNCT_AXIS : 0;

            for (int noEscapeQuotes = 0;; noEscapeQuotes = (noEscapeQuotes - backslashAxes) & backslashAxes) {
                final String masked = maskQuotedRegionsForClassification(sql, config, noEscapeQuotes | bracketBit, true, memo, READING_MYSQL);

                if (masked != null && !masked.equals(latestAcceptedMask) && (earlierAcceptedMasks == null || !earlierAcceptedMasks.contains(masked))) {
                    final HashScanMemo maskedMemo = masked == sql ? memo : hashScanMemo(masked);
                    final int start = getLeadingQueryKeywordIndex(masked, config, maskedMemo);
                    if (start >= 0 && !matchesLeadingKeywords(masked, start, keywords, config, maskedMemo)) {
                        return false;
                    }

                    earlierAcceptedMasks = withAddedMask(earlierAcceptedMasks, latestAcceptedMask);
                    latestAcceptedMask = masked;
                }

                if (noEscapeQuotes == backslashAxes) {
                    break;
                }
            }
        }

        // A single apostrophe inside an Oracle q/nq literal can expose a comment or closing
        // parenthesis to every ordinary reading. Resolve that dialect once, outside the quote axes.
        // Reaching here means every other reading that found a verb agreed with the requested one.
        if (containsOracleAlternativeQuote(sql)) {
            final String masked = maskQuotedRegionsForClassification(sql, config, ALL_QUOTE_AXES | BRACKET_PUNCT_AXIS, false, memo,
                    READING_ORACLE | READING_TSQL_HASH | READING_TYPED_EMPTY_LITERAL);
            if (masked != null) {
                final HashScanMemo maskedMemo = masked == sql ? memo : hashScanMemo(masked);
                final int start = getLeadingQueryKeywordIndex(masked, config, maskedMemo);
                return start < 0 ? foundVerb : matchesLeadingKeywords(masked, start, keywords, config, maskedMemo);
            }
        }

        if (validMode) {
            return foundVerb;
        }

        final int start = getLeadingQueryKeywordIndex(sql, config, memo);
        return start >= 0 && matchesLeadingKeywords(sql, start, keywords, config, memo);
    }

    /**
     * Returns the end of the longest leading run of whitespace, {@code (}, block comments and {@code -- } line comments
     * that every lexical mode of {@link #hasLeadingKeywords(String, String[])} reads alike: each block comment is
     * terminated and contains no nested {@code /*} (so flat and nesting readings close it at the same
     * {@code *}{@code /}), and each line comment has a space or tab after {@code --} (a comment under the MySQL rule too)
     * and ends at a LF or CRLF. Quotes, {@code #}, other {@code --} and anything else end the run, as their reading depends on
     * the mode.
     */
    private static int plainLeadingPrefixEnd(final String sql) {
        final int len = sql.length();
        int index = 0;

        while (index < len) {
            final char ch = sql.charAt(index);

            if (Character.isWhitespace(ch) || ch == '(') {
                index++;
            } else if (ch == '/' && index + 1 < len && sql.charAt(index + 1) == '*') {
                int close = -1;

                // Scan only this comment's body (a whole-text indexOf per comment would be quadratic). A nested opener
                // is checked first: in "/* a /*/" the flat reading closes at the '*' that the nesting reading opens with.
                for (int j = index + 2; j + 1 < len; j++) {
                    final char part = sql.charAt(j);

                    if (part == '/' && sql.charAt(j + 1) == '*') {
                        return index;
                    } else if (part == '*' && sql.charAt(j + 1) == '/') {
                        close = j;
                        break;
                    }
                }

                if (close < 0) {
                    return index;
                }

                index = close + 2;
            } else if (ch == '-' && index + 2 < len && sql.charAt(index + 1) == '-' && (sql.charAt(index + 2) == ' ' || sql.charAt(index + 2) == TAB)) {
                // "-- " is a line comment under the MySQL rule too. LF and CRLF end it identically in every dialect;
                // only a lone CR differs across dialects.
                int lineEnd = index + 3;

                while (lineEnd < len && sql.charAt(lineEnd) != ENTER && sql.charAt(lineEnd) != ENTER_2) {
                    lineEnd++;
                }

                if (lineEnd >= len) {
                    return index;
                }

                if (sql.charAt(lineEnd) == ENTER) {
                    index = lineEnd + 1;
                } else if (lineEnd + 1 < len && sql.charAt(lineEnd + 1) == ENTER) {
                    index = lineEnd + 2;
                } else {
                    return index;
                }
            } else {
                break;
            }
        }

        return index;
    }

    private static boolean matchesLeadingKeywords(final String sql, int start, final String[] keywords, final TokenizerConfig config, final HashScanMemo memo) {
        for (int i = 0; i < keywords.length; i++) {
            if (i != 0) {
                start = skipLeadingWhitespaceAndComments(sql, start, config, memo);
            }
            final int end = identifierEnd(sql, start);
            if (!isLeadingVerbBoundary(sql, end) || !matchesAsciiKeyword(sql, start, end, keywords[i])) {
                return false;
            }
            start = end;
        }

        return true;
    }

    /**
     * Whether {@code masked} (already masked by {@code maskQuotedRegionsForClassification} under {@code READING_FLAT_COMMENTS})
     * contains a stray uncommented {@code *}{@code /} before the first {@code ';'} — distinguishing valid nested-comment syntax
     * like {@code INSERT /* outer /* inner *}{@code / text *}{@code / OR REPLACE} from an executable flat-comment first statement.
     */
    private static boolean hasUncommentedBlockCloseInFirstStatement(final String masked, final int start, final boolean mysqlCommentRules,
            final TokenizerConfig config, final HashScanMemo memo) {
        for (int i = start, len = masked.length(); i < len; i++) {
            final char ch = masked.charAt(i);
            if (ch == ';') {
                return false;
            }
            if (ch == '*' && i + 1 < len && masked.charAt(i + 1) == '/') {
                return true;
            }
            if (ch == '-' && i + 1 < len && masked.charAt(i + 1) == '-' && (!mysqlCommentRules || isMySqlDashCommentStart(masked, len, i))) {
                i += 2;
                while (i < len && masked.charAt(i) != ENTER && masked.charAt(i) != ENTER_2) {
                    i++;
                }
            } else if (ch == '#' && isClassificationHashCommentStart(masked, len, i, config, memo)) {
                while (i + 1 < len && masked.charAt(i + 1) != ENTER && masked.charAt(i + 1) != ENTER_2) {
                    i++;
                }
            }
        }
        return false;
    }

    private static int getLeadingQueryKeywordIndex(final String sql, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (Strings.isEmpty(sql)) {
            return -1;
        }

        int index = skipLeadingWhitespaceAndComments(sql, 0, tokenizerConfig, memo);

        // A query may be wrapped in one or more leading parentheses, e.g. "(SELECT 1)" or
        // "(SELECT a FROM t1) UNION ALL (SELECT a FROM t2)". Skip past those so the leading verb
        // (SELECT/INSERT/...) is still recognized instead of being classified as no leading keyword.
        while (index < sql.length() && sql.charAt(index) == '(') {
            index = skipLeadingWhitespaceAndComments(sql, index + 1, tokenizerConfig, memo);
        }

        if (index >= sql.length()) {
            return -1;
        }

        if (!Character.isLetter(sql.charAt(index))) {
            return -1;
        }
        final int end = identifierEnd(sql, index);
        if (!(isLeadingVerbBoundary(sql, end) && matchesAsciiKeyword(sql, index, end, "WITH"))) {
            return index;
        }

        // Let findKeywordIndexAfterWithClause handle the single optional RECURSIVE modifier so a CTE named
        // "recursive" ("WITH RECURSIVE recursive(x) AS ...") is not skipped a second time.
        return findKeywordIndexAfterWithClause(sql, end, tokenizerConfig, memo);
    }

    private static int cteScanWordEnd(final String sql, int index, final boolean nameSlot) {
        // A CTE name can start with '_' or a supplementary letter. Consume the whole identifier
        // so a name such as _recursive or recursive followed by a combining mark is never a modifier.
        if (nameSlot && isParameterIdentifierStart(sql.codePointAt(index))) {
            do {
                index += Character.charCount(sql.codePointAt(index));
            } while (index < sql.length() && isIdentifierCodePoint(sql.codePointAt(index)));

            return index;
        }

        return Character.isLetter(sql.charAt(index)) ? identifierEnd(sql, index) : index;
    }

    private static boolean isCteBodyOpener(final String sql, final int start, final int end) {
        return matchesToken(sql, start, end, "AS", false) || matchesToken(sql, start, end, "MATERIALIZED", false);
    }

    private static boolean isRecursiveCteModifier(final String sql, final int start, final int end, final TokenizerConfig config, final HashScanMemo memo) {
        if (!matchesAsciiKeyword(sql, start, end, "RECURSIVE")) {
            return false;
        }

        // Some dialects allow a CTE named recursive. Only "recursive [ (columns) ] AS" fills
        // the name slot here. Look through names only, never into a nested query or CTE body.
        int next = skipLeadingWhitespaceAndComments(sql, end, config, memo);
        if (next < sql.length() && sql.charAt(next) == '(') {
            do {
                next = skipCteSuffixName(sql, next + 1, config, memo);
                if (next < 0) {
                    return true;
                }
                next = skipLeadingWhitespaceAndComments(sql, next, config, memo);
            } while (next < sql.length() && sql.charAt(next) == ',');

            if (next >= sql.length() || sql.charAt(next) != ')') {
                return true;
            }
            next = skipLeadingWhitespaceAndComments(sql, next + 1, config, memo);
        }

        return !matchesAsciiKeyword(sql, next, identifierEnd(sql, next), "AS");
    }

    private static int findKeywordIndexAfterWithClause(final String sql, final int fromIndex, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        return findKeywordIndexAfterWithClause(sql, fromIndex, tokenizerConfig, memo, false);
    }

    /**
     * Returns the index of the statement verb that follows the CTE list starting at {@code fromIndex}, or -1 if the list
     * resolves no verb. A top-level {@code ';'} always ends the search unresolved, so a later statement's verb never stands
     * in for the verb this statement lacks; with {@code withinStatement}, so does a {@code ';'} inside parentheses. So does
     * an invisible format character (U+200B, U+FEFF, ...) after a complete CTE list, whose reading differs between dialects.
     */
    private static int findKeywordIndexAfterWithClause(final String sql, int fromIndex, final TokenizerConfig tokenizerConfig, final HashScanMemo memo,
            final boolean withinStatement) {
        int depth = 0;
        // The identifier right after WITH [RECURSIVE] -- and after each top-level ',' separating
        // CTE definitions -- is a CTE name, never the statement verb. A dialect may allow verb-like
        // names ("WITH delete AS (SELECT 1) ..."), so consume the name before isQueryKeyword sees it.
        boolean expectCteName = true;
        boolean atFirstToken = true;
        // Whether the last keyword read at depth 0 was AS or [NOT] MATERIALIZED: only a top-level "(...)" group
        // directly after one is a CTE body; otherwise it is a CTE column list.
        boolean previousKeywordOpensCteBody = false;
        boolean groupIsCteBody = false;
        // Once a CTE body has closed at the top level, the CTE list can only continue with ','; a
        // top-level '(' there instead opens a parenthesized main statement, e.g.
        // "WITH t AS (SELECT 1) (SELECT * FROM t) UNION (SELECT * FROM t)".
        boolean cteBodyClosed = false;

        while (fromIndex < sql.length()) {
            fromIndex = skipLeadingWhitespaceAndComments(sql, fromIndex, tokenizerConfig, memo);

            if (fromIndex >= sql.length()) {
                break;
            }

            final char ch = sql.charAt(fromIndex);

            if (ch == '\'' || ch == '"' || ch == '`') {
                fromIndex = skipQuotedLiteral(sql, fromIndex, ch);

                if (depth == 0) {
                    expectCteName = false; // a quoted CTE name fills the name slot
                    previousKeywordOpensCteBody = false;
                    cteBodyClosed = false;
                }

                continue;
            } else if (ch == '[') {
                fromIndex = skipBracketQuotedIdentifier(sql, fromIndex);

                if (depth == 0) {
                    expectCteName = false; // a bracket-quoted CTE name fills the name slot
                    previousKeywordOpensCteBody = false;
                    cteBodyClosed = false;
                }

                continue;
            }

            if (ch == ';' && (withinStatement || depth == 0)) {
                return -1;
            }

            if (ch == '(') {
                if (depth == 0) {
                    if (expectCteName) {
                        return -1;
                    }

                    if (cteBodyClosed) {
                        // The CTE list is complete, so this parenthesis wraps the main statement
                        // itself. Skip the leading parenthesis/parentheses the same way
                        // getLeadingQueryKeywordIndex does and report the keyword inside them.
                        do {
                            fromIndex = skipLeadingWhitespaceAndComments(sql, fromIndex + 1, tokenizerConfig, memo);
                        } while (fromIndex < sql.length() && sql.charAt(fromIndex) == '(');

                        return (fromIndex < sql.length() && Character.isLetter(sql.charAt(fromIndex))) ? fromIndex : -1;
                    }

                    groupIsCteBody = previousKeywordOpensCteBody;
                }

                depth++;
                fromIndex++;
                continue;
            }

            if (ch == ')') {
                if (depth > 0) {
                    depth--;

                    if (depth == 0) {
                        cteBodyClosed = groupIsCteBody;
                    }
                }

                fromIndex++;
                continue;
            }

            if (ch == ',') {
                if (depth == 0) {
                    // Next CTE definition in the list: ", name [(columns)] AS (...)".
                    expectCteName = true;
                    previousKeywordOpensCteBody = false;
                    cteBodyClosed = false;
                }

                fromIndex++;
                continue;
            }

            final boolean nameSlot = depth == 0 && expectCteName;
            final int end = cteScanWordEnd(sql, fromIndex, nameSlot);
            if (end > fromIndex) {
                if (depth == 0) {
                    if (cteBodyClosed && isCteBodySuffixKeyword(sql, fromIndex, end)) {
                        // SEARCH/CYCLE belong to the preceding CTE. Their column-name slots may legally contain
                        // verbs such as INSERT, so consume the complete suffix before resolving the main statement.
                        fromIndex = skipCteBodySuffix(sql, fromIndex, tokenizerConfig, memo);

                        if (fromIndex < 0) {
                            return -1;
                        }

                        continue;
                    }

                    if (expectCteName) {
                        // A leading RECURSIVE modifier keeps the name slot open for the CTE name after it;
                        // callers always pass the index immediately after WITH.
                        expectCteName = atFirstToken && isRecursiveCteModifier(sql, fromIndex, end, tokenizerConfig, memo);
                    } else if (isQueryKeyword(sql, fromIndex, end) && isStandaloneWord(sql, fromIndex, end)) {
                        // A verb glued into the CTE name ("x€select", T-SQL "x@select") is part of that name.
                        return fromIndex;
                    } else if (cteBodyClosed && !isCteBodySuffixKeyword(sql, fromIndex, end)) {
                        // The CTE list is complete and this word is neither a query verb nor a
                        // SEARCH/CYCLE clause, so it is the statement verb itself (e.g. SQLite
                        // "WITH ... REPLACE INTO", CockroachDB "WITH ... UPSERT INTO"). Report it
                        // instead of skipping ahead to a later SELECT inside that statement.
                        return fromIndex;
                    }

                    // In "WITH materialized(n) AS (...)" the first group is a column list.
                    previousKeywordOpensCteBody = !nameSlot && isCteBodyOpener(sql, fromIndex, end);
                    cteBodyClosed = false;
                }

                atFirstToken = false;
                fromIndex = end;
                continue;
            }

            if (depth == 0 && cteBodyClosed && Character.getType(ch) == Character.FORMAT) {
                // An invisible format character (U+200B, U+FEFF, ...) after a complete CTE list leaves the statement verb
                // unresolved (fail closed, as containsStatementStartMutationVerb is on such text): PostgreSQL reads it as part
                // of the word glued to it, another engine may read it as a separator, and clearing the state below took the
                // word after "WITH a AS (SELECT 1)" + ZWSP + "REPLACE INTO t SELECT 1" for part of the CTE list and the
                // later SELECT for the statement verb.
                return -1;
            } else if (depth == 0 && !isLenientWhitespace(ch)) {
                // Any other top-level character is not valid between CTE definitions and the main
                // statement; stay conservative and treat what follows as unresolved. H2 reads NBSP (U+2007, U+202F,
                // NEL, ...) as whitespace, so such a character keeps the state, as in containsStatementStartMutationVerb: the
                // verb glued to it ("WITH x AS (SELECT 1)" + NBSP + "INSERT ...") is still the statement verb.
                previousKeywordOpensCteBody = false;
                cteBodyClosed = false;
            }

            fromIndex++;
        }

        return -1;
    }

    /**
     * Whether the word at {@code [start, end)} is a statement verb that can follow a CTE list: {@code SELECT}, {@code INSERT},
     * {@code UPDATE}, {@code DELETE} or {@code MERGE} (matched in place, without a substring).
     */
    private static boolean isQueryKeyword(final String sql, final int start, final int end) {
        return switch (end - start) {
            case 5 -> matchesToken(sql, start, end, "MERGE", false);
            case 6 -> matchesToken(sql, start, end, "SELECT", false) || matchesToken(sql, start, end, "INSERT", false)
                    || matchesToken(sql, start, end, "UPDATE", false) || matchesToken(sql, start, end, "DELETE", false);
            default -> false;
        };
    }

    /**
     * Returns {@code true} when the word at {@code [start, end)} is {@code SEARCH} or {@code CYCLE}: PostgreSQL/Oracle/MariaDB
     * {@code SEARCH ...} / {@code CYCLE ...} clauses may follow a recursive CTE body before the main statement.
     */
    private static boolean isCteBodySuffixKeyword(final String sql, final int start, final int end) {
        return matchesToken(sql, start, end, "SEARCH", false) || matchesToken(sql, start, end, "CYCLE", false);
    }

    /**
     * Skips one recursive CTE's SEARCH or CYCLE clause, returning the first position after the clause.
     * Both leading-verb resolution and nested-CTE scanning use this grammar so suffix names and their commas
     * never act as statement verbs or separators between CTE definitions. Also accepts MariaDB's CYCLE ... RESTRICT
     * and Oracle's CYCLE ... TO ... DEFAULT form without USING, whose default value is a literal (a string, a number,
     * {@code TRUE}, {@code FALSE} or {@code NULL}; see {@link #skipCteCycleLiteral}). Returns -1 for an incomplete clause.
     */
    private static int skipCteBodySuffix(final String sql, final int start, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        final boolean search = "SEARCH".equalsIgnoreCase(readKeyword(sql, start, tokenizerConfig, memo));
        int index = skipLeadingWhitespaceAndComments(sql, start + (search ? 6 : 5), tokenizerConfig, memo);

        if (search) {
            final String direction = readKeyword(sql, index, tokenizerConfig, memo);

            if (!("BREADTH".equalsIgnoreCase(direction) || "DEPTH".equalsIgnoreCase(direction))) {
                return -1;
            }

            index = skipCteSuffixKeyword(sql, index + direction.length(), "FIRST", tokenizerConfig, memo);
            index = skipCteSuffixKeyword(sql, index, "BY", tokenizerConfig, memo);
        }

        // BY/CYCLE column lists may contain several verb-like names, separated by commas.
        do {
            index = skipCteSuffixName(sql, index, tokenizerConfig, memo);

            if (index < 0) {
                return -1;
            }

            index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);

            if (search) {
                final String direction = readKeyword(sql, index, tokenizerConfig, memo);

                if ("ASC".equalsIgnoreCase(direction) || "DESC".equalsIgnoreCase(direction)) {
                    index = skipLeadingWhitespaceAndComments(sql, index + direction.length(), tokenizerConfig, memo);
                }

                if ("NULLS".equalsIgnoreCase(readKeyword(sql, index, tokenizerConfig, memo))) {
                    index = skipLeadingWhitespaceAndComments(sql, index + 5, tokenizerConfig, memo);
                    final String placement = readKeyword(sql, index, tokenizerConfig, memo);

                    if (!("FIRST".equalsIgnoreCase(placement) || "LAST".equalsIgnoreCase(placement))) {
                        return -1;
                    }

                    index = skipLeadingWhitespaceAndComments(sql, index + placement.length(), tokenizerConfig, memo);
                }
            }

            if (index >= sql.length() || sql.charAt(index) != ',') {
                break;
            }

            index++;
        } while (true);

        if (!search && "RESTRICT".equalsIgnoreCase(readKeyword(sql, index, tokenizerConfig, memo))) {
            return index + "RESTRICT".length();
        }

        index = skipCteSuffixKeyword(sql, index, "SET", tokenizerConfig, memo);
        index = skipCteSuffixName(sql, index, tokenizerConfig, memo);

        if (search || index < 0) {
            return index;
        }

        index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);

        if ("TO".equalsIgnoreCase(readKeyword(sql, index, tokenizerConfig, memo))) {
            // Constant values may be quoted or typed; their interior words do not delimit the suffix.
            index = skipCteCycleValue(sql, index + 2, "DEFAULT", tokenizerConfig, memo);

            if (index >= 0) {
                // Oracle ends CYCLE at its default value, a character string or a number (the common "TO 1 DEFAULT 0");
                // PostgreSQL continues with USING path.
                final int valueEnd = skipCteCycleLiteral(sql, skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo), tokenizerConfig, memo);

                if (valueEnd >= 0) {
                    final int afterValue = skipLeadingWhitespaceAndComments(sql, valueEnd, tokenizerConfig, memo);

                    // A PostgreSQL constant can continue with a cast or another newline-separated string.
                    // Only an actual statement/CTE boundary establishes Oracle's shorter clause form.
                    if (afterValue == sql.length() || ",();".indexOf(sql.charAt(afterValue)) >= 0
                            || Character.isLetter(sql.charAt(afterValue)) && isCteStatementBoundaryKeyword(sql, afterValue, identifierEnd(sql, afterValue))) {
                        return valueEnd;
                    }
                }
            }

            index = skipCteCycleValue(sql, index, "USING", tokenizerConfig, memo);
        } else {
            index = skipCteSuffixKeyword(sql, index, "USING", tokenizerConfig, memo);
        }

        return skipCteSuffixName(sql, index, tokenizerConfig, memo);
    }

    private static int skipCteSuffixKeyword(final String sql, int index, final String keyword, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (index < 0) {
            return -1;
        }

        index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);
        return matchesToken(sql, index, identifierEnd(sql, index), keyword, false) ? index + keyword.length() : -1;
    }

    private static int skipCteSuffixName(final String sql, int index, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        if (index < 0) {
            return -1;
        }

        index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo);

        if (index >= sql.length()) {
            return -1;
        }

        final char ch = sql.charAt(index);

        if ((ch == 'U' || ch == 'u') && index + 2 < sql.length() && sql.charAt(index + 1) == '&' && sql.charAt(index + 2) == '"') {
            // PostgreSQL's U&"..." and optional UESCAPE literal form one identifier. Its Unicode escapes
            // do not escape the closing quote; only doubled quotes do. Keep the entire name out of verb scanning.
            final int close = quotedTokenEndIndex(sql, index + 3, '"', false);

            if (close >= sql.length()) {
                return -1;
            }

            index = skipLeadingWhitespaceAndComments(sql, close + 1, tokenizerConfig, memo);
            final int escapeKeywordEnd = index + 7;

            if (!sql.regionMatches(true, index, "UESCAPE", 0, 7)
                    || escapeKeywordEnd < sql.length() && isByteLexerIdentifierChar(sql.charAt(escapeKeywordEnd))) {
                return close + 1;
            }

            index = skipLeadingWhitespaceAndComments(sql, escapeKeywordEnd, tokenizerConfig, memo);

            if (index >= sql.length()) {
                return -1;
            }

            if (sql.charAt(index) == '$') {
                final int end = dollarQuoteEnd(sql, index);

                if (end != 0) {
                    return end;
                }

                // Classification masks a dollar literal's contents and tag, retaining only its outer '$' characters
                // unless an identifier is glued directly to the closing '$' (which masks the closing '$' as well).
                final int dollarStart = index;
                while (++index < sql.length() && sql.charAt(index) == ' ') {
                    // Skip only the mask, never executable SQL between dollar characters.
                }

                return index < sql.length() && sql.charAt(index) == '$' ? index + 1
                        : index - dollarStart >= 4 && isGluedToDollarQuoteEnd(sql, index) ? index : -1;
            }

            final boolean escapeString = sql.charAt(index) == 'E' || sql.charAt(index) == 'e';

            if (escapeString) {
                index++;
            }

            if (index >= sql.length() || sql.charAt(index) != '\'') {
                return -1;
            }

            int escapeEnd = quotedTokenEndIndex(sql, index + 1, '\'', escapeString) + 1;

            // PostgreSQL joins string literals separated by a line break into one before it reads the escape character
            // (UESCAPE ''<newline>'!' escapes with '!'), so each continuation belongs to the clause as well.
            while (escapeEnd <= sql.length()) {
                final int next = skipLeadingWhitespaceAndComments(sql, escapeEnd, tokenizerConfig, memo);

                if (next >= sql.length() || sql.charAt(next) != '\'' || !QueryUtil.containsLineBreak(sql, escapeEnd, next)) {
                    break;
                }

                escapeEnd = quotedTokenEndIndex(sql, next + 1, '\'', escapeString) + 1;
            }

            return escapeEnd <= sql.length() ? escapeEnd : -1;
        }

        if (ch == '"' || ch == '`' || ch == '[') {
            return ch == '[' ? skipBracketQuotedIdentifier(sql, index) : skipQuotedLiteral(sql, index, ch);
        }

        if (!isByteLexerIdentifierChar(ch)) {
            return -1;
        }

        // PostgreSQL accepts non-ASCII name bytes, including combining marks and supplementary characters. An Oracle name
        // may also contain '#' ("ID#"), which must not be left behind to be skipped as a hash comment with the clause's rest.
        do {
            index++;
        } while (index < sql.length() && (isByteLexerIdentifierChar(sql.charAt(index)) || sql.charAt(index) == '#'));

        return index;
    }

    /**
     * Skips a CYCLE mark value up to and including {@code followingKeyword} ({@code DEFAULT} or {@code USING}), returning
     * the position after that keyword, or -1 if the value is empty or cannot be a constant.
     *
     * <p>A constant opens a parenthesized type modifier or argument list directly after a name
     * ({@code 'Y'::char(1)}, {@code numeric((3), 0) '1'}), or may itself start with a parenthesized expression
     * ({@code (true)}); any other {@code (} ends the scan unresolved. Parentheses may nest within such a group, but
     * statements cannot.
     * Stopping at anything else keeps the scan out of a following nested statement: scanning on until the keyword lets every
     * level of nested {@code (WITH ... CYCLE ...} groups rescan all deeper levels, which is quadratic.</p>
     */
    private static int skipCteCycleValue(final String sql, int index, final String followingKeyword, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        if (index < 0) {
            return -1;
        }

        boolean valueSeen = false;
        boolean afterName = false;
        int depth = 0;

        while ((index = skipLeadingWhitespaceAndComments(sql, index, tokenizerConfig, memo)) < sql.length()) {
            final char ch = sql.charAt(index);
            boolean name = false;

            if (ch == '\'' || ch == '"' || ch == '`' || ch == '[') {
                // Masking blanks a q-quote's delimiters, so a "'" delimiter here can only be the empty literal of a
                // PostgreSQL typed literal ("q''" for a type named q): not an Oracle alternative quote.
                final int alternativeEnd = ch == '\'' && isOracleAlternativeQuoteStart(sql, index) && sql.charAt(index + 1) != '\''
                        ? oracleAlternativeQuoteEnd(sql, index)
                        : -1;
                index = alternativeEnd >= 0 ? alternativeEnd : ch == '[' ? skipBracketQuotedIdentifier(sql, index) : skipQuotedLiteral(sql, index, ch);
                name = ch != '\''; // a quoted identifier can name a type: "char"(1)
            } else if (ch == '$') {
                final int end = dollarQuoteEnd(sql, index);

                if (end < 0) {
                    return -1;
                }

                index = end > 0 ? end : index + 1;
            } else if (Character.isLetter(ch)) {
                final int end = identifierEnd(sql, index);

                if (depth == 0 && matchesToken(sql, index, end, followingKeyword, false)) {
                    return valueSeen ? end : -1;
                }

                if (isCteStatementBoundaryKeyword(sql, index, end) || depth > 0 && matchesToken(sql, index, end, "WITH", false)) {
                    // Nested WITH lists and statement verbs cannot be CYCLE mark values. Stop before traversing their bodies,
                    // preserving linear scanning even when malformed input contains many groups without an early SELECT.
                    return -1;
                }

                index = end;
                name = true;
            } else if (ch == ';' || depth == 0 && (ch == ')' || ch == ',')) {
                return -1;
            } else if (ch == '(') {
                if (depth == 0 && valueSeen && !afterName) {
                    return -1;
                }

                depth++;
                index++;
            } else {
                if (ch == ')') {
                    depth--;
                }

                index++;
            }

            afterName = name;
            valueSeen = true;
        }

        return -1;
    }

    /**
     * Returns the end of the literal at {@code index} that can be Oracle's CYCLE default value: a string with an optional
     * {@code N}/{@code E}/{@code Q} prefix (including an Oracle {@code q'[...]'} literal), an optionally signed number
     * ({@code 0}, {@code -1}, {@code 1.5e3}, {@code 2f}), or {@code TRUE}/{@code FALSE}/{@code NULL}; -1 if none starts there.
     */
    private static int skipCteCycleLiteral(final String sql, int index, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        final int len = sql.length();

        if (index >= len) {
            return -1;
        }

        final boolean signed = sql.charAt(index) == '+' || sql.charAt(index) == '-';

        if (signed) {
            index = skipLeadingWhitespaceAndComments(sql, index + 1, tokenizerConfig, memo);
        }

        int end = index;
        boolean digits = false;

        while (end < len && isAsciiDigit(sql.charAt(end))) {
            end++;
            digits = true;
        }

        if (end < len && sql.charAt(end) == '.') {
            end++;

            while (end < len && isAsciiDigit(sql.charAt(end))) {
                end++;
                digits = true;
            }
        }

        if (digits) {
            if (end < len && (sql.charAt(end) == 'e' || sql.charAt(end) == 'E')) {
                int exponent = end + 1;

                if (exponent < len && (sql.charAt(exponent) == '+' || sql.charAt(exponent) == '-')) {
                    exponent++;
                }

                if (exponent < len && isAsciiDigit(sql.charAt(exponent))) {
                    end = exponent;

                    while (end < len && isAsciiDigit(sql.charAt(end))) {
                        end++;
                    }
                }
            }

            if (end < len && "fFdD".indexOf(sql.charAt(end)) >= 0) {
                end++; // Oracle BINARY_FLOAT / BINARY_DOUBLE literal suffix
            }

            return end < len && isByteLexerIdentifierChar(sql.charAt(end)) ? -1 : end;
        }

        if (signed) {
            return -1;
        }

        int quote = index;

        while (quote < len && quote - index < 2 && "NnEeQq".indexOf(sql.charAt(quote)) >= 0) {
            quote++;
        }

        if (quote < len && sql.charAt(quote) == '\'') {
            // As in skipCteCycleValue: a "'" delimiter can only be the empty literal of a typed literal named q/nq.
            final int alternativeEnd = isOracleAlternativeQuoteStart(sql, quote) && sql.charAt(quote + 1) != '\'' ? oracleAlternativeQuoteEnd(sql, quote) : -1;
            if (alternativeEnd >= 0) {
                return alternativeEnd;
            }
            final int close = quotedTokenEndIndex(sql, quote + 1, '\'', quote > index && (sql.charAt(quote - 1) == 'e' || sql.charAt(quote - 1) == 'E'));
            return close < len ? close + 1 : -1;
        }

        final String word = readKeyword(sql, index, tokenizerConfig, memo);

        return "TRUE".equalsIgnoreCase(word) || "FALSE".equalsIgnoreCase(word) || "NULL".equalsIgnoreCase(word) ? index + word.length() : -1;
    }

    private static boolean isCteStatementBoundaryKeyword(final String sql, final int start, final int end) {
        return isQueryKeyword(sql, start, end) || isMutationVerb(sql, start, end, false) || switch (end - start) {
            case 4 -> matchesToken(sql, start, end, "CALL", false) || matchesToken(sql, start, end, "EXEC", false);
            case 5 -> matchesToken(sql, start, end, "TABLE", false);
            case 6 -> matchesToken(sql, start, end, "VALUES", false);
            case 7 -> matchesToken(sql, start, end, "EXECUTE", false);
            default -> false;
        };
    }

    private static int skipLeadingWhitespaceAndComments(final String sql, final int fromIndex, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        return skipLeadingWhitespaceAndComments(sql, fromIndex, sql.length(), tokenizerConfig, memo);
    }

    /** Skips leading trivia up to {@code toIndex} (exclusive), retaining the full SQL as context for hash classification. */
    private static int skipLeadingWhitespaceAndComments(final String sql, int fromIndex, final int toIndex, final TokenizerConfig tokenizerConfig,
            final HashScanMemo memo) {
        if (fromIndex < toIndex) {
            final char first = sql.charAt(fromIndex);

            // Fast exit: an ASCII character that is neither whitespace nor a comment opener's first character.
            if (first > ' ' && first < 0x80 && first != '-' && first != '/' && first != '#') {
                return fromIndex;
            }
        }

        while (fromIndex < toIndex) {
            while (fromIndex < toIndex && Character.isWhitespace(sql.charAt(fromIndex))) {
                fromIndex++;
            }

            if (fromIndex >= toIndex) {
                break;
            }

            if ((fromIndex + 1 < toIndex) && sql.charAt(fromIndex) == '-' && sql.charAt(fromIndex + 1) == '-') {
                fromIndex += 2;

                while (fromIndex < toIndex && sql.charAt(fromIndex) != '\n' && sql.charAt(fromIndex) != '\r') {
                    fromIndex++;
                }

                continue;
            }

            if ((fromIndex + 1 < toIndex) && sql.charAt(fromIndex) == '/' && sql.charAt(fromIndex + 1) == '*') {
                fromIndex += 2;

                while ((fromIndex + 1 < toIndex) && !(sql.charAt(fromIndex) == '*' && sql.charAt(fromIndex + 1) == '/')) {
                    fromIndex++;
                }

                fromIndex = Math.min(fromIndex + 2, toIndex);
                continue;
            }

            if (sql.charAt(fromIndex) == '#' && isClassificationHashCommentStart(sql, sql.length(), fromIndex, tokenizerConfig, memo)) {
                do {
                    fromIndex++;
                } while (fromIndex < toIndex && sql.charAt(fromIndex) != '\n' && sql.charAt(fromIndex) != '\r');

                continue;
            }

            break;
        }

        return fromIndex;
    }

    private static int skipQuotedLiteral(final String sql, final int fromIndex, final char quoteChar) {
        final int close = quotedTokenEndIndex(sql, fromIndex + 1, quoteChar, true);
        return close < sql.length() ? close + 1 : sql.length();
    }

    private static int skipBracketQuotedIdentifier(final String sql, final int fromIndex) {
        final int close = bracketIdentifierEndIndex(sql, fromIndex + 1);
        return close < sql.length() ? close + 1 : sql.length();
    }

    /**
     * Finds the {@code ']'} closing a SQL Server bracket identifier (doubled {@code "]]"} escapes), even
     * when the {@code '['} is glued to an identifier. Unlike the tokenizer's subscript-aware
     * {@link #subscriptEndIndex(String, int, boolean, QuoteScanMemo)}, classification must keep this SQL Server reading
     * (e.g. {@code a[']} is column {@code a} aliased {@code '}); the PostgreSQL reading is checked
     * separately as a mode in which brackets are plain punctuation.
     */
    private static int bracketIdentifierEndIndex(final String sql, final int fromIndex) {
        return quotedTokenEndIndex(sql, fromIndex, ']', false);
    }

    private static String readKeyword(final String sql, int fromIndex, final TokenizerConfig tokenizerConfig, final HashScanMemo memo) {
        fromIndex = skipLeadingWhitespaceAndComments(sql, fromIndex, tokenizerConfig, memo);

        if (fromIndex >= sql.length() || !Character.isLetter(sql.charAt(fromIndex))) {
            return "";
        }

        return sql.substring(fromIndex, identifierEnd(sql, fromIndex));
    }

    /** Callers already stand on a keyword/identifier; no text is needed to compare its bounds. */
    private static int identifierEnd(final String sql, int index) {
        while (index < sql.length() && isIdentifierChar(sql.charAt(index))) {
            index++;
        }
        return index;
    }
}
