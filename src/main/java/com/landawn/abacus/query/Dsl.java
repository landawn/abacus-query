/*
 * Copyright (C) 2026 HaiYang Li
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
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.query.SqlDialect.SqlPolicy;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.OperationType;
import com.landawn.abacus.util.Strings;
import com.landawn.abacus.util.u.Optional;

/**
 * Entry point for building SQL statements with a fixed {@link SqlDialect}, including its naming,
 * parameter, identifier-quoting, database-product, named-parameter-rendering, and tokenizer settings.
 *
 * <p>
 * DSL stands for domain-specific language; this class provides the statement factories for the SQL DSL.
 * </p>
 *
 * <p>Each predefined constant on this class (e.g. {@link #PSC}, {@link #NSC}, {@link #PAC}) is a
 * {@code Dsl} bound to a specific dialect. Call one of the statement methods &mdash; {@code insert},
 * {@code select}, {@code update}, {@code deleteFrom}, {@code selectCountFrom}, etc. &mdash; to obtain a fresh
 * {@link SqlBuilder} configured for that operation. Dsl instances are immutable and thread-safe when
 * any custom named-parameter handler configured on their {@link SqlDialect} is safe for concurrent invocation; the
 * {@link SqlBuilder} instances they produce are not.</p>
 *
 * <p>The builder checks mapped column expressions when it renders them. If a mapping leaves a
 * quote open under every supported reading of this dialect, {@code selectFrom(...)} throws
 * {@link IllegalArgumentException} for a selected property. A staged {@code select(...)} performs
 * the same check when {@code from(...)} renders its projection.</p>
 */
public final class Dsl {

    /**
     * Parameterized-SQL DSL ({@code ?} placeholders) that leaves property/column names unchanged.
     */
    public static final Dsl PSB = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.NO_CHANGE).sqlPolicy(SqlPolicy.PARAMETERIZED_SQL).build());
    /**
     * Parameterized-SQL DSL ({@code ?} placeholders) with {@code snake_case} naming.
     */
    public static final Dsl PSC = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.SNAKE_CASE).sqlPolicy(SqlPolicy.PARAMETERIZED_SQL).build());
    /**
     * Parameterized-SQL DSL ({@code ?} placeholders) with {@code SCREAMING_SNAKE_CASE} ({@code UPPER_CASE_WITH_UNDERSCORE}) naming.
     */
    public static final Dsl PAC = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.SCREAMING_SNAKE_CASE).sqlPolicy(SqlPolicy.PARAMETERIZED_SQL).build());
    /**
     * Parameterized-SQL DSL ({@code ?} placeholders) with {@code lowerCamelCase} naming.
     */
    public static final Dsl PLC = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.CAMEL_CASE).sqlPolicy(SqlPolicy.PARAMETERIZED_SQL).build());
    /**
     * Named-SQL DSL ({@code :name} placeholders) that leaves property/column names unchanged.
     */
    public static final Dsl NSB = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.NO_CHANGE).sqlPolicy(SqlPolicy.NAMED_SQL).build());
    /**
     * Named-SQL DSL ({@code :name} placeholders) with {@code snake_case} naming.
     */
    public static final Dsl NSC = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.SNAKE_CASE).sqlPolicy(SqlPolicy.NAMED_SQL).build());
    /**
     * Named-SQL DSL ({@code :name} placeholders) with {@code SCREAMING_SNAKE_CASE} ({@code UPPER_CASE_WITH_UNDERSCORE}) naming.
     */
    public static final Dsl NAC = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.SCREAMING_SNAKE_CASE).sqlPolicy(SqlPolicy.NAMED_SQL).build());
    /**
     * Named-SQL DSL ({@code :name} placeholders) with {@code lowerCamelCase} naming.
     */
    public static final Dsl NLC = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.CAMEL_CASE).sqlPolicy(SqlPolicy.NAMED_SQL).build());
    /**
     * Raw-SQL DSL with {@code snake_case} naming; values are inlined as SQL literals rather than parameterized.
     *
     * @deprecated {@link #PSC} or {@link #NSC} is preferred for better security and performance.
     *             Un-parameterized SQL is vulnerable to SQL injection attacks.
     */
    @Deprecated
    public static final Dsl SCSB = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.SNAKE_CASE).sqlPolicy(SqlPolicy.RAW_SQL).build());
    /**
     * Raw-SQL DSL with {@code SCREAMING_SNAKE_CASE} ({@code UPPER_CASE_WITH_UNDERSCORE}) naming; values are inlined as SQL literals rather than parameterized.
     *
     * @deprecated {@link #PAC} or {@link #NAC} is preferred for better security and performance.
     *             Un-parameterized SQL is vulnerable to SQL injection attacks.
     */
    @Deprecated
    public static final Dsl ACSB = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.SCREAMING_SNAKE_CASE).sqlPolicy(SqlPolicy.RAW_SQL).build());
    /**
     * Raw-SQL DSL with {@code lowerCamelCase} naming; values are inlined as SQL literals rather than parameterized.
     *
     * @deprecated {@link #PLC} or {@link #NLC} is preferred for better security and performance.
     *             Un-parameterized SQL is vulnerable to SQL injection attacks.
     */
    @Deprecated
    public static final Dsl LCSB = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.CAMEL_CASE).sqlPolicy(SqlPolicy.RAW_SQL).build());
    /**
     * iBATIS/MyBatis-SQL DSL ({@code #{name}} placeholders) that leaves property/column names unchanged.
     *
     * @deprecated Use {@link #NSB} instead.
     *             Note: Switching from MSB to NSB changes the parameter style from iBATIS ({@code #{param}}) to named ({@code :param}).
     */
    @Deprecated
    public static final Dsl MSB = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.NO_CHANGE).sqlPolicy(SqlPolicy.IBATIS_SQL).build());
    /**
     * iBATIS/MyBatis-SQL DSL ({@code #{name}} placeholders) with {@code snake_case} naming.
     *
     * @deprecated Use {@link #NSC} instead.
     *             Note: Switching from MSC to NSC changes the parameter style from iBATIS ({@code #{param}}) to named ({@code :param}).
     */
    @Deprecated
    public static final Dsl MSC = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.SNAKE_CASE).sqlPolicy(SqlPolicy.IBATIS_SQL).build());
    /**
     * iBATIS/MyBatis-SQL DSL ({@code #{name}} placeholders) with {@code SCREAMING_SNAKE_CASE} ({@code UPPER_CASE_WITH_UNDERSCORE}) naming.
     *
     * @deprecated Use {@link #NAC} instead.
     *             Note: Switching from MAC to NAC changes the parameter style from iBATIS ({@code #{param}}) to named ({@code :param}).
     */
    @Deprecated
    public static final Dsl MAC = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.SCREAMING_SNAKE_CASE).sqlPolicy(SqlPolicy.IBATIS_SQL).build());

    /**
     * iBATIS/MyBatis-SQL DSL ({@code #{name}} placeholders) with {@code lowerCamelCase} naming.
     *
     * @deprecated Use {@link #NLC} instead.
     *             Note: Switching from MLC to NLC changes the parameter style from iBATIS ({@code #{param}}) to named ({@code :param}).
     */
    @Deprecated
    public static final Dsl MLC = new Dsl(SqlDialect.builder().namingPolicy(NamingPolicy.CAMEL_CASE).sqlPolicy(SqlPolicy.IBATIS_SQL).build());

    private static final Map<SqlDialect, Dsl> dslCache = Map.ofEntries( //
            Map.entry(PSB.sqlDialect, PSB), //
            Map.entry(PSC.sqlDialect, PSC), //
            Map.entry(PAC.sqlDialect, PAC), //
            Map.entry(PLC.sqlDialect, PLC), //
            Map.entry(NSB.sqlDialect, NSB), //
            Map.entry(NSC.sqlDialect, NSC), //
            Map.entry(NAC.sqlDialect, NAC), //
            Map.entry(NLC.sqlDialect, NLC), //
            Map.entry(SCSB.sqlDialect, SCSB), //
            Map.entry(ACSB.sqlDialect, ACSB), //
            Map.entry(LCSB.sqlDialect, LCSB), //
            Map.entry(MSB.sqlDialect, MSB), //
            Map.entry(MSC.sqlDialect, MSC), //
            Map.entry(MAC.sqlDialect, MAC), //
            Map.entry(MLC.sqlDialect, MLC));

    /**
     * The complete rendering and tokenizer configuration this DSL is bound to.
     */
    final SqlDialect sqlDialect;

    /**
     * The naming policy applied to property/column names, resolved from {@link #sqlDialect}
     * ({@link NamingPolicy#SNAKE_CASE} when the dialect does not specify one).
     */
    final NamingPolicy namingPolicy;

    /**
     * Creates a {@code Dsl} bound to the given {@link SqlDialect}.
     * Prefer {@link #forDialect(SqlDialect)}, which returns a shared cached instance for the
     * predefined dialect combinations.
     *
     * @param sqlDialect the rendering and tokenizer configuration to bind to (must not be {@code null})
     * @throws IllegalArgumentException if {@code sqlDialect} is {@code null}
     */
    Dsl(final SqlDialect sqlDialect) {
        N.checkArgNotNull(sqlDialect, cs.sqlDialect);
        this.sqlDialect = sqlDialect;
        namingPolicy = sqlDialect.namingPolicy() == null ? NamingPolicy.SNAKE_CASE : sqlDialect.namingPolicy();
    }

    /**
     * Creates a {@code Dsl} bound to the given {@link SqlDialect}, fixing the naming policy and
     * parameter style of every {@link SqlBuilder} it produces.
     *
     * <p>The common dialect combinations are already exposed as predefined constants on
     * {@link Dsl} (for example {@link Dsl#PSC} or {@link Dsl#NSC}); use this
     * factory to obtain a DSL for a combination that is not predefined. The returned {@code Dsl} is
     * immutable and thread-safe when any custom named-parameter handler is safe for concurrent invocation,
     * so it is typically stored in a {@code static final} field and reused.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * static final Dsl MY_DSL = Dsl.forDialect(SqlDialect.builder()
     *         .namingPolicy(NamingPolicy.SNAKE_CASE)
     *         .sqlPolicy(SqlPolicy.PARAMETERIZED_SQL)
     *         .build());
     *
     * String sql = MY_DSL.insert("firstName", "lastName").into("account").build().query();
     * // Output: INSERT INTO account (first_name, last_name) VALUES (?, ?)
     * }</pre>
     *
     * @param sqlDialect the complete immutable rendering and tokenizer configuration the DSL is bound to
     * @return a {@code Dsl} that produces {@link SqlBuilder} instances using the given dialect; a shared
     *         cached instance is returned for the predefined dialect combinations, otherwise a new instance
     * @throws IllegalArgumentException if {@code sqlDialect} is {@code null}
     */
    public static Dsl forDialect(final SqlDialect sqlDialect) {
        N.checkArgNotNull(sqlDialect, cs.sqlDialect);

        final Dsl dsl = dslCache.get(sqlDialect);

        if (dsl != null) {
            return dsl;
        }

        return new Dsl(sqlDialect);
    }

    /**
     * Returns the {@link SqlDialect} used by every builder this DSL creates. Derive a new dialect
     * with {@code toBuilder()} to keep the parameter style and naming policy while changing the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * var dialect = Dsl.NSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("PostgreSQL")).build();
     * var postgres = Dsl.forDialect(dialect);
     * postgres.select("userId").from("orders").limit(5).build().query();
     * // SELECT user_id AS "userId" FROM orders LIMIT 5
     * }</pre>
     *
     * @return the complete rendering and tokenizer configuration bound to this DSL
     */
    public SqlDialect sqlDialect() {
        return sqlDialect;
    }

    /**
     * Returns a hash code based on this DSL's {@link SqlDialect}.
     *
     * @return the hash code of {@link #sqlDialect()}
     */
    @Override
    public int hashCode() {
        return sqlDialect.hashCode();
    }

    /**
     * Compares this DSL with another object for value equality based on their bound {@link SqlDialect}.
     *
     * @param obj the object to compare with
     * @return {@code true} if {@code obj} is a {@code Dsl} bound to an equal {@link SqlDialect}
     */
    @Override
    public boolean equals(final Object obj) {
        return this == obj || (obj instanceof final Dsl other && sqlDialect.equals(other.sqlDialect));
    }

    /**
     * Returns a string representation identifying this DSL and its bound {@link SqlDialect}.
     *
     * @return a string in the form {@code "Dsl(" + sqlDialect() + ")"}
     */
    @Override
    public String toString() {
        return "Dsl(" + sqlDialect + ")";
    }

    private SqlBuilder createBuilder(final OperationType operation) {
        final SqlBuilder builder = new SqlBuilder(sqlDialect);
        builder._op = operation;
        return builder;
    }

    /** Resolve metadata before handing the builder to the caller. A failed lookup must release its pooled buffer. */
    private SqlBuilder createEntityBuilder(final OperationType operation, final Class<?> entityClass) {
        final SqlBuilder builder = createBuilder(operation);
        try {
            builder.setEntityClass(entityClass);
            return builder;
        } catch (final Throwable e) { // NOSONAR - a sneakily thrown checked exception must release the builder too
            releaseFailedBuilder(builder, e);
            throw e;
        }
    }

    /** Only mapped table names are forbidden to end in a line comment. Explicit table fragments may carry their own comments. */
    private SqlBuilder createMappedDmlBuilder(final OperationType operation, final Class<?> entityClass) {
        final String target = checkedDmlTarget(SqlBuilder.getTableName(entityClass, namingPolicy));
        final SqlBuilder builder = createBuilder(operation);
        try {
            builder.checkEntityTableNameDoesNotEndInLineComment(target);
            builder.setEntityClass(entityClass);
            builder._tableName = target;
            return builder;
        } catch (final Throwable e) { // NOSONAR - a sneakily thrown checked exception must release the builder too
            releaseFailedBuilder(builder, e);
            throw e;
        }
    }

    /** Uses a private snapshot or a shared immutable projection, such as the one for COUNT(*). */
    private SqlBuilder createColumnBuilder(final OperationType operation, final List<String> columns) {
        final SqlBuilder instance = createBuilder(operation);
        instance._propOrColumnNames = columns;
        return instance;
    }

    /** The private snapshot can back the builder's list directly. Validate exactly what the builder will render. */
    private SqlBuilder createColumnBuilder(final OperationType operation, final String[] snapshot) {
        N.checkArgNotEmpty(snapshot, operation == OperationType.ADD ? SqlBuilder.INSERTION_PART_MSG : SqlBuilder.SELECTION_PART_MSG);
        final long length = AbstractQueryBuilder.checkSqlFragmentsNotBlank(snapshot, cs.propOrColumnNames);
        final SqlBuilder instance = createColumnBuilder(operation, Arrays.asList(snapshot));
        if (operation == OperationType.QUERY) {
            final long projectionLength = length + (long) (snapshot.length - 1) * AbstractQueryBuilder._COMMA_SPACE.length;
            if (projectionLength > instance._sb.capacity()) {
                // Include room for aliases and clauses that can take a projection just over the
                // pool limit. A buffer that already fits the projection should stay reusable.
                final long capacity = projectionLength + projectionLength / 8;
                if (capacity > QueryUtil.MAX_SQL_BUFFER_CAPACITY && capacity <= Integer.MAX_VALUE) {
                    instance._sb.ensureCapacity((int) capacity);
                }
            }
        }
        return instance;
    }

    /**
     * Validates and snapshots the caller-owned selection list for a multi-entity SELECT.
     *
     * @param selections the selection descriptors to validate (must not be {@code null} or empty,
     *        contain no {@code null} element, and resolve to at least one property in total)
     * @return a snapshot copy of {@code selections}, detached from later caller mutations, in which a selection whose
     *         table or class alias has leading or trailing control or space padding is replaced by a copy with the
     *         stripped alias
     * @throws IllegalArgumentException if {@code selections} is {@code null} or empty, contains a
     *         {@code null} element, a {@code null}, empty, or blank included property name, or an
     *         unsafe (whitespace-only, quoted, or comment-bearing) table or class alias, contains a
     *         selection that has a table alias but whose entity class is neither a bean nor a {@code Map}
     *         type, or that lists no included property names and whose entity class is not a valid entity
     *         bean class, or resolves to no properties in total
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    private static List<Selection> snapshotSelections(final List<Selection> selections) {
        N.checkArgNotNull(selections, cs.selections);

        // Snapshot the caller-owned list once. Selection descriptors are immutable, so retaining their
        // references is safe and validation, SELECT rendering and automatic FROM generation all observe
        // the same input even for weakly consistent or otherwise mutable caller lists.
        return validateAndNormalizeSelections(new ArrayList<>(selections));
    }

    /**
     * Validates and normalizes an already privately-owned selection list in place (avoiding a redundant
     * list copy for single-selection and two-selection entry points).
     */
    private static List<Selection> validateAndNormalizeSelections(final List<Selection> snapshots) {
        N.checkArgNotEmpty(snapshots, cs.selections);

        // checkMultiSelects repeats these checks, but with messages naming its own 'multiSelects'
        // parameter; checking here first keeps the messages aligned with 'selections'.
        for (final Object selection : snapshots) {
            N.checkArgNotNull(selection, "Selection can't be null in 'selections'");
            N.checkArgument(selection instanceof Selection, "Elements in selections must be Selection instances");
        }

        SqlBuilder.checkMultiSelects(snapshots);

        boolean hasSelectedProperty = false;

        // Resolve every selection (no early exit) so that a non-bean selection is rejected here whatever its position,
        // instead of only by the later from(...) call.
        for (int i = 0, size = snapshots.size(); i < size; i++) {
            Selection selection = snapshots.get(i);
            final String tableAlias = QueryUtil.normalizeTableAlias(selection.tableAlias());
            final String classAlias = QueryUtil.stripControlAndSpacePadding(selection.classAlias());

            // Strip alias padding as from(Class, String) does. Emitted verbatim, " a " qualified the select list as " a .id"
            // while the FROM-alias parser inferred "a" for the WHERE columns, and an NBSP-padded alias left the WHERE
            // columns unqualified while MySQL/PostgreSQL/SQLite read the NBSP as part of the FROM alias identifier.
            // Both normalization helpers return the original string when it is already normalized.
            if (tableAlias != selection.tableAlias() || classAlias != selection.classAlias()) { // NOSONAR
                selection = selection.toBuilder().tableAlias(tableAlias).classAlias(classAlias).build();
                snapshots.set(i, selection);
            }

            final Class<?> entityClass = selection.entityClass();

            if (Strings.isNotEmpty(selection.tableAlias()) && !Map.class.isAssignableFrom(entityClass) && !Beans.isBeanClass(entityClass)) {
                throw new IllegalArgumentException("A selection with a table alias requires a bean or Map entity class, but got: " + entityClass.getName());
            }

            hasSelectedProperty |= !selection.selectedPropNames().isEmpty();
        }

        N.checkArgument(hasSelectedProperty, "Selections must resolve to at least one property in total");

        return snapshots;
    }

    /**
     * Gives each alias-less selection whose generated FROM clause lists a sub-entity table the entity's
     * {@code @Table} alias, matching {@link #selectFrom(Class, String, boolean, Set)}: the parent columns stay
     * qualified next to the (qualified) sub-entity columns, so an
     * {@code id} shared by parent and sub-entity is not ambiguous. Both the SELECT list and the generated
     * FROM clause read the same updated selection snapshots.
     * Scalar-column collisions are resolved with this DSL's naming policy before deciding whether a fallback is needed.
     *
     * @param selectionSnapshots validated, privately owned selection snapshots (as returned by {@link #snapshotSelections(List)})
     * @param listedSubEntities the call-local memo of each snapshot's listed sub-entity tables (built over {@code selectionSnapshots})
     * @throws IllegalArgumentException if a fallback {@code @Table} alias is not a valid table alias
     */
    private static void applySubEntityTableAliasFallback(final List<Selection> selectionSnapshots, final SqlBuilder.ListedSubEntityMemo listedSubEntities) {
        for (int i = 0, size = selectionSnapshots.size(); i < size; i++) {
            final Selection resolved = listedSubEntities.withTableAliasFallback(i);
            if (resolved != selectionSnapshots.get(i)) { // NOSONAR - only a substituted alias needs validation
                validateAlias("Table alias", resolved.entityClass().getSimpleName(), resolved.tableAlias(), true);
                // Fallback @Table aliases bypass checkMultiSelects, so enforce the same single-identifier shape check here
                // before borrowing a pooled SqlBuilder.
                SqlBuilder.checkEntityTableQualifierShape(resolved.entityClass(), resolved.tableAlias());
                selectionSnapshots.set(i, resolved);
            }
        }
    }

    /**
     * Returns a {@link SqlBuilder} configured for a SELECT operation over the given selection
     * snapshots, with the entity class of the first selection associated for property mapping.
     *
     * @param selectionSnapshots validated, snapshotted selection descriptors (as returned by
     *        {@link #snapshotSelections(List)})
     * @return a new {@code SqlBuilder} instance configured for SELECT operation
     * @throws IllegalArgumentException if the first selection's entity metadata contains invalid property mappings
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    private SqlBuilder createSelectBuilder(final List<Selection> selectionSnapshots) {
        final SqlBuilder instance = createEntityBuilder(OperationType.QUERY, selectionSnapshots.get(0).entityClass());
        instance._multiSelects = selectionSnapshots;
        return instance;
    }

    /**
     * Creates an INSERT statement for a single column.
     *
     * <p>This method creates an INSERT statement template with a single column. The actual value
     * will be provided as a parameter when executing the query.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.insert("firstName").into("account").build().query();
     * // Output: INSERT INTO account (first_name) VALUES (?)
     * }</pre>
     *
     * @param propOrColumnName the property or column name to insert a value into
     * @return a new SqlBuilder instance configured for INSERT operation
     * @throws IllegalArgumentException if propOrColumnName is null, empty, or blank
     */
    public SqlBuilder insert(final String propOrColumnName) {
        AbstractQueryBuilder.checkSqlFragmentNotBlank(propOrColumnName, cs.propOrColumnName);

        return createColumnBuilder(OperationType.ADD, Collections.singletonList(propOrColumnName));
    }

    /**
     * Creates an INSERT statement for multiple columns.
     *
     * <p>This method creates an INSERT statement template with multiple columns. Property names
     * are rendered according to this DSL's naming policy. Values will be provided as parameters
     * when executing the query. The supplied array is snapshotted before the builder is returned.</p>
     *
     * <p>Every name must render to a distinct target column. A repeated target (such as {@code insert("id", "id")}, or two
     * properties mapped to the same column) is rejected with an {@code IllegalArgumentException} when {@code into(...)}
     * renders the column list.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.insert("firstName", "lastName", "email")
     *                 .into("account")
     *                 .build().query();
     * // Output: INSERT INTO account (first_name, last_name, email) VALUES (?, ?, ?)
     * }</pre>
     *
     * @param propOrColumnNames the property or column names to insert
     * @return a new SqlBuilder instance configured for INSERT operation
     * @throws IllegalArgumentException if propOrColumnNames is null or empty, or contains a null, empty, or blank element
     */
    public SqlBuilder insert(final String... propOrColumnNames) {
        return createColumnBuilder(OperationType.ADD,
                propOrColumnNames == null || propOrColumnNames.length == 0 ? propOrColumnNames : propOrColumnNames.clone());
    }

    /**
     * Creates an INSERT statement for a collection of columns.
     *
     * <p>This method provides flexibility when column names are dynamically generated or come from
     * a collection. Property names are rendered according to this DSL's naming policy.</p>
     *
     * <p>Every name must render to a distinct target column. A repeated target (such as {@code insert(List.of("id", "id"))},
     * or two properties mapped to the same column) is rejected with an {@code IllegalArgumentException} when
     * {@code into(...)} renders the column list.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("firstName", "lastName", "email");
     * String sql = PSC.insert(columns).into("account").build().query();
     * // Output: INSERT INTO account (first_name, last_name, email) VALUES (?, ?, ?)
     * }</pre>
     *
     * @param propOrColumnNames collection of property or column names to insert
     * @return a new SqlBuilder instance configured for INSERT operation
     * @throws IllegalArgumentException if propOrColumnNames is null or empty, or contains a non-string, null, empty, or blank element
     */
    public SqlBuilder insert(final Collection<String> propOrColumnNames) {
        return createColumnBuilder(OperationType.ADD, QueryUtil.snapshotStrings(propOrColumnNames, cs.propOrColumnNames));
    }

    /**
     * Creates an INSERT statement from a map of property names and values.
     *
     * <p>The map's iteration order determines the target column and value order. The DSL's naming policy
     * applies to the keys. Ordinary values are bound or inlined according to the SQL policy. Use
     * {@link Filters#expr(String)} for a column reference. A structured subquery must select one column.
     * Assignment values are checked when {@link SqlBuilder#into(String)} renders the INSERT.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> props = new LinkedHashMap<>();
     * props.put("firstName", "John");
     * props.put("lastName", "Doe");
     * SP sqlPair = PSC.insert(props).into("account").build();
     * // sqlPair.query(): INSERT INTO account (first_name, last_name) VALUES (?, ?)
     * // sqlPair.parameters(): ["John", "Doe"]
     * }</pre>
     *
     * @param props map of property names to their values
     * @return a new SqlBuilder instance configured for INSERT operation
     * @throws IllegalArgumentException if props is null or empty, or contains a non-string, blank, or duplicate key.
     *         The subsequent {@code into(...)} call also rejects distinct keys that render as the same target column,
     *         such as {@code firstName} and {@code first_name} under snake case.
     */
    public SqlBuilder insert(final Map<String, Object> props) {
        final Map<String, Object> propsSnapshot = props == null ? null : QueryUtil.copyDistinctKeys(props, cs.props);
        N.checkArgNotEmpty(propsSnapshot, SqlBuilder.INSERTION_PART_MSG);
        AbstractQueryBuilder.checkSqlFragmentKeysNotBlank(propsSnapshot, cs.props);

        final SqlBuilder instance = createBuilder(OperationType.ADD);
        instance._props = propsSnapshot;

        return instance;
    }

    /**
     * Creates an INSERT statement from an entity object.
     *
     * <p>This method inspects the entity object and includes all insertable properties of the entity
     * (those not marked with {@code @Transient}, {@code @NonColumn}, {@code @ReadOnly}, or {@code @ReadOnlyId}, and not
     * filtered out by the {@code @Table} {@code columnFields}/{@code nonColumnFields} configuration).
     * Properties whose value is {@code null} are also skipped, as are ID properties still holding
     * their default value (for a composite ID, only when every ID property holds its default value).
     * Property names are rendered according to this DSL's naming policy.</p>
     *
     * <p>A {@link Map} supplied through this overload is treated as explicit property/value pairs:
     * its null values are retained. A {@link String} is treated as a single column name with an
     * unbound placeholder. The selected property names and values are snapshotted before this method
     * returns; mutable value objects themselves are not copied.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Account account = new Account();
     * account.setFirstName("John");
     * account.setLastName("Doe");
     * account.setEmail("john.doe@example.com");
     *
     * SP sqlPair = PSC.insert(account).into("account").build();
     * // sqlPair.query(): INSERT INTO account (first_name, last_name, email) VALUES (?, ?, ?)
     * // sqlPair.parameters(): ["John", "Doe", "john.doe@example.com"]
     * }</pre>
     *
     * @param entity the entity object to insert
     * @return a new SqlBuilder instance configured for INSERT operation
     * @throws IllegalArgumentException if entity is null; if a String entity is blank; if a Map entity is empty or has a non-String, blank, or duplicate key;
     *                                  if any other entity is not a valid entity bean;
     *                                  or if a bean has no insertable value left after its {@code null} values and
     *                                  default-valued ID properties are skipped (a non-ID primitive still holding its
     *                                  default, such as {@code 0}, is kept)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading an inserted bean property or invoking its getter fails
     */
    public SqlBuilder insert(final Object entity) {
        return insert(entity, null);
    }

    /**
     * Creates an INSERT statement from an entity object with excluded properties.
     *
     * <p>This method allows fine-grained control over which properties to include in the INSERT
     * statement. Properties in the exclusion set will not be included even if they have values
     * and are normally insertable. Properties whose value is {@code null} are also skipped, as are
     * ID properties still holding their default value (for a composite ID, only when every ID
     * property holds its default value). When {@code entity} is a {@code String} column name,
     * {@code excludedPropNames} is ignored and the named column is always inserted. Null-value and
     * default-ID omission applies only to bean inputs; a {@link Map} retains explicitly supplied null
     * values for every non-excluded property. Property names and values are snapshotted before this
     * method returns. The builder reuses any ID values read to determine which columns to include.
     * Mutable value objects themselves are not copied.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Account account = new Account();
     * account.setFirstName("John");
     * account.setLastName("Doe");
     * account.setEmail("john.doe@example.com");
     * account.setCreatedDate(new Date());
     *
     * Set<String> excluded = N.asSet("createdDate");
     * SP sqlPair = PSC.insert(account, excluded).into("account").build();
     * // sqlPair.query(): INSERT INTO account (first_name, last_name, email) VALUES (?, ?, ?)
     * // sqlPair.parameters(): ["John", "Doe", "john.doe@example.com"]
     * }</pre>
     *
     * @param entity the entity object to insert
     * @param excludedPropNames set of property names to exclude from the insert
     * @return a new SqlBuilder instance configured for INSERT operation
     * @throws IllegalArgumentException if entity is null; if a String entity is blank; if a Map entity is empty,
     *                                  has a non-String, blank, or duplicate key, or has no entries left after exclusions are applied;
     *                                  if any other entity is not a valid entity bean;
     *                                  or if a bean has no insertable value left after exclusions are applied and its
     *                                  {@code null} values and default-valued ID properties are skipped (a non-ID
     *                                  primitive still holding its default, such as {@code 0}, is kept)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading an inserted bean property or invoking its getter fails
     */
    public SqlBuilder insert(final Object entity, final Set<String> excludedPropNames) {
        N.checkArgNotNull(entity, SqlBuilder.INSERTION_PART_MSG);

        // Snapshot values before borrowing a pooled SQL buffer. Only beans supply table and column metadata.
        if (entity instanceof final String name) {
            AbstractQueryBuilder.checkSqlFragmentNotBlank(name, cs.entity);
            return createColumnBuilder(OperationType.ADD, Collections.singletonList(name));
        }

        if (entity instanceof final Map<?, ?> values) {
            final Map<String, Object> props = AbstractQueryBuilder.insertMapValues(values, excludedPropNames);
            final SqlBuilder builder = createBuilder(OperationType.ADD);
            builder._props = props;
            return builder;
        }

        final Map<String, Object> props = AbstractQueryBuilder.insertBeanValues(entity, excludedPropNames);
        final SqlBuilder builder = createEntityBuilder(OperationType.ADD, entity.getClass());
        builder._props = props;
        return builder;
    }

    /**
     * Creates an INSERT statement for an entity class.
     *
     * <p>This method generates an INSERT statement template based on the entity class structure.
     * All properties suitable for insertion (excluding those marked with @Transient, @NonColumn, @ReadOnly,
     * or @ReadOnlyId, and those filtered out by the {@code @Table} {@code columnFields}/{@code nonColumnFields}
     * configuration) are included. Property names are rendered according to this DSL's naming policy.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.insert(Account.class).into("account").build().query();
     * // Output: INSERT INTO account (id, first_name, last_name, email) VALUES (?, ?, ?, ?)
     * }</pre>
     *
     * @param entityClass the entity class to generate INSERT for
     * @return a new SqlBuilder instance configured for INSERT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, or declares no insertable property
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder insert(final Class<?> entityClass) {
        return insert(entityClass, null);
    }

    /**
     * Creates an INSERT statement for an entity class with excluded properties.
     *
     * <p>This method generates an INSERT statement template based on the entity class structure,
     * excluding specified properties. This is useful for creating reusable INSERT templates
     * that exclude certain fields like auto-generated IDs or timestamps.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<String> excluded = N.asSet("id");
     * String sql = PSC.insert(Account.class, excluded).into("account").build().query();
     * // Output: INSERT INTO account (first_name, last_name, email) VALUES (?, ?, ?)
     * }</pre>
     *
     * @param entityClass the entity class to generate INSERT for
     * @param excludedPropNames set of property names to exclude from the insert
     * @return a new SqlBuilder instance configured for INSERT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, or no insertable property
     *                                  remains after exclusions are applied
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder insert(final Class<?> entityClass, final Set<String> excludedPropNames) {
        N.checkArgNotNull(entityClass, SqlBuilder.INSERTION_PART_MSG);
        final Collection<String> propOrColumnNames = QueryUtil.insertPropNames(entityClass, excludedPropNames);
        N.checkArgNotEmpty(propOrColumnNames, "No insertable properties remain after exclusions are applied");

        final SqlBuilder instance = createEntityBuilder(OperationType.ADD, entityClass);
        instance._propOrColumnNames = propOrColumnNames;
        return instance;
    }

    /**
     * Creates an INSERT INTO statement for an entity class.
     *
     * <p>This is a convenience method that combines insert() and into() operations.
     * The table name is automatically derived from the entity class name or @Table annotation.
     * Property names are rendered according to this DSL's naming policy.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.insertInto(Account.class).build().query();
     * // Output: INSERT INTO account (id, first_name, last_name, email) VALUES (?, ?, ?, ?)
     * }</pre>
     *
     * @param entityClass the entity class to generate INSERT INTO for
     * @return a new SqlBuilder instance configured for INSERT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, declares no insertable property,
     *                                  maps a property to a duplicate column or an unsafe {@code @Column} value (with a SQL comment token or unterminated quote),
     *                                  or its mapped table name is blank, contains only comments, controls or spaces,
     *                                  contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker, or ends inside a line comment
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws IllegalStateException if a named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws RuntimeException if the configured named-parameter handler throws an unchecked exception
     */
    public SqlBuilder insertInto(final Class<?> entityClass) {
        return insertInto(entityClass, null);
    }

    /**
     * Creates an INSERT INTO statement for an entity class with excluded properties.
     *
     * <p>This convenience method combines insert() and into() operations while allowing
     * property exclusion. The table name is derived from the entity class.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<String> excluded = N.asSet("id");
     * String sql = PSC.insertInto(Account.class, excluded).build().query();
     * // Output: INSERT INTO account (first_name, last_name, email) VALUES (?, ?, ?)
     * }</pre>
     *
     * @param entityClass the entity class to generate INSERT INTO for
     * @param excludedPropNames set of property names to exclude from the insert
     * @return a new SqlBuilder instance configured for INSERT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, no insertable property
     *                                  remains after exclusions are applied, mapped columns collide or carry a SQL comment token or unterminated quote,
     *                                  or the class resolves to a blank mapped table name (or one containing only comments, controls or spaces,
     *                                  containing an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ending inside a line comment)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws IllegalStateException if a named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws RuntimeException if the configured named-parameter handler throws an unchecked exception
     */
    public SqlBuilder insertInto(final Class<?> entityClass, final Set<String> excludedPropNames) {
        N.checkArgNotNull(entityClass, SqlBuilder.INSERTION_PART_MSG);
        final Collection<String> propOrColumnNames = QueryUtil.insertPropNames(entityClass, excludedPropNames);
        N.checkArgNotEmpty(propOrColumnNames, "No insertable properties remain after exclusions are applied");
        // Fast blank guard before borrowing a pooled buffer; full table-reference and dialect checks run once in into(entityClass).
        AbstractQueryBuilder.checkTableNameNotBlank(SqlBuilder.getTableName(entityClass, namingPolicy), cs.tableName);

        final SqlBuilder builder = createBuilder(OperationType.ADD);

        try {
            builder._propOrColumnNames = propOrColumnNames;

            return builder.into(entityClass);
        } catch (final Throwable e) { // NOSONAR - a sneakily thrown checked exception must release the builder too
            releaseFailedBuilder(builder, e);
            throw e;
        }
    }

    /**
     * Generates a MySQL-style batch INSERT statement.
     *
     * <p>This method creates an efficient batch insert statement with multiple value sets
     * in a single INSERT statement, which is particularly useful for MySQL databases and
     * provides better performance than multiple individual INSERT statements.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Account> accounts = Arrays.asList(
     *     new Account("John", "Doe"),
     *     new Account("Jane", "Smith"),
     *     new Account("Bob", "Johnson")
     * );
     *
     * SP sqlPair = PSC.batchInsert(accounts).into("account").build();
     * // sqlPair.query(): INSERT INTO account (first_name, last_name) VALUES (?, ?), (?, ?), (?, ?)
     * // sqlPair.parameters(): ["John", "Doe", "Jane", "Smith", "Bob", "Johnson"]
     * }</pre>
     *
     * <p>The outer collection is snapshotted before the first non-null row determines whether the
     * batch contains maps or beans. Row validation and conversion use that same snapshot, so a live
     * or weakly consistent caller collection cannot supply different rows to those two phases.
     * All bean rows must have the same runtime class. A bean column is omitted if every value is
     * null. Default ID values are omitted only when every row has a completely default ID, including
     * any read-only components. A read-only ID never becomes an INSERT target. For map rows, the
     * first non-null row sets the column order and an explicit null remains a value. Row contents
     * are snapshotted before this method returns. Mutable value objects are retained by reference.</p>
     *
     * @param entitiesOrPropMaps collection of entities or property maps to insert; {@code null}
     *        elements are skipped, and the first non-{@code null} row determines whether the batch
     *        contains maps or beans
     * @return a new SqlBuilder instance configured for batch INSERT operation
     * @throws IllegalArgumentException if {@code entitiesOrPropMaps} is null or empty, if every element is
     *         {@code null}; if a map is empty, contains a non-string, blank, or duplicate key, or does not share
     *         the same key set as the other rows; if the first non-{@code null} element is neither a
     *         {@code Map} nor a valid entity bean; if elements have mixed types (some {@code Map}, some
     *         bean); if bean rows do not have the same runtime class; or if no bean column remains
     *         after columns that are null/default in every row are removed
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading an inserted bean property or a component of its composite ID fails
     */
    @Beta
    public SqlBuilder batchInsert(final Collection<?> entitiesOrPropMaps) {
        N.checkArgNotNull(entitiesOrPropMaps, SqlBuilder.INSERTION_PART_MSG);
        final List<?> entitySnapshot = new ArrayList<>(entitiesOrPropMaps);
        N.checkArgNotEmpty(entitySnapshot, SqlBuilder.INSERTION_PART_MSG);

        final Optional<?> first = N.firstNonNull(entitySnapshot);
        final List<Map<String, Object>> propsList = SqlBuilder.toInsertPropsList(entitySnapshot, first, true);
        final Object row = first.get();
        final SqlBuilder instance = row instanceof Map<?, ?> ? createBuilder(OperationType.ADD) : createEntityBuilder(OperationType.ADD, row.getClass());
        instance._propsList = propsList;
        return instance;
    }

    /**
     * Creates an UPDATE statement for a table.
     *
     * <p>This method starts building an UPDATE statement. Use {@code set(String)} for one column or
     * {@code set(Collection)} for multiple columns (each column gets a placeholder), or use
     * {@code set(Map)} to specify column names together with their values. Property names are
     * rendered according to this DSL's naming policy.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.update("account")
     *                 .set(List.of("firstName", "lastName"))
     *                 .where(Filters.equal("id", 1))
     *                 .build().query();
     * // Output: UPDATE account SET first_name = ?, last_name = ? WHERE id = ?
     * }</pre>
     *
     * @param tableName the name of the table to update (emitted without its leading and trailing control and space
     *        characters, Unicode spaces such as {@code U+00A0} included)
     * @return a new SqlBuilder instance configured for UPDATE operation
     * @throws IllegalArgumentException if {@code tableName} is null or empty, contains only comments, controls or spaces,
     *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
     */
    public SqlBuilder update(final String tableName) {
        final String target = checkedDmlTarget(tableName);
        final SqlBuilder instance = createBuilder(OperationType.UPDATE);
        instance._tableName = target;
        return instance;
    }

    /**
     * Creates an UPDATE statement for a table with entity class mapping.
     *
     * <p>This method creates an UPDATE statement where the entity class provides property-to-column
     * name mapping information. This ensures property names are rendered according to this DSL's
     * naming policy in the update operation. Use {@code set(String)} for one column or
     * {@code set(Collection)} for multiple columns (each gets a placeholder), or {@code set(Map)} to supply names and values
     * together.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.update("account", Account.class)
     *                 .set(List.of("firstName", "lastModified"))
     *                 .where(Filters.equal("id", 1))
     *                 .build().query();
     * // Output: UPDATE account SET first_name = ?, last_modified = ? WHERE id = ?
     * }</pre>
     *
     * @param tableName the name of the table to update (emitted without its leading and trailing control and space
     *        characters, Unicode spaces such as {@code U+00A0} included)
     * @param entityClass the entity class for property mapping
     * @return a new SqlBuilder instance configured for UPDATE operation
     * @throws IllegalArgumentException if {@code tableName} is null or empty, contains only comments, controls or spaces, or contains an unterminated block
     *         comment or an ambiguous MyBatis <code>#{...}</code> marker, or {@code entityClass} is null or is not a valid entity bean class, or inspected entity metadata has invalid property mappings
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder update(final String tableName, final Class<?> entityClass) {
        final String target = checkedDmlTarget(tableName);
        N.checkArgNotNull(entityClass, SqlBuilder.UPDATE_PART_MSG);
        Beans.checkBeanClass(entityClass);

        final SqlBuilder instance = createEntityBuilder(OperationType.UPDATE, entityClass);
        instance._tableName = target;
        return instance;
    }

    /**
     * Creates an UPDATE statement for an entity class.
     *
     * <p>This method derives the table name from the entity class name or {@code @Table} annotation
     * and pre-populates the SET clause with all updatable properties (those not marked
     * {@code @Transient}, {@code @NonColumn}, {@code @ReadOnly}, {@code @ReadOnlyId}, or {@code @NonUpdatable}, and not filtered out
     * by the {@code @Table} {@code columnFields}/{@code nonColumnFields} configuration). A WHERE clause should be added before
     * calling {@code build()}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.update(Account.class)
     *                 .where(Filters.equal("id", 1))
     *                 .build().query();
     * // Output: UPDATE account SET id = ?, first_name = ?, last_name = ?, email = ? WHERE id = ?
     * }</pre>
     *
     * @param entityClass the entity class to update
     * @return a new SqlBuilder instance configured for UPDATE operation
     * @throws IllegalArgumentException if entityClass is null, is not a valid entity bean class, or declares no updatable property, or if its mapped table name
     *                                  is blank, contains only comments, controls or spaces, contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ends inside a line comment
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder update(final Class<?> entityClass) {
        return update(entityClass, null);
    }

    /**
     * Creates an UPDATE statement for an entity class with excluded properties.
     *
     * <p>This method creates an UPDATE statement excluding specified properties in addition to
     * those automatically excluded by annotations ({@code @Transient}, {@code @NonColumn}, {@code @ReadOnly}, {@code @ReadOnlyId},
     * {@code @NonUpdatable}) or by the {@code @Table} {@code columnFields}/{@code nonColumnFields} configuration.
     * The remaining properties are already staged as the generated {@code SET} template; calling
     * {@code set(entity)} afterward would start a new SET list and would not apply this method's
     * exclusions. To capture values from an entity, use {@code update(tableName).set(entity,
     * excludedPropNames)} instead.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<String> excluded = N.asSet("email");
     * String sql = PSC.update(Account.class, excluded)
     *                 .where(Filters.equal("id", 1))
     *                 .build().query();
     * // Output: UPDATE account SET id = ?, first_name = ?, last_name = ? WHERE id = ?
     * }</pre>
     *
     * @param entityClass the entity class to update
     * @param excludedPropNames set of property names to exclude from the update
     * @return a new SqlBuilder instance configured for UPDATE operation
     * @throws IllegalArgumentException if entityClass is null, is not a valid entity bean class, or no updatable property remains after
     *                                  exclusions are applied, or if its mapped table name is blank, contains only comments,
     *                                  controls or spaces, contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker, or ends inside a line comment
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder update(final Class<?> entityClass, final Set<String> excludedPropNames) {
        N.checkArgNotNull(entityClass, SqlBuilder.UPDATE_PART_MSG);
        final Collection<String> propOrColumnNames = QueryUtil.updatePropNames(entityClass, excludedPropNames);
        N.checkArgNotEmpty(propOrColumnNames, "No updatable properties remain after exclusions are applied");

        final SqlBuilder instance = createMappedDmlBuilder(OperationType.UPDATE, entityClass);
        instance._propOrColumnNames = propOrColumnNames;
        return instance;
    }

    /**
     * Creates a DELETE FROM statement for a table.
     *
     * <p>This method starts building a DELETE statement. Typically followed by WHERE conditions
     * to specify which rows to delete. Property names in WHERE conditions are rendered according
     * to this DSL's naming policy, even when no entity class is associated.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.deleteFrom("account")
     *                 .where(Filters.equal("status", "inactive"))
     *                 .build().query();
     * // Output: DELETE FROM account WHERE status = ?
     * }</pre>
     *
     * @param tableName the name of the table to delete from (emitted without its leading and trailing control and space
     *        characters, Unicode spaces such as {@code U+00A0} included)
     * @return a new SqlBuilder instance configured for DELETE operation
     * @throws IllegalArgumentException if {@code tableName} is null or empty, contains only comments, controls or spaces,
     *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
     */
    public SqlBuilder deleteFrom(final String tableName) {
        final String target = checkedDmlTarget(tableName);
        final SqlBuilder instance = createBuilder(OperationType.DELETE);
        instance._tableName = target;
        return instance;
    }

    /**
     * Creates a DELETE FROM statement for a table with entity class mapping.
     *
     * <p>This method creates a DELETE statement where the entity class provides property-to-column
     * name mapping for WHERE conditions. This ensures property names in conditions are rendered
     * according to this DSL's naming policy.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.deleteFrom("account", Account.class)
     *                 .where(Filters.lessThan("lastLoginDate", thirtyDaysAgo))
     *                 .build().query();
     * // Output: DELETE FROM account WHERE last_login_date < ?
     * }</pre>
     *
     * @param tableName the name of the table to delete from (emitted without its leading and trailing control and space
     *        characters, Unicode spaces such as {@code U+00A0} included)
     * @param entityClass the entity class for property mapping
     * @return a new SqlBuilder instance configured for DELETE operation
     * @throws IllegalArgumentException if {@code tableName} is null or empty, contains only comments, controls or spaces, or contains an unterminated block
     *         comment or an ambiguous MyBatis <code>#{...}</code> marker, or {@code entityClass} is null or is not a valid entity bean class, or inspected entity metadata has invalid property mappings
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder deleteFrom(final String tableName, final Class<?> entityClass) {
        final String target = checkedDmlTarget(tableName);
        N.checkArgNotNull(entityClass, SqlBuilder.DELETION_PART_MSG);
        Beans.checkBeanClass(entityClass);

        final SqlBuilder instance = createEntityBuilder(OperationType.DELETE, entityClass);
        instance._tableName = target;
        return instance;
    }

    /**
     * Creates a DELETE FROM statement for an entity class.
     *
     * <p>This method creates a DELETE statement where the table name is derived from the entity
     * class name or @Table annotation. Property names in WHERE conditions will be rendered
     * according to this DSL's naming policy.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.deleteFrom(Account.class)
     *                 .where(Filters.equal("id", 1))
     *                 .build().query();
     * // Output: DELETE FROM account WHERE id = ?
     * }</pre>
     *
     * @param entityClass the entity class to delete from
     * @return a new SqlBuilder instance configured for DELETE operation
     * @throws IllegalArgumentException if entityClass is null or is not a valid entity bean class, or if its mapped table name
     *                                  is blank, contains only comments, controls or spaces, contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ends inside a line comment
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder deleteFrom(final Class<?> entityClass) {
        N.checkArgNotNull(entityClass, SqlBuilder.DELETION_PART_MSG);
        return createMappedDmlBuilder(OperationType.DELETE, entityClass);
    }

    /**
     * Creates a SELECT statement with a single expression.
     *
     * <p>This method is useful for complex select expressions, aggregate functions, or when
     * selecting computed values. The expression is <em>not</em> emitted verbatim: identifiers
     * detected inside it are converted according to this DSL's naming policy (exactly as in the
     * multi-column {@code select(String...)} overload), while function names, SQL keywords,
     * quoted strings and an alias following {@code AS} are preserved unchanged.</p>
     *
     * <p>The argument is treated as <em>one</em> select item. A comma-separated list is not split, and an
     * alias must be introduced with {@code AS}: under a naming policy that changes the text (for example
     * {@code snake_case}; line breaks and other whitespace that the rendering only collapses to single spaces do not
     * count), an implicit alias such as {@code "firstName fn"} is treated as part of the
     * expression and the whole text is aliased as a single column (rendering
     * {@code first_name fn AS "firstName fn"}), a comma list such as {@code "firstName, lastName"} is aliased
     * as one column, and identifiers after the first top-level {@code AS} are left unconverted. Use
     * {@link #select(String...)} or {@link #select(Collection)} for several columns. When {@code into(...)}
     * derives INSERT target columns from a comma list, it renders the corresponding source items separately.
     * In that case, each explicit {@code AS} requires a single alias. A mapped property path such as
     * {@code p . fullName} resolves like {@code p.fullName}, including inside an expression.
     * A wildcard such as {@code *} or {@code p.*} cannot have a result alias. The builder rejects
     * {@code p.* AS result} when {@code from(...)} renders the projection. An expression such as
     * {@code COUNT(*) AS total} has one result and can be aliased. When {@code from(...)} or {@code into(...)}
     * renders the projection, it rejects an expression or inline alias that leaves a quote open under every
     * supported reading of the configured dialect.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("COUNT(*)")
     *                 .from("account")
     *                 .where(Filters.equal("status", "active"))
     *                 .build().query();
     * // Output: SELECT COUNT(*) FROM account WHERE status = ?
     * // (COUNT is recognized as a function name and left unchanged)
     *
     * String sql2 = PSC.select("firstName || ' ' || lastName AS fullName")
     *                  .from("account")
     *                  .build().query();
     * // Output: SELECT first_name || ' ' || last_name AS fullName FROM account
     * // (identifiers converted to snake_case, the AS alias preserved)
     * }</pre>
     *
     * @param expr the select expression
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if expr is null, empty, or blank
     */
    public SqlBuilder select(final String expr) {
        AbstractQueryBuilder.checkSqlFragmentNotBlank(expr, cs.expr);

        return createColumnBuilder(OperationType.QUERY, Collections.singletonList(expr));
    }

    /**
     * Creates a SELECT statement with multiple columns.
     *
     * <p>This method creates a SELECT statement for multiple columns. Property names are
     * rendered according to this DSL's naming policy and aliased back to their original names
     * to maintain proper object mapping. The supplied array is snapshotted before the builder is returned.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select("id", "firstName", "lastName", "email")
     *                 .from("account")
     *                 .where(Filters.equal("status", "active"))
     *                 .build().query();
     * // Output: SELECT id, first_name AS "firstName", last_name AS "lastName", email FROM account WHERE status = ?
     * }</pre>
     *
     * @param propOrColumnNames the property or column names to select
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if propOrColumnNames is null or empty, or contains a null, empty, or blank element
     */
    public SqlBuilder select(final String... propOrColumnNames) {
        return createColumnBuilder(OperationType.QUERY,
                propOrColumnNames == null || propOrColumnNames.length == 0 ? propOrColumnNames : propOrColumnNames.clone());
    }

    /**
     * Creates a SELECT statement with a collection of columns.
     *
     * <p>This method provides flexibility when column names are dynamically generated. Property
     * names are rendered according to this DSL's naming policy with appropriate aliases.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("id", "firstName", "lastName");
     * String sql = PSC.select(columns)
     *                 .from("account")
     *                 .build().query();
     * // Output: SELECT id, first_name AS "firstName", last_name AS "lastName" FROM account
     * }</pre>
     *
     * @param propOrColumnNames collection of property or column names to select
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if propOrColumnNames is null or empty, or contains a non-string, null, empty, or blank element
     */
    public SqlBuilder select(final Collection<String> propOrColumnNames) {
        return createColumnBuilder(OperationType.QUERY, QueryUtil.snapshotStrings(propOrColumnNames, cs.propOrColumnNames));
    }

    /**
     * Creates a SELECT statement with column aliases.
     *
     * <p>Each key is a property name or expression, rendered according to this DSL's naming policy.
     * Each value supplies the result alias. When {@code from(...)} renders the projection, it rejects
     * wildcard keys, keys that contain a SQL comment token or leave a quote open, and keys that already
     * have a top-level {@code AS} alias. An {@code AS} inside an expression such as
     * {@code CAST(id AS varchar)} is valid.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, String> columnAliases = new LinkedHashMap<>();
     * columnAliases.put("firstName", "fname");
     * columnAliases.put("lastName", "lname");
     * columnAliases.put("emailAddress", "email");
     *
     * String sql = PSC.select(columnAliases)
     *                 .from("account")
     *                 .build().query();
     * // Output: SELECT first_name AS "fname", last_name AS "lname", email_address AS "email" FROM account
     * }</pre>
     *
     * @param propOrColumnNameAliases map of property/column names to their aliases
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code propOrColumnNameAliases} is null or empty, if any key is null,
     *                                  non-string, blank, or duplicated, or if any alias is {@code null}, non-string or blank (including Unicode space and ASCII control
     *                                  characters), contains a quote character, a line break, or an SQL comment token
     */
    public SqlBuilder select(final Map<String, String> propOrColumnNameAliases) {
        final Map<String, String> propOrColumnNameAliasSnapshot = propOrColumnNameAliases == null ? null
                : QueryUtil.copyDistinctKeys(propOrColumnNameAliases, cs.propOrColumnNameAliases);
        N.checkArgNotEmpty(propOrColumnNameAliasSnapshot, SqlBuilder.SELECTION_PART_MSG);
        AbstractQueryBuilder.checkSqlFragmentKeysNotBlank(propOrColumnNameAliasSnapshot, cs.propOrColumnNameAliases);
        validateColumnAliases(propOrColumnNameAliasSnapshot);

        final SqlBuilder instance = createBuilder(OperationType.QUERY);
        instance._propOrColumnNameAliases = propOrColumnNameAliasSnapshot;

        return instance;
    }

    /**
     * Creates a SELECT statement for all properties of an entity class.
     *
     * <p>This method generates a SELECT statement including all properties from the entity class
     * that are not marked with @Transient or @NonColumn and not filtered out by the
     * {@code @Table} {@code columnFields}/{@code nonColumnFields} configuration. Property names are rendered according to this DSL's
     * naming policy with appropriate aliases.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select(Account.class)
     *                 .from("account")
     *                 .build().query();
     * // Output: SELECT id AS "id", first_name AS "firstName", last_name AS "lastName", email AS "email" FROM account
     * }</pre>
     *
     * @param entityClass the entity class to select properties from
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if entityClass is null, is not a valid entity bean class, or declares no selectable property
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder select(final Class<?> entityClass) {
        return select(entityClass, false);
    }

    /**
     * Creates a SELECT statement for an entity class with optional sub-entity properties.
     *
     * <p>When includeSubEntityProperties is true, properties of nested entity objects are also
     * included in the selection with appropriate prefixes. This is useful for fetching related
     * entities in a single query. The nested columns are qualified with each sub-entity's table alias
     * (or table name), and the parent columns with the alias of the first table in the FROM clause, so the
     * FROM clause supplied to the builder must list the sub-entity tables as well;
     * {@link #selectFrom(Class, boolean)} generates such a FROM clause.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Without sub-entities
     * String sql1 = PSC.select(Order.class, false)
     *                  .from("orders")
     *                  .build().query();
     *
     * // With sub-entities (includes nested object properties); FROM lists the sub-entity table too
     * String sql2 = PSC.select(Order.class, true)
     *                  .from("orders o, customer")
     *                  .build().query();
     * }</pre>
     *
     * @param entityClass the entity class to select properties from
     * @param includeSubEntityProperties whether to include properties of nested entity objects
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if entityClass is null, is not a valid entity bean class, or declares no selectable property
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder select(final Class<?> entityClass, final boolean includeSubEntityProperties) {
        return select(entityClass, includeSubEntityProperties, null);
    }

    /**
     * Creates a SELECT statement for an entity class with excluded properties.
     *
     * <p>This method selects all properties from the entity class except those specified in
     * the exclusion set. This is useful for queries that need most but not all properties.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<String> excluded = N.asSet("password", "secretKey");
     * String sql = PSC.select(Account.class, excluded)
     *                 .from("account")
     *                 .build().query();
     * // Selects all Account properties except password and secretKey
     * }</pre>
     *
     * @param entityClass the entity class to select properties from
     * @param excludedPropNames set of property names to exclude from selection
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if entityClass is null, is not a valid entity bean class, or no selectable property remains after
     *                                  exclusions are applied
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder select(final Class<?> entityClass, final Set<String> excludedPropNames) {
        return select(entityClass, false, excludedPropNames);
    }

    /**
     * Creates a SELECT statement for an entity class with sub-entities and exclusions.
     *
     * <p>Excluding a sub-entity such as {@code customer} removes all its properties. Excluding
     * {@code customer.name} removes only that property. A {@link java.util.SortedSet} of exclusions
     * applies its comparator to both forms. As with
     * {@link #select(Class, boolean)}, a FROM clause supplied for sub-entity properties must list the
     * sub-entity tables as well.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<String> excluded = N.asSet("internalNotes", "auditLog");
     * String sql = PSC.select(Order.class, true, excluded)
     *                 .from("orders o, customer")
     *                 .build().query();
     * // Selects all Order properties including sub-entities, except excluded ones
     * }</pre>
     *
     * @param entityClass the entity class to select properties from
     * @param includeSubEntityProperties whether to include properties of nested entity objects
     * @param excludedPropNames set of property names to exclude from selection
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if entityClass is null, is not a valid entity bean class, or no selectable property remains after
     *                                  exclusions are applied
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder select(final Class<?> entityClass, final boolean includeSubEntityProperties, final Set<String> excludedPropNames) {
        N.checkArgNotNull(entityClass, SqlBuilder.SELECTION_PART_MSG);
        final Collection<String> propOrColumnNames = QueryUtil.selectPropNames(entityClass, includeSubEntityProperties, excludedPropNames);
        N.checkArgNotEmpty(propOrColumnNames, "No selectable properties remain after exclusions are applied");

        final SqlBuilder instance = createEntityBuilder(OperationType.QUERY, entityClass);
        instance._propOrColumnNames = propOrColumnNames;
        return instance;
    }

    /**
     * Creates a complete SELECT FROM statement for an entity class.
     *
     * <p>This is a convenience method that combines select() and from() operations.
     * The table name is automatically derived from the entity class name or @Table annotation.
     * All property names are rendered according to this DSL's naming policy with appropriate aliases.
     * If the entity class declares a {@code @Table} alias, that alias is applied to the table and qualifies the
     * selected columns, as with {@link #selectFrom(Class, String)}; the example below assumes an entity without one.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.selectFrom(Account.class)
     *                 .where(Filters.equal("status", "active"))
     *                 .build().query();
     * // Output: SELECT id AS "id", first_name AS "firstName", last_name AS "lastName", email AS "email" FROM account WHERE status = ?
     * }</pre>
     *
     * @param entityClass the entity class to select from
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, declares no selectable property,
     *                                  maps a selected property to an expression with an unterminated quote or SQL comment token,
     *                                  or resolves to a blank or comment-only mapped table name
     *                                  (or one consisting only of control or space characters, containing an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ending inside a line comment under this DSL's dialect, such as {@code t -- note}, or {@code #tmp} on MySQL),
     *                                  or if the entity's {@code @Table} alias is an unquoted reserved SQL keyword, multi-token, or has a line break, SQL comment, incomplete {@code AS} declaration or invalid quoted identifier
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder selectFrom(final Class<?> entityClass) {
        return selectFrom(entityClass, false);
    }

    /**
     * Creates a SELECT FROM statement for an entity class with table alias.
     *
     * <p>This method creates a SELECT FROM statement where columns are prefixed with the table
     * alias. Both {@code "a"} and {@code "AS a"} qualify columns with {@code a.}. The optional
     * {@code AS} keyword requires an identifier, and the alias cannot contain a line break.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.selectFrom(Account.class, "a")
     *                 .where(Filters.equal("a.status", "active"))
     *                 .build().query();
     * // Output: SELECT a.id AS "id", a.first_name AS "firstName", a.last_name AS "lastName", a.email AS "email" FROM account a WHERE a.status = ?
     * }</pre>
     *
     * @param entityClass the entity class to select from
     * @param tableAlias the table alias to use; a {@code null}, empty, or blank alias (including Unicode space and ASCII control characters) renders the table without one
     *        (the entity's {@code @Table} alias is not applied, unlike {@link #selectFrom(Class)})
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, declares no selectable property,
     *                                  maps a selected property to an expression with an unterminated quote or SQL comment token,
     *                                  or resolves to a blank or comment-only mapped table name
     *                                  (or one consisting only of control or space characters, containing an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ending inside a line comment under this DSL's dialect, such as {@code t -- note}, or {@code #tmp} on MySQL),
     *                                  or if {@code tableAlias} is an unquoted reserved SQL keyword, multi-token, or has a line break, SQL comment, incomplete {@code AS} declaration or invalid quoted identifier
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder selectFrom(final Class<?> entityClass, final String tableAlias) {
        return selectFrom(entityClass, tableAlias, false);
    }

    /**
     * Creates a SELECT FROM statement with optional sub-entity properties.
     *
     * <p>This convenience method combines SELECT and FROM operations with control over
     * sub-entity inclusion. The entity's {@code @Table} alias, if it declares one, is used as the table alias.</p>
     *
     * <p><b>&#9888;&#65039;</b> Included sub-entity tables are emitted as comma-separated table references;
     * no relationship or join predicate is inferred. A {@code JOIN} binds tighter than the comma, so the {@code ON}
     * condition of a join appended to such a builder can reference only the last listed table:
     * {@code FROM account a, device INNER JOIN orders o ON a.id = o.account_id} is rejected by PostgreSQL and MySQL.
     * Use {@code includeSubEntityProperties = false} with explicit joins when further joins are needed.</p>
     *
     * <p>A sub-entity property is included only when the parent entity maps it: a {@code @NonColumn} or
     * transient sub-entity, one listed in {@code @Table(nonColumnFields)}, or one missing from a non-empty
     * {@code @Table(columnFields)} list contributes neither nested columns nor a table reference. Likewise, a sub-entity
     * table is listed only while at least one of its {@code root.prop} columns remains selected (a sub-entity whose own
     * properties are all nested beans or non-column properties is never listed).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.selectFrom(Order.class, true)
     *                 .where(Filters.greaterThan("total", 100))
     *                 .build().query();
     * // Includes properties from nested entities like customer, items, etc.
     * }</pre>
     *
     * @param entityClass the entity class to select from
     * @param includeSubEntityProperties whether to include properties of nested entity objects
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, declares no selectable property,
     *                                  maps a selected property to an expression with an unterminated quote or SQL comment token,
     *                                  or resolves to a blank or comment-only mapped table name
     *                                  (or one consisting only of control or space characters, containing an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ending inside a line comment under this DSL's dialect, such as {@code t -- note}, or {@code #tmp} on MySQL; when {@code includeSubEntityProperties} is
     *                                  {@code true} and the generated FROM clause lists at least one sub-entity table, also {@code t // note} on any dialect,
     *                                  and each included sub-entity's mapped table name is checked the same way),
     *         or if the entity's or an included sub-entity's {@code @Table} alias is an unquoted reserved SQL keyword, multi-token, or has a line break, SQL comment, incomplete {@code AS} declaration or invalid quoted identifier,
     *         or if two included sub-entity properties would read the same table reference (same table and alias; a
     *         self-referencing sub-entity property is not expanded)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder selectFrom(final Class<?> entityClass, final boolean includeSubEntityProperties) {
        return selectFrom(entityClass, includeSubEntityProperties, null);
    }

    /**
     * Creates a SELECT FROM statement with alias and sub-entity option.
     *
     * <p>This method combines table aliasing with sub-entity property inclusion for
     * complex queries involving related entities.</p>
     *
     * <p><b>&#9888;&#65039;</b> Included sub-entity tables are emitted as comma-separated table references;
     * no relationship or join predicate is inferred. A {@code JOIN} binds tighter than the comma, so the {@code ON}
     * condition of a join appended to such a builder can reference only the last listed table:
     * {@code FROM account a, device INNER JOIN orders o ON a.id = o.account_id} is rejected by PostgreSQL and MySQL.
     * Use {@code includeSubEntityProperties = false} with explicit joins when further joins are needed.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.selectFrom(Order.class, "o", true)
     *                 .where(Filters.equal("o.status", "pending"))
     *                 .build().query();
     * // Selects from orders with alias 'o' including sub-entity properties
     * }</pre>
     *
     * @param entityClass the entity class to select from
     * @param tableAlias the table alias to use (with {@code includeSubEntityProperties}, when the generated FROM clause lists at least
     *        one sub-entity table, a {@code null}, empty, or blank alias falls back to the entity's
     *        {@code @Table} alias, keeping the parent columns qualified next to the sub-entity tables; if the entity declares no
     *        {@code @Table} alias either, the parent columns and the property references of later WHERE, ORDER BY and ON clauses
     *        are qualified with the bare mapped table name, as in {@code FROM users, addresses WHERE users.id = ?})
     * @param includeSubEntityProperties whether to include properties of nested entity objects
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, declares no selectable property,
     *                                  maps a selected property to an expression with an unterminated quote or SQL comment token,
     *                                  or resolves to a blank or comment-only mapped table name
     *                                  (or one consisting only of control or space characters, containing an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ending inside a line comment under this DSL's dialect, such as {@code t -- note}, or {@code #tmp} on MySQL; when {@code includeSubEntityProperties} is
     *                                  {@code true} and the generated FROM clause lists at least one sub-entity table, also {@code t // note} on any dialect,
     *                                  and each included sub-entity's mapped table name is checked the same way), or if {@code tableAlias}
     *                                  (or the {@code @Table} alias it falls back to, which is checked only when the FROM clause lists a sub-entity table,
     *                                  or an included sub-entity's {@code @Table} alias) is an unquoted reserved SQL keyword, multi-token, or has a line break, SQL comment, incomplete {@code AS} declaration or invalid quoted identifier,
     *         or if two included sub-entity properties would read the same table reference (same table and alias; a
     *         self-referencing sub-entity property is not expanded)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder selectFrom(final Class<?> entityClass, final String tableAlias, final boolean includeSubEntityProperties) {
        return selectFrom(entityClass, tableAlias, includeSubEntityProperties, null);
    }

    /**
     * Creates a SELECT FROM statement with excluded properties.
     *
     * <p>This convenience method creates a complete SELECT FROM statement while excluding
     * specific properties from the selection. The entity's {@code @Table} alias, if it declares one, is used as the table alias.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<String> excluded = N.asSet("password", "secretKey");
     * String sql = PSC.selectFrom(Account.class, excluded)
     *                 .where(Filters.equal("active", true))
     *                 .build().query();
     * // Selects all properties except password and secretKey
     * }</pre>
     *
     * @param entityClass the entity class to select from
     * @param excludedPropNames set of property names to exclude from selection
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, no selectable property
     *                                  remains after exclusions are applied, maps a selected property to an expression with an unterminated quote or SQL comment token,
     *                                  or the class resolves to a blank or comment-only mapped table name
     *                                  (or one consisting only of control or space characters, containing an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ending inside a line comment under this DSL's dialect, such as {@code t -- note}, or {@code #tmp} on MySQL),
     *                                  or if the entity's {@code @Table} alias is an unquoted reserved SQL keyword, multi-token, or has a line break, SQL comment, incomplete {@code AS} declaration or invalid quoted identifier
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder selectFrom(final Class<?> entityClass, final Set<String> excludedPropNames) {
        return selectFrom(entityClass, false, excludedPropNames);
    }

    /**
     * Creates a SELECT FROM statement with alias and excluded properties.
     *
     * <p>This method combines table aliasing with property exclusion for precise control
     * over the generated SELECT statement.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<String> excluded = N.asSet("password");
     * String sql = PSC.selectFrom(Account.class, "a", excluded)
     *                 .innerJoin("orders o").on("a.id = o.account_id")
     *                 .build().query();
     * // Selects from account with alias 'a', excluding password
     * }</pre>
     *
     * @param entityClass the entity class to select from
     * @param tableAlias the table alias to use; a {@code null}, empty, or blank alias (including Unicode space and ASCII control characters) renders the table without one
     *        (the entity's {@code @Table} alias is not applied, unlike {@link #selectFrom(Class, Set)})
     * @param excludedPropNames set of property names to exclude from selection
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, no selectable property
     *                                  remains after exclusions are applied, maps a selected property to an expression with an unterminated quote or SQL comment token,
     *                                  or the class resolves to a blank or comment-only mapped table name
     *                                  (or one consisting only of control or space characters, containing an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ending inside a line comment under this DSL's dialect, such as {@code t -- note}, or {@code #tmp} on MySQL),
     *                                  or if {@code tableAlias} is an unquoted reserved SQL keyword, multi-token, or has a line break, SQL comment, incomplete {@code AS} declaration or invalid quoted identifier
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder selectFrom(final Class<?> entityClass, final String tableAlias, final Set<String> excludedPropNames) {
        return selectFrom(entityClass, tableAlias, false, excludedPropNames);
    }

    /**
     * Creates a SELECT FROM statement with sub-entities and exclusions.
     *
     * <p>This method provides control over both sub-entity inclusion and property exclusion
     * while using the entity's {@code @Table} alias (if it declares one) as the table alias.</p>
     *
     * <p><b>&#9888;&#65039;</b> Included sub-entity tables are emitted as comma-separated table references;
     * no relationship or join predicate is inferred. A {@code JOIN} binds tighter than the comma, so the {@code ON}
     * condition of a join appended to such a builder can reference only the last listed table:
     * {@code FROM account a, device INNER JOIN orders o ON a.id = o.account_id} is rejected by PostgreSQL and MySQL.
     * Use {@code includeSubEntityProperties = false} with explicit joins when further joins are needed.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<String> excluded = N.asSet("internalData");
     * String sql = PSC.selectFrom(Order.class, true, excluded)
     *                 .where(Filters.between("orderDate", startDate, endDate))
     *                 .build().query();
     * // Includes sub-entities but excludes internalData
     * }</pre>
     *
     * @param entityClass the entity class to select from
     * @param includeSubEntityProperties whether to include properties of nested entity objects
     * @param excludedPropNames set of property names to exclude from selection
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, no selectable property
     *                                  remains after exclusions are applied, maps a selected property to an expression with an unterminated quote or SQL comment token,
     *                                  or the class resolves to a blank or comment-only mapped table name
     *                                  (or one consisting only of control or space characters, containing an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ending inside a line comment under this DSL's dialect, such as {@code t -- note}, or {@code #tmp} on MySQL; when {@code includeSubEntityProperties} is
     *                                  {@code true} and the generated FROM clause lists at least one sub-entity table, also {@code t // note} on any dialect,
     *                                  and each included sub-entity's mapped table name is checked the same way),
     *         or if the entity's or an included sub-entity's {@code @Table} alias is an unquoted reserved SQL keyword, multi-token, or has a line break, SQL comment, incomplete {@code AS} declaration or invalid quoted identifier,
     *         or if two included sub-entity properties would read the same table reference (same table and alias; a
     *         self-referencing sub-entity property is not expanded)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder selectFrom(final Class<?> entityClass, final boolean includeSubEntityProperties, final Set<String> excludedPropNames) {
        return selectFrom(entityClass, SqlBuilder.tableAlias(entityClass), includeSubEntityProperties, excludedPropNames);
    }

    /**
     * Creates a complete SELECT FROM statement with all options.
     *
     * <p>Exclusions follow {@link #select(Class, boolean, Set)}. For example, a case-insensitive
     * sorted set containing {@code CUSTOMER} excludes the entire {@code customer} sub-entity
     * and its table reference.</p>
     *
     * <p><b>&#9888;&#65039;</b> Included sub-entity tables are emitted as comma-separated table references;
     * no relationship or join predicate is inferred. A {@code JOIN} binds tighter than the comma, so the {@code ON}
     * condition of a join appended to such a builder can reference only the last listed table:
     * {@code FROM account a, device INNER JOIN orders o ON a.id = o.account_id} is rejected by PostgreSQL and MySQL.
     * Use {@code includeSubEntityProperties = false} with explicit joins when further joins are needed.</p>
     *
     * <p>A sub-entity property is included only when the parent entity maps it: a {@code @NonColumn} or
     * transient sub-entity, one listed in {@code @Table(nonColumnFields)}, or one missing from a non-empty
     * {@code @Table(columnFields)} list contributes neither nested columns nor a table reference. Likewise, a sub-entity
     * table is listed only while at least one of its {@code root.prop} columns remains selected (a sub-entity whose own
     * properties are all nested beans or non-column properties is never listed).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<String> excluded = N.asSet("password", "internalNotes");
     * String sql = PSC.selectFrom(Account.class, "a", true, excluded)
     *                 .where(Filters.greaterThan("a.status", 1))
     *                 .build().query();
     * // Selects account (alias 'a') plus its sub-entity columns, excluding password and internalNotes
     * }</pre>
     *
     * @param entityClass the entity class to select from
     * @param tableAlias the table alias to use (with {@code includeSubEntityProperties}, when the generated FROM clause lists at least
     *        one sub-entity table, a {@code null}, empty, or blank alias falls back to the entity's
     *        {@code @Table} alias, keeping the parent columns qualified next to the sub-entity tables; if the entity declares no
     *        {@code @Table} alias either, the parent columns and the property references of later WHERE, ORDER BY and ON clauses
     *        are qualified with the bare mapped table name, as in {@code FROM users, addresses WHERE users.id = ?})
     * @param includeSubEntityProperties whether to include properties of nested entity objects
     * @param excludedPropNames set of property names to exclude from selection
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class, no selectable property
     *                                  remains after exclusions are applied, maps a selected property to an expression with an unterminated quote or SQL comment token,
     *                                  or the class resolves to a blank or comment-only mapped table name
     *                                  (or one consisting only of control or space characters, containing an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ending inside a line comment under this DSL's dialect, such as {@code t -- note}, or {@code #tmp} on MySQL; when {@code includeSubEntityProperties} is
     *                                  {@code true} and the generated FROM clause lists at least one sub-entity table, also {@code t // note} on any dialect,
     *                                  and each included sub-entity's mapped table name is checked the same way), or if
     *                                  {@code tableAlias} (or the {@code @Table} alias it falls back to, which is checked only when the FROM clause
     *                                  lists a sub-entity table, or an included sub-entity's {@code @Table} alias)
     *                                  is an unquoted reserved SQL keyword, multi-token, or has a line break, SQL comment, incomplete {@code AS} declaration or invalid quoted identifier,
     *         or if two included sub-entity properties would read the same table reference (same table and alias; a
     *         self-referencing sub-entity property is not expanded)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder selectFrom(final Class<?> entityClass, final String tableAlias, final boolean includeSubEntityProperties,
            final Set<String> excludedPropNames) {
        N.checkArgNotNull(entityClass, SqlBuilder.SELECTION_PART_MSG);
        final boolean includesSubEntityTables = SqlBuilder.hasSubEntityToInclude(entityClass, includeSubEntityProperties);
        // No defensive copy of excludedPropNames: select(...) consumes it immediately (QueryUtil.selectPropNames neither
        // retains nor caches it), and both the select list and the FROM table references are built from the resulting
        // builder._propOrColumnNames, so a later caller mutation cannot desync them.
        final SqlBuilder builder = select(entityClass, includeSubEntityProperties, excludedPropNames);

        try {
            if (includesSubEntityTables) {
                final List<String> selectTableNames = builder.buildValidatedSubEntityFromTableRefs(entityClass, tableAlias, builder._propOrColumnNames);
                // Like selectFrom(List): the @Table alias fallback applies only when the FROM clause actually lists a
                // sub-entity table, not when every sub-entity column has been excluded.
                if (selectTableNames.size() > 1) {
                    return builder.from(entityClass, selectTableNames);
                }
            }

            return builder.from(entityClass, tableAlias);
        } catch (final Throwable e) { // NOSONAR - a sneakily thrown checked exception must release the builder too
            releaseFailedBuilder(builder, e);
            throw e;
        }
    }

    /**
     * Creates a SELECT statement for multiple entity classes (for joins).
     *
     * <p>This method is designed for queries that need to select from multiple tables,
     * typically used with joins. Each entity gets both a table alias and a class alias
     * for proper result mapping. Property names are rendered according to this DSL's naming policy.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select(Account.class, "a", "account",
     *                        Order.class, "o", "order")
     *                 .from("account a")
     *                 .innerJoin("orders o").on("a.id = o.account_id")
     *                 .build().query();
     * // Output: SELECT a.id AS "account.id", a.first_name AS "account.firstName", ...,
     * //                o.id AS "order.id", o.order_date AS "order.orderDate", ...
     * }</pre>
     *
     * @param entityClassA first entity class
     * @param tableAliasA table alias for first entity
     * @param classAliasA property prefix for first entity results
     * @param entityClassB second entity class
     * @param tableAliasB table alias for second entity
     * @param classAliasB property prefix for second entity results
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if either entity class is {@code null}; if a non-empty table or class alias is
     *                                  blank (including Unicode space and ASCII control characters), quoted, invalid as a qualifier, or contains a line break or SQL comment token; if either entity
     *                                  class is not a valid entity bean class; or if the two selections together resolve
     *                                  to no selectable property
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @deprecated hard to read at the call site (positional arguments) and limited to exactly two
     *             entities. Build a {@link Selection} per table (e.g. with {@code Selection.builder(Entity.class)})
     *             and pass them to {@link #select(List)}, which is self-documenting and supports any
     *             number of tables.
     */
    @Deprecated
    public SqlBuilder select(final Class<?> entityClassA, final String tableAliasA, final String classAliasA, final Class<?> entityClassB,
            final String tableAliasB, final String classAliasB) {
        return select(entityClassA, tableAliasA, classAliasA, null, entityClassB, tableAliasB, classAliasB, null);
    }

    /**
     * Creates a SELECT statement for multiple entity classes with exclusions.
     *
     * <p>Extended version that allows excluding specific properties from each entity
     * in the multi-table select. This is useful for joins where you don't need all
     * properties from each table.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<String> userExclude = N.asSet("password", "salt");
     * Set<String> orderExclude = N.asSet("internalNotes");
     *
     * String sql = PSC.select(Account.class, "a", "account", userExclude,
     *                        Order.class, "o", "order", orderExclude)
     *                 .from("account a")
     *                 .innerJoin("orders o").on("a.id = o.account_id")
     *                 .build().query();
     * }</pre>
     *
     * @param entityClassA first entity class
     * @param tableAliasA table alias for first entity
     * @param classAliasA property prefix for first entity results
     * @param excludedPropNamesA excluded properties for first entity
     * @param entityClassB second entity class
     * @param tableAliasB table alias for second entity
     * @param classAliasB property prefix for second entity results
     * @param excludedPropNamesB excluded properties for second entity
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if either entity class is {@code null}; if a non-empty table or class alias is
     *                                  blank (including Unicode space and ASCII control characters), quoted, invalid as a qualifier, or contains a line break or SQL comment token; if either entity
     *                                  class is not a valid entity bean class; or if the two selections together resolve
     *                                  to no selectable property after exclusions are applied
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @deprecated hard to read at the call site (positional arguments) and limited to exactly two
     *             entities. Build a {@link Selection} per table (e.g. with {@code Selection.builder(Entity.class)})
     *             and pass them to {@link #select(List)}, which is self-documenting and supports any
     *             number of tables.
     */
    @Deprecated
    public SqlBuilder select(final Class<?> entityClassA, final String tableAliasA, final String classAliasA, final Set<String> excludedPropNamesA,
            final Class<?> entityClassB, final String tableAliasB, final String classAliasB, final Set<String> excludedPropNamesB) {
        N.checkArgNotNull(entityClassA, SqlBuilder.SELECTION_PART_MSG);
        N.checkArgNotNull(entityClassB, SqlBuilder.SELECTION_PART_MSG);

        final List<Selection> multiSelects = new ArrayList<>(2);
        multiSelects.add(Selection.builder(entityClassA).tableAlias(tableAliasA).classAlias(classAliasA).excludedPropNames(excludedPropNamesA).build());
        multiSelects.add(Selection.builder(entityClassB).tableAlias(tableAliasB).classAlias(classAliasB).excludedPropNames(excludedPropNamesB).build());

        return createSelectBuilder(validateAndNormalizeSelections(multiSelects));
    }

    /**
     * Creates a SELECT statement from a single {@link Selection} descriptor.
     *
     * <p>This is the singular companion to {@link #select(List)}: it wraps the given {@code selection}
     * in a one-element list. Prefer it over the positional {@code select(Class, ...)} overloads when you
     * need full control (table alias, class alias, sub-entity inclusion, property exclusion) over a
     * single entity, because each attribute is set through a named {@link Selection.SelectionBuilder} method rather than
     * by argument position.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.select(Selection.builder(Account.class)
     *                 .tableAlias("a")
     *                 .classAlias("account")
     *                 .excludedPropNames(N.asSet("password"))
     *                 .build())
     *         .from("account a")
     *         .build().query();
     * // Output: SELECT a.id AS "account.id", a.first_name AS "account.firstName", ... FROM account a
     * }</pre>
     *
     * @param selection the selection descriptor defining the entity, aliases, and property filtering; must not be {@code null}
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code selection} is {@code null}, has a {@code null}, empty, or blank
     *                                  included property name, carries a blank (including Unicode space and ASCII control characters), quoted, invalid as a qualifier, or comment-bearing table or
     *                                  class alias, resolves to no selectable property, or has an entity class that is
     *                                  not a valid entity bean class and lists no included property names (or that is
     *                                  neither a bean nor a {@code Map} type and has a table alias). A Map selection
     *                                  with a table alias qualifies its plain column names with that alias. Two included
     *                                  sub-entity properties that would read the same table reference (same table and
     *                                  alias), or a selected sub-entity property that references the entity's own class,
     *                                  are rejected by the {@code from(...)} call that renders the selection
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @see #select(List)
     * @see Selection
     */
    public SqlBuilder select(final Selection selection) {
        N.checkArgNotNull(selection, cs.selection);

        final List<Selection> snapshots = new ArrayList<>(1);
        snapshots.add(selection);
        return createSelectBuilder(validateAndNormalizeSelections(snapshots));
    }

    /**
     * Creates a SELECT statement for multiple entities using Selection descriptors.
     *
     * <p>This is the most flexible method for multi-entity queries, allowing any number
     * of entities with full control over aliases, sub-entities, and exclusions. Each
     * Selection object defines how to select from one entity. The input list is snapshotted before
     * validation and building; each immutable descriptor already owns immutable property collections,
     * so later caller mutations cannot change the deferred SQL.</p>
     *
     * <p>Since the caller writes the FROM clause, a selection's columns are qualified only by its own
     * {@link Selection#tableAlias() table alias}; unlike {@link #selectFrom(List)}, there is no fallback to the
     * entity's {@code @Table} alias. Give a selection that includes sub-entity properties an explicit table alias
     * matching the FROM clause, so its parent columns are not ambiguous next to the qualified sub-entity columns.
     * Both {@code "a"} and {@code "AS a"} qualify columns with {@code a.}. The alias must identify one table.
     * An expression in any selection can use another selection's alias, for example {@code MAX(a.devices.name)}.
     * Include the device table in the FROM clause when using that path. Two different child properties
     * of the same entity cannot share a table reference, even across separate selections.
     * Leading and trailing control and space characters (including Unicode spaces such as {@code U+00A0}) are
     * stripped from each table and class alias, as {@link #selectFrom(Class, String)} strips its alias.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Selection> selections = Arrays.asList(
     *     Selection.builder(Account.class).tableAlias("a").classAlias("account").build(),
     *     Selection.builder(Order.class).tableAlias("o").classAlias("order")
     *         .includedPropNames(Arrays.asList("id", "total")).build(),
     *     Selection.builder(Product.class).tableAlias("p").classAlias("product")
     *         .excludedPropNames(N.asSet("description")).build()
     * );
     *
     * String sql = PSC.select(selections)
     *                 .from("account a")
     *                 .innerJoin("orders o").on("a.id = o.account_id")
     *                 .innerJoin("order_items oi").on("o.id = oi.order_id")
     *                 .innerJoin("products p").on("oi.product_id = p.id")
     *                 .build().query();
     * }</pre>
     *
     * @param selections list of Selection objects defining what to select from each entity
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code selections} is {@code null} or empty, contains a null or non-{@link Selection} element,
     *                                  a {@code null}, empty, or blank included property name, or a blank (including Unicode space and ASCII control characters), quoted, invalid as a qualifier, or
     *                                  comment-bearing table or class alias, resolves to no properties in total, or
     *                                  contains a selection whose entity class is not a valid entity bean class and that
     *                                  lists no included property names (or whose class is neither a bean nor a
     *                                  {@code Map} type and that has a table alias). A Map selection with a table alias
     *                                  qualifies its plain column names with that alias. An included property name (or its
     *                                  inline {@code AS} alias) that contains a SQL comment token or leaves a quote open,
     *                                  two included sub-entity properties that would read the same table reference (same table
     *                                  and alias), or a selected sub-entity property that references the entity's own class,
     *                                  are rejected by the {@code from(...)} call that renders the selections
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder select(final List<Selection> selections) {
        return createSelectBuilder(snapshotSelections(selections));
    }

    /**
     * Creates a SELECT FROM statement for multiple entity classes.
     *
     * <p>This convenience method combines select() and from() for multi-table queries.
     * The FROM clause is automatically generated based on the entity classes and their
     * aliases.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.selectFrom(Account.class, "a", "account",
     *                            Order.class, "o", "order")
     *                 .where(Filters.expr("a.id = o.account_id"))
     *                 .build().query();
     * // Automatically generates appropriate FROM clause
     * }</pre>
     *
     * @param entityClassA first entity class
     * @param tableAliasA table alias for first entity
     * @param classAliasA property prefix for first entity
     * @param entityClassB second entity class
     * @param tableAliasB table alias for second entity
     * @param classAliasB property prefix for second entity
     * @return a new SqlBuilder instance with SELECT and FROM configured
     * @throws IllegalArgumentException if either entity class is {@code null}; if a non-empty table or class alias is
     *                                  blank (including Unicode space and ASCII control characters), quoted, invalid as a qualifier, or contains a line break or SQL comment token; if the two
     *                                  selections together resolve to no selectable property; if either entity class
     *                                  is not a valid entity bean class; if different tables share a qualifier; or if the generated FROM clause is blank,
     *                                  or lists a mapped table name that consists only of comments, contains an unterminated block comment or ends inside a line comment (such as
     *                                  {@code t -- note}, or {@code t // note} on any dialect, including when followed by a trailing line break) or inside one under this DSL's dialect
     *                                  (such as {@code #tmp} on MySQL)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @deprecated hard to read at the call site (positional arguments) and limited to exactly two
     *             entities. Build a {@link Selection} per table (e.g. with {@code Selection.builder(Entity.class)})
     *             and pass them to {@link #selectFrom(List)}, which is self-documenting and supports any
     *             number of tables.
     */
    @Deprecated
    public SqlBuilder selectFrom(final Class<?> entityClassA, final String tableAliasA, final String classAliasA, final Class<?> entityClassB,
            final String tableAliasB, final String classAliasB) {
        return selectFrom(entityClassA, tableAliasA, classAliasA, null, entityClassB, tableAliasB, classAliasB, null);
    }

    /**
     * Creates a SELECT FROM statement for multiple entity classes with exclusions.
     *
     * <p>Extended version allowing property exclusions for each entity in the query.
     * The FROM clause is automatically generated.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Set<String> userExclude = N.asSet("password");
     * String sql = PSC.selectFrom(Account.class, "a", "account", userExclude,
     *                            Order.class, "o", "order", null)
     *                 .where(Filters.expr("a.id = o.account_id"))
     *                 .build().query();
     * }</pre>
     *
     * @param entityClassA first entity class
     * @param tableAliasA table alias for first entity
     * @param classAliasA property prefix for first entity
     * @param excludedPropNamesA excluded properties for first entity
     * @param entityClassB second entity class
     * @param tableAliasB table alias for second entity
     * @param classAliasB property prefix for second entity
     * @param excludedPropNamesB excluded properties for second entity
     * @return a new SqlBuilder instance with SELECT and FROM configured
     * @throws IllegalArgumentException if either entity class is {@code null}; if a non-empty table or class alias is
     *                                  blank (including Unicode space and ASCII control characters), quoted, invalid as a qualifier, or contains a line break or SQL comment token; if the two
     *                                  selections together resolve to no selectable property after exclusions are
     *                                  applied; if either entity class is not a valid entity bean class; or if the
     *                                  generated FROM clause is blank, assigns one qualifier to different tables, or lists a mapped table
     *                                  name that consists only of comments, contains an unterminated block comment or ends inside a line comment (such as
     *                                  {@code t -- note}, or {@code t // note} on any dialect, including when followed by a trailing line break) or inside one under this DSL's dialect
     *                                  (such as {@code #tmp} on MySQL)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @deprecated hard to read at the call site (positional arguments) and limited to exactly two
     *             entities. Build a {@link Selection} per table (e.g. with {@code Selection.builder(Entity.class)})
     *             and pass them to {@link #selectFrom(List)}, which is self-documenting and supports any
     *             number of tables.
     */
    @Deprecated
    public SqlBuilder selectFrom(final Class<?> entityClassA, final String tableAliasA, final String classAliasA, final Set<String> excludedPropNamesA,
            final Class<?> entityClassB, final String tableAliasB, final String classAliasB, final Set<String> excludedPropNamesB) {
        N.checkArgNotNull(entityClassA, SqlBuilder.SELECTION_PART_MSG);
        N.checkArgNotNull(entityClassB, SqlBuilder.SELECTION_PART_MSG);

        final List<Selection> multiSelects = new ArrayList<>(2);
        multiSelects.add(Selection.builder(entityClassA).tableAlias(tableAliasA).classAlias(classAliasA).excludedPropNames(excludedPropNamesA).build());
        multiSelects.add(Selection.builder(entityClassB).tableAlias(tableAliasB).classAlias(classAliasB).excludedPropNames(excludedPropNamesB).build());

        return selectFromSnapshots(validateAndNormalizeSelections(multiSelects));
    }

    /**
     * Creates a SELECT ... FROM statement from a single {@link Selection} descriptor.
     *
     * <p>This is the singular companion to {@link #selectFrom(List)}: it wraps the given {@code selection}
     * in a one-element list and auto-generates the FROM clause. Prefer it over the positional
     * {@code selectFrom(Class, ...)} overloads when configuring a single entity, since each attribute is
     * set through a named {@link Selection.SelectionBuilder} method rather than by argument position.
     * An alias-less selection that lists sub-entity tables falls back to the entity's {@code @Table} alias,
     * as described in {@link #selectFrom(List)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.selectFrom(Selection.builder(Account.class)
     *                 .tableAlias("a")
     *                 .classAlias("account")
     *                 .includeSubEntityProperties(true)
     *                 .build())
     *         .where(Filters.equal("a.status", 1))
     *         .build().query();
     * // The FROM clause lists "account a" followed by the selected sub-entity tables
     * }</pre>
     *
     * @param selection the selection descriptor defining the entity, aliases, and property filtering; must not be {@code null}
     * @return a new SqlBuilder instance with SELECT and FROM configured
     * @throws IllegalArgumentException if {@code selection} is {@code null}, has a {@code null}, empty, or blank
     *                                  included property name, or an included property name (or its inline {@code AS} alias) that contains a SQL comment token or leaves a quote open, carries a blank (including Unicode space and ASCII control characters), quoted, invalid as a qualifier, or comment-bearing table or
     *                                  class alias, resolves to no selectable property, has an entity class that is
     *                                  not a valid entity bean class, or produces a blank generated FROM clause,
     *                                  or lists a mapped table name that is comment-only, contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker, or ends inside a line comment
     *                                  (such as {@code t -- note}, or {@code t // note} on any dialect) or inside one under this DSL's dialect
     *                                  (such as {@code #tmp} on MySQL),
     *                                  or the selection's fallback {@code @Table} alias or an included sub-entity's {@code @Table} alias is an unquoted reserved SQL keyword, multi-token, or has a line break, SQL comment, incomplete {@code AS} declaration or invalid quoted identifier,
     *         or if two included sub-entity properties would read the same table reference (same table and alias),
     *         or a selected sub-entity property references the entity's own class
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @see #selectFrom(List)
     * @see Selection
     */
    public SqlBuilder selectFrom(final Selection selection) {
        N.checkArgNotNull(selection, cs.selection);

        final List<Selection> snapshots = new ArrayList<>(1);
        snapshots.add(selection);
        return selectFromSnapshots(validateAndNormalizeSelections(snapshots));
    }

    /**
     * Creates a SELECT FROM statement for multiple entity selections.
     *
     * <p>Most flexible method for multi-entity queries with automatic FROM clause generation.
     * Each Selection object can have different configurations for its entity. The input list is
     * snapshotted once, and each descriptor is immutable, so the generated SELECT and FROM clauses
     * cannot observe different caller mutations.</p>
     *
     * <p>The generated FROM clause contains comma-separated table references, including any selected
     * sub-entity tables. No relationship predicates are inferred; supply them explicitly to avoid
     * returning the Cartesian product of the tables. Use {@link #select(List)} with explicit join
     * methods when an outer join or another specific join type is needed. A sub-entity named explicitly in a
     * selection's included property names is expanded and its table listed even when the parent's column
     * mapping excludes it from default projections. A mapped path such as {@code people.homeAddress.city}
     * adds the table supplying {@code city}. Include a column of {@code people} as well if that
     * intermediate table is needed for a relationship predicate. Aliases are visible to all selections.
     * For example, if one selection declares {@code a} for {@code Account}, another can select
     * {@code MAX(a.devices.name) AS latest}. The generated FROM clause lists the device table once.
     * Distinct child properties of the same entity cannot share a table reference, even when the
     * properties appear in separate selections. Use explicit joins with distinct aliases in that case.</p>
     *
     * <p>A selection without a table alias whose FROM entry lists a sub-entity table falls back to the entity's
     * {@code @Table} alias (if it declares one) for both its columns and its FROM entry, exactly like
     * {@link #selectFrom(Class, String, boolean, Set)}; this keeps the parent columns qualified next to the
     * sub-entity tables, so a column name shared by parent and sub-entity (e.g. {@code id}) is not ambiguous. If the
     * entity declares no {@code @Table} alias either, its parent columns and the property references of later WHERE,
     * ORDER BY and ON clauses are qualified with the bare mapped table name instead
     * ({@code SELECT users.id AS "id", ... FROM users, addresses WHERE users.id = ?}).
     * A table alias such as {@code "AS a"} qualifies columns with {@code a.}. The generated FROM
     * clause keeps the first declaration when both {@code account AS a} and {@code account a} occur.
     * Different tables must have distinct qualifiers. The optional {@code AS} may appear once
     * and must be followed by one identifier. A table alias cannot include additional table references or a column list.
     * Leading and trailing control and space characters (including Unicode spaces such as {@code U+00A0}) are
     * stripped from each table and class alias, as {@link #selectFrom(Class, String)} strips its alias.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Selection> selections = Arrays.asList(
     *     Selection.builder(Account.class).tableAlias("a").classAlias("account").build(),
     *     Selection.builder(Order.class).tableAlias("o").classAlias("order")
     *         .includeSubEntityProperties(true).build(),
     *     Selection.builder(Product.class).tableAlias("p").classAlias("product")
     *         .excludedPropNames(N.asSet("details")).build()
     * );
     *
     * String sql = PSC.selectFrom(selections)
     *                 .where(Filters.equal("a.status", "active"))
     *                 .build().query();
     * }</pre>
     *
     * @param selections list of Selection objects defining what to select from each entity
     * @return a new SqlBuilder instance with SELECT and FROM configured
     * @throws IllegalArgumentException if {@code selections} is {@code null} or empty, contains a null or non-{@link Selection} element,
     *                                  a {@code null}, empty, or blank included property name, or an included property name (or its inline {@code AS} alias) that contains a SQL comment token or leaves a quote open, or a blank (including Unicode space and ASCII control characters), quoted, invalid as a qualifier, or
     *                                  comment-bearing table or class alias, resolves to no properties in total,
     *                                  contains an entity class that is not a valid entity bean class, or produces a
     *                                  blank generated FROM clause, assigns one qualifier to different tables,
     *                                  or lists a mapped table name that is comment-only, contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker, or ends inside a line comment
     *                                  (such as {@code t -- note}, or {@code t // note} on any dialect) or inside one under this DSL's dialect
     *                                  (such as {@code #tmp} on MySQL),
     *                                  or a parent selection's fallback {@code @Table} alias or an included sub-entity's {@code @Table} alias is an unquoted reserved SQL keyword, multi-token, or has a line break, SQL comment, incomplete {@code AS} declaration or invalid quoted identifier,
     *         or if two included sub-entity properties would read the same table reference (same table and alias),
     *         or a selected sub-entity property references the entity's own class
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder selectFrom(final List<Selection> selections) {
        return selectFromSnapshots(snapshotSelections(selections));
    }

    private SqlBuilder selectFromSnapshots(final List<Selection> selectionSnapshots) {
        // Resolve each selection's listed sub-entity tables once for the alias fallback, FROM clause and dialect checks.
        final SqlBuilder.ListedSubEntityMemo listedSubEntities = new SqlBuilder.ListedSubEntityMemo(selectionSnapshots, namingPolicy, sqlDialect);
        applySubEntityTableAliasFallback(selectionSnapshots, listedSubEntities);

        final String fromClause = SqlBuilder.getFromClause(selectionSnapshots, namingPolicy, listedSubEntities);
        final SqlBuilder builder = createSelectBuilder(selectionSnapshots);

        try {
            builder.checkSelectionTableAliasesAndNames(selectionSnapshots, listedSubEntities);
            // getFromClause (duplicate sub-entity table references) and the check above covered every selection's
            // sub-entity tables, so rendering the select list need not resolve them a second time.
            builder._subEntityValidatedMultiSelects = selectionSnapshots;
            builder._generatedFromMemo = listedSubEntities;
            try {
                return builder.from(fromClause);
            } finally {
                builder._generatedFromMemo = null;
            }
        } catch (final Throwable e) { // NOSONAR - a sneakily thrown checked exception must release the builder too
            releaseFailedBuilder(builder, e);
            throw e;
        }
    }

    /**
     * Creates a COUNT(*) query for a table.
     *
     * <p>Convenience method for generating count queries. This is equivalent to
     * {@code select("count(*)").from(tableName)} but more expressive.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.selectCountFrom("account")
     *                 .where(Filters.equal("status", "active"))
     *                 .build().query();
     * // Output: SELECT count(*) FROM account WHERE status = ?
     * }</pre>
     *
     * <p><b>Note:</b> unlike {@code insert(String)}, whose String argument is a column name, and
     * {@code select(String)}, whose String argument is a select expression, the argument here is a
     * <em>table name</em> and a {@code FROM} clause is emitted immediately &mdash;
     * {@code selectCountFrom("id")} would generate {@code SELECT count(*) FROM id}.</p>
     *
     * @param tableName the table to count rows from
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code tableName} is {@code null} or empty, contains only comments, controls or spaces,
     *         or contains an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker
     */
    public SqlBuilder selectCountFrom(final String tableName) {
        // Validate once with arg name "tableName" before borrowing a pooled buffer, then let
        // fromValidatedCountTable skip the redundant table-reference scan.
        AbstractQueryBuilder.checkTableNameNotBlank(tableName, cs.tableName);
        checkNoUnterminatedBlockComment(tableName);
        checkTableReference(tableName);

        final SqlBuilder builder = createColumnBuilder(OperationType.QUERY, SqlBuilder.COUNT_ALL_LIST);

        try {
            return builder.fromValidatedCountTable(tableName);
        } catch (final Throwable e) { // NOSONAR - a sneakily thrown checked exception must release the builder too
            releaseFailedBuilder(builder, e);
            throw e;
        }
    }

    /**
     * Creates a COUNT(*) query for an entity class.
     *
     * <p>The table name is derived from the entity class name or @Table annotation, and the entity's
     * {@code @Table} alias, if it declares one, is used as the table alias (as by {@code from(Class)}) and qualifies the
     * columns in WHERE conditions; the example below assumes an entity without one.
     * This is a convenient way to count rows with entity class mapping for proper
     * property name conversion in WHERE conditions.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.selectCountFrom(Account.class)
     *                 .where(Filters.isNotNull("email"))
     *                 .build().query();
     * // Output: SELECT count(*) FROM account WHERE email IS NOT NULL
     * }</pre>
     *
     * @param entityClass the entity class to count
     * @return a new SqlBuilder instance configured for SELECT operation
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is not a valid entity bean class,
     *                                  or resolves to a blank or comment-only mapped table name
     *                                  (or one consisting only of control or space characters, containing an unterminated block comment or an ambiguous MyBatis <code>#{...}</code> marker,
     *                                  or ending inside a line comment under this DSL's dialect, such as {@code t -- note}, or {@code #tmp} on MySQL),
     *                                  or if its {@code @Table} alias is an unquoted reserved SQL keyword, multi-token, or has a line break, SQL comment, incomplete {@code AS} declaration or invalid quoted identifier
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    public SqlBuilder selectCountFrom(final Class<?> entityClass) {
        N.checkArgNotNull(entityClass, SqlBuilder.SELECTION_PART_MSG);

        final SqlBuilder builder = createColumnBuilder(OperationType.QUERY, SqlBuilder.COUNT_ALL_LIST);

        try {
            // from(...) rejects a class without bean properties, but only after createColumnBuilder(...) has already
            // allocated a builder backed by a pooled StringBuilder; release that builder on failure so
            // the rejected call cannot leak the pooled buffer.
            return builder.from(entityClass);
        } catch (final Throwable e) { // NOSONAR - a sneakily thrown checked exception must release the builder too
            releaseFailedBuilder(builder, e);
            throw e;
        }
    }

    /**
     * Renders a condition as a standalone SQL fragment, using the given entity class for property-to-column mapping.
     *
     * <p>This method is useful for generating just the WHERE clause portion of a query
     * with proper property-to-column name mapping. The resulting builder is condition-only: it emits no
     * {@code SELECT}/{@code FROM} and adds no clause keyword of its own; a plain predicate renders bare
     * (e.g. {@code first_name = ?}), while a clause or {@link com.landawn.abacus.query.condition.Criteria} argument renders with its own
     * keyword(s) (e.g. {@code WHERE id = ? ORDER BY id}). An empty junction renders as its Boolean
     * identity ({@code 1 = 1} / {@code 1 = 0}).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Condition cond = Filters.and(
     *     Filters.equal("firstName", "John"),
     *     Filters.like("email", "%@example.com")
     * );
     *
     * String sql = PSC.renderCondition(cond, Account.class).build().query();
     * // Output: (first_name = ?) AND (email LIKE ?)
     * }</pre>
     *
     * @param condition the condition to render (must not be {@code null})
     * @param entityClass the entity class used for property-to-column mapping (may be {@code null})
     * @return a new SqlBuilder instance containing the rendered condition SQL
     * @throws IllegalArgumentException if {@code condition} is {@code null}, {@code entityClass} is not {@code null} and is not a valid
     *                                  entity bean class, or inspected entity metadata has invalid property mappings;
     *                                  if it is a {@code Where} or {@code Having} clause
     *                                  whose condition is not a predicate (for example a Criteria, standalone sub-query, SQL
     *                                  clause, JOIN, or {@code ON}/{@code USING} connector); if it is a clause other than a
     *                                  {@code Where}, {@code GroupBy}, {@code Having}, {@code OrderBy}, {@code Limit}, or
     *                                  set-operation clause (for example a custom {@code OFFSET} clause);
     *                                  if it is or contains a condition type that cannot be rendered or an incompatible subquery;
     *                                  or, under {@code RAW_SQL}, a value is a non-finite floating-point number or
     *                                  a {@code Number} whose text is not a decimal SQL literal; or, on H2, it is or contains
     *                                  (directly, in a Criteria, or in a structured sub-query) a {@code GROUP BY} or
     *                                  {@code ORDER BY} clause whose raw expression, such as the sort keys of
     *                                  {@code Filters.orderBy(...)}, contains a {@code //} line comment outside quoted text
     *                                  (see {@link AbstractQueryBuilder#append(Condition)}); or a structured sub-query's entity
     *                                  class maps to a table name that {@link AbstractQueryBuilder#from(Class)} rejects (an
     *                                  unterminated block comment, or a trailing line comment under this DSL's dialect)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws IllegalStateException if {@code condition} is a {@link com.landawn.abacus.query.condition.Criteria} carrying joins,
     *                               set operations, or a select modifier, or is a standalone set-operation clause:
     *                               a condition-only builder has no SELECT segment for them to attach to; or a
     *                               named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws RuntimeException if a custom condition renderer, value renderer, or named-parameter handler throws an exception
     */
    public SqlBuilder renderCondition(final Condition condition, final Class<?> entityClass) {
        N.checkArgNotNull(condition, cs.condition);

        if (entityClass != null) {
            Beans.checkBeanClass(entityClass);
        }

        final SqlBuilder instance = entityClass == null ? createBuilder(OperationType.QUERY) : createEntityBuilder(OperationType.QUERY, entityClass);

        try {
            instance._isForConditionOnly = true;
            instance.append(condition);

            return instance;
        } catch (final Throwable e) { // NOSONAR - a sneakily thrown checked exception must release the builder too
            releaseFailedBuilder(instance, e);
            throw e;
        }
    }

    /**
     * Renders a condition as a standalone SQL fragment without an entity class.
     * Property names are converted according to this DSL's naming policy only; no
     * property-to-column mapping is applied. Equivalent to
     * {@code renderCondition(condition, null)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String sql = PSC.renderCondition(Filters.equal("firstName", "John")).build().query();
     * // Output: first_name = ?
     * }</pre>
     *
     * @param condition the condition to render (must not be {@code null})
     * @return a new SqlBuilder instance containing the rendered condition SQL
     * @throws IllegalArgumentException if {@code condition} is {@code null}; if it is a {@code Where} or {@code Having} clause
     *                                  whose condition is not a predicate (for example a Criteria, standalone sub-query, SQL
     *                                  clause, JOIN, or {@code ON}/{@code USING} connector); if it is a clause other than a
     *                                  {@code Where}, {@code GroupBy}, {@code Having}, {@code OrderBy}, {@code Limit}, or
     *                                  set-operation clause (for example a custom {@code OFFSET} clause);
     *                                  if it is or contains a condition type that cannot be rendered or an incompatible subquery;
     *                                  or, under {@code RAW_SQL}, a value is a non-finite floating-point number or
     *                                  a {@code Number} whose text is not a decimal SQL literal; or, on H2, it is or contains
     *                                  (directly, in a Criteria, or in a structured sub-query) a {@code GROUP BY} or
     *                                  {@code ORDER BY} clause whose raw expression, such as the sort keys of
     *                                  {@code Filters.orderBy(...)}, contains a {@code //} line comment outside quoted text
     *                                  (see {@link AbstractQueryBuilder#append(Condition)}); or a structured sub-query's entity
     *                                  class maps to a table name that {@link AbstractQueryBuilder#from(Class)} rejects (an
     *                                  unterminated block comment, or a trailing line comment under this DSL's dialect)
     * @throws IllegalStateException if {@code condition} is a {@link com.landawn.abacus.query.condition.Criteria} carrying joins,
     *                               set operations, or a select modifier, or is a standalone set-operation clause:
     *                               a condition-only builder has no SELECT segment for them to attach to; or a
     *                               named-parameter handler emits an empty token under {@code NAMED_SQL}
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer, value renderer, or named-parameter handler throws an exception
     * @see #renderCondition(Condition, Class)
     */
    public SqlBuilder renderCondition(final Condition condition) {
        return renderCondition(condition, null);
    }

    /**
     * Releases the pooled resources of a builder that cannot be returned to the caller, suppressing
     * any secondary cleanup failure so the original setup exception is preserved.
     *
     * <p>Callers catch {@code Throwable}, not {@code RuntimeException | Error}: a user callback (a named-parameter
     * handler written in Kotlin or with {@code @SneakyThrows}, a value's {@code toString()}) can throw a checked
     * exception sneakily, and it must not skip this cleanup. Precise rethrow keeps their signatures unchanged.</p>
     */
    private static void releaseFailedBuilder(final SqlBuilder builder, final Throwable failure) {
        try {
            builder.releaseResources();
        } catch (final Throwable cleanupFailure) { // NOSONAR - a sneaky checked cleanup failure must not replace the original failure
            if (cleanupFailure != failure) {
                failure.addSuppressed(cleanupFailure);
            }
        }
    }

    /** Check the actual text emitted by UPDATE and DELETE before borrowing a pooled builder. */
    private String checkedDmlTarget(final String tableName) {
        AbstractQueryBuilder.checkTableNameNotBlank(tableName, cs.tableName);
        final String target = QueryUtil.stripControlAndSpacePadding(tableName);
        checkNoUnterminatedBlockComment(target);
        checkTableReference(target);
        return target;
    }

    private void checkTableReference(final String tableName) {
        if (!AbstractQueryBuilder.hasTableReferenceToken(tableName, sqlDialect)) {
            throw new IllegalArgumentException("tableName must contain more than comments: " + tableName);
        }
    }

    /**
     * Rejects a target table name that opens a block comment it never closes. Checked here, before a
     * builder is allocated, so the failure surfaces at the call that received the bad name and no pooled builder is
     * leaked. UPDATE/DELETE statement initialization also re-checks the same text as a backstop when a table name is
     * set by other means.
     *
     * @throws IllegalArgumentException if {@code tableName} contains an unterminated block comment
     */
    private static void checkNoUnterminatedBlockComment(final String tableName) {
        final String rejection = AbstractQueryBuilder.unterminatedBlockCommentRejection(cs.tableName, tableName);

        if (rejection != null) {
            throw new IllegalArgumentException(rejection);
        }
    }

    /**
     * Validates the alias of every entry in the given property/column-name-to-alias map.
     *
     * @param propOrColumnNameAliases map of property/column names to their aliases (must not be {@code null})
     * @throws IllegalArgumentException if {@code propOrColumnNameAliases} is {@code null}, or any alias is {@code null}
     *                                  or blank (including Unicode space and ASCII control characters), contains a quote
     *                                  character, a line break, or an SQL comment token
     * @see #validateColumnAlias(String, String)
     */
    static void validateColumnAliases(final Map<String, String> propOrColumnNameAliases) {
        N.checkArgNotNull(propOrColumnNameAliases, cs.propOrColumnNameAliases);

        for (final Map.Entry<String, ?> entry : propOrColumnNameAliases.entrySet()) {
            final Object alias = entry.getValue();
            if (alias != null && !(alias instanceof String)) {
                throw new IllegalArgumentException("Column alias for '" + entry.getKey() + "' must be a string");
            }
            validateColumnAlias(entry.getKey(), (String) alias);
        }
    }

    /**
     * Validates that a column alias is safe to emit in a SELECT clause: it must be non-blank (an alias of only
     * Unicode space or ASCII control characters counts as blank) and
     * must not contain a quote character, a line break, or an SQL comment token, any of which
     * would truncate or corrupt the statement when the alias is emitted.
     *
     * @param propOrColumnName the property/column name the alias belongs to (used in the error message)
     * @param alias the column alias to validate
     * @throws IllegalArgumentException if {@code alias} is {@code null}, blank (including Unicode space and ASCII control
     *                                  characters), contains a quote character ({@code "}, {@code `}, or {@code '}), a line break, or an SQL comment
     *                                  token ({@code --}, {@code /*}, {@code *}{@code /}, or {@code #})
     */
    static void validateColumnAlias(final String propOrColumnName, final String alias) {
        validateAlias("Column alias", propOrColumnName, alias, false);
    }

    /**
     * Shared implementation behind {@link #validateColumnAlias(String, String)} and the table-alias check in
     * {@code AbstractQueryBuilder}: one set of character rules, labelled by the kind of alias being validated
     * so the two call sites cannot drift apart.
     *
     * @param aliasKind the label used in the error message, for example {@code "Column alias"} or {@code "Table alias"}
     * @param ownerName the name the alias belongs to (used in the error message)
     * @param alias the alias to validate
     * @param stripPadding whether the caller removes control and space padding before emission
     * @throws IllegalArgumentException if the alias is null, blank, quoted, contains a SQL comment token
     *         or contains a line break that would survive normalization. CR, LF and NEL are always rejected.
     */
    static void validateAlias(final String aliasKind, final String ownerName, final String alias, final boolean stripPadding) {
        // '#' starts a comment in MySQL and a single quote opens a string literal; both would truncate
        // or corrupt the statement when the alias is emitted unquoted (e.g. inline "expr AS alias" or "alias.col").
        // Also reject Unicode-space-only (e.g. U+00A0) and ASCII-control-only aliases alongside blank ones.
        if (QueryUtil.isBlankOrControlOrSpaceOnly(alias) || alias.indexOf('"') >= 0 || alias.indexOf('`') >= 0 || alias.indexOf('\'') >= 0
                || QueryUtil.containsAliasLineBreak(alias, stripPadding) || alias.contains("--") || alias.contains("/*") || alias.contains("*/")
                || alias.indexOf('#') >= 0) {
            throw new IllegalArgumentException(aliasKind + " for '" + ownerName + "' must not be null, blank, quoted, or contain SQL comment tokens: " + alias);
        }
    }

}
