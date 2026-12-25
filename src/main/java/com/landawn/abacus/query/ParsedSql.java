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

import static com.landawn.abacus.query.QueryUtil.containsLineBreak;
import static com.landawn.abacus.query.QueryUtil.equalsAsciiIgnoreCase;
import static com.landawn.abacus.query.QueryUtil.isWhitespaceOrSpaceChar;
import static com.landawn.abacus.query.SqlParser.isCommentOrSpaceToken;
import static com.landawn.abacus.query.SqlParser.matchesAsciiKeyword;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.pool.KeyedObjectPool;
import com.landawn.abacus.pool.PoolFactory;
import com.landawn.abacus.pool.Poolable;
import com.landawn.abacus.pool.PoolableAdapter;
import com.landawn.abacus.util.IOUtil;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.IntList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Represents a parsed SQL statement with support for named parameters and parameterized queries.
 * This class handles SQL parsing to extract named parameters (e.g., {@code :userId}, {@code #{userId}}) and converts
 * them to standard JDBC parameter placeholders ({@code ?}).
 *
 * <p>The class maintains an internal cache (a keyed object pool) of parsed SQL statements for performance
 * optimization, so repeated calls to {@link #parse(String)} with the same SQL string typically return the same cached
 * instance. The cache is bounded: a statement evicted from the pool is parsed again on its next use, yielding a new,
 * equal instance. Only SQL whose length as given (surrounding whitespace included) does not exceed
 * {@code 4096} characters is cached; longer SQL is parsed fresh on every call, so that oversized
 * statements (for example a batch {@code INSERT} with thousands of inlined rows) neither evict the small, frequently
 * reused statements nor pin large strings in memory.</p>
 *
 * <p>Supported parameter formats, only one of which may be used in a statement:</p>
 * <ul>
 *   <li>Named parameters: {@code :paramName} or a dotted property path such as
 *       {@code :user.address.city}</li>
 *   <li>iBatis/MyBatis style {@code #{paramName}} allows whitespace inside the braces, including nonbreaking spaces.
 *       The name ends at the first unquoted comma or colon. For example, {@code #{ id, jdbcType=BIGINT }}
 *       and {@code #{id:BIGINT}} both bind {@code id}, while {@code #{map['a:b,c']:VARCHAR}} binds
 *       {@code map['a:b,c']}. Comments are no part of the name. Empty or blank bodies such as {@code #{ }}
 *       remain literal text. The parser rejects a missing name before a comma or colon, as in
 *       {@code #{:id}}, or an unpaired UTF-16 surrogate in the property name.</li>
 *   <li>Standard JDBC placeholders: {@code ?}</li>
 * </ul>
 *
 * <p>A colon-style parameter name follows Unicode identifier grammar. Each dot-separated segment
 * starts with {@code _} or a Unicode identifier-start code point and continues with {@code _} or
 * Unicode identifier-part code points. Digits are therefore allowed only after the first code point of
 * each segment. The parser uses {@link Character#isUnicodeIdentifierStart(int)} and
 * {@link Character#isUnicodeIdentifierPart(int)}, with the restrictions on invisible characters
 * described in {@link #parse(String)}. An unpaired UTF-16 surrogate in, immediately before, or immediately after a prospective parameter
 * name is rejected. A colon glued to a closing quote, parenthesis or bracket is not a marker: it separates the
 * key and value of a compact {@code JSON_OBJECT('key':value)}, or bounds a slice ({@code arr[f(x):n]}).</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = :userId AND status = :status");
 * String parameterized = parsed.parameterizedSql();           // "SELECT * FROM users WHERE id = ? AND status = ?"
 * ImmutableList<String> params = parsed.namedParameters();    // ["userId", "status"]
 * }</pre>
 *
 * <h2>Data operations</h2>
 *
 * <p>Parameter detection and conversion is only performed when the SQL is recognized as a
 * data operation statement: one whose first token, not counting comments, opening parentheses and semicolons, is
 * {@code SELECT}, {@code INSERT}, {@code UPDATE}, {@code DELETE}, {@code WITH}, {@code MERGE},
 * {@code CALL}, {@code VALUES}, {@code TABLE}, {@code EXPLAIN}, {@code REPLACE} or {@code UPSERT} (CockroachDB,
 * YugabyteDB, Apache Phoenix).</p>
 * <ul>
 *   <li>A quoted name or bracket group may be glued to the keyword, as in {@code SELECT"a"}.</li>
 *   <li>A leading semicolon, as in SQL Server's {@code ;WITH cte AS (...) SELECT ...}, is kept in the parameterized
 *       SQL.</li>
 *   <li>Leading byte-order marks ({@code U+FEFF}) and {@link Character#isWhitespace(char) whitespace} are skipped
 *       without shifting parameter offsets in the original SQL.</li>
 *   <li>JDBC call escapes (<code>{call ...}</code> and <code>{? = call ...}</code>) are recognized as {@code CALL}. The
 *       return-value slot may also be a named or MyBatis marker (<code>{:result = call f(:param)}</code>,
 *       <code>{#{result, mode=OUT, jdbcType=INTEGER} = call f(#{param})}</code>).</li>
 * </ul>
 * <p>For any other SQL, no parameter substitution is performed, {@link #namedParameters()} is empty, and comments remain
 * in the parameterized SQL.</p>
 *
 * <p>In either case, any trailing semicolons and surrounding whitespace are stripped from the parameterized SQL, so
 * {@code "SELECT * FROM x;"}, {@code "SELECT * FROM x;;"} and {@code "SELECT * FROM x ; ;"}
 * all produce {@code "SELECT * FROM x"}. The one exception is SQL that ends with the {@code END} or {@code END name} of a
 * procedural block, where Oracle requires the semicolon and exactly one is kept: a {@code BEGIN} or {@code DECLARE}
 * block, or a {@code CREATE [OR REPLACE] [EDITIONABLE|NONEDITIONABLE]} statement for a {@code FUNCTION},
 * {@code PROCEDURE}, {@code TRIGGER}, {@code PACKAGE} or {@code TYPE} ({@code "BEGIN p(1); END;"} is unchanged). None is
 * added where the source has none. SQL Server requires the semicolon after {@code MERGE}, but it is stripped there too,
 * because Oracle rejects it: append it to the parameterized SQL before running a {@code MERGE} on SQL Server.</p>
 *
 * <h2>Literals</h2>
 *
 * <p>Markers inside quoted literals, quoted identifiers and unambiguous SQL comments are ignored, also inside
 * subscripts.</p>
 * <p>The single backslash in {@code ESCAPE '\'} is the entire escape character. Whitespace or SQL comments
 * between {@code ESCAPE} and the literal do not affect the recognition of subsequent parameters.
 * An {@code ESCAPE} inside a comment or quoted text has no effect on the next literal.</p>
 * <ul>
 *   <li>PostgreSQL dollar-quoted strings ({@code $$...$$} and {@code $tag$...$tag$}) and Oracle alternative literals
 *       ({@code q'[it's :text]'} or {@code nq'!it's :text!'}) are kept as written. The ambiguous {@code q''} and
 *       {@code nq''} count as typed empty strings. A complete Oracle literal takes precedence; without a matching closer,
 *       both {@code q'ordinary'} and {@code q'-42'} are ordinary typed strings. A lone dollar tag can name an
 *       identifier. Adjacent complete dollar-quoted regions remain opaque to marker detection, including
 *       inside subscripts.</li>
 *   <li>A marker next to a literal still binds: {@code SELECT ARRAY[$$:x$$], :id}, {@code ARRAY['a', :id]} and
 *       {@code ARRAY['a', #{id}]} all bind {@code id}.</li>
 *   <li>Where a literal inside a subscript ends depends on the dialect once it contains a backslash: MySQL reads
 *       {@code \'} as an escaped quote, standard-conforming strings read {@code 'a\'} as a complete literal. The subscript
 *       scanners evaluate the token under both readings and bind a marker only when the readings agree on its position
 *       ({@code ARRAY['it''s :x', :id]} and {@code ARRAY['a\\', :id]} bind {@code id}; {@code ARRAY[E'a\\b', ?]} counts
 *       one placeholder).</li>
 *   <li>A token on which the readings disagree is left verbatim, by design and fail-safe: {@code ARRAY['a\'', :id]},
 *       {@code ARRAY['a\'', #{id}]} and {@code ARRAY['a\'', ?]} bind and count nothing, so a leftover marker fails loudly
 *       at the driver instead of a literal being silently rewritten. Bindings outside that token are unaffected
 *       ({@code ARRAY['a\'', :x] AND id = :id} binds only {@code id}).</li>
 *   <li>A PostgreSQL escape string is never ambiguous, since that syntax always processes backslash escapes:
 *       {@code ARRAY[E'it\'s :literal', :id]} binds {@code id} and keeps the literal intact.</li>
 * </ul>
 *
 * <h2>Brackets: subscript or quoted identifier</h2>
 *
 * <ul>
 *   <li>A group glued to an identifier is a subscript, so its markers are parameters ({@code arr[:i]}, {@code ARRAY[?]},
 *       {@code arr[?, ?]}).</li>
 *   <li>A standalone group is a bracket-quoted identifier and is preserved ({@code [what?]}, {@code [#{name}]}) unless its
 *       first non-blank content is a {@code :name} binding or a positional placeholder ({@code [:name]},
 *       {@code [ :name ]}, {@code [?]}). Such a group is a subscript whose content is inspected for all parameter styles, so
 *       {@code [:id, ?]} and {@code [?, #{id}]} are rejected as mixed styles.</li>
 *   <li>As a consequence, an unqualified bracket-quoted identifier whose first character is {@code ':'} (for example the
 *       SQL Server column reference {@code SELECT [:identifier] FROM t}) is parameterized. Qualify it
 *       ({@code t.[:identifier]}) to keep it literal: a group after a qualification dot is always a quoted identifier, also
 *       across whitespace or comments ({@code table. [:name]}).</li>
 *   <li>In {@code JSON_OBJECT(:key:[a :b])} the key is a binding and the entire bracketed column name is literal, even if it
 *       contains quotes, parameter markers or escaped closing brackets. This also applies with whitespace or comments
 *       after the colon, as in {@code JSON_OBJECT(:key : [?])}.</li>
 *   <li>A chained subscript, that is a group that follows a subscript glued to an identifier, is inspected under the same
 *       rules as the first group ({@code x['a', :b]['c', :d]}, {@code x[?]['c', ?]}, {@code x[#{a}]['c', #{b}]}).
 *       Whitespace and comments between the groups do not break the chain ({@code x[?] ['c', ?]} binds both
 *       placeholders), nor do brackets inside dollar quotes or nested comments ({@code arr[$$]$$]['x] :literal', :idx]}
 *       binds only {@code idx}). An unquoted identifier (including a combining mark or supplementary letter at the end) or
 *       a MyBatis binding can start a chain.</li>
 *   <li>A quoted name starts no chain, so the groups after it follow the standalone rules. In {@code SELECT [a] [b:c]} and
 *       {@code SELECT t.[a] [b:c]} the second group is a SQL Server alias. {@code "q"[?]['a', ?]} and
 *       {@code t."q"[?]['a', ?]} count only the first {@code ?}, while {@code "q"[?][?]} counts both. A backtick-quoted
 *       ({@code `q`[?]['a', ?]}) or bracket-quoted ({@code [q][?]['a', ?]}) root behaves the same.</li>
 *   <li>A {@code ?} between two operands inside a subscript is an operator, as it is outside brackets, so
 *       {@code ARRAY [:payload ? 'key']} binds one named parameter. Operand boundaries respect SQL operators, parentheses,
 *       quoted values, and block or dash-line comments. A marker that opens or closes a subscript element has no operand on
 *       one side and remains a placeholder (the last marker of {@code ARRAY[doc ? ?]}) unless it opens an explicitly typed
 *       unary geometric expression (see below).</li>
 *   <li>A preserved {@code ?}, as in {@code [what?]} or {@code t.[what?]}, is emitted by {@link #parameterizedSql()} but not
 *       counted by {@link #parameterCount()}, so a caller that binds by counting {@code ?} characters in the output would
 *       over-count. Bind by {@code parameterCount()} and keep {@code ?} out of bracket-quoted identifiers that a JDBC driver
 *       would otherwise read as placeholders.</li>
 * </ul>
 *
 * <h2>Comments</h2>
 *
 * <p>Comments are normally removed during parameter conversion. These are kept as written, and markers in them are
 * ignored unless stated otherwise:</p>
 * <ul>
 *   <li>Complete nested block comments, and block and dash-line comments inside a subscript.</li>
 *   <li>Compact dash comments such as {@code --debit} following SQL text, through their line terminator. This preserves the
 *       text both on databases that read it as a comment and on MySQL, which can read it as subtraction of a negative
 *       value.</li>
 *   <li>A {@code #} line following SQL text, through its line terminator: MySQL reads it as a comment, PostgreSQL as an
 *       operator ({@code SET flags = flags # 4 WHERE id = 5}, {@code SET flags = flags#4 WHERE id = 5}). Some of these lines
 *       are rejected (see below).</li>
 *   <li>MySQL/MariaDB executable comments ({@code /*! ... *}{@code /}, {@code /*M! ... *}{@code /}) and optimizer hints
 *       ({@code /*+ ... *}{@code /}), which are code to the database. Markers inside an executable comment are not supported:
 *       MySQL binds them, but {@link #parameterCount()} does not count them ({@code b = ? /*! AND c = ? *}{@code /} counts 1),
 *       so the statement fails at execution (a parameter-count mismatch or a syntax error) rather than binding the wrong
 *       values.</li>
 *   <li>Block comments of SQL that starts with the {@code -- Keep comments} directive.</li>
 *   <li>Line breaks and block comments that decide what H2 (which reads {@code //} as a line comment) or MySQL (which reads a
 *       {@code #} operator as one) runs. An H2 {@code //} comment is SQL to this class, so its markers are bound like any
 *       others. {@link #parameterizedSql()} describes what is kept.</li>
 * </ul>
 *
 * <h2>Lines rejected as ambiguous</h2>
 *
 * <p>Some comments end in different places on different databases, so a marker near them would be bound under one reading
 * only. The parser rejects the following, also under the keep-comments directive:</p>
 * <ul>
 *   <li>A kept {@code #} line that holds a possible binding ({@code ?}, {@code :name} or <code>#{name}</code>). Put a bound
 *       XOR operand on the next line to avoid this ambiguity. In a line of words, a final question mark attached to an
 *       ordinary word ({@code # is it ok?}) is punctuation.</li>
 *   <li>A kept {@code #} line whose operator reading has a quote or block comment that extends into the next line. Resuming
 *       tokenization at that line could rewrite literal text or bind a marker inside it. In prose, the endings {@code 's},
 *       {@code n't}, {@code 'd}, {@code 'm}, {@code 're}, {@code 'll} and {@code 've} can be contractions
 *       ({@code # time's up}, {@code # we're done}). This heuristic is independent of SQL type names. It does not apply if
 *       treating the apostrophe as punctuation leaves a single-quoted string unterminated.</li>
 *   <li>A {@code #} or {@code --} comment ended by a lone carriage return with more text before the next line feed
 *       ({@code DELETE FROM t WHERE id = ? -- one row\r OR 1 = 1\n}). MySQL ends either comment only at the line feed, as
 *       MariaDB, SQLite and CockroachDB do for {@code --}, and other databases end it at the carriage return. Whitespace and
 *       further comments that every database ends before that line feed ({@code -- a\r-- b\n}) are not such text.</li>
 *   <li>A binding after a compact dash line that ends at a carriage return and has no later line feed ({@code --debit\r ...}),
 *       because some databases still read it as comment text. Without a binding the line is kept.</li>
 * </ul>
 * <p>When such a comment comes before the statement's leading word and hides it
 * ({@code -- c\rDELETE FROM t WHERE id = ?\n}), the SQL is not rejected but kept as written: it is not a recognized data
 * operation ({@link #isDataOperation()} is {@code false}) and no markers are counted or converted.</p>
 *
 * <h2>Question marks: placeholder or operator</h2>
 *
 * <ul>
 *   <li>The pgJDBC escape {@code ??} represents an operator question mark, including in {@code ??|}, {@code ??&}, and
 *       {@code @??}, and contributes no binding. Escapes are preserved verbatim for the driver. Only adjacent question marks
 *       form an escape: {@code doc ?? ?} has one positional parameter, while {@code ? ?? ?} has two; whitespace or comments
 *       between the question marks prevent pairing.</li>
 *   <li>A {@code ?}, {@code ?|} or {@code ?&} between two operands is a PostgreSQL JSON existence operator. Its right operand
 *       may be {@code NULL}, an identifier named {@code format} or {@code value}, or a call to {@code format(...)}.
 *       An explicit operator name such as {@code OPERATOR(pg_catalog.?)} also contributes no binding.
 *       In {@code SELECT doc OPERATOR(pg_catalog.??) ? present FROM docs}, only the right operand binds.</li>
 *   <li>In an operand position, {@code minus}, {@code limit} and {@code offset} can name JSON columns. For example,
 *       {@code WHERE (offset ? 'rows') AND id = ?} binds only the last marker. A pagination clause such as
 *       {@code LIMIT ? OFFSET ?} or {@code OFFSET ? ROWS} still binds each row count.</li>
 *   <li>Compact positional expressions such as {@code ?||?||?} and {@code ?-1} retain every binding, including at the start of
 *       the select list after {@code DISTINCT ON (...)}, {@code TOP}, {@code FIRST} or {@code FIRST n SKIP m}, and after a
 *       {@code TRIM} direction ({@code TRIM(LEADING ?||'x' FROM ?)}).</li>
 *   <li>A row limit ends before the select list, so the second marker of {@code SELECT TOP ? PERCENT ? x} is a binding. After
 *       a numeric or parameterized {@code TOP (...)} a bare {@code ?} followed by an unqualified name is a binding with an
 *       alias. A key literal or parameter instead indicates a PostgreSQL function call with a JSON operator, as in
 *       {@code top(:n) ? :key}.</li>
 *   <li>PostgreSQL's unary {@code ?-} and {@code ?|} operators are preserved when the operand explicitly identifies a
 *       {@code line} or {@code lseg} literal, constructor or cast (for example {@code ?- lseg '(0,0),(1,0)'},
 *       {@code ?- line $$(0,0),(1,0)$$} or {@code ?| ?::line}). Without type information, {@code ?-column} is ambiguous with a
 *       placeholder followed by subtraction and is treated as a binding.</li>
 *   <li>These geometric type names may be separated by whitespace or comments, double-quoted, or qualified with
 *       {@code pg_catalog}. Unquoted names allow ASCII case variants. Quoted names retain their case sensitivity (for example
 *       {@code ?- CAST(? AS "line")}). Chained casts use their final type, so {@code ?- CAST(? AS text)::line} contains only
 *       the operand's binding. Qualified typed literals may be adjacent to their quoted value, as in
 *       {@code ?-pg_catalog.line'(0,0),(1,0)'}.</li>
 *   <li>The SQL/JSON clauses {@code NULL ON NULL}, {@code ABSENT ON NULL}, {@code FORMAT JSON} and
 *       {@code WITH}/{@code WITHOUT UNIQUE [KEYS]} are recognized in constructor value-argument context, so a marker before
 *       them binds. They are not recognized in the query body of {@code JSON_ARRAY(SELECT ...)} or
 *       {@code JSON_ARRAY(WITH ... SELECT ...)}, including a query beginning with a parenthesized term. A scalar subquery
 *       followed by a comma still belongs to a constructor value list. Nested constructors establish their own value
 *       context.</li>
 *   <li>In a {@code JSON_OBJECT} or {@code JSON_OBJECTAGG} argument list, a {@code KEY} that opens an entry and a
 *       {@code VALUE} separating key and value lead placeholders ({@code KEY ? VALUE ?},
 *       {@code KEY ?||'_x' VALUE ?||'_y'}) unless {@code VALUE} itself sits in column-operand position. In
 *       {@code JSON_OBJECT(KEY value ? 'x' : ?)} only the final marker binds. In {@code JSON_OBJECT(key VALUE ?-1)} the marker
 *       starts the value expression and binds.</li>
 * </ul>
 *
 * @see SqlParser
 * @see SqlBuilder
 */
public final class ParsedSql {

    /**
     * The maximum length (in {@code char}s, as given: surrounding whitespace included) of a SQL string that
     * {@link #parse(String)} looks up in or stores into its cache. Longer SQL is parsed on every call and never cached.
     */
    static final int MAX_CACHEABLE_SQL_LENGTH = 4096;

    private static final int EVICT_TIME = 60 * 1000;

    private static final int LIVE_TIME = 24 * 60 * 60 * 1000;

    private static final int MAX_IDLE_TIME = 24 * 60 * 60 * 1000;

    private static final int FACTOR = Math.min(Math.max(1, IOUtil.MAX_MEMORY_IN_MB / 1024), 8);

    /**
     * The bounded cache of parsed SQL statements, or {@code null} if it could not be created because the JVM was already
     * shutting down when this class was initialized (see {@link #createCache(Supplier)}).
     */
    private static final KeyedObjectPool<String, PoolableAdapter<ParsedSql>> pool = createCache(
            () -> PoolFactory.createKeyedObjectPool(1000 * FACTOR, EVICT_TIME));

    private static final char _PREFIX_OF_NAMED_PARAMETER = ':';

    private static final String LEFT_OF_IBATIS_NAMED_PARAMETER = "#{";

    /** Returned by {@link #findIbatisClosingBraceIndex(String, int)} for a MyBatis marker that can never be closed. */
    private static final int MALFORMED_IBATIS_MARKER = -2;

    /** Bit flag recording that a positional {@code ?} placeholder was found. */
    private static final int QUESTION_MARK_TYPE = 1;

    /** Bit flag recording that a {@code :propName} placeholder was found. */
    private static final int NAMED_PARAMETER_TYPE = 2;

    /** Bit flag recording that a {@code #{propName}} placeholder was found. */
    private static final int IBATIS_PARAMETER_TYPE = 4;

    /** Identity sentinel. Every question mark binds and the offsets have not been requested yet. */
    private static final int[] ALL_QUESTION_MARKS = new int[0];

    private final String sql;

    private final String parameterizedSql;

    private final ImmutableList<String> namedParameters;

    private final int parameterCount;

    /** Whether the SQL is a recognized data operation statement, the only kind whose markers are detected. */
    private final boolean dataOperation;

    /**
     * Character offsets, in {@link #originalSql()}, of exactly the positional {@code '?'} markers counted by
     * {@link #parameterCount()} (ascending), or {@code null} if the token stream could not be aligned back onto
     * the original text. Empty when no positional marker was counted. When every question mark is a
     * binding, {@link #ALL_QUESTION_MARKS} defers the array until a caller needs to rewrite the bindings.
     * Published arrays are never modified or exposed to a caller.
     */
    private volatile int[] positionalParameterOffsets;

    /**
     * Parses a non-null SQL string after trimming it. The blank check also covers nonbreaking spaces
     * and other {@linkplain QueryUtil#isBlankOrControlOrSpaceOnly(String) control and space characters} left by {@link String#trim()}.
     *
     * @param inputSql the SQL string (not {@code null})
     * @throws IllegalArgumentException if {@code inputSql} is empty or blank, or if a recognized data-operation
     *         statement mixes parameter styles, contains an ambiguous {@code #} or {@code --} line,
     *         contains an iBatis/MyBatis marker without a closing brace or with an empty property name
     *         ({@code #{:id}}), an invisible identifier-ignorable character inside a parameter name (see
     *         {@link #parse(String)}), or an unpaired UTF-16
     *         surrogate in a MyBatis name, a prospective colon-style name, its preceding boundary, the character right after the name,
     *         or immediately after a positional marker opening a standalone bracket group
     */
    private ParsedSql(final String inputSql) {
        this.sql = inputSql.trim();
        N.checkArgument(!QueryUtil.isBlankOrControlOrSpaceOnly(this.sql), "sql must not be null, empty, or blank");

        final int operationEnd = leadingOperationEnd(this.sql);
        if (operationEnd < 0) {
            dataOperation = false;
            parameterizedSql = normalizeOtherSql(this.sql);
            namedParameters = ImmutableList.empty();
            parameterCount = 0;
            positionalParameterOffsets = N.EMPTY_INT_ARRAY;
            return;
        }

        // For statements that need no lexical rewriting, avoid building tokens for every word
        // and separator. Only named markers require a second copy of the SQL.
        final int simpleCount = operationEnd > 0 ? simpleParameterCount(this.sql, operationEnd) : -1;
        if (simpleCount >= 0) {
            dataOperation = true;
            parameterCount = simpleCount;
            if (simpleCount > 0 && this.sql.indexOf('?') < 0) {
                final StringBuilder sb = QueryUtil.borrowSqlBuffer();
                try {
                    namedParameters = replaceSimpleNames(this.sql, simpleCount, sb);
                    parameterizedSql = normalizeSql(sb, this.sql);
                } finally {
                    QueryUtil.recycleSqlBuffer(sb);
                }
                positionalParameterOffsets = N.EMPTY_INT_ARRAY;
            } else {
                parameterizedSql = normalizeSql(this.sql);
                namedParameters = ImmutableList.empty();
                positionalParameterOffsets = simpleCount == 0 ? N.EMPTY_INT_ARRAY : ALL_QUESTION_MARKS;
            }
            return;
        }

        final List<String> words = SqlParser.tokenizeForRebuild(this.sql);
        final String firstOpWord = resolveFirstOpWord(words);
        dataOperation = firstOpWord != null && isOpSqlPrefixWord(firstOpWord, 0, firstOpWord.length());

        if (!dataOperation) {
            // These statements keep their original text apart from normalization. Rebuilding their
            // tokens would copy an arbitrarily large DDL body into a builder that is never consumed.
            parameterizedSql = normalizeOtherSql(this.sql);
            namedParameters = ImmutableList.empty();
            parameterCount = 0;
            positionalParameterOffsets = N.EMPTY_INT_ARRAY;
            return;
        }

        ArrayList<String> namedParameterList = null;
        // Bracket groups retain the scanner's owned offsets. Ordinary bindings compact the classifier's
        // owned array below, rather than allocating a second growing collection of the same token indexes.
        int[][] subscriptParameterOffsets = null;
        int paramCount = 0;
        int countAtCompactDashCr = -1;
        int type = 0; // Bit flags: QUESTION_MARK_TYPE, NAMED_PARAMETER_TYPE, IBATIS_PARAMETER_TYPE

        // A bracket group that continues a subscript rooted in an identifier ("x[?][?]",
        // "x['a', :b]['c', :d]", "x[?] ['c', ?]") is a chained subscript: the tokenizer emits it as a
        // standalone "[...]" token, but it is inspected exactly like that first group. Computed up front in
        // one pass so the per-token lookup below stays O(1).
        final boolean hasBrackets = this.sql.indexOf('[') >= 0;
        final byte[] bracketKinds = hasBrackets ? classifyBracketTokens(words) : null;
        // Classify the original tokens once, before named/MyBatis conversion changes their text or joins
        // split bindings. The same forward state machine handles bracket interiors below.
        // Every token is a substring of this.sql, so without "#{" in it no token holds a MyBatis binding and the
        // per-token opener searches below (and the classifier's split-binding probe) can be skipped.
        final int firstHash = this.sql.indexOf('#');
        final boolean mayHoldIbatisMarker = firstHash >= 0 && this.sql.indexOf(LEFT_OF_IBATIS_NAMED_PARAMETER, firstHash) >= 0;
        final boolean mayHoldNamedMarker = this.sql.indexOf(_PREFIX_OF_NAMED_PARAMETER) >= 0;
        final QuestionMarkClassifier outerClassifier = this.sql.indexOf('?') >= 0
                ? new QuestionMarkClassifier(words, null, bracketKinds, mayHoldIbatisMarker, null)
                : null;
        final int[] positionalTokenIndexes = outerClassifier != null ? outerClassifier.classify() : N.EMPTY_INT_ARRAY;
        int positionalTokenCursor = 0;
        int positionalTokenCount = 0;
        boolean lastSourceTokenEndsWithQuestionMark = false;
        // Whether the current output line holds an H2 "//" line comment or a hash operator that MySQL reads as a "#" line
        // comment (see the line-break rule below). Only SQL that contains "//" or '#' can set it, so the output of any
        // other statement is unchanged.
        final int firstDoubleSlash = this.sql.indexOf("//");
        final boolean mayHoldDoubleSlashComment = firstDoubleSlash >= 0;
        // Preserve a block comment immediately after '/', where H2 would begin a line comment.
        final boolean mayHoldDoubleSlashBlockOpener = mayHoldDoubleSlashComment && this.sql.indexOf("//*", firstDoubleSlash) >= 0;
        final boolean mayHoldHashOperator = firstHash >= 0;
        final boolean mayHoldDashComment = this.sql.indexOf("--") >= 0;
        // A quote left open by the comment reading can close a literal in the XOR reading.
        // Check the final token once, even if many retained lines contain contractions.
        final boolean allowHashContractions = mayHoldHashOperator && !endsWithOpenString(this.sql, words.getLast());
        final boolean mayHoldCommentGap = (mayHoldDoubleSlashComment || mayHoldHashOperator) && this.sql.indexOf("/*") >= 0;
        boolean lineHoldsDialectLineComment = false;
        // Source offset of every token, aligned lazily, once, when a collapsed gap may have to keep its line break and
        // the SQL contains a line break somewhere, when a '/' may be followed by a block comment, or when a blank MyBatis
        // marker was joined across tokens (see below).
        int[] tokenSourceOffsets = null;
        SqlParser.QuoteScanMemo hashQuotes = null;
        int lastBlockClose = -2;
        int lastMarkerShape = -2;
        BitSet incompletePostgresSuffixes = null;
        // The end of the source text emitted as written after such a '/', so the tail rule below never emits it twice.
        int sourceKeptThrough = 0;
        // Whether the previous non-comment, non-space token ended a string literal, so a line break
        // separating continued string literals across a retained block comment ("'a' /* /* c */ */\n'b'") is kept.
        boolean afterStringLiteral = false;
        // Monotonic lookahead across consecutive retained block comments so scanning stays O(n) total.
        int nextAfterBlockCommentIndex = -1;
        boolean nextAfterBlockCommentIsSingleQuote = false;
        final StringBuilder sb = QueryUtil.borrowSqlBuffer();

        try {
            for (int i = 0, size = words.size(); i < size; i++) {
                String word = words.get(i);
                // A MyBatis binding may join following tokens and advance i; offset 0 of word stays at this token.
                final int tokenIndex = i;

                // A '#' line kept after SQL text is a comment to MySQL and SQL to PostgreSQL ("flags # 4 WHERE id = ?"), so a
                // marker on it would be bound under one reading only. The line stays opaque here, so fail closed.
                // The tokenizer runs a line ended by a lone CR on to the next LF, as MySQL does ("# c\r AND y = 1\n"); every
                // other reading ends it at the CR and runs the rest as SQL, so neither keeping nor dropping that text is safe.
                if (firstHash >= 0 && word.charAt(0) == '#' && SqlParser.isRetainedHashCommentToken(word)) {
                    final int open = i + 1 < size ? openHashLineRegion(word, allowHashContractions) : -1;
                    if (open >= 0) {
                        // An unmatched delimiter in a MySQL comment cannot enclose SQL on the next
                        // line unless a matching closer actually occurs later in the source.
                        if (tokenSourceOffsets == null) {
                            tokenSourceOffsets = sourceOffsetsForGaps(this.sql, words, mayHoldDoubleSlashBlockOpener);
                        }
                        final char delimiter = word.charAt(open);
                        if (delimiter == '$' && hashQuotes == null) {
                            hashQuotes = new SqlParser.QuoteScanMemo();
                        } else if (delimiter == '/' && lastBlockClose == -2) {
                            lastBlockClose = this.sql.lastIndexOf("*/");
                        }
                        final int offset = tokenSourceOffsets.length == 0 ? -1 : tokenSourceOffsets[i];
                        if (offset < 0 || switch (delimiter) {
                            // openHashLineRegion already established a boundary, possibly just after another closing tag.
                            case '$' -> SqlParser.parameterDollarQuoteEndAtBoundary(this.sql, offset + open, hashQuotes) > 0;
                            case '/' -> lastBlockClose >= offset + word.length();
                            default -> this.sql.indexOf(delimiter, offset + word.length()) >= 0;
                        }) {
                            throw new IllegalArgumentException("Ambiguous '#' line with a quote or block comment continuing onto the next line."
                                    + " Move the quoted text or block comment off the '#' line in: " + this.sql);
                        }
                    }
                    if (allowHashContractions && lastMarkerShape != -1 && i + 1 < size) {
                        // Even when the MySQL reading ends cleanly (including when a later unclosed delimiter on the
                        // same '#' line has no closer in the SQL, or a trailing "-- '" restores single-quote parity),
                        // a prose contraction on a '#' line can still open a PostgreSQL multiline literal that swallows
                        // or exposes later parameters.
                        final int contractionOpen = openHashLineRegion(word, false);
                        if (contractionOpen >= 0 && word.charAt(contractionOpen) == '\'') {
                            // Locate the last potential binding only once. Without markers there is no
                            // need to align the tokens or examine further contractions in this statement.
                            if (lastMarkerShape == -2) {
                                lastMarkerShape = lastParameterMarkerShape(this.sql);
                            }
                            if (lastMarkerShape >= 0 && tokenSourceOffsets == null) {
                                tokenSourceOffsets = sourceOffsetsForGaps(this.sql, words, mayHoldDoubleSlashBlockOpener);
                            }
                            final int offset = tokenSourceOffsets == null || tokenSourceOffsets.length == 0 ? -1 : tokenSourceOffsets[i];
                            final int close = offset >= 0 && offset + contractionOpen <= lastMarkerShape
                                    ? SqlParser.quotedTokenEndIndex(this.sql, offset + contractionOpen + 1, '\'', false)
                                    : this.sql.length();
                            if (close < this.sql.length()) {
                                if (incompletePostgresSuffixes == null) {
                                    incompletePostgresSuffixes = new BitSet();
                                }
                                if (hashQuotes == null) {
                                    hashQuotes = new SqlParser.QuoteScanMemo();
                                }
                                if (isPostgresLexicallyComplete(this.sql, close + 1, incompletePostgresSuffixes, hashQuotes)) {
                                    throw new IllegalArgumentException("Ambiguous '#' line with a quote or block comment continuing onto the next line."
                                            + " Move the quoted text or block comment off the '#' line in: " + this.sql);
                                }
                            }
                        }
                    }

                    if (hasTextAfterLoneCarriageReturn(word)) {
                        throw new IllegalArgumentException("Ambiguous '#' line ended by a lone carriage return: MySQL reads a '#' comment up to the next"
                                + " line feed, other databases only up to the carriage return, so the text after it would run under one reading only."
                                + " End the line with a line feed (or CRLF) in: " + this.sql);
                    }

                    if (holdsParameterMarkerShape(word)) {
                        throw new IllegalArgumentException("Ambiguous '#' line holding a parameter marker ('?', ':name' or '#{name}'): MySQL reads a '#'"
                                + " after SQL text as a line comment, PostgreSQL as the XOR operator, so the marker would be bound under one reading"
                                + " only. Move the marker off the '#' line in: " + this.sql);
                    }
                } else if (mayHoldDashComment && word.startsWith("--") && word.endsWith("\r") && word.indexOf('\r') == word.length() - 1) {
                    // A retained compact dash token ending at a lone CR has no later LF. SQLite still reads the
                    // entire suffix as a comment. Remember the first such boundary and let the regular scanners
                    // distinguish bindings from quoted text, casts and operators without rescanning the suffix.
                    if (countAtCompactDashCr < 0) {
                        countAtCompactDashCr = paramCount;
                    }
                } else if (mayHoldDashComment && word.startsWith("--") && hasTextAfterLoneCarriageReturn(word)) {
                    // The tokenizer keeps a "--" line ended by a lone CR with text after it through the next LF (see
                    // SqlParser.tokenizeForRebuild): dropping or keeping that text would each match only some databases.
                    throw new IllegalArgumentException("Ambiguous '--' line comment ended by a lone carriage return: MySQL, MariaDB, SQLite and"
                            + " CockroachDB read a '--' comment up to the next line feed, other databases only up to the carriage return, so the text"
                            + " after it would run under one reading only. End the line with a line feed (or CRLF) in: " + this.sql);
                }

                // Before punctuation the tokenizer can drop an entire block comment without emitting
                // even a space. Preserve a line break inside it under the same rule as collapsed gaps
                // below. A preceding "//*" may already have copied this source range.
                if (lineHoldsDialectLineComment && mayHoldCommentGap && i > 0 && !SK.SPACE.equals(word) && !SK.SPACE.equals(words.get(i - 1))) {
                    if (tokenSourceOffsets == null) {
                        tokenSourceOffsets = sourceOffsetsForGaps(this.sql, words, mayHoldDoubleSlashBlockOpener);
                    }
                    if (tokenSourceOffsets.length > 0) {
                        final int gapStart = Math.max(sourceKeptThrough, tokenSourceOffsets[i - 1] + words.get(i - 1).length());
                        final int gapEnd = tokenSourceOffsets[i];
                        if (gapStart < gapEnd && firstLineBreakInDroppedBlockComment(this.sql, gapStart, gapEnd)) {
                            sb.append(this.sql, gapStart, gapEnd);
                        }
                    }
                }

                // Whether this token keeps a blank "#{}" / "#{ }" as text (see the line-break rule below).
                boolean keepsBlankIbatisMarker = false;

                final boolean chainedSubscript = bracketKinds != null && bracketKinds[i] == CHAINED_SUBSCRIPT;
                final boolean quotedIdentifier = bracketKinds != null && bracketKinds[i] == QUALIFIED_BRACKET;

                if (outerClassifier != null && hasBrackets && !quotedIdentifier) {
                    // Positional placeholders embedded in a subscript-shaped token ("ARRAY[?]", "arr[?, ?]",
                    // standalone "[?]", "#{a:VARCHAR[1]}[?]"): skip any leading "#{...}" markers so brackets
                    // inside a MyBatis property path or metadata ("#{map[?]}", "#{a:t[?") are never mistaken
                    // for SQL subscripts. Kept independent of the marker chain below so a token carrying both
                    // a subscript '?' and a "#{...}" or ":name" marker still reaches the mixed-style guard.
                    final int[] embedded = subscriptMarkers(word, 0, chainedSubscript, mayHoldIbatisMarker, outerClassifier);

                    if (embedded.length > 0) {
                        if (subscriptParameterOffsets == null) {
                            subscriptParameterOffsets = new int[size][];
                        }
                        subscriptParameterOffsets[i] = embedded;
                        paramCount += embedded.length;
                        type |= QUESTION_MARK_TYPE;
                    }
                }

                while (positionalTokenCursor < positionalTokenIndexes.length && positionalTokenIndexes[positionalTokenCursor] < i) {
                    positionalTokenCursor++; // A MyBatis binding may have joined several original tokens.
                }

                if (positionalTokenCursor < positionalTokenIndexes.length && positionalTokenIndexes[positionalTokenCursor] == i) {
                    positionalTokenCursor++;
                    // A joined MyBatis marker may skip classified tokens. Compact only the accepted
                    // prefix; its write cursor never overtakes the unread classifier positions.
                    positionalTokenIndexes[positionalTokenCount++] = i;
                    paramCount++;
                    type |= QUESTION_MARK_TYPE;
                } else if (!quotedIdentifier && mayHoldIbatisMarker && mayContainIbatisParameter(word, chainedSubscript)) {
                    // A token may contain multiple iBatis markers and literal text between them
                    // (for example "#{a}x#{b}"). Scan the complete unquoted token instead of only
                    // consuming markers at its beginning, so no embedded binding is left as SQL text.
                    // The marker positions are collected once for the whole token: the quoted-region check
                    // behind them scans it under both escape readings, so asking for the next marker one at
                    // a time made a token that holds many of them ("ARRAY[#{a},#{b},...]") take quadratic
                    // time. Only a marker whose '}' lives in a following token ("#{ name }") replaces the
                    // text being scanned, and the positions are then recollected for what remains.
                    int[] markerIndexes = findUnquotedIbatisMarkerIndexes(word);
                    StringBuilder rebuilt = null;
                    int copiedFrom = 0;
                    int markerCursor = 0;

                    while (markerCursor < markerIndexes.length) {
                        int markerStartIndex = markerIndexes[markerCursor++];

                        if (markerStartIndex < copiedFrom) {
                            continue; // part of a marker that was already consumed
                        }

                        // A split marker replaces word below. Retain only the source range before it;
                        // defer allocating output until the marker's surviving text is known.
                        final String prefixWord = word;
                        final int prefixEnd = markerStartIndex;

                        // The '}' is searched outside quoted regions and comments: a quote balanced inside the marker
                        // belongs to its property path or attributes ("#{map['k']}", "ARRAY[#{a, 'x'}]"), while a '}'
                        // inside a literal cannot close it ("ARRAY[#{a, '}']" must not become "ARRAY[?']"). A quote left
                        // open, or a second "#{" before the '}', makes the marker malformed.
                        int closingIndex = findIbatisClosingBraceIndex(word, markerStartIndex + 2);
                        // For a marker joined across tokens: the token holding its opener (-1 if not joined), the opener's
                        // offset in that token, and the '}' offset in the last joined token (token i).
                        int joinedFromToken = -1;
                        int joinedOpenerOffset = 0;
                        int joinedBraceOffset = 0;

                        if (closingIndex == MALFORMED_IBATIS_MARKER) {
                            throw new IllegalArgumentException("Malformed iBatis/MyBatis parameter: missing closing '}' in: " + this.sql);
                        }

                        if (closingIndex < 0) {
                            // A bracket token ends at its closing ']', so an opener inside an open group ("ARRAY[#{a]")
                            // whose '}' is not in the token cannot be closed by a later token either: joining would
                            // swallow the SQL after the group into the name. An opener outside every group, before it
                            // ("#{list[0]" + "}") or after a closed one ("#{a[0]}#{b" + " }"), continues in the next token.
                            if (isInsideOpenBracketGroup(word, markerStartIndex)) {
                                throw new IllegalArgumentException("Malformed iBatis/MyBatis parameter: missing closing '}' in: " + this.sql);
                            }

                            // The '}' is in a following token: join tokens until it appears, and continue
                            // in that joined text, whose marker now starts at 0. The text taken from this token
                            // may still hold a '}' inside a balanced literal, so only the joined tokens are searched.
                            final StringBuilder ibatisTokenBuilder = new StringBuilder();
                            ibatisTokenBuilder.append(word, markerStartIndex, word.length());
                            // The opener lies in token i, which word ends with (a marker left open by an earlier join of
                            // this token follows that join's '}', inside the last token it joined).
                            joinedFromToken = i;
                            joinedOpenerOffset = markerStartIndex - (word.length() - words.get(i).length());

                            while (closingIndex < 0 && i < size - 1) {
                                final String nextWord = words.get(++i);

                                // Each joined token is searched like the opening one: a quote balanced within a property
                                // path belongs to the binding ("#{ map['k'] }"), while a quoted literal or identifier token
                                // never does ("#{ x AND d = '}'" must not leave an unbalanced quote), and a new "#{" before
                                // the '}' means this marker was never closed (no swallowing the SQL up to a later "#{y}").
                                final int braceIndex = findIbatisContinuationClosingBraceIndex(nextWord);

                                if (braceIndex == MALFORMED_IBATIS_MARKER) {
                                    // A standalone quoted token ends the marker search even when a later token holds the '}'
                                    // ("#{a, 'x'}" splits at the comma); inside a bracket group the marker is one token and
                                    // its quoted text is skipped instead. Say so rather than only that the '}' is missing.
                                    throw new IllegalArgumentException(isQuoteChar(nextWord.charAt(0)) || SqlParser.startsWithDollarQuoteOpener(nextWord)
                                            ? "Malformed iBatis/MyBatis parameter: missing closing '}' before quoted text (a quoted value in a parameter's"
                                                    + " attributes is only supported inside a bracket group, such as ARRAY[#{a, 'x'}]) in: " + this.sql
                                            : "Malformed iBatis/MyBatis parameter: missing closing '}' in: " + this.sql);
                                }

                                if (braceIndex >= 0) {
                                    closingIndex = ibatisTokenBuilder.length() + braceIndex;
                                    joinedBraceOffset = braceIndex;
                                }

                                ibatisTokenBuilder.append(nextWord);
                            }

                            if (closingIndex < 0) {
                                throw new IllegalArgumentException("Malformed iBatis/MyBatis parameter: missing closing '}' in: " + this.sql);
                            }

                            // The split join advanced i past the closing token; inspect any trailing glued
                            // subscript on that closing token (e.g. "#{ a }[?]", "#{ }[?]") for positional '?'.
                            if (outerClassifier != null && hasBrackets) {
                                final int[] embedded = subscriptMarkers(words.get(i), joinedBraceOffset + 1, false, mayHoldIbatisMarker, outerClassifier);

                                if (embedded.length > 0) {
                                    if (subscriptParameterOffsets == null) {
                                        subscriptParameterOffsets = new int[size][];
                                    }
                                    subscriptParameterOffsets[i] = embedded;
                                    paramCount += embedded.length;
                                    type |= QUESTION_MARK_TYPE;
                                }
                            }

                            word = ibatisTokenBuilder.toString();
                            markerStartIndex = 0;
                            markerIndexes = findUnquotedIbatisMarkerIndexes(word);
                            markerCursor = 0; // the marker being handled is skipped by the copiedFrom guard
                        }

                        // Extract only the property name, without copying the discarded attributes.
                        // Null distinguishes a blank body (kept verbatim) from an empty name before ':' or ','.
                        final String namedParameter = extractIbatisNamedParameter(word, markerStartIndex + 2, closingIndex);

                        if (namedParameter != null && namedParameter.isEmpty()) {
                            // "#{:id}", "#{, mode=IN}": the name ends at the first ':' or ',', so nothing is left to bind.
                            // Keeping the text verbatim would let the named-marker scan below convert the ":id" inside it.
                            throw new IllegalArgumentException("Malformed iBatis/MyBatis parameter: empty property name in: " + this.sql);
                        }

                        keepsBlankIbatisMarker |= namedParameter == null;

                        // A blank marker joined across a line break is kept as written: collapsed onto one line, its '#',
                        // which MySQL reads as a line comment, swallowed the SQL after the break ("a = 1 #{\n} LIMIT 1"
                        // became "a = 1 #{ } LIMIT 1"). Null when it has no line break (or, defensively, cannot be aligned).
                        String blankMarkerSource = null;

                        if (namedParameter == null && joinedFromToken >= 0) {
                            if (tokenSourceOffsets == null) {
                                tokenSourceOffsets = sourceOffsetsForGaps(this.sql, words, mayHoldDoubleSlashBlockOpener);
                            }

                            blankMarkerSource = joinedBlankMarkerSource(this.sql, tokenSourceOffsets, joinedFromToken, joinedOpenerOffset, i,
                                    joinedBraceOffset);
                        }

                        if (namedParameter != null) {
                            if (namedParameterList == null) {
                                namedParameterList = new ArrayList<>(2);
                            }
                            namedParameterList.add(namedParameter);
                            paramCount++;
                            type |= IBATIS_PARAMETER_TYPE;
                        }

                        if (rebuilt == null && copiedFrom == prefixEnd && closingIndex + 1 == word.length()) {
                            // A whole-token marker (including a joined one) becomes a shared literal.
                            // No rewrite buffer or additional metadata copy is needed here. Cross-token
                            // joining above may already have materialized the complete marker.
                            if (namedParameter != null) {
                                word = (trailingQuestionMarkCount(sb) & 1) == 0 ? SK.QUESTION_MARK : " ?";
                            } else if (blankMarkerSource != null) {
                                word = blankMarkerSource;
                            }
                            break;
                        }

                        if (rebuilt == null) {
                            final int replacementLength = namedParameter == null ? closingIndex - markerStartIndex + 1 : 1;
                            rebuilt = new StringBuilder(prefixEnd - copiedFrom + replacementLength + word.length() - closingIndex - 1 + 4);
                        }
                        appendAfterConvertedMarker(rebuilt, prefixWord, copiedFrom, prefixEnd);

                        if (namedParameter != null) {
                            appendConvertedMarker(rebuilt, sb);
                        } else {
                            // Empty or blank "#{...}" content — keep verbatim, no parameter, and keep
                            // scanning so a subsequent marker in the same token ("#{}#{a}", "#{ }#{a}")
                            // is still extracted instead of being lost.
                            if (blankMarkerSource != null) {
                                rebuilt.append(blankMarkerSource);
                            } else {
                                rebuilt.append(word, markerStartIndex, closingIndex + 1);
                            }
                        }

                        copiedFrom = closingIndex + 1;
                    }

                    if (rebuilt != null) {
                        appendAfterConvertedMarker(rebuilt, word, copiedFrom, word.length());
                        word = rebuilt.toString();
                    }
                }

                // The tokenizer can keep adjacent markers in one token (for example
                // ":id#{name}" or "#{name}:id"). Scan the rebuilt token even when it
                // originally contained an iBatis marker so the mixed-style guard below
                // sees both styles instead of silently leaving the :named marker in SQL.
                // A split MyBatis marker joined later tokens (i > tokenIndex); a quote in a joined closing token ("}'x'")
                // must not make the whole word look quoted, so only the unquoted first token decides. The named-marker
                // scanners still skip quoted regions themselves.
                // The MyBatis pass turned "#{x}[:a]" into "?[:a]", whose bracket no longer reads as a glued subscript but as a
                // bracket-quoted identifier, so also judge the source token, as the positional subscript check does ("#{x}[?]").
                // (word != source token only when the MyBatis pass rebuilt it.)
                if (mayHoldNamedMarker && !quotedIdentifier && (mayContainNamedParameter(word, chainedSubscript || i > tokenIndex)
                        || word != words.get(tokenIndex) && mayContainNamedParameter(words.get(tokenIndex), chainedSubscript))) {
                    final boolean gluedToClosedValue = followsClosedValueToken(words, tokenIndex, null);

                    // Ambiguous quote readings leave the whole token verbatim, even when its first name is
                    // malformed. Let that scan decide before attempting any throwing name validation.
                    if (word.charAt(0) == _PREFIX_OF_NAMED_PARAMETER && !gluedToClosedValue && word.indexOf('\\') < 0
                            && findNamedParameterEndIndex(word, 1) == word.length()) {
                        // The whole token is one valid Unicode name. No quote/marker index array or
                        // rebuilt token is needed; retain the same odd-question-mark separation rule.
                        if (namedParameterList == null) {
                            namedParameterList = new ArrayList<>(2);
                        }
                        final String previous = namedParameterList.isEmpty() ? null : namedParameterList.getLast();
                        namedParameterList
                                .add(previous != null && previous.length() == word.length() - 1 && word.startsWith(previous, 1) ? previous : word.substring(1));
                        word = (trailingQuestionMarkCount(sb) & 1) == 0 ? SK.QUESTION_MARK : " ?";
                        paramCount++;
                        type |= NAMED_PARAMETER_TYPE;
                    } else {
                        // A single tokenized word may contain one or more ':named' markers because
                        // ':' is not a token separator. Extract markers at safe boundaries so
                        // constructs such as ":a:b" and "array[:ids]" are parameterized, while
                        // PostgreSQL casts such as "::int" and quoted literal tokens are preserved.
                        // Collect candidates once: asking for the next marker separately would rescan
                        // the dual quote readings and make large ARRAY[:id0,:id1,...] tokens quadratic.
                        final int[] markerIndexes = findUnquotedNamedParameterMarkerIndexes(word);

                        if (markerIndexes.length > 0) {
                            StringBuilder rebuilt = null;
                            int copiedFrom = 0;

                            for (final int parameterStartIndex : markerIndexes) {
                                // A ':' the previous parameter's name swallowed is not a marker of its own,
                                // and a boundary check rejects casts and qualified names.
                                if (parameterStartIndex < copiedFrom || !isNamedParameterStart(word, parameterStartIndex, copiedFrom, gluedToClosedValue)) {
                                    continue;
                                }

                                if (rebuilt == null) {
                                    rebuilt = new StringBuilder(word.length());
                                }
                                appendAfterConvertedMarker(rebuilt, word, copiedFrom, parameterStartIndex);

                                final int parameterEndIndex = findNamedParameterEndIndex(word, parameterStartIndex + 1);
                                if (namedParameterList == null) {
                                    namedParameterList = new ArrayList<>(2);
                                }
                                namedParameterList.add(word.substring(parameterStartIndex + 1, parameterEndIndex));
                                appendConvertedMarker(rebuilt, sb);
                                paramCount++;
                                type |= NAMED_PARAMETER_TYPE;

                                copiedFrom = parameterEndIndex;
                            }

                            if (rebuilt != null) {
                                appendAfterConvertedMarker(rebuilt, word, copiedFrom, word.length());
                                word = rebuilt.toString();
                            }
                        }
                    }
                }

                if (Integer.bitCount(type) > 1) {
                    throw new IllegalArgumentException(mixedParameterStyleMessage(type, subscriptParameterOffsets != null));
                }

                // A '?' that ends the output but not the source token was converted from a marker
                // ("#{a}?|x"). Keep it apart from a following source '?' so the pair is not read as
                // a pgJDBC "??" escape; two adjacent source question marks stay verbatim.
                if (!lastSourceTokenEndsWithQuestionMark && word.startsWith(SK.QUESTION_MARK) && sb.length() > 0 && sb.charAt(sb.length() - 1) == '?') {
                    sb.append(' ');
                }

                lastSourceTokenEndsWithQuestionMark = words.get(i).endsWith(SK.QUESTION_MARK);

                // The tokenizer collapses a whitespace run, line breaks and line comments included, into " ".
                // Between two string literals that changes the SQL: the standard (and PostgreSQL) concatenate
                // adjacent literals only when a line break separates them ('a'\n'b' is 'ab', 'a' 'b' is a syntax
                // error), so keep a line break that the original gap contained.
                // H2 also reads "//" as a line comment, which the tokenizer does not: it emits two '/' tokens and reads
                // the comment text as SQL. Collapsing the line break that ends such a comment lets it swallow the rest
                // of the statement on H2 ("x = ? // c\nAND id = 42" runs as "x = ?"), so after an output line that
                // holds "//" the first gap whose original text contained a line break keeps one, too. If that line break
                // lies inside a block comment the tokenizer dropped, the comment opened inside the "//" comment, where H2
                // reads "/*" as comment text and the lines after it as SQL: the gap is then kept as written (and the
                // flag stays set), so H2 reads exactly the source there and any marker in it fails loudly instead of
                // those lines silently disappearing. This is dialect-neutral and fail-closed: only source text is ever
                // kept. A double slash can still matter inside a dollar-quoted token, since H2 does
                // not recognize a PostgreSQL tagged dollar quote.
                // MySQL has the same hazard with '#': the tokenizer keeps a hash operator ("?#", "##", "#>", "#-") as SQL,
                // where MySQL opens a "#" line comment ("SET a = ?# note\nWHERE id = 42" must not run as "SET a = ?"),
                // so a line holding one is treated exactly like a line holding "//". So is a line holding a blank "#{}" or
                // "#{ }" kept as text: MySQL reads its '#' as a comment too ("a = 1 #{}\nLIMIT 1" must keep its LIMIT).
                boolean opensDoubleSlashComment = false;
                if (SK.SPACE.equals(word) && i > 0 && i + 1 < size) {
                    boolean continuedStringLiteral = false;
                    if (!lineHoldsDialectLineComment && afterStringLiteral) {
                        if (nextAfterBlockCommentIndex <= i) {
                            int k = i + 1;
                            while (k < size && (SK.SPACE.equals(words.get(k)) || words.get(k).startsWith("/*"))) {
                                k++;
                            }
                            nextAfterBlockCommentIndex = k;
                            nextAfterBlockCommentIsSingleQuote = k < size && words.get(k).startsWith("'");
                        }
                        continuedStringLiteral = nextAfterBlockCommentIsSingleQuote;
                    }

                    if (lineHoldsDialectLineComment || continuedStringLiteral) {
                        if (tokenSourceOffsets == null) {
                            tokenSourceOffsets = sourceOffsetsForGaps(this.sql, words, mayHoldDoubleSlashBlockOpener);
                        }

                        final int gapStart = tokenSourceOffsets.length > 0 && tokenSourceOffsets[i - 1] >= 0
                                ? tokenSourceOffsets[i - 1] + words.get(i - 1).length()
                                : -1;
                        final int gapEnd = gapStart >= 0 ? tokenSourceOffsets[i + 1] : -1;

                        if (gapEnd >= 0 && containsLineBreak(this.sql, gapStart, gapEnd)) {
                            if (lineHoldsDialectLineComment && firstLineBreakInDroppedBlockComment(this.sql, gapStart, gapEnd)) {
                                word = this.sql.substring(gapStart, gapEnd);
                            } else {
                                word = "\n";
                                lineHoldsDialectLineComment = false;
                            }
                        }
                    }
                } else {
                    // H2 reads "//*" as a "//" line comment, while the tokenizer, like every other dialect, reads a '/'
                    // and then a block comment that it drops: "id = ? //* c */ 1 OR 1 = 1" became "id = ? / 1 OR 1 = 1",
                    // which H2 runs without the comment. So the gap after such a '/' is emitted exactly as written
                    // ("//* c */ "): H2 still reads a line comment there and the other dialects a '/' and a block comment.
                    // Markers in the kept text are comment text to both readings and stay unconverted; the parameter
                    // count and the source offsets come from the tokens and are unaffected.

                    if (mayHoldDoubleSlashBlockOpener && i == tokenIndex && words.get(i).endsWith("/") && !words.get(i).startsWith("/*")) {
                        if (tokenSourceOffsets == null) {
                            tokenSourceOffsets = sourceOffsetsForGaps(this.sql, words, true);
                        }

                        final int tokenEnd = tokenSourceOffsets.length > 0 && tokenSourceOffsets[i] >= 0 ? tokenSourceOffsets[i] + words.get(i).length() : -1;

                        if (tokenEnd > 0 && this.sql.startsWith("/*", tokenEnd)) {
                            opensDoubleSlashComment = true;
                            // The dropped text runs to the next token: the one after the collapsed " " (none before ',', ';'
                            // or ')'), or the end of the SQL after an unterminated comment, which drops all the text after it.
                            final int next = i + 1 < size && SK.SPACE.equals(words.get(i + 1)) ? i + 2 : i + 1;
                            final int gapEnd = next < size ? tokenSourceOffsets[next] : this.sql.length();

                            if (gapEnd > tokenEnd) {
                                sb.append(word);
                                word = this.sql.substring(tokenEnd, gapEnd);
                                sourceKeptThrough = gapEnd;
                                i = next - 1; // the collapsed gap, if any, is replaced by its source text
                                // H2's comment ends at the kept text's first line break; anything but whitespace after that
                                // break (the rest of the block comment, another comment) is read differently, so the next
                                // line break must be kept as well.
                                lineHoldsDialectLineComment = !hasOnlyWhitespaceAfterFirstLineBreak(word);
                            } else {
                                // The comment is a token of its own ("-- Keep comments") and is emitted as it is; the line
                                // holds the H2 comment.
                                lineHoldsDialectLineComment = true;
                            }
                        }
                    }

                    // A retained compact dash comment or '#' line owns its terminator, so no whitespace token resets the next line.
                    if ((mayHoldDashComment && word.startsWith("--") || mayHoldHashOperator && word.startsWith("#"))
                            && (word.endsWith("\n") || word.endsWith("\r")) && isCommentOrSpaceToken(word)) {
                        lineHoldsDialectLineComment = false;
                    } else if (!opensDoubleSlashComment && !lineHoldsDialectLineComment) {
                        lineHoldsDialectLineComment = mayHoldDoubleSlashComment
                                && (sb.length() > 0 && sb.charAt(sb.length() - 1) == '/' && word.startsWith("/") || mayHoldH2LineComment(word))
                                || mayHoldHashOperator && (isHashOperatorToken(word) || keepsBlankIbatisMarker);
                    }
                }

                // A very large retained literal can fill a new buffer exactly. The following comma
                // would then copy it again into a buffer twice as large. Reserving the source length
                // once is bounded by that same size, even if a large comment was stripped.
                if (word.length() > this.sql.length() / 2 && i + 1 < size) {
                    sb.ensureCapacity(this.sql.length());
                }
                sb.append(word);

                // Retained block comments between continued string literals do not clear afterStringLiteral,
                // except when '/' opened a kept "//*..." gap (the '/' itself broke string adjacency).
                if (opensDoubleSlashComment) {
                    afterStringLiteral = false;
                } else if (!SK.SPACE.equals(word) && !"\n".equals(word) && !word.startsWith("/*")) {
                    afterStringLiteral = sb.length() > 0 && sb.charAt(sb.length() - 1) == '\'' && words.get(i).endsWith("'");
                }
            }

            // The tokenizer drops an unterminated "/*" with all the text after it. So when the last output line holds "//"
            // (or is the line where a gap kept as written above ends: the flag stays set there even without a "//"), the
            // text it discarded after the last token is kept as written if that text contains "/*" and continues with
            // more text on a later line; H2 then reads it as the source has it. A "/*" on the "//" line is comment text
            // there, so the lines after it are SQL again and must not be lost ("x = ? // a /* b\nAND y = 2" must not end at
            // "// a"); a "/*" that opens on a later line ("// a\n/* b\nAND y = 2") is a real unterminated comment, which H2
            // now reports instead of running the truncated statement; and complete comments ("// a\n/* b */") are merely
            // kept. Markers in the kept text stay unconverted: a binding there fails loudly rather than silently disappearing.
            // A line holding a hash operator is handled the same way, because MySQL reads a "/*" in its "#" comment as text.
            if (lineHoldsDialectLineComment) {
                final int[] offsets = tokenSourceOffsets == null ? sourceOffsetsForGaps(this.sql, words, mayHoldDoubleSlashBlockOpener) : tokenSourceOffsets;
                final int lastTokenEnd = endOfLastAlignedToken(words, offsets);
                final int tailStart = lastTokenEnd < 0 ? -1 : Math.max(lastTokenEnd, sourceKeptThrough);

                if (tailStart >= 0 && this.sql.indexOf("/*", tailStart) >= 0 && hasTextAfterLineBreak(this.sql, tailStart)) {
                    while (sb.length() > 0 && sb.charAt(sb.length() - 1) == ' ') {
                        sb.setLength(sb.length() - 1); // the collapsed form of the tail's leading whitespace
                    }

                    sb.append(this.sql, tailStart, this.sql.length());
                }
            }

            if (countAtCompactDashCr >= 0 && paramCount != countAtCompactDashCr) {
                throw new IllegalArgumentException("Ambiguous '--' line comment ended by a lone carriage return: a subsequent parameter is inside"
                        + " the comment on databases that require a line feed. End the line with a line feed (or CRLF) in: " + this.sql);
            }

            parameterizedSql = normalizeSql(sb, this.sql);
            parameterCount = paramCount;
            namedParameters = compactNamedParameters(namedParameterList);
            if ((type & QUESTION_MARK_TYPE) == 0) {
                positionalParameterOffsets = N.EMPTY_INT_ARRAY;
            } else if (Strings.countMatches(this.sql, '?') == paramCount) {
                // Each classified marker occupies a distinct source '?'. If all of them bind, even in
                // subscripts, no token alignment or stored offset array is needed just to parse the SQL.
                positionalParameterOffsets = ALL_QUESTION_MARKS;
            } else {
                positionalParameterOffsets = resolvePositionalParameterOffsets(this.sql, words,
                        positionalTokenCount == 0 ? null : IntList.of(positionalTokenIndexes, positionalTokenCount), null, subscriptParameterOffsets,
                        new int[paramCount]);
            }
        } finally {
            QueryUtil.recycleSqlBuffer(sb);
        }
    }

    /** Normalizes an unconverted statement without constructing a temporary copy of its token stream. */
    private static String normalizeSql(final String sql) {
        final int start = normalizedSqlStart(sql);
        return sql.substring(start, normalizedSqlEnd(sql, start));
    }

    /**
     * Normalizes SQL that is not a data operation. The {@code ';'} after the final {@code END} of a PL/SQL block or
     * stored unit is part of that statement, not a separator (Oracle rejects the block, or creates an invalid unit,
     * without it), so one is kept there.
     */
    private static String normalizeOtherSql(final String sql) {
        final int from = normalizedSqlStart(sql);
        final int end = normalizedSqlEnd(sql, from);
        final String normalized = sql.substring(from, end);
        // Both ends of a trimmed SQL can still hold Unicode whitespace, so look for a stripped ';' behind the kept text.
        if (sql.indexOf(';', end) < 0 || !startsProceduralBlock(normalized)) {
            return normalized;
        }

        // Only a statement separator starts the final statement. Ignore semicolons in quoted
        // labels, literals and comments, even when a line comment ends in a semicolon itself.
        int start = 0;
        int suffix = end;
        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(sql);
        for (int i = 0; i < end; i++) {
            final char ch = sql.charAt(i);
            if (ch == ';') {
                start = i + 1;
            } else if (ch == '\'' || ch == '"') {
                // Oracle strings use doubled quotes. A backslash just before the closing quote is data.
                i = SqlParser.parameterQuotedRegionEnd(sql, i, false, quotes);
            } else if (ch == '-' && sql.startsWith("--", i)) {
                final int lineEnd = SqlParser.lineCommentEnd(sql, i + 2);
                suffix = Math.max(suffix, lineEnd);
                i = lineEnd - 1;
            } else if (ch == '/' && sql.startsWith("/*", i)) {
                final int close = sql.indexOf("*/", i + 2);
                if (close < 0) {
                    return normalized;
                }
                i = close + 1;
            }
        }
        if (!closesProceduralBlock(sql.substring(start, end))) {
            return normalized;
        }

        // A line break before the terminator may end a comment. If all trailing semicolons
        // belong to the comment, preserve the original text without inventing a terminator.
        final int semicolon = sql.indexOf(';', suffix);
        if (semicolon < 0) {
            return sql.strip();
        }
        return containsLineBreak(sql, end, semicolon) ? sql.substring(from, semicolon + 1) : normalized + ';';
    }

    /** Whether the statement starts a PL/SQL block or creates a stored unit. */
    private static boolean startsProceduralBlock(final String sql) {
        final SqlParser.TokenCursor head = SqlParser.cursor(sql);

        if (!head.next()) {
            return false;
        }

        // Skip the labels of "<<main>> BEGIN ...".
        while ("<<".equals(head.token())) {
            if (!(head.next() && head.next() && head.next())) {
                return false;
            }
        }

        if (equalsAsciiIgnoreCase(head.token(), "CREATE")) {
            do {
                if (!head.next()) {
                    return false;
                }
            } while (equalsAnyKeyword(head.token(), "OR", "REPLACE", "EDITIONABLE", "NONEDITIONABLE"));

            return equalsAnyKeyword(head.token(), "FUNCTION", "PROCEDURE", "TRIGGER", "PACKAGE", "TYPE");
        }
        return equalsAnyKeyword(head.token(), "BEGIN", "DECLARE");
    }

    /** A final END or END name closes the block. A CASE expression, END IF or END LOOP does not. */
    private static boolean closesProceduralBlock(final String statement) {
        final SqlParser.TokenCursor tail = SqlParser.cursor(statement);
        String last = Strings.EMPTY;
        String beforeLast = Strings.EMPTY;

        while (tail.next()) {
            beforeLast = last;
            last = tail.token();

            if (equalsAsciiIgnoreCase(last, "CASE")) {
                return false;
            }
        }

        return equalsAsciiIgnoreCase(last, "END")
                || equalsAsciiIgnoreCase(beforeLast, "END") && (last.charAt(0) == '"' || SqlParser.isParameterIdentifierStart(last.codePointAt(0)))
                        && !equalsAnyKeyword(last, "IF", "LOOP", "WHILE", "REPEAT", "FOR");
    }

    private static boolean equalsAnyKeyword(final String word, final String... upperAsciiKeywords) {
        for (final String keyword : upperAsciiKeywords) {
            if (equalsAsciiIgnoreCase(word, keyword)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Materializes only the normalized builder range. Reuse the original String when the result is
     * identical, avoiding both a temporary copy and a second retained text payload in cached statements.
     */
    private static String normalizeSql(final StringBuilder rebuilt, final String original) {
        final int start = normalizedSqlStart(rebuilt);
        final int end = normalizedSqlEnd(rebuilt, start);

        if (original.length() == end - start) {
            if (start == 0 && end == rebuilt.length()) {
                if (original.contentEquals(rebuilt)) {
                    return original;
                }
            } else {
                int index = 0;
                while (index < original.length() && original.charAt(index) == rebuilt.charAt(start + index)) {
                    index++;
                }
                if (index == original.length()) {
                    return original;
                }
            }
        }

        return rebuilt.substring(start, end);
    }

    /** Matches Strings.stripToEmpty's Character.isWhitespace(char) rule, not String.trim's control-character rule. */
    private static int normalizedSqlStart(final CharSequence sql) {
        int start = 0;
        while (start < sql.length() && Character.isWhitespace(sql.charAt(start))) {
            start++;
        }
        return start;
    }

    /** Strips every trailing semicolon and intervening whitespace after the leading strip has completed. */
    private static int normalizedSqlEnd(final CharSequence sql, final int start) {
        int end = sql.length();
        while (end > start) {
            final char ch = sql.charAt(end - 1);
            if (ch != ';' && !Character.isWhitespace(ch)) {
                break;
            }
            end--;
        }
        return end;
    }

    /** The most distinct names {@link #compactNamedParameters(ArrayList)} shares among repeated bindings. */
    private static final int MAX_INTERNED_NAMES = 256;

    /**
     * Compacts privately owned name storage before publishing its immutable view. The list may be null;
     * every stored name is nonnull and nonempty, enforced by the constructor before adding it to the list.
     */
    private static ImmutableList<String> compactNamedParameters(final ArrayList<String> names) {
        if (names == null) {
            return ImmutableList.empty();
        }

        final int size = names.size();
        if (size == 1) {
            return ImmutableList.of(names.getFirst());
        }
        if (size >= 32) {
            // One repeated binding needs only its name and the number of occurrences.
            final String first = names.getFirst();
            int run = 1;
            while (run < size && first.equals(names.get(run))) {
                run++;
            }
            if (run == size) {
                return ImmutableList.wrap(Collections.nCopies(size, first));
            }

            // Share one String per distinct name. A multi-row INSERT repeats its column bindings with a
            // period of the column count, which can exceed any small sample, so every name is looked up.
            // One hash lookup per name is cheap next to tokenization; the map stays bounded for lists
            // of mostly distinct names, whose later repeats are then simply kept as they are.
            final Map<String, String> reused = HashMap.newHashMap(Math.min(size, MAX_INTERNED_NAMES));
            for (int i = 0; i < size; i++) {
                final String name = names.get(i);
                final String existing = reused.get(name);
                if (existing != null) {
                    names.set(i, existing);
                } else if (reused.size() < MAX_INTERNED_NAMES) {
                    reused.put(name, name);
                }
            }
        }

        // Avoid trimming a two-element list whose initial capacity is already 2.
        if (size > 2) {
            names.trimToSize();
        }
        return ImmutableList.wrap(names);
    }

    /**
     * Appends the {@code ?} that replaces a named or iBatis marker. A {@code ?} emitted directly after
     * an unpaired one ({@code payload?:key}, {@code @?:path}, {@code :a:b}, {@code #{a}#{b}}) would form
     * {@code ??}, which pgJDBC and {@link #parse(String)} read as an escaped operator rather than a binding,
     * so a space separates them. After complete {@code ??} escapes ({@code doc ??#{key}}) the new {@code ?}
     * cannot pair and is appended directly.
     *
     * @param rebuilt the token text rebuilt so far
     * @param preceding the SQL emitted before the token, continuing the run when {@code rebuilt} is all {@code ?}
     */
    private static void appendConvertedMarker(final StringBuilder rebuilt, final StringBuilder preceding) {
        int run = trailingQuestionMarkCount(rebuilt);

        if (run == rebuilt.length()) {
            run += trailingQuestionMarkCount(preceding);
        }

        // Escapes pair adjacent question marks from the left, so an odd run ends in an unpaired '?'.
        if ((run & 1) != 0) {
            rebuilt.append(' ');
        }

        rebuilt.append(SK.QUESTION_MARK);
    }

    private static int trailingQuestionMarkCount(final StringBuilder text) {
        int index = text.length();

        while (index > 0 && text.charAt(index - 1) == '?') {
            index--;
        }

        return text.length() - index;
    }

    /**
     * Copies source text that follows a converted marker, separating a leading {@code ?} from the
     * marker's {@code ?} so the pair does not form a pgJDBC {@code ??} escape. Before the first marker
     * {@code rebuilt} is empty and the text is copied unchanged.
     */
    private static void appendAfterConvertedMarker(final StringBuilder rebuilt, final String word, final int from, final int to) {
        if (from < to && word.charAt(from) == '?' && rebuilt.length() > 0 && rebuilt.charAt(rebuilt.length() - 1) == '?') {
            rebuilt.append(' ');
        }

        rebuilt.append(word, from, to);
    }

    /**
     * Returns the offsets in {@code token} of the positional markers inside its subscripts at or after {@code fromIndex}
     * ({@code "arr[?, ?]"}), or an empty array if it has none.
     */
    private static int[] subscriptMarkers(final String token, final int fromIndex, final boolean chainedSubscript, final boolean mayHoldIbatis,
            final QuestionMarkClassifier outerClassifier) {
        if (token.indexOf('?', fromIndex) < 0 || token.indexOf('[', fromIndex) < 0) {
            return N.EMPTY_INT_ARRAY;
        }

        final int bracket = findSubscriptBracketOutsideIbatis(token, fromIndex, chainedSubscript);

        return bracket < 0 ? N.EMPTY_INT_ARRAY : findSubscriptPositionalParameterIndexes(token, bracket + 1, mayHoldIbatis, outerClassifier);
    }

    /**
     * Builds the message for a script that mixes parameter styles. It names the styles that were actually
     * found, rather than only listing the three supported spellings. Conflicts involving positional markers
     * explain their SQL expression context, with an additional bracket-group note when a counted marker came
     * from a subscript. Recognized JSON and typed unary geometric operators are distinct from placeholders;
     * neighboring words alone do not distinguish them, and compact expressions may still begin with a binding.
     *
     * @param type the detected style bit flags
     * @param questionMarkFromSubscript whether a positional marker was read from inside a bracket group
     * @return the message for the {@code IllegalArgumentException} reporting the conflict
     */
    private String mixedParameterStyleMessage(final int type, final boolean questionMarkFromSubscript) {
        final List<String> found = new ArrayList<>(3);

        if ((type & QUESTION_MARK_TYPE) != 0) {
            found.add("positional '?'");
        }

        if ((type & NAMED_PARAMETER_TYPE) != 0) {
            found.add("named ':propName'");
        }

        if ((type & IBATIS_PARAMETER_TYPE) != 0) {
            found.add("iBatis/MyBatis '#{propName}'");
        }

        final StringBuilder msg = new StringBuilder(256);

        msg.append("Cannot mix parameter styles ('?', ':propName', '#{propName}') in the same SQL script; found ")
                .append(String.join(" and ", found))
                .append('.');

        if (questionMarkFromSubscript) {
            msg.append(" Positional placeholders inside a bracket group are counted in their SQL expression context.");
        }

        // These rules also apply outside brackets. Use the detected styles so named/MyBatis-only
        // conflicts avoid irrelevant positional guidance, without collecting any extra classifier state.
        if ((type & QUESTION_MARK_TYPE) != 0) {
            msg.append(" Recognized PostgreSQL JSON existence operators ('?', '?|', '?&') and typed unary geometric operators ('?-', '?|')")
                    .append(" are not parameters. Value placeholders before SQL/JSON constructor clauses")
                    .append(" (NULL ON NULL, ABSENT ON NULL, FORMAT JSON, WITH/WITHOUT UNIQUE KEYS) are still parameters.")
                    .append(" In compact expressions such as ?-1 and ?||'x', the leading '?' is a positional parameter.");
        }

        msg.append(" SQL: ").append(sql);

        return msg.toString();
    }

    /**
     * Parses the given SQL string and returns a {@code ParsedSql} instance.
     * This method uses an internal cache to avoid re-parsing the same SQL statements; SQL longer than
     * {@code 4096} characters (as given, surrounding whitespace included) bypasses the cache and is parsed on every call.
     * The SQL is analyzed to extract named parameters and convert them to standard JDBC placeholders.
     *
     * <p>The parser automatically detects and converts different parameter styles:</p>
     * <ul>
     *   <li>Named parameters starting with {@code ':'} (e.g., {@code :userId})</li>
     *   <li>iBatis/MyBatis style parameters enclosed in {@code #{}} (e.g., {@code #{userName}};
     *       whitespace inside the braces is tolerated, e.g. {@code #{ userName }}; the name ends at the
     *       first unquoted comma or colon, and the MyBatis {@code :jdbcType} shorthand and attributes after it are
     *       discarded, so {@code #{ id, jdbcType=BIGINT }} and {@code #{id:BIGINT}} bind {@code id})</li>
     *   <li>Standard JDBC placeholders ({@code ?})</li>
     * </ul>
     *
     * <p>Mixing detected parameter styles in the same SQL statement results in an
     * {@code IllegalArgumentException}. The class-level documentation describes the supported
     * operator contexts and the treatment of ambiguous bracket quoting.</p>
     *
     * <p>Parameter conversion is only applied when the SQL is a recognized data operation statement
     * (see the class-level documentation). All trailing semicolons and surrounding whitespace are
     * stripped from the resulting {@link #parameterizedSql()}, except for the semicolon that ends a procedural block
     * ({@code BEGIN ... END;}).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Using named parameters
     * ParsedSql ps1 = ParsedSql.parse("SELECT * FROM users WHERE id = :userId");
     * System.out.println(ps1.parameterizedSql());   // "SELECT * FROM users WHERE id = ?"
     *
     * // Using iBatis/MyBatis style
     * ParsedSql ps2 = ParsedSql.parse("INSERT INTO users (name, email) VALUES (#{name}, #{email})");
     * System.out.println(ps2.namedParameters());   // ["name", "email"]
     *
     * // Using standard JDBC placeholders
     * ParsedSql ps3 = ParsedSql.parse("UPDATE users SET status = ? WHERE id = ?");
     * System.out.println(ps3.parameterCount());   // 2
     * }</pre>
     *
     * @param sql the SQL string to parse (must not be {@code null}, empty, or blank)
     * @return a {@code ParsedSql} instance for the given SQL (typically a cached instance, unless the SQL is longer
     *         than {@code 4096} characters or the JVM is shutting down, which closes the cache)
     * @throws IllegalArgumentException if {@code sql} is {@code null}, empty, or consists only of
     *         {@linkplain QueryUtil#isBlankOrControlOrSpaceOnly(String) control characters and spaces}, including
     *         nonbreaking spaces, or if parameter detection
     *         in a recognized data-operation statement finds an ambiguous {@code #} or {@code --} line (see class documentation),
     *         mixed styles ({@code ?}, {@code :propName},
     *         {@code #{propName}}), an iBatis/MyBatis parameter missing its closing brace or with an empty property
     *         name before its {@code ':'} or {@code ','} ({@code #{:id}}), an invisible identifier-ignorable
     *         character (such as {@code U+200B} or a control character; {@code U+200C}/{@code U+200D} are allowed)
     *         inside a colon-style or iBatis/MyBatis parameter name, an unpaired UTF-16 surrogate inside a
     *         parameter name or immediately before or after a prospective colon-style name, or an unpaired
     *         surrogate directly after a {@code '?'} opening the content of a standalone bracket group
     */
    public static ParsedSql parse(final String sql) {
        N.checkArgNotNull(sql, cs.sql);

        // The pool closes itself in a JVM shutdown hook (and is null if shutdown had begun before this class was
        // initialized); the helper treats both as a cache miss, so parsing keeps working while the JVM stops.
        return parse(sql, pool);
    }

    /**
     * Creates a parse cache, or returns {@code null} if it cannot be created, as happens once the JVM has begun
     * shutting down. Creating a pool registers JVM shutdown hooks and schedules its evictor on a shared executor that
     * the JVM stops at shutdown, so a pool created during shutdown fails in several ways: an
     * {@code ExceptionInInitializerError} (or later {@code NoClassDefFoundError}) when the pool classes are first
     * initialized and the runtime refuses their shutdown hook, or a {@code RejectedExecutionException} when they are
     * already initialized and the executor has terminated. This helper turns any of those failures into an absent
     * cache, so a caller that can parse without caching does not fail merely because the JVM is shutting down.
     *
     * @param factory creates the pool
     * @return the new pool, or {@code null} if {@code factory} threw
     */
    static KeyedObjectPool<String, PoolableAdapter<ParsedSql>> createCache(final Supplier<KeyedObjectPool<String, PoolableAdapter<ParsedSql>>> factory) {
        try {
            return factory.get();
        } catch (final Throwable e) { // NOSONAR - no failure to build an optional cache may fail the caller
            return null;
        }
    }

    /**
     * Returns the instance cached in {@code cache} for a non-null SQL string, parsing and caching it on a
     * miss; {@link #parse(String)} delegates here with the class's own cache. SQL longer than
     * {@link #MAX_CACHEABLE_SQL_LENGTH} characters as given (surrounding whitespace included, so that no cached key
     * exceeds the limit) is neither looked up nor stored: it is parsed and returned directly. The SQL is cached exactly as
     * given, so variants of one statement that differ only in surrounding whitespace are separate (equal-valued) entries.
     *
     * <p>A closed cache is a permanent miss rather than an error. The pool registers its own JVM shutdown hook
     * that closes it, after which its {@code get}/{@code put} throw {@code IllegalStateException}; shutdown hooks
     * run concurrently, so code that still parses SQL while the JVM stops (another shutdown hook, a
     * {@code @PreDestroy} flush, a graceful request drain) must keep working, merely without caching. A cache
     * that could not be created at all, typically because shutdown had already begun when the cache was initialized
     * ({@code cache} is {@code null}, see {@link #createCache(Supplier)}), is a permanent miss as well.</p>
     *
     * @param inputSql the SQL (not {@code null}); its surrounding whitespace is kept in the cache key
     * @param cache the cache to consult and fill, or {@code null} to parse without caching
     * @return the cached instance, or a newly parsed one
     * @throws IllegalArgumentException if the SQL is empty or consists only of
     *         {@linkplain QueryUtil#isBlankOrControlOrSpaceOnly(String) control characters and spaces}
     *         (including nonbreaking spaces), or is rejected by parameter detection (see {@link #parse(String)})
     */
    static ParsedSql parse(final String inputSql, final KeyedObjectPool<String, PoolableAdapter<ParsedSql>> cache) {
        if (cache == null || inputSql.length() > MAX_CACHEABLE_SQL_LENGTH) {
            return newInstance(inputSql);
        }

        ParsedSql result = cachedValue(inputSql, cache);

        if (result != null) {
            return result;
        }

        // Tokenization is expensive, so construct outside the lock to avoid serializing concurrent
        // first-touch parses of unrelated SQL strings. ParsedSql is immutable and value-equal, so a
        // racing thread may build a duplicate; the pooled winner is returned in that case and the
        // loser's instance is simply discarded. Its own exceptions propagate: only cache access is guarded.
        final ParsedSql parsed = newInstance(inputSql);

        if (cache.isClosed()) {
            return parsed;
        }

        synchronized (cache) {
            result = cachedValue(inputSql, cache);

            if (result != null) {
                return result;
            }

            try {
                // A put the pool rejects (returns false: full and not balanceable) leaves the statement uncached.
                cache.put(inputSql, Poolable.wrap(parsed, LIVE_TIME, MAX_IDLE_TIME));
            } catch (final IllegalStateException e) {
                return parsed; // Closed concurrently (JVM shutdown): return the parsed instance uncached.
            }

            return parsed;
        }
    }

    /**
     * Parses {@code inputSql} with the constructor, adding the SQL to the message of a malformed marker that one of
     * its token-level helpers reports.
     *
     * @param inputSql the SQL (not {@code null})
     * @return a new instance
     * @throws IllegalArgumentException if the constructor rejects the SQL
     */
    private static ParsedSql newInstance(final String inputSql) {
        try {
            return new ParsedSql(inputSql);
        } catch (final MalformedMarkerException e) {
            throw withSql(e, inputSql.trim());
        }
    }

    /**
     * Returns the live cached instance, or {@code null} on a miss, including a cache closed at JVM shutdown.
     *
     * @param inputSql the SQL exactly as given to {@link #parse(String, KeyedObjectPool)} (the raw cache key)
     * @param cache the cache to consult
     * @return the cached instance, or {@code null}
     */
    private static ParsedSql cachedValue(final String inputSql, final KeyedObjectPool<String, PoolableAdapter<ParsedSql>> cache) {
        if (cache.isClosed()) {
            return null;
        }

        try {
            final PoolableAdapter<ParsedSql> w = cache.get(inputSql);
            return w == null ? null : w.value();
        } catch (final IllegalStateException e) {
            return null; // closed concurrently (JVM shutdown): treat as a miss
        }
    }

    /**
     * Returns the original SQL string (trimmed of leading and trailing whitespace as by {@link String#trim()}),
     * before any parameter conversion or processing.
     *
     * <p>Use {@link #parameterizedSql()} to obtain the SQL with named parameters
     * replaced by JDBC {@code ?} placeholders.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ParsedSql parsed = ParsedSql.parse("  SELECT * FROM users WHERE id = :userId  ");
     * String sql = parsed.originalSql();   // Returns: "SELECT * FROM users WHERE id = :userId"
     * }</pre>
     *
     * @return the trimmed original SQL string
     */
    public String originalSql() {
        return sql;
    }

    /**
     * Returns normalized SQL. For a recognized {@linkplain #isDataOperation() data operation},
     * each named or MyBatis binding becomes a JDBC {@code ?} placeholder in {@link #namedParameters()}
     * order. Other statements retain their parameter syntax. Both forms lose surrounding whitespace and
     * trailing semicolons, except the semicolon that ends a procedural block such as {@code BEGIN ... END;}.
     *
     * <p><b>Adjacent markers.</b> A space separates a converted marker from a neighboring question mark
     * whenever joining them would create a new pgJDBC {@code ??} escape. For example, {@code payload?:key}
     * becomes {@code payload? ?}, {@code :a:b} becomes {@code ? ?}, and {@code #{a}?|x} becomes {@code ? ?|x}.</p>
     *
     * <p><b>Whitespace and comments.</b> Rebuilding a data operation normally drops unambiguous comments
     * and collapses spaces, tabs, form feeds, carriage returns and line feeds between tokens to one space.
     * Quoted text and bracket groups retain their whitespace. Some line breaks affect how the database
     * reads the SQL and are preserved.</p>
     * <ul>
     *   <li>Between a string literal and its unprefixed continuation, a gap containing a line break
     *       becomes one line break, so {@code 'a'\n'b'} remains a continued literal.</li>
     *   <li>H2 reads {@code //} as a line comment. The next gap containing a line break keeps one line break,
     *       so {@code x = :a // c\nAND y = 2} becomes {@code x = ? // c\nAND y = 2}.</li>
     *   <li>MySQL reads a hash operator ({@code ?#}, {@code ##}, {@code #>}, {@code #>>}, {@code #-})
     *       or a blank MyBatis marker as the start of a line comment. The same rule preserves the
     *       {@code WHERE} in {@code SET a = ?# c\nWHERE id = 42} and the {@code LIMIT} in
     *       {@code a = 1 #{}\nLIMIT 1}. A blank marker spanning a line break, as in
     *       {@code a = 1 #{\n} LIMIT 1}, retains the original break.</li>
     * </ul>
     *
     * <p><b>Overlapping comments.</b> A block comment that opens on a possible line-comment line and spans
     * the break can contain SQL on later lines. The parser preserves the gap between the surrounding tokens
     * verbatim and applies the same line-comment rules to the line where that gap ends. If the statement
     * ends there, a discarded suffix containing {@code /*} and continuing onto a later line is also retained.
     * This lets the database report an unterminated comment.</p>
     *
     * <p>A block comment immediately after a slash also starts an H2 line comment. The parser keeps the block
     * and subsequent whitespace and comments up to the next token, or to the end for an unclosed block.
     * For example, {@code id = :id //* c *}{@code / 1 OR 1 = 1} becomes
     * {@code id = ? //* c *}{@code / 1 OR 1 = 1}. Markers inside these preserved gaps remain literal text.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = :userId AND status = :status");
     * String sql = parsed.parameterizedSql();
     * // Returns: "SELECT * FROM users WHERE id = ? AND status = ?"
     *
     * // Use with PreparedStatement
     * try (PreparedStatement stmt = connection.prepareStatement(sql)) {
     *     stmt.setLong(1, userId);
     *     stmt.setString(2, status);
     *     // Execute the query and read its rows here.
     * }
     * }</pre>
     *
     * @return the parameterized SQL string with {@code ?} placeholders
     */
    public String parameterizedSql() {
        return parameterizedSql;
    }

    /**
     * Returns the list of named parameters extracted from the SQL in order of appearance.
     * Repeated names are retained once per binding occurrence, so {@code :id OR :id} contributes
     * two entries named {@code id}, corresponding to the two generated JDBC placeholders.
     * The list is empty if the SQL has no named parameters, or if the SQL is not a
     * recognized data operation statement (see the class-level documentation), in which
     * case no parameter extraction is performed.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE name = :name AND age > :minAge");
     * ImmutableList<String> params = parsed.namedParameters();
     * // Returns: ["name", "minAge"]
     *
     * // SQL with no named parameters returns empty list
     * ParsedSql parsed2 = ParsedSql.parse("SELECT * FROM users WHERE id = ?");
     * ImmutableList<String> params2 = parsed2.namedParameters();
     * // Returns: []
     * }</pre>
     *
     * @return an immutable list of parameter names
     */
    public ImmutableList<String> namedParameters() {
        return namedParameters;
    }

    /**
     * Returns the total number of parameters (named or positional) in the SQL.
     * This count includes parameter occurrences of {@code ?}, {@code :paramName}, or {@code #{paramName}},
     * but excludes tokens recognized as PostgreSQL JSON-existence operators or explicitly typed unary
     * geometric operators ({@code ?-}, {@code ?|}). A JSON-existence operator's right operand may be a
     * literal, placeholder, column, or function expression. Adjacent question marks in the pgJDBC
     * operator escape {@code ??} (also {@code ??|}, {@code ??&}, and {@code @??}) contribute no parameters;
     * any following placeholder is still counted, so {@code doc ?? ?} has one parameter.
     * SQL ordering/pagination and window-frame offset placeholders ({@code ROWS|RANGE|GROUPS ? PRECEDING}) remain
     * ordinary JDBC parameters, and so does a {@code ?}
     * that directly follows a SQL operator or a value-taking keyword such as {@code INTERVAL},
     * {@code ILIKE}, {@code SIMILAR TO} or {@code ESCAPE} (for example {@code INTERVAL ? DAY}).
     * Parameters are only counted for recognized data operation statements (see the class-level
     * documentation); for other SQL this returns {@code 0}.
     *
     * <p>A value placeholder in a SQL/JSON constructor remains counted before {@code NULL ON NULL},
     * {@code ABSENT ON NULL}, {@code FORMAT JSON}, or {@code WITH}/{@code WITHOUT UNIQUE [KEYS]}. For example,
     * {@code SELECT JSON_OBJECT('k' VALUE ? NULL ON NULL)} contains one parameter, whereas
     * {@code SELECT ?- lseg '(0,0),(1,0)'} contains none. See the class-level documentation for the
     * supported operator contexts and the treatment of ambiguous bracket quoting.
     * Constructor option words inside a recognized {@code JSON_ARRAY} query body
     * retain their ordinary SQL meaning; {@code SELECT JSON_ARRAY(SELECT payload ? format JSON FROM t)}
     * contains no parameters.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ParsedSql parsed = ParsedSql.parse("INSERT INTO users (name, email, age) VALUES (:name, :email, :age)");
     * int count = parsed.parameterCount();
     * // Returns: 3
     *
     * ParsedSql parsed2 = ParsedSql.parse("SELECT * FROM users");
     * int count2 = parsed2.parameterCount();
     * // Returns: 0
     * }</pre>
     *
     * @return the number of parameters in the SQL; this can be smaller than the number of {@code ?} characters in
     *         {@link #parameterizedSql()} when an operator or quoted text such as {@code [what?]} contains a question mark
     */
    public int parameterCount() {
        return parameterCount;
    }

    /**
     * Returns whether the SQL is recognized as a data operation statement (see the class-level documentation),
     * the only kind of statement whose parameter markers are detected and converted. For any other SQL,
     * {@link #parameterCount()} is {@code 0} and {@link #namedParameters()} is empty without the text having been
     * inspected, so a {@code ?} in it may still be read as a JDBC placeholder by a driver.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ParsedSql.parse("SELECT * FROM users WHERE id = ?").isDataOperation();   // true
     * ParsedSql.parse("TABLE users").isDataOperation();                        // true
     * ParsedSql.parse("SET search_path TO app").isDataOperation();             // false
     * }</pre>
     *
     * @return {@code true} if parameter detection was applied to this SQL
     */
    public boolean isDataOperation() {
        return dataOperation;
    }

    /**
     * Returns the character offsets, in {@link #originalSql()}, of exactly the positional {@code '?'} markers that
     * {@link #parameterCount()} counted as JDBC parameters, in ascending order. A {@code '?'} inside a quoted
     * literal, a quoted or bracket-quoted identifier ({@code [what?]}) or a comment, and a PostgreSQL JSON
     * {@code ?} operator, is never listed; a {@code '?'} inside an array subscript ({@code arr[?]}) is, unless the
     * subscript's quoting is ambiguous ({@code ARRAY['a\'', ?]}, see the class documentation). This is
     * the single classification the query builders use to rewrite the placeholders of a raw sub-query, so the
     * text they substitute is, by construction, the text this parser bound.
     *
     * @return a fresh array of offsets (empty if the SQL carries no positional marker)
     * @throws IllegalStateException if the tokenized form could not be aligned back onto the original text
     */
    int[] positionalParameterOffsets() {
        int[] offsets = positionalParameterOffsets;
        if (offsets == null) {
            throw new IllegalStateException("Cannot locate the positional '?' placeholders in the original text of: " + sql);
        }

        if (offsets == ALL_QUESTION_MARKS) {
            // Every '?' in the trimmed source is a positional marker.
            offsets = new int[parameterCount];
            if (!fillQuestionMarkOffsets(sql, offsets)) {
                throw new IllegalStateException("Inconsistent count of positional '?' placeholders in: " + sql);
            }

            if (sql.length() > MAX_CACHEABLE_SQL_LENGTH) {
                return offsets;
            }
            // Concurrent first readers may compute identical arrays. Publish only the fully populated
            // array, then give each caller its own copy for any leading-whitespace adjustments.
            positionalParameterOffsets = offsets;
        }
        return offsets.length == 0 ? N.EMPTY_INT_ARRAY : offsets.clone();
    }

    /**
     * Fills the destination directly when classification counted every question mark in the source.
     * Returns {@code false} if the destination length differs from the number of question marks.
     */
    private static boolean fillQuestionMarkOffsets(final String sql, final int[] offsets) {
        final int count = offsets.length;
        // Dense binding lists benefit from one character loop instead of many tiny indexOf calls.
        if (count > sql.length() / 4) {
            int marker = 0;
            for (int index = 0, len = sql.length(); index < len; index++) {
                if (sql.charAt(index) == '?') {
                    if (marker == count) {
                        return false;
                    }
                    offsets[marker++] = index;
                }
            }
            return marker == count;
        }
        int index = -1;
        for (int i = 0; i < count; i++) {
            index = sql.indexOf('?', index + 1);
            if (index < 0) {
                return false;
            }
            offsets[i] = index;
        }
        return sql.indexOf('?', index + 1) < 0;
    }

    /**
     * Maps each counted positional marker, recorded as (token index, offset within the token), to its offset in
     * {@code sql}. The tokenizer drops comments and collapses whitespace runs, so the token stream is walked
     * alongside the original text: whitespace and comments are skipped, then each non-blank token must be found
     * verbatim at the cursor. A null token-offset list denotes zero offsets (ordinary markers).
     * Returns {@code null} if a token cannot be located (not expected for tokenizer output, guarded defensively).
     *
     * <p>A token is accepted at the cursor only when the cursor does not open a comment the tokenizer discarded,
     * because the openers share their first character with ordinary operator tokens: without that guard the token
     * {@code "/"} matches the {@code '/'} of a following {@code "/*"} and {@code "-"} matches the {@code '-'} of
     * {@code "--"}, the comment is then never skipped, and the marker offsets land inside it ({@code "SELECT 1 /*
     * ? *}{@code / / ?"} would report the commented-out {@code '?'}). A comment that the tokenizer kept as a token
     * (the "Keep comments" marker) starts with an opener itself, so it is still matched rather than skipped.</p>
     */
    private static int[] resolvePositionalParameterOffsets(final String sql, final List<String> words, final IntList questionMarkTokenIndexes,
            final IntList questionMarkTokenOffsets) {
        return resolvePositionalParameterOffsets(sql, words, questionMarkTokenIndexes, questionMarkTokenOffsets, null,
                new int[questionMarkTokenIndexes.size()]);
    }

    /** Aligns ordinary token positions and sparse bracket-offset arrays in the same source walk. */
    private static int[] resolvePositionalParameterOffsets(final String sql, final List<String> words, final IntList questionMarkTokenIndexes,
            final IntList questionMarkTokenOffsets, final int[][] subscriptOffsets, final int[] offsets) {
        final int ordinaryCount = questionMarkTokenIndexes == null ? 0 : questionMarkTokenIndexes.size();
        int ordinary = 0;
        final int markerCount = offsets.length;
        int cursor = 0;
        int marker = 0;

        for (int i = 0, size = words.size(); i < size && marker < markerCount; i++) {
            final String word = words.get(i);

            // Only the tokenizer's own whitespace token (a collapsed run rendered as one space) is skipped
            // here, and only the characters the tokenizer treats as whitespace are skipped in the source: a
            // Java-whitespace character it does not recognize (vertical tab, U+2000-200A, ...) stays inside
            // its token and must be matched verbatim, or the token would never be found at the cursor.
            if (word.isEmpty() || " ".equals(word)) {
                continue;
            }

            cursor = locateToken(sql, word, i + 1 < size ? words.get(i + 1) : null, cursor);

            if (cursor < 0) {
                return null; // NOSONAR - documented sentinel, checked by positionalParameterOffsets()
            }

            if (subscriptOffsets != null && subscriptOffsets[i] != null) {
                for (final int offset : subscriptOffsets[i]) {
                    offsets[marker++] = cursor + offset;
                }
            }
            while (ordinary < ordinaryCount && questionMarkTokenIndexes.get(ordinary) == i) {
                offsets[marker++] = cursor + (questionMarkTokenOffsets == null ? 0 : questionMarkTokenOffsets.get(ordinary));
                ordinary++;
            }

            cursor += word.length();
        }

        return marker == markerCount ? offsets : null;
    }

    /**
     * Finds where the non-blank token {@code word} starts in {@code sql} at or after {@code cursor}, skipping the
     * whitespace and the discarded comments the tokenizer dropped before it (see
     * {@link #resolvePositionalParameterOffsets(String, List, IntList, IntList)}).
     *
     * @param sql the trimmed original SQL string
     * @param word the non-blank token to locate
     * @param nextWord the token after {@code word}, or {@code null}; used only to recognize a separate {@code '#'} token in
     *        {@code "##{key}"} and {@code "#@temp"}
     * @param cursor the source offset at which to begin searching
     * @return the token's offset in {@code sql}, or {@code -1} if it cannot be located
     */
    private static int locateToken(final String sql, final String word, final String nextWord, int cursor) {
        final int len = sql.length();

        while (true) {
            // A custom tokenizer separator may itself start with whitespace (" AND") and is emitted verbatim,
            // whitespace included: stop skipping where the token starts, or it can never match at the cursor.
            while (cursor < len && SqlParser.isTokenWhitespace(sql.charAt(cursor)) && !sql.startsWith(word, cursor)) {
                cursor++;
            }

            // A token may only be matched at the cursor when the cursor is not the start of a comment the
            // tokenizer discarded: "/" and "-" are prefixes of the "/*" and "--" openers, so matching them
            // first would skip the comment skipping below and resolve the markers inside the comment. A
            // retained comment starts with an opener itself, so it still matches here. In "##{key}"
            // and "#@temp" the first '#' is a separate token and must match only the same adjacent token,
            // never an earlier discarded hash comment that happens to begin with "##{" or "#@".
            if ((sql.startsWith(word, cursor) || isUnterminatedHashLineAt(sql, word, cursor))
                    && (!startsWithCommentOpener(sql, cursor)
                            || (startsWithCommentOpener(word, 0)
                                    && (!"#".equals(word)
                                            || nextWord != null
                                                    && (nextWord.startsWith(LEFT_OF_IBATIS_NAMED_PARAMETER) && sql.startsWith("##{", cursor)
                                                            || nextWord.startsWith("@") && sql.startsWith("#@", cursor))
                                                    && sql.startsWith(nextWord, cursor + 1))))) {
                return cursor;
            }

            // Skip discarded comments. Complete nested comments and explicitly retained comments
            // matched in full above, leaving only flat block comments to skip here.
            if (sql.startsWith("--", cursor) || sql.startsWith("#", cursor)) {
                while (cursor < len && sql.charAt(cursor) != '\n' && sql.charAt(cursor) != '\r') {
                    cursor++;
                }
            } else if (sql.startsWith("/*", cursor)) {
                final int end = sql.indexOf("*/", cursor + 2);
                cursor = end < 0 ? len : end + 2;
            } else {
                return sql.indexOf(word, cursor);
            }
        }
    }

    /**
     * Whether the text of a kept {@code '#'} line, after its {@code '#'}, holds anything shaped like a parameter marker: a
     * {@code ?} (except terminal punctuation in prose), a <code>#{</code> opener, or a {@code ':'} that starts a name where a named
     * marker can start (not a {@code ::} cast, not {@code 10:30}). Quotes are not skipped: MySQL reads none in a comment.
     */
    private static boolean holdsParameterMarkerShape(final String line) {
        final int question = line.indexOf('?');
        if (question >= 0 && !isHashCommentQuestion(line, question) || line.indexOf(LEFT_OF_IBATIS_NAMED_PARAMETER) >= 0) {
            return true;
        }

        for (int k = line.indexOf(_PREFIX_OF_NAMED_PARAMETER), len = line.length(); k > 0 && k + 1 < len; k = line.indexOf(_PREFIX_OF_NAMED_PARAMETER, k + 1)) {
            if (SqlParser.isParameterIdentifierStart(line.codePointAt(k + 1)) && isNamedParameterStartAfter(line.codePointBefore(k))) {
                return true;
            }
        }

        return false;
    }

    // Require the question mark to touch the final word. A keyword that expects an
    // operand (e.g. "# x AND?") or SQL punctuation can still introduce a real binding.
    private static boolean isHashCommentQuestion(final String line, final int question) {
        for (int i = question + 1; i < line.length(); i++) {
            if (!SqlParser.isTokenWhitespace(line.charAt(i))) {
                return false;
            }
        }
        final int start = hashProseWordStart(line, question);
        if (start < 0) {
            return false;
        }
        final String last = line.substring(start, question);
        return canPrecedeJsonQuestionOperator(last) && !isTemporalPlaceholderKeyword(previousProseWord(line, start), last);
    }

    // An unterminated string consumes the rest of the input. Its opening quote may be
    // glued to a marker (":literal' FROM t") that belongs inside a multiline literal. The quote is
    // checked in the source, because the backslash in ESCAPE '\' does not escape the closing quote.
    private static boolean endsWithOpenString(final String sql, final String token) {
        final int quote = token.indexOf('\'');
        return quote >= 0 && !isCommentOrSpaceToken(token) && !SqlParser.startsWithDollarQuoteOpener(token) && token.indexOf('[', 0, quote) < 0
                && firstQuoteIndex(token, quote) < 0 && sql.endsWith(token)
                && SqlParser.parameterQuotedRegionEnd(sql, sql.length() - token.length() + quote, true, null) == sql.length();
    }

    private static boolean isCommentContraction(final String line, final int quote) {
        // Types can be user-defined, and names like "time" also occur in prose.
        // Recognize only complete contraction endings after a plain word. Keep
        // single-letter SQL prefixes such as E'...' available to the literal scan.
        final int start = hashProseWordStart(line, quote);
        if (start < 0 || quote + 1 >= line.length()) {
            return false;
        }
        final boolean pronounI = matchesAsciiKeyword(line, start, quote, "I");
        if (quote - start == 1 && !pronounI) {
            return false;
        }

        final int suffix = quote + 1;
        final boolean contraction;
        if (suffix + 1 == line.length() || SqlParser.isTokenWhitespace(line.charAt(suffix + 1))) {
            contraction = switch (line.charAt(suffix)) {
                case 's', 'S' -> !pronounI;
                case 't', 'T' -> matchesAsciiKeyword(line, quote - 1, quote, "N");
                case 'm', 'M' -> pronounI;
                case 'd', 'D' -> true;
                default -> false;
            };
        } else {
            final int end = suffix + 2;
            contraction = (end == line.length() || SqlParser.isTokenWhitespace(line.charAt(end))) && (matchesAsciiKeyword(line, suffix, end, "LL")
                    || matchesAsciiKeyword(line, suffix, end, "VE") || !pronounI && matchesAsciiKeyword(line, suffix, end, "RE"));
        }
        if (!contraction) {
            return false;
        }
        final String previous = previousProseWord(line, start);
        return previous.isEmpty() || canPrecedeJsonQuestionOperator(previous);
    }

    // The prefix has already been checked by hashProseWordStart.
    private static String previousProseWord(final String line, final int start) {
        int end = start;
        while (end > 1 && SqlParser.isTokenWhitespace(line.charAt(end - 1))) {
            end--;
        }
        int previous = end;
        while (previous > 1 && Character.isLetter(line.charAt(previous - 1))) {
            previous--;
        }
        return line.substring(previous, end);
    }

    // Only a sequence of words separated by whitespace qualifies. In particular, a comma
    // or operator before a typed literal ("# 4, text's...") must keep the SQL reading.
    private static int hashProseWordStart(final String line, final int end) {
        int start = 1;
        for (int i = 1; i < end; i++) {
            if (SqlParser.isTokenWhitespace(line.charAt(i))) {
                start = i + 1;
            } else if (!Character.isLetter(line.charAt(i))) {
                return -1;
            }
        }
        return start < end ? start : -1;
    }

    // A retained line is opaque to the tokenizer. Under PostgreSQL's XOR reading, a quote opened on
    // that line can hide the next line's SQL, or make what looks like SQL part of a literal instead.
    private static int openHashLineRegion(final String line, final boolean allowContractions) {
        int dollarBoundary = -1;
        for (int i = 1, len = line.length(); i < len; i++) {
            final char ch = line.charAt(i);
            if (ch == '\'' || ch == '"') {
                final int open = i;
                i = SqlParser.quotedTokenEndIndex(line, i + 1, ch, ch == '\'' && SqlParser.isSqlEscapeStringPrefix(line, i));
                if (i >= len) {
                    if (ch == '\'' && allowContractions && isCommentContraction(line, open)) {
                        i = open + 1;
                        continue;
                    }
                    return open;
                }
            } else if (ch == '$') {
                final int after = i == dollarBoundary ? SqlParser.dollarQuoteEndAtBoundary(line, i) : SqlParser.dollarQuoteEnd(line, i);
                if (after < 0) {
                    return i;
                }
                if (after > 0) {
                    dollarBoundary = after;
                    i = after - 1;
                }
            } else if (ch == '/' && line.startsWith("/*", i)) {
                final int close = QueryUtil.nestedBlockCommentEnd(line, i + 2);
                if (close < 0) {
                    return i;
                }
                i = close + 1;
            } else if (ch == '-' && line.startsWith("--", i)) {
                break;
            }
        }
        return -1;
    }

    /**
     * Checks whether {@code sql} from {@code start} through the end has no unclosed PostgreSQL quote,
     * dollar-quoted literal, or nested block comment.
     */
    private static boolean isPostgresLexicallyComplete(final String sql, final int start, final BitSet incompleteSuffixes,
            final SqlParser.QuoteScanMemo quotes) {
        int dollarBoundary = -1;

        for (int i = start, len = sql.length(); i < len; i++) {
            final char ch = sql.charAt(i);
            // Every completed scan aborts the parse, so any earlier scan reaching this same SQL
            // position failed. Only memoize outside quotes/comments. An adjacent dollar quote
            // immediately after a closing tag has different opener rules at that position.
            if (i != dollarBoundary || ch != '$') {
                if (incompleteSuffixes.get(i)) {
                    return false;
                }
                incompleteSuffixes.set(i);
            }
            if (ch == '\'' || ch == '"') {
                final int close = SqlParser.quotedTokenEndIndex(sql, i + 1, ch, ch == '\'' && SqlParser.isSqlEscapeStringPrefix(sql, i));
                if (close >= len) {
                    return false;
                }
                i = close;
            } else if (ch == '$') {
                final int after = quotes.postgresDollarEnd(sql, i, i == dollarBoundary);
                if (after < 0) {
                    return false;
                }
                if (after > 0) {
                    dollarBoundary = after;
                    i = after - 1;
                }
            } else if (ch == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                final int after = quotes.nestedCommentEnd(sql, i);
                if (after < 0) {
                    return false;
                }
                i = after - 1;
            } else if (ch == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < len && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
            }
        }

        return true;
    }

    /** Last potential {@code ?}, <code>#{</code> or {@code :name} marker, before interpreting quotes and comments. */
    private static int lastParameterMarkerShape(final String sql) {
        final int last = Math.max(sql.lastIndexOf('?'), sql.lastIndexOf(LEFT_OF_IBATIS_NAMED_PARAMETER));
        for (int k = sql.lastIndexOf(_PREFIX_OF_NAMED_PARAMETER, sql.length() - 2); k > last; k = sql.lastIndexOf(_PREFIX_OF_NAMED_PARAMETER, k - 1)) {
            if (SqlParser.isParameterIdentifierStart(sql.codePointAt(k + 1)) && (k == 0 || isNamedParameterStartAfter(sql.codePointBefore(k)))) {
                return k;
            }
        }

        return last;
    }

    /**
     * Whether a kept {@code '#'} or {@code --} line holds a lone carriage return (one not followed by a line feed) with
     * anything but whitespace and comments every reading ends before the line feed after it (see
     * {@code SqlParser.holdsOnlyCommentsUpTo}): text MySQL (and, for {@code --}, SQLite and CockroachDB) reads as part
     * of the comment and other databases as SQL.
     */
    private static boolean hasTextAfterLoneCarriageReturn(final String line) {
        final int len = line.length();

        for (int k = line.indexOf('\r'); k >= 0; k = line.indexOf('\r', k + 1)) {
            if (k + 1 < len && line.charAt(k + 1) != '\n') {
                final int lineFeed = line.indexOf('\n', k + 1);
                // The first lone CR decides: the check runs through the line feed, past any later CR of the same line.
                return !SqlParser.holdsOnlyCommentsUpTo(line, k + 1, lineFeed < 0 ? len : lineFeed);
            }
        }

        return false;
    }

    /**
     * Whether {@code word} is a {@code '#'} line that ends {@code sql} at {@code cursor} without a terminator: the
     * tokenizer adds a {@code "\n"} the source lacks to such a line (see {@code SqlParser.tokenizeForRebuild}).
     */
    private static boolean isUnterminatedHashLineAt(final String sql, final String word, final int cursor) {
        final int textLength = word.length() - 1;

        return textLength > 0 && word.charAt(0) == '#' && word.charAt(textLength) == '\n' && cursor + textLength == sql.length()
                && sql.regionMatches(cursor, word, 0, textLength);
    }

    /**
     * Returns the offset in {@code sql} of every non-blank token ({@code -1} for the collapsed whitespace
     * tokens), or {@code null} if the token stream cannot be aligned with the text (not expected).
     */
    private static int[] alignTokenSourceOffsets(final String sql, final List<String> words) {
        final int[] offsets = new int[words.size()];
        int cursor = 0;

        for (int i = 0, size = words.size(); i < size; i++) {
            final String word = words.get(i);

            if (word.isEmpty() || " ".equals(word)) {
                offsets[i] = -1;
                continue;
            }

            cursor = locateToken(sql, word, i + 1 < size ? words.get(i + 1) : null, cursor);

            if (cursor < 0) {
                return null; // NOSONAR - the caller then keeps the collapsed form
            }

            offsets[i] = cursor;
            cursor += word.length();
        }

        return offsets;
    }

    // Without a line break only "//*" needs the offsets. Cache an empty array if alignment
    // is unnecessary or impossible, so later gaps do not repeat the scan.
    private static int[] sourceOffsetsForGaps(final String sql, final List<String> words, final boolean mayHoldDoubleSlashBlockOpener) {
        final int[] aligned = mayHoldDoubleSlashBlockOpener || containsLineBreak(sql, 0, sql.length()) ? alignTokenSourceOffsets(sql, words) : null;
        return aligned == null ? N.EMPTY_INT_ARRAY : aligned;
    }

    /**
     * Returns the source text of a blank MyBatis marker whose tokens were joined, from the {@code '#'} at
     * {@code openerOffset} of token {@code fromToken} through the {@code '}'} at {@code braceOffset} of token
     * {@code toToken}, if that text holds a line break; otherwise, or if the tokens are not aligned (an empty
     * {@code offsets}), {@code null}.
     */
    private static String joinedBlankMarkerSource(final String sql, final int[] offsets, final int fromToken, final int openerOffset, final int toToken,
            final int braceOffset) {
        if (offsets.length == 0 || offsets[fromToken] < 0 || offsets[toToken] < 0) {
            return null;
        }

        final int start = offsets[fromToken] + openerOffset;
        final int end = offsets[toToken] + braceOffset + 1;

        if (start < 0 || end > sql.length() || start + 2 >= end || !sql.startsWith("#{", start) || sql.charAt(end - 1) != '}'
                || !containsLineBreak(sql, start, end)) {
            return null;
        }

        return sql.substring(start, end);
    }

    /** Returns {@code true} if {@code text} holds a line break and only spaces, tabs, form feeds and line breaks after the first one. */
    private static boolean hasOnlyWhitespaceAfterFirstLineBreak(final String text) {
        boolean afterLineBreak = false;

        for (int i = 0, len = text.length(); i < len; i++) {
            final char ch = text.charAt(i);

            if (ch == '\n' || ch == '\r') {
                afterLineBreak = true;
            } else if (afterLineBreak && ch != ' ' && ch != '\t' && ch != '\f') {
                return false;
            }
        }

        return afterLineBreak;
    }

    /**
     * Returns the offset in {@code sql} just past the last token that {@code offsets} aligned (see
     * {@link #alignTokenSourceOffsets(String, List)}), or {@code -1} if no token was aligned (an empty array included).
     */
    private static int endOfLastAlignedToken(final List<String> words, final int[] offsets) {
        for (int k = Math.min(words.size(), offsets.length) - 1; k >= 0; k--) {
            if (offsets[k] >= 0) {
                return offsets[k] + words.get(k).length();
            }
        }

        return -1;
    }

    /**
     * Returns {@code true} if the first line break in {@code sql[from, to)}, a gap of whitespace and comments that the
     * tokenizer collapsed into one space, lies inside a block comment it discarded. The comments are read as
     * {@link #locateToken(String, String, String, int)} skips them: a block comment ends at its first closing delimiter (they do
     * not nest), and a {@code --} or {@code #} comment runs to the line break, so a {@code /*} inside one opens nothing.
     */
    private static boolean firstLineBreakInDroppedBlockComment(final String sql, final int from, final int to) {
        int i = from;

        while (i < to) {
            final char ch = sql.charAt(i);

            if (ch == '\n' || ch == '\r') {
                return false;
            }

            if (sql.startsWith("/*", i)) {
                final int end = sql.indexOf("*/", i + 2);
                final int commentEnd = end < 0 || end > to ? to : end;

                if (containsLineBreak(sql, i + 2, commentEnd)) {
                    return true;
                }

                i = commentEnd + 2;
            } else if (sql.startsWith("--", i) || ch == '#') {
                while (i < to && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
            } else {
                i++;
            }
        }

        return false;
    }

    /** Returns {@code true} if {@code text} holds a line break at or after {@code fromIndex} followed by non-whitespace. */
    private static boolean hasTextAfterLineBreak(final String text, final int fromIndex) {
        boolean afterLineBreak = false;

        for (int i = fromIndex, len = text.length(); i < len; i++) {
            final char ch = text.charAt(i);

            if (ch == '\n' || ch == '\r') {
                afterLineBreak = true;
            } else if (afterLineBreak && !Character.isWhitespace(ch)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Returns {@code true} if the emitted token {@code word} may hold an H2 {@code //} line comment: it contains
     * {@code //} and is neither a block comment kept as a token nor a string literal or quoted identifier whose extent
     * is certain. A backslash makes the extent uncertain, because the tokenizer reads it as an escape and H2 does not:
     * H2 ends {@code 'C:\' // it'} at its second quote, so the {@code //} after it opens a comment there. Oracle
     * alternative-quoted literals ({@code q'[a' // b]'}, {@code nq'...'}) are also unrecognized by H2.
     */
    private static boolean mayHoldH2LineComment(final String word) {
        if (word.indexOf("//") < 0 || isCommentOrSpaceToken(word)) {
            return false;
        }

        final char first = word.charAt(0);

        if (first == '"' || first == '`') {
            return word.indexOf('\\') >= 0;
        }

        if (isStringLiteralToken(word)) {
            return word.indexOf('\\') >= 0 || SqlParser.isOracleAlternativeQuoteStart(word, word.indexOf('\''));
        }

        return true;
    }

    /**
     * Returns {@code true} if the emitted token {@code word} is an operator token that holds {@code '#'} ({@code ?#},
     * {@code ##}, {@code #>}, {@code #>>}, {@code #-}): SQL to the tokenizer, but the start of a {@code #} line comment
     * to MySQL. Names ({@code #temp}), quoted text and MyBatis markers do not qualify.
     */
    private static boolean isHashOperatorToken(final String word) {
        if (word.indexOf('#') < 0 || isCommentOrSpaceToken(word)) {
            return false;
        }

        for (int i = 0, len = word.length(); i < len; i++) {
            final char ch = word.charAt(i);

            if (Character.isLetterOrDigit(word.codePointAt(i)) || ch == '_' || ch == '$' || ch == '{' || ch == '\'' || ch == '"' || ch == '`' || ch == '[') {
                return false;
            }
        }

        return true;
    }

    /**
     * Returns {@code true} if a comment opener the tokenizer recognizes ({@code "--"}, {@code "#"} or
     * {@code "/*"}) starts at {@code index} of {@code text}. Exactly the openers
     * {@link #locateToken(String, String, String, int)} skips, so its token match and
     * its comment skipping cannot disagree about where a comment begins.
     */
    private static boolean startsWithCommentOpener(final String text, final int index) {
        return text.startsWith("--", index) || text.startsWith("#", index) || text.startsWith("/*", index);
    }

    /**
     * Returns the end of an initial data-operation keyword, -1 for a definite non-data operation and 0
     * when the tokenizer must decide or handle leading trivia. A keyword ends at the end of the string,
     * token whitespace, {@code ';'}, {@code '('} or {@code ','}. The keyword may follow
     * any run of token whitespace, {@code '('}, {@code ';'}, {@code "--"} line comments and closed {@code /* ... *}{@code /} block
     * comments, which the tokenizer drops or emits as tokens that {@link #resolveFirstOpWord(List)} skips. Because none
     * of {@link SqlParser}'s default separators starts with an ASCII word character and all those delimiters are
     * default separators, this guarantees the first word {@code resolveFirstOpWord} resolves is that exact keyword and
     * lets DDL/session statements bypass full tokenization. Anything else ({@code '#'}, a byte-order mark, a quote,
     * <code>'{'</code>, an unclosed block comment) leaves the decision to the tokenizer.
     */
    private static int leadingOperationEnd(final String sql) {
        final int len = sql.length();
        int start = 0;

        // Skip ordinary leading trivia. Leave ambiguous or nested block comments to the tokenizer.
        while (start < len) {
            final char ch = sql.charAt(start);

            if (SqlParser.isTokenWhitespace(ch) || ch == '(' || ch == ';') {
                start++;
            } else if (ch == '-' && start + 1 < len && sql.charAt(start + 1) == '-') {
                start += 2;

                while (start < len && sql.charAt(start) != '\n' && sql.charAt(start) != '\r') {
                    start++;
                }

                // A lone CR ends a '--' comment on some dialects while MySQL, SQLite, and CockroachDB continue
                // through the next LF, so defer lone-CR leading comments to the tokenizer and ambiguity guard.
                if (start < len && sql.charAt(start) == '\r' && (start + 1 >= len || sql.charAt(start + 1) != '\n')) {
                    return 0;
                }
            } else if (ch == '/' && start + 1 < len && sql.charAt(start + 1) == '*') {
                final int close = sql.indexOf("*/", start + 2);

                // Stopping at the inner closer could mistake comment text for the statement's leading verb.
                if (close < 0 || SqlParser.containsNestedBlockOpener(sql, start, close)) {
                    return 0;
                }

                start = close + 2;
            } else {
                break;
            }
        }

        if (start >= len) {
            return 0;
        }

        final char first = sql.charAt(start);

        if (!((first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z'))) {
            return 0;
        }

        int end = start + 1;

        while (end < len) {
            final char ch = sql.charAt(end);

            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_') {
                end++;
            } else {
                break;
            }
        }

        if (end < len) {
            final char delimiter = sql.charAt(end);

            if (!(SqlParser.isTokenWhitespace(delimiter) || delimiter == ';' || delimiter == '(' || delimiter == ',')) {
                return 0;
            }
        }

        return !isOpSqlPrefixWord(sql, start, end) ? -1 : start == 0 ? end : 0;
    }

    /**
     * Counts one style of standalone marker. Defer quoting, comments, whitespace rewriting,
     * mixed styles and ambiguous operators to the full tokenizer and classifier.
     */
    private static int simpleParameterCount(final String sql, final int start) {
        int count = 0;
        char style = 0;
        for (int i = start, len = sql.length(); i < len; i++) {
            final char ch = sql.charAt(i);
            switch (ch) {
                case ' ' -> {
                    if (sql.charAt(i - 1) == ' ') {
                        return -1;
                    }
                }
                case '?', ':', '#' -> {
                    if (style != 0 && style != ch) {
                        return -1;
                    }
                    style = ch;
                    char before = sql.charAt(i - 1);
                    if (ch == '?' && before == ' ') {
                        // A question mark after a value can be a JSON operator, even across a space.
                        before = sql.charAt(i - 2);
                    }
                    if (before != '=' && before != '<' && before != '>' && before != ',' && before != '(' && before != ' ') {
                        return -1;
                    }
                    if (ch == '?' && before == '(') {
                        // Even the space-normalized OPERATOR ( ? ) needs the left operand check.
                        int end = i - (sql.charAt(i - 1) == ' ' ? 2 : 1);
                        if (sql.charAt(end - 1) == ' ') {
                            end--;
                        }
                        if (matchesAsciiKeyword(sql, end - "OPERATOR".length(), end, "OPERATOR")) {
                            return -1;
                        }
                    }
                    if (ch != '?') {
                        final boolean braced = ch == '#';
                        if (braced && !sql.startsWith(LEFT_OF_IBATIS_NAMED_PARAMETER, i)) {
                            return -1;
                        }
                        final int nameStart = i + (braced ? 2 : 1);
                        final int end = simpleNameEnd(sql, nameStart);
                        if (end == nameStart || braced && (end == len || sql.charAt(end) != '}')) {
                            return -1;
                        }
                        i = braced ? end : end - 1;
                    }
                    if (i + 1 < len && " ,);".indexOf(sql.charAt(i + 1)) < 0) {
                        return -1;
                    }
                    count++;
                }
                case '\t', '\r', '\n', '\f', '\'', '"', '`', '[', '$', '/', '-' -> {
                    return -1;
                }
                default -> {
                    // Ordinary token text and separators are emitted verbatim.
                }
            }
        }
        return count;
    }

    // Restrict the shortcut to plain ASCII names. Paths, attributes, Unicode and invalid
    // characters all retain the regular scanner's validation and diagnostics.
    private static int simpleNameEnd(final String sql, final int start) {
        int end = start;
        while (end < sql.length()) {
            final char ch = sql.charAt(end);
            if (ch != '_' && (ch < 'a' || ch > 'z') && (ch < 'A' || ch > 'Z') && (end == start || ch < '0' || ch > '9')) {
                break;
            }
            end++;
        }
        return end;
    }

    /** Replaces only markers already checked by {@link #simpleParameterCount(String, int)}. */
    private static ImmutableList<String> replaceSimpleNames(final String sql, final int count, final StringBuilder sb) {
        final boolean braced = sql.indexOf('#') >= 0;
        final char marker = braced ? '#' : ':';
        ArrayList<String> names = null;
        String previous = null;
        int copied = 0;
        for (int n = 0; n < count; n++) {
            final int i = sql.indexOf(marker, copied);
            final int start = i + (braced ? 2 : 1);
            final int end = simpleNameEnd(sql, start);
            if (previous == null || previous.length() != end - start || !sql.startsWith(previous, start)) {
                // Until a second distinct name appears, the first name and its count suffice.
                if (names == null && n > 0) {
                    names = new ArrayList<>(count);
                    for (int j = 0; j < n; j++) {
                        names.add(previous);
                    }
                }
                previous = sql.substring(start, end);
            }
            if (names != null) {
                names.add(previous);
            }
            sb.append(sql, copied, i).append('?');
            copied = braced ? end + 1 : end;
        }
        sb.append(sql, copied, sql.length());
        return names == null ? ImmutableList.wrap(Collections.nCopies(count, previous)) : compactNamedParameters(names);
    }

    /** Recognizes a statement prefix with the same ASCII keyword rules as the query classifier. */
    private static boolean isOpSqlPrefixWord(final String text, final int start, final int end) {
        return switch (end - start) {
            case 4 -> matchesAsciiKeyword(text, start, end, "WITH") || matchesAsciiKeyword(text, start, end, "CALL");
            case 5 -> matchesAsciiKeyword(text, start, end, "MERGE") || matchesAsciiKeyword(text, start, end, "TABLE");
            case 6 -> matchesAsciiKeyword(text, start, end, "SELECT") || matchesAsciiKeyword(text, start, end, "INSERT")
                    || matchesAsciiKeyword(text, start, end, "UPDATE") || matchesAsciiKeyword(text, start, end, "DELETE")
                    || matchesAsciiKeyword(text, start, end, "VALUES") || matchesAsciiKeyword(text, start, end, "UPSERT");
            case 7 -> matchesAsciiKeyword(text, start, end, "EXPLAIN") || matchesAsciiKeyword(text, start, end, "REPLACE");
            default -> false;
        };
    }

    private static String resolveFirstOpWord(final List<String> words) {
        String opWord;
        int nextIndex = 0;
        do {
            final int index = nextNonCommentWord(words, nextIndex);
            if (index < 0) {
                return null;
            }

            // String.trim() leaves Unicode whitespace intact, sometimes glued to the verb.
            // Skip it for classification only. The binding scanner needs the original offsets.
            final String word = words.get(index);
            int start = 0;
            while (start < word.length() && (word.charAt(start) == '\uFEFF' || Character.isWhitespace(word.charAt(start)))) {
                start++;
            }
            opWord = word.substring(start);
            nextIndex = index + 1;
        } while (opWord.isEmpty() || SK.PARENTHESIS_L.equals(opWord) || SK.SEMICOLON.equals(opWord));

        // JDBC escape forms: "{call ...}" / "{? = call ...}". The tokenizer may emit a single
        // "{call" token when there is no whitespace after '{'; otherwise '{' is its own token.
        final String jdbcCallOp = resolveJdbcCallOpWord(opWord, words, nextIndex);

        if (jdbcCallOp != null) {
            return jdbcCallOp;
        }

        // The tokenizer keeps a quoted name or bracket group glued to the word before it, so "SELECT\"a\"",
        // "SELECT[a]" or "UPDATE`t`" arrive as one token whose verb must still be recognized.
        return keywordPart(opWord);
    }

    /**
     * Returns the keyword part of a token: the text before its first quote character ({@code '}, {@code "},
     * {@code `}) or {@code '['} when that character is not the first one, otherwise the token itself. Same rule as
     * the condition classes' clause detection, so {@code SELECT"a"} reads as {@code SELECT} while a token that
     * starts quoted ({@code "SELECT"}, {@code [SELECT]}) is a quoted name, never a keyword.
     */
    private static String keywordPart(final String token) {
        for (int i = 0, len = token.length(); i < len; i++) {
            final char ch = token.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`' || ch == '[') {
                return i > 0 ? token.substring(0, i) : token;
            }
        }

        return token;
    }

    /**
     * Returns {@code "CALL"} when {@code opWord} (at the current statement head) introduces a JDBC
     * call escape, otherwise {@code null}. Recognizes a glued <code>{call</code> token and the
     * multi-token forms <code>{ call ...}</code> and <code>{&lt;slot&gt; = call ...}</code>, whose return-value
     * slot is a single marker: {@code ?}, {@code :name} or a MyBatis binding
     * (<code>{#{result, mode=OUT, jdbcType=INTEGER} = call f(#{param})}</code>), separate from or glued to the
     * opening brace.
     */
    private static String resolveJdbcCallOpWord(final String opWord, final List<String> words, final int nextIndex) {
        if (Strings.isEmpty(opWord) || opWord.charAt(0) != '{') {
            return null;
        }

        int idx;

        if (opWord.length() > 1) {
            // Glued form: the tokenizer emits "{call" / "{CALL", or a return slot glued to the brace
            // ("{:result", "{#{result,"), as one word.
            final String afterBrace = opWord.substring(1);
            if (equalsAsciiIgnoreCase(keywordPart(afterBrace), "CALL")) {
                return "CALL";
            }

            idx = jdbcCallReturnSlotEnd(afterBrace, words, nextIndex - 1);
        } else {
            idx = nextNonCommentWord(words, nextIndex);

            if (idx < 0) {
                return null;
            }

            if (equalsAsciiIgnoreCase(keywordPart(words.get(idx)), "CALL")) {
                return "CALL";
            }

            idx = jdbcCallReturnSlotEnd(words.get(idx), words, idx);
        }

        // Return-parameter form: {<slot> = call ...}
        idx = idx < 0 ? -1 : nextNonCommentWord(words, idx + 1);

        if (idx < 0 || !"=".equals(words.get(idx))) {
            return null;
        }

        idx = nextNonCommentWord(words, idx + 1);

        return idx >= 0 && equalsAsciiIgnoreCase(keywordPart(words.get(idx)), "CALL") ? "CALL" : null;
    }

    /**
     * Returns the index of the last token of the return-value marker of a JDBC call escape, or {@code -1} if
     * {@code slot} (the text of the token at {@code index}, without a glued opening brace) does not start one.
     * A MyBatis binding may span tokens up to the one holding its unquoted <code>'}'</code>, which must end that token.
     */
    private static int jdbcCallReturnSlotEnd(final String slot, final List<String> words, final int index) {
        if (SK.QUESTION_MARK.equals(slot)) {
            return index;
        }

        if (slot.length() > 1 && slot.charAt(0) == _PREFIX_OF_NAMED_PARAMETER) {
            // Only the head is checked here: the constructor's own scan decides what the marker binds. An unpaired
            // surrogate head is a candidate too, so that scan rejects it as it does in "SELECT :<U+D800>" rather than
            // the call passing through unparsed.
            final int codePoint = slot.codePointAt(1);

            return SqlParser.isParameterIdentifierStart(codePoint) || Character.getType(codePoint) == Character.SURROGATE ? index : -1;
        }

        if (!slot.startsWith(LEFT_OF_IBATIS_NAMED_PARAMETER)) {
            return -1;
        }

        // The '}' is searched outside quoted regions and comments, as the constructor searches it: a '}' inside the binding's
        // quoted metadata ("{#{r, label='}'} = call p}") cannot end the slot and turn the call into an unparsed statement.
        // Standalone quoted or dollar-quoted continuation tokens never close the slot; the constructor then rejects them.
        String token = slot;
        int closing = findIbatisClosingBraceIndex(slot, LEFT_OF_IBATIS_NAMED_PARAMETER.length());

        for (int i = index;;) {
            if (closing == MALFORMED_IBATIS_MARKER) {
                // Recover only a closing '}' that actually terminates the slot before '=', so a malformed
                // binding (e.g. dollar-quoted or nested '#{' metadata) still reaches the constructor's validation.
                if (token.endsWith("}")) {
                    final int next = nextNonCommentWord(words, i + 1);
                    if (next >= 0 && "=".equals(words.get(next))) {
                        return i;
                    }
                }
                closing = -1;
            }

            if (closing >= 0) {
                return closing == token.length() - 1 ? i : -1;
            }

            if (++i >= words.size()) {
                return -1;
            }

            token = words.get(i);
            closing = !token.isEmpty() && (isQuoteChar(token.charAt(0)) || SqlParser.startsWithDollarQuoteOpener(token)) ? -1
                    : findIbatisContinuationClosingBraceIndex(token);
        }
    }

    /**
     * Finds the end of a colon-style name, including its dot-separated segments.
     *
     * @param token the token containing the name
     * @param fromIndex the first character after the colon
     * @return the exclusive end of the name
     * @throws IllegalArgumentException if an unpaired UTF-16 surrogate is encountered while scanning
     *         the name, the character right after it, or the first character after a segment separator, or if the
     *         name holds an invisible identifier-ignorable character (see {@link #checkVisibleNameCodePoint})
     */
    static int findNamedParameterEndIndex(final String token, final int fromIndex) {
        int index = fromIndex;

        if (index >= token.length()) {
            return index;
        }

        int codePoint = namedParameterCodePointAt(token, index);

        if (!SqlParser.isParameterIdentifierStart(codePoint)) {
            return index;
        }

        index += Character.charCount(codePoint);

        while (index < token.length()) {
            codePoint = namedParameterCodePointAt(token, index);

            if (codePoint == '.') {
                final int nextSegmentIndex = index + 1;

                if (nextSegmentIndex >= token.length()) {
                    break;
                }

                final int nextCodePoint = namedParameterCodePointAt(token, nextSegmentIndex);

                if (!SqlParser.isParameterIdentifierStart(nextCodePoint)) {
                    break;
                }

                index = nextSegmentIndex + Character.charCount(nextCodePoint);
            } else if (isNamedParameterIdentifierPart(codePoint)) {
                checkVisibleNameCodePoint(token, fromIndex, index, codePoint);
                index += Character.charCount(codePoint);
            } else {
                break;
            }
        }

        return index;
    }

    /**
     * Locates subscript brackets for builder placeholder rewriting using the same distinction between
     * subscripts and quoted identifiers as parameter parsing. Identifier-rooted and chained subscripts,
     * and standalone groups starting with a colon binding or positional marker, are recognized.
     * Every unquoted nested opener is included; comments and literal content are excluded. A token on which
     * the backslash-escape and doubled-quote-only readings disagree about where any quoted region ends is left
     * opaque. That is stricter than parameter parsing, which only needs the readings to agree on the marker
     * positions, so {@code ARRAY['a\'b\'c', :id]} binds {@code id} but reports no opener.
     *
     * <p>Standalone {@code [#{name}]} or custom-token groups remain bracket-quoted identifiers. Once a
     * standalone {@code [?]} has been rendered into that shape, its original subscript role cannot be
     * recovered from the resulting text alone.</p>
     *
     * @param sql the original SQL text to inspect; must not be {@code null}
     * @param tokenizer the tokenizer configured for that SQL; unused and may be {@code null} when
     *        {@code sql} contains no {@code '['} character
     * @return sorted original-text offsets, or an empty array when no subscript is recognized
     * @throws NullPointerException if {@code sql} is {@code null}, or if {@code tokenizer} is {@code null} and
     *         {@code sql} contains a {@code '['}
     * @throws IllegalArgumentException if a standalone bracket group in {@code sql} starts with a {@code ':'} or
     *         {@code '?'} marker followed by an unpaired UTF-16 surrogate
     * @throws IllegalStateException if the token stream cannot be aligned with the original SQL text
     */
    static int[] subscriptOpeningOffsets(final String sql, final SqlParser.Tokenizer tokenizer) {
        if (sql.indexOf('[') < 0) {
            return N.EMPTY_INT_ARRAY;
        }

        // Use the supplied separators without changing the treatment of dollar-quoted
        // text, nested comments or bracket groups when a tokenizer was explicitly supplied.
        final List<String> words = SqlParser.tokenizeForParameters(sql, tokenizer);

        try {
            return collectSubscriptOpeningOffsets(sql, words);
        } catch (final MalformedMarkerException e) {
            throw withSql(e, sql);
        }
    }

    /**
     * Locates subscript brackets in the tokens of {@code sql}; see {@link #subscriptOpeningOffsets(String, SqlParser.Tokenizer)}.
     *
     * @throws IllegalArgumentException if a standalone bracket group starts with a {@code ':'} or {@code '?'} marker
     *         followed by an unpaired UTF-16 surrogate
     * @throws IllegalStateException if the token stream cannot be aligned with the original SQL text
     */
    private static int[] collectSubscriptOpeningOffsets(final String sql, final List<String> words) {
        final byte[] bracketKinds = classifyBracketTokens(words);
        final IntList tokenIndexes = new IntList();
        final IntList tokenOffsets = new IntList();

        for (int i = 0, size = words.size(); i < size; i++) {
            final String word = words.get(i);

            final byte kind = bracketKinds == null ? 0 : bracketKinds[i];
            if (isCommentOrSpaceToken(word) || kind == QUALIFIED_BRACKET || kind != CHAINED_SUBSCRIPT && isQuotedToken(word)) {
                continue;
            }

            if (word.indexOf('[') >= 0) {
                for (final int opening : unambiguousSubscriptOpenings(word, 0)) {
                    tokenIndexes.add(i);
                    tokenOffsets.add(opening);
                }
            }

            // A split MyBatis binding ("#{ a[0][1] }", "#{a[0][1]}") spans tokens whose interior brackets belong
            // to the OGNL property path rather than SQL subscripts. Skip continuation tokens, inspecting only any
            // SQL subscript suffix glued after a closing '}' (e.g. "#{ a[0] }[1]").
            if (word.indexOf(LEFT_OF_IBATIS_NAMED_PARAMETER) >= 0 && endsInUnclosedIbatisMarker(word)) {
                while (i + 1 < size) {
                    final String next = words.get(++i);
                    final int braceIndex = findIbatisContinuationClosingBraceIndex(next);

                    if (braceIndex == MALFORMED_IBATIS_MARKER) {
                        break;
                    }

                    if (braceIndex >= 0) {
                        if (next.indexOf('[', braceIndex + 1) >= 0) {
                            for (final int opening : unambiguousSubscriptOpenings(next, braceIndex + 1)) {
                                tokenIndexes.add(i);
                                tokenOffsets.add(opening);
                            }
                        }

                        if (!endsInUnclosedIbatisMarker(next, braceIndex + 1)) {
                            break;
                        }
                    }
                }
            }
        }

        if (tokenIndexes.isEmpty()) {
            return N.EMPTY_INT_ARRAY;
        }

        final int[] offsets = resolvePositionalParameterOffsets(sql, words, tokenIndexes, tokenOffsets);

        if (offsets == null) {
            throw new IllegalStateException("Cannot locate subscript brackets in the original SQL text: " + sql);
        }

        return offsets;
    }

    /** Collects bracket openers from {@code fromIndex} only when both supported quote readings agree throughout the scanned suffix. */
    private static int[] unambiguousSubscriptOpenings(final String token, final int fromIndex) {
        final IntList openings = new IntList();
        int bracketDepth = 0;
        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(token);
        final boolean mayEscapeQuote = token.indexOf("\\'", fromIndex) >= 0;

        for (int index = fromIndex, len = token.length(); index < len; index++) {
            final char ch = token.charAt(index);

            if (ch == '$') {
                final int after = SqlParser.parameterDollarQuoteRunEnd(token, index, quotes);
                if (after > 0) {
                    index = after - 1;
                }
            } else if (isQuoteChar(ch)) {
                final int end = skipQuotedRegion(token, index, true, quotes);

                if (mayEscapeQuote && ch == '\'' && end != skipQuotedRegion(token, index, false, quotes)) {
                    return N.EMPTY_INT_ARRAY;
                }

                index = end;
            } else if (ch == '/' || ch == '-') {
                index = Math.max(index, commentEndAt(token, index, len) - 1);
            } else if (ch == '#' && index + 1 < len && token.charAt(index + 1) == '{') {
                final int closing = findIbatisClosingBraceIndex(token, index + 2);
                if (closing < 0) {
                    break;
                }
                index = closing;
            } else if (ch == '[') {
                if (bracketDepth == 0 && (startsBracketQuotedIdentifierSuffix(token, index) || (index > 0 && !SqlParser.isGluedSubscript(token, index)))) {
                    break;
                }
                openings.add(index);
                bracketDepth++;
            } else if (ch == ']' && bracketDepth > 0) {
                bracketDepth--;
            }
        }

        return openings.toArray();
    }

    private static final byte CHAINED_SUBSCRIPT = 1;
    private static final byte QUALIFIED_BRACKET = 2;

    /**
     * Classifies bracket tokens whose meaning depends on a previous token. A qualification dot or
     * JSON entry separator keeps the bracketed identifier literal even across comments. A chain of preceding bracket
     * groups is rooted in a subscript glued to an identifier, as in {@code "x[?][?]"},
     * {@code "x['a', :b]['c', :d]"} or {@code "x[?] ['c', ?]"}, where the tokenizer emits every group after
     * the first as its own token. Such a group is inspected under the same rules as the group attached to
     * the identifier, so a marker inside it is a parameter.
     *
     * <p>Whitespace and comments between the groups do not break the chain: {@code "x[?] ['c', ?]"} is the
     * same PostgreSQL expression as {@code "x[?]['c', ?]"}, and leaving its second {@code '?'} uncounted
     * would emit a placeholder that {@link #parameterCount()} does not report. The chain root must be a
     * real subscript, so a bracket group that follows a bracket-<i>quoted identifier</i>
     * ({@code "SELECT [a] [b:c]"}, {@code "SELECT t.[a] [b:c]"} &mdash; a SQL Server column with a bracketed
     * alias) is not chained and keeps the standalone bracket-quoted-identifier reading.</p>
     *
     * @param words the tokenized SQL
     * @return one byte per token, or {@code null} if no token needs context
     */
    private static byte[] classifyBracketTokens(final List<String> words) {
        final int size = words.size();
        byte[] kinds = null;
        boolean chainIsOpen = false; // the last meaningful token ended a subscript chain

        // One forward pass: walking backwards per token would be quadratic on a long run of bracket groups.
        for (int i = 0; i < size; i++) {
            final String token = words.get(i);

            if (isCommentOrSpaceToken(token)) {
                continue; // whitespace and comments between the groups do not break the chain
            }

            // A custom separator may be the final part of the identifier ("arr" in "arr[0]").
            // Tokenization then emits the first group separately even though the source is glued.
            // A complete dollar-quoted literal ($$hello$$, $tag$hello$tag$) ends in '$' and is not a subscript root.
            if (!chainIsOpen && i > 0 && token.startsWith("[")) {
                final String preceding = words.get(i - 1);
                chainIsOpen = !SqlParser.startsWithDollarQuoteOpener(preceding) && SqlParser.isGluedSubscript(preceding, preceding.length());
            }

            if ((chainIsOpen && isCompleteBracketGroupToken(token)) || (token.startsWith("[") && SqlParser.followsBracketIdentifierPrefix(words, i))) {
                if (kinds == null) {
                    kinds = new byte[size];
                }
                kinds[i] = chainIsOpen ? CHAINED_SUBSCRIPT : QUALIFIED_BRACKET;
            } else if (token.indexOf(LEFT_OF_IBATIS_NAMED_PARAMETER) >= 0 && !isQuotedToken(token) && endsInUnclosedIbatisMarker(token)) {
                // Skip continuation tokens inside a split MyBatis marker ("#{a[0][1]}", "#{ a[0] [1] }") so its
                // OGNL brackets never open or continue a SQL subscript chain; inspect only a suffix glued after '}'.
                chainIsOpen = false;
                while (i + 1 < size) {
                    final String next = words.get(++i);
                    final int braceIndex = findIbatisContinuationClosingBraceIndex(next);

                    if (braceIndex == MALFORMED_IBATIS_MARKER) {
                        break;
                    }

                    if (braceIndex >= 0 && !endsInUnclosedIbatisMarker(next, braceIndex + 1)) {
                        chainIsOpen = isIdentifierGluedSubscriptToken(next, braceIndex + 1);
                        break;
                    }
                }
            } else {
                chainIsOpen = isIdentifierGluedSubscriptToken(token);
            }
        }

        return kinds;
    }

    /** Returns {@code true} for a standalone, closed bracket group token such as {@code "[?]"} or {@code "['c', :d]"}. */
    private static boolean isCompleteBracketGroupToken(final String token) {
        return token.length() > 1 && token.charAt(0) == '[' && token.charAt(token.length() - 1) == ']';
    }

    /**
     * Returns {@code true} if {@code token} ends with a subscript glued to an identifier ({@code "x[?]"},
     * {@code "arr[:ids]"}) or closed MyBatis marker ({@code "#{a}[1]"}), which is what opens a subscript chain.
     * A bracket that follows a qualification dot ({@code "t.[a]"}) or colon/at-prefix ({@code ":[a]"}) or sits
     * inside a quoted region ({@code "N'a[?]'"}) or MyBatis marker (<code>"#{a[0]"</code>) belongs to a quoted
     * identifier, literal, or OGNL path, and a token that starts with {@code '['} is a standalone group rather
     * than a chain root.
     */
    private static boolean isIdentifierGluedSubscriptToken(final String token) {
        return isIdentifierGluedSubscriptToken(token, 0);
    }

    private static boolean isIdentifierGluedSubscriptToken(final String token, final int fromIndex) {
        if (fromIndex >= token.length() || token.charAt(token.length() - 1) != ']' || fromIndex == 0 && token.charAt(0) == '[') {
            return false;
        }

        return findSubscriptBracketOutsideIbatis(token, fromIndex, false) >= 0;
    }

    /**
     * Checks whether a token can contain a colon-style binding.
     *
     * @throws IllegalArgumentException if a non-chained standalone bracket token containing a colon has
     *         {@code ':'} or {@code '?'} as its first non-whitespace content followed by an unpaired UTF-16 surrogate,
     *         or if {@code ':'} precedes an opaque quote or bracket segment and is followed by an unpaired UTF-16 surrogate
     */
    private static boolean mayContainNamedParameter(final String token, final boolean chainedSubscript) {
        return token.length() >= 2 && token.indexOf(_PREFIX_OF_NAMED_PARAMETER) >= 0 && !SqlParser.startsWithDollarQuoteOpener(token)
                && (chainedSubscript || !isQuotedToken(token) || hasMarkerBeforeOpaqueSegment(token)) && !isCommentOrSpaceToken(token);
    }

    /**
     * Checks whether a token can contain an iBatis/MyBatis binding.
     *
     * @throws IllegalArgumentException if a non-chained standalone bracket token containing an iBatis/MyBatis opener
     *         has {@code ':'} or {@code '?'} as its first non-whitespace content followed by an unpaired UTF-16 surrogate,
     *         or if {@code ':'} precedes an opaque quote or bracket segment and is followed by an unpaired UTF-16 surrogate
     */
    private static boolean mayContainIbatisParameter(final String token, final boolean chainedSubscript) {
        // The minimum length of 2 admits the standalone "#{" token the tokenizer emits when
        // whitespace immediately follows the opener (e.g. "#{ id }"); the marker-assembly loop
        // in the constructor then joins subsequent tokens until the closing '}' is found. Any
        // 2-char token containing LEFT_OF_IBATIS_NAMED_PARAMETER is exactly "#{".
        // A chained subscript ("x[#{a}]['c', #{b}]") bypasses the bracket-quoted-identifier check:
        // the marker scanner skips quoted regions itself, so literal elements stay literal.
        return token.length() >= 2 && token.indexOf(LEFT_OF_IBATIS_NAMED_PARAMETER) >= 0 && !SqlParser.startsWithDollarQuoteOpener(token)
                && (chainedSubscript || !isQuotedToken(token) || hasMarkerBeforeOpaqueSegment(token)) && !isCommentOrSpaceToken(token);
    }

    /**
     * Returns {@code true} if a named ({@code :name}) or MyBatis (<code>#{</code>) marker opener precedes the opaque part of a
     * token that {@link #isQuotedToken(String)} reports as quoted, so the binding still reaches the marker scanners:
     * a trailing quoted alias or cast type that holds a bracket ({@code :id"a[b"}, <code>#{id}"a[b"</code>,
     * {@code :x::"my[type]"}), a SQL Server bracket-quoted identifier after a {@code ':'} key/value separator
     * ({@code JSON_OBJECT(:key:[lastName])}), or a qualified/cast bracket-quoted suffix without quotes
     * (<code>#{key}.[a #{b}]</code>, <code>#{key}::[a #{b}]</code>). When the first bracket opens a bracket-quoted
     * suffix, {@link #collectUnquotedMarkerIndexes} stops at that bracket. Bracketed suffixes holding a quote
     * remain opaque as a whole, for example {@code :val::t.[a:b"]}.
     */
    private static boolean hasMarkerBeforeOpaqueSegment(final String token) {
        final int bracketIndex = token.indexOf('[');
        final int firstQuote = firstQuoteIndex(token, token.length());

        if (firstQuote > 0 && (bracketIndex < 0 || firstQuote < bracketIndex)) {
            return hasMarkerOpenerBefore(token, firstQuote);
        }

        if (startsBracketedJsonValue(token, bracketIndex)) {
            return hasMarkerOpenerBefore(token, bracketIndex);
        }

        if (bracketIndex > 0) {
            if (startsBracketQuotedIdentifierSuffix(token, bracketIndex)) {
                return firstQuote < 0 && hasMarkerOpenerBefore(token, bracketIndex);
            }

            return !SqlParser.isGluedSubscript(token, bracketIndex) && firstQuote < 0 && hasMarkerOpenerBefore(token, bracketIndex)
                    && token.indexOf(LEFT_OF_IBATIS_NAMED_PARAMETER, bracketIndex) < 0 && !mayHoldNamedParameterStart(token, bracketIndex);
        }

        return false;
    }

    /** A single colon separates a JSON key from a bracket-quoted value. A double colon introduces a cast. */
    private static boolean startsBracketedJsonValue(final String token, final int bracket) {
        return bracket > 0 && token.charAt(bracket - 1) == ':' && (bracket == 1 || token.charAt(bracket - 2) != ':');
    }

    /**
     * Returns {@code true} if the {@code '['} at {@code bracket} opens a SQL Server bracket-quoted identifier
     * glued after a qualification dot ({@code .[col]}), JSON separator ({@code :[col]}), or cast ({@code ::[col]}).
     */
    private static boolean startsBracketQuotedIdentifierSuffix(final String token, final int bracket) {
        return bracket > 0 && SqlParser.isBracketIdentifierPrefix(token.charAt(bracket - 1));
    }

    /**
     * Returns {@code true} if a {@code :name} or <code>#{</code> opener lies wholly before {@code end} in {@code token}.
     * Uses {@link #namedParameterCodePointAt(String, int)} so unpaired UTF-16 surrogates after {@code ':'} are rejected
     * before opaque quote or bracket segments too.
     */
    private static boolean hasMarkerOpenerBefore(final String token, final int end) {
        for (int i = 0; i + 1 < end; i++) {
            final char ch = token.charAt(i);

            if ((ch == _PREFIX_OF_NAMED_PARAMETER && SqlParser.isParameterIdentifierStart(namedParameterCodePointAt(token, i + 1)))
                    || (ch == '#' && token.charAt(i + 1) == '{')) {
                return true;
            }
        }

        return false;
    }

    /**
     * Returns {@code true} if {@code targetIndex} sits inside a {@code #{...}} MyBatis marker of {@code token}.
     */
    private static boolean isInsideIbatisMarker(final String token, final int targetIndex) {
        int cursor = token.indexOf(LEFT_OF_IBATIS_NAMED_PARAMETER);

        while (cursor >= 0 && cursor < targetIndex) {
            final int closingIndex = findIbatisClosingBraceIndex(token, cursor + 2);

            if (closingIndex < 0 || closingIndex > targetIndex) {
                return true;
            }

            cursor = token.indexOf(LEFT_OF_IBATIS_NAMED_PARAMETER, closingIndex + 1);
        }

        return false;
    }

    /**
     * Locates the first SQL subscript {@code '['} at or after {@code fromIndex} in {@code token} that lies outside
     * {@code #{...}} MyBatis markers, quotes, and dollar quotes, or {@code -1} if none exists.
     */
    private static int findSubscriptBracketOutsideIbatis(final String token, final int fromIndex, final boolean chainedSubscript) {
        if (isCommentOrSpaceToken(token) || (fromIndex == 0 && SqlParser.startsWithDollarQuoteOpener(token))) {
            return -1;
        }

        if (fromIndex == 0 && token.charAt(0) == '[') {
            return chainedSubscript || isParameterSubscriptToken(token) ? 0 : -1;
        }

        final int len = token.length();
        SqlParser.QuoteScanMemo quotes = null;

        for (int i = fromIndex; i < len; i++) {
            final char ch = token.charAt(i);

            if (ch == '#' && i + 1 < len && token.charAt(i + 1) == '{') {
                final int closing = findIbatisClosingBraceIndex(token, i + 2);
                if (closing < 0) {
                    return -1; // unclosed or malformed MyBatis marker swallows the remainder of this token
                }
                i = closing;
            } else if (ch == '$') {
                quotes = SqlParser.quoteMemoAt(token, i, quotes);
                final int after = SqlParser.parameterDollarQuoteRunEnd(token, i, quotes);
                if (after > 0) {
                    i = after - 1;
                }
            } else if (isQuoteChar(ch)) {
                return -1; // a quote before '[' in a single SqlParser token encloses the '['
            } else if (ch == '[') {
                return SqlParser.isGluedSubscript(token, i) ? i : -1;
            }
        }

        return -1;
    }

    /**
     * Distinguishes quoted SQL tokens from parameter-bearing subscripts.
     *
     * @throws IllegalArgumentException if a standalone bracket token has {@code ':'} or {@code '?'} as its first
     *         non-whitespace content, followed by an unpaired UTF-16 surrogate
     */
    private static boolean isQuotedToken(final String token) {
        if (SqlParser.startsWithDollarQuoteOpener(token)) {
            return true;
        }

        final int bracketIndex = token.indexOf('[');

        if (bracketIndex < 0) {
            final int firstQuote = firstQuoteIndex(token, token.length());

            if (firstQuote < 0) {
                return false;
            }

            if (firstQuote == 0) {
                return true;
            }

            // A marker opener before a trailing quoted segment (e.g. ":id\"alias\"" or "#{id}\"alias\"") must still
            // reach the unquoted-marker scanners, which skip the quoted segment themselves. Prefixed literals
            // ("N'abc'", "E'abc'", "_utf8mb4'abc'") and qualified quoted names ("t.\"col\"") have no marker before the quote.
            final int colonIndex = token.indexOf(_PREFIX_OF_NAMED_PARAMETER);
            if (colonIndex >= 0 && colonIndex < firstQuote) {
                return false;
            }

            final int ibatisIndex = token.indexOf(LEFT_OF_IBATIS_NAMED_PARAMETER);
            return !(ibatisIndex >= 0 && ibatisIndex < firstQuote);
        }

        // A quote before the bracket means the bracket sits inside a prefixed literal ("N'a[:x]'") or a
        // quoted identifier, so the whole token is opaque. A quote after the bracket belongs to a literal
        // element inside a subscript ("ARRAY['a', :id]"); the marker scanners skip quoted regions
        // themselves (like findUnquotedQuestionMarkIndexes does for '?'), so such a token still reaches them.
        if (firstQuoteIndex(token, bracketIndex) >= 0) {
            return true;
        }

        if (bracketIndex > 0) {
            // In #{key}:[column], #{key}.[column] and #{key}::[column], the binding lies outside the quoted
            // identifier (unless '[' itself sits inside "#{...}", such as "#{a.[b]}"). Keep the bracket out
            // of subscript offsets, and let hasMarkerBeforeOpaqueSegment expose just the prefix.
            if (startsBracketQuotedIdentifierSuffix(token, bracketIndex) && !isInsideIbatisMarker(token, bracketIndex)) {
                return true;
            }

            // '[' glued to an identifier (or closed MyBatis binding) is a subscript such as "array[:ids]", whereas
            // '[' after '.' or ':' or '@' ("db.[col]", ":[col]", "::[fn]") is a bracket-quoted identifier unless
            // the bracket sits inside an enclosing MyBatis marker ("#{[a]}").
            if (SqlParser.isGluedSubscript(token, bracketIndex)) {
                return false;
            }

            return !isInsideIbatisMarker(token, bracketIndex);
        }

        // A token that starts with '[' is a SQL Server bracket-quoted identifier unless its first
        // non-whitespace content is a named or positional binding. Whitespace before an array bracket
        // makes the tokenizer emit the group as its own token ("array [:ids]" or "array [?, :id]").
        // Inspect every parameter style in a recognized subscript, including the mixed-style guard.
        // The caller identifies chained groups separately with classifyBracketTokens.
        return !isParameterSubscriptToken(token);
    }

    private static int firstQuoteIndex(final String token, final int end) {
        // When deciding what opens a bracket, inspect only its prefix. The contents may be arbitrarily large.
        for (int i = 0; i < end; i++) {
            if (isQuoteChar(token.charAt(i))) {
                return i;
            }
        }

        return -1;
    }

    /**
     * Returns the indexes of every <code>"#{"</code> in {@code token} that lies outside single-, double- or
     * backtick-quoted regions and outside block and dash-line comments, in ascending order, so a marker inside a
     * literal element of a subscript ({@code "ARRAY['#{x}']"}) is not mistaken for a binding. A token that holds
     * none, and one whose quoting
     * is ambiguous between the two escape readings (see
     * {@link #findUnambiguousUnquotedMarkerIndexes(String, int, char)}), yields an empty array: it is verbatim.
     *
     * <p>Collected once for the whole token, like
     * {@link #findUnquotedNamedParameterMarkerIndexes(String)}: every reported index lies outside every quoted
     * region under both readings, so the text following one of them reads identically to a fresh scan that
     * started there.</p>
     */
    private static int[] findUnquotedIbatisMarkerIndexes(final String token) {
        final int[] hashIndexes = findUnambiguousUnquotedMarkerIndexes(token, 0, '#');

        if (N.isEmpty(hashIndexes)) {
            return N.EMPTY_INT_ARRAY;
        }

        int count = 0;

        for (final int index : hashIndexes) {
            if (index + 1 < token.length() && token.charAt(index + 1) == '{') {
                // The scanner owns this fresh array. Compact it in place instead of allocating
                // another growable list, especially for a large ARRAY of MyBatis bindings.
                hashIndexes[count++] = index;
            }
        }

        return count == hashIndexes.length ? hashIndexes : count == 0 ? N.EMPTY_INT_ARRAY : Arrays.copyOf(hashIndexes, count);
    }

    /**
     * Returns the exclusive end, at most {@code limit}, of the block or dash-line comment that opens at {@code index} of
     * {@code token}, or {@code index} if none opens there. Every scanner of a token's content skips comments with this rule,
     * so a marker one of them finds is never hidden from another. Block comments nest, an unterminated one runs to
     * {@code limit}, and a dash comment stops before its line break.
     */
    private static int commentEndAt(final String token, final int index, final int limit) {
        if (index + 1 >= limit) {
            return index;
        }

        final char ch = token.charAt(index);

        if (ch == '/' && token.charAt(index + 1) == '*') {
            final int close = QueryUtil.nestedBlockCommentEnd(token, index + 2);
            return close < 0 ? limit : Math.min(limit, close + 2);
        }

        if (ch != '-' || token.charAt(index + 1) != '-') {
            return index;
        }

        int end = index + 2;

        while (end < limit && token.charAt(end) != '\n' && token.charAt(end) != '\r') {
            end++;
        }

        return end;
    }

    private static boolean isQuoteChar(final char ch) {
        return ch == '\'' || ch == '"' || ch == '`';
    }

    /**
     * The one quoted-region rule shared by every marker scanner that inspects the content of a subscript
     * token ({@code "ARRAY['it''s :x', :id]"}). Returns the index of the closing quote of the region opened
     * at {@code openIndex}, or {@code token.length()} if the region is never closed (the rest of the token
     * is then quoted). A doubled quote is always an escaped quote. Inside a single-quoted literal a backslash
     * additionally escapes the following character when {@code backslashEscapes} is {@code true} (MySQL /
     * PostgreSQL {@code E''} semantics: {@code 'it\'s'} and {@code 'a\\'} are single literals) and is an
     * ordinary character otherwise (standard-conforming strings: {@code 'a\'} is a complete literal); inside a
     * double- or backtick-quoted identifier only the doubled quote ever escapes. Callers resume scanning at the
     * returned index + 1.
     *
     * <p>A literal written with the PostgreSQL {@code E} prefix ({@code E'it\'s'}) is the exception: that
     * syntax exists only in PostgreSQL and always processes backslash escapes, whatever
     * {@code standard_conforming_strings} is set to, so {@code backslashEscapes} is forced for it and both
     * readings see the same literal.</p>
     *
     * <p>When scanning markers inside bracket literals, the two readings can disagree on where a
     * literal such as {@code 'a\''} ends. {@link #findUnambiguousUnquotedMarkerIndexes(String, int, char)}
     * evaluates a token under BOTH readings and commits to a marker position only when they agree; a token on
     * which they disagree is left verbatim ({@code ARRAY['a\'', :id]} binds nothing and is emitted unchanged),
     * so an unbound marker fails loudly at the driver instead of a literal being silently corrupted.</p>
     */
    private static int skipQuotedRegion(final String token, final int openIndex, final boolean backslashEscapes, final SqlParser.QuoteScanMemo quotes) {
        final char quote = token.charAt(openIndex);
        final boolean escapesWithBackslash = quote == '\'' && (backslashEscapes || SqlParser.isSqlEscapeStringPrefix(token, openIndex));
        return SqlParser.parameterQuotedRegionEnd(token, openIndex, escapesWithBackslash, quotes);
    }

    /**
     * Returns the indexes at or after {@code fromIndex} of every {@code marker} character that lies outside
     * single-, double- or backtick-quoted regions and outside block and dash-line comments of {@code token} under both
     * escape readings of {@link #skipQuotedRegion} (backslash + doubled quote, and doubled quote only), or
     * {@code null} when the two readings disagree on that set. Agreement means the marker positions do not
     * depend on which dialect the literal is read under ({@code 'it''s :x', :id} and {@code 'a\\', :id} both
     * yield the {@code ':'} of {@code :id}); disagreement ({@code 'a\'', :id}: one literal under the backslash
     * reading, a literal plus an unclosed one under the standard reading) makes the token ambiguous, and the
     * callers then treat it as verbatim SQL, binding and counting nothing inside it. This is by design and
     * fail-safe: a leftover marker fails loudly at the driver instead of a literal being silently corrupted.
     *
     * <p>A PostgreSQL escape string carries its reading in its syntax, so it never makes a token ambiguous:
     * {@link #skipQuotedRegion} always reads {@code E'...'} with backslash escapes and
     * {@code ARRAY[E'it\'s :literal', :id]} therefore binds {@code id} with the literal left intact.</p>
     */
    private static int[] findUnambiguousUnquotedMarkerIndexes(final String token, final int fromIndex, final char marker) {
        final int[] withBackslashEscapes = collectUnquotedMarkerIndexes(token, fromIndex, marker, true);
        // Only a backslash immediately preceding a single quote can change this scanner's
        // interpretation. Ordinary paths need no second scan or extra marker list.
        if (token.indexOf("\\'", fromIndex) < 0) {
            return withBackslashEscapes;
        }
        final int[] doubledQuoteOnly = collectUnquotedMarkerIndexes(token, fromIndex, marker, false);

        return Arrays.equals(withBackslashEscapes, doubledQuoteOnly) ? withBackslashEscapes : null;
    }

    private static int[] collectUnquotedMarkerIndexes(final String token, final int fromIndex, final char marker, final boolean backslashEscapes) {
        IntList indexes = null;
        int bracketDepth = 0;
        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(token);

        for (int index = fromIndex, len = token.length(); index < len; index++) {
            final char ch = token.charAt(index);

            if (ch == '$') {
                final int after = SqlParser.parameterDollarQuoteRunEnd(token, index, quotes);
                if (after > 0) {
                    index = after - 1;
                }
            } else if (isQuoteChar(ch)) {
                index = skipQuotedRegion(token, index, backslashEscapes, quotes);
            } else if (ch == '/' || ch == '-') { // never a marker itself
                index = Math.max(index, commentEndAt(token, index, len) - 1);
            } else if (ch == '#' && index + 1 < len && token.charAt(index + 1) == '{') {
                if (marker == '#') {
                    if (indexes == null) {
                        indexes = new IntList();
                    }
                    indexes.add(index);
                }
                // Skip the body of a complete "#{...}" marker so internal '.' / ':' / '[' (e.g. "#{a.[b]}#{c}"
                // or a kept blank "#{ }.[a :b]") cannot be misread as an outer bracketed identifier or marker.
                final int closing = findIbatisClosingBraceIndex(token, index + 2);
                if (closing < 0) {
                    break;
                }
                index = closing;
            } else if (ch == '[') {
                // Only a top-level bracket after '.', ':' or '::' opens a SQL Server bracket-quoted
                // identifier (".[col]", ":[col]", "::[col]"), whose apparent markers are literal text.
                if (bracketDepth == 0 && startsBracketQuotedIdentifierSuffix(token, index)) {
                    break;
                }
                bracketDepth++;
            } else if (ch == ']' && bracketDepth > 0) {
                bracketDepth--;
            } else if (ch == marker) {
                if (indexes == null) {
                    indexes = new IntList();
                }

                indexes.add(index);
            }
        }

        return indexes == null ? N.EMPTY_INT_ARRAY : indexes.toArray();
    }

    /**
     * Returns {@code true} if the token is a PostgreSQL-style subscript that may hold
     * parameters: an identifier glued to a bracket region ({@code "arr[?]"}, {@code "ARRAY[?, ?]"}) or a
     * standalone bracket region whose content starts with a named binding or a lone {@code '?'}
     * ({@code "[:id]"}, {@code "[?]"}, {@code "[?, ?]"}). All marker styles must be inspected in such
     * a region so mixing positional and named markers cannot bypass validation.
     * A bracket that sits inside a quoted literal or quoted identifier ({@code "'$.items[*] ? (...)'"},
     * {@code "N'a[?]'"}, {@code "\"col[?]\""}), one that follows a qualification dot ({@code "t.[what?]"}),
     * and a standalone bracket-quoted identifier that merely contains {@code '?'} ({@code "[what?]"},
     * {@code "[?foo]"}) do not qualify.
     *
     * @throws IllegalArgumentException if a standalone bracket token has {@code ':'} or {@code '?'} as its first
     *         non-whitespace content, followed by an unpaired UTF-16 surrogate
     */
    private static boolean isParameterSubscriptToken(final String token) {
        final int bracketIndex = token.indexOf('[');

        if (bracketIndex < 0 || isCommentOrSpaceToken(token) || SqlParser.startsWithDollarQuoteOpener(token) || firstQuoteIndex(token, bracketIndex) >= 0) {
            return false;
        }

        if (bracketIndex > 0) {
            return SqlParser.isGluedSubscript(token, bracketIndex);
        }

        if (isNamedParameterSubscript(token, bracketIndex)) {
            return true;
        }

        // Standalone "[...]": mirrors the "[:name" exception -- a positional subscript only when the first
        // non-blank character after '[' is a '?' that is not immediately followed by an identifier character.
        int index = bracketIndex + 1;

        while (index < token.length() && Character.isWhitespace(token.charAt(index))) {
            index++;
        }

        if (index >= token.length() || token.charAt(index) != '?') {
            return false;
        }

        final int afterMarkerIndex = index + 1;

        return afterMarkerIndex >= token.length() || !isNamedParameterIdentifierPart(namedParameterCodePointAt(token, afterMarkerIndex));
    }

    /**
     * Returns the indexes of the {@code '?'} characters from {@code fromIndex} that are outside single-, double-
     * or backtick-quoted regions and block or dash-line comments under both escape readings (see
     * {@link #findUnambiguousUnquotedMarkerIndexes(String, int, char)}), so a {@code '?'} inside a literal
     * in a subscript ({@code "ARRAY['a?', ?]"}, {@code "ARRAY['it''s ?', ?]"}, {@code "ARRAY[E'it\'s ?', ?]"})
     * is not mistaken for a placeholder. An ambiguous token ({@code "ARRAY['a\'?', ?]"}) yields no indexes at
     * all: none of its {@code '?'} characters is counted, and it contributes nothing to
     * {@link #positionalParameterOffsets()}.
     */
    private static int[] findUnquotedQuestionMarkIndexes(final String token, final int fromIndex) {
        final int[] indexes = findUnambiguousUnquotedMarkerIndexes(token, fromIndex, '?');

        return indexes == null ? N.EMPTY_INT_ARRAY : indexes;
    }

    /**
     * Returns {@code true} if the {@code '['} at {@code bracketIndex} opens a PostgreSQL-style
     * subscript whose content starts with a named binding: the named-parameter prefix {@code ':'}
     * immediately followed by a valid parameter-name start. Shapes such as {@code "[:]"},
     * {@code "[::int]"} or {@code "[column]"} do not qualify and remain bracket-quoted identifiers.
     *
     * @throws IllegalArgumentException if the first non-whitespace character after the bracket is a colon followed by
     *         an unpaired UTF-16 surrogate
     */
    private static boolean isNamedParameterSubscript(final String token, final int bracketIndex) {
        final int len = token.length();
        int index = bracketIndex + 1;

        // Mirror isParameterSubscriptToken: "[ :ids ]" binds exactly like "[ ? ]" does.
        while (index < len && Character.isWhitespace(token.charAt(index))) {
            index++;
        }

        return index + 1 < len && token.charAt(index) == _PREFIX_OF_NAMED_PARAMETER
                && SqlParser.isParameterIdentifierStart(namedParameterCodePointAt(token, index + 1));
    }

    /**
     * Returns the indexes of every {@code ':'} of {@code token} that lies outside single-, double- and
     * backtick-quoted regions and block or dash-line comments, so a marker inside a literal element of a
     * subscript ({@code "ARRAY[':x']"}) is not mistaken for a binding, or an empty array when the token holds
     * none or its quoting is ambiguous
     * between the two escape readings (see {@link #findUnambiguousUnquotedMarkerIndexes(String, int, char)}),
     * in which case the token is verbatim. Collected once for the whole token: which of these indexes really
     * starts a parameter is then decided per marker by {@link #isNamedParameterStart(String, int, int, boolean)},
     * because that depends on where the name of the previous one ended.
     *
     * <p>Restricting the result to a suffix is sound: every index it reports sits outside every quoted region
     * under both readings, so a scan that resumes at one of them starts from the same unquoted state and reads
     * the remaining text identically.</p>
     */
    private static int[] findUnquotedNamedParameterMarkerIndexes(final String token) {
        if (!mayHoldNamedParameterStart(token, 0)) {
            return N.EMPTY_INT_ARRAY;
        }

        final int[] indexes = findUnambiguousUnquotedMarkerIndexes(token, 0, _PREFIX_OF_NAMED_PARAMETER);

        return indexes == null ? N.EMPTY_INT_ARRAY : indexes;
    }

    /**
     * Returns {@code false} only if the range beginning at {@code fromIndex} has no possible first named
     * marker. The constructor accepts later markers only after a first one, so it can skip quote-aware
     * marker collection for tokens such as PostgreSQL casts ({@code a::text},
     * {@code ?::jsonb}). The test ignores quoting, so it only over-approximates. A surrogate next to a {@code ':'} is
     * always a candidate: the full check then reports a malformed one with the same exception as before.
     */
    private static boolean mayHoldNamedParameterStart(final String token, final int fromIndex) {
        final int len = token.length();

        for (int i = token.indexOf(_PREFIX_OF_NAMED_PARAMETER, fromIndex); i >= 0 && i + 1 < len; i = token.indexOf(_PREFIX_OF_NAMED_PARAMETER, i + 1)) {
            final char next = token.charAt(i + 1);

            if (Character.isSurrogate(next)) {
                return true;
            }

            if (!SqlParser.isParameterIdentifierStart(next)) {
                continue;
            }

            if (i == fromIndex) {
                return true;
            }

            final char previous = token.charAt(i - 1);

            if (Character.isSurrogate(previous) || isNamedParameterStartAfter(previous)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Returns {@code true} if the {@code ':'} at {@code index} of {@code token} starts a named parameter: a
     * valid parameter-name start follows it and it sits at a safe boundary, so a PostgreSQL cast
     * ({@code "::int"}), a qualified name and a {@code ':'} inside a name are not parameters.
     * {@code fromIndex} is where the scan resumed, that is the end of the previously extracted parameter, so
     * the second marker of {@code ":a:b"} is a parameter although a name character precedes it.
     *
     * @param token the token holding the prospective marker
     * @param index the index of the prospective marker's {@code ':'} in {@code token}
     * @param fromIndex the index where the scan resumed (the end of the previously extracted parameter, or {@code 0})
     * @param tokenFollowsClosedValue whether the token directly continues a previous token that ends with a closing
     *        quote, parenthesis or bracket (see {@link #followsClosedValueToken(List, int, IntList)}), which then
     *        rejects a marker at index 0 like one glued to such a character inside the token
     * @return {@code true} if the {@code ':'} at {@code index} starts a named parameter
     * @throws IllegalArgumentException if the character after the prospective colon or the preceding name-boundary
     *         character is an unpaired UTF-16 surrogate
     */
    private static boolean isNamedParameterStart(final String token, final int index, final int fromIndex, final boolean tokenFollowsClosedValue) {
        return index + 1 < token.length() && SqlParser.isParameterIdentifierStart(namedParameterCodePointAt(token, index + 1))
                && isNamedParameterStartBoundary(token, index, fromIndex, tokenFollowsClosedValue);
    }

    /**
     * Checks the character immediately before a prospective colon-style marker.
     *
     * <p>A colon glued to a closing quote, parenthesis or bracket is never a parameter position: it is the
     * key/value separator of a compact SQL Server 2022 / PostgreSQL 16 {@code JSON_OBJECT('key':value)}, or a
     * slice bound ({@code arr[f(x):n]}). The tokenizer ends a token at a closing quote, so in {@code 'k':col} the
     * {@code :col} starts a new token and the preceding character is checked through
     * {@code tokenFollowsClosedValue} instead.</p>
     *
     * @throws IllegalArgumentException if the marker is not at the scan boundary and its preceding character is an
     *         unpaired UTF-16 surrogate
     */
    private static boolean isNamedParameterStartBoundary(final String token, final int parameterStartIndex, final int fromIndex,
            final boolean tokenFollowsClosedValue) {
        if (parameterStartIndex == 0) {
            return !tokenFollowsClosedValue;
        }

        if (parameterStartIndex == fromIndex) {
            return true;
        }

        return isNamedParameterStartAfter(namedParameterCodePointBefore(token, parameterStartIndex));
    }

    /**
     * Marker parsing and child-query renaming must agree on the left boundary of a colon marker.
     * A colon after a closed value can separate a JSON key or slice bound from a column name.
     */
    static boolean isNamedParameterStartAfter(final int previousCodePoint) {
        return previousCodePoint != _PREFIX_OF_NAMED_PARAMETER && previousCodePoint != '.' && !isClosedValueEnd(previousCodePoint)
                && !isNamedParameterIdentifierPart(previousCodePoint);
    }

    /** Returns {@code true} for a character that closes a quoted value or a parenthesized/bracketed group. */
    private static boolean isClosedValueEnd(final int ch) {
        return ch == '\'' || ch == '"' || ch == '`' || ch == ')' || ch == ']' || ch == '$';
    }

    /**
     * Returns {@code true} if the token at {@code index} directly continues the previous token, with no whitespace
     * or comment between them, and that token ends with a closing quote, parenthesis or bracket. In the
     * tokenizer's output a gap is a token of its own; bracket-interior words carry no gap tokens, so their
     * {@code wordOffsets} decide adjacency instead.
     *
     * @param words the tokens or bracket-interior words
     * @param index the index of the token to check
     * @param wordOffsets the source offsets of bracket-interior {@code words}, or {@code null} for tokenizer output
     * @return {@code true} if the token at {@code index} is glued to a preceding closed value
     */
    private static boolean followsClosedValueToken(final List<String> words, final int index, final IntList wordOffsets) {
        if (index <= 0) {
            return false;
        }

        final String previous = words.get(index - 1);

        return !isCommentOrSpaceToken(previous) && isClosedValueEnd(previous.charAt(previous.length() - 1))
                && (wordOffsets == null || wordOffsets.get(index) == wordOffsets.get(index - 1) + previous.length());
    }

    private static int nextNonCommentWord(final List<String> words, final int fromIndex) {
        for (int i = fromIndex, size = words.size(); i < size; i++) {
            if (!isCommentOrSpaceToken(words.get(i))) {
                return i;
            }
        }

        return -1;
    }

    private static int previousNonCommentWord(final List<String> words, final int fromIndex) {
        for (int i = fromIndex; i >= 0; i--) {
            if (!isCommentOrSpaceToken(words.get(i))) {
                return i;
            }
        }

        return -1;
    }

    /**
     * Finds positional markers in a bracket token, excluding JSON operators and other multi-character SQL
     * operators. Both escape readings must agree on the unquoted marker positions and on their classification;
     * otherwise the token remains verbatim, like the other subscript marker scanners.
     *
     * <p>Lexical words and their source offsets are collected in a forward pass, then adjacent operands are
     * inspected once. No marker rescans a prefix or suffix of the expression, so compact sums such as
     * {@code ARRAY[?+?+...]} take linear time as well as comma-separated arrays. The preliminary marker
     * agreement check and the two classification readings are needed only when backslashes can change
     * quote boundaries. Plain comma-separated bindings need neither tokenization nor operand checks.</p>
     *
     * @throws IllegalArgumentException if operand classification encounters an unpaired UTF-16 surrogate immediately
     *         after or before a prospective colon-style marker
     */
    private static int[] findSubscriptPositionalParameterIndexes(final String token, final int fromIndex, final boolean mayHoldIbatis,
            final QuestionMarkClassifier outerClassifier) {
        final int[] commaSeparated = commaSeparatedSubscriptBindings(token, fromIndex);
        if (commaSeparated != null) {
            return commaSeparated;
        }
        // The lexer itself skips quotes, comments and complete MyBatis bindings. If backslashes
        // cannot change any quote boundary, one classification also replaces the agreement probe.
        if (token.indexOf("\\'", fromIndex) < 0) {
            return collectSubscriptPositionalParameterIndexes(token, fromIndex, true, mayHoldIbatis, outerClassifier);
        }

        if (findUnquotedQuestionMarkIndexes(token, fromIndex).length == 0) {
            return N.EMPTY_INT_ARRAY;
        }

        final int[] withBackslashEscapes = collectSubscriptPositionalParameterIndexes(token, fromIndex, true, mayHoldIbatis, outerClassifier);
        final int[] doubledQuoteOnly = collectSubscriptPositionalParameterIndexes(token, fromIndex, false, mayHoldIbatis, outerClassifier);

        return Arrays.equals(withBackslashEscapes, doubledQuoteOnly) ? withBackslashEscapes : N.EMPTY_INT_ARRAY;
    }

    /**
     * A subscript containing only comma-separated '?' values has no operator or quoting ambiguity.
     * Stop at the first other character and let the shared classifier handle the entire expression.
     * In particular, never treat adjacent '??', nested groups or a trailing comma as this simple form.
     */
    private static int[] commaSeparatedSubscriptBindings(final String token, final int fromIndex) {
        int count = 0;
        boolean expectsValue = true;
        for (int index = fromIndex, len = token.length(); index < len; index++) {
            final char ch = token.charAt(index);
            if (expectsValue && ch == '?') {
                count++;
                expectsValue = false;
            } else if (!expectsValue && ch == ',') {
                expectsValue = true;
            } else if (!expectsValue && ch == ']' && index == len - 1) {
                // Validate before allocating: the successful scan gives an exact capacity and
                // proves that every '?' in the bracket interior is a binding.
                final int[] offsets = new int[count];
                for (int cursor = fromIndex, marker = 0; cursor < index; cursor++) {
                    if (token.charAt(cursor) == '?') {
                        offsets[marker++] = cursor;
                    }
                }
                return offsets;
            } else if (!Character.isWhitespace(ch)) {
                return null;
            }
        }
        return null;
    }

    /**
     * Scans a bracket interior using SqlParser's default separators and this class's shared quote rules.
     * SqlParser itself keeps brackets opaque and uses a single escape reading, so invoking its next-token
     * methods would neither expose these operands nor preserve the subscript ambiguity contract.
     *
     * @throws IllegalArgumentException if operand classification encounters an unpaired UTF-16 surrogate immediately
     *         after or before a prospective colon-style marker
     */
    private static int[] collectSubscriptPositionalParameterIndexes(final String token, final int fromIndex, final boolean backslashEscapes,
            final boolean mayHoldIbatis, final QuestionMarkClassifier outerClassifier) {
        final List<String> words = new ArrayList<>();
        final IntList wordOffsets = new IntList();
        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(token);
        final int length = token.length();

        // Start with the opening bracket itself, so the first interior word is read after "[" (operand position,
        // as in ARRAY[values ? 'k']) rather than with no predecessor, and the closing "]" has a group to close.
        if (fromIndex > 0 && token.charAt(fromIndex - 1) == '[') {
            words.add("[");
            wordOffsets.add(fromIndex - 1);
        }

        for (int index = fromIndex; index < length;) {
            final char ch = token.charAt(index);

            if (Character.isWhitespace(ch)) {
                index++;
                continue;
            }

            final int commentEnd = commentEndAt(token, index, length);

            if (commentEnd > index) {
                index = commentEnd;
                continue;
            }

            final int start = index;

            final int dollarEnd = ch == '$' ? SqlParser.parameterDollarQuoteRunEnd(token, index, quotes) : 0;
            if (dollarEnd > 0) {
                index = dollarEnd;
            } else if (isQuoteChar(ch)) {
                index = Math.min(length, skipQuotedRegion(token, index, backslashEscapes, quotes) + 1);
            } else if (ch == '#' && index + 1 < length && token.charAt(index + 1) == '{') {
                // MyBatis options may contain commas and spaces; the complete binding is one operand.
                // A brace inside quoted metadata or a comment cannot end that operand: leaving the closing quote
                // behind would turn the following SQL (including positional bindings) into a quoted region.
                final int end = findIbatisClosingBraceIndex(token, index + 2);
                index = end < 0 ? length : end + 1;
            } else if (ch == '[' || ch == ']') {
                index++;
            } else {
                final int separatorLength = SqlParser.defaultSeparatorLength(token, index);

                if (separatorLength > 0) {
                    index += separatorLength;
                } else {
                    do {
                        index++;
                    } while (index < length && !Character.isWhitespace(token.charAt(index)) && !isQuoteChar(token.charAt(index)) && token.charAt(index) != '['
                            && token.charAt(index) != ']' && !(token.charAt(index) == '$' && SqlParser.parameterDollarQuoteEnd(token, index, quotes) > 0)
                            && SqlParser.defaultSeparatorLength(token, index) == 0);
                }
            }

            words.add(SqlParser.tokenText(token, start, index));
            wordOffsets.add(start);
        }

        final int[] indexes = new QuestionMarkClassifier(words, wordOffsets, null, mayHoldIbatis, outerClassifier).classify();

        for (int i = 0; i < indexes.length; i++) {
            indexes[i] = wordOffsets.get(indexes[i]);
        }

        return indexes;
    }

    /**
     * Classifies ordinary tokens and bracket-interior words with one forward operand state. A compact
     * {@code ?||} ends in an operator even when its first character is a binding; inspecting only its
     * spelling as the previous token loses the middle binding in {@code ?||?||?}.
     *
     * <p>Lookahead follows operand grouping and consecutive cast suffixes. Matching parentheses for explicitly typed
     * geometric operands and cast modifiers are indexed lazily, once, instead of searching a suffix for each marker. JSON
     * constructor scopes use an amortized constant-time stack. Scanning is linear in the SQL length and
     * auxiliary storage is linear in the token count; the ordinary no-question-mark path never creates this classifier.</p>
     */
    private static final class QuestionMarkClassifier {
        private final List<String> words;
        private final IntList wordOffsets;
        private int[] closingParentheses;
        private int[] closingBrackets;

        /** Memoized {@link #containsNamedMarker()} result; {@code null} until first asked. */
        private Boolean namedMarkerPresent;
        /** Context-dependent bracket roles, or {@code null} for self-contained tokens. */
        private final byte[] bracketKinds;

        /** Whether the text may hold a MyBatis opener at all; {@code false} skips the per-token split-binding probe. */
        private final boolean mayHoldIbatis;
        /** Subscripts consult the statement's cached marker lookup only if a question mark is ambiguous. */
        private final QuestionMarkClassifier outerClassifier;

        private QuestionMarkClassifier(final List<String> words, final IntList wordOffsets, final byte[] bracketKinds, final boolean mayHoldIbatis,
                final QuestionMarkClassifier outerClassifier) {
            this.mayHoldIbatis = mayHoldIbatis;
            this.words = words;
            this.wordOffsets = wordOffsets;
            this.bracketKinds = bracketKinds;
            this.outerClassifier = outerClassifier;
        }

        /**
         * Returns the token at {@code index} (empty for {@code -1}), rejoining a Unicode-escape string literal
         * {@code U&'...'} or a subscript-interior prefixed string literal ({@code E'...'}, {@code N'...'}, {@code _utf8mb4'...'})
         * split at the opening quote.
         */
        private String operandWordAt(final int index) {
            if (index < 0) {
                return Strings.EMPTY;
            }

            final String word = words.get(index);

            // Inside a subscript (wordOffsets != null), whitespace is omitted from words, so check offsets
            // to avoid misreading a spaced expression "u & 'k'" as a PostgreSQL Unicode-escape string U&'k'.
            if (equalsAsciiIgnoreCase(word, "U") && index + 2 < words.size() && words.get(index + 1).equals("&") && words.get(index + 2).startsWith("'")
                    && (wordOffsets == null
                            || wordOffsets.get(index + 1) == wordOffsets.get(index) + 1 && wordOffsets.get(index + 2) == wordOffsets.get(index + 1) + 1)) {
                return word + '&' + words.get(index + 2);
            }

            if (wordOffsets != null && index + 1 < words.size() && words.get(index + 1).startsWith("'")
                    && wordOffsets.get(index + 1) == wordOffsets.get(index) + word.length() && isStringLiteralToken(word + "'")) {
                return word + words.get(index + 1);
            }

            return word;
        }

        /**
         * Returns {@code true} if the statement contains a named ({@code :name}) or MyBatis ({@code #{...}}) marker
         * anywhere, including inside a subscript ({@code keys[:idx]}); detected with the same token scanners the
         * constructor converts markers with. A statement cannot mix those with positional {@code ?} bindings, so where
         * a {@code ?} could be either a binding or a JSON operator, their presence settles it as the operator.
         * Computed once, only for such an ambiguous {@code ?}.
         *
         * @throws IllegalArgumentException if a prospective colon-style marker is followed or preceded by an unpaired UTF-16
         *         surrogate, or a standalone bracket token's first non-whitespace {@code ':'} or {@code '?'} is followed by one
         */
        private boolean containsNamedMarker() {
            if (namedMarkerPresent == null) {
                boolean found = outerClassifier != null && outerClassifier.containsNamedMarker();

                for (int i = 0, size = words.size(); i < size && !found; i++) {
                    final byte kind = bracketKinds == null ? 0 : bracketKinds[i];
                    found = kind != QUALIFIED_BRACKET
                            && containsNamedOrIbatisMarker(words, i, kind == CHAINED_SUBSCRIPT, followsClosedValueToken(words, i, wordOffsets));
                }

                namedMarkerPresent = found;
            }

            return namedMarkerPresent;
        }

        /**
         * Classifies positional markers while tracking SQL operand and constructor context.
         *
         * @throws IllegalArgumentException if a prospective colon-style operand marker, or the first non-whitespace
         *         {@code ':'} or {@code '?'} in a standalone bracket group, is followed by an unpaired UTF-16 surrogate, or
         *         a prospective colon-style marker is preceded by one
         */
        private int[] classify() {
            int firstIndex = -1;
            IntList indexes = null;
            boolean previousIsOperand = false;
            boolean previousOperandUnknown = false;
            String previousWord = Strings.EMPTY;
            // Only the contextual keyword check (AS OF TIMESTAMP ?, FIRST ? SKIP ?) needs the word before previousWord.
            String wordBeforePrevious = Strings.EMPTY;
            // The ')' closing PostgreSQL's "DISTINCT ON (...)" ends a clause group rather than an operand: the word after
            // it starts the select list ("SELECT DISTINCT ON (id) xor ? 'k'"). Tracked for previousWord/wordBeforePrevious.
            boolean previousClosesDistinctOn = false;
            boolean beforePreviousClosesDistinctOn = false;
            // A TOP or FIRST row limit is a select prefix only right after SELECT, SELECT DISTINCT or SELECT ALL; elsewhere
            // the word can name a function or column ("WHERE top(doc) ? 'k'"). previousIsSelectHead: previousWord is SELECT
            // or the DISTINCT/ALL right after it. TOP, FIRST or SKIP can introduce a count here.
            // previousEndsRowLimit: previousWord ends the row limit (the count of "TOP 10", the ')' of "TOP (10)", or a PERCENT
            // or WITH TIES after either), so a bare "?" after it is the first select item; previousIsRowLimitWith: previousWord
            // is the WITH of such a WITH TIES. rowLimitGroupDepth tracks parenthesized counts.
            boolean previousIsSelectHead = false;
            boolean previousIsRowLimitKeyword = false;
            boolean previousEndsRowLimit = false;
            boolean previousIsRowLimitWith = false;
            int rowLimitGroupDepth = 0;
            IntList enclosingRowLimitGroupDepths = null;
            int distinctOnDepth = 0; // depth of the innermost DISTINCT ON group, 0 if none
            IntList enclosingDistinctOnDepths = null;
            int depth = 0;
            int[] jsonDepths = null;
            // Parallel to jsonDepths: whether the constructor is JSON_OBJECT/JSON_OBJECTAGG, whose entries may open with KEY.
            boolean[] jsonObjectScopes = null;
            int jsonDepthCount = 0;
            // The next SQL word after the last bare '#' line looked at, and whether it starts a row limit. A run of such
            // lines shares one look-ahead, so it stays linear.
            int wordAfterHashLine = 0;
            boolean rowLimitAfterHashLine = false;

            for (int i = 0, size = words.size(); i < size; i++) {
                final String word = words.get(i);

                if (isCommentOrSpaceToken(word)) {
                    final boolean bareHashLine = word.charAt(0) == '#' && isBareHashLine(word);

                    if (bareHashLine && wordAfterHashLine <= i) {
                        final int next = nextNonCommentWord(words, i + 1);
                        rowLimitAfterHashLine = startsRowLimitClause(next);
                        wordAfterHashLine = next < 0 ? size : next;
                    }

                    // In "flags #\n ? result" or "SELECT 1 #\n values ? 'k'", the line ends immediately after
                    // PostgreSQL's XOR: advance previousWord to "#" and clear prefix flags so contextual keywords
                    // on the next line see "#" as their predecessor rather than the token before '#'.
                    // Before a row limit it is an empty MySQL comment line instead ("FROM t\n#\nLIMIT ? FOR SHARE"), and
                    // the word before it stays the predecessor, or LIMIT would name a column and '?' be its operator.
                    if (bareHashLine && !rowLimitAfterHashLine) {
                        wordBeforePrevious = previousWord;
                        previousWord = "#";
                        beforePreviousClosesDistinctOn = previousClosesDistinctOn;
                        previousClosesDistinctOn = false;
                        previousIsRowLimitKeyword = false;
                        previousEndsRowLimit = false;
                        previousIsRowLimitWith = false;
                        previousIsSelectHead = false;
                        previousIsOperand = false;
                        previousOperandUnknown = false;
                    }
                    continue;
                }

                final int bindingEnd = mayHoldIbatis ? splitIbatisBindingEnd(i) : i;

                if (bindingEnd > i) {
                    // The outer tokenizer can split MyBatis options at spaces/operators. Their contents
                    // are metadata, so parentheses or question marks there cannot change SQL operand state,
                    // but any SQL suffix glued after '}' (e.g. "}:" or "}.") governs the next token.
                    final String closingWord = words.get(bindingEnd);
                    final boolean endsRowLimit = previousIsRowLimitKeyword && closingWord.endsWith("}");
                    i = bindingEnd;
                    previousIsOperand = !endsRowLimit && !(closingWord.endsWith(":") || closingWord.endsWith("."));
                    previousOperandUnknown = false;
                    wordBeforePrevious = previousWord;
                    previousWord = closingWord;
                    beforePreviousClosesDistinctOn = previousClosesDistinctOn;
                    previousClosesDistinctOn = false;
                    previousIsRowLimitKeyword = false;
                    previousEndsRowLimit = endsRowLimit;
                    previousIsRowLimitWith = false;
                    previousIsSelectHead = false;
                    continue;
                }

                boolean closesDistinctOn = false;
                boolean closesRowLimitGroup = false;

                if (word.equals("(") || word.equals("[")) {
                    depth++;

                    // Firebird FIRST/SKIP and SQL Server TOP accept parenthesized scalar subqueries that may
                    // themselves contain a parenthesized row-limit clause (e.g. TOP ((SELECT TOP (5) ? x FROM t))).
                    if (word.equals("(") && previousIsRowLimitKeyword && isRowLimitGroup(i)) {
                        if (rowLimitGroupDepth > 0) {
                            if (enclosingRowLimitGroupDepths == null) {
                                enclosingRowLimitGroupDepths = new IntList(2);
                            }

                            enclosingRowLimitGroupDepths.add(rowLimitGroupDepth);
                        }

                        rowLimitGroupDepth = depth;
                    }

                    if (word.equals("(") && equalsAsciiIgnoreCase(previousWord, "ON") && equalsAsciiIgnoreCase(wordBeforePrevious, "DISTINCT")) {
                        // A subquery inside a DISTINCT ON expression can have its own DISTINCT ON clause.
                        if (distinctOnDepth > 0) {
                            if (enclosingDistinctOnDepths == null) {
                                enclosingDistinctOnDepths = new IntList(2);
                            }

                            enclosingDistinctOnDepths.add(distinctOnDepth);
                        }

                        distinctOnDepth = depth;
                    }

                    if (word.equals("(") && isSqlJsonConstructor(previousWord)) {
                        if (jsonDepths == null) {
                            jsonDepths = new int[4];
                            jsonObjectScopes = new boolean[4];
                        } else if (jsonDepthCount == jsonDepths.length) {
                            jsonDepths = Arrays.copyOf(jsonDepths, jsonDepthCount * 2);
                            jsonObjectScopes = Arrays.copyOf(jsonObjectScopes, jsonDepthCount * 2);
                        }

                        // A negative depth marks JSON_ARRAY's query form. FORMAT JSON in its SELECT
                        // list can be an operand and alias, while a nested constructor gets a new scope.
                        final boolean query = equalsAsciiIgnoreCase(previousWord, "JSON_ARRAY") && startsJsonArrayQuery(i);
                        jsonObjectScopes[jsonDepthCount] = equalsAsciiIgnoreCase(previousWord, "JSON_OBJECT")
                                || equalsAsciiIgnoreCase(previousWord, "JSON_OBJECTAGG");
                        jsonDepths[jsonDepthCount++] = query ? -depth : depth;
                    }
                } else if (word.equals(")") || word.equals("]")) {
                    if (jsonDepthCount > 0 && Math.abs(jsonDepths[jsonDepthCount - 1]) == depth && word.equals(")")) {
                        jsonDepthCount--;
                    }

                    if (distinctOnDepth > 0 && distinctOnDepth == depth && word.equals(")")) {
                        closesDistinctOn = true;
                        distinctOnDepth = enclosingDistinctOnDepths == null || enclosingDistinctOnDepths.isEmpty() ? 0 : enclosingDistinctOnDepths.removeLast();
                    }

                    if (rowLimitGroupDepth > 0 && rowLimitGroupDepth == depth && word.equals(")")) {
                        closesRowLimitGroup = true;
                        rowLimitGroupDepth = enclosingRowLimitGroupDepths == null || enclosingRowLimitGroupDepths.isEmpty() ? 0
                                : enclosingRowLimitGroupDepths.removeLast();
                    }

                    depth = Math.max(0, depth - 1);
                }

                final boolean bareMarker = word.equals(SK.QUESTION_MARK);
                final boolean compactMarker = isCompactQuestionMarkOperator(word);

                // pgJDBC escapes an operator question mark as ??. The first token can end in @? and
                // the second can include a suffix (?|), so consume the pair and expect an operand.
                // Ordinary tokens retain gaps; bracket words omit them and must use their source offsets
                // to keep ? ? and ?/* comment */? distinct from an adjacent escape. No rescan is needed.
                if ((bareMarker || word.equals("@?")) && i + 1 < size && words.get(i + 1).startsWith(SK.QUESTION_MARK)
                        && (wordOffsets == null || wordOffsets.get(i + 1) == wordOffsets.get(i) + word.length())) {
                    wordBeforePrevious = previousWord;
                    previousWord = words.get(++i);
                    beforePreviousClosesDistinctOn = previousClosesDistinctOn;
                    previousClosesDistinctOn = false;
                    previousIsRowLimitKeyword = false;
                    previousEndsRowLimit = false;
                    previousIsRowLimitWith = false;
                    previousIsSelectHead = false;
                    previousIsOperand = false;
                    previousOperandUnknown = false;
                    continue;
                }

                if (bareMarker || compactMarker) {
                    // Only a question-mark token needs its predecessor's operand classification.
                    // Defer the keyword checks across ordinary SQL words, and reject complete
                    // separators first (e.g. '=' before a binding). Explicit binding/escape state
                    // above remains authoritative; comments and whitespace never replace it.
                    final int next = nextNonCommentWord(words, i + 1);

                    if (previousOperandUnknown) {
                        final boolean jsonObjectScope = jsonDepthCount > 0 && jsonDepths[jsonDepthCount - 1] == depth && jsonObjectScopes[jsonDepthCount - 1];
                        // XOR is not reserved in PostgreSQL, so "xor" may name a column: isContextualPlaceholderKeyword decides it.
                        // A word right after DISTINCT ON (...) starts the select list, as if no word preceded it (or, for the
                        // VALUES column test in leadsMarkerAsKeyword, as if SELECT did: "DISTINCT ON (id) values ? 'k'").
                        // Likewise a JSON entry's KEY or VALUE keyword introduces an operand rather than being one, so XOR right
                        // after it names a column: "'k' VALUE xor ? 'key'".
                        final boolean startsOperand = beforePreviousClosesDistinctOn
                                || (jsonObjectScope && equalsAsciiIgnoreCase(previousWord, "XOR") && followsJsonEntryKeyword(wordBeforePrevious, i, i));
                        // A row limit starts the select list, including compact bindings like "?-1".
                        // A parenthesized count can also be a function call returning a JSON operand.
                        previousIsOperand = !previousClosesDistinctOn && !(previousWord.equals(")") && followsExplicitOperator(i))
                                && (!previousEndsRowLimit || previousWord.equals(")") && followsRowLimitFunction(word, next))
                                && (previousWord.equals(")") || previousWord.equals("]")
                                        || SqlParser.defaultSeparatorLength(previousWord, 0) != previousWord.length())
                                && (canPrecedeJsonQuestionOperator(previousWord) || equalsAsciiIgnoreCase(previousWord, "XOR")
                                        || isClauseNamedColumn(previousWord, word, next) && (startsOperand || wordBeforePrevious.equals("(")
                                                || introducesColumnOperand(wordBeforePrevious, i, jsonObjectScope)))
                                && !isContextualPlaceholderKeyword(startsOperand ? Strings.EMPTY : wordBeforePrevious, previousWord, word, operandWordAt(next),
                                        this)
                                && !leadsMarkerAsKeyword(beforePreviousClosesDistinctOn ? "SELECT" : wordBeforePrevious, previousWord, word, i, next,
                                        jsonObjectScope);
                        previousOperandUnknown = false;
                    }
                    final boolean jsonClause = jsonDepthCount > 0 && jsonDepths[jsonDepthCount - 1] == depth && startsSqlJsonClause(next);
                    final boolean binaryOperator = previousIsOperand && next >= 0 && !jsonClause && canFollowJsonQuestionOperatorInternal(words.get(next))
                            && !startsLikeEscapeClause(next, wordBeforePrevious) && !startsJoinKeyword(next)
                            // Only a MySQL charset introducer ("_utf8mb4 ? REGEXP 'x'") makes a bare '?' a complete MySQL operand;
                            // after any other operand ("doc ? div x", alias x) the word names a PostgreSQL column, even when the
                            // operand starts with '_' ("_doc ? div hits"): only MySQL's own charset names count as introducers.
                            // A qualifier can end a separate token ("t. _utf8mb4" or "t . _utf8mb4") across whitespace or comments.
                            && !(bareMarker && isMySqlCharsetIntroducer(previousWord) && !isQualificationDotToken(wordBeforePrevious)
                                    && startsMySqlKeywordOperator(next));
                    final boolean unaryOperator = !previousIsOperand && (word.equals("?-") || word.equals("?|")) && isExplicitGeometricOperand(next);
                    // PostgreSQL's OPERATOR(schema.?) names the operator itself. Its ')' closes
                    // the name, so the next '?' can start an operand even before an implicit alias.
                    final boolean explicitOperator = next >= 0 && words.get(next).equals(")")
                            && (previousWord.equals("(") && equalsAsciiIgnoreCase(wordBeforePrevious, "OPERATOR") || isQualificationDotToken(previousWord))
                            && isExplicitOperatorSymbol(i);
                    final boolean placeholder = !binaryOperator && !unaryOperator && !explicitOperator;

                    if (placeholder) {
                        if (firstIndex < 0) {
                            firstIndex = i;
                        } else {
                            if (indexes == null) {
                                indexes = new IntList();
                                indexes.add(firstIndex);
                            }
                            indexes.add(i);
                        }
                    }

                    // A bare binding finishes an operand except when it supplies the row count.
                    // In FIRST ? SKIP ? ? x, the final '?' starts a fresh select item.
                    previousIsOperand = bareMarker && placeholder && !previousIsRowLimitKeyword;
                } else {
                    previousOperandUnknown = true;
                }

                // A unary NOT after DISTINCT ON (...) still introduces the first operand.
                // In "DISTINCT ON (id) NOT glob ? 'key'" the ')' cannot be GLOB's left operand.
                beforePreviousClosesDistinctOn = previousClosesDistinctOn || beforePreviousClosesDistinctOn && equalsAsciiIgnoreCase(previousWord, "NOT");
                wordBeforePrevious = previousWord;
                previousWord = word;
                previousClosesDistinctOn = closesDistinctOn;
                final boolean endsRowLimit = closesRowLimitGroup || previousIsRowLimitKeyword && (isRowLimitNumber(word) || isRowLimitMarker(word))
                        || previousEndsRowLimit && equalsAsciiIgnoreCase(word, "PERCENT") || previousIsRowLimitWith && equalsAsciiIgnoreCase(word, "TIES");
                previousIsRowLimitWith = previousEndsRowLimit && equalsAsciiIgnoreCase(word, "WITH");
                // FIRST n SKIP m and SKIP m FIRST n both end just before the first projection.
                previousIsRowLimitKeyword = previousIsSelectHead && equalsAsciiIgnoreCase(word, "TOP")
                        || (previousIsSelectHead || previousEndsRowLimit) && (equalsAsciiIgnoreCase(word, "FIRST") || equalsAsciiIgnoreCase(word, "SKIP"));
                previousEndsRowLimit = endsRowLimit;
                previousIsSelectHead = equalsAsciiIgnoreCase(word, "SELECT")
                        || previousIsSelectHead && (equalsAsciiIgnoreCase(word, "DISTINCT") || equalsAsciiIgnoreCase(word, "ALL"));
            }

            return firstIndex < 0 ? N.EMPTY_INT_ARRAY : indexes == null ? new int[] { firstIndex } : indexes.toArray();
        }

        // These words still introduce clauses after a completed query. Only allow the
        // column reading where an operand is expected, as in WHERE (offset ? 'rows').
        private boolean isClauseNamedColumn(final String word, final String marker, final int next) {
            if (equalsAsciiIgnoreCase(word, "MINUS")) {
                return true;
            }
            final boolean offset = equalsAsciiIgnoreCase(word, "OFFSET");
            if (next < 0 || !offset && !equalsAsciiIgnoreCase(word, "LIMIT")) {
                return false;
            }
            if (!marker.equals(SK.QUESTION_MARK)) {
                // A compact count expression such as LIMIT ?-1 still contains a binding.
                return marker.equals("?|") || marker.equals("?&");
            }
            final String key = words.get(next);
            return !offset || !(equalsAsciiIgnoreCase(key, "ROW") || equalsAsciiIgnoreCase(key, "ROWS"));
        }

        /**
         * Whether the word at {@code index} is a {@code LIMIT} or {@code OFFSET} whose count is a bare {@code ?} binding.
         * A string or binding after the {@code ?} is a JSON key, which no row limit takes, so {@code offset ? 'k'} still
         * tests a column.
         */
        private boolean startsRowLimitClause(final int index) {
            if (index < 0 || !(equalsAsciiIgnoreCase(words.get(index), "LIMIT") || equalsAsciiIgnoreCase(words.get(index), "OFFSET"))) {
                return false;
            }

            final int count = nextNonCommentWord(words, index + 1);

            if (count < 0 || !words.get(count).equals(SK.QUESTION_MARK)) {
                return false;
            }

            final String key = operandWordAt(nextNonCommentWord(words, count + 1));

            return !(isStringLiteralToken(key) || SqlParser.startsWithDollarQuoteOpener(key) || isRowLimitMarker(key));
        }

        private static boolean isBareHashLine(final String word) {
            for (int i = 1; i < word.length(); i++) {
                if (!SqlParser.isTokenWhitespace(word.charAt(i))) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Recognizes a numeric TOP expression, including parameters, decimal percentages and nested
         * arithmetic. A column reference as in {@code SELECT top(doc) ? 'k'} instead indicates a function.
         */
        private boolean isRowLimitGroup(final int open) {
            int depth = 1;
            boolean hasValue = false;
            for (int i = open + 1; i < words.size(); i++) {
                final String token = words.get(i);
                if (isCommentOrSpaceToken(token)) {
                    continue;
                }
                if (depth == 1 && !hasValue && equalsAsciiIgnoreCase(token, "SELECT")) {
                    // Some dialects use the count parentheses themselves to delimit the subquery.
                    return closingParenthesis(open) > i;
                }
                if (token.equals("(")) {
                    final int first = nextNonCommentWord(words, i + 1);
                    if (first >= 0 && equalsAsciiIgnoreCase(words.get(first), "SELECT")) {
                        // A scalar subquery can supply the count. Its columns belong to that subquery.
                        i = closingParenthesis(i);
                        if (i == 0) {
                            return false;
                        }
                        hasValue = true;
                    } else {
                        depth++;
                    }
                } else if (token.equals(")")) {
                    if (--depth == 0) {
                        return hasValue;
                    }
                } else if ((token.equals("@") || token.equals("@@")) && i + 1 < words.size() && !isCommentOrSpaceToken(words.get(i + 1))) {
                    i++;
                    hasValue = true;
                } else if (token.startsWith("#{") && mayHoldIbatis) {
                    i = splitIbatisBindingEnd(i);
                    hasValue = true;
                } else if (token.startsWith("@") || isRowLimitMarker(token) || isRowLimitNumber(token) || isCompactQuestionMarkOperator(token)) {
                    hasValue = true;
                } else if (token.length() != 1 || "+-*/%&|^~".indexOf(token.charAt(0)) < 0) {
                    // CAST(? AS int), CEILING(...) and similar scalar calls can also supply a count.
                    final int args = nextNonCommentWord(words, i + 1);
                    if (args < 0 || !words.get(args).equals("(")) {
                        return false;
                    }
                    i = closingParenthesis(args);
                    if (i == 0) {
                        return false;
                    }
                    hasValue = true;
                }
            }
            return false;
        }

        private static boolean isRowLimitNumber(final String token) {
            final int first = token.startsWith(".") ? 1 : 0;
            return first < token.length() && token.charAt(first) >= '0' && token.charAt(first) <= '9'
                    && SqlParser.numericLiteralEnd(token, 0, false) == token.length();
        }

        // A quoted key, a second binding or a key-producing function cannot be an ordinary
        // unquoted select-item alias. Keep the JSON operator in "top(:n) ? :key" and "top(?) ? 'k'".
        private boolean followsRowLimitFunction(final String marker, final int next) {
            if (next < 0) {
                return false;
            }
            final String rhs = operandWordAt(next);
            if (marker.equals("?|") || marker.equals("?&")) {
                return !isRowLimitNumber(rhs);
            }
            if (!marker.equals(SK.QUESTION_MARK)) {
                return false;
            }
            if (isStringLiteralToken(rhs) || SqlParser.startsWithDollarQuoteOpener(rhs) || isRowLimitMarker(rhs)
                    || (mayHoldIbatis && splitIbatisBindingEnd(next) > next) || rhs.equals("(")
                    || rhs.indexOf('.') > 0 && !rhs.startsWith("\"") && !rhs.startsWith("[") && !rhs.startsWith("`")) {
                return true;
            }
            final int after = nextNonCommentWord(words, next + 1);
            return after >= 0 && (words.get(after).equals("(") || words.get(after).startsWith("."));
        }

        /** Whether a token is a positional, named or complete MyBatis marker in a TOP expression or JSON operand. */
        private static boolean isRowLimitMarker(final String count) {
            return count.equals(SK.QUESTION_MARK)
                    || count.length() >= 2 && count.charAt(0) == _PREFIX_OF_NAMED_PARAMETER && count.charAt(1) != _PREFIX_OF_NAMED_PARAMETER
                    || count.startsWith(LEFT_OF_IBATIS_NAMED_PARAMETER) && count.endsWith("}");
        }

        /**
         * Whether the word at {@code index} is {@code LEFT} or {@code RIGHT} not followed by {@code '('}: a join word
         * ({@code LEFT JOIN}, {@code RIGHT OUTER JOIN}, {@code LEFT SEMI JOIN}), never the right operand of a {@code ?}
         * operator. Both words are reserved in PostgreSQL, MySQL and SQL Server, so outside a function call
         * ({@code doc ? left(name, 2)}) neither can name a column or start a value.
         */
        private boolean startsJoinKeyword(final int index) {
            final String word = words.get(index);

            if (!(equalsAsciiIgnoreCase(word, "LEFT") || equalsAsciiIgnoreCase(word, "RIGHT"))) {
                return false;
            }

            final int next = nextNonCommentWord(words, index + 1);

            return next < 0 || !words.get(next).equals("(");
        }

        /** Whether {@code word} is an unsigned integer, as the dimension in the array type {@code int[3]}. */
        private static boolean isUnsignedIntegerWord(final String word) {
            if (word.isEmpty()) {
                return false;
            }

            for (int k = 0, len = word.length(); k < len; k++) {
                final char ch = word.charAt(k);

                if (ch < '0' || ch > '9') {
                    return false;
                }
            }

            return true;
        }

        /**
         * Whether the word at {@code index} is a MySQL keyword operator, so a {@code ?} before it (after a charset
         * introducer, see {@link #isMySqlCharsetIntroducer}) closes a left operand ({@code name = _utf8mb4 ? REGEXP 'x'}):
         * {@code REGEXP}, {@code RLIKE}, {@code DIV} (reserved in MySQL, the only dialect with {@code _charset}
         * introducers) or {@code MOD} followed by a right operand, including a signed, negated, parenthesized or user
         * variable one ({@code DIV -2}, {@code MOD (n + 1)}, {@code DIV ~n}, {@code MOD @v}), and the two-word
         * {@code SOUNDS LIKE} and {@code MEMBER OF}.
         * Followed by anything else ({@code _utf8mb4 ? regexp FROM t}), the word names a PostgreSQL column.
         */
        private boolean startsMySqlKeywordOperator(final int index) {
            final String word = words.get(index);
            // A keyword glued to a quoted value ("REGEXP'x'") is still that keyword.
            final int quote = firstQuoteIndex(word, Math.min(word.length(), 7));
            final int end = quote > 0 ? quote : word.length();
            final boolean binaryKeyword = matchesAsciiKeyword(word, 0, end, "REGEXP") || matchesAsciiKeyword(word, 0, end, "RLIKE")
                    || matchesAsciiKeyword(word, 0, end, "DIV") || matchesAsciiKeyword(word, 0, end, "MOD");

            if (binaryKeyword && quote > 0) {
                return true;
            }

            final String expectedNext;

            if (quote > 0) {
                return false;
            } else if (binaryKeyword) {
                expectedNext = null;
            } else if (matchesAsciiKeyword(word, 0, end, "SOUNDS")) {
                expectedNext = "LIKE";
            } else if (matchesAsciiKeyword(word, 0, end, "MEMBER")) {
                expectedNext = "OF";
            } else {
                return false;
            }

            final int next = nextNonCommentWord(words, index + 1);

            if (next < 0) {
                return false;
            }

            final String nextWord = words.get(next);

            // None of these words is reserved in PostgreSQL, so "_utf8mb4 ? regexp" and "_utf8mb4 ? div FROM t" keep a
            // column operand: the operator reading needs a right operand after the word. Callers have already matched a
            // real charset introducer, so a parenthesis or unary operator after MOD/DIV is MySQL's right operand
            // ("_utf8mb4 ? MOD (n + 1)", "_utf8mb4 ? DIV -2"), not a PostgreSQL call ("doc ? mod(a, 2)" never gets here).
            if (expectedNext != null) {
                // SOUNDS LIKE followed immediately by a quoted pattern keeps LIKE and the pattern in one token.
                final int length = expectedNext.length();
                return (nextWord.length() == length || expectedNext.equals("LIKE") && nextWord.length() > length && isQuoteChar(nextWord.charAt(length)))
                        && matchesAsciiKeyword(nextWord, 0, length, expectedNext);
            }

            final char first = nextWord.isEmpty() ? '\0' : nextWord.charAt(0);
            return canFollowJsonQuestionOperatorInternal(nextWord) || first == '-' || first == '+' || first == '~' || first == '!' || first == '@';
        }

        /** MySQL's character set names ({@code SHOW CHARACTER SET}), upper-case; {@code _name} is the charset introducer. */
        private static final String[] MYSQL_CHARSET_NAMES = { "ARMSCII8", "ASCII", "BIG5", "BINARY", "CP1250", "CP1251", "CP1256", "CP1257", "CP850", "CP852",
                "CP866", "CP932", "DEC8", "EUCJPMS", "EUCKR", "GB18030", "GB2312", "GBK", "GEOSTD8", "GREEK", "HEBREW", "HP8", "KEYBCS2", "KOI8R", "KOI8U",
                "LATIN1", "LATIN2", "LATIN5", "LATIN7", "MACCE", "MACROMAN", "SJIS", "SWE7", "TIS620", "UCS2", "UJIS", "UTF16", "UTF16LE", "UTF32", "UTF8",
                "UTF8MB3", "UTF8MB4" };

        /**
         * Whether {@code word} is a MySQL charset introducer ({@code _utf8mb4}, {@code _latin1}, {@code _binary}, ...,
         * case-insensitive). Any other {@code _}-led word ({@code _doc}) is an ordinary column, as in PostgreSQL.
         */
        private static boolean isMySqlCharsetIntroducer(final String word) {
            if (word.length() < 4 || word.length() > 9 || word.charAt(0) != '_') {
                return false;
            }

            for (final String name : MYSQL_CHARSET_NAMES) {
                if (matchesAsciiKeyword(word, 1, word.length(), name)) {
                    return true;
                }
            }

            return false;
        }

        /**
         * Whether the word at {@code index} opens a {@code LIKE ... ESCAPE} clause: {@code ESCAPE} followed by a string
         * literal, a marker, a charset-introduced literal or a function call ({@code name LIKE _utf8mb4 ? ESCAPE '|'},
         * {@code ESCAPE _utf8mb4 '|'}, {@code ESCAPE CHAR(124)}), a parenthesized value after a LIKE pattern
         * ({@code name LIKE _utf8mb4 ? ESCAPE ('|')}), or glued to a quoted value ({@code ESCAPE'|'}).
         * {@code ESCAPE} is not reserved in PostgreSQL, so without such a value after it ({@code doc ? escape || 'x'}) it
         * may still name a column, or a function ({@code doc ? escape(x)}); a column is never followed by a call or a
         * literal, so those values settle it as the clause.
         */
        private boolean startsLikeEscapeClause(final int index, final String wordBeforePrevious) {
            final String word = words.get(index);

            // The statement tokenizer keeps "ESCAPE'|'" in one token.
            if (word.length() > 6 && isQuoteChar(word.charAt(6)) && matchesAsciiKeyword(word, 0, 6, "ESCAPE")) {
                return true;
            }

            if (!matchesAsciiKeyword(word, 0, word.length(), "ESCAPE")) {
                return false;
            }

            final int value = nextNonCommentWord(words, index + 1);

            if (value < 0) {
                return false;
            }

            // A subscript interior splits a prefixed literal ("E", "'k'"); rejoin it.
            final String valueWord = operandWordAt(value);

            // Only LIKE supplies the context that distinguishes ESCAPE (expr) from a call in "doc ? escape(expr)".
            if (valueWord.equals("(")) {
                return equalsAsciiIgnoreCase(wordBeforePrevious, "LIKE") || equalsAsciiIgnoreCase(wordBeforePrevious, "ILIKE");
            }

            if (isStringLiteralToken(valueWord) || SqlParser.startsWithDollarQuoteOpener(valueWord) || valueWord.equals(SK.QUESTION_MARK)
                    || valueWord.startsWith(LEFT_OF_IBATIS_NAMED_PARAMETER)
                    || valueWord.length() >= 2 && valueWord.charAt(0) == _PREFIX_OF_NAMED_PARAMETER && valueWord.charAt(1) != _PREFIX_OF_NAMED_PARAMETER) {
                return true;
            }

            final int afterValue = nextNonCommentWord(words, value + 1);

            if (afterValue < 0) {
                return false;
            }

            // "ESCAPE CHAR(124)", or a MySQL charset introducer before a literal: "ESCAPE _utf8mb4 '|'". A keyword before a
            // parenthesis continues the statement after a column named escape instead ("doc ? escape AND (a = b)").
            return words.get(afterValue).equals("(") && startsWithSqlExpressionWord(valueWord) && !isSqlExpressionBoundaryWord(valueWord)
                    && !isReservedClauseWord(valueWord) && !isPlaceholderLeadingKeyword(valueWord) && !equalsAsciiIgnoreCase(valueWord, "SIMILAR")
                    && !equalsAsciiIgnoreCase(valueWord, "OVERLAPS") && !equalsAsciiIgnoreCase(valueWord, "OPERATOR")
                    || valueWord.charAt(0) == '_' && isStringLiteralToken(operandWordAt(afterValue));
        }

        /**
         * Distinguishes a query expression from a value list whose first value is a scalar subquery.
         *
         * @throws IllegalArgumentException if parenthesis indexing encounters a split MyBatis token whose standalone
         *         bracket group starts with a colon or question mark followed by an unpaired UTF-16 surrogate
         */
        private boolean startsJsonArrayQuery(final int opening) {
            int first = nextNonCommentWord(words, opening + 1);

            if (first >= 0 && words.get(first).equals("(")) {
                final int close = closingParenthesis(first);
                final int after = close > first ? nextNonCommentWord(words, close + 1) : -1;

                // A comma, arithmetic operator, or value-constructor option after the scalar subquery
                // keeps the enclosing constructor in its value form. Set operations extend the query.
                if (after < 0 || !(words.get(after).equals(")") || equalsAsciiIgnoreCase(words.get(after), "UNION")
                        || equalsAsciiIgnoreCase(words.get(after), "INTERSECT") || equalsAsciiIgnoreCase(words.get(after), "EXCEPT")
                        || equalsAsciiIgnoreCase(words.get(after), "ORDER") || equalsAsciiIgnoreCase(words.get(after), "LIMIT")
                        || equalsAsciiIgnoreCase(words.get(after), "OFFSET") || equalsAsciiIgnoreCase(words.get(after), "FETCH")
                        || equalsAsciiIgnoreCase(words.get(after), "RETURNING"))) {
                    return false;
                }

                do {
                    first = nextNonCommentWord(words, first + 1);
                } while (first >= 0 && words.get(first).equals("("));
            }

            return first >= 0 && (equalsAsciiIgnoreCase(words.get(first), "SELECT") || equalsAsciiIgnoreCase(words.get(first), "WITH")
                    || equalsAsciiIgnoreCase(words.get(first), "VALUES") || equalsAsciiIgnoreCase(words.get(first), "TABLE"));
        }

        /** SQL/JSON phrases are clauses only in a constructor's value scope, never its query body or a global keyword ban. */
        private boolean startsSqlJsonClause(final int start) {
            if (start < 0) {
                return false;
            }

            final String word = words.get(start);

            // The key of the standard KEY ? VALUE ... form is recognized from its KEY (see leadsMarkerAsKeyword), not from
            // the VALUE after it: "doc ? value" in a constructor tests a column named value.
            if (equalsAsciiIgnoreCase(word, "FORMAT")) {
                final int next = nextNonCommentWord(words, start + 1);
                return next >= 0 && equalsAsciiIgnoreCase(words.get(next), "JSON");
            }

            if (equalsAsciiIgnoreCase(word, "NULL") || equalsAsciiIgnoreCase(word, "ABSENT")) {
                final int on = nextNonCommentWord(words, start + 1);
                final int last = on >= 0 && equalsAsciiIgnoreCase(words.get(on), "ON") ? nextNonCommentWord(words, on + 1) : -1;
                return last >= 0 && equalsAsciiIgnoreCase(words.get(last), "NULL");
            }

            if (equalsAsciiIgnoreCase(word, "WITH") || equalsAsciiIgnoreCase(word, "WITHOUT")) {
                final int next = nextNonCommentWord(words, start + 1);
                return next >= 0 && equalsAsciiIgnoreCase(words.get(next), "UNIQUE"); // KEYS is optional.
            }

            return false;
        }

        /**
         * Returns {@code true} if {@code previousWord}, a keyword that is also a plausible column name, acts as the
         * keyword that leads the question-mark token {@code marker}, which is then a placeholder rather than an
         * operator applied to a column of that name. Unlike {@code isContextualPlaceholderKeyword}, these cases
         * depend on the marker's spelling, the words after it, or the constructor scope:
         * <ul>
         *   <li>SQLite's {@code GLOB} and {@code MATCH} follow a left operand, optionally separated by
         *       {@code NOT}. In {@code JSON_OBJECT('k' VALUE NOT glob ? 'x')}, {@code NOT} is unary
         *       and the existence test applies to the column {@code glob}.</li>
         *   <li>{@code BOTH}, {@code LEADING} and {@code TRAILING} introduce the trim expression immediately
         *       inside {@code TRIM(...)}. Elsewhere they can name columns.</li>
         *   <li>The window-frame units {@code RANGE} and {@code GROUPS} lead a frame offset when the expression after
         *       the marker ends in {@code PRECEDING} or {@code FOLLOWING} ({@code RANGE ? PRECEDING},
         *       {@code GROUPS ?-1 FOLLOWING}), while {@code groups ? 'admin'} and {@code range ?& array['a']} test
         *       jsonb columns of those names.</li>
         *   <li>{@code VALUES} leads a marker glued to a non-JSON operator ({@code VALUES ?-1}, {@code VALUES ?||'x'}),
         *       which no column test can explain. The JSON operators {@code ?}, {@code ?|} and {@code ?&} after it test a
         *       column named {@code values} only where an expression operand stands, after a word such as {@code SELECT},
         *       {@code WHERE}, {@code ,} or {@code =}, after a qualification dot, after {@code IS [NOT] DISTINCT FROM},
         *       or in a JSON object's key/value entry (see {@code introducesColumnOperand}): {@code SELECT values ? format JSON}
         *       tests the key in column {@code format} and names the result {@code JSON}. Other contexts are read as
         *       the row constructor leading the marker ({@code VALUES ? FORMAT JSON}, {@code UNION ALL VALUES ?},
         *       {@code EXPLAIN VALUES ?}, {@code OVERRIDING SYSTEM VALUE VALUES ?}). After a {@code (}, which may open
         *       either, it leads a marker only before a postfix clause that no JSON operator takes as its operand
         *       ({@code (VALUES ? FORMAT JSON)}, {@code COLLATE}, {@code AT TIME ZONE}).</li>
         *   <li>A {@code KEY} that opens an entry (after the opening parenthesis or a comma) of a {@code JSON_OBJECT} or
         *       {@code JSON_OBJECTAGG} argument list leads the entry's key ({@code KEY ? VALUE ?},
         *       {@code KEY ?||'_x' VALUE ?}). Likewise, {@code VALUE} inside that argument list leads the entry's value
         *       ({@code 'k' VALUE ?||'_x'}, {@code 'k' VALUE ?-1}) unless {@code VALUE} itself sits in column-operand
         *       position ({@code JSON_OBJECT(value ? 'k' VALUE 1)}, {@code JSON_OBJECT('k' VALUE value ? 'k')}).</li>
         * </ul>
         *
         * @param wordBeforePrevious the non-comment word before {@code previousWord}
         * @param previousWord the non-comment word directly before the marker
         * @param marker the question-mark token ({@code ?} or a compact spelling such as {@code ?-})
         * @param markerIndex the index of {@code marker} in the words
         * @param next the index of the non-comment word after the marker, or {@code -1}
         * @param jsonObjectScope whether the marker sits directly in a {@code JSON_OBJECT}/{@code JSON_OBJECTAGG} argument list
         * @return {@code true} if {@code previousWord} leads the marker as a keyword, so the marker is a placeholder
         */
        private boolean leadsMarkerAsKeyword(final String wordBeforePrevious, final String previousWord, final String marker, final int markerIndex,
                final int next, final boolean jsonObjectScope) {
            if (equalsAsciiIgnoreCase(previousWord, "GLOB") || equalsAsciiIgnoreCase(previousWord, "MATCH")) {
                // SQLite's [NOT] GLOB and [NOT] MATCH require a left operand. In "SELECT NOT glob ? 'key'",
                // NOT is unary and glob names a column. Keep the JSON operator in that case.
                int afterOperand = markerIndex;
                String left = wordBeforePrevious;
                if (equalsAsciiIgnoreCase(left, "NOT")) {
                    afterOperand = previousNonCommentWord(words, markerIndex - 1);
                    final int not = previousNonCommentWord(words, afterOperand - 1);
                    final int operand = previousNonCommentWord(words, not - 1);
                    left = operand < 0 ? Strings.EMPTY : words.get(operand);
                }
                if (left.isEmpty() || isQualificationDotToken(left)
                        || left.equals(")") && followsExplicitOperator(previousNonCommentWord(words, afterOperand - 1))
                        || jsonObjectScope && followsJsonEntryKeyword(left, afterOperand, markerIndex)) {
                    return false;
                }
                // FIRST, LAST and ROW can name SQLite columns. An implicit alias after the
                // pattern ("first GLOB ? hit") is then a result name, not a JSON key.
                return canPrecedeJsonQuestionOperator(left)
                        || (marker.equals("?||") || startsValuePostfixClause(next) || isRowKeyword(left) || equalsAsciiIgnoreCase(left, "XOR"))
                                && startsWithSqlExpressionWord(left) && !introducesColumnOperand(left, afterOperand, jsonObjectScope);
            }

            if (wordBeforePrevious.equals("(") && (equalsAsciiIgnoreCase(previousWord, "BOTH") || equalsAsciiIgnoreCase(previousWord, "LEADING")
                    || equalsAsciiIgnoreCase(previousWord, "TRAILING"))) {
                final int direction = previousNonCommentWord(words, markerIndex - 1);
                final int opening = previousNonCommentWord(words, direction - 1);
                final int function = previousNonCommentWord(words, opening - 1);
                return function >= 0 && equalsAsciiIgnoreCase(words.get(function), "TRIM");
            }

            if (equalsAsciiIgnoreCase(previousWord, "RANGE") || equalsAsciiIgnoreCase(previousWord, "GROUPS")) {
                return endsInFrameBoundDirection(next);
            }

            if (equalsAsciiIgnoreCase(previousWord, "VALUES")) {
                // Longest-match tokenization glues the operator after a bare VALUES row value ("VALUES ?-1") to the '?'.
                if (!marker.equals(SK.QUESTION_MARK) && !marker.equals("?|") && !marker.equals("?&")) {
                    return true;
                }

                // After '(' both readings occur: (VALUES ? FORMAT JSON) and WHERE (values ? 'k').
                return wordBeforePrevious.equals("(") ? startsValuePostfixClause(next)
                        : !introducesColumnOperand(wordBeforePrevious, markerIndex, jsonObjectScope);
            }

            if (jsonObjectScope) {
                if (equalsAsciiIgnoreCase(previousWord, "KEY")) {
                    return wordBeforePrevious.equals("(") || wordBeforePrevious.equals(",");
                }

                if (equalsAsciiIgnoreCase(previousWord, "VALUE")) {
                    return isJsonValueSeparator(wordBeforePrevious, markerIndex, markerIndex);
                }
            }

            return false;
        }

        // A ')' normally ends a value, but PostgreSQL's OPERATOR(pg_catalog.||) still expects
        // its right operand. Look back over just the symbol and optional schema qualifier.
        private boolean followsExplicitOperator(final int operand) {
            final int close = previousNonCommentWord(words, operand - 1);
            final int symbol = previousNonCommentWord(words, close - 1);
            return symbol >= 0 && isExplicitOperatorSymbol(symbol);
        }

        private boolean isExplicitOperatorSymbol(final int symbol) {
            final String token = words.get(symbol);
            if (!token.startsWith("?") && !token.equals("@?") && !isOperatorWord(token)) {
                return false;
            }

            int open = previousNonCommentWord(words, symbol - 1);
            // pgJDBC doubles an operator '?', including the '?' in '?|' and '@?'.
            final boolean escaped = token.startsWith("?") && open >= 0 && open == symbol - 1 && (words.get(open).equals("?") || words.get(open).equals("@?"))
                    && (wordOffsets == null || wordOffsets.get(symbol) == wordOffsets.get(open) + words.get(open).length());
            if (escaped) {
                open = previousNonCommentWord(words, open - 1);
            }

            final boolean qualified = open >= 0 && isQualificationDotToken(words.get(open));
            if (qualified) {
                if (words.get(open).equals(".")) {
                    open = previousNonCommentWord(words, open - 1);
                }
                open = previousNonCommentWord(words, open - 1);
            }
            final int keyword = previousNonCommentWord(words, open - 1);
            if (keyword < 0 || !words.get(open).equals("(") || !equalsAsciiIgnoreCase(words.get(keyword), "OPERATOR")) {
                return false;
            }

            // Without a schema or a second symbol, operator(?) can also be an ordinary
            // function call. Only take the infix reading when there is a left operand.
            if (!qualified && !escaped && token.equals("?")) {
                final int left = previousNonCommentWord(words, keyword - 1);
                return left >= 0 && !isQualificationDotToken(words.get(left)) && canPrecedeJsonQuestionOperator(words.get(left));
            }
            return true;
        }

        /**
         * A VALUE directly before a marker and one introducing a column tested with a JSON
         * operator need the same decision. In "KEY value VALUE glob ? 'x'" the first value
         * is a key column. In "'k' VALUE value GLOB ?" the second value is the left operand.
         * {@code afterValue} points at the token after VALUE, including a possible unary NOT.
         */
        private boolean isJsonValueSeparator(final String beforeValue, final int afterValue, final int markerIndex) {
            final boolean key = equalsAsciiIgnoreCase(beforeValue, "KEY");
            if (!key && !equalsAsciiIgnoreCase(beforeValue, "VALUE")) {
                return !beforeValue.equals("(") && !introducesColumnOperand(beforeValue, afterValue, true);
            }

            final int valueIndex = previousNonCommentWord(words, afterValue - 1);
            final int pairStart = previousNonCommentWord(words, valueIndex - 1);
            final int openerIndex = previousNonCommentWord(words, pairStart - 1);
            final String opener = openerIndex >= 0 ? words.get(openerIndex) : Strings.EMPTY;
            final boolean entryStart = opener.equals("(") || opener.equals(",");

            if (entryStart && key) {
                // "KEY value ? 'x' VALUE 1" still needs the separator, "key VALUE ?-1" does not.
                return !entryHasLaterSeparator(markerIndex);
            }

            return entryStart || equalsAsciiIgnoreCase(opener, "KEY") || isQualificationDotToken(opener) || isOperatorWord(opener);
        }

        /** Whether KEY or VALUE introduces the operand before a JSON operator, as in "'k' VALUE NOT glob ? 'x'". */
        private boolean followsJsonEntryKeyword(final String keyword, final int afterOperand, final int markerIndex) {
            final boolean key = equalsAsciiIgnoreCase(keyword, "KEY");
            if (!key && !equalsAsciiIgnoreCase(keyword, "VALUE")) {
                return false;
            }

            final int operand = previousNonCommentWord(words, afterOperand - 1);
            final int keywordIndex = previousNonCommentWord(words, operand - 1);
            final int beforeIndex = previousNonCommentWord(words, keywordIndex - 1);
            final String before = beforeIndex >= 0 ? words.get(beforeIndex) : Strings.EMPTY;

            if (key) {
                // SQLite's json_object('k', key GLOB ?||'*') has a column named key instead.
                return (before.equals("(") || before.equals(",")) && entryHasLaterSeparator(markerIndex);
            }

            return !before.isEmpty() && isJsonValueSeparator(before, operand, markerIndex);
        }

        /**
         * Whether the current JSON object entry still contains a top-level {@code VALUE} or colon separator. A separator
         * follows a complete key expression. In operand position (for example after {@code THEN} or {@code BETWEEN}),
         * {@code value} names a column and a leading colon can introduce a binding.
         *
         * @param markerIndex the index of the marker in the words
         * @return whether a key/value separator follows the marker within this entry
         */
        private boolean entryHasLaterSeparator(final int markerIndex) {
            int depth = 0;
            String previous = "";

            for (int i = nextNonCommentWord(words, markerIndex + 1); i >= 0; i = nextNonCommentWord(words, i + 1)) {
                final String word = words.get(i);

                // A split MyBatis binding (with or without a glued prefix such as "x#{ k, jdbcType=VARCHAR }:1" or "k:#{ v }")
                // can span tokens including commas/colons in its attributes, while a ':' before "#{" or glued after '}' is the entry separator.
                if (mayHoldIbatis) {
                    final int bindingEnd = splitIbatisBindingEnd(i);
                    if (bindingEnd > i) {
                        if (depth == 0) {
                            if (word.indexOf(':') >= 0) {
                                final boolean followsOperand = canPrecedeJsonQuestionOperator(previous) && !isQualificationDotToken(previous)
                                        && !previous.endsWith("::");
                                if (hasJsonEntryColon(word, 0, followsOperand)) {
                                    return true;
                                }
                            }

                            final String closingWord = words.get(bindingEnd);
                            final int braceIndex = findIbatisContinuationClosingBraceIndex(closingWord);

                            if (braceIndex >= 0 && braceIndex + 1 < closingWord.length() && hasJsonEntryColon(closingWord, braceIndex + 1, true)) {
                                return true;
                            }
                        }

                        i = bindingEnd;
                        previous = words.get(bindingEnd);
                        continue;
                    }
                }

                if (word.equals("(")) {
                    final int close = closingParenthesis(i);

                    if (close <= i) {
                        // An unclosed '(' at this level can never return to depth 0 in the current entry.
                        return false;
                    }

                    // A nested group cannot hold this entry's separator. Jumping over it keeps nested entries'
                    // scans from revisiting each other's text (JSON_OBJECT(KEY value ? JSON_OBJECT(KEY value ? ...))).
                    i = close;
                    previous = words.get(i);
                    continue;
                } else if (word.equals("[")) {
                    depth++;
                } else if (word.equals(")") || word.equals("]")) {
                    if (depth == 0) {
                        return false;
                    }

                    depth--;
                } else if (depth == 0) {
                    if (word.equals(",")) {
                        return false;
                    }

                    final boolean valueKeyword = equalsAsciiIgnoreCase(word, "VALUE");
                    if (valueKeyword || word.indexOf(':') >= 0) {
                        final boolean followsOperand = canPrecedeJsonQuestionOperator(previous) && !isQualificationDotToken(previous)
                                && !previous.endsWith("::");

                        if (valueKeyword ? followsOperand : hasJsonEntryColon(word, 0, followsOperand)) {
                            return true;
                        }
                    }
                }

                previous = word;
            }

            return false;
        }

        /** A separator may be glued to either operand. Colons in casts, literals, MyBatis bodies and subscript bounds belong to the operand. */
        private static boolean hasJsonEntryColon(final String word, final int fromIndex, final boolean followsOperand) {
            // Both lexers emit a dollar-quoted literal as a complete word. A colon in its body cannot
            // introduce a JSON value, even in the ambiguous "key VALUE ?||$$a:b$$" form.
            if (SqlParser.startsWithDollarQuoteOpener(word)) {
                return false;
            }

            for (int i = fromIndex, len = word.length(); i < len; i++) {
                final char ch = word.charAt(i);

                if (isQuoteChar(ch) || ch == '[') {
                    return false;
                }

                if (ch == '#' && i + 1 < len && word.charAt(i + 1) == '{') {
                    final int end = findIbatisClosingBraceIndex(word, i + 2);
                    if (end < 0) {
                        return false;
                    }
                    i = end;
                    continue;
                }

                if (ch == ':') {
                    if (i + 1 < len && word.charAt(i + 1) == ':') {
                        i++; // PostgreSQL cast
                    } else if (i > fromIndex || followsOperand) {
                        return true;
                    }
                }
            }

            return false;
        }

        /**
         * Whether {@code wordBefore} puts the word after it in operand position, so that this word ({@code VALUES},
         * {@code OFFSET}, {@code GLOB}, {@code VALUE}, ...) names a column: a {@code ,}, a {@code [}, an operator, a
         * qualification dot, a keyword that takes an expression after it ({@code SELECT}, {@code WHERE}, {@code AND},
         * {@code WHEN}, {@code BY}, ...), {@code IS [NOT] DISTINCT FROM}, or a {@code DISTINCT} or {@code ALL} after
         * {@code SELECT} or a {@code (}. Within a JSON object argument list, {@code KEY}, {@code VALUE} and {@code :} also
         * introduce operands. Restricting that reading to the constructor's scope preserves the row constructor in
         * {@code INSERT INTO t OVERRIDING SYSTEM VALUE VALUES ? FORMAT JSON}. In other contexts the word keeps its keyword
         * reading, as {@code VALUES} does at a statement start and after {@code UNION ALL}, {@code EXPLAIN} or
         * {@code INSERT INTO t}.
         *
         * @param wordBefore the word before the possible column name (empty at the start of the statement)
         * @param afterWord a token index just past the possible column name, with only whitespace and comments between
         * @param jsonObjectScope whether the word is directly inside a {@code JSON_OBJECT}/{@code JSON_OBJECTAGG} argument list
         */
        private boolean introducesColumnOperand(final String wordBefore, final int afterWord, final boolean jsonObjectScope) {
            if (wordBefore.isEmpty()) {
                return false;
            }

            // A qualification dot may be its own token or glued to the qualifier: t . values and t. values.
            if (wordBefore.equals(",") || wordBefore.equals("[") || isQualificationDotToken(wordBefore) || isOperatorWord(wordBefore)) {
                return true;
            }

            // In JSON_OBJECT/JSON_OBJECTAGG, ':' may be its own token ("'k': value") or glued to an unquoted key ("k: value").
            if (jsonObjectScope && ((wordBefore.endsWith(":") && !wordBefore.endsWith("::")) || equalsAsciiIgnoreCase(wordBefore, "VALUE")
                    || equalsAsciiIgnoreCase(wordBefore, "KEY"))) {
                return true;
            }

            // A key that contains a long s or dotless i remains an identifier, even when
            // Java's Unicode case folding equates it with an ASCII keyword.
            if (wordBefore.length() > 9 || !SqlParser.isAsciiWord(wordBefore, 0, wordBefore.length())) {
                return false;
            }

            if (equalsAsciiIgnoreCase(wordBefore, "DISTINCT") || equalsAsciiIgnoreCase(wordBefore, "ALL") || equalsAsciiIgnoreCase(wordBefore, "FROM")
                    || equalsAsciiIgnoreCase(wordBefore, "XOR")) {
                // SELECT DISTINCT values ? 'k' and count(ALL values ? 'k') test a column; UNION ALL VALUES ? does not.
                final int column = previousNonCommentWord(words, afterWord - 1);
                final int preceding = column > 0 ? previousNonCommentWord(words, column - 1) : -1;
                int before = preceding > 0 ? previousNonCommentWord(words, preceding - 1) : -1;

                if (equalsAsciiIgnoreCase(wordBefore, "XOR")) {
                    // XOR itself can name a key or column ("KEY xor VALUE ...", "SELECT xor GLOB ?").
                    final String left = before < 0 ? Strings.EMPTY : words.get(before);
                    // In "key XOR glob ? 'x'", key is a column unless this entry has a separator.
                    // Scan from the pattern operator so a bare '?' can complete the key before VALUE.
                    if (jsonObjectScope && equalsAsciiIgnoreCase(left, "KEY")
                            && (equalsAsciiIgnoreCase(words.get(column), "VALUE") || followsJsonEntryKeyword(left, column, column))) {
                        return false;
                    }
                    // In 'k' VALUE xor [NOT] GLOB ?, VALUE introduces the column xor.
                    // Limit the lookbehind to pattern operators so that deciding whether
                    // VALUE is itself a separator cannot recurse through a chain of XORs.
                    if (jsonObjectScope && equalsAsciiIgnoreCase(left, "VALUE") && column >= 0) {
                        final String pattern = words.get(column);
                        if ((equalsAsciiIgnoreCase(pattern, "NOT") || equalsAsciiIgnoreCase(pattern, "MATCH") || equalsAsciiIgnoreCase(pattern, "GLOB"))
                                && followsJsonEntryKeyword(left, column, afterWord)) {
                            return false;
                        }
                    }
                    return isXorOperatorAfter(left);
                }

                if (equalsAsciiIgnoreCase(wordBefore, "FROM")) {
                    // Only the predicate's FROM introduces an operand; FROM VALUES may introduce a row source.
                    if (before < 0 || !equalsAsciiIgnoreCase(words.get(before), "DISTINCT")) {
                        return false;
                    }

                    before = previousNonCommentWord(words, before - 1);

                    if (before >= 0 && equalsAsciiIgnoreCase(words.get(before), "NOT")) {
                        before = previousNonCommentWord(words, before - 1);
                    }

                    return before >= 0 && equalsAsciiIgnoreCase(words.get(before), "IS");
                }

                return before >= 0 && (equalsAsciiIgnoreCase(words.get(before), "SELECT") || words.get(before).equals("("));
            }

            return switch (wordBefore.length()) {
                case 2 -> equalsAsciiIgnoreCase(wordBefore, "OR") || equalsAsciiIgnoreCase(wordBefore, "ON") || equalsAsciiIgnoreCase(wordBefore, "BY");
                case 3 -> equalsAsciiIgnoreCase(wordBefore, "AND") || equalsAsciiIgnoreCase(wordBefore, "NOT");
                case 4 -> equalsAsciiIgnoreCase(wordBefore, "WHEN") || equalsAsciiIgnoreCase(wordBefore, "THEN") || equalsAsciiIgnoreCase(wordBefore, "ELSE")
                        || equalsAsciiIgnoreCase(wordBefore, "CASE") || equalsAsciiIgnoreCase(wordBefore, "LIKE");
                case 5 -> equalsAsciiIgnoreCase(wordBefore, "WHERE") || equalsAsciiIgnoreCase(wordBefore, "ILIKE");
                case 6 -> equalsAsciiIgnoreCase(wordBefore, "SELECT") || equalsAsciiIgnoreCase(wordBefore, "HAVING");
                case 7 -> equalsAsciiIgnoreCase(wordBefore, "BETWEEN");
                case 9 -> equalsAsciiIgnoreCase(wordBefore, "RETURNING");
                default -> false;
            };
        }

        /**
         * Whether {@code word} consists of operator characters only ({@code =}, {@code <>}, {@code ||}, {@code @>},
         * PostgreSQL's {@code #>}, {@code #>>}, {@code #-} and {@code #}, ...). A {@code '#'} that opens a MySQL comment never
         * reaches the words, and a SQL Server {@code #temp} name contains letters, so {@code '#'} is safe to include: without it
         * {@code doc #> value ? 'x'} read the column {@code value} after {@code #>} as a JSON entry's {@code VALUE} keyword.
         */
        private static boolean isOperatorWord(final String word) {
            for (int i = 0, len = word.length(); i < len; i++) {
                if ("=<>!+-*/%^&|~@#".indexOf(word.charAt(i)) < 0) {
                    return false;
                }
            }

            return !word.isEmpty();
        }

        /**
         * Whether the words from {@code start} open a postfix clause of the value before them ({@code FORMAT JSON},
         * {@code COLLATE}, {@code AT TIME ZONE}), which is no operand of a JSON operator.
         */
        private boolean startsValuePostfixClause(final int start) {
            if (start < 0) {
                return false;
            }

            final String word = words.get(start);

            if (equalsAsciiIgnoreCase(word, "COLLATE")) {
                return true;
            }

            final int next = nextNonCommentWord(words, start + 1);

            return next >= 0 && (equalsAsciiIgnoreCase(word, "FORMAT") && equalsAsciiIgnoreCase(words.get(next), "JSON")
                    || equalsAsciiIgnoreCase(word, "AT") && equalsAsciiIgnoreCase(words.get(next), "TIME"));
        }

        /**
         * Returns {@code true} if the expression starting at {@code start} ends in {@code PRECEDING} or {@code FOLLOWING},
         * the shape of a window-frame offset ({@code ?-1 PRECEDING}, {@code ? * 2 FOLLOWING}). The scan stays inside the
         * expression: it gives up at a comma, a semicolon, the parenthesis or bracket closing the enclosing group, or a
         * boundary keyword ({@code AND}, {@code ORDER}, {@code ROWS}, ...) at the starting depth. It also gives up at any
         * further {@code RANGE}/{@code GROUPS}, where the next scan would begin, so the scans never overlap and their total
         * cost stays linear.
         */
        private boolean endsInFrameBoundDirection(final int start) {
            int nesting = 0;

            for (int i = start; i >= 0; i = nextNonCommentWord(words, i + 1)) {
                final String word = words.get(i);

                if (equalsAsciiIgnoreCase(word, "RANGE") || equalsAsciiIgnoreCase(word, "GROUPS")) {
                    return false;
                }

                if (word.equals("(") || word.equals("[")) {
                    nesting++;
                } else if (word.equals(")") || word.equals("]")) {
                    if (nesting-- == 0) {
                        return false;
                    }
                } else if (nesting == 0) {
                    if (equalsAsciiIgnoreCase(word, "PRECEDING") || equalsAsciiIgnoreCase(word, "FOLLOWING")) {
                        return true;
                    }

                    if (word.equals(",") || word.equals(";") || isSqlExpressionBoundaryWord(word)) {
                        return false;
                    }
                }
            }

            return false;
        }

        /**
         * Recognizes the unary geometric operators only when the operand explicitly identifies line/lseg
         * syntax. Untyped {@code ?-column} is ambiguous with a JDBC binding minus a column and stays a
         * binding; a type literal, constructor or cast resolves that ambiguity without schema inspection.
         *
         * @throws IllegalArgumentException if inspecting a split MyBatis binding encounters a standalone bracket
         *         group whose first non-whitespace {@code ':'} or {@code '?'} is followed by an unpaired UTF-16 surrogate
         */
        private boolean isExplicitGeometricOperand(int start) {
            int end = words.size();

            while (start >= 0 && start < end) {
                final String word = words.get(start);
                final int bindingEnd = splitIbatisBindingEnd(start);

                if (bindingEnd > start) {
                    final int after = skipSubscripts(nextNonCommentWord(words, bindingEnd + 1), end);
                    return isGeometricCast(bindingEnd, end) || (after >= 0 && after < end && isGeometricCast(after, end));
                }

                final int next = nextNonCommentWord(words, start + 1);

                // The bracket lexer splits a string prefix from its literal (E'...' into E and '...'), and SqlParser
                // splits U&'...' into U, & and the quoted part. Continue at the literal so a prefixed literal with a
                // cast (?- E'(0,0),(1,0)'::line) classifies alike inside and outside brackets.
                final int prefixedLiteral = splitStringPrefixLiteral(start, next, end);

                if (prefixedLiteral > start) {
                    start = prefixedLiteral;
                    continue;
                }

                if (word.equals("(")) {
                    final int close = closingParenthesis(start);

                    if (close <= start || close >= end) {
                        return false;
                    }

                    final int rawAfter = nextNonCommentWord(words, close + 1);
                    final int after = skipSubscripts(rawAfter, end);

                    if (after >= 0 && after < end && words.get(after).startsWith("::")) {
                        return isGeometricCast(after, end);
                    }
                    if (after != rawAfter) {
                        return false;
                    }

                    end = close;
                    start = next;
                    continue; // Iterative unwrapping also handles deeply parenthesized operands safely.
                }

                if (equalsAsciiIgnoreCase(word, "CAST") && next >= 0 && next < end && words.get(next).equals("(")) {
                    final int close = closingParenthesis(next);
                    final int rawAfter = close > next && close < end ? nextNonCommentWord(words, close + 1) : -1;
                    final int after = skipSubscripts(rawAfter, end);

                    if (after >= 0 && after < end && words.get(after).startsWith("::")) {
                        return isGeometricCast(after, end);
                    }
                    if (after != rawAfter) {
                        return false;
                    }

                    int type = close > next && close < end ? previousNonCommentWord(words, close - 1) : -1;

                    // A qualified type occupies at most three significant tokens: schema, dot, name.
                    // Bound the backward search so repeated CAST operands never rescan expression bodies.
                    for (int parts = 0; parts < 3 && type > next; parts++) {
                        final int as = previousNonCommentWord(words, type - 1);

                        if (as > next && equalsAsciiIgnoreCase(words.get(as), "AS")) {
                            final int typeEnd = geometricTypeEnd(type, 0, close);
                            return typeEnd >= 0 && nextNonCommentWord(words, typeEnd) == close;
                        }

                        type = as;
                    }

                    return false;
                }

                final int typeEnd = geometricTypeEnd(start, 0, end, true);

                if (typeEnd >= 0) {
                    if (words.get(typeEnd - 1).indexOf('\'') >= 0) {
                        // The lexer can keep an adjacent typed literal in the type token.
                        return hasGeometricFinalType(typeEnd - 1, end);
                    }

                    final int followingIndex = nextNonCommentWord(words, typeEnd);

                    if (followingIndex < 0 || followingIndex >= end) {
                        return false;
                    }

                    final String following = words.get(followingIndex);

                    // Inside an array the lexer splits line[1] into separate tokens. A column named
                    // line or lseg can take subscripts and a cast just like any other column.
                    if (following.startsWith("[") || following.startsWith("::")) {
                        final int after = skipSubscripts(followingIndex, end);
                        return after >= 0 && after < end && isGeometricCast(after, end);
                    }

                    if (isSqlStringLiteral(following)) {
                        return hasGeometricFinalType(followingIndex, end);
                    }

                    if (following.equals("(")) {
                        final int close = closingParenthesis(followingIndex);
                        return close > followingIndex && close < end && hasGeometricFinalType(close, end);
                    }

                    // The bracket lexer exposes a string prefix separately; SqlParser glues it to the
                    // quoted token. Accept the same typed literal in either representation.
                    final int literal = splitStringPrefixLiteral(followingIndex, nextNonCommentWord(words, followingIndex + 1), end);
                    return literal >= 0 && hasGeometricFinalType(literal, end);
                }

                if (isGeometricCast(start, end)) {
                    return true;
                }

                if (next >= 0 && next < end) {
                    if (isGeometricCast(next, end)) {
                        return true;
                    }

                    if (words.get(next).equals("(")) {
                        final int close = closingParenthesis(next);
                        final int after = close > next && close < end ? skipSubscripts(nextNonCommentWord(words, close + 1), end) : -1;
                        return after >= 0 && after < end && isGeometricCast(after, end);
                    }

                    final int afterSubscripts = skipSubscripts(next, end);
                    if (afterSubscripts != next && afterSubscripts >= 0 && afterSubscripts < end && isGeometricCast(afterSubscripts, end)) {
                        return true;
                    }
                }

                return false;
            }

            return false;
        }

        /**
         * Returns the index of the quoted part of a prefixed string literal ({@code E'...'}, {@code N'...'},
         * {@code U&'...'}) that a lexer split into words starting at {@code start}, or {@code -1}.
         * Like the outer operand checks, which find the literal after a separate prefix word with
         * {@code nextNonCommentWord}, this does not require the words to be adjacent.
         */
        private int splitStringPrefixLiteral(final int start, final int next, final int end) {
            final String word = words.get(start);
            int literal = next;

            if (equalsAsciiIgnoreCase(word, "U") && next >= 0 && next < end && words.get(next).equals("&")) {
                literal = nextNonCommentWord(words, next + 1);
            } else if (!equalsAsciiIgnoreCase(word, "E") && !equalsAsciiIgnoreCase(word, "N")) {
                return -1;
            }

            return literal >= 0 && literal < end && words.get(literal).startsWith("'") ? literal : -1;
        }

        /**
         * A geometric literal or constructor keeps its type unless an explicit trailing cast changes it.
         *
         * @throws IllegalArgumentException if inspecting a cast modifier encounters a split MyBatis token whose
         *         standalone bracket group starts with a colon or question mark followed by an unpaired UTF-16 surrogate
         */
        private boolean hasGeometricFinalType(final int operandEnd, final int end) {
            if (lastUnquotedCast(operandEnd) >= 0) {
                return isGeometricCast(operandEnd, end);
            }

            final int next = nextNonCommentWord(words, operandEnd + 1);
            return next < 0 || next >= end || !words.get(next).startsWith("::") || isGeometricCast(next, end);
        }

        /**
         * Recognizes the final cast type even when trivia, quoting, type modifiers, or standard multiword type names
         * split a chain across tokens.
         *
         * @throws IllegalArgumentException if indexing a cast modifier's parentheses encounters a split MyBatis token
         *         whose standalone bracket group starts with a colon or question mark followed by an unpaired UTF-16 surrogate
         */
        private boolean isGeometricCast(int index, final int end) {
            while (index >= 0 && index < end) {
                final int cast = lastUnquotedCast(index);

                if (cast < 0) {
                    return false;
                }

                final int geometricEnd = geometricTypeEnd(index, cast + 2, end);
                final int typeEnd = geometricEnd >= 0 ? geometricEnd : castTypeEnd(index, cast + 2, end);
                final int next = typeEnd >= 0 ? nextCastAfterType(typeEnd, end) : -1;

                if (next < 0) {
                    final int suffix = geometricEnd >= 0 ? nextNonCommentWord(words, geometricEnd) : -1;
                    return geometricEnd >= 0 && !(suffix >= 0 && suffix < end && (words.get(suffix).startsWith("[") || isArrayTypeKeyword(words.get(suffix))));
                }

                index = next; // The final cast, including casts split by trivia, determines the type.
            }

            return false;
        }

        /** Quoted type names and string literals can contain colons that are not cast delimiters. */
        private int lastUnquotedCast(final int index) {
            final String word = words.get(index);
            if (SqlParser.startsWithDollarQuoteOpener(word)) {
                return -1;
            }
            final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(word);
            final int previous = word.startsWith("'") ? previousNonCommentWord(words, index - 1) : -1;
            // The bracket lexer separates E from its literal; SqlParser retains the prefix in the token.
            final boolean backslashEscapes = previous >= 0 && equalsAsciiIgnoreCase(words.get(previous), "E");
            int cast = -1;

            for (int offset = 0; offset < word.length(); offset++) {
                if (isQuoteChar(word.charAt(offset))) {
                    offset = skipQuotedRegion(word, offset, backslashEscapes, quotes);
                } else if (word.startsWith("::", offset)) {
                    cast = offset++;
                }
            }

            return cast;
        }

        /**
         * Locates the next cast after an identifier type, optional standard type words, type modifiers, and array dimensions.
         *
         * @throws IllegalArgumentException if indexing a type modifier's parentheses encounters a split MyBatis token
         *         whose standalone bracket group starts with a colon or question mark followed by an unpaired UTF-16 surrogate
         */
        private int nextCastAfterType(final int typeEnd, final int end) {
            final String type = words.get(typeEnd - 1);
            int next = nextNonCommentWord(words, typeEnd);
            final String continuation = typeNameEndsWith(type, "DOUBLE") ? "PRECISION"
                    : typeNameEndsWith(type, "CHARACTER") || typeNameEndsWith(type, "CHAR") || typeNameEndsWith(type, "BIT") ? "VARYING" : null;

            if (next >= 0 && next < end && continuation != null) {
                final String contWord = words.get(next);
                final int contSuffixEnd = typeWordEnd(contWord, continuation);
                if (contSuffixEnd >= 0) {
                    if (contSuffixEnd < contWord.length()) {
                        return next; // e.g. character varying::line or character varying[]::line
                    }

                    next = nextNonCommentWord(words, next + 1);
                }
            }

            if (next >= 0 && next < end && words.get(next).equals("(")) {
                final int close = closingParenthesis(next);
                next = close > next && close < end ? nextNonCommentWord(words, close + 1) : -1;
            }

            if (next >= 0 && next < end && (typeNameEndsWith(type, "TIME") || typeNameEndsWith(type, "TIMESTAMP"))
                    && (equalsAsciiIgnoreCase(words.get(next), "WITH") || equalsAsciiIgnoreCase(words.get(next), "WITHOUT"))) {
                final int time = nextNonCommentWord(words, next + 1);
                final int zone = time >= 0 && time < end && equalsAsciiIgnoreCase(words.get(time), "TIME") ? nextNonCommentWord(words, time + 1) : -1;

                if (zone < 0 || zone >= end) {
                    return -1;
                }

                final String zoneWord = words.get(zone);
                final int zoneSuffixEnd = typeWordEnd(zoneWord, "ZONE");
                if (zoneSuffixEnd < 0) {
                    return -1;
                }

                if (zoneSuffixEnd < zoneWord.length()) {
                    return zone; // e.g. time with time zone::line or time with time zone[]::line
                }

                next = nextNonCommentWord(words, zone + 1);
            }

            // The SQL-standard ARRAY keyword optionally introduces a dimension instead of [] syntax.
            if (next >= 0 && next < end && isArrayTypeKeyword(words.get(next))) {
                final String word = words.get(next);
                final int suffixEnd = arrayTypeSuffixEnd(word, "ARRAY".length());

                if (suffixEnd < word.length()) {
                    return word.startsWith("::", suffixEnd) ? next : -1;
                }

                next = nextNonCommentWord(words, next + 1);
            }

            // SqlParser keeps bracket groups in one token; the bracket-interior lexer exposes
            // their delimiters separately. Both forms are type suffixes before a following cast.
            while (next >= 0 && next < end && words.get(next).startsWith("[")) {
                final String word = words.get(next);

                if (word.equals("[")) {
                    int close = nextNonCommentWord(words, next + 1);

                    if (close >= 0 && close < end && isUnsignedIntegerWord(words.get(close))) {
                        close = nextNonCommentWord(words, close + 1);
                    }

                    if (close < 0 || close >= end || !words.get(close).equals("]")) {
                        return -1;
                    }

                    next = nextNonCommentWord(words, close + 1);
                } else {
                    final int suffixEnd = arrayTypeSuffixEnd(word, 0);

                    if (suffixEnd == 0) {
                        return -1;
                    }

                    if (suffixEnd < word.length()) {
                        return word.startsWith("::", suffixEnd) ? next : -1;
                    }

                    next = nextNonCommentWord(words, next + 1);
                }
            }

            return next >= 0 && next < end && words.get(next).startsWith("::") ? next : -1;
        }

        /** Recognizes the unquoted ARRAY type keyword, including glued dimensions or a following cast. */
        private static boolean isArrayTypeKeyword(final String word) {
            final int len = "ARRAY".length();
            return word.length() >= len && matchesAsciiKeyword(word, 0, len, "ARRAY")
                    && (word.length() == len || word.startsWith("::", len) || word.charAt(len) == '[');
        }

        /** Skips empty or integer array dimensions glued to a type token, leaving any cast suffix visible. */
        private static int arrayTypeSuffixEnd(final String word, int offset) {
            while (offset < word.length() && word.charAt(offset) == '[') {
                int close = offset + 1;

                while (close < word.length() && Character.isWhitespace(word.charAt(close))) {
                    close++;
                }

                while (close < word.length() && word.charAt(close) >= '0' && word.charAt(close) <= '9') {
                    close++;
                }

                while (close < word.length() && Character.isWhitespace(word.charAt(close))) {
                    close++;
                }

                if (close >= word.length() || word.charAt(close) != ']') {
                    break;
                }

                offset = close + 1;
            }

            return offset;
        }

        /**
         * Matches a standard multiword type's final keyword, optionally followed by glued array dimensions
         * and/or a glued {@code ::} cast suffix, returning the index right after the keyword and dimensions
         * (or {@code -1} if {@code word} does not match).
         */
        private static int typeWordEnd(final String word, final String upperAsciiName) {
            final int nameLen = upperAsciiName.length();
            if (word.length() < nameLen || !matchesAsciiKeyword(word, 0, nameLen, upperAsciiName)) {
                return -1;
            }
            final int suffixEnd = arrayTypeSuffixEnd(word, nameLen);
            return suffixEnd == word.length() || word.startsWith("::", suffixEnd) ? suffixEnd : -1;
        }

        /** Recognizes the final identifier of a possibly qualified cast type without matching longer identifiers. */
        private static boolean typeNameEndsWith(final String word, final String upperAsciiName) {
            final int start = word.length() - upperAsciiName.length();
            return start >= 0 && matchesAsciiKeyword(word, start, word.length(), upperAsciiName)
                    && (start == 0 || word.charAt(start - 1) == '.' || word.charAt(start - 1) == ':');
        }

        /** Skips a non-geometric cast's qualified identifier so a following cast remains visible. */
        private int castTypeEnd(int index, int offset, final int end) {
            boolean expectsIdentifier = true;

            while (index >= 0 && index < end) {
                final String word = words.get(index);

                if (offset == word.length()) {
                    index = nextNonCommentWord(words, index + 1);
                    offset = 0;
                    continue;
                }

                if (expectsIdentifier) {
                    if (word.charAt(offset) == '"') {
                        final int close = skipQuotedRegion(word, offset, false, null);

                        if (close >= word.length()) {
                            return -1;
                        }

                        offset = close + 1;
                    } else {
                        if (!SqlParser.isParameterIdentifierStart(word.codePointAt(offset))) {
                            return -1;
                        }

                        do {
                            offset += Character.charCount(word.codePointAt(offset));
                        } while (offset < word.length() && isNamedParameterIdentifierPart(word.codePointAt(offset)));
                    }

                    expectsIdentifier = false;
                }

                if (offset < word.length()) {
                    if (word.charAt(offset) == '[' && arrayTypeSuffixEnd(word, offset) == word.length()) {
                        return index + 1;
                    }

                    if (word.charAt(offset) != '.') {
                        return -1;
                    }

                    offset++;
                    expectsIdentifier = true;
                } else {
                    final int next = nextNonCommentWord(words, index + 1);

                    if (next < 0 || next >= end || !words.get(next).startsWith(".")) {
                        return index + 1;
                    }

                    index = next;
                    offset = 1;
                    expectsIdentifier = true;
                }
            }

            return -1;
        }

        /**
         * Returns the token after a complete line/lseg type, or {@code -1}. Reads at most a schema,
         * dot and type across token boundaries without joining strings or retokenizing SQL. Both the
         * ordinary and bracket lexers can glue a cast prefix or qualification dot to either name.
         */
        private int geometricTypeEnd(int index, int offset, final int end) {
            return geometricTypeEnd(index, offset, end, false);
        }

        /** Optionally accepts an adjacent single-quoted literal after the complete type name. */
        private int geometricTypeEnd(int index, int offset, final int end, final boolean allowLiteral) {
            if (offset == words.get(index).length()) {
                index = nextNonCommentWord(words, index + 1);
                offset = 0;
            }

            if (index < 0 || index >= end) {
                return -1;
            }

            String word = words.get(index);
            final int schemaEnd = geometricIdentifierEnd(word, offset, "pg_catalog");

            if (schemaEnd >= 0) {
                offset = schemaEnd;

                if (offset == word.length()) {
                    index = nextNonCommentWord(words, index + 1);
                    offset = 0;

                    if (index < 0 || index >= end) {
                        return -1;
                    }

                    word = words.get(index);
                }

                if (word.charAt(offset) != '.') {
                    return -1;
                }

                if (++offset == word.length()) {
                    index = nextNonCommentWord(words, index + 1);
                    offset = 0;

                    if (index < 0 || index >= end) {
                        return -1;
                    }

                    word = words.get(index);
                }
            }

            final int nameEnd = Math.max(geometricIdentifierEnd(word, offset, "line"), geometricIdentifierEnd(word, offset, "lseg"));
            return nameEnd == word.length() || allowLiteral && nameEnd >= 0 && word.charAt(nameEnd) == '\'' ? index + 1 : -1;
        }

        /** Unquoted PostgreSQL names fold to lowercase; quoted names must match the built-in name exactly. */
        private static int geometricIdentifierEnd(final String word, final int offset, final String name) {
            if (offset >= word.length()) {
                return -1;
            }

            final boolean quoted = word.charAt(offset) == '"';
            final int nameStart = offset + (quoted ? 1 : 0);
            final int nameEnd = nameStart + name.length();

            // Unicode case folding would also match unrelated SQL identifiers containing dotless i or long s.
            if (!word.regionMatches(!quoted, nameStart, name, 0, name.length())
                    || (quoted ? nameEnd >= word.length() || word.charAt(nameEnd) != '"' : !SqlParser.isAsciiWord(word, nameStart, nameEnd))) {
                return -1;
            }

            final int identifierEnd = nameEnd + (quoted ? 1 : 0);
            return identifierEnd == word.length() || word.charAt(identifierEnd) == '.' || word.charAt(identifierEnd) == '\'' ? identifierEnd : -1;
        }

        /**
         * Builds matching-parenthesis indexes at most once; never rescans nested expression suffixes.
         *
         * @param opening the index of a {@code (} word
         * @return the index of the matching {@code )}, or {@code 0} if {@code opening} has none (callers therefore
         *         require a result greater than {@code opening})
         * @throws IllegalArgumentException if scanning a split MyBatis binding encounters a standalone bracket
         *         group whose first non-whitespace {@code ':'} or {@code '?'} is followed by an unpaired UTF-16 surrogate
         */
        private int closingParenthesis(final int opening) {
            if (closingParentheses == null) {
                final int size = words.size();
                closingParentheses = new int[size];
                // Until a group closes, its slot can hold the enclosing group's opening index.
                int top = -1;

                for (int i = 0; i < size; i++) {
                    if (isCommentOrSpaceToken(words.get(i))) {
                        continue;
                    }

                    final int bindingEnd = splitIbatisBindingEnd(i);

                    if (bindingEnd > i) {
                        i = bindingEnd;
                        continue;
                    }

                    final String word = words.get(i);

                    if (word.equals("(")) {
                        closingParentheses[i] = top;
                        top = i;
                    } else if (word.equals(")") && top >= 0) {
                        final int open = top;
                        top = closingParentheses[open];
                        closingParentheses[open] = i;
                    }
                }

                // Unmatched openings use the same zero sentinel as non-parenthesis tokens.
                while (top >= 0) {
                    final int open = top;
                    top = closingParentheses[open];
                    closingParentheses[open] = 0;
                }
            }

            return closingParentheses[opening];
        }

        /**
         * Skips consecutive array-subscript groups ({@code [...]} emitted as separate tokens inside brackets or
         * as single closed bracket tokens outside brackets) so a trailing {@code ::line}/{@code ::lseg} cast is found.
         */
        private int skipSubscripts(int index, final int end) {
            while (index >= 0 && index < end) {
                final String word = words.get(index);
                if (word.equals("[")) {
                    final int close = closingBracket(index);
                    if (close <= index || close >= end) {
                        return -1;
                    }
                    index = nextNonCommentWord(words, close + 1);
                } else if (word.length() > 1 && word.charAt(0) == '[' && word.charAt(word.length() - 1) == ']') {
                    index = nextNonCommentWord(words, index + 1);
                } else {
                    return index;
                }
            }
            return index;
        }

        private int closingBracket(final int opening) {
            if (closingBrackets == null) {
                final int size = words.size();
                closingBrackets = new int[size];
                int top = -1;

                for (int i = 0; i < size; i++) {
                    if (isCommentOrSpaceToken(words.get(i))) {
                        continue;
                    }

                    final int bindingEnd = splitIbatisBindingEnd(i);

                    if (bindingEnd > i) {
                        i = bindingEnd;
                        continue;
                    }

                    final String word = words.get(i);

                    if (word.equals("[")) {
                        closingBrackets[i] = top;
                        top = i;
                    } else if (word.equals("]") && top >= 0) {
                        final int open = top;
                        top = closingBrackets[open];
                        closingBrackets[open] = i;
                    }
                }

                while (top >= 0) {
                    final int open = top;
                    top = closingBrackets[open];
                    closingBrackets[open] = 0;
                }
            }

            return closingBrackets[opening];
        }

        /**
         * Returns the last token of a split MyBatis binding, or the input index for an ordinary token.
         *
         * @throws IllegalArgumentException if an incomplete MyBatis token is a standalone bracket group whose
         *         first non-whitespace {@code ':'} or {@code '?'} is followed by an unpaired UTF-16 surrogate
         */
        private int splitIbatisBindingEnd(final int start) {
            if (!mayHoldIbatis || bracketKinds != null && bracketKinds[start] == QUALIFIED_BRACKET) {
                return start;
            }

            final String word = words.get(start);

            if (word.indexOf(LEFT_OF_IBATIS_NAMED_PARAMETER) < 0 || isQuotedToken(word) || !endsInUnclosedIbatisMarker(word)) {
                return start;
            }

            for (int i = start + 1, size = words.size(); i < size; i++) {
                final String next = words.get(i);

                // Mirrors the constructor's join: the first '}' outside quoted text closes the binding.
                final int braceIndex = findIbatisContinuationClosingBraceIndex(next);

                if (braceIndex == MALFORMED_IBATIS_MARKER) {
                    return size - 1; // the constructor rejects it
                }

                // A closing token can immediately open a chained split binding (e.g. "}#{" in "#{ a }#{ b, x = ? }").
                // Continue scanning until a token closes without leaving another marker open, matching the constructor.
                if (braceIndex >= 0 && !endsInUnclosedIbatisMarker(next, braceIndex + 1)) {
                    return i;
                }
            }

            return words.size() - 1; // The constructor reports the malformed binding itself.
        }
    }

    private static boolean isSqlJsonConstructor(final String word) {
        return switch (word.length()) {
            case 4 -> matchesAsciiKeyword(word, 0, 4, "JSON");
            case 10 -> matchesAsciiKeyword(word, 0, 10, "JSON_ARRAY");
            case 11 -> matchesAsciiKeyword(word, 0, 11, "JSON_OBJECT") || matchesAsciiKeyword(word, 0, 11, "JSON_SCALAR");
            case 13 -> matchesAsciiKeyword(word, 0, 13, "JSON_ARRAYAGG");
            case 14 -> matchesAsciiKeyword(word, 0, 14, "JSON_OBJECTAGG");
            default -> false;
        };
    }

    private static boolean isSqlStringLiteral(final String word) {
        if (word.isEmpty()) {
            return false;
        }
        final char first = word.charAt(0);
        return first == '\'' || ((first == 'E' || first == 'e' || first == 'N' || first == 'n') && word.length() >= 2 && word.charAt(1) == '\'')
                || SqlParser.startsWithDollarQuoteOpener(word);
    }

    /**
     * Returns whether {@code word} is a separator spelled with a leading {@code '?'} whose marker must be
     * counted unless it stands in operator position.
     *
     * <p>{@code ?-}, {@code ?|}, {@code ?&}, {@code ?#}, {@code ?||} and {@code ?-|} are PostgreSQL
     * geometric and jsonb operators, and longest-match tokenization claims them before a placeholder
     * written against one of them can surface. A JDBC driver sees the leading {@code '?'} of
     * {@code ?-1} or {@code ?||'x'} as a placeholder, so leaving it uncounted makes
     * {@link #parameterCount()} disagree with what the statement will bind. The operand test that decides
     * this uses forward operand state, so {@code a ?- b} keeps its binary operator. Explicit line/lseg
     * literals, constructors and casts also identify unary geometric operators without confusing
     * {@code ?-1} or {@code ?-column} with them.</p>
     *
     * @param word the token or subscript word to classify
     * @return {@code true} if {@code word} is a {@code '?'}-leading compact operator
     */
    private static boolean isCompactQuestionMarkOperator(final String word) {
        return word.length() > 1 && word.charAt(0) == '?' && SqlParser.defaultTokenizerConfig().separators().contains(word);
    }

    /**
     * Checks whether a token can be the left operand of a JSON question-mark operator.
     *
     * @throws IllegalArgumentException if the colon at the start of {@code word} is immediately followed by
     *         an unpaired UTF-16 surrogate
     */
    private static boolean canPrecedeJsonQuestionOperator(final String word) {
        // A bare binding completes an operand. A compact token such as ?|| still needs its
        // right operand, including when looking back past a possible [NOT] MATCH or GLOB.
        if (Strings.isEmpty(word) || word.charAt(word.length() - 1) == _PREFIX_OF_NAMED_PARAMETER || isCompactQuestionMarkOperator(word)) {
            return false;
        }

        final char first = word.charAt(0);

        // The left operand of a JSON existence operator is a value: a column reference (optionally cast,
        // "x::jsonb"), a quoted identifier or literal, a placeholder, or the ")" / "]" closing a
        // sub-expression. A token that begins with operator punctuation ("=", "<>", "+", "||", "->>",
        // "~*", "(", ",", ":=", ...) or ends with ':' ("'k':", "1:", ":") is an operator or separator, so the "?"
        // after it is a positional placeholder. Checking the leading character covers every operator spelling instead of enumerating them.
        // Punctuation-led operands cannot be SQL keywords. Only word operands need the keyword
        // checks; quoted values and closing groups are common around JSON existence operators.
        // A complete bracket-group token is an operand as well: a chained or standalone subscript
        // ("payload['a']['b']", "(payload)['a']") or a bracket-quoted identifier. The bracket-interior lexer
        // emits a lone "[" instead, so the "?" opening "ARRAY[?" stays a placeholder. The END closing a CASE
        // expression is an operand although it is a boundary word elsewhere.
        return first == ')' || first == ']' || first == '}' || first == '?' || first == '_' || first == '"' || first == '`' || first == '\'' || first == '$'
                || first == '.'
                || (first == _PREFIX_OF_NAMED_PARAMETER && ((word.length() > 2 && word.startsWith("::"))
                        || (word.length() >= 2 && SqlParser.isParameterIdentifierStart(namedParameterCodePointAt(word, 1)))))
                || word.startsWith(LEFT_OF_IBATIS_NAMED_PARAMETER) || (first == '[' && word.length() > 1) || equalsAsciiIgnoreCase(word, "END")
                || (startsWithSqlExpressionWord(word) && !isSqlExpressionBoundaryWord(word) && !isPlaceholderLeadingKeyword(word));
    }

    /**
     * Returns {@code true} for keywords (not already covered by {@link #isSqlExpressionBoundaryWord(String)})
     * after which a {@code ?} is always a positional placeholder and never the left operand of a JSON existence
     * operator: clause openers, CASE openers, and operator-like keywords that take a value on their right
     * ({@code INTERVAL ? DAY}, {@code ILIKE ? ESCAPE '!'}, {@code SIMILAR TO ? ...}, MySQL's {@code = BINARY ? COLLATE ...},
     * {@code BINARY} being reserved in MySQL and never a PostgreSQL column name; keywords that are also
     * plausible column names, such as the {@code OF} of {@code AS OF ?} and the {@code ZONE} of
     * {@code AT TIME ZONE ?}, are handled by {@code isContextualPlaceholderKeyword}, and the
     * {@code RANGE}/{@code GROUPS} of a window frame by the classifier's {@code leadsMarkerAsKeyword}).
     * Without this list such a {@code ?} followed by an identifier-like word ({@code DAY}, {@code ESCAPE}, an alias)
     * would be dropped from the parameter count. {@code VALUES} is not listed: it is also a plausible column name, so
     * the classifier's {@code leadsMarkerAsKeyword} decides it from context.
     */
    private static boolean isPlaceholderLeadingKeyword(final String word) {
        // Length dispatch avoids testing every keyword for identifiers, punctuation and quoted text.
        // Only words not already excluded by isSqlExpressionBoundaryWord need to be listed here.
        return switch (word.length()) {
            case 2 -> equalsAsciiIgnoreCase(word, "TO");
            case 3 -> equalsAsciiIgnoreCase(word, "SET") || equalsAsciiIgnoreCase(word, "DIV") || equalsAsciiIgnoreCase(word, "MOD");
            case 4 -> equalsAsciiIgnoreCase(word, "CASE");
            case 5 -> equalsAsciiIgnoreCase(word, "ILIKE") || equalsAsciiIgnoreCase(word, "RLIKE");
            case 6 -> equalsAsciiIgnoreCase(word, "SELECT") || equalsAsciiIgnoreCase(word, "REGEXP") || equalsAsciiIgnoreCase(word, "ESCAPE")
                    || equalsAsciiIgnoreCase(word, "BINARY");
            case 8 -> equalsAsciiIgnoreCase(word, "INTERVAL");
            default -> false;
        };
    }

    /**
     * Returns {@code true} if {@code word} ends with a qualification dot ({@code "."}, {@code "t."}, <code>"}."</code>),
     * as opposed to a trailing-decimal numeric literal such as {@code "1."}.
     */
    private static boolean isQualificationDotToken(final String word) {
        final int len = word.length();
        if (len == 0 || word.charAt(len - 1) != '.') {
            return false;
        }
        if (len == 1) {
            return true;
        }
        for (int i = 0; i < len - 1; i++) {
            final char ch = word.charAt(i);
            if (ch < '0' || ch > '9') {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns {@code true} for value-taking keywords that are also plausible column names, and so lead a
     * placeholder only in the position where they act as keywords: the {@code OF} of a temporal/flashback
     * {@code AS OF ?} ({@code FOR SYSTEM_TIME AS OF ?}), the Oracle flashback point types in
     * {@code AS OF TIMESTAMP ?} and {@code AS OF SCN ?}, and the Firebird/Informix row-skip count after a
     * {@code FIRST} count ({@code SELECT FIRST ? SKIP ? id}) or right after {@code SELECT}. Elsewhere,
     * {@code of ? 'key'}, {@code timestamp ? 'key'} and {@code skip ? 'key'} stay JSON existence tests on such
     * columns. {@code SELECT skip ? x} is ambiguous: the {@code ?} is read as a JSON operator when a string literal
     * (including a prefixed one such as {@code E'key'} or {@code N'key'}, or a PostgreSQL dollar-quoted one such as
     * {@code $$key$$} or {@code $tag$key$tag$}) follows it ({@code SELECT SKIP ? 'constant'}
     * is rarely written), or when the statement contains a named or MyBatis marker anywhere
     * ({@code SELECT skip ? :key}, {@code SELECT skip ? lower(:key)}), since such a statement cannot also carry
     * positional bindings; otherwise ({@code SELECT SKIP ? id}) it is the Firebird row-skip binding.
     * Likewise {@code ZONE} leads a placeholder only in {@code AT TIME ZONE ?}; {@code zone ? 'k'} tests a jsonb column
     * of that name, and MySQL's {@code XOR} leads one only after a left operand ({@code a = 1 XOR ?}), while
     * {@code SELECT xor ? 'k'} and {@code SELECT t. xor ? 'k'} test a column named {@code xor}. The window-frame units
     * {@code RANGE} and {@code GROUPS}, {@code VALUES} and the {@code KEY} and {@code VALUE} of a JSON object entry
     * need the token stream and are handled by the classifier ({@code leadsMarkerAsKeyword}).
     *
     * @param wordBeforePrevious the non-comment word before {@code previousWord}
     * @param previousWord the non-comment word directly before the marker
     * @param marker the question-mark token ({@code ?} or a compact spelling such as {@code ?|})
     * @param nextWord the non-comment word directly after the marker (empty if none)
     * @param classifier the current token stream, consulted only to resolve an ambiguous {@code SELECT skip ?}
     * @return {@code true} if {@code previousWord} acts as a keyword here, so the marker is a placeholder
     */
    private static boolean isContextualPlaceholderKeyword(final String wordBeforePrevious, final String previousWord, final String marker,
            final String nextWord, final QuestionMarkClassifier classifier) {
        if (equalsAsciiIgnoreCase(previousWord, "XOR")) {
            // MySQL's logical XOR takes a value on its right only after a left operand ("a = 1 XOR ?", "? XOR ?"). Where an
            // operand is expected instead ("SELECT xor ? 'key'", "WHERE xor ? 'key'", "SELECT t. xor ? 'key'"), the word names
            // a PostgreSQL column. A qualification dot ("t." or ".") introduces a column name, not a left operand.
            return isXorOperatorAfter(wordBeforePrevious);
        }

        if (equalsAsciiIgnoreCase(previousWord, "SKIP")) {
            // PostgreSQL jsonb/geometric operators (?|, ?&, ?#, ?-|) apply to a column named "skip", not Firebird SKIP.
            if (marker.equals("?|") || marker.equals("?&") || marker.equals("?#") || marker.equals("?-|")) {
                return false;
            }

            if (equalsAsciiIgnoreCase(wordBeforePrevious, "SELECT")) {
                return !isStringLiteralToken(nextWord) && !SqlParser.startsWithDollarQuoteOpener(nextWord) && !classifier.containsNamedMarker();
            }

            return QuestionMarkClassifier.isRowLimitMarker(wordBeforePrevious) || wordBeforePrevious.equals(")") || wordBeforePrevious.endsWith("}")
                    || (!wordBeforePrevious.isEmpty() && Character.isDigit(wordBeforePrevious.charAt(0)));
        }

        return isTemporalPlaceholderKeyword(wordBeforePrevious, previousWord);
    }

    private static boolean isTemporalPlaceholderKeyword(final String wordBeforePrevious, final String previousWord) {
        if (equalsAsciiIgnoreCase(previousWord, "OF")) {
            return equalsAsciiIgnoreCase(wordBeforePrevious, "AS");
        }

        if (equalsAsciiIgnoreCase(previousWord, "ZONE")) {
            return equalsAsciiIgnoreCase(wordBeforePrevious, "TIME");
        }

        return equalsAsciiIgnoreCase(wordBeforePrevious, "OF")
                && (equalsAsciiIgnoreCase(previousWord, "TIMESTAMP") || equalsAsciiIgnoreCase(previousWord, "SCN"));
    }

    private static boolean isXorOperatorAfter(final String left) {
        return !isQualificationDotToken(left) && canPrecedeJsonQuestionOperator(left);
    }

    /**
     * Returns {@code true} if the token holds a named ({@code :name}) or MyBatis ({@code #{...}}) marker that the
     * constructor would convert: the same pre-filters and unquoted-marker scanners, so quoted text, casts
     * ({@code ::int}) and qualified names are not mistaken for markers, and an empty or blank {@code #{}} (kept as
     * text) is not a marker.
     *
     * @param words the source tokens
     * @param index the index of the token to inspect in {@code words}
     * @param chainedSubscript whether the token continues an identifier-rooted subscript chain
     * @param followsClosedValue whether the token directly continues a token ending with a closing quote,
     *        parenthesis or bracket, as {@link #followsClosedValueToken(List, int, IntList)} reports
     * @return {@code true} if the token holds a named or MyBatis marker
     * @throws IllegalArgumentException if a prospective colon-style marker is followed or preceded by an unpaired UTF-16
     *         surrogate, or the token is a standalone bracket group whose first non-whitespace {@code ':'} or
     *         {@code '?'} is followed by one
     */
    private static boolean containsNamedOrIbatisMarker(final List<String> words, final int index, final boolean chainedSubscript,
            final boolean followsClosedValue) {
        final String token = words.get(index);

        if (mayContainIbatisParameter(token, chainedSubscript)) {
            for (final int markerIndex : findUnquotedIbatisMarkerIndexes(token)) {
                if (!isBlankIbatisMarker(words, index, markerIndex)) {
                    return true;
                }
            }
        }

        if (mayContainNamedParameter(token, chainedSubscript)) {
            // The constructor's extraction loop starts at offset 0 and only advances it past an accepted
            // marker, so the first accepted candidate is found with the same boundary test.
            for (final int markerIndex : findUnquotedNamedParameterMarkerIndexes(token)) {
                if (isNamedParameterStart(token, markerIndex, 0, followsClosedValue)) {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Returns {@code true} if the <code>#{</code> at {@code markerIndex} of {@code words[index]} is closed with empty or blank
     * content (apart from block and dash-line comments), which the constructor keeps as text and does not bind.
     * The closing <code>'}'</code> is looked up as the constructor does: in the same token, or else in the following tokens
     * it would join ({@code #{ }} is split by the tokenizer). A malformed or unclosed marker is not blank.
     */
    private static boolean isBlankIbatisMarker(final List<String> words, final int index, final int markerIndex) {
        final String token = words.get(index);
        final int closingIndex = findIbatisClosingBraceIndex(token, markerIndex + 2);

        if (closingIndex >= 0) {
            return isBlankOrCommentRange(token, markerIndex + 2, closingIndex);
        }

        if (closingIndex == MALFORMED_IBATIS_MARKER || !isBlankOrCommentRange(token, markerIndex + 2, token.length())) {
            return false;
        }

        for (int k = index + 1, size = words.size(); k < size; k++) {
            final String nextWord = words.get(k);
            final int braceIndex = findIbatisContinuationClosingBraceIndex(nextWord);

            if (braceIndex >= 0) {
                return isBlankOrCommentRange(nextWord, 0, braceIndex);
            }

            if (braceIndex == MALFORMED_IBATIS_MARKER || !isBlankOrCommentRange(nextWord, 0, nextWord.length())) {
                return false;
            }
        }

        return false;
    }

    private static boolean isBlankOrCommentRange(final String text, final int fromIndex, final int toIndex) {
        for (int i = fromIndex; i < toIndex; i++) {
            final char ch = text.charAt(i);
            if (isWhitespaceOrSpaceChar(ch)) {
                continue;
            }
            // Mirror extractIbatisNamedParameter: block and dash-line comments inside #{...} are inert.
            if (ch == '/' || ch == '-') {
                final int commentEnd = commentEndAt(text, i, toIndex);
                if (commentEnd > i) {
                    i = commentEnd - 1;
                    continue;
                }
            }
            return false;
        }

        return true;
    }

    /**
     * Returns {@code true} if {@code word} is a string literal, optionally with a prefix made of letters, digits,
     * {@code _} and {@code &} that starts with neither a digit nor {@code &} ({@code 'a'}, {@code E'a'}, {@code N'a'},
     * {@code U&'a'}, {@code _utf8mb4'a'}).
     */
    private static boolean isStringLiteralToken(final String word) {
        final int quote = word.indexOf('\'');

        if (quote < 0) {
            return false;
        }

        for (int k = 0; k < quote; k++) {
            final char ch = word.charAt(k);

            if (!(Character.isLetterOrDigit(ch) || ch == '_' || (ch == '&' && k > 0))) {
                return false;
            }
        }

        return quote == 0 || !Character.isDigit(word.charAt(0));
    }

    /**
     * Checks whether a token can be the right operand of a JSON question-mark operator
     * after a value. Callers must distinguish a pagination marker such as {@code OFFSET ? ROWS}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ParsedSql.canFollowJsonQuestionOperator("lower"); // true for doc ? lower(:key)
     * ParsedSql.canFollowJsonQuestionOperator("FROM");  // false for SELECT ? FROM t
     * ParsedSql.canFollowJsonQuestionOperator("ROWS");  // true when ROWS names a column
     * }</pre>
     *
     * @param word the first token after the question mark; may be {@code null} or empty
     * @return {@code true} if the token can start the key expression, or {@code false} if {@code word} is {@code null},
     *         empty, or cannot follow a JSON question-mark operator
     * @throws IllegalArgumentException if the colon at the start of {@code word} is immediately followed by
     *         an unpaired UTF-16 surrogate
     */
    @Internal
    public static boolean canFollowJsonQuestionOperator(final String word) {
        try {
            return canFollowJsonQuestionOperatorInternal(word);
        } catch (final MalformedMarkerException e) {
            // Do not leak the private MalformedMarkerException subtype through a public entry point.
            throw new IllegalArgumentException(e.getMessage());
        }
    }

    private static boolean canFollowJsonQuestionOperatorInternal(final String word) {
        if (Strings.isEmpty(word)) {
            return false;
        }

        final char firstChar = word.charAt(0);

        // PostgreSQL's JSON existence operator accepts any text-valued expression on its right,
        // including column references and function calls such as "payload ? lower(:key)". Requiring
        // a literal/placeholder here misclassifies the operator as a JDBC placeholder and then
        // falsely reports mixed parameter styles when the expression contains a named parameter.
        if (word.equals(SK.QUESTION_MARK) || isCompactQuestionMarkOperator(word) || firstChar == '\'' || firstChar == '"' || firstChar == '`'
                || firstChar == '$' || firstChar == '(' || firstChar == '['
                || (firstChar == _PREFIX_OF_NAMED_PARAMETER && word.length() >= 2 && SqlParser.isParameterIdentifierStart(namedParameterCodePointAt(word, 1)))
                || word.startsWith(LEFT_OF_IBATIS_NAMED_PARAMETER)) {
            return true;
        }

        if (!startsWithSqlExpressionWord(word)) {
            return false;
        }

        // The statement tokenizer keeps a keyword glued to a following quote in one token ("THEN'a'", "COLLATE'x'",
        // "AS`x`"), while the subscript lexer splits it; judge such a token by its leading word. A typed or prefixed
        // literal ("E'k'", "text'k'", "_utf8mb4'k'") still follows, since its prefix is no keyword. Only a prefix as
        // long as the longest keyword tested below can be one, so the scan is bounded.
        final int quote = firstQuoteIndex(word, Math.min(word.length(), 10));
        final String head = quote > 0 ? word.substring(0, quote) : word;

        return (!isSqlExpressionBoundaryWord(head) || isRowKeyword(head)) && !isReservedClauseWord(head);
    }

    /**
     * Returns {@code true} for reserved words that continue a statement but can never start the right operand of a
     * {@code ?} operator: {@code COLLATE}, {@code INTO}, {@code WINDOW} (reserved in PostgreSQL) and the join words
     * {@code INNER}, {@code CROSS}, {@code FULL}, {@code NATURAL}, {@code OUTER} (not usable as PostgreSQL column names).
     * A {@code ?} before one of them ({@code name = _utf8mb4 ? COLLATE utf8mb4_bin}) is a placeholder. {@code LEFT} and
     * {@code RIGHT} are not listed: they also name functions ({@code doc ? left(name, 2)}).
     */
    private static boolean isReservedClauseWord(final String word) {
        return switch (word.length()) {
            case 4 -> equalsAsciiIgnoreCase(word, "INTO") || equalsAsciiIgnoreCase(word, "FULL");
            case 5 -> equalsAsciiIgnoreCase(word, "INNER") || equalsAsciiIgnoreCase(word, "CROSS") || equalsAsciiIgnoreCase(word, "OUTER");
            case 6 -> equalsAsciiIgnoreCase(word, "WINDOW");
            case 7 -> equalsAsciiIgnoreCase(word, "COLLATE") || equalsAsciiIgnoreCase(word, "NATURAL");
            default -> false;
        };
    }

    private static boolean isRowKeyword(final String word) {
        return equalsAsciiIgnoreCase(word, "FIRST") || equalsAsciiIgnoreCase(word, "LAST") || equalsAsciiIgnoreCase(word, "NEXT")
                || equalsAsciiIgnoreCase(word, "ROW") || equalsAsciiIgnoreCase(word, "ROWS");
    }

    private static boolean isSqlExpressionBoundaryWord(final String word) {
        // Length dispatch avoids testing every keyword for identifiers, punctuation and quoted text.
        return switch (word.length()) {
            case 2 -> equalsAsciiIgnoreCase(word, "OR") || equalsAsciiIgnoreCase(word, "ON") || equalsAsciiIgnoreCase(word, "AS")
                    || equalsAsciiIgnoreCase(word, "IS") || equalsAsciiIgnoreCase(word, "IN") || equalsAsciiIgnoreCase(word, "BY");
            case 3 -> equalsAsciiIgnoreCase(word, "AND") || equalsAsciiIgnoreCase(word, "XOR") || equalsAsciiIgnoreCase(word, "FOR")
                    || equalsAsciiIgnoreCase(word, "END") || equalsAsciiIgnoreCase(word, "NOT") || equalsAsciiIgnoreCase(word, "ASC")
                    || equalsAsciiIgnoreCase(word, "ROW") || equalsAsciiIgnoreCase(word, "TOP") || equalsAsciiIgnoreCase(word, "ALL")
                    || equalsAsciiIgnoreCase(word, "ANY");
            case 4 -> equalsAsciiIgnoreCase(word, "FROM") || equalsAsciiIgnoreCase(word, "JOIN") || equalsAsciiIgnoreCase(word, "WHEN")
                    || equalsAsciiIgnoreCase(word, "THEN") || equalsAsciiIgnoreCase(word, "ELSE") || equalsAsciiIgnoreCase(word, "LIKE")
                    || equalsAsciiIgnoreCase(word, "DESC") || equalsAsciiIgnoreCase(word, "LAST") || equalsAsciiIgnoreCase(word, "ROWS")
                    || equalsAsciiIgnoreCase(word, "ONLY") || equalsAsciiIgnoreCase(word, "NEXT") || equalsAsciiIgnoreCase(word, "SOME");
            case 5 -> equalsAsciiIgnoreCase(word, "WHERE") || equalsAsciiIgnoreCase(word, "GROUP") || equalsAsciiIgnoreCase(word, "ORDER")
                    || equalsAsciiIgnoreCase(word, "LIMIT") || equalsAsciiIgnoreCase(word, "FETCH") || equalsAsciiIgnoreCase(word, "UNION")
                    || equalsAsciiIgnoreCase(word, "MINUS") || equalsAsciiIgnoreCase(word, "USING") || equalsAsciiIgnoreCase(word, "NULLS")
                    || equalsAsciiIgnoreCase(word, "FIRST");
            case 6 -> equalsAsciiIgnoreCase(word, "HAVING") || equalsAsciiIgnoreCase(word, "OFFSET") || equalsAsciiIgnoreCase(word, "EXCEPT");
            case 7 -> equalsAsciiIgnoreCase(word, "BETWEEN");
            case 8 -> equalsAsciiIgnoreCase(word, "DISTINCT");
            case 9 -> equalsAsciiIgnoreCase(word, "RETURNING") || equalsAsciiIgnoreCase(word, "INTERSECT");
            default -> false;
        };
    }

    /**
     * Returns the index of the <code>'}'</code> in {@code token} that closes a MyBatis marker whose content (or, for a
     * token that continues a split marker, whose remaining content) starts at {@code fromIndex}; {@code -1} if the
     * token holds none; or {@link #MALFORMED_IBATIS_MARKER} if the marker cannot be closed: a quoted region in it is
     * not closed within the token (or the backslash-escape readings disagree on where it ends), another
     * <code>"#{"</code> opens before the <code>'}'</code>, or a complete dollar-quoted literal ({@code $$...$$},
     * {@code $tag$...$tag$}) starts in it, since a brace inside such a literal could not close a MyBatis parameter.
     * Quoted regions ({@code '}, {@code "}, {@code `}) and block and dash-line comments are skipped, so a
     * <code>'}'</code> inside them never closes the marker.
     *
     * @param token the token holding the marker or continuing it
     * @param fromIndex the index right after the marker's <code>"#{"</code>, or {@code 0} for a continuation token
     * @return the closing brace index, {@code -1}, or {@link #MALFORMED_IBATIS_MARKER}
     */
    private static int findIbatisClosingBraceIndex(final String token, final int fromIndex) {
        SqlParser.QuoteScanMemo quotes = null;
        for (int k = fromIndex, len = token.length(); k < len; k++) {
            final char ch = token.charAt(k);

            if (ch == '}') {
                return k;
            } else if (ch == '$') {
                quotes = SqlParser.quoteMemoAt(token, k, quotes);
                if (SqlParser.parameterDollarQuoteEnd(token, k, quotes) > 0) {
                    // A brace inside a SQL literal cannot close a MyBatis parameter.
                    return MALFORMED_IBATIS_MARKER;
                }
            } else if (ch == '#' && k + 1 < len && token.charAt(k + 1) == '{') {
                return MALFORMED_IBATIS_MARKER;
            } else if (isQuoteChar(ch)) {
                quotes = SqlParser.quoteMemoAt(token, k, quotes);
                final int quoteEnd = skipQuotedRegion(token, k, true, quotes);

                if (quoteEnd >= len || quoteEnd != skipQuotedRegion(token, k, false, quotes)) {
                    return MALFORMED_IBATIS_MARKER;
                }

                k = quoteEnd;
            } else if (ch == '/' || ch == '-') {
                k = Math.max(k, commentEndAt(token, k, len) - 1);
            }
        }

        return -1;
    }

    /**
     * Returns the index of the <code>'}'</code> that closes a split MyBatis marker in {@code token}, a token that continues
     * it, as {@link #findIbatisClosingBraceIndex(String, int)} does from the token's start. A comment or whitespace token
     * never closes the marker ({@code -1}). A token that starts with a quote is a standalone literal or quoted
     * identifier, never part of a property path (unlike the {@code ['k']} of {@code map['k']}), so it makes the marker
     * malformed ({@link #MALFORMED_IBATIS_MARKER}).
     */
    private static int findIbatisContinuationClosingBraceIndex(final String token) {
        if (isCommentOrSpaceToken(token)) {
            return -1;
        }

        return isQuoteChar(token.charAt(0)) || SqlParser.startsWithDollarQuoteOpener(token) ? MALFORMED_IBATIS_MARKER : findIbatisClosingBraceIndex(token, 0);
    }

    /**
     * Returns {@code true} if the constructor would continue a MyBatis marker of {@code token} into the following
     * tokens: walking its unquoted markers in order, as the constructor does, one of them has no closing <code>'}'</code>
     * in the token (<code>#{ name</code>, <code>#{a}#{ b</code>). A token whose markers all close, or one that holds a malformed
     * marker the constructor rejects, returns {@code false}.
     */
    private static boolean endsInUnclosedIbatisMarker(final String token) {
        return endsInUnclosedIbatisMarker(token, 0);
    }

    private static boolean endsInUnclosedIbatisMarker(final String token, final int fromIndex) {
        if (fromIndex >= token.length() || token.indexOf(LEFT_OF_IBATIS_NAMED_PARAMETER, fromIndex) < 0) {
            return false;
        }

        int from = fromIndex;

        for (final int marker : findUnquotedIbatisMarkerIndexes(token)) {
            if (marker < from) {
                continue;
            }

            final int closingIndex = findIbatisClosingBraceIndex(token, marker + 2);

            if (closingIndex < 0) {
                return closingIndex == -1;
            }

            from = closingIndex + 1;
        }

        return false;
    }

    /**
     * Returns {@code true} if {@code index} lies inside a bracket group of {@code token} that opens before it and is
     * still open there. Brackets inside quoted regions and block or dash-line comments are ignored, and a group closed
     * earlier in the token ({@code #{a[0]}#{b }}) does not count.
     */
    private static boolean isInsideOpenBracketGroup(final String token, final int index) {
        int depth = 0;
        SqlParser.QuoteScanMemo quotes = null;

        for (int k = 0; k < index; k++) {
            final char ch = token.charAt(k);

            if (ch == '[') {
                depth++;
            } else if (ch == ']') {
                depth = Math.max(0, depth - 1);
            } else if (ch == '$') {
                quotes = SqlParser.quoteMemoAt(token, k, quotes);
                final int after = SqlParser.parameterDollarQuoteRunEnd(token, k, quotes);
                if (after > 0) {
                    k = after - 1;
                }
            } else if (isQuoteChar(ch)) {
                quotes = SqlParser.quoteMemoAt(token, k, quotes);
                k = skipQuotedRegion(token, k, true, quotes);
            } else if (ch == '/' || ch == '-') {
                k = Math.max(k, commentEndAt(token, k, index) - 1);
            }
        }

        return depth > 0;
    }

    /**
     * Extracts the property name of a MyBatis inline parameter, {@code propertyName [':' jdbcType] [',' attributes]}:
     * the name ends at the first unquoted comma or colon, so {@code #{id:BIGINT}} and
     * {@code #{name:VARCHAR,javaType=String}} bind {@code id} and {@code name}. A comment that the content still holds
     * is no part of the name. Reads the content range directly
     * so name extraction creates no additional String containing the discarded metadata. The caller may
     * already have materialized the complete marker when joining multiple tokens.
     *
     * @return the property name, {@code null} for content that is blank apart from comments, or an empty String for a
     *         marker with no name before its comma or colon (which the caller rejects)
     * @throws IllegalArgumentException if the name contains an unpaired UTF-16 surrogate or an invisible
     *         identifier-ignorable character (see {@link #checkVisibleNameCodePoint})
     */
    private static String extractIbatisNamedParameter(final String token, final int start, final int end) {
        SqlParser.QuoteScanMemo quotes = null;
        StringBuilder uncommented = null; // the text before segmentStart, once a comment was removed from it
        int segmentStart = start;
        int nameEnd = end;

        for (int index = start; index < end; index++) {
            final char ch = token.charAt(index);

            if (isQuoteChar(ch)) {
                // A quoted map key can contain either metadata delimiter. Use the same quote
                // boundaries as the closing-brace scan, then validate the complete property below.
                quotes = SqlParser.quoteMemoAt(token, index, quotes);
                index = skipQuotedRegion(token, index, true, quotes);
            } else if (ch == '/' || ch == '-') {
                // Quotes and metadata delimiters inside a comment (#{/* ' */id:VARCHAR}, #{/* : */id:VARCHAR}) are text.
                final int commentEnd = commentEndAt(token, index, end);

                if (commentEnd > index) {
                    if (uncommented == null) {
                        uncommented = new StringBuilder(end - start);
                    }
                    uncommented.append(token, segmentStart, index).append(' ');
                    segmentStart = commentEnd;
                    index = commentEnd - 1;
                }
            } else if (ch == SK._COMMA || ch == _PREFIX_OF_NAMED_PARAMETER) {
                nameEnd = index;
                break;
            }
        }

        final String text = uncommented == null ? token : uncommented.append(token, segmentStart, nameEnd).toString();
        int from = uncommented == null ? start : 0;
        int to = uncommented == null ? nameEnd : text.length();

        // Strip ASCII and Unicode spaces (including NBSP/U+2007/U+202F) without discarding control
        // characters such as U+0000, which checkVisibleNameCodePoint must still reject.
        while (from < to && isWhitespaceOrSpaceChar(text.charAt(from))) {
            from++;
        }

        while (to > from && isWhitespaceOrSpaceChar(text.charAt(to - 1))) {
            to--;
        }

        if (from == to) {
            return nameEnd == end ? null : Strings.EMPTY;
        }

        for (int index = from; index < to;) {
            final int codePoint = namedParameterCodePointAt(text, index);
            checkVisibleNameCodePoint(text, from, index, codePoint);
            index += Character.charCount(codePoint);
        }

        return text.substring(from, to);
    }

    static boolean isNamedParameterIdentifierPart(final int codePoint) {
        return codePoint == '_' || Character.isUnicodeIdentifierPart(codePoint);
    }

    // Some format characters can continue an identifier but cannot appear in a binding name. Joiners
    // are meaningful in several scripts. Builders must preserve them both when emitting and reading names.
    static boolean isInvisibleParameterCharacter(final int codePoint) {
        return Character.isIdentifierIgnorable(codePoint) && codePoint != 0x200C && codePoint != 0x200D;
    }

    /**
     * Reads a complete UTF-16 code point at a prospective parameter-name position.
     *
     * @throws IllegalArgumentException if the character at {@code index} is a low surrogate or a high surrogate
     *         without a following low surrogate
     */
    private static int namedParameterCodePointAt(final String token, final int index) {
        final char first = token.charAt(index);

        // Character.codePointAt deliberately returns an isolated surrogate as an integer. Reject it
        // explicitly so malformed UTF-16 cannot become an invisible or unbindable parameter name.
        if (Character.isHighSurrogate(first)) {
            if (index + 1 >= token.length() || !Character.isLowSurrogate(token.charAt(index + 1))) {
                throw new MalformedMarkerException("Malformed parameter marker: unpaired high surrogate");
            }

            return Character.toCodePoint(first, token.charAt(index + 1));
        }

        if (Character.isLowSurrogate(first)) {
            throw new MalformedMarkerException("Malformed parameter marker: unpaired low surrogate");
        }

        return first;
    }

    /**
     * Reads a complete UTF-16 code point immediately before a parameter marker.
     *
     * @throws IllegalArgumentException if the character before {@code index} is a high surrogate or a low surrogate
     *         without a preceding high surrogate
     */
    private static int namedParameterCodePointBefore(final String token, final int index) {
        final char last = token.charAt(index - 1);

        if (Character.isLowSurrogate(last)) {
            if (index < 2 || !Character.isHighSurrogate(token.charAt(index - 2))) {
                throw new MalformedMarkerException("Malformed parameter marker: unpaired low surrogate before the marker");
            }

            return Character.toCodePoint(token.charAt(index - 2), last);
        }

        if (Character.isHighSurrogate(last)) {
            throw new MalformedMarkerException("Malformed parameter marker: unpaired high surrogate before the marker");
        }

        return last;
    }

    /**
     * Throws if the code point at {@code index} of {@code text}, inside a parameter name that starts at
     * {@code nameStart}, is one that {@link Character#isUnicodeIdentifierPart(int)} accepts although it is invisible:
     * an identifier-ignorable format or control character ({@code U+200B}, {@code U+FEFF}, {@code U+00AD}, C0/C1
     * controls). Such a character would silently become part of the bound name ({@code :id<U+200B>} bound
     * {@code "id<U+200B>"}, which no caller-supplied {@code "id"} matches). The zero-width (non-)joiners
     * {@code U+200C} and {@code U+200D}, which some scripts need inside words, are allowed.
     *
     * @param text the text holding the name
     * @param nameStart the index of the name's first character in {@code text}
     * @param index the index of the code point to check
     * @param codePoint the code point at {@code index}
     * @throws IllegalArgumentException if {@code codePoint} is such an invisible character
     */
    private static void checkVisibleNameCodePoint(final String text, final int nameStart, final int index, final int codePoint) {
        if (isInvisibleParameterCharacter(codePoint)) {
            throw new MalformedMarkerException(String.format("Malformed named parameter: invisible character U+%04X %s", codePoint,
                    index == nameStart ? "at the start of the name" : "after \"" + text.substring(nameStart, index) + "\""));
        }
    }

    /**
     * A malformed parameter marker detected by a helper that sees only a token. The entry points that know the SQL
     * ({@link #newInstance(String)} and {@link #subscriptOpeningOffsets(String, SqlParser.Tokenizer)}) rethrow it as a
     * plain {@link IllegalArgumentException} whose message also names the SQL.
     */
    private static final class MalformedMarkerException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        MalformedMarkerException(final String message) {
            super(message);
        }
    }

    /** Rethrows a {@link MalformedMarkerException} with the SQL it was found in. */
    private static IllegalArgumentException withSql(final MalformedMarkerException e, final String sql) {
        return new IllegalArgumentException(e.getMessage() + " in: " + sql, e);
    }

    private static boolean startsWithSqlExpressionWord(final String word) {
        final int first = word.codePointAt(0);
        return first == '.' || SqlParser.isParameterIdentifierStart(first) || Character.isDigit(first);
    }

    /**
     * Returns the hash code value for this {@code ParsedSql}.
     * The hash code is based on the trimmed original SQL string returned by {@link #originalSql()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ParsedSql a = ParsedSql.parse("SELECT * FROM users WHERE id = :id");
     * ParsedSql b = ParsedSql.parse("  SELECT * FROM users WHERE id = :id  ");
     * // Both trim to the same original SQL, so their hash codes match
     * boolean sameHash = a.hashCode() == b.hashCode();   // true
     * }</pre>
     *
     * @return the hash code value
     */
    @Override
    public int hashCode() {
        // String caches its hash lazily; oversized uncached SQL need not be hashed unless requested.
        return sql.hashCode();
    }

    /**
     * Indicates whether some other object is "equal to" this one.
     * Two {@code ParsedSql} objects are equal if their trimmed original SQL strings
     * (as returned by {@link #originalSql()}) are equal.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ParsedSql a = ParsedSql.parse("SELECT * FROM users WHERE id = :id");
     * ParsedSql b = ParsedSql.parse("  SELECT * FROM users WHERE id = :id  ");
     * ParsedSql c = ParsedSql.parse("SELECT * FROM users WHERE id = :otherId");
     *
     * boolean eq = a.equals(b);                    // true (same trimmed original SQL)
     * boolean ne = a.equals(c);                    // false (different parameter name)
     * boolean notString = a.equals("SELECT ...");  // false (not a ParsedSql)
     * }</pre>
     *
     * @param obj the reference object with which to compare
     * @return {@code true} if this object equals the obj argument; {@code false} otherwise
     */
    @Override
    public boolean equals(final Object obj) {
        return obj == this || obj instanceof final ParsedSql other && sql.equals(other.sql);
    }

    /**
     * Returns a string representation of this {@code ParsedSql}.
     * The string contains both the original SQL and the parameterized SQL.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = :id");
     * String s = parsed.toString();
     * // "{sql=SELECT * FROM users WHERE id = :id, parameterizedSql=SELECT * FROM users WHERE id = ?}"
     * }</pre>
     *
     * @return a string representation of this object
     */
    @Override
    public String toString() {
        return "{sql=" + sql + ", parameterizedSql=" + parameterizedSql + "}";
    }
}
