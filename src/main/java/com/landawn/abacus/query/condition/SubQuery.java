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

package com.landawn.abacus.query.condition;

import static com.landawn.abacus.util.SK.COMMA_SPACE;
import static com.landawn.abacus.util.SK._SPACE;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.QueryUtil.ColumnInfo;
import com.landawn.abacus.query.SqlBuilder;
import com.landawn.abacus.query.SqlParser;
import com.landawn.abacus.util.ClassUtil;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.IntList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Objectory;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Represents a complete or structured SELECT used within SQL conditions.
 *
 * <p>This class supports three types of subqueries:</p>
 * <ul>
 *   <li><b>Raw subqueries</b> - complete text accepted without SQL syntax validation, optionally
 *       carrying an immutable positional-binding list</li>
 *   <li><b>Structured subqueries</b> - generated from entity names/classes, property names, and conditions</li>
 *   <li><b>Builder-backed snapshots</b> - complete, validated SELECT statements captured through
 *       {@link SqlBuilder#toSubQuery()}, retaining parameters and placeholder metadata for safe
 *       composition into another builder</li>
 * </ul>
 *
 * <p>Subqueries can be used in various contexts:</p>
 * <ul>
 *   <li>Scalar values in comparisons, BETWEEN bounds, and individual IN/NOT IN list values or tuple elements</li>
 *   <li>IN/NOT IN conditions for set membership tests (see {@link InSubQuery}, {@link NotInSubQuery})</li>
 *   <li>EXISTS/NOT EXISTS for existence checks (see {@link Exists}, {@link NotExists})</li>
 *   <li>ANY/ALL/SOME for quantified comparisons (see {@link Any}, {@link All}, {@link Some})</li>
 * </ul>
 *
 * <p>A scalar subquery must select one column. Scalar operand constructors reject a structured
 * subquery whose known, non-wildcard projection has a different width. Raw SQL, builder-backed
 * snapshots, and wildcard projections do not expose a known column count for this validation, so
 * their projection width is left to the database. This check does not determine how many rows a
 * subquery returns.</p>
 *
 * <p>A structured projection such as {@code firstName AS givenName, lastName AS familyName}
 * is stored as separate select items. Both direct rendering and query builders then apply column
 * mappings to each expression independently and preserve its explicit alias. Commas inside
 * function calls, quoted text, brackets and comments stay inside their item. For text whose
 * boundaries can depend on dialect (dollar quotes, escaped quotes or nested block comments),
 * supply one item per list entry to make the intended boundaries explicit.</p>
 *
 * <p>A structured subquery treats a blank expression filter as absent. A nonblank expression
 * containing only SQL comments is rejected, because rendering it would leave a WHERE clause
 * without a predicate. When the text already begins with a clause keyword, a builder preserves
 * that clause in a nested query. It must form a single read query with the projection and table
 * with balanced parentheses and no parameter markers. This check respects H2 slash comments and
 * MySQL hash comments and subtraction, so {@code WHERE a = b--1 AND id = ?} needs a typed predicate
 * on MySQL. For set-operation operands, use typed clauses or
 * {@link Criteria} so the builder can verify that pagination or ordering belongs to the correct query.</p>
 *
 * <p>Use {@link Filters#in(Collection, SubQuery)} or {@link Filters#notIn(Collection, SubQuery)} to
 * compare multiple properties with a matching multi-column projection. These tuple membership APIs
 * require one selected column per compared property. When only row existence matters, use
 * {@link Exists} or {@link NotExists}; their subqueries may select multiple columns.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Raw SQL subquery
 * SubQuery subQuery1 = Filters.subQuery("SELECT id FROM users WHERE status = 'active'");
 *
 * // Structured subquery with entity name
 * Condition activeCondition = Filters.equal("status", "active");
 * SubQuery subQuery2 = Filters.subQuery("users", Arrays.asList("id"), activeCondition);
 * // SQL: SELECT id FROM users WHERE status = 'active'
 *
 * // Structured subquery with entity class
 * SubQuery subQuery3 = Filters.subQuery(User.class, Arrays.asList("id", "name"),
 *                                   Filters.greaterThan("age", 18));
 * // SQL: SELECT id, name FROM <User-table-name> WHERE age > 18
 * // (the FROM target is resolved from the entity class via QueryUtil — for a class without
 * //  table-mapping annotations it falls back to the class's simple name; column-name mapping
 * //  for the selected properties is also applied when available)
 *
 * // Builder-backed snapshot with retained parameters
 * SubQuery subQuery4 = PSC.select("userId")
 *    .from("orders")
 *    .where(Filters.greaterThan("total", 100))
 *    .toSubQuery();
 * // SQL: SELECT user_id AS "userId" FROM orders WHERE total > ?
 * // parameters: [100]
 *
 * // Use in IN condition
 * InSubQuery inCondition = Filters.in("userId", subQuery1);
 * // SQL: userId IN (SELECT id FROM users WHERE status = 'active')
 * }</pre>
 *
 * @see InSubQuery
 * @see NotInSubQuery
 * @see Exists
 * @see NotExists
 * @see Any
 * @see All
 * @see Some
 */
public class SubQuery extends AbstractCondition {

    // For Kryo
    /** The entity/table name of a structured subquery, or the optional name associated with raw SQL;
     *  empty for unnamed raw SQL and builder-backed snapshots. */
    final String entityName;

    // For Kryo
    /** The entity class of a class-based structured subquery; {@code null} otherwise. */
    final Class<?> entityClass;

    private final List<String> propNames;

    // For Kryo
    /** The complete query text of a raw SQL or builder-backed subquery; {@code null} for structured subqueries. */
    final String sql;

    /** Owned bindings for raw SQL and builder-backed snapshots. Structured subqueries obtain them from their condition. */
    private final List<Object> rawParameters;

    // Keep the immutable wrapper out of the serialized form. Collection serializers need to
    // populate the owned list before it can be exposed through an immutable view.
    private transient ImmutableList<Object> cachedRawParametersView;

    /** {@code true} when {@link #rawParameters} holds an array/{@code Date}/{@code Calendar} binding, so
     *  {@link #parameters()} must hand out fresh defensive copies on every call. Evaluated once at construction. */
    private final boolean rebuildParametersPerCall;

    /** The trailing condition or clause for a structured subquery; a predicate is normalized to a
     *  {@link Where}. {@code null} for raw SQL, builder-backed snapshots, or structured subqueries without clauses. */
    private final Condition condition;

    /** Lazily memoized unmodifiable view of {@link #propNames} (performance only). */
    private transient ImmutableList<String> cachedPropNamesView;

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized SubQuery instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    protected SubQuery() {
        entityName = null;
        entityClass = null;
        propNames = null;
        condition = null;
        sql = null;
        rawParameters = Collections.emptyList();
        rebuildParametersPerCall = false;
    }

    /**
     * Creates a subquery with raw SQL.
     * This provides maximum flexibility for complex subqueries that cannot be easily
     * expressed using the structured approach.
     *
     * <p>Use this constructor when:</p>
     * <ul>
     *   <li>The subquery uses database-specific features</li>
     *   <li>Complex joins or aggregations are needed</li>
     *   <li>Performance-tuned SQL is required</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Simple subquery
     * SubQuery subQuery = Filters.subQuery("SELECT MAX(salary) FROM employees");
     *
     * // Complex subquery with joins
     * SubQuery complexQuery = Filters.subQuery(
     *     "SELECT u.id FROM users u " +
     *     "INNER JOIN orders o ON u.id = o.user_id " +
     *     "WHERE o.total > 1000 " +
     *     "GROUP BY u.id HAVING COUNT(o.id) > 5"
     * );
     * }</pre>
     *
     * <p><b>&#9888;&#65039;</b> The entire argument is treated as complete raw query-expression text and is not
     * syntax-validated as a SELECT statement; it is scanned to validate placeholders. It is not an
     * entity/table name (contrast with
     * {@link #SubQuery(String, java.util.Collection, Condition)},
     * whose first argument is an entity name). {@code new SubQuery("orders")} would use the text
     * {@code orders} as the whole subquery. Prefer the
     * {@link com.landawn.abacus.query.Filters#subQuery(String) Filters.subQuery} factories,
     * whose overloads make the distinction explicit.</p>
     *
     * <p>This overload is only for SQL without parameter placeholders. Use
     * {@link #SubQuery(String, Collection)} when the text contains JDBC {@code ?} placeholders.</p>
     *
     * @param sql complete raw query-expression text (must not be {@code null}, empty, blank, comment-only, or contain a parameter placeholder)
     * @throws IllegalArgumentException if {@code sql} is {@code null}, empty, blank (including text of non-ASCII spaces or control
     *         characters only), or consists only of SQL comments; contains malformed placeholder text
     *         such as an unclosed {@code #{...}} marker; contains a named ({@code :name}) or MyBatis {@code #{...}} placeholder
     *         (in text that does not start with a recognized query keyword, any such marker outside quoted text and comments);
     *         contains a positional placeholder without a corresponding binding (including a {@code ?} outside quoted text and
     *         comments, or one that a query embedding the text would read as a placeholder, in text that does not start with a
     *         recognized query keyword); contains a {@code ?} whose visibility depends on whether block comments nest (a
     *         {@code /*} inside a bracketed identifier such as {@code [a/*b]} counts as a comment opener for this check);
     *         contains a {@code ?} on a line after a {@code #} that {@link ParsedSql} cannot classify as a MySQL comment or a
     *         PostgreSQL XOR operator; or contains an unterminated block comment or a MyBatis {@code #{...}} marker whose body
     *         holds a quote, comment or escape character (even inside a comment, where MyBatis still replaces it)
     */
    public SubQuery(final String sql) {
        this(Strings.EMPTY, sql, Collections.emptyList(), true);
    }

    /**
     * Creates a raw subquery with positional JDBC bindings. The SQL text is preserved except for
     * explicit SQL operands, which are substituted as described below. Bindings are copied in
     * placeholder order, so later changes to the supplied collection have no effect. Arrays are
     * deep-copied and {@code Date}/{@code Calendar} values cloned at construction. Other ordinary
     * bindings are kept by reference. {@link #parameters()} exposes defensive copies of arrays,
     * dates and calendars. {@link #equals(Object)} and {@link #hashCode()} compare arrays by content
     * at every depth and other bindings using their own equality and hash codes. Keep values held by
     * reference stable throughout the subquery's lifetime, particularly in a {@code HashSet}. Markers inside
     * quoted text and comments, and PostgreSQL JSON {@code ?} operators, are not counted as placeholders.
     * Quoted text includes PostgreSQL dollar-quoted strings and Oracle alternative literals. For example,
     * {@code SELECT $$ = ? $$, ?} and {@code SELECT q'[isn't this ?]', ? FROM dual} each require one binding for the final marker.
     *
     * <p>Named ({@code :name}) and MyBatis ({@code #{name}}) markers are deliberately rejected because
     * a raw fragment has no generated-name metadata for collision-safe composition. Use a builder-backed
     * subquery when named-placeholder policies are required.</p>
     *
     * <p>A binding that is itself SQL is written into the text at construction instead of being bound, so the
     * subquery renders the same SQL under every builder policy (as a {@link SqlExpression} value of a structured
     * condition is rendered as SQL rather than bound, except that no naming policy is applied and comments are kept):
     * a {@link SqlExpression} replaces its {@code ?} verbatim, and a raw
     * {@code SubQuery} replaces it as {@code (sql)} with its own bindings taking its place in the binding list.
     * {@link #rawSql()} and {@link #parameters()} report the result. Inlining must leave each
     * remaining placeholder at its expected position, including placeholders in nested subqueries.</p>
     * <pre>{@code
     * SubQuery sq = new SubQuery("SELECT id FROM orders WHERE created < ? AND total > ?",
     *     Arrays.asList(SqlExpression.of("CURRENT_DATE"), 100));
     * // rawSql():     SELECT id FROM orders WHERE created < CURRENT_DATE AND total > ?
     * // parameters(): [100]
     * }</pre>
     *
     * @param sql complete raw query-expression text (must not be {@code null}, empty, blank, or comment-only)
     * @param parameters positional binding values in placeholder encounter order (must not be {@code null});
     *                   individual binding values may be {@code null}; array/{@code Date}/{@code Calendar}
     *                   bindings are snapshotted, all others kept by reference; {@link SqlExpression} and raw
     *                   {@code SubQuery} bindings are inlined as described above
     * @throws IllegalArgumentException if {@code sql} is {@code null}, empty, blank (including text of non-ASCII spaces or control
     *         characters only), or consists only of SQL comments; {@code parameters}
     *         is {@code null}; the SQL contains malformed placeholder text such as an unclosed {@code #{...}} marker;
     *         the SQL contains a named ({@code :name}) or MyBatis {@code #{...}} placeholder (in text that does not start with
     *         a recognized query keyword, any such marker outside quoted text and comments); the number of positional
     *         placeholders differs from the number of bindings; a {@code ?} sits on a line after a {@code #} that
     *         {@link ParsedSql} cannot classify as a MySQL comment or a PostgreSQL XOR operator; a {@code ?} is commented
     *         out under only one of the flat and
     *         nesting readings of block comments (a {@code /*} inside a bracketed identifier such as {@code [a/*b]} counts as
     *         a comment opener for this check); the SQL is not a statement {@link ParsedSql} recognizes (a
     *         query such as {@code SELECT}, {@code WITH}, {@code VALUES} or {@code TABLE}, or a DML statement) but contains
     *         a {@code ?} outside quoted text and comments, or one that a query embedding the text would read as a
     *         placeholder (as after the bracketed identifier in {@code COALESCE([O'Brien], ?)}); an object-array binding
     *         contains a cycle; a binding is
     *         a {@link NamedProperty} (use an explicit {@link SqlExpression} for a column reference) or a
     *         {@link SqlExpression} that is blank, comment-only, starts with a clause or join connector, contains an unterminated block comment
     *         or contains parameter markers of its own (such as
     *         {@link Filters#QME}); a binding is any other {@link Condition} (a predicate, or a structured or
     *         builder-backed subquery), whose SQL would depend on the enclosing builder's policy; inlining changes
     *         which question marks are placeholders; or the SQL, after
     *         inlining the {@link SqlExpression} bindings, contains an unterminated block comment or a MyBatis {@code #{...}}
     *         marker whose body holds a quote, comment or escape character (even inside a comment, where MyBatis still
     *         replaces it)
     */
    public SubQuery(final String sql, final Collection<?> parameters) {
        this(Strings.EMPTY, sql, parameters, true);
    }

    /**
     * Creates a subquery with an entity name and raw SQL.
     * The entity name is for reference only when using raw SQL and doesn't affect the rendered SQL.
     *
     * <p>This constructor allows associating a logical entity name with a raw SQL subquery,
     * which can be useful for documentation or framework integration purposes.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = new SubQuery("orders",
     *     "SELECT order_id FROM orders WHERE total > 1000");
     * // SQL: SELECT order_id FROM orders WHERE total > 1000
     * }</pre>
     *
     * @param entityName the entity/table name; may be {@code null} or empty, in which case it is
     *            stored as the empty string
     * @param sql complete raw query-expression text (must not be {@code null}, empty, blank, or comment-only)
     * @throws IllegalArgumentException if {@code sql} is {@code null}, empty, blank (including text of non-ASCII spaces or control
     *         characters only), or consists only of SQL comments; contains malformed placeholder text
     *         such as an unclosed {@code #{...}} marker; contains a named ({@code :name}) or MyBatis {@code #{...}} placeholder
     *         (in text that does not start with a recognized query keyword, any such marker outside quoted text and comments);
     *         contains a positional placeholder without a corresponding binding (including a {@code ?} outside quoted text and
     *         comments, or one that a query embedding the text would read as a placeholder, in text that does not start with a
     *         recognized query keyword); contains a {@code ?} whose visibility depends on whether block comments nest (a
     *         {@code /*} inside a bracketed identifier such as {@code [a/*b]} counts as a comment opener for this check);
     *         contains a {@code ?} on a line after a {@code #} that {@link ParsedSql} cannot classify as a MySQL comment or a
     *         PostgreSQL XOR operator; or contains an unterminated block comment or a MyBatis {@code #{...}} marker whose body
     *         holds a quote, comment or escape character (even inside a comment, where MyBatis still replaces it)
     * @deprecated the entity name is unused when rendering raw query-expression text; it is only exposed by
     *             {@link #entityName()} and participates in {@link #equals(Object)}/{@link #hashCode()}. Use
     *             {@link #SubQuery(String)} for raw text, or
     *             {@link #SubQuery(String, java.util.Collection, Condition)} when an
     *             entity-name-based structured subquery is actually wanted.
     */
    @Deprecated
    public SubQuery(final String entityName, final String sql) {
        this(entityName, sql, Collections.emptyList(), true);
    }

    /**
     * Constructor for builder-backed subclasses whose builders have already validated SQL and own
     * placeholder-policy metadata that cannot be reconstructed from raw text alone.
     *
     * @param sql complete builder-rendered query text
     * @param builderBackedSnapshot must be {@code true}; distinguishes this trusted path from public raw SQL construction
     * @throws IllegalArgumentException if {@code sql} is {@code null}, empty, or blank, or if
     *         {@code builderBackedSnapshot} is {@code false}
     */
    protected SubQuery(final String sql, final boolean builderBackedSnapshot) {
        this(sql, builderBackedSnapshot, Collections.emptyList());
    }

    /**
     * Captures SQL and bindings together for a builder-backed subclass. The builder already validated the
     * placeholder syntax under its dialect. Mutable bindings receive the same defensive copies as raw SQL.
     *
     * @param sql complete builder-rendered query text
     * @param builderBackedSnapshot must be {@code true} to select this trusted path
     * @param parameters bindings in encounter order, or {@code null} for none
     * @throws IllegalArgumentException if {@code sql} is null or blank, {@code builderBackedSnapshot} is false,
     *         or a binding contains an object-array cycle
     */
    protected SubQuery(final String sql, final boolean builderBackedSnapshot, final Collection<?> parameters) {
        this(Strings.EMPTY, sql, requireBuilderBackedSnapshot(builderBackedSnapshot, parameters), false);
    }

    private static Collection<?> requireBuilderBackedSnapshot(final boolean builderBackedSnapshot, final Collection<?> parameters) {
        if (!builderBackedSnapshot) {
            throw new IllegalArgumentException("builderBackedSnapshot must be true");
        }

        return parameters == null ? Collections.emptyList() : parameters;
    }

    /**
     * Creates a validated raw-SQL snapshot.
     *
     * @param entityName the optional entity name retained for compatibility
     * @param sql the raw SQL text
     * @param parameters the positional bindings
     * @param validateBindings whether placeholders must match the bindings
     * @throws IllegalArgumentException if {@code sql} is null, empty, or blank (control and space characters only);
     *         {@code parameters} is null; binding validation is enabled and the SQL consists only of SQL comments, or has
     *         malformed, named, or mismatched placeholders, or a
     *         {@link Condition} binding cannot be inlined (see {@link #inlineConditionBindings(String, List, List)}), or the
     *         (inlined) text contains an unterminated block comment or an ambiguous MyBatis {@code #{...}} marker; or a binding
     *         is a cyclic object array
     */
    private SubQuery(final String entityName, final String sql, final Collection<?> parameters, final boolean validateBindings) {
        super(Operator.EMPTY);
        if (isBlankOrControlOrSpace(sql)) {
            throw new IllegalArgumentException("SQL statement must not be null, empty, or blank");
        }

        List<Object> bindings = copyRawParameters(parameters);
        String rawText = sql;

        if (validateBindings) {
            // Comment-only text renders an empty subquery such as "a = (-- c\n)".
            if (isEmptyLiteral(sql)) {
                throw new IllegalArgumentException("Raw subquery text must not consist only of SQL comments: " + sql);
            }

            validateRawBindings(sql, bindings);

            if (requiresInlining(bindings)) {
                final List<Object> valueBindings = new ArrayList<>(bindings.size());
                rawText = inlineConditionBindings(sql, bindings, valueBindings);
                bindings = valueBindings;
            }

            // Embedded in IN/EXISTS/= the text is emitted as written, so an unclosed "/*" would comment out the closing
            // parenthesis and every later clause of the outer statement (as append(String) and the FROM/JOIN text guard).
            if (QueryUtil.hasUnterminatedBlockComment(rawText)) {
                throw new IllegalArgumentException("Raw subquery text must not contain " + unterminatedBlockCommentDefect(rawText) + ": " + rawText);
            }
        }

        // Both paths own the binding list. Snapshot mutable values in place before storing it,
        // avoiding a second list and a separate pass to decide whether reads need defensive copies.
        boolean hasMutableBinding = false;
        for (int i = 0, size = bindings.size(); i < size; i++) {
            final Object value = bindings.get(i);
            if (isSnapshotMutableValue(value)) {
                bindings.set(i, snapshotOperand(value));
                hasMutableBinding = true;
            }
        }

        this.entityName = entityName == null ? Strings.EMPTY : entityName;
        entityClass = null;
        propNames = null;
        condition = null;
        this.sql = rawText;
        rawParameters = bindings.isEmpty() ? Collections.emptyList() : bindings;
        rebuildParametersPerCall = hasMutableBinding;
    }

    /**
     * Creates a structured subquery for an entity name with a property or projection list.
     *
     * <p><b>Usage Example</b></p>
     * <pre>{@code
     * SubQuery paid = new SubQuery("orders", "customerId", Filters.eq("status", "PAID"));
     * paid.toSql(NamingPolicy.SNAKE_CASE);   // SELECT customer_id FROM orders WHERE status = 'PAID'
     * }</pre>
     *
     * @param entityName the entity/table name, optionally qualified or aliased, e.g. {@code sales.orders o}.
     *            Must contain a SQL token. Direct rendering applies the naming policy to unquoted names,
     *            including the table alias and its references.
     * @param propName the projection, with a nonblank SQL expression for every top-level item
     * @param condition an optional trailing condition, clause, or {@link Criteria}. A predicate is wrapped in
     *             {@link Where}; {@code null}, a blank expression, or an empty {@code Criteria} adds no
     *             clause. An empty {@link Junction} is preserved as its true/false Boolean identity.
     * @throws IllegalArgumentException if the entity name or a projection item is {@code null}, empty, blank,
     *         or comment-only, or contains an unterminated block comment,
     *         if {@code condition} uses an {@link Operator#ON ON}/{@link Operator#USING USING} operator, is not a
     *         complete predicate (for example a standalone {@link SubQuery} or quantified operand), or is a
     *         {@link Criteria} that carries a SELECT modifier (e.g. {@code DISTINCT}), or if a raw clause
     *         expression consists only of comments or contains an unterminated block comment
     */
    public SubQuery(final String entityName, final String propName, final Condition condition) {
        this(entityName, Collections.singletonList(propName), condition);
    }

    /**
     * Creates a structured subquery with entity name, selected properties, and condition.
     * This approach provides automatic SQL generation and name mapping.
     *
     * <p>The generated SQL follows the pattern {@code SELECT [properties] FROM [entity] [condition-or-clauses]}.
     * An ordinary predicate is automatically wrapped in {@link Where}; a {@link Criteria} or SQL clause is
     * retained so it can contribute its own ordered clauses.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Select specific columns with conditions
     * List<String> props = Arrays.asList("id", "email");
     * Condition condition = Filters.and(
     *     Filters.equal("active", true),
     *     Filters.greaterThan("created", "2024-01-01")
     * );
     * SubQuery subQuery = Filters.subQuery("users", props, condition);
     * // SQL: SELECT id, email FROM users WHERE ((active = true) AND (created > '2024-01-01'))
     * }</pre>
     *
     * @param entityName the entity/table name, optionally qualified or aliased, e.g. {@code sales.orders o}.
     *            Must contain a SQL token. Direct rendering applies the naming policy to unquoted names,
     *            including the table alias and its references.
     * @param propNames nonempty collection of property names or expressions. Unambiguous top-level
     *            projection lists are split into items. Each item can have its own alias, as in
     *            {@code firstName AS givenName, lastName AS familyName}. {@link #toSql(NamingPolicy)}
     *            applies name conversion to the expressions and preserves the aliases.
     * @param condition an optional trailing condition, clause, or {@link Criteria}. A predicate is wrapped in
     *             {@link Where}; {@code null}, a blank expression, or an empty {@code Criteria} adds no
     *             clause. An empty {@link Junction} is preserved as its true/false Boolean identity.
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, if the entity name or a
     *             projection item is {@code null}, empty, blank, or comment-only, or contains an unterminated
     *             block comment, if {@code condition} uses an {@link Operator#ON ON}/{@link Operator#USING USING}
     *             operator, is not a complete predicate
     *             (for example a standalone {@link SubQuery} or quantified operand), or is a {@link Criteria} that
     *             carries a SELECT modifier (e.g. {@code DISTINCT}), or if a raw clause
     *             expression consists only of comments or contains an unterminated block comment
     */
    public SubQuery(final String entityName, final Collection<String> propNames, final Condition condition) {
        super(Operator.EMPTY);

        checkStructuredName(entityName, "Entity name");

        final List<String> validatedPropNames = copyAndValidatePropNames(propNames);
        final Condition validatedCondition = normalizeCondition(condition);

        this.entityName = entityName;
        this.entityClass = null;
        this.propNames = validatedPropNames;
        this.condition = validatedCondition;

        sql = null;
        rawParameters = Collections.emptyList();
        rebuildParametersPerCall = false;
    }

    /**
     * Creates a structured subquery for an entity class with a property or projection list.
     *
     * <p><b>Usage Example</b></p>
     * <pre>{@code
     * SubQuery active = new SubQuery(Account.class, "id", Filters.eq("active", true));
     * active.parameters();   // [true]
     * }</pre>
     *
     * @param entityClass the entity class (must not be {@code null})
     * @param propName the projection, with a nonblank SQL expression for every top-level item
     * @param condition an optional trailing condition, clause, or {@link Criteria}. A predicate is wrapped in
     *             {@link Where}; {@code null}, a blank expression, or an empty {@code Criteria} adds no
     *             clause. An empty {@link Junction} is preserved as its true/false Boolean identity.
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, if a projection item is
     *         {@code null}, empty, blank, or comment-only, or contains an unterminated block comment, if {@code condition} uses an
     *         {@link Operator#ON ON}/{@link Operator#USING USING} operator, is not a complete predicate
     *         (for example a standalone {@link SubQuery} or quantified operand), or is a {@link Criteria} that
     *         carries a SELECT modifier (e.g. {@code DISTINCT}), or if a raw clause
     *         expression consists only of comments or contains an unterminated block comment
     */
    public SubQuery(final Class<?> entityClass, final String propName, final Condition condition) {
        this(entityClass, Collections.singletonList(propName), condition);
    }

    /**
     * Creates a structured subquery with entity class, selected properties, and condition.
     * The entity name is derived from the class's simple name.
     *
     * <p>Using an entity class enables automatic table and column-name mapping. Property names remain
     * strings and are not verified against the class by this constructor.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Class-based subquery construction
     * SubQuery subQuery = Filters.subQuery(Product.class,
     *     Arrays.asList("id", "categoryId"),
     *     Filters.like("name", "%electronics%")
     * );
     * // SQL: SELECT id, categoryId FROM <Product-table-name> WHERE name LIKE '%electronics%'
     * // (the FROM target is resolved from the entity class via QueryUtil — for a class without
     * //  table-mapping annotations it falls back to the class's simple name "Product"; column-name
     * //  mapping for the selected properties is also applied when available)
     *
     * // With complex conditions
     * SubQuery activeProducts = Filters.subQuery(Product.class,
     *     Arrays.asList("id", "name", "price"),
     *     Filters.and(
     *         Filters.equal("active", true),
     *         Filters.between("price", 10, 100)
     *     )
     * );
     * }</pre>
     *
     * @param entityClass the entity class (must not be {@code null})
     * @param propNames nonempty collection of property names or expressions. Unambiguous top-level
     *            projection lists are split into items. Each item can have its own alias, as in
     *            {@code firstName AS givenName, lastName AS familyName}. {@link #toSql(NamingPolicy)}
     *            applies name conversion to the expressions and preserves the aliases.
     * @param condition an optional trailing condition, clause, or {@link Criteria}. A predicate is wrapped in
     *             {@link Where}; {@code null}, a blank expression, or an empty {@code Criteria} adds no
     *             clause. An empty {@link Junction} is preserved as its true/false Boolean identity.
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, if {@code propNames} is {@code null}
     *             or empty, if a projection item is {@code null}, empty, blank, or comment-only, or contains an
     *             unterminated block comment, if {@code condition} uses an
     *             {@link Operator#ON ON}/{@link Operator#USING USING} operator, is not a complete predicate
     *             (for example a standalone {@link SubQuery} or quantified operand), or is a {@link Criteria} that
     *             carries a SELECT modifier (e.g. {@code DISTINCT}), or if a raw clause
     *             expression consists only of comments or contains an unterminated block comment
     */
    public SubQuery(final Class<?> entityClass, final Collection<String> propNames, final Condition condition) {
        super(Operator.EMPTY);

        if (entityClass == null) {
            throw new IllegalArgumentException("Entity class must not be null");
        }

        final List<String> validatedPropNames = copyAndValidatePropNames(propNames);
        final Condition validatedCondition = normalizeCondition(condition);

        this.entityName = ClassUtil.getSimpleClassName(entityClass);
        this.entityClass = entityClass;
        this.propNames = validatedPropNames;
        this.condition = validatedCondition;

        sql = null;
        rawParameters = Collections.emptyList();
        rebuildParametersPerCall = false;
    }

    /**
     * Returns the stored complete query text if this is a raw SQL subquery or builder-backed snapshot.
     * For structured subqueries created with entity name/class and conditions, this returns {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Raw SQL subquery
     * SubQuery rawQuery = new SubQuery("SELECT id FROM users WHERE status = 'active'");
     * String sql = rawQuery.rawSql();
     * // Returns: "SELECT id FROM users WHERE status = 'active'"
     *
     * // Structured subquery returns null for rawSql()
     * SubQuery structured = new SubQuery("users", Arrays.asList("id"), Filters.equal("status", "active"));
     * String structuredSql = structured.rawSql();
     * // Returns: null
     *
     * // Builder-backed snapshot returns the SQL rendered by its source builder
     * SubQuery built = PSC.select("id").from("users").toSubQuery();
     * String builtSql = built.rawSql();
     * // Returns: "SELECT id FROM users"
     * }</pre>
     *
     * @return the stored complete query text (for {@link #SubQuery(String, Collection)}, with any
     *         {@link SqlExpression}/raw {@code SubQuery} bindings already written in), or {@code null} if this is a
     *         structured subquery
     */
    public String rawSql() {
        return sql;
    }

    /**
     * Returns the entity/table name for this subquery.
     * This is available for both structured subqueries and raw SQL subqueries that were
     * created with an entity name parameter. For raw SQL subqueries created without
     * an entity name and for builder-backed snapshots, this is the empty string.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Structured subquery with entity name
     * SubQuery subQuery = new SubQuery("users", Arrays.asList("id"), Filters.equal("active", true));
     * String entityName = subQuery.entityName();
     * // Returns: "users"
     *
     * // Raw SQL subquery with entity name
     * SubQuery rawQuery = new SubQuery("orders", "SELECT order_id FROM orders WHERE total > 1000");
     * String name = rawQuery.entityName();
     * // Returns: "orders"
     *
     * // Raw SQL subquery without entity name
     * SubQuery simpleRaw = new SubQuery("SELECT id FROM users");
     * String emptyName = simpleRaw.entityName();
     * // Returns: "" (empty string)
     * }</pre>
     *
     * @return the entity/table name; an empty string for an initialized unnamed raw or builder-backed
     *         subquery, or {@code null} only for an uninitialized serialization-framework instance
     */
    public String entityName() {
        return entityName;
    }

    /**
     * Returns the entity class if this subquery was created with a class reference.
     * This provides type information for subqueries constructed using the class-based constructor.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Subquery created with entity class
     * SubQuery subQuery = new SubQuery(Product.class, Arrays.asList("id", "name"), Filters.equal("active", true));
     * Class<?> entityClass = subQuery.entityClass();
     * // Returns: Product.class
     *
     * // Subquery created with entity name string returns null
     * SubQuery namedQuery = new SubQuery("products", Arrays.asList("id"), Filters.equal("active", true));
     * Class<?> clazz = namedQuery.entityClass();
     * // Returns: null
     * }</pre>
     *
     * @return the entity class, or {@code null} if created with an entity name string, raw SQL, or a builder snapshot
     */
    public Class<?> entityClass() {
        return entityClass;
    }

    /**
     * Returns the collection of property names to select in this subquery.
     * Each unambiguous top-level item in a comma-separated projection has its own entry.
     * A comma inside a function call, string literal or quoted identifier stays part of that expression.
     * Text with ambiguous boundaries, such as a dollar-quoted expression, stays in one entry.
     * For raw SQL subqueries and builder-backed snapshots, this returns {@code null} because their
     * complete SELECT lists are already represented by the stored SQL text.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Structured subquery with selected properties
     * SubQuery subQuery = new SubQuery("users", Arrays.asList("id", "email", "name"), Filters.equal("active", true));
     * Collection<String> propNames = subQuery.selectPropNames();
     * // Returns: ["id", "email", "name"]
     *
     * // Raw SQL subquery returns null
     * SubQuery rawQuery = new SubQuery("SELECT id FROM users WHERE active = true");
     * Collection<String> rawProps = rawQuery.selectPropNames();
     * // Returns: null
     * }</pre>
     *
     * @return immutable list of property names to select, or {@code null} for raw SQL and builder-backed subqueries
     */
    public ImmutableList<String> selectPropNames() {
        return ownedSelectPropNames();
    }

    // Keep projection validation aligned with the actual list read by toSql().
    final ImmutableList<String> ownedSelectPropNames() {
        if (propNames == null) {
            return null;
        }

        ImmutableList<String> view = cachedPropNamesView;

        if (view == null) {
            view = ImmutableList.wrap(propNames);
            cachedPropNamesView = view;
        }

        return view;
    }

    /**
     * Snapshots a structured projection.
     *
     * @param propNames the projection names to copy
     * @return the validated projection snapshot
     * @throws IllegalArgumentException if {@code propNames} is null, empty, yields no elements, or
     *         contains a null, empty, blank, or comment-only name, or one with an unterminated block comment
     */
    private static List<String> copyAndValidatePropNames(final Collection<String> propNames) {
        if (propNames == null) {
            throw new IllegalArgumentException("Property names must not be null");
        }

        if (propNames.isEmpty()) {
            throw new IllegalArgumentException("Property names must not be empty");
        }

        final List<String> result = new ArrayList<>(propNames.size());

        for (final String propName : propNames) {
            final int first = result.size();
            if (scanProjectionItems(propName, result) <= 1) {
                checkStructuredName(propName, "Property name in propNames");
                result.add(propName);
            } else {
                // Validate each item, including an empty slot in e.g. "id, ,name".
                for (int i = first; i < result.size(); i++) {
                    checkStructuredName(result.get(i), "Property name in propNames");
                }
            }
        }

        // The source may be a live/custom collection whose contents change between isEmpty() and
        // iteration. Do not silently turn an explicitly projected subquery into SELECT *.
        if (result.isEmpty()) {
            throw new IllegalArgumentException("Property names must not be empty (the supplied collection yielded no elements while being copied)");
        }

        return result;
    }

    /**
     * Validates the entity name or one select item of a structured subquery the way {@link #checkPropName(String)} validates
     * a property name. {@link #toSql(NamingPolicy)} writes both as written, so a comment-only name would leave an empty
     * slot, and an unclosed {@code /*} would comment out the {@code FROM}/{@code WHERE} text that follows it. A trailing
     * line comment ({@code "id -- note"}) is accepted: rendering terminates it with a line break.
     *
     * @param name the entity name or select item
     * @param what the description used in an exception message
     * @throws IllegalArgumentException if {@code name} is {@code null}, empty, blank, comment-only, or contains an
     *         unterminated block comment
     */
    private static void checkStructuredName(final String name, final String what) {
        if (isBlankOrControlOrSpace(name)) {
            throw new IllegalArgumentException(what + " must not be null, empty, or blank");
        }

        if (isEmptyLiteral(name)) {
            if (QueryUtil.hasUnterminatedBlockComment(name)) {
                throw new IllegalArgumentException(what + " must not contain " + unterminatedBlockCommentDefect(name) + ": \"" + name + "\"");
            }
            throw new IllegalArgumentException(what + " must not consist only of SQL comments: \"" + name + "\"");
        }

        if (QueryUtil.hasUnterminatedBlockComment(name)) {
            throw new IllegalArgumentException(what + " must not contain " + unterminatedBlockCommentDefect(name) + ": \"" + name + "\"");
        }
    }

    /**
     * Renders one structured select item for {@link #toSql(NamingPolicy)} the way a query builder renders the
     * same item, minus the builder's table-alias prefix. The item is first split into the projected expression
     * and an optional alias, which is re-appended as written: {@code expr AS alias}, or {@code name alias} when
     * the item is exactly a name (bare, delimited or dot-qualified, see {@link #leadingNameEnd(String)}),
     * whitespace and a bare alias, and the name is not a SQL keyword in any case (a builder converts such an
     * implicit alias like an identifier). The expression then takes one of three paths:
     * <ul>
     * <li>a bare name ({@link #isBareName(String)}) is resolved by {@link #renderName};</li>
     * <li>an expression with comments uses the entity mapping when available, keeping ordinary comments under
     * {@code NO_CHANGE}. An ambiguous hash or temporary table name outside quotes and comments uses
     * {@link QueryUtil#convertPropName(String, NamingPolicy)} to avoid dropping part of the name;</li>
     * <li>anything else (a function call, an operator expression, a string literal, a parameter marker, a
     * delimited identifier) is rendered by {@link #renderExpression}.</li>
     * </ul>
     * PostgreSQL dollar-quoted strings ({@code $$...$$}, {@code $tag$...$tag$}) and Oracle alternative literals
     * ({@code q'[it's as written]'}) retain their contents. An {@code AS} or a comment opener inside a literal
     * neither splits off an alias nor selects the comment path.
     *
     * @param item the select item as supplied to the constructor (non-blank)
     * @param tableAlias the entity's table alias ({@link QueryUtil#tableAlias(Class)}), or {@code null}
     * @param columnInfoMap the entity column mapping keyed by property and mapped column names
     *        ({@link QueryUtil#propToColumnInfoMap(Class, NamingPolicy)}), or {@code null} for an entity-name subquery
     * @param namingPolicy the effective naming policy (never {@code null})
     * @return the rendered select item
     */
    private static String renderSelectItem(final String item, final String tableAlias, final Map<String, ColumnInfo> columnInfoMap,
            final NamingPolicy namingPolicy) {
        // Fast path for the common plain property name: one character scan before the lookup or conversion.
        if (isBareName(item)) {
            return renderName(item, tableAlias, columnInfoMap, namingPolicy);
        }

        String expression;
        String alias = null;
        String separator = null;

        final int aliasKeywordIndex = indexOfTopLevelAliasKeyword(item);

        if (aliasKeywordIndex >= 0) {
            expression = stripSqlAndUnicodeSpaces(item.substring(0, aliasKeywordIndex));
            alias = stripSqlAndUnicodeSpaces(item.substring(aliasKeywordIndex + 2));
            separator = SK.SPACE + SK.AS + SK.SPACE;
        } else {
            expression = stripSqlAndUnicodeSpaces(item);
            final int headEnd = leadingNameEnd(expression);

            if (headEnd > 0) {
                final String head = expression.substring(0, headEnd);
                final String tail = stripSqlAndUnicodeSpaces(expression.substring(headEnd));

                // A keyword in any case ("DISTINCT userId", "distinct userId", "all userId") modifies the projected
                // expression; it is never the expression of an implicit alias. Require an unqualified bare alias
                // so spaced qualified names like "a .firstName" are never split as alias ".firstName".
                if (isBareAlias(tail) && !SqlExpression.isSqlKeyword(head) && !SqlExpression.isSqlKeyword(head.toUpperCase(Locale.ROOT))) {
                    expression = head;
                    alias = tail;
                    separator = SK.SPACE;
                }
            }
        }

        final String rendered;

        if (isBareName(expression)) {
            rendered = renderName(expression, tableAlias, columnInfoMap, namingPolicy);
        } else {
            final ProjectionComments comments = projectionComments(expression);
            if (comments == ProjectionComments.NONE) {
                rendered = renderExpression(expression, SqlParser.tokenize(expression), tableAlias, columnInfoMap, namingPolicy);
            } else if (columnInfoMap != null && comments != ProjectionComments.AMBIGUOUS_HASH) {
                // NO_CHANGE still applies @Column mappings. Preserve comments as opaque tokens in that case.
                final List<String> tokens = namingPolicy == NamingPolicy.NO_CHANGE ? QueryUtil.tokenizeCommentedExpression(expression)
                        : QueryUtil.tokenizeExpression(expression);
                rendered = QueryUtil.terminateLineComment(renderExpression(expression, tokens, tableAlias, columnInfoMap, namingPolicy));
            } else {
                rendered = QueryUtil.terminateLineComment(QueryUtil.convertPropName(expression, namingPolicy));
            }
        }

        return alias == null ? rendered : rendered + separator + alias;
    }

    private static boolean isSqlOrUnicodeSpace(final char ch) {
        return Character.isWhitespace(ch) || Character.isSpaceChar(ch);
    }

    private static String stripSqlAndUnicodeSpaces(final String text) {
        int start = 0;
        int end = text.length();

        while (start < end && isSqlOrUnicodeSpace(text.charAt(start))) {
            start++;
        }

        while (end > start && isSqlOrUnicodeSpace(text.charAt(end - 1))) {
            end--;
        }

        return start == 0 && end == text.length() ? text : text.substring(start, end);
    }

    /**
     * Renders a bare name: an entity property or mapped column name resolves through the column mapping (see
     * {@link #mappedColumn}); otherwise a registered SQL keyword ({@code CURRENT_TIMESTAMP}) or a token that does
     * not start with a Unicode identifier start or {@code _} (the number {@code 2faCode} or {@code .5E3}, the dollar-quoted
     * string {@code $$text$$}, or the name {@code $col}) is kept as written, as
     * {@link SqlExpression#toSql(NamingPolicy)} and the query builders keep it, and any other name goes through
     * {@link QueryUtil#convertIdentifier(String, NamingPolicy)}.
     */
    private static String renderName(final String name, final String tableAlias, final Map<String, ColumnInfo> columnInfoMap, final NamingPolicy namingPolicy) {
        if (columnInfoMap != null) {
            final String columnName = mappedColumn(name, tableAlias, columnInfoMap, namingPolicy);

            if (columnName != null) {
                return columnName;
            }
        }

        return convertUnmappedName(name, namingPolicy);
    }

    private static String renderTableReference(final String reference, final NamingPolicy namingPolicy) {
        // Hash names take the identifier path, which would fold an alias into the name.
        // Find the end of the whole qualified name, including spaces in a quoted qualifier.
        if (namingPolicy != NamingPolicy.NO_CHANGE && reference.indexOf('#') >= 0) {
            final String trimmed = QueryUtil.stripControlAndSpacePadding(reference);
            final int end = leadingNameEnd(trimmed, true);
            if (end > trimmed.indexOf('#')) {
                final String table = QueryUtil.convertIdentifier(trimmed.substring(0, end), namingPolicy);
                final String suffix = QueryUtil.convertPropName(QueryUtil.stripControlAndSpacePadding(trimmed.substring(end)), namingPolicy);
                return suffix.isEmpty() ? table : table + _SPACE + suffix;
            }
        }

        // Converting "customerOrder o" as one identifier would merge the alias into the table name.
        return QueryUtil.convertPropName(reference, namingPolicy);
    }

    private static String convertUnmappedName(final String name, final NamingPolicy namingPolicy) {
        final char first = name.charAt(0);
        final boolean identifierStart = first < 128 ? Strings.isAsciiAlpha(first) || first == '_' : Character.isUnicodeIdentifierStart(name.codePointAt(0));

        // Match QueryUtil.isRawIdentifierStart used by SqlExpression and the query builders.
        return !identifierStart || SqlExpression.isSqlKeyword(name) ? name : QueryUtil.convertIdentifier(name, namingPolicy);
    }

    /**
     * Renders an expression with the token loop of {@link SqlExpression#toSql(NamingPolicy)}
     * ({@link QueryUtil#appendRawExpression}): string literals, parameter markers, delimited identifiers, function
     * names and recognised (upper-case) SQL keywords are kept, and every other identifier is converted on its own.
     * For an entity-class subquery an identifier that names a property or a mapped column resolves through the column
     * mapping first, as in a query builder ({@code max(emailAddress)} renders as {@code max(EMAIL)} for
     * {@code @Column("EMAIL")}).
     */
    private static String renderExpression(final String expression, final List<String> tokens, final String tableAlias,
            final Map<String, ColumnInfo> columnInfoMap, final NamingPolicy namingPolicy) {
        final UnaryOperator<String> nameConverter = SqlExpression.converter(namingPolicy);
        final UnaryOperator<String> columnConverter = columnInfoMap == null ? nameConverter : word -> {
            final String columnName = mappedColumn(word, tableAlias, columnInfoMap, namingPolicy);

            return columnName == null ? nameConverter.apply(word) : columnName;
        };
        final Predicate<String> mappedPath = columnInfoMap == null ? null : path -> mappedColumn(path, tableAlias, columnInfoMap, namingPolicy) != null;

        final StringBuilder sb = Objectory.createStringBuilder();

        try {
            // A name after a delimited qualifier ("T".firstName) takes the naming policy only, as in the builders;
            // passing mappedPath preserves entity @Column/@Table(alias) lookups across spaced paths ("u . emailAddress").
            QueryUtil.appendRawExpression(sb, expression, tokens, SqlParser.tokenizer(), false, columnConverter, nameConverter, mappedPath);

            return sb.toString();
        } finally {
            Objectory.recycle(sb);
        }
    }

    /**
     * Returns the mapped column of an entity property, or {@code null}. Like the query builders, the lookup accepts
     * a property name ({@code emailAddress}) and a mapped column name ({@code EMAIL} for {@code @Column("EMAIL")}).
     * A key qualified with the entity's own table alias ({@code p.emailAddress} for {@code @Table(alias = "p")})
     * resolves too and keeps the qualifier, unless the mapped column is not a single unqualified identifier
     * ({@link ColumnInfo#isUnqualified()}), as in the query builders; when the suffix is unmapped, the entity's table
     * alias is still preserved verbatim while only the suffix receives {@code namingPolicy}.
     */
    private static String mappedColumn(final String word, final String tableAlias, final Map<String, ColumnInfo> columnInfoMap,
            final NamingPolicy namingPolicy) {
        final ColumnInfo columnInfo = columnInfoMap.get(word);

        if (columnInfo != null) {
            return columnInfo.columnName();
        }

        if (Strings.isEmpty(tableAlias) || word.length() <= tableAlias.length() + 1 || word.charAt(tableAlias.length()) != '.'
                || !word.startsWith(tableAlias)) {
            return null;
        }

        final String suffix = word.substring(tableAlias.length() + 1);
        final ColumnInfo aliasedColumnInfo = columnInfoMap.get(suffix);

        if (aliasedColumnInfo == null) {
            // Keep the @Table(alias) prefix verbatim so it still matches the alias emitted in the FROM clause.
            return tableAlias + '.' + convertUnmappedName(suffix, namingPolicy);
        }

        return aliasedColumnInfo.isUnqualified() ? tableAlias + '.' + aliasedColumnInfo.columnName() : aliasedColumnInfo.columnName();
    }

    /**
     * Finds the start of a top-level {@code AS} alias keyword in a select item: an {@code AS} (any case)
     * surrounded by whitespace, outside parentheses, quoted strings/identifiers (including dollar-quoted and Oracle alternative literals),
     * SQL Server/SQLite bracket-quoted identifiers (a doubled {@code ]]} escapes {@code ]}) and PostgreSQL subscripts or
     * array constructors ({@code ARRAY[']'] AS a}, {@code m[1][']  as  b']}, whose quoted contents cannot close the
     * bracket early), and {@code --} or block comments (a {@code #} comment is not skipped), and followed by a non-blank
     * alias. A {@code --} comment ends at a line feed or at a carriage return, so {@code a -- c\rAS x} has the alias
     * {@code x}, as the query builders read it. The first such keyword is taken, as the query builders do.
     *
     * <p>An item holding a backslash is read both with doubled-quote escapes only (standard SQL, where
     * {@code 'C:\'} is complete) and with MySQL backslash escapes in {@code '...'} and {@code "..."} (where
     * {@code 'it\'s as x'} is one literal). As in the query builders, a reading that leaves a quoted literal
     * unterminated is discarded, and when the remaining readings disagree no alias is inferred.</p>
     *
     * @param item the select item to scan
     * @return the index of the {@code AS} keyword, or {@code -1} if the item carries no explicit alias
     */
    private static int indexOfTopLevelAliasKeyword(final String item) {
        final QueryUtil.QuotedRegions quotes = new QueryUtil.QuotedRegions(item);

        if (item.indexOf('\\') < 0) {
            // Without a backslash both readings are the same, so the first alias keyword is taken without the
            // completeness check that only arbitrates between two differing readings.
            return scanTopLevelAliasKeyword(item, quotes, false, false);
        }

        // 'it\'s as x' AS y: the doubled-quote reading ends the literal at \' and takes the inner "as" for the alias
        // keyword; 'C:\' || ' as b': the backslash reading runs the first literal into the second one.
        final int standard = scanTopLevelAliasKeyword(item, quotes, false, true);
        final int backslash = scanTopLevelAliasKeyword(item, quotes, true, true);

        if (backslash == UNTERMINATED_QUOTE) {
            return standard == UNTERMINATED_QUOTE ? -1 : standard;
        }

        return standard == UNTERMINATED_QUOTE || standard == backslash ? backslash : -1;
    }

    /** Result of {@link #scanTopLevelAliasKeyword} for a reading that leaves a quoted literal unterminated. */
    private static final int UNTERMINATED_QUOTE = -2;

    /**
     * Scans {@code item} for its top-level alias keyword under one quote reading (see
     * {@link #indexOfTopLevelAliasKeyword(String)}).
     *
     * @param backslashEscapes whether a backslash escapes the delimiter in {@code '...'} and {@code "..."}
     * @param requireComplete whether to scan the whole item and return {@link #UNTERMINATED_QUOTE} if a
     *        {@code '...'}, {@code "..."} or {@code `...`} literal is unterminated under this reading (an unclosed dollar
     *        quote holds the rest of the item in every reading and does not count); otherwise the first alias keyword
     *        is returned at once
     */
    private static int scanTopLevelAliasKeyword(final String item, final QueryUtil.QuotedRegions quotes, final boolean backslashEscapes,
            final boolean requireComplete) {
        final int len = item.length();
        int depth = 0;
        int aliasIndex = -1;
        boolean seenNonTrivia = false;
        boolean subscriptChainOpen = false;
        boolean followsIdentifierPrefix = false;
        // Mirror QueryUtil.appendRawExpression's arrayGroups tracking so "(ARRAY[a])['] as x']" and
        // "CAST(a AS text[])['] as x']" scan ")[..." as a PostgreSQL subscript rather than a bracket identifier,
        // while scalar calls such as "CARDINALITY(ARRAY[a])[Alias]" keep bracketed aliases intact.
        final BitSet arrayGroups = item.indexOf(")[") >= 0 ? new BitSet() : null;
        boolean endedWithArray = false;
        int prevWordStart = -1;
        int prevWordEnd = -1;
        boolean prevWasDelimiter = false;

        for (int i = 0; i < len; i++) {
            final char ch = item.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`') {
                seenNonTrivia = true;
                subscriptChainOpen = false;
                endedWithArray = false;
                prevWordStart = -1;
                prevWasDelimiter = ch != '\'';
                i = quotes.closingIndex(i, backslashEscapes && ch != '`', true);

                if (i >= len && requireComplete) {
                    return UNTERMINATED_QUOTE;
                }
            } else if (ch == '$') {
                // The "as" of $$foo as bar$$ is text. A dollar quote that is never closed holds the rest of the item in
                // every reading (backslashes do not escape inside it), so it never discards a reading: "] as $$ \x.("
                // keeps its alias keyword, as in the fast path and the query builders.
                seenNonTrivia = true;
                final int end = QueryUtil.dollarQuoteEnd(item, i);
                subscriptChainOpen = false;
                endedWithArray = false;
                prevWordStart = -1;
                prevWasDelimiter = false;

                if (end != 0) {
                    i = end < 0 ? len : end - 1;
                }
            } else if (ch == '[') {
                // Distinguish SQL Server/SQLite bracket-quoted identifiers (where doubled "]]" escapes a literal ']',
                // e.g. [a]]  AS  b]) from identifier-glued, chained, or marker-led PostgreSQL subscripts / array
                // constructors (e.g. ARRAY[']'] AS myAlias or matrix[1][']  as  b'], where ']' inside a quoted string
                // or comment must not close '[' early).
                seenNonTrivia = true;
                final boolean arrayCtor = arrayGroups != null && prevWordStart >= 0 && prevWordEnd == i
                        && matchesAsciiKeyword(item, prevWordStart, prevWordEnd, "ARRAY");
                final boolean emptyBrackets = arrayGroups != null && i + 1 < len && item.charAt(i + 1) == ']';
                final boolean chainRootOrLink = subscriptChainOpen || isGluedSubscript(item, i);
                final boolean subscript = chainRootOrLink || !followsIdentifierPrefix && isMarkerLedSubscript(item, i);
                // The literals inside a subscript follow the same reading as the top level: in ARRAY['it\'s] as hello', 'x']
                // the doubled-quote reading closes the subscript at "s]" while the backslash reading keeps "] as hello" text.
                final int close = subscript ? closingGluedSubscriptIndex(item, i, quotes, backslashEscapes) : closingBracketIdentifierIndex(item, i);

                if (close == UNTERMINATED_QUOTE) {
                    if (requireComplete) {
                        return UNTERMINATED_QUOTE;
                    }

                    i = len;
                    continue;
                }

                subscriptChainOpen = chainRootOrLink && close < len;
                endedWithArray = arrayGroups != null && close < len && (arrayCtor || emptyBrackets || endedWithArray);
                prevWordStart = -1;
                prevWasDelimiter = !subscript;
                i = close;
            } else if (ch == '-' && i + 1 < len && item.charAt(i + 1) == '-') {
                while (i + 1 < len && item.charAt(i + 1) != '\n' && item.charAt(i + 1) != '\r') {
                    i++;
                }
                continue;
            } else if (ch == '/' && i + 1 < len && item.charAt(i + 1) == '*') {
                // An inner closer cannot expose a result alias from inside the outer comment.
                final int close = QueryUtil.nestedBlockCommentEnd(item, i + 2);
                i = close < 0 ? len : close + 1;
                continue;
            } else if (isSqlOrUnicodeSpace(ch)) {
                // Whitespace and comments preserve both subscript chains and qualifiers. Even t. /* gap */ [?] names a column.
                continue;
            } else {
                final boolean hadNonTrivia = seenNonTrivia;
                seenNonTrivia = true;
                subscriptChainOpen = false;

                if (ch == '(') {
                    depth++;
                    if (arrayGroups != null) {
                        arrayGroups.set(depth, isArrayPreservingParen(item, prevWordStart, prevWordEnd, prevWasDelimiter));
                    }
                    endedWithArray = false;
                    prevWordStart = -1;
                    prevWasDelimiter = false;
                } else if (ch == ')') {
                    final boolean chainAfterParen = arrayGroups != null && depth > 0 && arrayGroups.get(depth) && endedWithArray;
                    depth = Math.max(0, depth - 1);
                    subscriptChainOpen = chainAfterParen;
                    endedWithArray = chainAfterParen;
                    prevWordStart = -1;
                    prevWasDelimiter = true;
                } else if (depth == 0 && hadNonTrivia && (ch == 'A' || ch == 'a') && i > 0 && i + 3 < len && isSqlOrUnicodeSpace(item.charAt(i - 1))
                        && (item.charAt(i + 1) == 'S' || item.charAt(i + 1) == 's') && isSqlOrUnicodeSpace(item.charAt(i + 2)) && hasNonWhitespace(item, i + 3)
                        && aliasIndex < 0) {
                    if (!requireComplete) {
                        return i;
                    }

                    aliasIndex = i;
                    endedWithArray = false;
                    prevWordStart = i;
                    prevWordEnd = i + 2;
                    prevWasDelimiter = false;
                } else if (arrayGroups != null && isAsciiWordChar(ch)) {
                    final int wordStart = i;
                    while (i + 1 < len && isAsciiWordChar(item.charAt(i + 1))) {
                        i++;
                    }
                    prevWordStart = wordStart;
                    prevWordEnd = i + 1;
                    prevWasDelimiter = false;
                    endedWithArray = matchesAsciiKeyword(item, wordStart, prevWordEnd, "ARRAY");
                } else {
                    endedWithArray = false;
                    prevWordStart = -1;
                    prevWasDelimiter = false;
                }
            }

            followsIdentifierPrefix = ch == '.' || ch == ':';
        }

        return aliasIndex;
    }

    private static boolean isAsciiWordChar(final char ch) {
        return ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || ch == '_';
    }

    private static boolean matchesAsciiKeyword(final String text, final int start, final int end, final String upperKeyword) {
        final int len = upperKeyword.length();
        if (end - start != len) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(start + i);
            if (ch >= 'a' && ch <= 'z') {
                ch = (char) (ch - ('a' - 'A'));
            }
            if (ch != upperKeyword.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isArrayPreservingParen(final String text, final int wordStart, final int wordEnd, final boolean prevWasDelimiter) {
        if (prevWasDelimiter) {
            return false;
        }
        if (wordStart < 0) {
            return true;
        }
        return matchesAsciiKeyword(text, wordStart, wordEnd, "CAST") || matchesAsciiKeyword(text, wordStart, wordEnd, "TRY_CAST")
                || matchesAsciiKeyword(text, wordStart, wordEnd, "SAFE_CAST") || matchesAsciiKeyword(text, wordStart, wordEnd, "THEN")
                || matchesAsciiKeyword(text, wordStart, wordEnd, "ELSE") || matchesAsciiKeyword(text, wordStart, wordEnd, "SELECT")
                || matchesAsciiKeyword(text, wordStart, wordEnd, "COALESCE") || matchesAsciiKeyword(text, wordStart, wordEnd, "IFNULL")
                || matchesAsciiKeyword(text, wordStart, wordEnd, "NULLIF") || matchesAsciiKeyword(text, wordStart, wordEnd, "NVL")
                || matchesAsciiKeyword(text, wordStart, wordEnd, "LEAST") || matchesAsciiKeyword(text, wordStart, wordEnd, "GREATEST")
                || matchesAsciiKeyword(text, wordStart, wordEnd, "ARRAY_CAT") || matchesAsciiKeyword(text, wordStart, wordEnd, "ARRAY_CONCAT")
                || matchesAsciiKeyword(text, wordStart, wordEnd, "ARRAY_PREPEND");
    }

    private static boolean hasNonWhitespace(final String text, final int fromIndex) {
        for (int i = fromIndex, len = text.length(); i < len; i++) {
            if (!isSqlOrUnicodeSpace(text.charAt(i))) {
                return true;
            }
        }

        return false;
    }

    /**
     * Reports whether the {@code '['} at {@code openBracket} is directly glued to a preceding identifier
     * character (e.g. PostgreSQL {@code ARRAY[']']} or {@code ids[1]}), as opposed to a standalone or
     * dot-preceded SQL Server/SQLite bracket-quoted identifier (e.g. {@code [a]]b]} or {@code t.[a]]b]}).
     */
    private static boolean isGluedSubscript(final String text, final int openBracket) {
        if (openBracket <= 0) {
            return false;
        }

        // Match the tokenizer even when a supplementary letter or a MyBatis marker precedes the subscript.
        final int prev = text.codePointBefore(openBracket);
        return prev == '$' || prev == '}' || prev == '_' || Character.isUnicodeIdentifierPart(prev) && !Character.isISOControl(prev);
    }

    /**
     * Reports whether an unqualified {@code '['} opens a marker-led PostgreSQL subscript ({@code [:id]} or {@code [?]}).
     * The caller tracks the preceding significant token so a qualifier can span whitespace or comments.
     */
    private static boolean isMarkerLedSubscript(final String text, final int openBracket) {
        final int len = text.length();
        int first = openBracket + 1;

        while (first < len && isSqlOrUnicodeSpace(text.charAt(first))) {
            first++;
        }

        if (first >= len) {
            return false;
        }

        final char marker = text.charAt(first);

        if (marker == ':') {
            if (first + 1 >= len) {
                return false;
            }

            final int next = text.codePointAt(first + 1);
            return next == '_' || Character.isUnicodeIdentifierStart(next);
        }

        return marker == '?' && (first + 1 == len || !Character.isUnicodeIdentifierPart(text.codePointAt(first + 1)));
    }

    /**
     * Returns the index of the closing {@code ']'} of a SQL Server/SQLite bracket-quoted identifier opened at
     * {@code open}, skipping doubled {@code "]]"} escapes, or {@code text.length()} when unterminated.
     */
    private static int closingBracketIdentifierIndex(final String text, final int open) {
        final int len = text.length();

        for (int i = open + 1; i < len; i++) {
            if (text.charAt(i) == ']') {
                if (i + 1 < len && text.charAt(i + 1) == ']') {
                    i++;
                } else {
                    return i;
                }
            }
        }

        return len;
    }

    /**
     * Returns the index of the {@code ']'} closing an identifier-glued subscript or {@code ARRAY[...]} expression
     * opened at {@code open}, tracking nested {@code [...]} brackets while skipping quoted strings, nested block comments and line comments
     * so a {@code ']'} inside them (such as {@code ARRAY[']']}) does not close the subscript early. Returns
     * {@code text.length()} when unterminated.
     */
    private static int closingGluedSubscriptIndex(final String text, final int open, final QueryUtil.QuotedRegions quotes) {
        final int close = closingGluedSubscriptIndex(text, open, quotes, false);
        return close == UNTERMINATED_QUOTE ? text.length() : close;
    }

    /**
     * Same as {@link #closingGluedSubscriptIndex(String, int, QueryUtil.QuotedRegions)}, but reads {@code '...'} and
     * {@code "..."} literals with backslash escapes when {@code backslashEscapes} is set, and returns
     * {@link #UNTERMINATED_QUOTE} when a quoted literal inside the subscript is unterminated under that reading.
     */
    private static int closingGluedSubscriptIndex(final String text, final int open, final QueryUtil.QuotedRegions quotes, final boolean backslashEscapes) {
        final int len = text.length();
        int bracketDepth = 1;

        for (int i = open + 1; i < len; i++) {
            final char ch = text.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`') {
                i = quotes.closingIndex(i, backslashEscapes && ch != '`', true);

                if (i >= len) {
                    return UNTERMINATED_QUOTE;
                }
            } else if (ch == '$') {
                final int end = QueryUtil.dollarQuoteEnd(text, i);

                if (end != 0) {
                    i = end < 0 ? len : end - 1;
                }
            } else if (ch == '-' && i + 1 < len && text.charAt(i + 1) == '-') {
                while (i + 1 < len && text.charAt(i + 1) != '\n' && text.charAt(i + 1) != '\r') {
                    i++;
                }
            } else if (ch == '/' && i + 1 < len && text.charAt(i + 1) == '*') {
                // PostgreSQL subscripts allow nested comments. Only the outer close makes ']' or AS visible again.
                final int close = QueryUtil.nestedBlockCommentEnd(text, i + 2);
                i = close < 0 ? len : close + 1;
            } else if (ch == '[') {
                bracketDepth++;
            } else if (ch == ']') {
                if (--bracketDepth == 0) {
                    return i;
                }
            }
        }

        return len;
    }

    /** A bare, optionally dot-qualified name is a candidate for the entity column mapping. */
    private static boolean isBareName(final String text) {
        for (int i = 0, len = text.length(); i < len;) {
            final int cp = text.codePointAt(i);
            if (!isBareNameCodePoint(cp)) {
                return false;
            }
            i += Character.charCount(cp);
        }

        return !text.isEmpty();
    }

    /** An implicit result alias must be an unqualified bare name (never starting with or containing '.'). */
    private static boolean isBareAlias(final String text) {
        return !text.isEmpty() && text.indexOf('.') < 0 && isBareName(text);
    }

    // Alias recognition and raw binding expansion must agree on the full identifier boundary,
    // including combining marks and supplementary letters spanning two UTF-16 code units.
    private static boolean isBareNameCodePoint(final int cp) {
        return cp == '$' || cp == '.' || Character.isUnicodeIdentifierPart(cp) && !Character.isISOControl(cp);
    }

    /**
     * Returns the end of the name that starts {@code text} if whitespace follows it, or {@code -1}. The name is a
     * sequence of dot-separated parts, each a run of bare-name characters or one delimited part ({@code "..."} and
     * {@code `...`} with doubled-quote escapes, {@code [...]}), such as {@code acc.firstName}, {@code [firstName]} or
     * {@code t."First Name"}. A delimited part directly after other name text is no name part: {@code ids[1]} and
     * {@code ARRAY[1, 2]} are a subscript and an array constructor, and {@code a"b"} is not one name. A dollar-quoted
     * string ({@code $$a b$$}) is no name either.
     */
    private static int leadingNameEnd(final String text) {
        return leadingNameEnd(text, false);
    }

    /** Table references can include SQL Server hash names, for example {@code [my db]..#recentOrders o}. */
    private static int leadingNameEnd(final String text, final boolean tableReference) {
        final int len = text.length();
        final QueryUtil.QuotedRegions quotes = new QueryUtil.QuotedRegions(text);
        boolean partStart = true; // at the start of the text or directly after a '.'
        boolean afterDelimitedPart = false;

        for (int i = 0; i < len; i++) {
            final char ch = text.charAt(i);

            if (isSqlOrUnicodeSpace(ch)) {
                // Reject a dangling dot before whitespace (e.g. "a. firstName") so it is not split as an implicit alias.
                return partStart ? -1 : i;
            } else if (partStart && ch == '$' && QueryUtil.dollarQuoteEnd(text, i) != 0) {
                return -1;
            } else if (ch == '.') {
                partStart = true;
                afterDelimitedPart = false;
            } else if (ch == '"' || ch == '`' || ch == '[') {
                if (!partStart) {
                    return -1;
                }

                i = ch == '[' ? closingBracketIdentifierIndex(text, i) : quotes.closingIndex(i, false, true);

                if (i >= len) {
                    return -1; // unterminated
                }

                partStart = false;
                afterDelimitedPart = true;
            } else {
                final int cp = Character.isHighSurrogate(ch) ? text.codePointAt(i) : ch;

                if (afterDelimitedPart || !isBareNameCodePoint(cp) && !(tableReference && (cp == '#' || cp == '@'))) {
                    return -1;
                }

                if (Character.isSupplementaryCodePoint(cp)) {
                    i++;
                }

                partStart = false;
            }
        }

        return -1;
    }

    private enum ProjectionComments {
        NONE, ORDINARY, AMBIGUOUS_HASH
    }

    /**
     * Distinguishes ordinary comments from an ambiguous hash or temporary table name
     * outside the quoted regions {@code '...'}, {@code "..."}, {@code `...`} (doubled-quote escapes), bracket-quoted
     * identifiers {@code [...]} (doubled {@code ]]} escapes), and closed glued/chained/marker-led subscripts
     * (whose own interior comments are preserved verbatim by {@code QueryUtil.appendRawExpression}).
     * As for the tokenizer, the {@code #} that
     * opens a {@code #{...}} marker, a PostgreSQL {@code #>} / {@code #-} / {@code ##} operator (when {@code ##} is not
     * followed by a temp-table name character or a third {@code #}), or ends a {@code ?#} operator, is no
     * comment. Other unquoted hashes keep a SQL Server {@code #temp} or {@code ##temp} name on the identifier path.
     * An unterminated quoted region is scanned like unquoted text. An {@code E'...'} string honors backslash escapes
     * during scanning. Oracle alternative quotes and dollar-quoted strings are skipped too. An unclosed dollar quote holds the
     * rest of the text: {@link #renderExpression} copies such a string, comment openers included, as written.
     */
    private static ProjectionComments projectionComments(final String text) {
        ProjectionComments comments = ProjectionComments.NONE;
        final int len = text.length();
        final QueryUtil.QuotedRegions quotes = new QueryUtil.QuotedRegions(text);
        // Once an unclosed '[' is encountered for a given bracket form, remembering that keeps the scan linear
        // instead of re-scanning to the end for every subsequent unclosed '['.
        boolean bracketUnclosed = false;
        boolean gluedSubscriptUnclosed = false;
        boolean subscriptChainOpen = false;
        boolean followsIdentifierPrefix = false;
        boolean oracleQuotes = true;
        final BitSet arrayGroups = text.indexOf(")[") >= 0 ? new BitSet() : null;
        int depth = 0;
        boolean endedWithArray = false;
        int prevWordStart = -1;
        int prevWordEnd = -1;
        boolean prevWasDelimiter = false;

        for (int i = 0; i < len; i++) {
            final char ch = text.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`') {
                subscriptChainOpen = false;
                endedWithArray = false;
                prevWordStart = -1;
                prevWasDelimiter = ch != '\'';
                final int close = quotes.closingIndex(i, false, oracleQuotes);

                if (close < len) {
                    i = close;
                } else if (ch == '\'' && oracleQuotes) {
                    // Retry a possible typed string with ordinary quote rules. Switch once so repeated malformed
                    // q'... prefixes cannot each search the entire suffix for a missing delimiter.
                    oracleQuotes = false;
                    i--;
                }
            } else if (ch == '$') {
                final int end = QueryUtil.dollarQuoteEnd(text, i);
                subscriptChainOpen = false;
                endedWithArray = false;
                prevWordStart = -1;
                prevWasDelimiter = false;

                if (end < 0) {
                    return comments;
                }

                if (end > 0) {
                    i = end - 1;
                }
            } else if (ch == '[') {
                // Distinguish SQL Server/SQLite bracket-quoted identifiers (skipping "]]" escapes, e.g.
                // [a]] /*x*/]) from identifier-glued, chained, or marker-led PostgreSQL subscripts (e.g.
                // ARRAY[']--'] or payload['a']['b]/*x*/'], where quoted strings and comments inside [...]
                // must not close the subscript early).
                final boolean arrayCtor = arrayGroups != null && prevWordStart >= 0 && prevWordEnd == i
                        && matchesAsciiKeyword(text, prevWordStart, prevWordEnd, "ARRAY");
                final boolean emptyBrackets = arrayGroups != null && i + 1 < len && text.charAt(i + 1) == ']';
                final boolean chainRootOrLink = subscriptChainOpen || isGluedSubscript(text, i);
                final boolean subscript = chainRootOrLink || !followsIdentifierPrefix && isMarkerLedSubscript(text, i);

                if (subscript ? !gluedSubscriptUnclosed : !bracketUnclosed) {
                    final int close = subscript ? closingGluedSubscriptIndex(text, i, quotes) : closingBracketIdentifierIndex(text, i);

                    if (close < len) {
                        subscriptChainOpen = chainRootOrLink;
                        endedWithArray = arrayGroups != null && (arrayCtor || emptyBrackets || endedWithArray);
                        prevWordStart = -1;
                        prevWasDelimiter = !subscript;
                        i = close;
                    } else if (subscript) {
                        subscriptChainOpen = false;
                        endedWithArray = false;
                        prevWordStart = -1;
                        prevWasDelimiter = false;
                        gluedSubscriptUnclosed = true;
                    } else {
                        subscriptChainOpen = false;
                        endedWithArray = false;
                        prevWordStart = -1;
                        prevWasDelimiter = false;
                        bracketUnclosed = true;
                    }
                } else {
                    subscriptChainOpen = false;
                    endedWithArray = false;
                    prevWordStart = -1;
                    prevWasDelimiter = false;
                }
            } else if ((ch == '-' || ch == '/') && i + 1 < len && text.charAt(i + 1) == (ch == '-' ? '-' : '*')) {
                // A hash in the comment is ordinary prose. Keep looking for a real #temp reference after it.
                comments = ProjectionComments.ORDINARY;
                if (ch == '/') {
                    final int close = QueryUtil.nestedBlockCommentEnd(text, i + 2);
                    i = close < 0 ? len : close + 1;
                } else {
                    while (i + 1 < len && text.charAt(i + 1) != '\n' && text.charAt(i + 1) != '\r') {
                        i++;
                    }
                }
                continue;
            } else if (ch == '#') {
                // Only the '#' is passed over: the tokenizer still reads a comment inside a #{...} marker.
                final char next = i + 1 < len ? text.charAt(i + 1) : 0;

                if (next == '#' && (i + 2 >= len || !isDoubleHashNameOrHashChar(text.charAt(i + 2)))) {
                    // PostgreSQL '##' operator (not SQL Server '##temp' global temp table or '###').
                    i++;
                } else if (next != '{' && next != '>' && next != '-' && (i == 0 || text.charAt(i - 1) != '?')) {
                    return ProjectionComments.AMBIGUOUS_HASH;
                }

                subscriptChainOpen = false;
                endedWithArray = false;
                prevWordStart = -1;
                prevWasDelimiter = false;
            } else if (isSqlOrUnicodeSpace(ch)) {
                continue;
            } else if (arrayGroups != null && ch == '(') {
                subscriptChainOpen = false;
                depth++;
                arrayGroups.set(depth, isArrayPreservingParen(text, prevWordStart, prevWordEnd, prevWasDelimiter));
                endedWithArray = false;
                prevWordStart = -1;
                prevWasDelimiter = false;
            } else if (arrayGroups != null && ch == ')') {
                final boolean chainAfterParen = depth > 0 && arrayGroups.get(depth) && endedWithArray;
                depth = Math.max(0, depth - 1);
                subscriptChainOpen = chainAfterParen;
                endedWithArray = chainAfterParen;
                prevWordStart = -1;
                prevWasDelimiter = true;
            } else if (arrayGroups != null && isAsciiWordChar(ch)) {
                subscriptChainOpen = false;
                final int wordStart = i;
                while (i + 1 < len && isAsciiWordChar(text.charAt(i + 1))) {
                    i++;
                }
                prevWordStart = wordStart;
                prevWordEnd = i + 1;
                prevWasDelimiter = false;
                endedWithArray = matchesAsciiKeyword(text, wordStart, prevWordEnd, "ARRAY");
            } else {
                subscriptChainOpen = false;
                endedWithArray = false;
                prevWordStart = -1;
                prevWasDelimiter = false;
            }

            followsIdentifierPrefix = ch == '.' || ch == ':';
        }

        return comments;
    }

    // Align with QueryUtil.isTemporaryTableNameChar so SQL Server global temp tables like ##@tmp, ##$tmp, or
    // supplementary-Unicode names stay on the identifier path rather than matching the PostgreSQL '##' operator.
    private static boolean isDoubleHashNameOrHashChar(final char ch) {
        return (ch >= 0x80 && !isSqlOrUnicodeSpace(ch) && !Character.isISOControl(ch)) || ch == '#' || ch == '_' || ch == '$' || ch == '@'
                || Character.isLetterOrDigit(ch);
    }

    /**
     * Copies the supplied raw bindings.
     *
     * @param parameters the raw bindings to copy
     * @return a binding snapshot (empty immutable list for known-empty inputs)
     * @throws IllegalArgumentException if {@code parameters} is null
     */
    private static List<Object> copyRawParameters(final Collection<?> parameters) {
        if (parameters == null) {
            throw new IllegalArgumentException("Raw subquery parameters must not be null");
        }

        if (parameters == Collections.emptyList() || parameters == Collections.emptySet() || parameters == ImmutableList.empty() || parameters == List.of()
                || parameters == Set.of()) {
            return Collections.emptyList();
        }

        return new ArrayList<>(parameters);
    }

    /**
     * Checks the original binding positions before SQL-valued arguments are expanded or removed.
     *
     * @param bindings the copied raw bindings
     * @return whether {@link #inlineConditionBindings(String, List, List)} must run
     * @throws IllegalArgumentException if a binding is a {@link NamedProperty}
     */
    private static boolean requiresInlining(final List<Object> bindings) {
        boolean inline = false;

        for (int i = 0, size = bindings.size(); i < size; i++) {
            final Object binding = bindings.get(i);

            if (binding instanceof NamedProperty) {
                validateValueOperand(binding, "parameters[" + i + "]");
            }

            inline |= binding instanceof Condition;
        }

        return inline;
    }

    /**
     * Writes the SQL-valued bindings of a raw subquery into its text, so the subquery renders the same SQL under
     * every SQL policy. A JDBC driver cannot bind a {@link SqlExpression} or {@link SubQuery} object, and every
     * structured condition already renders such a value as SQL text rather than a parameter; before this, only
     * {@code RAW_SQL} builders inlined them while parameterized/named builders passed the object to JDBC.
     * <ul>
     *   <li>a {@link SqlExpression} is written verbatim (the raw text around it is verbatim too, so no naming policy
     *       applies). It must contain a SQL token, have no unterminated block comment and contain no parameter markers of its own
     *       (such as {@link Filters#QME}), since those would have no binding;</li>
     *   <li>a raw {@link SubQuery} ({@code SubQuery(String[, Collection])}) is written as {@code (sql)}, and its own
     *       bindings take its place in the binding list;</li>
     *   <li>any other condition (a predicate, a structured or builder-backed subquery) is rejected: its rendering
     *       depends on the enclosing builder's naming or parameter policy, which a raw fragment cannot follow.</li>
     * </ul>
     * Inlined text ending in a line comment is terminated, and it is separated by a space from an adjacent
     * identifier/number character, and from an adjacent {@code -}, {@code /}, {@code *}, {@code :}, or {@code #}
     * that it would otherwise fuse with into a {@code --}, {@code /*}, or {@code //} comment opener or parameter
     * marker ({@code 10-?} with {@code -1} renders {@code 10- -1}, {@code ?*2} with {@code a /} renders
     * {@code a / *2}, {@code 1/?} with {@code /2} renders {@code 1/ /2}), and from an adjacent identical quote
     * character that would make a doubled-quote escape ({@code ?"total"} with {@code "a"} renders
     * {@code "a" "total"}), mirroring how {@code RAW_SQL} builders inline values.
     *
     * @param sql the validated raw SQL text
     * @param bindings the validated bindings, one per positional placeholder, in order
     * @param valueBindings receives the bindings that remain after inlining, in placeholder order
     * @return the SQL text with the SQL-valued bindings written in place of their placeholders
     * @throws IllegalArgumentException if a binding is a condition that cannot be inlined, as described above
     */
    private static String inlineConditionBindings(final String sql, final List<Object> bindings, final List<Object> valueBindings) {
        final int[] offsets = QueryUtil.positionalParameterOffsets(sql);
        final IntList expectedOffsets = new IntList();
        final StringBuilder sb = new StringBuilder(sql.length() + 32);
        int last = 0;

        for (int k = 0; k < offsets.length; k++) {
            final Object binding = bindings.get(k);

            if (!(binding instanceof Condition)) {
                valueBindings.add(binding);
                expectedOffsets.add(sb.length() + (offsets[k] - last));
                continue;
            }

            final String text = inlineText((Condition) binding, k, valueBindings);
            final int i = offsets[k];

            sb.append(sql, last, i);

            if (i > 0 && (isBareNameCodePoint(sql.codePointBefore(i)) || !text.isEmpty() && fusesIntoSyntaxToken(sql.charAt(i - 1), text.charAt(0)))) {
                sb.append(_SPACE);
            }

            if (binding instanceof final SubQuery nested && !nested.rawParameters.isEmpty()) {
                // Each nested marker follows the opening parenthesis added by inlineText().
                for (final int offset : QueryUtil.positionalParameterOffsets(nested.sql)) {
                    expectedOffsets.add(sb.length() + 1 + offset);
                }
            }
            sb.append(text);
            last = i + 1;

            // As on the leading side: prevent fusing into "--", "/*", "//", or parameter markers across the boundary.
            if (last < sql.length() && (isBareNameCodePoint(sql.codePointAt(last))
                    || !text.isEmpty() && fusesIntoSyntaxToken(text.charAt(text.length() - 1), sql.charAt(last)))) {
                sb.append(_SPACE);
            }
        }

        final String result = sb.append(sql, last, sql.length()).toString();
        try {
            validateRawBindings(result, valueBindings);
            // A quote in one fragment can hide a live marker and expose a quoted '?' in
            // another. The count then matches but the JDBC value would bind at the wrong site.
            if (!expectedOffsets.isEmpty()) {
                final int[] actualOffsets = QueryUtil.positionalParameterOffsets(result);
                for (int i = 0; i < actualOffsets.length; i++) {
                    if (actualOffsets[i] != expectedOffsets.get(i)) {
                        throw new IllegalArgumentException("Placeholder position changed for binding " + i);
                    }
                }
            }
        } catch (final IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "Inlining the SqlExpression/SubQuery bindings of a raw subquery left mismatched placeholders (" + e.getMessage() + "): " + result, e);
        }
        return result;
    }

    /**
     * Returns the SQL text that replaces the placeholder of a condition-valued raw binding, appending a nested raw
     * subquery's own bindings to {@code valueBindings}.
     *
     * @param binding the condition-valued binding
     * @param index the binding's position, for error messages
     * @param valueBindings the remaining value bindings collected so far
     * @return the text to write in place of the placeholder
     * @throws IllegalArgumentException if {@code binding} cannot be inlined
     */
    private static String inlineText(final Condition binding, final int index, final List<Object> valueBindings) {
        if (binding instanceof final SqlExpression expr) {
            final String literal = validateScalarExpression(expr, "Raw subquery binding parameters[" + index + "]");

            // ParsedSql counts markers only for recognized statements. Inspect each expression in a SELECT
            // context before splicing it, so an extra marker cannot offset a missing one in the combined SQL.
            if ((literal.indexOf('?') >= 0 || literal.indexOf(':') >= 0 || literal.contains("#{"))
                    && ParsedSql.parse("SELECT " + literal).parameterCount() > 0) {
                throw new IllegalArgumentException("Raw subquery binding parameters[" + index + "] is a SqlExpression containing parameter markers (" + literal
                        + "), which would have no binding; write the placeholder into the SQL text instead");
            }

            return QueryUtil.terminateLineComment(literal);
        }

        if (binding.getClass() == SubQuery.class && ((SubQuery) binding).sql != null) {
            final SubQuery subQuery = (SubQuery) binding;
            QueryUtil.appendBindings(valueBindings, subQuery.rawParameters);

            return SK.PARENTHESIS_L + QueryUtil.terminateLineComment(subQuery.sql) + SK.PARENTHESIS_R;
        }

        throw new IllegalArgumentException("Raw subquery binding parameters[" + index + "] must be a bind value, a SqlExpression or a raw SubQuery, not "
                + describeForMessage(binding) + ": its SQL depends on the enclosing builder's naming or parameter policy");
    }

    /**
     * Returns {@code true} if {@code first} directly followed by {@code second} would fuse across a placeholder boundary
     * into a {@code --}/{@code //}/{@code /*} comment opener, a {@code :name}/{@code #{...}} parameter marker (for example
     * {@code arr[:?]} with {@code SqlExpression.of("upperBound")}), or a doubled-quote escape that merges two delimited
     * tokens into one ({@code ?"total"} with {@code SqlExpression.of("\"a\"")}).
     */
    private static boolean fusesIntoSyntaxToken(final char first, final char second) {
        // ParsedSql starts a ':name' at any Unicode identifier start (letter numbers such as U+2160 included), and a
        // surrogate may begin a supplementary-plane letter: a space there is harmless when it does not.
        // "a""total" is the single identifier a"total, and 'x''a' the single literal x'a.
        return (first == '-' && second == '-') || (first == '/' && (second == '*' || second == '/'))
                || (first == ':' && (second == '_' || second == '$' || Character.isUnicodeIdentifierStart(second) || Character.isSurrogate(second)))
                || (first == '#' && second == '{') || (first == second && (first == '\'' || first == '"' || first == '`'));
    }

    /**
     * Builds a fresh defensive copy of the stored raw bindings on read when {@link #rebuildParametersPerCall}
     * is {@code true}: arrays are deep-copied and {@code Date}/{@code Calendar} values cloned via
     * {@link #snapshotMutableValue(Object)}; every other binding is kept by reference.
     *
     * @param bindings the stored raw bindings in placeholder order (never {@code null})
     * @return an immutable list of defensively copied bindings
     */
    private static ImmutableList<Object> snapshotRawParameters(final List<Object> bindings) {
        if (bindings.isEmpty()) {
            return ImmutableList.empty();
        }

        final List<Object> snapshot = new ArrayList<>(bindings.size());

        for (final Object binding : bindings) {
            snapshot.add(snapshotMutableValue(binding));
        }

        return ImmutableList.wrap(snapshot);
    }

    /**
     * Checks the raw SQL against its positional bindings.
     *
     * @param sql the non-blank raw SQL to inspect
     * @param parameters the non-null binding snapshot
     * @throws IllegalArgumentException if SQL placeholder syntax is malformed, named or MyBatis placeholders
     *         are present (also in text {@link ParsedSql} does not recognize as a data operation statement), the text is
     *         not a statement ParsedSql recognizes as a data operation (a query or DML statement) yet contains a {@code ?}
     *         outside quoted or dollar-quoted text and comments (under this class's scan or once embedded in a query),
     *         a {@code ?} is commented out under only one of the flat and
     *         nesting readings of block comments, a {@code ?} sits on a line after a {@code #} that {@link ParsedSql} cannot
     *         classify as a MySQL comment or a PostgreSQL XOR operator, or the positional placeholder count differs from the
     *         binding count
     */
    private static void validateRawBindings(final String sql, final Collection<?> parameters) {
        // ParsedSql supplies the project's quote/comment-aware placeholder scan and also distinguishes
        // PostgreSQL JSON question-mark operators from JDBC parameters.
        final ParsedSql parsedSql = ParsedSql.parse(sql);

        if (!parsedSql.namedParameters().isEmpty()) {
            throw new IllegalArgumentException("Raw subqueries support positional '?' bindings only; named and MyBatis placeholders are not supported");
        }

        // Unrecognized text gets no marker scan until embedded in a query. Parse it once with
        // that context, keeping any diagnostics (e.g. ambiguous '#' lines) from ParsedSql.
        if (!parsedSql.isDataOperation() && (sql.indexOf('?') >= 0 || sql.indexOf(':') >= 0 || sql.contains("#{"))) {
            final ParsedSql embedded = ParsedSql.parse("SELECT " + sql);
            if (!embedded.namedParameters().isEmpty()) {
                throw new IllegalArgumentException(
                        "Raw subqueries support positional '?' bindings only; named and MyBatis placeholders are not supported: " + sql);
            }
            // Either reading can see a positional marker the other misses, e.g. after [O'Brien].
            if (embedded.parameterCount() > 0 || sql.indexOf('?') >= 0 && hasUnquotedQuestionMarkOutsideComments(sql)) {
                throw new IllegalArgumentException("Raw subquery text is not a recognized query (such as SELECT, WITH, VALUES or TABLE),"
                        + " so its '?' placeholders cannot be validated against the bindings: " + sql);
            }
        }

        // ParsedSql preserves complete nested comments. Databases that stop at the first closing delimiter
        // can see different bindings, e.g. "/* a /* b */ -- */ ?" hides the marker only under that reading.
        // Reject the ambiguity before matching the supplied positional values.
        if (sql.indexOf('?') >= 0 && sql.indexOf("/*") != sql.lastIndexOf("/*") && placeholderPositionsDependOnCommentNesting(sql)) {
            throw new IllegalArgumentException("Raw subquery text whose '?' placeholders depend on whether block comments nest"
                    + " (as in PostgreSQL, SQL Server and H2, but not MySQL or Oracle) cannot be validated against the bindings: " + sql);
        }

        if (parsedSql.parameterCount() != parameters.size()) {
            throw new IllegalArgumentException(
                    "Raw subquery placeholder count (" + parsedSql.parameterCount() + ") does not match binding count (" + parameters.size() + ")");
        }
    }

    /**
     * Returns whether {@code sql} holds a {@code ?} outside quoted text (including Oracle {@code q} and {@code nq}
     * literals), dollar-quoted strings ({@code $$?$$} or
     * {@code $tag$?$tag$}, wherever the builders read an opener: {@code [$$?$$]} is a DuckDB list, but the {@code $} of
     * {@code x$$} continues a name) and {@code --} or block comments, in one
     * linear pass. The check must fail closed, so a {@code ?} counts if it is outside under either escape reading of
     * {@code '...'} and {@code "..."} (doubled quotes only, or backslash escapes as well); a line comment ends at a CR as
     * well as an LF; a block comment ends at its first closer; an unterminated dollar quote hides nothing; and
     * {@code --} is also checked under MySQL's rule (only starting a comment when followed by ASCII whitespace,
     * control/DEL, or EOF). A {@code #}
     * is as often a SQL Server temporary table as a MySQL comment, so it starts a comment only where the tokenizer's
     * context-aware reading drops the text after it ({@code "FROM t SELECT a # ?"}, but not {@code "FROM #t SELECT ?"}).
     * Bracketed identifiers are not recognized, so a quote or comment opener inside one ({@code [O'Brien]}) can hide a
     * later {@code ?} from this scan; the caller also checks the embedded reading for that.
     *
     * @param sql the raw text, which ParsedSql does not recognize as a query
     * @return {@code true} if an unquoted, uncommented {@code ?} is present
     */
    private static boolean hasUnquotedQuestionMarkOutsideComments(final String sql) {
        final int[] droppedRanges = sql.indexOf('#') >= 0 ? droppedTextRanges(sql) : null;
        final boolean hasBackslash = sql.indexOf('\\') >= 0;
        final boolean hasDoubleDash = sql.indexOf("--") >= 0;

        if (scanUnquotedQuestionMarks(sql, false, false, false, false, true, droppedRanges, null)) {
            return true;
        }

        if (hasDoubleDash && scanUnquotedQuestionMarks(sql, false, false, true, false, true, droppedRanges, null)) {
            return true;
        }

        if (!hasBackslash) {
            return false;
        }

        return scanUnquotedQuestionMarks(sql, true, false, false, false, true, droppedRanges, null)
                || (hasDoubleDash && scanUnquotedQuestionMarks(sql, true, false, true, false, true, droppedRanges, null));
    }

    /**
     * Returns whether the positions of {@code ?} outside quoted text and comments differ between
     * flat and nested block comments under any supported quote-escape, MySQL dash-comment, lone-CR
     * line-ending, or MySQL hash-comment dialect reading (for example Oracle flat comments without
     * {@code #} comments, MySQL flat comments where {@code --?} is not a comment and {@code #}/{@code --}
     * end only at LF, or PostgreSQL nested comments).
     * Bracketed identifiers are deliberately not treated as opaque: a standalone {@code [...]} can also be a DuckDB list
     * whose comments are real, so a {@code /*} inside {@code [a/*b]} counts as an opener and such text is rejected
     * (fail closed) even though bracket-identifier dialects see no ambiguity.
     *
     * @param sql the raw text
     * @return {@code true} if flat and nested block-comment readings disagree on any {@code ?}
     */
    private static boolean placeholderPositionsDependOnCommentNesting(final String sql) {
        final boolean hasHash = sql.indexOf('#') >= 0;
        final boolean hasBackslash = sql.indexOf('\\') >= 0;
        final boolean hasDoubleDash = sql.indexOf("--") >= 0;
        final boolean hasCr = sql.indexOf('\r') >= 0;
        final IntList flat = new IntList();
        final IntList nested = new IntList();

        // Check both without hash comments (Oracle/PostgreSQL/SQL Server) and with MySQL hash comments
        // (treating every unquoted '#' as a line comment ending only at '\n' so FROM/JOIN #temp heuristics
        // cannot blind nested-comment detection, while an outer #temp hides the same suffix in both passes).
        for (int hashMode = 0; hashMode < (hasHash ? 2 : 1); hashMode++) {
            final boolean allHashComments = hashMode == 1;

            for (int dashMode = 0; dashMode < (hasDoubleDash ? 2 : 1); dashMode++) {
                final boolean mysqlDashComments = dashMode == 1;

                // When '\r' is present, check both CR-ending line comments and LF-only line comments (MySQL/SQLite/MariaDB).
                for (int crMode = 0; crMode < (hasCr ? 2 : 1); crMode++) {
                    final boolean crEndsLineComment = crMode == 0;

                    if (flatAndNestedPlaceholderPositionsDiffer(sql, false, mysqlDashComments, allHashComments, crEndsLineComment, flat, nested)) {
                        return true;
                    }

                    if (hasBackslash
                            && flatAndNestedPlaceholderPositionsDiffer(sql, true, mysqlDashComments, allHashComments, crEndsLineComment, flat, nested)) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    private static boolean flatAndNestedPlaceholderPositionsDiffer(final String sql, final boolean backslashEscapes, final boolean mysqlDashComments,
            final boolean allHashComments, final boolean crEndsLineComment, final IntList flat, final IntList nested) {
        flat.clear();
        nested.clear();
        // In "/* outer /* inner */ ? -- */ ?" each reading exposes one marker, at a different offset.
        scanUnquotedQuestionMarks(sql, backslashEscapes, false, mysqlDashComments, allHashComments, crEndsLineComment, null, flat);
        scanUnquotedQuestionMarks(sql, backslashEscapes, true, mysqlDashComments, allHashComments, crEndsLineComment, null, nested);
        return !flat.equals(nested);
    }

    /**
     * The source ranges the cursor skips (contiguous whitespace and comment spans), as {@code [start0, end0, start1, end1, ...]}
     * in ascending order. Used by {@link #scanUnquotedQuestionMarks} solely to determine whether a {@code '#'} was
     * classified as a hash comment by the tokenizer (the scanner itself stops each hash comment at the end of its line).
     */
    private static int[] droppedTextRanges(final String sql) {
        final IntList ranges = new IntList();
        final SqlParser.TokenCursor cursor = SqlParser.cursor(sql);
        int previousEnd = 0;

        while (cursor.next()) {
            if (cursor.startIndex() > previousEnd) {
                ranges.add(previousEnd);
                ranges.add(cursor.startIndex());
            }

            previousEnd = cursor.endIndex();
        }

        if (previousEnd < sql.length()) {
            ranges.add(previousEnd);
            ranges.add(sql.length());
        }

        return ranges.toArray();
    }

    /**
     * Finds the {@code ?} of {@link #hasUnquotedQuestionMarkOutsideComments(String)} under one escape reading,
     * one dash-comment reading, and one reading of block comments.
     *
     * @param sql the raw SQL being checked
     * @param backslashEscapes whether backslashes escape characters in ordinary single and double quotes
     * @param nestedComments whether a {@code /*} inside a block comment opens a nested level that needs its own closer
     * @param mysqlDashComments whether {@code --} starts a line comment only when followed by ASCII whitespace/control or EOF (MySQL)
     * @param allHashComments whether every unquoted {@code #} outside MyBatis markers starts a line comment (MySQL/MariaDB)
     * @param crEndsLineComment whether a lone {@code '\r'} ends a line comment ({@code false} for MySQL/SQLite)
     * @param droppedRanges the tokenizer's dropped ranges (see {@link #droppedTextRanges(String)}), or {@code null} when
     *        {@code #} comments are disabled or handled by {@code allHashComments}
     * @param offsets an empty list to receive the offsets, or {@code null} to stop at the first match
     * @return whether a visible question mark was found
     */
    private static boolean scanUnquotedQuestionMarks(final String sql, final boolean backslashEscapes, final boolean nestedComments,
            final boolean mysqlDashComments, final boolean allHashComments, final boolean crEndsLineComment, final int[] droppedRanges, final IntList offsets) {
        int droppedRange = 0;
        final QueryUtil.QuotedRegions quotes = new QueryUtil.QuotedRegions(sql);
        DollarQuoteEnds dollarQuotes = null;
        boolean oracleQuotes = true;

        for (int i = 0, len = sql.length(); i < len; i++) {
            final char ch = sql.charAt(i);

            if (ch == '?') {
                if (offsets == null) {
                    return true;
                }
                offsets.add(i);
            } else if (ch == '#' && (allHashComments || droppedRanges != null)) {
                if (allHashComments) {
                    // MySQL '#' line comments terminate only at '\n' (or CR when crEndsLineComment is set for parity).
                    while (i + 1 < len && sql.charAt(i + 1) != '\n' && (!crEndsLineComment || sql.charAt(i + 1) != '\r')) {
                        i++;
                    }
                } else {
                    while (droppedRange < droppedRanges.length && droppedRanges[droppedRange + 1] <= i) {
                        droppedRange += 2;
                    }

                    if (droppedRange < droppedRanges.length && droppedRanges[droppedRange] <= i) {
                        // The tokenizer dropped this '#' as a hash comment; advance only to the end of its line
                        // so a following line's "--?" or nested "/*" is still scanned under the current pass's dialect flags.
                        while (i + 1 < len && sql.charAt(i + 1) != '\n' && (!crEndsLineComment || sql.charAt(i + 1) != '\r')) {
                            i++;
                        }
                    }
                }
            } else if (ch == '\'' || ch == '"' || ch == '`') {
                final int close = quotes.closingIndex(i, backslashEscapes && ch != '`', oracleQuotes);
                if (close == len && ch == '\'' && oracleQuotes) {
                    // An unfinished non-word-delimiter Oracle quote with a contraction (such as q'[can't ...)
                    // can still be an ordinary quoted string on non-Oracle databases; retry once without Oracle quotes.
                    oracleQuotes = false;
                    i--;
                } else {
                    i = close;
                }
            } else if (ch == '$') {
                if (dollarQuotes == null) {
                    dollarQuotes = new DollarQuoteEnds(sql);
                }

                final int end = dollarQuotes.end(i);

                if (end > 0) {
                    i = end - 1;
                }
            } else if (ch == '-' && i + 1 < len && sql.charAt(i + 1) == '-'
                    && (!mysqlDashComments || i + 2 >= len || sql.charAt(i + 2) <= ' ' || sql.charAt(i + 2) == '\u007F')) {
                while (i + 1 < len && sql.charAt(i + 1) != '\n' && (!crEndsLineComment || sql.charAt(i + 1) != '\r')) {
                    i++;
                }
            } else if (ch == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                final int closer = nestedComments ? QueryUtil.nestedBlockCommentEnd(sql, i + 2) : sql.indexOf("*/", i + 2);

                if (closer < 0) {
                    break; // an unterminated block comment holds the rest of the text
                }

                i = closer + 1;
            }
        }

        return offsets != null && !offsets.isEmpty();
    }

    /**
     * {@link QueryUtil#dollarQuoteEnd(String, int)} for one scan of {@code sql}, linear over many distinct unterminated tags.
     * Every unterminated tag would otherwise search to the end of the text ({@code $t0$ $t1$ ... $tN$} is quadratic). After
     * the first failed search, the last start of every span between consecutive {@code $} characters that can spell a tag
     * is indexed (a tag body holds no {@code $}, so each occurrence of a tag is such a span); a tag with no later
     * occurrence cannot be closed, so its search is skipped. The result is the same as the uncached call's, except that an
     * unterminated quote may report {@code 0} instead of {@code -1}; both mean that nothing is hidden.
     */
    private static final class DollarQuoteEnds {
        private final String sql;
        private Map<String, Integer> lastTagStarts;

        DollarQuoteEnds(final String sql) {
            this.sql = sql;
        }

        int end(final int index) {
            if (lastTagStarts != null) {
                final int tagEnd = sql.indexOf('$', index + 1);

                // A tag occurrence after this one is required for a closer; without one, the quote (if any) is unterminated.
                if (tagEnd < 0 || !canSpellDollarQuoteTagBody(sql, index + 1, tagEnd)
                        || lastTagStarts.getOrDefault(sql.substring(index, tagEnd + 1), -1) <= tagEnd) {
                    return 0;
                }
            }

            final int end = QueryUtil.dollarQuoteEnd(sql, index);

            if (end < 0 && lastTagStarts == null) {
                lastTagStarts = indexTagSpans(sql);
            }

            return end;
        }

        private static Map<String, Integer> indexTagSpans(final String sql) {
            final Map<String, Integer> result = new HashMap<>();

            for (int i = sql.indexOf('$'), j; i >= 0; i = j) {
                j = sql.indexOf('$', i + 1);

                if (j < 0) {
                    break;
                }

                if (canSpellDollarQuoteTagBody(sql, i + 1, j)) {
                    result.put(sql.substring(i, j + 1), i);
                }
            }

            return result;
        }

        // A superset of PostgreSQL's tag characters (ASCII letters and digits, '_', and any non-ASCII character), so no
        // real tag is left out of the index.
        private static boolean canSpellDollarQuoteTagBody(final String sql, final int start, final int end) {
            for (int k = start; k < end; k++) {
                final char ch = sql.charAt(k);

                if (ch < 0x80 && ch != '_' && !(ch >= 'a' && ch <= 'z') && !(ch >= 'A' && ch <= 'Z') && !(ch >= '0' && ch <= '9')) {
                    return false;
                }
            }

            return true;
        }
    }

    /**
     * Normalizes an optional structured-subquery filter.
     *
     * @param cond the optional trailing condition
     * @return the clause or normalized predicate, or null for an absent filter
     * @throws IllegalArgumentException if a Criteria carries a SELECT modifier, a raw clause contains only comments
     *         or has an unterminated block comment, the filter has a null operator or is a join connector, a quantified
     *         operand or a standalone SubQuery, or a predicate contains a nested clause, Criteria or another non-predicate component
     */
    private static Condition normalizeCondition(final Condition cond) {
        if (cond == null) {
            return null;
        }

        final Operator op = cond.operator();
        if (op == null) {
            throw new IllegalArgumentException("A subquery filter must not have a null operator: " + typeName(cond));
        }

        // Check the role before interpreting raw text. A clause keyword or an empty literal
        // cannot turn a join connector or a quantified operand into a valid filter.
        if (isOnOrUsing(op) || cond instanceof On || cond instanceof Using) {
            throw new IllegalArgumentException("ON/USING conditions are not valid subquery filters");
        }
        if (isQuantifiedSubQueryOperator(op) || cond instanceof AbstractQuantifiedSubQuery || cond instanceof SubQuery) {
            throw invalidFilter(typeName(cond));
        }

        if (cond instanceof final Criteria criteria) {
            if (!Strings.isBlank(criteria.selectModifier())) {
                throw new IllegalArgumentException("Subquery criteria cannot include a SELECT modifier");
            }

            return criteria.conditions().isEmpty() ? null : criteria;
        }

        Condition predicate = cond;

        if (cond instanceof final SqlExpression expr) {
            // Classify the literal once and snapshot non-exact subclasses so rendering always emits the validated text.
            final String literal = expr.literal();
            if (isBlankOrControlOrSpace(literal)) {
                return null;
            }

            final int kind = classifyPredicateLiteral(literal);
            if (kind == SQL_EXPR_ON_OR_USING) {
                throw new IllegalArgumentException("ON/USING conditions are not valid subquery filters");
            }
            final SqlExpression captured = expr.getClass() == SqlExpression.class ? expr : SqlExpression.of(literal);
            if (kind == SQL_EXPR_CLAUSE) {
                if (QueryUtil.hasUnterminatedBlockComment(literal) || QueryUtil.hasExecutableCommentHidingDelimiter(literal)) {
                    throw new IllegalArgumentException("Subquery clause must not contain " + unterminatedBlockCommentDefect(literal) + ": " + literal);
                }
                return captured;
            }
            // Reject a SqlExpression subclass whose overridden operator() claims a clause operator when its literal
            // does not begin with a clause keyword (otherwise snapshotting to SqlExpression.of(literal) would drop
            // both the operator and WHERE keyword, emitting invalid SQL).
            if (isClause(op) || kind != SQL_EXPR_VALID) {
                throw invalidFilter(typeName(cond) + " \"" + literal + "\"");
            }
            predicate = captured;
        } else if (isClause(op)) {
            // Enforce operator-to-clause-type matching, AbstractSetOperation.subQuery() consistency, and current
            // operand/join validation (matching Criteria.validateCriteriaCondition) so mismatched Clause subclasses
            // (e.g. a Limit spoofing Operator.WHERE) cannot bypass set-operation isolation or clause validation.
            if (Criteria.expectedCriteriaConditionType(op) != null) {
                Criteria.validateCriteriaCondition(cond, op);
                return cond;
            }
            if (cond instanceof final Clause clause && !(cond instanceof Where || cond instanceof GroupBy || cond instanceof Having || cond instanceof OrderBy
                    || cond instanceof Limit || cond instanceof AbstractSetOperation)) {
                clause.validateCurrentOperand(op, clause.condition());
                return cond;
            }
            throw invalidFilter(describeForMessage(cond));
        } else if (containsNonPredicateComponent(cond)) {
            throw invalidFilter(describeForMessage(cond));
        }

        return new Where(predicate, true);
    }

    private static IllegalArgumentException invalidFilter(final String description) {
        return new IllegalArgumentException("A subquery filter must be a complete predicate, a clause, or a Criteria: " + description);
    }

    /**
     * Returns the trailing condition or clause for this structured subquery. A predicate supplied to a
     * constructor is normalized to a {@link Where}; an explicitly supplied clause or non-empty
     * {@link Criteria} is retained. Raw SQL subqueries, builder-backed snapshots, and structured
     * subqueries without clauses return {@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Structured subquery with condition
     * Condition activeCondition = Filters.equal("active", true);
     * SubQuery subQuery = new SubQuery("users", Arrays.asList("id"), activeCondition);
     * Condition condition = subQuery.condition();
     * // Returns the wrapped WHERE condition: WHERE active = true
     *
     * // Raw SQL subquery returns null for condition()
     * SubQuery rawQuery = new SubQuery("SELECT id FROM users WHERE active = true");
     * Condition rawCondition = rawQuery.condition();
     * // Returns: null
     * }</pre>
     *
     * @return the normalized condition/clause, or {@code null} if none or for a raw SQL or builder-backed subquery
     */
    public Condition condition() {
        return condition;
    }

    /**
     * Returns this subquery's parameter values. Structured subqueries collect them from their condition;
     * raw subqueries return their captured positional bindings, and builder-backed snapshots retain
     * the values captured from their source builder.
     * For a structured subquery the condition's own {@code parameters()} list is returned (this class neither
     * memoizes nor copies it): a condition without mutable values may hand out the same memoized list on every call
     * (a simple comparison does), while mutable parameter values such as arrays or {@code Date}s come from the
     * condition's own per-call defensive copies and are never shared between callers. Raw and builder-backed bindings were snapshotted at construction
     * (see {@link #SubQuery(String, java.util.Collection)} and {@link SqlBuilder#toSubQuery()}); when any of them is an array, {@code Date}, or
     * {@code Calendar}, a fresh list holding fresh defensive copies of those bindings is built on every call,
     * so mutating a returned element never affects this subquery or a later call. Builder-backed snapshots also
     * give each parent its own copies of these mutable bindings. Defensive copies include nested arrays, dates
     * and calendars at every depth. All other values remain shared by reference.
     * Raw and builder-backed subqueries without these mutable binding types return the same immutable list each time.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Structured subquery: parameters are collected from the condition (in order)
     * Condition cond = Filters.and(Filters.equal("status", "active"), Filters.between("age", 18, 65));
     * SubQuery structured = Filters.subQuery("users", Arrays.asList("id"), cond);
     * List<Object> params = structured.parameters();
     * // returns ["active", 18, 65]
     *
     * // Raw SQL subquery with positional bindings
     * SubQuery raw = Filters.subQuery("SELECT id FROM users WHERE status = ?", Arrays.asList("active"));
     * List<Object> rawParams = raw.parameters();
     * // returns ["active"] (immutable)
     *
     * // Structured subquery without a condition: empty
     * SubQuery noCond = Filters.subQuery("users", Arrays.asList("id"), (Condition) null);
     * List<Object> noCondParams = noCond.parameters();
     * // returns [] (empty immutable list)
     *
     * // Builder-backed snapshot: parameters from the source builder are retained
     * SubQuery built = PSC.select("id")
     *     .from("users")
     *     .where(Filters.equal("status", "active"))
     *     .toSubQuery();
     * List<Object> builtParams = built.parameters();
     * // returns ["active"]
     * }</pre>
     *
     * @return an immutable list of parameter values (array/{@code Date}/{@code Calendar} bindings are
     *         defensive copies), or an empty immutable list when none were captured
     */
    @Override
    public ImmutableList<Object> parameters() {
        if (sql == null) {
            return condition == null ? ImmutableList.empty() : condition.parameters();
        }

        if (rebuildParametersPerCall) {
            return snapshotRawParameters(rawParameters);
        }

        ImmutableList<Object> view = cachedRawParametersView;
        if (view == null) {
            view = rawParameters.isEmpty() ? ImmutableList.empty() : ImmutableList.wrap(rawParameters);
            cachedRawParametersView = view;
        }
        return view;
    }

    /**
     * Appends this subquery's bound parameters to {@code out}, recursing into a structured subquery's
     * condition via {@link #appendParametersOf(Condition, List)} to avoid intermediate parameter list copies.
     *
     * @param out the list to append to (must not be {@code null})
     */
    @Override
    protected void appendParametersTo(final List<Object> out) {
        if (sql == null) {
            appendParametersOf(condition, out);
            return;
        }

        if (rebuildParametersPerCall) {
            for (final Object binding : rawParameters) {
                out.add(snapshotMutableValue(binding));
            }
        } else {
            QueryUtil.appendBindings(out, rawParameters);
        }
    }

    /**
     * Converts this subquery to its SQL representation.
     *
     * <p>For raw SQL subqueries and builder-backed snapshots, returns the stored SQL as-is (the
     * {@code namingPolicy} is ignored because builder-backed SQL was already rendered by its source builder).
     * For structured subqueries, generates a {@code SELECT [props] FROM [entity] [condition-or-clauses]}
     * statement, applying the naming policy to property names, the entity/table name, and to
     * the trailing condition or clauses. A select item has only its identifiers converted, the way a query
     * builder renders the same item minus the builder's table-alias prefix and the column alias it generates
     * ({@code AS "firstName"}): string literals, parameter markers,
     * delimited identifiers, function names, recognised (upper-case) SQL keywords and tokens that do not start
     * with a Unicode identifier start or {@code _} (numbers such as {@code 2faCode}, dollar-quoted strings such as
     * {@code $$text$$}) are kept as written ({@code COUNT(*) AS cnt}, {@code 'HelloWorld' AS s},
     * {@code CURRENT_TIMESTAMP AS ts}).
     * An alias is kept as written as well: one after {@code AS} ({@code firstName AS fn}), and an implicit one
     * when the item is exactly a name (bare, delimited or dot-qualified), whitespace and a bare alias
     * ({@code firstName fn}, {@code [firstName] fn}, {@code acc.firstName fn}; a query builder, which expects
     * {@code AS}, instead converts such a trailing word like an identifier), unless that name is a SQL keyword
     * in any case ({@code distinct userId} is a modifier and a column). After any other expression, a subscript
     * ({@code ids[1]}) or an array constructor ({@code ARRAY[1, 2]}) included, a trailing word is converted like an
     * identifier, as the builders do ({@code COUNT(*) myCount} renders as {@code COUNT(*) my_count} under
     * {@code SNAKE_CASE}). Projection comments are kept under {@code NO_CHANGE} and generally stripped during
     * conversion. Explicit column mappings apply in both cases, including when a comment contains {@code #}.
     * A named table with an alias uses {@link QueryUtil#convertPropName(String, NamingPolicy)}.
     * A qualified temporary table and its alias are converted
     * independently, so {@code tempdb..#recentOrders ro} becomes {@code tempdb..#recent_orders ro} under
     * {@code SNAKE_CASE}. Text containing a temporary table name or an ambiguous
     * {@code #} comment follows the identifier rules described there. Trailing line comments in a projection or table fragment
     * are terminated with a newline before generated separators or clauses are appended.</p>
     *
     * <p>This direct rendering is intended for diagnostics. For an entity-class subquery, table
     * metadata and explicit column mappings are applied to the SELECT list, also to a property inside an
     * expression ({@code max(emailAddress)}) or qualified with the entity's table alias ({@code p.emailAddress});
     * as in the query builders, a mapped column name written in place of its property ({@code EMAIL} for
     * {@code @Column("EMAIL")}) is kept as that column. Trailing conditions receive only the naming policy.
     * Render the subquery through a {@link SqlBuilder}
     * when condition identifiers must also resolve against entity column mappings.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Raw SQL subquery: SQL returned as-is, naming policy is ignored
     * SubQuery raw = Filters.subQuery("SELECT user_id FROM users");
     * String rawStr = raw.toSql(NamingPolicy.SNAKE_CASE);
     * // returns "SELECT user_id FROM users"
     *
     * // Structured subquery with NO_CHANGE: names rendered verbatim
     * SubQuery sq = Filters.subQuery("users", Arrays.asList("id", "name"), Filters.equal("status", "active"));
     * String s1 = sq.toSql(NamingPolicy.NO_CHANGE);
     * // returns "SELECT id, name FROM users WHERE status = 'active'"
     *
     * // Structured subquery with SNAKE_CASE: props, entity, and condition are all converted
     * SubQuery sq2 = Filters.subQuery("userAccount", Arrays.asList("firstName", "lastName"),
     *                                 Filters.equal("isActive", true));
     * String s2 = sq2.toSql(NamingPolicy.SNAKE_CASE);
     * // returns "SELECT first_name, last_name FROM user_account WHERE is_active = true"
     *
     * // null naming policy behaves like NO_CHANGE
     * SubQuery sq3 = Filters.subQuery("users", Arrays.asList("id"), (Condition) null);
     * String s3 = sq3.toSql((NamingPolicy) null);
     * // returns "SELECT id FROM users"
     * }</pre>
     *
     * @param namingPolicy the naming policy to apply; if {@code null},
     *            {@link com.landawn.abacus.util.NamingPolicy#NO_CHANGE} is used
     * @return SQL representation of the subquery
     * @throws IllegalArgumentException if this is a structured subquery whose entity class is not a valid entity
     *         bean class, or if rendering its trailing condition rejects one of its values (for example a
     *         {@code NaN} or infinite {@link Float}/{@link Double})
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        if (sql == null) {
            final NamingPolicy effectiveNamingPolicy = namingPolicy == null ? NamingPolicy.NO_CHANGE : namingPolicy;
            final Map<String, ColumnInfo> columnInfoMap = entityClass == null ? null : QueryUtil.propToColumnInfoMap(entityClass, effectiveNamingPolicy);
            final String tableAlias = entityClass == null ? null : QueryUtil.tableAlias(entityClass);
            final StringBuilder sb = Objectory.createStringBuilder();

            try {
                sb.append(SK.SELECT);
                sb.append(_SPACE);

                int i = 0;

                if (propNames != null && !propNames.isEmpty()) {
                    for (final String propName : propNames) {
                        if (i++ > 0) {
                            sb.append(COMMA_SPACE);
                        }

                        sb.append(QueryUtil.terminateLineComment(renderSelectItem(propName, tableAlias, columnInfoMap, effectiveNamingPolicy)));
                    }
                } else {
                    sb.append("*");
                }

                // Guard against default (Kryo) state where entityName/entityClass are null:
                // skip the FROM clause entirely instead of rendering "FROM null".
                if (entityClass != null) {
                    sb.append(_SPACE);
                    sb.append(SK.FROM);
                    sb.append(_SPACE);
                    sb.append(QueryUtil.terminateLineComment(QueryUtil.tableNameAndAlias(entityClass, effectiveNamingPolicy)));
                } else if (!Strings.isEmpty(entityName)) {
                    sb.append(_SPACE);
                    sb.append(SK.FROM);
                    sb.append(_SPACE);
                    sb.append(QueryUtil.terminateLineComment(renderTableReference(entityName, effectiveNamingPolicy)));
                }

                if (condition != null) {
                    // A Criteria already emits a leading space before each of its clauses, so only add
                    // the separator when the rendered condition does not start with one.
                    final String conditionSql = condition.toSql(effectiveNamingPolicy);

                    if (Strings.isNotEmpty(conditionSql)) {
                        if (conditionSql.charAt(0) != _SPACE) {
                            sb.append(_SPACE);
                        }

                        sb.append(conditionSql);
                    }
                }

                return sb.toString();
            } finally {
                Objectory.recycle(sb);
            }

        } else {
            return sql;
        }
    }

    /**
     * Generates the hash code for this subquery.
     * The base hash incorporates the stored SQL string, entity name, entity class, property names,
     * condition and captured bindings. Specialized builder-backed snapshots additionally incorporate their
     * SQL policy and placeholder metadata.
     * It is recomputed on every call because a structured subquery condition may contain retained
     * mutable parameter values; caching would preserve a stale transitive hash. Captured raw bindings
     * are hashed by content, including nested array elements, consistently with {@link #equals(Object)}.
     * Because array/{@code Date}/{@code Calendar} bindings were snapshotted at
     * construction, the hash is stable even if the caller later mutates the originals.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Equal subqueries produce equal hash codes
     * SubQuery a = Filters.subQuery("SELECT id FROM users");
     * SubQuery b = Filters.subQuery("SELECT id FROM users");
     * boolean sameHash = a.hashCode() == b.hashCode();
     * // returns true
     * }</pre>
     *
     * @return hash code based on SQL, entity name/class, properties, condition, and captured raw bindings
     */
    @Override
    public int hashCode() {
        int h = 17;
        h = (h * 31) + ((sql == null) ? 0 : sql.hashCode());
        h = (h * 31) + ((entityName == null) ? 0 : entityName.hashCode());
        h = (h * 31) + ((entityClass == null) ? 0 : entityClass.hashCode());
        h = (h * 31) + ((propNames == null) ? 0 : propNames.hashCode());
        h = (h * 31) + ((condition == null) ? 0 : condition.hashCode());
        h = (h * 31) + operandHash(rawParameters, 1);

        return h == 0 ? 1 : h;
    }

    /**
     * Checks if this subquery is equal to another object.
     * Two subqueries are equal only when they have the exact same runtime class and all of their identity
     * fields are equal: the entity name, the entity class, the selected properties, the stored SQL string,
     * the condition, and captured raw bindings. Raw bindings are compared by content (array bindings
     * element-wise at every depth, other bindings through their own {@code equals}).
     * Since array/{@code Date}/{@code Calendar} bindings are snapshotted at construction, the result does not
     * change when the caller later mutates the originals.
     * Builder-backed snapshots additionally compare their SQL policy and placeholder metadata. The entity name
     * participates even for raw-SQL subqueries, so two raw subqueries are equal only when both their
     * SQL and their entity name match.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Same raw SQL: equal
     * SubQuery a = Filters.subQuery("SELECT id FROM users");
     * SubQuery b = Filters.subQuery("SELECT id FROM users");
     * boolean eq = a.equals(b);
     * // returns true
     *
     * // Different raw SQL: not equal
     * SubQuery c = Filters.subQuery("SELECT id FROM customers");
     * boolean ne = a.equals(c);
     * // returns false
     *
     * // A class-based subquery is NOT equal to a name-based one, even with the same simple name,
     * // because the entity class is part of identity.
     * SubQuery classBased = Filters.subQuery(Product.class, Arrays.asList("id"), Filters.equal("active", true));
     * SubQuery nameBased = Filters.subQuery("Product", Arrays.asList("id"), Filters.equal("active", true));
     * boolean differ = classBased.equals(nameBased);
     * // returns false
     *
     * // Comparison with null or a different type
     * boolean vsNull = a.equals(null);   // returns false
     * boolean vsString = a.equals("x");  // returns false
     * }</pre>
     *
     * @param obj the object to compare with
     * @return {@code true} if the objects have the same runtime class and identity fields, {@code false} otherwise
     */
    @Override
    public boolean equals(final Object obj) {
        if (this == obj) {
            return true;
        }

        if (obj == null || getClass() != obj.getClass()) {
            return false;
        }

        final SubQuery other = (SubQuery) obj;
        return N.equals(sql, other.sql) && N.equals(entityName, other.entityName) && N.equals(entityClass, other.entityClass)
                && N.equals(propNames, other.propNames) && N.equals(condition, other.condition) && sameOperand(rawParameters, other.rawParameters, 1);
    }
}
