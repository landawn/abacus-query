/*
 * Copyright (c) 2025, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.landawn.abacus.query;

import static com.landawn.abacus.query.QueryUtil.isAliasIdentifierChar;
import static com.landawn.abacus.query.QueryUtil.stripControlAndSpacePadding;
import static com.landawn.abacus.util.SK._SPACE;

import java.sql.Timestamp;
import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntBinaryOperator;
import java.util.function.IntPredicate;
import java.util.function.Predicate;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.annotation.NonUpdatable;
import com.landawn.abacus.annotation.ReadOnly;
import com.landawn.abacus.annotation.ReadOnlyId;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.logging.Logger;
import com.landawn.abacus.logging.LoggerFactory;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.SqlDialect.IdentifierQuote;
import com.landawn.abacus.query.SqlDialect.ProductInfo;
import com.landawn.abacus.query.SqlDialect.SqlPolicy;
import com.landawn.abacus.query.condition.AbstractCondition;
import com.landawn.abacus.query.condition.Cell;
import com.landawn.abacus.query.condition.Clause;
import com.landawn.abacus.query.condition.ComposableCell;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Join;
import com.landawn.abacus.query.condition.Junction;
import com.landawn.abacus.query.condition.Limit;
import com.landawn.abacus.query.condition.NamedProperty;
import com.landawn.abacus.query.condition.On;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Using;
import com.landawn.abacus.util.Array;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Objectory;
import com.landawn.abacus.util.OperationType;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.query.QueryUtil.ColumnInfo;
import com.landawn.abacus.util.u.Optional;

/**
 * Base class for fluent SQL builders. Provides clause-by-clause construction of SQL statements
 * (SELECT, INSERT, UPDATE, DELETE) with support for:
 * <ul>
 *   <li>Multiple naming policies (snake_case, SCREAMING_SNAKE_CASE, camelCase)</li>
 *   <li>Parameterized ({@code ?}) and named ({@code :name}, {@code #{name}}) parameter styles</li>
 *   <li>Entity class mapping driven by annotations</li>
 *   <li>Joins, subqueries, set operations ({@code UNION}, {@code INTERSECT}, etc.) and arbitrary conditions</li>
 * </ul>
 *
 * <p>{@link SqlBuilder} supplies the concrete SQL renderer. Choose a predefined {@link Dsl} constant
 * by parameter style and naming policy, or use {@link Dsl#forDialect(SqlDialect)} for custom settings.</p>
 *
 * <p>Instances are <b>not thread-safe</b>; build one per thread or per query and finish it with
 * {@link #build()} or a terminal helper such as {@code apply(...)}, {@code accept(...)}, or
 * {@link #debugPrint()} to release pooled resources. Once a terminal operation begins final rendering,
 * the builder is closed and must not be reused; attempting to build it again throws {@link IllegalStateException}.
 * Preliminary validation can fail without closing the builder; see {@link #build()}.</p>
 *
 * <p>SELECT clauses are order-checked as they are added: {@code from(...)} must precede JOIN,
 * WHERE, GROUP BY, HAVING, ORDER BY, pagination, and FOR UPDATE; each later clause prevents an
 * earlier clause from being appended afterward. Invalid calls fail before changing builder state,
 * so the caller may still complete or build the statement.</p>
 *
 * <p>A name in a select list, GROUP BY or ORDER BY that resolves to a sub-entity property of the builder's entity class
 * expands to the sub-entity's columns, qualified with the sub-entity's table alias (or name). Every such method therefore
 * throws {@link IllegalArgumentException} for a self-referencing sub-entity property (one whose type is the entity class
 * itself, such as {@code parent}), whose columns cannot be qualified without an explicit self join; {@code from(...)}
 * likewise rejects a select list that expands two sub-entity properties mapped to the same table reference, since both
 * would read the same row. In the ORDER BY of a compound query (after a set operation), which may only name result
 * columns, the expanded columns are the first SELECT's result labels ({@code "profile.name"}); a sub-entity property
 * of which that SELECT labels only some columns is rejected with {@link IllegalArgumentException}.</p>
 *
 * <p>Where a nonblank SQL fragment is required, a string made entirely of ASCII controls, whitespace,
 * or Unicode space characters (including nonbreaking spaces) counts as blank. Each supplied table reference
 * and derived-table alias must also contain a SQL token outside comments. An entity table alias
 * cannot contain a line break, even at its edges. A {@link Selection} or sub-entity alias used
 * to qualify columns must supply one identifier after an optional {@code AS}. Supply additional
 * table references and column lists through the raw FROM overloads.</p>
 *
 * <p>Raw SQL fragments follow the lexical limitations documented by {@link SqlParser}; in particular,
 * the general tokenizer closes top-level block comments at the first closing delimiter. Expression rendering
 * preserves complete nested blocks so an inner comment cannot hide a later predicate. PostgreSQL, SQL Server,
 * DB2 and H2 builders also recognize nested blocks when scanning raw fragments for clause boundaries or
 * renaming child parameters. When composing complete
 * FROM, JOIN, set-operation, or subquery fragments, a trailing line comment is terminated with a line feed
 * so it cannot hide a following clause or closing parenthesis. {@link #append(String)} remains a verbatim
 * escape hatch. Set-operation operands and builder-backed subqueries reject semicolons outside quoted
 * text and comments, including a final statement terminator. Complete-fragment boundary checks consider
 * both ordinary SQL strings and backslash-escaped strings, with PostgreSQL {@code E'...'} retaining escapes.
 * For PostgreSQL, H2 and the dialect-agnostic default they also read dollar-quoted strings ({@code $$...$$} and
 * {@code $tag$...$tag$}; only {@code $$...$$} on H2) as quoted text, as do the comment guard and the trailing
 * line comment terminator, so the comment in {@code $$'$$ -- c} is found; outside the MySQL family, a raw
 * expression renders a dollar-quoted string that starts a word as written. The unterminated-block-comment check
 * and the conditions, which render without a dialect, read dollar-quoted strings both ways for every dialect,
 * MySQL included (where {@code $$} can be a name), as that check also reads nesting block comments for every
 * dialect.
 * In a raw predicate an explicit PostgreSQL dialect treats {@code #} as an operator. Dialect-neutral
 * parsing, including {@link ParsedSql#parse(String)}, can read the same character as a line comment.
 * Explicit MySQL/MariaDB dialects use backslash escapes, require whitespace or a control character after
 * {@code --} to start a comment, and treat {@code #} as a comment except in a <code>#{...}</code> marker.</p>
 *
 * <p>Raw predicates with an unterminated block comment are rejected before tokenization so a
 * later predicate cannot disappear with the comment. The trailing-line-comment check also accounts
 * for nested block comments. Use an explicit dialect when the meaning of {@code ##} matters.
 * By default the builder protects a following clause against a possible MySQL comment, while
 * preserving global temporary tables in recognized table positions.</p>
 *
 * <p>Raw SQL is trusted input. The builder recognizes Oracle alternative quotes, but some database
 * modes and literals, including MySQL's {@code NO_BACKSLASH_ESCAPES} and CockroachDB byte strings,
 * require additional care. Prefer binding data as values.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Simple SELECT
 * String sql = PSC.select("firstName", "lastName")
 *                 .from("account")
 *                 .where(Filters.equal("id", 1))
 *                 .build().query();
 * // Output: SELECT first_name AS "firstName", last_name AS "lastName" FROM account WHERE id = ?
 *
 * // INSERT with entity
 * String sql2 = PSC.insert(account).into("account").build().query();
 *
 * // UPDATE with conditions
 * String sql3 = PSC.update("account")
 *                  .set(Arrays.asList("name", "status"))
 *                  .where(Filters.equal("id", 1))
 *                  .build().query();
 * }</pre>
 *
 * <p>The builder supports different naming policies and parameter styles through the predefined {@link Dsl} constants,
 * for example (see {@link Dsl} for the full set, including the raw-SQL and iBATIS variants):</p>
 * <ul>
 *   <li>{@link Dsl#PSC} - Parameterized SQL with snake_case naming</li>
 *   <li>{@link Dsl#PAC} - Parameterized SQL with SCREAMING_SNAKE_CASE naming</li>
 *   <li>{@link Dsl#PLC} - Parameterized SQL with camelCase naming</li>
 *   <li>{@link Dsl#NSC} - Named SQL with snake_case naming</li>
 *   <li>{@link Dsl#NAC} - Named SQL with SCREAMING_SNAKE_CASE naming</li>
 *   <li>{@link Dsl#NLC} - Named SQL with camelCase naming</li>
 * </ul>
 *
 * @param <This> the concrete subclass type, used as the return type for chained calls (CRTP/self-type)
 *
 * @see com.landawn.abacus.query.SqlBuilder
 * @see com.landawn.abacus.annotation.ReadOnly
 * @see com.landawn.abacus.annotation.ReadOnlyId
 * @see com.landawn.abacus.annotation.NonUpdatable
 * @see com.landawn.abacus.annotation.Transient
 * @see com.landawn.abacus.annotation.Table
 * @see com.landawn.abacus.annotation.Column
 */
public abstract class AbstractQueryBuilder<This extends AbstractQueryBuilder<This>> { // NOSONAR

    // Remaining dialect ambiguities include PostgreSQL's '#' XOR operator, bracket subscripts
    // under the default dialect, and malformed MyBatis markers on MySQL. These can change which
    // line comments are visible. Prefer the target dialect and parameterize literals.

    /** Shared logger for builder lifecycle and pooled-resource usage diagnostics. */
    protected static final Logger logger = LoggerFactory.getLogger(AbstractQueryBuilder.class);

    /** Constant for the {@code ALL} select modifier (the SQL default; opposite of {@code DISTINCT}). */
    protected static final String ALL = SK.ALL;

    /** Constant for the {@code TOP} select modifier (e.g. {@code TOP 10}). */
    protected static final String TOP = SK.TOP;

    /** Constant for the {@code UNIQUE} select modifier. */
    protected static final String UNIQUE = SK.UNIQUE;

    /** Constant for the {@code DISTINCT} select modifier (opposite of {@code ALL}). */
    protected static final String DISTINCT = SK.DISTINCT;

    /** Constant for the {@code DISTINCTROW} select modifier. */
    protected static final String DISTINCTROW = SK.DISTINCTROW;

    /** Constant for the asterisk (*) wildcard in SQL queries. */
    protected static final String ASTERISK = SK.ASTERISK;

    /** Constant for the COUNT(*) aggregate function. */
    protected static final String COUNT_ALL = SK.COUNT_ALL;

    /** Immutable single-element list holding {@link #COUNT_ALL}, for selecting {@code COUNT(*)}. */
    protected static final List<String> COUNT_ALL_LIST = ImmutableList.of(COUNT_ALL);

    /** Char array for the "INSERT" keyword. */
    protected static final char[] _INSERT = SK.INSERT.toCharArray();

    /** Char array for " INTO ". */
    protected static final char[] _SPACE_INTO_SPACE = (SK.SPACE + SK.INTO + SK.SPACE).toCharArray();

    /** Char array for " VALUES ". */
    protected static final char[] _SPACE_VALUES_SPACE = (SK.SPACE + SK.VALUES + SK.SPACE).toCharArray();

    /** Char array for the "SELECT" keyword. */
    protected static final char[] _SELECT = SK.SELECT.toCharArray();

    /** Char array for the "FROM" keyword. */
    protected static final char[] _FROM = SK.FROM.toCharArray();

    /** Char array for " FROM ". */
    protected static final char[] _SPACE_FROM_SPACE = (SK.SPACE + SK.FROM + SK.SPACE).toCharArray();

    /** Char array for the "UPDATE" keyword. */
    protected static final char[] _UPDATE = SK.UPDATE.toCharArray();

    /** Char array for " SET ". */
    protected static final char[] _SPACE_SET_SPACE = (SK.SPACE + SK.SET + SK.SPACE).toCharArray();

    /** Char array for the "DELETE" keyword. */
    protected static final char[] _DELETE = SK.DELETE.toCharArray();

    /** Char array for " JOIN ". */
    protected static final char[] _SPACE_JOIN_SPACE = (SK.SPACE + SK.JOIN + SK.SPACE).toCharArray();

    /** Char array for " LEFT JOIN ". */
    protected static final char[] _SPACE_LEFT_JOIN_SPACE = (SK.SPACE + SK.LEFT_JOIN + SK.SPACE).toCharArray();

    /** Char array for " RIGHT JOIN ". */
    protected static final char[] _SPACE_RIGHT_JOIN_SPACE = (SK.SPACE + SK.RIGHT_JOIN + SK.SPACE).toCharArray();

    /** Char array for " FULL JOIN ". */
    protected static final char[] _SPACE_FULL_JOIN_SPACE = (SK.SPACE + SK.FULL_JOIN + SK.SPACE).toCharArray();

    /** Char array for " CROSS JOIN ". */
    protected static final char[] _SPACE_CROSS_JOIN_SPACE = (SK.SPACE + SK.CROSS_JOIN + SK.SPACE).toCharArray();

    /** Char array for " INNER JOIN ". */
    protected static final char[] _SPACE_INNER_JOIN_SPACE = (SK.SPACE + SK.INNER_JOIN + SK.SPACE).toCharArray();

    /** Char array for " NATURAL JOIN ". */
    protected static final char[] _SPACE_NATURAL_JOIN_SPACE = (SK.SPACE + SK.NATURAL_JOIN + SK.SPACE).toCharArray();

    /** Char array for " ON ". */
    protected static final char[] _SPACE_ON_SPACE = (SK.SPACE + SK.ON + SK.SPACE).toCharArray();

    /** Char array for " USING ". */
    protected static final char[] _SPACE_USING_SPACE = (SK.SPACE + SK.USING + SK.SPACE).toCharArray();

    /** Char array for " WHERE ". */
    protected static final char[] _SPACE_WHERE_SPACE = (SK.SPACE + SK.WHERE + SK.SPACE).toCharArray();

    /** Char array for " GROUP BY ". */
    protected static final char[] _SPACE_GROUP_BY_SPACE = (SK.SPACE + SK.GROUP_BY + SK.SPACE).toCharArray();

    /** Char array for " HAVING ". */
    protected static final char[] _SPACE_HAVING_SPACE = (SK.SPACE + SK.HAVING + SK.SPACE).toCharArray();

    /** Char array for " ORDER BY ". */
    protected static final char[] _SPACE_ORDER_BY_SPACE = (SK.SPACE + SK.ORDER_BY + SK.SPACE).toCharArray();

    /** Char array for " LIMIT ". */
    protected static final char[] _SPACE_LIMIT_SPACE = (SK.SPACE + SK.LIMIT + SK.SPACE).toCharArray();

    /** Char array for " OFFSET ". */
    protected static final char[] _SPACE_OFFSET_SPACE = (SK.SPACE + SK.OFFSET + SK.SPACE).toCharArray();

    /** Char array for " ROWS". */
    protected static final char[] _SPACE_ROWS = (SK.SPACE + SK.ROWS).toCharArray();

    /** Internal clause-state marker distinguishing {@code OFFSET n ROWS} from limit-style {@code OFFSET n}. */
    private static final String OFFSET_ROWS_SLOT = "OFFSET ROWS syntax";

    /**
     * Internal clause-state marker recording that a condition-only builder has emitted its bare predicate: that output
     * is meant to be spliced after a {@code WHERE} keyword, so a later {@code WHERE} clause would be malformed.
     */
    private static final String CONDITION_ONLY_PREDICATE_SLOT = "condition-only predicate";

    /** Char array for " AND ". */
    protected static final char[] _SPACE_AND_SPACE = (SK.SPACE + SK.AND + SK.SPACE).toCharArray();

    /** Char array for " UNION ". */
    protected static final char[] _SPACE_UNION_SPACE = (SK.SPACE + SK.UNION + SK.SPACE).toCharArray();

    /** Char array for " UNION ALL ". */
    protected static final char[] _SPACE_UNION_ALL_SPACE = (SK.SPACE + SK.UNION_ALL + SK.SPACE).toCharArray();

    /** Char array for " INTERSECT ". */
    protected static final char[] _SPACE_INTERSECT_SPACE = (SK.SPACE + SK.INTERSECT + SK.SPACE).toCharArray();

    /** Char array for " EXCEPT ". */
    protected static final char[] _SPACE_EXCEPT_SPACE = (SK.SPACE + SK.EXCEPT + SK.SPACE).toCharArray();

    /** Char array for " MINUS ". */
    protected static final char[] _SPACE_EXCEPT_MINUS_SPACE = (SK.SPACE + SK.EXCEPT_MINUS + SK.SPACE).toCharArray();

    /** Char array for " AS ". */
    protected static final char[] _SPACE_AS_SPACE = (SK.SPACE + SK.AS + SK.SPACE).toCharArray();

    /** Char array for " = ". */
    protected static final char[] _SPACE_EQUAL_SPACE = (SK.SPACE + SK.EQUAL + SK.SPACE).toCharArray();

    /** Char array for " FOR UPDATE". */
    protected static final char[] _SPACE_FOR_UPDATE = (SK.SPACE + SK.FOR_UPDATE).toCharArray();

    /** Char array for ", ". */
    protected static final char[] _COMMA_SPACE = SK.COMMA_SPACE.toCharArray();

    /** String for " AS ". */
    protected static final String SPACE_AS_SPACE = SK.SPACE + SK.AS + SK.SPACE;

    /** Error message for an invalid selection-part argument. */
    protected static final String SELECTION_PART_MSG = "The specified parameter is not valid for selection part. It must not be null or empty";

    /** Error message for an invalid insertion-part argument. */
    protected static final String INSERTION_PART_MSG = "The specified parameter is not valid for insertion part. It must not be null or empty";

    /** Error message for an invalid update-part argument. */
    protected static final String UPDATE_PART_MSG = "The specified parameter is not valid for update part. It must not be null or empty";

    /** Error message for an invalid deletion-part argument. */
    protected static final String DELETION_PART_MSG = "The specified parameter is not valid for deletion part. It must not be null or empty";

    /**
     * SQL tokens excluded from identifier conversion. The builder and {@link SqlExpression} share
     * the tokens from {@link QueryUtil#sqlKeywords()}. Expressions keep the identifier tokens
     * and additionally recognize {@code UESCAPE} for Unicode literals.
     */
    protected static final Set<String> sqlKeyWords = QueryUtil.sqlKeywords();

    // Keep the protected Map descriptors for already compiled subclasses. Weak keys avoid pinning
    // application class loaders. Only cold lookups publish here, after all user code has returned.
    /** @deprecated Treat this cache as read-only. Use {@link #getSubEntityPropNames(Class)}. */
    @Deprecated
    protected static final Map<Class<?>, ImmutableSet<String>> subEntityPropNamesPool = weakClassMap();

    /** @deprecated Treat this cache as read-only. Use {@link #loadPropNamesByClass(Class)}. */
    @Deprecated
    protected static final Map<Class<?>, Set<String>[]> defaultPropNamesPool = weakClassMap();

    /** @deprecated Treat this cache as read-only. Use {@link #getTableName(Class, NamingPolicy)}. */
    @Deprecated
    protected static final Map<Class<?>, String[]> classTableNameMap = weakClassMap();

    /** @deprecated Treat this cache as read-only. Use {@link #tableAlias(Class)}. */
    @Deprecated
    protected static final Map<Class<?>, String> classTableAliasMap = weakClassMap();

    /** @deprecated Read-only compatibility view of full projections with double-quoted labels. */
    @Deprecated
    protected static final Map<NamingPolicy, Map<Class<?>, String>> fullSelectPartsPool = projectionMaps();

    /** @deprecated Read-only compatibility view of full projections with backtick-quoted labels. */
    @Deprecated
    protected static final Map<NamingPolicy, Map<Class<?>, String>> fullSelectPartsPoolForBacktick = projectionMaps();

    private static <T> Map<Class<?>, T> weakClassMap() {
        return Collections.synchronizedMap(new WeakHashMap<>());
    }

    private static Map<NamingPolicy, Map<Class<?>, String>> projectionMaps() {
        final Map<NamingPolicy, Map<Class<?>, String>> maps = new EnumMap<>(NamingPolicy.class);
        for (final NamingPolicy policy : NamingPolicy.values()) {
            maps.put(policy, weakClassMap());
        }
        return maps;
    }

    // Only JDK values belong directly on arbitrary classes. Property sets share QueryUtil's loader-aware metadata.
    @SuppressWarnings("deprecation")
    private static final ClassValue<String[]> TABLE_NAMES = perClass(classTableNameMap, AbstractQueryBuilder::computeTableNames);
    @SuppressWarnings("deprecation")
    private static final ClassValue<String> TABLE_ALIASES = perClass(classTableAliasMap, type -> {
        final String alias = QueryUtil.tableAliasDeclaration(type);
        return alias == null ? "" : alias;
    });

    // Allocate the projection slots only for classes used in an unaliased full SELECT. Each naming policy
    // has two slots because the generated column labels embed either double quotes or backticks.
    private static final ClassValue<AtomicReferenceArray<String>> FULL_SELECTS = new ClassValue<>() {
        @Override
        protected AtomicReferenceArray<String> computeValue(final Class<?> type) {
            return new AtomicReferenceArray<>(2 * NamingPolicy.values().length);
        }
    };

    private static <T> T cachedPropertyNames(final Class<?> type, final AtomicReference<T> slot, final Map<Class<?>, T> published,
            final Function<Class<?>, T> compute) {
        T value = slot.get();
        if (value == null) {
            // Do not hold a cache lock while ParserUtil resolves related entities.
            final T candidate = compute.apply(type);
            final T existing = published.putIfAbsent(type, candidate);
            value = existing == null ? candidate : existing;
            slot.compareAndSet(null, value);
        }
        return value;
    }

    private static <T> ClassValue<T> perClass(final Map<Class<?>, T> published, final Function<Class<?>, T> compute) {
        return new ClassValue<>() {
            @Override
            protected T computeValue(final Class<?> type) {
                final T value = compute.apply(type);
                final T existing = published.putIfAbsent(type, value);
                return existing == null ? value : existing;
            }
        };
    }

    /** Count of live builders, used to warn when pooled resources are not released via {@code build()}. */
    protected static final AtomicInteger activeStringBuilderCounter = new AtomicInteger();

    /** The next {@link #activeStringBuilderCounter} value to report: each threshold is logged once (see the constructor). */
    private static final AtomicInteger activeBuilderReportThreshold = new AtomicInteger(513);

    /** The report threshold after {@code reportedCount}: 1025, then the next power of two above it. */
    private static int nextActiveBuilderReport(final int reportedCount) {
        if (reportedCount < 1025) {
            return 1025;
        }

        final int highestOneBit = Integer.highestOneBit(reportedCount);

        return highestOneBit >= 1 << 30 ? Integer.MAX_VALUE : highestOneBit << 1;
    }

    /** The SQL dialect this builder renders SQL with. */
    protected final SqlDialect sqlDialect;

    /** The naming policy applied when converting property/entity names to column/table names. */
    protected final NamingPolicy _namingPolicy; //NOSONAR

    /** The SQL policy governing how parameter placeholders are rendered. */
    protected final SqlPolicy _sqlPolicy; //NOSONAR

    /**
     * The quote character wrapped around generated aliases: the dialect's explicit {@link IdentifierQuote}, or by default
     * {@code `} for MySQL-family dialects and {@code "} otherwise.
     */
    protected final char _identifierQuote; //NOSONAR

    /**
     * The dialect family resolved from the dialect's product info; drives pagination syntax, the default identifier
     * quote, and dialect-specific lexical rules (MySQL comments/escapes, SQL Server {@code #temp} identifiers, and
     * {@code [bracket]} identifiers on SQL Server, SQLite and the default dialect).
     */
    final DialectFamily _dialectFamily; //NOSONAR

    /**
     * Whether {@code [...]} is a bracket-quoted identifier for this builder's target: SQL Server, SQLite (which accepts
     * the MS Access/SQL Server quoting and has no array subscripts), and the dialect-agnostic default.
     */
    private final boolean _bracketQuotedIdentifiers;

    /** Whether the target is SQLite, where a bracket-quoted identifier ends at the first {@code ]} ({@code ]]} is no escape). */
    private final boolean _sqlite;

    /** Whether the target is H2, the only supported server that reads {@code //} as a line comment. */
    private final boolean _h2;

    /**
     * Whether the target may read dollar-quoted strings ({@code $$...$$}): PostgreSQL, H2 and the dialect-agnostic default
     * (no or an unrecognized product) may; MySQL, SQL Server, Oracle, DB2 and SQLite do not, so this builder's own
     * scanners never read one for them.
     */
    private final boolean _dollarQuotes;

    /** The parameter values collected for the built statement, in placeholder order. */
    protected final List<Object> _parameters = new ArrayList<>(); //NOSONAR

    /**
     * Occurrence count per named-parameter base name, used to generate unique {@code <base>_<n>} names.
     *
     * <p>This field and {@link #_generatedNamedParameterNames} and {@link #_renderedNamedParameterTokens} are allocated
     * upfront only under {@code NAMED_SQL} and {@code IBATIS_SQL}, the policies that generate parameter names: under
     * {@code PARAMETERIZED_SQL} and {@code RAW_SQL} they stay {@code null} (read as empty) until something writes to them,
     * so a positional builder does not allocate three collections it never uses.</p>
     */
    protected Map<String, Integer> _namedParameterNameOccurrences; //NOSONAR

    /**
     * Tracks placeholders emitted by builder APIs (including QME placeholders that have no entry in
     * {@link #_parameters}). This lets sibling set operations validate policy compatibility without
     * consuming the child builder first or mistaking SQL operators such as PostgreSQL's JSON '?'
     * for parameters.
     */
    protected boolean _hasGeneratedParameterPlaceholder = false; //NOSONAR

    /**
     * Every named-parameter name emitted into the SQL so far. Needed in addition to the occurrence
     * counts because a generated {@code "<base>_<n>"} may collide with a property literally named
     * {@code "<base>_<n>"}. {@code null} (read as empty) until first written under a positional policy; see
     * {@link #_namedParameterNameOccurrences}.
     */
    protected Set<String> _generatedNamedParameterNames; //NOSONAR

    /**
     * The exact {@code NAMED_SQL} token emitted for each generated name whose token is NOT the default
     * {@code ":name"}: a name without an entry was rendered as {@code ":" + name} (consumers read it with
     * {@code getOrDefault}). Custom formatters are allowed to emit other forms, so set-operation collision
     * handling must not assume the default form; the default form itself is not stored, since a batch INSERT
     * would otherwise retain one redundant String and map node per placeholder. {@code null} (read as empty) until first
     * written under a positional policy; see {@link #_namedParameterNameOccurrences}.
     */
    protected Map<String, String> _renderedNamedParameterTokens; //NOSONAR

    /**
     * The buffer accumulating the SQL text.
     *
     * <p>Append-only invariant: inside the library's structured-clause mutations (every clause method except
     * {@link #append(String)}), including any overridden hook they call ({@link #appendColumnName(String)},
     * {@link #appendCondition(Condition)}, the {@code setParameter...} methods, ...), the text before the buffer's
     * length at the start of the mutation must not be changed and the buffer must not be shortened below that
     * length. A failed mutation is rolled back by truncating the buffer to that length, so a violation is not undone
     * (a suppressed {@link IllegalStateException} reports a shortened buffer). A subclass's own clause method that needs
     * to rewrite earlier text runs it through {@link #mutateAtomically(Runnable)}, which restores the whole buffer if that
     * mutation fails. That does not protect a hook: a hook invoked within a library clause must stay append-only even
     * inside {@link #mutateAtomically(Runnable)}, because a later failure of the enclosing library clause is undone by
     * truncation only.</p>
     */
    protected StringBuilder _sb; //NOSONAR

    /** The entity class associated with this query for property-to-column mapping, if any. */
    protected Class<?> _entityClass; //NOSONAR

    /** Bean metadata for {@link #_entityClass}. */
    protected BeanInfo _entityInfo; //NOSONAR

    /** Property-name to column-info mapping for {@link #_entityClass}. */
    protected ImmutableMap<String, ColumnInfo> _propColumnNameMap; //NOSONAR

    /** The operation type (e.g. {@code ADD}, {@code QUERY}, {@code UPDATE}, {@code DELETE}) of the statement being built. */
    protected OperationType _op; //NOSONAR

    /** The primary table name parsed from the current clause. */
    protected String _tableName; //NOSONAR

    /** The primary table alias parsed from the current clause, if any. */
    protected String _tableAlias; //NOSONAR

    /** The staged select modifier (e.g. {@code DISTINCT}, {@code TOP 10}) for the current SELECT segment. */
    protected String _selectModifier; //NOSONAR

    /**
     * Buffer position right after the current segment's emitted SELECT keyword, or -1 if the
     * current segment's SELECT has not been emitted yet (reset by set operations like union()).
     */
    protected int _selectKeywordEndIdx = -1; //NOSONAR

    /** The staged select/insert column or property names. */
    protected Collection<String> _propOrColumnNames; //NOSONAR

    /** The staged select expressions and their aliases. */
    protected Map<String, String> _propOrColumnNameAliases; //NOSONAR

    /** The staged multi-entity selections. */
    protected List<Selection> _multiSelects; //NOSONAR

    /**
     * The {@link #_multiSelects} list (compared by identity) whose sub-entity tables {@code Dsl.selectFrom(List)} already
     * resolved and validated while generating its FROM clause, so rendering that select list does not resolve them again.
     */
    List<Selection> _subEntityValidatedMultiSelects; //NOSONAR
    ListedSubEntityMemo _generatedFromMemo;

    /**
     * The bare mapped table name that {@link #from(Class, Collection)} has its own FROM rendering use as the column
     * qualifier of an alias-less primary table listed before sub-entity tables, or {@code null}. Set and cleared within
     * that one call, so no mutation checkpoint needs to capture it.
     */
    private String _primaryTableNameQualifier; //NOSONAR

    /** Property-to-column mappings registered per table alias (FROM and JOIN aliases). */
    protected Map<String, Map<String, ColumnInfo>> _aliasPropColumnNameMap; //NOSONAR

    /**
     * Buffer position right after the first SELECT keyword of a compound query, recorded when its first set operation
     * closes that operand (see {@link #_selectKeywordEndIdx}), or -1. Only the first operand names the result columns of
     * a compound query, so ORDER BY after a set operation resolves its sort keys against the labels of that select list.
     */
    private int _firstSelectKeywordEndIdx = -1; //NOSONAR

    /** The staged property values for an INSERT or UPDATE. */
    protected Map<String, Object> _props; //NOSONAR

    /** The staged batch of property-value maps for a multi-row INSERT. */
    protected Collection<Map<String, Object>> _propsList; //NOSONAR

    /** Whether the FROM clause of the current query segment has been emitted. */
    protected boolean _hasFromBeenSet = false; //NOSONAR

    /** Whether this builder only renders a condition rather than a full statement. */
    protected boolean _isForConditionOnly = false; //NOSONAR

    /** True only after a JOIN form that may accept ON/USING, until that connector is emitted. */
    protected boolean _joinConditionAllowed = false; //NOSONAR

    /**
     * Meaningful only while {@link #_joinConditionAllowed} is set: whether the pending raw JOIN expression does contain an
     * ON/USING connector, but one hidden by a line comment that only a lone {@code '\r'} ends (see
     * {@link #suppliesTopLevelJoinCondition(String)}); used to explain the incomplete-JOIN error.
     */
    private boolean _joinConnectorHiddenByLoneCarriageReturn = false; //NOSONAR

    /** True only while a structured predicate renders one column, including one element of an IN tuple. */
    private boolean _appendingPredicateColumn;

    /**
     * Number of mutation checkpoints currently open on this builder (nested {@link #mutateAtomically(boolean, Runnable)}
     * calls). A nested checkpoint leaves a buffer it cannot restore to the enclosing one, so a broken append-only
     * invariant of {@link #_sb} is reported at most once per failure, and not at all when an enclosing full-copy
     * checkpoint restores the text.
     */
    private int _openMutationCheckpoints = 0; //NOSONAR

    /**
     * Only exact built-in mutations may restore appended bindings and journaled map/set changes. Created by this builder's
     * first journaled mutation and kept: a builder that never journals pays one field, and a chain of journaled clauses
     * does not reallocate it.
     */
    private MutationJournal _mutationJournal;
    private static final Object ABSENT_MUTATION_VALUE = new Object();

    /**
     * Bound the flat snapshots used before named-parameter history is large enough to favor incremental undo: under
     * {@code NAMED_SQL}/{@code IBATIS_SQL} a checkpoint journals only above this many rollback-state references. Also the
     * smallest budget of the lowest journaling level (see {@link #mutateAtomically(boolean, Runnable)}).
     */
    private static final int MUTATION_SNAPSHOT_REFERENCE_LIMIT = 64;

    private static final SqlDialect DEFAULT_SQL_DIALECT = SqlDialect.builder().namingPolicy(NamingPolicy.SNAKE_CASE).sqlPolicy(SqlPolicy.RAW_SQL).build();

    private static final String[] SELECT_QUANTIFIERS = { DISTINCTROW, DISTINCT, ALL };

    /** A private structured child reads inherited names here and keeps only its own naming deltas. */
    private AbstractQueryBuilder<?> _namingParent;

    /**
     * True after a set operation has appended a complete right-hand query. At that point only
     * compound-result clauses (another set operation, ORDER BY, pagination, FOR UPDATE) may follow.
     */
    protected boolean _hasCompletedSetOperation = false; //NOSONAR

    /** Whether this statement contains a top-level set operation, including a currently open SELECT segment. */
    protected boolean _hasSetOperation = false; //NOSONAR

    /**
     * Whether a set(...) call has already written assignments, so chained set(...) calls know a
     * leading comma is required (sniffing the buffer's last char breaks on trailing whitespace).
     */
    protected boolean _setListStarted = false; //NOSONAR

    /** Renders a named-parameter token into the SQL buffer under the {@code NAMED_SQL} policy. */
    protected final BiConsumer<StringBuilder, String> _handlerForNamedParameter; //NOSONAR

    /** The SQL tokenizer configured by the dialect, used to validate raw SQL fragments and sub-queries. */
    protected final SqlParser.Tokenizer _tokenizer; //NOSONAR

    /** Keywords of the clauses already appended, tracked for clause-order validation. */
    protected final Set<String> calledOpSet = new HashSet<>(); //NOSONAR

    /**
     * Constructs a new AbstractQueryBuilder with the specified SQL dialect.
     *
     * @param sqlDialect the SQL dialect supplying the naming and SQL policies; a {@code null} dialect is treated as an
     *                   all-defaults dialect. A {@code null} naming policy on the dialect defaults to {@code SNAKE_CASE},
     *                   and a {@code null} SQL policy defaults to {@code RAW_SQL}.
     *                   A {@code null} identifier quote defaults to backtick when the dialect's product info names
     *                   MySQL/MariaDB and to double quote otherwise, and the product info selects the dialect-specific
     *                   pagination syntax used by {@link #limit(int)}, {@link #limit(int, int)} and {@link #offset(int)}.
     *                   The dialect also scopes named-parameter rendering and tokenizer configuration to this builder.
     * @throws IllegalArgumentException if the dialect's naming policy is {@link NamingPolicy#KEBAB_CASE}
     */
    protected AbstractQueryBuilder(final SqlDialect sqlDialect) {
        // Same rule as the Dsl constructor, repeated here so a subclass calling super(kebabDialect) cannot bypass it.
        // Checked before the builder counter and the pooled StringBuilder are taken, so a rejection leaks neither.
        N.checkArgument(sqlDialect == null || sqlDialect.namingPolicy() != NamingPolicy.KEBAB_CASE,
                "NamingPolicy.KEBAB_CASE is not supported for SQL rendering: hyphenated names such as 'first-name' are not valid unquoted SQL identifiers");

        final int activeBuilderCount = activeStringBuilderCounter.incrementAndGet();

        // Report each threshold (513, 1025, then every power of two above 1024) once, the first time the count reaches it.
        // Builders that are dropped without build() (for example after a failed call) never decrement the counter, so
        // logging on every builder above a threshold, or on every crossing of one, could add a log line, and its cost, to
        // every later query for the life of the JVM.
        final int reportAt = activeBuilderReportThreshold.get();

        if (activeBuilderCount >= reportAt && activeBuilderReportThreshold.compareAndSet(reportAt, nextActiveBuilderReport(activeBuilderCount))) {
            if (activeBuilderCount > 1024) {
                logger.error("Too many active query builders ({}). Call build() on each builder to release its resources", activeBuilderCount);
            } else if (logger.isWarnEnabled()) {
                logger.warn("{} active query builders. Call build() on each builder to release its resources", activeBuilderCount);
            }
        }

        this.sqlDialect = sqlDialect == null ? DEFAULT_SQL_DIALECT : sqlDialect;

        _sb = Objectory.createStringBuilder();

        _namingPolicy = this.sqlDialect.namingPolicy() == null ? NamingPolicy.SNAKE_CASE : this.sqlDialect.namingPolicy();
        _sqlPolicy = this.sqlDialect.sqlPolicy() == null ? SqlPolicy.RAW_SQL : this.sqlDialect.sqlPolicy();

        // Only the name-generating policies need the named-parameter bookkeeping upfront; a positional builder allocates it
        // on first write, which its own rendering never does (see _namedParameterNameOccurrences).
        if (_sqlPolicy == SqlPolicy.NAMED_SQL || _sqlPolicy == SqlPolicy.IBATIS_SQL) {
            // Child renames visit base names in this order. A failed mutation can grow the table
            // permanently, so hash-bucket order would make a retry produce different SQL.
            _namedParameterNameOccurrences = new LinkedHashMap<>();
            _generatedNamedParameterNames = new HashSet<>();
            _renderedNamedParameterTokens = new HashMap<>();
        }

        final ProductTraits productTraits = ProductTraits.of(this.sqlDialect.productInfo());
        _dialectFamily = productTraits.family;
        _sqlite = productTraits.sqlite;
        _h2 = productTraits.h2;
        _dollarQuotes = (_dialectFamily == DialectFamily.LIMIT_STYLE || _dialectFamily == DialectFamily.DEFAULT) && !_sqlite;
        _bracketQuotedIdentifiers = _dialectFamily == DialectFamily.SQL_SERVER || _dialectFamily == DialectFamily.DEFAULT || _sqlite;
        _identifierQuote = this.sqlDialect.identifierQuote() == null //
                ? (_dialectFamily == DialectFamily.MYSQL ? SK._BACKTICK : SK._DOUBLE_QUOTE)
                : (this.sqlDialect.identifierQuote() == IdentifierQuote.BACKTICK ? SK._BACKTICK : SK._DOUBLE_QUOTE);

        _handlerForNamedParameter = this.sqlDialect.namedParameterHandler() == null ? SqlDialect.DEFAULT_NAMED_PARAMETER_HANDLER
                : this.sqlDialect.namedParameterHandler();
        _tokenizer = this.sqlDialect.tokenizerConfig() == null ? SqlParser.tokenizer() : SqlParser.tokenizer(this.sqlDialect.tokenizerConfig());

        if (logger.isDebugEnabled()) {
            logger.debug("SqlBuilder created. Active builders: {}", activeBuilderCount);
        }
    }

    /**
     * The product-name-derived flags of one {@link ProductInfo}: its dialect family and whether it names SQLite or H2.
     * Deriving them takes up to thirteen case-insensitive substring scans of the product name, so they are computed
     * once per {@code ProductInfo} instance and kept in a small direct-mapped cache keyed by identity. Instances are
     * immutable (final fields), so a racy read of a slot sees either a complete entry or another one, and a miss only
     * recomputes. At most 16 entries are retained.
     */
    private static final class ProductTraits {
        private static final int CACHE_SIZE = 16;

        private static final ProductTraits NONE = new ProductTraits(null, DialectFamily.DEFAULT, false, false);

        private static final ProductTraits[] CACHE = new ProductTraits[CACHE_SIZE];

        final ProductInfo productInfo;
        final DialectFamily family;
        final boolean sqlite;
        final boolean h2;

        private ProductTraits(final ProductInfo productInfo, final DialectFamily family, final boolean sqlite, final boolean h2) {
            this.productInfo = productInfo;
            this.family = family;
            this.sqlite = sqlite;
            this.h2 = h2;
        }

        static ProductTraits of(final ProductInfo productInfo) {
            if (productInfo == null) {
                return NONE;
            }

            final int slot = System.identityHashCode(productInfo) & (CACHE_SIZE - 1);
            final ProductTraits cached = CACHE[slot];

            if (cached != null && cached.productInfo == productInfo) {
                return cached;
            }

            final DialectFamily family = resolveDialectFamily(productInfo);
            // Derive sqlite/h2 mutually exclusively within LIMIT_STYLE so a PostgreSQL/MySQL/Oracle product string
            // that happens to contain the substring "h2" (e.g. "PostgreSQL 16 (patch2)") never enables H2 "//" comments.
            final boolean sqlite = family == DialectFamily.LIMIT_STYLE && !productInfo.isPostgreSQL() && productInfo.isSQLite();
            final boolean h2 = family == DialectFamily.LIMIT_STYLE && !productInfo.isPostgreSQL() && !sqlite && productInfo.isH2();
            final ProductTraits computed = new ProductTraits(productInfo, family, sqlite, h2);
            CACHE[slot] = computed;

            return computed;
        }
    }

    /**
     * Resolves the dialect family from the optional product info. The product name is matched
     * case-insensitively as a substring, so raw JDBC names from
     * {@code DatabaseMetaData.getDatabaseProductName()} such as {@code "Microsoft SQL Server"} or
     * {@code "Oracle Database 19c"} are recognized. A {@code null} product info or an unrecognized name
     * resolves to {@link DialectFamily#DEFAULT} ({@link ProductInfo} rejects a blank name).
     *
     * @param productInfo the dialect's product info, may be {@code null}
     * @return the resolved dialect family, never {@code null}
     */
    static DialectFamily resolveDialectFamily(final ProductInfo productInfo) {
        if (productInfo == null) {
            return DialectFamily.DEFAULT;
        }

        if (productInfo.isOracle()) {
            return DialectFamily.ORACLE;
        }

        if (productInfo.isDB2()) {
            return DialectFamily.DB2;
        }

        if (productInfo.isSQLServer()) {
            return DialectFamily.SQL_SERVER;
        }

        if (productInfo.isMySQL() || productInfo.isMariaDB()) {
            return DialectFamily.MYSQL;
        }

        if (productInfo.isPostgreSQL() || productInfo.isSQLite() || productInfo.isH2()) {
            return DialectFamily.LIMIT_STYLE;
        }

        return DialectFamily.DEFAULT;
    }

    /**
     * Whether this builder's dialect paginates with SQL:2008 {@code OFFSET ... ROWS} /
     * {@code FETCH ... ROWS ONLY} instead of {@code LIMIT}/{@code OFFSET}.
     */
    private boolean usesFetchPagination() {
        return _dialectFamily == DialectFamily.ORACLE || _dialectFamily == DialectFamily.DB2 || _dialectFamily == DialectFamily.SQL_SERVER;
    }

    /**
     * Checks whether this builder generates named SQL with {@code :name}-style parameters, i.e. uses the
     * {@link SqlPolicy#NAMED_SQL} policy. Returns {@code false} for the iBATIS {@code #{name}} policy
     * ({@link SqlPolicy#IBATIS_SQL}).
     *
     * @return {@code true} if this builder uses the {@link SqlPolicy#NAMED_SQL} policy, {@code false} otherwise
     */
    protected boolean isNamedSql() {
        return _sqlPolicy == SqlPolicy.NAMED_SQL;
    }

    /**
     * Gets the table name for the specified entity class based on the naming policy.
     * If the entity class declares a table name (a {@link Table} annotation with a name attribute, or a JPA
     * {@code javax.persistence}/{@code jakarta.persistence} {@code @Table} annotation), that name is used as-is.
     * Otherwise the class name is converted for {@code SNAKE_CASE}, {@code SCREAMING_SNAKE_CASE} and
     * {@code CAMEL_CASE}; any other policy (including {@code NO_CHANGE}) returns the simple class name unchanged.
     *
     * @param entityClass the entity class
     * @param namingPolicy the naming policy to apply; {@code null} defaults to {@code SNAKE_CASE}
     * @return the table name
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected static String getTableName(final Class<?> entityClass, final NamingPolicy namingPolicy) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        final String[] entityTableNames = TABLE_NAMES.get(entityClass);
        return switch (namingPolicy == null ? NamingPolicy.SNAKE_CASE : namingPolicy) {
            case SNAKE_CASE -> entityTableNames[0];
            case SCREAMING_SNAKE_CASE -> entityTableNames[1];
            case CAMEL_CASE -> entityTableNames[2];
            default -> entityTableNames[3];
        };
    }

    private static String[] computeTableNames(final Class<?> entityClass) {
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);
        if (entityInfo.tableName.isPresent()) {
            return Array.repeat(entityInfo.tableName.get(), 4);
        }

        final String name = ClassUtil.getSimpleClassName(entityClass);
        return new String[] { Beans.toSnakeCase(name), Beans.toScreamingSnakeCase(name), Beans.toCamelCase(name), name };
    }

    /**
     * Gets the table alias declaration for the specified entity class, retaining any {@code AS} keyword.
     * The alias is retrieved from {@link Table} with the same padding removed as for an explicit alias.
     *
     * @param entityClass the entity class (may be {@code null})
     * @return the alias with outer whitespace removed, or an empty string for a missing or blank alias or a null class
     * @throws IllegalArgumentException if the alias has a line break, a malformed {@code AS} prefix or invalid identifier quotes
     */
    protected static String tableAlias(final Class<?> entityClass) {
        if (entityClass == null) {
            return "";
        }

        return TABLE_ALIASES.get(entityClass);
    }

    /**
     * Gets the table alias if specified, otherwise returns the default table alias for the entity class.
     * A {@code null}, empty, or blank {@code alias} (including Unicode space and ASCII control characters) counts as
     * "not specified": a whitespace-only alias would render nothing after trimming, leaving the entity's columns unqualified.
     *
     * @param alias the specified alias
     * @param entityClass the entity class
     * @return the table alias
     * @throws IllegalArgumentException if the supplied alias is blank or absent and the entity's default alias
     *         has a line break, a malformed {@code AS} prefix or invalid identifier quotes
     */
    protected static String tableAlias(final String alias, final Class<?> entityClass) {
        if (!isBlankOrSpaceOnly(alias)) {
            return alias;
        }

        return tableAlias(entityClass);
    }

    /**
     * Gets the table alias or table name for the specified entity class.
     *
     * @param entityClass the entity class
     * @param namingPolicy the naming policy to apply
     * @return the table alias if defined, otherwise the table name
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, or if it defines no {@link Table} alias and is
     *         not a valid entity bean class, or the mapped alias has a line break, malformed {@code AS} prefix or invalid identifier quotes
     * @throws UnsupportedOperationException if table-name lookup inspects entity metadata that configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected static String tableAliasOrName(final Class<?> entityClass, final NamingPolicy namingPolicy) {
        return tableAliasOrName(null, entityClass, namingPolicy);
    }

    /**
     * Gets the column qualifier for the specified entity class. An explicit alias takes precedence
     * over the class-defined alias and the table name. Only the identifier of an {@code AS} alias qualifies columns.
     * A {@code null}, empty, or blank {@code alias} (including Unicode space and ASCII control characters) counts as
     * unspecified and falls back to the class-defined alias or table name.
     *
     * @param alias the specified alias
     * @param entityClass the entity class
     * @param namingPolicy the naming policy to apply
     * @return the table alias if specified or defined, otherwise the table name
     * @throws IllegalArgumentException if the alias contains a line break, a malformed {@code AS} prefix or invalid identifier quotes,
     *         or if no alias is available and the class is null or not a valid entity bean class
     * @throws UnsupportedOperationException if table-name lookup inspects entity metadata that configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected static String tableAliasOrName(final String alias, final Class<?> entityClass, final NamingPolicy namingPolicy) {
        final String declaration = fromReferenceAlias(alias, entityClass);
        return Strings.isEmpty(declaration) ? getTableName(entityClass, namingPolicy) : QueryUtil.tableQualifier(declaration);
    }

    /**
     * Checks if the given property value is a default (unset) ID property value.
     * A value is considered default if it is {@code null}, or if it is a numeric type
     * whose mathematical value equals zero (including {@link java.math.BigDecimal},
     * {@link java.math.BigInteger}, {@link Double}, {@link Float}, and all integral types
     * via {@link Number#longValue()}).
     *
     * @param propValue the property value to check
     * @return {@code true} if the value is {@code null} or numerically zero, {@code false} otherwise
     */
    @Internal
    protected static boolean isDefaultIdPropValue(final Object propValue) {
        if (propValue == null) {
            return true;
        }
        if (propValue instanceof Long l) {
            return l == 0L;
        }
        if (propValue instanceof Integer i) {
            return i == 0;
        }
        if (propValue instanceof java.math.BigDecimal bd) {
            return bd.signum() == 0;
        }
        if (propValue instanceof java.math.BigInteger bi) {
            return bi.signum() == 0;
        }
        if (propValue instanceof Double d) {
            return d == 0.0;
        }
        if (propValue instanceof Float f) {
            return f == 0.0f;
        }
        if (propValue instanceof Number n) {
            return n.longValue() == 0L && n.doubleValue() == 0.0;
        }
        return false;
    }

    /**
     * Loads property names for the specified entity class, categorized by their usage.
     * Returns an array of 5 sets:
     * <ul>
     *   <li>[0] - All selectable properties including sub-entity properties (a self-referencing sub-entity property,
     *       whose paths {@link QueryUtil#propToColumnInfoMap(Class, NamingPolicy)} leaves out as cyclic, is not expanded)</li>
     *   <li>[1] - All selectable properties excluding sub-entity properties</li>
     *   <li>[2] - Properties for INSERT operations with ID</li>
     *   <li>[3] - Properties for INSERT operations without ID</li>
     *   <li>[4] - Properties for UPDATE operations</li>
     * </ul>
     *
     * <p>The returned array is shared across callers and threads. Groups with the same properties may share an
     * immutable set. Treat the array as read-only and never replace its elements.</p>
     *
     * @param entityClass the entity class to analyze
     * @return the shared, read-only array of property name sets categorized by usage
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    @SuppressWarnings("deprecation")
    protected static Set<String>[] loadPropNamesByClass(final Class<?> entityClass) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        return cachedPropertyNames(entityClass, QueryUtil.propertyNamesSlot(entityClass), defaultPropNamesPool, AbstractQueryBuilder::computePropertyNames);
    }

    private static Set<String>[] computePropertyNames(final Class<?> entityClass) {
        final Set<String> entityPropNames = N.newLinkedHashSet(Beans.getPropNameList(entityClass));
        final Set<String> subEntityPropNames = getSubEntityPropNames(entityClass);

        if (N.notEmpty(subEntityPropNames)) {
            entityPropNames.removeAll(subEntityPropNames);
        }

        // This array is populated exclusively with the five Set<String> views below.
        @SuppressWarnings("unchecked")
        final Set<String>[] val = (Set<String>[]) new Set<?>[5];
        // Expand into a separate set only when the entity actually contributes a child column.
        Set<String> expanded = entityPropNames;

        final Table tableAnno = entityClass.getAnnotation(Table.class);
        final Set<String> columnFields = tableAnno == null ? N.emptySet() : N.toSet(tableAnno.columnFields());
        final Set<String> nonColumnFields = tableAnno == null ? N.emptySet() : N.toSet(tableAnno.nonColumnFields());
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);

        for (final String subEntityPropName : subEntityPropNames) {
            final PropInfo propInfo = entityInfo.getPropInfo(subEntityPropName);

            if (propInfo == null) {
                continue;
            }

            final Class<?> subEntityClass = (propInfo.type.isCollection() ? propInfo.type.elementType() : propInfo.type).javaType();

            if (isSelfReferencingSubEntity(entityClass, subEntityClass)) {
                // QueryUtil.propToColumnInfoMap leaves the cyclic "parent.*" paths out, so they would render as
                // raw, unresolvable qualifiers ("parent.id" with no "parent" table): do not expand them.
                continue;
            }

            final Table subTableAnno = subEntityClass.getAnnotation(Table.class);
            final Set<String> subColumnFields = subTableAnno == null ? N.emptySet() : N.toSet(subTableAnno.columnFields());
            final Set<String> subNonColumnFields = subTableAnno == null ? N.emptySet() : N.toSet(subTableAnno.nonColumnFields());

            for (final PropInfo subPropInfo : ParserUtil.getBeanInfo(subEntityClass).propInfoList) {
                if (!subPropInfo.isSubEntity && !QueryUtil.isNonColumn(subColumnFields, subNonColumnFields, subPropInfo)) {
                    if (expanded == entityPropNames) {
                        expanded = N.newLinkedHashSet(entityPropNames);
                    }
                    expanded.add(Strings.concat(subEntityPropName, SK.PERIOD, subPropInfo.name));
                }
            }
        }

        final Set<String> nonUpdatableNonWritablePropNames = N.newHashSet();
        final Set<String> nonUpdatablePropNames = N.newHashSet();
        final Set<String> transientPropNames = N.newHashSet();

        for (final PropInfo propInfo : entityInfo.propInfoList) {
            if (propInfo.isAnnotationPresent(ReadOnly.class) || propInfo.isAnnotationPresent(ReadOnlyId.class) || propInfo.isMarkedAsReadOnlyId) {
                nonUpdatableNonWritablePropNames.add(propInfo.name);
            }

            if (propInfo.isAnnotationPresent(NonUpdatable.class)) {
                nonUpdatablePropNames.add(propInfo.name);
            }

            if (QueryUtil.isNonColumn(columnFields, nonColumnFields, propInfo)) {
                nonUpdatableNonWritablePropNames.add(propInfo.name);
                transientPropNames.add(propInfo.name);
            }
        }

        // Each group starts with the same property order and only removes names. Share the immutable
        // set whenever the next filter removes nothing, instead of retaining five copies per class.
        entityPropNames.removeAll(transientPropNames);
        val[1] = ImmutableSet.wrap(entityPropNames);
        if (expanded != entityPropNames) {
            expanded.removeAll(transientPropNames);
        }
        val[0] = expanded == entityPropNames ? val[1] : ImmutableSet.wrap(expanded);
        val[2] = excludingNames(val[1], nonUpdatableNonWritablePropNames);
        val[4] = excludingNames(val[2], nonUpdatablePropNames);

        final Set<String> idNames = N.newHashSet();
        for (final String idPropName : entityInfo.idPropNameList) {
            idNames.add(idPropName);
            final java.lang.reflect.Method getter = Beans.getPropGetter(entityClass, idPropName);
            if (getter != null) {
                idNames.add(Beans.getPropNameByMethod(getter));
            }
        }
        val[3] = excludingNames(val[2], idNames);

        return val;
    }

    private static Set<String> excludingNames(final Set<String> names, final Set<String> excluded) {
        if (excluded.isEmpty() || Collections.disjoint(names, excluded)) {
            return names;
        }

        final Set<String> filtered = N.newLinkedHashSet(names);
        filtered.removeAll(excluded);
        return ImmutableSet.wrap(filtered);
    }

    /**
     * Gets the sub-entity property names for the specified entity class.
     * Sub-entity properties represent related entities and must remain included by the parent
     * entity's column mapping ({@code @NonColumn}, transient properties, and {@code @Table}
     * column inclusion/exclusion lists are respected).
     *
     * @param entityClass the entity class
     * @return an immutable set of sub-entity property names
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    @SuppressWarnings("deprecation")
    protected static ImmutableSet<String> getSubEntityPropNames(final Class<?> entityClass) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        return cachedPropertyNames(entityClass, QueryUtil.subEntityNamesSlot(entityClass), subEntityPropNamesPool, AbstractQueryBuilder::computeSubEntityNames);
    }

    private static ImmutableSet<String> computeSubEntityNames(final Class<?> entityClass) {
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);
        final Set<String> subEntityPropNameSet = N.newLinkedHashSet(entityInfo.subEntityPropNameList);
        final Table table = entityClass.getAnnotation(Table.class);
        final Set<String> columnFields = table == null ? N.emptySet() : N.toSet(table.columnFields());
        final Set<String> nonColumnFields = table == null ? N.emptySet() : N.toSet(table.nonColumnFields());

        // Filter roots before either projection expansion or FROM-table discovery. Removing a
        // root after expansion cannot remove its child.column entries or the extra Cartesian table.
        subEntityPropNameSet.removeIf(name -> QueryUtil.isNonColumn(columnFields, nonColumnFields, entityInfo.getPropInfo(name)));
        return ImmutableSet.wrap(subEntityPropNameSet);
    }

    /**
     * Returns the sub-entity properties of {@code entityClass} whose tables a generated FROM clause lists, mapped to their
     * sub-entity classes, in property order: the properties in {@code subEntityPropNames} whose root or {@code root.prop}
     * column {@code selectPropNames} selects, also qualified with {@code tableAlias} ({@code "a.devices.name"}, which the
     * select-list renderer resolves through the alias's mapping). Inside expressions only identifiers converted by the
     * renderer count, so a quoted value or function name cannot introduce a cross join.
     * A self-referencing sub-entity property is left out, consistent with
     * {@link QueryUtil#propToColumnInfoMap(Class, NamingPolicy)}, which leaves its cyclic paths out: its columns cannot
     * be qualified with a separate table, so listing the entity's own table again would only multiply the rows.
     *
     * @param entityClass the entity whose table leads the generated FROM list
     * @param entityInfo metadata for that entity
     * @param subEntityPropNames candidate sub-entity properties in metadata order
     * @param selectPropNames selected names and expressions
     * @param namingPolicy naming convention used to identify mapped columns
     * @param tableAlias the qualifier for the entity's own columns, or {@code null} or empty for none
     * @param sqlDialect rendering rules for expressions that reference a sub-entity
     * @return the ordered mapping from property paths to the entity classes supplying their columns
     */
    static Map<String, Class<?>> listedSubEntityProps(final Class<?> entityClass, final BeanInfo entityInfo, final Collection<String> subEntityPropNames,
            final Collection<String> selectPropNames, final NamingPolicy namingPolicy, final String tableAlias, final SqlDialect sqlDialect) {
        // Protected builder state can contain a custom collection with specialized contains semantics.
        return listedSubEntityProps(entityClass, entityInfo, subEntityPropNames, selectPropNames, namingPolicy, tableAlias,
                selectPropNames != null && selectPropNames.getClass() == ArrayList.class, sqlDialect, true);
    }

    private static Map<String, Class<?>> listedSubEntityProps(final Class<?> entityClass, final BeanInfo entityInfo,
            final Collection<String> subEntityPropNames, final Collection<String> selectPropNames, final NamingPolicy namingPolicy, final String tableAlias,
            final boolean standardMembership, final SqlDialect dialect, final boolean splitAlias) {
        final Map<String, Class<?>> res = new LinkedHashMap<>();
        if (N.isEmpty(subEntityPropNames) || N.isEmpty(selectPropNames)) {
            return res;
        }

        // Resolve each expression once even when it names several children. Visit the selected
        // roots in metadata order so the order of FROM tables is independent of projection order.
        final SelectedSubEntities selected = indexSelectedSubEntityRoots(entityClass, entityInfo, selectPropNames, namingPolicy,
                QueryUtil.tableQualifier(tableAlias), dialect, splitAlias);
        if (!standardMembership) {
            for (final String name : subEntityPropNames) {
                if (!selected.direct.contains(name) && selectPropNames.contains(name) && !isMappedSelectItem(entityClass, name, name, namingPolicy)) {
                    selected.direct.add(name);
                }
            }
        }

        selected.collect(entityClass, entityInfo, subEntityPropNames, "", res);
        return res;
    }

    /**
     * Only the owner of a mapped column supplies a row. For {@code team.manager.city} that is
     * {@code manager}. Keep the full path so two properties of the same child cannot silently read one row.
     */
    private static final class SelectedSubEntities {
        private final Set<String> direct = new HashSet<>();
        private Map<String, SelectedSubEntities> nested;

        void addColumn(final String path, final int start) {
            final int dot = path.indexOf(SK._PERIOD, start);
            if (dot <= start) {
                return;
            }

            final String name = path.substring(start, dot);
            if (path.indexOf(SK._PERIOD, dot + 1) < 0) {
                direct.add(name);
            } else {
                if (nested == null) {
                    nested = new HashMap<>();
                }
                nested.computeIfAbsent(name, key -> new SelectedSubEntities()).addColumn(path, dot + 1);
            }
        }

        void collect(final Class<?> parent, final BeanInfo info, final Collection<String> names, final String prefix, final Map<String, Class<?>> tables) {
            for (final String name : names) {
                final SelectedSubEntities children = nested == null ? null : nested.get(name);
                final boolean included = direct.contains(name);
                if (!included && children == null) {
                    continue;
                }

                final PropInfo prop = info.getPropInfo(name);
                if (prop == null) {
                    continue;
                }
                final Class<?> type = (prop.type.isCollection() ? prop.type.elementType() : prop.type).javaType();
                if (isSelfReferencingSubEntity(parent, type)) {
                    continue;
                }

                final String path = prefix.isEmpty() ? name : prefix + name;
                if (included) {
                    tables.put(path, type);
                }
                if (children != null) {
                    final BeanInfo childInfo = ParserUtil.getBeanInfo(type);
                    children.collect(type, childInfo, childInfo.subEntityPropNameList, path + SK.PERIOD, tables);
                }
            }
        }
    }

    private static SelectedSubEntities indexSelectedSubEntityRoots(final Class<?> entityClass, final BeanInfo entityInfo,
            final Collection<String> selectPropNames, final NamingPolicy namingPolicy, final String tableAlias, final SqlDialect dialect,
            final boolean splitAlias) {

        final SelectedSubEntities selectedRoots = new SelectedSubEntities();

        for (final String original : selectPropNames) {
            if (original == null) {
                continue;
            }

            final String item = stripSelectItemPadding(original);
            final int dot = item.indexOf(SK._PERIOD);

            if (dot >= 0) {
                final String path = directProjectionPath(item);
                if (path != null) {
                    indexSelectedPath(selectedRoots, path, entityClass, namingPolicy, tableAlias);
                } else {
                    visitExpressionColumns(item, dialect, word -> indexSelectedPath(selectedRoots, word, entityClass, namingPolicy, tableAlias),
                            word -> !selectedPath(word, entityClass, namingPolicy, tableAlias).isEmpty(), splitAlias);
                }
            } else if (!item.isEmpty()) {
                final PropInfo propInfo = entityInfo.getPropInfo(item);

                if (propInfo != null && propInfo.isSubEntity && !isMappedSelectItem(entityClass, original, item, namingPolicy)) {
                    selectedRoots.direct.add(propInfo.name); // BeanInfo also resolves differently cased root spellings.
                }
            }
        }

        return selectedRoots;
    }

    /** Whether a sub-entity property of {@code entityClass} refers back to {@code entityClass} itself (a cyclic path). */
    private static boolean isSelfReferencingSubEntity(final Class<?> entityClass, final Class<?> subEntityClass) {
        return subEntityClass.equals(entityClass);
    }

    /**
     * Adds the FROM table reference of each listed sub-entity property of {@code entityClass} to {@code tableRefs}.
     *
     * <p>The select list qualifies every sub-entity column with the sub-entity table's alias (or name), so two distinct
     * sub-entity properties that map to the same table reference ({@code homeAddress} and {@code workAddress}, both
     * {@code address ad}) would read the SAME row: listing the reference once silently maps both properties to one
     * address, and listing it twice is a "not unique table/alias" error. Neither is what the caller wants, so this is
     * rejected with a pointed exception; such properties must be selected through explicit joins with distinct aliases.
     * A reference already in {@code tableRefs} from elsewhere (the primary table, or another selection) is not repeated.</p>
     *
     * @throws IllegalArgumentException if two listed sub-entity properties map to the same table reference, or if a listed
     *         mapped table name is blank or comment-only, contains an unterminated block
     *         comment, or may end inside a line comment (see {@link #mayEndInsideTableNameLineComment(String)})
     */
    private static void addSubEntityTableRefs(final Class<?> entityClass, final Map<String, Class<?>> listedSubEntityProps, final NamingPolicy namingPolicy,
            final TableReferences tableRefs) {
        if (listedSubEntityProps.isEmpty()) {
            return;
        }

        // A projection can be split across several Selection instances. A second use of the
        // same property is fine, but a different path must not silently read the same row.
        if (tableRefs.childPaths == null) {
            tableRefs.childPaths = new HashMap<>();
        }

        for (final Map.Entry<String, Class<?>> entry : listedSubEntityProps.entrySet()) {
            final String tableRef = addTableRef(tableRefs, entry.getValue(), tableAlias(entry.getValue()), namingPolicy);
            // "address address" and an unaliased "address" still identify the same row.
            final String qualifier = tableAliasOrName(entry.getValue(), namingPolicy);
            final String otherPropName = tableRefs.childPaths.putIfAbsent(new ChildReference(entityClass, qualifier), entry.getKey());

            if (otherPropName != null && !otherPropName.equals(entry.getKey())) {
                throw new IllegalArgumentException("Sub-entity properties '" + otherPropName + "' and '" + entry.getKey() + "' of "
                        + entityClass.getSimpleName() + " map to the same table reference '" + tableRef
                        + "', so both would read the same row. Select them through explicit joins with distinct table aliases instead");
            }
        }
    }

    /**
     * Applies the checks of {@link #addSubEntityTableRefs(Class, Map, NamingPolicy, TableReferences)} to a select list whose FROM
     * clause the caller writes: its sub-entity columns are still qualified with each sub-entity's own table reference, so
     * two properties mapped to the same reference would read the same row whatever FROM clause follows.
     *
     * @throws IllegalArgumentException if two listed sub-entity properties map to the same table reference, or if a listed
     *         mapped table name is blank, consists only of comments, control or space characters, contains an unterminated block
     *         comment, or may end inside a line comment (see {@link #mayEndInsideTableNameLineComment(String)})
     */
    private static void checkSubEntityTableRefs(final Class<?> entityClass, final Map<String, Class<?>> listedSubEntityProps, final NamingPolicy namingPolicy) {
        if (!listedSubEntityProps.isEmpty()) {
            addSubEntityTableRefs(entityClass, listedSubEntityProps, namingPolicy, new TableReferences(listedSubEntityProps.size()));
        }
    }

    private record ChildReference(Class<?> parent, String table) {
    }

    /** A generated FROM clause retains declaration order and has one table for each column qualifier. */
    private static final class TableReferences {
        private final Map<String, String> byQualifier;
        private final List<String> declarations;
        private Map<ChildReference, String> childPaths;

        TableReferences(final int size) {
            byQualifier = HashMap.newHashMap(size);
            declarations = new ArrayList<>(size);
        }
    }

    /**
     * Records a FROM table reference and returns its key. The declarations {@code account a}
     * and {@code account AS a} name the same row, so retain the first spelling in the FROM list.
     *
     * @throws IllegalArgumentException if the mapped table name is blank or comment-only,
     *         contains an unterminated block comment, or may end inside a line comment (see
     *         {@link #mayEndInsideTableNameLineComment(String)})
     */
    private static String addTableRef(final TableReferences tableRefs, final Class<?> entityClass, final String tableAlias, final NamingPolicy namingPolicy) {
        final String tableName = getTableName(entityClass, namingPolicy);
        checkTableNameNotBlank(tableName, "tableName");

        if (QueryUtil.hasUnterminatedBlockComment(tableName)) {
            throw new IllegalArgumentException("tableName must not contain an unterminated block comment: " + tableName);
        }

        if (mayEndInsideTableNameLineComment(tableName)) {
            throw new IllegalArgumentException(lineCommentTableNameRejection(tableName));
        }

        // An alias cannot supply the missing relation in a comment-only declaration.
        if (!hasTableReferenceToken(tableName, DEFAULT_SQL_DIALECT)) {
            throw new IllegalArgumentException("tableName must contain more than comments: " + tableName);
        }

        final String qualifier = QueryUtil.tableQualifier(tableAlias);
        final boolean aliased = Strings.isNotEmpty(qualifier);
        final String reference = aliased ? qualifier : tableName;
        final String previous = tableRefs.byQualifier.putIfAbsent(reference, tableName);
        if (previous != null && !previous.equals(tableName)) {
            throw new IllegalArgumentException(
                    "Tables '" + previous + "' and '" + tableName + "' share the qualifier '" + reference + "'. Use distinct table aliases");
        }

        final String key = aliased ? tableName + " " + qualifier : tableName;
        if (previous == null) {
            tableRefs.declarations.add(!aliased || qualifier.equals(tableAlias) ? key : tableName + " " + tableAlias);
        }
        return key;
    }

    /**
     * The explicit-alias argument of {@code from(Class, alias)}-style entry points as it is rendered in a FROM reference
     * that {@link #appendOperationBeforeFrom(String)} re-parses: without control/Unicode-space padding, because that parser
     * treats the padding as a separator and qualifies columns with the stripped alias (while MySQL, PostgreSQL and SQLite
     * would read an emitted NBSP as part of the identifier). A {@link Selection} alias is not routed through here: the
     * {@code Dsl} entry points normalize its declaration when they snapshot the selection.
     */
    private static String fromReferenceAlias(final String alias, final Class<?> entityClass) {
        return isBlankOrSpaceOnly(alias) ? tableAlias(entityClass) : QueryUtil.normalizeTableAlias(alias);
    }

    /**
     * Whether a mapped table name may end inside a line comment, for the FROM table references composed without a builder
     * and therefore without a dialect: under the dialect-agnostic reading of {@link #endsInsideLineComment(String, boolean)}
     * (which includes the {@code '\n'}-only line ends of MySQL and SQLite for a name with a lone {@code '\r'}), or under
     * H2's, which also reads {@code //} as a line comment. SQL Server temporary-table names ({@code #tmp},
     * {@code ##glob}) and bracket-quoted names ({@code [a -- b]}) are not comments under these readings.
     */
    private static boolean mayEndInsideTableNameLineComment(final String tableName) {
        return mayOpenLineComment(tableName) && endsInsideLineComment(tableName, false)
                || tableName.contains("//") && endsInsideLineComment(tableName, false, false, true, true, SqlParser.tokenizer().tokenizerConfig());
    }

    /**
     * Cheap exact pre-check for a line-comment scan: every reading opens a line comment only with {@code --}, {@code #} or
     * (H2) {@code //}, so text without {@code '-'}, {@code '#'} and {@code '/'} (the common case) cannot end inside one and
     * skips the multi-reading scan, as for an entity table name on every FROM/JOIN build.
     */
    private static boolean mayOpenLineComment(final String sql) {
        return sql.indexOf('-') >= 0 || sql.indexOf('#') >= 0 || sql.indexOf('/') >= 0;
    }

    /**
     * The message of the {@code IllegalArgumentException} that rejects an entity's mapped table name ending inside a line
     * comment. The comment would swallow the alias or whatever follows the name, and ending it with a line feed instead
     * could leave the alias as the table ({@code FROM #tmp} + line feed + {@code h} reads table {@code h} on MySQL).
     */
    private static String lineCommentTableNameRejection(final String tableName) {
        return "tableName must not end inside a line comment: " + tableName;
    }

    /**
     * Creates a map with property names as keys and {@link Filters#QME} (question-mark expression) as values.
     * <p>This is useful for building INSERT/UPDATE column-to-placeholder maps that the builder will
     * later render as {@code ?} (or as {@code :name} / {@code #{name}} when named/iBATIS SQL is used).</p>
     *
     * <p>This is an internal helper available to subclasses; it is not part of the public API.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Within a subclass of AbstractQueryBuilder:
     * Map<String, SqlExpression> params = namedPlaceholders("firstName", "lastName");
     * }</pre>
     *
     * @param propNames the property names (must not be {@code null})
     * @return a map with property names mapped to {@code Filters.QME}
     * @throws IllegalArgumentException if {@code propNames} is {@code null}
     */
    @Beta
    protected static Map<String, SqlExpression> namedPlaceholders(final String... propNames) {
        N.checkArgNotNull(propNames, cs.propNames);

        final Map<String, SqlExpression> m = N.newLinkedHashMap(propNames.length);

        for (final String propName : propNames) {
            m.put(propName, Filters.QME);
        }

        return m;
    }

    /**
     * Creates a map with property names as keys and {@link Filters#QME} (question-mark expression) as values.
     * <p>This is useful for building INSERT/UPDATE column-to-placeholder maps that the builder will
     * later render as {@code ?} (or as {@code :name} / {@code #{name}} when named/iBATIS SQL is used).</p>
     *
     * <p>This is an internal helper available to subclasses; it is not part of the public API.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Within a subclass of AbstractQueryBuilder:
     * Map<String, SqlExpression> params = namedPlaceholders(Arrays.asList("firstName", "lastName"));
     * }</pre>
     *
     * @param propNames the collection of property names (must not be {@code null})
     * @return a map with property names mapped to {@code Filters.QME}
     * @throws IllegalArgumentException if {@code propNames} is {@code null}
     */
    @Beta
    protected static Map<String, SqlExpression> namedPlaceholders(final Collection<String> propNames) {
        N.checkArgNotNull(propNames, cs.propNames);

        final Map<String, SqlExpression> m = N.newLinkedHashMap(propNames.size());

        for (final String propName : propNames) {
            m.put(propName, Filters.QME);
        }

        return m;
    }

    /**
     * Validates that a raw SQL fragment contains something other than ASCII controls, whitespace or Unicode spaces.
     *
     * @param value the SQL fragment to validate
     * @param argName the argument name used in the exception message
     * @throws IllegalArgumentException if {@code value} is {@code null}, empty, or blank
     */
    static void checkSqlFragmentNotBlank(final String value, final String argName) {
        if (QueryUtil.isBlankOrControlOrSpaceOnly(value)) {
            throw new IllegalArgumentException(
                    argName + (Strings.isBlank(value) ? " must not be null, empty, or blank" : " must not consist only of control or space characters"));
        }
    }

    /**
     * Rejects a table name that would be empty after removing control and space padding.
     *
     * @param tableName the table name to validate
     * @param argName the argument name used in the exception message
     * @throws IllegalArgumentException if {@code tableName} is {@code null}, empty, or blank, or consists only of control
     *         or space characters
     */
    static void checkTableNameNotBlank(final String tableName, final String argName) {
        checkSqlFragmentNotBlank(tableName, argName);
    }

    /**
     * Validates that an array of raw SQL fragment arguments is not {@code null} or empty and contains
     * no {@code null}, empty, or blank element.
     *
     * @param values the SQL fragments to validate
     * @param argName the argument name used in the exception message
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty, or contains a {@code null}, empty, or blank element
     */
    static void checkSqlFragmentsNotBlank(final String[] values, final String argName) {
        N.checkArgNotEmpty(values, argName);

        for (int i = 0; i < values.length; i++) {
            // The indexed argument label is only needed when validation fails.
            if (QueryUtil.isBlankOrControlOrSpaceOnly(values[i])) {
                checkSqlFragmentNotBlank(values[i], argName + "[" + i + "]");
            }
        }
    }

    /**
     * Validates that a collection of raw SQL fragment arguments is not {@code null} or empty and contains
     * no {@code null}, empty, or blank element.
     *
     * @param values the SQL fragments to validate
     * @param argName the argument name used in the exception message
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty, or contains a {@code null}, empty, or blank element
     */
    static void checkSqlFragmentsNotBlank(final Collection<String> values, final String argName) {
        N.checkArgNotEmpty(values, argName);

        int i = 0;

        for (final String value : values) {
            if (QueryUtil.isBlankOrControlOrSpaceOnly(value)) {
                checkSqlFragmentNotBlank(value, argName + "[" + i + "]");
            }
            i++;
        }
    }

    /**
     * Takes one stable snapshot of a caller-owned collection and validates the same elements that
     * the builder will subsequently render. This also rejects collections whose reported size is
     * non-zero but whose iterator is empty.
     * @throws IllegalArgumentException if {@code values} is null or empty or contains a null, empty, or blank fragment
     */
    private static List<String> copyAndValidateSqlFragments(final Collection<String> values, final String argName) {
        N.checkArgNotNull(values, argName);

        final List<String> copy = new ArrayList<>(values);
        checkSqlFragmentsNotBlank(copy, argName);

        return copy;
    }

    /** Keeps the mutable, independent ArrayList passed to overridable collection overloads, with one array copy. */
    private static List<String> copySqlFragmentArray(final String[] values) {
        final List<String> copy = new ArrayList<>(values == null ? 0 : values.length);

        if (values != null) {
            Collections.addAll(copy, values);
        }

        return copy;
    }

    /**
     * Validates that a map carrying raw SQL fragments is not {@code null} or empty and that every key
     * is a non-blank {@link String}.
     *
     * @param values the map whose keys to validate
     * @param argName the argument name used in the exception message
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty, or has a key that is
     *         not a {@link String} or is {@code null}, empty, or blank
     */
    static void checkSqlFragmentKeysNotBlank(final Map<?, ?> values, final String argName) {
        N.checkArgNotEmpty(values, argName);

        for (final Map.Entry<?, ?> entry : values.entrySet()) {
            if (!(entry.getKey() instanceof String)) {
                throw new IllegalArgumentException(argName + " keys must be non-blank strings, but found: " + entry.getKey());
            }

            final String key = (String) entry.getKey();
            if (QueryUtil.isBlankOrControlOrSpaceOnly(key)) {
                checkSqlFragmentNotBlank(key, "Key in " + argName);
            }
        }
    }

    /**
     * Takes one insertion-order-preserving snapshot of a caller-owned map and validates the same
     * keys that the builder will subsequently render.
     * @throws IllegalArgumentException if {@code values} is null or empty or contains a key that is not a non-blank String
     */
    private static <V> Map<String, V> copyAndValidateSqlFragmentMap(final Map<String, V> values, final String argName) {
        N.checkArgNotNull(values, argName);

        final Map<String, V> copy = QueryUtil.copyDistinctKeys(values, argName);
        checkSqlFragmentKeysNotBlank(copy, argName);

        return copy;
    }

    /**
     * Validates the complete-sub-query argument of a set-operation overload
     * ({@code union}/{@code unionAll}/{@code intersect}/{@code except}/{@code minus} taking a single query
     * string, or the SQL built by the sibling-builder overloads). These overloads are dedicated to appending
     * a complete sub-query, so the argument must satisfy the {@link #isInlineQuery(String...)} heuristic.
     * The same validation is applied to every set-operation operand carried by a {@link Criteria}.
     *
     * @param query the query string to validate
     * @param operationName the set-operation SQL keyword (e.g. {@code "UNION"}) used in the error message
     * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, contains a semicolon outside quoted text or comments, or does not appear to be a {@code SELECT} sub-query
     */
    private void checkSetOperationSubQuery(final String query, final String operationName) {
        checkSqlFragmentNotBlank(query, "query");

        if (!isCompleteSelectSubQuery(query)) {
            throw new IllegalArgumentException("The query argument to " + operationName
                    + " must be a complete SELECT sub-query without an unquoted statement terminator (starting with 'SELECT', optionally wrapped in balanced parentheses, or containing 'SELECT ... FROM'), but was: \""
                    + query + "\". To start a new SELECT from a column list, use " + setOperationMethodName(operationName)
                    + "(Collection) followed by from(...).");
        }
    }

    /**
     * Validates a query captured for a builder-backed derived table or condition subquery.
     *
     * @throws IllegalArgumentException if {@code query} is null, blank, contains a semicolon outside quoted text or comments,
     *         or is not a complete syntactic SELECT query candidate
     */
    private void checkSubQuerySnapshot(final String query) {
        checkSqlFragmentNotBlank(query, "query");

        if (!isCompleteSelectSubQuery(query)) {
            throw new IllegalArgumentException(
                    "A builder-backed subquery must be a complete syntactic SELECT query candidate without an unquoted statement terminator, but was: \""
                            + query + "\"");
        }
    }

    /** Validates a structured subquery with a raw clause before its parent adopts any state. */
    final void checkRawClauseSubQuery(final String query) {
        checkSubQuerySnapshot(query);
        final boolean checkBindings = query.indexOf('?') >= 0 || query.indexOf(':') >= 0 || query.contains("#{");
        if (!checkBindings && query.indexOf('(') < 0 && query.indexOf(')') < 0) {
            return;
        }

        final FragmentScan scan = scanContext(query);
        final LexicalReading[] readings = withTargetLineEnds(lexicalReadings(query, false, true), query);
        final FragmentScan alternative = standardScan(query, scan);
        final boolean hasDollarTags = _dollarQuotes && SqlParser.containsDollarQuoteOpener(query, _h2);
        for (LexicalReading reading : readings) {
            // Preserve the established interpretation of parentheses inside dollar literals.
            // DEFAULT also accepts dollar identifiers, so check live markers under that reading too.
            final boolean checkDepth = !hasDollarTags || reading.dollarQuotes();
            if (!checkDepth && (!checkBindings || _dialectFamily != DialectFamily.DEFAULT)) {
                continue;
            }
            checkRawClauseSubQuery(query, checkBindings, checkDepth, reading, scan);
            if (alternative != null) {
                checkRawClauseSubQuery(query, checkBindings, checkDepth, reading, alternative);
            }
        }
    }

    private void checkRawClauseSubQuery(final String query, final boolean checkBindings, final boolean checkDepth, final LexicalReading reading,
            final FragmentScan scan) {
        StringBuilder checked = null;
        int copiedTo = 0;
        int depth = 0;

        final boolean postgres = isPostgres();
        // A SELECT can pass the read-query check yet close EXISTS (...) early, e.g. WHERE x = 1) OR (y = 2.
        // Check every prefix, not just the final depth. Ignore parentheses inside literals and comments.
        for (int i = 0, len = query.length(); i < len; i++) {
            if (query.charAt(i) == '#' && isAliasScannerHashCommentStart(query, i)
                    && (postgres || _dialectFamily == DialectFamily.SQL_SERVER && isSqlServerTempIdentifierAt(query, i))) {
                // ParsedSql can read XOR or a #temp qualifier as a comment. Preserve the
                // operator or identifier shape for marker detection without changing the SQL.
                if (checkBindings) {
                    if (checked == null) {
                        checked = new StringBuilder(len);
                    }
                    checked.append(query, copiedTo, i).append(postgres ? '^' : '_');
                    copiedTo = i + 1;
                }
                continue;
            }
            final int next = skipScannedQuotedOrComment(query, i, reading, scan);
            if (next != i) {
                // ParsedSql has no target dialect. Mask dialect-specific comments and quoted text
                // whose closing delimiter it could read differently (e.g. 'C:\' AND id = ?).
                // Keep the original SQL for rendering and preserve the token kind for JSON operators.
                final char ch = query.charAt(i);
                final boolean comment = isScannedCommentStart(ch);
                if (checkBindings && (comment || ch == '\'' && i > 0 && (query.charAt(i - 1) == 'q' || query.charAt(i - 1) == 'Q')
                        || (ch == '\'' || ch == '"' || ch == '`') && query.indexOf('\\', i, next) >= 0)) {
                    if (checked == null) {
                        checked = new StringBuilder(len);
                    }
                    checked.append(query, copiedTo, i);
                    if (comment) {
                        checked.append(' ');
                    } else {
                        checked.append(ch).append(ch);
                    }
                    copiedTo = next;
                }
                i = next - 1;
            } else if (checkBindings && !_bracketQuotedIdentifiers && (query.charAt(i) == '[' || query.charAt(i) == ']')) {
                // Keep array contents visible to the dialect-neutral marker scanner. Quoted
                // brackets were skipped above, and the original query is never modified.
                if (checked == null) {
                    checked = new StringBuilder(len);
                }
                checked.append(query, copiedTo, i).append(query.charAt(i) == '[' ? '(' : ')');
                copiedTo = i + 1;
            } else if (checkBindings && query.charAt(i) == '$' && SqlParser.dollarQuoteTagEnd(query, i, false) >= 0) {
                // A live dollar-prefixed identifier must not start a new literal in the dialect-neutral parser.
                if (checked == null) {
                    checked = new StringBuilder(len);
                }
                checked.append(query, copiedTo, i).append('_');
                copiedTo = i + 1;
            } else if (isHashPairToken(query, i, reading)) {
                i++;
            } else if (checkDepth && query.charAt(i) == '(') {
                depth++;
            } else if (checkDepth && query.charAt(i) == ')' && --depth < 0) {
                break;
            } else if (checkBindings && _dialectFamily == DialectFamily.MYSQL && query.startsWith("--", i)) {
                // The dialect scanner left this pair visible, so it is arithmetic. Otherwise
                // ParsedSql would miss a live marker in e.g. "balance--1 AND user_id = ?".
                if (checked == null) {
                    checked = new StringBuilder(len);
                }
                checked.append(query, copiedTo, i + 1).append(' ');
                copiedTo = i + 1;
            }
        }
        if (depth != 0) {
            throw new IllegalArgumentException("Unbalanced parentheses in a structured subquery with a raw clause: " + query);
        }

        // Raw clause text has no binding list. Let ParsedSql distinguish operators from markers.
        if (checkBindings) {
            final String text = checked == null ? query : checked.append(query, copiedTo, query.length()).toString();
            if (ParsedSql.parse(text).parameterCount() != 0) {
                throw new IllegalArgumentException("A raw subquery clause cannot supply parameter bindings. Use a predicate or Criteria instead");
            }
        }
    }

    /**
     * Whether the non-blank {@code query} is a complete SELECT sub-query: it satisfies the {@link #isInlineQuery(String...)}
     * heuristic, has no statement terminator outside quoted text and comments, and is a syntactic read query.
     */
    private boolean isCompleteSelectSubQuery(final String query) {
        return isInlineQuery(_tokenizer, query) && !containsStatementTerminator(query) && _tokenizer.isSyntacticallyReadQuery(query);
    }

    /**
     * Finds statement terminators outside quoted text and comments. A composed query operand must be
     * one query expression: even a final semicolon would terminate a set operation before its trailing
     * clauses, or appear illegally before a subquery's closing parenthesis.
     *
     * <p>The text is read with this builder's dialect rules, and every reading the gate cannot rule out is checked: a
     * semicolon visible under ANY of them is reported (fail closed). Besides the readings of
     * {@link #lexicalReadings(String, boolean, boolean)} (both string-escape conventions outside MySQL; under the
     * dialect-agnostic default also a {@code ##} that opens a MySQL hash comment), see
     * {@link #withFailClosedVariants(LexicalReading[], String)}. Outside MySQL a {@code ##} pair is otherwise one operator
     * token, so the second {@code '#'} of PostgreSQL's {@code p ## l} cannot open a comment that hides a later {@code ;}.</p>
     *
     * @param query the non-{@code null} query text to inspect
     * @return {@code true} if an unquoted, uncommented semicolon occurs
     */
    private boolean containsStatementTerminator(final String query) {
        if (query.indexOf(';') < 0) {
            return false;
        }

        final FragmentScan scan = scanContext(query);
        final FragmentScan alternative = standardScan(query, scan);

        for (final LexicalReading reading : withFailClosedVariants(lexicalReadings(query, true, true), query)) {
            if (containsStatementTerminator(query, reading, scan) || alternative != null && containsStatementTerminator(query, reading, alternative)) {
                return true;
            }
        }

        return false;
    }

    /** Scans for a semicolon outside quoted text and comments under one lexical reading. */
    private boolean containsStatementTerminator(final String query, final LexicalReading reading, final FragmentScan scan) {
        for (int i = 0, len = query.length(); i < len; i++) {
            final int next = skipScannedQuotedOrComment(query, i, reading, scan);

            if (next != i) {
                i = next - 1;
            } else if (isHashPairToken(query, i, reading)) {
                // PostgreSQL's "##" operator: its second '#' must not open a hash comment that hides a later ';'.
                i++;
            } else if (query.charAt(i) == ';') {
                return true;
            }
        }

        return false;
    }

    /**
     * Maps a set-operation SQL keyword to the builder method that accepts a column list, so the remediation
     * hint in {@link #checkSetOperationSubQuery(String, String)} names a method that actually exists
     * ({@code "UNION ALL"} -&gt; {@code unionAllSelect}, not {@code "UNION ALL(Collection)"}).
     *
     * @param operationName the set-operation SQL keyword
     * @return the corresponding builder method name, or {@code operationName} itself if it is not a known keyword
     */
    private static String setOperationMethodName(final String operationName) {
        return switch (operationName) {
            case SK.UNION -> "unionSelect";
            case SK.UNION_ALL -> "unionAllSelect";
            case SK.INTERSECT -> "intersectSelect";
            case SK.EXCEPT -> "exceptSelect";
            case SK.EXCEPT_MINUS -> "minusSelect";
            default -> operationName;
        };
    }

    /**
     * Returns the {@link SqlDialect} this builder renders SQL with.
     *
     * @return the complete rendering and tokenizer configuration bound to this builder
     */
    public SqlDialect sqlDialect() {
        return sqlDialect;
    }

    /**
     * Specifies the target table for an {@code INSERT} or {@code INSERT ... SELECT} operation.
     * <p>Must be called after setting the columns/values via {@code insert(...)} or the columns to copy via {@code select(...)}.
     * When chained after {@code select(...)}, the eventual {@code from(...)} call appends the source query, producing
     * {@code INSERT INTO target (cols) SELECT cols FROM source}. A projection that is a single wildcard
     * ({@code *} or {@code alias.*}) omits the target column list: {@code INSERT INTO target SELECT * FROM source}.
     * For a column reference, the destination is the column itself, without a qualifier or an alias.
     * For example, {@code u.name AS displayName} contributes {@code name}. A mapped path such
     * as {@code p . fullName} resolves the same property as {@code p.fullName}. A dot inside a quoted
     * identifier stays part of the name. A leading {@code DISTINCT}, {@code DISTINCTROW} or {@code ALL}
     * and parentheses around a single column are removed from the destination.
     * An expression such as {@code count(*) AS itemCount} uses the explicit alias as the target property
     * ({@code item_count} with snake case). For {@code select(Map)} the map value supplies that alias.
     * This includes null and truth-value literals in any case, and bare SQL values such as
     * {@code CURRENT_TIMESTAMP} in upper case. A lower-case {@code current_user} remains a column name.
     * A column such as {@code s.scores[1]} contributes {@code scores[1]} where array subscripts are
     * supported. An array constructor or calculation such as {@code price + scores[1] AS total} uses
     * its alias. A calculation may reference a sub-entity column, as in {@code devices.id + 1 AS nextId},
     * when the source query includes the corresponding table. Each explicit {@code AS} must be followed by one column alias.
     * Expressions without explicit aliases and text with implicit aliases are passed
     * through and may be invalid target columns.</p>
     *
     * <p>Comma-separated items are rendered individually on both sides of the copy. Each {@link Selection}
     * supplies its own source mapping. An explicit destination entity passed to {@link #into(Class)}
     * overrides those destination names. Two items cannot target the same rendered column.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String insertSql = PSC.insert("firstName", "lastName").into("account").build().query();
     * // Output: INSERT INTO account (first_name, last_name) VALUES (?, ?)
     *
     * String insertSelectSql = PSC.select("firstName").into("account_backup").from("account").build().query();
     * // Output: INSERT INTO account_backup (first_name) SELECT first_name AS "firstName" FROM account
     *
     * String copyAllSql = PSC.select("*").into("account_backup").from("account").build().query();
     * // Output: INSERT INTO account_backup SELECT * FROM account
     * }</pre>
     *
     * @param tableName the name of the target table (must not be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current operation is neither {@code ADD} nor {@code QUERY}, if columns/values
     *             have not been set, or if it is called after SQL has already been emitted (e.g., after {@code from()} or a second {@code into()});
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code tableName} is {@code null}, blank, contains only comments or control and
     *         space characters, or contains an unterminated block comment,
     *         or if a staged column name contains a SQL comment token, two values target the same rendered
     *         column, a value is a {@link NamedProperty}, or a structured value subquery selects multiple columns;
     *         or if, for a plain {@code INSERT}, a staged column names a sub-entity property of the entity mapping or one of its
     *         {@code root.prop} paths (its columns belong to the sub-entity's table, while {@code VALUES} has one value per staged name);
     *         or if, for {@code INSERT ... SELECT}, a wildcard select item ({@code *} or {@code alias.*}) is combined with other select items,
     *         or a select item names a sub-entity property of the entity mapping or one of its {@code root.prop} paths (sub-entity
     *         columns are rendered qualified with the sub-entity's table, so they cannot name target columns),
     *         a wildcard has an explicit alias, a map alias conflicts with an inline alias, multiple columns share one map alias, two items have the same
     *         destination, an inline {@code AS} lacks a single alias, or a computed item's alias is not a single target name;
     *         or if a rendered value contains an invalid condition or incompatible subquery, or, under
     *         {@code RAW_SQL}, a non-finite floating-point value or a Number whose text is not a decimal SQL literal.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    public This into(final String tableName) {
        checkCanAppendInto();
        // Also rejects a control- or space-character-only name, which would render no table.
        checkTableNameNotBlank(tableName, "tableName");

        // Like from(...): not trim(), which keeps Unicode-space padding such as U+00A0 glued to the emitted name.
        final String normalizedTableName = stripControlAndSpacePadding(tableName);

        return mutateAtomically(false, () -> appendIntoClause(normalizedTableName, false));
    }

    /**
     * Renders the {@code INSERT INTO} clause (and, for {@code ADD} operations, the {@code VALUES} list)
     * after the public {@code into(...)} entry point has installed its mutation checkpoint. Rendering a
     * column can still reject an unsafe fragment after the INSERT prefix has been emitted, and
     * named-parameter rendering updates several correlated collections, so this must run transactionally.
     *
     * @param normalizedTableName the validated target table name, stripped of control and space padding
     * @param targetMappingInstalled whether the installed entity mapping is the target entity's ({@code into(Class)} /
     *        {@code into(String, Class)}). Otherwise each source supplies its own mapping.
     * @throws IllegalArgumentException if {@code normalizedTableName} contains an unterminated block comment (checked last),
     *         if a column is null, blank, or contains a SQL comment token, an INSERT ... SELECT wildcard
     *         item is combined with other select items, an INSERT column or INSERT ... SELECT item names a sub-entity property
     *         or one of its {@code root.prop} paths, or a rendered value has an invalid condition,
     *         incompatible subquery, or non-finite or non-decimal RAW_SQL number
     * @throws IllegalStateException if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    private void appendIntoClause(final String normalizedTableName, final boolean targetMappingInstalled) {
        _tableName = normalizedTableName;

        _sb.append(_INSERT);
        _sb.append(_SPACE_INTO_SPACE);

        // Like from(String), terminate a trailing line comment ("t -- c"; trim() removed any newline) so it cannot swallow the column list.
        appendSqlFragment(normalizedTableName);

        if (_op == OperationType.QUERY) {
            appendInsertSelectColumnList(targetMappingInstalled);
        } else {
            final Collection<String> insertColumnNames = stagedInsertColumnNames();
            checkInsertColumnsAreNotSubEntityColumns(insertColumnNames);
            _sb.append(_SPACE);
            _sb.append(SK._PARENTHESIS_L);

            // A column-only template can deliberately repeat a placeholder. Values supplied together,
            // however, must still have distinct destinations after column mapping and naming conversion.
            final int[] targets = N.isEmpty(_propOrColumnNames) ? assignmentTargets(insertColumnNames.size()) : null;
            int colIdx = 0;
            for (final String columnName : insertColumnNames) {
                if (colIdx++ > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                appendAssignmentColumn(columnName, targets);
            }

            _sb.append(SK._PARENTHESIS_R);
            _sb.append(_SPACE_VALUES_SPACE);

            _sb.append(SK._PARENTHESIS_L);

            if (N.notEmpty(_propOrColumnNames)) {
                switch (_sqlPolicy) {
                    case RAW_SQL:
                    case PARAMETERIZED_SQL: {
                        _hasGeneratedParameterPlaceholder = true;

                        final int count = insertColumnNames.size();
                        _sb.ensureCapacity(QueryUtil.checkPlaceholderLength(count, (long) _sb.length() + 1));
                        QueryUtil.appendPlaceholders(_sb, count);

                        break;
                    }

                    case NAMED_SQL: {
                        int i = 0;
                        for (final String columnName : insertColumnNames) {
                            if (i++ > 0) {
                                _sb.append(_COMMA_SPACE);
                            }

                            appendNamedParameter(nextNamedParameterName(columnName));
                        }

                        break;
                    }

                    case IBATIS_SQL: {
                        int i = 0;
                        for (final String columnName : insertColumnNames) {
                            if (i++ > 0) {
                                _sb.append(_COMMA_SPACE);
                            }

                            _sb.append("#{");
                            _sb.append(nextNamedParameterName(columnName));
                            _sb.append('}');
                        }

                        break;
                    }

                    default:
                        throw new UnsupportedOperationException("SQL policy not supported: " + _sqlPolicy); //NOSONAR
                }
            } else if (N.notEmpty(_props)) {
                appendInsertProps(_props, insertColumnNames);
            } else {
                int i = 0;
                for (final Map<String, Object> localProps : _propsList) {
                    if (i++ > 0) {
                        _sb.append(SK._PARENTHESIS_R);
                        _sb.append(_COMMA_SPACE);
                        _sb.append(SK._PARENTHESIS_L);
                    }

                    appendInsertProps(localProps, insertColumnNames, i - 1);
                }
            }

            _sb.append(SK._PARENTHESIS_R);
        }

        // Checked last, so an input whose columns or values are rejected above keeps that message; the caller's
        // checkpoint discards the partial output.
        final String tableNameRejection = tableReferenceRejection("tableName", normalizedTableName);

        if (tableNameRejection != null) {
            throw new IllegalArgumentException(tableNameRejection);
        }
    }

    /** Staged INSERT keys or single-source SELECT items. A multi-select keeps its per-source mappings. */
    private Collection<String> stagedInsertColumnNames() {
        if (N.notEmpty(_propOrColumnNames)) {
            return _propOrColumnNames;
        } else if (N.notEmpty(_propOrColumnNameAliases)) {
            return _propOrColumnNameAliases.keySet();
        } else {
            final Map<String, Object> localProps = N.isEmpty(_props) ? _propsList.iterator().next() : _props;
            return localProps.keySet();
        }
    }

    /** Derives the target list and keeps the exact same item boundaries for the later SELECT. */
    private void appendInsertSelectColumnList(final boolean targetMappingInstalled) {
        if (N.isEmpty(_multiSelects)) {
            final Collection<String> staged = stagedInsertColumnNames();
            final Collection<String> items = splitTopLevelSelectItems(staged);
            if (items.size() != staged.size()) {
                if (N.notEmpty(_propOrColumnNameAliases)) {
                    throw new IllegalArgumentException("INSERT ... SELECT requires a single column per map alias");
                }
                // The normal single-expression renderer keeps everything after the first AS verbatim.
                // Splitting only the destination would leave subsequent source properties unmapped.
                _propOrColumnNames = items;
            }
            if (isSoleWildcardProjection(items)) {
                if (N.notEmpty(_propOrColumnNameAliases)) {
                    throw new IllegalArgumentException("INSERT ... SELECT cannot alias a wildcard");
                }
                return;
            }
            appendInsertSelectItems(items, 0, assignmentTargets(items.size()), null);
        } else if (!appendMultiSelectTargetColumns(targetMappingInstalled)) {
            return;
        }
        _sb.append(SK._PARENTHESIS_R);
    }

    /** Returns false for a sole wildcard, which has no target column list. */
    private boolean appendMultiSelectTargetColumns(final boolean targetMappingInstalled) {
        final Class<?> installedMapping = _entityClass;
        // Stage each group's boundaries once. One target index must cover collisions across groups
        // even when a group's comma-separated items expand into several destination columns.
        final List<Collection<String>> groups = new ArrayList<>(_multiSelects.size());
        List<Selection> splitSelections = null;
        int columnCount = 0;
        boolean wildcard = false;
        for (int i = 0; i < _multiSelects.size(); i++) {
            final Selection selection = _multiSelects.get(i);
            final Collection<String> staged = selection.selectedPropNames();
            final Collection<String> items = splitTopLevelSelectItems(staged);
            groups.add(items);
            if (items.isEmpty()) {
                continue;
            }
            if (items.size() != staged.size()) {
                // Keep the checkpoint's original list untouched in case a later item fails validation.
                if (splitSelections == null) {
                    splitSelections = new ArrayList<>(_multiSelects);
                }
                splitSelections.set(i, selection.toBuilder().includedPropNames(items).build());
            }
            if (wildcard || isSoleWildcardProjection(items)) {
                if (wildcard || columnCount > 0) {
                    throw new IllegalArgumentException("INSERT ... SELECT cannot combine a wildcard with other select items");
                }
                wildcard = true;
                continue;
            }
            columnCount = Math.addExact(columnCount, items.size());
        }

        if (wildcard) {
            return false;
        }
        final int[] targets = assignmentTargets(columnCount);
        int columnIndex = 0;
        final Map<String, Integer> owners = groups.size() > 1 && groups.stream().anyMatch(AbstractQueryBuilder::hasNestedColumn)
                ? selectionOwners(_multiSelects)
                : Collections.emptyMap();
        for (int i = 0; i < groups.size(); i++) {
            final Collection<String> items = groups.get(i);
            if (items.isEmpty()) {
                continue;
            }
            final Selection selection = _multiSelects.get(i);
            // A scalar property of one entity can name a whole child entity on another. Check the source
            // in its own scope even when an explicit target class will supply the physical column name.
            setEntityClass(selection.entityClass());
            if (!owners.isEmpty()) {
                checkSiblingInsertColumns(items, i, owners, columnIndex == 0);
            }
            final String sourceAlias = QueryUtil.tableQualifier(selection.tableAlias());
            if (targetMappingInstalled && installedMapping != _entityClass) {
                checkInsertSelectItemsAreNotSubEntityColumns(items, sourceAlias, columnIndex == 0);
                setEntityClass(installedMapping);
                appendInsertSelectItems(items, columnIndex, targets, null);
            } else {
                appendInsertSelectItems(items, columnIndex, targets, sourceAlias);
            }
            columnIndex += items.size();
        }
        if (splitSelections != null) {
            _multiSelects = splitSelections;
        }
        if (installedMapping != _entityClass) {
            setEntityClass(installedMapping);
        }
        return true;
    }

    /** Appends one group under its effective target mapping. Only the first item may carry a SELECT quantifier. */
    private void appendInsertSelectItems(final Collection<String> items, int columnIndex, final int[] targets, final String sourceAlias) {
        for (final String item : items) {
            final TopLevelAlias alias = findTopLevelAlias(item, true);
            final String source = insertSelectSource(item, alias, columnIndex == 0);
            checkInsertSelectColumn(item, source, sourceAlias, alias);
            if (endsWithWildcard(source)) {
                throw new IllegalArgumentException("INSERT ... SELECT cannot alias a wildcard: " + item);
            }
            // Validate sub-entity paths while their root is still visible. A source qualifier belongs
            // in SELECT only, and removing it may reveal a target property that would expand again.
            final String target = insertSelectTarget(item, source, alias);
            if (target != item) {
                // appendColumnName validates only the retained target. Reject comments in the discarded
                // qualifier or alias now, before into() commits the prefix and the pending projection.
                checkColumnNameFragment(item);
            }
            if (target != source && expandsAsSubEntityProperty(target, false)) {
                throw new IllegalArgumentException("INSERT ... SELECT cannot target the sub-entity property '" + target + "' from '" + source + "'");
            }
            if (columnIndex++ == 0) {
                _sb.append(SK.SPACE_PARENTHESIS_L);
            } else {
                _sb.append(_COMMA_SPACE);
            }
            appendAssignmentColumn(target, targets);
        }
    }

    /**
     * A simple column keeps its name even when the SELECT gives it a result label. For a computed
     * expression a single explicit alias is the only available destination. Keep array subscripts
     * intact because PostgreSQL accepts them as assignment targets.
     */
    private String insertSelectTarget(final String item, final String source, final TopLevelAlias alias) {
        final boolean mapAlias = N.notEmpty(_propOrColumnNameAliases);
        if (mapAlias && alias != null) {
            throw new IllegalArgumentException("INSERT ... SELECT cannot combine an inline alias with a map alias: " + item);
        }

        // Source items have already been split. Reject an unfinished or compound AS
        // even when the source column supplies its own destination name.
        final String inlineAlias = alias == null ? null : insertSelectAlias(source, item.substring(alias.aliasStart()));
        final boolean hasAlias = mapAlias || alias != null;
        if (!hasAlias && source.indexOf('.') < 0) {
            return source;
        }

        final int nameStart = lastColumnNameStart(source, 0, source.length(), true);
        if (nameStart > 0) {
            return source.substring(nameStart);
        }

        if (!hasAlias || nameStart == 0 && !QueryUtil.isSqlValueExpression(source)) {
            return source;
        }

        // A map label is quoted in the SELECT and can contain a dot. Require a
        // single identifier only when we need that label as a destination name.
        return mapAlias ? insertSelectAlias(source, _propOrColumnNameAliases.get(item)) : inlineAlias;
    }

    private String insertSelectAlias(final String source, final String alias) {
        final String target = stripSelectItemPadding(alias);
        Dsl.validateColumnAlias(source, target);
        if (lastColumnNameStart(target, 0, target.length(), false) != 0) {
            throw new IllegalArgumentException("INSERT ... SELECT requires a single alias for expression: " + source);
        }
        return target;
    }

    /**
     * Rejects an {@code INSERT ... SELECT} item that, under the installed entity mapping, names a sub-entity property or
     * one of its {@code root.prop} paths. Its columns are rendered qualified with the sub-entity's table (and a sub-entity
     * root expands to all of them), which can name neither the target table's columns nor match them one to one.
     * Each item is checked before removal of its qualifier or substitution of a computed expression's alias.
     *
     * @param selectItems the staged select items
     * @param sourceAlias the qualifier used for properties of this source, if any
     * @param firstItem whether the first item in this group can include a SELECT quantifier
     * @throws IllegalArgumentException if an item names a sub-entity property or one of its {@code root.prop} paths
     */
    private void checkInsertSelectItemsAreNotSubEntityColumns(final Collection<String> selectItems, final String sourceAlias, boolean firstItem) {
        if (_entityInfo == null || N.isEmpty(_entityInfo.subEntityPropNameList)) {
            return;
        }

        for (final String selectItem : selectItems) {
            final boolean leadingItem = firstItem;
            firstItem = false;

            if (selectItem == null) {
                continue;
            }

            final TopLevelAlias alias = findTopLevelAlias(selectItem, true);
            checkInsertSelectColumn(selectItem, insertSelectSource(selectItem, alias, leadingItem), sourceAlias, alias);
        }
    }

    private static Map<String, Integer> selectionOwners(final List<Selection> selections) {
        final Map<String, Integer> owners = HashMap.newHashMap(selections.size());
        for (int i = 0; i < selections.size(); i++) {
            final String alias = QueryUtil.tableQualifier(selections.get(i).tableAlias());
            if (Strings.isNotEmpty(alias)) {
                owners.put(alias, i);
            }
        }
        return owners;
    }

    // A selection can project a sibling's columns. Validate direct paths against the entity owning the qualifier.
    private void checkSiblingInsertColumns(final Collection<String> items, final int source, final Map<String, Integer> owners, boolean firstItem) {
        for (final String item : items) {
            final boolean leadingItem = firstItem;
            firstItem = false;
            if (item == null || item.indexOf('.') == item.lastIndexOf('.')) {
                continue;
            }
            final TopLevelAlias alias = findTopLevelAlias(item, true);
            final String column = insertSelectSource(item, alias, leadingItem);
            final int dot = column.indexOf('.');
            if (dot <= 0 || _propColumnNameMap != null && _propColumnNameMap.containsKey(column)) {
                continue;
            }
            final Integer owner = owners.get(stripSelectItemPadding(column.substring(0, dot)));
            if (owner != null && owner != source && lastColumnNameStart(column, 0, column.length(), true) >= 0) {
                final Class<?> type = _multiSelects.get(owner).entityClass();
                if (Beans.isBeanClass(type) && isSubEntityPropPath(stripSelectItemPadding(column.substring(dot + 1)), ParserUtil.getBeanInfo(type))) {
                    throw new IllegalArgumentException("INSERT ... SELECT cannot derive a target column from the sub-entity select item '" + item + "'");
                }
            }
        }
    }

    private void checkInsertSelectColumn(final String selectItem, final String column, final String sourceAlias, final TopLevelAlias alias) {
        if (_entityInfo == null || _entityInfo.subEntityPropNameList.isEmpty()) {
            return;
        }

        // Removing a qualifier to derive a destination must not hide a source sub-entity.
        // For example, a.devices.name reads the same child column as devices.name.
        String path = column;
        if (Strings.isNotEmpty(sourceAlias) && column.startsWith(sourceAlias) && !_propColumnNameMap.containsKey(column)) {
            int dot = sourceAlias.length();
            while (dot < column.length() && isWhitespaceOrSpaceChar(column.charAt(dot))) {
                dot++;
            }
            if (dot < column.length() && column.charAt(dot) == SK._PERIOD) {
                path = stripSelectItemPadding(column.substring(dot + 1));
            }
        }

        if (expandsAsSubEntityProperty(path, false) || isSubEntityPropPath(path)) {
            // A calculation can start with a child path, just as it can end with one.
            // Its explicit alias supplies the target without copying a qualified column.
            if ((alias != null || N.notEmpty(_propOrColumnNameAliases)) && lastColumnNameStart(column, 0, column.length(), true) < 0) {
                return;
            }
            throw new IllegalArgumentException("INSERT ... SELECT cannot derive a target column from the sub-entity select item '" + selectItem
                    + "': sub-entity columns are rendered qualified with the sub-entity's table. Select plain columns of the source table instead");
        }
    }

    /**
     * Rejects a plain {@code INSERT} column that, under the installed entity mapping, names a sub-entity property or one of
     * its {@code root.prop} paths. The column list would render the sub-entity's table-qualified columns (a root expands to
     * all of them) while {@code VALUES} keeps one value per staged name, and those columns are not the target table's.
     *
     * @param insertColumnNames the staged {@code insert(...)} property names or value keys
     * @throws IllegalArgumentException if a column names a sub-entity property or one of its {@code root.prop} paths
     */
    private void checkInsertColumnsAreNotSubEntityColumns(final Collection<String> insertColumnNames) {
        if (_entityInfo == null || N.isEmpty(_entityInfo.subEntityPropNameList)) {
            return;
        }

        for (final String columnName : insertColumnNames) {
            if (columnName != null && (expandsAsSubEntityProperty(columnName, false) || isSubEntityPropPath(stripSelectItemPadding(columnName)))) {
                throw new IllegalArgumentException("INSERT cannot target the sub-entity property '" + columnName
                        + "': its columns belong to the sub-entity's table. Insert plain columns of the target table instead");
            }
        }
    }

    /**
     * Splits any comma-separated {@code SELECT} item into its individual top-level projection items so each item's
     * {@code AS} alias and sub-entity status are resolved independently; returns {@code selectItems} unchanged when no
     * item contains a comma.
     */
    private Collection<String> splitTopLevelSelectItems(final Collection<String> selectItems) {
        boolean hasComma = false;
        for (final String item : selectItems) {
            if (item != null && item.indexOf(',') >= 0) {
                hasComma = true;
                break;
            }
        }
        if (!hasComma) {
            return selectItems;
        }

        final List<String> result = new ArrayList<>(selectItems.size() + 2);
        for (final String item : selectItems) {
            if (item == null || item.indexOf(',') < 0) {
                result.add(item);
                continue;
            }

            final SqlParser.QuoteScanMemo quotes = expressionQuoteMemo(item);
            final boolean standard = preferStandardProjectionStrings(item);
            final ProjectionBrackets brackets = projectionBrackets(item);
            int depth = 0;
            int start = 0;
            for (int i = 0, len = item.length(); i < len; i++) {
                final char ch = item.charAt(i);

                // A string in a subscript can contain both ']' and a comma. Scan the string as
                // a unit so neither character ends an INSERT ... SELECT item prematurely.
                if (ch == '[' && brackets != null && brackets.accept(item, i)) {
                    continue;
                }

                final int skipped = standard && ch == '\'' ? expressionQuoteEnd(item, i, false, false, quotes) : skipQuotedTextOrComment(item, i, quotes);
                if (skipped < 0) {
                    break;
                } else if (skipped != i) {
                    if (brackets != null && ch != '[' && (isScannedQuoteStart(ch) || ch == '$')) {
                        brackets.accept(item, i); // A quoted token breaks a chain, a comment does not.
                    }
                    i = skipped - 1;
                    continue;
                }

                if (brackets != null && (isWhitespaceOrSpaceChar(ch) || brackets.accept(item, i))) {
                    continue;
                }

                if (ch == '(' || (!_bracketQuotedIdentifiers && ch == '[')) {
                    depth++;
                } else if ((ch == ')' || (!_bracketQuotedIdentifiers && ch == ']')) && depth > 0) {
                    depth--;
                } else if (ch == ',' && depth == 0) {
                    result.add(item.substring(start, i));
                    start = i + 1;
                }
            }
            result.add(item.substring(start));
        }

        return result;
    }

    /**
     * Extracts the source expression of a staged select item, without an explicit {@code AS} alias,
     * surrounding space, parentheses around a single column or the first item's set quantifier.
     * This includes the entire PostgreSQL {@code DISTINCT ON (...)} prefix.
     *
     * @param selectItem the staged select item
     * @param selectAlias the top-level alias boundary, or {@code null}
     * @param leadingItem whether {@code selectItem} is the first item of the projection
     * @return the normalized source expression
     */
    private String insertSelectSource(final String selectItem, final TopLevelAlias selectAlias, final boolean leadingItem) {
        final String column = stripSelectItemPadding(selectAlias == null ? selectItem : selectItem.substring(0, selectAlias.expressionEnd()));

        if (leadingItem) {
            final String unquantifiedColumn = withoutLeadingSelectQuantifier(column);

            if (unquantifiedColumn != null) {
                return unquantifiedColumn;
            }
        }

        // A parenthesized column ("(name)", "((t.name))") is no valid target column: name the column itself.
        return withoutEnclosingParentheses(column);
    }

    /**
     * Returns the column that a padding-stripped select item starting with a set quantifier ({@code DISTINCT},
     * {@code DISTINCTROW} or {@code ALL} followed by whitespace or {@code '('}, including PostgreSQL's
     * {@code DISTINCT ON (expr, ...)}) names: the text after the quantifier, without parentheses around a single column
     * ({@code DISTINCT(name)} -> {@code name}; see {@link #withoutEnclosingParentheses(String)}). The quantifier
     * belongs to the SELECT, not to the column. Returns {@code null} if {@code column} starts with no quantifier.
     */
    private String withoutLeadingSelectQuantifier(final String column) {
        for (final String quantifier : SELECT_QUANTIFIERS) {
            final int len = quantifier.length();

            if (column.length() > len && column.regionMatches(true, 0, quantifier, 0, len)
                    && (isWhitespaceOrSpaceChar(column.charAt(len)) || column.charAt(len) == '(')) {
                final String rest = stripSelectItemPadding(column.substring(len));

                return withoutEnclosingParentheses(DISTINCT.equals(quantifier) ? withoutDistinctOnList(rest) : rest);
            }
        }

        return null;
    }

    /**
     * Returns the text after the {@code ON (expr, ...)} list of a {@code DISTINCT ON} quantifier that starts {@code str}, or
     * {@code str} itself if it does not start with a complete {@code ON (...)} list. Quoted text inside the list is skipped,
     * including dollar-quoted strings under this builder's dialect, so a {@code ')'} in a literal does not close it.
     */
    private String withoutDistinctOnList(final String str) {
        final int len = str.length();

        if (len < 3 || !str.regionMatches(true, 0, "ON", 0, 2) || !(str.charAt(2) == '(' || isWhitespaceOrSpaceChar(str.charAt(2)))) {
            return str;
        }

        int i = 2;

        while (i < len && isWhitespaceOrSpaceChar(str.charAt(i))) {
            i++;
        }

        if (i >= len || str.charAt(i) != '(') {
            return str;
        }

        final SqlParser.QuoteScanMemo quotes = expressionQuoteMemo(str);
        final boolean standard = preferStandardProjectionStrings(str);
        for (int depth = 0; i < len; i++) {
            // Parentheses inside $$...$$ or $tag$...$tag$ are literal text, not the end of DISTINCT ON. Reuse the
            // renderer's dollar-quote boundaries so its expression cannot leak into the INSERT target column list.
            final int skipped = standard && str.charAt(i) == '\'' ? expressionQuoteEnd(str, i, false, false, quotes) : skipQuotedTextOrComment(str, i, quotes);

            if (skipped < 0) {
                return str; // An unterminated literal cannot contain the list's closing parenthesis.
            } else if (skipped != i) {
                i = skipped - 1;
            } else if (str.charAt(i) == '(') {
                depth++;
            } else if (str.charAt(i) == ')' && --depth == 0) {
                return stripSelectItemPadding(str.substring(i + 1));
            }
        }

        return str;
    }

    /**
     * Returns the column reference that {@code str} parenthesizes, at any nesting depth ({@code (name)},
     * {@code ((t.name))} -> {@code name}, {@code t.name}), or {@code str} itself if it is no such group. A row value
     * ({@code (a, b)}), a literal, a subquery or another expression ({@code (a+b)}, {@code (lower(name))}), or several
     * groups ({@code (a) + (b)}) name no target column: unwrapping them would only trade one invalid target for another,
     * and a row value's commas would even change the target column count. Runs in linear time.
     *
     * @param str the candidate column expression
     * @return the unwrapped column reference, or {@code str} unchanged
     */
    private String withoutEnclosingParentheses(final String str) {
        final int len = str.length();
        int start = 0;
        int end = len;
        int openings = 0;
        int closings = 0;

        while (start < end && (str.charAt(start) == '(' || isWhitespaceOrSpaceChar(str.charAt(start)))) {
            if (str.charAt(start++) == '(') {
                openings++;
            }
        }

        while (end > start && (str.charAt(end - 1) == ')' || isWhitespaceOrSpaceChar(str.charAt(end - 1)))) {
            if (str.charAt(--end) == ')') {
                closings++;
            }
        }

        // Matching counts alone would also unwrap "(a) + (b)". The entire interior must name one column.
        return openings > 0 && openings == closings && lastColumnNameStart(str, start, end, true) >= 0 ? str.substring(start, end) : str;
    }

    /**
     * Returns the start of the last identifier, or {@code -1} unless the entire range is a column reference.
     * A reference has one or more parts separated by a dot with optional whitespace.
     * Each part is a Unicode identifier (also allowing {@code '_'} and internal {@code '$'}) or a closed
     * {@code "..."}, {@code `...`} or {@code [...]} quoted identifier. An insert source may also have
     * one or more array subscripts after its last part. An alias must name a single column.
     */
    private int lastColumnNameStart(final String str, final int start, final int end, final boolean allowSubscripts) {
        int i = start;

        while (i < end) {
            final int nameStart = i;
            final char ch = str.charAt(i);

            if (ch == '"' || ch == '`' || ch == '[' && _bracketQuotedIdentifiers
                    && !(_dialectFamily == DialectFamily.DEFAULT && i == start && SqlParser.isMarkerLedSubscript(str, i))) {
                i = quotedIdentifierEnd(str, i, end, !_sqlite);

                if (i < 0) {
                    return -1;
                }
            } else if (ch == '_' || Character.isUnicodeIdentifierStart(str.codePointAt(i))) {
                i += Character.charCount(str.codePointAt(i));
                while (i < end) {
                    final int part = str.codePointAt(i);
                    if (part != '$' && (!Character.isUnicodeIdentifierPart(part) || Character.isIdentifierIgnorable(part))) {
                        break;
                    }
                    i += Character.charCount(part);
                }
            } else {
                return -1;
            }

            if (i == end) {
                return nameStart;
            }

            final int nameEnd = i;
            while (i < end && isWhitespaceOrSpaceChar(str.charAt(i))) {
                i++;
            }
            if (allowSubscripts && i < end && str.charAt(i) == '[' && (!_bracketQuotedIdentifiers || _dialectFamily == DialectFamily.DEFAULT)) {
                // ARRAY[...] constructs a value. A qualified or quoted column called "array" can still be indexed.
                if (nameStart == start && nameEnd - nameStart == 5 && str.regionMatches(true, start, "ARRAY", 0, 5)) {
                    return -1;
                }
                return hasOnlySubscripts(str, i, end) ? nameStart : -1;
            }

            // Require a dot so an implicit alias or expression cannot become another name component.
            if (i == end || str.charAt(i++) != '.') {
                return -1;
            }
            while (i < end && isWhitespaceOrSpaceChar(str.charAt(i))) {
                i++;
            }
        }

        return -1; // Empty, or ends with '.'.
    }

    // An escaped reading may close on the next literal's opener and still appear complete.
    // Prefer a complete standard reading, which also honors explicit E'...' escapes.
    private boolean preferStandardProjectionStrings(final String item) {
        return _dialectFamily == DialectFamily.DEFAULT && item.contains("\\'")
                && scanTopLevelAlias(item, true, LexicalReading.STANDARD_ONLY[0], scanContext(item)).complete();
    }

    /** Distinguishes a chain such as {@code a['x]'][2]} from an expression such as {@code a[1] + b[2]}. */
    private boolean hasOnlySubscripts(final String str, final int start, final int end) {
        final SqlParser.QuoteScanMemo quotes = expressionQuoteMemo(str);
        final boolean standard = preferStandardProjectionStrings(str);
        int depth = 0;
        for (int i = start; i < end; i++) {
            final char ch = str.charAt(i);
            if (ch == '[') {
                depth++;
            } else if (depth == 0) {
                if (!isWhitespaceOrSpaceChar(ch)) {
                    return false;
                }
            } else if (ch == ']') {
                depth--;
            } else {
                final int next = standard && ch == '\'' ? expressionQuoteEnd(str, i, false, false, quotes) : skipQuotedTextOrComment(str, i, quotes);
                if (next < 0 || next > end) {
                    return false;
                }
                if (next != i) {
                    i = next - 1;
                }
            }
        }
        return depth == 0;
    }

    /**
     * Returns the index just past the quoted identifier that opens at {@code start} of {@code str}, or {@code -1} if it
     * is not closed before {@code end}. For {@code "..."} and {@code `...`} a doubled closing quote is escaped; for
     * {@code [...]} a doubled {@code ]]} is escaped only when {@code allowEscapedBracket} is {@code true} (SQL Server
     * escapes {@code ]} as {@code ]]}, whereas SQLite closes at the first {@code ]}).
     */
    private static int quotedIdentifierEnd(final String str, final int start, final int end, final boolean allowEscapedBracket) {
        final char openingQuote = str.charAt(start);
        final char closingQuote = openingQuote == '[' ? ']' : openingQuote;
        // SQL Server escapes a literal ']' inside [...] as "]]"; SQLite closes at the first ']'.
        final boolean allowDoubledClose = openingQuote != '[' || allowEscapedBracket;

        for (int i = start + 1; i < end; i++) {
            if (str.charAt(i) == closingQuote) {
                if (allowDoubledClose && i + 1 < end && str.charAt(i + 1) == closingQuote) {
                    i++;
                } else {
                    return i + 1;
                }
            }
        }

        return -1;
    }

    /**
     * Returns the end of the quoted text or comment that starts at {@code index} of {@code str}, including a dollar-quoted
     * string under this builder's dialect; {@code index} itself if none starts there, or {@code -1} if a dollar-quoted
     * string is unterminated.
     */
    private int skipQuotedTextOrComment(final String str, final int index, final SqlParser.QuoteScanMemo quotes) {
        final char ch = str.charAt(index);
        if (ch == '$' && _dollarQuotes) {
            final int end = SqlParser.dollarQuoteEnd(str, index, _h2);
            return end == 0 ? index : end;
        }

        // When a default-dialect string ends in a backslash, the escaped reading can
        // consume the rest of the projection. A complete standard string still exposes
        // the comma in e.g. a Windows path followed by a wildcard.
        if (ch == '\'' && _dialectFamily == DialectFamily.DEFAULT) {
            final int end = expressionQuoteEnd(str, index, true, false, quotes);
            return end < 0 ? expressionQuoteEnd(str, index, false, false, quotes) : end;
        }

        if (ch == '\'' && _dialectFamily == DialectFamily.ORACLE) {
            return expressionQuoteEnd(str, index, false, false, quotes);
        }

        // In PostgreSQL the quotes inside ARRAY[...], including a literal ']', determine the
        // boundaries. Only dialects with bracket-quoted identifiers skip the entire bracket pair.
        final boolean mysql = _dialectFamily == DialectFamily.MYSQL;
        if (mysql && ch == '"') {
            return quotedRegionEnd(str, index, true, true);
        }

        return skipSqlQuotedOrComment(str, index, false, mysql || _dialectFamily == DialectFamily.DEFAULT, mysql, _bracketQuotedIdentifiers, _h2, !_sqlite);
    }

    /** Whether {@code column} is a {@code root.prop} path below a sub-entity property of the installed entity. */
    private boolean isSubEntityPropPath(final String column) {
        return isSubEntityPropPath(column, _entityInfo);
    }

    private static boolean isSubEntityPropPath(final String column, final BeanInfo info) {
        int rootEnd = column.indexOf(SK._PERIOD);
        while (rootEnd > 0 && isWhitespaceOrSpaceChar(column.charAt(rootEnd - 1))) {
            rootEnd--;
        }

        if (rootEnd <= 0) {
            return false;
        }

        for (final String subEntityPropName : info.subEntityPropNameList) {
            if (subEntityPropName.length() == rootEnd && column.startsWith(subEntityPropName)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Renders the INSERT clause of {@code into(Class)} / {@code into(String, Class)} with {@code targetEntityClass}
     * installed as the entity mapping. For an {@code INSERT ... SELECT} whose projection came with a source entity
     * ({@code select(Src.class)}), the target mapping only names the target columns: the source mapping is reinstated
     * afterwards, so the select list rendered by {@code from(...)}, and the later clauses, still read the source
     * entity's columns. Without a source entity (for example after {@code select(String...)}), the target mapping stays.
     *
     * @param normalizedTableName the validated target table name, stripped of control and space padding, or {@code null} to use the mapped table name
     *        of {@code targetEntityClass}
     * @param targetEntityClass the entity class of the target table
     */
    private void appendIntoClauseWithTargetEntity(final String normalizedTableName, final Class<?> targetEntityClass) {
        final boolean keepSourceMapping = _op == OperationType.QUERY && _entityClass != null;
        final Class<?> sourceEntityClass = _entityClass;
        final BeanInfo sourceEntityInfo = _entityInfo;
        final ImmutableMap<String, ColumnInfo> sourcePropColumnNameMap = _propColumnNameMap;

        if (keepSourceMapping && N.isEmpty(_multiSelects)) {
            // The select list renders these items with the source mapping, so a sub-entity expansion there could not
            // match the target column list either (a multi-select renders each Selection with its own mapping).
            checkInsertSelectItemsAreNotSubEntityColumns(splitTopLevelSelectItems(stagedInsertColumnNames()), null, true);
        }

        setEntityClass(targetEntityClass);
        final String targetTableName;

        if (normalizedTableName == null) {
            final String mappedTableName = getTableName(targetEntityClass, _namingPolicy);
            // Validated like from(Class)/update(Class)/deleteFrom(Class): a mapped name ending inside a line comment
            // ("t -- x", or "#tmp" on MySQL) is never emitted, since terminating the comment could not restore the name.
            checkEntityMappedTableName(mappedTableName);
            targetTableName = stripControlAndSpacePadding(mappedTableName);
        } else {
            targetTableName = normalizedTableName;
        }

        appendIntoClause(targetTableName, true);

        if (keepSourceMapping) {
            _entityClass = sourceEntityClass;
            _entityInfo = sourceEntityInfo;
            _propColumnNameMap = sourcePropColumnNameMap;
        }
    }

    /**
     * Validates the structural preconditions shared by all {@code into(...)} overloads.
     *
     * @throws IllegalStateException if this builder is closed, is neither an INSERT nor a SELECT, has no staged
     *         columns or values, or has already emitted SQL
     */
    private void checkCanAppendInto() {
        assertNotClosed();

        if (!(_op == OperationType.ADD || _op == OperationType.QUERY)) {
            throw new IllegalStateException("Invalid operation for into(): " + _op + ". Expected ADD or QUERY");
        }

        if (_op == OperationType.QUERY) {
            if (N.isEmpty(_propOrColumnNames) && N.isEmpty(_propOrColumnNameAliases) && N.isEmpty(_multiSelects)) {
                throw new IllegalStateException("Column names must be set by select() before calling into()");
            }
        } else if (N.isEmpty(_propOrColumnNames) && N.isEmpty(_props) && N.isEmpty(_propsList)) {
            throw new IllegalStateException("Column names must be set by insert() before calling into()");
        }

        // Guard against calling into() after SQL has already been emitted (e.g. after from(), or a second
        // into()), which would blindly concatenate a new INSERT fragment onto the existing statement.
        if (!_sb.isEmpty()) {
            throw new IllegalStateException("into() must be called before from() and any other SQL-emitting method, and can only be called once");
        }
    }

    /**
     * Decides whether an {@code INSERT ... SELECT} target column list can be derived from the staged select items.
     * A wildcard item ({@code *} or {@code alias.*}) names no target column: a projection that is a single
     * wildcard means "every column", so the list is omitted ({@code INSERT INTO t SELECT * FROM s}); a wildcard
     * combined with other items (including inside one comma-separated select string) cannot be mapped to target
     * columns and is rejected.
     *
     * @param selectItems the individual projection items returned by {@link #splitTopLevelSelectItems(Collection)}
     * @return {@code true} if the projection is a single wildcard, so the target column list must be omitted
     * @throws IllegalArgumentException if a wildcard item is combined with other select items or contains a SQL comment token
     */
    private boolean isSoleWildcardProjection(final Collection<String> selectItems) {
        for (final String item : selectItems) {
            if (item != null && endsWithWildcard(item)) {
                if (selectItems.size() == 1) {
                    // The omitted wildcard never reaches appendColumnName, so validate its text here.
                    checkColumnNameFragment(item);
                    return true;
                }

                throw new IllegalArgumentException("INSERT ... SELECT cannot derive a target column list from a wildcard select item ('*' or 'alias.*') "
                        + "combined with other select items: " + selectItems + ". Select only the wildcard, or list the columns explicitly");
            }
        }

        return false;
    }

    /**
     * Specifies the target table for an {@code INSERT} or {@code INSERT ... SELECT} operation using an entity class.
     * <p>The table name will be derived from the entity class based on the naming policy. Installing
     * the entity mapping and rendering the INSERT clause are atomic; if rendering fails, neither the
     * mapping nor a partial clause is retained.</p>
     *
     * <p>In an {@code INSERT ... SELECT} whose projection was staged with a source entity ({@code select(Src.class)}),
     * {@code entityClass} maps only the target column list: the select list and the later clauses still resolve against
     * the source entity. When no source entity was staged, for example with {@code select(String...)} or {@code select(Map)},
     * {@code entityClass} maps the select list and the later clauses as well, unless a {@code from(...)} overload that takes
     * an entity class installs that class instead.</p>
     * See {@link #into(String)} for the destination alias rules for computed expressions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.insert(account).into(Account.class).build().query();
     * // Table name derived from Account class based on naming policy
     *
     * // Src maps name to @Column("src_name"), Dst (table "dst") maps it to @Column("dst_name")
     * String copySql = PSC.select(Src.class).into(Dst.class).from("src").build().query();
     * // Output: INSERT INTO dst (id, dst_name) SELECT id AS "id", src_name AS "name" FROM src
     * }</pre>
     *
     * @param entityClass the entity class representing the target table (must not be {@code null})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current operation is neither {@code ADD} nor {@code QUERY}, if columns/values
     *             have not been set, or if it is called after SQL has already been emitted (e.g., after {@code from()} or a second {@code into()});
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its mapped table
     *         name is blank or comment-only, contains an unterminated block comment, or ends inside a line
     *         comment under this builder's dialect (for example {@code t -- note}, or {@code #tmp} on MySQL, where {@code '#'} opens a
     *         comment), or if a staged column name contains a SQL comment token, two values target the same rendered
     *         column, a value is a {@link NamedProperty}, or a structured value subquery selects multiple columns,
     *         or if, for a plain {@code INSERT}, a staged column names a sub-entity property of {@code entityClass} or one of its
     *         {@code root.prop} paths (its columns belong to the sub-entity's table, while {@code VALUES} has one value per staged name);
     *         or if, for {@code INSERT ... SELECT}, a wildcard select item ({@code *} or {@code alias.*}) is combined with other select items,
     *         a wildcard has an explicit alias, a map alias conflicts with an inline alias, multiple columns share one map alias, two items have the same
     *         destination, an inline {@code AS} lacks a single alias, a computed item's alias is not a single target name, or a select item names a sub-entity property
     *         or one of its {@code root.prop} paths in the target or its own source mapping;
     *         or if a rendered value contains an invalid condition or incompatible subquery, or, under
     *         {@code RAW_SQL}, a non-finite floating-point value or a Number whose text is not a decimal SQL literal.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     * @see #into(String)
     */
    public This into(final Class<?> entityClass) {
        checkCanAppendInto();
        N.checkArgNotNull(entityClass, cs.entityClass);

        return mutateAtomically(false, () -> appendIntoClauseWithTargetEntity(null, entityClass));
    }

    /**
     * Specifies the target table for an {@code INSERT} or {@code INSERT ... SELECT} operation with an explicit table name and entity class.
     * Installing the optional entity mapping and rendering the INSERT clause are atomic; if rendering
     * fails, neither the mapping nor a partial clause is retained. As for {@link #into(Class)}, in an
     * {@code INSERT ... SELECT} whose projection was staged with a source entity, {@code entityClass} maps only the
     * target column list.
     * See {@link #into(String)} for the destination alias rules for computed expressions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.insert(account).into("account_archive", Account.class).build().query();
     * // Inserts into specified table with Account class mapping
     * }</pre>
     *
     * @param tableName the name of the target table (must not be {@code null}, empty, or blank)
     * @param entityClass the entity class for property mapping (may be {@code null})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current operation is neither {@code ADD} nor {@code QUERY}, if columns/values
     *             have not been set, or if it is called after SQL has already been emitted (e.g., after {@code from()} or a second {@code into()});
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code tableName} is {@code null}, blank, contains only comments or control and
     *         space characters, or contains an unterminated block comment,
     *         or if {@code entityClass} is not {@code null} and not a valid entity bean class,
     *         or if a staged column name contains a SQL comment token, two values target the same rendered
     *         column, a value is a {@link NamedProperty}, or a structured value subquery selects multiple columns,
     *         or if, for a plain {@code INSERT}, a staged column names a sub-entity property of the entity mapping or one of its
     *         {@code root.prop} paths (its columns belong to the sub-entity's table, while {@code VALUES} has one value per staged name);
     *         or if, for {@code INSERT ... SELECT}, a wildcard select item ({@code *} or {@code alias.*}) is combined with other select items,
     *         a wildcard has an explicit alias, a map alias conflicts with an inline alias, multiple columns share one map alias, two items have the same
     *         destination, an inline {@code AS} lacks a single alias, a computed item's alias is not a single target name, or a select item names a sub-entity property
     *         or one of its {@code root.prop} paths in the target or its own source mapping;
     *         or if a rendered value contains an invalid condition or incompatible subquery, or, under
     *         {@code RAW_SQL}, a non-finite floating-point value or a Number whose text is not a decimal SQL literal.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     * @see #into(String)
     */
    public This into(final String tableName, final Class<?> entityClass) {
        checkCanAppendInto();
        checkTableNameNotBlank(tableName, "tableName");
        final String normalizedTableName = stripControlAndSpacePadding(tableName);

        // Like into(Class) and from(String, Class): a non-bean class has no mapping to install, so it is not silently dropped.
        if (entityClass != null) {
            ParserUtil.getBeanInfo(entityClass);
        }

        return mutateAtomically(false, () -> {
            if (entityClass != null) {
                appendIntoClauseWithTargetEntity(normalizedTableName, entityClass);
            } else {
                appendIntoClause(normalizedTableName, false);
            }
        });
    }

    /**
     * Adds the {@code DISTINCT} select modifier to the SELECT statement.
     * <p>This method is equivalent to calling {@code selectModifier(DISTINCT)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("name").distinct().from("account").build().query();
     * // Output: SELECT DISTINCT name FROM account
     * }</pre>
     *
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent a SELECT query, or a select
     *                               modifier has already been set for the current SELECT segment
     */
    public This distinct() { //NOSONAR
        return selectModifier(DISTINCT);
    }

    /**
     * Adds PostgreSQL-style {@code DISTINCT ON (expressions)} to the SELECT statement.
     * A {@code null}, empty, blank, or comment-only expression (such as {@code "-- x"} or {@code "/* x *}{@code /"}, and
     * on H2 also {@code "// x"}) falls back to plain {@link #distinct()}. A trailing line comment in {@code expressions}
     * is terminated with a newline before the closing parenthesis.
     * The expression is trusted SQL and the target database must support this syntax.
     *
     * <p><b>Usage Example:</b></p>
     * <pre>{@code
     * String sql = PSC.select("department")
     *                 .distinctOn("department")
     *                 .from("employees")
     *                 .build().query();
     * // Output: SELECT DISTINCT ON (department) department FROM employees
     * }</pre>
     *
     * @param expressions the expressions inside {@code DISTINCT ON (...)}; {@code null}, empty, blank, or comment-only
     *                    means plain {@code DISTINCT}
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent a SELECT query, or a select
     *                               modifier has already been set for the current SELECT segment
     * @throws IllegalArgumentException if {@code expressions} contains an unterminated block comment ({@code /*} without
     *                                  a closing {@code *}{@code /})
     */
    public This distinctOn(final String expressions) {
        assertNotClosed();

        // The statement is checked before the argument's unterminated block comment, as selectModifier (which every path
        // below ends in) does.
        if (_op != OperationType.QUERY || _isForConditionOnly) {
            throw new IllegalStateException("selectModifier() is only valid for SELECT queries");
        }

        if (Strings.isNotEmpty(_selectModifier)) {
            throw new IllegalStateException("selectModifier has already been set and cannot be set again");
        }

        // An unclosed "/*" is most likely a typo: as comment-only text it would silently become a plain DISTINCT, and
        // otherwise it comments out the closing parenthesis and the select list. Reject it, as Criteria.Builder does.
        if (expressions != null && QueryUtil.hasUnterminatedBlockComment(expressions)) {
            throw new IllegalArgumentException("expressions must not contain an unterminated block comment: " + expressions);
        }

        return selectModifier(distinctOnModifier(expressions));
    }

    /**
     * The select modifier {@link #distinctOn(String)} applies for {@code expressions}, which must not contain an
     * unterminated block comment: plain {@code DISTINCT} for a {@code null}, blank, or comment-only list, otherwise
     * {@code DISTINCT ON (expressions)} with a trailing line comment ended before the closing parenthesis.
     */
    private String distinctOnModifier(final String expressions) {
        // A comment-only or Unicode-space-only list ("-- x", "/* x */", "-- Keep comments\n/* x */", "\u00A0", on H2 also "// x")
        // would render the invalid "DISTINCT ON ()", so it is treated like a blank one.
        final DialectComments comments = expressions == null ? null : dialectComments(expressions);
        if (!QueryUtil.hasSqlTokenOutsideComments(_tokenizer, comments == null ? expressions : comments.checked())) {
            return DISTINCT;
        }

        // The trailing line comment must be terminated before ')': selectModifier only terminates it after the
        // whole modifier, by which time the closing parenthesis has already been commented out.
        return DISTINCT + " ON (" + expressions + (endsInsideLineComment(expressions) ? "\n" : "") + ")";
    }

    /**
     * Adds the MySQL-style {@code DISTINCTROW} modifier to the SELECT statement.
     * The target database must support this syntax.
     *
     * <p><b>Usage Example:</b></p>
     * <pre>{@code
     * String sql = PSC.select("department").distinctRow().from("employees").build().query();
     * // Output: SELECT DISTINCTROW department FROM employees
     * }</pre>
     *
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent a SELECT query, or a select
     *                               modifier has already been set for the current SELECT segment
     */
    public This distinctRow() {
        return selectModifier(SK.DISTINCTROW);
    }

    /**
     * Adds a pre-select modifier to the SELECT statement.
     * <p>For better performance, this method should be called before {@code from}.
     * A {@code null} or empty value is silently ignored; a non-empty but blank value is rejected.</p>
     *
     * <p>The modifier applies only to the current SELECT segment: starting a new set-operation
     * segment ({@code union}, {@code unionAll}, {@code intersect}, {@code except}, {@code minus})
     * clears it, so each segment can carry its own modifier. A modifier staged after a set operation
     * that appended a complete sub-query (e.g. {@code union("SELECT ...")}) has no SELECT of its own
     * to attach to, and {@code build()} fails with an {@link IllegalStateException} rather than
     * dropping it silently.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").selectModifier("TOP 10").from("account").build().query();
     * // Output: SELECT TOP 10 * FROM account
     * }</pre>
     *
     * <p>The text is emitted verbatim and is <b>not</b> trimmed, so {@code selectModifier(" DISTINCT ")} renders
     * {@code "SELECT  DISTINCT  id FROM t"} with the padding kept. This differs from
     * {@link com.landawn.abacus.query.condition.Criteria.Builder#selectModifier(String)}, whose value is stripped
     * (and an all-blank one is normalized to "no modifier" instead of rejected).</p>
     *
     * @param selectModifier modifiers like {@code ALL}, {@code DISTINCT}, {@code DISTINCTROW},
     *                       {@code TOP}, etc.; may be {@code null} or empty (no-op)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, or if a non-empty modifier is supplied and this builder
     *         does not represent a SELECT query or already has a modifier for the current SELECT segment
     * @throws IllegalArgumentException if {@code selectModifier} is non-empty but blank (whitespace only), or contains an unterminated
     *         block comment
     */
    public This selectModifier(final String selectModifier) {
        assertNotClosed();

        if (Strings.isEmpty(selectModifier)) {
            return self();
        }

        if (_op != OperationType.QUERY || _isForConditionOnly) {
            throw new IllegalStateException("selectModifier() is only valid for SELECT queries");
        }

        if (Strings.isNotEmpty(_selectModifier)) {
            throw new IllegalStateException("selectModifier has already been set and cannot be set again");
        }

        // Checked after the builder-state checks, like the unterminated block comment below.
        checkSqlFragmentNotBlank(selectModifier, "selectModifier");

        // An open "/*" would comment out the select list and every clause after it (appendSqlFragment only ends line comments).
        if (QueryUtil.hasUnterminatedBlockComment(selectModifier)) {
            throw new IllegalArgumentException("selectModifier must not contain an unterminated block comment: " + selectModifier);
        }

        _selectModifier = selectModifier;

        // Insert into the buffer only if the current segment's SELECT keyword has already been emitted;
        // otherwise the modifier is emitted by appendOperationBeforeFrom() when from(...) runs. A raw
        // indexOf("SELECT") search must not be used here: it can match a column/table name containing
        // "SELECT" (e.g. "SELECTED_FLAG") or the SELECT of an earlier set-operation segment.
        if (_selectKeywordEndIdx >= 0) {
            // The modifier is a raw SQL fragment (e.g. "DISTINCT", "TOP 10", "SQL_CALC_FOUND_ROWS") and must
            // be emitted verbatim: appendStringExpr would apply column-name normalization, corrupting any
            // modifier keyword the naming policy does not recognize (e.g. camelCasing "SQL_CALC_FOUND_ROWS").
            // Terminate a trailing line comment ("DISTINCT -- x") so it cannot swallow the select list and
            // every clause after it.
            final String insertion = endsInsideLineComment(_selectModifier) ? " " + _selectModifier + "\n" : " " + _selectModifier;
            _sb.insert(_selectKeywordEndIdx, insertion);
        }

        return self();
    }

    /**
     * Sets the FROM clause with multiple table names.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from("users", "orders", "items").build().query();
     * // Output: SELECT * FROM users, orders, items
     * }</pre>
     *
     * @param tableNames the table names to use in the FROM clause (must not be {@code null} or empty, and no element may be {@code null}, empty, or blank;
     *        each is emitted without its leading and trailing control and space characters, Unicode spaces such as {@code U+00A0} included)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current operation is not {@code QUERY}, no columns have been set by
     *                               {@code select()}, or {@code from(...)} was already called for this query segment
     * @throws IllegalArgumentException if {@code tableNames} is {@code null} or empty, contains a {@code null}, empty, or blank element,
     *         an element consisting only of comments or control and space characters,
     *         or an element that contains an unterminated block comment,
     *         if an {@code INSERT ... SELECT} projection names a sub-entity property (see {@link #into(String)}),
     *         or if a staged select column name contains a SQL comment token
     *         or has an explicit top-level {@code AS} alias containing a quote character, line break, or SQL comment token,
     *         or if a staged {@link Selection} table alias contains H2's {@code //} comment token,
     *         or if a selected column is qualified with an included sub-entity's {@code @Table} alias that contains a line break or a
     *         SQL comment token (or with an unaliased sub-entity's mapped table name that is blank, contains an unterminated block
     *         comment, or ends inside a line comment), or an INSERT source projects a sub-entity column that cannot name a target column
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This from(final String... tableNames) {
        checkCanAppendFrom();
        N.checkArgNotEmpty(tableNames, cs.tableNames);

        return from(Array.asList(tableNames));
    }

    /**
     * Sets the FROM clause with a collection of table names.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> tables = Arrays.asList("users", "orders");
     * String sql = PSC.select("*").from(tables).build().query();
     * // Output: SELECT * FROM users, orders
     * }</pre>
     *
     * @param tableNames the collection of table names to use in the FROM clause (must not be {@code null} or empty, and no element may be {@code null}, empty, or blank;
     *        each is emitted without its leading and trailing control and space characters, Unicode spaces such as {@code U+00A0} included)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current operation is not {@code QUERY}, no columns have been set by
     *                               {@code select()}, or {@code from(...)} was already called for this query segment
     * @throws IllegalArgumentException if {@code tableNames} is {@code null} or empty, contains a {@code null}, empty, or blank element,
     *         an element consisting only of comments or control and space characters,
     *         or an element that contains an unterminated block comment,
     *         if an {@code INSERT ... SELECT} projection names a sub-entity property (see {@link #into(String)}),
     *         or if a staged select column name contains a SQL comment token
     *         or has an explicit top-level {@code AS} alias containing a quote character, line break, or SQL comment token,
     *         or if a staged {@link Selection} table alias contains H2's {@code //} comment token,
     *         or if a selected column is qualified with an included sub-entity's {@code @Table} alias that contains a line break or a
     *         SQL comment token (or with an unaliased sub-entity's mapped table name that is blank, contains an unterminated block
     *         comment, or ends inside a line comment)
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This from(final Collection<String> tableNames) {
        checkCanAppendFrom();
        final List<String> normalizedTableNames = copyAndValidateSqlFragments(tableNames, "tableNames");
        long fromBodyLength = Math.max(0L, (normalizedTableNames.size() - 1L) * 2);

        // This snapshot is owned: normalize it in place, without copying the same references again.
        for (int idx = 0, size = normalizedTableNames.size(); idx < size; idx++) {
            // Like from(String): not trim(), which keeps Unicode-space padding such as U+00A0 in the emitted FROM text.
            final String normalizedTableName = stripControlAndSpacePadding(normalizedTableNames.get(idx));
            if (normalizedTableName.isEmpty()) {
                // A name of only control or space characters renders an empty table reference. Validate the unstripped
                // element, as from(String) does.
                checkTableNameNotBlank(normalizedTableNames.get(idx), "tableNames[" + idx + "]");
            }
            normalizedTableNames.set(idx, normalizedTableName);
            fromBodyLength += normalizedTableName.length();
        }

        // A single element dispatches through the overridable from(String), except one it would reject as 'expr': the
        // path below reports that unterminated block comment by index ("tableNames[0]") instead.
        if (normalizedTableNames.size() == 1 && !QueryUtil.hasUnterminatedBlockComment(normalizedTableNames.get(0))
                && hasTableReferenceToken(normalizedTableNames.get(0), sqlDialect)) {
            return from(normalizedTableNames.get(0));
        }

        // Derive the primary table reference exactly as from(String) does: only the text before the first
        // top-level separator (comma or JOIN) supplies the table/alias used while rendering entity properties.
        final String firstTableName = normalizedTableNames.get(0);
        final int separatorIdx = findFirstTopLevelFromSeparator(firstTableName);
        final String localTableName = (separatorIdx > 0 ? firstTableName.substring(0, separatorIdx) : firstTableName).trim();

        // Avoid growth copies for ordinary lists without reserving an unbounded caller-sized buffer upfront.
        final StringBuilder fromBody = new StringBuilder((int) Math.min(fromBodyLength, 8192));
        String fromClauseRejection = null;
        int idx = 0;

        for (final String normalizedTableName : normalizedTableNames) {
            if (fromBody.length() > 0) {
                fromBody.append(SK.COMMA_SPACE);
            }

            fromBody.append(normalizedTableName);

            // Stripping the padding may have removed the newline that ended a trailing line comment; restore it so the
            // comment cannot swallow the separator and the following table reference.
            if (endsInsideLineComment(normalizedTableName)) {
                fromBody.append('\n');
            }

            if (fromClauseRejection == null) {
                if (QueryUtil.hasUnterminatedBlockComment(normalizedTableName)) {
                    fromClauseRejection = "tableNames[" + idx + "] must not contain an unterminated block comment: " + normalizedTableName;
                } else if (!hasTableReferenceToken(normalizedTableName, sqlDialect)) {
                    fromClauseRejection = "tableNames[" + idx + "] must contain more than comments: " + normalizedTableName;
                }
            }

            idx++;
        }

        return appendFromClause(localTableName, fromBody.toString(), fromClauseRejection);
    }

    /**
     * Sets the FROM clause with a single expression.
     * <p>The expression can be a table name, subquery, or multiple tables separated by commas.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from("users u").build().query();
     * // Output: SELECT * FROM users u
     *
     * String sql2 = PSC.select("*").from("(SELECT * FROM users) t").build().query();
     * // Output: SELECT * FROM (SELECT * FROM users) t
     * }</pre>
     *
     * @param expr the FROM clause expression (must not be {@code null}, empty, or blank; emitted without its leading and
     *        trailing control and space characters, Unicode spaces such as {@code U+00A0} included)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current operation is not {@code QUERY}, no columns have been set by
     *                               {@code select()}, or {@code from(...)} was already called for this query segment
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank, consists only of control or space characters,
     *         contains only comments, or contains an unterminated block comment,
     *         if an {@code INSERT ... SELECT} projection names a sub-entity property (see {@link #into(String)}),
     *         or if a staged select column name contains a SQL comment token
     *         or has an explicit top-level {@code AS} alias containing a quote character, line break, or SQL comment token,
     *         or if a staged {@link Selection} table alias contains H2's {@code //} comment token,
     *         or if a selected column is qualified with an included sub-entity's {@code @Table} alias that contains a line break or a
     *         SQL comment token (or with an unaliased sub-entity's mapped table name that is blank, contains an unterminated block
     *         comment, or ends inside a line comment)
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This from(final String expr) {
        checkCanAppendFrom();
        // Also rejects a control- or space-character-only expression, which stripping would empty, leaving no table.
        checkTableNameNotBlank(expr, cs.expr);
        // Not trim(), which keeps Unicode-space padding such as U+00A0 in the emitted FROM text.
        final String trimmedExpr = stripControlAndSpacePadding(expr);

        // Only the first table reference supplies the primary table/alias used while rendering entity
        // properties. A raw FROM body may contain quoted commas or an inline JOIN; a character-only comma
        // scan either split quoted identifiers (for example, "accounts,archive") or handed the whole JOIN
        // to the alias scanner, which then mistook the final predicate token for the primary table alias.
        final int separatorIdx = findFirstTopLevelFromSeparator(trimmedExpr);
        final String localTableName = separatorIdx > 0 ? trimmedExpr.substring(0, separatorIdx) : trimmedExpr;

        // trim() only here: a no-break space before the separator stays in the emitted FROM text, where it may glue to the
        // alias (see appendOperationBeforeFrom), so it must stay visible to the alias inference.
        return appendFromClause(localTableName.trim(), trimmedExpr, tableReferenceRejection(cs.expr, expr));
    }

    /**
     * Uses a complete SELECT built by another builder as a derived table in this query's {@code FROM}
     * clause. After argument, parent-state, and SQL-policy prevalidation succeeds, the child builder is
     * finalized and consumed. A failure while rendering this builder's staged select list, or during the
     * preceding prevalidation, leaves the child reusable; a failure while finalizing or validating the child's
     * built SQL consumes it. Child parameters are
     * merged before parameters from subsequent outer clauses, and generated named parameters are renamed
     * when necessary to avoid collisions with the parent query. A trailing line comment in the child SQL
     * is terminated before the derived table's closing parenthesis.
     *
     * <p>The parent applies its own naming policy to unquoted names. Reference the child's result labels
     * explicitly when they differ from its physical columns. For example, if the child projects
     * {@code first_name AS "firstName"}, use {@code d."firstName"} in the outer query.</p>
     *
     * <p><b>Usage Example:</b></p>
     * <pre>{@code
     * SqlBuilder activeUsers = PSC.select("id").from("users").where(Filters.eq("active", true));
     * String sql = PSC.select("*").from(activeUsers, "u").build().query();
     * // Output: SELECT * FROM (SELECT id FROM users WHERE active = ?) u
     *
     * SqlBuilder names = PSC.select("firstName").from("users");
     * String byLabel = PSC.select("d.\"firstName\"").from(names, "AS d").build().query();
     * // Output: SELECT d."firstName" FROM (SELECT first_name AS "firstName" FROM users) AS d
     * }</pre>
     *
     * @param sqlBuilder the child builder supplying a complete, lexically SELECT-only query (a syntactic {@code SELECT} candidate); consumed once child finalization begins
     * @param alias the derived-table alias or trusted SQL beginning with that alias; if it includes additional comma-separated
     *        or joined table references, only the derived table's own alias qualifies entity properties. A trailing line comment
     *        is terminated with a line feed.
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, is not building a SELECT, has no projection,
     *                               or already has a FROM clause, or if the child is incomplete or was already consumed;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code sqlBuilder} is {@code null}, is this builder, does not build a
     *                                  complete, lexically SELECT-only {@code SELECT} query without semicolons outside quoted text or comments,
     *                                  uses an incompatible parameter policy, or
     *                                  {@code alias} is {@code null}, empty, or blank, consists only of control or space characters,
     *                                  lacks an identifier before a subsequent table reference or after
     *                                  a single optional {@code AS}, repeats {@code AS} in the alias, has an empty or
     *                                  unterminated quoted alias, or contains an unterminated block comment
     *                                  (reported before the child is finalized), if an {@code INSERT ... SELECT} projection
     *                                  names a sub-entity property (see {@link #into(String)}), or if a staged select column name contains a
     *                                  SQL comment token or has an explicit top-level {@code AS} alias containing a quote character,
     *                                  line break, or SQL comment token, or if a staged {@link Selection} table alias contains H2's
     *                                  {@code //} comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This from(final This sqlBuilder, final String alias) {
        checkCanAppendFrom();
        N.checkArgNotNull(sqlBuilder, cs.sqlBuilder);
        N.checkArgument(sqlBuilder != this, "A builder cannot use itself as a derived table");
        sqlBuilder.assertNotClosed();
        N.checkArgument(_sqlPolicy == sqlBuilder._sqlPolicy || !sqlBuilder._hasGeneratedParameterPlaceholder,
                "A derived-table child with generated parameter placeholders must use the parent's SQL policy: parent=" + _sqlPolicy + ", child="
                        + sqlBuilder._sqlPolicy);
        checkTableNameNotBlank(alias, "alias");

        // Strip control and Unicode-space padding, not just trim(): "a\u00A0" emitted verbatim is the identifier "a\u00A0" on
        // MySQL/PostgreSQL/SQLite, so the emitted alias must be the stripped text (an alias containing such a character
        // internally infers no qualifier at all; see appendOperationBeforeFrom).
        final String normalizedAlias = stripControlAndSpacePadding(alias);
        // Like from(String), only the primary table reference (the derived table and its own alias) supplies the alias
        // used while rendering entity properties: "u, orders o" must qualify them with "u", not with "o".
        final String derivedPrefix = "(?) ";
        final String derivedTableReference = derivedPrefix + normalizedAlias;
        final int separatorIdx = findFirstTopLevelFromSeparator(derivedTableReference);
        final String primaryTableReference = separatorIdx > 0 ? derivedTableReference.substring(0, separatorIdx).trim() : derivedTableReference;
        // The placeholder for the child and any later FROM items cannot supply its alias.
        final String primaryAlias = separatorIdx < 0 ? normalizedAlias : normalizedAlias.substring(0, Math.max(0, separatorIdx - derivedPrefix.length()));

        return mutateAtomically(false, () -> {
            // Render (and thereby validate) this builder's own staged select list BEFORE finalizing the child,
            // so a parent-side rejection (including an alias that opens a block comment) leaves the child reusable.
            String rejection = unterminatedBlockCommentRejection("alias", alias);
            if (rejection == null && !hasDerivedTableAlias(primaryAlias)) {
                rejection = "A derived table requires an alias before any additional table references: " + alias;
            }
            appendSelectListAndFromClause(primaryTableReference, "", rejection);
            final String query = prepareSubQuerySnapshot(sqlBuilder.buildSubQuery());
            _sb.append(SK._PARENTHESIS_L);
            appendSqlFragment(query);
            _sb.append(SK._PARENTHESIS_R).append(_SPACE);
            // Like from(String), terminate a trailing line comment in the alias ("u -- note") so it cannot swallow later clauses.
            appendSqlFragment(normalizedAlias);
            _tableName = "(" + query + ")";
        });
    }

    /**
     * Locates the first top-level separator after the primary table reference in a raw FROM body.
     * Commas and JOIN-family keywords inside quoted regions, comments, or parentheses are ignored, and so is the
     * {@code JOIN} of a MySQL index hint ({@code USE INDEX FOR JOIN (i)}), whose words may be separated by whitespace and comments.
     *
     * <p>The scan follows this builder's dialect (see {@link #lexicalReadings(String, boolean, boolean)}); when the
     * text has several readings (under the dialect-agnostic default, or with dollar quotes on PostgreSQL/H2), the
     * earliest separator any reading finds is used, and the
     * multi-reading alias scan of the resulting primary span infers no alias if that span is itself ambiguous.</p>
     *
     * @param fromClause the trimmed text that will be emitted after {@code FROM} (for {@code from(Collection)}, its first element)
     * @return the separator index, or {@code -1} when the clause contains one table reference
     */
    private int findFirstTopLevelFromSeparator(final String fromClause) {
        // A separator is a comma, or a JOIN-family word preceded by whitespace or a block-comment end ("*/"); see
        // topLevelJoinLookaheadStart. Text without ',', '/' and whitespace (a plain name such as "account") has none.
        if (!mayContainFromSeparator(fromClause)) {
            return -1;
        }

        final FragmentScan scan = scanContext(fromClause);
        int result = -1;

        for (final LexicalReading reading : withTargetLineEnds(lexicalReadings(fromClause, false, true), fromClause)) {
            final int separator = findFirstTopLevelFromSeparator(fromClause, reading, scan);

            if (separator >= 0 && (result < 0 || separator < result)) {
                result = separator;
            }
        }

        return result;
    }

    /** Whether {@code fromClause} has a character that a FROM separator needs: a comma, a {@code '/'} or whitespace/space. */
    private static boolean mayContainFromSeparator(final String fromClause) {
        for (int i = 0, len = fromClause.length(); i < len; i++) {
            final char ch = fromClause.charAt(i);

            if (ch == SK._COMMA || ch == '/' || isWhitespaceOrSpaceChar(ch)) {
                return true;
            }
        }

        return false;
    }

    /** Scans for the first top-level FROM separator under one lexical reading. */
    private int findFirstTopLevelFromSeparator(final String fromClause, final LexicalReading reading, final FragmentScan scan) {
        int depth = 0;
        FailedJoinModifierLookahead failedLookaheads = null;
        // Ends of the last top-level INDEX/KEY keyword, and of a FOR keyword right after one, seen by this scan (never
        // one inside a quoted region or comment), or -1.
        int indexKeywordEnd = -1;
        int indexHintForKeywordEnd = -1;
        // End of the last token scanned that is neither whitespace nor a comment, or -1. Comments are trivia between the
        // words of an index hint just like whitespace ("USE INDEX /* c */ FOR JOIN (i)"), so the hint's words are matched
        // as consecutive tokens rather than as words separated by whitespace alone.
        int lastTokenEnd = -1;

        for (int i = 0, len = fromClause.length(); i < len; i++) {
            final int next = skipScannedQuotedOrComment(fromClause, i, reading, scan);

            if (next != i) {
                if (!isScannedCommentStart(fromClause.charAt(i))) {
                    lastTokenEnd = next; // a quoted string or identifier
                }

                i = next - 1;
                continue;
            }

            if (isHashPairToken(fromClause, i, reading)) {
                lastTokenEnd = i + 2;
                i++;
                continue;
            }

            final char ch = fromClause.charAt(i);

            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0) {
                if (ch == SK._COMMA) {
                    return i;
                }

                final int lookaheadStart = topLevelJoinLookaheadStart(fromClause, i);

                if (lookaheadStart == 0) {
                    // MySQL index hint "{USE|IGNORE|FORCE} {INDEX|KEY} FOR JOIN (index_list)": that JOIN belongs to the hint
                    // and starts no table reference (taking it as one made FOR the primary alias).
                    if (!isIndexHintJoin(fromClause, i, indexHintForKeywordEnd, lastTokenEnd, reading, scan)) {
                        return i;
                    }
                } else if (lookaheadStart > 0) {
                    if (lookaheadStart < len) {
                        failedLookaheads = failedLookaheads == null ? new FailedJoinModifierLookahead() : failedLookaheads;

                        if (isFollowedByJoinKeyword(fromClause, lookaheadStart, failedLookaheads)) {
                            return i;
                        }
                    }
                } else if (i > 0 && lastTokenEnd < i) { // a word that follows whitespace or a comment
                    if (isSqlWordAt(fromClause, i, "INDEX") || isSqlWordAt(fromClause, i, "KEY")) {
                        indexKeywordEnd = i + (Character.toUpperCase(ch) == 'I' ? 5 : 3);
                    } else if (indexKeywordEnd >= 0 && lastTokenEnd == indexKeywordEnd && isSqlWordAt(fromClause, i, "FOR")) {
                        indexHintForKeywordEnd = i + 3;
                    }
                }
            }

            if (!isWhitespaceOrSpaceChar(ch)) {
                lastTokenEnd = i + 1;
            }
        }

        return -1;
    }

    /** Whether a region that {@link #skipScannedQuotedOrComment} skipped from a character {@code ch} is a comment (not quoted text). */
    private static boolean isScannedCommentStart(final char ch) {
        return ch == '-' || ch == '/' || ch == '#';
    }

    /**
     * Reports whether the {@code JOIN} keyword at {@code index} is the one of a MySQL index hint's {@code FOR JOIN (...)}:
     * only whitespace and comments separate it from the {@code FOR} that ends at {@code indexHintForKeywordEnd} (one that
     * follows an {@code INDEX}/{@code KEY} keyword), and an index list in parentheses follows it, again after whitespace and
     * comments only.
     *
     * @param fromClause the text containing the candidate keyword
     * @param index start of the potential JOIN token
     * @param indexHintForKeywordEnd end of the candidate FOR, or a negative value when absent
     * @param lastTokenEnd the end of the last token before {@code index} that is neither whitespace nor a comment
     * @param reading string and comment conventions in effect
     * @param scan per-fragment state shared across the lexical readings
     * @return whether JOIN belongs to the index hint
     */
    private boolean isIndexHintJoin(final String fromClause, final int index, final int indexHintForKeywordEnd, final int lastTokenEnd,
            final LexicalReading reading, final FragmentScan scan) {
        if (indexHintForKeywordEnd < 0 || lastTokenEnd != indexHintForKeywordEnd || !isSqlWordAt(fromClause, index, SK.JOIN)) {
            return false;
        }

        final int next = skipAliasTrivia(fromClause, index + SK.JOIN.length(), reading, scan);

        return next >= 0 && next < fromClause.length() && fromClause.charAt(next) == '(';
    }

    /**
     * Identifies a JOIN-family word at {@code index}, preceded by whitespace or a block-comment end.
     * Returns zero for a definite JOIN start, the end of a leading modifier that needs lookahead, or -1 otherwise.
     * The caller is responsible for the nesting-depth check and for confirming a modifier's following JOIN.
     */
    private static int topLevelJoinLookaheadStart(final String sql, final int index) {
        if (index <= 0 || !isJoinLeadingTrivia(sql, index)) {
            return -1;
        }

        if (isSqlWordAt(sql, index, SK.JOIN) || isSqlWordAt(sql, index, "INNER") || isSqlWordAt(sql, index, "LEFT") || isSqlWordAt(sql, index, "RIGHT")
                || isSqlWordAt(sql, index, "FULL") || isSqlWordAt(sql, index, "CROSS") || isSqlWordAt(sql, index, "NATURAL") || isSqlWordAt(sql, index, "OUTER")
                || isSqlWordAt(sql, index, "STRAIGHT_JOIN")) {
            return 0;
        }

        // Leading join modifiers of other dialects: ASOF/SEMI/ANTI/ANY/ALL/GLOBAL/LOCAL/ARRAY (ClickHouse, DuckDB) and
        // POSITIONAL/PASTE (DuckDB). Several are not reserved words and are legal table aliases ("account semi"),
        // so treat them as a JOIN start only when a JOIN keyword actually follows; otherwise "account a ANY LEFT
        // JOIN ..." would end the primary table reference at LEFT and take ANY as its alias. Accepted trade-off: such
        // a word used as the primary table's own alias right before a JOIN ("account global JOIN b ...") is read as
        // a join modifier, so no alias is inferred and entity columns are emitted unqualified.
        for (final String modifier : LEADING_JOIN_MODIFIERS) {
            if (isSqlWordAt(sql, index, modifier)) {
                return index + modifier.length();
            }
        }

        return -1;
    }

    /**
     * Dialect-specific words that may start a JOIN, but only when a JOIN keyword follows; see {@link #topLevelJoinLookaheadStart(String, int)}.
     * Deliberate trade-off: several are non-reserved words, so a table alias literally named like one of them and
     * directly followed by a JOIN ({@code account global JOIN b ...}) is read as a join modifier, not as the primary
     * table's alias; the entity columns are then left unqualified (a loud "ambiguous column" error at worst, never a
     * silently wrong qualifier). Without a following JOIN keyword the word is still an ordinary alias.
     */
    private static final String[] LEADING_JOIN_MODIFIERS = { "ASOF", "SEMI", "ANTI", "ANY", "ALL", "GLOBAL", "LOCAL", "ARRAY", "POSITIONAL", "PASTE" };

    /**
     * Words that may sit between a leading join modifier and {@code JOIN}, e.g. ClickHouse's
     * {@code GLOBAL CROSS JOIN}, {@code GLOBAL ANY LEFT OUTER JOIN} or {@code LOCAL SEMI JOIN}.
     */
    private static final String[] INNER_JOIN_MODIFIERS = { "LEFT", "RIGHT", "FULL", "INNER", "OUTER", "CROSS", "ASOF", "SEMI", "ANTI", "ANY", "ALL", "GLOBAL",
            "LOCAL" };

    /** Reports whether only JOIN-modifier words (and trivia) separate {@code index} from a {@code JOIN} keyword. */
    private boolean isFollowedByJoinKeyword(final String sql, int index, final FailedJoinModifierLookahead failedLookaheads) {
        while (true) {
            // Offsets advance strictly. A repeated offset belongs to an earlier failed scan; if this scan
            // succeeds, its caller immediately returns the separator and discards this reading's entire memo.
            if (!failedLookaheads.add(index)) {
                return false;
            }

            index = skipAliasTrivia(sql, index, failedLookaheads);

            if (index < 0 || index >= sql.length()) {
                return false;
            }

            if (isSqlWordAt(sql, index, SK.JOIN)) {
                return true;
            }

            boolean matched = false;

            for (final String modifier : INNER_JOIN_MODIFIERS) {
                if (isSqlWordAt(sql, index, modifier)) {
                    index += modifier.length();
                    matched = true;
                    break;
                }
            }

            if (!matched) {
                return false;
            }
        }
    }

    /**
     * Actual modifier-end offsets (and comment boundaries) visited by lookaheads in one lexical scan. An interval is not sufficient:
     * a word inside skipped comment trivia can be visible under the outer scanner's different dialect rules.
     * A primitive set avoids one boxed integer and hash node per word, and grows with visited offsets rather
     * than SQL length. A lone candidate needs no backing array.
     *
     * <p>The comment boundaries that {@link AbstractQueryBuilder#skipAliasTrivia(String, int, FailedJoinModifierLookahead)} passes are
     * recorded as well, and the end of the last line comment it scanned is cached: lookaheads that start at words
     * inside text the trivia skip reads as a comment ({@code --x} on MySQL, {@code #x} on SQL Server) otherwise each
     * rescanned that comment, and the trivia after it, to the end of the line.</p>
     */
    private static final class FailedJoinModifierLookahead {
        private int firstOffset;
        private int size;
        private int[] offsets;
        /** Start and end of the last line comment scanned; {@code [start, end)} holds no line break. */
        private int lineCommentStart;
        private int lineCommentEnd;

        /**
         * Returns the end (the line break, or the SQL length) of the line comment that starts at {@code commentStart}
         * and whose text is scanned from {@code index}.
         */
        int lineCommentEnd(final String sql, final int commentStart, int index) {
            // No line break lies in [lineCommentStart, lineCommentEnd), so a comment starting inside it ends where it does.
            if (commentStart >= lineCommentStart && commentStart < lineCommentEnd) {
                return lineCommentEnd;
            }

            final int len = sql.length();

            while (index < len && sql.charAt(index) != '\n' && sql.charAt(index) != '\r') {
                index++;
            }

            lineCommentStart = commentStart;
            lineCommentEnd = index;

            return index;
        }

        /** Records a positive modifier-end or comment-boundary offset, returning false when a previous lookahead visited it. */
        boolean add(final int offset) {
            if (firstOffset == 0) {
                firstOffset = offset;
                size = 1;
                return true;
            }

            if (offset == firstOffset) {
                return false;
            }

            if (offsets == null) {
                offsets = new int[16];
                offsets[slot(firstOffset, offsets)] = firstOffset;
            }

            int slot = slot(offset, offsets);

            if (offsets[slot] == offset) {
                return false;
            }

            if (size >= offsets.length / 2) {
                final int[] grown = new int[Math.multiplyExact(offsets.length, 2)];

                for (final int previous : offsets) {
                    if (previous != 0) {
                        grown[slot(previous, grown)] = previous;
                    }
                }

                offsets = grown;
                slot = slot(offset, offsets);
            }

            offsets[slot] = offset;
            size++;
            return true;
        }

        /** Finds the existing key or an empty slot in a power-of-two, at-most-half-full table. */
        private static int slot(final int offset, final int[] table) {
            final int hash = offset * 0x9E3779B9;
            final int mask = table.length - 1;
            int slot = (hash ^ (hash >>> 16)) & mask;

            while (table[slot] != 0 && table[slot] != offset) {
                slot = (slot + 1) & mask;
            }

            return slot;
        }
    }

    /** Reports whether the character before {@code index} can separate a table reference from a JOIN keyword. */
    private static boolean isJoinLeadingTrivia(final String sql, final int index) {
        final char previous = sql.charAt(index - 1);
        return isWhitespaceOrSpaceChar(previous) || (previous == '/' && index > 1 && sql.charAt(index - 2) == '*');
    }

    /** Reports whether {@code word} occurs at {@code index} (case-insensitively) followed by a keyword boundary. */
    private static boolean isSqlWordAt(final String sql, final int index, final String word) {
        final int end = index + word.length();
        return end <= sql.length() && sql.regionMatches(true, index, word, 0, word.length()) && isAliasKeywordBoundary(sql, end);
    }

    /**
     * Reports whether a raw JOIN expression already supplies its top-level {@code ON} or {@code USING}
     * connector. Nested subqueries, quoted regions and comments are ignored; connector-looking text
     * there must not close the outer join's still-available connector slot. The scan follows this
     * builder's dialect (string escapes, MySQL comment rules, bracket identifiers, {@code '#'} classification);
     * outside MySQL a connector found under either string-escape reading counts (see
     * {@link #lexicalReadings(String, boolean, boolean)}), so a valid standard literal such as {@code 'C:\'}
     * cannot hide a real {@code ON}.
     *
     * <p>This is the fail-closed direction for rejecting a connector (CROSS/NATURAL joins, Criteria join entities): a
     * line comment ended by a lone {@code '\r'} is read both ways, so a connector visible under either line-end
     * convention counts. Whether a qualified JOIN is complete uses {@link #suppliesTopLevelJoinCondition(String)}.</p>
     */
    private boolean containsTopLevelJoinCondition(final String joinExpr) {
        final FragmentScan scan = scanContext(joinExpr);
        final LexicalReading[] readings = lexicalReadings(joinExpr, true, true);

        return containsTopLevelJoinCondition(joinExpr, readings, scan)
                || hasLoneCarriageReturn(joinExpr) && containsTopLevelJoinCondition(joinExpr, withLineFeedOnlyLineComments(readings), scan);
    }

    /**
     * Reports whether a raw qualified JOIN expression completes itself with a top-level {@code ON}/{@code USING}
     * connector on this builder's target server, so no {@code on(...)}/{@code using(...)} is required. Unlike the
     * rejection check {@link #containsTopLevelJoinCondition(String)}, the connector must be visible under every
     * line-end convention the server may apply: MySQL/MariaDB and SQLite end a {@code --}/{@code #} comment only at
     * {@code '\n'}, so in {@code "u -- x\r ON u.id = t.id"} they see no {@code ON} and would silently run
     * {@code JOIN u} as a cross join if a WHERE could follow; the dialect-agnostic default may target either kind.
     * (Across string-escape readings one sighting still suffices: a misread literal leaves the SQL broken, not
     * silently re-joined.)
     *
     * <p>A connector of a nested JOIN does not complete the builder's own JOIN: in {@code "orders o JOIN items i ON i.oid =
     * o.id"} the {@code ON} completes the nested JOIN of {@code items}, while the builder's JOIN of {@code orders} still
     * needs its connector; in {@code "b JOIN c ON c.id = b.id ON b.id = a.id"} the second {@code ON} completes it (see
     * {@link #completesQualifiedJoin(String, LexicalReading, FragmentScan)} for the counting rule).</p>
     */
    private boolean suppliesTopLevelJoinCondition(final String joinExpr) {
        final FragmentScan scan = scanContext(joinExpr);
        final LexicalReading[] readings = lexicalReadings(joinExpr, true, true);

        if (!hasLoneCarriageReturn(joinExpr)) {
            return completesQualifiedJoin(joinExpr, readings, scan);
        }

        // The line-end conventions the target server may apply: '\r' ends a line comment (PostgreSQL, SQL Server,
        // Oracle, ...), or only '\n' does (MySQL/MariaDB, SQLite); the dialect-agnostic default may be either.
        final boolean lineFeedOnlyServer = _dialectFamily == DialectFamily.MYSQL || _sqlite;
        final boolean carriageReturnReadingApplies = !lineFeedOnlyServer;
        final boolean lineFeedOnlyReadingApplies = lineFeedOnlyServer || _dialectFamily == DialectFamily.DEFAULT;

        return (!carriageReturnReadingApplies || completesQualifiedJoin(joinExpr, readings, scan))
                && (!lineFeedOnlyReadingApplies || completesQualifiedJoin(joinExpr, withLineFeedOnlyLineComments(readings), scan));
    }

    /**
     * Reports whether the connectors of a raw qualified JOIN expression complete the builder's own JOIN under some line-end
     * convention ({@code '\r'} ending a line comment or not), whether or not the target server applies it; with a lone
     * {@code '\r'} in the text and {@link #suppliesTopLevelJoinCondition(String)} false, such a connector is hidden behind a
     * line comment on the target server.
     */
    private boolean completesQualifiedJoinUnderAnyLineEnd(final String joinExpr) {
        final FragmentScan scan = scanContext(joinExpr);
        final LexicalReading[] readings = lexicalReadings(joinExpr, true, true);

        return completesQualifiedJoin(joinExpr, readings, scan) || completesQualifiedJoin(joinExpr, withLineFeedOnlyLineComments(readings), scan);
    }

    /** A portable JOIN must expose a connector even when dollar tags are identifiers and hashes start comments. */
    private boolean completesQualifiedJoin(final String joinExpr, final LexicalReading[] readings, final FragmentScan scan) {
        final boolean requireHashCommentReading = _dialectFamily == DialectFamily.DEFAULT && joinExpr.contains("##");
        final FragmentScan alternative = standardScan(joinExpr, scan);
        for (final LexicalReading reading : readings) {
            if ((!requireHashCommentReading || !reading.hashPairTokens()) && !(_dialectFamily == DialectFamily.DEFAULT && reading.dollarQuotes())
                    && completesQualifiedJoin(joinExpr, reading, scan) && (alternative == null || completesQualifiedJoin(joinExpr, reading, alternative))) {
                return true;
            }
        }

        return false;
    }

    /**
     * Reports, under one lexical reading, whether the top-level {@code ON}/{@code USING} connectors of a raw qualified JOIN
     * expression complete the builder's own JOIN.
     *
     * <p>SQL nests paren-less joins innermost first: in {@code JOIN b JOIN c ON c.id = b.id ON b.id = a.id} the first
     * {@code ON} belongs to the JOIN of {@code c} and the second to the JOIN of {@code b}. So the scan counts the connectors
     * still owed: one for the builder's JOIN, one more for each further top-level qualified JOIN keyword ({@code JOIN},
     * {@code INNER}/{@code LEFT}/{@code RIGHT}/{@code FULL} [{@code OUTER}] {@code JOIN}, {@code STRAIGHT_JOIN}, and
     * modified forms such as ClickHouse's {@code ANY LEFT JOIN}), none for a {@code CROSS JOIN} or {@code NATURAL JOIN},
     * which take no connector; each top-level {@code ON} or {@code USING} pays one. The builder's JOIN is complete once
     * nothing is owed. The scan ends at the first top-level comma, after which a connector cannot belong to the builder's
     * JOIN. Quoted text, comments, parenthesized groups and the {@code JOIN} of a MySQL index hint ({@code USE INDEX FOR
     * JOIN (i)}) are skipped as {@link #findFirstTopLevelFromSeparator(String)} skips them.</p>
     */
    private boolean completesQualifiedJoin(final String joinExpr, final LexicalReading reading, final FragmentScan scan) {
        int depth = 0;
        int owedConnectors = 1;
        // Whether the JOIN-modifier words right before the current word include CROSS or NATURAL (its JOIN owes nothing).
        boolean unconditionedJoinModifier = false;
        // Index-hint tracking as in findFirstTopLevelFromSeparator: ends of the last INDEX/KEY keyword, and of a FOR right
        // after one, and of the last token that is neither whitespace nor a comment (or -1).
        int indexKeywordEnd = -1;
        int indexHintForKeywordEnd = -1;
        int lastTokenEnd = -1;

        for (int i = 0, len = joinExpr.length(); i < len; i++) {
            final int next = skipScannedQuotedOrComment(joinExpr, i, reading, scan);

            if (next != i) {
                if (!isScannedCommentStart(joinExpr.charAt(i))) {
                    lastTokenEnd = next; // a quoted string or identifier
                    unconditionedJoinModifier = false;
                }

                i = next - 1;
                continue;
            }

            if (isHashPairToken(joinExpr, i, reading)) {
                lastTokenEnd = i + 2;
                unconditionedJoinModifier = false;
                i++;
                continue;
            }

            final char ch = joinExpr.charAt(i);

            if (isWhitespaceOrSpaceChar(ch)) {
                continue;
            }

            if (ch == '(') {
                depth++;
                unconditionedJoinModifier = false;
            } else if (ch == ')') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && ch == SK._COMMA) {
                return false;
            } else if (depth == 0 && isAliasKeywordBoundary(joinExpr, i - 1)) {
                if (isSqlWordAt(joinExpr, i, SK.ON) || isSqlWordAt(joinExpr, i, SK.USING)) {
                    if (--owedConnectors == 0) {
                        return true;
                    }

                    unconditionedJoinModifier = false;
                } else if (isSqlWordAt(joinExpr, i, SK.JOIN)) {
                    if (!unconditionedJoinModifier && !isIndexHintJoin(joinExpr, i, indexHintForKeywordEnd, lastTokenEnd, reading, scan)) {
                        owedConnectors++;
                    }

                    unconditionedJoinModifier = false;
                } else if (isSqlWordAt(joinExpr, i, "STRAIGHT_JOIN")) {
                    owedConnectors++;
                    unconditionedJoinModifier = false;
                } else if (isSqlWordAt(joinExpr, i, "CROSS") || isSqlWordAt(joinExpr, i, "NATURAL")) {
                    unconditionedJoinModifier = true;
                } else if (!isJoinModifierWordAt(joinExpr, i)) {
                    unconditionedJoinModifier = false;

                    if (i > 0 && lastTokenEnd < i) { // a word that follows whitespace or a comment
                        if (isSqlWordAt(joinExpr, i, "INDEX") || isSqlWordAt(joinExpr, i, "KEY")) {
                            indexKeywordEnd = i + (Character.toUpperCase(ch) == 'I' ? 5 : 3);
                        } else if (indexKeywordEnd >= 0 && lastTokenEnd == indexKeywordEnd && isSqlWordAt(joinExpr, i, "FOR")) {
                            indexHintForKeywordEnd = i + 3;
                        }
                    }
                }
            }

            lastTokenEnd = i + 1;
        }

        return false;
    }

    /** Reports whether a word that may sit before {@code JOIN} as a join modifier ({@code LEFT}, {@code OUTER}, {@code ANY}, ...) is at {@code index}. */
    private static boolean isJoinModifierWordAt(final String sql, final int index) {
        for (final String modifier : INNER_JOIN_MODIFIERS) {
            if (isSqlWordAt(sql, index, modifier)) {
                return true;
            }
        }

        for (final String modifier : LEADING_JOIN_MODIFIERS) {
            if (isSqlWordAt(sql, index, modifier)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Explains an incomplete-JOIN error whose raw JOIN expression did write an ON/USING connector, but behind a line comment
     * that only a lone {@code '\r'} ends (see {@link #suppliesTopLevelJoinCondition(String)}); empty otherwise.
     */
    private String hiddenJoinConnectorHint() {
        if (!_joinConnectorHiddenByLoneCarriageReturn) {
            return "";
        }

        return ". Its ON/USING connector follows a '--' or '#' line comment that is ended only by a lone carriage return ('\\r'), which"
                + " MySQL/MariaDB and SQLite do not treat as a line end, so the connector is part of the comment there; end the comment with a line"
                + " feed ('\\n')" + (_dialectFamily == DialectFamily.DEFAULT ? " or configure SqlDialect.productInfo for the target database" : "");
    }

    /** Reports whether a top-level connector is visible under any of {@code readings}. */
    private boolean containsTopLevelJoinCondition(final String joinExpr, final LexicalReading[] readings, final FragmentScan scan) {
        final FragmentScan alternative = standardScan(joinExpr, scan);
        for (final LexicalReading reading : readings) {
            if (containsTopLevelJoinCondition(joinExpr, reading, scan)
                    || alternative != null && containsTopLevelJoinCondition(joinExpr, reading, alternative)) {
                return true;
            }
        }

        return false;
    }

    /** Scans for a top-level {@code ON}/{@code USING} connector under one lexical reading. */
    private boolean containsTopLevelJoinCondition(final String joinExpr, final LexicalReading reading, final FragmentScan scan) {
        int depth = 0;

        for (int i = 0, len = joinExpr.length(); i < len; i++) {
            final int next = skipScannedQuotedOrComment(joinExpr, i, reading, scan);

            if (next != i) {
                i = next - 1;
                continue;
            }

            if (isHashPairToken(joinExpr, i, reading)) {
                i++;
                continue;
            }

            final char ch = joinExpr.charAt(i);

            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && isAliasKeywordBoundary(joinExpr, i - 1) && (isSqlWordAt(joinExpr, i, SK.ON) || isSqlWordAt(joinExpr, i, SK.USING))) {
                return true;
            }
        }

        return false;
    }

    /**
     * One lexical reading of a raw SQL fragment for this builder's boundary and alias scanners
     * ({@link #findFirstTopLevelFromSeparator(String)}, {@link #containsTopLevelJoinCondition(String)},
     * {@link #findTopLevelAlias(String, boolean)}).
     *
     * @param backslashEscapes whether a backslash escapes the next character of an ordinary single-quoted string
     *        ({@code 'C:\'} is a complete literal in standard SQL, but unterminated under MySQL's backslash escapes;
     *        {@code E'...'} strings always honor escapes)
     * @param hashPairTokens whether a {@code ##} pair is one data token (the PostgreSQL closest-point operator or a
     *        global temporary-table prefix) rather than a {@code #} whose second character may open a MySQL hash comment
     * @param doubleQuotedBackslashEscapes whether a backslash also escapes the next character of a {@code "..."} region:
     *        MySQL (without {@code ANSI_QUOTES}) reads it as a string literal that honors backslash escapes, so
     *        {@code "\""} is one complete literal; elsewhere {@code "..."} is a quoted identifier with doubling only
     * @param lineFeedOnlyLineComments whether only {@code '\n'} ends a {@code --}/{@code #} line comment, as on
     *        MySQL/MariaDB and SQLite; otherwise a lone {@code '\r'} ends it too
     * @param dollarQuotes whether a dollar-quoted string ({@code $$...$$}, or PostgreSQL's {@code $tag$...$tag$}; see
     *        {@link SqlParser#dollarQuoteEnd(String, int, boolean)}) is quoted text, as on PostgreSQL and H2: in
     *        {@code $$'$$ -- c} the quote is text and the comment is real, while a server without dollar quotes reads a
     *        name and an unterminated string
     */
    private record LexicalReading(boolean backslashEscapes, boolean hashPairTokens, boolean doubleQuotedBackslashEscapes, boolean lineFeedOnlyLineComments,
            boolean dollarQuotes) {
        private static final LexicalReading[] VALUES = createValues();

        /** The MySQL family's only reading: backslash escapes in both string forms (its comment rules come from the dialect family). */
        private static final LexicalReading[] MYSQL_ONLY = { VALUES[5] };

        /** Backslash escapes in both string forms, with hash pairs classified by the target dialect. */
        private static final LexicalReading MYSQL_STRINGS = VALUES[7];

        /** The standard reading alone: doubled-quote escapes only, {@code ##} as one token. */
        private static final LexicalReading[] STANDARD_ONLY = { VALUES[2] };

        /**
         * The legacy dialect-agnostic reading of the trailing-comment check: standard strings, and the second {@code '#'}
         * of {@code ##} may open a hash comment.
         */
        private static final LexicalReading[] HASH_PAIR_COMMENT_ONLY = { VALUES[0] };

        /** The dollar-quote reading of the trailing-comment check: standard strings, {@code ##} as one token. */
        private static final LexicalReading[] DOLLAR_QUOTES_ONLY = { VALUES[18] };

        /** {@link #DOLLAR_QUOTES_ONLY} and its variant with backslash escapes in single-quoted strings. */
        private static final LexicalReading[] DOLLAR_QUOTES_WITH_BACKSLASH_ESCAPES = { DOLLAR_QUOTES_ONLY[0], VALUES[19] };

        // The flags describe a finite grammar, never SQL text. These private arrays are only read after publication.
        // Dialect-plan bits: backslash reading, hash-pair comment reading, dollar-quote reading, default dialect.
        private static final LexicalReading[][] DIALECT_PLANS = createDialectPlans();
        private static final LexicalReading[][] TRAILING_PLANS = createTrailingPlans();
        private static final Map<LexicalReading[], Variants> PLAN_VARIANTS = createPlanVariants();

        private static LexicalReading[] createValues() {
            final LexicalReading[] values = new LexicalReading[32];

            for (int flags = 0; flags < values.length; flags++) {
                values[flags] = new LexicalReading((flags & 1) != 0, (flags & 2) != 0, (flags & 4) != 0, (flags & 8) != 0, (flags & 16) != 0);
            }

            return values;
        }

        private static LexicalReading[][] createDialectPlans() {
            final LexicalReading[][] plans = new LexicalReading[16][];

            for (int flags = 0; flags < plans.length; flags++) {
                final List<LexicalReading> readings = new ArrayList<>(6);

                for (int escapes = 0; escapes <= (flags & 1); escapes++) {
                    final LexicalReading reading = VALUES[2 | escapes | (escapes != 0 && (flags & 8) != 0 ? 4 : 0)];
                    readings.add(reading);

                    if ((flags & 2) != 0) {
                        readings.add(VALUES[escapes | (escapes != 0 && (flags & 8) != 0 ? 4 : 0)]);
                    }

                    if ((flags & 4) != 0) {
                        readings.add(reading.withDollarQuotes());
                    }
                }

                plans[flags] = readings.toArray(new LexicalReading[0]);
            }

            return plans;
        }

        private static LexicalReading[][] createTrailingPlans() {
            final LexicalReading[][] plans = new LexicalReading[4][];

            for (int flags = 0; flags < plans.length; flags++) {
                final List<LexicalReading> readings = new ArrayList<>(4);

                for (int escapes = 0; escapes <= (flags & 1); escapes++) {
                    // The legacy trailing-comment reading allows the second '#' of ## to open a hash comment.
                    readings.add(VALUES[escapes == 0 ? 0 : 5]);

                    if ((flags & 2) != 0) {
                        readings.add(VALUES[escapes == 0 ? 2 : 7]);
                    }
                }

                plans[flags] = readings.toArray(new LexicalReading[0]);
            }

            return plans;
        }

        private static Map<LexicalReading[], Variants> createPlanVariants() {
            final Map<LexicalReading[], Variants> variants = new HashMap<>();

            for (final LexicalReading[] readings : new LexicalReading[][] { MYSQL_ONLY, STANDARD_ONLY, HASH_PAIR_COMMENT_ONLY, DOLLAR_QUOTES_ONLY,
                    DOLLAR_QUOTES_WITH_BACKSLASH_ESCAPES }) {
                variants.put(readings, new Variants(readings));
            }

            for (final LexicalReading[] readings : DIALECT_PLANS) {
                variants.put(readings, new Variants(readings));
            }

            for (final LexicalReading[] readings : TRAILING_PLANS) {
                variants.put(readings, new Variants(readings));
            }

            return Collections.unmodifiableMap(variants);
        }

        private static final class Variants {
            private final LexicalReading[] lineFeedOnly;
            private final LexicalReading[][] failClosed;

            Variants(final LexicalReading[] readings) {
                lineFeedOnly = new LexicalReading[readings.length];
                final List<LexicalReading> ansiReadings = new ArrayList<>(readings.length * 2);

                for (int i = 0; i < readings.length; i++) {
                    final LexicalReading reading = readings[i];
                    lineFeedOnly[i] = reading.withLineFeedOnlyLineComments();
                    ansiReadings.add(reading);

                    if (reading.doubleQuotedBackslashEscapes()) {
                        ansiReadings.add(reading.withDoubleQuotedBackslashEscapes(false));
                    }
                }

                final LexicalReading[] ansi = ansiReadings.size() == readings.length ? readings : ansiReadings.toArray(new LexicalReading[0]);
                final LexicalReading[] bothLineEndings = withBothLineEndings(readings);
                failClosed = new LexicalReading[][] { readings, ansi, bothLineEndings, ansi == readings ? bothLineEndings : withBothLineEndings(ansi) };
            }

            private static LexicalReading[] withBothLineEndings(final LexicalReading[] readings) {
                final LexicalReading[] result = Arrays.copyOf(readings, readings.length * 2);

                for (int i = 0; i < readings.length; i++) {
                    result[readings.length + i] = readings[i].withLineFeedOnlyLineComments();
                }

                return result;
            }
        }

        private int flags() {
            return (backslashEscapes ? 1 : 0) | (hashPairTokens ? 2 : 0) | (doubleQuotedBackslashEscapes ? 4 : 0) | (lineFeedOnlyLineComments ? 8 : 0)
                    | (dollarQuotes ? 16 : 0);
        }

        LexicalReading withDoubleQuotedBackslashEscapes(final boolean escapes) {
            return VALUES[escapes ? flags() | 4 : flags() & ~4];
        }

        LexicalReading withLineFeedOnlyLineComments() {
            return VALUES[flags() | 8];
        }

        LexicalReading withDollarQuotes() {
            return VALUES[flags() | 16];
        }
    }

    /** Returns {@code readings} with only {@code '\n'} ending a line comment (see {@link LexicalReading#lineFeedOnlyLineComments()}). */
    private static LexicalReading[] withLineFeedOnlyLineComments(final LexicalReading[] readings) {
        final LexicalReading.Variants variants = LexicalReading.PLAN_VARIANTS.get(readings);

        if (variants != null) {
            return variants.lineFeedOnly;
        }

        // Derived or otherwise unregistered plans remain composable without adding arbitrary arrays to the cache.
        final LexicalReading[] result = new LexicalReading[readings.length];

        for (int i = 0; i < readings.length; i++) {
            result[i] = readings[i].withLineFeedOnlyLineComments();
        }

        return result;
    }

    /**
     * Applies the line-comment ends of this builder's target server to {@code readings} for a {@code sql} that has a lone
     * {@code '\r'} (one not followed by {@code '\n'}): MySQL/MariaDB and SQLite end a {@code --}/{@code #} comment only at
     * {@code '\n'}, so only {@code '\n'}-only readings apply there; the dialect-agnostic default may target either kind, so
     * both are read (callers combine them in their fail-safe direction); every other server also ends a comment at a lone
     * {@code '\r'}. Without a lone {@code '\r'}, {@code readings} itself is returned.
     */
    private LexicalReading[] withTargetLineEnds(final LexicalReading[] readings, final String sql) {
        if (!hasLoneCarriageReturn(sql)) {
            return readings;
        }

        if (_dialectFamily == DialectFamily.MYSQL || _sqlite) {
            return withLineFeedOnlyLineComments(readings);
        }

        if (_dialectFamily != DialectFamily.DEFAULT) {
            return readings;
        }

        final LexicalReading[] lineFeedOnly = withLineFeedOnlyLineComments(readings);
        final LexicalReading[] result = Arrays.copyOf(readings, readings.length + lineFeedOnly.length);
        System.arraycopy(lineFeedOnly, 0, result, readings.length, lineFeedOnly.length);

        return result;
    }

    /**
     * Widens {@code readings} for a check that must fail closed (a hit under any reading counts): the statement-terminator
     * gate and the trailing-line-comment terminator. Where a reading treats {@code "..."} as a MySQL string literal with
     * backslash escapes and {@code sql} has both a {@code '"'} and a backslash, the same reading with {@code "..."} as
     * a doubling-only quoted identifier (MySQL's {@code ANSI_QUOTES} mode) is added; and where {@code sql} has a
     * {@code '\r'} not followed by {@code '\n'}, each reading is added again with {@code '\n'}-only line comments,
     * since MySQL/MariaDB and SQLite do not end a comment at a lone {@code '\r'}.
     */
    private static LexicalReading[] withFailClosedVariants(final LexicalReading[] readings, final String sql) {
        final boolean ansiQuoteVariants = sql.indexOf('"') >= 0 && sql.indexOf('\\') >= 0;
        final boolean lineFeedOnlyVariants = hasLoneCarriageReturn(sql);

        if (!ansiQuoteVariants && !lineFeedOnlyVariants) {
            return readings;
        }

        final LexicalReading.Variants variants = LexicalReading.PLAN_VARIANTS.get(readings);

        if (variants != null) {
            return variants.failClosed[(ansiQuoteVariants ? 1 : 0) | (lineFeedOnlyVariants ? 2 : 0)];
        }

        final List<LexicalReading> result = new ArrayList<>(readings.length * 4);

        for (final LexicalReading reading : readings) {
            result.add(reading);

            if (ansiQuoteVariants && reading.doubleQuotedBackslashEscapes()) {
                result.add(reading.withDoubleQuotedBackslashEscapes(false));
            }
        }

        if (lineFeedOnlyVariants) {
            for (int i = 0, size = result.size(); i < size; i++) {
                result.add(result.get(i).withLineFeedOnlyLineComments());
            }
        }

        return result.toArray(new LexicalReading[0]);
    }

    /** Reports whether {@code sql} contains a {@code '\r'} that is not part of a {@code "\r\n"} line break. */
    private static boolean hasLoneCarriageReturn(final String sql) {
        for (int i = sql.indexOf('\r'); i >= 0; i = sql.indexOf('\r', i + 1)) {
            if (i + 1 >= sql.length() || sql.charAt(i + 1) != '\n') {
                return true;
            }
        }

        return false;
    }

    /**
     * Returns the lexical readings under which this builder's boundary and alias scanners read {@code sql}. The
     * MySQL family has exactly one (backslash escapes; MySQL comment rules). Every other family reads standard
     * strings with {@code ##} as one token. Where the convention is uncertain, further readings are added and
     * each caller combines the results in its fail-safe direction: the backslash reading when {@code sql}
     * contains a backslash and either the dialect is the dialect-agnostic default or
     * {@code backslashReadingForExplicitDialects} is set; and, for the dialect-agnostic default only when
     * {@code defaultHashPairCommentReading} is set and {@code sql} contains {@code ##}, the reading in which a
     * {@code ##} may open a MySQL hash comment. A backslash reading of the dialect-agnostic default is MySQL's, so it
     * also applies backslash escapes inside {@code "..."} string literals (as the MySQL reading does); the backslash
     * reading an explicit non-MySQL dialect may add does not. When the target may read dollar-quoted strings (PostgreSQL,
     * H2 or the dialect-agnostic default) and {@code sql} opens one (H2's rules for an H2 builder, PostgreSQL's
     * otherwise), each string-escape convention is also read with dollar-quoted strings as quoted text.
     */
    private LexicalReading[] lexicalReadings(final String sql, final boolean backslashReadingForExplicitDialects, final boolean defaultHashPairCommentReading) {
        if (_dialectFamily == DialectFamily.MYSQL) {
            return LexicalReading.MYSQL_ONLY;
        }

        final boolean defaultDialect = _dialectFamily == DialectFamily.DEFAULT;
        final boolean backslashReading = (defaultDialect || backslashReadingForExplicitDialects) && sql.indexOf('\\') >= 0;
        final boolean hashPairCommentReading = defaultDialect && defaultHashPairCommentReading && sql.contains("##");
        final boolean dollarQuoteReading = _dollarQuotes && SqlParser.containsDollarQuoteOpener(sql, _h2);

        if (!backslashReading && !hashPairCommentReading && !dollarQuoteReading) {
            return LexicalReading.STANDARD_ONLY;
        }

        return LexicalReading.DIALECT_PLANS[(backslashReading ? 1 : 0) | (hashPairCommentReading ? 2 : 0) | (dollarQuoteReading ? 4 : 0)
                | (defaultDialect ? 8 : 0)];
    }

    /** The hash classifier and any quote lookahead must stay local to this exact SQL fragment. */
    private record FragmentScan(IntPredicate hashIdentifiers, SqlParser.QuoteScanMemo quotes, boolean standard) {
        FragmentScan(final IntPredicate hashIdentifiers, final SqlParser.QuoteScanMemo quotes) {
            this(hashIdentifiers, quotes, false);
        }

        private static final FragmentScan ORDINARY = new FragmentScan(index -> false, null);
        private static final FragmentScan SQL_SERVER = new FragmentScan(index -> true, null);
    }

    // DEFAULT accepts both Oracle quotes / flat comments and ordinary strings / nested comments.
    // Check both interpretations at fragment boundaries, without allocating on ordinary input.
    private FragmentScan standardScan(final String sql, final FragmentScan scan) {
        if (_dialectFamily == DialectFamily.DEFAULT) {
            final int block = sql.indexOf("/*");
            if (sql.contains("q'") || sql.contains("Q'") || block >= 0 && sql.indexOf("/*", block + 2) >= 0) {
                return new FragmentScan(scan.hashIdentifiers(), scan.quotes(), true);
            }
        }
        return null;
    }

    private FragmentScan scanContext(final String sql) {
        return scanContext(sql, _dialectFamily == DialectFamily.SQL_SERVER, _dialectFamily == DialectFamily.MYSQL, _tokenizer.tokenizerConfig(),
                expressionQuoteMemo(sql));
    }

    private SqlParser.QuoteScanMemo expressionQuoteMemo(final String sql) {
        return _dialectFamily == DialectFamily.DEFAULT || _dialectFamily == DialectFamily.ORACLE ? SqlParser.quoteMemoFor(sql) : null;
    }

    /**
     * Gives all scans of one SQL fragment the same rules for hash-prefixed identifiers.
     * SQL Server accepts temporary-table names and MySQL treats a hash as a comment opener.
     * Other dialects defer to the tokenizer, so {@code FROM #tmp} keeps its table while
     * {@code t2 #TODO: don't scan} ends in a comment. Only a context-dependent classifier
     * or a quote memo needs state specific to the fragment.
     *
     * @param sql the text the classifier is queried for (only at offsets holding {@code '#'})
     * @param sqlServerTempIdentifiers whether every {@code #name}/{@code ##name} is a SQL Server temporary-table identifier
     * @param mysqlHashComments whether MySQL rules apply (every {@code '#'} other than a <code>#{...}</code> binding marker, see {@link #isMyBatisBindingMarker(String, int)}, opens a comment)
     * @param tokenizerConfig the separators used to distinguish operators from comments
     * @param quotes optional state shared by alternative-quote scans of this text
     * @return the scan context for this fragment
     */
    private static FragmentScan scanContext(final String sql, final boolean sqlServerTempIdentifiers, final boolean mysqlHashComments,
            final SqlParser.TokenizerConfig tokenizerConfig, final SqlParser.QuoteScanMemo quotes) {
        if (sqlServerTempIdentifiers) {
            return FragmentScan.SQL_SERVER;
        }

        if (mysqlHashComments || sql.indexOf('#') < 0) {
            return quotes == null ? FragmentScan.ORDINARY : new FragmentScan(FragmentScan.ORDINARY.hashIdentifiers(), quotes);
        }

        return new FragmentScan(SqlParser.hashPrefixedIdentifierMatcher(sql, tokenizerConfig), quotes);
    }

    /**
     * Dialect-aware {@link #skipSqlQuotedOrComment(String, int, boolean, boolean, boolean, boolean, boolean)} for this builder's
     * boundary and alias scanners: the reading's string-escape and line-end conventions (including backslash escapes in
     * MySQL {@code "..."} string literals), MySQL dash/hash comment rules for the MySQL family, H2's {@code //} line
     * comments on H2, this dialect's bracket convention, and {@code '#'} classified like
     * {@link #containsStatementTerminator(String)}. Under a dollar-quote reading, a dollar-quoted string is skipped as
     * well (to the end of {@code sql} if it is never closed).
     *
     * @param sql the fragment being scanned
     * @param start index at which to check for an opener
     * @param reading string and comment conventions in effect
     * @param scan the state from {@link #scanContext(String)} for {@code sql}
     * @return the index after the region, or {@code start} if no region begins there
     */
    private int skipScannedQuotedOrComment(final String sql, final int start, final LexicalReading reading, final FragmentScan scan) {
        // Kept tiny so it inlines into the per-character scanner loops: most characters open nothing, and the full
        // skip logic is too large for the JIT to inline at every call site.
        return mayOpenScannedRegion(sql.charAt(start)) ? skipScannedRegion(sql, start, reading, scan) : start;
    }

    /**
     * Whether {@code ch} can open a region that {@link #skipScannedRegion} skips: a quoted string or identifier
     * ({@code ' " `}, a {@code [} bracket identifier, a {@code $} dollar quote) or a comment ({@code -- /* // #}).
     * Every other character is returned unchanged by the skip helpers.
     */
    private static boolean mayOpenScannedRegion(final char ch) {
        return ch == '\'' || ch == '"' || ch == '`' || ch == '[' || ch == '-' || ch == '/' || ch == '#' || ch == '$';
    }

    /** The body of {@link #skipScannedQuotedOrComment}, for a character that {@link #mayOpenScannedRegion(char)} accepts. */
    private int skipScannedRegion(final String sql, final int start, final LexicalReading reading, final FragmentScan scan) {
        final char ch = sql.charAt(start);

        if (ch == '$' && reading.dollarQuotes()) {
            final int end = SqlParser.dollarQuoteEnd(sql, start, _h2);
            return end < 0 ? sql.length() : end == 0 ? start : end;
        }

        if (isScannedQuoteStart(ch)) {
            final int end = scan.standard() ? quotedRegionEnd(sql, start, reading.backslashEscapes(), reading.doubleQuotedBackslashEscapes())
                    : expressionQuoteEnd(sql, start, reading.backslashEscapes(), reading.doubleQuotedBackslashEscapes(), scan.quotes());
            return end < 0 ? sql.length() : end;
        }

        if (ch == '/' && sql.startsWith("/*", start) && (scan.standard() || supportsNestedComments(_dialectFamily, _sqlite))) {
            return afterNestedBlockComment(sql, start);
        }

        final boolean mysql = _dialectFamily == DialectFamily.MYSQL
                || ch == '#' && _dialectFamily == DialectFamily.DEFAULT && hashPairOpensComment(sql, start, reading, scan.hashIdentifiers());
        final int next = skipSqlQuotedOrComment(sql, start, ch == '#' && scan.hashIdentifiers().test(start), reading.backslashEscapes(), mysql,
                _bracketQuotedIdentifiers, _h2, !_sqlite);

        return reading.lineFeedOnlyLineComments() ? extendLineCommentPastLoneCarriageReturn(sql, start, next) : next;
    }

    private static boolean supportsNestedComments(final DialectFamily family, final boolean sqlite) {
        return family == DialectFamily.SQL_SERVER || family == DialectFamily.DB2 || family == DialectFamily.LIMIT_STYLE && !sqlite;
    }

    private boolean isPostgres() {
        return _dialectFamily == DialectFamily.LIMIT_STYLE && !_h2 && !_sqlite;
    }

    private static int afterNestedBlockComment(final String sql, final int start) {
        final int close = QueryUtil.nestedBlockCommentEnd(sql, start + 2);
        return close < 0 ? sql.length() : close + 2;
    }

    /**
     * Under a {@code '\n'}-only line-end convention (MySQL/MariaDB, SQLite), extends a {@code --}/{@code #} (or, for H2, {@code //}) line comment that
     * {@link #skipSqlQuotedOrComment(String, int, boolean, boolean, boolean, boolean, boolean)} ended at a {@code '\r'} to the next
     * {@code '\n'} (or the end of {@code sql}).
     *
     * @param sql the scanned SQL fragment
     * @param start where the skipped region began
     * @param next where the skip ended
     * @return the adjusted end of the skipped region
     */
    private static int extendLineCommentPastLoneCarriageReturn(final String sql, final int start, final int next) {
        // A skipped "//" region is an H2 line comment (a block comment starts "/*" and was not ended by the '\r').
        if (next != start && next < sql.length() && sql.charAt(next) == '\r'
                && (sql.charAt(start) == '-' || sql.charAt(start) == '#' || sql.charAt(start) == '/' && sql.charAt(start + 1) == '/')) {
            final int lineFeed = sql.indexOf('\n', next);
            return lineFeed < 0 ? sql.length() : lineFeed;
        }

        return next;
    }

    // "##archived" after a table can be a MySQL comment even without a space. Keep global
    // temporary tables at a fragment boundary or in a recognized table position intact.
    private static boolean hashPairOpensComment(final String sql, final int index, final LexicalReading reading, final IntPredicate hashIdentifiers) {
        return !reading.hashPairTokens() && index > 0 && sql.charAt(index - 1) != '.' && sql.startsWith("##", index) && !hashIdentifiers.test(index);
    }

    /**
     * Reports whether a {@code ##} data token starts at {@code index} under {@code reading} (never under MySQL, where
     * the first {@code '#'} already opens a comment). The caller consumes both characters, so the second {@code '#'}
     * of {@code a ## b} is not re-classified as the start of a hash comment that would hide the rest of the line.
     */
    private boolean isHashPairToken(final String sql, final int index, final LexicalReading reading) {
        return reading.hashPairTokens() && _dialectFamily != DialectFamily.MYSQL && sql.charAt(index) == '#' && index + 1 < sql.length()
                && sql.charAt(index + 1) == '#';
    }

    /**
     * Validates that {@code condition} is a non-{@code null} predicate usable in a WHERE/HAVING/ON position.
     *
     * @param condition the condition to validate
     * @param clauseName the clause keyword the predicate is validated for ({@code WHERE}, {@code HAVING} or {@code ON}),
     *        named in the rejection message
     * @return the validated predicate condition
     * @throws IllegalArgumentException if {@code condition} is {@code null}, has a {@code null} operator, or
     *         is/contains a {@link Criteria}, standalone {@link SubQuery}, SQL clause, JOIN, {@code ON}/{@code USING}
     *         connector, quantified-subquery operand, or {@link SqlExpression} with no SQL tokens or an unterminated block comment. An empty {@link com.landawn.abacus.query.condition.Junction} is
     *         accepted and renders its Boolean identity (for example {@code 1 = 1})
     */
    private Condition validatePredicateCondition(final Condition condition, final String clauseName) {
        N.checkArgNotNull(condition, cs.condition);

        try {
            // On validates without a dialect. A quote or "/*" inside a dialect-specific line comment must neither
            // invalidate the predicate nor hide a real open comment on the next line.
            if (_h2 || _dialectFamily == DialectFamily.MYSQL) {
                if (condition instanceof SqlExpression expression && checkDialectPredicate(expression)) {
                    return condition;
                }
                final Condition validated = new On(condition).condition();
                if (validated instanceof Junction || validated instanceof ComposableCell || validated instanceof Cell) {
                    checkNestedDialectPredicates(validated);
                }
                return validated;
            }
            return new On(condition).condition();
        } catch (final IllegalArgumentException e) {
            // The rules are On's, but its message names the ON clause; report the clause actually being built.
            final String onPrefix = "ON condition ";
            final String message = e.getMessage();

            if (!SK.ON.equals(clauseName) && message != null && message.startsWith(onPrefix)) {
                throw new IllegalArgumentException(clauseName + message.substring(2), e);
            }

            throw e;
        }
    }

    @SuppressWarnings({ "unused" })
    private boolean checkDialectPredicate(final SqlExpression expression) {
        final DialectComments comments = expression.literal() == null ? null : dialectComments(expression.literal());
        if (comments == null) {
            return false;
        }
        // Apply the same predicate rules as On after removing only this dialect's comments.
        new On(Filters.expr(comments.checked()));
        return true;
    }

    // A comment may hide a leading clause keyword in any operand. Stay iterative for deep NOT trees.
    private void checkNestedDialectPredicates(final Condition root) {
        final ArrayDeque<Condition> pending = new ArrayDeque<>();
        pending.push(root);
        while (!pending.isEmpty()) {
            final Condition current = pending.pop();
            if (current instanceof SqlExpression expression) {
                checkDialectPredicate(expression);
            } else if (current instanceof Junction junction) {
                pending.addAll(junction.conditions());
            } else if (current instanceof ComposableCell cell && cell.condition() != null) {
                pending.push(cell.condition());
            } else if (current instanceof Cell cell && cell.condition() != null) {
                pending.push(cell.condition());
            }
        }
    }

    /**
     * Sets the FROM clause with an expression and associates it with an entity class.
     * Installing the optional entity mapping and rendering the SELECT/FROM text are atomic; if
     * rendering fails, neither the mapping nor a partial clause is retained.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from("users u", User.class).build().query();
     * // Associates the User class for property mapping
     * }</pre>
     *
     * @param expr the FROM clause expression (must not be {@code null}, empty, or blank)
     * @param entityClass the entity class for property mapping (may be {@code null}, in which case no entity-class association is performed)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current operation is not {@code QUERY}, no columns have been set by
     *                               {@code select()}, or {@code from(...)} was already called for this query segment
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank, consists only of control or space characters,
     *         contains only comments, or contains an unterminated block comment, if {@code entityClass} is not a valid entity bean class,
     *         or if, for an {@code INSERT ... SELECT} ({@code select(...).into(...)}), a select item names a sub-entity property
     *         of {@code entityClass} or one of its {@code root.prop} paths (see {@link #into(String)}),
     *         or if a staged select column name contains a SQL comment token
     *         or has an explicit top-level {@code AS} alias containing a quote character, line break, or SQL comment token,
     *         or if a staged {@link Selection} table alias contains H2's {@code //} comment token,
     *         or if a selected column is qualified with an included sub-entity's {@code @Table} alias that contains a line break or a
     *         SQL comment token (or with an unaliased sub-entity's mapped table name that is blank, contains an unterminated block
     *         comment, or ends inside a line comment)
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This from(final String expr, final Class<?> entityClass) {
        checkCanAppendFrom();
        checkSqlFragmentNotBlank(expr, "expr");

        // Like from(Class) and join(Class): a non-bean class has no mapping to install, so it is not silently dropped.
        if (entityClass != null) {
            ParserUtil.getBeanInfo(entityClass);
        }

        return mutateAtomically(false, () -> {
            if (entityClass != null) {
                setEntityClass(entityClass);
            }

            from(expr);
        });
    }

    /**
     * Rechecks the projection once FROM has supplied the source mapping and parsed its table alias.
     * The target list has already been emitted, so a child expansion would change the number or
     * ownership of the selected columns. Runs inside the FROM mutation checkpoint.
     *
     * @throws IllegalArgumentException if, for a pending {@code INSERT ... SELECT}, a select item names a sub-entity property
     *         of the source entity or one of its {@code root.prop} paths
     */
    private void checkInsertSelectSourceColumns() {
        // The target column list was emitted by into() in the first segment only; a multi-select renders each Selection
        // with its own mapping (see appendIntoClause), and a sole wildcard has no target column list.
        if (_entityInfo != null && !_entityInfo.subEntityPropNameList.isEmpty() && N.isEmpty(_multiSelects)) {
            final Collection<String> selectItems = stagedInsertColumnNames(); // into() has already split comma-separated items.

            if (!isSoleWildcardProjection(selectItems)) {
                checkInsertSelectItemsAreNotSubEntityColumns(selectItems, _tableAlias, true);
            }
        }
    }

    /** Whether the emitted text starts with the {@code INSERT} keyword that {@code into(...)} writes first. */
    private boolean isInsertStatementPrefix() {
        return _sb.length() >= _INSERT.length && SK.INSERT.contentEquals(_sb.subSequence(0, _INSERT.length));
    }

    /**
     * Sets the FROM clause using an entity class.
     * <p>The table name will be derived from the entity class. If the class declares a table alias
     * ({@code @Table(alias = ...)}), it is used as the table alias, exactly as by {@link #from(Class, String)};
     * pass an empty alias to that overload to render the table without one.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class).build().query();
     * // Table name derived from User class based on naming policy
     * }</pre>
     *
     * @param entityClass the entity class representing the table (must not be {@code null})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current operation is not {@code QUERY}, no columns have been set by
     *                               {@code select()}, or {@code from(...)} was already called for this query segment
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its mapped table
     *         name is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL, where {@code '#'} opens a comment), if its {@code @Table} alias contains a
     *         line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token, if, for an {@code INSERT ... SELECT} ({@code select(...).into(...)}), a select
     *         item names a sub-entity property of {@code entityClass} or one of its {@code root.prop} paths (see
     *         {@link #into(String)}), or if a staged select
     *         column name contains a SQL comment token or has an explicit top-level {@code AS} alias containing a quote character, line break,
     *         or SQL comment token, or if a staged {@link Selection} table alias contains H2's {@code //} comment token,
     *         or if a selected column is qualified with an included sub-entity's {@code @Table} alias that contains a line break or a
     *         SQL comment token (or with an unaliased sub-entity's mapped table name that is blank, contains an unterminated block
     *         comment, or ends inside a line comment)
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This from(final Class<?> entityClass) {
        checkCanAppendFrom();
        return from(entityClass, QueryUtil.tableAliasDeclaration(entityClass));
    }

    /**
     * Sets the FROM clause using an entity class with an alias. An optional {@code AS} keyword
     * stays in the FROM clause. Both {@code "u"} and {@code "AS u"} qualify columns with {@code u.}.
     * Installing the entity mapping and rendering the SELECT/FROM text are atomic; if rendering
     * fails, neither the mapping nor a partial clause is retained.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class, "u").build().query();
     * // Output: SELECT * FROM user u (table name derived from User class based on naming policy)
     * }</pre>
     *
     * @param entityClass the entity class representing the table (must not be {@code null})
     * @param alias the table alias; {@code null}, empty, or blank (including Unicode space and ASCII control characters) renders the table without an alias (the entity's
     *        {@code @Table} alias is not applied, unlike {@link #from(Class)})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current operation is not {@code QUERY}, no columns have been set by
     *                               {@code select()}, or {@code from(...)} was already called for this query segment
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its mapped table
     *         name is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL, where {@code '#'} opens a comment), if {@code alias}
     *         contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token, if, for an {@code INSERT ... SELECT} ({@code select(...).into(...)}),
     *         a select item names a sub-entity property of {@code entityClass} or one of its {@code root.prop} paths (see
     *         {@link #into(String)}), or if a staged select
     *         column name contains a SQL comment token or has an explicit top-level {@code AS} alias containing a quote character, line break,
     *         or SQL comment token, or if a staged {@link Selection} table alias contains H2's {@code //} comment token,
     *         or if a selected column is qualified with an included sub-entity's {@code @Table} alias that contains a line break or a
     *         SQL comment token (or with an unaliased sub-entity's mapped table name that is blank, contains an unterminated block
     *         comment, or ends inside a line comment)
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This from(final Class<?> entityClass, final String alias) {
        checkCanAppendFrom();
        N.checkArgNotNull(entityClass, cs.entityClass);
        checkEntityTableAlias(entityClass, alias);

        return mutateAtomically(false, () -> {
            final String tableName = getTableName(entityClass, _namingPolicy);
            checkEntityMappedTableName(tableName);

            setEntityClass(entityClass);

            if (isBlankOrSpaceOnly(alias)) {
                from(tableName);
            } else {
                // Emit the alias without its control/Unicode-space padding: the alias parser treats that padding as a
                // separator and qualifies columns with the stripped alias, while MySQL/PostgreSQL/SQLite read an emitted
                // NBSP as an identifier character, so "FROM acct \u00A0x" would not define the "x" the columns use.
                from(tableName + " " + QueryUtil.normalizeTableAlias(alias));
            }
        });
    }

    /**
     * Rejects a table alias for {@code entityClass} that contains a line break or an (unquoted) SQL comment token.
     * The declaration follows the table name and its identifier qualifies mapped columns. A comment
     * token could silently swallow the rest of the statement (for example the WHERE clause).
     *
     * @param entityClass the entity class the alias belongs to (used in the error message)
     * @param alias the table alias; {@code null} or empty means no alias and is accepted
     * @throws IllegalArgumentException if {@code alias} contains a line break or an SQL comment token
     */
    void checkEntityTableAlias(final Class<?> entityClass, final String alias) {
        // DEFAULT also considers a trailing ## comment where the token check sees an operator.
        if (Strings.isNotEmpty(alias)
                && (alias.indexOf('\r') >= 0 || alias.indexOf('\n') >= 0 || containsSqlCommentToken(alias) || endsInsideLineComment(alias))) {
            throw new IllegalArgumentException(
                    "Table alias for '" + entityClass.getSimpleName() + "' must not contain a line break or SQL comment token: " + alias);
        }
    }

    /**
     * A Selection or sub-entity uses the entire normalized identifier as a column prefix. Extra text such as
     * "a,b" would turn one property into two select items ("a,b.id"). Check only when the alias is used.
     * The FROM and JOIN overloads that parse a table reference separately can also accept trailing index hints.
     */
    private void checkEntityTableQualifier(final Class<?> entityClass, final String alias) {
        checkEntityTableAlias(entityClass, alias);
        if (Strings.isEmpty(alias)) {
            return;
        }

        final String qualifier = QueryUtil.tableQualifier(alias);
        int end = QueryUtil.aliasIdentifierEnd(qualifier, 0);
        // Preserve the compact "a//x" operator spelling accepted outside H2. H2 rejects it as a comment above.
        while (end > 0 && qualifier.startsWith("//", end)) {
            end = QueryUtil.unquotedAliasEnd(qualifier, end + 2);
        }
        if (end != qualifier.length()) {
            throw new IllegalArgumentException("Table alias for '" + entityClass.getSimpleName() + "' must be one identifier after an optional AS: " + alias);
        }
    }

    /**
     * Rejects an entity's mapped table name that ends inside a line comment under this builder's dialect, with every
     * reading of {@link #endsInsideLineComment(String)}: {@code --} comments, {@code //} on H2, {@code '#'} on MySQL, and
     * the {@code '\n'}-only line ends of MySQL and SQLite after a lone {@code '\r'}. The comment would swallow the alias
     * or the clause after the name, and ending it with a line feed could leave the alias as the table
     * ({@code FROM #tmp} + line feed + {@code h} reads table {@code h} on MySQL), so such a name is never emitted. A SQL
     * Server temporary-table name ({@code #tmp}) is an identifier there and on the dialect-agnostic default, and passes.
     *
     * @param tableName the mapped table name of an entity class
     * @throws IllegalArgumentException if {@code tableName} ends inside a line comment
     */
    void checkEntityTableNameDoesNotEndInLineComment(final String tableName) {
        if (mayOpenLineComment(tableName) && endsInsideLineComment(tableName)) {
            throw new IllegalArgumentException(lineCommentTableNameRejection(tableName));
        }
    }

    /**
     * Validates an entity's mapped table name before it is emitted: {@link #checkTableNameNotBlank(String, String)}, then
     * {@link #unterminatedBlockCommentRejection(String, String)}, then
     * {@link #checkEntityTableNameDoesNotEndInLineComment(String)} under this builder's dialect.
     *
     * @param tableName the mapped table name of an entity class
     * @throws IllegalArgumentException if {@code tableName} is {@code null}, empty, or blank, consists only of control or
     *         space characters or comments, contains an unterminated block comment, or ends inside a line comment under this builder's
     *         dialect
     */
    private void checkEntityMappedTableName(final String tableName) {
        checkTableNameNotBlank(tableName, "tableName");
        final String tableNameRejection = unterminatedBlockCommentRejection("tableName", tableName);

        if (tableNameRejection != null) {
            throw new IllegalArgumentException(tableNameRejection);
        }

        checkEntityTableNameDoesNotEndInLineComment(tableName);
        checkTableReferenceToken(tableName, "tableName");
    }

    /**
     * Builds and dialect-validates the generated FROM table references for {@code Dsl.selectFrom(Class, String, boolean, Set)}
     * in a single {@link #listedSubEntityProps} pass over {@code selectPropNames}.
     *
     * @return the distinct table references: the primary entity's first (aliased as {@link #tableAlias(String, Class)}
     *         resolves {@code alias}), then the table of every sub-entity property whose root or {@code root.prop} column
     *         {@code selectPropNames} selects
     */
    List<String> buildValidatedSubEntityFromTableRefs(final Class<?> entityClass, final String alias, final Collection<String> selectPropNames) {
        checkEntityMappedTableName(getTableName(entityClass, _namingPolicy));

        final Set<String> subEntityPropNames = getSubEntityPropNames(entityClass);
        final String fromAlias = fromReferenceAlias(alias, entityClass);
        final Map<String, Class<?>> listedSubEntities = listedSubEntityProps(entityClass,
                _entityInfo != null && _entityClass == entityClass ? _entityInfo : ParserUtil.getBeanInfo(entityClass), subEntityPropNames, selectPropNames,
                _namingPolicy, fromAlias, true, sqlDialect, true);
        checkListedSubEntityTables(listedSubEntities);

        final TableReferences res = new TableReferences(listedSubEntities.size() + 1);
        addTableRef(res, entityClass, fromAlias, _namingPolicy);
        addSubEntityTableRefs(entityClass, listedSubEntities, _namingPolicy, res);

        return res.declarations;
    }

    /**
     * Validates each selection's mapped table name and every included sub-entity's mapped table name and
     * {@code @Table} alias under this builder's dialect for {@code Dsl.selectFrom(List)}, reusing the sub-entity
     * resolutions already computed for the same selections in {@code memo} (when it was built over {@code selections}
     * with this builder's naming policy; may be {@code null}).
     */
    void checkSelectionTableAliasesAndNames(final List<Selection> selections, final ListedSubEntityMemo memo) {
        final boolean useMemo = memo != null && memo.namingPolicy == _namingPolicy && memo.selections == selections;

        for (int i = 0, size = selections.size(); i < size; i++) {
            final Selection selection = selections.get(i);
            final Class<?> entityClass = selection.entityClass();
            checkEntityMappedTableName(getTableName(entityClass, _namingPolicy));

            if (Beans.isBeanClass(entityClass)) {
                checkListedSubEntityTables(useMemo ? memo.get(i) : listedSubEntityProps(selection, _namingPolicy, sqlDialect));
            }
        }
    }

    /**
     * Index-aligned, fill-on-first-use memo of {@link #listedSubEntityProps(Selection, NamingPolicy, SqlDialect)} for the selections of
     * one multi-entity selection, shared by alias fallback, FROM generation and validation.
     * The resolution depends on a selection's entity class and
     * projection, and on its table alias only through an included property qualified with that alias
     * ({@code "a.devices.name"}). Resolve these selections with the candidate alias before deciding
     * whether to use it. A fallback changes only the alias and cannot hide a direct property path.
     * Once all aliases are known, references from other selections can contribute additional tables.
     * Entries are computed lazily. Each call owns its memo.
     */
    static final class ListedSubEntityMemo {
        private final List<Selection> selections;
        private final NamingPolicy namingPolicy;
        private final SqlDialect dialect;
        private final Map<String, Class<?>>[] listed;

        ListedSubEntityMemo(final List<Selection> selections, final NamingPolicy namingPolicy) {
            this(selections, namingPolicy, DEFAULT_SQL_DIALECT);
        }

        @SuppressWarnings("unchecked")
        ListedSubEntityMemo(final List<Selection> selections, final NamingPolicy namingPolicy, final SqlDialect dialect) {
            this.selections = selections;
            this.namingPolicy = namingPolicy;
            this.dialect = dialect;
            this.listed = (Map<String, Class<?>>[]) new Map<?, ?>[selections.size()];
        }

        Map<String, Class<?>> get(final int index) {
            return get(index, selections.get(index));
        }

        /**
         * The renderer registers all table aliases before rendering any selection. Resolve references
         * such as MAX(a.devices.name) in a sibling selection against that same set of aliases, after
         * fallback aliases have been chosen. Add the table next to its owner, even for a forward reference.
         */
        void resolveSiblingReferences() {
            if (selections.size() < 2 || !hasPotentialSiblingReference()) {
                return;
            }

            final Map<String, Integer> owners = selectionOwners(selections);
            if (owners.isEmpty()) {
                return;
            }

            final Map<Integer, SelectedSubEntities> additional = new HashMap<>();
            for (final Selection source : selections) {
                if (N.isEmpty(source.includedPropNames())) {
                    continue;
                }
                for (final String item : source.includedPropNames()) {
                    // A reference to a sibling's child needs at least two dots. Most projections
                    // consist entirely of scalar names and require no further tokenization.
                    if (item == null || item.indexOf('.') == item.lastIndexOf('.')) {
                        continue;
                    }
                    final String text = stripSelectItemPadding(item);
                    final String path = directProjectionPath(text);
                    if (path != null) {
                        addSiblingPath(source, path, owners, additional);
                    } else {
                        visitExpressionColumns(text, dialect, word -> addSiblingPath(source, word, owners, additional),
                                word -> word.indexOf('.') != word.lastIndexOf('.'), true);
                    }
                }
            }

            additional.forEach((index, roots) -> {
                final Class<?> type = selections.get(index).entityClass();
                final BeanInfo info = ParserUtil.getBeanInfo(type);
                final Map<String, Class<?>> tables = new LinkedHashMap<>(get(index));
                roots.collect(type, info, info.subEntityPropNameList, "", tables);
                listed[index] = tables;
            });
        }

        // Skip both indexes for the common case of scalar selections and unqualified child paths.
        private boolean hasPotentialSiblingReference() {
            for (final Selection selection : selections) {
                if (selection.includedPropNames() != null && hasNestedColumn(selection.includedPropNames())) {
                    return true;
                }
            }
            return false;
        }

        private void addSiblingPath(final Selection source, final String word, final Map<String, Integer> owners,
                final Map<Integer, SelectedSubEntities> additional) {
            final int dot = word.indexOf('.');
            if (dot <= 0 || dot == word.lastIndexOf('.')) {
                return;
            }
            final Integer index = owners.get(word.substring(0, dot));
            if (index == null || selections.get(index) == source) {
                return;
            }
            // A direct mapping on the source takes precedence over an alias with the same spelling.
            final Class<?> type = selections.get(index).entityClass();
            final String path = word.substring(dot + 1);
            if (QueryUtil.propToColumnNameMap(type, namingPolicy).containsKey(path)
                    && !(Beans.isBeanClass(source.entityClass()) && propToColumnInfoMap(source.entityClass(), namingPolicy).containsKey(word))) {
                additional.computeIfAbsent(index, key -> new SelectedSubEntities()).addColumn(path, 0);
            }
        }

        private Map<String, Class<?>> get(final int index, final Selection selection) {
            Map<String, Class<?>> result = listed[index];

            if (result == null) {
                result = listedSubEntityProps(selection, namingPolicy, dialect);
                listed[index] = result;
            }

            return result;
        }

        Selection withTableAliasFallback(final int index) {
            final Selection selection = selections.get(index);
            if (Strings.isNotEmpty(selection.tableAlias())) {
                return selection;
            }

            // The alias may be the only way to recognize a.people.name, even inside a function.
            // With fewer than two dots no alias can change which sub-entity tables are needed.
            final boolean mayUseAlias = N.notEmpty(selection.includedPropNames()) && hasNestedColumn(selection.includedPropNames());
            if (!mayUseAlias && get(index).isEmpty()) {
                return selection;
            }

            final String alias = tableAlias(selection.entityClass());
            if (Strings.isEmpty(alias)) {
                return selection;
            }

            final Selection candidate = selection.toBuilder().tableAlias(alias).build();
            return get(index, candidate).isEmpty() ? selection : candidate;
        }
    }

    /** Validates each included sub-entity's {@code @Table} alias and dialect-aware mapped table name. */
    private void checkListedSubEntityTables(final Map<String, Class<?>> listedSubEntityProps) {
        for (final Class<?> subEntityClass : listedSubEntityProps.values()) {
            checkEntityTableQualifier(subEntityClass, tableAlias(subEntityClass));
            checkEntityMappedTableName(getTableName(subEntityClass, _namingPolicy));
        }
    }

    /**
     * Sets the FROM clause using the specified entity class and multiple table names.
     * Installing the entity mapping and rendering the SELECT/FROM text are atomic; if rendering
     * fails, neither the mapping nor a partial clause is retained. When the first of several table names is the entity's
     * bare mapped table name (no alias, as in the sub-entity FROM list {@code bfx_user, bfx_address} of
     * {@code selectFrom(BfxUser.class, true)}), the entity's columns, and those of later clauses, are qualified with that
     * table name, so they are not ambiguous with same-named columns of the other tables; the FROM text is unchanged.
     *
     * @param entityClass the entity class to associate with this query (must not be {@code null})
     * @param tableNames the collection of table names for the FROM clause (must not be {@code null} or empty, and no element may be {@code null}, empty, or blank)
     * @return this builder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current operation is not {@code QUERY}, no columns have been set by
     *                               {@code select()}, or {@code from(...)} was already called for this query segment
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, if {@code tableNames} is {@code null} or empty or contains a
     *         {@code null}, empty, or blank element, an element consisting only of comments or control or space characters, or an element that contains an unterminated block comment,
     *         if, for an {@code INSERT ... SELECT} ({@code select(...).into(...)}), a select item names a sub-entity property of
     *         {@code entityClass} or one of its {@code root.prop} paths (see {@link #into(String)}), or if a staged select
     *         column name contains a SQL comment token or has an explicit top-level {@code AS} alias containing a quote character, line break,
     *         or SQL comment token, or if a staged {@link Selection} table alias contains H2's {@code //} comment token,
     *         or if a selected column is qualified with an included sub-entity's {@code @Table} alias that contains a line break or a
     *         SQL comment token (or with an unaliased sub-entity's mapped table name that is blank, contains an unterminated block
     *         comment, or ends inside a line comment)
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected This from(final Class<?> entityClass, final Collection<String> tableNames) {
        checkCanAppendFrom();
        N.checkArgNotNull(entityClass, cs.entityClass);
        final List<String> tableNamesSnapshot = copyAndValidateSqlFragments(tableNames, "tableNames");

        return mutateAtomically(false, () -> {
            setEntityClass(entityClass);

            // The sub-entity FROM list of selectFrom(Class, true) ("bfx_user, bfx_address") qualifies the sub-entity columns
            // with their tables; when the entity's own table has no alias, its columns (and later clauses) would stay
            // unqualified and be ambiguous with same-named sub-entity columns. Qualify them with the bare table name then,
            // keeping the FROM text unchanged.
            final String mappedTableName = tableNamesSnapshot.size() > 1 && _entityInfo != null
                    ? stripControlAndSpacePadding(getTableName(entityClass, _namingPolicy))
                    : null;

            if (mappedTableName != null && mappedTableName.equals(stripControlAndSpacePadding(tableNamesSnapshot.get(0)))) {
                _primaryTableNameQualifier = mappedTableName;
            }

            try {
                from(tableNamesSnapshot);
            } finally {
                _primaryTableNameQualifier = null;
            }
        });
    }

    /**
     * Compatibility bridge for subclasses compiled against the former two-string protected helper.
     * A legacy helper call supplies a primary table reference followed by a complete FROM body that
     * begins with that same reference; such calls retain their original behavior. Otherwise the two
     * arguments are treated as two table expressions, matching the public {@link #from(String...)} API.
     * New subclass code should call the public FROM overloads rather than this internal bridge.
     *
     * @param tableName the legacy primary table reference, or the first table expression
     * @param fromClause the legacy complete FROM body, or the second table expression
     * @return this builder instance for method chaining
     * @throws IllegalStateException if this builder is closed, is not a SELECT with a staged projection, or already has a FROM clause
     * @throws IllegalArgumentException if either table reference is null or blank outside the legacy primary-table form, if a table reference
     *         contains an unterminated block comment, or if a staged projection is invalid
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @deprecated retained for source and binary compatibility with subclasses; use a public {@code from(...)} overload
     */
    @Deprecated
    protected This from(final String tableName, final String fromClause) {
        checkCanAppendFrom();
        if (isLegacyPrimaryTableAndFromClause(tableName, fromClause)) {
            return appendFromClause(stripControlAndSpacePadding(tableName), stripControlAndSpacePadding(fromClause),
                    tableReferenceRejection("fromClause", fromClause));
        }

        return from(Arrays.asList(tableName, fromClause));
    }

    /**
     * Returns whether the pair has the shape accepted by the former protected helper: the complete
     * FROM body starts with the supplied primary table reference and then ends or continues at a SQL
     * token boundary. The boundary check avoids mistaking two tables such as {@code users} and
     * {@code users_archive} for a legacy helper call.
     */
    private static boolean isLegacyPrimaryTableAndFromClause(final String tableName, final String fromClause) {
        if (isBlankOrSpaceOnly(tableName) || isBlankOrSpaceOnly(fromClause)) {
            return false;
        }

        final String primary = stripControlAndSpacePadding(tableName);
        final String body = stripControlAndSpacePadding(fromClause);

        if (!body.regionMatches(true, 0, primary, 0, primary.length())) {
            return false;
        }

        if (body.length() == primary.length()) {
            return true;
        }

        final char boundary = body.charAt(primary.length());
        return isWhitespaceOrSpaceChar(boundary) || boundary == ',' || boundary == ';';
    }

    /**
     * Sets the FROM clause using a separate primary table name and a complete FROM-body expression.
     * <p>{@code tableName} is parsed to extract the optional alias and used to set the builder's
     * {@code _tableName}/{@code _tableAlias} state, while {@code fromClause} is appended verbatim
     * after the {@code FROM} keyword (it may include commas, joins, subqueries, etc.).</p>
     *
     * @param tableName the primary table name (with optional alias) used for column resolution
     * @param fromClause the full text emitted after {@code FROM} (e.g. {@code "users u, orders o"})
     * @param fromClauseRejection the message of the {@code IllegalArgumentException} to throw instead of emitting
     *        {@code fromClause}, or {@code null} (see {@link #tableReferenceRejection(String, String)})
     * @return this builder instance for method chaining
     */
    private This appendFromClause(final String tableName, final String fromClause, final String fromClauseRejection) {
        return mutateAtomically(false, () -> appendSelectListAndFromClause(tableName, fromClause, fromClauseRejection));
    }

    /**
     * Returns the rejection message for a caller-supplied table reference that opens a block comment it never closes
     * (under any reading of {@link QueryUtil#hasUnterminatedBlockComment(String)}), or {@code null}. Such a comment
     * would comment out every clause appended after it; only trailing line comments are terminated.
     *
     * @param argName the argument name used in the message
     * @param sqlFragment the table reference text
     * @return the message, or {@code null} if {@code sqlFragment} closes every block comment it opens
     */
    static String unterminatedBlockCommentRejection(final String argName, final String sqlFragment) {
        return QueryUtil.hasUnterminatedBlockComment(sqlFragment) ? argName + " must not contain an unterminated block comment: " + sqlFragment : null;
    }

    /** Delay the error until after the staged projection has been checked, before consuming a derived-table child. */
    private String tableReferenceRejection(final String argName, final String fragment) {
        final String rejection = unterminatedBlockCommentRejection(argName, fragment);
        if (rejection != null || hasTableReferenceToken(fragment, sqlDialect)) {
            return rejection;
        }
        return argName + " must contain more than comments: " + fragment;
    }

    /**
     * Renders the SELECT list and FROM clause after {@link #appendFromClause(String, String, String)} has installed its
     * mutation checkpoint. Rendering a staged select column can still reject an unsafe fragment after
     * the SELECT prefix has been emitted, so this must run transactionally to keep a failed
     * {@code from(...)} from leaving a partial SELECT behind.
     *
     * @param tableName the primary table name (with optional alias) used for column resolution
     * @param fromClause the full text emitted after {@code FROM}
     * @param fromClauseRejection the message of the {@code IllegalArgumentException} to throw instead of emitting
     *        {@code fromClause}, or {@code null}
     * @throws IllegalArgumentException if {@code fromClauseRejection} is not {@code null}, after the staged select list
     *         has been validated; or if the select list expands two sub-entity properties of one entity that map to the
     *         same table reference (see {@link #checkSubEntityTableRefs(Class, Map, NamingPolicy)}); or if a selected column
     *         is qualified with an included sub-entity's {@code @Table} alias that contains a line break or a SQL comment
     *         token, or with an unaliased sub-entity's mapped table name that is rejected by
     *         {@link #checkEntityMappedTableName(String)} (validated where the qualifier is rendered, by
     *         {@code appendColumnName}, for a staged {@link Selection} list too)
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    @SuppressWarnings("deprecation")
    private void appendSelectListAndFromClause(final String tableName, final String fromClause, final String fromClauseRejection) {
        final boolean pendingInsert = !_sb.isEmpty() && !_hasSetOperation && isInsertStatementPrefix();
        appendOperationBeforeFrom(tableName);
        if (pendingInsert) {
            checkInsertSelectSourceColumns();
        }

        // A generated FROM list that names an alias-less primary table before its sub-entity tables (from(Class, Collection)
        // for selectFrom(Class, true), or the FROM clause Dsl.selectFrom(List) generated): the sub-entity columns are
        // qualified with their tables, so the primary table's columns, and those of later clauses, are qualified with its
        // bare table name instead of being left ambiguous with same-named sub-entity columns ("id").
        if (Strings.isEmpty(_tableAlias) && _entityClass != null) {
            final String qualifier = _primaryTableNameQualifier != null ? _primaryTableNameQualifier
                    : N.notEmpty(_multiSelects) ? generatedFromTableNameQualifier(_multiSelects.get(0), 0) : null;

            if (qualifier != null && qualifier.equals(_tableName)) {
                _tableAlias = qualifier;
                addPropColumnMapForAlias(_entityClass, qualifier);
            }
        }

        final boolean withAlias = Strings.isNotEmpty(_tableAlias);
        final boolean isForSelect = _op == OperationType.QUERY;

        if (N.notEmpty(_propOrColumnNames)) {
            // The static fullSelectParts cache is keyed by entity class only (per naming policy and quote style) and bypasses
            // the protected appendColumnName hook. A subclass may override that hook (or normalizeColumnName), so it must
            // neither read nor populate the shared cache, and takes the per-column path below instead.
            if (getClass() == SqlBuilder.class && _entityClass != null && _entityInfo != null && !withAlias
                    && _propOrColumnNames == QueryUtil.selectPropNames(_entityClass, false, null)) { // NOSONAR

                final AtomicReferenceArray<String> fullSelectPartsCache = FULL_SELECTS.get(_entityClass);
                final int slot = 2 * _namingPolicy.ordinal() + (_identifierQuote == SK._BACKTICK ? 1 : 0);
                String fullSelectParts = fullSelectPartsCache.get(slot);

                if (Strings.isEmpty(fullSelectParts)) {
                    final StringBuilder sb = new StringBuilder();

                    int i = 0;
                    for (final String columnName : _propOrColumnNames) {
                        if (i++ > 0) {
                            sb.append(SK.COMMA_SPACE);
                        }

                        sb.append(normalizeColumnName(_propColumnNameMap, columnName));

                        if (_namingPolicy != NamingPolicy.NO_CHANGE && !SK.ASTERISK.equals(columnName)) {
                            sb.append(SPACE_AS_SPACE).append(_identifierQuote).append(columnName).append(_identifierQuote);
                        }
                    }

                    fullSelectParts = sb.toString();

                    if (fullSelectPartsCache.compareAndSet(slot, null, fullSelectParts)) {
                        final Map<NamingPolicy, Map<Class<?>, String>> projections = _identifierQuote == SK._BACKTICK ? fullSelectPartsPoolForBacktick
                                : fullSelectPartsPool;
                        final Map<Class<?>, String> published = projections.get(_namingPolicy);
                        if (published != null) {
                            published.put(_entityClass, fullSelectParts);
                        }
                    }
                }

                _sb.append(fullSelectParts);
            } else {
                checkSelectedTableRefs(_propOrColumnNames);

                int i = 0;
                for (final String columnName : _propOrColumnNames) {
                    if (i++ > 0) {
                        _sb.append(_COMMA_SPACE);
                    }

                    appendColumnName(_entityClass, _entityInfo, _propColumnNameMap, _tableAlias, columnName, null, false, null, isForSelect, true);
                }
            }
        } else if (N.notEmpty(_propOrColumnNameAliases)) {
            checkSelectedTableRefs(_propOrColumnNameAliases.keySet());

            int i = 0;
            for (final Map.Entry<String, String> entry : _propOrColumnNameAliases.entrySet()) {
                if (i++ > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                appendColumnName(_entityClass, _entityInfo, _propColumnNameMap, _tableAlias, entry.getKey(), entry.getValue(), false, null, isForSelect, true);
            }
        } else if (N.notEmpty(_multiSelects)) {
            // checkMultiSelects validated the table aliases without a dialect; on H2, "//" is a line comment as well.
            for (final Selection selection : _multiSelects) {
                checkEntityTableQualifier(selection.entityClass(), selection.tableAlias());
            }
            if (_multiSelects != _subEntityValidatedMultiSelects) {
                checkSelectionTableReferences();
            }

            // Merge into any mapping registered moments earlier (appendOperationBeforeFrom registers the
            // main table's alias via addPropColumnMapForAlias); replacing the map would drop it.
            if (_aliasPropColumnNameMap == null) {
                _aliasPropColumnNameMap = N.newHashMap(_multiSelects.size());
            }

            for (final Selection selection : _multiSelects) {
                if (Strings.isNotEmpty(selection.tableAlias())) {
                    putWithMutationUndo(_aliasPropColumnNameMap, QueryUtil.tableQualifier(selection.tableAlias()),
                            propToColumnInfoMap(selection.entityClass(), _namingPolicy));
                }
            }

            Class<?> selectionEntityClass = null;
            BeanInfo selectionBeanInfo = null;
            ImmutableMap<String, ColumnInfo> selectionPropColumnNameMap = null;
            String selectionTableAlias = null;
            String selectionClassAlias = null;
            boolean selectionWithClassAlias = false;

            int i = 0;
            int selectionIndex = -1;

            for (final Selection selection : _multiSelects) {
                selectionIndex++;
                selectionEntityClass = selection.entityClass();
                selectionBeanInfo = Beans.isBeanClass(selectionEntityClass) ? ParserUtil.getBeanInfo(selectionEntityClass) : null;
                selectionPropColumnNameMap = Beans.isBeanClass(selectionEntityClass) ? propToColumnInfoMap(selectionEntityClass, _namingPolicy) : null;
                selectionTableAlias = QueryUtil.tableQualifier(selection.tableAlias());

                if (Strings.isEmpty(selectionTableAlias)) {
                    // See the primary-table qualifier above: the generated FROM lists this selection's sub-entity tables.
                    final String qualifier = generatedFromTableNameQualifier(selection, selectionIndex);

                    if (qualifier != null) {
                        selectionTableAlias = qualifier;
                    }
                }

                selectionClassAlias = selection.classAlias();
                selectionWithClassAlias = Strings.isNotEmpty(selectionClassAlias);

                for (final String propName : selection.selectedPropNames()) {
                    if (i++ > 0) {
                        _sb.append(_COMMA_SPACE);
                    }

                    appendColumnName(selectionEntityClass, selectionBeanInfo, selectionPropColumnNameMap, selectionTableAlias, propName, null,
                            selectionWithClassAlias, selectionClassAlias, isForSelect, true);
                }
            }
        }

        // Reported only after the staged select list has been rendered (and validated), so an input that is also
        // rejected there keeps that message; the checkpoint of appendFromClause discards the partial output.
        if (fromClauseRejection != null) {
            throw new IllegalArgumentException(fromClauseRejection);
        }

        _sb.append(_SPACE_FROM_SPACE);

        _sb.append(fromClause);

        // A FROM body ending in a line comment ("t -- hint", possibly with its newline trimmed away by
        // from(String)) would otherwise swallow every clause appended after it (WHERE, ORDER BY, ...).
        if (endsInsideLineComment(fromClause)) {
            _sb.append('\n');
        }

        _hasFromBeenSet = true;
    }

    private void checkSelectedTableRefs(final Collection<String> projection) {
        if (_entityInfo != null && !_entityInfo.subEntityPropNameList.isEmpty()) {
            // Result aliases change the labels, never the source row. Validate mapped paths before
            // rendering either form of projection, including paths inside aggregate expressions.
            checkSubEntityTableRefs(_entityClass, listedSubEntityProps(_entityClass, _entityInfo, _entityInfo.subEntityPropNameList, projection, _namingPolicy,
                    _tableAlias, projection.getClass() == ArrayList.class, sqlDialect, N.isEmpty(_propOrColumnNameAliases)), _namingPolicy);
        }
    }

    /**
     * A caller-written FROM clause can supply its own table declarations, but cannot distinguish two child
     * properties rendered with the same qualifier. Check those references together, leaving alias validation
     * to the renderer since a qualified column such as @Column("y.q") never emits the child alias.
     * A generated FROM has already checked the same selections.
     */
    private void checkSelectionTableReferences() {
        final int size = _multiSelects.size();
        final ListedSubEntityMemo memo = size > 1 ? new ListedSubEntityMemo(_multiSelects, _namingPolicy, sqlDialect) : null;
        if (memo != null) {
            memo.resolveSiblingReferences();
        }

        TableReferences refs = null;
        for (int i = 0; i < size; i++) {
            final Selection selection = _multiSelects.get(i);
            if (!Beans.isBeanClass(selection.entityClass())) {
                continue;
            }

            final Map<String, Class<?>> tables = memo == null ? listedSubEntityProps(selection, _namingPolicy, sqlDialect) : memo.get(i);
            if (!tables.isEmpty()) {
                if (refs == null) {
                    refs = new TableReferences(tables.size());
                }
                addSubEntityTableRefs(selection.entityClass(), tables, _namingPolicy, refs);
            }
        }
    }

    // Resolving a qualified child path such as people.homeAddress.id requires at least two dots.
    private static boolean hasNestedColumn(final Collection<String> projection) {
        for (final String item : projection) {
            if (item != null && item.indexOf(SK._PERIOD) != item.lastIndexOf(SK._PERIOD)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the bare mapped table name that qualifies the columns of an alias-less {@code selection} in the FROM clause
     * {@code Dsl.selectFrom(List)} generated (see {@link #_subEntityValidatedMultiSelects}) when that clause lists the
     * selection's sub-entity tables, or {@code null} otherwise (a table alias, a caller-written FROM clause, or no listed
     * sub-entity table).
     */
    private String generatedFromTableNameQualifier(final Selection selection, final int index) {
        if (_multiSelects != _subEntityValidatedMultiSelects || Strings.isNotEmpty(selection.tableAlias()) || !Beans.isBeanClass(selection.entityClass())
                || (_generatedFromMemo == null ? listedSubEntityProps(selection, _namingPolicy, sqlDialect) : _generatedFromMemo.get(index)).isEmpty()) {
            return null;
        }

        return stripControlAndSpacePadding(getTableName(selection.entityClass(), _namingPolicy));
    }

    /**
     * Appends a complete SQL fragment, terminating a trailing line comment before a caller appends
     * another clause, an operand, or a closing parenthesis. Existing line endings and quoted or block
     * comment text are preserved. The fragment is read with this builder's dialect rules (see
     * {@link #endsInsideLineComment(String)}), so SQL Server temporary-table names are identifiers there.
     *
     * @param expr the complete fragment to append; must not be {@code null}
     * @throws IllegalStateException if this builder is closed
     * @throws IllegalArgumentException if {@code expr} is {@code null}
     */
    final void appendSqlFragment(final String expr) {
        assertNotClosed();
        N.checkArgNotNull(expr, cs.expr);

        _sb.append(expr);

        if (endsInsideLineComment(expr)) {
            _sb.append('\n');
        }
    }

    /**
     * Reports whether {@code sql} ends inside an unterminated {@code --} or {@code #} line comment.
     * Quoted text and block comments are skipped; an existing trailing line feed terminates the comment
     * (a lone carriage return does not, because MySQL, MariaDB and SQLite end line comments only at {@code '\n'}).
     * Both standard strings and backslash-escaped strings are considered, with {@code E'...'} always
     * honoring escapes, as are both readings of a {@code ##} pair (an operator token, or a {@code '#'} whose second
     * character opens a hash comment) and PostgreSQL dollar-quoted strings read as quoted text or not ({@code $$'$$ -- c}
     * ends in a comment only when they are). Adding a line feed after a complete fragment is harmless if only one reading
     * sees a trailing comment, and protects either reading from swallowing subsequently appended SQL.
     * This dialect-agnostic variant always reads {@code [...]} as a bracket-quoted identifier.
     *
     * @param sql the non-{@code null} SQL fragment to inspect
     * @param sqlServerTempIdentifiers whether all SQL Server temporary-table names are identifiers; when {@code false},
     *        the default tokenizer's surrounding SQL context distinguishes them from hash comments
     * @return {@code true} if appending SQL directly after the fragment would continue its line comment
     */
    static boolean endsInsideLineComment(final String sql, final boolean sqlServerTempIdentifiers) {
        return endsInsideLineComment(sql, sqlServerTempIdentifiers, false, true, false, SqlParser.tokenizer().tokenizerConfig())
                || !sqlServerTempIdentifiers && mayOpenLineComment(sql) && QueryUtil.endsInDialectLineComment(sql);
    }

    /**
     * Dialect-aware {@link #endsInsideLineComment(String, boolean)} for this builder's target server: SQL Server
     * temporary-table names, MySQL comment rules, whether {@code [} quotes an identifier or opens a subscript,
     * H2's {@code //} line comments, and whether it may read dollar-quoted strings.
     */
    private boolean endsInsideLineComment(final String sql) {
        return endsInsideLineComment(sql, _dialectFamily == DialectFamily.SQL_SERVER, _dialectFamily == DialectFamily.MYSQL, _bracketQuotedIdentifiers, _h2,
                _dollarQuotes, !_sqlite, _tokenizer.tokenizerConfig())
                || (_dialectFamily == DialectFamily.DEFAULT || _dialectFamily == DialectFamily.ORACLE || _dialectFamily == DialectFamily.LIMIT_STYLE)
                        && mayOpenLineComment(sql) && QueryUtil.endsInDialectLineComment(sql);
    }

    /**
     * Inspects trailing comments using explicit dialect rules or the tokenizer's context-aware default hash classification.
     * The fragment is read every way that could leave it inside a line comment, and a hit under any reading counts (an
     * extra line feed is harmless; a missed one lets the comment swallow the next appended clause):
     * <ul>
     * <li>both string-escape conventions outside MySQL (standard doubling, and MySQL's backslash escapes, which also apply
     * inside {@code "..."} string literals), plus {@code "..."} as a doubling-only identifier under {@code ANSI_QUOTES};</li>
     * <li>outside MySQL, a {@code ##} pair both as one operator token (PostgreSQL's {@code ##}: in
     * {@code u.p ## '\n' -- c} the trailing comment is real) and as a {@code '#'} whose second character opens a MySQL hash comment;</li>
     * <li>for text with a lone {@code '\r'}, {@code '\n'}-only line ends: MySQL/MariaDB and SQLite do not end a comment at a
     * lone {@code '\r'}, although PostgreSQL and SQL Server do. CRLF line breaks need no second reading;</li>
     * <li>outside MySQL (and, for a builder, only where the target may read them), for text that opens a dollar-quoted
     * string, the reading in which it is quoted text (H2's rules when {@code h2LineComments} is set, PostgreSQL's
     * otherwise): the quote in {@code $$'$$ -- c} is text there, and the comment is real.</li>
     * </ul>
     *
     * @param sql the fragment before the next appended clause
     * @param sqlServerTempIdentifiers whether hash-prefixed names can denote SQL Server temporary objects
     * @param mysqlHashComments whether MySQL dash and hash comment rules apply
     * @param bracketIdentifiers whether brackets delimit identifiers
     * @param h2LineComments whether to apply H2 slash-comment and dollar-quote rules
     * @param tokenizerConfig tokenizer settings for identifying hash-prefixed names
     * @return whether at least one applicable interpretation ends inside a line comment
     */
    private static boolean endsInsideLineComment(final String sql, final boolean sqlServerTempIdentifiers, final boolean mysqlHashComments,
            final boolean bracketIdentifiers, final boolean h2LineComments, final SqlParser.TokenizerConfig tokenizerConfig) {
        return endsInsideLineComment(sql, sqlServerTempIdentifiers, mysqlHashComments, bracketIdentifiers, h2LineComments, !mysqlHashComments, true,
                tokenizerConfig);
    }

    /**
     * {@link #endsInsideLineComment(String, boolean, boolean, boolean, boolean, SqlParser.TokenizerConfig)} with explicit
     * choices for dollar-quoted strings and doubled-{@code ]]} bracket escaping.
     *
     * @param sql the fragment before the next appended clause
     * @param sqlServerTempIdentifiers whether to recognize SQL Server temporary object names
     * @param mysqlHashComments whether MySQL dash and hash comment rules apply
     * @param bracketIdentifiers whether brackets delimit identifiers
     * @param h2LineComments whether to apply H2 slash-comment and dollar-quote rules
     * @param dollarQuotes whether the target may read dollar-quoted strings (never for MySQL rules)
     * @param allowEscapedBracket whether {@code ]]} represents a literal {@code ]} inside an identifier.
     *        SQL Server accepts this escape. SQLite closes the identifier at the first {@code ]}.
     * @param tokenizerConfig tokenizer settings for identifying hash-prefixed names
     * @return whether at least one applicable interpretation ends inside a line comment
     */
    private static boolean endsInsideLineComment(final String sql, final boolean sqlServerTempIdentifiers, final boolean mysqlHashComments,
            final boolean bracketIdentifiers, final boolean h2LineComments, final boolean dollarQuotes, final boolean allowEscapedBracket,
            final SqlParser.TokenizerConfig tokenizerConfig) {
        if (!mayOpenLineComment(sql)) {
            return false;
        }

        // One classifier serves every reading: it depends only on the text, and its memo keeps repeated '#' classification cheap.
        final IntPredicate hashIdentifierMatcher = scanContext(sql, sqlServerTempIdentifiers, mysqlHashComments, tokenizerConfig, null).hashIdentifiers();
        // The primary reading first: the further readings (and the feature checks that select them) are only needed
        // when it finds no trailing comment.
        final LexicalReading primary = mysqlHashComments ? LexicalReading.MYSQL_ONLY[0] : LexicalReading.HASH_PAIR_COMMENT_ONLY[0];

        if (endsInsideLineComment(sql, primary, mysqlHashComments, bracketIdentifiers, h2LineComments, allowEscapedBracket, hashIdentifierMatcher)) {
            return true;
        }

        for (final LexicalReading reading : trailingLineCommentReadings(sql, mysqlHashComments)) {
            if (!reading.equals(primary)
                    && endsInsideLineComment(sql, reading, mysqlHashComments, bracketIdentifiers, h2LineComments, allowEscapedBracket, hashIdentifierMatcher)) {
                return true;
            }
        }

        if (mysqlHashComments || !dollarQuotes || !SqlParser.containsDollarQuoteOpener(sql, h2LineComments)) {
            return false;
        }

        for (final LexicalReading reading : sql.indexOf('\\') >= 0 ? LexicalReading.DOLLAR_QUOTES_WITH_BACKSLASH_ESCAPES : LexicalReading.DOLLAR_QUOTES_ONLY) {
            if (endsInsideLineComment(sql, reading, false, bracketIdentifiers, h2LineComments, allowEscapedBracket, hashIdentifierMatcher)) {
                return true;
            }
        }

        return false;
    }

    /** The readings {@link #endsInsideLineComment(String, boolean, boolean, boolean, boolean, SqlParser.TokenizerConfig)} checks. */
    private static LexicalReading[] trailingLineCommentReadings(final String sql, final boolean mysqlHashComments) {
        if (mysqlHashComments) {
            return withFailClosedVariants(LexicalReading.MYSQL_ONLY, sql);
        }

        final boolean backslashReading = sql.indexOf('\\') >= 0;
        final boolean hashPairTokenReading = sql.contains("##");

        if (!backslashReading && !hashPairTokenReading) {
            return withFailClosedVariants(LexicalReading.HASH_PAIR_COMMENT_ONLY, sql);
        }

        return withFailClosedVariants(LexicalReading.TRAILING_PLANS[(backslashReading ? 1 : 0) | (hashPairTokenReading ? 2 : 0)], sql);
    }

    /** Scans a complete fragment under one lexical reading, retaining explicit E-string escapes. */
    private static boolean endsInsideLineComment(final String sql, final LexicalReading reading, final boolean mysqlHashComments,
            final boolean bracketIdentifiers, final boolean h2LineComments, final boolean allowEscapedBracket, final IntPredicate hashIdentifierMatcher) {
        if (endsInsideLineComment(sql, reading, mysqlHashComments, bracketIdentifiers, h2LineComments, allowEscapedBracket, hashIdentifierMatcher, false)) {
            return true;
        }

        // PostgreSQL, SQL Server, DB2 and H2 nest block comments. An apostrophe in the outer
        // comment after an inner closing delimiter can hide a real trailing line comment.
        final int first = sql.indexOf("/*");
        return !mysqlHashComments && first >= 0 && sql.indexOf("/*", first + 2) >= 0
                && endsInsideLineComment(sql, reading, false, bracketIdentifiers, h2LineComments, allowEscapedBracket, hashIdentifierMatcher, true);
    }

    private static boolean endsInsideLineComment(final String sql, final LexicalReading reading, final boolean mysqlHashComments,
            final boolean bracketIdentifiers, final boolean h2LineComments, final boolean allowEscapedBracket, final IntPredicate hashIdentifierMatcher,
            final boolean nestedComments) {
        for (int i = 0, len = sql.length(); i < len; i++) {
            final char ch = sql.charAt(i);

            if (reading.hashPairTokens() && !mysqlHashComments && ch == '#' && i + 1 < len && sql.charAt(i + 1) == '#') {
                i++; // one "##" token: its second '#' does not open a hash comment under this reading
                continue;
            }

            int next;

            if (ch == '$' && reading.dollarQuotes()) {
                // An unterminated dollar quote holds the rest of the text, which is then no comment.
                final int end = SqlParser.dollarQuoteEnd(sql, i, h2LineComments);
                next = end < 0 ? len : end == 0 ? i : end;
            } else if (ch == '"' && reading.doubleQuotedBackslashEscapes()) {
                final int end = quotedRegionEnd(sql, i, reading.backslashEscapes(), true);
                next = end < 0 ? len : end;
            } else if (nestedComments && ch == '/' && sql.startsWith("/*", i)) {
                next = afterNestedBlockComment(sql, i);
            } else {
                final boolean mysql = mysqlHashComments || ch == '#' && hashPairOpensComment(sql, i, reading, hashIdentifierMatcher);
                next = skipSqlQuotedOrComment(sql, i, ch == '#' && hashIdentifierMatcher.test(i), reading.backslashEscapes(), mysql, bracketIdentifiers,
                        h2LineComments, allowEscapedBracket);
            }

            if (reading.lineFeedOnlyLineComments()) {
                next = extendLineCommentPastLoneCarriageReturn(sql, i, next);
            }

            if (next != i) {
                // A skipped region that runs to the end and opened with "--", "#" or (H2 only) "//" is an unterminated
                // line comment; a skipped "/*" region is a block comment, which no line feed would end.
                if (next == len && (ch == '-' || ch == '#' || ch == '/' && sql.charAt(i + 1) == '/')) {
                    return true;
                }

                i = next - 1;
            }
        }

        return false;
    }

    /**
     * Reports whether {@code sql} may end inside a line comment under ANY plausible reading, for raw fragments that carry
     * no dialect or clause context (e.g. {@link DynamicQuery} fragments): the dialect-agnostic reading of
     * {@link #endsInsideLineComment(String, boolean)}; when {@code sql} contains {@code '['}, the reading in which
     * {@code [} opens an array subscript rather than a bracket-quoted identifier (PostgreSQL's {@code ARRAY['a]b'] -- c});
     * when it contains {@code '#'} or a {@code --} that MySQL does not read as a comment start (one followed by a
     * character above the space other than DEL, as in {@code --'} or {@code --don't}), MySQL's reading, in which every
     * {@code '#'} other than a <code>#{...}</code> binding marker opens a comment ({@code #tenant filter} at the start of a
     * fragment) and such a {@code --} is plain text ({@code x = 1 --'\n' -- c} ends in a comment there only); and when it
     * contains {@code '#'}, SQL Server's reading, in which every {@code #name} is a temporary-table identifier.
     * A fragment containing {@code //} is also checked under H2's line-comment rules. The extra line feed of a false positive is
     * harmless, while a missed comment would silently swallow the next appended clause. Condition renderers keep the
     * single dialect-agnostic reading of {@link QueryUtil#terminateLineComment(String)}, whose output text is relied upon
     * (for example, no line feed after a SQL Server {@code #tmp} name).
     *
     * @param sql the non-{@code null} SQL fragment to inspect
     * @return {@code true} if appending SQL directly after the fragment could continue a line comment
     */
    static boolean endsInsideLineCommentUnderAnyReading(final String sql) {
        if (endsInsideLineComment(sql, false)) {
            return true;
        }

        return sql.indexOf('[') >= 0 && endsInsideLineComment(sql, false, false, false, false, SqlParser.tokenizer().tokenizerConfig())
                || sql.contains("//") && endsInsideLineComment(sql, false, false, false, true, SqlParser.tokenizer().tokenizerConfig())
                // MySQL has no bracket-quoted identifiers either. Without a '#' its reading still differs from the default
                // one where a "--" is not followed by whitespace: MySQL takes "--'" for text, so the quote opens a string.
                || (sql.indexOf('#') >= 0 || hasDashesNotStartingMySqlComment(sql))
                        && endsInsideLineComment(sql, false, true, false, false, SqlParser.tokenizer().tokenizerConfig())
                // SQL Server: every #name is a temporary-table identifier, so "#tmp.note AND y = 'a\nb' -- c" ends in a
                // real comment there, while the context-aware reading takes "#tmp.note ..." for a comment and mis-pairs the quotes.
                || sql.indexOf('#') >= 0 && endsInsideLineComment(sql, true);
    }

    /**
     * Whether {@code sql} holds a {@code --} that MySQL does not read as a comment start: one followed by a character
     * above the space other than DEL (the rule {@code skipSqlQuotedOrComment} applies under MySQL comment rules).
     */
    private static boolean hasDashesNotStartingMySqlComment(final String sql) {
        for (int i = sql.indexOf("--"), len = sql.length(); i >= 0; i = sql.indexOf("--", i + 1)) {
            if (i + 2 < len && sql.charAt(i + 2) > ' ' && sql.charAt(i + 2) != 0x7F) {
                return true;
            }
        }

        return false;
    }

    /**
     * Appends the SELECT operation and modifier to the SQL string builder before the FROM clause.
     * Parses the table name to extract a top-level table alias if present, ignoring whitespace and
     * {@code AS} text inside quoted regions, comments, and nested parentheses. Also validates that
     * the operation is a QUERY and that column names have been set.
     *
     * @param tableName the table name, optionally including an alias (e.g., "users u"; must not be {@code null})
     * @throws IllegalStateException if this builder is closed, if the current operation is not {@code QUERY}, no columns have been set by
     *                               {@code select()}, or {@code from(...)} was already called for this query segment
     * @throws IllegalArgumentException if {@code tableName} is {@code null}
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected void appendOperationBeforeFrom(final String tableName) {
        checkCanAppendFrom();
        N.checkArgNotNull(tableName, cs.tableName);

        final String trimmedTableName = stripControlAndSpacePadding(tableName);
        // The FROM text is emitted verbatim, and MySQL, PostgreSQL and SQLite read the no-break spaces U+00A0, U+2007 and
        // U+202F as identifier characters: "account" + U+00A0 + "a" is one table name there. An alias token touched by such a
        // character would qualify columns with an alias the emitted FROM never defines, so none is inferred then (the
        // documented fail-safe: columns stay unqualified). A no-break space elsewhere -- inside a quoted name or a comment,
        // or at the end of the table name ("acct" + U+00A0 + " AS a") -- leaves the alias defined and keeps it. Explicit-alias entry points
        // (from(Class, alias), join(Class, alias), a derived-table alias) strip such padding before rendering instead.
        TopLevelAlias tableAlias = findTopLevelAlias(trimmedTableName, false);

        if (tableAlias != null && isNoBreakSpaceAtAliasBoundary(tableName, trimmedTableName, tableAlias)) {
            tableAlias = null;
        }

        if (tableAlias != null) {
            _tableName = stripControlAndSpacePadding(trimmedTableName.substring(0, tableAlias.expressionEnd()));
            _tableAlias = stripControlAndSpacePadding(trimmedTableName.substring(tableAlias.aliasStart(), tableAlias.aliasEnd()));
        } else {
            _tableName = trimmedTableName;
        }

        if (_entityClass != null && Strings.isNotEmpty(_tableAlias)) {
            addPropColumnMapForAlias(_entityClass, _tableAlias);
        }

        if (!_sb.isEmpty() && _sb.charAt(_sb.length() - 1) != ' ') {
            _sb.append(_SPACE);
        }

        _sb.append(_SELECT);
        _selectKeywordEndIdx = _sb.length();
        _sb.append(_SPACE);

        if (Strings.isNotEmpty(_selectModifier)) {
            // Emitted verbatim -- see selectModifier(String) for why appendStringExpr must not be used here;
            // appendSqlFragment terminates a trailing line comment before the select list is appended.
            appendSqlFragment(_selectModifier);

            _sb.append(_SPACE);
        }
    }

    /**
     * Validates the structural preconditions shared by all {@code from(...)} overloads.
     *
     * @throws IllegalStateException if this builder is closed, is not a SELECT, has no staged projection,
     *         or already has a FROM clause in its current segment
     */
    private void checkCanAppendFrom() {
        assertNotClosed();

        if (_op != OperationType.QUERY) {
            throw new IllegalStateException("Invalid operation for from(): " + _op + ". Expected QUERY");
        }

        // Guard against a second from() in the same query segment, which would silently emit a second
        // "SELECT ... FROM ..." fragment. Set operations (union/intersect/...) reset this flag when they
        // start a new segment, so multi-segment queries are unaffected.
        if (_hasFromBeenSet) {
            throw new IllegalStateException("from() has already been called for the current query segment");
        }

        if (N.isEmpty(_propOrColumnNames) && N.isEmpty(_propOrColumnNameAliases) && N.isEmpty(_multiSelects)) {
            throw new IllegalStateException("Column names must be set by select() before calling from()");
        }
    }

    /**
     * Registers a property-to-column-name mapping for a table alias.
     * This allows column names to be resolved correctly when a table alias is used in the query.
     *
     * <p>Only the alias-scoped mapping is registered: the joined entity never supplies this builder's primary
     * mapping, so an unqualified property name in a later clause keeps resolving against the FROM table (and,
     * for a plain-string FROM, is converted by the naming policy alone rather than qualified with the FROM table's alias).</p>
     *
     * @param entityClass the entity class whose property-column mapping to register; if it is not an entity bean class,
     *        this builder's current primary mapping is registered for {@code alias} instead
     * @param alias the table alias to associate with the mapping
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected void addPropColumnMapForAlias(final Class<?> entityClass, final String alias) {
        if (_aliasPropColumnNameMap == null) {
            _aliasPropColumnNameMap = new HashMap<>();
        }

        // Only the alias-scoped mapping is registered here. Adopting the joined entity's mapping as the
        // builder's PRIMARY mapping (when the FROM table was a plain string) resolved unqualified property
        // names in later clauses through the joined entity and prefixed them with the primary table's alias.
        putWithMutationUndo(_aliasPropColumnNameMap, alias,
                Beans.isBeanClass(entityClass) ? propToColumnInfoMap(entityClass, _namingPolicy) : _propColumnNameMap);
    }

    /**
     * Finds an alias boundary at SQL nesting depth zero. Quoted strings/identifiers, line, hash and
     * block comments, and parenthesized regions are skipped, so their whitespace, parentheses and
     * {@code AS} text cannot be mistaken for the outer alias boundary. Table aliases must be final
     * non-comment tokens and must not follow a qualification dot; this prevents fragments such as
     * {@code unnest (items)} and {@code schema . table} from being misclassified, while excluding
     * trailing comments from the alias span. For a SELECT expression, the first explicit top-level
     * {@code AS} boundary is retained because one {@code select(String)} argument may contain a complete
     * comma-separated expression list whose suffix must be rendered and validated intact.
     *
     * <p>The fragment is read with this builder's dialect rules (see {@link #lexicalReadings(String, boolean, boolean)}):
     * backslash string escapes only for the MySQL family (in {@code '...'} and {@code "..."} string literals) and
     * {@code E'...'} strings, MySQL comment rules,
     * this dialect's bracket convention, and {@code ##} as one operator token outside MySQL. Without a
     * configured dialect, identifier-glued, chained and unqualified marker-led subscripts follow the
     * tokenizer's rules. Other brackets quote identifiers. When the
     * dialect-agnostic default reads the text in more than one way, a reading that leaves a quoted literal
     * unterminated cannot describe the fragment and is discarded; if the remaining readings still disagree, no
     * alias is inferred (fail closed). Where a reading with dollar-quoted strings as quoted text applies (see
     * {@link #lexicalReadings(String, boolean, boolean)}) and is complete, the readings that do so decide alone, so an
     * {@code as} inside {@code $$ as of $$} is never the alias keyword. In a table fragment the default also considers a {@code ##} that opens a
     * MySQL hash comment; a SELECT expression always reads it as an operator, as the comment guard
     * {@link #containsSqlCommentToken(String)} does.</p>
     *
     * @param sqlFragment the table or select-expression fragment to scan
     * @param explicitAsRequired whether only an explicit top-level {@code AS} is accepted; if
     *        {@code false}, the last top-level trivia boundary is accepted as an implicit table-alias separator
     * @return the expression end and alias token span, or {@code null} when no qualifying alias is present. For an
     *         explicit alias, the expression end excludes the whitespace (including Unicode whitespace) before {@code AS}
     */
    private TopLevelAlias findTopLevelAlias(final String sqlFragment, final boolean explicitAsRequired) {
        if (isPlainNameOrQualifiedName(sqlFragment)) {
            // No whitespace, quote, comment opener or parenthesis, and every "as" sits inside an identifier or qualified
            // name (no keyword boundary on either side): no reading can find an alias. This is the common "account" / "id".
            return null;
        }

        final FragmentScan context = scanContext(sqlFragment);
        final LexicalReading[] readings = withTargetLineEnds(lexicalReadings(sqlFragment, false, !explicitAsRequired), sqlFragment);

        if (readings.length == 1) {
            return scanTopLevelAlias(sqlFragment, explicitAsRequired, readings[0], context).alias();
        }

        final TopLevelAliasScan[] scans = new TopLevelAliasScan[readings.length];
        boolean allAgree = true;

        for (int r = 0; r < readings.length; r++) {
            scans[r] = scanTopLevelAlias(sqlFragment, explicitAsRequired, readings[r], context);
            allAgree = allAgree && N.equals(scans[r].alias(), scans[0].alias());
        }

        if (allAgree) {
            return scans[0].alias();
        }

        // The readings disagree. One that leaves a literal unterminated (e.g. the backslash reading of
        // "'C:\' || ' AS x' AS y") cannot describe the fragment; the remaining readings must agree, or no alias is inferred.
        // Dollar-quote readings exist only for a target that may read dollar-quoted strings, and there a complete one
        // decides: the others take the "as" in "a || $$ as of $$ AS label" for the alias keyword. Inferring no alias would
        // render the whole item and add an automatic alias after its own "AS label".
        boolean dollarReadingComplete = false;

        for (int r = 0; r < readings.length; r++) {
            dollarReadingComplete = dollarReadingComplete || readings[r].dollarQuotes() && scans[r].complete();
        }

        TopLevelAliasScan agreed = null;

        for (int r = 0; r < readings.length; r++) {
            final TopLevelAliasScan scan = scans[r];

            if (scan.complete() && (!dollarReadingComplete || readings[r].dollarQuotes())) {
                if (agreed == null) {
                    agreed = scan;
                } else if (!N.equals(agreed.alias(), scan.alias())) {
                    return null;
                }
            }
        }

        return agreed == null ? null : agreed.alias();
    }

    /**
     * Whether every character of {@code sqlFragment} is an ASCII letter, digit, {@code '_'} or {@code '.'}, or a
     * non-whitespace character at or above {@code U+0080}: characters that are all identifier characters or dots for
     * {@link #isAliasKeywordBoundary(String, int)} and open no quoted region or comment.
     */
    private static boolean isPlainNameOrQualifiedName(final String sqlFragment) {
        for (int i = 0, len = sqlFragment.length(); i < len; i++) {
            final char ch = sqlFragment.charAt(i);

            if (!((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '_' || ch == '.'
                    || (ch >= 0x80 && !isWhitespaceOrSpaceChar(ch)))) {
                return false;
            }
        }

        return true;
    }

    /** Only the default dialect must distinguish array subscripts from bracket-quoted names. */
    private ProjectionBrackets projectionBrackets(final String sql) {
        return _dialectFamily == DialectFamily.DEFAULT && sql.indexOf('[') >= 0 ? new ProjectionBrackets() : null;
    }

    /**
     * Tracks the tokenizer's bracket rules in a single pass. Callers skip whitespace and comments,
     * and present only the opener of a quoted region. A subscript chain must start at an identifier.
     * A qualification dot still names a column across trivia, as in {@code t. [:id]}.
     */
    private static final class ProjectionBrackets {
        private int depth;
        private boolean chainOpen;
        private boolean followsIdentifierPrefix;

        /** Returns whether this token belongs to a subscript, including its opening and closing brackets. */
        boolean accept(final String text, final int index) {
            final char ch = text.charAt(index);
            if (depth > 0) {
                if (ch == '[') {
                    depth++;
                } else if (ch == ']') {
                    depth--;
                }
                return true;
            }

            chainOpen = ch == '[' && (chainOpen || SqlParser.isGluedSubscript(text, index));
            if (chainOpen || ch == '[' && !followsIdentifierPrefix && SqlParser.isMarkerLedSubscript(text, index)) {
                depth = 1;
                followsIdentifierPrefix = false;
                return true;
            }

            followsIdentifierPrefix = SqlParser.isBracketIdentifierPrefix(ch);
            return false;
        }
    }

    /** Scans {@code sqlFragment} for its alias under one lexical reading (see {@link #findTopLevelAlias(String, boolean)}). */
    private TopLevelAliasScan scanTopLevelAlias(final String sqlFragment, final boolean explicitAsRequired, final LexicalReading reading,
            final FragmentScan scan) {
        final int len = sqlFragment.length();
        final ProjectionBrackets brackets = projectionBrackets(sqlFragment);
        int depth = 0;
        int pendingImplicitExpressionEnd = -1;
        int implicitExpressionEnd = -1;
        int implicitAliasStart = -1;
        TopLevelAlias explicitAlias = null;
        boolean explicitAliasKeywordSeen = false;
        boolean complete = true;

        for (int i = 0; i < len; i++) {
            final char ch = sqlFragment.charAt(i);
            final boolean topLevel = depth == 0 && (brackets == null || brackets.depth == 0);

            if (isWhitespaceOrSpaceChar(ch)) {
                if (!explicitAsRequired && topLevel && pendingImplicitExpressionEnd < 0) {
                    pendingImplicitExpressionEnd = i;
                }

                continue;
            }

            // A dollar-quoted string is quoted text under a dollar-quote reading; 0 where none opens.
            final int dollarQuoteEnd = ch == '$' && reading.dollarQuotes() ? SqlParser.dollarQuoteEnd(sqlFragment, i, _h2) : 0;
            final boolean quoteStart = dollarQuoteEnd != 0 || isScannedQuoteStart(ch);

            if (!quoteStart) {
                final int commentEnd = skipScannedQuotedOrComment(sqlFragment, i, reading, scan);

                if (commentEnd != i) {
                    if (!explicitAsRequired && topLevel && pendingImplicitExpressionEnd < 0) {
                        pendingImplicitExpressionEnd = i;
                    }

                    i = commentEnd - 1;
                    continue;
                }
            }

            final boolean subscript = brackets != null && brackets.accept(sqlFragment, i);
            if (topLevel && pendingImplicitExpressionEnd >= 0) {
                if (pendingImplicitExpressionEnd > 0 && !subscript) {
                    // Only the final implicit candidate can survive; SELECT scans never need one.
                    implicitExpressionEnd = pendingImplicitExpressionEnd;
                    implicitAliasStart = i;
                }

                pendingImplicitExpressionEnd = -1;
            }

            if (quoteStart && !(subscript && ch == '[')) {
                final int quoteEnd = dollarQuoteEnd != 0 ? dollarQuoteEnd
                        : expressionQuoteEnd(sqlFragment, i, reading.backslashEscapes(), reading.doubleQuotedBackslashEscapes(), scan.quotes());

                if (quoteEnd < 0) {
                    complete = false; // the rest of the fragment is inside an unterminated literal under this reading
                    break;
                }

                i = quoteEnd - 1;
                continue;
            } else if (isHashPairToken(sqlFragment, i, reading)) {
                i++;
                continue;
            } else if (subscript) {
                continue;
            } else if (ch == '(') {
                depth++;
                continue;
            } else if (ch == ')') {
                if (depth > 0) {
                    depth--;
                }

                continue;
            }

            if (depth != 0) {
                continue;
            }

            if (QueryUtil.startsWithAs(sqlFragment, i) && isAliasKeywordBoundary(sqlFragment, i - 1) && isAliasKeywordBoundary(sqlFragment, i + 2)) {
                if (i > 0) {
                    explicitAliasKeywordSeen = true;

                    final int aliasStart = skipAliasTrivia(sqlFragment, i + 2, reading, scan);

                    // Preserve a terminal AS for select-item validation. Treating it as
                    // part of the expression would also put it in a derived INSERT target.
                    if ((explicitAlias == null || !explicitAsRequired) && aliasStart >= 0 && (aliasStart < len || explicitAsRequired)) {
                        // SELECT accepts a complete comma-separated expression string, so it preserves the
                        // first boundary. A table fragment keeps the last boundary because an earlier AS may
                        // belong to temporal-table AS OF syntax rather than to its optional final alias.
                        // The expression end excludes the separating whitespace: callers strip it with
                        // String.trim(), which keeps Unicode whitespace such as U+3000 and broke the property lookup.
                        int expressionEnd = i;

                        while (expressionEnd > 0 && isWhitespaceOrSpaceChar(sqlFragment.charAt(expressionEnd - 1))) {
                            expressionEnd--;
                        }

                        explicitAlias = new TopLevelAlias(expressionEnd, aliasStart, findAliasTokenEnd(sqlFragment, aliasStart, reading, scan.quotes()));
                    }
                }

                i++;
            }
        }

        final TopLevelAlias alias;

        if (explicitAsRequired || isValidTopLevelAlias(sqlFragment, explicitAlias, reading, scan)) {
            alias = explicitAlias;
        } else if (explicitAliasKeywordSeen) {
            alias = null;
        } else {
            final TopLevelAlias implicitAlias = implicitAliasStart < 0 ? null
                    : new TopLevelAlias(implicitExpressionEnd, implicitAliasStart, findAliasTokenEnd(sqlFragment, implicitAliasStart, reading, scan.quotes()));
            alias = isValidTopLevelAlias(sqlFragment, implicitAlias, reading, scan) ? implicitAlias : null;
        }

        return new TopLevelAliasScan(alias, complete);
    }

    /**
     * Whether {@code word} is a keyword reserved as a table alias in MySQL, PostgreSQL, SQL Server and Oracle alike (and in
     * the SQL standard), so it can never be an unquoted table alias.
     */
    private static boolean isReservedNonAliasWord(final String word) {
        return switch (word.length()) {
            case 2 -> "IN".equalsIgnoreCase(word) || "IS".equalsIgnoreCase(word) || "ON".equalsIgnoreCase(word) || "OR".equalsIgnoreCase(word);
            case 3 -> "AND".equalsIgnoreCase(word) || "FOR".equalsIgnoreCase(word) || "NOT".equalsIgnoreCase(word);
            case 4 -> "FROM".equalsIgnoreCase(word) || "WITH".equalsIgnoreCase(word);
            case 5 -> "GROUP".equalsIgnoreCase(word) || "ORDER".equalsIgnoreCase(word) || "UNION".equalsIgnoreCase(word) || "WHERE".equalsIgnoreCase(word);
            case 6 -> "HAVING".equalsIgnoreCase(word) || "SELECT".equalsIgnoreCase(word);
            default -> false;
        };
    }

    /** Reports whether {@code ch} opens a quoted string or identifier for this builder's alias scanner. */
    private boolean isScannedQuoteStart(final char ch) {
        return ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK || (ch == '[' && _bracketQuotedIdentifiers);
    }

    /**
     * Returns the end index (exclusive) of the alias token starting at {@code aliasStart}, honoring quoted
     * and (where this dialect has them) bracket-quoted aliases, or {@code -1} when no valid alias token starts there.
     * An empty or unterminated quoted alias has no valid token.
     */
    private int findAliasTokenEnd(final String sqlFragment, final int aliasStart, final LexicalReading reading, final SqlParser.QuoteScanMemo quotes) {
        final int len = sqlFragment.length();

        if (aliasStart < 0 || aliasStart >= len) {
            return -1;
        }

        final char first = sqlFragment.charAt(aliasStart);

        if (isScannedQuoteStart(first)) {
            final int end = expressionQuoteEnd(sqlFragment, aliasStart, reading.backslashEscapes(), reading.doubleQuotedBackslashEscapes(), quotes);
            return end <= aliasStart + 2 ? -1 : end;
        }

        return QueryUtil.unquotedAliasEnd(sqlFragment, aliasStart);
    }

    /**
     * Reports whether {@code alias} spans the final token of {@code sqlFragment} (only trivia may follow it), is not a
     * reserved word that no dialect accepts as an unquoted alias, and its expression does not end with a qualification
     * dot.
     */
    private boolean isValidTopLevelAlias(final String sqlFragment, final TopLevelAlias alias, final LexicalReading reading, final FragmentScan scan) {
        if (alias == null || alias.aliasEnd() <= alias.aliasStart() || skipAliasTrivia(sqlFragment, alias.aliasEnd(), reading, scan) != sqlFragment.length()) {
            return false;
        }

        // A fragment that ends on such a word was cut in the middle of a clause (for example before the JOIN of an index
        // hint, "t a USE INDEX FOR"): inferring no alias leaves the columns unqualified, the documented fail-safe, instead
        // of qualifying every column with "FOR.".
        if (isReservedNonAliasWord(sqlFragment.substring(alias.aliasStart(), alias.aliasEnd()))) {
            return false;
        }

        int expressionEnd = alias.expressionEnd() - 1;

        while (expressionEnd >= 0 && isWhitespaceOrSpaceChar(sqlFragment.charAt(expressionEnd))) {
            expressionEnd--;
        }

        return expressionEnd >= 0 && sqlFragment.charAt(expressionEnd) != SK._PERIOD;
    }

    private int aliasBlockCommentClose(final String text, final int start) {
        return _dialectFamily == DialectFamily.DEFAULT || supportsNestedComments(_dialectFamily, _sqlite) ? QueryUtil.nestedBlockCommentEnd(text, start + 2)
                : text.indexOf("*/", start + 2);
    }

    /**
     * Dialect-aware {@link #skipAliasTrivia(String, int, FailedJoinModifierLookahead)}: skips whitespace and the comments this builder's dialect
     * recognizes under {@code reading}, returning {@code -1} for an unterminated block comment. The default
     * dialect also checks a reading where a {@code ##} pair begins a MySQL comment.
     */
    private int skipAliasTrivia(final String sqlFragment, int index, final LexicalReading reading, final FragmentScan scan) {
        final int len = sqlFragment.length();

        while (index < len) {
            final char ch = sqlFragment.charAt(index);

            if (isWhitespaceOrSpaceChar(ch)) {
                index++;
                continue;
            }

            if (ch == '-' || ch == '#' || ch == '/') {
                if (ch == '/' && sqlFragment.startsWith("/*", index)) {
                    final int close = aliasBlockCommentClose(sqlFragment, index);
                    if (close < 0) {
                        return -1;
                    }
                    index = close + 2;
                    continue;
                }

                final int commentEnd = skipScannedQuotedOrComment(sqlFragment, index, reading, scan);

                if (commentEnd != index) {
                    index = commentEnd;
                    continue;
                }
            }

            break;
        }

        return index;
    }

    /**
     * Skips whitespace and SQL comments for the JOIN-modifier lookahead, returning {@code -1} for an unterminated block
     * comment. It also returns {@code -1} at a comment boundary that an earlier lookahead of the same scan already
     * passed (recorded in {@code visited}, see {@link FailedJoinModifierLookahead}): the skip, and the lookahead after it,
     * continue from there exactly as that lookahead did, and it failed.
     *
     * @param sqlFragment the FROM body
     * @param index the offset to skip from, already recorded in {@code visited} by the caller
     * @param visited the offsets visited by the lookaheads of the current scan
     */
    private int skipAliasTrivia(final String sqlFragment, int index, final FailedJoinModifierLookahead visited) {
        final int len = sqlFragment.length();
        int lastRecorded = index;

        while (index < len) {
            final char ch = sqlFragment.charAt(index);

            if (isWhitespaceOrSpaceChar(ch)) {
                index++;
                continue;
            }

            final boolean dashComment = ch == '-' && index < len - 1 && sqlFragment.charAt(index + 1) == '-';
            final boolean hashComment = !dashComment && ch == '#' && isAliasScannerHashCommentStart(sqlFragment, index);
            final boolean blockComment = !dashComment && !hashComment && ch == '/' && index < len - 1 && sqlFragment.charAt(index + 1) == '*';
            final boolean h2LineComment = _h2 && !dashComment && !hashComment && !blockComment && ch == '/' && index < len - 1
                    && sqlFragment.charAt(index + 1) == '/';

            if (!dashComment && !hashComment && !blockComment && !h2LineComment) {
                break;
            }

            if (index != lastRecorded && !visited.add(index)) {
                return -1;
            }

            if (blockComment) {
                final int commentEnd = aliasBlockCommentClose(sqlFragment, index);

                if (commentEnd < 0) {
                    return -1;
                }

                index = commentEnd + 2;
            } else {
                // A hash comment's text starts right after the '#'; "--" and H2 "//" start after two characters.
                index = visited.lineCommentEnd(sqlFragment, index, dashComment || h2LineComment ? index + 2 : index + 1);
            }

            if (!visited.add(index)) {
                return -1;
            }

            lastRecorded = index;
        }

        return index;
    }

    /**
     * Reports whether {@code index} is at a keyword boundary: out of range, or not inside an identifier
     * or qualified name (the character is neither an alias-identifier character nor a dot).
     */
    private static boolean isAliasKeywordBoundary(final String sqlFragment, final int index) {
        if (index < 0 || index >= sqlFragment.length()) {
            return true;
        }

        final char ch = sqlFragment.charAt(index);
        return ch != '.' && !isAliasIdentifierChar(ch);
    }

    /**
     * Reports whether the {@code '#'} at {@code index} starts a MySQL hash comment rather than being a data
     * token (a <code>#{...}</code> marker, a {@code #>}/{@code ##}/{@code #-} operator, the second character
     * of a {@code ?#} operator, or part of a SQL Server temporary-table identifier: a {@code #name} only at the start of
     * the fragment or after a qualifying dot, a {@code ##name} anywhere that it does not continue a preceding name).
     */
    private static boolean isAliasScannerHashCommentStart(final String sqlFragment, final int index) {
        if (index < sqlFragment.length() - 1) {
            final char next = sqlFragment.charAt(index + 1);

            if (next == '{' || next == '>' || next == '-' || next == '#' || (index > 0 && sqlFragment.charAt(index - 1) == '?')) {
                return false;
            }

            // The second '#' in a SQL Server global temporary-table identifier (##name) is part
            // of the identifier, not the start of a MySQL hash comment. The first '#' is already
            // excluded by the next == '#' branch above; explicitly excluding the second keeps the
            // alias scanner running so a trailing alias in "##stage s" is still discovered.
            if (index > 0 && sqlFragment.charAt(index - 1) == '#' && (index == 1 || !isAliasIdentifierChar(sqlFragment.charAt(index - 2)))
                    && (next == '_' || next == '$' || Character.isLetterOrDigit(next))) {
                return false;
            }

            if ((index == 0 || sqlFragment.charAt(index - 1) == '.') && (next == '_' || next == '$' || Character.isLetterOrDigit(next))) {
                return false;
            }
        }

        return true;
    }

    /**
     * Compact scan result shared by FROM-table and SELECT-expression alias parsing.
     *
     * @param expressionEnd the end index (exclusive) of the expression preceding the alias
     * @param aliasStart the start index of the alias token
     * @param aliasEnd the end index (exclusive) of the alias token
     */
    private record TopLevelAlias(int expressionEnd, int aliasStart, int aliasEnd) {
    }

    /**
     * Result of one alias scan under a single lexical reading.
     *
     * @param alias the alias found under the reading, or {@code null}
     * @param complete {@code false} when the reading leaves a quoted literal or identifier unterminated, so it cannot describe the fragment
     */
    private record TopLevelAliasScan(TopLevelAlias alias, boolean complete) {
    }

    /**
     * Adds a JOIN clause to the SQL statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users u")
     *                 .join("orders o ON u.id = o.user_id")
     *                 .build().query();
     * // Output: SELECT * FROM users u JOIN orders o ON u.id = o.user_id
     * }</pre>
     *
     * @param joinExpr the full join expression, including the {@code ON} clause if present, e.g. {@code "orders o ON u.id = o.user_id"} (must not be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, consists only of control or space characters,
     *         contains an unterminated block comment, or holds nothing but comments (such as {@code "-- c"})
     */
    public This join(final String joinExpr) {
        return appendJoinExpr(_SPACE_JOIN_SPACE, joinExpr, true);
    }

    /**
     * Shared implementation for the string {@code *Join(String)} overloads: validates the join
     * expression, appends the join keyword and the expression verbatim, and records whether a
     * follow-up {@code on(...)}/{@code using(...)} connector is still allowed.
     *
     * @param joinKeyword the leading join keyword token (e.g. {@link #_SPACE_LEFT_JOIN_SPACE})
     * @param joinExpr the full join expression, including the {@code ON} clause if present
     * @param joinConditionAllowed whether this join type accepts an {@code ON}/{@code USING} connector
     *        at all ({@code false} for {@code CROSS JOIN} and {@code NATURAL JOIN})
     * @return this builder instance for method chaining
     * @throws IllegalStateException if this builder is closed, has no current SELECT with a FROM clause, has an
     *         unfinished qualified JOIN, or has already emitted a later clause or complete set-operation operand
     * @throws IllegalArgumentException if {@code joinExpr} is null or blank, consists only of control or space characters,
     *         contains an unterminated block comment, holds nothing but comments, or
     *         contains a top-level ON/USING connector when {@code joinConditionAllowed} is false
     */
    private This appendJoinExpr(final char[] joinKeyword, final String joinExpr, final boolean joinConditionAllowed) {
        checkCanAppendJoin();
        checkTableNameNotBlank(joinExpr, "joinExpr");

        if (!joinConditionAllowed && containsTopLevelJoinCondition(joinExpr)) {
            throw new IllegalArgumentException("CROSS JOIN and NATURAL JOIN expressions must not contain a top-level ON or USING connector");
        }

        // Same rejection as Join's entity validation: an open "/*" would comment out the ON/USING connector and every
        // clause appended after the join (only trailing line comments are terminated by appendSqlFragment).
        if (QueryUtil.hasUnterminatedBlockComment(joinExpr)) {
            throw new IllegalArgumentException("joinExpr must not contain an unterminated block comment: " + joinExpr);
        }

        checkTableReferenceToken(joinExpr, "joinExpr");

        _sb.append(joinKeyword);

        appendSqlFragment(joinExpr);
        _joinConditionAllowed = joinConditionAllowed && !suppliesTopLevelJoinCondition(joinExpr);
        // Connectors that complete the JOIN under some line-end reading but not under the target server's sit behind a
        // lone-'\r' comment.
        _joinConnectorHiddenByLoneCarriageReturn = _joinConditionAllowed && hasLoneCarriageReturn(joinExpr) && completesQualifiedJoinUnderAnyLineEnd(joinExpr);

        return self();
    }

    /**
     * Rejects a table reference or alias consisting entirely of comments, using the same rules for
     * SELECT, JOIN and mutation targets. Callers validate blank input and unclosed block comments separately.
     */
    private void checkTableReferenceToken(final String fragment, final String argName) {
        if (!hasTableReferenceToken(fragment, sqlDialect)) {
            throw new IllegalArgumentException(argName + " must contain more than comments: " + fragment);
        }
    }

    /** Check the required alias before consuming the child. An optional column list follows the identifier. */
    private boolean hasDerivedTableAlias(final String fragment) {
        final FragmentScan scan = scanContext(fragment);
        for (LexicalReading reading : withFailClosedVariants(lexicalReadings(fragment, false, true), fragment)) {
            if (!hasDerivedTableAlias(fragment, reading, scan)) {
                return false;
            }
        }
        return true;
    }

    private boolean hasDerivedTableAlias(final String fragment, final LexicalReading reading, final FragmentScan scan) {
        final boolean mysql = _dialectFamily == DialectFamily.MYSQL;
        int start = skipAliasTrivia(fragment, 0, reading, scan);
        if (QueryUtil.isAliasKeyword(fragment, start, mysql)) {
            start = skipAliasTrivia(fragment, start + 2, reading, scan);
        }
        // A leading ## is allowed in a table position, but as an alias it could disappear on MySQL.
        if (start < 0 || _dialectFamily == DialectFamily.DEFAULT && !reading.hashPairTokens() && fragment.startsWith("##", start)) {
            return false;
        }
        final int end = findAliasTokenEnd(fragment, start, reading, scan.quotes());
        return end > start && !QueryUtil.isAliasKeyword(fragment, start, mysql)
                && !QueryUtil.isAliasKeyword(fragment, skipAliasTrivia(fragment, end, reading, scan), mysql);
    }

    /** Only leading trivia needs scanning. A quoted identifier is already a token, even if it contains comments. */
    static boolean hasTableReferenceToken(final String fragment, final SqlDialect dialect) {
        IntPredicate hashIdentifiers = null;
        ProductTraits traits = null;
        for (int i = 0, len = fragment.length(); i < len;) {
            final char ch = fragment.charAt(i);
            if (QueryUtil.isControlOrSpaceChar(ch)) {
                i++;
                continue;
            }
            if (!isScannedCommentStart(ch)) {
                return true;
            }

            if (traits == null) {
                traits = ProductTraits.of(dialect.productInfo());
            }
            final boolean mysql = traits.family == DialectFamily.MYSQL;
            if (ch == '/' && fragment.startsWith("/*", i) && (traits.family == DialectFamily.DEFAULT || supportsNestedComments(traits.family, traits.sqlite))) {
                i = afterNestedBlockComment(fragment, i);
                continue;
            }
            if (ch == '#' && hashIdentifiers == null) {
                hashIdentifiers = scanContext(fragment, traits.family == DialectFamily.SQL_SERVER, mysql,
                        dialect.tokenizerConfig() == null ? SqlParser.defaultTokenizerConfig() : dialect.tokenizerConfig(), null).hashIdentifiers();
            }
            final int next = skipSqlQuotedOrComment(fragment, i, ch == '#' && hashIdentifiers.test(i), mysql, mysql, false, traits.h2);
            if (next == i) {
                return true; // e.g. a SQL Server #temp table
            }
            i = mysql || traits.sqlite || traits.family == DialectFamily.DEFAULT ? extendLineCommentPastLoneCarriageReturn(fragment, i, next) : next;
        }

        return false;
    }

    /**
     * Checks the two separately supplied parts of a dialect-neutral table reference. A line feed
     * inserted to terminate a comment must not turn the alias into the table or finish a qualifier.
     * A single fragment may still use database-specific names and syntax.
     */
    static void checkCompleteTablePart(final String text, final boolean alias) {
        if (isPlainNameOrQualifiedName(text) && !text.endsWith(".") && !QueryUtil.isAliasKeyword(text, 0, true) && !(alias && text.startsWith("."))) {
            return;
        }

        boolean complete = false;
        boolean sawAliasAs = false;
        for (int i = 0; i < text.length();) {
            final char ch = text.charAt(i);
            if (QueryUtil.isControlOrSpaceChar(ch)) {
                i++;
                continue;
            }

            // In a raw fragment, #name may start a MySQL comment and // may start an H2 comment.
            if (ch == '#' && !isMyBatisBindingMarker(text, i)) {
                final int lf = text.indexOf('\n', i + 1);
                if (lf < 0) {
                    break;
                }
                i = lf + 1;
                continue;
            }

            // An AS at the end of the table must not borrow the separately supplied alias.
            // For the alias itself, only one leading AS can precede the identifier.
            if (QueryUtil.isAliasKeyword(text, i, true) && isAliasKeywordBoundary(text, i - 1)) {
                if (alias && (complete || sawAliasAs)) {
                    throw new IllegalArgumentException("Table alias accepts only one leading AS: " + text);
                }
                sawAliasAs = true;
                complete = false;
                i += 2;
                continue;
            }
            // H2 skips nested comments as a unit, and SQLite keeps a -- comment open past
            // a lone CR. Text hidden by either reading cannot supply the missing table or alias.
            if (ch == '/' && text.startsWith("/*", i)) {
                i = afterNestedBlockComment(text, i);
                continue;
            }

            final int next = skipSqlQuotedOrComment(text, i, false, false, false, true, true);
            if (next != i && isScannedCommentStart(ch)) {
                i = ch == '-' ? extendLineCommentPastLoneCarriageReturn(text, i, next) : next;
                continue;
            }

            // Walk unquoted names one character at a time so a glued #comment still starts a comment.
            if (alias && !complete && !isAliasIdentifierChar(ch) && QueryUtil.aliasIdentifierEnd(text, i) < 0) {
                throw new IllegalArgumentException("Table alias requires an identifier: " + text);
            }
            complete = ch != '.';
            i = next == i ? i + 1 : next;
        }

        if (!complete) {
            final String argName = alias ? "alias" : "table";
            throw new IllegalArgumentException(argName + " must be a complete table reference or alias before trailing comments: " + text);
        }
    }

    /**
     * Adds a JOIN clause using an entity class.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from(User.class)
     *                 .join(Order.class)
     *                 .on("users.id = orders.user_id")
     *                 .build().query();
     * // Output: SELECT * FROM users JOIN orders ON users.id = orders.user_id
     * // (assumes @Table(name = "users") / @Table(name = "orders") with no alias; a declared @Table alias is appended; otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table
     *         name is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if its {@code @Table} alias contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This join(final Class<?> entityClass) {
        checkCanAppendJoin();
        return join(entityClass, QueryUtil.tableAliasDeclaration(entityClass));
    }

    /**
     * Shared implementation for the entity-class {@code *Join(Class, alias)} overloads: registers the
     * alias-to-column mapping (when an alias is given), appends the join keyword, then appends the
     * table name (optionally followed by the alias). Mapping keys use the actual alias token,
     * excluding surrounding whitespace and an optional {@code AS} keyword.
     *
     * @param joinKeyword the leading join keyword token (e.g. {@link #_SPACE_LEFT_JOIN_SPACE})
     * @param entityClass the entity class to join
     * @param alias the table alias; may be {@code null}, empty, or blank (all meaning no alias)
     * @return this builder instance for method chaining
     * @throws IllegalStateException if this builder is closed, has no current SELECT with a FROM clause, has an
     *         unfinished qualified JOIN, or has already emitted a later clause or complete set-operation operand
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its
     *         table name is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (see
     *         {@link #checkEntityTableNameDoesNotEndInLineComment(String)}), or if {@code alias} contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL
     *         comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    private This appendJoin(final char[] joinKeyword, final Class<?> entityClass, final String alias) {
        checkCanAppendJoin();
        N.checkArgNotNull(entityClass, cs.entityClass);
        checkEntityTableAlias(entityClass, alias);

        // Resolve the table name (which rejects a non-bean class) before any builder state is changed.
        final String tableName = getTableName(entityClass, _namingPolicy);
        checkEntityMappedTableName(tableName);

        // As in from(Class, String), a blank or space-only alias (including Unicode no-break spaces) is no alias
        // (it used to be emitted as padding: "JOIN child   ON ...").
        final boolean hasAlias = !isBlankOrSpaceOnly(alias);
        // Stripped for the same reason as in from(Class, String): the emitted alias must be the one columns are qualified with.
        final String tableReference = hasAlias ? tableName + " " + QueryUtil.normalizeTableAlias(alias) : tableName;

        if (hasAlias) {
            // Match FROM's alias extraction: SQL accepts padding and AS before the alias, but those
            // characters must not become part of the lookup key for a later alias.property reference.
            final String trimmedReference = stripControlAndSpacePadding(tableReference);
            final TopLevelAlias parsedAlias = findTopLevelAlias(trimmedReference, false);
            if (parsedAlias != null && !isNoBreakSpaceAtAliasBoundary(tableReference, trimmedReference, parsedAlias)) {
                addPropColumnMapForAlias(entityClass, trimmedReference.substring(parsedAlias.aliasStart(), parsedAlias.aliasEnd()));
            }
        }

        _sb.append(joinKeyword);
        _sb.append(tableReference);

        _joinConditionAllowed = joinKeyword != _SPACE_CROSS_JOIN_SPACE && joinKeyword != _SPACE_NATURAL_JOIN_SPACE;
        _joinConnectorHiddenByLoneCarriageReturn = false;

        return self();
    }

    /**
     * Adds a JOIN clause using an entity class with an alias.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from(User.class, "u")
     *                 .join(Order.class, "o")
     *                 .on("u.id = o.user_id")
     *                 .build().query();
     * // Output: SELECT * FROM users u JOIN orders o ON u.id = o.user_id
     * // (assumes @Table(name = "users") / @Table(name = "orders"); otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * <p>The joined entity's property mapping is registered for {@code alias} only; it never becomes this
     * builder's primary mapping. An <i>unqualified</i> property name in a later clause is therefore resolved
     * against the FROM table, and when the FROM table was given as a plain string (which carries no entity
     * mapping) such a name is only converted by the naming policy and left unqualified - ambiguous if both tables define it. Prefer
     * {@link #from(Class, String)} over {@code from("table alias")} so unqualified names resolve, or qualify
     * them explicitly ({@code "alias.propName"}).</p>
     *
     * @param entityClass the entity class to join (must not be {@code null})
     * @param alias the table alias; {@code null}, empty, or blank (including Unicode space and ASCII control characters) renders the table
     *        without an alias (the entity's {@code @Table} alias is not applied, unlike {@link #join(Class)})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table name
     *         is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if {@code alias} contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This join(final Class<?> entityClass, final String alias) {
        return appendJoin(_SPACE_JOIN_SPACE, entityClass, alias);
    }

    /**
     * Adds an INNER JOIN clause to the SQL statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users u")
     *                 .innerJoin("orders o ON u.id = o.user_id")
     *                 .build().query();
     * // Output: SELECT * FROM users u INNER JOIN orders o ON u.id = o.user_id
     * }</pre>
     *
     * @param joinExpr the full join expression, including the {@code ON} clause if present (must not be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, consists only of control or space characters,
     *         contains an unterminated block comment, or holds nothing but comments (such as {@code "-- c"})
     */
    public This innerJoin(final String joinExpr) {
        return appendJoinExpr(_SPACE_INNER_JOIN_SPACE, joinExpr, true);
    }

    /**
     * Adds an INNER JOIN clause using an entity class.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class).innerJoin(Order.class).on("users.id = orders.user_id").build().query();
     * // Output: SELECT * FROM users INNER JOIN orders ON users.id = orders.user_id
     * // (assumes @Table(name = "users") / @Table(name = "orders") with no alias; a declared @Table alias is appended; otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table
     *         name is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if its {@code @Table} alias contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This innerJoin(final Class<?> entityClass) {
        checkCanAppendJoin();
        return innerJoin(entityClass, QueryUtil.tableAliasDeclaration(entityClass));
    }

    /**
     * Adds an INNER JOIN clause using an entity class with an alias.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class, "u").innerJoin(Order.class, "o").on("u.id = o.user_id").build().query();
     * // Output: SELECT * FROM users u INNER JOIN orders o ON u.id = o.user_id
     * // (assumes @Table(name = "users") / @Table(name = "orders"); otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @param alias the table alias; {@code null}, empty, or blank (including Unicode space and ASCII control characters) renders the table
     *        without an alias (the entity's {@code @Table} alias is not applied, unlike {@link #innerJoin(Class)})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table name
     *         is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if {@code alias} contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This innerJoin(final Class<?> entityClass, final String alias) {
        return appendJoin(_SPACE_INNER_JOIN_SPACE, entityClass, alias);
    }

    /**
     * Adds a LEFT JOIN clause to the SQL statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users u")
     *                 .leftJoin("orders o ON u.id = o.user_id")
     *                 .build().query();
     * // Output: SELECT * FROM users u LEFT JOIN orders o ON u.id = o.user_id
     * }</pre>
     *
     * @param joinExpr the full join expression, including the {@code ON} clause if present (must not be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, consists only of control or space characters,
     *         contains an unterminated block comment, or holds nothing but comments (such as {@code "-- c"})
     */
    public This leftJoin(final String joinExpr) {
        return appendJoinExpr(_SPACE_LEFT_JOIN_SPACE, joinExpr, true);
    }

    /**
     * Adds a LEFT JOIN clause using an entity class.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class).leftJoin(Order.class).on("users.id = orders.user_id").build().query();
     * // Output: SELECT * FROM users LEFT JOIN orders ON users.id = orders.user_id
     * // (assumes @Table(name = "users") / @Table(name = "orders") with no alias; a declared @Table alias is appended; otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table
     *         name is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if its {@code @Table} alias contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This leftJoin(final Class<?> entityClass) {
        checkCanAppendJoin();
        return leftJoin(entityClass, QueryUtil.tableAliasDeclaration(entityClass));
    }

    /**
     * Adds a LEFT JOIN clause using an entity class with an alias.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class, "u").leftJoin(Order.class, "o").on("u.id = o.user_id").build().query();
     * // Output: SELECT * FROM users u LEFT JOIN orders o ON u.id = o.user_id
     * // (assumes @Table(name = "users") / @Table(name = "orders"); otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @param alias the table alias; {@code null}, empty, or blank (including Unicode space and ASCII control characters) renders the table
     *        without an alias (the entity's {@code @Table} alias is not applied, unlike {@link #leftJoin(Class)})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table name
     *         is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if {@code alias} contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This leftJoin(final Class<?> entityClass, final String alias) {
        return appendJoin(_SPACE_LEFT_JOIN_SPACE, entityClass, alias);
    }

    /**
     * Adds a RIGHT JOIN clause to the SQL statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users u")
     *                 .rightJoin("orders o ON u.id = o.user_id")
     *                 .build().query();
     * // Output: SELECT * FROM users u RIGHT JOIN orders o ON u.id = o.user_id
     * }</pre>
     *
     * @param joinExpr the full join expression, including the {@code ON} clause if present (must not be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, consists only of control or space characters,
     *         contains an unterminated block comment, or holds nothing but comments (such as {@code "-- c"})
     */
    public This rightJoin(final String joinExpr) {
        return appendJoinExpr(_SPACE_RIGHT_JOIN_SPACE, joinExpr, true);
    }

    /**
     * Adds a RIGHT JOIN clause using an entity class.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class).rightJoin(Order.class).on("users.id = orders.user_id").build().query();
     * // Output: SELECT * FROM users RIGHT JOIN orders ON users.id = orders.user_id
     * // (assumes @Table(name = "users") / @Table(name = "orders") with no alias; a declared @Table alias is appended; otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table
     *         name is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if its {@code @Table} alias contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This rightJoin(final Class<?> entityClass) {
        checkCanAppendJoin();
        return rightJoin(entityClass, QueryUtil.tableAliasDeclaration(entityClass));
    }

    /**
     * Adds a RIGHT JOIN clause using an entity class with an alias.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class, "u").rightJoin(Order.class, "o").on("u.id = o.user_id").build().query();
     * // Output: SELECT * FROM users u RIGHT JOIN orders o ON u.id = o.user_id
     * // (assumes @Table(name = "users") / @Table(name = "orders"); otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @param alias the table alias; {@code null}, empty, or blank (including Unicode space and ASCII control characters) renders the table
     *        without an alias (the entity's {@code @Table} alias is not applied, unlike {@link #rightJoin(Class)})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table name
     *         is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if {@code alias} contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This rightJoin(final Class<?> entityClass, final String alias) {
        return appendJoin(_SPACE_RIGHT_JOIN_SPACE, entityClass, alias);
    }

    /**
     * Adds a FULL JOIN clause to the SQL statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users u")
     *                 .fullJoin("orders o ON u.id = o.user_id")
     *                 .build().query();
     * // Output: SELECT * FROM users u FULL JOIN orders o ON u.id = o.user_id
     * }</pre>
     *
     * @param joinExpr the full join expression, including the {@code ON} clause if present (must not be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, consists only of control or space characters,
     *         contains an unterminated block comment, or holds nothing but comments (such as {@code "-- c"})
     */
    public This fullJoin(final String joinExpr) {
        return appendJoinExpr(_SPACE_FULL_JOIN_SPACE, joinExpr, true);
    }

    /**
     * Adds a FULL JOIN clause using an entity class.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class).fullJoin(Order.class).on("users.id = orders.user_id").build().query();
     * // Output: SELECT * FROM users FULL JOIN orders ON users.id = orders.user_id
     * // (assumes @Table(name = "users") / @Table(name = "orders") with no alias; a declared @Table alias is appended; otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table
     *         name is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if its {@code @Table} alias contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This fullJoin(final Class<?> entityClass) {
        checkCanAppendJoin();
        return fullJoin(entityClass, QueryUtil.tableAliasDeclaration(entityClass));
    }

    /**
     * Adds a FULL JOIN clause using an entity class with an alias.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class, "u").fullJoin(Order.class, "o").on("u.id = o.user_id").build().query();
     * // Output: SELECT * FROM users u FULL JOIN orders o ON u.id = o.user_id
     * // (assumes @Table(name = "users") / @Table(name = "orders"); otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @param alias the table alias; {@code null}, empty, or blank (including Unicode space and ASCII control characters) renders the table
     *        without an alias (the entity's {@code @Table} alias is not applied, unlike {@link #fullJoin(Class)})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table name
     *         is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if {@code alias} contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This fullJoin(final Class<?> entityClass, final String alias) {
        return appendJoin(_SPACE_FULL_JOIN_SPACE, entityClass, alias);
    }

    /**
     * Adds a CROSS JOIN clause to the SQL statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .crossJoin("orders")
     *                 .build().query();
     * // Output: SELECT * FROM users CROSS JOIN orders
     * }</pre>
     *
     * @param joinExpr the join expression (a table reference, optionally with alias; a {@code CROSS JOIN} takes no {@code ON} clause) (must not be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, consists only of control or space characters,
     *         contains an unterminated block comment, holds nothing but comments (such as {@code "-- c"}), or contains a top-level
     *                                  {@code ON}/{@code USING} connector
     */
    public This crossJoin(final String joinExpr) {
        return appendJoinExpr(_SPACE_CROSS_JOIN_SPACE, joinExpr, false);
    }

    /**
     * Adds a CROSS JOIN clause using an entity class.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class).crossJoin(Order.class).build().query();
     * // Output: SELECT * FROM users CROSS JOIN orders
     * // (assumes @Table(name = "users") / @Table(name = "orders") with no alias; a declared @Table alias is appended; otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table
     *         name is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if its {@code @Table} alias contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This crossJoin(final Class<?> entityClass) {
        checkCanAppendJoin();
        return crossJoin(entityClass, QueryUtil.tableAliasDeclaration(entityClass));
    }

    /**
     * Adds a CROSS JOIN clause using an entity class with an alias.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class, "u").crossJoin(Order.class, "o").build().query();
     * // Output: SELECT * FROM users u CROSS JOIN orders o
     * // (assumes @Table(name = "users") / @Table(name = "orders"); otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @param alias the table alias; {@code null}, empty, or blank (including Unicode space and ASCII control characters) renders the table
     *        without an alias (the entity's {@code @Table} alias is not applied, unlike {@link #crossJoin(Class)})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table name
     *         is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if {@code alias} contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This crossJoin(final Class<?> entityClass, final String alias) {
        return appendJoin(_SPACE_CROSS_JOIN_SPACE, entityClass, alias);
    }

    /**
     * Adds a NATURAL JOIN clause to the SQL statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .naturalJoin("orders")
     *                 .build().query();
     * // Output: SELECT * FROM users NATURAL JOIN orders
     * }</pre>
     *
     * @param joinExpr the join expression (a table reference, optionally with alias; a {@code NATURAL JOIN} takes no {@code ON} clause) (must not be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code joinExpr} is {@code null}, empty, or blank, consists only of control or space characters,
     *         contains an unterminated block comment, holds nothing but comments (such as {@code "-- c"}), or contains a top-level
     *                                  {@code ON}/{@code USING} connector
     */
    public This naturalJoin(final String joinExpr) {
        return appendJoinExpr(_SPACE_NATURAL_JOIN_SPACE, joinExpr, false);
    }

    /**
     * Adds a NATURAL JOIN clause using an entity class.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class).naturalJoin(Order.class).build().query();
     * // Output: SELECT * FROM users NATURAL JOIN orders
     * // (assumes @Table(name = "users") / @Table(name = "orders") with no alias; a declared @Table alias is appended; otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table
     *         name is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if its {@code @Table} alias contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This naturalJoin(final Class<?> entityClass) {
        checkCanAppendJoin();
        return naturalJoin(entityClass, QueryUtil.tableAliasDeclaration(entityClass));
    }

    /**
     * Adds a NATURAL JOIN clause using an entity class with an alias.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*").from(User.class, "u").naturalJoin(Order.class, "o").build().query();
     * // Output: SELECT * FROM users u NATURAL JOIN orders o
     * // (assumes @Table(name = "users") / @Table(name = "orders"); otherwise the table
     * // names are derived from the class names)
     * }</pre>
     *
     * @param entityClass the entity class to join
     * @param alias the table alias; {@code null}, empty, or blank (including Unicode space and ASCII control characters) renders the table
     *        without an alias (the entity's {@code @Table} alias is not applied, unlike {@link #naturalJoin(Class)})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if the current SELECT segment has no {@code FROM} clause yet, a later SQL clause or a completed
     *         set-operation operand has already been emitted, or the preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class, if its table name
     *         is blank or comment-only, contains an unterminated block comment, or ends inside a line comment under this builder's dialect (for example
     *         {@code t -- note}, or {@code #tmp} on MySQL), or if {@code alias} contains a line break, malformed {@code AS} prefix, invalid identifier quotes or a SQL comment token
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    public This naturalJoin(final Class<?> entityClass, final String alias) {
        return appendJoin(_SPACE_NATURAL_JOIN_SPACE, entityClass, alias);
    }

    /**
     * Adds an ON clause for join conditions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users u")
     *                 .join("orders o")
     *                 .on("u.id = o.user_id")
     *                 .build().query();
     * // Output: SELECT * FROM users u JOIN orders o ON u.id = o.user_id
     * }</pre>
     *
     * @param expr the join condition expression (must not be {@code null}, empty, blank, or comment-only)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if there is no immediately preceding JOIN that accepts an
     *         {@code ON}/{@code USING} connector, or if a completed set-operation operand or a later clause (WHERE,
     *         GROUP BY, HAVING, ORDER BY, pagination, FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only or contains an unterminated block comment,
     *         or on SQL Server contains a temporary-table identifier ({@code #name}) together with a SQL comment token
     */
    public This on(final String expr) {
        checkCanAppendJoinCondition();
        checkSqlFragmentNotBlank(expr, "expr");

        return mutateAtomically(false, () -> {
            _sb.append(_SPACE_ON_SPACE);

            appendStringExpr(expr, false);
            _joinConditionAllowed = false;
        });
    }

    /**
     * Adds an ON clause for a composite join condition, joining the given expressions with {@code AND}.
     *
     * <p>This is a convenience for multi-column ON conditions. When there are multiple elements,
     * each expression is enclosed in parentheses before the fragments are combined with {@code AND},
     * preserving the precedence of any {@code OR} within an expression. A single element is rendered
     * exactly as by {@link #on(String)}.</p>
     *
     * <p><b>Note:</b> unlike {@link Filters#on(String, String)} — where two strings mean an equality
     * {@code ON left = right} — each argument here is a <em>complete</em> boolean expression and multiple
     * arguments are joined with {@code AND}: {@code on("u.id = o.user_id", "o.active = 1")}. Calling
     * {@code on("u.id", "o.user_id")} renders {@code ON (u.id) AND (o.user_id)}, not an equality comparison.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users u")
     *                 .join("orders o")
     *                 .on("u.id = o.user_id", "u.tenant_id = o.tenant_id")
     *                 .build().query();
     * // Output: SELECT * FROM users u JOIN orders o ON (u.id = o.user_id) AND (u.tenant_id = o.tenant_id)
     * }</pre>
     *
     * @param exprs the join condition expressions (must not be {@code null} or empty, and no element may be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if there is no immediately preceding JOIN that accepts an
     *         {@code ON}/{@code USING} connector, or if a completed set-operation operand or a later clause (WHERE,
     *         GROUP BY, HAVING, ORDER BY, pagination, FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code exprs} is {@code null} or empty, or contains a {@code null}, empty, blank, or comment-only
     *                                  element, an element with an unterminated block comment, or, on a SQL Server dialect, an element that contains a temporary-table identifier
     *                                  ({@code #name}) together with a SQL comment token
     */
    public This on(final String... exprs) {
        checkCanAppendJoinCondition();
        checkSqlFragmentsNotBlank(exprs, "exprs");

        return mutateAtomically(false, () -> {
            _sb.append(_SPACE_ON_SPACE);

            for (int i = 0, len = exprs.length; i < len; i++) {
                if (i > 0) {
                    _sb.append(_SPACE_AND_SPACE);
                }

                if (len > 1) {
                    _sb.append(SK._PARENTHESIS_L);
                }

                appendStringExpr(exprs[i], false);

                if (len > 1) {
                    _sb.append(SK._PARENTHESIS_R);
                }
            }

            _joinConditionAllowed = false;
        });
    }

    /**
     * Adds an ON clause with a condition object for join conditions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users u")
     *                 .join("orders o")
     *                 .on(Filters.expr("u.id = o.user_id"))
     *                 .build().query();
     * // Output: SELECT * FROM users u JOIN orders o ON u.id = o.user_id
     * }</pre>
     *
     * @param condition the join condition (must not be {@code null})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if there is no immediately preceding JOIN that accepts an
     *         {@code ON}/{@code USING} connector, or if a completed set-operation operand or a later clause (WHERE,
     *         GROUP BY, HAVING, ORDER BY, pagination, FOR UPDATE) has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code condition} is {@code null}, or if a condition other than an explicit
     *                                  {@link On}/{@link Using} has a {@code null} operator or is/contains a {@link Criteria},
     *                                  standalone {@link SubQuery}, SQL clause, JOIN, {@code ON}/{@code USING} connector,
     *                                  quantified-subquery operand, or {@link SqlExpression} with no SQL tokens or an unterminated block comment. An empty
     *                                  {@link com.landawn.abacus.query.condition.Junction} is accepted and renders its Boolean identity (for example {@code ON 1 = 1}).
     *                                  A {@link Using} connector is rendered like {@link #using(String)}, so it is also rejected when a
     *                                  column maps to a qualified name, which {@code USING (...)} does not accept;
     *         or if a rendered condition contains an unsupported condition type, a sub-entity where a scalar column is required,
     *         an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    public This on(final Condition condition) {
        checkCanAppendJoinCondition();
        N.checkArgNotNull(condition, cs.condition);

        final boolean explicitJoinCondition = condition instanceof On || condition instanceof Using;

        if (!explicitJoinCondition) {
            validatePredicateCondition(condition, SK.ON);
        } else if (condition instanceof On on && (_h2 || _dialectFamily == DialectFamily.MYSQL)) {
            validatePredicateCondition(on.condition(), SK.ON);
        }

        return mutateAtomically(false, () -> {
            // Mirror Join.toString() and the append(Criteria) join path: a raw predicate needs an explicit
            // ON keyword, while an On/Using condition renders its own keyword. Emitting ON unconditionally
            // would produce "ON ON (...)" or the impossible "ON USING (...)".
            if (!explicitJoinCondition) {
                _sb.append(_SPACE_ON_SPACE);
            }

            appendCondition(condition);
            _joinConditionAllowed = false;
        });
    }

    /**
     * Adds a USING clause for join conditions.
     * Entity property names are mapped to column names without adding the current table alias,
     * because SQL requires unqualified names inside {@code USING (...)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .join("orders")
     *                 .using("user_id")
     *                 .build().query();
     * // Output: SELECT * FROM users JOIN orders USING (user_id)
     * }</pre>
     *
     * @param expr the property or column name(s) for the USING clause (must not be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if there is no immediately preceding JOIN that accepts an
     *         {@code ON}/{@code USING} connector, or if a completed set-operation operand or a later clause (WHERE,
     *         GROUP BY, HAVING, ORDER BY, pagination, FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank, contains a SQL comment token,
     *                                  has an unmatched quote or bracket, is an empty parenthesized column list such as {@code "( )"},
     *                                  or renders a qualified column name (a dot outside a quoted identifier), which
     *                                  {@code USING (...)} does not accept
     */
    public This using(final String expr) {
        checkCanAppendJoinCondition();
        checkSqlFragmentNotBlank(expr, "expr");

        if (containsSqlCommentToken(expr)) {
            throw new IllegalArgumentException("SQL comment token is not allowed in column expression: " + expr);
        }

        Using.checkBalancedQuotes(expr);
        final String trimmedExpr = stripSelectItemPadding(expr);
        final boolean enclosedInSingleParenGroup = isSingleParenthesizedUsingList(trimmedExpr);
        if (enclosedInSingleParenGroup && isBlankOrSpaceOnly(trimmedExpr.substring(1, trimmedExpr.length() - 1))) {
            throw new IllegalArgumentException("USING column list must not be empty: " + expr);
        }

        return mutateAtomically(false, () -> {
            appendUsingClause(() -> {
                if (enclosedInSingleParenGroup) {
                    appendStringExpr(trimmedExpr, false);
                } else {
                    _sb.append(SK._PARENTHESIS_L);
                    appendColumnName(trimmedExpr);
                    _sb.append(SK._PARENTHESIS_R);
                }
            });

            _joinConditionAllowed = false;
        });
    }

    /** Returns {@code true} only when {@code expr} starts with {@code '('} and that same group closes at the end of {@code expr}. */
    private boolean isSingleParenthesizedUsingList(final String expr) {
        final int len = expr.length();
        if (len < 2 || expr.charAt(0) != SK._PARENTHESIS_L || expr.charAt(len - 1) != SK._PARENTHESIS_R) {
            return false;
        }

        final SqlParser.QuoteScanMemo quotes = expressionQuoteMemo(expr);
        int depth = 0;
        for (int i = 0; i < len; i++) {
            final int skipped = skipQuotedTextOrComment(expr, i, quotes);
            if (skipped < 0) {
                return false;
            } else if (skipped != i) {
                i = skipped - 1;
            } else if (expr.charAt(i) == SK._PARENTHESIS_L) {
                depth++;
            } else if (expr.charAt(i) == SK._PARENTHESIS_R && --depth == 0) {
                return i == len - 1;
            }
        }

        return false;
    }

    /**
     * Adds a USING clause with multiple columns for join conditions.
     * Entity mappings are applied without automatically qualifying columns with the current table alias.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("orders")
     *                 .join("order_items")
     *                 .using("order_id", "tenant_id")
     *                 .build().query();
     * // Output: SELECT * FROM orders JOIN order_items USING (order_id, tenant_id)
     * }</pre>
     *
     * @param propOrColumnNames the property or column names for the USING clause (must not be {@code null} or empty, and no element may be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if there is no immediately preceding JOIN that accepts an
     *         {@code ON}/{@code USING} connector, or if a completed set-operation operand or a later clause (WHERE,
     *         GROUP BY, HAVING, ORDER BY, pagination, FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null},
     *                                  empty, or blank element or an element containing a SQL comment token or an unmatched quote or bracket, or renders
     *                                  a qualified column name (a dot outside a quoted identifier), which
     *                                  {@code USING (...)} does not accept
     */
    public This using(final String... propOrColumnNames) {
        checkCanAppendJoinCondition();
        checkSqlFragmentsNotBlank(propOrColumnNames, "propOrColumnNames");

        return using(Array.asList(propOrColumnNames));
    }

    /**
     * Adds a USING clause with a collection of columns for join conditions.
     * Entity mappings are applied without automatically qualifying columns with the current table alias.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("order_id", "tenant_id");
     * String sql = PSC.select("*")
     *                 .from("orders")
     *                 .join("order_items")
     *                 .using(columns)
     *                 .build().query();
     * // Output: SELECT * FROM orders JOIN order_items USING (order_id, tenant_id)
     * }</pre>
     *
     * @param propOrColumnNames the collection of property or column names for the USING clause (must not be {@code null} or empty, and no element may be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if there is no immediately preceding JOIN that accepts an
     *         {@code ON}/{@code USING} connector, or if a completed set-operation operand or a later clause (WHERE,
     *         GROUP BY, HAVING, ORDER BY, pagination, FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null},
     *                                  empty, or blank element or an element containing a SQL comment token or an unmatched quote or bracket, or renders
     *                                  a qualified column name (a dot outside a quoted identifier), which
     *                                  {@code USING (...)} does not accept
     */
    public This using(final Collection<String> propOrColumnNames) {
        checkCanAppendJoinCondition();
        final List<String> propOrColumnNamesSnapshot = copyAndValidateSqlFragments(propOrColumnNames, "propOrColumnNames");
        for (final String column : propOrColumnNamesSnapshot) {
            Using.checkBalancedQuotes(column);
        }

        return mutateAtomically(false, () -> {
            appendUsingClause(() -> {
                _sb.append(SK._PARENTHESIS_L);

                int i = 0;
                for (final String propOrColumnName : propOrColumnNamesSnapshot) {
                    if (i++ > 0) {
                        _sb.append(_COMMA_SPACE);
                    }

                    appendColumnName(propOrColumnName);
                }

                _sb.append(SK._PARENTHESIS_R);
            });
            _joinConditionAllowed = false;
        });
    }

    /**
     * Emits a USING clause without automatically qualifying its column names, and rejects a rendered
     * column list that is qualified anyway. The current entity mapping is retained, and the table alias
     * is restored even if column rendering fails. SQL text appended before a failure (including the
     * {@code USING} keyword) is not removed; call this inside {@link #mutateAtomically(Runnable)}, as the
     * {@code using(...)} overloads do, when the builder must stay usable after a rejection.
     *
     * @param appendColumns renders the parenthesized column list (must not be {@code null})
     * @throws IllegalStateException if this builder is closed
     * @throws IllegalArgumentException if {@code appendColumns} is {@code null}, or if a rendered column name carries a table
     *         or schema qualifier
     * @throws RuntimeException if {@code appendColumns} throws an unchecked exception while rendering the column list
     */
    protected void appendUsingClause(final Runnable appendColumns) {
        assertNotClosed();
        N.checkArgNotNull(appendColumns, cs.appendColumns);

        final String tableAlias = _tableAlias;
        _tableAlias = null;

        try {
            _sb.append(_SPACE_USING_SPACE);

            final int columnListStartIdx = _sb.length();

            appendColumns.run();

            checkUsingColumnsAreUnqualified(columnListStartIdx);
        } finally {
            _tableAlias = tableAlias;
        }
    }

    /**
     * Rejects a rendered USING column list that still carries a qualifier. Clearing the table alias only
     * stops this builder from adding one: a property mapped to an already-qualified column (for example
     * {@code @Column("p.display_name")}) and an explicitly qualified raw expression both still render a
     * qualifier, which SQL does not accept inside {@code USING (...)}. A dot inside a quoted identifier
     * ({@code USING ("weird.col")}) is part of the name and is allowed.
     *
     * @param columnListStartIdx the buffer index at which the parenthesized column list begins
     * @throws IllegalArgumentException if a rendered column name carries a table or schema qualifier
     */
    private void checkUsingColumnsAreUnqualified(final int columnListStartIdx) {
        final String columnList = _sb.substring(columnListStartIdx);

        if (containsSqlCommentToken(columnList)) {
            throw new IllegalArgumentException("SQL comment token is not allowed in USING column expression: " + columnList.trim());
        }

        if (hasDialectQualifyingDot(columnList)) {
            throw new IllegalArgumentException("USING column names must be unqualified, but rendered: " + columnList.trim()
                    + ". Pass the unqualified column name, or use on(...) when the join columns are qualified");
        }
    }

    /** Checks whether {@code columnList} has a qualifying {@code '.'} outside quoted identifiers under this builder's dialect. */
    private boolean hasDialectQualifyingDot(final String columnList) {
        if (QueryUtil.indexOfQualifyingDot(columnList) >= 0) {
            return true;
        }
        if (_bracketQuotedIdentifiers && !_sqlite || columnList.indexOf('[') < 0 || columnList.indexOf('.') < 0) {
            return false;
        }

        final SqlParser.QuoteScanMemo quotes = expressionQuoteMemo(columnList);
        // QueryUtil.indexOfQualifyingDot always reads [...] as a SQL Server quoted identifier. Rescan under this dialect's
        // bracket convention: SQLite closes a bracket identifier at the first ']', and where '[' opens a subscript
        // (PostgreSQL "USING (arr[t.id])") a dot inside it is a qualifier, not part of a quoted name.
        for (int i = 0, len = columnList.length(); i < len; i++) {
            final int skipped = skipQuotedTextOrComment(columnList, i, quotes);
            if (skipped < 0) {
                return false;
            } else if (skipped != i) {
                i = skipped - 1;
            } else if (columnList.charAt(i) == SK._PERIOD) {
                return true;
            }
        }

        return false;
    }

    /**
     * Adds a WHERE clause with a string expression.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .where("age > 18")
     *                 .build().query();
     * // Output: SELECT * FROM users WHERE age > 18
     * }</pre>
     *
     * @param expr the WHERE condition expression (must not be {@code null}, empty, blank, or comment-only)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code WHERE} has already been set on this builder
     *         (or it is a condition-only builder that has already rendered its bare predicate),
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet or a completed set-operation operand has already been emitted, or if a later clause
     *         (GROUP BY, HAVING, ORDER BY, pagination, FOR UPDATE) has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only or contains an unterminated block comment,
     *         or on SQL Server contains a temporary-table identifier ({@code #name}) together with a SQL comment token;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This where(final String expr) {
        assertNotClosed();
        checkSqlFragmentNotBlank(expr, "expr");

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.WHERE);

            _sb.append(_SPACE_WHERE_SPACE);

            appendStringExpr(expr, false);
        });
    }

    /**
     * Adds a WHERE clause with a condition object.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .where(Filters.greaterThan("age", 18))
     *                 .build().query();
     * // Output: SELECT * FROM users WHERE age > ?
     * }</pre>
     *
     * @param condition the WHERE condition (must not be {@code null})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code WHERE} has already been set on this builder
     *         (or it is a condition-only builder that has already rendered its bare predicate),
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet or a completed set-operation operand has already been emitted, or if a later clause
     *         (GROUP BY, HAVING, ORDER BY, pagination, FOR UPDATE) has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code condition} is {@code null}, has a {@code null} operator, or is/contains a
     *                                  {@link Criteria}, standalone {@link SubQuery}, SQL clause, JOIN, {@code ON}/{@code USING}
     *                                  connector, quantified-subquery operand, or {@link SqlExpression} with no SQL tokens or an unterminated block comment. An empty
     *                                  {@link com.landawn.abacus.query.condition.Junction} is accepted and renders its Boolean identity (for example {@code WHERE 1 = 1});
     *         or if a rendered condition contains an unsupported condition type, a sub-entity where a scalar column is required,
     *         an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)};
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     * @see Filters
     */
    public This where(final Condition condition) {
        assertNotClosed();
        final Condition predicate = validatePredicateCondition(condition, SK.WHERE);

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.WHERE);

            _sb.append(_SPACE_WHERE_SPACE);

            appendCondition(predicate);
        });
    }

    /**
     * Adds a GROUP BY ASC clause with a single column.
     * Convenience method equivalent to {@code groupBy(propOrColumnName, SortDirection.ASC)}.
     *
     * <p><b>&#9888;&#65039;</b> {@code ASC}/{@code DESC} after a {@code GROUP BY} item is non-standard SQL that most databases
     * reject (MariaDB accepts it; MySQL removed it in 8.0.13); use {@code orderBy(...)} to sort the result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("category", "COUNT(*)")
     *                 .from("products")
     *                 .groupByAsc("category")
     *                 .build().query();
     * // Output: SELECT category, COUNT(*) FROM products GROUP BY category ASC
     * }</pre>
     *
     * @param propOrColumnName the property or column name to group by ascending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, or blank, or contains a SQL comment token
     */
    @Beta
    public This groupByAsc(final String propOrColumnName) {
        return groupBy(propOrColumnName, SortDirection.ASC);
    }

    /**
     * Adds a GROUP BY ASC clause with multiple columns.
     * Convenience method equivalent to {@code groupBy(propOrColumnNames, SortDirection.ASC)}.
     *
     * <p><b>&#9888;&#65039;</b> {@code ASC}/{@code DESC} after a {@code GROUP BY} item is non-standard SQL that most databases
     * reject (MariaDB accepts it; MySQL removed it in 8.0.13); use {@code orderBy(...)} to sort the result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("category", "brand", "COUNT(*)")
     *                 .from("products")
     *                 .groupByAsc("category", "brand")
     *                 .build().query();
     * // Output: SELECT category, brand, COUNT(*) FROM products GROUP BY category ASC, brand ASC
     * }</pre>
     *
     * @param propOrColumnNames the columns to group by ascending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token
     */
    @Beta
    public This groupByAsc(final String... propOrColumnNames) {
        assertNotClosed();
        return groupBy(copySqlFragmentArray(propOrColumnNames), SortDirection.ASC);
    }

    /**
     * Adds a GROUP BY ASC clause with a collection of columns.
     * Convenience method equivalent to {@code groupBy(propOrColumnNames, SortDirection.ASC)}.
     *
     * <p><b>&#9888;&#65039;</b> {@code ASC}/{@code DESC} after a {@code GROUP BY} item is non-standard SQL that most databases
     * reject (MariaDB accepts it; MySQL removed it in 8.0.13); use {@code orderBy(...)} to sort the result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("category", "brand");
     * String sql = PSC.select("category", "brand", "COUNT(*)")
     *                 .from("products")
     *                 .groupByAsc(columns)
     *                 .build().query();
     * // Output: SELECT category, brand, COUNT(*) FROM products GROUP BY category ASC, brand ASC
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns to group by ascending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token
     */
    @Beta
    public This groupByAsc(final Collection<String> propOrColumnNames) {
        return groupBy(propOrColumnNames, SortDirection.ASC);
    }

    /**
     * Adds a GROUP BY DESC clause with a single column.
     * Convenience method equivalent to {@code groupBy(propOrColumnName, SortDirection.DESC)}.
     *
     * <p><b>&#9888;&#65039;</b> {@code ASC}/{@code DESC} after a {@code GROUP BY} item is non-standard SQL that most databases
     * reject (MariaDB accepts it; MySQL removed it in 8.0.13); use {@code orderBy(...)} to sort the result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("category", "COUNT(*)")
     *                 .from("products")
     *                 .groupByDesc("category")
     *                 .build().query();
     * // Output: SELECT category, COUNT(*) FROM products GROUP BY category DESC
     * }</pre>
     *
     * @param propOrColumnName the property or column name to group by descending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, or blank, or contains a SQL comment token
     */
    @Beta
    public This groupByDesc(final String propOrColumnName) {
        return groupBy(propOrColumnName, SortDirection.DESC);
    }

    /**
     * Adds a GROUP BY DESC clause with multiple columns.
     * Convenience method equivalent to {@code groupBy(propOrColumnNames, SortDirection.DESC)}.
     *
     * <p><b>&#9888;&#65039;</b> {@code ASC}/{@code DESC} after a {@code GROUP BY} item is non-standard SQL that most databases
     * reject (MariaDB accepts it; MySQL removed it in 8.0.13); use {@code orderBy(...)} to sort the result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("category", "brand", "COUNT(*)")
     *                 .from("products")
     *                 .groupByDesc("category", "brand")
     *                 .build().query();
     * // Output: SELECT category, brand, COUNT(*) FROM products GROUP BY category DESC, brand DESC
     * }</pre>
     *
     * @param propOrColumnNames the columns to group by descending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token
     */
    @Beta
    public This groupByDesc(final String... propOrColumnNames) {
        assertNotClosed();
        return groupBy(copySqlFragmentArray(propOrColumnNames), SortDirection.DESC);
    }

    /**
     * Adds a GROUP BY DESC clause with a collection of columns.
     * Convenience method equivalent to {@code groupBy(propOrColumnNames, SortDirection.DESC)}.
     *
     * <p><b>&#9888;&#65039;</b> {@code ASC}/{@code DESC} after a {@code GROUP BY} item is non-standard SQL that most databases
     * reject (MariaDB accepts it; MySQL removed it in 8.0.13); use {@code orderBy(...)} to sort the result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("category", "brand");
     * String sql = PSC.select("category", "brand", "COUNT(*)")
     *                 .from("products")
     *                 .groupByDesc(columns)
     *                 .build().query();
     * // Output: SELECT category, brand, COUNT(*) FROM products GROUP BY category DESC, brand DESC
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns to group by descending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token
     */
    @Beta
    public This groupByDesc(final Collection<String> propOrColumnNames) {
        return groupBy(propOrColumnNames, SortDirection.DESC);
    }

    /**
     * Adds a GROUP BY clause with a single column.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("category", "COUNT(*)")
     *                 .from("products")
     *                 .groupBy("category")
     *                 .build().query();
     * // Output: SELECT category, COUNT(*) FROM products GROUP BY category
     * }</pre>
     *
     * @param propOrColumnName the property or column name to group by (must not be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, or blank, or contains a SQL comment token
     */
    public This groupBy(final String propOrColumnName) {
        assertNotClosed();
        checkSqlFragmentNotBlank(propOrColumnName, "propOrColumnName");

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.GROUP_BY);

            _sb.append(_SPACE_GROUP_BY_SPACE);

            appendColumnName(propOrColumnName);
        });
    }

    /**
     * Adds a GROUP BY clause with multiple columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("category", "brand", "COUNT(*)")
     *                 .from("products")
     *                 .groupBy("category", "brand")
     *                 .build().query();
     * // Output: SELECT category, brand, COUNT(*) FROM products GROUP BY category, brand
     * }</pre>
     *
     * @param propOrColumnNames the columns to group by (must not be {@code null} or empty, and no element may be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token
     */
    public This groupBy(final String... propOrColumnNames) {
        assertNotClosed();
        checkSqlFragmentsNotBlank(propOrColumnNames, "propOrColumnNames");

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.GROUP_BY);

            _sb.append(_SPACE_GROUP_BY_SPACE);

            for (int i = 0, len = propOrColumnNames.length; i < len; i++) {
                if (i > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                appendColumnName(propOrColumnNames[i]);
            }
        });
    }

    /**
     * Adds a GROUP BY clause with a single column and sort direction.
     *
     * <p><b>&#9888;&#65039;</b> {@code ASC}/{@code DESC} after a {@code GROUP BY} item is non-standard SQL that most databases
     * reject (MariaDB accepts it; MySQL removed it in 8.0.13); use {@code orderBy(...)} to sort the result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("category", "COUNT(*)")
     *                 .from("products")
     *                 .groupBy("category", SortDirection.DESC)
     *                 .build().query();
     * // Output: SELECT category, COUNT(*) FROM products GROUP BY category DESC
     * }</pre>
     *
     * @param expr the column or expression to group by
     * @param direction the sort direction (appended after every column when {@code expr} names a sub-entity
     *        property, which expands to the list of the sub-entity's columns)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank, if {@code expr} contains a SQL
     *         comment token, or if {@code direction} is {@code null}
     */
    public This groupBy(final String expr, final SortDirection direction) {
        assertNotClosed(); // the lifecycle error takes precedence over argument validation, as in limit(int)
        checkSqlFragmentNotBlank(expr, "expr");
        N.checkArgNotNull(direction, cs.direction);

        if (!expandsAsSubEntityProperty(expr, false)) {
            // Through the public single-column overload, and from there the protected appendColumnName hooks, so a
            // subclass override of any of them still applies. Appending the direction afterwards cannot fail.
            groupBy(expr);
            appendSortDirection(direction);

            return self();
        }

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.GROUP_BY);

            _sb.append(_SPACE_GROUP_BY_SPACE);

            appendColumnName(expr, direction);
        });
    }

    /**
     * Adds a GROUP BY clause with a collection of columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("category", "brand");
     * String sql = PSC.select("category", "brand", "COUNT(*)")
     *                 .from("products")
     *                 .groupBy(columns)
     *                 .build().query();
     * // Output: SELECT category, brand, COUNT(*) FROM products GROUP BY category, brand
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns to group by
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token
     */
    public This groupBy(final Collection<String> propOrColumnNames) {
        assertNotClosed();
        final List<String> propOrColumnNamesSnapshot = copyAndValidateSqlFragments(propOrColumnNames, "propOrColumnNames");

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.GROUP_BY);

            _sb.append(_SPACE_GROUP_BY_SPACE);

            int i = 0;
            for (final String columnName : propOrColumnNamesSnapshot) {
                if (i++ > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                appendColumnName(columnName);
            }
        });
    }

    /**
     * Adds a GROUP BY clause with a collection of columns and sort direction.
     *
     * <p><b>&#9888;&#65039;</b> {@code ASC}/{@code DESC} after a {@code GROUP BY} item is non-standard SQL that most databases
     * reject (MariaDB accepts it; MySQL removed it in 8.0.13); use {@code orderBy(...)} to sort the result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("category", "brand");
     * String sql = PSC.select("category", "brand", "COUNT(*)")
     *                 .from("products")
     *                 .groupBy(columns, SortDirection.DESC)
     *                 .build().query();
     * // Output: SELECT category, brand, COUNT(*) FROM products GROUP BY category DESC, brand DESC
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns to group by
     * @param direction the direction appended after each column in the GROUP BY clause (including each column a
     *        sub-entity property expands to)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element or an element containing a SQL comment token, or if {@code direction} is {@code null}
     */
    public This groupBy(final Collection<String> propOrColumnNames, final SortDirection direction) {
        assertNotClosed(); // the lifecycle error takes precedence over argument validation, as in limit(int)
        final List<String> propOrColumnNamesSnapshot = copyAndValidateSqlFragments(propOrColumnNames, "propOrColumnNames");
        N.checkArgNotNull(direction, cs.direction);

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.GROUP_BY);

            _sb.append(_SPACE_GROUP_BY_SPACE);

            int i = 0;
            for (final String columnName : propOrColumnNamesSnapshot) {
                if (i++ > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                appendColumnName(columnName, direction);
            }
        });
    }

    /**
     * Adds a GROUP BY clause with columns and individual sort directions.
     *
     * <p><b>&#9888;&#65039;</b> {@code ASC}/{@code DESC} after a {@code GROUP BY} item is non-standard SQL that most databases
     * reject (MariaDB accepts it; MySQL removed it in 8.0.13); use {@code orderBy(...)} to sort the result.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, SortDirection> orders = new LinkedHashMap<>();
     * orders.put("category", SortDirection.ASC);
     * orders.put("brand", SortDirection.DESC);
     * String sql = PSC.select("category", "brand", "COUNT(*)")
     *                 .from("products")
     *                 .groupBy(orders)
     *                 .build().query();
     * // Output: SELECT category, brand, COUNT(*) FROM products GROUP BY category ASC, brand DESC
     * }</pre>
     *
     * <p><b>Note:</b> The order of columns in the generated {@code GROUP BY} clause follows the map's
     * iteration order. Pass a {@link java.util.LinkedHashMap} (or other insertion-ordered {@code Map})
     * to guarantee deterministic clause order.</p>
     *
     * @param groupings map of columns to their sort directions (a sub-entity property's direction follows each column it expands to)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code GROUP BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (HAVING, ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code groupings} is {@code null} or empty, contains a {@code null}, empty, or blank key,
     *         a key containing a SQL comment token, or maps any key to a {@code null} direction
     */
    public This groupBy(final Map<String, SortDirection> groupings) {
        assertNotClosed();
        final Map<String, SortDirection> groupingsSnapshot = copyAndValidateSqlFragmentMap(groupings, "groupings");

        for (final Map.Entry<String, SortDirection> entry : groupingsSnapshot.entrySet()) {
            if (entry.getValue() == null) {
                throw new IllegalArgumentException("Direction for key '" + entry.getKey() + "' in groupings must not be null");
            }
        }

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.GROUP_BY);

            _sb.append(_SPACE_GROUP_BY_SPACE);

            int i = 0;
            for (final Map.Entry<String, SortDirection> entry : groupingsSnapshot.entrySet()) {
                if (i++ > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                appendColumnName(entry.getKey(), entry.getValue());
            }
        });
    }

    /**
     * Adds a HAVING clause with a string expression.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("category", "COUNT(*) as count")
     *                 .from("products")
     *                 .groupBy("category")
     *                 .having("COUNT(*) > 10")
     *                 .build().query();
     * // Output: SELECT category, COUNT(*) AS count FROM products GROUP BY category HAVING COUNT(*) > 10
     * }</pre>
     *
     * @param expr the HAVING condition expression (must not be {@code null}, empty, blank, or comment-only)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code HAVING} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only or contains an unterminated block comment,
     *         or on SQL Server contains a temporary-table identifier ({@code #name}) together with a SQL comment token
     */
    public This having(final String expr) {
        assertNotClosed();
        checkSqlFragmentNotBlank(expr, "expr");

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.HAVING);

            _sb.append(_SPACE_HAVING_SPACE);

            appendStringExpr(expr, false);
        });
    }

    /**
     * Adds a HAVING clause with a condition object.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("category", "COUNT(*) as count")
     *                 .from("products")
     *                 .groupBy("category")
     *                 .having(Filters.greaterThan("COUNT(*)", 10))
     *                 .build().query();
     * // Output: SELECT category, COUNT(*) AS count FROM products GROUP BY category HAVING COUNT(*) > ?
     * }</pre>
     *
     * @param condition the HAVING condition (must not be {@code null})
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code HAVING} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES, UPDATE, or DELETE statement, if the current SELECT segment has no {@code FROM} clause yet or a
     *         completed set-operation operand has already been emitted, or if a later clause (ORDER BY, pagination,
     *         FOR UPDATE) has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code condition} is {@code null}, has a {@code null} operator, or is/contains a
     *                                  {@link Criteria}, standalone {@link SubQuery}, SQL clause, JOIN, {@code ON}/{@code USING}
     *                                  connector, quantified-subquery operand, or {@link SqlExpression} with no SQL tokens or an unterminated block comment. An empty
     *                                  {@link com.landawn.abacus.query.condition.Junction} is accepted and renders its Boolean identity (for example {@code HAVING 1 = 1});
     *         or if a rendered condition contains an unsupported condition type, a sub-entity where a scalar column is required,
     *         an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     * @see Filters
     */
    public This having(final Condition condition) {
        assertNotClosed();
        final Condition predicate = validatePredicateCondition(condition, SK.HAVING);

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.HAVING);

            _sb.append(_SPACE_HAVING_SPACE);

            appendCondition(predicate);
        });
    }

    /**
     * Adds an ORDER BY ASC clause with a single column.
     * Convenience method equivalent to {@code orderBy(propOrColumnName, SortDirection.ASC)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderByAsc("name")
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY name ASC
     * }</pre>
     *
     * @param propOrColumnName the property or column name to order by ascending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, or blank, or contains a SQL comment token;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    @Beta
    public This orderByAsc(final String propOrColumnName) {
        return orderBy(propOrColumnName, SortDirection.ASC);
    }

    /**
     * Adds an ORDER BY ASC clause with multiple columns.
     * Convenience method equivalent to {@code orderBy(propOrColumnNames, SortDirection.ASC)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderByAsc("lastName", "firstName")
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY last_name ASC, first_name ASC
     * }</pre>
     *
     * @param propOrColumnNames the columns to order by ascending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    @Beta
    public This orderByAsc(final String... propOrColumnNames) {
        assertNotClosed();
        return orderBy(copySqlFragmentArray(propOrColumnNames), SortDirection.ASC);
    }

    /**
     * Adds an ORDER BY ASC clause with a collection of columns.
     * Convenience method equivalent to {@code orderBy(propOrColumnNames, SortDirection.ASC)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("lastName", "firstName");
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderByAsc(columns)
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY last_name ASC, first_name ASC
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns to order by ascending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    @Beta
    public This orderByAsc(final Collection<String> propOrColumnNames) {
        return orderBy(propOrColumnNames, SortDirection.ASC);
    }

    /**
     * Adds an ORDER BY DESC clause with a single column.
     * Convenience method equivalent to {@code orderBy(propOrColumnName, SortDirection.DESC)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderByDesc("createdDate")
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY created_date DESC
     * }</pre>
     *
     * @param propOrColumnName the property or column name to order by descending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, or blank, or contains a SQL comment token;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    @Beta
    public This orderByDesc(final String propOrColumnName) {
        return orderBy(propOrColumnName, SortDirection.DESC);
    }

    /**
     * Adds an ORDER BY DESC clause with multiple columns.
     * Convenience method equivalent to {@code orderBy(propOrColumnNames, SortDirection.DESC)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderByDesc("createdDate", "id")
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY created_date DESC, id DESC
     * }</pre>
     *
     * @param propOrColumnNames the columns to order by descending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    @Beta
    public This orderByDesc(final String... propOrColumnNames) {
        assertNotClosed();
        return orderBy(copySqlFragmentArray(propOrColumnNames), SortDirection.DESC);
    }

    /**
     * Adds an ORDER BY DESC clause with a collection of columns.
     * Convenience method equivalent to {@code orderBy(propOrColumnNames, SortDirection.DESC)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("createdDate", "id");
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderByDesc(columns)
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY created_date DESC, id DESC
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns to order by descending
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    @Beta
    public This orderByDesc(final Collection<String> propOrColumnNames) {
        return orderBy(propOrColumnNames, SortDirection.DESC);
    }

    /**
     * Adds an ORDER BY clause with a single column.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderBy("name")
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY name
     * }</pre>
     *
     * @param propOrColumnName the property or column name to order by (must not be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, or blank, or contains a SQL comment token;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This orderBy(final String propOrColumnName) {
        assertNotClosed();
        checkSqlFragmentNotBlank(propOrColumnName, "propOrColumnName");

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.ORDER_BY);

            _sb.append(_SPACE_ORDER_BY_SPACE);

            appendColumnName(propOrColumnName);
        });
    }

    /**
     * Adds an ORDER BY clause with multiple columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderBy("lastName", "firstName")
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY last_name, first_name
     * }</pre>
     *
     * @param propOrColumnNames the columns to order by (must not be {@code null} or empty, and no element may be {@code null}, empty, or blank)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This orderBy(final String... propOrColumnNames) {
        assertNotClosed();
        checkSqlFragmentsNotBlank(propOrColumnNames, "propOrColumnNames");

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.ORDER_BY);

            _sb.append(_SPACE_ORDER_BY_SPACE);

            for (int i = 0, len = propOrColumnNames.length; i < len; i++) {
                if (i > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                appendColumnName(propOrColumnNames[i]);
            }
        });
    }

    /**
     * Adds an ORDER BY clause with a single column and sort direction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderBy("name", SortDirection.DESC)
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY name DESC
     * }</pre>
     *
     * @param expr the column or expression to order by
     * @param direction the sort direction (appended after every column when {@code expr} names a sub-entity
     *        property, which expands to the list of the sub-entity's columns)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank, if {@code expr} contains a SQL
     *         comment token, or if {@code direction} is {@code null};
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This orderBy(final String expr, final SortDirection direction) {
        assertNotClosed(); // the lifecycle error takes precedence over argument validation, as in limit(int)
        checkSqlFragmentNotBlank(expr, "expr");
        N.checkArgNotNull(direction, cs.direction);

        // A compound query's ORDER BY key may name a first-SELECT result label; the slot is not claimed yet, so the
        // labels are not in the lookup map and must be consulted here.
        if (!expandsAsSubEntityProperty(expr, true)) {
            // Through the public single-column overload, and from there the protected appendColumnName hooks, so a
            // subclass override of any of them still applies. Appending the direction afterwards cannot fail.
            orderBy(expr);
            appendSortDirection(direction);

            return self();
        }

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.ORDER_BY);

            _sb.append(_SPACE_ORDER_BY_SPACE);

            appendColumnName(expr, direction);
        });
    }

    /**
     * Adds an ORDER BY clause with a collection of columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("lastName", "firstName");
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderBy(columns)
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY last_name, first_name
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns to order by
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element, or an element containing a SQL comment token;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This orderBy(final Collection<String> propOrColumnNames) {
        assertNotClosed();
        final List<String> propOrColumnNamesSnapshot = copyAndValidateSqlFragments(propOrColumnNames, "propOrColumnNames");

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.ORDER_BY);

            _sb.append(_SPACE_ORDER_BY_SPACE);

            int i = 0;
            for (final String columnName : propOrColumnNamesSnapshot) {
                if (i++ > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                appendColumnName(columnName);
            }
        });
    }

    /**
     * Adds an ORDER BY clause with a collection of columns and sort direction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("lastName", "firstName");
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderBy(columns, SortDirection.DESC)
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY last_name DESC, first_name DESC
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns to order by
     * @param direction the direction appended after each column in the ORDER BY clause (including each column a
     *        sub-entity property expands to)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, contains a {@code null}, empty, or blank
     *         element or an element containing a SQL comment token, or if {@code direction} is {@code null};
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This orderBy(final Collection<String> propOrColumnNames, final SortDirection direction) {
        assertNotClosed(); // the lifecycle error takes precedence over argument validation, as in limit(int)
        final List<String> propOrColumnNamesSnapshot = copyAndValidateSqlFragments(propOrColumnNames, "propOrColumnNames");
        N.checkArgNotNull(direction, cs.direction);

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.ORDER_BY);

            _sb.append(_SPACE_ORDER_BY_SPACE);

            int i = 0;
            for (final String columnName : propOrColumnNamesSnapshot) {
                if (i++ > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                appendColumnName(columnName, direction);
            }
        });
    }

    /**
     * Adds an ORDER BY clause with columns and individual sort directions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, SortDirection> orders = new LinkedHashMap<>();
     * orders.put("lastName", SortDirection.ASC);
     * orders.put("firstName", SortDirection.DESC);
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderBy(orders)
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY last_name ASC, first_name DESC
     * }</pre>
     *
     * <p><b>Note:</b> The order of columns in the generated {@code ORDER BY} clause follows the map's
     * iteration order. Pass a {@link java.util.LinkedHashMap} (or other insertion-ordered {@code Map})
     * to guarantee deterministic clause order.</p>
     *
     * @param orders map of columns to their sort directions (a sub-entity property's direction follows each column it expands to)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code ORDER BY} has already been set on this builder,
     *         if a preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)}, if this is an
     *         INSERT VALUES statement or an UPDATE statement that has no SET columns, if the current SELECT segment has no
     *         {@code FROM} clause yet, or if pagination or {@code FOR UPDATE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code orders} is {@code null} or empty, contains a {@code null}, empty, or blank key,
     *         a key containing a SQL comment token, or maps any key to a {@code null} direction;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This orderBy(final Map<String, SortDirection> orders) {
        assertNotClosed();
        final Map<String, SortDirection> ordersSnapshot = copyAndValidateSqlFragmentMap(orders, "orders");

        for (final Map.Entry<String, SortDirection> entry : ordersSnapshot.entrySet()) {
            if (entry.getValue() == null) {
                throw new IllegalArgumentException("Direction for key '" + entry.getKey() + "' in orders must not be null");
            }
        }

        return mutateAtomically(false, () -> {
            checkIfAlreadyCalled(SK.ORDER_BY);

            _sb.append(_SPACE_ORDER_BY_SPACE);

            int i = 0;

            for (final Map.Entry<String, SortDirection> entry : ordersSnapshot.entrySet()) {
                if (i++ > 0) {
                    _sb.append(_COMMA_SPACE);
                }

                appendColumnName(entry.getKey(), entry.getValue());
            }
        });
    }

    /**
     * Adds a row-count restriction to the query, rendered in the dialect's pagination syntax.
     *
     * <p>The generated clause depends on the product named by {@link SqlDialect.ProductInfo}:</p>
     * <ul>
     *   <li>Oracle, DB2: {@code FETCH FIRST count ROWS ONLY}</li>
     *   <li>SQL Server: {@code OFFSET 0 ROWS FETCH NEXT count ROWS ONLY} (SQL Server only allows
     *       {@code OFFSET ... FETCH} together with an {@code ORDER BY} clause); the {@code OFFSET 0 ROWS}
     *       prefix is omitted when {@link #offset(int)} or {@link #offsetRows(int)} has already been called</li>
     *   <li>any other product, or no product info: {@code LIMIT count}</li>
     * </ul>
     *
     * <p>On the {@code FETCH}-style dialects (Oracle, DB2, SQL Server) this method also consumes the
     * {@code OFFSET} and {@code FETCH} slots, because {@code OFFSET} must precede {@code FETCH}: call
     * {@link #offset(int)} <i>before</i> this method, or prefer {@link #limit(int, int)}, which emits the
     * combined clause in the correct order.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .limit(10)
     *                 .build().query();
     * // Output: SELECT * FROM users LIMIT 10
     *
     * Dsl oracleDsl = Dsl.forDialect(SqlDialect.builder()
     *         .sqlPolicy(SqlDialect.SqlPolicy.PARAMETERIZED_SQL)
     *         .productInfo(SqlDialect.ProductInfo.of("Oracle"))
     *         .build());
     * String oracleSql = oracleDsl.select("*").from("users").limit(10).build().query();
     * // Output: SELECT * FROM users FETCH FIRST 10 ROWS ONLY
     * }</pre>
     *
     * @param count the maximum number of rows to return
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder has already been closed by {@link #build()}, or if
     *         {@code LIMIT} has already been set on this builder, or on a {@code FETCH}-style dialect if
     *         {@code FETCH FIRST}/{@code FETCH NEXT} has already been set, or if {@code OFFSET} was already
     *         emitted on a limit-style dialect where {@code LIMIT} must precede {@code OFFSET}, for SQL
     *         Server if {@code ORDER BY} has not been set, if a preceding qualified JOIN has not been
     *         completed with {@code on(...)}/{@code using(...)}, on a {@code FETCH}-style dialect for
     *         UPDATE/DELETE statements, on an INSERT VALUES statement or an UPDATE statement that has no SET
     *         columns, if the current SELECT segment has no {@code FROM} clause yet, or after {@code FOR UPDATE}
     *         has been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code count} is negative, or {@code 0} on SQL Server (which requires a FETCH row
     *         count greater than zero);
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This limit(final int count) {
        // Report the "closed builder" state first: the lifecycle error takes precedence over argument
        // validation, and calledOpSet survives build(), so a closed builder that had offset(...) would
        // otherwise report a misleading pagination-ordering error instead of the closed error every
        // sibling clause method reports.
        assertNotClosed();
        N.checkArgNotNegative(count, cs.count);
        checkFetchRowCount(count);

        // Only report the dialect-ordering error when LIMIT has not been claimed yet. limit(count, offset)
        // claims BOTH slots, so without this guard a duplicate limit(...) on a limit-style dialect would
        // report an ordering error instead of the accurate "already set" error that checkIfAlreadyCalled
        // produces -- and that a FETCH-style dialect already reports for the very same mistake.
        if (!usesFetchPagination() && !calledOpSet.contains(SK.LIMIT) && calledOpSet.contains(SK.OFFSET)) {
            throw new IllegalStateException("'" + SK.LIMIT + "' must be added before '" + SK.OFFSET + "' for this SQL dialect");
        }

        // On an UPDATE (LIMIT-style dialects allow it there), this can be the call that first runs init(true), which renders
        // the staged SET list into the empty buffer. If that fails (a named-parameter handler throws, a staged column is
        // rejected), the "UPDATE t SET " prefix must not stay behind and fail every later call, so that call runs in a
        // checkpoint like the sibling clauses. On a non-empty buffer init(true) only checks and the clause cannot fail after
        // changing state, so the common path opens no checkpoint.
        if (_sb.isEmpty()) {
            return mutateAtomically(false, () -> appendLimitClause(count));
        }

        appendLimitClause(count);

        return self();
    }

    /**
     * Claims the {@code LIMIT} slot and emits {@code count} in the dialect's pagination syntax (see {@link #limit(int)}).
     *
     * @throws IllegalStateException as described by {@link #checkIfAlreadyCalled(String)} for {@code LIMIT} (which also
     *         lists the exceptions of rendering a lazy UPDATE/DELETE prefix), or on a {@code FETCH}-style dialect if
     *         {@code FETCH FIRST}/{@code FETCH NEXT} has already been set
     */
    private void appendLimitClause(final int count) {
        checkIfAlreadyCalled(SK.LIMIT);

        if (usesFetchPagination()) {
            appendFetchFirst(String.valueOf(count));
        } else {
            _sb.append(_SPACE_LIMIT_SPACE);

            _sb.append(count);
        }
    }

    /**
     * Emits a count-only restriction in the dialect's FETCH pagination syntax and consumes the related
     * clause slots. Oracle/DB2 render {@code FETCH FIRST count ROWS ONLY}; SQL Server renders
     * {@code OFFSET 0 ROWS FETCH NEXT count ROWS ONLY}, omitting the {@code OFFSET 0 ROWS} prefix when
     * an {@code OFFSET} clause was already emitted. The caller must have consumed the {@code LIMIT} slot.
     *
     * @param countToken the row count as an integer literal
     * @throws IllegalStateException if {@code FETCH FIRST}/{@code FETCH NEXT} has already been set
     */
    private void appendFetchFirst(final String countToken) {
        if (_dialectFamily == DialectFamily.SQL_SERVER) {
            checkIfAlreadyCalled(SK.FETCH_NEXT);
            calledOpSet.add(SK.FETCH_FIRST);

            if (calledOpSet.add(SK.OFFSET)) {
                calledOpSet.add(OFFSET_ROWS_SLOT);
                _sb.append(" OFFSET 0 ROWS");
            }

            _sb.append(" FETCH NEXT ").append(countToken).append(" ROWS ONLY");
        } else {
            checkIfAlreadyCalled(SK.FETCH_FIRST);
            calledOpSet.add(SK.FETCH_NEXT);
            calledOpSet.add(SK.OFFSET);

            _sb.append(" FETCH FIRST ").append(countToken).append(" ROWS ONLY");
        }
    }

    /**
     * Emits a count-plus-offset restriction in the dialect's FETCH pagination syntax
     * ({@code OFFSET offset ROWS FETCH NEXT count ROWS ONLY}) and consumes the FETCH slots.
     * The caller must have consumed the {@code LIMIT} and {@code OFFSET} slots already.
     *
     * @param countToken the row count as an integer literal
     * @param offsetToken the offset as an integer literal
     * @throws IllegalStateException if {@code FETCH FIRST}/{@code FETCH NEXT} has already been set
     */
    private void appendOffsetFetchNext(final String countToken, final String offsetToken) {
        checkIfAlreadyCalled(SK.FETCH_NEXT);
        calledOpSet.add(SK.FETCH_FIRST);

        _sb.append(_SPACE_OFFSET_SPACE).append(offsetToken).append(_SPACE_ROWS);

        _sb.append(" FETCH NEXT ").append(countToken).append(" ROWS ONLY");
    }

    /**
     * Adds a count-plus-offset pagination clause, rendered in the dialect's pagination syntax.
     *
     * <p>The generated clause depends on the product named by {@link SqlDialect.ProductInfo}:</p>
     * <ul>
     *   <li>Oracle, DB2, SQL Server: {@code OFFSET offset ROWS FETCH NEXT count ROWS ONLY}
     *       (SQL Server only allows {@code OFFSET ... FETCH} together with an {@code ORDER BY} clause)</li>
     *   <li>any other product, or no product info: {@code LIMIT count OFFSET offset}</li>
     * </ul>
     *
     * <p>The combined clause is emitted atomically in the order the dialect requires, so this method is
     * the preferred way to paginate portably across dialects.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .limit(10, 20)  // limit 10, offset 20
     *                 .build().query();
     * // Output: SELECT * FROM users LIMIT 10 OFFSET 20
     *
     * Dsl oracleDsl = Dsl.forDialect(SqlDialect.builder()
     *         .sqlPolicy(SqlDialect.SqlPolicy.PARAMETERIZED_SQL)
     *         .productInfo(SqlDialect.ProductInfo.of("Oracle"))
     *         .build());
     * String oracleSql = oracleDsl.select("*").from("users").limit(10, 20).build().query();
     * // Output: SELECT * FROM users OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY
     * }</pre>
     *
     * @param count the maximum number of rows to return
     * @param offset the number of rows to skip
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder has already been closed by {@link #build()}, if
     *         {@code LIMIT} or {@code OFFSET} has already been set on this builder, on a {@code FETCH}-style
     *         dialect if {@code FETCH FIRST}/{@code FETCH NEXT} has already been set, for SQL Server if
     *         {@code ORDER BY} has not been set, on INSERT VALUES statements, on UPDATE/DELETE statements (the
     *         {@code OFFSET} portion is not valid there), if a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, if the current SELECT segment has no {@code FROM} clause yet, or
     *         after {@code FOR UPDATE} has been emitted
     * @throws IllegalArgumentException if {@code count} or {@code offset} is negative, or if {@code count} is {@code 0} on
     *         SQL Server (which requires a FETCH row count greater than zero)
     */
    public This limit(final int count, final int offset) {
        // Like limit(int): the lifecycle error takes precedence over argument validation.
        assertNotClosed();
        N.checkArgNotNegative(count, cs.count);
        N.checkArgNotNegative(offset, cs.offset);
        checkFetchRowCount(count);
        claimClauseSlots(SK.LIMIT, SK.OFFSET);

        if (usesFetchPagination()) {
            appendOffsetFetchNext(String.valueOf(count), String.valueOf(offset));
        } else {
            _sb.append(_SPACE_LIMIT_SPACE);

            _sb.append(count);

            _sb.append(_SPACE_OFFSET_SPACE);

            _sb.append(offset);
        }

        return self();
    }

    /**
     * Renders a numeric limit in this dialect's syntax. For literals too large for an {@code int}, the
     * builder uses the digits validated by {@link Limit} without narrowing them. SQL Server always uses
     * {@code OFFSET ... FETCH NEXT}, and MySQL, MariaDB and SQLite always use {@code LIMIT}. On dialects
     * supporting both forms, unresolved SELECT limits retain FETCH with or without OFFSET. UPDATE and DELETE use LIMIT.
     * A zero offset is omitted on UPDATE and DELETE just as it is for an int-sized limit.
     * Shared by the {@link Criteria} and standalone-{@link Limit} branches of {@link #append(Condition)}.
     *
     * @param limit the limit condition to render (must not be {@code null})
     * @throws IllegalStateException if the required {@code LIMIT} (and, for a form carrying an offset, {@code OFFSET})
     *         or FETCH slot has already been set or cannot be emitted at the builder's current position, or if
     *         {@code OFFSET} was already emitted on a limit-style dialect where {@code LIMIT} must precede it
     *         (see {@link #limit(int)} and {@link #limit(int, int)})
     * @throws IllegalArgumentException if the row count is {@code 0} on SQL Server, which requires a FETCH row count
     *         greater than zero
     */
    private void appendLimit(final Limit limit) {
        final String expression = limit.expression();
        final boolean fetchAfterOffsetRows = !usesFetchPagination() && expression != null && expression.startsWith("FETCH ")
                && calledOpSet.contains(OFFSET_ROWS_SLOT);

        if (expression == null || limit.isResolved() && !fetchAfterOffsetRows) {
            if (limit.offset() > 0) {
                limit(limit.count(), limit.offset());
            } else {
                limit(limit.count());
            }
            return;
        }

        final String count = limit.countLiteral();
        final String offset = effectiveOffset(limit);
        final boolean fetchForm = !expression.startsWith("LIMIT ");

        if (usesFetchPagination() && (!fetchForm || _dialectFamily == DialectFamily.SQL_SERVER)) {
            appendFetchTokens(count, offset);
            return;
        }

        // A supplied offset must claim its own slot, even when the count cannot be represented as an int.
        // A second OFFSET then gets the same duplicate-clause error as its numeric counterpart.
        final boolean keepFetch = fetchForm && !usesLimitOnlyPagination()
                && (usesFetchPagination() || _op != OperationType.UPDATE && _op != OperationType.DELETE);
        if (offset != null) {
            claimClauseSlots(SK.LIMIT, SK.OFFSET);
        } else {
            if (!usesFetchPagination() && !calledOpSet.contains(SK.LIMIT) && calledOpSet.contains(SK.OFFSET) && !fetchAfterOffsetRows) {
                throw new IllegalStateException("'" + SK.LIMIT + "' must be added before '" + SK.OFFSET + "' for this SQL dialect");
            }

            // Validate FETCH before reserving LIMIT. Once FETCH is written a later OFFSET cannot precede it.
            if (keepFetch) {
                checkClauseCanBeAppended(SK.FETCH_FIRST);
            }

            checkIfAlreadyCalled(SK.LIMIT);
            if (keepFetch) {
                calledOpSet.add(SK.OFFSET);
            }
        }

        if (keepFetch) {
            _sb.append(_SPACE).append(expression);
        } else {
            _sb.append(_SPACE_LIMIT_SPACE).append(count);
            if (offset != null) {
                _sb.append(_SPACE_OFFSET_SPACE).append(offset);
            }
        }
    }

    private String effectiveOffset(final Limit limit) {
        final String offset = limit.offsetLiteral();
        return offset != null && (_op == OperationType.UPDATE || _op == OperationType.DELETE) && Strings.containsOnly(offset, '0') ? null : offset;
    }

    /**
     * Claims the appropriate pagination slots and renders count/optional-offset FETCH tokens.
     *
     * @throws IllegalStateException if the {@code LIMIT}, {@code OFFSET} (when {@code offsetToken} is present), or
     *         FETCH slots have already been set or cannot be emitted at the builder's current position
     * @throws IllegalArgumentException if {@code countToken} is zero on SQL Server (checked before any slot is claimed)
     */
    private void appendFetchTokens(final String countToken, final String offsetToken) {
        // An unresolved expression has an out-of-int-range token, which may still be a zero count ("LIMIT 0 OFFSET 99999999999").
        if (Strings.containsOnly(countToken, '0')) {
            checkFetchRowCount(0);
        }

        if (offsetToken == null) {
            checkIfAlreadyCalled(SK.LIMIT);
            appendFetchFirst(countToken);
        } else {
            claimClauseSlots(SK.LIMIT, SK.OFFSET);
            appendOffsetFetchNext(countToken, offsetToken);
        }
    }

    /**
     * Adds an OFFSET clause to skip a number of rows, rendered in the dialect's pagination syntax.
     *
     * <p>On Oracle, DB2 and SQL Server dialects (per {@link SqlDialect.ProductInfo}) the clause is
     * rendered as {@code OFFSET offset ROWS}; on those dialects call this method <i>before</i>
     * {@link #limit(int)}, because {@code OFFSET} must precede {@code FETCH}. On all other dialects the
     * clause is rendered as {@code OFFSET offset}, and when both are used this method must be called
     * <i>after</i> {@link #limit(int)}, which rejects a preceding {@code OFFSET} there. MySQL/MariaDB and SQLite
     * accept {@code OFFSET} only after a {@code LIMIT}, so on those dialects this method is rejected unless
     * {@code LIMIT} has already been set; prefer {@link #limit(int, int)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .limit(10)
     *                 .offset(20)
     *                 .build().query();
     * // Output: SELECT * FROM users LIMIT 10 OFFSET 20
     * }</pre>
     *
     * @param offset the number of rows to skip
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed; if a preceding qualified JOIN has not been completed with
     *                               {@code on(...)}/{@code using(...)}, on INSERT VALUES, UPDATE, or DELETE statements, if the
     *                               current SELECT segment has no {@code FROM} clause yet, for SQL Server if {@code ORDER BY}
     *                               has not been set, or after {@code FOR UPDATE} has been emitted; on MySQL/MariaDB and SQLite
     *                               if {@code LIMIT} has not been set yet; or if {@code OFFSET} has already been set on this
     *                               builder (a FETCH-style dialect's {@link #limit(int)} and any
     *                               {@link #fetchFirstRows(int)}/{@link #fetchNextRows(int)} call also consume the OFFSET slot)
     * @throws IllegalArgumentException if {@code offset} is negative
     */
    public This offset(final int offset) {
        assertNotClosed(); // the lifecycle error takes precedence over argument validation, as in limit(int)
        N.checkArgNotNegative(offset, cs.offset);
        // The statement and position errors (DELETE, no FROM yet, ...) take precedence over the LIMIT-only dialect advice below.
        checkClauseCanBeAppended(SK.OFFSET);

        if (usesLimitOnlyPagination() && !calledOpSet.contains(SK.LIMIT)) {
            throw new IllegalStateException("'" + SK.OFFSET + "' requires a preceding '" + SK.LIMIT + "' for this SQL dialect; use limit(count, offset)");
        }

        checkIfAlreadyCalled(SK.OFFSET);

        _sb.append(_SPACE_OFFSET_SPACE).append(offset);

        if (usesFetchPagination()) {
            calledOpSet.add(OFFSET_ROWS_SLOT);
            _sb.append(_SPACE_ROWS);
        }

        return self();
    }

    /**
     * Adds an OFFSET ROWS clause (SQL:2008 standard syntax).
     *
     * <p>MySQL/MariaDB and SQLite have no {@code OFFSET ... ROWS} clause, so this method is rejected on those dialects;
     * use {@link #limit(int, int)} there.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderBy("id")
     *                 .offsetRows(20)
     *                 .fetchNextRows(10)
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY id OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY
     * }</pre>
     *
     * @param offset the number of rows to skip
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed; if a preceding qualified JOIN has not been completed with
     *                               {@code on(...)}/{@code using(...)}, on INSERT VALUES, UPDATE, or DELETE statements, if the
     *                               current SELECT segment has no {@code FROM} clause yet, for SQL Server if {@code ORDER BY}
     *                               has not been set, or after {@code FOR UPDATE} has been emitted; if this builder's dialect
     *                               is MySQL/MariaDB or SQLite, which have no {@code OFFSET ... ROWS} clause; or if
     *                               {@code OFFSET} has already been set on this builder (a FETCH-style dialect's
     *                               {@link #limit(int)} and any {@link #fetchFirstRows(int)}/{@link #fetchNextRows(int)} call
     *                               also consume the OFFSET slot)
     * @throws IllegalArgumentException if {@code offset} is negative
     * @see #offset(int)
     * @see #limit(int, int)
     */
    public This offsetRows(final int offset) {
        assertNotClosed(); // the lifecycle error takes precedence over argument validation, as in limit(int)
        N.checkArgNotNegative(offset, cs.offset);
        // The statement and position errors (DELETE, no FROM yet, ...) take precedence over the LIMIT-only dialect advice below.
        checkClauseCanBeAppended(SK.OFFSET);

        if (usesLimitOnlyPagination()) {
            throw new IllegalStateException("'OFFSET ... ROWS' is not supported by this SQL dialect; use limit(count, offset)");
        }

        checkIfAlreadyCalled(SK.OFFSET);
        calledOpSet.add(OFFSET_ROWS_SLOT);

        _sb.append(_SPACE_OFFSET_SPACE).append(offset).append(_SPACE_ROWS);

        return self();
    }

    /**
     * Adds a FETCH NEXT N ROWS ONLY clause (SQL:2008 standard syntax).
     * Calling either {@link #fetchNextRows(int)} or {@link #fetchFirstRows(int)} consumes both
     * FETCH slots and the general row-limit slot; it also closes the OFFSET slot because SQL
     * requires OFFSET to precede FETCH. Call {@link #offsetRows(int)} first when an offset is needed;
     * {@link #offset(int)} is also compatible when this builder uses a FETCH-style dialect. On SQL
     * Server, an omitted offset is rendered as {@code OFFSET 0 ROWS} automatically. MySQL/MariaDB and
     * SQLite have no FETCH clause: there the request is rendered as {@code LIMIT count} (consuming the
     * same slots), and {@link #offsetRows(int)} is rejected, so use {@link #limit(int, int)} when an offset
     * is needed.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderBy("id")
     *                 .offsetRows(0)
     *                 .fetchNextRows(10)
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY id OFFSET 0 ROWS FETCH NEXT 10 ROWS ONLY
     * }</pre>
     *
     * @param count the number of rows to fetch
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code LIMIT}, {@code FETCH NEXT}, or {@code FETCH FIRST}
     *                               has already been set, if a prior offset used limit-style {@code OFFSET n} rather than
     *                               {@code OFFSET n ROWS}, for SQL Server if {@code ORDER BY} has not been set, if a
     *                               preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)},
     *                               on INSERT VALUES, UPDATE, or DELETE statements, if the current SELECT segment has no
     *                               {@code FROM} clause yet, or after {@code FOR UPDATE} has been emitted
     * @throws IllegalArgumentException if {@code count} is negative, or {@code 0} on SQL Server (which requires a FETCH row
     *         count greater than zero)
     * @see #limit(int)
     * @see #limit(int, int)
     */
    public This fetchNextRows(final int count) {
        assertNotClosed(); // the lifecycle error takes precedence over argument validation, as in limit(int)
        N.checkArgNotNegative(count, cs.count);
        checkFetchRowCount(count);
        final boolean offsetAlreadySet = calledOpSet.contains(SK.OFFSET);
        checkExplicitFetchSlotsAvailable(SK.FETCH_NEXT);
        calledOpSet.add(SK.LIMIT);
        calledOpSet.add(SK.FETCH_NEXT);
        calledOpSet.add(SK.FETCH_FIRST);
        calledOpSet.add(SK.OFFSET);

        if (usesLimitOnlyPagination()) {
            _sb.append(_SPACE_LIMIT_SPACE).append(count);

            return self();
        }

        if (_dialectFamily == DialectFamily.SQL_SERVER && !offsetAlreadySet) {
            calledOpSet.add(OFFSET_ROWS_SLOT);
            _sb.append(" OFFSET 0 ROWS");
        }

        _sb.append(" FETCH NEXT ").append(count).append(" ROWS ONLY");

        return self();
    }

    /**
     * Adds a FETCH FIRST N ROWS ONLY clause (SQL standard syntax).
     * Calling either {@link #fetchFirstRows(int)} or {@link #fetchNextRows(int)} consumes both
     * FETCH slots and the general row-limit slot; it also closes the OFFSET slot because SQL
     * requires OFFSET to precede FETCH. Call {@link #offsetRows(int)} first when an offset is needed;
     * {@link #offset(int)} is also compatible when this builder uses a FETCH-style dialect. SQL Server
     * renders this request as {@code OFFSET 0 ROWS FETCH NEXT ...} (or reuses an existing offset),
     * because it supports neither a standalone {@code FETCH FIRST} nor FETCH without OFFSET. MySQL/MariaDB
     * and SQLite have no FETCH clause: there the request is rendered as {@code LIMIT count} (consuming the
     * same slots), and {@link #offsetRows(int)} is rejected, so use {@link #limit(int, int)} when an offset
     * is needed.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .orderBy("id")
     *                 .fetchFirstRows(10)
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY id FETCH FIRST 10 ROWS ONLY
     * }</pre>
     *
     * @param count the number of rows to fetch
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, if {@code LIMIT}, {@code FETCH FIRST}, or {@code FETCH NEXT}
     *                               has already been set, if a prior offset used limit-style {@code OFFSET n} rather than
     *                               {@code OFFSET n ROWS}, for SQL Server if {@code ORDER BY} has not been set, if a
     *                               preceding qualified JOIN has not been completed with {@code on(...)}/{@code using(...)},
     *                               on INSERT VALUES, UPDATE, or DELETE statements, if the current SELECT segment has no
     *                               {@code FROM} clause yet, or after {@code FOR UPDATE} has been emitted
     * @throws IllegalArgumentException if {@code count} is negative, or {@code 0} on SQL Server (which requires a FETCH row
     *         count greater than zero)
     * @see #limit(int)
     * @see #limit(int, int)
     */
    public This fetchFirstRows(final int count) {
        assertNotClosed(); // the lifecycle error takes precedence over argument validation, as in limit(int)
        N.checkArgNotNegative(count, cs.count);
        checkFetchRowCount(count);
        final boolean offsetAlreadySet = calledOpSet.contains(SK.OFFSET);
        checkExplicitFetchSlotsAvailable(SK.FETCH_FIRST);
        calledOpSet.add(SK.LIMIT);
        calledOpSet.add(SK.FETCH_FIRST);
        calledOpSet.add(SK.FETCH_NEXT);
        calledOpSet.add(SK.OFFSET);

        if (usesLimitOnlyPagination()) {
            _sb.append(_SPACE_LIMIT_SPACE).append(count);
        } else if (_dialectFamily == DialectFamily.SQL_SERVER) {
            if (!offsetAlreadySet) {
                calledOpSet.add(OFFSET_ROWS_SLOT);
                _sb.append(" OFFSET 0 ROWS");
            }

            _sb.append(" FETCH NEXT ").append(count).append(" ROWS ONLY");
        } else {
            _sb.append(" FETCH FIRST ").append(count).append(" ROWS ONLY");
        }

        return self();
    }

    /**
     * Whether this builder's dialect (MySQL/MariaDB, SQLite) paginates with {@code LIMIT} only: it has no
     * {@code OFFSET ... ROWS} / {@code FETCH ... ROWS ONLY} clause, and accepts {@code OFFSET} only after a {@code LIMIT}.
     */
    private boolean usesLimitOnlyPagination() {
        return _dialectFamily == DialectFamily.MYSQL || _sqlite;
    }

    /**
     * SQL Server rejects {@code FETCH NEXT 0 ROWS ONLY} (error 10744: the FETCH row count must be greater than zero), so a
     * zero row count cannot be rendered in its OFFSET/FETCH pagination syntax. Checked before any clause slot is claimed.
     *
     * @throws IllegalArgumentException if this is a SQL Server builder and {@code count} is {@code 0}
     */
    private void checkFetchRowCount(final int count) {
        if (count == 0 && _dialectFamily == DialectFamily.SQL_SERVER) {
            throw new IllegalArgumentException("SQL Server requires a FETCH row count greater than 0; use a count of at least 1");
        }
    }

    /**
     * Ensures a JOIN is appended to the FROM portion of a live SELECT segment, before filtering,
     * grouping, ordering, pagination, or row-locking clauses.
     *
     * @throws IllegalStateException if this builder is closed, if a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, if a completed set-operation operand has already been emitted, if there is
     *         no current SELECT segment with a completed {@code FROM} clause, or if a WHERE, GROUP BY, HAVING, ORDER BY,
     *         pagination, or FOR UPDATE clause has already been emitted
     */
    private void checkCanAppendJoin() {
        assertNotClosed();

        if (_joinConditionAllowed) {
            throw new IllegalStateException(
                    "The preceding qualified JOIN must be completed with on(...) or using(...) before another JOIN" + hiddenJoinConnectorHint());
        }

        if (_hasCompletedSetOperation) {
            throw new IllegalStateException("JOIN clauses cannot be added after a completed set-operation operand");
        }

        if (_op != OperationType.QUERY || _isForConditionOnly || !_hasFromBeenSet) {
            throw new IllegalStateException("A JOIN requires a current SELECT segment with a completed FROM clause");
        }

        if (firstCalledClause(0) != null) {
            throw new IllegalStateException("JOIN clauses must be added before WHERE, GROUP BY, HAVING, ORDER BY, pagination, and FOR UPDATE clauses");
        }
    }

    /**
     * Ensures ON/USING is attached once, directly after a JOIN form that supports it.
     *
     * @throws IllegalStateException if this builder is closed, if a completed set-operation operand has already been
     *         emitted, if there is no immediately preceding JOIN that accepts an {@code ON}/{@code USING} connector, or if
     *         a WHERE, GROUP BY, HAVING, ORDER BY, pagination, or FOR UPDATE clause has already been emitted
     */
    private void checkCanAppendJoinCondition() {
        assertNotClosed();

        if (_hasCompletedSetOperation) {
            throw new IllegalStateException("ON/USING cannot be added after a completed set-operation operand");
        }

        if (!_joinConditionAllowed) {
            throw new IllegalStateException("ON/USING requires an immediately preceding JOIN that has no connector yet");
        }

        if (firstCalledClause(0) != null) {
            throw new IllegalStateException("ON/USING must be added before WHERE, GROUP BY, HAVING, ORDER BY, pagination, and FOR UPDATE clauses");
        }
    }

    /**
     * Validates the mutually exclusive row-limit slots before changing any builder state, then runs the
     * completeness checks of {@link #init(boolean)} (only a SELECT or condition-only builder gets this far, and for
     * it init emits nothing). Performing every check first ensures
     * that a rejected pagination call does not poison an otherwise valid builder that the caller may still
     * finish or build.
     *
     * @param requestedFetchSlot the explicit FETCH slot requested by the caller
     * @throws IllegalStateException if the builder is closed, if a preceding qualified JOIN has not been
     *                               completed, if this is an INSERT VALUES, UPDATE, or DELETE statement, if
     *                               the current SELECT segment has no {@code FROM} clause yet, if a LIMIT or
     *                               either FETCH form has already been emitted, if a prior offset did not use
     *                               {@code OFFSET n ROWS} syntax, if {@code FOR UPDATE} has already been
     *                               emitted, or, for SQL Server, if {@code ORDER BY} has not been set
     */
    private void checkExplicitFetchSlotsAvailable(final String requestedFetchSlot) {
        checkClauseCanBeAppended(requestedFetchSlot);

        if (calledOpSet.contains(SK.FETCH_FIRST) || calledOpSet.contains(SK.FETCH_NEXT)) {
            throw new IllegalStateException("A FETCH row-limit clause has already been set and cannot be set again");
        }

        if (calledOpSet.contains(SK.LIMIT)) {
            throw new IllegalStateException("'" + SK.LIMIT + "' has already been set and cannot be combined with '" + requestedFetchSlot + "'");
        }

        if (calledOpSet.contains(SK.OFFSET) && !calledOpSet.contains(OFFSET_ROWS_SLOT)) {
            throw new IllegalStateException("'" + requestedFetchSlot + "' requires OFFSET ROWS syntax; use offsetRows(...) before FETCH");
        }

        init(true);
    }

    /**
     * Runs a structured-clause mutation transactionally. Rendering a column or condition can still
     * reject an unsafe fragment after the clause prefix has been selected, and named-parameter
     * rendering can update several correlated collections. If rendering fails (including by a checked exception that a
     * callback throws sneakily, which is then rethrown unchanged), all builder state that such a mutation can change is
     * restored so the caller may retry with a valid clause. Raw
     * {@link #append(String)} deliberately remains an unstructured escape hatch: the fragment it emits is not wrapped.
     *
     * <p>The mutation may change the SQL buffer {@link #_sb} in any way (including text before its current end); the
     * whole buffer is restored if the mutation fails. This guards only mutations the subclass itself initiates at top
     * level: called nested inside a library clause (for example from an overridden hook such as
     * {@link #appendColumnName(String)}), a later failure of that enclosing clause is undone by truncating the buffer
     * only, so hooks invoked within library clauses must be append-only (see {@link #_sb}).</p>
     *
     * @param mutation the structured-clause rendering operation. It must not be {@code null} or invoke a terminal
     *        operation on this builder while its state is tentative.
     * @return this builder after successful rendering
     * @throws IllegalStateException if this builder is closed
     * @throws IllegalArgumentException if {@code mutation} is {@code null}
     * @throws RuntimeException if {@code mutation} throws an unchecked exception; it is rethrown after the builder state is restored
     * @throws Error if {@code mutation} throws an error; it is rethrown after the builder state is restored
     */
    protected This mutateAtomically(final Runnable mutation) {
        return mutateAtomically(true, mutation);
    }

    /**
     * {@link #mutateAtomically(Runnable)} for the library's own structured-clause mutations. These only append to
     * {@link #_sb} (see the append-only invariant documented there, which also binds overridden hooks such as
     * {@link #appendColumnName(String)} or {@link #appendCondition(Condition)} running inside them), so with
     * {@code mayRewritePrefix == false} the checkpoint records only the buffer length and restores with
     * {@code setLength} (no copy of the SQL built so far per call). The one mutation that splices into the prefix (a
     * {@link Criteria} with a select modifier, see {@link #append(Condition)}) passes {@code true}, and a custom
     * named-parameter handler under {@code NAMED_SQL}, which is handed the live buffer, also forces the full copy.
     *
     * @param mayRewritePrefix whether the mutation may change buffer text before the current end
     * @param mutation the structured-clause rendering operation; must not be {@code null}
     * @return this builder after successful rendering
     * @throws IllegalStateException if this builder is closed
     * @throws IllegalArgumentException if {@code mutation} is {@code null}
     * @throws RuntimeException if {@code mutation} throws an unchecked exception; it is rethrown after the builder state is restored
     * @throws Error if {@code mutation} throws an error; it is rethrown after the builder state is restored
     */
    private This mutateAtomically(final boolean mayRewritePrefix, final Runnable mutation) {
        assertNotClosed();
        N.checkArgNotNull(mutation, cs.mutation);

        // The handler is invoked (with the live buffer) only under NAMED_SQL; the dialect ignores it under every other
        // policy, so a shared dialect carrying a handler must not cost a PSC builder a full copy per clause call.
        final boolean copySql = mayRewritePrefix
                || _sqlPolicy == SqlPolicy.NAMED_SQL && _handlerForNamedParameter != SqlDialect.DEFAULT_NAMED_PARAMETER_HANDLER;
        // Protected callbacks, subclasses and arbitrary token handlers retain the complete state snapshot.
        // Small named-parameter histories are cheaper to copy than to journal a potentially large
        // incoming clause. Empty collections already have allocation-free snapshots. A snapshot
        // here must not suppress an enclosing checkpoint's journal: its successful writes still
        // need to be undone if that enclosing mutation fails later.
        final boolean journalState = !copySql && getClass() == SqlBuilder.class && shouldJournalMutation();
        final MutationJournal journal = journalState ? mutationJournal() : null;
        // Without a journal, an exact SqlBuilder under a positional policy still restores its bindings by length rather
        // than copying them: its mutations only append bindings (the same rule the journal levels rely on). This keeps a
        // builder whose only rollback state is its bindings from allocating a MutationJournal.
        final boolean parametersByLength = !journalState && !copySql && getClass() == SqlBuilder.class && _sqlPolicy != SqlPolicy.NAMED_SQL
                && _sqlPolicy != SqlPolicy.IBATIS_SQL;
        final MutationCheckpoint checkpoint = new MutationCheckpoint(this, copySql, _openMutationCheckpoints > 0,
                journalState ? journal.levels : parametersByLength ? MutationCheckpoint.PARAMETERS_BY_LENGTH : MutationCheckpoint.FLAT_SNAPSHOT);

        if (journalState && journal.open(_aliasPropColumnNameMap) == journal.convertedLevels) {
            // The lowest journaling level: its journal may grow to an eighth of the snapshot that replaces it, but to at least
            // MUTATION_SNAPSHOT_REFERENCE_LIMIT slots (see reserveMutationUndo).
            // An entry takes three slots of a growing list, so a larger journal allocated more than converting it (measured on
            // mid-size IN lists after a SET history).
            journal.budget = (int) Math.min(Integer.MAX_VALUE - 8, Math.max(MUTATION_SNAPSHOT_REFERENCE_LIMIT, journaledStateReferences() / 8));
        }

        _openMutationCheckpoints++;

        try {
            mutation.run();
            return self();
        } catch (final Throwable e) { // NOSONAR - see below
            // Throwable, not RuntimeException | Error: user callbacks run inside the mutation (a named-parameter handler
            // written in Kotlin or with @SneakyThrows, a value's toString under RAW_SQL) can throw a checked exception
            // sneakily, and it must not skip the restore. Precise rethrow keeps the method free of a throws clause.
            checkpoint.restore(this, e);
            throw e;
        } finally {
            _openMutationCheckpoints--;
            if (journalState) {
                journal.close();
            }
        }
    }

    private boolean shouldJournalMutation() {
        if (_sqlPolicy == SqlPolicy.NAMED_SQL || _sqlPolicy == SqlPolicy.IBATIS_SQL) {
            return mutationSnapshotReferences() > MUTATION_SNAPSHOT_REFERENCE_LIMIT;
        }

        // Positional bindings alone need no journal: they roll back by length (see MutationCheckpoint.PARAMETERS_BY_LENGTH).
        // Only named-parameter state or registered aliases, rare under a positional policy, are worth journaling.
        return !hasNoNamedParameterState() || _aliasPropColumnNameMap != null && !_aliasPropColumnNameMap.isEmpty();
    }

    /**
     * The references a flat snapshot of the rollback state holds. Flat map snapshots store both keys and values. Count
     * references, not just bindings: QME placeholders and registered aliases can also contribute state without a value.
     */
    private long mutationSnapshotReferences() {
        return _parameters.size() + journaledStateReferences();
    }

    /** The references of {@link #mutationSnapshotReferences()} in the journaled collections: the parameters roll back by length instead. */
    private long journaledStateReferences() {
        return 2L * N.size(_namedParameterNameOccurrences) + N.size(_generatedNamedParameterNames) + 2L * N.size(_renderedNamedParameterTokens)
                + (_aliasPropColumnNameMap == null ? 0 : 2L * _aliasPropColumnNameMap.size());
    }

    private MutationJournal mutationJournal() {
        if (_mutationJournal == null) {
            _mutationJournal = new MutationJournal();
        }

        return _mutationJournal;
    }

    /** Whether an open checkpoint journals, so every change of the journaled collections must be recorded. */
    private boolean isJournalingMutation() {
        return _mutationJournal != null && _mutationJournal.levels > _mutationJournal.convertedLevels;
    }

    /** Records the written entry's previous value (one undo triple, not a copy of the map); nested successful changes remain available to an outer rollback. */
    private <K, V> void putWithMutationUndo(final Map<K, V> target, final K key, final V value) {
        if (isJournalingMutation()) {
            final V oldValue = target.get(key);
            recordMutationUndo(target, key, oldValue != null || target.containsKey(key) ? oldValue : ABSENT_MUTATION_VALUE);
        }
        target.put(key, value);
    }

    private <T> void addWithMutationUndo(final Set<T> target, final T value) {
        if (isJournalingMutation() && !target.contains(value)) {
            recordMutationUndo(target, value, ABSENT_MUTATION_VALUE);
        }
        target.add(value);
    }

    private void recordMutationUndo(final Object target, final Object key, final Object previousValue) {
        if (reserveMutationUndo(1)) {
            appendMutationUndo(target, key, previousValue);
        }
    }

    /**
     * Makes room for {@code entries} undo triples before any part of one is written, so a failed growth cannot corrupt
     * rollback. A journal that would exceed its {@link MutationJournal#budget} (an eighth of the snapshot that replaces
     * it, but at least {@link #MUTATION_SNAPSHOT_REFERENCE_LIMIT} slots; reached by a large clause after a moderate
     * history) is converted into flat snapshots instead; those already cover the pending change, so nothing is recorded then.
     *
     * @param entries the number of undo triples about to be appended
     * @return whether the caller must append its entries with {@link #appendMutationUndo(Object, Object, Object)}
     */
    private boolean reserveMutationUndo(final int entries) {
        if (!isJournalingMutation()) {
            return false;
        }

        final MutationJournal journal = _mutationJournal;
        final long required = journal.undoSize() + 3L * entries;

        if (required > journal.budget) {
            convertMutationJournalToSnapshots();
            return false;
        }

        if (journal.undo == null) {
            journal.undo = new ArrayList<>();
        }

        journal.undo.ensureCapacity((int) required);
        return true;
    }

    /** Appends one undo triple into space reserved by {@link #reserveMutationUndo(int)}. */
    private void appendMutationUndo(final Object target, final Object key, final Object previousValue) {
        final ArrayList<Object> undo = _mutationJournal.undo;
        undo.add(target);
        undo.add(key);
        undo.add(previousValue);
    }

    private void restoreMutationUndo(final int offset) {
        final ArrayList<Object> undo = _mutationJournal.undo;

        if (undo == null) {
            return;
        }
        for (int i = undo.size() - 3; i >= offset; i -= 3) {
            applyMutationValue(undo.get(i), undo.get(i + 1), undo.get(i + 2));
        }
        if (undo.size() > offset) {
            undo.subList(offset, undo.size()).clear();
        }
    }

    /** Restores the journaled collections to their state when journal level {@code level} was opened. */
    @SuppressWarnings("unchecked")
    private void restoreJournalLevel(final int level) {
        final MutationJournal journal = _mutationJournal;
        final JournalConversion conversion = journal.conversions[level];
        final Object openAliasMap = journal.aliasMaps[level];

        if (conversion == null) {
            restoreMutationUndo(journal.offsets[level]);
            _aliasPropColumnNameMap = (Map<String, Map<String, ColumnInfo>>) openAliasMap;
            return;
        }

        conversion.restoreJournaledState(this);

        if (openAliasMap != conversion.aliasMap) {
            _aliasPropColumnNameMap = conversion.replacedAliasMap(openAliasMap);
        }

        final ArrayList<Object> undo = conversion.undo;

        if (undo != null) {
            for (int i = undo.size() - 3; i >= journal.offsets[level]; i -= 3) {
                final Object target = undo.get(i);

                // The level's alias map was restored as a copy; changes of other alias maps are not part of its state.
                if (target == openAliasMap) {
                    applyMutationValue(_aliasPropColumnNameMap, undo.get(i + 1), undo.get(i + 2));
                } else if (target == _namedParameterNameOccurrences || target == _generatedNamedParameterNames || target == _renderedNamedParameterTokens) {
                    applyMutationValue(target, undo.get(i + 1), undo.get(i + 2));
                }
            }
        }
    }

    /**
     * Stops journaling at every journaling level: a flat snapshot of the journaled collections taken now, together with
     * the journal recorded so far, replaces their journals. A converted level restores that snapshot and then undoes the
     * entries after its own offset, so all levels share one snapshot, and the journal no longer grows. Journal entries
     * only add keys or replace values ({@link #clearWithMutationUndo(Map)} converts instead of journaling a clear), so the
     * restored collections hold exactly the entries they had when the level was opened, in the same relative order within
     * each hash bucket. A hash table that grew meanwhile keeps its larger capacity, so its iteration order can still
     * differ from the one it had then (as after every other rollback of these collections).
     *
     * <p>Taking the snapshot does not change any live state, and the conversion is published only after it is complete:
     * a failure (such as an allocation failure) leaves the journal in place, so every level still restores exactly.</p>
     */
    private void convertMutationJournalToSnapshots() {
        final MutationJournal journal = _mutationJournal;
        final JournalConversion conversion = new JournalConversion(this, journal);

        Arrays.fill(journal.conversions, journal.convertedLevels, journal.levels, conversion);
        journal.convertedLevels = journal.levels;
        // The conversion keeps the entries; the levels opened later journal into a new list.
        journal.undo = null;
    }

    /** Sets {@code key} in a journaled map or set to {@code value}, removing it for the absent marker. */
    @SuppressWarnings({ "rawtypes", "unchecked" })
    private static void applyMutationValue(final Object target, final Object key, final Object value) {
        if (target instanceof final Map map) {
            if (value == ABSENT_MUTATION_VALUE) {
                map.remove(key);
            } else {
                map.put(key, value);
            }
        } else if (value == ABSENT_MUTATION_VALUE) {
            ((Set) target).remove(key);
        } else {
            ((Set) target).add(key);
        }
    }

    /**
     * Clears a journaled map. Its every entry would have to be journaled, so the journal is converted into the flat
     * snapshots instead, which also keep the iteration order that re-inserting the entries one by one could change.
     */
    private void clearWithMutationUndo(final Map<?, ?> target) {
        if (target == null || target.isEmpty()) {
            return; // nothing to clear (a null target is a positional builder's unallocated, empty state)
        }
        if (isJournalingMutation()) {
            convertMutationJournalToSnapshots();
        }
        target.clear();
    }

    /** Clears a journaled set; see {@link #clearWithMutationUndo(Map)}. */
    private void clearWithMutationUndo(final Set<?> target) {
        if (target == null || target.isEmpty()) {
            return;
        }
        if (isJournalingMutation()) {
            convertMutationJournalToSnapshots();
        }
        target.clear();
    }

    /**
     * The undo journal of a builder's open journaled checkpoints (see {@link #mutateAtomically(boolean, Runnable)}): one
     * level per checkpoint, outermost first. The levels live here rather than in linked checkpoints, so the journal never
     * retains a checkpoint and opening a level allocates nothing (except when the nesting first outgrows the per-level
     * arrays, which then grow and are kept). The outermost
     * {@link #convertedLevels} levels hold flat snapshots instead of journal entries (see
     * {@link AbstractQueryBuilder#convertMutationJournalToSnapshots()}); only the levels above them journal.
     */
    private static final class MutationJournal {
        /** The number of open journaled checkpoints. */
        int levels;
        /** The number of outermost open levels converted into snapshots. */
        int convertedLevels;
        /** Per level: the undo size when the level was opened. */
        int[] offsets = new int[4];
        /** Per level: the alias map when the level was opened, restored by reference or snapshotted on conversion. */
        Object[] aliasMaps = new Object[4];
        /** Per converted level: the conversion it restores from (the levels converted together share one). */
        JournalConversion[] conversions = new JournalConversion[4];
        /** Undo triples (target, key, previous value) recorded since the lowest journaling level was opened, or {@code null}. */
        ArrayList<Object> undo;
        /** The undo slots allowed before the journaling levels switch to a snapshot; set when the lowest one opens. */
        int budget;

        int undoSize() {
            return undo == null ? 0 : undo.size();
        }

        /** Opens the level of a new journaled checkpoint and returns its index. */
        int open(final Map<String, Map<String, ColumnInfo>> aliasMap) {
            if (levels == offsets.length) {
                // Allocate every grown array before replacing any, so a failed growth leaves the levels consistent.
                final int[] grownOffsets = Arrays.copyOf(offsets, levels * 2);
                final Object[] grownAliasMaps = Arrays.copyOf(aliasMaps, levels * 2);
                final JournalConversion[] grownConversions = Arrays.copyOf(conversions, levels * 2);
                offsets = grownOffsets;
                aliasMaps = grownAliasMaps;
                conversions = grownConversions;
            }

            offsets[levels] = undoSize();
            aliasMaps[levels] = aliasMap;
            return levels++;
        }

        /** Closes the innermost level; the undo entries are released once no journaling level remains. */
        void close() {
            levels--;
            aliasMaps[levels] = null;
            conversions[levels] = null;

            if (convertedLevels > levels) {
                convertedLevels = levels;
            }

            if (levels == convertedLevels) {
                undo = null;
            }
        }
    }

    /** Merges named-parameter state into this builder's; a {@code null} argument (a positional child's unallocated state) is empty. */
    private void mergeNamedParameterState(final Map<String, Integer> occurrences, final Set<String> names, final Map<String, String> tokens) {
        if (N.notEmpty(occurrences)) {
            final Map<String, Integer> target = writableNamedParameterNameOccurrences();

            for (final Map.Entry<String, Integer> entry : occurrences.entrySet()) {
                putWithMutationUndo(target, entry.getKey(), entry.getValue());
            }
        }
        if (N.notEmpty(names)) {
            final Set<String> target = writableGeneratedNamedParameterNames();

            for (final String name : names) {
                addWithMutationUndo(target, name);
            }
        }
        if (N.notEmpty(tokens)) {
            final Map<String, String> target = writableRenderedNamedParameterTokens();

            for (final Map.Entry<String, String> entry : tokens.entrySet()) {
                putWithMutationUndo(target, entry.getKey(), entry.getValue());
            }
        }
    }

    /**
     * Flat snapshots of the collections a {@link MutationJournal} records the changes of: the named-parameter bookkeeping
     * and the alias map. A checkpoint that does not journal takes them upfront (see {@link MutationCheckpoint}), and a
     * converted journal takes them when it stops journaling (see {@link JournalConversion}).
     */
    private static class JournaledStateSnapshot {
        static final Object[] EMPTY_SNAPSHOT = new Object[0];

        private final Object[] namedParameterNameOccurrences;
        private final Object[] generatedNamedParameterNames;
        private final Object[] renderedNamedParameterTokens;
        private final Object[] aliasPropColumnNameMap;

        /**
         * Captures the journaled collections of {@code builder}.
         *
         * @param builder the builder to capture, or {@code null} to capture nothing (a checkpoint restoring them through its journal level)
         * @param aliasMap the builder's alias map, which is captured as well (unless {@code builder} is {@code null})
         */
        JournaledStateSnapshot(final AbstractQueryBuilder<?> builder, final Map<?, ?> aliasMap) {
            namedParameterNameOccurrences = builder == null ? null : snapshot(builder._namedParameterNameOccurrences);
            generatedNamedParameterNames = builder == null ? null : snapshot(builder._generatedNamedParameterNames);
            renderedNamedParameterTokens = builder == null ? null : snapshot(builder._renderedNamedParameterTokens);
            aliasPropColumnNameMap = builder == null || aliasMap == null ? null : snapshot(aliasMap);
        }

        /** Restores the captured collections into {@code builder}; the alias map is replaced by a new map (or {@code null}). */
        final void restoreJournaledState(final AbstractQueryBuilder<?> builder) {
            restore(builder._namedParameterNameOccurrences, namedParameterNameOccurrences);
            restore(builder._generatedNamedParameterNames, generatedNamedParameterNames);
            restore(builder._renderedNamedParameterTokens, renderedNamedParameterTokens);
            builder._aliasPropColumnNameMap = restoredMap(aliasPropColumnNameMap);
        }

        /** A new map holding the snapshot of an alias map, or {@code null} for none. */
        static Map<String, Map<String, ColumnInfo>> restoredMap(final Object[] snapshot) {
            if (snapshot == null) {
                return null;
            }
            final Map<String, Map<String, ColumnInfo>> result = new HashMap<>();
            restore(result, snapshot);
            return result;
        }

        // Checkpoints are read once, only on failure: flat snapshots avoid allocating a second
        // hash table and one node per entry on every successful clause. Copy keys AND values;
        // saving Map.Entry instances would retain live nodes whose values can subsequently change.
        static Object[] snapshot(final Map<?, ?> values) {
            if (values == null || values.isEmpty()) {
                return EMPTY_SNAPSHOT;
            }
            final Object[] result = new Object[values.size() * 2];
            int i = 0;
            for (final Map.Entry<?, ?> entry : values.entrySet()) {
                result[i++] = entry.getKey();
                result[i++] = entry.getValue();
            }
            return result;
        }

        static Object[] snapshot(final Collection<?> values) {
            return values == null || values.isEmpty() ? EMPTY_SNAPSHOT : values.toArray();
        }

        // A null target is a positional builder's named-parameter collection that is still unallocated: it was null (empty)
        // when the snapshot was taken as well, since an allocated collection is never released, so there is nothing to restore.
        @SuppressWarnings("unchecked")
        static <K, V> void restore(final Map<K, V> target, final Object[] values) {
            if (target == null) {
                return;
            }

            target.clear();
            for (int i = 0; i < values.length; i += 2) {
                target.put((K) values[i], (V) values[i + 1]);
            }
        }

        @SuppressWarnings("unchecked")
        static <T> void restore(final Collection<T> target, final Object[] values) {
            if (target == null) {
                return;
            }

            target.clear();
            for (final Object value : values) {
                target.add((T) value);
            }
        }
    }

    /**
     * A journal converted into a flat snapshot (see {@link #convertMutationJournalToSnapshots()}): the journaled
     * collections when the conversion happened, and the journal entries recorded before it.
     */
    private static final class JournalConversion extends JournaledStateSnapshot {
        /** The journal of the converted levels, frozen at the conversion, or {@code null} if none was recorded. */
        final ArrayList<Object> undo;
        /** The alias map that was current at the conversion, which the snapshot holds. */
        final Object aliasMap;
        /**
         * The other alias maps the converted levels were opened with (replaced before the conversion), each followed by
         * its snapshot; or {@code null}.
         */
        private final Object[] replacedAliasMaps;

        JournalConversion(final AbstractQueryBuilder<?> builder, final MutationJournal journal) {
            super(builder, builder._aliasPropColumnNameMap);
            undo = journal.undo;
            aliasMap = builder._aliasPropColumnNameMap;
            Object[] replaced = null;
            int size = 0;

            for (int level = journal.convertedLevels; level < journal.levels; level++) {
                final Object openAliasMap = journal.aliasMaps[level];

                if (openAliasMap != null && openAliasMap != aliasMap && indexOf(replaced, size, openAliasMap) < 0) {
                    replaced = replaced == null ? new Object[4] : size == replaced.length ? Arrays.copyOf(replaced, size * 2) : replaced;
                    replaced[size++] = openAliasMap;
                    replaced[size++] = snapshot((Map<?, ?>) openAliasMap);
                }
            }

            replacedAliasMaps = replaced;
        }

        /** A new map holding the snapshot of {@code openAliasMap}, a replaced alias map of a converted level; {@code null} for none. */
        Map<String, Map<String, ColumnInfo>> replacedAliasMap(final Object openAliasMap) {
            return openAliasMap == null ? null
                    : restoredMap((Object[]) replacedAliasMaps[indexOf(replacedAliasMaps, replacedAliasMaps.length, openAliasMap) + 1]);
        }

        private static int indexOf(final Object[] replaced, final int size, final Object aliasMap) {
            for (int i = 0; i < size; i += 2) {
                if (replaced[i] == aliasMap) {
                    return i;
                }
            }
            return -1;
        }
    }

    /** Snapshot of the mutable state touched while initializing or rendering a structured clause. */
    private static final class MutationCheckpoint extends JournaledStateSnapshot {
        /** The buffer length at capture: an append-only mutation is undone by truncating back to it. */
        private final int sqlLength;
        /** The full SQL text at capture, taken only when the mutation may rewrite text before {@link #sqlLength}. */
        private final String sql;
        /** Whether another checkpoint of the same builder was open at capture (this one runs nested inside it). */
        private final boolean nested;
        /** {@link #journalLevel} of a checkpoint that takes flat snapshots of the bindings and the journaled collections. */
        static final int FLAT_SNAPSHOT = -1;
        /** {@link #journalLevel} of a checkpoint that takes flat snapshots of the journaled collections but restores the bindings by length. */
        static final int PARAMETERS_BY_LENGTH = -2;

        /**
         * This checkpoint's level in the builder's {@link MutationJournal}, or {@link #FLAT_SNAPSHOT} /
         * {@link #PARAMETERS_BY_LENGTH} when it takes flat snapshots.
         */
        private final int journalLevel;
        private final int parameterSize;
        private final Object[] parameters;
        private final Object[] calledOperations;
        private final OperationType operation;
        private final Class<?> entityClass;
        private final BeanInfo entityInfo;
        private final ImmutableMap<String, ColumnInfo> propColumnNameMap;
        private final Collection<String> propOrColumnNames;
        private final Map<String, String> propOrColumnNameAliases;
        private final List<Selection> multiSelects;
        private final Map<String, Object> props;
        private final Collection<Map<String, Object>> propsList;
        private final String tableName;
        private final String tableAlias;
        private final String selectModifier;
        private final int selectKeywordEndIdx;
        private final int firstSelectKeywordEndIdx;
        private final boolean hasGeneratedParameterPlaceholder;
        private final boolean hasFromBeenSet;
        private final boolean joinConditionAllowed;
        private final boolean joinConnectorHiddenByLoneCarriageReturn;
        private final boolean hasCompletedSetOperation;
        private final boolean hasSetOperation;
        private final boolean setListStarted;

        /**
         * Captures a snapshot of the mutable state that structured-clause rendering may change. The SQL text is copied
         * only when {@code mayRewritePrefix} is set: a copy per clause call is O(SQL built so far), which made every
         * clause after a wide select list or a large batch INSERT pay for the whole buffer, while a truncation to the
         * recorded length is an exact restore for the append-only mutations.
         *
         * @param builder the builder whose state is captured
         * @param mayRewritePrefix whether the mutation may change buffer text before the current end, so the full SQL text is copied
         * @param nested whether this checkpoint opens inside another open checkpoint of the same builder
         * @param journalLevel the journal level this checkpoint opens, or {@link #FLAT_SNAPSHOT} to take flat snapshots of the
         *        collections, or {@link #PARAMETERS_BY_LENGTH} to take them of every collection but the append-only bindings
         */
        MutationCheckpoint(final AbstractQueryBuilder<?> builder, final boolean mayRewritePrefix, final boolean nested, final int journalLevel) {
            super(journalLevel >= 0 ? null : builder, builder._aliasPropColumnNameMap);
            sqlLength = builder._sb.length();
            sql = mayRewritePrefix ? builder._sb.toString() : null;
            this.nested = nested;
            this.journalLevel = journalLevel;
            parameterSize = builder._parameters.size();
            parameters = journalLevel == FLAT_SNAPSHOT ? snapshot(builder._parameters) : null;
            calledOperations = snapshot(builder.calledOpSet);
            operation = builder._op;
            entityClass = builder._entityClass;
            entityInfo = builder._entityInfo;
            propColumnNameMap = builder._propColumnNameMap;
            propOrColumnNames = builder._propOrColumnNames;
            propOrColumnNameAliases = builder._propOrColumnNameAliases;
            multiSelects = builder._multiSelects;
            props = builder._props;
            propsList = builder._propsList;
            tableName = builder._tableName;
            tableAlias = builder._tableAlias;
            selectModifier = builder._selectModifier;
            selectKeywordEndIdx = builder._selectKeywordEndIdx;
            firstSelectKeywordEndIdx = builder._firstSelectKeywordEndIdx;
            hasGeneratedParameterPlaceholder = builder._hasGeneratedParameterPlaceholder;
            hasFromBeenSet = builder._hasFromBeenSet;
            joinConditionAllowed = builder._joinConditionAllowed;
            joinConnectorHiddenByLoneCarriageReturn = builder._joinConnectorHiddenByLoneCarriageReturn;
            hasCompletedSetOperation = builder._hasCompletedSetOperation;
            hasSetOperation = builder._hasSetOperation;
            setListStarted = builder._setListStarted;
        }

        /**
         * Restores the captured snapshot into the given builder, discarding every mutation made since capture.
         *
         * @param builder the builder the snapshot was captured from
         * @param failure the exception that aborted the mutation; receives a suppressed {@link IllegalStateException}
         *        if the SQL text cannot be restored (only from the outermost checkpoint, see {@link #nested})
         */
        void restore(final AbstractQueryBuilder<?> builder, final Throwable failure) {
            if (sql == null) {
                if (builder._sb.length() >= sqlLength) {
                    builder._sb.setLength(sqlLength);
                } else if (!nested) {
                    // The append-only invariant of _sb was broken (e.g. by an overridden hook): the text before
                    // sqlLength is gone, and setLength would pad the SQL with '\0's. Leave it as it is and report.
                    // A nested checkpoint leaves the text to the enclosing one instead: a full-copy checkpoint restores
                    // it exactly, and a truncating one applies this same test to its own (never later) start, so the
                    // failure is reported once, by the outermost checkpoint, and only if the text is really lost.
                    failure.addSuppressed(new IllegalStateException(
                            "Cannot restore the SQL text after a failed mutation: the buffer was shortened from " + sqlLength + " to " + builder._sb.length()
                                    + " characters, but a structured-clause mutation may only append to it (see AbstractQueryBuilder._sb)"));
                }
            } else {
                builder._sb.setLength(0);
                builder._sb.append(sql);
            }

            if (journalLevel >= 0) {
                if (builder._parameters.size() > parameterSize) {
                    builder._parameters.subList(parameterSize, builder._parameters.size()).clear();
                }
                builder.restoreJournalLevel(journalLevel);
            } else {
                if (parameters != null) {
                    restore(builder._parameters, parameters);
                } else if (builder._parameters.size() > parameterSize) {
                    builder._parameters.subList(parameterSize, builder._parameters.size()).clear();
                }
                restoreJournaledState(builder);
            }
            restore(builder.calledOpSet, calledOperations);
            builder._op = operation;
            builder._entityClass = entityClass;
            builder._entityInfo = entityInfo;
            builder._propColumnNameMap = propColumnNameMap;
            builder._propOrColumnNames = propOrColumnNames;
            builder._propOrColumnNameAliases = propOrColumnNameAliases;
            builder._multiSelects = multiSelects;
            builder._props = props;
            builder._propsList = propsList;
            builder._tableName = tableName;
            builder._tableAlias = tableAlias;
            builder._selectModifier = selectModifier;
            builder._selectKeywordEndIdx = selectKeywordEndIdx;
            builder._firstSelectKeywordEndIdx = firstSelectKeywordEndIdx;
            builder._hasGeneratedParameterPlaceholder = hasGeneratedParameterPlaceholder;
            builder._hasFromBeenSet = hasFromBeenSet;
            builder._joinConditionAllowed = joinConditionAllowed;
            builder._joinConnectorHiddenByLoneCarriageReturn = joinConnectorHiddenByLoneCarriageReturn;
            builder._hasCompletedSetOperation = hasCompletedSetOperation;
            builder._hasSetOperation = hasSetOperation;
            builder._setListStarted = setListStarted;
        }
    }

    /**
     * Validates and records that the given clause keyword has been emitted, and throws if it was
     * already recorded or would be emitted outside SQL clause order. Validation is performed before
     * mutating the recorded-clause set, so a rejected call does not poison the builder.
     * Used by clause methods (e.g. {@code WHERE}, {@code GROUP BY}, {@code HAVING}, {@code ORDER BY},
     * {@code LIMIT}, {@code OFFSET}) that may appear at most once per query segment (a set operation starts a new segment).
     * Recording {@code ORDER BY} in a statement that contains a set operation also clears the table alias, so the sort
     * keys of the combined result are not qualified with the alias of the last operand's {@code FROM}, and resolves a sort
     * key equal to a result-column label of the first {@code SELECT} ({@code ... AS label}) to that label.
     *
     * @param op the clause keyword that is being emitted (e.g. {@link SK#WHERE}, {@link SK#GROUP_BY})
     * @throws IllegalStateException if the builder is closed, a preceding qualified JOIN has not been
     *                               completed, {@code op} is not valid for the current statement type or
     *                               dialect (any clause on an INSERT VALUES statement, GROUP BY/HAVING or
     *                               OFFSET/FETCH on UPDATE/DELETE, LIMIT on UPDATE/DELETE for a FETCH-style dialect,
     *                               FOR UPDATE on a non-SELECT or condition-only builder, SQL Server pagination
     *                               without ORDER BY),
     *                               a SELECT clause is requested before FROM, WHERE/GROUP BY/HAVING is
     *                               requested after a completed set-operation operand, WHERE is requested after
     *                               the predicate rendered by a condition-only builder, an earlier SQL clause
     *                               is requested after a later one, {@code op} has already been recorded, or
     *                               the statement prefix cannot be rendered (see {@link #init(boolean)});
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    protected void checkIfAlreadyCalled(final String op) {
        checkClauseCanBeAppended(op);

        if (calledOpSet.contains(op)) {
            throw new IllegalStateException("'" + op + "' has already been set and cannot be set again");
        }

        // UPDATE and DELETE prefixes are emitted lazily. Initialize only after every side-effect-free
        // placement/duplicate check, and reserve the slot only after initialization succeeds.
        init(true);
        calledOpSet.add(op);

        // ORDER BY after a set operation sorts the combined result: the alias of the last operand's
        // FROM (e.g. unionSelect(...).from(entityClass, alias)) must not qualify its columns.
        if (_hasSetOperation && SK.ORDER_BY.equals(op)) {
            _tableAlias = null;
            _aliasPropColumnNameMap = null;

            // The combined result's columns are named by the FIRST SELECT's labels ("first_name AS \"firstName\""), and an
            // ORDER BY of a compound query may only name result columns: "ORDER BY first_name" is rejected by PostgreSQL,
            // MySQL, Oracle and SQL Server. So a sort key equal to such a label resolves to that label; any other key
            // resolves as before (an unlabelled item's result column is the rendered column itself).
            final Map<String, ColumnInfo> resultColumns = firstOperandResultColumns();

            if (resultColumns != null) {
                if (_propColumnNameMap != null) {
                    for (final Map.Entry<String, ColumnInfo> entry : _propColumnNameMap.entrySet()) {
                        resultColumns.putIfAbsent(entry.getKey(), entry.getValue());
                    }
                }

                _propColumnNameMap = ImmutableMap.wrap(resultColumns);
            }
        }
    }

    /**
     * Reads the result-column labels of this compound query's first SELECT from its emitted select list: every top-level
     * item that ends in {@code AS label} maps the label's text (without its identifier quotes) to the label as emitted.
     *
     * @return a new mutable map from label text to the emitted label, or {@code null} if the first SELECT emitted no label
     */
    private Map<String, ColumnInfo> firstOperandResultColumns() {
        if (_firstSelectKeywordEndIdx < 0 || _firstSelectKeywordEndIdx > _sb.length()) {
            return null;
        }

        Map<String, ColumnInfo> result = null;
        String last = null;
        String beforeLast = null;
        int depth = 0;
        int distinctFromPrefix = 0;
        boolean afterQualificationDot = false;
        String adjacentUnqualifiedToken = null;

        for (final String token : _tokenizer.tokenize(projectionForLabelScan())) {
            if (token.isBlank()) {
                adjacentUnqualifiedToken = null;
                continue;
            }

            if (SK.PARENTHESIS_L.equals(token)) {
                depth++;
            } else if (SK.PARENTHESIS_R.equals(token)) {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && (SK.COMMA.equals(token) || SK.FROM.equalsIgnoreCase(token) && distinctFromPrefix != 3)) {
                if (last != null && SK.AS.equalsIgnoreCase(beforeLast)) {
                    if (result == null) {
                        result = N.newHashMap();
                    }

                    // Undo only the extra escaping introduced by projectionForLabelScan (which doubles backslashes
                    // inside both double-quoted and backtick-quoted identifiers on every non-MySQL dialect).
                    final char labelQuote = last.charAt(0);
                    final String label = _dialectFamily != DialectFamily.MYSQL && (labelQuote == '"' || labelQuote == '`') && last.indexOf('\\') >= 0
                            ? last.replace("\\\\", "\\")
                            : last;
                    result.putIfAbsent(unquoteResultColumnLabel(label), new ColumnInfo(label, false));
                }

                if (!SK.COMMA.equals(token)) {
                    break; // the FROM that ends the select list
                }

                last = null;
                beforeLast = null;
                distinctFromPrefix = 0;
                afterQualificationDot = false;
                adjacentUnqualifiedToken = null;
                continue;
            }

            if (depth != 0) {
                distinctFromPrefix = 0;
                afterQualificationDot = false;
                adjacentUnqualifiedToken = null;
            } else if (!token.startsWith("/*")) {
                // Retained comments separate operator words, but keep their existing effect on AS/label tracking below.
                final boolean qualifiedToken = afterQualificationDot;
                distinctFromPrefix = afterQualificationDot ? 0 : advanceDistinctFromPrefix(distinctFromPrefix, token);
                int end = token.length();

                while (end > 0 && Character.isWhitespace(token.charAt(end - 1))) {
                    end--;
                }

                // A decimal point qualifies nothing, including when a configured separator splits "1." into "1", ".".
                // Only adjacent unqualified digits may join a separate dot; whitespace/comments and q.1. cannot do so.
                afterQualificationDot = end > 0 && token.charAt(end - 1) == '.' && (qualifiedToken || !isDecimalIntegerToken(token, end - 1) && !(end == 1
                        && adjacentUnqualifiedToken != null && isDecimalIntegerToken(adjacentUnqualifiedToken, adjacentUnqualifiedToken.length())));
                adjacentUnqualifiedToken = qualifiedToken ? null : token;
            } else {
                adjacentUnqualifiedToken = null;
            }

            beforeLast = last;
            last = token;
        }

        return result;
    }

    /** Tracks IS, IS NOT, then IS [NOT] DISTINCT; a following FROM belongs to the expression. */
    private static int advanceDistinctFromPrefix(int prefix, final String token) {
        // Configured separators may combine operator words into one token. Only whole keyword sequences qualify;
        // quoted/qualified identifiers and arbitrary SQL tokens reset the prefix without parsing their contents.
        for (int start = 0, length = token.length(); start < length;) {
            if (SqlParser.isTokenWhitespace(token.charAt(start))) {
                start++;
                continue;
            }

            int end = start + 1;

            while (end < length && end - start <= DISTINCT.length() && !SqlParser.isTokenWhitespace(token.charAt(end))) {
                end++;
            }

            final int wordLength = end - start;

            if (wordLength == 2 && token.regionMatches(true, start, "IS", 0, 2)) {
                prefix = 1;
            } else if (prefix == 1 && wordLength == 3 && token.regionMatches(true, start, "NOT", 0, 3)) {
                prefix = 2;
            } else if ((prefix == 1 || prefix == 2) && wordLength == 8 && token.regionMatches(true, start, DISTINCT, 0, 8)) {
                prefix = 3;
            } else {
                return 0;
            }

            start = end;
        }

        return prefix;
    }

    /** Recognizes the integer part before a decimal point, including a sign combined by a configured separator. */
    private static boolean isDecimalIntegerToken(final String token, final int end) {
        if (end == 0) {
            return false;
        }

        final int start = token.charAt(0) == '+' || token.charAt(0) == '-' ? 1 : 0;

        if (start == end) {
            return false;
        }

        for (int i = start; i < end; i++) {
            final char ch = token.charAt(i);

            if (ch < '0' || ch > '9') {
                return false;
            }
        }

        return true;
    }

    /**
     * Keeps literal contents out of the tokenizer used to discover compound result labels.
     * A dollar-quoted body may contain commas, FROM or a full AS clause. Standard string literals
     * can also end in a backslash which the general-purpose tokenizer reads as an escape.
     */
    private String projectionForLabelScan() {
        final String projection = _sb.substring(_firstSelectKeywordEndIdx, firstOperandProjectionEnd());
        final boolean dollarQuotes = _dollarQuotes && SqlParser.containsDollarQuoteOpener(projection, _h2);
        final boolean standardStrings = _dialectFamily != DialectFamily.MYSQL && projection.indexOf('\\') >= 0;

        if (!dollarQuotes && !standardStrings) {
            return projection;
        }

        final FragmentScan scan = scanContext(projection);
        final LexicalReading reading = dollarQuotes ? LexicalReading.DOLLAR_QUOTES_ONLY[0] : LexicalReading.STANDARD_ONLY[0];
        StringBuilder masked = null;
        int copied = 0;

        for (int i = 0, len = projection.length(); i < len; i++) {
            final int next = skipScannedQuotedOrComment(projection, i, reading, scan);
            if (next != i) {
                final char ch = projection.charAt(i);
                if (ch == '$' || ch == '\'' && standardStrings) {
                    if (masked == null) {
                        masked = new StringBuilder();
                    }

                    masked.append(projection, copied, i).append("''");
                    copied = next;
                } else if (standardStrings && (ch == '"' || ch == '`') && projection.indexOf('\\', i, next) >= 0) {
                    // Escape every backslash for the generic tokenizer, including those before
                    // doubled quotes. The consumer restores the emitted label before recording it.
                    if (masked == null) {
                        masked = new StringBuilder();
                    }
                    masked.append(projection, copied, i).append(projection.substring(i, next).replace("\\", "\\\\"));
                    copied = next;
                }
                i = next - 1;
            } else if (isHashPairToken(projection, i, reading)) {
                i++;
            }
        }

        return masked == null ? projection : masked.append(projection, copied, projection.length()).toString();
    }

    /**
     * Bounds ordinary first-operand projections before copying/tokenizing them. Only the default separators and a
     * context-independent prefix are eligible: comments, string literals, subscripts, escapes and custom separators
     * retain the complete input and its existing lexical behavior. In particular this is not a replacement SQL lexer.
     * A late fallback or an absent boundary can require one extra linear scan; this is an accepted cost of the shortcut.
     */
    private int firstOperandProjectionEnd() {
        final int length = _sb.length();

        if (_tokenizer.tokenizerConfig() != SqlParser.tokenizer().tokenizerConfig()) {
            return length;
        }

        int depth = 0;
        char quote = 0;

        for (int i = _firstSelectKeywordEndIdx; i < length; i++) {
            final char ch = _sb.charAt(i);

            // These characters can make an earlier token depend on later text or on contextual parser state.
            if (ch >= 128 || ch == '\\' || ch == '\'' || ch == '#' || ch == '[' || ch == '$' || ch == '-' || ch == '/') {
                return length;
            }

            if (quote != 0) {
                if (ch == quote) {
                    if (i + 1 < length && _sb.charAt(i + 1) == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (ch == '"' || ch == '`') {
                quote = ch;
            } else if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                if (--depth < 0) {
                    return length;
                }
            } else if (depth == 0 && (ch == 'F' || ch == 'f') && i > _firstSelectKeywordEndIdx && SqlParser.isTokenWhitespace(_sb.charAt(i - 1))
                    && i + 4 < length && (_sb.charAt(i + 1) | 0x20) == 'r' && (_sb.charAt(i + 2) | 0x20) == 'o' && (_sb.charAt(i + 3) | 0x20) == 'm'
                    && SqlParser.isTokenWhitespace(_sb.charAt(i + 4))) {
                if (hasDistinctBeforeFrom(i)) {
                    // The token consumer distinguishes IS [NOT] DISTINCT FROM from the clause. Retain its complete
                    // input here instead of duplicating that grammar (a false positive only forfeits this shortcut).
                    // Custom configurations, comment syntax and non-ASCII text already force fallback before this
                    // point; that is why combined operator tokens, retained comments and Unicode folds need no
                    // separate handling in the backward check.
                    return length;
                }

                // The complete FROM token and its preceding context are identical to the full input. Nothing after
                // this built-in whitespace boundary can affect them, and the consuming loop stops at this FROM.
                return i + 4;
            }
        }

        return length;
    }

    /**
     * Conservative ASCII check used only at a top-level, unquoted FROM bounded by built-in whitespace. The caller has
     * already required the default tokenizer configuration and excluded comment syntax and non-ASCII text in the prefix.
     * With those preconditions, skipping the consumer's ignorable whitespace exposes any DISTINCT that can keep the
     * operator prefix active. This checks a superset of IS [NOT] DISTINCT FROM; it does not require IS or NOT to be present.
     */
    private boolean hasDistinctBeforeFrom(final int fromIndex) {
        int end = fromIndex;

        // The consumer also ignores standalone isBlank() tokens, including ASCII control whitespace that is not a
        // built-in separator. Skip it conservatively here; an opaque token can only cause an unnecessary fallback.
        while (end > _firstSelectKeywordEndIdx && Character.isWhitespace(_sb.charAt(end - 1))) {
            end--;
        }

        final int start = end - DISTINCT.length();

        if (start < _firstSelectKeywordEndIdx || start > _firstSelectKeywordEndIdx && !Character.isWhitespace(_sb.charAt(start - 1))) {
            return false;
        }

        for (int i = 0; i < DISTINCT.length(); i++) {
            if ((_sb.charAt(start + i) | 0x20) != (DISTINCT.charAt(i) | 0x20)) {
                return false;
            }
        }

        return true;
    }

    private String unquoteResultColumnLabel(final String label) {
        final int len = label.length();

        if (len >= 2 && label.charAt(0) == _identifierQuote && label.charAt(len - 1) == _identifierQuote) {
            if (label.indexOf(_identifierQuote, 1) == len - 1) {
                return label.substring(1, len - 1); // no doubled quote inside: nothing to un-double
            }

            final String quote = String.valueOf(_identifierQuote);
            return label.substring(1, len - 1).replace(quote + quote, quote);
        }

        return label;
    }

    /**
     * Checks the structural position of a clause without changing builder state. SQL pagination has
     * dialect-dependent internal ordering, so LIMIT/OFFSET/FETCH are treated as one terminal family;
     * their mutual-exclusion and ordering rules remain with the pagination methods themselves.
     */
    private void checkClauseCanBeAppended(final String op) {
        checkClauseCanBeAppended(op, false);
    }

    /**
     * Checks the structural position of a clause without changing builder state.
     * {@code orderByCarriedByCriteria} marks a pagination slot pre-validated on behalf of a {@link Criteria}
     * that carries its own ORDER BY: that ORDER BY renders before the criteria's LIMIT, so it satisfies
     * SQL Server's OFFSET/FETCH prerequisite even though this side-effect-free pre-validation has not yet
     * recorded it in {@code calledOpSet}.
     *
     * @throws IllegalStateException if the builder is closed, a preceding qualified JOIN has not been completed,
     *         {@code op} is not valid for the current statement type or dialect, a SELECT clause is requested
     *         before FROM, WHERE/GROUP BY/HAVING is requested after a completed set-operation operand, WHERE is
     *         requested after the predicate rendered by a condition-only builder, or an earlier SQL clause is
     *         requested after a later one
     */
    private void checkClauseCanBeAppended(final String op, final boolean orderByCarriedByCriteria) {
        assertNotClosed();

        if (_joinConditionAllowed) {
            throw new IllegalStateException(
                    "The preceding qualified JOIN must be completed with on(...) or using(...) before '" + op + "'" + hiddenJoinConnectorHint());
        }

        if (_op == OperationType.ADD) {
            throw new IllegalStateException("'" + op + "' cannot be added to an INSERT VALUES statement");
        }

        if (_op == OperationType.UPDATE || _op == OperationType.DELETE) {
            if (SK.GROUP_BY.equals(op) || SK.HAVING.equals(op)) {
                throw new IllegalStateException("'" + op + "' is only valid for SELECT queries");
            }

            if (SK.OFFSET.equals(op) || SK.FETCH_FIRST.equals(op) || SK.FETCH_NEXT.equals(op) || (SK.LIMIT.equals(op) && usesFetchPagination())) {
                throw new IllegalStateException("'" + op + "' pagination is not valid for " + _op + " statements in this SQL dialect");
            }
        }

        // SQL Server's OFFSET/FETCH grammar is part of ORDER BY. Enforce that prerequisite for
        // every public route into the pagination renderer: LIMIT is translated to OFFSET/FETCH for
        // this dialect, while OFFSET and the explicit FETCH methods arrive under their own slots.
        // Oracle and DB2 also use FETCH syntax but do not share this SQL Server-only restriction.
        if (_dialectFamily == DialectFamily.SQL_SERVER && (SK.LIMIT.equals(op) || SK.OFFSET.equals(op) || SK.FETCH_FIRST.equals(op) || SK.FETCH_NEXT.equals(op))
                && !calledOpSet.contains(SK.ORDER_BY) && !orderByCarriedByCriteria) {
            throw new IllegalStateException("SQL Server OFFSET/FETCH pagination requires an ORDER BY clause");
        }

        if (SK.FOR_UPDATE.equals(op) && (_op != OperationType.QUERY || _isForConditionOnly)) {
            throw new IllegalStateException("'" + SK.FOR_UPDATE + "' is only valid for SELECT queries");
        }

        // SQL Server locks rows through table hints (WITH (UPDLOCK)) and SQLite locks the whole database: neither parses FOR UPDATE.
        if (SK.FOR_UPDATE.equals(op) && (_dialectFamily == DialectFamily.SQL_SERVER || _sqlite)) {
            throw new IllegalStateException("'" + SK.FOR_UPDATE + "' is not supported by this SQL dialect");
        }

        if (SK.WHERE.equals(op) && calledOpSet.contains(CONDITION_ONLY_PREDICATE_SLOT)) {
            throw new IllegalStateException(
                    "'" + SK.WHERE + "' cannot follow the predicate rendered by a condition-only builder; combine predicates with Filters.and(...)/or(...)");
        }

        if (_hasCompletedSetOperation && (SK.WHERE.equals(op) || SK.GROUP_BY.equals(op) || SK.HAVING.equals(op))) {
            throw new IllegalStateException("'" + op + "' cannot be added after a completed set-operation operand");
        }

        if (_op == OperationType.QUERY && !_isForConditionOnly && !_hasFromBeenSet && !_hasCompletedSetOperation) {
            throw new IllegalStateException("'" + op + "' requires a current SELECT segment with a completed FROM clause");
        }

        final String laterClause = findAlreadyEmittedLaterClause(op);

        if (laterClause != null) {
            throw new IllegalStateException("'" + op + "' must be added before '" + laterClause + "'");
        }
    }

    /**
     * Returns the first already-emitted clause that {@code op} must precede in SQL clause order, or
     * {@code null} when {@code op} may be appended at the current position. Pagination clauses are one
     * terminal family whose internal ordering is enforced by the pagination methods themselves.
     */
    private String findAlreadyEmittedLaterClause(final String op) {
        if (SK.WHERE.equals(op)) {
            return firstCalledClause(1);
        } else if (SK.GROUP_BY.equals(op)) {
            return firstCalledClause(2);
        } else if (SK.HAVING.equals(op)) {
            return firstCalledClause(3);
        } else if (SK.ORDER_BY.equals(op)) {
            return firstCalledClause(4);
        } else if (SK.LIMIT.equals(op) || SK.OFFSET.equals(op) || SK.FETCH_FIRST.equals(op) || SK.FETCH_NEXT.equals(op)) {
            return calledOpSet.contains(SK.FOR_UPDATE) ? SK.FOR_UPDATE : null;
        }

        return null;
    }

    // One shared order avoids allocating a varargs array at every clause check. Pagination
    // retains its dialect-specific rules; this order only identifies an already-emitted later clause.
    private static final String[] CLAUSE_ORDER = { SK.WHERE, SK.GROUP_BY, SK.HAVING, SK.ORDER_BY, SK.LIMIT, SK.OFFSET, SK.FETCH_FIRST, SK.FETCH_NEXT,
            SK.FOR_UPDATE };

    /** Returns the first recorded clause at or after the given index in SQL clause order. */
    private String firstCalledClause(final int firstIndex) {
        for (int i = firstIndex; i < CLAUSE_ORDER.length; i++) {
            final String clause = CLAUSE_ORDER[i];
            if (calledOpSet.contains(clause)) {
                return clause;
            }
        }

        return null;
    }

    /**
     * Atomically reserves clause slots that must be emitted together. All conflicts are checked before
     * any slot is added, so a rejected combined clause does not leave the builder in a partially changed
     * state.
     *
     * @param ops the clause keywords to reserve
     * @throws IllegalStateException if any requested clause has already been emitted or cannot be
     *                               emitted at the builder's current structural position, or if the
     *                               statement prefix cannot be rendered (see {@link #init(boolean)})
     */
    private void claimClauseSlots(final String... ops) {
        for (final String op : ops) {
            checkClauseCanBeAppended(op);

            if (calledOpSet.contains(op)) {
                throw new IllegalStateException("'" + op + "' has already been set and cannot be set again");
            }
        }

        init(true);
        Collections.addAll(calledOpSet, ops);
    }

    /**
     * Appends a condition to the SQL statement.
     * <p>A {@link Criteria} applies its SELECT modifier to the current SELECT segment (on H2, a {@code DISTINCT ON} list
     * containing a {@code //} comment is rendered as {@link #distinctOn(String)} renders it) and is then expanded
     * into its JOIN/WHERE/GROUP&nbsp;BY/HAVING/set-operation/ORDER&nbsp;BY/LIMIT parts. A clause condition
     * ({@code Where}, {@code GroupBy}, {@code Having}, {@code OrderBy}, {@code Limit})
     * is rendered with its own keyword. A set-operation clause ({@code Union}, {@code UnionAll},
     * {@code Intersect}, {@code Except}, {@code Minus}) is validated like the corresponding
     * {@code union(...)}/{@code intersect(...)}/... method: it must follow a SELECT segment completed by
     * {@code from(...)}, must precede {@code ORDER BY}, pagination, and {@code FOR UPDATE}, and its operand
     * must be a complete, lexically SELECT-only {@code SELECT} sub-query (a syntactic check, not a read-only
     * guarantee). Structured and builder-backed operands with their own set operations, ORDER BY,
     * pagination, or FOR UPDATE require explicit derived-table isolation first. ORDER BY and pagination
     * intended for the combined result belong on this builder after the final set operation, rather than
     * inside its operand. Raw SQL operands remain responsible for their own grouping. Afterwards only compound-result clauses
     * (another set operation, {@code ORDER BY}, pagination, {@code FOR UPDATE}) may follow. Any other condition is appended with
     * a leading {@code WHERE} keyword
     * (unless this builder is condition-only). A multi-element {@link com.landawn.abacus.query.condition.Junction}
     * is rendered with each member
     * parenthesized individually and joined by the junction operator, with no surrounding parentheses.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .append(Filters.and(Filters.greaterThan("age", 18), Filters.lessThan("age", 65)))
     *                 .build().query();
     * // Output: SELECT * FROM users WHERE (age > ?) AND (age < ?)
     * }</pre>
     *
     * @param condition the condition to append
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed; if a clause emitted by {@code condition} (WHERE, GROUP BY,
     *                               HAVING, ORDER BY, or pagination, including the implicit WHERE of a plain predicate) has
     *                               already been set, would be emitted after a clause that must follow it, or cannot be placed
     *                               at the builder's current position (as documented for {@link #where(Condition)},
     *                               {@link #groupBy(String)}, {@link #having(Condition)}, {@link #orderBy(String)}, and
     *                               {@link #limit(int)}); if a Criteria carries JOINs that cannot be appended at the current
     *                               position (see {@link #join(String)}); if a Criteria select modifier has no current SELECT
     *                               segment or that segment already has a select modifier; or if a set-operation clause is
     *                               appended to a builder that is not building a SELECT query (or is in condition-only
     *                               mode), while a preceding qualified JOIN is incomplete, before the current SELECT segment
     *                               has been completed by {@code from(...)}, or after {@code ORDER BY}, pagination, or
     *                               {@code FOR UPDATE}; if a plain predicate is appended to a condition-only builder
     *                               ({@code Dsl.renderCondition}) that already rendered its condition, or a {@code WHERE}
     *                               clause (directly or in a Criteria) after that rendered bare predicate;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code condition} is {@code null}, if a predicate position contains a
     *                                  non-predicate condition, if a Criteria select modifier contains an unterminated
     *                                  block comment, if a Criteria join entity contains a top-level
     *                                  {@code ON}/{@code USING} connector, if a generic clause uses an operator that requires a
     *                                  dedicated builder method or condition type, or if a set-operation operand
     *                                  (standalone or carried by a Criteria; a structured {@link SubQuery}, or under {@code RAW_SQL} a
     *                                  raw one whose bindings are inlined, is also judged by the SQL this builder renders for it)
     *                                  is not a complete, lexically SELECT-only {@code SELECT} query,
     *                                  contains a semicolon outside quoted text or comments, or requires explicit branch isolation, or if a Criteria JOIN's {@link Using} connector
     *                                  renders a qualified column name, or if, on H2, a {@code GROUP BY} or {@code ORDER BY} clause
     *                                  (standalone or carried by a Criteria) holds a raw expression, such as the sort keys of
     *                                  {@code Filters.orderBy(...)}, containing a {@code //} line comment outside quoted text (as
     *                                  {@link #orderBy(String)} rejects a SQL comment token in a sort key), or if such a raw
     *                                  sort list renders a comma-separated item of nothing but comments under this builder's dialect;
     *         or if a {@link Limit} (standalone or carried by a Criteria) has a row count of {@code 0} on SQL Server;
     *         or if a rendered condition contains an unsupported condition type, a sub-entity where a scalar column is required,
     *         an unsafe column fragment, a comment-only raw expression,
     *         a raw subquery operand with a semicolon outside quoted text or comments (checked fail-closed, so also one that
     *         only a PostgreSQL dollar-quoted string quotes, such as {@code $$;$$}; bind such a value as a parameter instead),
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     * @see Filters
     */
    @Beta
    public This append(final Condition condition) {
        assertNotClosed();
        N.checkArgNotNull(condition, cs.condition);

        // A Criteria select modifier is spliced into the SELECT prefix (see selectModifier(String)), the only
        // structured mutation that rewrites text before the buffer's current end.
        return mutateAtomically(condition instanceof final Criteria criteria && Strings.isNotEmpty(criteria.selectModifier()),
                () -> appendConditionObject(condition));
    }

    /**
     * Renders a condition after the public entry point has installed its mutation checkpoint.
     *
     * @param condition the non-{@code null} condition to render
     * @throws IllegalArgumentException under the argument conditions documented for {@link #append(Condition)}
     * @throws IllegalStateException under the builder-state conditions documented for {@link #append(Condition)}
     */
    private void appendConditionObject(final Condition condition) {

        if (condition instanceof final Criteria criteria) {
            final String criteriaSelectModifier = criteria.selectModifier();

            if (N.notEmpty(criteria.joins())) {
                checkCanAppendJoin();

                // Same guard as appendJoinExpr: a Criteria join either carries its own condition or is a CROSS/NATURAL
                // join, so an inline top-level ON/USING in an entity would render a second (or a forbidden) connector.
                for (final Join join : criteria.joins()) {
                    if ((_h2 || _dialectFamily == DialectFamily.MYSQL) && join.condition() != null && !(join.condition() instanceof Using)) {
                        validatePredicateCondition(join.condition() instanceof On on ? on.condition() : join.condition(), SK.ON);
                    }
                    for (final String joinEntity : join.joinEntities()) {
                        if (containsTopLevelJoinCondition(joinEntity)) {
                            throw new IllegalArgumentException("A Criteria join entity must not contain a top-level ON or USING connector: " + joinEntity);
                        }

                        // Like join(String): a comment-only entity under this dialect would leave the JOIN keyword without a table.
                        checkTableReferenceToken(joinEntity, "A Criteria join entity");
                    }
                }
            }

            if (N.notEmpty(criteria.setOperations())) {
                checkCanAppendSetOperation("A Criteria set operation");
                checkCriteriaSetOperationOperands(criteria);
            }

            if (Strings.isNotEmpty(criteriaSelectModifier)) {
                if (_op != OperationType.QUERY || _isForConditionOnly || _selectKeywordEndIdx < 0) {
                    throw new IllegalStateException("The Criteria select modifier ('" + criteriaSelectModifier + "') requires a current SELECT segment");
                }

                if (Strings.isNotEmpty(_selectModifier)) {
                    throw new IllegalStateException("selectModifier has already been set and cannot be set again");
                }
            }

            // Keep all Criteria validation before init(true): init may emit an UPDATE/DELETE prefix,
            if (_h2 || _dialectFamily == DialectFamily.MYSQL) {
                if (criteria.where() != null) {
                    validatePredicateCondition(criteria.where().condition(), SK.WHERE);
                }
                if (criteria.having() != null) {
                    validatePredicateCondition(criteria.having().condition(), SK.HAVING);
                }
            }

            checkCriteriaClauseSlotsAvailable(criteria);
            checkSortClauseHasNoH2LineComment(criteria.groupBy());
            checkSortClauseHasNoH2LineComment(criteria.orderBy());
        } else if (condition instanceof final Clause clause) {
            if (isSetOperationOperator(clause.operator())) {
                // A standalone set-operation clause (Union/UnionAll/Intersect/Except/Minus) must satisfy the
                // same position and operand rules as the union(...)/intersect(...)/... methods and the
                // Criteria set-operation path; without this, an appended Union could smuggle in a
                // non-SELECT operand or land after ORDER BY/pagination/FOR UPDATE.
                checkCanAppendSetOperation(clause.operator().toString());
                checkSetOperationIsolation((SubQuery) clause.condition(), clause.operator().toString());
                checkSetOperationSubQuery(((SubQuery) clause.condition()).toSql(_namingPolicy), clause.operator().toString());
            } else if (clause.operator() == Operator.WHERE || clause.operator() == Operator.HAVING) {
                // Directly appended clause objects must not bypass the predicate checks performed by
                // where(Condition) and having(Condition).
                validatePredicateCondition(clause.condition(), clause.operator() == Operator.WHERE ? SK.WHERE : SK.HAVING);
            } else if (clause.operator() == Operator.GROUP_BY || clause.operator() == Operator.ORDER_BY) {
                checkSortClauseHasNoH2LineComment(clause);
            } else if (!(clause instanceof Limit && clause.operator() == Operator.LIMIT)) {
                // OFFSET and FOR UPDATE require dedicated builder state, while LIMIT must carry the
                // structured Limit representation used by appendLimit. Rendering an arbitrary Clause
                // for any of them would bypass ordering/duplicate checks and dialect-specific syntax.
                throw new IllegalArgumentException(
                        "Unsupported clause type for append(Condition): " + clause.getClass().getName() + " with operator " + clause.operator());
            }
        } else if (!_isForConditionOnly) {
            // Conditions in this branch acquire an implicit WHERE below. Reject structural fragments
            // (for example a standalone sub-query, ON/USING, JOIN, or ANY/ALL/SOME operand) before
            // emitting the query prefix, just as where(Condition) does.
            validatePredicateCondition(condition, SK.WHERE);
        } else if (_sb.length() > 0) {
            // A condition-only builder emits a plain predicate with no separator or WHERE keyword, so a second one
            // would be glued to the previous output ("a = ?b = ?").
            throw new IllegalStateException("A condition-only builder renders a single predicate; combine predicates with Filters.and(...)/or(...)");
        }

        init(true);

        if (condition instanceof final Criteria criteria) {
            final Collection<Join> joins = criteria.joins();
            final String criteriaSelectModifier = criteria.selectModifier();

            // Apply the modifier before any set operation below closes the current SELECT segment:
            // closeSetOperationSegment() resets _selectKeywordEndIdx, after which the modifier could no
            // longer be spliced into the segment it was validated against and build() would reject it as
            // an unattached staged modifier. Applying it here is still atomic -- the enclosing mutation
            // checkpoint rolls the insertion back if any Criteria clause is rejected during rendering.
            if (Strings.isNotEmpty(criteriaSelectModifier)) {
                selectModifier(h2CriteriaSelectModifier(criteriaSelectModifier));
            }

            if (N.notEmpty(joins)) {
                for (final Join join : joins) {
                    _sb.append(_SPACE).append(join.operator()).append(_SPACE);

                    if (join.joinEntities().size() == 1) {
                        appendSqlFragment(join.joinEntities().get(0));
                    } else {
                        _sb.append(SK._PARENTHESIS_L);
                        int idx = 0;

                        for (final String joinTableName : join.joinEntities()) {
                            if (idx++ > 0) {
                                // A parenthesized comma list here is a MySQL extension. A CROSS JOIN tree
                                // is a standard joined-table operand and preserves the intended Cartesian input.
                                _sb.append(_SPACE_CROSS_JOIN_SPACE);
                            }

                            appendSqlFragment(joinTableName);
                        }

                        _sb.append(SK._PARENTHESIS_R);
                    }

                    final Condition joinCond = join.condition();

                    if (joinCond != null) {
                        // Mirror Join.toString(): a raw join condition (e.g. an SqlExpression or Binary) needs an
                        // explicit ON keyword and a separating space; an On/Using condition renders its own keyword.
                        if (joinCond.operator() != Operator.ON && joinCond.operator() != Operator.USING) {
                            _sb.append(_SPACE_ON_SPACE);
                        }

                        appendCondition(joinCond);
                    }

                    // Join's constructor guarantees that a qualified join carries its own ON/USING predicate and
                    // that CROSS/NATURAL joins take none, so a Criteria join never leaves the connector slot open
                    // for a follow-up on()/using().
                    _joinConditionAllowed = false;
                }
            }

            final Clause where = criteria.where();

            if (where != null) {
                checkIfAlreadyCalled(SK.WHERE);
                _sb.append(_SPACE_WHERE_SPACE);
                appendCondition(where.condition());
            }

            final Clause groupBy = criteria.groupBy();

            if (groupBy != null) {
                checkIfAlreadyCalled(SK.GROUP_BY);
                _sb.append(_SPACE_GROUP_BY_SPACE);
                appendSortClauseCondition(groupBy.condition());
            }

            final Clause having = criteria.having();

            if (having != null) {
                checkIfAlreadyCalled(SK.HAVING);
                _sb.append(_SPACE_HAVING_SPACE);
                appendCondition(having.condition());
            }

            final List<Clause> aggregations = criteria.setOperations();

            if (N.notEmpty(aggregations)) {
                for (final Clause aggregation : aggregations) {
                    appendSetOperationClause(aggregation.operator(), aggregation.condition());
                }

                // Same per-segment reset the union(...)/intersect(...)/... methods perform, so a trailing
                // ORDER BY sorts the combined result unqualified rather than inheriting the left operand's
                // table alias.
                closeSetOperationSegment();
            }

            final Clause orderBy = criteria.orderBy();

            if (orderBy != null) {
                checkIfAlreadyCalled(SK.ORDER_BY);
                _sb.append(_SPACE_ORDER_BY_SPACE);
                appendSortClauseCondition(orderBy.condition());
            }

            final Limit limit = criteria.limit();

            if (limit != null) {
                appendLimit(limit);
            }
        } else if (condition instanceof Clause) {
            if (condition instanceof final Limit limit) {
                appendLimit(limit);
            } else if (isSetOperationOperator(condition.operator())) {
                // Mirror the Criteria set-operation path: the operand was validated above, so emit it and
                // close the segment against further WHERE/GROUP BY/HAVING/JOIN clauses.
                appendSetOperationClause(condition.operator(), ((Clause) condition).condition());
                closeSetOperationSegment();
            } else {
                if (condition.operator() == Operator.WHERE) {
                    checkIfAlreadyCalled(SK.WHERE);
                } else if (condition.operator() == Operator.GROUP_BY) {
                    checkIfAlreadyCalled(SK.GROUP_BY);
                } else if (condition.operator() == Operator.HAVING) {
                    checkIfAlreadyCalled(SK.HAVING);
                } else if (condition.operator() == Operator.ORDER_BY) {
                    checkIfAlreadyCalled(SK.ORDER_BY);
                }

                _sb.append(_SPACE).append(condition.operator()).append(_SPACE);

                if (condition.operator() == Operator.GROUP_BY || condition.operator() == Operator.ORDER_BY) {
                    appendSortClauseCondition(((Clause) condition).condition());
                } else {
                    appendCondition(((Clause) condition).condition());
                }
            }
        } else {
            if (!_isForConditionOnly) {
                checkIfAlreadyCalled(SK.WHERE);
                _sb.append(_SPACE_WHERE_SPACE);
            } else {
                calledOpSet.add(CONDITION_ONLY_PREDICATE_SLOT);
            }

            appendCondition(condition);
        }

    }

    /**
     * Appends the condition of a {@code GROUP BY} or {@code ORDER BY} clause (of a {@link Criteria} or an appended clause) and
     * rejects a raw sort list that renders an empty item. Its items are validated without a dialect, but rendered with this
     * builder's: {@code "#tmp ## x"} passes as a SQL Server temporary-table name, yet renders as a MySQL comment, which
     * would leave {@code GROUP BY , b}. The caller's mutation checkpoint removes the rendered text.
     *
     * @param sortCondition the clause's condition
     * @throws IllegalArgumentException if removing comments leaves an empty item or a direction without its key
     */
    private void appendSortClauseCondition(final Condition sortCondition) {
        final int renderStart = _sb.length();

        appendCondition(sortCondition);
        if (sortCondition instanceof final SqlExpression sortSpec && rendersEmptyListItem(renderStart)) {
            throw new IllegalArgumentException("SQL expression must contain more than comments in each comma-separated item: " + sortSpec.literal());
        }
        if (sortCondition instanceof SqlExpression expression && expression.literal().indexOf('#') >= 0 && _dialectFamily != DialectFamily.SQL_SERVER
                && !isPostgres()) {
            // A direction can survive even when a hash comment erased the entire key.
            final String rendered = _sb.substring(renderStart);
            final DialectComments comments = dialectComments(rendered);
            QueryUtil.checkRenderedSortItems(expression.literal(), comments == null ? rendered : comments.checked(), _dialectFamily == DialectFamily.MYSQL);
        }
    }

    /**
     * Whether the text rendered into {@code _sb} from {@code from} on has a top-level comma-separated item holding nothing
     * but whitespace and comments (a leading, doubled or trailing comma). Quoted text counts as content; parenthesized
     * commas do not separate items.
     */
    private boolean rendersEmptyListItem(final int from) {
        if (_sb.indexOf(",", from) < 0) {
            return false;
        }

        final String rendered = _sb.substring(from);
        final FragmentScan scan = scanContext(rendered);
        final LexicalReading baseReading = lexicalReadings(rendered, false, false)[0];
        final LexicalReading reading = _dollarQuotes && SqlParser.containsDollarQuoteOpener(rendered, _h2) ? baseReading.withDollarQuotes() : baseReading;
        boolean itemHasContent = false;
        int depth = 0;

        for (int i = 0, len = rendered.length(); i < len; i++) {
            final char ch = rendered.charAt(i);
            final int next = skipScannedQuotedOrComment(rendered, i, reading, scan);

            if (next != i) {
                // Quoted text is content; a comment is not.
                itemHasContent |= ch == '\'' || ch == '"' || ch == '`' || ch == '[' || ch == '$';
                i = next - 1;
            } else if (isHashPairToken(rendered, i, reading)) {
                itemHasContent = true;
                i++;
            } else if (ch == ',' && depth == 0) {
                if (!itemHasContent) {
                    return true;
                }

                itemHasContent = false;
            } else if (!QueryUtil.isControlOrSpaceChar(ch)) {
                itemHasContent = true;
                depth += ch == '(' ? 1 : ch == ')' && depth > 0 ? -1 : 0;
            }
        }

        return !itemHasContent;
    }

    /**
     * On H2, rejects a {@code GROUP BY} / {@code ORDER BY} clause condition whose raw expression contains a {@code //} line
     * comment, as {@link #groupBy(String)} and {@link #orderBy(String)} reject one in a sort key. The sort spec of such a
     * clause is composed without knowing the dialect ({@code Filters.orderBy("a // c", DESC, "b", ASC)} holds
     * {@code a // c DESC, b ASC}) and ends only {@code --} and {@code #} comments after a key, so on H2 the {@code //}
     * comment would silently swallow the key's direction and every later key. Other dialects read {@code //} as an
     * operator, and {@code --} and block comments, which the tokenizer drops, are not affected.
     *
     * @param clause the {@code GROUP BY} or {@code ORDER BY} clause, or {@code null} for none
     * @throws IllegalArgumentException on H2, if the clause's expression contains a {@code //} line comment outside quoted
     *         text, {@code $$} strings, and other comments
     */
    private void checkSortClauseHasNoH2LineComment(final Clause clause) {
        if (_h2 && clause != null && clause.condition() instanceof final SqlExpression sortSpec) {
            final String literal = sortSpec.literal();

            if (dialectComments(literal) != null) {
                throw new IllegalArgumentException("SQL comment token is not allowed in " + clause.operator() + " expression: " + literal);
            }
        }
    }

    /**
     * Returns the select modifier a Criteria applies to this builder. On H2, which also reads {@code //} as a line
     * comment, a {@code DISTINCT ON (...)} modifier containing {@code //} whose final {@code ')'} closes the
     * {@code DISTINCT ON} list (as {@code Criteria.Builder.distinctOn} composes it) is rendered the way
     * {@link #distinctOn(String)} renders its list: a comment-only list becomes plain {@code DISTINCT}, and a trailing
     * {@code //} comment is ended before the closing parenthesis. The Criteria composes the modifier without knowing the
     * dialect and ends only {@code --} and {@code #} comments, so {@code DISTINCT ON (a // c)} would otherwise comment out
     * its own {@code ')'}. A modifier whose list is closed by a {@code ')'} outside comments before the final one (a raw
     * {@code DISTINCT ON (a) // see (b)}, whose final {@code ')'} is comment text), every other modifier, and every
     * modifier on other dialects are returned unchanged; {@link #selectModifier(String)} ends a trailing comment after
     * them.
     */
    private String h2CriteriaSelectModifier(final String criteriaSelectModifier) {
        final String distinctOnPrefix = DISTINCT + " ON (";

        // An unterminated "/*" is left for selectModifier to reject, as distinctOn rejects it.
        if (!_h2 || !criteriaSelectModifier.contains("//") || !criteriaSelectModifier.startsWith(distinctOnPrefix) || !criteriaSelectModifier.endsWith(")")
                || QueryUtil.hasUnterminatedBlockComment(criteriaSelectModifier)) {
            return criteriaSelectModifier;
        }

        final String list = criteriaSelectModifier.substring(distinctOnPrefix.length(), criteriaSelectModifier.length() - 1);

        // Rewriting such a list would move a comment's own ')' out of the comment ("(a) // see (b\n)"): a stray ')'.
        if (closesParenthesisItDidNotOpen(list)) {
            return criteriaSelectModifier;
        }

        return distinctOnModifier(list);
    }

    /**
     * Whether {@code expr} holds a {@code ')'} that closes a parenthesis opened before it (its parenthesis depth drops
     * below zero), counting only parentheses outside quoted text, comments (H2 {@code //} comments included) and H2
     * {@code $$...$$} strings, which are skipped as in {@link #dialectComments(String)}.
     */
    private boolean closesParenthesisItDidNotOpen(final String expr) {
        final LexicalReading reading = LexicalReading.DOLLAR_QUOTES_ONLY[0];
        final FragmentScan scan = scanContext(expr);
        int depth = 0;

        for (int i = 0, len = expr.length(); i < len; i++) {
            final int next = skipScannedQuotedOrComment(expr, i, reading, scan);

            if (next != i) {
                i = next - 1;
            } else if (isHashPairToken(expr, i, reading)) {
                i++;
            } else if (expr.charAt(i) == '(') {
                depth++;
            } else if (expr.charAt(i) == ')' && --depth < 0) {
                return true;
            }
        }

        return false;
    }

    /**
     * Emits a set-operation connector and its right-hand operand, which was validated before rendering, and
     * validates the operand again as emitted when the emitted text can differ from the validated one.
     *
     * @param operator the set-operation operator
     * @param operand the right-hand {@link SubQuery}
     * @throws IllegalArgumentException if the operand cannot be rendered, or if a structured operand, or a raw operand
     *         whose bindings are inlined under {@code RAW_SQL}, renders SQL that is not a complete, lexically SELECT-only
     *         {@code SELECT} query or contains a semicolon outside quoted text or comments
     */
    private void appendSetOperationClause(final Operator operator, final Condition operand) {
        _sb.append(_SPACE).append(operator).append(_SPACE);

        final int operandStart = _sb.length();
        appendCondition(operand);

        // The read-only gate must judge the SQL emitted here, so it runs again on the emitted operand wherever that can
        // differ from the text validated before rendering; a rejection is rolled back by the enclosing mutation
        // checkpoint (append(Condition)):
        // - a structured operand (entity + select items, no raw SQL) was pre-validated through SubQuery.toSql, a
        //   diagnostic rendering, but is emitted by a child builder, which may read a select item differently:
        //   "##g.a into evil" (or "#t.a into evil" on SQL Server) is one converted identifier in toSql
        //   ("##g.a_into_evil") and a real SELECT ... INTO clause here;
        // - a raw operand with bindings under RAW_SQL has its '?'s replaced by inlined literals, which the gate must read
        //   under every string-escape reading it cannot rule out, exactly as union(String) reads the same text.
        // Other raw operands emit the validated text with at most their '?'s renamed to generated parameter names, and a
        // builder-backed (snapshot) operand is re-validated by prepareSubQuerySnapshot. (The structured pre-check is
        // kept although toSql can differ the other way, e.g. MySQL backslashes, which may reject a valid operand.)
        if (operand instanceof final SubQuery subQuery && !(subQuery instanceof SubQuerySnapshot)
                && (Strings.isEmpty(subQuery.rawSql()) || _sqlPolicy == SqlPolicy.RAW_SQL && N.notEmpty(subQuery.parameters()))) {
            checkSetOperationSubQuery(_sb.substring(operandStart), operator.toString());
        }
    }

    /** Returns whether the operator is a set-operation connector (UNION, UNION ALL, INTERSECT, EXCEPT, or MINUS). */
    private static boolean isSetOperationOperator(final Operator operator) {
        return operator == Operator.UNION || operator == Operator.UNION_ALL || operator == Operator.INTERSECT || operator == Operator.EXCEPT
                || operator == Operator.MINUS;
    }

    /**
     * Pre-validates, without changing builder state, that every clause carried by the {@link Criteria} may
     * still be emitted in SQL clause order and that none of the required clause slots has been claimed yet.
     *
     * @param criteria the criteria whose WHERE/GROUP BY/HAVING/ORDER BY/LIMIT clauses to validate
     * @throws IllegalStateException if a criteria clause cannot be appended at the builder's current
     *         structural position, would follow a clause that must come after it, or has already been set
     */
    private void checkCriteriaClauseSlotsAvailable(final Criteria criteria) {
        checkCriteriaClauseOrderAvailable(criteria.where(), false, SK.WHERE);
        checkCriteriaClauseOrderAvailable(criteria.groupBy(), false, SK.GROUP_BY);
        checkCriteriaClauseOrderAvailable(criteria.having(), false, SK.HAVING);
        checkCriteriaClauseOrderAvailable(criteria.orderBy(), false, SK.ORDER_BY);
        // The criteria's own ORDER BY renders before its LIMIT, so it satisfies SQL Server's OFFSET/FETCH
        // ORDER BY prerequisite even though this side-effect-free pre-validation has not recorded it yet.
        checkCriteriaClauseOrderAvailable(criteria.limit(), criteria.orderBy() != null, SK.LIMIT);

        checkClauseSlotAvailable(criteria.where(), SK.WHERE);
        checkClauseSlotAvailable(criteria.groupBy(), SK.GROUP_BY);
        checkClauseSlotAvailable(criteria.having(), SK.HAVING);
        checkClauseSlotAvailable(criteria.orderBy(), SK.ORDER_BY);

        final Limit limit = criteria.limit();

        if (limit != null) {
            checkClauseSlotAvailable(SK.LIMIT);

            final boolean fetchCanFollowOffsetRows = limit.expression() != null && limit.expression().startsWith("FETCH ")
                    && calledOpSet.contains(OFFSET_ROWS_SLOT);
            final boolean carriesOffset = limit.isResolved() ? limit.offset() > 0 : effectiveOffset(limit) != null;

            // A limit carrying its own offset reports the claimed OFFSET slot as "already set" (below), as appendLimit does.
            if (!usesFetchPagination() && calledOpSet.contains(SK.OFFSET) && !fetchCanFollowOffsetRows && !carriesOffset) {
                throw new IllegalStateException("'" + SK.LIMIT + "' must be added before '" + SK.OFFSET + "' for this SQL dialect");
            }

            if (carriesOffset) {
                checkClauseSlotAvailable(SK.OFFSET);
            }
        }
    }

    private void checkCriteriaClauseOrderAvailable(final Condition clause, final boolean orderByCarriedByCriteria, final String clauseName) {
        // checkClauseCanBeAppended already checks every later clause via CLAUSE_ORDER.
        if (clause != null) {
            checkClauseCanBeAppended(clauseName, orderByCarriedByCriteria);
        }
    }

    /**
     * Validates every complete right-hand query in a Criteria set operation before any SQL is emitted.
     *
     * @throws IllegalArgumentException if an operand requires explicit branch isolation, contains a semicolon outside quoted
     *         text or comments, or is not a complete, lexically SELECT-only {@code SELECT} query
     */
    private void checkCriteriaSetOperationOperands(final Criteria criteria) {
        for (final Clause aggregation : criteria.setOperations()) {
            final SubQuery subQuery = (SubQuery) aggregation.condition();
            checkSetOperationIsolation(subQuery, aggregation.operator().toString());
            checkSetOperationSubQuery(subQuery.toSql(_namingPolicy), aggregation.operator().toString());
        }
    }

    /**
     * Ensures the slot of an optional Criteria clause has not already been claimed when the clause is present.
     *
     * @throws IllegalStateException if {@code clause} is non-{@code null} and {@code op} has already been set
     */
    private void checkClauseSlotAvailable(final Object clause, final String op) {
        if (clause != null) {
            checkClauseSlotAvailable(op);
        }
    }

    /**
     * Ensures the given clause slot has not already been claimed.
     *
     * @param op the clause keyword to check
     * @throws IllegalStateException if {@code op} has already been set
     */
    private void checkClauseSlotAvailable(final String op) {
        if (calledOpSet.contains(op)) {
            throw new IllegalStateException("'" + op + "' has already been set and cannot be set again");
        }
    }

    /**
     * Appends a string expression to the SQL statement.
     *
     * <p>When the statement built so far is nonempty, a separating space is inserted before
     * {@code expr} if the statement does not already end with a space and {@code expr} does not
     * already begin with one. Caller-supplied edge whitespace is otherwise preserved; if the
     * statement ends with a space and {@code expr} begins with one, both spaces remain. The rest of
     * {@code expr} is emitted verbatim without SQL syntax validation, escaping, or column-name conversion,
     * except that a fragment ending inside a {@code --} or {@code #} (on H2 also {@code //}) line comment gets a
     * trailing line feed, so the comment cannot swallow a clause appended afterwards (for example a {@code WHERE}),
     * and a fragment that opens a block comment it never closes is rejected for the same reason (so a block comment
     * cannot be split across two {@code append} calls), leaving the builder unchanged.
     * When the fragment is appended, the leading join-connector check described below also updates builder state.</p>
     *
     * <p>A fragment that begins with an {@code ON} or {@code USING} keyword completes a pending qualified
     * JOIN exactly as {@link #on(String)} / {@link #using(String)} would, so
     * {@code join("orders o").append("ON u.id = o.user_id").where(...)} is accepted; any other fragment
     * leaves the pending JOIN open and the next clause or {@link #build()} rejects it.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .append("FOR UPDATE")
     *                 .build().query();
     * // Output: SELECT * FROM users FOR UPDATE
     * }</pre>
     *
     * @param expr the expression to append
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder has already been closed by {@link #build()}, or if the
     *         statement prefix cannot be rendered yet (an INSERT with no {@code into(...)} table, an UPDATE
     *         with no {@code set(...)} columns, or a SELECT segment not completed by {@code from(...)}), or a select
     *         modifier was staged after a set operation that appended a complete sub-query (see {@link #selectModifier(String)});
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank, or contains an unterminated block comment;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This append(final String expr) {
        assertNotClosed();
        checkSqlFragmentNotBlank(expr, "expr");

        // An open "/*" would swallow every clause appended afterwards. It is rejected after init, so an input init rejects
        // keeps init's message, and inside a checkpoint that undoes what init emitted: the prefix init(true) renders can
        // differ from the one the next call would render (update(Class) followed by set(...) renders only the explicit
        // SET list), so a rejected append must leave the builder as it was.
        if (QueryUtil.hasUnterminatedBlockComment(expr)) {
            mutateAtomically(false, () -> {
                init(true);
                throw new IllegalArgumentException("expr must not contain an unterminated block comment: " + expr);
            });
        }

        // Mirror append(Condition): emit any not-yet-rendered statement prefix first. Without this, an
        // append(...) that is the first write into the buffer permanently suppresses the lazily-emitted
        // "UPDATE t SET " / "DELETE FROM t" prefix, and build() then returns the bare fragment as the
        // whole statement. Rendering that prefix into the empty buffer can fail midway (an UPDATE's staged SET list: a
        // named-parameter handler throws, a staged column is rejected), so it runs in a checkpoint as limit(int) does;
        // on a non-empty buffer init(true) only checks completeness.
        if (_sb.isEmpty()) {
            mutateAtomically(false, () -> init(true));
        } else {
            init(true);
        }

        if (_sb.length() > 0 && _sb.charAt(_sb.length() - 1) != ' ' && expr.charAt(0) != ' ') {
            _sb.append(_SPACE);
        }

        // Like every other raw-fragment path (FROM, JOIN, select modifier, set-operation operands), terminate a
        // trailing line comment so it cannot swallow the next structured clause: "... -- audit WHERE id = 1"
        // would otherwise silently drop a DELETE/UPDATE's WHERE.
        appendSqlFragment(expr);

        // A raw fragment that starts with a top-level ON/USING connector completes the pending qualified
        // JOIN, mirroring what appendJoinExpr does for an inline connector, so the escape-hatch idiom
        // join("orders o").append("ON u.id = o.user_id").where(...) keeps working.
        if (_joinConditionAllowed && startsWithJoinConnector(expr)) {
            _joinConditionAllowed = false;
        }

        return self();
    }

    /**
     * Tests whether {@code expr}, ignoring leading whitespace, begins with an {@code ON} or {@code USING}
     * keyword that is followed by a non-identifier character or the end of the text (the same boundary
     * rule as {@link #isAliasKeywordBoundary(String, int)}, so {@code ON=}, {@code ON(} and {@code ON,} all
     * qualify while {@code ONLY}, {@code ON_HAND} and {@code ON.x} do not).
     *
     * @param expr the raw fragment to inspect (never {@code null} or blank)
     * @return {@code true} if the fragment starts with a join connector keyword
     */
    private static boolean startsWithJoinConnector(final String expr) {
        int i = 0;

        while (i < expr.length() && Character.isWhitespace(expr.charAt(i))) {
            i++;
        }

        return isSqlWordAt(expr, i, SK.ON) || isSqlWordAt(expr, i, SK.USING);
    }

    /**
     * Conditionally appends a condition to the SQL statement.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * boolean includeAgeFilter = true;
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .appendIf(includeAgeFilter, Filters.greaterThan("age", 18))
     *                 .build().query();
     * // Output: SELECT * FROM users WHERE age > ?
     * }</pre>
     *
     * @param b if true, the condition will be appended
     * @param condition the condition to append
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder has already been closed by {@link #build()}, or if {@code b} is
     *                               {@code true} and {@code condition} cannot be appended in the builder's current state
     *                               (for example, a clause it emits has already been set; see {@link #append(Condition)}).
     *         When the selected branch renders SQL, also if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code b} is {@code true} and {@code condition} is {@code null} or is rejected by
     *                                  the argument checks of {@link #append(Condition)};
     *         or if a rendered condition contains an unsupported condition type, an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if the selected branch invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    @Beta
    public This appendIf(final boolean b, final Condition condition) {
        assertNotClosed();

        if (b) {
            append(condition);
        }

        return self();
    }

    /**
     * Conditionally appends a string expression to the SQL statement.
     * Useful for building dynamic SQL based on runtime conditions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * boolean includeForUpdate = true;
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .where(Filters.equal("id", 1))
     *                 .appendIf(includeForUpdate, " FOR UPDATE")
     *                 .build().query();
     * // Output: SELECT * FROM users WHERE id = ? FOR UPDATE
     * }</pre>
     *
     * @param b if true, the expression will be appended
     * @param expr the expression to append
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder has already been closed by {@link #build()}, or if {@code b} is
     *         {@code true} and the statement prefix cannot be rendered yet (see {@link #append(String)}).
     *         When the selected branch renders SQL, also if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code b} is {@code true} and {@code expr} is {@code null}, empty, or blank, or contains an
     *         unterminated block comment; or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is
     *         rendered, or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if the selected branch invokes a configured named-parameter handler that throws an unchecked exception
     */
    @Beta
    public This appendIf(final boolean b, final String expr) {
        assertNotClosed();

        if (b) {
            append(expr);
        }

        return self();
    }

    /**
     * Conditionally appends one of two conditions based on a boolean value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * boolean isActive = true;
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .appendIfOrElse(isActive,
     *                     Filters.equal("status", "active"),
     *                     Filters.equal("status", "inactive"))
     *                 .build().query();
     * // Output: SELECT * FROM users WHERE status = ?
     * }</pre>
     *
     * @param b if true, append conditionToAppendForTrue; otherwise append conditionToAppendForFalse
     * @param conditionToAppendForTrue the condition to append if {@code b} is true
     * @param conditionToAppendForFalse the condition to append if {@code b} is false
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder has already been closed by {@link #build()}, or if the selected
     *                               condition cannot be appended in the builder's current state (for example, a clause it
     *                               emits has already been set; see {@link #append(Condition)}).
     *         When the selected branch renders SQL, also if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if the selected condition (the one chosen by {@code b}) is {@code null} or is
     *                                  rejected by the argument checks of {@link #append(Condition)};
     *         or if a rendered condition contains an unsupported condition type, an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if the selected branch invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    @Beta
    public This appendIfOrElse(final boolean b, final Condition conditionToAppendForTrue, final Condition conditionToAppendForFalse) {
        assertNotClosed(); // the lifecycle error takes precedence over argument validation, as in appendIf

        if (b) {
            append(conditionToAppendForTrue);
        } else {
            append(conditionToAppendForFalse);
        }

        return self();
    }

    /**
     * Conditionally appends one of two string expressions based on a boolean value.
     * Useful for building dynamic SQL with alternative clauses.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * boolean sortAscending = true;
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .appendIfOrElse(sortAscending,
     *                     " ORDER BY name ASC",
     *                     " ORDER BY name DESC")
     *                 .build().query();
     * // Output: SELECT * FROM users ORDER BY name ASC
     * }</pre>
     *
     * @param b if true, append exprToAppendForTrue; otherwise append exprToAppendForFalse
     * @param exprToAppendForTrue the expression to append if {@code b} is true
     * @param exprToAppendForFalse the expression to append if {@code b} is false
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder has already been closed by {@link #build()}, or if the statement
     *         prefix cannot be rendered yet (see {@link #append(String)}).
     *         When the selected branch renders SQL, also if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if the selected expression (the one chosen by {@code b}) is {@code null}, empty, or blank, or
     *         contains an unterminated block comment; or if a staged UPDATE column is null, blank, or contains a SQL comment token when its
     *         SET list is rendered, or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if the selected branch invokes a configured named-parameter handler that throws an unchecked exception
     */
    @Beta
    public This appendIfOrElse(final boolean b, final String exprToAppendForTrue, final String exprToAppendForFalse) {
        assertNotClosed(); // the lifecycle error takes precedence over argument validation, as in appendIf

        if (b) {
            append(exprToAppendForTrue);
        } else {
            append(exprToAppendForFalse);
        }

        return self();
    }

    /**
     * Adds a UNION clause with another SQL query.
     * <p>The child is consumed once final rendering begins. Argument, parent-state, SQL-policy, and
     * branch-isolation checks run first; rejection by those checks leaves both builders reusable.
     * For ORDER BY or pagination of the combined result, apply those clauses to this builder after the
     * final set operation, leaving them off the child. To retain the child's own set operations, ORDER BY,
     * pagination, or FOR UPDATE, isolate it explicitly with {@code dsl.select("*").from(child, "branch")}.
     * Choose a projection and derived-table syntax supported by the target database. Compound children
     * are rejected uniformly; this method does not flatten their operators or add grouping implicitly.
     * Clauses supplied through raw SQL fragments remain the caller's responsibility.</p>
     * <p>For {@link SqlPolicy#NAMED_SQL}, child placeholders are rendered with this parent builder's
     * named-parameter handler so the compound statement uses one placeholder syntax.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlBuilder query1 = PSC.select("id", "name").from("users");
     * SqlBuilder query2 = PSC.select("id", "name").from("customers");
     * String sql = query1.union(query2).build().query();
     * // Output: SELECT id, name FROM users UNION SELECT id, name FROM customers
     *
     * // Sort and limit the combined result:
     * String combined = PSC.select("id").from("users")
     *         .union(PSC.select("id").from("customers")).orderBy("id").limit(5).build().query();
     *
     * // Keep the child's ordering and limit inside that branch:
     * SqlBuilder child = PSC.select("id").from("customers").orderBy("id").limit(5);
     * String isolated = PSC.select("id").from("users")
     *         .union(PSC.select("id").from(child, "branch")).build().query();
     * }</pre>
     *
     * @param sqlBuilder the SQL builder containing the query to union (must not be {@code null} and must not be this same instance)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder or {@code sqlBuilder} is closed; if a preceding qualified JOIN on this builder
     *         has not been completed with {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is
     *         in condition-only mode), its current SELECT segment has not been completed by {@code from(...)}, or ORDER BY,
     *         pagination, or FOR UPDATE has already been added; or if {@code sqlBuilder}'s statement is incomplete
     *         (see {@link #build()}), or this builder's named-parameter handler emits an empty token while the
     *         child's placeholders are rewritten
     * @throws IllegalArgumentException if {@code sqlBuilder} is {@code null}, is this same builder instance,
     *         has generated parameter placeholders under a different SQL policy, requires explicit branch isolation,
     *         or does not build a complete, lexically SELECT-only SELECT query without semicolons outside quoted text or comments,
     *         or, under the dialect-agnostic default, has named parameters that must be renamed while a backslash in
     *         quoted text makes the quoted-text boundaries ambiguous. These completed-SQL checks occur after
     *         the child has been consumed by {@code build()}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This union(final This sqlBuilder) {
        return appendSetOperation(_SPACE_UNION_SPACE, sqlBuilder, "UNION");
    }

    /**
     * Adds a UNION clause with a SQL query string.
     * UNION combines result sets from two queries and removes duplicates.
     * This overload always treats its argument as a complete query; use {@link #unionSelect(Collection)}
     * to generate the right-hand {@code SELECT} from property or column names.
     * The query text is appended without adding branch isolation; callers must supply any grouping
     * required by their database for branch-local clauses or nested set operations. ORDER BY or pagination
     * intended for the combined result can be applied to this builder after the final set operation.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("id", "name")
     *                 .from("users")
     *                 .union("SELECT id, name FROM customers")
     *                 .build().query();
     * // Output: SELECT id, name FROM users UNION SELECT id, name FROM customers
     * }</pre>
     *
     * @param query the complete {@code SELECT} sub-query to union (lexically SELECT-only; a syntactic check, not a read-only guarantee)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is in condition-only mode),
     *         the current SELECT segment has not been completed by {@code from(...)}, or ORDER BY, pagination, or FOR UPDATE
     *         has already been added
     * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, contains a semicolon outside quoted text
     *         or comments, or is not a complete, lexically SELECT-only {@code SELECT} sub-query
     */
    public This union(final String query) {
        return appendSetOperation(_SPACE_UNION_SPACE, "UNION", query);
    }

    /**
     * Starts a new SELECT query for UNION operation with a collection of columns.
     * This method prepares the builder to specify a second SELECT query after UNION.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("id", "name");
     * String sql = PSC.select("id", "name")
     *                 .from("users")
     *                 .unionSelect(columns)
     *                 .from("customers")
     *                 .build().query();
     * // Output: SELECT id, name FROM users UNION SELECT id, name FROM customers
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns for the union query
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is in condition-only mode),
     *         the current SELECT segment has not been completed by {@code from(...)}, or ORDER BY, pagination, or FOR UPDATE
     *         has already been added
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, or contains a {@code null}, empty, or blank element
     */
    public This unionSelect(final Collection<String> propOrColumnNames) {
        return appendSetOperation(_SPACE_UNION_SPACE, "UNION", propOrColumnNames);
    }

    /**
     * Adds a UNION ALL clause with another SQL query.
     * <p>The child is consumed once final rendering begins. Argument, parent-state, SQL-policy, and
     * branch-isolation checks run first; rejection by those checks leaves both builders reusable.
     * For ORDER BY or pagination of the combined result, apply those clauses to this builder after the
     * final set operation, leaving them off the child. To retain the child's own set operations, ORDER BY,
     * pagination, or FOR UPDATE, isolate it explicitly with {@code dsl.select("*").from(child, "branch")}.
     * Choose a projection and derived-table syntax supported by the target database. Compound children
     * are rejected uniformly; this method does not flatten their operators or add grouping implicitly.
     * Clauses supplied through raw SQL fragments remain the caller's responsibility.</p>
     * <p>For {@link SqlPolicy#NAMED_SQL}, child placeholders are rendered with this parent builder's
     * named-parameter handler so the compound statement uses one placeholder syntax.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlBuilder query1 = PSC.select("id", "name").from("users");
     * SqlBuilder query2 = PSC.select("id", "name").from("customers");
     * String sql = query1.unionAll(query2).build().query();
     * // Output: SELECT id, name FROM users UNION ALL SELECT id, name FROM customers
     * }</pre>
     *
     * @param sqlBuilder the SQL builder containing the query to union all (must not be {@code null} and must not be this same instance)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder or {@code sqlBuilder} is closed; if a preceding qualified JOIN on this builder
     *         has not been completed with {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is
     *         in condition-only mode), its current SELECT segment has not been completed by {@code from(...)}, or ORDER BY,
     *         pagination, or FOR UPDATE has already been added; or if {@code sqlBuilder}'s statement is incomplete
     *         (see {@link #build()}), or this builder's named-parameter handler emits an empty token while the
     *         child's placeholders are rewritten
     * @throws IllegalArgumentException if {@code sqlBuilder} is {@code null}, is this same builder instance,
     *         has generated parameter placeholders under a different SQL policy, requires explicit branch isolation,
     *         or does not build a complete, lexically SELECT-only SELECT query without semicolons outside quoted text or comments,
     *         or, under the dialect-agnostic default, has named parameters that must be renamed while a backslash in
     *         quoted text makes the quoted-text boundaries ambiguous. These completed-SQL checks occur after
     *         the child has been consumed by {@code build()}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This unionAll(final This sqlBuilder) {
        return appendSetOperation(_SPACE_UNION_ALL_SPACE, sqlBuilder, "UNION ALL");
    }

    /**
     * Adds a UNION ALL clause with a SQL query string.
     * UNION ALL combines result sets from two queries and keeps all duplicates.
     * This overload always treats its argument as a complete query; use {@link #unionAllSelect(Collection)}
     * to generate the right-hand {@code SELECT} from property or column names.
     * The query text is appended without adding branch isolation; callers must supply any grouping
     * required by their database for branch-local clauses or nested set operations. ORDER BY or pagination
     * intended for the combined result can be applied to this builder after the final set operation.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("id", "name")
     *                 .from("users")
     *                 .unionAll("SELECT id, name FROM customers")
     *                 .build().query();
     * // Output: SELECT id, name FROM users UNION ALL SELECT id, name FROM customers
     * }</pre>
     *
     * @param query the complete {@code SELECT} sub-query to union all (lexically SELECT-only; a syntactic check, not a read-only guarantee)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is in condition-only mode),
     *         the current SELECT segment has not been completed by {@code from(...)}, or ORDER BY, pagination, or FOR UPDATE
     *         has already been added
     * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, contains a semicolon outside quoted text
     *         or comments, or is not a complete, lexically SELECT-only {@code SELECT} sub-query
     */
    public This unionAll(final String query) {
        return appendSetOperation(_SPACE_UNION_ALL_SPACE, "UNION ALL", query);
    }

    /**
     * Starts a new SELECT query for UNION ALL operation with a collection of columns.
     * This method prepares the builder to specify a second SELECT query after UNION ALL.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("id", "name");
     * String sql = PSC.select("id", "name")
     *                 .from("users")
     *                 .unionAllSelect(columns)
     *                 .from("customers")
     *                 .build().query();
     * // Output: SELECT id, name FROM users UNION ALL SELECT id, name FROM customers
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns for the union all query
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is in condition-only mode),
     *         the current SELECT segment has not been completed by {@code from(...)}, or ORDER BY, pagination, or FOR UPDATE
     *         has already been added
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, or contains a {@code null}, empty, or blank element
     */
    public This unionAllSelect(final Collection<String> propOrColumnNames) {
        return appendSetOperation(_SPACE_UNION_ALL_SPACE, "UNION ALL", propOrColumnNames);
    }

    /**
     * Adds an INTERSECT clause with another SQL query.
     * <p>The child is consumed once final rendering begins. Argument, parent-state, SQL-policy, and
     * branch-isolation checks run first; rejection by those checks leaves both builders reusable.
     * For ORDER BY or pagination of the combined result, apply those clauses to this builder after the
     * final set operation, leaving them off the child. To retain the child's own set operations, ORDER BY,
     * pagination, or FOR UPDATE, isolate it explicitly with {@code dsl.select("*").from(child, "branch")}.
     * Choose a projection and derived-table syntax supported by the target database. Compound children
     * are rejected uniformly; this method does not flatten their operators or add grouping implicitly.
     * Clauses supplied through raw SQL fragments remain the caller's responsibility.</p>
     * <p>For {@link SqlPolicy#NAMED_SQL}, child placeholders are rendered with this parent builder's
     * named-parameter handler so the compound statement uses one placeholder syntax.</p>
     *
     * <p><b>Operator precedence:</b> set operators are emitted flat, in call order. PostgreSQL, SQL Server, DB2,
     * MySQL 8.0.31+ and MariaDB bind {@code INTERSECT} tighter than {@code UNION}/{@code EXCEPT}/{@code MINUS}, so
     * {@code a.union(b).intersect(c)} evaluates as {@code a UNION (b INTERSECT c)} there, while Oracle and SQLite
     * evaluate left to right. To intersect a combined result portably, isolate it first:
     * {@code dsl.select("*").from(a.union(b), "u").intersect(c)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlBuilder query1 = PSC.select("id", "name").from("users");
     * SqlBuilder query2 = PSC.select("id", "name").from("customers");
     * String sql = query1.intersect(query2).build().query();
     * // Output: SELECT id, name FROM users INTERSECT SELECT id, name FROM customers
     * }</pre>
     *
     * @param sqlBuilder the SQL builder containing the query to intersect (must not be {@code null} and must not be this same instance)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder or {@code sqlBuilder} is closed; if a preceding qualified JOIN on this builder
     *         has not been completed with {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is
     *         in condition-only mode), its current SELECT segment has not been completed by {@code from(...)}, or ORDER BY,
     *         pagination, or FOR UPDATE has already been added; or if {@code sqlBuilder}'s statement is incomplete
     *         (see {@link #build()}), or this builder's named-parameter handler emits an empty token while the
     *         child's placeholders are rewritten
     * @throws IllegalArgumentException if {@code sqlBuilder} is {@code null}, is this same builder instance,
     *         has generated parameter placeholders under a different SQL policy, requires explicit branch isolation,
     *         or does not build a complete, lexically SELECT-only SELECT query without semicolons outside quoted text or comments,
     *         or, under the dialect-agnostic default, has named parameters that must be renamed while a backslash in
     *         quoted text makes the quoted-text boundaries ambiguous. These completed-SQL checks occur after
     *         the child has been consumed by {@code build()}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This intersect(final This sqlBuilder) {
        return appendSetOperation(_SPACE_INTERSECT_SPACE, sqlBuilder, "INTERSECT");
    }

    /**
     * Adds an INTERSECT clause with a SQL query string.
     * INTERSECT returns only rows that appear in both result sets.
     * This overload always treats its argument as a complete query; use {@link #intersectSelect(Collection)}
     * to generate the right-hand {@code SELECT} from property or column names.
     * The query text is appended without adding branch isolation; callers must supply any grouping
     * required by their database for branch-local clauses or nested set operations. ORDER BY or pagination
     * intended for the combined result can be applied to this builder after the final set operation.
     *
     * <p><b>Operator precedence:</b> set operators are emitted flat, in call order. PostgreSQL, SQL Server, DB2,
     * MySQL 8.0.31+ and MariaDB bind {@code INTERSECT} tighter than {@code UNION}/{@code EXCEPT}/{@code MINUS}, so
     * {@code a.union(b).intersect(c)} evaluates as {@code a UNION (b INTERSECT c)} there, while Oracle and SQLite
     * evaluate left to right. To intersect a combined result portably, isolate it first:
     * {@code dsl.select("*").from(a.union(b), "u").intersect(c)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("id", "name")
     *                 .from("users")
     *                 .intersect("SELECT id, name FROM premium_users")
     *                 .build().query();
     * // Output: SELECT id, name FROM users INTERSECT SELECT id, name FROM premium_users
     * }</pre>
     *
     * @param query the complete {@code SELECT} sub-query to intersect (lexically SELECT-only; a syntactic check, not a read-only guarantee)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is in condition-only mode),
     *         the current SELECT segment has not been completed by {@code from(...)}, or ORDER BY, pagination, or FOR UPDATE
     *         has already been added
     * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, contains a semicolon outside quoted text
     *         or comments, or is not a complete, lexically SELECT-only {@code SELECT} sub-query
     */
    public This intersect(final String query) {
        return appendSetOperation(_SPACE_INTERSECT_SPACE, "INTERSECT", query);
    }

    /**
     * Starts a new SELECT query for INTERSECT operation with a collection of columns.
     * This method prepares the builder to specify a second SELECT query after INTERSECT.
     *
     * <p><b>Operator precedence:</b> set operators are emitted flat, in call order. PostgreSQL, SQL Server, DB2,
     * MySQL 8.0.31+ and MariaDB bind {@code INTERSECT} tighter than {@code UNION}/{@code EXCEPT}/{@code MINUS}, so
     * {@code a.union(b).intersect(c)} evaluates as {@code a UNION (b INTERSECT c)} there, while Oracle and SQLite
     * evaluate left to right. To intersect a combined result portably, isolate it first:
     * {@code dsl.select("*").from(a.union(b), "u").intersect(c)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("id", "name");
     * String sql = PSC.select("id", "name")
     *                 .from("users")
     *                 .intersectSelect(columns)
     *                 .from("premium_users")
     *                 .build().query();
     * // Output: SELECT id, name FROM users INTERSECT SELECT id, name FROM premium_users
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns for the intersect query
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is in condition-only mode),
     *         the current SELECT segment has not been completed by {@code from(...)}, or ORDER BY, pagination, or FOR UPDATE
     *         has already been added
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, or contains a {@code null}, empty, or blank element
     */
    public This intersectSelect(final Collection<String> propOrColumnNames) {
        return appendSetOperation(_SPACE_INTERSECT_SPACE, "INTERSECT", propOrColumnNames);
    }

    /**
     * Adds an EXCEPT clause with another SQL query.
     * <p>The child is consumed once final rendering begins. Argument, parent-state, SQL-policy, and
     * branch-isolation checks run first; rejection by those checks leaves both builders reusable.
     * For ORDER BY or pagination of the combined result, apply those clauses to this builder after the
     * final set operation, leaving them off the child. To retain the child's own set operations, ORDER BY,
     * pagination, or FOR UPDATE, isolate it explicitly with {@code dsl.select("*").from(child, "branch")}.
     * Choose a projection and derived-table syntax supported by the target database. Compound children
     * are rejected uniformly; this method does not flatten their operators or add grouping implicitly.
     * Clauses supplied through raw SQL fragments remain the caller's responsibility.</p>
     * <p>For {@link SqlPolicy#NAMED_SQL}, child placeholders are rendered with this parent builder's
     * named-parameter handler so the compound statement uses one placeholder syntax.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlBuilder query1 = PSC.select("id", "name").from("users");
     * SqlBuilder query2 = PSC.select("id", "name").from("customers");
     * String sql = query1.except(query2).build().query();
     * // Output: SELECT id, name FROM users EXCEPT SELECT id, name FROM customers
     * }</pre>
     *
     * @param sqlBuilder the SQL builder containing the query to except (must not be {@code null} and must not be this same instance)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder or {@code sqlBuilder} is closed; if a preceding qualified JOIN on this builder
     *         has not been completed with {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is
     *         in condition-only mode), its current SELECT segment has not been completed by {@code from(...)}, or ORDER BY,
     *         pagination, or FOR UPDATE has already been added; or if {@code sqlBuilder}'s statement is incomplete
     *         (see {@link #build()}), or this builder's named-parameter handler emits an empty token while the
     *         child's placeholders are rewritten
     * @throws IllegalArgumentException if {@code sqlBuilder} is {@code null}, is this same builder instance,
     *         has generated parameter placeholders under a different SQL policy, requires explicit branch isolation,
     *         or does not build a complete, lexically SELECT-only SELECT query without semicolons outside quoted text or comments,
     *         or, under the dialect-agnostic default, has named parameters that must be renamed while a backslash in
     *         quoted text makes the quoted-text boundaries ambiguous. These completed-SQL checks occur after
     *         the child has been consumed by {@code build()}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This except(final This sqlBuilder) {
        return appendSetOperation(_SPACE_EXCEPT_SPACE, sqlBuilder, "EXCEPT");
    }

    /**
     * Adds an EXCEPT clause with a SQL query string.
     * EXCEPT returns rows from the first query that don't appear in the second query.
     * This overload always treats its argument as a complete query; use {@link #exceptSelect(Collection)}
     * to generate the right-hand {@code SELECT} from property or column names.
     * The query text is appended without adding branch isolation; callers must supply any grouping
     * required by their database for branch-local clauses or nested set operations. ORDER BY or pagination
     * intended for the combined result can be applied to this builder after the final set operation.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("id", "name")
     *                 .from("users")
     *                 .except("SELECT id, name FROM inactive_users")
     *                 .build().query();
     * // Output: SELECT id, name FROM users EXCEPT SELECT id, name FROM inactive_users
     * }</pre>
     *
     * @param query the complete {@code SELECT} sub-query to except (lexically SELECT-only; a syntactic check, not a read-only guarantee)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is in condition-only mode),
     *         the current SELECT segment has not been completed by {@code from(...)}, or ORDER BY, pagination, or FOR UPDATE
     *         has already been added
     * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, contains a semicolon outside quoted text
     *         or comments, or is not a complete, lexically SELECT-only {@code SELECT} sub-query
     */
    public This except(final String query) {
        return appendSetOperation(_SPACE_EXCEPT_SPACE, "EXCEPT", query);
    }

    /**
     * Starts a new SELECT query for EXCEPT operation with a collection of columns.
     * This method prepares the builder to specify a second SELECT query after EXCEPT.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("id", "name");
     * String sql = PSC.select("id", "name")
     *                 .from("users")
     *                 .exceptSelect(columns)
     *                 .from("inactive_users")
     *                 .build().query();
     * // Output: SELECT id, name FROM users EXCEPT SELECT id, name FROM inactive_users
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns for the except query
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is in condition-only mode),
     *         the current SELECT segment has not been completed by {@code from(...)}, or ORDER BY, pagination, or FOR UPDATE
     *         has already been added
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, or contains a {@code null}, empty, or blank element
     */
    public This exceptSelect(final Collection<String> propOrColumnNames) {
        return appendSetOperation(_SPACE_EXCEPT_SPACE, "EXCEPT", propOrColumnNames);
    }

    /**
     * Adds a MINUS clause with another SQL query (Oracle syntax).
     * MINUS is Oracle's equivalent to EXCEPT - returns rows from the first query that don't appear in the second.
     * <p>The child is consumed once final rendering begins. Argument, parent-state, SQL-policy, and
     * branch-isolation checks run first; rejection by those checks leaves both builders reusable.
     * For ORDER BY or pagination of the combined result, apply those clauses to this builder after the
     * final set operation, leaving them off the child. To retain the child's own set operations, ORDER BY,
     * pagination, or FOR UPDATE, isolate it explicitly with {@code dsl.select("*").from(child, "branch")}.
     * Choose a projection and derived-table syntax supported by the target database. Compound children
     * are rejected uniformly; this method does not flatten their operators or add grouping implicitly.
     * Clauses supplied through raw SQL fragments remain the caller's responsibility.</p>
     * <p>For {@link SqlPolicy#NAMED_SQL}, child placeholders are rendered with this parent builder's
     * named-parameter handler so the compound statement uses one placeholder syntax.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlBuilder query1 = PSC.select("id", "name").from("users");
     * SqlBuilder query2 = PSC.select("id", "name").from("inactive_users");
     * String sql = query1.minus(query2).build().query();
     * // Output: SELECT id, name FROM users MINUS SELECT id, name FROM inactive_users
     * }</pre>
     *
     * @param sqlBuilder the SQL builder containing the query to minus (must not be {@code null} and must not be this same instance)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder or {@code sqlBuilder} is closed; if a preceding qualified JOIN on this builder
     *         has not been completed with {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is
     *         in condition-only mode), its current SELECT segment has not been completed by {@code from(...)}, or ORDER BY,
     *         pagination, or FOR UPDATE has already been added; or if {@code sqlBuilder}'s statement is incomplete
     *         (see {@link #build()}), or this builder's named-parameter handler emits an empty token while the
     *         child's placeholders are rewritten
     * @throws IllegalArgumentException if {@code sqlBuilder} is {@code null}, is this same builder instance,
     *         has generated parameter placeholders under a different SQL policy, requires explicit branch isolation,
     *         or does not build a complete, lexically SELECT-only SELECT query without semicolons outside quoted text or comments,
     *         or, under the dialect-agnostic default, has named parameters that must be renamed while a backslash in
     *         quoted text makes the quoted-text boundaries ambiguous. These completed-SQL checks occur after
     *         the child has been consumed by {@code build()}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This minus(final This sqlBuilder) {
        return appendSetOperation(_SPACE_EXCEPT_MINUS_SPACE, sqlBuilder, "MINUS");
    }

    /**
     * Adds a MINUS clause with a SQL query string (Oracle syntax).
     * MINUS is Oracle's equivalent to EXCEPT - returns rows from the first query that don't appear in the second.
     * This overload always treats its argument as a complete query; use {@link #minusSelect(Collection)}
     * to generate the right-hand {@code SELECT} from property or column names.
     * The query text is appended without adding branch isolation; callers must supply any grouping
     * required by their database for branch-local clauses or nested set operations. ORDER BY or pagination
     * intended for the combined result can be applied to this builder after the final set operation.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("id", "name")
     *                 .from("users")
     *                 .minus("SELECT id, name FROM inactive_users")
     *                 .build().query();
     * // Output: SELECT id, name FROM users MINUS SELECT id, name FROM inactive_users
     * }</pre>
     *
     * @param query the complete {@code SELECT} sub-query to subtract with MINUS (lexically SELECT-only; a syntactic check, not a read-only guarantee)
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is in condition-only mode),
     *         the current SELECT segment has not been completed by {@code from(...)}, or ORDER BY, pagination, or FOR UPDATE
     *         has already been added
     * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, contains a semicolon outside quoted text
     *         or comments, or is not a complete, lexically SELECT-only {@code SELECT} sub-query
     */
    public This minus(final String query) {
        return appendSetOperation(_SPACE_EXCEPT_MINUS_SPACE, "MINUS", query);
    }

    /**
     * Starts a new SELECT query for MINUS operation with a collection of columns (Oracle syntax).
     * This method prepares the builder to specify a second SELECT query after MINUS.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("id", "name");
     * String sql = PSC.select("id", "name")
     *                 .from("users")
     *                 .minusSelect(columns)
     *                 .from("inactive_users")
     *                 .build().query();
     * // Output: SELECT id, name FROM users MINUS SELECT id, name FROM inactive_users
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns for the minus query
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, a preceding qualified JOIN has not been completed with
     *         {@code on(...)}/{@code using(...)}, this builder is not building a SELECT query (or is in condition-only mode),
     *         the current SELECT segment has not been completed by {@code from(...)}, or ORDER BY, pagination, or FOR UPDATE
     *         has already been added
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, or contains a {@code null}, empty, or blank element
     */
    public This minusSelect(final Collection<String> propOrColumnNames) {
        return appendSetOperation(_SPACE_EXCEPT_MINUS_SPACE, "MINUS", propOrColumnNames);
    }

    /**
     * Shared implementation for the raw-query set-operation overloads. It validates and appends
     * the complete right-hand {@code SELECT} query after resetting per-segment builder state.
     *
     * @param keyword the set-operation keyword token (e.g. {@link #_SPACE_UNION_SPACE})
     * @param operationName the set-operation SQL keyword (e.g. {@code "UNION ALL"}) used in validation messages
     * @param query the complete, lexically SELECT-only {@code SELECT} query to append
     * @return this builder instance for method chaining
     * @throws IllegalStateException if a set operation cannot be appended at the builder's current position
     *         (see {@link #checkCanAppendSetOperation(String)})
     * @throws IllegalArgumentException if {@code query} is {@code null}, empty, blank, contains a semicolon outside
     *         quoted text or comments, or is not a complete, lexically SELECT-only {@code SELECT} sub-query
     */
    private This appendSetOperation(final char[] keyword, final String operationName, final String query) {
        checkCanAppendSetOperation(operationName);
        checkSetOperationSubQuery(query, operationName);

        return appendCheckedSetOperation(keyword, query);
    }

    /**
     * Appends an already-validated complete right-hand query after resetting per-segment builder state.
     * Callers must have run {@link #checkSetOperationSubQuery} on this exact operand and
     * {@link #checkCanAppendSetOperation} at the builder's current structural position first.
     *
     * @param keyword the set-operation keyword token (e.g. {@link #_SPACE_UNION_SPACE})
     * @param query the complete, lexically SELECT-only {@code SELECT} query to append
     * @return this builder instance for method chaining
     */
    @SuppressWarnings("unchecked")
    private This appendCheckedSetOperation(final char[] keyword, final String query) {
        _op = OperationType.QUERY;

        closeSetOperationSegment();

        _sb.append(keyword);
        appendSqlFragment(query);

        return self();
    }

    /**
     * Discards the per-segment SELECT state once a complete set-operation operand has been emitted, so
     * that nothing from the finished left-hand SELECT leaks into the clauses that may still follow.
     *
     * <p>In particular the table alias must be dropped: a trailing {@code ORDER BY} after a set operation
     * sorts the combined result, where an alias-qualified column (e.g. {@code ORDER BY acc.first_name})
     * is rejected by PostgreSQL, MySQL, Oracle and SQL Server. Clearing {@code _selectModifier} and
     * {@code _selectKeywordEndIdx} likewise prevents a later {@code distinct()}/{@code selectModifier(...)}
     * from being spliced retro-actively into the already-finished left operand.</p>
     */
    private void closeSetOperationSegment() {
        if (!_hasSetOperation) {
            _firstSelectKeywordEndIdx = _selectKeywordEndIdx;
        }

        _hasSetOperation = true;
        _propOrColumnNames = null;
        _propOrColumnNameAliases = null;
        _multiSelects = null;

        calledOpSet.clear();
        _hasFromBeenSet = false;
        _tableAlias = null;
        _aliasPropColumnNameMap = null;
        _selectModifier = null;
        _selectKeywordEndIdx = -1;
        _joinConditionAllowed = false;

        _hasCompletedSetOperation = true;
    }

    /**
     * Shared implementation for the collection set-operation starters
     * ({@code unionSelect}/{@code unionAllSelect}/{@code intersectSelect}/{@code exceptSelect}/{@code minusSelect}): resets the
     * builder to a fresh QUERY using the given columns and appends the set-operation keyword.
     *
     * @param keyword the set-operation keyword token (e.g. {@link #_SPACE_UNION_SPACE})
     * @param operationName the set-operation SQL keyword (e.g. {@code "UNION"}) used in validation messages
     * @param propOrColumnNames the columns of the following SELECT
     * @return this builder instance for method chaining
     * @throws IllegalStateException if this builder cannot accept a set operator at its current position
     *         (see {@link #checkCanAppendSetOperation(String)})
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, or contains a {@code null}, empty, or blank element
     */
    @SuppressWarnings("unchecked")
    private This appendSetOperation(final char[] keyword, final String operationName, final Collection<String> propOrColumnNames) {
        checkCanAppendSetOperation(operationName);
        final List<String> propOrColumnNamesSnapshot = copyAndValidateSqlFragments(propOrColumnNames, "propOrColumnNames");

        _op = OperationType.QUERY;

        if (!_hasSetOperation) {
            _firstSelectKeywordEndIdx = _selectKeywordEndIdx;
        }

        _propOrColumnNames = propOrColumnNamesSnapshot;
        _propOrColumnNameAliases = null;
        _multiSelects = null;

        calledOpSet.clear();
        _hasFromBeenSet = false;
        _tableAlias = null;
        _aliasPropColumnNameMap = null;
        _selectModifier = null;
        _selectKeywordEndIdx = -1;
        _joinConditionAllowed = false;
        _hasCompletedSetOperation = false;

        // Record the compound query before from(...) completes its next SELECT. A sibling's isolation
        // check must reject it before build() would consume the unfinished child.
        _hasSetOperation = true;

        _sb.append(keyword);

        return self();
    }

    /**
     * Shared implementation for the sibling-builder set-operation overloads: finalizes {@code sqlBuilder}
     * via {@link #build()}, validates the operand and this builder's structural position, rewrites any
     * colliding named parameters, and merges the child's parameters and named-parameter bookkeeping so the
     * placeholder sequence stays unique across the full compound query.
     *
     * @param keyword the set-operation keyword token (e.g. {@link #_SPACE_UNION_SPACE})
     * @param sqlBuilder the sibling builder supplying the right-hand query; consumed once prevalidation succeeds
     * @param operationName the set-operation SQL keyword (e.g. {@code "UNION"}) used in validation messages
     * @return this builder instance for method chaining
     * @throws IllegalStateException if this builder cannot accept a set operator at its current position
     *         (see {@link #checkCanAppendSetOperation(String)}), if {@code sqlBuilder} is closed or its
     *         statement is incomplete (see {@link #build()}), or if this builder's named-parameter handler
     *         emits an empty token while the child's placeholders are rewritten
     * @throws IllegalArgumentException if {@code sqlBuilder} is {@code null}, is this same builder instance,
     *         requires explicit branch isolation, has generated parameter placeholders under a different SQL
     *         policy, has placeholders that must be renamed while a backslash in quoted text makes the quoted-text
     *         boundaries ambiguous (see {@link #uniquifyChildNamedParameters}), or its built or rewritten SQL contains a
     *         semicolon outside quoted text or comments or is not a complete, lexically SELECT-only {@code SELECT} query
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    private This appendSetOperation(final char[] keyword, final This sqlBuilder, final String operationName) {
        checkCanAppendSetOperation(operationName);
        N.checkArgNotNull(sqlBuilder, cs.sqlBuilder);
        N.checkArgument(sqlBuilder != this, "Cannot apply " + operationName + " with the same SqlBuilder instance");
        // A closed child's retained clause/policy metadata must not mask its lifecycle error.
        sqlBuilder.assertNotClosed();
        checkSetOperationIsolation(sqlBuilder.requiresSetOperationIsolation(), operationName);
        N.checkArgument(_sqlPolicy == sqlBuilder._sqlPolicy || !sqlBuilder._hasGeneratedParameterPlaceholder,
                "A set-operation child with generated parameter placeholders must use the parent's SQL policy: parent=" + _sqlPolicy + ", child="
                        + sqlBuilder._sqlPolicy);
        final SP sp = sqlBuilder.build();

        // Same validation as the single-String overloads: only a SELECT query is a valid set-operation
        // operand. Without this check, e.g. an UPDATE builder's SQL would be staged as a "column list"
        // and dropped, silently truncating the compound query.
        checkSetOperationSubQuery(sp.query(), operationName);

        final String sql;

        if (((AbstractQueryBuilder<?>) sqlBuilder).hasNoNamedParameterState()) {
            sql = sp.query();
        } else if (((AbstractQueryBuilder<?>) sqlBuilder).supportsIncrementalNaming() && canMergeChildNames(sqlBuilder._sqlPolicy,
                sqlBuilder._namedParameterNameOccurrences, sqlBuilder._generatedNamedParameterNames, sqlBuilder._renderedNamedParameterTokens)) {
            sql = sp.query();
            mergeNamedParameterState(sqlBuilder._namedParameterNameOccurrences, sqlBuilder._generatedNamedParameterNames,
                    sqlBuilder._renderedNamedParameterTokens);
        } else {
            final NamedOccurrenceChanges parentOccurrences = new NamedOccurrenceChanges(this,
                    !supportsIncrementalNaming() || !((AbstractQueryBuilder<?>) sqlBuilder).supportsIncrementalNaming());
            final Set<String> childParameterNames = new HashSet<>(emptyIfNull(sqlBuilder._generatedNamedParameterNames));
            final Map<String, String> childParameterTokens = new HashMap<>(emptyIfNull(sqlBuilder._renderedNamedParameterTokens));
            sql = uniquifyChildNamedParameters(sp.query(), emptyIfNull(sqlBuilder._namedParameterNameOccurrences), parentOccurrences, childParameterNames,
                    childParameterTokens, sqlBuilder._sqlPolicy);

            // A custom named-parameter handler can make the rewritten operand structurally different
            // from the child SQL validated above. Validate that final text before merging any child
            // metadata into the parent so a rejected operand leaves the parent reusable.
            if (!sql.equals(sp.query())) {
                checkSetOperationSubQuery(sql, operationName);
            }

            mergeNamedParameterState(parentOccurrences.values, childParameterNames, childParameterTokens);
        }

        if (N.notEmpty(sp.parameters())) {
            _parameters.addAll(sp.parameters());
        }

        _hasGeneratedParameterPlaceholder |= sqlBuilder._hasGeneratedParameterPlaceholder;

        // Both the operand and its structural position were validated before parent state was changed.
        return appendCheckedSetOperation(keyword, sql);
    }

    /**
     * Returns whether a clause that applies to a completed result has already been emitted:
     * {@code ORDER BY}, pagination, or {@code FOR UPDATE}. Such a clause must follow the final
     * set-operation operand, which makes it both the reason a set operator can no longer be appended
     * here and the reason this statement cannot become somebody else's operand without isolation.
     *
     * @return {@code true} if one of those clauses has been emitted
     */
    private boolean hasCompoundResultClause() {
        return calledOpSet.contains(SK.ORDER_BY) || calledOpSet.contains(SK.LIMIT) || calledOpSet.contains(SK.OFFSET) || calledOpSet.contains(SK.FETCH_FIRST)
                || calledOpSet.contains(SK.FETCH_NEXT) || calledOpSet.contains(SK.FOR_UPDATE);
    }

    /**
     * Returns whether this complete statement must be isolated before use as one set-operation operand.
     * Only this statement's clauses count: nested condition subqueries and derived tables already have
     * their own parentheses, so their compound or terminal clauses do not escape into this statement.
     */
    final boolean requiresSetOperationIsolation() {
        return _hasSetOperation || hasCompoundResultClause();
    }

    /**
     * Rejects structured operands whose own compound or terminal clauses would escape into the enclosing query.
     *
     * @throws IllegalArgumentException if {@code subQuery}, a builder-backed snapshot or a structured (non-raw) sub-query,
     *         carries its own set operations, ORDER BY, pagination, FOR UPDATE or a raw clause whose scope cannot be
     *         established. A raw SQL operand is not inspected.
     */
    private void checkSetOperationIsolation(final SubQuery subQuery, final String operationName) {
        if (subQuery instanceof final SubQuerySnapshot snapshot) {
            checkSetOperationIsolation(snapshot.requiresSetOperationIsolation, operationName);
        } else if (Strings.isEmpty(subQuery.rawSql())) {
            final Condition condition = subQuery.condition();

            if (condition instanceof final Criteria criteria) {
                checkSetOperationIsolation(criteria.orderBy() != null || criteria.limit() != null || N.notEmpty(criteria.setOperations()), operationName);
            } else if (condition instanceof SqlExpression) {
                // Predicates are wrapped in Where by SubQuery. A bare expression here is an
                // opaque clause tail, which can contain its own ORDER BY, LIMIT or set operation.
                throw new IllegalArgumentException(operationName + " requires typed clauses or Criteria for a structured subquery with a raw clause tail");
            } else if (condition != null) {
                final Operator operator = condition.operator();
                checkSetOperationIsolation(operator == Operator.ORDER_BY || operator == Operator.LIMIT || operator == Operator.OFFSET
                        || operator == Operator.FOR_UPDATE || isSetOperationOperator(operator), operationName);
            }
        }
    }

    /**
     * Explains combined-result versus child-local scope without moving clauses or flattening compound operands.
     *
     * @throws IllegalArgumentException if {@code required} is {@code true}
     */
    private static void checkSetOperationIsolation(final boolean required, final String operationName) {
        if (required) {
            // Even identical operators cannot always be flattened: A EXCEPT (B EXCEPT C) differs from
            // (A EXCEPT B) EXCEPT C. Require explicit scope for every structured compound child.
            throw new IllegalArgumentException(operationName + " requires explicit scope for a right-hand query with its own set operations, ORDER BY, "
                    + "pagination, or FOR UPDATE. For ORDER BY or pagination of the combined result, apply those clauses to the parent after the final "
                    + "set operation and leave them off the child. To preserve child-local scope, create an isolated right-hand query with "
                    + "select(...).from(sourceBuilder, alias) before composing it or creating its SubQuery snapshot; "
                    + "choose a projection and derived-table syntax supported by the target database.");
        }
    }

    /**
     * Verifies that a set operation has a complete query on its left-hand side. A staged SELECT list
     * is not a query until {@link #from(String)} renders it, and data-modification statements cannot
     * legally be used as the left operand of {@code UNION}, {@code INTERSECT}, {@code EXCEPT}, or
     * {@code MINUS}. A preceding set-operation operand supplied as a complete SQL string is considered
     * complete even though it did not call {@code from(...)} on this builder.
     * Terminal clauses that apply to a completed result ({@code ORDER BY}, pagination, and
     * {@code FOR UPDATE}) must be added after the final set operand; appending a set operator after
     * one of them would place the operator in an invalid position.
     *
     * @param operationName the public set-operation name used in the exception message
     * @throws IllegalStateException if this builder is closed, a preceding qualified JOIN has not been completed
     *         with {@code on(...)}/{@code using(...)}, the current operation is not a query (or this builder is in
     *         condition-only mode), the current SELECT segment has not been completed by {@code from(...)}, or
     *         {@code ORDER BY}, pagination, or {@code FOR UPDATE} has already been added
     */
    private void checkCanAppendSetOperation(final String operationName) {
        assertNotClosed();

        if (_joinConditionAllowed) {
            throw new IllegalStateException(
                    "The preceding qualified JOIN must be completed with on(...) or using(...) before " + operationName + hiddenJoinConnectorHint());
        }

        if (_op != OperationType.QUERY || _isForConditionOnly) {
            throw new IllegalStateException(operationName + " requires a complete SELECT query on its left-hand side");
        }

        final boolean completeLiteralOperand = !_sb.isEmpty() && N.isEmpty(_propOrColumnNames) && N.isEmpty(_propOrColumnNameAliases)
                && N.isEmpty(_multiSelects) && Strings.isEmpty(_selectModifier) && _selectKeywordEndIdx < 0;

        if (!_hasFromBeenSet && !completeLiteralOperand) {
            throw new IllegalStateException(operationName + " requires from(...) to complete the current SELECT segment first");
        }

        if (hasCompoundResultClause()) {
            throw new IllegalStateException(operationName + " must be added before ORDER BY, pagination, or FOR UPDATE clauses");
        }
    }

    /**
     * Rewrites and merges a previously built child SELECT into this builder. The caller's mutation
     * checkpoint, when needed, is responsible for rolling back these metadata changes together with
     * any surrounding SQL text.
     *
     * @throws IllegalArgumentException if the snapshot has generated parameter placeholders under a different
     *         SQL policy, if its placeholders must be renamed while a backslash in quoted text makes the quoted-text
     *         boundaries ambiguous (see {@link #uniquifyChildNamedParameters}), or if its SQL (after any placeholder rewrite,
     *         read under this builder's dialect) is blank, contains a semicolon outside quoted text or comments, or is not a
     *         complete syntactic {@code SELECT} query candidate
     * @throws IllegalStateException if this builder's named-parameter handler emits an empty token while the
     *         snapshot's placeholders are rewritten
     * @throws RuntimeException if the configured named-parameter handler throws while rendering a placeholder token
     */
    private String prepareSubQuerySnapshot(final SubQuerySnapshot subQuery) {
        N.checkArgument(_sqlPolicy == subQuery.sqlPolicy || !subQuery.hasGeneratedParameterPlaceholder,
                "A builder-backed subquery with generated parameter placeholders must use the parent's SQL policy: parent=" + _sqlPolicy + ", child="
                        + subQuery.sqlPolicy);

        Map<String, Integer> occurrences = subQuery.namedParameterNameOccurrences;
        Set<String> names = subQuery.generatedNamedParameterNames;
        Map<String, String> tokens = subQuery.renderedNamedParameterTokens;
        final String sql;

        if ((!occurrences.isEmpty() || !names.isEmpty() || !tokens.isEmpty()) && !canMergeChildNames(subQuery.sqlPolicy, occurrences, names, tokens)) {
            final NamedOccurrenceChanges changes = new NamedOccurrenceChanges(this, !supportsIncrementalNaming());
            names = new HashSet<>(names);
            tokens = new HashMap<>(tokens);
            sql = uniquifyChildNamedParameters(subQuery.rawSql(), occurrences, changes, names, tokens, subQuery.sqlPolicy);
            occurrences = changes.values;
        } else {
            sql = subQuery.rawSql();
        }

        // The gate depends only on the text and on dialect-derived state fixed in the constructor (tokenizer, dialect family,
        // quoting flags), so unchanged text already accepted under this same dialect instance needs no second check.
        // Renamed text is a new string and is always checked.
        if (sql != subQuery.rawSql() || subQuery.validatedDialect != sqlDialect) {
            checkSubQuerySnapshot(sql);

            if (sql == subQuery.rawSql() && _handlerForNamedParameter == SqlDialect.DEFAULT_NAMED_PARAMETER_HANDLER) {
                subQuery.validatedDialect = sqlDialect;
            }
        }

        mergeNamedParameterState(occurrences, names, tokens);

        // Each parent needs its own mutable binding values; copying references from the snapshot would let one parent alter every reuse.
        // appendParametersTo copies each mutable binding once, straight into this builder's list (parameters() would copy
        // them into an intermediate list first).
        subQuery.appendParametersTo(_parameters);

        _hasGeneratedParameterPlaceholder |= subQuery.hasGeneratedParameterPlaceholder;

        return sql;
    }

    /**
     * Avoid copying a child's metadata when every name is already usable. Check both base names and
     * generated names, since the second occurrence of {@code id} can collide with a literal {@code id_2}.
     * The lookups include structured-query ancestors whose bindings have not yet merged into this builder.
     */
    private boolean canMergeChildNames(final SqlPolicy policy, final Map<String, Integer> occurrences, final Set<String> names,
            final Map<String, String> tokens) {
        if (_sqlPolicy != policy || (policy != SqlPolicy.NAMED_SQL && policy != SqlPolicy.IBATIS_SQL) || !supportsIncrementalNaming() || N.notEmpty(tokens)
                || N.isEmpty(occurrences) || N.isEmpty(names)) {
            return false;
        }
        if (_namingParent == null && hasNoNamedParameterState()) {
            return true;
        }
        for (final String base : occurrences.keySet()) {
            if (namedParameterOccurrence(base) != null) {
                return false;
            }
        }
        for (final String name : names) {
            if (containsGeneratedParameterName(name)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Appends a builder-backed condition subquery and merges its parameters and placeholder metadata.
     *
     * @param subQuery the captured subquery to append; must not be {@code null}
     * @throws IllegalStateException if this builder is closed, or its named-parameter handler emits an empty token
     *         while the snapshot's placeholders are rewritten
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}, or the snapshot has generated parameter placeholders under a different
     *         SQL policy, if its placeholders must be renamed while a backslash in quoted text makes the quoted-text
     *         boundaries ambiguous, or if its SQL (after any placeholder rewrite, read under this builder's dialect) is blank,
     *         contains a semicolon outside quoted text or comments, or is not a complete syntactic {@code SELECT} query candidate
     * @throws RuntimeException if the configured named-parameter handler throws while rendering a placeholder token
     */
    final void appendSubQuerySnapshot(final SubQuerySnapshot subQuery) {
        assertNotClosed();
        N.checkArgNotNull(subQuery, cs.subQuery);

        appendSqlFragment(prepareSubQuerySnapshot(subQuery));
    }

    /**
     * Rewrites a child query's named parameters so they cannot collide with names already
     * generated on this (the parent) builder: colliding {@code <base>_<n>} names are shifted to unused
     * suffixes and the operand's placeholder tokens are replaced outside SQL quoted regions and comments.
     * {@code childParameterNames} and {@code childParameterTokens} are updated in place to the final names
     * and tokens, and {@code parentOccurrences} receives the merged occurrence bounds, ready to be
     * committed to the parent's bookkeeping after the rewritten SQL has been validated.
     *
     * @param sql the operand query text built by the child builder
     * @param childOccurrences the child's named-parameter occurrence counts per base name
     * @param parentOccurrences the parent's counts plus a private delta; updated with the merged occurrence bounds
     * @param childParameterNames the generated names emitted by the child; updated to the final names
     * @param childParameterTokens the rendered tokens per generated name, holding only tokens that differ from the
     *        default {@code ":" + name} (an absent name was rendered in the default form, as in
     *        {@link #_renderedNamedParameterTokens}); updated to the final tokens under the same rule
     * @param childSqlPolicy the SQL policy of the child builder
     * @return the operand query with collision-free parameter names (may be the unchanged {@code sql})
     * @throws IllegalArgumentException if the child generated named parameters under a different SQL policy, or if a
     *         placeholder must be rewritten under the dialect-agnostic default while a backslash in quoted text
     *         makes the quoted-text boundaries ambiguous (see {@link #rewriteChildPlaceholders(String, ChildPlaceholderRenames)})
     * @throws IllegalStateException under {@link SqlPolicy#NAMED_SQL} if this builder's named-parameter handler emits an empty token
     * @throws RuntimeException if the configured named-parameter handler throws while rendering a placeholder token
     */
    private String uniquifyChildNamedParameters(final String sql, final Map<String, Integer> childOccurrences, final NamedOccurrenceChanges parentOccurrences,
            final Set<String> childParameterNames, final Map<String, String> childParameterTokens, final SqlPolicy childSqlPolicy) {
        if (N.isEmpty(childOccurrences)) {
            return sql;
        }

        if (_sqlPolicy != childSqlPolicy) {
            throw new IllegalArgumentException(
                    "Child builders with generated named parameters must use the same SQL policy: parent=" + _sqlPolicy + ", child=" + childSqlPolicy);
        }

        if (_sqlPolicy != SqlPolicy.NAMED_SQL && _sqlPolicy != SqlPolicy.IBATIS_SQL) {
            return sql;
        }

        // The renames are planned first (the bookkeeping below) and then applied to the text in ONE simultaneous pass
        // per string-literal reading (see rewriteChildPlaceholders). Rewriting the text once per renamed name rescanned
        // the whole query and rebuilt its '#' classifier and subscript offsets every time: quadratic in the number of
        // renamed names, and through the classifier's comma-list walk also in the number of '#' temporary tables.
        // Each planned rename is keyed by the placeholder's ORIGINAL name in sql. When the bookkeeping renames a name it
        // produced itself (a suffix that a later base claims again), both renames compose into one entry, so the single
        // pass yields the text the former name-by-name rewrites produced.
        final Map<String, String> originalNameByCurrentName = new HashMap<>();
        final Map<String, String> originalTokens = new HashMap<>(); // original name -> its token in sql (NAMED_SQL)
        final Map<String, String> finalNames = new LinkedHashMap<>(); // original name -> final name
        final Map<String, String> finalTokens = new HashMap<>(); // original name -> final token (NAMED_SQL)
        final Map<String, Integer> renamedOccurrenceBounds = new HashMap<>();
        // Every token a custom handler rendered into sql, renamed or not, snapshot before the bookkeeping below changes
        // the token map: the rewrite treats each as data (see ChildPlaceholderRenames.dataTokens).
        final Set<String> childCustomTokens = new HashSet<>();

        if (_sqlPolicy == SqlPolicy.NAMED_SQL) {
            // A name absent from the token map was rendered in the default ":name" form, which is never a custom token.
            for (final Map.Entry<String, String> tokenEntry : childParameterTokens.entrySet()) {
                if (childParameterNames.contains(tokenEntry.getKey()) && !tokenEntry.getValue().equals(":" + tokenEntry.getKey())) {
                    childCustomTokens.add(tokenEntry.getValue());
                }
            }
        }

        for (final Map.Entry<String, Integer> entry : childOccurrences.entrySet()) {
            final String name = entry.getKey();
            final int parentCount = parentOccurrences.getOrDefault(name, 0);
            // User callbacks/subclasses may mutate naming state while rendering tokens; retain their live lookups.
            boolean cacheOccupiedSuffixes = supportsIncrementalNaming() && parentCount >= 0 && entry.getValue() > 1
                    && parentCount <= Integer.MAX_VALUE - entry.getValue();
            OccupiedSuffixRanges occupiedSuffixes = null;

            for (int i = entry.getValue(); i > 0; i--) {
                final String oldName = indexedNamedParameterName(name, i);

                if (!childParameterNames.contains(oldName)) {
                    continue; // this suffix was never emitted by the child (skipped due to a literal-name collision)
                }

                // Rename when the parent generated names from the same base (the child's suffixes must shift
                // past the parent's), or when this exact name collides with a parent name generated from a
                // DIFFERENT base (e.g. parent property "id_2" vs the child's "id" + "_2" suffix, or the
                // reverse) -- otherwise the same placeholder would be bound to two different values.
                final boolean rename = parentCount > 0 || containsGeneratedParameterName(oldName);
                String newName = oldName;

                if (rename) {
                    int suffix = parentCount + i;
                    final int firstSuffix = suffix;
                    int probes = 0;
                    newName = indexedNamedParameterName(name, suffix);

                    // Bump past names already taken on either side, e.g. a property literally named "<base>_<n>".
                    while (true) {
                        if (occupiedSuffixes != null) {
                            final int next = occupiedSuffixes.skip(suffix);

                            if (next != suffix) {
                                suffix = next;
                                newName = indexedNamedParameterName(name, suffix);
                            }
                        }

                        if (!containsGeneratedParameterName(newName) && !childParameterNames.contains(newName)) {
                            break;
                        }

                        if (suffix == Integer.MAX_VALUE) {
                            // Preserve the original integer-wrap behavior, without overflowing interval endpoints.
                            cacheOccupiedSuffixes = false;
                            occupiedSuffixes = null;
                        }

                        newName = indexedNamedParameterName(name, ++suffix);

                        if (cacheOccupiedSuffixes && occupiedSuffixes == null && ++probes == 8) {
                            occupiedSuffixes = new OccupiedSuffixRanges();
                        }
                    }

                    if (occupiedSuffixes != null) {
                        if (suffix == Integer.MAX_VALUE) {
                            cacheOccupiedSuffixes = false;
                            occupiedSuffixes = null;
                        } else {
                            occupiedSuffixes.add(firstSuffix, suffix);
                        }
                    }

                    renamedOccurrenceBounds.merge(name, suffix, Math::max);
                }

                boolean rewrite = rename;
                String oldToken = null;
                String newToken = null;

                if (_sqlPolicy == SqlPolicy.NAMED_SQL && !rename && _handlerForNamedParameter == SqlDialect.DEFAULT_NAMED_PARAMETER_HANDLER
                        && !childParameterTokens.containsKey(oldName)) {
                    // Kept name, default ":name" token on both sides: nothing to rewrite and no token bookkeeping to change.
                    rewrite = false;
                } else if (_sqlPolicy == SqlPolicy.NAMED_SQL) {
                    oldToken = childParameterTokens.getOrDefault(oldName, ":" + oldName);
                    newToken = renderNamedParameterToken(_handlerForNamedParameter, newName);

                    // An identical token (no rename and the parent renders the same ":name" default) needs no
                    // rewrite: only keep the token bookkeeping current.
                    rewrite = !oldToken.equals(newToken);

                    childParameterTokens.remove(oldName);

                    // Same rule as _renderedNamedParameterTokens: the default ":name" form is implied by absence.
                    if (!newToken.equals(":" + newName)) {
                        childParameterTokens.put(newName, newToken);
                    }
                }

                if (rewrite) {
                    final String originalName = originalNameByCurrentName.containsKey(oldName) ? originalNameByCurrentName.remove(oldName) : oldName;

                    if (!finalNames.containsKey(originalName)) {
                        originalTokens.put(originalName, oldToken);
                    }

                    finalNames.put(originalName, newName);
                    finalTokens.put(originalName, newToken);
                    originalNameByCurrentName.put(newName, originalName);
                }

                if (rename) {
                    childParameterNames.remove(oldName);
                    childParameterNames.add(newName);
                }
            }
        }

        for (final Map.Entry<String, Integer> entry : childOccurrences.entrySet()) {
            parentOccurrences.merge(entry.getKey(), entry.getValue(), Integer::sum);
        }

        // Literal names can force the rename to skip suffixes: two occurrences of "id" may emit
        // "id" and "id_3" because "id_2" is already occupied. Preserve that high-water mark so
        // composing this result again visits "id_3" for collision checks and handler conversion.
        for (final Map.Entry<String, Integer> entry : renamedOccurrenceBounds.entrySet()) {
            parentOccurrences.merge(entry.getKey(), entry.getValue(), Math::max);
        }

        if (finalNames.isEmpty()) {
            return sql;
        }

        final ChildPlaceholderRenames renames = new ChildPlaceholderRenames();
        renames.dataTokens.addAll(childCustomTokens);

        for (final Map.Entry<String, String> entry : finalNames.entrySet()) {
            final String originalName = entry.getKey();

            if (_sqlPolicy == SqlPolicy.NAMED_SQL) {
                final String originalToken = originalTokens.get(originalName);
                final String finalToken = finalTokens.get(originalName);

                if (originalToken.equals(finalToken)) {
                    continue; // composed renames that cancel out
                }

                if (originalToken.equals(":" + originalName)) {
                    renames.defaultTokens.put(originalName, finalToken);
                } else {
                    // A custom handler should emit distinct tokens. If several names share one,
                    // apply the first planned rewrite consistently to every occurrence.
                    renames.customTokens.putIfAbsent(originalToken, finalToken);
                }
            } else if (!originalName.equals(entry.getValue())) {
                renames.ibatisNames.put(originalName, entry.getValue());
            }
        }

        return rewriteChildPlaceholders(sql, renames);
    }

    /**
     * Occupied suffix intervals for one base's descending rename pass. Starting suffixes strictly decrease. Every
     * searched suffix is permanently occupied during this pass: at i itself the parent owns it (otherwise no rename
     * starts there); above i a child name cannot be removed by any later, lower i. The chosen new name is occupied too.
     * Freed old names below the search start are deliberately excluded. Other bases get a fresh index.
     *
     * <p>Intervals are stored from highest to lowest start; a later search can pop and skip whole intervals, then merge
     * them into its newly occupied run. Each interval is pushed/popped once, without boxing individual suffixes.</p>
     */
    private static final class OccupiedSuffixRanges {
        private int[] starts = new int[4];
        private int[] ends = new int[4];
        private int size;

        int skip(int suffix) {
            while (size > 0 && starts[size - 1] <= suffix) {
                suffix = Math.max(suffix, ends[--size] + 1);
            }

            return suffix;
        }

        void add(final int first, int last) {
            while (size > 0 && starts[size - 1] <= last + 1) {
                last = Math.max(last, ends[--size]);
            }

            if (size == starts.length) {
                starts = Arrays.copyOf(starts, size * 2);
                ends = Arrays.copyOf(ends, size * 2);
            }

            starts[size] = first;
            ends[size++] = last;
        }
    }

    /**
     * The planned placeholder renames of one child query, applied to its text in a single simultaneous pass per
     * string-literal reading (see {@link #rewriteChildPlaceholders(String, ChildPlaceholderRenames)}).
     */
    private final class ChildPlaceholderRenames {
        /** Default {@code :name} placeholders: original name to final token. */
        final Map<String, String> defaultTokens = new HashMap<>();
        /** Tokens rendered by a custom named-parameter handler: original token to final token. */
        final Map<String, String> customTokens = new HashMap<>();
        /** iBATIS <code>#{name}</code> placeholders: original name to final name. */
        final Map<String, String> ibatisNames = new HashMap<>();
        /**
         * Every token the child's custom named-parameter handler rendered into the text, renamed or not. Each is data
         * wherever it occurs: a "#name" token that keeps its name must not be read as a hash comment either, or it would
         * hide the renamed tokens after it on the same line.
         */
        final Set<String> dataTokens = new HashSet<>();

        /** Shared by the lexical readings of this immutable rename plan. */
        private CustomTokenIndex tokenIndex;

        /**
         * Renames every planned placeholder of {@code sql} at once, outside quoted regions and comments, under one
         * string-literal convention ({@code mysqlStrings}: MySQL's, whose single- and double-quoted string literals honor
         * backslash escapes; otherwise standard SQL's, doubled quotes only, with {@code E'...'} strings always honoring
         * backslash escapes).
         */
        String applyTo(final String sql, final boolean mysqlStrings, final FragmentScan scan, final int[] subscriptOpenings) {
            if (tokenIndex == null && (!dataTokens.isEmpty() || !customTokens.isEmpty())) {
                final Map<String, String> tokenTargets = new HashMap<>();
                for (final String token : dataTokens) {
                    tokenTargets.put(token, token);
                }
                tokenTargets.putAll(customTokens);
                tokenIndex = new CustomTokenIndex(tokenTargets);
            }

            // Use the same comment and quote boundaries as the clause scanner. A quote in the unconsumed
            // tail of a comment could otherwise hide a real binding and silently reuse the parent's value.
            LexicalReading reading = mysqlStrings ? LexicalReading.MYSQL_STRINGS : LexicalReading.STANDARD_ONLY[0];
            if (_dollarQuotes) {
                reading = reading.withDollarQuotes();
            }
            if (_sqlite || _dialectFamily == DialectFamily.MYSQL) {
                reading = reading.withLineFeedOnlyLineComments();
            }

            // In PostgreSQL "#" is an operator. Retain the generic hash-comment reading
            // for legacy fragments such as "t #it's ...\n" that otherwise leave a quote open.
            final boolean postgresOperators = isPostgres() && sql.indexOf('#') >= 0 && !QueryUtil.endsInPostgresQuote(sql);
            StringBuilder sb = null;
            int last = 0;

            for (int i = 0, len = sql.length(); i < len; i++) {
                final char ch = sql.charAt(i);

                // A handler-rendered token is matched BEFORE the quoted-region/comment skip: the builder generated it, so it
                // is data even where its first character could start a comment, e.g. a "#name" token on PostgreSQL, Oracle
                // or the dialect-agnostic default, whose context-aware '#' classification reads "= #id" as a hash comment.
                if (tokenIndex != null && tokenIndex.mayStartWith(ch)) {
                    final String token = tokenIndex.match(sql, i);

                    if (token != null) {
                        final String target = tokenIndex.targets.get(token);

                        if (!target.equals(token)) {
                            sb = sb == null ? new StringBuilder(sql.length() + 16) : sb;
                            sb.append(sql, last, i).append(target);
                            last = i + token.length();
                        }

                        i += token.length() - 1;
                        continue;
                    }
                }

                // The second hash of "##" must not hide a later parameter. In "##{id}" it
                // belongs to the binding instead, so let the next iteration see it.
                if (ch == '#' && isHashPairToken(sql, i, reading) && !sql.startsWith("##{", i)) {
                    i++;
                    continue;
                }
                if (ch == '#' && postgresOperators && isAliasScannerHashCommentStart(sql, i)) {
                    continue;
                }

                // A recognized array subscript can contain live parameters, unlike a bracket-quoted identifier.
                final int next = ch == '[' && Arrays.binarySearch(subscriptOpenings, i) >= 0 ? i : skipScannedQuotedOrComment(sql, i, reading, scan);

                if (next != i) {
                    i = next - 1;
                    continue;
                }

                if (ch == ':' && !defaultTokens.isEmpty()) {
                    if (i + 1 >= len || !isSqlParameterNameChar(sql.charAt(i + 1))
                            || (i > 0 && (sql.charAt(i - 1) == ':' || isSqlParameterNameChar(sql.charAt(i - 1))))) {
                        continue;
                    }

                    int end = i + 2;

                    while (end < len && isSqlParameterNameChar(sql.charAt(end))) {
                        end++;
                    }

                    final String newToken = defaultTokens.get(sql.substring(i + 1, end));

                    if (newToken != null) {
                        sb = sb == null ? new StringBuilder(sql.length() + 16) : sb;
                        sb.append(sql, last, i).append(newToken);
                        last = end;
                    }

                    i = end - 1;
                } else if (ch == '#' && !ibatisNames.isEmpty() && i + 1 < len && sql.charAt(i + 1) == '{') {
                    int end = -1;
                    for (int k = i + 2; k < len; k++) {
                        final char c = sql.charAt(k);
                        if (c == '}') {
                            end = k;
                            break;
                        }
                        if (c == '\n' || c == '\r' || (c == '#' && k + 1 < len && sql.charAt(k + 1) == '{')) {
                            break;
                        }
                    }

                    if (end < 0) {
                        continue;
                    }

                    final String newName = ibatisNames.get(sql.substring(i + 2, end));

                    if (newName != null) {
                        sb = sb == null ? new StringBuilder(sql.length() + 16) : sb;
                        sb.append(sql, last, i + 2).append(newName);
                        last = end;
                    }

                    i = end;
                }
            }

            return sb == null ? sql : sb.append(sql, last, sql.length()).toString();
        }

    }

    /**
     * Matches original custom tokens without copying candidate SQL substrings. Tiny plans use a bounded
     * direct search; larger plans use compressed prefix edges, so long shared prefixes need no node per character.
     */
    private static final class CustomTokenIndex {
        final Map<String, String> targets;
        private final String[] smallTokens;
        private final CustomTokenNode root;
        private final String firstCharacters;
        private final char[] sortedFirstCharacters;
        private final long firstCharacterMask;

        CustomTokenIndex(final Map<String, String> targets) {
            this.targets = targets;
            if (targets.size() <= 4) {
                smallTokens = targets.keySet().toArray(new String[0]);
                Arrays.sort(smallTokens, (left, right) -> Integer.compare(right.length(), left.length()));
                root = null;
                final StringBuilder starts = new StringBuilder(smallTokens.length);
                for (final String token : smallTokens) {
                    starts.append(token.charAt(0));
                }
                firstCharacters = starts.toString();
                sortedFirstCharacters = null;
                firstCharacterMask = 0;
            } else {
                smallTokens = null;
                root = new CustomTokenNode(null, 0, 0, null);
                for (final String token : targets.keySet()) {
                    root.insert(token);
                }
                // Scan the root's UTF-16 code units without boxing each unrelated SQL character.
                // Keep linear searching bounded; a broad set of token starts uses binary search.
                final char[] starts = new char[root.children.size()];
                int index = 0;
                long mask = 0;
                for (final char ch : root.children.keySet()) {
                    starts[index++] = ch;
                    mask |= 1L << ch;
                }
                firstCharacterMask = mask;
                if (starts.length <= 8) {
                    firstCharacters = new String(starts);
                    sortedFirstCharacters = null;
                } else {
                    Arrays.sort(starts);
                    firstCharacters = null;
                    sortedFirstCharacters = starts;
                }
            }
        }

        boolean mayStartWith(final char ch) {
            // A low-six-bit mask rejects most unrelated text in constant time. Colliding code
            // units still pass through the exact primitive lookup, so this cannot introduce matches.
            if (root != null && (firstCharacterMask & 1L << ch) == 0) {
                return false;
            }
            return firstCharacters != null ? firstCharacters.indexOf(ch) >= 0 : Arrays.binarySearch(sortedFirstCharacters, ch) >= 0;
        }

        String match(final String sql, final int index) {
            if (isSqlParameterNameChar(sql.charAt(index)) && index > 0 && isSqlParameterNameChar(sql.charAt(index - 1))) {
                return null;
            }
            if (smallTokens != null) {
                for (final String token : smallTokens) {
                    final int end = index + token.length();
                    if (sql.startsWith(token, index) && endsWholeToken(sql, end, token)) {
                        return token;
                    }
                }
                return null;
            }

            CustomTokenNode node = root;
            int end = index;
            String result = null;
            while (end < sql.length() && node.children != null) {
                node = node.children.get(sql.charAt(end));
                if (node == null || !sql.regionMatches(end, node.text, node.start, node.end - node.start)) {
                    break;
                }
                end += node.end - node.start;
                if (node.token != null && endsWholeToken(sql, end, node.token)) {
                    result = node.token;
                }
            }
            return result;
        }

        private static boolean endsWholeToken(final String sql, final int end, final String token) {
            return !isSqlParameterNameChar(token.charAt(token.length() - 1)) || end == sql.length() || !isSqlParameterNameChar(sql.charAt(end));
        }
    }

    /** A radix edge refers to an existing token's range; splits retain the original strings. */
    private static final class CustomTokenNode {
        private final String text;
        private int start;
        private int end;
        private String token;
        private Map<Character, CustomTokenNode> children;

        CustomTokenNode(final String text, final int start, final int end, final String token) {
            this.text = text;
            this.start = start;
            this.end = end;
            this.token = token;
        }

        void insert(final String value) {
            CustomTokenNode node = this;
            int offset = 0;
            while (offset < value.length()) {
                if (node.children == null) {
                    node.children = new HashMap<>(2);
                }
                final char first = value.charAt(offset);
                final CustomTokenNode child = node.children.get(first);
                if (child == null) {
                    node.children.put(first, new CustomTokenNode(value, offset, value.length(), value));
                    return;
                }
                int common = 1;
                final int length = Math.min(child.end - child.start, value.length() - offset);
                while (common < length && child.text.charAt(child.start + common) == value.charAt(offset + common)) {
                    common++;
                }
                offset += common;
                if (common < child.end - child.start) {
                    final CustomTokenNode suffix = new CustomTokenNode(child.text, child.start + common, child.end, child.token);
                    suffix.children = child.children;
                    child.end = child.start + common;
                    child.token = null;
                    child.children = new HashMap<>(2);
                    child.children.put(suffix.text.charAt(suffix.start), suffix);
                }
                if (offset == value.length()) {
                    child.token = value;
                    return;
                }
                node = child;
            }
        }
    }

    /**
     * Applies a child query's planned placeholder renames under this builder's string-literal convention. The rewrite must skip
     * placeholder-like text inside string literals, and where a literal ends depends on whether a backslash
     * escapes the next quote: {@code 'C:\'} is a complete literal in standard SQL (PostgreSQL, SQL Server,
     * Oracle, DB2, SQLite, H2) but an unterminated one under MySQL's backslash escapes, which MySQL also applies to
     * its {@code "..."} string literals ({@code "it\"s"}). Scanning the wrong way
     * either leaves a colliding child placeholder un-renamed (two placeholders with the same name bound to
     * different values) or rewrites text inside a literal. So the MySQL family uses backslash escapes, the other
     * explicit families standard doubled-quote escapes only ({@code E'...'} strings always honor backslashes),
     * and the dialect-agnostic default, whose convention is unknown, rewrites under both readings and fails
     * closed when they disagree -- mirroring the other default-dialect scanners, which consider both readings.
     *
     * <p>The combined query executes on this (the parent) builder's target server, whose rules classify each {@code '#'}
     * (see {@link #scanContext(String)}). On SQL Server a
     * {@code #name}/{@code ##name} temporary-table identifier is a data token, never a MySQL hash comment, so the scan
     * must not skip the rest of the line after one. Likewise {@code '['} quotes an identifier only on SQL Server, SQLite
     * and the dialect-agnostic default; on e.g. PostgreSQL it opens an array subscript whose placeholders must still be
     * rewritten. The classifier and the subscript offsets depend only on the text, so they are computed once for both readings.</p>
     *
     * @param sql the child query text
     * @param renames the planned renames
     * @return the rewritten text
     * @throws IllegalArgumentException under the dialect-agnostic default, if the two readings produce different rewrites
     */
    private String rewriteChildPlaceholders(final String sql, final ChildPlaceholderRenames renames) {
        if (renames.defaultTokens.isEmpty() && renames.customTokens.isEmpty() && renames.ibatisNames.isEmpty()) {
            return sql;
        }

        // SQLite has no array subscripts: [...] is always a bracket-quoted identifier closing at the first ']'.
        final int[] subscriptOpenings = parameterSubscriptOpenings(sql, _bracketQuotedIdentifiers && !_sqlite, _tokenizer);
        final FragmentScan scan = scanContext(sql);

        if (_dialectFamily == DialectFamily.MYSQL) {
            return renames.applyTo(sql, true, scan, subscriptOpenings);
        }

        final String standard = renames.applyTo(sql, false, scan, subscriptOpenings);

        if (_dialectFamily != DialectFamily.DEFAULT || sql.indexOf('\\') < 0 || standard.equals(renames.applyTo(sql, true, scan, subscriptOpenings))) {
            return standard;
        }

        // "Quoted text": under the standard reading the region may be a quoted identifier ("a\"), not a string literal.
        throw new IllegalArgumentException("Cannot rename the child query's named parameters: a backslash in quoted text makes the quoted-text boundaries"
                + " ambiguous (standard SQL versus MySQL backslash escapes). Configure SqlDialect.productInfo for the target database"
                + " (or avoid the backslash in the quoted text). Query: \"" + sql + "\"");
    }

    /**
     * Renders the placeholder token for a named parameter with the given handler.
     *
     * @param handler the named-parameter handler to render with
     * @param parameterName the parameter name to render
     * @return the rendered token (e.g. {@code ":name"})
     * @throws IllegalStateException if the handler emits an empty token
     * @throws RuntimeException if the configured named-parameter handler throws while rendering a placeholder token
     */
    private static String renderNamedParameterToken(final BiConsumer<StringBuilder, String> handler, final String parameterName) {
        final StringBuilder sb = new StringBuilder(parameterName.length() + 8);
        handler.accept(sb, parameterName);

        if (isEmptyNamedParameterToken(sb, 0)) {
            throw new IllegalStateException("The custom named-parameter handler emitted an empty token for: " + parameterName);
        }

        return sb.toString();
    }

    /**
     * Returns the parameter name for the given occurrence of a base name: the base name itself for the
     * first occurrence, otherwise {@code <name>_<occurrence>}.
     *
     * @param name the base parameter name
     * @param occurrence the 1-based occurrence index
     * @return the indexed parameter name
     */
    private static String indexedNamedParameterName(final String name, final int occurrence) {
        return occurrence == 1 ? name : name + "_" + occurrence;
    }

    /**
     * Returns the subscript openers the parameter scanners must leave open. Without bracket-quoted
     * identifiers every {@code [} is scanned through anyway, so the tokenizer pass is unnecessary.
     */
    private static int[] parameterSubscriptOpenings(final String sql, final boolean bracketIdentifiers, final SqlParser.Tokenizer tokenizer) {
        return bracketIdentifiers ? ParsedSql.subscriptOpeningOffsets(sql, tokenizer) : N.EMPTY_INT_ARRAY;
    }

    /**
     * Returns the index just past the quoted region or comment starting at {@code start}, or {@code start}
     * itself when none starts there, under the legacy dialect-agnostic conventions: single-quoted strings always
     * honor backslash escapes, {@code [...]} is always a bracket-quoted identifier, generic (non-MySQL) comment rules
     * apply, and a {@code '#'} is a hash comment unless {@link #isAliasScannerHashCommentStart(String, int)} says
     * otherwise. The builder's own boundary, alias, comment-guard and placeholder-rename scanners use the dialect-aware
     * variant instead.
     *
     * @param sql the SQL text to scan
     * @param start the index to inspect
     * @return the end index of the quoted region or comment, or {@code start}
     */
    private static int skipSqlQuotedOrComment(final String sql, final int start) {
        return skipSqlQuotedOrComment(sql, start, false, true, false, true);
    }

    /**
     * Boundary-scan variant with an explicit ordinary-string escape convention, optional MySQL
     * comment rules, and an explicit bracket convention: {@code [...]} is a quoted identifier only when
     * {@code bracketIdentifiers} is {@code true} (SQL Server, SQLite, and the dialect-agnostic default; a doubled {@code ]]} is read as an escaped {@code ]}, as SQL Server does); elsewhere,
     * e.g. PostgreSQL, {@code [} opens an array subscript whose content (strings, comments) is scanned
     * normally. When {@code sqlServerTempIdentifiers} is {@code true} (the caller classified this {@code '#'} as a
     * temporary-table identifier candidate), a {@code #name}/{@code ##name} identifier is a data token rather than the
     * start of a MySQL hash comment, so the scanner does not skip the rest of the line: otherwise a set-operation operand
     * such as {@code "SELECT id FROM #tmp WHERE id = :id"} had everything after {@code #tmp} skipped and the
     * named-parameter uniquify pass silently left a colliding {@code :id} in place.
     * All callers supply non-null SQL and a valid character index.
     */
    private static int skipSqlQuotedOrComment(final String sql, final int start, final boolean sqlServerTempIdentifiers, final boolean backslashEscapes,
            final boolean mysqlCommentRules, final boolean bracketIdentifiers) {
        return skipSqlQuotedOrComment(sql, start, sqlServerTempIdentifiers, backslashEscapes, mysqlCommentRules, bracketIdentifiers, false);
    }

    /**
     * {@link #skipSqlQuotedOrComment(String, int, boolean, boolean, boolean, boolean)} that additionally reads {@code //}
     * as a line comment when {@code h2LineComments} is {@code true}: {@code //} is a line comment only in H2 (PostgreSQL,
     * for one, allows it as a user-defined operator), so the dialect-aware scanners of an H2 builder set it and every
     * other caller leaves it clear.
     */
    private static int skipSqlQuotedOrComment(final String sql, final int start, final boolean sqlServerTempIdentifiers, final boolean backslashEscapes,
            final boolean mysqlCommentRules, final boolean bracketIdentifiers, final boolean h2LineComments) {
        return skipSqlQuotedOrComment(sql, start, sqlServerTempIdentifiers, backslashEscapes, mysqlCommentRules, bracketIdentifiers, h2LineComments, true);
    }

    /**
     * {@link #skipSqlQuotedOrComment(String, int, boolean, boolean, boolean, boolean, boolean)} with an explicit
     * doubled-{@code ]]} bracket-escape flag ({@code false} for SQLite, which closes bracket-quoted identifiers at the
     * first {@code ]}).
     */
    private static int skipSqlQuotedOrComment(final String sql, final int start, final boolean sqlServerTempIdentifiers, final boolean backslashEscapes,
            final boolean mysqlCommentRules, final boolean bracketIdentifiers, final boolean h2LineComments, final boolean allowEscapedBracket) {
        final int len = sql.length();
        final char ch = sql.charAt(start);

        if (ch == '\'' || ch == '"' || ch == '`' || (ch == '[' && bracketIdentifiers)) {
            final int end = quotedRegionEnd(sql, start, backslashEscapes, false, allowEscapedBracket);
            return end < 0 ? len : end;
        }

        if (ch == '-' && start + 1 < len && sql.charAt(start + 1) == '-'
                && (!mysqlCommentRules || start + 2 >= len || sql.charAt(start + 2) <= ' ' || sql.charAt(start + 2) == '\u007F')
                || h2LineComments && ch == '/' && start + 1 < len && sql.charAt(start + 1) == '/') {
            int i = start + 2;

            while (i < len && sql.charAt(i) != '\r' && sql.charAt(i) != '\n') {
                i++;
            }

            return i;
        }

        if (ch == '/' && start + 1 < len && sql.charAt(start + 1) == '*') {
            final int end = sql.indexOf("*/", start + 2);
            return end < 0 ? len : end + 2;
        }

        // Under MySQL rules only a #{...} MyBatis binding marker is data; an unterminated or blank "#{" opens a comment.
        if (ch == '#' && (mysqlCommentRules ? !isMyBatisBindingMarker(sql, start)
                : !(sqlServerTempIdentifiers && isSqlServerTempIdentifierAt(sql, start)) && isAliasScannerHashCommentStart(sql, start))) {
            int i = start + 1;

            while (i < len && sql.charAt(i) != '\r' && sql.charAt(i) != '\n') {
                i++;
            }

            return i;
        }

        return start;
    }

    /**
     * Reports whether a MyBatis <code>#{...}</code> binding marker starts at {@code hashIndex}: a {@code '#'} followed by
     * {@code '{'}, a body that is not blank ({@link Character#isWhitespace(char)}) and a {@code '}'} on the same line, with
     * no other <code>#{</code> before that {@code '}'}. No other marker is substituted: {@link ParsedSql} converts such a
     * marker to {@code ?}, or rejects it if its name before a {@code ':'} or {@code ','} is empty (<code>#{:id}</code>,
     * <code>#{, mode=IN}</code>), so neither form can silently become a comment; MySQL reads every other {@code '#'} as the
     * start of a {@code #} line comment. That includes an
     * unterminated <code>#{</code>, a blank <code>#{}</code> or <code>#{ }</code> (which {@link ParsedSql} keeps as text,
     * so {@code status = 0 #{} LIMIT 1} loses its LIMIT), and the outer of two nested openers (<code>#{a #{b}</code>,
     * which {@link ParsedSql} rejects). Stopping at a nested opener also keeps the scans that start at successive openers
     * disjoint, so a scanner that asks at every {@code '#'} stays linear: each opener used to scan forward to the same
     * {@code '}'}, which made <code>"#{".repeat(n) + "}"</code> quadratic.
     *
     * @param sql the text to inspect
     * @param hashIndex the index of a {@code '#'} in {@code sql}
     * @return {@code true} if a binding marker starts at {@code hashIndex}
     */
    static boolean isMyBatisBindingMarker(final String sql, final int hashIndex) {
        final int len = sql.length();

        if (hashIndex + 1 >= len || sql.charAt(hashIndex + 1) != '{') {
            return false;
        }

        boolean blank = true;

        for (int i = hashIndex + 2; i < len; i++) {
            final char ch = sql.charAt(i);

            if (ch == '}') {
                return !blank;
            }

            if (ch == '\n' || ch == '\r' || ch == '#' && i + 1 < len && sql.charAt(i + 1) == '{') {
                return false;
            }

            if (blank && !Character.isWhitespace(ch)) {
                blank = false;
            }
        }

        return false;
    }

    /**
     * Whether {@code sql} holds a {@code '#'} that MySQL may read as the start of a line comment: any {@code '#'} that does
     * not open a <code>#{...}</code> binding marker (see {@link #isMyBatisBindingMarker(String, int)}), quoted or not. A
     * {@code false} answer proves that no reading of {@code sql} has a {@code '#'} comment, so callers skip their
     * comment scans for the common MyBatis-style text whose every {@code '#'} is a marker ({@code a = #{a} AND b = #{b}}).
     * Linear: a marker's scan ends at the next <code>#{</code>, and a lone {@code '#'} inside a marker answers at once.
     *
     * @param sql the text to inspect
     * @return {@code true} if some {@code '#'} in {@code sql} is not a binding marker
     */
    static boolean mayOpenHashComment(final String sql) {
        for (int i = sql.indexOf('#'); i >= 0; i = sql.indexOf('#', i + 1)) {
            if (!isMyBatisBindingMarker(sql, i)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Returns the index just past the quoted string or identifier opened at {@code start} ({@code '}, {@code "},
     * {@code `} or a bracket-quoted {@code [}), or {@code -1} when it is not terminated. A doubled closing character
     * ({@code ''}, {@code ""}, {@code ``}, {@code ]]}) is an escaped one. A backslash escapes the next character of a
     * single-quoted string when {@code backslashEscapes} is set or the string has an {@code E} prefix, and of a
     * double-quoted string only when {@code doubleQuotedBackslashEscapes} is set (MySQL's {@code "..."} string literal);
     * otherwise quoted identifiers use doubling only.
     */
    private static int quotedRegionEnd(final String sql, final int start, final boolean backslashEscapes, final boolean doubleQuotedBackslashEscapes) {
        return quotedRegionEnd(sql, start, backslashEscapes, doubleQuotedBackslashEscapes, true);
    }

    /**
     * {@link #quotedRegionEnd(String, int, boolean, boolean)} with an explicit doubled-{@code ]]} bracket-escape flag:
     * SQL Server escapes a literal {@code ]} inside {@code [...]} as {@code ]]}, whereas SQLite closes at the first
     * {@code ]} with no escape sequence.
     */
    private static int quotedRegionEnd(final String sql, final int start, final boolean backslashEscapes, final boolean doubleQuotedBackslashEscapes,
            final boolean allowEscapedBracket) {
        final char ch = sql.charAt(start);
        if (ch == '[' && !allowEscapedBracket) {
            final int end = sql.indexOf(']', start + 1);
            return end < 0 ? -1 : end + 1;
        }

        final boolean escapes = ch == '\'' ? backslashEscapes || isSqlEscapeStringPrefix(sql, start) : ch == '"' && doubleQuotedBackslashEscapes;
        final int end = SqlParser.quotedTokenEndIndex(sql, start + 1, ch == '[' ? ']' : ch, escapes);
        return end == sql.length() ? -1 : end + 1;
    }

    /**
     * Expression boundaries must agree with the tokenizer. An apostrophe inside an Oracle q-quoted
     * string cannot expose an AS, comma, or comment. Keep other dialects' ordinary string rules.
     * The parser returns the closing index, while the builder needs the first index after it.
     */
    private int expressionQuoteEnd(final String sql, final int start, final boolean backslashEscapes, final boolean doubleQuotedBackslashEscapes,
            final SqlParser.QuoteScanMemo quotes) {
        if (sql.charAt(start) == '\'' && (_dialectFamily == DialectFamily.ORACLE || _dialectFamily == DialectFamily.DEFAULT)) {
            final int end = SqlParser.parameterQuotedRegionEnd(sql, start, backslashEscapes || isSqlEscapeStringPrefix(sql, start), quotes);
            if (end == sql.length() && _dialectFamily == DialectFamily.DEFAULT) {
                return quotedRegionEnd(sql, start, backslashEscapes, doubleQuotedBackslashEscapes);
            }
            return end == sql.length() ? -1 : end + 1;
        }

        return quotedRegionEnd(sql, start, backslashEscapes, doubleQuotedBackslashEscapes, !_sqlite);
    }

    /** Recognizes a standalone PostgreSQL escape-string prefix immediately before a single quote. */
    static boolean isSqlEscapeStringPrefix(final String sql, final int quoteIndex) {
        return quoteIndex > 0 && (sql.charAt(quoteIndex - 1) == 'E' || sql.charAt(quoteIndex - 1) == 'e') && isStandalonePrefix(sql, quoteIndex);
    }

    static boolean isSqlByteStringPrefix(final String sql, final int quoteIndex) {
        return quoteIndex > 0 && (sql.charAt(quoteIndex - 1) == 'B' || sql.charAt(quoteIndex - 1) == 'b') && isStandalonePrefix(sql, quoteIndex);
    }

    private static boolean isStandalonePrefix(final String sql, final int quoteIndex) {
        if (quoteIndex == 1) {
            return true;
        }

        final char beforePrefix = sql.charAt(quoteIndex - 2);
        // A trailing E or B in a type name, including a name with combining marks, is part of the identifier.
        return beforePrefix < 128 && beforePrefix != '_' && beforePrefix != '$' && !Character.isLetterOrDigit(beforePrefix);
    }

    /** Reports whether {@code ch} can be part of a named-parameter name (letter, digit, {@code _}, dot, or non-ASCII). */
    private static boolean isSqlParameterNameChar(final char ch) {
        return ch == '_' || ch == '.' || (ch >= '0' && ch <= '9') || (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || ch >= 128;
    }

    /**
     * Adds a FOR UPDATE clause to lock selected rows.
     *
     * <p>{@code FOR UPDATE} is the last clause: every other clause ({@code WHERE}, {@code ORDER BY}, pagination, a set
     * operation) must be added before it. It is emitted as {@code FOR UPDATE}; SQL Server (which locks rows through table
     * hints such as {@code WITH (UPDLOCK)}) and SQLite do not accept it, so on those dialects this method is rejected.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .where(Filters.equal("id", 1))
     *                 .forUpdate()
     *                 .build().query();
     * // Output: SELECT * FROM users WHERE id = ? FOR UPDATE
     * }</pre>
     *
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, is not building a SELECT query (or is in
     *                               condition-only mode), the current SELECT segment has not been completed
     *                               by {@code from(...)}, {@code FOR UPDATE} has already been set on this
     *                               builder, a preceding qualified JOIN has not been completed with
     *                               {@code on(...)}/{@code using(...)}, or the dialect is SQL Server or SQLite
     */
    public This forUpdate() {
        checkIfAlreadyCalled(SK.FOR_UPDATE);

        _sb.append(_SPACE_FOR_UPDATE);

        return self();
    }

    /**
     * Sets a single column or raw assignment expression for an UPDATE operation.
     *
     * <p>If {@code expr} contains a top-level {@code =} sign outside quoted text, it is treated as a complete assignment and no
     * placeholder is generated (identifiers are still normalized according to the naming policy).
     * Otherwise, it is treated as a column name and a parameter placeholder
     * ({@code = ?}, {@code = :name}, or {@code = #{name}}) is appended based on the SQL policy.</p>
     *
     * <p>Equality signs inside a quoted identifier, a quoted literal, or a parenthesized/array-subscript
     * expression in the assignment target do not count as the assignment operator.</p>
     *
     * <p>Quote handling follows the configured dialect. For the default dialect, a backslash can require both
     * standard and backslash-escaped readings; a top-level assignment found under either reading is preserved.
     * This method does not validate SQL grammar. An unterminated quoted region does not supply an assignment
     * operator under that reading.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Raw assignment expression (already contains '='):
     * String sql = PSC.update("users")
     *                 .set("name = 'John'")
     *                 .where(Filters.equal("id", 1))
     *                 .build().query();
     * // Output: UPDATE users SET name = 'John' WHERE id = ?
     *
     * // Column name (placeholder is generated):
     * String sql2 = PSC.update("users")
     *                  .set("status")
     *                  .where(Filters.equal("id", 1))
     *                  .build().query();
     * // Output: UPDATE users SET status = ? WHERE id = ?
     * }</pre>
     *
     * @param expr a column name (placeholder will be appended) or a complete {@code col = value} assignment
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent an {@code UPDATE},
     *                               or a post-SET clause such as {@code WHERE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank, or contains a SQL comment token, or
     *         names a sub-entity property of the UPDATE's entity (which expands to the sub-entity's columns);
     *         or if the UPDATE target table name contains an unterminated block comment (checked when the statement prefix is emitted).
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This set(final String expr) {
        checkUpdateOperation();
        checkSqlFragmentNotBlank(expr, cs.expr);

        return set(Array.asList(expr));
    }

    /**
     * Sets columns for UPDATE operation with a collection of property or column names.
     * Generates parameterized placeholders ({@code ?}, {@code :name}, or {@code #{name}}) based on the SQL policy.
     * If an item contains a top-level {@code =} sign outside quoted text, it is treated as a raw SET expression and no placeholder is appended.
     * Quote handling follows the dialect and fallback rules described by {@link #set(String)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("firstName", "lastName", "email");
     * String sql = PSC.update("users")
     *                 .set(columns)
     *                 .where("id = ?")
     *                 .build().query();
     * // Output: UPDATE users SET first_name = ?, last_name = ?, email = ? WHERE id = ?
     * }</pre>
     *
     * @param propOrColumnNames the collection of columns to update
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent an {@code UPDATE},
     *                               or a post-SET clause such as {@code WHERE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null} or empty, or contains a {@code null}, empty, or blank element, or an element containing a SQL comment token,
     *         two column names generating assignments to the same rendered target, or a sub-entity property of the UPDATE's entity,
     *         or if the UPDATE target table name contains an unterminated block comment (checked when the statement prefix is emitted).
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This set(final Collection<String> propOrColumnNames) {
        checkUpdateOperation();
        final List<String> propOrColumnNamesSnapshot = copyAndValidateSqlFragments(propOrColumnNames, "propOrColumnNames");

        return mutateAtomically(false, () -> appendSetColumns(propOrColumnNamesSnapshot));
    }

    /**
     * Renders a validated SET column list after the public entry point has installed its checkpoint.
     *
     * @throws IllegalStateException if this builder is closed or a named-parameter handler emits an empty token
     * @throws IllegalArgumentException if a column names a sub-entity property of the UPDATE's entity or contains a SQL
     *         comment token, two generated assignments target the same column, or the UPDATE target table name contains an
     *         unterminated block comment (checked when the statement prefix is emitted)
     * @throws RuntimeException if the configured named-parameter handler throws while rendering a placeholder
     */
    private void appendSetColumns(final List<String> propOrColumnNamesSnapshot) {
        for (final String columnName : propOrColumnNamesSnapshot) {
            checkSetTargetIsNotSubEntityProperty(columnName);
        }

        boolean comma = beginSetList();
        final int[] targets = assignmentTargets(propOrColumnNamesSnapshot.size());

        for (final String columnName : propOrColumnNamesSnapshot) {
            if (comma) {
                _sb.append(_COMMA_SPACE);
            }
            comma = true;

            if (containsSetAssignment(columnName)) {
                appendColumnName(columnName);
                continue;
            }

            // Check generated targets after mapping. A raw assignment already includes its own expression.
            appendAssignmentColumn(columnName, targets);
            _sb.append(_SPACE_EQUAL_SPACE);
            switch (_sqlPolicy) {
                case RAW_SQL, PARAMETERIZED_SQL -> {
                    _hasGeneratedParameterPlaceholder = true;
                    _sb.append(SK._QUESTION_MARK);
                }
                case NAMED_SQL -> appendNamedParameter(nextNamedParameterName(columnName));
                case IBATIS_SQL -> _sb.append("#{").append(nextNamedParameterName(columnName)).append('}');
                default -> throw new UnsupportedOperationException("SQL policy not supported: " + _sqlPolicy);
            }
        }

        _propOrColumnNames = null;
    }

    /** Reports whether a SET item already carries its own assignment operator. */
    private boolean containsSetAssignment(final String expression) {
        if (expression.indexOf('=') < 0) {
            return false;
        }

        final int[] subscriptOpenings = _bracketQuotedIdentifiers && !_sqlite && expression.indexOf('[') >= 0
                ? parameterSubscriptOpenings(expression, true, _tokenizer)
                : N.EMPTY_INT_ARRAY;

        // An '=' in a delimited column name or an array-index expression is part of the assignment
        // target, so it must not suppress its generated placeholder. Reuse the dialect's quote rules.
        final SqlParser.QuoteScanMemo quotes = expressionQuoteMemo(expression);
        for (final LexicalReading reading : lexicalReadings(expression, false, false)) {
            int depth = 0;

            for (int i = 0, len = expression.length(); i < len; i++) {
                final char ch = expression.charAt(i);
                final int dollarQuoteEnd = ch == '$' && reading.dollarQuotes() ? SqlParser.dollarQuoteEnd(expression, i, _h2) : 0;
                final boolean subscriptBracket = ch == '[' && Arrays.binarySearch(subscriptOpenings, i) >= 0;

                if (!subscriptBracket && (dollarQuoteEnd != 0 || isScannedQuoteStart(ch))) {
                    final int end = dollarQuoteEnd != 0 ? dollarQuoteEnd
                            : expressionQuoteEnd(expression, i, reading.backslashEscapes(), reading.doubleQuotedBackslashEscapes(), quotes);

                    if (end < 0) {
                        // This reading cannot establish an assignment after the open quote; another reading may still find one.
                        break;
                    }

                    i = end - 1;
                } else if (ch == '(' || ch == '[') {
                    depth++;
                } else if ((ch == ')' || ch == ']') && depth > 0) {
                    depth--;
                } else if (ch == '=' && depth == 0) {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Performs the same pre-validation as {@link #set(Collection)} and renders the SET column list,
     * relying on the caller's already-installed mutation checkpoint instead of opening a second one.
     * @throws IllegalStateException if this builder is closed, is not an UPDATE, already emitted a post-SET clause,
     *         or a configured named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if the column collection is null or empty or a column is null, blank, or contains a SQL comment token,
     *         two generated assignments target the same column, a column names a sub-entity,
     *         or the UPDATE target table name contains an unterminated block comment
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    private void validateAndAppendSetColumns(final Collection<String> propOrColumnNames) {
        checkUpdateOperation();
        final List<String> propOrColumnNamesSnapshot = copyAndValidateSqlFragments(propOrColumnNames, "propOrColumnNames");

        appendSetColumns(propOrColumnNamesSnapshot);
    }

    /**
     * Sets UPDATE columns to the supplied values in map iteration order. A {@link SubQuery}
     * value must select one column. Use {@link Filters#expr(String)} for a column reference.
     * Names in a single assignment list must render as distinct columns. For example, with snake case
     * naming, {@code firstName} and {@code first_name} would both assign {@code first_name}.
     * The check compares exact spelling after removing outer padding and is local to this call.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> values = new LinkedHashMap<>();
     * values.put("firstName", "John");
     * values.put("lastName", "Doe");
     * String sql = PSC.update("users")
     *                 .set(values)
     *                 .where(Filters.equal("id", 1))
     *                 .build().query();
     * // Output: UPDATE users SET first_name = ?, last_name = ? WHERE id = ?
     * }</pre>
     *
     * @param props map of column names to values
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent an {@code UPDATE},
     *                               or a post-SET clause such as {@code WHERE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code props} is {@code null} or empty, contains a non-string, blank or
     *         duplicate key, two keys targeting the same rendered column, a {@link NamedProperty} value,
     *         a structured subquery with a known projection width other
     *         than one, or a key containing a SQL comment token,
     *         or a key naming a sub-entity property of the UPDATE's entity (which expands to the sub-entity's columns);
     *         or if a rendered value contains an invalid condition or incompatible subquery, or, under
     *         {@code RAW_SQL}, a non-finite floating-point value or a Number whose text is not a decimal SQL literal;
     *         or if the UPDATE target table name contains an unterminated block comment (checked when the statement prefix is emitted).
     * @throws UnsupportedOperationException if a nested subquery's entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    public This set(final Map<String, Object> props) {
        checkUpdateOperation();
        final Map<String, Object> propsSnapshot = copyAndValidateSqlFragmentMap(props, "props");

        return mutateAtomically(false, () -> appendSetProperties(propsSnapshot));
    }

    /**
     * Sets one UPDATE column to a supplied value. Ordinary values are rendered according to this
     * builder's SQL policy (bound for parameterized/named policies and inlined for raw SQL), while
     * a {@link SqlExpression} is embedded as an expression. A {@link SubQuery} must select one column.
     * Use {@link Filters#expr(String)} to reference another column. A literal {@code null} value must be cast
     * ({@code set("status", (Object) null)}): uncast, the call also matches {@link #set(Object, Set)} and does not compile.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * PSC.update("users").set("status", "INACTIVE");
     * // UPDATE users SET status = ?
     *
     * PSC.update("users").set("loginCount", SqlExpression.of("login_count + 1"));
     * // UPDATE users SET login_count = login_count + 1
     * }</pre>
     *
     * @param propOrColumnName the property or column to assign
     * @param value the value to render according to the SQL policy, or a {@link SqlExpression} to embed
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent an UPDATE, or a post-SET clause has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, or blank, or contains a SQL comment token;
     *         or if a target is a sub-entity or one of its columns, a value is a {@link NamedProperty} or quantified operand,
     *         or a structured value subquery has a known column count other than one,
     *         or if a rendered value contains an invalid condition or incompatible subquery, or, under
     *         {@code RAW_SQL}, a non-finite floating-point value or a Number whose text is not a decimal SQL literal;
     *         or if the UPDATE target table name contains an unterminated block comment (checked when the statement prefix is emitted).
     * @throws UnsupportedOperationException if a nested subquery's entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    public This set(final String propOrColumnName, final Object value) {
        checkUpdateOperation();
        checkSqlFragmentNotBlank(propOrColumnName, "propOrColumnName");

        // A subclass may override the public set(Map) to validate or transform assignments, so for any subclass the
        // assignments still go through it; exactly SqlBuilder renders them directly, without set(Map)'s copy and re-validation.
        if (getClass() != SqlBuilder.class) {
            return set(Collections.singletonMap(propOrColumnName, value));
        }

        return mutateAtomically(false, () -> {
            final boolean continued = beginSetList();
            appendSetAssignment(continued, propOrColumnName, value, null);
            _propOrColumnNames = null;
        });
    }

    /**
     * Sets two UPDATE columns to supplied values in argument order. Each ordinary value is rendered
     * according to this builder's SQL policy; a {@link SqlExpression} is embedded as an expression.
     *
     * <p><b>Usage Example:</b></p>
     * <pre>{@code
     * PSC.update("users").set("firstName", "Ada", "status", "ACTIVE");
     * // UPDATE users SET first_name = ?, status = ?
     * }</pre>
     *
     * @param propOrColumnName1 the first property or column to assign
     * @param value1 the first value to render, or a {@link SqlExpression} to embed
     * @param propOrColumnName2 the second property or column to assign
     * @param value2 the second value to render, or a {@link SqlExpression} to embed
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent an UPDATE, or a post-SET clause has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if either property or column name is {@code null}, empty, or blank, contains a SQL
     *         comment token, or if the same name or rendered column is given more than once;
     *         or if a target is a sub-entity or one of its columns, a value is a {@link NamedProperty} or quantified operand,
     *         or a structured value subquery has a known column count other than one,
     *         or if a rendered value contains an invalid condition or incompatible subquery, or, under
     *         {@code RAW_SQL}, a non-finite floating-point value or a Number whose text is not a decimal SQL literal;
     *         or if the UPDATE target table name contains an unterminated block comment (checked when the statement prefix is emitted).
     * @throws UnsupportedOperationException if a nested subquery's entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    public This set(final String propOrColumnName1, final Object value1, final String propOrColumnName2, final Object value2) {
        checkUpdateOperation();
        checkSqlFragmentNotBlank(propOrColumnName1, "propOrColumnName1");
        checkSqlFragmentNotBlank(propOrColumnName2, "propOrColumnName2");
        checkNoDuplicateSetName(propOrColumnName1, propOrColumnName2);

        // A subclass may override the public set(Map) to validate or transform assignments, so for any subclass the
        // assignments still go through it; exactly SqlBuilder renders them directly, without set(Map)'s copy and re-validation.
        if (getClass() != SqlBuilder.class) {
            return set(N.asMap(propOrColumnName1, value1, propOrColumnName2, value2));
        }

        return mutateAtomically(false, () -> {
            final boolean continued = beginSetList();
            final int[] targets = assignmentTargets(2);
            appendSetAssignment(continued, propOrColumnName1, value1, targets);
            appendSetAssignment(true, propOrColumnName2, value2, targets);
            _propOrColumnNames = null;
        });
    }

    /**
     * Sets three UPDATE columns to supplied values in argument order. Each ordinary value is rendered
     * according to this builder's SQL policy; a {@link SqlExpression} is embedded as an expression.
     * For more assignments, use {@link #set(Map)} with a {@link LinkedHashMap} to preserve order.
     *
     * <p><b>Usage Example:</b></p>
     * <pre>{@code
     * PSC.update("users").set("firstName", "Ada", "status", "ACTIVE",
     *         "updatedAt", SqlExpression.of("CURRENT_TIMESTAMP"));
     * // UPDATE users SET first_name = ?, status = ?, updated_at = CURRENT_TIMESTAMP
     * }</pre>
     *
     * @param propOrColumnName1 the first property or column to assign
     * @param value1 the first value to render, or a {@link SqlExpression} to embed
     * @param propOrColumnName2 the second property or column to assign
     * @param value2 the second value to render, or a {@link SqlExpression} to embed
     * @param propOrColumnName3 the third property or column to assign
     * @param value3 the third value to render, or a {@link SqlExpression} to embed
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent an UPDATE, or a post-SET clause has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if any property or column name is {@code null}, empty, or blank, contains a SQL
     *         comment token, or if the same name or rendered column is given more than once;
     *         or if a target is a sub-entity or one of its columns, a value is a {@link NamedProperty} or quantified operand,
     *         or a structured value subquery has a known column count other than one,
     *         or if a rendered value contains an invalid condition or incompatible subquery, or, under
     *         {@code RAW_SQL}, a non-finite floating-point value or a Number whose text is not a decimal SQL literal;
     *         or if the UPDATE target table name contains an unterminated block comment (checked when the statement prefix is emitted).
     * @throws UnsupportedOperationException if a nested subquery's entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    public This set(final String propOrColumnName1, final Object value1, final String propOrColumnName2, final Object value2, final String propOrColumnName3,
            final Object value3) {
        checkUpdateOperation();
        checkSqlFragmentNotBlank(propOrColumnName1, "propOrColumnName1");
        checkSqlFragmentNotBlank(propOrColumnName2, "propOrColumnName2");
        checkSqlFragmentNotBlank(propOrColumnName3, "propOrColumnName3");
        checkNoDuplicateSetName(propOrColumnName1, propOrColumnName2);
        checkNoDuplicateSetName(propOrColumnName1, propOrColumnName3);
        checkNoDuplicateSetName(propOrColumnName2, propOrColumnName3);

        // A subclass may override the public set(Map) to validate or transform assignments, so for any subclass the
        // assignments still go through it; exactly SqlBuilder renders them directly, without set(Map)'s copy and re-validation.
        if (getClass() != SqlBuilder.class) {
            return set(N.asMap(propOrColumnName1, value1, propOrColumnName2, value2, propOrColumnName3, value3));
        }

        return mutateAtomically(false, () -> {
            final boolean continued = beginSetList();
            final int[] targets = assignmentTargets(3);
            appendSetAssignment(continued, propOrColumnName1, value1, targets);
            appendSetAssignment(true, propOrColumnName2, value2, targets);
            appendSetAssignment(true, propOrColumnName3, value3, targets);
            _propOrColumnNames = null;
        });
    }

    /**
     * Rejects a repeated column name in the positional {@code set(name, value, name, value[, name, value])}
     * overloads, where a map-backed assignment list would otherwise silently collapse the duplicate.
     *
     * @param first one property or column name (the caller validates blank names before this check)
     * @param second another property or column name
     * @throws IllegalArgumentException if {@code first} is non-blank and equal to {@code second}
     */
    private static void checkNoDuplicateSetName(final String first, final String second) {
        if (Strings.isNotBlank(first) && first.equals(second)) {
            throw new IllegalArgumentException("Duplicate property or column name in set(...): " + first);
        }
    }

    /**
     * Renders a validated SET property map after the public entry point has installed its checkpoint.
     *
     * @throws IllegalStateException if this builder is closed, a nested subquery is incomplete or has out-of-order
     *         clauses, or a named-parameter handler emits an empty token
     * @throws IllegalArgumentException if a column contains a SQL comment token, a nested condition or subquery
     *         is invalid, or a RAW_SQL number is non-finite or its text is not a decimal SQL literal
     * @throws UnsupportedOperationException if nested entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if a named-parameter handler or a raw value's custom string conversion throws
     */
    private void appendSetProperties(final Map<String, Object> propsSnapshot) {
        // When set() is chained (called more than once), _sb already has SET content and
        // a comma must separate it from the next assignment list.
        int i = beginSetList() ? 1 : 0;
        final int[] targets = assignmentTargets(propsSnapshot.size());

        for (final Map.Entry<String, Object> entry : propsSnapshot.entrySet()) {
            appendSetAssignment(i++ > 0, entry.getKey(), entry.getValue(), targets);
        }

        _propOrColumnNames = null;
    }

    /**
     * Renders SET assignments from parallel property names and values, like {@link #appendSetProperties(Map)} without
     * staging the pairs in a map. The names must be distinct and non-blank (entity property names are).
     *
     * @param propNames the property names, in rendering order
     * @param values the values, {@code values[k]} belonging to the {@code k}-th name
     */
    private void appendSetPropertyValues(final Collection<String> propNames, final Object[] values) {
        int i = beginSetList() ? 1 : 0;
        int k = 0;
        final int[] targets = assignmentTargets(propNames.size());

        for (final String propName : propNames) {
            appendSetAssignment(i++ > 0, propName, values[k++], targets);
        }

        _propOrColumnNames = null;
    }

    /** Starts (or continues) the SET list and returns whether an earlier {@code set(...)} call already rendered assignments. */
    private boolean beginSetList() {
        init(false);

        final boolean continued = _setListStarted;
        _setListStarted = true;

        return continued;
    }

    /**
     * Rejects a SET target that names a sub-entity property of the UPDATE's entity, or a {@code root.prop} path below
     * one: the property would expand to the sub-entity's table-qualified column list ({@code SET device.id, device.name = ?}),
     * which is no assignment target, and the path names a column of the sub-entity's table ({@code SET device.name = ?}),
     * which the single-table UPDATE cannot assign (mirrors the INSERT check in {@code checkInsertColumnsAreNotSubEntityColumns}).
     *
     * @throws IllegalArgumentException if {@code propName} names a sub-entity property of the current entity or a path below one
     */
    private void checkSetTargetIsNotSubEntityProperty(final String propName) {
        if (expandsAsSubEntityProperty(propName, false)
                || (_entityInfo != null && N.notEmpty(_entityInfo.subEntityPropNameList) && isSubEntityPropPath(stripSelectItemPadding(propName)))) {
            throw new IllegalArgumentException("UPDATE cannot assign the sub-entity property '" + propName
                    + "': it expands to the columns of the sub-entity's table. Assign plain columns of the target table instead");
        }
    }

    /** Renders one {@code column = value} SET assignment under this builder's SQL policy, preceded by a comma if requested. */
    private void appendSetAssignment(final boolean leadingComma, final String propName, final Object value, final int[] targets) {
        checkSetTargetIsNotSubEntityProperty(propName);
        checkAssignmentValue(value);

        if (leadingComma) {
            _sb.append(_COMMA_SPACE);
        }

        appendAssignmentColumn(propName, targets);

        _sb.append(_SPACE_EQUAL_SPACE);

        appendParameter(propName, value);
    }

    // A list of up to four columns needs at most six comparisons and no hash calculations.
    private static final int SMALL_ASSIGNMENT_COUNT = 4;

    /**
     * Indexes [start, end) ranges of rendered column names in the SQL buffer. A small snapshot uses
     * one pair per name in encounter order. Larger snapshots use an open-addressed table at half capacity.
     */
    private static int[] assignmentTargets(final int size) {
        return size < 2 ? null : new int[Math.multiplyExact(size, size <= SMALL_ASSIGNMENT_COUNT ? 2 : 4)];
    }

    /** Uses the actual output of the column hook, including any mapping or subclass customization. */
    private void appendAssignmentColumn(final String propName, final int[] targets) {
        int start = _sb.length();
        appendColumnName(propName);

        if (targets == null) {
            return;
        }

        int end = _sb.length();
        while (start < end && QueryUtil.isControlOrSpaceChar(_sb.charAt(start))) {
            start++;
        }
        while (end > start && QueryUtil.isControlOrSpaceChar(_sb.charAt(end - 1))) {
            end--;
        }

        int slot = 0;
        if (targets.length > SMALL_ASSIGNMENT_COUNT * 2) {
            int hash = 0;
            for (int i = start; i < end; i++) {
                hash = 31 * hash + _sb.charAt(i);
            }
            slot = (hash & Integer.MAX_VALUE) % (targets.length / 2) * 2;
        }

        // Every target follows INSERT INTO ... ( or UPDATE ... SET, so zero is an unused offset.
        while (targets[slot] != 0) {
            final int previous = targets[slot];
            if (targets[slot + 1] - previous == end - start) {
                int i = 0;
                while (i < end - start && _sb.charAt(previous + i) == _sb.charAt(start + i)) {
                    i++;
                }
                if (i == end - start) {
                    throw new IllegalArgumentException("Duplicate assignment to column: " + _sb.substring(start, end));
                }
            }

            slot = slot + 2 == targets.length ? 0 : slot + 2;
        }

        targets[slot] = start;
        targets[slot + 1] = end;
    }

    /**
     * Performs the same pre-validation as {@link #set(Map)} and renders the SET property map,
     * relying on the caller's already-installed mutation checkpoint instead of opening a second one.
     * @param props the SET property map
     * @param argName the caller's parameter name, used in validation messages
     * @param excludedPropNames names to omit before rendering, or {@code null} to include every entry
     * @throws IllegalStateException if this builder is closed, is not an UPDATE, already emitted a post-SET clause,
     *         a nested subquery is incomplete, or a configured named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if a column is null, blank, or contains a SQL comment token, or a rendered value has an invalid condition,
     *         incompatible subquery, or non-finite or non-decimal RAW_SQL number
     * @throws UnsupportedOperationException if nested entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    private void validateAndAppendSetProperties(final Map<?, ?> props, final String argName, final Set<String> excludedPropNames) {
        final Map<String, Object> snapshot = QueryUtil.copyDistinctKeys(props, argName);

        if (N.notEmpty(excludedPropNames)) {
            N.checkArgument(!snapshot.isEmpty(), "entity map must not be empty");
            // Type-check before calling a sorted set's comparator. Only retained keys become SQL fragments.
            snapshot.keySet().removeIf(excludedPropNames::contains);
            N.checkArgument(!snapshot.isEmpty(), "No properties remain after exclusions are applied");
        }

        checkUpdateOperation();
        checkSqlFragmentKeysNotBlank(snapshot, argName);
        appendSetProperties(snapshot);
    }

    /**
     * Sets properties to update from an entity object, a {@code Map}, or a single column-name {@code String}.
     * For bean entities, properties annotated as {@code @NonUpdatable}, {@code @ReadOnly}, {@code @ReadOnlyId},
     * or {@code @Transient} are automatically excluded.
     *
     * <p><b>Usage Example:</b></p>
     * <pre>{@code
     * String sql = PSC.update("account")
     *                 .set(accountEntity)
     *                 .where(Filters.equal("id", 1))
     *                 .build().query();
     * }</pre>
     *
     * @param entity the entity object, {@code Map<String, Object>}, or column-name {@code String} containing properties to set
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent an {@code UPDATE},
     *                               or a post-SET clause such as {@code WHERE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code entity} is {@code null}; if {@code entity} is a {@code Collection} or array
     *         (use {@link #set(Collection)} for column lists); if a {@code String} {@code entity} is empty or blank or
     *         contains a SQL comment token; if a {@code Map} {@code entity} is empty, has duplicate or non-string keys, or has a {@code null}, empty, or blank
     *         key or a key containing a SQL comment token; or if any other {@code entity} is not an instance of an entity
     *         bean class or its bean has no updatable property;
     *         or if two properties target the same rendered column, a target is a sub-entity or one of its columns, a value is a {@link NamedProperty} or quantified operand,
     *         or a structured value subquery has a known column count other than one,
     *         or if a rendered value contains an invalid condition or incompatible subquery, or, under
     *         {@code RAW_SQL}, a non-finite floating-point value or a Number whose text is not a decimal SQL literal;
     *         or if the UPDATE target table name contains an unterminated block comment (checked when the statement prefix is emitted).
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if reading an entity property invokes a getter that throws, or reflective property access fails;
     *         or if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    public This set(final Object entity) {
        return set(entity, null);
    }

    /**
     * Sets properties to update from an entity object, a {@code Map}, or a single column-name {@code String},
     * excluding the specified properties. For bean entities, properties annotated as {@code @NonUpdatable},
     * {@code @ReadOnly}, {@code @ReadOnlyId}, or {@code @Transient} are also excluded.
     * Entity metadata selection, bean-property extraction, and SET rendering are atomic: if a getter or
     * parameter renderer fails, this builder is restored to the state it had before this call.
     *
     * <p><b>Usage Example:</b></p>
     * <pre>{@code
     * Set<String> excluded = N.asSet("createdDate", "version");
     * String sql = PSC.update("account")
     *                 .set(accountEntity, excluded)
     *                 .where(Filters.equal("id", 1))
     *                 .build().query();
     * }</pre>
     *
     * @param entity the entity object, {@code Map<String, Object>}, or column-name {@code String} containing properties to set
     * @param excludedPropNames property names to exclude from the update (may be {@code null}); ignored when
     *        {@code entity} is a column-name {@code String}
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent an {@code UPDATE},
     *                               or a post-SET clause such as {@code WHERE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code entity} is {@code null}; if {@code entity} is a {@code Collection} or array
     *         (use {@link #set(Collection)} for column lists); if a {@code String} {@code entity} is empty or blank or
     *         contains a SQL comment token; if a {@code Map} {@code entity} has non-string or duplicate keys, a retained
     *         key that is blank or contains a SQL comment token, or no entries left after exclusions; or if any other
     *         {@code entity} is not an instance of an entity bean class or its bean has no updatable property remaining
     *         after exclusions are applied;
     *         or if two properties target the same rendered column, a target is a sub-entity or one of its columns, a value is a {@link NamedProperty} or quantified operand,
     *         or a structured value subquery has a known column count other than one,
     *         or if a rendered value contains an invalid condition or incompatible subquery, or, under
     *         {@code RAW_SQL}, a non-finite floating-point value or a Number whose text is not a decimal SQL literal;
     *         or if the UPDATE target table name contains an unterminated block comment (checked when the statement prefix is emitted).
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if reading an entity property invokes a getter that throws, or reflective property access fails;
     *         or if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    public This set(final Object entity, final Set<String> excludedPropNames) {
        checkUpdateOperation();
        N.checkArgNotNull(entity, cs.entity);

        return mutateAtomically(false, () -> {
            if (entity instanceof String) {
                checkSqlFragmentNotBlank((String) entity, cs.entity);
                validateAndAppendSetColumns(Array.asList((String) entity));
                return;
            }

            if (entity instanceof final Map<?, ?> props) {
                validateAndAppendSetProperties(props, cs.entity, excludedPropNames);
                return;
            }

            if (entity instanceof Collection || entity.getClass().isArray()) {
                throw new IllegalArgumentException(
                        "A Collection or array is not a valid entity for set(Object, Set). Use set(Collection<String>) for column lists.");
            }

            final Class<?> entityClass = entity.getClass();
            final Collection<String> propNames = QueryUtil.updatePropNames(entityClass, excludedPropNames);
            N.checkArgNotEmpty(propNames, "No updatable properties remain after exclusions are applied");
            setEntityClass(entityClass);
            // Read every value before rendering anything, as before; the distinct, non-blank entity property names need
            // no map to stage the pairs.
            final Object[] values = new Object[propNames.size()];
            int k = 0;

            for (final String propName : propNames) {
                values[k++] = _entityInfo.getPropValue(entity, propName);
            }

            checkUpdateOperation();
            appendSetPropertyValues(propNames, values);
        });
    }

    /**
     * Sets all updatable properties from an entity class for UPDATE operation.
     * Properties marked with {@code @NonUpdatable}, {@code @ReadOnly}, {@code @ReadOnlyId}, or {@code @Transient} annotations are excluded.
     *
     * <p><b>Usage Example:</b></p>
     * <pre>{@code
     * String sql = PSC.update("account")
     *                 .set(Account.class)
     *                 .where(Filters.equal("id", 1))
     *                 .build().query();
     * }</pre>
     *
     * @param entityClass the entity class to get properties from
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent an {@code UPDATE},
     *                               or a post-SET clause such as {@code WHERE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not an entity bean class, declares no updatable property,
     *         or two properties generate assignments to the same column,
     *         or if the UPDATE target table name contains an unterminated block comment (checked when the statement prefix is emitted).
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This set(final Class<?> entityClass) {
        return set(entityClass, (Set<String>) null);
    }

    /**
     * Ensures that a SET assignment API is used only in the SET-list portion of a live UPDATE builder.
     *
     * @throws IllegalStateException if this builder is closed, does not represent an {@code UPDATE},
     *         or a post-SET clause such as {@code WHERE} has already been emitted
     */
    private void checkUpdateOperation() {
        assertNotClosed();

        if (_op != OperationType.UPDATE) {
            throw new IllegalStateException("set() requires an UPDATE builder, but current operation is: " + _op);
        }

        final String laterClause = firstCalledClause(0);

        if (laterClause != null) {
            throw new IllegalStateException("set() must be called before the '" + laterClause + "' clause");
        }
    }

    /**
     * Sets updatable properties from an entity class for UPDATE operation, excluding specified properties.
     * Properties marked with {@code @NonUpdatable}, {@code @ReadOnly}, {@code @ReadOnlyId}, or
     * {@code @Transient} are automatically excluded. Entity metadata selection and SET rendering are
     * atomic: if parameter rendering fails, this builder is restored to its state before this call.
     *
     * <p><b>Usage Example:</b></p>
     * <pre>{@code
     * Set<String> excluded = N.asSet("lastUpdateTime");
     * String sql = PSC.update("account")
     *                 .set(Account.class, excluded)
     *                 .where(Filters.equal("id", 1))
     *                 .build().query();
     * }</pre>
     *
     * @param entityClass the entity class to get properties from
     * @param excludedPropNames additional properties to exclude from the update
     * @return this SqlBuilder instance for method chaining
     * @throws IllegalStateException if this builder is closed, does not represent an {@code UPDATE},
     *                               or a post-SET clause such as {@code WHERE} has already been emitted;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not an entity bean class, or no updatable property
     *         remains after exclusions are applied, or two retained properties generate assignments to the same column,
     *         or if the UPDATE target table name contains an unterminated block comment (checked when the statement prefix is emitted).
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public This set(final Class<?> entityClass, final Set<String> excludedPropNames) {
        checkUpdateOperation();
        N.checkArgNotNull(entityClass, cs.entityClass);
        final Collection<String> propNames = QueryUtil.updatePropNames(entityClass, excludedPropNames);
        N.checkArgNotEmpty(propNames, "No updatable properties remain after exclusions are applied");

        return mutateAtomically(false, () -> {
            setEntityClass(entityClass);
            validateAndAppendSetColumns(propNames);
        });
    }

    /**
     * Returns the list of parameter values accumulated so far for the generated SQL.
     * For parameterized SQL (using {@code ?}), this list contains the actual values in order.
     * For named SQL, this list contains the values corresponding to named parameters.
     *
     * <p>This is a live, unmodifiable view of the builder's internal parameter buffer; to retrieve the
     * finished SQL and parameters together (after which the builder is closed), use {@link #build()}.</p>
     *
     * @return an unmodifiable view of the parameter values
     */
    protected List<Object> parameters() {
        return Collections.unmodifiableList(_parameters);
    }

    /**
     * Generates the final SQL string and its parameters as an {@link SP} pair, then releases resources.
     * This is the canonical method for obtaining the SQL output from a builder.
     * Once final rendering begins, the builder is closed even if rendering fails. A rejected incomplete
     * qualified JOIN leaves the builder open so its {@code on(...)} or {@code using(...)} connector can be supplied.
     * Closing releases the pooled SQL buffer and clears {@code _props}, {@code _propsList},
     * {@code _propOrColumnNames}, {@code _propOrColumnNameAliases}, and {@code _multiSelects}.
     * Subclasses must capture any needed staged inputs before final rendering.
     *
     * <p>To get just the SQL string, call {@code build().query()}. To get the parameter values,
     * call {@code build().parameters()}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get SQL and parameters together
     * SP sqlPair = PSC.select("*")
     *                 .from("account")
     *                 .where(Filters.equal("status", "ACTIVE"))
     *                 .build();
     * // sqlPair.query() returns: "SELECT * FROM account WHERE status = ?"
     * // sqlPair.parameters() returns: ["ACTIVE"]
     *
     * // Get just the SQL string
     * String sql = PSC.select("*")
     *                 .from("users")
     *                 .where(Filters.equal("status", "ACTIVE"))
     *                 .build()
     *                 .query();
     * // Output: SELECT * FROM users WHERE status = ?
     * }</pre>
     *
     * @return an SP (SQL-Parameters) pair containing the SQL string and parameter list
     * @throws IllegalStateException if this method is called inside a mutation of this builder, after the builder has already been closed by a prior
     *         call to {@code build()}, or if the statement is incomplete (e.g. a query segment staged columns or a
     *         select modifier that no {@code from(...)} rendered, an INSERT has no target table, or an UPDATE has no
     *         SET columns, or a qualified JOIN was appended without a following {@code on(...)}/{@code using(...)});
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    public SP build() {
        assertNotClosed();

        // A callback can reach this builder while a clause is half written. Consuming it would publish
        // partial SQL and return the buffer to the pool before the enclosing checkpoint can restore it.
        if (_openMutationCheckpoints != 0) {
            throw new IllegalStateException("Cannot build a statement while a clause is being rendered");
        }

        if (_joinConditionAllowed) {
            throw new IllegalStateException(
                    "The statement ends with an incomplete qualified JOIN; call on(...) or using(...) before build()" + hiddenJoinConnectorHint());
        }

        String sql = null;

        try {
            init(true);

            sql = !_sb.isEmpty() && _sb.charAt(0) == ' ' ? _sb.substring(1) : _sb.toString();
        } finally {
            releaseResources();
        }

        if (logger.isDebugEnabled()) {
            logger.debug("Built SQL metadata. Operation: {}, policy: {}, length: {}, parameter count: {}", _op, _sqlPolicy, sql.length(), _parameters.size());
        }

        // SP's canonical constructor snapshots even a wrapped list, so a subclass retaining access to
        // this protected buffer cannot mutate an already built result.
        return new SP(sql, ImmutableList.copyOf(_parameters));
    }

    /**
     * Releases this builder's pooled SQL buffer and drops staged inputs and rollback-journal references.
     * Idempotent: decrements {@link #activeStringBuilderCounter} only when a buffer was still held.
     */
    final void releaseResources() {
        if (_sb != null) {
            Objectory.recycle(_sb);
            _sb = null;
            activeStringBuilderCounter.decrementAndGet();
        }

        // Consumed or abandoned builders need only their result parameters and placeholder metadata for composition.
        // Drop staged inputs and the rollback journal so retaining a closed builder cannot retain copied batch rows or undo entries.
        _props = null;
        _propsList = null;
        _propOrColumnNames = null;
        _propOrColumnNameAliases = null;
        _multiSelects = null;
        _subEntityValidatedMultiSelects = null;
        _mutationJournal = null;
    }

    /**
     * Applies a function to the SQL-Parameters pair and returns the result.
     * This is useful for executing the SQL directly with a data access framework.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Account> accounts = PSC.select("*")
     *     .from("account")
     *     .where(Filters.equal("status", "ACTIVE"))
     *     .apply(sp -> jdbcTemplate.query(sp.query(), accountRowMapper, sp.parameters().toArray()));
     * }</pre>
     *
     * @param <T> the return type of the function
     * @param <E> the exception type that may be thrown
     * @param function the function to apply to the SP pair; must not be {@code null}
     * @return the result of applying the function
     * @throws IllegalStateException if this builder is closed or the statement is incomplete (see {@link #build()});
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code function} is {@code null};
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     * @throws E if invoking {@code function} with the built SQL and parameters throws an exception
     */
    @Beta
    public <T, E extends Exception> T apply(final Throwables.Function<? super SP, T, E> function) throws IllegalStateException, IllegalArgumentException, E {
        assertNotClosed();
        N.checkArgNotNull(function, cs.function);

        return function.apply(build());
    }

    /**
     * Applies a bi-function to the SQL string and parameters separately and returns the result.
     * This is useful for executing the SQL directly with a data access framework that takes SQL and parameters separately.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> updates = new LinkedHashMap<>();
     * updates.put("status", "INACTIVE");
     *
     * int count = PSC.update("account")
     *     .set(updates)
     *     .where(Filters.lessThan("lastLogin", "2025-01-01"))
     *     .apply((sql, params) -> jdbcTemplate.update(sql, params.toArray()));
     * }</pre>
     *
     * @param <T> the return type of the function
     * @param <E> the exception type that may be thrown
     * @param function the bi-function to apply to the SQL and parameters; must not be {@code null}
     * @return the result of applying the function
     * @throws IllegalStateException if this builder is closed or the statement is incomplete (see {@link #build()});
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code function} is {@code null};
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     * @throws E if invoking {@code function} with the built SQL and parameters throws an exception
     */
    @Beta
    public <T, E extends Exception> T apply(final Throwables.BiFunction<? super String, ? super List<Object>, T, E> function)
            throws IllegalStateException, IllegalArgumentException, E {
        assertNotClosed();
        N.checkArgNotNull(function, cs.function);

        final SP sP = build();

        return function.apply(sP.query, sP.parameters);
    }

    /**
     * Accepts a consumer for the SQL-Parameters pair.
     * This is useful for executing the SQL with a data access framework when no return value is needed.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> account = new LinkedHashMap<>();
     * account.put("name", "Alice");
     * account.put("email", "alice@example.com");
     * account.put("status", "ACTIVE");
     *
     * PSC.insert(account)
     *    .into("account")
     *    .accept(sp -> jdbcTemplate.update(sp.query(), sp.parameters().toArray()));
     * }</pre>
     *
     * @param <E> the exception type that may be thrown
     * @param consumer the consumer to accept the SP pair; must not be {@code null}
     * @throws IllegalStateException if this builder is closed or the statement is incomplete (see {@link #build()});
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code consumer} is {@code null};
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     * @throws E if invoking {@code consumer} with the built SQL and parameters throws an exception
     */
    @Beta
    public <E extends Exception> void accept(final Throwables.Consumer<? super SP, E> consumer) throws IllegalStateException, IllegalArgumentException, E {
        assertNotClosed();
        N.checkArgNotNull(consumer, cs.consumer);

        consumer.accept(build());
    }

    /**
     * Accepts a bi-consumer for the SQL string and parameters separately.
     * This is useful for executing the SQL with a data access framework when no return value is needed.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * PSC.deleteFrom("account")
     *    .where(Filters.equal("status", "DELETED"))
     *    .accept((sql, params) -> {
     *        logger.info("Executing SQL with {} parameters", params.size());
     *        jdbcTemplate.update(sql, params.toArray());
     *    });
     * }</pre>
     *
     * @param <E> the exception type that may be thrown
     * @param consumer the bi-consumer to accept the SQL and parameters; must not be {@code null}
     * @throws IllegalStateException if this builder is closed or the statement is incomplete (see {@link #build()});
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if {@code consumer} is {@code null};
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     * @throws E if invoking {@code consumer} with the built SQL and parameters throws an exception
     */
    @Beta
    public <E extends Exception> void accept(final Throwables.BiConsumer<? super String, ? super List<Object>, E> consumer)
            throws IllegalStateException, IllegalArgumentException, E {
        assertNotClosed();
        N.checkArgNotNull(consumer, cs.consumer);

        final SP sP = build();

        consumer.accept(sP.query, sP.parameters);
    }

    /**
     * Finalizes and consumes this builder, validates that the resulting statement is a complete,
     * syntactic {@code SELECT} query candidate (as classified by {@code SqlParser.isSyntacticallyReadQuery}; a
     * syntactic check, not a read-only guarantee), rejects semicolons outside quoted text or comments, and
     * captures it for use as a condition or derived-table subquery.
     *
     * <p>{@link #build()} runs before SELECT validation, so once finalization begins this builder is
     * consumed even if the completed SQL is subsequently rejected. The returned snapshot receives the
     * parameter list already stabilized by {@link SP} and defensively copies arrays, {@code Date}s and {@code Calendar}s;
     * each parent receives fresh copies of those values. All other values remain shared by reference.
     * The source builder's generated-placeholder maps
     * and set are retained by reference as ownership-transferred metadata and must be treated as read-only.
     * Parent builders create working copies for collision rewriting, so the snapshot can be reused.</p>
     *
     * @return a reusable internal snapshot containing the SQL, parameters, SQL policy, and generated-placeholder metadata
     * @throws IllegalStateException if this builder is incomplete, has already been consumed, is in the middle of a mutation,
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if the built statement is blank, contains a semicolon outside quoted text or comments,
     *         or is not a complete syntactic {@code SELECT} query candidate;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    final SubQuerySnapshot buildSubQuery() {
        final SP sp = build();
        checkSubQuerySnapshot(sp.query());

        // A subclass can retain and mutate these protected collections after build(). Only the built-in
        // builder can transfer ownership directly. Keep occurrence order because it determines suffixes.
        final boolean transfer = getClass() == SqlBuilder.class;
        final SubQuerySnapshot snapshot = new SubQuerySnapshot(sp.query(), sp.parameters(), _sqlPolicy, _hasGeneratedParameterPlaceholder,
                requiresSetOperationIsolation(),
                transfer ? emptyIfNull(_namedParameterNameOccurrences) : new LinkedHashMap<>(emptyIfNull(_namedParameterNameOccurrences)),
                transfer ? emptyIfNull(_generatedNamedParameterNames) : new HashSet<>(emptyIfNull(_generatedNamedParameterNames)),
                transfer ? emptyIfNull(_renderedNamedParameterTokens) : new HashMap<>(emptyIfNull(_renderedNamedParameterTokens)));
        // A reusable snapshot can outlive the application object captured by a custom handler.
        if (snapshot.rawSql() == sp.query() && _handlerForNamedParameter == SqlDialect.DEFAULT_NAMED_PARAMETER_HANDLER) {
            snapshot.validatedDialect = sqlDialect; // the text just passed the gate above
        }

        return snapshot;
    }

    /**
     * Finalizes and consumes this builder, validates that the resulting statement is a complete,
     * syntactic {@code SELECT} query candidate (as classified by {@code SqlParser.isSyntacticallyReadQuery}; a
     * syntactic check, not a read-only guarantee), rejects semicolons outside quoted text or comments, and
     * captures it as a reusable {@link SubQuery}. The returned snapshot retains
     * the rendered SQL, parameter values, SQL policy, and generated-placeholder metadata so it can be
     * safely composed into an enclosing builder without losing binding order.
     * Arrays (including nested arrays), {@code Date}s and {@code Calendar}s are copied when captured and
     * whenever bindings are returned or composed into a parent, so mutating a returned binding cannot alter
     * the snapshot or another parent. All other values remain shared by reference.
     *
     * <p>Finalization begins before SELECT validation, so this builder is consumed whether snapshot
     * creation succeeds or the built SQL is rejected. If the captured SQL contains generated
     * placeholders, an enclosing builder must use the same SQL policy; compatibility is checked when
     * the snapshot is composed.</p>
     *
     * <p>Snapshots can be reused across dialects, so the statement must pass the shared
     * {@link SqlParser#isSyntacticallyReadQuery(String) syntactic check} even on a dialect-specific
     * builder. For example, an Oracle literal such as {@code q'[it's fine]'} is valid for
     * {@link #build()} but leaves a string open under ordinary SQL quoting. Bind such values as
     * parameters or use standard escaping ({@code 'it''s fine'}) in a reusable subquery.</p>
     *
     * <p><b>Usage Example:</b></p>
     * <pre>{@code
     * SubQuery paidOrders = PSC.select("userId")
     *     .from("orders")
     *     .where(Filters.gt("total", 100))
     *     .toSubQuery();
     *
     * SP result = PSC.select("*")
     *     .from("users")
     *     .where(Filters.in("id", paidOrders))
     *     .build();
     * }</pre>
     *
     * @return a reusable builder-backed subquery snapshot
     * @throws IllegalStateException if this builder is incomplete, has already been consumed, is in the middle of a mutation,
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if the built statement is blank, contains a semicolon outside quoted text or comments,
     *         or is not a complete syntactic {@code SELECT} query candidate;
     *         or if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    @Beta
    public SubQuery toSubQuery() {
        return buildSubQuery();
    }

    /**
     * Builds the SQL and prints the resulting query string to standard output.
     * This finalizes the builder (it cannot be reused after this call) and is intended for
     * debugging and development.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * PSC.select("*")
     *    .from("account")
     *    .where(Filters.between("age", 18, 65))
     *    .debugPrint();
     * // Prints: SELECT * FROM account WHERE age BETWEEN ? AND ?
     * }</pre>
     *
     * @throws IllegalStateException if the builder has already been closed by a prior call to {@code build()}, or if the
     *         statement is incomplete (see {@link #build()});
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered,
     *         or the UPDATE/DELETE target table name contains an unterminated block comment.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    @Beta
    public void debugPrint() {
        N.println(build().query());
    }

    /**
     * Ensures this builder is still open.
     *
     * @throws IllegalStateException if the builder has been closed by {@code build()} or a terminal helper
     */
    protected void assertNotClosed() {
        if (_sb == null) {
            throw new IllegalStateException("SqlBuilder is closed and cannot be reused after build() was called");
        }
    }

    /** Centralizes the cast required by the recursive type parameter for fluent return values. */
    @SuppressWarnings("unchecked")
    private This self() {
        return (This) this;
    }

    /**
     * Lazily emits the leading SQL keyword for the current operation (UPDATE/DELETE) into the buffer
     * the first time it is required, and validates that {@code from()} has been called for QUERY operations.
     * A trailing line comment in the UPDATE/DELETE target table name is ended with a newline.
     * If the buffer is already non-empty, nothing is emitted; only the completeness checks below run.
     *
     * @param setForUpdate when {@code true} and the current operation is UPDATE, the staged
     *                     {@code _propOrColumnNames} are emitted as a {@code SET col = ?} list.
     *                     When {@code false}, the SET list is left to the caller (typically
     *                     {@link #set(Collection)}). Has no effect for non-UPDATE operations.
     * @throws IllegalStateException if this builder is closed; or if the operation is {@code QUERY} but {@code from(...)} has not
     *         been called and this builder is not in condition-only mode; if a query segment started
     *         by a set operation or {@code INSERT ... SELECT} staged columns (or a select modifier)
     *         that no {@code from(...)} ever rendered; if {@code setForUpdate} is {@code true} for
     *         an UPDATE with no columns staged and no prior {@code set(...)} call; if the operation is
     *         INSERT and no {@code into(...)} target table has been set;
     *         or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}.
     * @throws IllegalArgumentException if a staged UPDATE column is null, blank, or contains a SQL comment token when its SET list is rendered;
     *         or if the UPDATE/DELETE target table name contains an unterminated block comment when the statement prefix is emitted.
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    protected void init(final boolean setForUpdate) {
        assertNotClosed();

        // Note: any change, please take a look at: Dsl.renderCondition(final Condition cond, final Class<?> entityClass) first.

        if (_op == OperationType.ADD && Strings.isEmpty(_tableName)) {
            throw new IllegalStateException("into() must be called to specify the target table before building an INSERT statement");
        }

        if (!_sb.isEmpty()) {
            if (_op == OperationType.UPDATE && setForUpdate && !_setListStarted) {
                throw new IllegalStateException("set() must be called to specify the columns to update before building an UPDATE statement");
            }

            if (_op == OperationType.QUERY && !_hasFromBeenSet && !_isForConditionOnly) {
                // A set operation (union/intersect/...) stages new columns and resets _hasFromBeenSet, and an
                // INSERT ... SELECT started by into() likewise still needs its FROM. If the follow-up from(...)
                // never happens, the staged columns would otherwise be dropped silently here, emitting truncated
                // SQL such as "SELECT id FROM t UNION " or "INSERT INTO account (first_name)". The columns may
                // be staged in any of the three select forms: plain names, name-alias map, or multi-selects.
                if (N.notEmpty(_propOrColumnNames) || N.notEmpty(_propOrColumnNameAliases) || N.notEmpty(_multiSelects)) {
                    throw new IllegalStateException("from() must be called to complete the current query segment "
                            + "(a set operation or INSERT ... SELECT was started but no from(...) followed)");
                }

                // A select modifier staged after a verbatim set-operation sub-query (e.g. union("SELECT ..."))
                // has no pending SELECT to attach to (_selectKeywordEndIdx < 0) and no from(...) can legally
                // follow, so it would be dropped silently.
                if (Strings.isNotEmpty(_selectModifier) && _selectKeywordEndIdx < 0) {
                    throw new IllegalStateException("A select modifier ('" + _selectModifier
                            + "') was set but there is no SELECT segment to apply it to (the preceding set operation appended a complete sub-query)");
                }
            }

            return;
        }

        if (_op == OperationType.UPDATE) {
            // Finalizing an UPDATE (setForUpdate == true: called from build()/where()/append(...)) with no
            // columns staged by update(Class, ...) and no prior set(...) call would emit an empty SET list
            // ("UPDATE t SET  WHERE ..."), so fail fast instead. set(...) itself initializes with
            // setForUpdate == false and then writes the assignments.
            if (setForUpdate && !_setListStarted && N.isEmpty(_propOrColumnNames)) {
                throw new IllegalStateException("set() must be called to specify the columns to update before building an UPDATE statement");
            }

            checkTargetTableName();

            _sb.append(_UPDATE);

            _sb.append(_SPACE);
            appendSqlFragment(_tableName);

            _sb.append(_SPACE_SET_SPACE);

            if (setForUpdate && N.notEmpty(_propOrColumnNames)) {
                set(_propOrColumnNames);
            }
        } else if (_op == OperationType.DELETE) {
            checkTargetTableName();

            _sb.append(_DELETE);
            _sb.append(_SPACE);
            _sb.append(_FROM);
            _sb.append(_SPACE);
            // A trailing line comment ("t -- c") is terminated, or it would swallow the WHERE clause and delete every row.
            appendSqlFragment(_tableName);
        } else if (_op == OperationType.QUERY && !_hasFromBeenSet && !_isForConditionOnly) {
            throw new IllegalStateException("from() method must be called before building query for operation: " + _op);
        }
    }

    /**
     * Rejects an UPDATE/DELETE target table name that is blank, consists only of control or space characters, or opens a
     * block comment it never closes, before the statement prefix is emitted. Such names are already rejected by
     * {@link Dsl} ({@code update(String)} / {@code deleteFrom(String)}, and the entity's {@code @Table} name taken by
     * {@code update(Class)} / {@code deleteFrom(Class)}); this is a backstop for a target table name set otherwise (for
     * example by a subclass).
     *
     * @throws IllegalArgumentException if the target table name is empty or blank, consists only of control or space
     *         characters or comments, or contains an unterminated block comment
     */
    private void checkTargetTableName() {
        if (_tableName != null) {
            checkTableNameNotBlank(_tableName, "tableName");
            final String rejection = tableReferenceRejection("tableName", _tableName);

            if (rejection != null) {
                throw new IllegalArgumentException(rejection);
            }
        }
    }

    /**
     * Sets the entity class for this query builder and initializes the associated bean info
     * and property-to-column-name mapping if the class is a bean class.
     *
     * @param entityClass the entity class to set
     * @throws IllegalStateException if this builder is closed
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected void setEntityClass(final Class<?> entityClass) {
        assertNotClosed();
        _entityClass = entityClass;

        if (Beans.isBeanClass(entityClass)) {
            _entityInfo = ParserUtil.getBeanInfo(entityClass);
            _propColumnNameMap = propToColumnInfoMap(entityClass, _namingPolicy);
        } else {
            _entityInfo = null;
            _propColumnNameMap = null;
        }
    }

    /**
     * Sets the parameter for raw SQL (inlines the value directly into the SQL string).
     * A {@link Condition} value (a {@link SqlExpression} included) is rendered through
     * {@link #appendConditionAsParameter(Condition)}, with this builder's naming policy, and {@link Filters#QME} as a
     * {@code ?} placeholder. Any other value is rendered as {@link SqlExpression#renderValue(Object)} renders it (strings quoted with each
     * {@code '} doubled), except that under the MySQL dialect family each backslash inside a quoted string
     * literal is also doubled, because MySQL reads a backslash there as an escape character (a value ending
     * in {@code \} would otherwise escape the closing quote), and that under the SQL Server and Oracle dialect families a
     * {@code Boolean} renders as {@code 1}/{@code 0}, because T-SQL and Oracle (before 23ai) have no {@code TRUE}/{@code FALSE}
     * literals.
     *
     * @param propValue the value to render into the SQL string
     * @throws IllegalStateException if this builder is closed; or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if {@code propValue} is a {@code Float} or {@code Double} that is {@code NaN} or
     *         infinite, or another {@code Number} whose text is not a valid numeric literal;
     *         or if a rendered condition contains an unsupported condition type, an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    protected void setParameterForRawSql(final Object propValue) {
        assertNotClosed();
        // These final JDK wrapper types always produce valid decimal literals. Append their
        // primitive values directly; arbitrary Number implementations still need validation.
        if (propValue instanceof Integer || propValue instanceof Short || propValue instanceof Byte) {
            _sb.append(((Number) propValue).intValue());
        } else if (propValue instanceof Long) {
            _sb.append(((Long) propValue).longValue());
        } else if (Filters.QME.equals(propValue)) {
            _hasGeneratedParameterPlaceholder = true;
            _sb.append(SK._QUESTION_MARK);
        } else if (propValue instanceof Condition) {
            appendConditionAsParameter((Condition) propValue);
        } else {
            _sb.append(renderRawSqlLiteral(propValue));
        }
    }

    /**
     * Renders a value as an inline SQL literal for {@code RAW_SQL}: {@link SqlExpression#renderValue(Object)}, except
     * that under the MySQL dialect family each backslash inside a quoted string literal (a {@code String}, or any other
     * value rendered through its string form, such as a {@code Character}) is doubled, and under the SQL Server and Oracle
     * dialect families a {@code Boolean} renders as {@code 1}/{@code 0}.
     *
     * <p>MySQL (and MariaDB) read a backslash in a string literal as an escape character unless the server runs with
     * {@code NO_BACKSLASH_ESCAPES}. Quote doubling alone is then not enough: the value {@code x\} would render as
     * {@code 'x\'}, whose {@code \'} MySQL reads as an escaped quote, so the literal swallows the SQL after it and a
     * following value such as {@code " OR 1=1 -- "} becomes executable SQL; {@code a\b} would be stored as {@code a}
     * plus a backspace. Doubling the backslash keeps the stored value equal to the Java string. On a server running with
     * {@code NO_BACKSLASH_ESCAPES} the doubled backslashes are stored literally; use a parameterized builder there (as
     * for any untrusted value). Every other dialect family keeps the SQL-standard rendering, in which a backslash is an
     * ordinary character.</p>
     *
     * @param value the value to render
     * @return the literal SQL text, as {@link SqlExpression#renderValue(Object)} returns it
     * @throws IllegalArgumentException if {@code value} is a {@code Float} or {@code Double} that is {@code NaN} or
     *         infinite, or another {@code Number} whose text is not a valid numeric literal; see {@link SqlExpression#renderValue(Object)}
     * @throws RuntimeException if a custom Number or object string conversion throws an unchecked exception
     */
    private String renderRawSqlLiteral(final Object value) {
        if (value instanceof final Boolean bool && (_dialectFamily == DialectFamily.SQL_SERVER || _dialectFamily == DialectFamily.ORACLE)) {
            // T-SQL has no TRUE/FALSE literals ("flag = true" is an invalid column reference); a BIT compares to 1/0.
            // Oracle before 23ai has no SQL BOOLEAN type either: a flag is a NUMBER(1)/CHAR column compared to 1/0.
            return bool ? "1" : "0";
        }

        final String rendered = SqlExpression.renderValue(value);

        // Mirrors the dispatch of SqlExpression.renderValue: everything except null, numbers, booleans, SqlExpressions
        // and Conditions renders as one quoted string literal whose only escape is quote doubling, so doubling every
        // backslash of the rendered literal is the same as escaping the value's text before quoting it.
        if (_dialectFamily == DialectFamily.MYSQL && rendered != null && rendered.indexOf('\\') >= 0 && value != null
                && !(value instanceof Number || value instanceof Boolean || value instanceof SqlExpression || value instanceof Condition)) {
            return rendered.replace("\\", "\\\\");
        }

        return rendered;
    }

    /**
     * Sets the parameter for parameterized SQL (uses '?' placeholder and adds value to parameter list).
     * A {@link Condition} value is instead rendered through {@link #appendConditionAsParameter(Condition)}, and
     * {@link Filters#QME} as a {@code ?} placeholder without a bound value.
     *
     * @param propValue the value to bind to the {@code ?} placeholder
     * @throws IllegalStateException if this builder is closed; or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if a rendered condition contains an unsupported condition type, an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    protected void setParameterForParameterizedSql(final Object propValue) {
        assertNotClosed();
        if (Filters.QME.equals(propValue)) {
            _hasGeneratedParameterPlaceholder = true;
            _sb.append(SK._QUESTION_MARK);
        } else if (propValue instanceof Condition) {
            appendConditionAsParameter((Condition) propValue);
        } else {
            _hasGeneratedParameterPlaceholder = true;
            _sb.append(SK._QUESTION_MARK);

            _parameters.add(propValue);
        }
    }

    /**
     * Sets the parameter for named SQL: renders the next unique placeholder name derived from {@code propName} (see
     * {@link #nextNamedParameterName(String)}) with the named-parameter handler and adds the value to the parameter list.
     * A {@link Condition} value is instead rendered through {@link #appendConditionAsParameter(Condition)}, and
     * {@link Filters#QME} as a placeholder without a bound value.
     *
     * @param propName the property or parameter name for the named SQL placeholder
     * @param propValue the value to bind to the named parameter
     * @throws IllegalStateException if this builder is closed; or if the named-parameter handler emits an empty token
     * @throws IllegalArgumentException if a rendered condition contains an unsupported condition type, an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    protected void setParameterForNamedSql(final String propName, final Object propValue) {
        assertNotClosed();
        if (Filters.QME.equals(propValue)) {
            final String namedPropName = nextNamedParameterName(propName);
            appendNamedParameter(namedPropName);
        } else if (propValue instanceof Condition) {
            appendConditionAsParameter((Condition) propValue);
        } else {
            final String namedPropName = nextNamedParameterName(propName);
            appendNamedParameter(namedPropName);

            _parameters.add(propValue);
        }
    }

    /**
     * Renders a named-parameter token into the SQL buffer with this builder's handler and, for set-operation
     * collision handling, records the rendered token in {@link #_renderedNamedParameterTokens} when it differs from
     * the default {@code ":" + parameterName} (an absent entry means the default form was rendered).
     *
     * @param parameterName the parameter name to emit
     * @throws IllegalStateException if the handler emits an empty token
     * @throws RuntimeException if the configured named-parameter handler throws while rendering a placeholder token
     */
    private void appendNamedParameter(final String parameterName) {
        if (_handlerForNamedParameter == SqlDialect.DEFAULT_NAMED_PARAMETER_HANDLER) {
            _sb.append(':').append(parameterName);
            return;
        }
        final int start = _sb.length();
        _handlerForNamedParameter.accept(_sb, parameterName);

        if (isEmptyNamedParameterToken(_sb, start)) {
            throw new IllegalStateException("The named-parameter handler emitted an empty token for: " + parameterName);
        }

        if (!isDefaultNamedParameterToken(_sb, start, parameterName)) {
            putWithMutationUndo(writableRenderedNamedParameterTokens(), parameterName, _sb.substring(start));
        }
    }

    // Padding alone would record a binding without a placeholder. Inspect just the newly appended
    // span so a valid custom token keeps its original spelling and surrounding whitespace.
    private static boolean isEmptyNamedParameterToken(final StringBuilder sb, final int start) {
        for (int i = start, end = sb.length(); i < end; i++) {
            if (!QueryUtil.isControlOrSpaceChar(sb.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Reports whether the text of {@code sb} from {@code start} to its end is the default token {@code ":" + parameterName},
     * which {@link #_renderedNamedParameterTokens} does not store (compared in place, without a substring).
     */
    private static boolean isDefaultNamedParameterToken(final StringBuilder sb, final int start, final String parameterName) {
        final int nameLength = parameterName.length();

        if (sb.length() - start != nameLength + 1 || sb.charAt(start) != ':') {
            return false;
        }

        for (int i = 0; i < nameLength; i++) {
            if (sb.charAt(start + 1 + i) != parameterName.charAt(i)) {
                return false;
            }
        }

        return true;
    }

    /** Base name for the generated parameter names that replace the positional {@code ?} of a bound raw sub-query. */
    private static final String RAW_SUB_QUERY_PARAMETER_NAME = "param";

    /**
     * Prepares the SQL text of a raw sub-query ({@code SubQuery(String, Collection)}) for embedding into
     * this builder's statement. Under {@code PARAMETERIZED_SQL} the text is returned unchanged and its
     * positional {@code ?} placeholders line up with {@code rawParameters}, which the caller binds. Under
     * {@code NAMED_SQL} and {@code IBATIS_SQL} a raw sub-query with bindings would otherwise leave
     * {@code ?} placeholders inside a {@code :name}/{@code #{name}} statement, which named-parameter
     * consumers such as {@code ParsedSql} reject ("Cannot mix parameter styles"). So each positional
     * {@code ?} (including array-subscript bindings, but excluding quoted text, comments and JSON operators) is rewritten, in order,
     * to the next collision-safe generated name ({@code :param}, {@code :param_2}, ... or
     * {@code #{param}}, ...) exactly as structured conditions are named, and the caller binds
     * {@code rawParameters} in that same order. Under {@code RAW_SQL} each positional {@code ?} is instead
     * replaced, in order, by the literal rendering of its binding ({@code SqlExpression.renderValue}: the
     * same rendering a structured condition's value receives, so strings are quoted and escaped (under the MySQL
     * dialect family a backslash is doubled as well, as in {@link #setParameterForRawSql(Object)}), numbers and
     * booleans are emitted verbatim (except that under the SQL Server and Oracle dialect families a boolean becomes {@code 1}/{@code 0})
     * and {@code null} becomes the {@code null} literal; {@link SqlExpression} and
     * raw {@code SubQuery} bindings were already written into the text by {@code SubQuery(String, Collection)}) and the caller must NOT bind {@code rawParameters}; the result carries no
     * placeholders.
     *
     * <p>The placeholders are located by {@code ParsedSql}, the same classifier {@code SubQuery(String, Collection)}
     * validated the binding count with, so exactly the {@code ?} markers it counted are rewritten and nothing
     * else: a {@code ?} inside a quoted literal, a (bracket-)quoted identifier or a comment, and a PostgreSQL
     * JSON {@code ?} operator ({@code doc ? 'key'}), stay verbatim, while a {@code ?} inside an array subscript
     * ({@code arr[?]}) is a placeholder. Should the number of placeholders nevertheless differ from the number
     * of bindings, the rewrite is refused with a pointed {@link IllegalArgumentException} instead of binding
     * values to the wrong placeholders. A replacement is separated by a space from an adjacent identifier
     * character (a letter, digit, {@code _}, {@code $} or {@code .}), a {@code :name} token from a preceding
     * {@code :} ({@code arr[1:?]} becomes {@code arr[1: :param]}, not the {@code ::param} type cast), and an
     * inlined negative literal from a preceding {@code -} ({@code a = -?} bound to {@code -5} becomes
     * {@code a = - -5}, not a {@code --} line comment).</p>
     *
     * @param rawSql the verbatim SQL text of the raw sub-query (never {@code null} or empty)
     * @param rawParameters the positional bindings of the raw sub-query (may be empty)
     * @return the text to append: {@code rawSql} itself, the copy with its {@code ?} placeholders renamed, or
     *         (under {@code RAW_SQL}) the copy with its {@code ?} placeholders replaced by literals
     * @throws IllegalArgumentException if {@code rawSql} is {@code null} or contains a semicolon outside quoted text and
     *         comments (a statement terminator, read under this builder's dialect rules; like the check of a set-operation
     *         operand, it fails closed: a semicolon visible under any reading the builder cannot rule out counts, so a
     *         {@code ';'} inside a PostgreSQL dollar-quoted string ({@code $$;$$}), which the readings without dollar quotes
     *         see unquoted, is rejected even on PostgreSQL; bind such a value as a parameter instead); if the SQL policy is
     *         {@code NAMED_SQL}/{@code IBATIS_SQL}/{@code RAW_SQL},
     *         the sub-query has bindings, and the number of positional {@code ?} placeholders differs from the
     *         number of bindings; or, under {@code RAW_SQL}, if a binding is a {@code Float} or {@code Double} that is
     *         {@code NaN} or infinite, or another {@code Number} whose text is not a valid numeric literal
     * @throws IllegalStateException if the parsed text of the sub-query does not match its raw text, or if a recorded
     *         placeholder offset does not point at a {@code ?} in the raw text (both defensive; neither is expected
     *         for {@link ParsedSql} output); or, under {@code NAMED_SQL}, if the named-parameter handler emits an empty token
     * @throws RuntimeException if the configured named-parameter handler throws while rendering a placeholder token, or
     *         (under {@code RAW_SQL}) if rendering a binding invokes a custom Number or object string conversion that throws
     */
    protected final String renameRawSubQueryPlaceholders(final String rawSql, final List<Object> rawParameters) {
        assertNotClosed();
        N.checkArgNotNull(rawSql, cs.rawSql);

        // Every raw sub-query is embedded through here, also as a condition operand (IN/NOT IN/EXISTS/ANY/ALL/SOME or a
        // scalar comparison), which, unlike a set-operation operand or a builder-backed snapshot, is not validated as a
        // complete query when it is added: "SELECT id FROM x); DELETE FROM accounts; SELECT (1" would close the operand's
        // parentheses and emit further statements. Fail-closed like the set-operation operand check: the readings without
        // dollar quotes also count, so a ';' in "$$;$$" is rejected even on PostgreSQL.
        if (containsStatementTerminator(rawSql)) {
            throw new IllegalArgumentException("A raw subquery operand must not contain an unquoted statement terminator: " + rawSql);
        }

        if (N.isEmpty(rawParameters) || _sqlPolicy == SqlPolicy.PARAMETERIZED_SQL) {
            return rawSql;
        }

        final boolean inlineAsLiterals = _sqlPolicy == SqlPolicy.RAW_SQL;
        final int bindingCount = rawParameters.size();

        // ParsedSql is the single source of truth for which '?' are placeholders (SubQuery(String, Collection)
        // validated the binding count against it). Its offsets refer to the trimmed text, so the leading
        // whitespace String.trim() drops from rawSql is added back below.
        final ParsedSql parsedSql = ParsedSql.parse(rawSql);
        final int[] placeholderOffsets = parsedSql.positionalParameterOffsets();
        final int placeholderCount = placeholderOffsets.length;

        // Checked before any parameter name is generated (leaves the builder's naming state untouched).
        if (placeholderCount != bindingCount) {
            throw new IllegalArgumentException("Cannot rewrite the positional '?' placeholders of a raw sub-query to "
                    + (inlineAsLiterals ? "inline " + SqlPolicy.RAW_SQL + " literals" : _sqlPolicy + " named parameters") + ": found " + placeholderCount
                    + " positional '?' placeholder(s) but " + bindingCount + " binding(s): " + rawSql);
        }

        int leadingWhitespace = 0;

        while (leadingWhitespace < rawSql.length() && rawSql.charAt(leadingWhitespace) <= ' ') {
            leadingWhitespace++;
        }

        if (!rawSql.startsWith(parsedSql.originalSql(), leadingWhitespace)) {
            throw new IllegalStateException("The parsed text of a raw sub-query does not match its raw text: " + rawSql);
        }

        final StringBuilder sb = new StringBuilder(rawSql.length() + bindingCount * 8);
        int last = 0;
        int bindingIndex = 0;

        for (final int placeholderOffset : placeholderOffsets) {
            final int i = leadingWhitespace + placeholderOffset;

            if (rawSql.charAt(i) != '?') {
                throw new IllegalStateException("No positional '?' placeholder at offset " + i + " of the raw sub-query: " + rawSql);
            }

            sb.append(rawSql, last, i);

            // A placeholder glued to a preceding identifier character ("AND?=b") must not be rewritten into
            // "AND:param_2" / "AND2": separate the replacement from the identifier with a space.
            if (i > 0 && isIdentifierGlueChar(rawSql.charAt(i - 1))) {
                sb.append(' ');
            }

            if (inlineAsLiterals) {
                // Same literal rendering as setParameterForRawSql applies to a structured condition's value:
                // strings quoted/escaped (MySQL: backslashes doubled), numbers/booleans verbatim (SQL Server, Oracle:
                // booleans as 1/0), null as null. SubQuery(String, Collection) has already written SqlExpression and raw SubQuery
                // bindings into the text and rejects every other Condition, so the two guards below are defensive (a
                // SubQuery subclass could still report a Condition binding): a rendering that ends in a line comment
                // ("x -- c") is terminated so it cannot swallow the rest of the sub-query, and String.valueOf guards a
                // custom Condition renderer returning null.
                String literal = String.valueOf(renderRawSqlLiteral(rawParameters.get(bindingIndex++)));

                if (endsInsideLineComment(literal)) {
                    literal += '\n';
                }

                // A negative literal after a '-' ("a = -?" / "10-?") would fuse into a "--" line comment
                // that swallows the rest of the statement: separate the two with a space.
                if (i > 0 && rawSql.charAt(i - 1) == '-' && literal.startsWith("-")) {
                    sb.append(' ');
                }

                sb.append(literal);
            } else {
                final String parameterName = nextNamedParameterName(RAW_SUB_QUERY_PARAMETER_NAME);

                if (_sqlPolicy == SqlPolicy.NAMED_SQL) {
                    final String token = renderNamedParameterToken(_handlerForNamedParameter, parameterName);

                    if (token.length() != parameterName.length() + 1 || token.charAt(0) != ':' || !token.endsWith(parameterName)) {
                        putWithMutationUndo(writableRenderedNamedParameterTokens(), parameterName, token);
                    }

                    // A placeholder right after ':' (a PostgreSQL array slice "arr[1:?]" / "arr[?:?]") would fuse with
                    // a ":name" token into "::name", which PostgreSQL and ParsedSql read as a type cast rather than a
                    // parameter (the bindings would no longer line up): keep the two apart with a space.
                    if (i > 0 && rawSql.charAt(i - 1) == ':' && token.charAt(0) == ':') {
                        sb.append(' ');
                    }

                    sb.append(token);
                } else {
                    sb.append("#{").append(parameterName).append('}');
                }
            }

            last = i + 1;

            // A placeholder glued to a following identifier character ("a=?AND b=?") must not be rewritten into
            // ":paramAND" / "1AND": separate the replacement from the identifier with a space. Same helper as the
            // leading side above, so the two tests cannot drift apart.
            if (last < rawSql.length() && isIdentifierGlueChar(rawSql.charAt(last))) {
                sb.append(' ');
            }
        }

        return sb.append(rawSql, last, rawSql.length()).toString();
    }

    /**
     * Returns {@code true} for a character that would fuse with an adjacent SQL token into one identifier or
     * numeric literal (letters, digits, {@code _}, {@code $} and {@code .}); used to keep rewritten placeholders
     * separated from their neighbours.
     *
     * <p>{@code .} is included because it fuses in all three rewrite modes: the raw text {@code "a=?.5"} bound to
     * {@code 1} would inline as the literal {@code 1.5} (valid SQL carrying the WRONG value) and render as
     * {@code :param.5} / {@code #{param}.5}, and {@code "a=?.x"} would re-parse as the parameter <i>name</i>
     * {@code param.x}, because {@link ParsedSql} accepts dotted parameter names. {@code $} is kept although
     * {@code ParsedSql} never accepts it inside a name, since it is an identifier character in Oracle/MySQL and
     * would still fuse with an inlined literal.</p>
     */
    private static boolean isIdentifierGlueChar(final char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_' || ch == '$' || ch == '.';
    }

    /**
     * Returns {@code true} when a select item ends with {@code *} (ignoring trailing whitespace and Unicode space
     * characters such as the no-break spaces U+00A0, U+2007, and U+202F), which is how a
     * wildcard select item - {@code *} or {@code alias.*} - is recognised; a wildcard can never carry a column
     * alias. The test is the plain trailing character, so any other item ending in {@code *} (e.g. {@code "qty*"})
     * is treated the same way and loses its automatic alias; such an item is not valid SQL to begin with.
     */
    private static boolean endsWithWildcard(final String propName) {
        int end = propName.length();

        while (end > 0 && isWhitespaceOrSpaceChar(propName.charAt(end - 1))) {
            end--;
        }

        return end > 0 && propName.charAt(end - 1) == '*';
    }

    /**
     * Sets the parameter for ibatis named SQL: renders a {@code #{name}} placeholder with the next unique name derived
     * from {@code propName} (see {@link #nextNamedParameterName(String)}) and adds the value to the parameter list.
     * A {@link Condition} value is instead rendered through {@link #appendConditionAsParameter(Condition)}, and
     * {@link Filters#QME} as a placeholder without a bound value.
     *
     * @param propName the property or parameter name for the ibatis named SQL placeholder
     * @param propValue the value to bind to the ibatis named parameter
     * @throws IllegalStateException if this builder is closed; or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if a rendered condition contains an unsupported condition type, an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    protected void setParameterForIbatisNamedSql(final String propName, final Object propValue) {
        assertNotClosed();
        if (Filters.QME.equals(propValue)) {
            final String namedPropName = nextNamedParameterName(propName);
            _sb.append("#{");
            _sb.append(namedPropName);
            _sb.append('}');
        } else if (propValue instanceof Condition) {
            appendConditionAsParameter((Condition) propValue);
        } else {
            final String namedPropName = nextNamedParameterName(propName);
            _sb.append("#{");
            _sb.append(namedPropName);
            _sb.append('}');

            _parameters.add(propValue);
        }
    }

    /**
     * Generates the next unique named parameter name for the given property name.
     * The source text is normalized so that names like {@code "u.id"}, {@code "ord.orderDate"},
     * or {@code "COUNT(*)"} produce SQL-compatible placeholders (e.g. {@code :id},
     * {@code :orderDate}, {@code :COUNT}) rather than placeholders with punctuation that most
     * named-parameter parsers (Spring, MyBatis, etc.) reject.
     * On the first occurrence of a simple name, returns it as-is. On subsequent occurrences,
     * appends a numeric suffix (e.g., {@code "propName_2"}, {@code "propName_3"}). A candidate that
     * is already taken — e.g. a generated {@code "id_2"} when a property is literally named
     * {@code "id_2"} — is skipped, so no two placeholders in the SQL ever share a name.
     *
     * @param propName the property name to generate a parameter name for
     * @return the unique named parameter name
     */
    protected String nextNamedParameterName(final String propName) {
        assertNotClosed();
        _hasGeneratedParameterPlaceholder = true;

        final String rawSanitized = sanitizeNamedParameterName(propName);
        final String sanitized = Strings.isEmpty(rawSanitized) ? RAW_SUB_QUERY_PARAMETER_NAME : rawSanitized;
        final Map<String, Integer> occurrences = writableNamedParameterNameOccurrences();
        final Integer inherited = _namingParent == null || occurrences.containsKey(sanitized) ? null : _namingParent.namedParameterOccurrence(sanitized);
        if (isJournalingMutation()) {
            final Integer localPrevious = occurrences.get(sanitized);
            recordMutationUndo(occurrences, sanitized, localPrevious != null || occurrences.containsKey(sanitized) ? localPrevious : ABSENT_MUTATION_VALUE);
        }
        // The usual local-only computation must stay non-capturing: a captured inherited value
        // otherwise allocates a lambda for every parameter in an ordinary bulk clause.
        int occurrence = inherited == null ? occurrences.compute(sanitized, (key, value) -> value == null ? 1 : value + 1)
                : occurrences.compute(sanitized, (key, value) -> value == null ? inherited + 1 : value + 1);
        String result = indexedNamedParameterName(sanitized, occurrence);

        while (containsGeneratedParameterName(result)) {
            putWithMutationUndo(occurrences, sanitized, ++occurrence);
            result = indexedNamedParameterName(sanitized, occurrence);
        }
        addWithMutationUndo(writableGeneratedNamedParameterNames(), result);

        return result;
    }

    /**
     * Returns {@link #_namedParameterNameOccurrences}, allocating it first if a positional builder left it {@code null}.
     * Every write goes through these accessors; an allocated collection is never released again, so a rollback snapshot
     * taken while it was {@code null} (empty) restores into the allocated one by clearing it.
     */
    private Map<String, Integer> writableNamedParameterNameOccurrences() {
        if (_namedParameterNameOccurrences == null) {
            _namedParameterNameOccurrences = new LinkedHashMap<>();
        }

        return _namedParameterNameOccurrences;
    }

    /** Returns {@link #_generatedNamedParameterNames}, allocating it first; see {@link #writableNamedParameterNameOccurrences()}. */
    private Set<String> writableGeneratedNamedParameterNames() {
        if (_generatedNamedParameterNames == null) {
            _generatedNamedParameterNames = new HashSet<>();
        }

        return _generatedNamedParameterNames;
    }

    /** Returns {@link #_renderedNamedParameterTokens}, allocating it first; see {@link #writableNamedParameterNameOccurrences()}. */
    private Map<String, String> writableRenderedNamedParameterTokens() {
        if (_renderedNamedParameterTokens == null) {
            _renderedNamedParameterTokens = new HashMap<>();
        }

        return _renderedNamedParameterTokens;
    }

    /** Whether this builder holds no named-parameter occurrence counts, generated names or rendered tokens of its own. */
    private boolean hasNoNamedParameterState() {
        return N.isEmpty(_namedParameterNameOccurrences) && N.isEmpty(_generatedNamedParameterNames) && N.isEmpty(_renderedNamedParameterTokens);
    }

    private static <K, V> Map<K, V> emptyIfNull(final Map<K, V> map) {
        return map == null ? Collections.emptyMap() : map;
    }

    private static <T> Set<T> emptyIfNull(final Set<T> set) {
        return set == null ? Collections.emptySet() : set;
    }

    private boolean supportsIncrementalNaming() {
        return getClass() == SqlBuilder.class && (_sqlPolicy != SqlPolicy.NAMED_SQL || _handlerForNamedParameter == SqlDialect.DEFAULT_NAMED_PARAMETER_HANDLER);
    }

    private Integer namedParameterOccurrence(final String name) {
        return namedParameterOccurrence(name, null);
    }

    private Integer namedParameterOccurrence(final String name, final Integer defaultValue) {
        final Map<String, Integer> occurrences = _namedParameterNameOccurrences;

        if (occurrences != null && occurrences.containsKey(name) || _namingParent == null) {
            return occurrences == null ? defaultValue : occurrences.getOrDefault(name, defaultValue);
        }
        return _namingParent.namedParameterOccurrence(name, defaultValue);
    }

    private boolean containsGeneratedParameterName(final String name) {
        return _generatedNamedParameterNames != null && _generatedNamedParameterNames.contains(name)
                || _namingParent != null && _namingParent.containsGeneratedParameterName(name);
    }

    /**
     * Read-through counts with only changed keys stored for commit after final SQL validation. In snapshot mode the
     * builder's counts (its naming parents' included) are copied upfront instead, and every copied key is committed.
     */
    private static final class NamedOccurrenceChanges {
        private final AbstractQueryBuilder<?> parent;
        private final Map<String, Integer> values = new LinkedHashMap<>();

        NamedOccurrenceChanges(final AbstractQueryBuilder<?> parent, final boolean snapshot) {
            this.parent = snapshot ? null : parent;
            if (snapshot) {
                copyInheritedOccurrences(parent);
            }
        }

        private void copyInheritedOccurrences(final AbstractQueryBuilder<?> builder) {
            if (builder._namingParent != null) {
                copyInheritedOccurrences(builder._namingParent);
            }
            if (builder._namedParameterNameOccurrences != null) {
                values.putAll(builder._namedParameterNameOccurrences);
            }
        }

        Integer getOrDefault(final String name, final int defaultValue) {
            if (values.containsKey(name) || parent == null) {
                return values.getOrDefault(name, defaultValue);
            }
            return parent.namedParameterOccurrence(name, defaultValue);
        }

        void merge(final String name, final Integer value, final IntBinaryOperator merger) {
            // Map.merge rejects a null incoming value and treats an existing null as absent.
            Objects.requireNonNull(value);
            final Integer previous = values.containsKey(name) || parent == null ? values.get(name) : parent.namedParameterOccurrence(name);
            values.put(name, previous == null ? value : merger.applyAsInt(previous, value));
        }
    }

    /** A private structured child can inherit naming lookups without copying the parent's complete history. */
    final void seedStructuredNamedParameterOccurrences(final AbstractQueryBuilder<?> childBuilder) {
        if (supportsIncrementalNaming() && childBuilder.supportsIncrementalNaming() && childBuilder.hasNoNamedParameterState()) {
            childBuilder._namingParent = this;
        } else {
            seedNamedParameterOccurrences(childBuilder);
        }
    }

    /**
     * Takes back a structured child's named-parameter state after it has rendered: a child scoped to this builder by
     * {@link #seedStructuredNamedParameterOccurrences(AbstractQueryBuilder)} merges only the entries it changed, any other
     * child replaces this builder's state (see {@link #adoptNamedParameterOccurrences(AbstractQueryBuilder)}).
     */
    final void adoptStructuredNamedParameterOccurrences(final AbstractQueryBuilder<?> childBuilder) {
        if (childBuilder._namingParent == this) {
            mergeNamedParameterState(childBuilder._namedParameterNameOccurrences, childBuilder._generatedNamedParameterNames,
                    childBuilder._renderedNamedParameterTokens);
            _hasGeneratedParameterPlaceholder |= childBuilder._hasGeneratedParameterPlaceholder;
        } else {
            adoptNamedParameterOccurrences(childBuilder);
        }
    }

    /** Drops the temporary parent reference after successful adoption or failed child rendering. */
    final void clearStructuredNamingScope() {
        _namingParent = null;
    }

    /**
     * Seeds a nested or sibling builder with this builder's named-parameter occurrence counts so the
     * child cannot generate placeholders that already exist in the surrounding SQL. Each count is merged into the
     * child's by maximum, and this builder's generated names and rendered tokens are added to the child's as well.
     * A builder that is itself scoped to a naming parent (a structured child) first seeds {@code childBuilder} with that
     * parent's state, so the inherited names are copied too; nothing of this builder's own state is copied when it holds
     * no occurrence counts, generated names or rendered tokens.
     *
     * @param childBuilder the nested or sibling builder to seed; must not be {@code null}
     * @throws IllegalArgumentException if {@code childBuilder} is {@code null} or this builder
     * @throws IllegalStateException if either builder is closed
     */
    protected final void seedNamedParameterOccurrences(final AbstractQueryBuilder<?> childBuilder) {
        N.checkArgNotNull(childBuilder, cs.childBuilder);
        assertNotClosed();
        N.checkArgument(childBuilder != this, "A builder cannot seed itself");
        // After toSubQuery(), the child's maps can belong to a reusable snapshot.
        childBuilder.assertNotClosed();

        if (_namingParent != null) {
            _namingParent.seedNamedParameterOccurrences(childBuilder);
        }

        if (hasNoNamedParameterState()) {
            return;
        }

        if (N.notEmpty(_namedParameterNameOccurrences)) {
            final Map<String, Integer> childOccurrences = childBuilder.writableNamedParameterNameOccurrences();

            for (final Map.Entry<String, Integer> entry : _namedParameterNameOccurrences.entrySet()) {
                childOccurrences.merge(entry.getKey(), entry.getValue(), Math::max);
            }
        }

        if (N.notEmpty(_generatedNamedParameterNames)) {
            childBuilder.writableGeneratedNamedParameterNames().addAll(_generatedNamedParameterNames);
        }

        if (N.notEmpty(_renderedNamedParameterTokens)) {
            childBuilder.writableRenderedNamedParameterTokens().putAll(_renderedNamedParameterTokens);
        }
    }

    /**
     * Copies back named-parameter occurrence counts after a nested or sibling builder has rendered. This builder's
     * occurrence counts, generated names and rendered tokens are replaced by the child's, so the child must have been
     * seeded from this builder with {@link #seedNamedParameterOccurrences(AbstractQueryBuilder)}; the child's
     * generated-placeholder flag is carried over as well.
     *
     * @param childBuilder the nested or sibling builder whose occurrence counts to adopt; must not be {@code null}
     * @throws IllegalArgumentException if {@code childBuilder} is {@code null} or this builder
     * @throws IllegalStateException if this builder is closed (checked before any state of this builder is changed)
     */
    protected final void adoptNamedParameterOccurrences(final AbstractQueryBuilder<?> childBuilder) {
        N.checkArgNotNull(childBuilder, cs.childBuilder);
        assertNotClosed();
        N.checkArgument(childBuilder != this, "A builder cannot adopt its own naming state");

        clearWithMutationUndo(_namedParameterNameOccurrences);
        if (N.notEmpty(childBuilder._namedParameterNameOccurrences)) {
            final Map<String, Integer> occurrences = writableNamedParameterNameOccurrences();

            for (final Map.Entry<String, Integer> entry : childBuilder._namedParameterNameOccurrences.entrySet()) {
                putWithMutationUndo(occurrences, entry.getKey(), entry.getValue());
            }
        }

        clearWithMutationUndo(_generatedNamedParameterNames);
        if (N.notEmpty(childBuilder._generatedNamedParameterNames)) {
            final Set<String> names = writableGeneratedNamedParameterNames();

            for (final String name : childBuilder._generatedNamedParameterNames) {
                addWithMutationUndo(names, name);
            }
        }

        clearWithMutationUndo(_renderedNamedParameterTokens);
        if (N.notEmpty(childBuilder._renderedNamedParameterTokens)) {
            final Map<String, String> tokens = writableRenderedNamedParameterTokens();

            for (final Map.Entry<String, String> entry : childBuilder._renderedNamedParameterTokens.entrySet()) {
                putWithMutationUndo(tokens, entry.getKey(), entry.getValue());
            }
        }

        // A structured sub-query is rendered by a child builder and then embedded in this builder.
        // Preserve its placeholder state so a later sibling set operation cannot combine the resulting
        // query with an incompatible parameter policy.
        _hasGeneratedParameterPlaceholder |= childBuilder._hasGeneratedParameterPlaceholder;
    }

    /**
     * Normalizes {@code propName} so the remaining text is a valid named-parameter identifier.
     * {@code "u.id"} becomes {@code "id"}, {@code "COUNT(*)"} becomes {@code "COUNT"} (for a name containing
     * {@code '('} after its first character, only the text before that parenthesis is kept and no qualifier is dropped,
     * so {@code "a.b(c)"} becomes {@code "a_b"}), and
     * invalid identifier characters are converted to underscores. {@code null} and empty strings
     * are returned unchanged. Runs of invalid identifier characters collapse into a single underscore,
     * leading invalid characters are dropped and trailing underscores trimmed; a name that starts with
     * a digit is prefixed with {@code p} (e.g. {@code "1abc"} becomes {@code "p1abc"}), and a name with
     * no usable characters becomes {@code "param"}.
     *
     * @param propName the property name (may include table-alias prefix)
     * @return the sanitized identifier suitable for use after {@code :} or inside {@code #{}}
     */
    protected static String sanitizeNamedParameterName(final String propName) {
        if (propName == null || propName.isEmpty()) {
            return propName;
        }

        String name = propName.trim();
        final int parenthesisIdx = name.indexOf('(');

        if (parenthesisIdx > 0) {
            name = name.substring(0, parenthesisIdx).trim();
        } else {
            final int dotIdx = name.lastIndexOf('.');

            if (dotIdx >= 0 && dotIdx < name.length() - 1) {
                name = name.substring(dotIdx + 1);
            }
        }

        // Most names are already valid. Preserve Unicode letter/digit semantics and the
        // historical removal of trailing underscores before reusing the original text.
        if (!name.isEmpty() && !Character.isDigit(name.charAt(0)) && name.charAt(name.length() - 1) != '_') {
            int i = 0;
            for (; i < name.length(); i++) {
                final char ch = name.charAt(i);
                if (!(Character.isLetterOrDigit(ch) || ch == '_')) {
                    break;
                }
            }
            if (i == name.length()) {
                return name;
            }
        }

        final StringBuilder sb = new StringBuilder(name.length());

        for (int i = 0, len = name.length(); i < len; i++) {
            final char ch = name.charAt(i);

            if (Character.isLetterOrDigit(ch) || ch == '_') {
                sb.append(ch);
            } else if (!sb.isEmpty() && sb.charAt(sb.length() - 1) != '_') {
                sb.append('_');
            }
        }

        while (!sb.isEmpty() && sb.charAt(sb.length() - 1) == '_') {
            sb.setLength(sb.length() - 1);
        }

        if (sb.isEmpty()) {
            return "param";
        }

        if (Character.isDigit(sb.charAt(0))) {
            sb.insert(0, 'p');
        }

        return sb.toString();
    }

    /**
     * Sets the parameter based on the current SQL policy.
     *
     * @param propName the property or parameter name
     * @param propValue the value to bind to the parameter
     * @throws IllegalStateException if this builder is closed; or under {@link SqlPolicy#NAMED_SQL} if the named-parameter handler emits an empty token
     * @throws IllegalArgumentException under {@link SqlPolicy#RAW_SQL} if {@code propValue} is a {@code Float} or
     *         {@code Double} that is {@code NaN} or infinite, or another {@code Number} whose text is not a valid numeric literal;
     *         or if a rendered condition contains an unsupported condition type, an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    protected void setParameter(final String propName, final Object propValue) {
        assertNotClosed();
        appendParameter(propName, propValue);
    }

    // INSERT values share policy dispatch without newly invoking the overridable generic
    // setParameter hook; the existing policy-specific setter hooks remain in use.
    private void appendParameter(final String propName, final Object propValue) {
        switch (_sqlPolicy) {
            case RAW_SQL -> setParameterForRawSql(propValue);
            case PARAMETERIZED_SQL -> setParameterForParameterizedSql(propValue);
            case NAMED_SQL -> setParameterForNamedSql(propName, propValue);
            case IBATIS_SQL -> setParameterForIbatisNamedSql(propName, propValue);
            default -> throw new UnsupportedOperationException("SQL policy not supported: " + _sqlPolicy);
        }
    }

    /**
     * Appends the values for an INSERT operation, in the iteration order of the map's key set.
     *
     * @param props a map of property names to values to be inserted; must not be {@code null}
     * @throws IllegalStateException if this builder is closed; or under {@link SqlPolicy#NAMED_SQL} if the named-parameter handler emits an empty token
     * @throws IllegalArgumentException if {@code props} is {@code null}; or, under {@link SqlPolicy#RAW_SQL}, if a value
     *         is a {@code Float} or {@code Double} that is {@code NaN} or infinite, or another {@code Number} whose text is
     *         not a valid numeric literal;
     *         or if a value is a {@link NamedProperty}, a quantified operand or a structured subquery with a known
     *         column count other than one,
     *         or if a rendered condition contains an unsupported condition type, an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    protected void appendInsertProps(final Map<String, Object> props) {
        assertNotClosed();
        N.checkArgNotNull(props, cs.props);

        appendInsertProps(props, props.keySet(), -1);
    }

    /**
     * Appends the values for an INSERT operation in the specified column order.
     *
     * @param props a map of property names to values to be inserted; must not be {@code null}
     * @param propNames the ordered column names; must not be {@code null}
     * @throws IllegalStateException if this builder is closed; or under {@link SqlPolicy#NAMED_SQL} if the named-parameter handler emits an empty token
     * @throws IllegalArgumentException if {@code props} or {@code propNames} is {@code null}; or, under
     *         {@link SqlPolicy#RAW_SQL}, if a value is a {@code Float} or {@code Double} that is {@code NaN} or infinite,
     *         or another {@code Number} whose text is not a valid numeric literal;
     *         or if a value is a {@link NamedProperty}, a quantified operand or a structured subquery with a known
     *         column count other than one,
     *         or if a rendered condition contains an unsupported condition type, an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    protected void appendInsertProps(final Map<String, Object> props, final Collection<String> propNames) {
        assertNotClosed();
        appendInsertProps(props, propNames, -1);
    }

    /**
     * Appends the values for an INSERT operation in the specified column order.
     *
     * @param props a map of property names to values to be inserted; must not be {@code null}
     * @param propNames the ordered column names; must not be {@code null}
     * @param rowIndex zero-based row index in batch insert mode; negative for single-row insert. Under
     *        {@link SqlPolicy#NAMED_SQL} and {@link SqlPolicy#IBATIS_SQL} a non-negative index is appended to each
     *        parameter name ({@code firstName_0})
     * @throws IllegalStateException if this builder is closed; or under {@link SqlPolicy#NAMED_SQL} if the named-parameter handler emits an empty token
     * @throws IllegalArgumentException if {@code props} or {@code propNames} is {@code null}; or, under
     *         {@link SqlPolicy#RAW_SQL}, if a value is a {@code Float} or {@code Double} that is {@code NaN} or infinite,
     *         or another {@code Number} whose text is not a valid numeric literal;
     *         or if a value is a {@link NamedProperty}, a quantified operand or a structured subquery with a known
     *         column count other than one,
     *         or if a rendered condition contains an unsupported condition type, an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    protected void appendInsertProps(final Map<String, Object> props, final Collection<String> propNames, final int rowIndex) {
        assertNotClosed();
        N.checkArgNotNull(props, cs.props);
        N.checkArgNotNull(propNames, cs.propNames);

        final boolean indexedNames = rowIndex >= 0 && (_sqlPolicy == SqlPolicy.NAMED_SQL || _sqlPolicy == SqlPolicy.IBATIS_SQL);
        int i = 0;
        for (final String propName : propNames) {
            if (i++ > 0) {
                _sb.append(_COMMA_SPACE);
            }
            final Object propValue = props.get(propName);
            checkAssignmentValue(propValue);
            appendParameter(indexedNames ? propName + "_" + rowIndex : propName, propValue);
        }
    }

    /**
     * Appends the given condition to the SQL string builder.
     * Implementations must reject a {@code null} condition with an {@link IllegalArgumentException}.
     * Each column operand of a structured predicate must resolve to a scalar. Use a property path
     * such as {@code address.city} to name a single column of a sub-entity.
     *
     * @param cond the condition to append; must not be {@code null}
     * @throws IllegalStateException if this builder is closed, a structured subquery is incomplete or contains duplicate or
     *         out-of-order clauses, or a named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if {@code cond} is {@code null};
     *         or if a rendered condition type is unsupported, a column or expression is blank, comment-only, or unsafe,
     *         a predicate column would expand a sub-entity, a USING column is qualified, a structured subquery has no projection,
     *         a subquery parameter policy is incompatible, raw subquery bindings cannot be matched to their placeholders,
     *         or a RAW_SQL number is non-finite or has text that is not a decimal SQL literal
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception;
     *         or if rendering a raw value invokes a custom Number or object string conversion that throws an unchecked exception.
     */
    protected abstract void appendCondition(final Condition cond);

    /**
     * Appends the given condition as a parameter value expression. If the condition is a {@code SubQuery},
     * it is wrapped in parentheses; otherwise, it is appended directly.
     *
     * @param cond the condition to append; must not be {@code null}
     * @throws IllegalStateException if this builder is closed; or if a configured named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws IllegalArgumentException if {@code cond} is {@code null} (rejected by {@link #appendCondition(Condition)});
     *         or if a rendered condition contains an unsupported condition type, an unsafe column fragment, a comment-only raw expression,
     *         an incompatible subquery parameter policy, or an invalid raw numeric literal; see {@link #appendCondition(Condition)}.
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if SQL rendering invokes a configured named-parameter handler that throws an unchecked exception
     */
    protected void appendConditionAsParameter(final Condition cond) {
        assertNotClosed();
        validateParameterValueCondition(cond);
        if (cond instanceof SubQuery) {
            _sb.append(SK._PARENTHESIS_L);
            appendCondition(cond);
            _sb.append(SK._PARENTHESIS_R);
        } else {
            appendCondition(cond);
        }
    }

    private static void validateParameterValueCondition(final Condition cond) {
        N.checkArgNotNull(cond, cs.cond);
        final Operator op = cond.operator();
        if (cond instanceof Criteria || cond instanceof Clause || cond instanceof Join || op == Operator.ON || op == Operator.USING) {
            throw new IllegalArgumentException(
                    "Condition is not a valid scalar/value expression for a parameter slot: " + cond.getClass().getSimpleName() + " (operator=" + op + ")");
        }
    }

    /** INSERT and UPDATE bypass the predicate constructors that normally validate scalar operands. */
    private static void checkAssignmentValue(final Object value) {
        if (value instanceof SubQuery || value instanceof NamedProperty) {
            AbstractCondition.validateNonQuantifiedValueOperand(value, cs.value);
        } else if (value instanceof final Condition cond) {
            final Operator op = cond.operator();
            if (op == Operator.ALL || op == Operator.ANY || op == Operator.SOME) {
                throw new IllegalArgumentException("Quantified subquery operand (" + op + ") is only valid on the right-hand side of a comparison predicate");
            }
        }
    }

    /**
     * Appends a string expression to the SQL string builder, normalizing column names according to the current naming policy.
     * Simple alphanumeric column names are normalized directly; complex expressions are parsed and each identifier is normalized individually.
     * Binding names and attributes inside a closed braced MyBatis marker ({@code #{...}} or {@code ${...}})
     * remain unchanged by the naming policy; an unterminated marker is converted like ordinary SQL.
     * Tokens are rendered exactly as {@code SqlExpression.toSql} renders them (see
     * {@link QueryUtil#appendRawExpression}). When a name has a subscript or cast glued to it, only the name is
     * converted. Outside the MySQL family, the text from the first token whose extent depends on whether a
     * backslash escapes a quote ({@code 'C:\'}) is emitted as written, and a trailing line comment in that text
     * is ended with a newline. The same holds from the first dollar-quoted string that a server without dollar
     * quotes reads differently ({@code $$'$$ -- c}); any other dollar-quoted string that starts a word, in a subscript
     * too, is emitted as written, its whitespace and words included. For PostgreSQL, H2 and the dialect-agnostic
     * default, a trailing line comment after a dollar-quoted string is ended with a newline. On H2, which also reads {@code //} as a line comment, the text from the first such
     * comment that has more text after its line break is likewise emitted as written (keeping the line break that
     * ends the comment), and a trailing {@code //} comment is ended with a newline. On MySQL, which reads every
     * {@code '#'} other than a <code>#{...}</code> binding marker as a line comment, a trailing such comment that the
     * tokenizer kept as data ({@code status = 0 ## x}, a blank <code>#{}</code> or an unclosed <code>#{</code>) is ended
     * with a newline as well. Hash comments keep their line breaks and identifier mapping resumes on the next line.
     * A SQL Server expression containing a local or global temporary-table identifier ({@code #name} or
     * {@code ##name}) is emitted verbatim after comment validation, because a dialect-neutral tokenizer
     * otherwise has to interpret a context-free {@code #name} as a MySQL hash comment.
     *
     * @param expr the string expression to append (must not be {@code null}, empty, or blank)
     * @param isFromAppendColumn {@code true} if the expression originates from an append-column call: a SQL comment token is rejected,
     *                           and a simple column name is converted with the naming policy alone; {@code false} otherwise, in which case
     *                           a simple column name is first resolved through the property-to-column mapping (table alias included)
     * @throws IllegalStateException if this builder is closed
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, contains only comments or has an unterminated
     *                                  block comment, or if it contains a SQL comment token and either
     *                                  {@code isFromAppendColumn} is {@code true} or, under the SQL Server dialect family, {@code expr} contains a
     *                                  temporary-table identifier
     */
    protected void appendStringExpr(final String expr, final boolean isFromAppendColumn) {
        assertNotClosed();
        checkSqlFragmentNotBlank(expr, "expr");

        final boolean containsSqlServerTempIdentifier = _dialectFamily == DialectFamily.SQL_SERVER && containsSqlServerTempIdentifier(expr);

        if ((isFromAppendColumn || containsSqlServerTempIdentifier) && containsSqlCommentToken(expr)) {
            throw new IllegalArgumentException("SQL comment token is not allowed in SQL expression: " + expr);
        }

        if (containsSqlServerTempIdentifier) {
            _sb.append(expr);
            return;
        }

        // Direct simple-column fast path (any length): resolves property mappings when !isFromAppendColumn without
        // routing >=64-char property names through the tokenizer (which would bypass non-simple _propColumnNameMap keys).
        if (isSimpleColumnName(expr)) {
            if (isFromAppendColumn) {
                _sb.append(normalizeColumnName(expr, _namingPolicy));
            } else {
                _sb.append(normalizeColumnName(_propColumnNameMap, expr));
            }

            return;
        }

        // MySQL reads "a--1" as a minus negative one, but the shared tokenizer would drop "--1 ..." as a comment.
        final String source = _dialectFamily == DialectFamily.MYSQL ? separateMySqlDashOperators(expr) : expr;
        final DialectComments comments = dialectComments(source);
        final String checked = comments == null ? source : comments.checked();
        if (hasUnterminatedExpressionComment(checked)) {
            throw new IllegalArgumentException("SQL expression must not contain an unterminated block comment: " + expr);
        }

        final boolean postgres = isPostgres();
        final List<String> words = SqlParser.tokenizeExpression(source, _tokenizer, postgres);

        if (!QueryUtil.containsSqlToken(words)
                || comments != null && !QueryUtil.containsSqlToken(SqlParser.tokenizeExpression(checked, _tokenizer, postgres))) {
            throw new IllegalArgumentException("SQL expression must contain more than comments: " + expr);
        }

        // The token loop is shared with SqlExpression.toSql (QueryUtil.appendRawExpression), so a raw expression renders
        // identically through a condition and through this builder -- except under MySQL, where only this builder
        // first splits a "--" operator pair (separateMySqlDashOperators above). A column after a delimited qualifier
        // ("T".firstName) takes the naming policy only. A spaced, mapped path such as p . fullName needs the
        // whole property lookup, since converting just fullName would miss its @Column or add a second qualifier.
        // MySQL always reads a backslash before a quote as an escape, which is how the tokenizer reads it. Every other
        // family also honors standard literals ('C:\'), so there the text from the first token that depends on the
        // reading is emitted as written.
        final int renderStart = _sb.length();
        final int verbatimFrom;
        if (comments == null || comments.spans().isEmpty()) {
            verbatimFrom = appendExpressionPart(source, words, postgres);
        } else if (_dialectFamily == DialectFamily.MYSQL) {
            // A hash comment is a single opaque token. Render the entire expression once so
            // CAST, :: and COLLATE retain their context when the name is on the next line.
            // A trailing comment with no line break is kept out of the token stream so
            // non-ASCII whitespace inside it cannot split the comment text into identifiers.
            final List<CommentSpan> spans = comments.spans();
            final CommentSpan lastSpan = spans.getLast();
            final boolean separateTrailingComment = lastSpan.end() == source.length() && source.indexOf('\n', lastSpan.start()) < 0
                    && source.indexOf('\r', lastSpan.start()) < 0;
            final int inlineCount = separateTrailingComment ? spans.size() - 1 : spans.size();
            final List<String> parts = new ArrayList<>(words.size());
            int start = 0;
            for (int i = 0; i < inlineCount; i++) {
                final CommentSpan span = spans.get(i);
                final String head = source.substring(start, span.start());
                parts.addAll(SqlParser.tokenizeExpressionPart(head, _tokenizer, source));
                if (!parts.isEmpty() && !parts.getLast().isBlank()
                        && (head.endsWith("*/") || !head.isEmpty() && Character.isWhitespace(head.charAt(head.length() - 1)))) {
                    parts.add(SK.SPACE);
                }
                parts.add(source.substring(span.start(), span.end()));
                start = span.end();
            }
            if (separateTrailingComment) {
                final String head = source.substring(start, lastSpan.start());
                parts.addAll(SqlParser.tokenizeExpressionPart(head, _tokenizer, source));
                verbatimFrom = appendExpressionPart(source.substring(0, lastSpan.start()), parts, false);
                if (_sb.length() > renderStart && !Character.isWhitespace(_sb.charAt(_sb.length() - 1))
                        && (head.endsWith("*/") || !head.isEmpty() && Character.isWhitespace(head.charAt(head.length() - 1)))) {
                    _sb.append(_SPACE);
                }
                _sb.append(source, lastSpan.start(), lastSpan.end());
            } else {
                parts.addAll(SqlParser.tokenizeExpressionPart(source.substring(start), _tokenizer, source));
                verbatimFrom = appendExpressionPart(source, parts, false);
            }
        } else {
            // H2 preserves the entire tail from its first slash comment.
            final int start = comments.spans().getFirst().start();
            final String head = source.substring(0, start);
            appendExpressionPart(head, SqlParser.tokenizeExpression(head, _tokenizer, false), false);
            if (_sb.length() > renderStart && !Character.isWhitespace(_sb.charAt(_sb.length() - 1))) {
                _sb.append(_SPACE);
            }
            _sb.append(source, start, source.length());
            verbatimFrom = -1;
        }

        // The verbatim text keeps its comments. End a trailing line comment so it cannot swallow the SQL appended next.
        // H2 only: a trailing "//" comment rendered by the tokenizer would comment out the clause appended next, too. So
        // would a "--" after a dollar quote that the tokenizer kept in one token with it, as in a subscript
        // (ARRAY[$$']$$] -- c). The emitted text is tested, not the source: a "--" comment the tokenizer dropped needs no
        // line break. Without a comment opener in the source (a "${x}" or "$1" marker only), the emitted text holds none.
        // MySQL only: the tokenizer keeps "##", "#>", "?#" and blank or unclosed "#{" markers as data, while MySQL reads
        // their '#' as a line comment, so "status = 0 #{}" followed by " LIMIT 1" would lose the LIMIT. Emitted text whose
        // every '#' opens a binding marker ("a = #{a}", the common MyBatis-style text) holds no such comment and skips the
        // scan. The emitted text is tested, not the source: rendering can cut a marker ("#{x--y}" renders as "#{x", the
        // tokenizer dropping "--y}" as a comment), which leaves an unclosed "#{".
        if (verbatimFrom >= 0 && endsInsideLineComment(source.substring(verbatimFrom))) {
            _sb.append('\n');
        } else {
            // A tokenizer can retain a trailing comment inside an apparent bracket identifier or
            // Oracle literal. Check the text that will actually precede the following clause.
            final boolean ambiguousQuote = _dialectFamily == DialectFamily.DEFAULT && (source.contains("q'") || source.contains("Q'"))
                    && (!isFromAppendColumn || _op == OperationType.UPDATE || _hasFromBeenSet);
            final boolean checkRendered = _h2 && source.contains("//") || mayOpenLineComment(source) && (_dollarQuotes && source.indexOf('$') >= 0
                    || ambiguousQuote || (postgres || _dialectFamily == DialectFamily.DEFAULT) && QueryUtil.hasArrayAccess(source));
            final boolean checkMysqlHash = !checkRendered && _dialectFamily == DialectFamily.MYSQL && source.indexOf('#') >= 0;

            if (checkRendered || checkMysqlHash) {
                final String rendered = _sb.substring(renderStart);

                if ((checkRendered || mayOpenHashComment(rendered))
                        && (postgres ? QueryUtil.endsInPostgresLineComment(rendered) : endsInsideLineComment(rendered))) {
                    _sb.append('\n');
                }
            }
        }
    }

    private int appendExpressionPart(final String source, final List<String> words, final boolean postgres) {
        return QueryUtil.appendRawExpression(_sb, source, words, _tokenizer, _dialectFamily == DialectFamily.MYSQL,
                word -> normalizeColumnName(_propColumnNameMap, word), word -> normalizeColumnName(word, _namingPolicy), this::hasMappedPath, !postgres, false);
    }

    private boolean hasUnterminatedExpressionComment(final String text) {
        if (!text.contains("/*")) {
            return false;
        }
        if (_dialectFamily == DialectFamily.DEFAULT) {
            if (!QueryUtil.hasUnterminatedBlockComment(text, _bracketQuotedIdentifiers)) {
                return false;
            }
            final String item = stripSelectItemPadding(text);
            return item.indexOf('[') < 0 || lastColumnNameStart(item, 0, item.length(), false) < 0;
        }

        // The explicit dialect resolves whether brackets, dollar tags and nested comments are syntax.
        final FragmentScan scan = scanContext(text);
        final LexicalReading base = withTargetLineEnds(lexicalReadings(text, false, false), text)[0];
        final LexicalReading reading = _dollarQuotes ? base.withDollarQuotes() : base;
        for (int i = 0; i < text.length();) {
            if (text.startsWith("/*", i)) {
                final int close = aliasBlockCommentClose(text, i);
                if (close < 0) {
                    return true;
                }
                i = close + 2;
            } else if (text.charAt(i) == '#' && _dialectFamily != DialectFamily.MYSQL) {
                i++;
            } else {
                final int next = skipScannedQuotedOrComment(text, i, reading, scan);
                i = next == i ? i + 1 : next;
            }
        }
        return false;
    }

    private record CommentSpan(int start, int end) {
    }

    private record DialectComments(String checked, List<CommentSpan> spans) {
    }

    /**
     * H2 slash comments and MySQL hash comments can look like operators to the generic tokenizer.
     * Remove them for validation only, so comment text cannot count as a predicate or hide a real
     * block comment. Keep the original text for rendering, including the line break before more SQL.
     */
    private DialectComments dialectComments(final String expr) {
        if (!(_h2 && expr.contains("//") || _dialectFamily == DialectFamily.MYSQL && expr.indexOf('#') >= 0)) {
            return null;
        }

        final LexicalReading reading = _h2 ? LexicalReading.DOLLAR_QUOTES_ONLY[0] : LexicalReading.MYSQL_ONLY[0].withLineFeedOnlyLineComments();
        final FragmentScan scan = scanContext(expr);
        StringBuilder checked = null;
        List<CommentSpan> spans = null;
        int copiedTo = 0;
        for (int i = 0, len = expr.length(); i < len; i++) {
            if (expr.charAt(i) == '#' && isMyBatisBindingMarker(expr, i)) {
                i = expr.indexOf('}', i + 2);
                continue;
            }
            final int next = skipScannedQuotedOrComment(expr, i, reading, scan);
            if (next != i) {
                if (_h2 ? expr.startsWith("//", i) : expr.charAt(i) == '#') {
                    if (checked == null) {
                        checked = new StringBuilder(len);
                        spans = new ArrayList<>();
                    }
                    // MySQL treats a lone CR as comment text. The generic tokenizer would resume too early.
                    if (_h2 && spans.isEmpty() && hasNonWhitespaceAfter(expr, next)) {
                        // H2 has historically preserved the complete tail of a slash comment.
                        spans.add(new CommentSpan(i, len));
                    } else if (!_h2 && (!spans.isEmpty() || hasNonWhitespaceAfter(expr, next) || expr.indexOf('\r', i, next) >= 0
                            || isRetainedMySqlTrailingHashComment(expr, i))) {
                        int end = next;
                        while (end < len && Character.isWhitespace(expr.charAt(end))) {
                            end++;
                        }
                        spans.add(new CommentSpan(i, end));
                    }
                    checked.append(expr, copiedTo, i).append(' ');
                    copiedTo = next;
                }
                i = next - 1;
            } else if (isHashPairToken(expr, i, reading)) {
                i++;
            }
        }
        return checked == null ? null : new DialectComments(checked.append(expr, copiedTo, expr.length()).toString(), spans);
    }

    // A trailing MySQL '#' comment that the shared tokenizer would retain as an operator, marker or #temp token
    // (##, #{, #>, #-, ?#, #name) must still be emitted verbatim so words inside it are never converted as identifiers.
    private static boolean isRetainedMySqlTrailingHashComment(final String expr, final int hashIndex) {
        if (hashIndex > 0 && expr.charAt(hashIndex - 1) == '?') {
            return true;
        }
        if (hashIndex + 1 >= expr.length()) {
            return false;
        }
        final char next = expr.charAt(hashIndex + 1);
        return next == '#' || next == '{' || next == '>' || next == '-' || next == '_' || next == '$' || Character.isLetterOrDigit(next);
    }

    private static boolean hasNonWhitespaceAfter(final String expr, final int start) {
        for (int i = start, len = expr.length(); i < len; i++) {
            if (!Character.isWhitespace(expr.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Prepares a raw expression for a MySQL builder. MySQL starts a {@code --} comment only when the second dash is
     * followed by whitespace or a control character, so {@code a--1} means {@code a - (-1)}. The shared tokenizer reads
     * every {@code --} as a comment and would silently drop the rest of the line. This method splits each such dash
     * pair into {@code "- -"}, which every server reads as two minus operators. It leaves quoted regions, real comments
     * and MyBatis markers untouched. Quoted regions are read the way the tokenizer reads them, with backslash escapes in
     * {@code '...'}, {@code "..."} and {@code `...`} alike (MySQL itself applies backslash escapes only to its
     * {@code '...'} and {@code "..."} strings, not to backtick identifiers), so nothing the tokenizer treats as quoted
     * text is ever rewritten. A {@code '['} ends the rewrite, because the tokenizer scans bracket regions with rules
     * this scan does not repeat.
     * Any later dash pair then keeps the earlier behavior.
     */
    private static String separateMySqlDashOperators(final String expr) {
        if (!expr.contains("--")) {
            return expr;
        }

        final int len = expr.length();
        StringBuilder sb = null;
        int copiedTo = 0;

        for (int i = 0; i < len; i++) {
            final char ch = expr.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`') {
                i = QueryUtil.backslashEscapedQuoteEnd(expr, i + 1, ch);
            } else if (ch == '[') {
                break;
            } else if (ch == '#' && isMyBatisBindingMarker(expr, i)) {
                i = expr.indexOf('}', i + 2);
            } else if (ch == '$' && i + 1 < len && expr.charAt(i + 1) == '{') {
                int close = -1;
                for (int k = i + 2; k < len; k++) {
                    final char c = expr.charAt(k);
                    if (c == '}') {
                        close = k;
                        break;
                    }
                    if (c == '\n' || c == '\r') {
                        break;
                    }
                }

                if (close < 0) {
                    break;
                }

                i = close;
            } else if (ch == '/' && i + 1 < len && expr.charAt(i + 1) == '*') {
                final int close = expr.indexOf("*/", i + 2);

                if (close < 0) {
                    break;
                }

                i = close + 1;
            } else if (ch == '#' || (ch == '-' && i + 1 < len && expr.charAt(i + 1) == '-'
                    && (i + 2 >= len || expr.charAt(i + 2) <= ' ' || expr.charAt(i + 2) == '\u007F'))) {
                // A MySQL line comment: the tokenizer drops it too.
                while (i + 1 < len && expr.charAt(i + 1) != '\n' && expr.charAt(i + 1) != '\r') {
                    i++;
                }
            } else if (ch == '-' && i + 1 < len && expr.charAt(i + 1) == '-') {
                if (sb == null) {
                    sb = new StringBuilder(len + 8);
                }

                sb.append(expr, copiedTo, i + 1).append(' ');
                copiedTo = i + 1;
            }
        }

        return sb == null ? expr : sb.append(expr, copiedTo, len).toString();
    }

    /** Follow the same lookup order as normalizeColumnName without invoking conversion hooks for an unmapped path. */
    private boolean hasMappedPath(final String name) {
        if (_propColumnNameMap != null && _propColumnNameMap.containsKey(name)) {
            return true;
        }
        final int dot = name.indexOf(SK._PERIOD);
        if (dot <= 0 || N.isEmpty(_aliasPropColumnNameMap)) {
            return false;
        }
        final Map<String, ColumnInfo> columns = _aliasPropColumnNameMap.get(name.substring(0, dot));
        return columns != null && columns.containsKey(name.substring(dot + 1));
    }

    /** Same ASCII identifier shape as the short-expression fast path, without a Matcher allocation. */
    private static boolean isSimpleColumnName(final String expr) {
        if (!isIdentifierStart(expr.charAt(0))) {
            return false;
        }
        for (int i = 1; i < expr.length(); i++) {
            final char ch = expr.charAt(i);
            if (!(isIdentifierStart(ch) || (ch >= '0' && ch <= '9'))) {
                return false;
            }
        }
        return true;
    }

    // The fast path above mirrors the one in SqlExpression.toSql, and the token loop is shared through
    // QueryUtil.appendRawExpression. As noted where sqlKeyWords is declared, SqlExpression and this builder are
    // two rendering paths for the same expression text, so a guard added to one must be added to the other or
    // the same fragment renders differently depending on how it reaches the SQL. Parity is pinned by
    // AbstractQueryBuilderTest.testRawExpressionRendersIdenticallyThroughBothPaths.

    /** Leading character of a convertible identifier: an ASCII letter or an underscore. */
    private static boolean isIdentifierStart(final char ch) {
        return Strings.isAsciiAlpha(ch) || ch == '_';
    }

    /**
     * Appends a single column name to the SQL string builder, using the current entity class and table alias context.
     * This is the subclass hook for every builder-level column (WHERE / SET / GROUP BY / ORDER BY / INSERT target
     * columns); it validates {@code propName} and delegates to the protected
     * {@link #appendColumnName(Class, BeanInfo, ImmutableMap, String, String, String, boolean, String, boolean, boolean)}
     * overload. A GROUP BY / ORDER BY item with a sort direction goes through it as well, except a sub-entity property,
     * whose expanded columns each need the direction (see {@link #orderBy(String, SortDirection)}).
     *
     * @param propName the property or column name to append (must not be {@code null}, empty, or blank, and must not contain a SQL comment token)
     * @throws IllegalStateException if this builder is closed
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or contains a SQL comment token,
     *         or names a self-referencing sub-entity property of the current entity (one whose type is the entity class itself),
     *         or, in a compound query's ORDER BY, a sub-entity property of which the first SELECT labels only some columns
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected void appendColumnName(final String propName) {
        checkColumnNameFragment(propName);

        appendColumnName(_entityClass, _entityInfo, _propColumnNameMap, _tableAlias, propName, null, false, null, false, true);
    }

    /**
     * Renders a scalar predicate operand through the usual column hooks. Check at the point of expansion
     * so a mapped physical column or a subclass can resolve the same name to a scalar first.
     *
     * @param propName the property or column to render
     * @throws IllegalArgumentException if the name would expand a sub-entity or {@link #appendColumnName(String)} rejects it
     */
    final void appendPredicateColumn(final String propName) {
        final boolean previous = _appendingPredicateColumn;
        _appendingPredicateColumn = true;
        try {
            appendColumnName(propName);
        } finally {
            _appendingPredicateColumn = previous;
        }
    }

    /** The validation of {@link #appendColumnName(String)}: open builder, non-blank text, no SQL comment token. */
    private void checkColumnNameFragment(final String propName) {
        assertNotClosed();
        checkSqlFragmentNotBlank(propName, "propName");

        if (containsSqlCommentToken(propName)) {
            throw new IllegalArgumentException("SQL comment token is not allowed in column expression: " + propName);
        }
    }

    /**
     * Same as {@link #appendColumnName(String)}, followed by the sort {@code direction} of a GROUP BY / ORDER BY item.
     * When {@code propName} names a sub-entity property, which expands to the comma-separated list of the sub-entity's
     * columns, the direction follows every expanded column instead of only the last one.
     *
     * @param propName the property or column name to append (must not be {@code null}, empty, or blank, and must not contain a SQL comment token)
     * @param direction the sort direction to append after the column(s), or {@code null} for none
     * @throws IllegalStateException if this builder is closed
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or contains a SQL comment token,
     *         or names a self-referencing sub-entity property of the current entity, or, in a compound query's ORDER BY, a
     *         sub-entity property of which the first SELECT labels only some columns
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    private void appendColumnName(final String propName, final SortDirection direction) {
        if (direction == null || !expandsAsSubEntityProperty(propName, false)) {
            // Route through the protected hooks (appendColumnName(String) -> the 10-arg overload) so a subclass
            // override still sees every column; a single column takes the direction once, after it.
            appendColumnName(propName);
            appendSortDirection(direction);
            return;
        }

        // Only a sub-entity expansion needs the direction inside the column list, which the hooks cannot render.
        checkColumnNameFragment(propName);

        appendColumnName(_entityClass, _entityInfo, _propColumnNameMap, _tableAlias, propName, null, false, null, false, true, direction);
    }

    /**
     * Reports whether {@code propName} is rendered as a sub-entity expansion (the comma-separated list of the sub-entity's
     * columns) in the current entity context: it is not a mapped column, and it names a sub-entity property of the
     * current entity. Mirrors the dispatch of the 11-arg {@code appendColumnName} for a column without an alias.
     *
     * @param propName the candidate column or property
     * @param compoundOrderByKey {@code true} only for the key of a compound query's ORDER BY checked before the ORDER BY
     *        slot is claimed: such a key resolves to a result label of the first SELECT when it names one (claiming the slot
     *        merges those labels into the lookup map, see {@code checkIfAlreadyCalled}). Every other clause (GROUP BY, a
     *        later operand's select list, ...) resolves the key against the current operand's entity only.
     * @return whether rendering the property would expand its sub-entity columns
     */
    private boolean expandsAsSubEntityProperty(final String propName, final boolean compoundOrderByKey) {
        if (propName == null || _entityInfo == null) {
            return false;
        }

        final String stripped = stripSelectItemPadding(propName);
        if (stripped.isEmpty() || (_propColumnNameMap != null && (_propColumnNameMap.get(propName) != null || _propColumnNameMap.get(stripped) != null))) {
            return false;
        }

        final PropInfo propInfo = _entityInfo.getPropInfo(stripped);

        if (propInfo == null || !propInfo.isSubEntity) {
            return false;
        }

        // Tokenizes the first select list, so only once the key is known to name a sub-entity property.
        if (compoundOrderByKey && _hasSetOperation) {
            final Map<String, ColumnInfo> resultColumns = firstOperandResultColumns();
            if (resultColumns != null && (resultColumns.containsKey(propName) || resultColumns.containsKey(stripped))) {
                return false;
            }
        }

        return true;
    }

    /**
     * Detects SQL comment openers outside quoted regions. Hash-prefixed operators, MyBatis markers,
     * and SQL Server temporary identifiers are data tokens rather than hash comments; under the MySQL
     * family, which reads every {@code '#'} as a comment, only a <code>#{...}</code> binding marker is (see
     * {@link #isMyBatisBindingMarker(String, int)}: an unterminated or blank <code>#{</code> is reported as a comment).
     * Where a backslash escapes a quote depends on the dialect: {@code 'C:\'} is a complete literal in
     * standard SQL (PostgreSQL, Oracle, SQL Server, SQLite, H2, DB2) but unterminated under MySQL's backslash
     * escapes, so {@code 'C:\' -- note} hides its comment from the backslash reading only. Every family except
     * MySQL is therefore checked under both readings, and a comment found by either is reported (fail closed).
     * MySQL (without {@code ANSI_QUOTES}) also applies backslash escapes inside {@code "..."} string literals, so
     * {@code "a\"" -- x} ends in a real comment there; the MySQL family and the dialect-agnostic default are
     * additionally checked under that reading. PostgreSQL, H2 and the dialect-agnostic default also read a dollar-quoted
     * string as quoted text (H2's rules for an H2 builder, PostgreSQL's otherwise): the quote in
     * {@code $$'$$ -- note} hides its comment from the other readings only. An H2 builder also reports {@code //},
     * which H2 reads as a line comment.
     */
    private boolean containsSqlCommentToken(final String expr) {
        if (!mayOpenLineComment(expr)) {
            return false;
        }

        if (containsSqlCommentToken(expr, true, false, false)) {
            return true;
        }

        if (_dollarQuotes && SqlParser.containsDollarQuoteOpener(expr, _h2)
                && (containsSqlCommentToken(expr, true, false, true) || expr.indexOf('\\') >= 0 && containsSqlCommentToken(expr, false, false, true))) {
            return true;
        }

        if (expr.indexOf('\\') < 0) {
            return false;
        }

        return _dialectFamily != DialectFamily.MYSQL && containsSqlCommentToken(expr, false, false, false)
                || (_dialectFamily == DialectFamily.MYSQL || _dialectFamily == DialectFamily.DEFAULT) && expr.indexOf('"') >= 0
                        && containsSqlCommentToken(expr, true, true, false);
    }

    /**
     * Scans for a comment opener under one string-escape convention: {@code backslashEscapes} for single-quoted
     * strings ({@code E'...'} strings always honor backslash escapes), {@code doubleQuotedBackslashEscapes} for
     * {@code "..."} regions (MySQL string literals), and {@code dollarQuotes} for dollar-quoted strings.
     */
    private boolean containsSqlCommentToken(final String expr, final boolean backslashEscapes, final boolean doubleQuotedBackslashEscapes,
            final boolean dollarQuotes) {
        // With no dialect selected, check both a bracket-quoted alias (x[it's] -- note) and a
        // subscript (x[1 /* note */]). Either interpretation may expose a real comment.
        if (containsSqlCommentToken(expr, backslashEscapes, doubleQuotedBackslashEscapes, dollarQuotes, null)) {
            return true;
        }
        final ProjectionBrackets brackets = projectionBrackets(expr);
        return brackets != null && containsSqlCommentToken(expr, backslashEscapes, doubleQuotedBackslashEscapes, dollarQuotes, brackets);
    }

    private boolean containsSqlCommentToken(final String expr, final boolean backslashEscapes, final boolean doubleQuotedBackslashEscapes,
            final boolean dollarQuotes, final ProjectionBrackets brackets) {
        final SqlParser.QuoteScanMemo quotes = expressionQuoteMemo(expr);
        boolean unterminatedBracket = false;

        for (int i = 0, len = expr.length(); i < len; i++) {
            final char ch = expr.charAt(i);

            final boolean subscript = brackets != null && !isWhitespaceOrSpaceChar(ch) && brackets.accept(expr, i);
            if (isScannedQuoteStart(ch) && (ch != '[' || !subscript && !unterminatedBracket)) {
                final int end = expressionQuoteEnd(expr, i, backslashEscapes, doubleQuotedBackslashEscapes, quotes);
                if (end >= 0) {
                    i = end - 1;
                } else if (ch == '[') {
                    // Without a closing bracket, keep checking this suffix for comments. No later
                    // bracket in the suffix can close either, so avoid scanning the suffix again.
                    unterminatedBracket = true;
                } else {
                    return false;
                }

                continue;
            }

            if (ch == '$' && dollarQuotes) {
                final int end = SqlParser.dollarQuoteEnd(expr, i, _h2);

                if (end < 0) {
                    return false; // an unterminated dollar quote holds the rest of the text
                }

                if (end > 0) {
                    i = end - 1;
                    continue;
                }
            }

            if (ch == '-' && i < len - 1 && expr.charAt(i + 1) == '-') {
                return true;
            }

            if (ch == '/' && i < len - 1 && expr.charAt(i + 1) == '*') {
                return true;
            }

            // "//" is a line comment only in H2; elsewhere (PostgreSQL, for one) it may be a user-defined operator.
            if (_h2 && ch == '/' && i < len - 1 && expr.charAt(i + 1) == '/') {
                return true;
            }

            // Only the default dialect runs this extra subscript reading. A hash inside a subscript
            // is not a line comment in array syntax. The first pass already checks hash comments
            // outside bracket identifiers, and the explicit MySQL path always checks them.
            if (ch == '#' && !subscript) {
                if (_dialectFamily == DialectFamily.MYSQL) {
                    // MySQL starts a line comment at every '#' outside quotes: "status = 1 ## reset" or "a #> b" would
                    // swallow the clauses appended after them. Only a #{...} MyBatis binding marker is a data token: an
                    // unterminated or blank "#{" is never substituted, so MySQL reads it as a comment too.
                    if (isMyBatisBindingMarker(expr, i)) {
                        i++;
                        continue;
                    }

                    return true;
                }

                if (_dialectFamily == DialectFamily.SQL_SERVER && isSqlServerTempIdentifierAt(expr, i)) {
                    if (i < len - 1 && expr.charAt(i + 1) == '#') {
                        i++;
                    }

                    continue;
                }

                if (i > 0 && expr.charAt(i - 1) == '?') {
                    // The '#' is the second character of a configured ?# operator. Do not advance
                    // past the following character; it may itself open a real comment token.
                    continue;
                }

                if (i < len - 1) {
                    final char nextChar = expr.charAt(i + 1);

                    if (nextChar == '-') {
                        // #- operator: do NOT consume the '-', it may start a "--" comment ("#--x" is the
                        // operator '#' followed by a line comment in PostgreSQL, and a hash comment in MySQL).
                        continue;
                    }

                    if (nextChar == '>' || nextChar == '#' || nextChar == '{') {
                        i++; // consume both chars of the ##, #>, or #{ token as a unit
                        continue;
                    }
                }

                return true;
            }
        }

        return false;
    }

    /**
     * Reports whether {@code expr} contains a SQL Server local or global temporary-table identifier
     * ({@code #name} or {@code ##name}) outside quoted regions and comments. Only called for SQL Server, whose
     * string literals do not honor backslash escapes: {@code 'C:\' + #t.name} closes the literal before {@code #t}.
     */
    private static boolean containsSqlServerTempIdentifier(final String expr) {
        for (int i = 0, len = expr.length(); i < len; i++) {
            if (isSqlServerTempIdentifierAt(expr, i)) {
                return true;
            }

            final int next = skipSqlQuotedOrComment(expr, i, true, false, false, true);

            if (next != i) {
                i = next - 1;
            }
        }

        return false;
    }

    /**
     * Reports whether a SQL Server temporary-table identifier ({@code #name} or {@code ##name}) starts at
     * {@code index}: one or two {@code '#'} characters followed by an identifier character, and not
     * immediately preceded by an identifier character.
     */
    private static boolean isSqlServerTempIdentifierAt(final String expr, final int index) {
        final int len = expr.length();

        if (index < 0 || index >= len - 1 || expr.charAt(index) != '#') {
            return false;
        }

        int nameStart = index + 1;

        if (expr.charAt(nameStart) == '#') {
            nameStart++;
        }

        if (nameStart >= len || !isAliasIdentifierChar(expr.charAt(nameStart))) {
            return false;
        }

        return index == 0 || !isAliasIdentifierChar(expr.charAt(index - 1));
    }

    /**
     * Appends a column name to the SQL string builder with full control over aliasing, table prefix, and sub-entity expansion.
     * A mapped column that already includes a qualifier is emitted as-is; table aliases and sub-entity
     * table names are prefixed only to unqualified mappings. Explicit SELECT aliases are honored under
     * every naming policy, including {@link NamingPolicy#NO_CHANGE}. Expanding a sub-entity root
     * retains the result class alias on every expanded property.
     *
     * @param entityClass the entity class for resolving sub-entity properties
     * @param entityInfo the bean info for the entity class, or {@code null}
     * @param propColumnNameMap the property-to-column-name mapping, or {@code null}
     * @param tableAlias the table alias to prefix the column name, or {@code null}
     * @param propName the property or column name to append; must not be {@code null}
     * @param propAlias the column alias for the SELECT clause, or {@code null}
     * @param withClassAlias whether to prefix the alias with the class alias
     * @param classAlias the class alias to use when {@code withClassAlias} is {@code true}
     * @param isForSelect whether this column is being appended in a SELECT clause (adds AS alias)
     * @param quotePropAlias whether to wrap the property alias in the dialect's identifier quote
     * @throws IllegalStateException if this builder is closed
     * @throws IllegalArgumentException if {@code propName} is {@code null}; if it does not resolve to a mapped column or
     *         sub-entity property and is empty, blank, or contains a SQL comment token; or if, in a SELECT clause, it carries
     *         a top-level {@code AS} alias that is blank, quoted, or contains a line break or an SQL comment token, or, with
     *         {@code withClassAlias}, that is not a single token (contains a comma or whitespace); or if, without
     *         {@code propAlias}, it names a self-referencing sub-entity property of {@code entityClass} (one whose type is
     *         {@code entityClass} itself), whose columns cannot be qualified without an explicit self join, or a sub-entity
     *         property whose class has no selectable scalar columns; or if, in a
     *         compound query's ORDER BY, it names a sub-entity property of which the first SELECT labels only some columns
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected void appendColumnName(final Class<?> entityClass, final BeanInfo entityInfo, final ImmutableMap<String, ColumnInfo> propColumnNameMap,
            final String tableAlias, final String propName, final String propAlias, final boolean withClassAlias, final String classAlias,
            final boolean isForSelect, boolean quotePropAlias) {
        appendColumnName(entityClass, entityInfo, propColumnNameMap, tableAlias, propName, propAlias, withClassAlias, classAlias, isForSelect, quotePropAlias,
                null);
    }

    /**
     * Same as {@link #appendColumnName(Class, BeanInfo, ImmutableMap, String, String, String, boolean, String, boolean, boolean)},
     * followed by the sort {@code direction} of a GROUP BY / ORDER BY item (when not {@code null}). A sub-entity
     * property expands to the comma-separated list of the sub-entity's columns; the direction then follows every
     * expanded column, so {@code orderByDesc("devices")} sorts descending by each of them, not only by the last.
     */
    private void appendColumnName(final Class<?> entityClass, final BeanInfo entityInfo, final ImmutableMap<String, ColumnInfo> propColumnNameMap,
            final String tableAlias, final String propName, final String propAlias, final boolean withClassAlias, final String classAlias,
            final boolean isForSelect, final boolean quotePropAlias, final SortDirection direction) {
        assertNotClosed();
        N.checkArgNotNull(propName, cs.propName);

        ColumnInfo tp = propColumnNameMap == null ? null : propColumnNameMap.get(propName);

        if (tp != null) {
            boolean labelSubEntityPath = false;

            // Only a dotted (sub-entity) path can carry a qualifier; skip the identity-map BeanInfo lookup otherwise.
            final int dot = propName.indexOf(SK._PERIOD);

            if (dot > 0) {
                final BeanInfo rootInfo = entityInfo != null ? entityInfo : QueryUtil.beanInfoForColumnInfoMap(propColumnNameMap);
                checkSubEntityPathQualifier(rootInfo, propName, tp.columnName());

                // A sub-entity path ("devices.name" -> "device.name") must keep its path as the result label even under
                // NO_CHANGE naming: the bare column label ("name") would collide with the root entity's own columns, and
                // the root expansion (select("devices")) labels the same columns "devices.name" too.
                if (isForSelect && rootInfo != null) {
                    final PropInfo rootPropInfo = rootInfo.getPropInfo(propName.substring(0, dot));
                    labelSubEntityPath = rootPropInfo != null && rootPropInfo.isSubEntity;
                }
            }

            appendMappedColumn(tp, tableAlias, propName, propAlias, withClassAlias, classAlias, isForSelect, quotePropAlias, labelSubEntityPath);
            appendSortDirection(direction);
            return;
        }

        final String strippedPropName = stripSelectItemPadding(propName);
        if (strippedPropName.length() != propName.length() && !strippedPropName.isEmpty()) {
            // Strip surrounding whitespace/Unicode-space padding before property/sub-entity resolution in every clause
            // (SELECT, ORDER BY, GROUP BY, WHERE, SET, INSERT): kept, U+3000/spaces miss the mapping and render another column.
            if (isForSelect || (propColumnNameMap != null && propColumnNameMap.get(strippedPropName) != null)
                    || (entityInfo != null && entityInfo.getPropInfo(strippedPropName) != null)) {
                appendColumnName(entityClass, entityInfo, propColumnNameMap, tableAlias, strippedPropName, propAlias, withClassAlias, classAlias, isForSelect,
                        quotePropAlias, direction);
                return;
            }
        }

        if (Strings.isEmpty(propAlias) && entityInfo != null) {
            final PropInfo propInfo = entityInfo.getPropInfo(propName);

            if (propInfo != null && propInfo.isSubEntity) {
                // A list such as "a.id, a.city" would leave a binary predicate with a stray comma
                // and make the two sides of a row-value IN predicate disagree about tuple width.
                if (_appendingPredicateColumn) {
                    throw new IllegalArgumentException("Predicate column '" + propName + "' names a sub-entity. Use a scalar property path instead");
                }

                final Class<?> propEntityClass = propInfo.type.isCollection() ? propInfo.type.elementType().javaType() : propInfo.clazz;

                if (entityClass != null && isSelfReferencingSubEntity(entityClass, propEntityClass)) {
                    // Its columns could only be qualified with the entity's own @Table alias: with the default alias
                    // every row would be read as its own parent, and under another alias ("node x") they would reference
                    // an alias no FROM item declares (the generated FROM leaves a self-referencing sub-entity out, see
                    // listedSubEntityProps). Only an explicit self join with a distinct alias selects it correctly.
                    throw new IllegalArgumentException("Self-referencing sub-entity property '" + propName + "' of " + entityClass.getSimpleName()
                            + " cannot be selected without an explicit self join; select its columns through a join with a distinct table alias instead");
                }

                final String propEntityTableAliasOrName = tableAliasOrName(propEntityClass, _namingPolicy);

                final ImmutableMap<String, ColumnInfo> subPropColumnNameMap = propToColumnInfoMap(propEntityClass, _namingPolicy);

                final Collection<String> subSelectPropNames = QueryUtil.selectPropNames(propEntityClass, false, null);
                if (subSelectPropNames.isEmpty()) {
                    throw new IllegalArgumentException("Sub-entity property '" + propName + "' of "
                            + (entityClass == null ? propEntityClass.getSimpleName() : entityClass.getSimpleName()) + " has no selectable scalar columns");
                }
                // A compound query's ORDER BY may only name result columns: the first SELECT's labels ("profile.name")
                // replace the table-qualified sub-entity columns.
                final Map<String, ColumnInfo> resultLabels = !isForSelect && _hasSetOperation && calledOpSet.contains(SK.ORDER_BY)
                        ? compoundOrderByLabels(propInfo.name, subSelectPropNames)
                        : null;
                // Validate the sub-entity qualifier only if some expanded column is actually prefixed with it (already
                // qualified @Column names and compound result labels never emit it). Checked before anything is appended.
                for (final String subPropName : subSelectPropNames) {
                    if (resultLabels != null && resultLabels.get(propInfo.name + SK._PERIOD + subPropName) != null) {
                        continue;
                    }

                    final ColumnInfo subTp = subPropColumnNameMap.get(subPropName);

                    if (subTp == null || subTp.isUnqualified()) {
                        checkSubEntityQualifier(propEntityClass);
                        break;
                    }
                }

                int i = 0;

                for (final String subPropName : subSelectPropNames) {
                    if (i++ > 0) {
                        _sb.append(_COMMA_SPACE);
                    }

                    final ColumnInfo resultColumn = resultLabels == null ? null : resultLabels.get(propInfo.name + SK._PERIOD + subPropName);

                    if (resultColumn != null) {
                        _sb.append(resultColumn.columnName());
                        appendSortDirection(direction);
                        continue;
                    }

                    final ColumnInfo subTp = subPropColumnNameMap.get(subPropName);
                    if (subTp == null || subTp.isUnqualified()) {
                        _sb.append(propEntityTableAliasOrName).append(SK._PERIOD);
                    }

                    _sb.append(subTp != null ? subTp.columnName() : normalizeColumnName(subPropName, _namingPolicy));
                    appendSortDirection(direction);

                    if (isForSelect) {
                        _sb.append(_SPACE_AS_SPACE);

                        if (quotePropAlias) {
                            _sb.append(_identifierQuote);
                        }

                        // Root expansion must use the same result path as selecting child.property
                        // explicitly, so the enclosing Selection's class alias is not lost.
                        if (withClassAlias) {
                            _sb.append(classAlias).append(SK._PERIOD);
                        }

                        _sb.append(propInfo.name).append(SK._PERIOD).append(subPropName);

                        if (quotePropAlias) {
                            _sb.append(_identifierQuote);
                        }
                    }
                }

                return;
            }
        }

        if (_aliasPropColumnNameMap != null && !_aliasPropColumnNameMap.isEmpty()) {
            final int index = propName.indexOf('.');

            if (index > 0) {
                final String propTableAlias = propName.substring(0, index);
                final Map<String, ColumnInfo> newPropColumnNameMap = _aliasPropColumnNameMap.get(propTableAlias);

                if (newPropColumnNameMap != null) {
                    final String newPropName = propName.substring(index + 1);
                    tp = newPropColumnNameMap.get(newPropName);

                    if (tp != null) {
                        boolean labelSubEntityPath = false;
                        final int subDot = newPropName.indexOf(SK._PERIOD);

                        if (subDot > 0) {
                            final BeanInfo aliasInfo = QueryUtil.beanInfoForColumnInfoMap(newPropColumnNameMap);
                            checkSubEntityPathQualifier(aliasInfo, newPropName, tp.columnName());

                            // As for an unqualified path above: "acc.devices.name" keeps its path as the result label under
                            // NO_CHANGE naming too, like "devices.name".
                            if (isForSelect && aliasInfo != null) {
                                final PropInfo rootPropInfo = aliasInfo.getPropInfo(newPropName.substring(0, subDot));
                                labelSubEntityPath = rootPropInfo != null && rootPropInfo.isSubEntity;
                            }
                        }

                        appendMappedColumn(tp, propTableAlias, propName, propAlias, withClassAlias, classAlias, isForSelect, quotePropAlias,
                                labelSubEntityPath);
                        appendSortDirection(direction);
                        return;
                    }
                }
            }
        }

        if (Strings.isNotEmpty(propAlias)) {
            final int exprStart = _sb.length();
            appendColumnExpr(propName, entityInfo, propColumnNameMap, tableAlias);

            int idx = -1;
            // The redundant "AS alias" is dropped only when the WHOLE rendered expression equals the alias
            // ("name AS name"); a mere suffix match ("price * quantity AS quantity") must keep the alias.
            if (isForSelect && (withClassAlias || _sb.length() - exprStart != propAlias.length() || _sb.indexOf(propAlias, exprStart) != exprStart
                    || ((idx = propAlias.indexOf(SK._PERIOD)) > 0
                            && (Strings.isEmpty(tableAlias) || tableAlias.length() != idx || !propAlias.startsWith(tableAlias))))) {
                _sb.append(_SPACE_AS_SPACE);

                if (quotePropAlias) {
                    _sb.append(_identifierQuote);
                }

                if (withClassAlias) {
                    _sb.append(classAlias).append(SK._PERIOD);
                }

                _sb.append(propAlias);

                if (quotePropAlias) {
                    _sb.append(_identifierQuote);
                }
            }
        } else if (isForSelect) {
            final TopLevelAlias selectAlias = findTopLevelAlias(propName, true);

            if (selectAlias != null) {
                // Not trim() (nor strip(), which keeps no-break spaces): padding such as U+3000, U+2003 or U+00A0 would
                // otherwise stay in the emitted alias ("fn　") and so in the result-column label.
                final String expression = stripSelectItemPadding(propName.substring(0, selectAlias.expressionEnd()));
                // A single select(String) may contain a comma-separated expression list. Preserve the
                // complete suffix after the first top-level AS for backward-compatible raw rendering and
                // to ensure validateColumnAlias sees any unsafe quote/comment token in that suffix.
                final String alias = stripSelectItemPadding(propName.substring(selectAlias.aliasStart()));
                Dsl.validateColumnAlias(expression, alias);

                // The dialect-neutral check above cannot know H2's "//" line comment; the alias is emitted unquoted.
                if (containsSqlCommentToken(alias)) {
                    throw new IllegalArgumentException(
                            "Column alias for '" + expression + "' must not be null, blank, quoted, or contain SQL comment tokens: " + alias);
                }

                if (withClassAlias && !isSingleAliasToken(alias)) {
                    // Under a class alias the suffix is quoted as ONE label, so the rest of a comma-separated list
                    // ("fn, lastName AS ln") would silently vanish into the label "acc.fn, lastName AS ln".
                    throw new IllegalArgumentException(
                            "A class-aliased select item must be a single 'expression AS alias' whose alias is one identifier: " + propName);
                }

                // The user's inline alias is emitted verbatim (unquoted), except under a class alias: the result path
                // "classAlias.alias" contains a '.', so it must be quoted like every other class-aliased column
                // ("acc.fn" rather than the invalid acc.fn). validateColumnAlias rejects any quote inside the alias.
                appendColumnName(entityClass, entityInfo, propColumnNameMap, tableAlias, expression, alias, withClassAlias, classAlias, isForSelect,
                        withClassAlias);
            } else {
                final int exprStart = _sb.length();
                appendColumnExpr(propName, entityInfo, propColumnNameMap, tableAlias);

                int idx = -1;
                // A wildcard ("*", "d.*") can never carry an alias: "d.* AS "d.*"" is invalid SQL, and a joined table's
                // qualifier is never _tableAlias, so the dotted branch below would otherwise alias every "alias.*".
                // Compare the exact rendered span rather than only the suffix/preceding space: an expression whose
                // rendered text merely ends with " " + propName (e.g. a mapped expression like "a + name") still needs
                // its implicit alias, matching the explicit-alias span check above.
                if (!endsWithWildcard(propName) && (withClassAlias || _sb.length() - exprStart != propName.length()
                        || _sb.indexOf(propName, exprStart) != exprStart || ((idx = propName.indexOf(SK._PERIOD)) > 0
                                && (Strings.isEmpty(tableAlias) || tableAlias.length() != idx || !propName.startsWith(tableAlias))))) {
                    _sb.append(_SPACE_AS_SPACE);

                    if (quotePropAlias) {
                        _sb.append(_identifierQuote);
                    }

                    if (withClassAlias) {
                        _sb.append(classAlias).append(SK._PERIOD);
                    }

                    // The implicit alias is the raw expression text, which may itself contain the identifier quote
                    // (COALESCE("nickName", x), or a '"' inside a string literal) and would end the quoted alias early.
                    // Double it -- the standard escape inside a quoted identifier ("" / ``) -- so the result column label
                    // stays exactly the expression text, as for every other implicit alias. (An explicit alias cannot
                    // need this: validateColumnAlias rejects any quote character in it.)
                    final String label = implicitSelectLabel(propName);

                    if (quotePropAlias && label.indexOf(_identifierQuote) >= 0) {
                        final String quote = String.valueOf(_identifierQuote);
                        _sb.append(label.replace(quote, quote + quote));
                    } else {
                        _sb.append(label);
                    }

                    if (quotePropAlias) {
                        _sb.append(_identifierQuote);
                    }
                }
            }
        } else {
            appendColumnExpr(propName, entityInfo, propColumnNameMap, tableAlias);
        }

        appendSortDirection(direction);
    }

    /**
     * Returns the first SELECT's result labels when a compound query's ORDER BY is to render the columns of the
     * sub-entity property {@code subEntityPropName} as those labels: the labels (see {@link #firstOperandResultColumns()})
     * if they include a {@code subEntityPropName.prop} label for every name in {@code subPropNames}, or {@code null} if
     * they include none (the table-qualified columns are kept). The ORDER BY lookup map cannot answer this itself: it
     * also holds the entity's own {@code subEntityPropName.prop} mappings.
     *
     * @throws IllegalArgumentException if only some of the labels are present: ordering by the labelled columns alone would
     *         drop sort keys, and the table-qualified fallback for the others is no result column, which a compound
     *         query's ORDER BY rejects
     */
    private Map<String, ColumnInfo> compoundOrderByLabels(final String subEntityPropName, final Collection<String> subPropNames) {
        final Map<String, ColumnInfo> resultLabels = firstOperandResultColumns();

        if (resultLabels == null) {
            return null;
        }

        int labelled = 0;

        for (final String subPropName : subPropNames) {
            if (resultLabels.containsKey(subEntityPropName + SK._PERIOD + subPropName)) {
                labelled++;
            }
        }

        if (labelled > 0 && labelled < subPropNames.size()) {
            throw new IllegalArgumentException("Sub-entity property '" + subEntityPropName + "' cannot be ordered in a compound query: the first SELECT "
                    + "selects only " + labelled + " of its " + subPropNames.size() + " columns. Order by the selected '" + subEntityPropName
                    + ".prop' result columns explicitly, or select every column of '" + subEntityPropName + "'");
        }

        return labelled > 0 ? resultLabels : null;
    }

    /**
     * The result-column label of a select item without an alias: the item text itself, except that a leading set quantifier
     * ({@code DISTINCT}, {@code DISTINCTROW}, {@code ALL}) belongs to the SELECT and is left out of the label, the same way
     * {@code into(...)} derives an {@code INSERT ... SELECT} target column: {@code "DISTINCT firstName"} and
     * {@code "DISTINCT(firstName)"} are labelled {@code firstName}, not {@code DISTINCT firstName}.
     */
    private String implicitSelectLabel(final String propName) {
        final String unquantified = withoutLeadingSelectQuantifier(stripSelectItemPadding(propName));

        return Strings.isEmpty(unquantified) ? propName : unquantified;
    }

    /** Whether an inline select alias is a single token: it contains no comma and no whitespace or space character. */
    private static boolean isSingleAliasToken(final String alias) {
        for (int i = 0, len = alias.length(); i < len; i++) {
            final char ch = alias.charAt(i);

            if (ch == ',' || isWhitespaceOrSpaceChar(ch)) {
                return false;
            }
        }

        return true;
    }

    /**
     * Whether {@code ch} is whitespace ({@link Character#isWhitespace(char)}) or a Unicode space character: unlike
     * {@link String#strip()}, this also covers the no-break spaces U+00A0, U+2007 and U+202F, which the expression
     * renderer likewise treats as separators.
     */
    private static boolean isWhitespaceOrSpaceChar(final char ch) {
        return Character.isWhitespace(ch) || Character.isSpaceChar(ch);
    }

    /** Whether {@code ch} is a no-break space (U+00A0, U+2007 or U+202F): a space character {@link Character#isWhitespace(char)} excludes. */
    private static boolean isNoBreakSpace(final char ch) {
        return ch >= 0x80 && Character.isSpaceChar(ch) && !Character.isWhitespace(ch);
    }

    /**
     * Whether a no-break space sits directly against the alias token of {@code alias} in the verbatim FROM text
     * {@code rawTableName}: right before it or right after it (padding that {@code trimmedTableName} dropped included). A
     * database that reads the character as an identifier character glues it to the alias there, so that FROM text never
     * defines the alias the scanner found. One that only ends the table expression ({@code acct} + U+00A0 + {@code " AS a"})
     * merely joins the table name, and the alias stays defined.
     *
     * @param rawTableName the FROM text as it is emitted
     * @param trimmedTableName {@code rawTableName} without its control and space padding (as scanned)
     * @param alias the alias found in {@code trimmedTableName}
     * @return {@code true} if a no-break space borders the alias start or the alias end
     */
    private static boolean isNoBreakSpaceAtAliasBoundary(final String rawTableName, final String trimmedTableName, final TopLevelAlias alias) {
        int lead = 0;

        // trimmedTableName is rawTableName.substring(lead, lead + trimmedTableName.length()), see stripControlAndSpacePadding.
        while (lead < rawTableName.length() && QueryUtil.isControlOrSpaceChar(rawTableName.charAt(lead))
                && trimmedTableName.length() < rawTableName.length() - lead) {
            lead++;
        }

        return isNoBreakSpaceAt(rawTableName, lead + alias.aliasStart() - 1) || isNoBreakSpaceAt(rawTableName, lead + alias.aliasEnd());
    }

    private static boolean isNoBreakSpaceAt(final String str, final int index) {
        return index >= 0 && index < str.length() && isNoBreakSpace(str.charAt(index));
    }

    /** Whether {@code str} is {@code null}, empty, or contains only ASCII control, whitespace, or Unicode space characters. */
    private static boolean isBlankOrSpaceOnly(final String str) {
        return QueryUtil.isBlankOrControlOrSpaceOnly(str);
    }

    /**
     * Validates the {@code @Table} alias (or mapped table name when unaliased) of the sub-entity that qualifies a
     * dotted property path such as {@code child.label} or {@code mid.child.label} (see
     * {@link #checkSubEntityQualifier(Class)}), but only when the path's mapped {@code columnName} is actually prefixed
     * with that qualifier. Does nothing if {@code rootInfo} is {@code null} or the path does not cross a sub-entity.
     *
     * @param rootInfo the bean info the path is resolved against, or {@code null}
     * @param propName the property path
     * @param columnName the mapped column name rendered for {@code propName}
     * @throws IllegalArgumentException if the emitted qualifier is rejected by {@link #checkSubEntityQualifier(Class)}
     */
    private void checkSubEntityPathQualifier(final BeanInfo rootInfo, final String propName, final String columnName) {
        if (rootInfo == null) {
            return;
        }

        int dot = propName.indexOf(SK._PERIOD);

        if (dot <= 0) {
            return;
        }

        int start = 0;
        BeanInfo currentInfo = rootInfo;
        Class<?> lastSubEntityClass = null;

        while (dot > start && currentInfo != null) {
            final PropInfo propInfo = currentInfo.getPropInfo(propName.substring(start, dot));

            if (propInfo == null || !propInfo.isSubEntity) {
                return;
            }

            lastSubEntityClass = propInfo.type.isCollection() ? propInfo.type.elementType().javaType() : propInfo.clazz;
            currentInfo = Beans.isBeanClass(lastSubEntityClass) ? ParserUtil.getBeanInfo(lastSubEntityClass) : null;
            start = dot + 1;
            dot = propName.indexOf(SK._PERIOD, start);
        }

        // Only a qualifier that is actually emitted needs validating: QueryUtil prefixes the sub-entity's alias (or table
        // name) to unqualified sub-columns only, so an explicitly qualified @Column("y.q") never renders the alias.
        if (lastSubEntityClass != null && startsWithQualifier(columnName, tableAliasOrName(lastSubEntityClass, _namingPolicy))) {
            checkSubEntityQualifier(lastSubEntityClass);
        }
    }

    /** Whether {@code columnName} starts with {@code qualifier} followed by {@code '.'}. */
    private static boolean startsWithQualifier(final String columnName, final String qualifier) {
        return Strings.isNotEmpty(qualifier) && columnName.length() > qualifier.length() && columnName.charAt(qualifier.length()) == SK._PERIOD
                && columnName.startsWith(qualifier);
    }

    /** Validates a sub-entity's {@code @Table} alias, or its mapped table name when no {@code @Table} alias is declared. */
    private void checkSubEntityQualifier(final Class<?> subEntityClass) {
        final String alias = tableAlias(subEntityClass);

        if (Strings.isNotEmpty(alias)) {
            checkEntityTableQualifier(subEntityClass, alias);
        } else {
            checkEntityMappedTableName(getTableName(subEntityClass, _namingPolicy));
        }
    }

    /**
     * Strips leading and trailing {@link #isWhitespaceOrSpaceChar(char) whitespace or space characters} from a select
     * item or alias. {@link String#strip()} keeps a no-break space (e.g. a copy-pasted "lastName" + U+00A0), which
     * then missed the property mapping and stayed in the result-column label.
     */
    private static String stripSelectItemPadding(final String str) {
        int start = 0;
        int end = str.length();

        while (start < end && isWhitespaceOrSpaceChar(str.charAt(start))) {
            start++;
        }

        while (end > start && isWhitespaceOrSpaceChar(str.charAt(end - 1))) {
            end--;
        }

        return start == 0 && end == str.length() ? str : str.substring(start, end);
    }

    /** Appends {@code " " + direction} for a GROUP BY / ORDER BY item; does nothing when {@code direction} is {@code null}. */
    private void appendSortDirection(final SortDirection direction) {
        if (direction != null) {
            _sb.append(_SPACE).append(direction.toString());
        }
    }

    /**
     * Appends a column expression through {@link #appendStringExpr(String, boolean)} (as an append-column call),
     * resolving its identifiers and validating sub-entity qualifiers against the expression's own selection.
     *
     * <p>{@code appendStringExpr} always resolves against the builder-level fields, which a multi-entity select
     * ({@code selectFrom(List<Selection>)}) initializes from its FIRST selection. An expression item of a later
     * selection ({@code "status + 1"} for a {@code Selection} with table alias {@code d}) would then be qualified with
     * the first selection's table ({@code a.status + 1}). The fields are therefore swapped to the item's own selection
     * for the duration of the call and restored afterwards, also when it throws. Every other caller passes the
     * builder-level fields themselves, for which this is a plain {@code appendStringExpr(expr, true)}.</p>
     */
    private void appendColumnExpr(final String expr, final BeanInfo entityInfo, final ImmutableMap<String, ColumnInfo> propColumnNameMap,
            final String tableAlias) {
        if (entityInfo == _entityInfo && propColumnNameMap == _propColumnNameMap && N.equals(tableAlias, _tableAlias)) {
            appendStringExpr(expr, true);
            return;
        }

        final BeanInfo savedEntityInfo = _entityInfo;
        final ImmutableMap<String, ColumnInfo> savedPropColumnNameMap = _propColumnNameMap;
        final String savedTableAlias = _tableAlias;

        // normalizeColumnName walks the bean's child path to validate the actual qualifier it emits.
        _entityInfo = entityInfo;
        _propColumnNameMap = propColumnNameMap;
        _tableAlias = tableAlias;

        try {
            appendStringExpr(expr, true);
        } finally {
            _entityInfo = savedEntityInfo;
            _propColumnNameMap = savedPropColumnNameMap;
            _tableAlias = savedTableAlias;
        }
    }

    /**
     * Shared rendering for direct and table-alias property mappings. Implicit labels retain the
     * requested property/column text, doubling any embedded identifier quote when the label is quoted.
     * {@code labelSubEntityPath} forces the implicit {@code propName} label of a selected sub-entity property path under
     * {@link NamingPolicy#NO_CHANGE} as well.
     */
    private void appendMappedColumn(final ColumnInfo column, final String tableAlias, final String propName, final String propAlias,
            final boolean withClassAlias, final String classAlias, final boolean isForSelect, final boolean quotePropAlias, final boolean labelSubEntityPath) {
        if (column.isUnqualified() && tableAlias != null && !tableAlias.isEmpty()) {
            _sb.append(tableAlias).append(SK._PERIOD);
        }

        _sb.append(column.columnName());

        if (isForSelect && (Strings.isNotEmpty(propAlias) || withClassAlias || labelSubEntityPath || _namingPolicy != NamingPolicy.NO_CHANGE)) {
            _sb.append(_SPACE_AS_SPACE);

            if (quotePropAlias) {
                _sb.append(_identifierQuote);
            }

            if (withClassAlias) {
                _sb.append(classAlias).append(SK._PERIOD);
            }

            final String alias = Strings.isNotEmpty(propAlias) ? propAlias : propName;

            // The mapping also accepts physical column names, including quoted identifiers. Their
            // delimiters are label content here, just as in the unmapped implicit-alias path.
            if (quotePropAlias && alias.indexOf(_identifierQuote) >= 0) {
                final String quote = String.valueOf(_identifierQuote);
                _sb.append(alias.replace(quote, quote + quote));
            } else {
                _sb.append(alias);
            }

            if (quotePropAlias) {
                _sb.append(_identifierQuote);
            }
        }
    }

    /**
     * Checks whether the specified entity class has sub-entity properties that should be included in the query.
     *
     * @param entityClass the entity class to check; must not be {@code null}
     * @param includeSubEntityProperties whether sub-entity properties are requested to be included
     * @return {@code true} if sub-entity properties should be included and the entity class has them
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, or if sub-entity inclusion is requested and the class is not a valid bean class
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected static boolean hasSubEntityToInclude(final Class<?> entityClass, final boolean includeSubEntityProperties) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        return includeSubEntityProperties && N.notEmpty(getSubEntityPropNames(entityClass));
    }

    /**
     * Checks whether the array represents a single inline query rather than a list of column names.
     * Returns {@code true} when the array has exactly one element and that element either starts with
     * the {@code SELECT} keyword (a FROM-less query such as {@code "SELECT 1"} is still a valid query),
     * is a balanced parenthesized query such as {@code "(SELECT 1)"} ({@code UNION (SELECT 1)} is
     * valid SQL), or contains both a {@code SELECT} and a {@code FROM} keyword (in that order).
     *
     * @param propOrColumnNames array of property or column names to check
     * @return {@code true} if the array contains a single inline query, {@code false} otherwise
     * @throws IllegalArgumentException if {@code propOrColumnNames} is {@code null}, or has exactly one element and that element is {@code null}
     */
    protected static boolean isInlineQuery(final String... propOrColumnNames) {
        N.checkArgNotNull(propOrColumnNames, cs.propOrColumnNames);
        N.checkArgument(propOrColumnNames.length != 1 || propOrColumnNames[0] != null, "The single element of 'propOrColumnNames' must not be null");

        return isInlineQuery(SqlParser.tokenizer(), propOrColumnNames);
    }

    /**
     * Tokenizer-aware implementation used by builders whose dialect supplies a custom tokenizer
     * configuration. Keeping the public-to-subclasses {@link #isInlineQuery(String...)} helper static
     * preserves its existing source and binary contract.
     */
    private static boolean isInlineQuery(final SqlParser.Tokenizer tokenizer, final String... propOrColumnNames) {
        if (propOrColumnNames.length == 1) {
            final String query = propOrColumnNames[0].trim();
            int index = tokenizer.indexOfToken(query, SK.SELECT, 0, false);

            if (index == 0) {
                return true;
            }

            if (index > 0) {
                // A FROM-less query wrapped in balanced parentheses is still a complete query
                // ("UNION (SELECT 1)" is valid SQL). This is an additional acceptance path only:
                // strings it rejects fall through to the SELECT-...-FROM ordering check below.
                if (isParenthesizedSelect(query, index)) {
                    return true;
                }

                index = tokenizer.indexOfToken(query, SK.FROM, index, false);

                return index >= 1;
            }
        }

        return false;
    }

    /**
     * Reports whether {@code query} is one or more balanced opening parentheses (plus whitespace)
     * followed by a {@code SELECT} query, e.g. {@code "(SELECT 1)"} or {@code "((SELECT 1))"}.
     * The balance scan is quote- and comment-aware, so an unbalanced operand like {@code "(SELECT 1"}
     * is rejected while a parenthesis inside a string literal does not affect the count. Once the
     * outermost parenthesis closes, only whitespace or comments may follow it.
     *
     * @param query the trimmed candidate operand
     * @param selectIndex the index of the first {@code SELECT} token in {@code query} (must be {@code > 0})
     * @return {@code true} if the text before {@code SELECT} is only opening parentheses and whitespace,
     *         and all parentheses in {@code query} balance out
     */
    private static boolean isParenthesizedSelect(final String query, final int selectIndex) {
        int leadingParens = 0;

        for (int i = 0; i < selectIndex; i++) {
            final char ch = query.charAt(i);

            if (ch == '(') {
                leadingParens++;
            } else if (!Character.isWhitespace(ch)) {
                return false;
            }
        }

        if (leadingParens == 0) {
            return false;
        }

        int depth = leadingParens;

        for (int i = selectIndex, len = query.length(); i < len; i++) {
            final int next = skipSqlQuotedOrComment(query, i);

            if (next != i) {
                i = next - 1;
                continue;
            }

            final char ch = query.charAt(i);

            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                if (--depth < 0) {
                    return false;
                }

                if (depth == 0) {
                    // The closing parenthesis must terminate the operand. Accept only whitespace or
                    // comments after it; otherwise fragments such as "(SELECT 1) + 2" are not complete
                    // parenthesized SELECT queries and must not be admitted as set-operation operands.
                    for (int j = i + 1; j < len; j++) {
                        final char trailingChar = query.charAt(j);

                        if (Character.isWhitespace(trailingChar)) {
                            continue;
                        }

                        final boolean lineComment = trailingChar == '-' && j < len - 1 && query.charAt(j + 1) == '-';
                        final boolean blockComment = trailingChar == '/' && j < len - 1 && query.charAt(j + 1) == '*';
                        final boolean hashComment = trailingChar == '#' && isAliasScannerHashCommentStart(query, j);

                        if ((!lineComment && !blockComment && !hashComment) || (blockComment && query.indexOf("*/", j + 2) < 0)) {
                            return false;
                        }

                        final int afterTrivia = skipSqlQuotedOrComment(query, j);

                        if (afterTrivia == j) {
                            return false;
                        }

                        j = afterTrivia - 1;
                    }

                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Normalizes a column name according to the specified naming policy.
     * SQL keywords registered in {@link #sqlKeyWords} (matched case-sensitively, so {@code SELECT} is kept while
     * {@code Select} is converted), null and truth-value literals in any case, and any name when the policy is
     * {@code NO_CHANGE} are returned unchanged.
     * Otherwise the name is converted with {@link QueryUtil#convertIdentifier(String, NamingPolicy)},
     * exactly as {@code SqlExpression.toSql} does, so the two rendering paths agree. Leading and
     * trailing underscore runs are preserved ({@code _firstName} renders as {@code _first_name} under
     * {@code SNAKE_CASE}); only the identifier between them is converted.
     *
     * @param word the column name to normalize
     * @param namingPolicy the naming policy to apply
     * @return the normalized column name
     */
    protected static String normalizeColumnName(final String word, final NamingPolicy namingPolicy) {
        if (namingPolicy == NamingPolicy.NO_CHANGE || sqlKeyWords.contains(word) || QueryUtil.isSqlLiteralKeyword(word)) {
            return word;
        }

        // CAMEL_CASE used to go through Beans.normalizePropName, whose Java-keyword map rewrote the
        // identifier "class" (any case) to "clazz" -- a bean-property convention that has no place in a
        // SQL column name and that SqlExpression.toSql never applied. The shared helper keeps both paths
        // equal and restores the leading/trailing underscores that NamingPolicy.convert strips.
        if (namingPolicy == NamingPolicy.CAMEL_CASE && isPlainCamelIdentifier(word)) {
            return word;
        }
        return QueryUtil.convertIdentifier(word, namingPolicy);
    }

    /**
     * Conservative identity check: lower camel ASCII words with isolated capitals already have
     * the requested spelling. Acronyms, separators, digit/capital boundaries, and Unicode still
     * use the shared converter; no global cache or retained identifier strings are needed.
     */
    private static boolean isPlainCamelIdentifier(final String word) {
        if (word == null || word.isEmpty() || word.charAt(0) < 'a' || word.charAt(0) > 'z') {
            return false;
        }
        for (int i = 1; i < word.length(); i++) {
            final char ch = word.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) {
                continue;
            }
            if (ch < 'A' || ch > 'Z' || word.charAt(i - 1) < 'a' || word.charAt(i - 1) > 'z' || i + 1 == word.length() || word.charAt(i + 1) < 'a'
                    || word.charAt(i + 1) > 'z') {
                return false;
            }
        }
        return true;
    }

    /**
     * Normalizes a column name using the property-to-column-name mapping, with support for table alias resolution.
     * Falls back to the static naming policy conversion if no mapping is found.
     * An existing qualifier in a mapped column takes precedence over the property path's table alias.
     *
     * @param propColumnNameMap the property-to-column-name mapping, or {@code null}
     * @param propName the property name to normalize; must not be {@code null}
     * @return the normalized column name, optionally prefixed with a table alias
     * @throws IllegalArgumentException if {@code propName} is {@code null}
     */
    protected String normalizeColumnName(final ImmutableMap<String, ColumnInfo> propColumnNameMap, final String propName) {
        N.checkArgNotNull(propName, cs.propName);

        ColumnInfo tp = propColumnNameMap == null ? null : propColumnNameMap.get(propName);

        if (tp != null) {
            if (propName.indexOf(SK._PERIOD) > 0) {
                checkSubEntityPathQualifier(
                        propColumnNameMap == _propColumnNameMap && _entityInfo != null ? _entityInfo : QueryUtil.beanInfoForColumnInfoMap(propColumnNameMap),
                        propName, tp.columnName());
            }

            if (tp.isUnqualified() && _tableAlias != null && !_tableAlias.isEmpty()) {
                return _tableAlias + "." + tp.columnName();
            }
            return tp.columnName();
        }

        if (_aliasPropColumnNameMap != null && !_aliasPropColumnNameMap.isEmpty()) {
            final int index = propName.indexOf('.');

            if (index > 0) {
                final String propTableAlias = propName.substring(0, index);
                final Map<String, ColumnInfo> newPropColumnNameMap = _aliasPropColumnNameMap.get(propTableAlias);

                if (newPropColumnNameMap != null) {
                    final String newPropName = propName.substring(index + 1);
                    tp = newPropColumnNameMap.get(newPropName);

                    if (tp != null) {
                        if (newPropName.indexOf(SK._PERIOD) > 0) {
                            checkSubEntityPathQualifier(QueryUtil.beanInfoForColumnInfoMap(newPropColumnNameMap), newPropName, tp.columnName());
                        }

                        return tp.isUnqualified() ? propTableAlias + "." + tp.columnName() : tp.columnName();
                    }

                    // Preserve the declared table alias's exact case when an unmapped column is normalized under that alias.
                    return propTableAlias + "." + normalizeColumnName(newPropName, _namingPolicy);
                }
            }
        }

        if (Strings.isNotEmpty(_tableAlias) && propName.length() > _tableAlias.length() + 1 && propName.charAt(_tableAlias.length()) == '.'
                && propName.startsWith(_tableAlias)) {
            return _tableAlias + "." + normalizeColumnName(propName.substring(_tableAlias.length() + 1), _namingPolicy);
        } else {
            return normalizeColumnName(propName, _namingPolicy);
        }
    }

    /**
     * Parses an entity (String, Map, or bean) for an INSERT operation and populates the builder's
     * property names or property-value map. Null values are skipped for bean entities, as are ID
     * properties still holding their type's default value (for a composite ID, only when every ID
     * component is still default).
     *
     * @param instance the query builder instance to populate; must not be {@code null}
     * @param entity the entity to parse (a column name String, a Map of properties, or a bean object)
     * @param excludedPropNames property names to exclude from the insert, or {@code null}
     * @throws IllegalArgumentException if {@code instance} is {@code null}; if {@code entity} is a Map that is empty, has a
     *                                  non-String/null/empty/blank key, or has no entries left after exclusions are applied;
     *                                  if a String entity is empty or blank; or if {@code entity} is {@code null} or is not an
     *                                  instance of an entity bean class, or is a bean whose every insertable property is
     *                                  {@code null}, excluded, or a still-default ID
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if reading an entity property invokes a getter that throws, or reflective property access fails
     */
    protected static void parseInsertEntity(final AbstractQueryBuilder<?> instance, final Object entity, final Set<String> excludedPropNames) {
        N.checkArgNotNull(instance, cs.instance);

        if (entity instanceof String) {
            checkSqlFragmentNotBlank((String) entity, "entity");
            instance._propOrColumnNames = Array.asList((String) entity);
            instance._props = null;
            instance._propsList = null;
        } else if (entity instanceof final Map<?, ?> props) {
            instance._props = insertMapValues(props, excludedPropNames);
            instance._propOrColumnNames = null;
            instance._propsList = null;
        } else {
            instance._props = insertBeanValues(entity, excludedPropNames);
            instance._propOrColumnNames = null;
            instance._propsList = null;
        }
    }

    /** Takes the same validated, independently mutable snapshot on both single-row map INSERT paths. */
    static Map<String, Object> insertMapValues(final Map<?, ?> entity, final Set<String> excludedPropNames) {
        final Map<String, Object> props = QueryUtil.copyDistinctKeys(entity, cs.entity);
        N.checkArgument(!props.isEmpty(), "entity map must not be empty");
        checkSqlFragmentKeysNotBlank(props, "entity map");

        if (N.notEmpty(excludedPropNames)) {
            // Retain the caller's membership semantics, including a sorted set's comparator.
            props.keySet().removeIf(excludedPropNames::contains);
        }

        N.checkArgument(!props.isEmpty(), "entity map must contain at least one non-excluded property");
        return props;
    }

    /**
     * Reads the insertable values of a bean for a single-row INSERT: the non-{@code null} values of the properties that
     * {@link QueryUtil#insertPropNames(Object, Set)} returns. The default-ID rule needs no check here: that method already
     * leaves every ID property out exactly when all of them hold their type's default value, and keeps all of them
     * (default-valued components of a composite ID included) otherwise. Shared by {@link #parseInsertEntity} and
     * {@code Dsl.insert(Object, Set)}, which snapshots the values before it allocates a builder.
     *
     * @param entity the bean whose values to read
     * @param excludedPropNames property names to exclude, or {@code null}
     * @return a new, mutable property-value map in property order
     * @throws IllegalArgumentException if {@code entity} is {@code null} or is not an instance of an entity bean class, or if
     *         no insertable value remains after its {@code null} values and default-valued ID properties are removed
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if reading an entity property invokes a getter that throws, or reflective property access fails
     */
    static Map<String, Object> insertBeanValues(final Object entity, final Set<String> excludedPropNames) {
        N.checkArgNotNull(entity, cs.entity);
        final BeanInfo beanInfo = ParserUtil.getBeanInfo(entity.getClass());
        final List<String> idNames = beanInfo.idPropNameList;
        final List<Object> readIds = idNames.isEmpty() ? List.of() : new ArrayList<>(idNames.size());
        final Collection<String> propNames = QueryUtil.insertPropNames(entity, excludedPropNames, readIds);
        final Map<String, Object> map = N.newLinkedHashMap(propNames.size());
        // The cached PropInfo per name, or null (exclusions): then each value is read by name.
        final PropInfo[] propInfos = QueryUtil.insertPropInfos(entity.getClass(), propNames);
        int propIndex = 0;

        for (final String propName : propNames) {
            // Reuse the value that selected this ID for insertion. A second call to a computed getter
            // could bind a different ID. Advance the metadata index even when the value was already read.
            final int idIndex = idNames.indexOf(propName);
            final Object propValue;

            if (idIndex >= 0 && idIndex < readIds.size()) {
                propValue = readIds.get(idIndex);
            } else {
                propValue = propInfos == null ? beanInfo.getPropValue(entity, propName) : propInfos[propIndex].getPropValue(entity);
            }

            propIndex++;

            if (propValue != null) {
                map.put(propName, propValue);
            }
        }

        N.checkArgument(!map.isEmpty(), "No insertable values remain after removing null/default bean properties");

        return map;
    }

    /**
     * Converts a collection of entities (Maps or beans) into a list of property-value maps for batch INSERT operations.
     * {@code null} elements are skipped. The element type is determined by the first non-null element:
     * <ul>
     *   <li>If it is a {@link Map}, every other non-null element must also be a {@code Map} with the
     *       exact same key set; each row is defensively copied and no property is removed.</li>
     *   <li>If it is a bean, every other non-null element must have the same runtime class;
     *       a property is removed from every row only when it is {@code null} across all entities. A
     *       default-valued ID column is removed only when every row has a completely default ID. An
     *       assigned read-only component also retains non-null writable components of a composite ID.</li>
     * </ul>
     *
     * @param propsList the collection of entities to convert
     * @return a list of property-value maps suitable for batch insert
     * @throws IllegalArgumentException if {@code propsList} is {@code null} or empty or every element is {@code null};
     *         if a map is empty, has a duplicate key or a non-string or {@code null}, empty, or blank key, or does not share the same key
     *         set as the other map rows; if elements have mixed types (some {@code Map}, some bean); if the first
     *         non-null element is neither a {@code Map} nor an instance of an entity bean class; if bean rows do not
     *         have the same runtime class; or if no bean column remains after all-null/default columns are removed
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     * @throws RuntimeException if reading an entity property invokes a getter that throws, or reflective property access fails
     */
    protected static List<Map<String, Object>> toInsertPropsList(final Collection<?> propsList) {
        N.checkArgNotEmpty(propsList, cs.propsList);
        // The protected helper continues to return independent mutable maps. The DSL already owns
        // a snapshot and can use compact, read-only rows until the statement has been rendered.
        final List<?> snapshot = new ArrayList<>(propsList);
        return toInsertPropsList(snapshot, N.firstNonNull(snapshot), false);
    }

    static List<Map<String, Object>> toInsertPropsList(final List<?> snapshot, final Optional<?> first, final boolean compact) {
        N.checkArgument(first.isPresent(), "All elements in propsList are null");
        if (first.get() instanceof Map) {
            return mapInsertRows(snapshot, compact);
        }

        final Class<?> entityClass = first.get().getClass();
        // Reject a heterogeneous snapshot before a getter on an earlier row can run.
        for (final Object entity : snapshot) {
            if (entity != null && entity.getClass() != entityClass) {
                throw new IllegalArgumentException("All non-null bean entities in propsList must have the same runtime class. Expected: "
                        + entityClass.getName() + ", current: " + entity.getClass().getName());
            }
        }

        final List<String> names = QueryUtil.insertPropNames(entityClass, null);
        final BeanInfo beanInfo = ParserUtil.getBeanInfo(entityClass);
        final PropInfo[] infos = QueryUtil.insertPropInfos(entityClass, names);
        final Map<String, Integer> columns = indexBatchColumns(names);
        final Map<String, Integer> columnView = Collections.unmodifiableMap(columns);
        final boolean[] idColumn = new boolean[names.size()];
        final boolean[] nonNull = new boolean[names.size()];
        boolean hasWritableId = false;
        for (final String id : beanInfo.idPropNameList) {
            final Integer index = columns.get(id);
            if (index != null) {
                idColumn[index] = true;
                hasWritableId = true;
            }
        }

        final List<Map<String, Object>> rows = new ArrayList<>(snapshot.size());
        boolean assignedId = false;
        for (final Object entity : snapshot) {
            if (entity == null) {
                continue;
            }

            final Object[] values = new Object[names.size()];
            for (int i = 0; i < values.length; i++) {
                final Object value = infos == null ? beanInfo.getPropValue(entity, names.get(i)) : infos[i].getPropValue(entity);
                values[i] = value;
                if (value != null) {
                    nonNull[i] = true;
                    if (!assignedId && idColumn[i] && !isDefaultIdPropValue(value)) {
                        assignedId = true;
                    }
                }
            }
            rows.add(new BatchRow(columnView, values));
        }

        // A read-only or non-column ID component can still make the composite key assigned.
        // Consult it only when needed, and never read an already snapshotted ID a second time.
        final boolean omitIds = !assignedId && hasWritableId && !hasAssignedNonInsertableId(snapshot, beanInfo, columns);
        columns.values().removeIf(i -> !nonNull[i] || omitIds && idColumn[i]);
        N.checkArgument(!columns.isEmpty(), "No insertable values remain after removing columns that are null/default in every batch row");
        if (!compact) {
            rows.replaceAll(row -> ((BatchRow) row).copy());
        }
        return rows;
    }

    private static boolean hasAssignedNonInsertableId(final List<?> snapshot, final BeanInfo beanInfo, final Map<String, Integer> columns) {
        for (final String id : beanInfo.idPropNameList) {
            if (!columns.containsKey(id)) {
                final PropInfo info = beanInfo.getPropInfo(id);
                if (info != null) {
                    for (final Object bean : snapshot) {
                        if (bean != null && !isDefaultIdPropValue(info.getPropValue(bean))) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static List<Map<String, Object>> mapInsertRows(final List<?> snapshot, final boolean compact) {
        final List<Map<String, Object>> rows = new ArrayList<>(snapshot.size());
        Map<String, Integer> columns = null;
        int[] lastSeen = null;

        for (final Object row : snapshot) {
            if (row == null) {
                continue;
            }
            N.checkArgument(row instanceof Map, "All elements in propsList must be Map when the first non-null element is Map");
            final Map<?, ?> map = (Map<?, ?>) row;
            if (columns == null) {
                final Map<String, Object> copy = QueryUtil.copyDistinctKeys(map, "Batch INSERT map", "All keys in batch INSERT maps must be String: ");
                for (final String name : copy.keySet()) {
                    checkSqlFragmentNotBlank(name, "Batch INSERT map key");
                }
                if (rows.isEmpty()) {
                    N.checkArgument(!copy.isEmpty(), "Map at first non-null position in propsList must not be empty");
                    // The shared index costs more than copying a single remaining map.
                    if (compact && snapshot.size() > 2) {
                        columns = Collections.unmodifiableMap(indexBatchColumns(copy.keySet()));
                        lastSeen = new int[columns.size()];
                    }
                } else if (!copy.keySet().equals(rows.getFirst().keySet())) {
                    throw differentBatchColumns(rows.getFirst().keySet(), "current: " + copy.keySet());
                }
                rows.add(copy);
                continue;
            }

            final Object[] values = new Object[columns.size()];
            int count = 0;
            for (final Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry == null) {
                    throw new IllegalArgumentException("Batch INSERT map contains a null entry");
                }
                final Object key = entry.getKey();
                if (!(key instanceof final String name)) {
                    throw new IllegalArgumentException("All keys in batch INSERT maps must be String: " + key);
                }
                final Integer index = columns.get(name);
                if (index == null) {
                    checkSqlFragmentNotBlank(name, "Batch INSERT map key");
                    // Reading the caller's keySet for a diagnostic can reopen a different live view.
                    throw differentBatchColumns(columns.keySet(), "unexpected key: " + name);
                }
                // A null value is an explicit binding. Track presence separately, reusing the
                // row number as a generation so even duplicate null-valued keys are rejected.
                if (lastSeen[index] == rows.size()) {
                    throw new IllegalArgumentException("Batch INSERT map contains a duplicate key: " + key);
                }
                lastSeen[index] = rows.size();
                values[index] = entry.getValue();
                count++;
            }
            if (count != columns.size()) {
                throw differentBatchColumns(columns.keySet(), "current key count: " + count);
            }
            rows.add(new BatchRow(columns, values));
        }
        return rows;
    }

    private static IllegalArgumentException differentBatchColumns(final Set<String> expected, final String difference) {
        return new IllegalArgumentException(
                "All non-null Maps in propsList must have the same key set for batch INSERT. Expected: " + expected + ", " + difference);
    }

    private static Map<String, Integer> indexBatchColumns(final Collection<String> names) {
        final Map<String, Integer> columns = LinkedHashMap.newLinkedHashMap(names.size());
        for (final String name : names) {
            columns.put(name, columns.size());
        }
        return columns;
    }

    // INSERT rendering needs just the first row's ordered keys and get(name) on every row.
    // Share one column index instead of retaining a map entry per cell, including omitted columns.
    private static final class BatchRow extends AbstractMap<String, Object> {
        private final Map<String, Integer> columns;
        private final Object[] values;

        BatchRow(final Map<String, Integer> columns, final Object[] values) {
            this.columns = columns;
            this.values = values;
        }

        @Override
        public int size() {
            return columns.size();
        }

        @Override
        public boolean containsKey(final Object key) {
            return columns.containsKey(key);
        }

        @Override
        public Object get(final Object key) {
            final Integer index = columns.get(key);
            return index == null ? null : values[index];
        }

        @Override
        public Set<String> keySet() {
            return columns.keySet();
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            return Collections.unmodifiableMap(copy()).entrySet();
        }

        private Map<String, Object> copy() {
            final Map<String, Object> result = LinkedHashMap.newLinkedHashMap(columns.size());
            columns.forEach((name, index) -> result.put(name, values[index]));
            return result;
        }
    }

    /**
     * Validates that the multi-select list is not empty and that each selection has
     * valid selected-property fragments, and a safe result alias ({@link Selection#builder(Class)} already rejects a
     * {@code null} entity class).
     *
     * @param multiSelects the list of selections to validate
     * @throws IllegalArgumentException if {@code multiSelects} is {@code null} or empty, contains a
     *         {@code null} selection, a {@code null}, empty, or blank included property name,
     *         an unsafe (blank, quoted, or comment-bearing) table alias, or an unsafe class alias
     */
    protected static void checkMultiSelects(final List<Selection> multiSelects) {
        N.checkArgNotEmpty(multiSelects, cs.multiSelects);

        for (final Selection selection : multiSelects) {
            N.checkArgNotNull(selection, "Selection can't be null in 'multiSelects'");

            if (N.notEmpty(selection.includedPropNames())) {
                checkSqlFragmentsNotBlank(selection.includedPropNames(), "selection.includedPropNames");
            }

            // Validate the complete declaration before extracting the identifier used to qualify each column.
            if (Strings.isNotEmpty(selection.tableAlias())) {
                validateTableAlias(selection.entityClass().getSimpleName(), selection.tableAlias());
            }

            if (Strings.isNotEmpty(selection.classAlias())) {
                Dsl.validateColumnAlias(selection.entityClass().getSimpleName(), selection.classAlias());
            }
        }
    }

    /**
     * Validates that a table alias is safe to prefix to rendered column names, applying exactly the checks
     * of {@code Dsl.validateColumnAlias(String, String)} (both delegate to the same {@code Dsl.validateAlias}
     * helper) but reporting the failure as a table alias: it must be non-blank (an alias of only Unicode space or ASCII
     * control characters counts as blank) and must not contain a quote character, a line break, or an SQL comment token.
     *
     * @param entityName the simple name of the entity the alias belongs to (used in the error message)
     * @param tableAlias the table alias to validate
     * @throws IllegalArgumentException if {@code tableAlias} is {@code null}, blank (including Unicode space and ASCII control
     *                                  characters), contains a quote character
     *                                  ({@code "}, {@code `}, or {@code '}), a line break, or an SQL comment
     *                                  token ({@code --}, {@code /*}, {@code *}{@code /}, or {@code #})
     */
    private static void validateTableAlias(final String entityName, final String tableAlias) {
        Dsl.validateAlias("Table alias", entityName, tableAlias);
    }

    /**
     * Returns the property-to-column-name mapping for the specified entity class and naming policy.
     *
     * @param entityClass the entity class
     * @param namingPolicy the naming policy
     * @return an immutable map from property and column lookup keys to column information
     * @throws IllegalArgumentException if {@code entityClass} is null or is neither a Map type nor a valid entity bean class
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected static ImmutableMap<String, ColumnInfo> propToColumnInfoMap(final Class<?> entityClass, final NamingPolicy namingPolicy) {
        return QueryUtil.propToColumnInfoMap(entityClass, namingPolicy);
    }

    /**
     * Builds the FROM clause string for a multi-select query, including table names, aliases,
     * and any sub-entity tables referenced by the resolved projection. Every selection contributes its own table,
     * even when all its properties are excluded. Any selection may reference a child through a registered
     * alias. A self-referencing sub-entity property adds no table. Each distinct table reference is listed once,
     * so selections that resolve to the same table and
     * alias, or a sub-entity table that is also selected directly, do not repeat it.
     *
     * @param multiSelects the list of selections defining the tables and their properties; neither the list nor its elements may be {@code null}
     *        (its elements are expected to have passed {@link #checkMultiSelects(List)})
     * @param namingPolicy the naming policy for table name conversion and resolving selected mapped columns
     * @return the constructed FROM clause string
     * @throws IllegalArgumentException if {@code multiSelects} is {@code null} or contains a {@code null} selection,
     *         or a selected entity or included sub-entity is not a valid bean class, or if two selected sub-entity
     *         properties of the same entity map to the same table reference, including across selections,
     *         if different tables have the same qualifier, or if a
     *         listed mapped table name is blank, consists only of comments or control or space characters, contains an unterminated
     *         block comment, or may end inside a line comment (for example {@code t -- note}, or {@code t // note}; SQL
     *         Server temporary-table names such as {@code #tmp} are accepted)
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    protected static String getFromClause(final List<Selection> multiSelects, final NamingPolicy namingPolicy) {
        return getFromClause(multiSelects, namingPolicy, null);
    }

    /**
     * Same as {@link #getFromClause(List, NamingPolicy)} (including its exceptions), reusing the sub-entity resolutions in
     * {@code memo} when it was built for {@code multiSelects} with the same naming policy.
     */
    static String getFromClause(final List<Selection> multiSelects, final NamingPolicy namingPolicy, final ListedSubEntityMemo memo) {
        N.checkArgNotNull(multiSelects, cs.multiSelects);

        for (final Selection selection : multiSelects) {
            N.checkArgNotNull(selection, cs.selection);
        }

        final boolean useMemo = memo != null && memo.namingPolicy == namingPolicy && memo.selections == multiSelects;
        final ListedSubEntityMemo resolved = useMemo ? memo : new ListedSubEntityMemo(multiSelects, namingPolicy);
        resolved.resolveSiblingReferences();

        // A repeated "table alias" reference is a "not unique table/alias" error in every database, and every
        // column of the repeated reference is already qualified with that same alias, so it is listed once.
        final TableReferences tableRefs = new TableReferences(multiSelects.size());

        for (int i = 0, size = multiSelects.size(); i < size; i++) {
            final Selection selection = multiSelects.get(i);
            addTableRef(tableRefs, selection.entityClass(), selection.tableAlias(), namingPolicy);

            addSubEntityTableRefs(selection.entityClass(), resolved.get(i), namingPolicy, tableRefs);
        }

        return String.join(SK.COMMA_SPACE, tableRefs.declarations);
    }

    /**
     * Reports whether {@link #getFromClause(List, NamingPolicy)} lists at least one sub-entity table for
     * {@code selection}, i.e. whether its resolved projection selects a sub-entity root or one of its
     * {@code root.prop} properties.
     *
     * @param selection a selection that has passed {@link #checkMultiSelects(List)}
     * @param namingPolicy the naming policy used by the SELECT renderer to resolve mapped columns
     * @return {@code true} if the generated FROM clause includes a sub-entity table for this selection
     * @throws IllegalArgumentException if the selected entity is not a valid bean class
     * @throws UnsupportedOperationException if inspected entity metadata configures a LocalDate or LocalTime property with date format {@code long}
     */
    static boolean listsSubEntityTable(final Selection selection, final NamingPolicy namingPolicy) {
        return !listedSubEntityProps(selection, namingPolicy, DEFAULT_SQL_DIALECT).isEmpty();
    }

    /**
     * Returns the sub-entity properties whose tables {@link #getFromClause(List, NamingPolicy)} lists for
     * {@code selection}, mapped to their sub-entity classes, in property order.
     */
    private static Map<String, Class<?>> listedSubEntityProps(final Selection selection, final NamingPolicy namingPolicy, final SqlDialect dialect) {
        if (N.isEmpty(selection.includedPropNames()) && !selection.includesSubEntityProperties()) {
            return Collections.emptyMap();
        }

        final Class<?> entityClass = selection.entityClass();
        final Collection<String> selectPropNames = selection.selectedPropNames();
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);
        // An explicitly selected sub-entity root is expanded by appendColumnName even when the parent's
        // column mapping excludes it from default projections, so its table must still be listed here. (A
        // self-referencing root is left out below and rejected by appendColumnName, which cannot qualify its columns.)
        final Collection<String> subEntityPropNames = N.notEmpty(selection.includedPropNames()) ? entityInfo.subEntityPropNameList
                : getSubEntityPropNames(entityClass);

        if (N.isEmpty(subEntityPropNames)) {
            return Collections.emptyMap();
        }

        // Selection owns its included-property snapshot; QueryUtil supplies the other internally owned projection.
        return listedSubEntityProps(entityClass, entityInfo, subEntityPropNames, selectPropNames, namingPolicy, selection.tableAlias(), true, dialect, true);
    }

    /**
     * Match the direct lookup in appendColumnName, including a path followed by a result alias.
     * For example, "[acct user].devices.name AS label" maps to device.name before expression
     * tokenization can treat the bracketed qualifier as opaque. Inside a function the normal
     * expression rules still apply. This method is called only for items containing a dot.
     */
    private static String directProjectionPath(final String item) {
        if (isPlainNameOrQualifiedName(item)) {
            return item;
        }

        final int dot = item.indexOf(SK._PERIOD);
        if (dot <= 0 || QueryUtil.aliasIdentifierEnd(item, 0) != dot) {
            return null;
        }

        int end = dot + 1;
        while (end < item.length() && (item.charAt(end) == SK._PERIOD || QueryUtil.isAliasIdentifierChar(item.charAt(end)))) {
            end++;
        }
        if (end == item.length()) {
            return item;
        }

        int as = end;
        while (as < item.length() && isWhitespaceOrSpaceChar(item.charAt(as))) {
            as++;
        }
        return as > end && QueryUtil.startsWithAs(item, as) && isAliasKeywordBoundary(item, as + 2) ? item.substring(0, end) : null;
    }

    /** Index the exact-case child root after resolving the selection's table alias. */
    private static void indexSelectedPath(final SelectedSubEntities roots, final String word, final Class<?> entityClass, final NamingPolicy namingPolicy,
            final String tableAlias) {
        final String path = selectedPath(word, entityClass, namingPolicy, tableAlias);
        // The column-info map also indexes literal SQL spellings. Only Java property paths
        // identify a hierarchy of sub-entities, and their depth is bounded by the mapping.
        if (!path.isEmpty() && QueryUtil.propToColumnNameMap(entityClass, namingPolicy).containsKey(path)) {
            roots.addColumn(path, 0);
        }
    }

    /**
     * Matches the lookup order in appendColumnName and normalizeColumnName. If "address" is both an alias
     * and a child, "address.id" can be a direct child mapping while "address.review.value" resolves through
     * the alias to a different child. Listing both roots would silently multiply the result rows.
     */
    private static String selectedPath(final String word, final Class<?> entityClass, final NamingPolicy namingPolicy, final String tableAlias) {
        final Map<String, ColumnInfo> columns = propToColumnInfoMap(entityClass, namingPolicy);
        if (columns.containsKey(word)) {
            return word;
        }

        // An unmapped qualified identifier can refer to a separate table in the caller's SQL.
        // Its prefix alone must not introduce an unrelated table into the generated FROM list.
        if (Strings.isEmpty(tableAlias) || word.length() <= tableAlias.length() || word.charAt(tableAlias.length()) != SK._PERIOD
                || !word.startsWith(tableAlias)) {
            return Strings.EMPTY;
        }

        final String path = word.substring(tableAlias.length() + 1);
        return columns.containsKey(path) ? path : Strings.EMPTY;
    }

    /**
     * Visit the identifiers the renderer converts. Plain tokenization would also see names inside dollar
     * quotes, function names and cast types, and miss columns inside array subscripts.
     */
    private static void visitExpressionColumns(final String item, final SqlDialect dialect, final Consumer<String> column, final Predicate<String> mappedPath,
            final boolean splitAlias) {
        final ProductTraits traits = ProductTraits.of(dialect.productInfo());
        final boolean mysql = traits.family == DialectFamily.MYSQL;
        final boolean postgres = traits.family == DialectFamily.LIMIT_STYLE && !traits.h2 && !traits.sqlite;
        final String source = mysql ? separateMySqlDashOperators(item) : item;
        final SqlParser.Tokenizer tokenizer = dialect.tokenizerConfig() == null ? SqlParser.tokenizer() : SqlParser.tokenizer(dialect.tokenizerConfig());
        final StringBuilder scratch = Objectory.createStringBuilder();
        try {
            QueryUtil.appendRawExpression(scratch, source, SqlParser.tokenizeExpression(source, tokenizer, postgres), tokenizer, mysql, word -> {
                if (word.indexOf(SK._PERIOD) > 0) {
                    column.accept(word);
                }
                return word;
            }, word -> word, mappedPath, !postgres, splitAlias);
        } finally {
            Objectory.recycle(scratch);
        }
    }

    /**
     * Checks mapping precedence only for a candidate sub-entity root. Reuse the cached map; ordinary scalar items and
     * dotted child selections do not need an extra lookup. A mapped column named like a child root must not add that
     * child's table to FROM, which would introduce an unused cross join. Check the original spelling as well because
     * appendColumnName resolves exact mappings before stripping SELECT padding.
     */
    private static boolean isMappedSelectItem(final Class<?> entityClass, final String original, final String stripped, final NamingPolicy namingPolicy) {
        final ImmutableMap<String, ColumnInfo> columnMap = propToColumnInfoMap(entityClass, namingPolicy);
        return columnMap.containsKey(stripped) || original.length() != stripped.length() && columnMap.containsKey(original);
    }

    /**
     * Database product family resolved once from {@link SqlDialect.ProductInfo}. Drives the
     * product-specific parts of SQL generation: the pagination syntax emitted by {@link #limit(int)},
     * {@link #limit(int, int)} and {@link #offset(int)}, the identifier quote used when the
     * dialect leaves {@code SqlDialect.identifierQuote()} unset, and (for {@code SQL_SERVER}) whether
     * {@code #name}/{@code ##name} is scanned as a temporary-table identifier rather than a hash comment. It also selects
     * the other lexical and literal rules of raw-fragment handling, such as MySQL's backslash escapes and {@code #}
     * comments, {@code [...]} identifiers (SQL Server, SQLite and {@code DEFAULT}), dollar-quoted strings ({@code LIMIT_STYLE}
     * other than SQLite, and {@code DEFAULT}), and the {@code 1}/{@code 0} of SQL Server and Oracle for an inlined
     * {@code Boolean}.
     */
    enum DialectFamily {
        /** Oracle Database: pagination via {@code OFFSET ... ROWS} / {@code FETCH ... ROWS ONLY}. */
        ORACLE,
        /** IBM DB2: pagination via {@code OFFSET ... ROWS} / {@code FETCH ... ROWS ONLY}. */
        DB2,
        /** Microsoft SQL Server: pagination via {@code OFFSET ... ROWS FETCH NEXT ... ROWS ONLY}. */
        SQL_SERVER,
        /** MySQL/MariaDB: {@code LIMIT}/{@code OFFSET} pagination; unset identifier quote defaults to backtick. */
        MYSQL,
        /** Other products known to use {@code LIMIT}/{@code OFFSET} pagination (PostgreSQL, SQLite, H2). */
        LIMIT_STYLE,
        /** No product info, or an unrecognized product: default {@code LIMIT}/{@code OFFSET} pagination. */
        DEFAULT
    }

    /**
     * Represents a SQL string and its associated parameters.
     * This record is used to encapsulate the generated SQL and the parameters required for execution.
     * The SQL and parameter-list structure are fixed once created. Parameter values are retained by
     * reference, so mutable value objects must not be changed while the pair is in use.
     * Equality compares the SQL and each ordered binding using its ordinary equality rules (including
     * reference equality for arrays). A JDBC {@link Timestamp} is only equal to another timestamp.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Build a query and get SQL with parameters
     * SP sqlPair = PSC.select("firstName", "lastName")
     *                 .from("users")
     *                 .where(Filters.equal("id", 123))
     *                 .build();
     *
     * // Access SQL and parameters
     * String sql = sqlPair.query();
     * // "SELECT first_name AS \"firstName\", last_name AS \"lastName\" FROM users WHERE id = ?"
     *
     * List<Object> params = sqlPair.parameters();
     * // [123]
     * }</pre>
     *
     * @param query the generated SQL query string
     * @param parameters the supplied bind values in SQL order. Template placeholders without values have no entry.
     *                   The list is copied and its elements are retained by reference.
     */
    public record SP(String query, ImmutableList<Object> parameters) {

        /**
         * Creates an immutable SQL/parameter pair. The parameter list is copied even when the supplied
         * {@link ImmutableList} wraps another collection, so later changes to that backing collection cannot
         * alter this value.
         *
         * @param query the generated statement or SQL fragment
         * @param parameters supplied bind values in SQL order
         * @throws IllegalArgumentException if {@code query} or {@code parameters} is {@code null}
         */
        public SP {
            N.checkArgNotNull(query, cs.query);
            N.checkArgNotNull(parameters, cs.parameters);
            // copyOf reuses only owned backing storage. A public wrap(mutableList) input is still
            // defensively copied, while build() can pass its already-owned parameter snapshot through.
            parameters = ImmutableList.copyOf(parameters);
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof final SP other) || !query.equals(other.query) || parameters.size() != other.parameters.size()) {
                return false;
            }
            if (parameters == other.parameters) {
                return true;
            }

            // Date.equals accepts a Timestamp with the same millisecond, but the reverse comparison
            // fails. Match condition equality without changing how other JDBC values are compared.
            final Iterator<Object> right = other.parameters.iterator();
            for (final Object value : parameters) {
                final Object otherValue = right.next();
                if ((value instanceof Timestamp) != (otherValue instanceof Timestamp) || !Objects.equals(value, otherValue)) {
                    return false;
                }
            }
            return true;
        }
    }
}
