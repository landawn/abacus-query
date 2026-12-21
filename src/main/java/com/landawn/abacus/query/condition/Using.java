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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;

/**
 * Represents a USING clause in SQL JOIN operations.
 * The USING clause provides a concise way to join tables when they share columns with identical names.
 * It automatically performs an equi-join on the specified columns and, under standard SQL joined-table
 * semantics, exposes a single unqualified join column for each name. Explicit qualified projections remain
 * under the query author's control.
 *
 * <p>This condition has no target dialect. It accepts mixed digit-led identifiers such as MySQL's
 * {@code 1st_col}, but not numeric literals. A query builder checks each rendered name against its
 * dialect, so quote nonportable names when targeting another database.</p>
 * 
 * <p>Key advantages of USING over ON:
 * <ul>
 *   <li>Cleaner, more readable syntax for common column names</li>
 *   <li>Coalesces each pair of same-named join columns in the joined table's unqualified output</li>
 *   <li>Reduces redundancy when joining on identically named columns</li>
 *   <li>Particularly useful for natural key joins and standardized schemas</li>
 * </ul>
 * 
 * <p>Limitations:
 * <ul>
 *   <li>Can only be used when column names are identical in both tables</li>
 *   <li>Cannot specify table qualifiers with column names</li>
 *   <li>Less flexible than ON for complex join conditions</li>
 *   <li>Not supported by SQL Server, whose joins accept only {@code ON}</li>
 * </ul>
 *
 * <p><b>API status:</b> both public {@code Using} constructors (and the corresponding
 * {@code Filters.using(...)} factory methods) are annotated {@code @Beta}. Prefer an {@link On} condition created via
 * {@link Filters#on(java.util.Map)}, which spells out fully qualified column pairs and is more portable.
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Single column join - joining employees and departments on department_id
 * Using using1 = new Using("department_id");
 * InnerJoin join1 = new InnerJoin("departments", using1);
 * // SQL: INNER JOIN departments USING (department_id)
 * // Equivalent to: INNER JOIN departments ON employees.department_id = departments.department_id
 * // The joined table's unqualified output exposes one department_id join column
 *
 * // Multiple column join - composite key join
 * Using using2 = new Using("company_id", "branch_id");
 * LeftJoin join2 = new LeftJoin("branches", using2);
 * // SQL: LEFT JOIN branches USING (company_id, branch_id)
 * // Equivalent to: LEFT JOIN branches ON companies.company_id = branches.company_id
 * //                                   AND companies.branch_id = branches.branch_id
 *
 * // Using collection for dynamic column lists
 * Set<String> commonColumns = new LinkedHashSet<>(Arrays.asList("tenant_id", "workspace_id"));
 * Using using3 = new Using(commonColumns);
 * RightJoin join3 = new RightJoin("workspaces", using3);
 * // SQL: RIGHT JOIN workspaces USING (tenant_id, workspace_id)
 *
 * // Triple column join
 * Using using4 = new Using("org_id", "dept_id", "team_id");
 * InnerJoin join4 = new InnerJoin("assignments", using4);
 * // SQL: INNER JOIN assignments USING (org_id, dept_id, team_id)
 * }</pre>
 * 
 * @see On
 * @see Join
 * @see InnerJoin
 * @see LeftJoin
 * @see RightJoin
 * @see FullJoin
 * @see CrossJoin
 * @see NaturalJoin
 * @see Cell
 */
public class Using extends Cell {

    /**
     * The validated, unqualified column names this USING clause joins on. Stored separately from the
     * wrapped {@link SqlExpression} so the original column list is recoverable via {@link #columnNames()}.
     * May be {@code null} during deserialization or in a rendering snapshot of a custom
     * {@link #condition()} operand. Not part of {@link #equals(Object)}/{@link #hashCode()}, which
     * already account for these columns through the wrapped condition.
     */
    private final List<String> columnNames;

    /** Lazily memoized immutable view returned by {@link #columnNames()} (performance only). */
    private transient ImmutableList<String> cachedColumnNamesView;

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Using instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Using() {
        columnNames = null;
    }

    /**
     * Creates a USING clause with the specified column names.
     * The columns must exist with identical names in both tables being joined.
     * The join will match rows where all specified columns have equal values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Simple join on employee_id
     * Using using = new Using("employee_id");
     * InnerJoin join = new InnerJoin("employees", using);
     * // SQL: INNER JOIN employees USING (employee_id)
     * // In query: SELECT * FROM orders INNER JOIN employees USING (employee_id)
     *
     * // Composite key join with three columns
     * Using multiColumn = new Using("company_id", "department_id", "team_id");
     * LeftJoin leftJoin = new LeftJoin("assignments", multiColumn);
     * // SQL: LEFT JOIN assignments USING (company_id, department_id, team_id)
     * // In query: SELECT * FROM projects LEFT JOIN assignments USING (company_id, department_id, team_id)
     *
     * // Two-column join
     * Using twoCol = new Using("user_id", "account_id");
     * RightJoin rightJoin = new RightJoin("accounts", twoCol);
     * // SQL: RIGHT JOIN accounts USING (user_id, account_id)
     * }</pre>
     *
     * <p>Empty delimited names ({@code ""}, {@code []} or two backticks) are representable for SQLite.
     * Query builders for other targets reject them when rendering the clause.</p>
     *
     * @param columnNames variable number of column names to join on.
     *                    All columns must exist in both tables with identical names. Must not be {@code null} or empty,
     *                    and individual names must not be {@code null}, empty, or blank. Names must be unqualified
     *                    (cannot contain a {@code .}) and must each be a single, optionally quoted, column name (cannot contain
     *                    {@code ,}, {@code (}, or {@code )}; an unquoted name also no inner whitespace or other non-identifier character
     *                    such as {@code -}, and no numeric literal). Surrounding whitespace is allowed and kept: {@link #columnNames()}
     *                    reports it, and {@link #toSql(NamingPolicy)} shows it as a single space; a query builder renders the bare
     *                    name. Quoted names use {@code "..."}, {@code `...`} or
     *                    {@code [...]}; a single-quoted {@code '...'} item is a string literal and is rejected.
     * @throws IllegalArgumentException if {@code columnNames} is {@code null}, empty, contains a {@code null}, empty,
     *                                  or blank entry, a qualified (dotted) column name, unquoted non-whitespace control characters,
     *                                  a name with unmatched quotes or brackets, quotes/brackets that do not delimit the whole name,
     *                                  an unquoted dollar-quote delimiter ({@code $$} or {@code $tag$}),
     *                                  a quoted name with an ambiguous backslash-escaped closing quote or an escaped {@code ]]}
     *                                  followed by a SQL comment token, quote delimiter, or dollar-quote delimiter, a name containing
     *                                  {@code ,}, {@code (}, or {@code )}, an unquoted name containing whitespace or another character
     *                                  that cannot appear in an unquoted identifier (such as {@code ;}, {@code ?}, {@code *}, {@code :} or {@code -}),
     *                                  a numeric literal or an unquoted name containing a positional parameter marker such as {@code $1},
     *                                  a single-quoted ({@code '...'}) name,
     *                                  or an unquoted name containing a SQL comment
     *                                  token ({@code --}, {@code //}, {@code #} outside a {@code ##name} identifier, or {@code /*}),
     *                                  including the start of a closed or nested block comment
     */
    @Beta
    public Using(final String... columnNames) {
        this(prepare(columnNames));
    }

    /**
     * Creates a USING clause with a collection of column names.
     * This constructor is useful when column names are determined dynamically
     * or retrieved from metadata/configuration.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Dynamic column list from metadata (multiple columns)
     * List<String> sharedColumns = Arrays.asList("customer_id", "order_date");
     * Using using = new Using(sharedColumns);
     * InnerJoin join = new InnerJoin("customers", using);
     * // SQL: INNER JOIN customers USING (customer_id, order_date)
     *
     * // Multi-tenant join pattern
     * Set<String> tenantColumns = new LinkedHashSet<>();
     * tenantColumns.add("tenant_id");
     * tenantColumns.add("organization_id");
     * Using tenantUsing = new Using(tenantColumns);
     * LeftJoin leftJoin = new LeftJoin("organizations", tenantUsing);
     * // SQL: LEFT JOIN organizations USING (tenant_id, organization_id)
     *
     * // List-based column specification
     * List<String> joinCols = Arrays.asList("region_id", "country_id", "state_id");
     * Using locationUsing = new Using(joinCols);
     * RightJoin rightJoin = new RightJoin("locations", locationUsing);
     * // SQL: RIGHT JOIN locations USING (region_id, country_id, state_id)
     * }</pre>
     *
     * <p>Empty delimited names are accepted for SQLite. Other query builders reject them when rendering.</p>
     *
     * @param columnNames collection of column names to join on. Must not be {@code null} or empty, and individual
     *                    names must not be {@code null}, empty, or blank. Names must be unqualified
     *                    (cannot contain a {@code .}) and must each be a single, optionally quoted, column name (cannot contain
     *                    {@code ,}, {@code (}, or {@code )}; an unquoted name also no inner whitespace or other non-identifier character
     *                    such as {@code -}, and no numeric literal). Surrounding whitespace is allowed and kept: {@link #columnNames()}
     *                    reports it, and {@link #toSql(NamingPolicy)} shows it as a single space; a query builder renders the bare
     *                    name. Quoted names use {@code "..."}, {@code `...`} or
     *                    {@code [...]}; a single-quoted {@code '...'} item is a string literal and is rejected.
     *                    The collection is read once and snapshotted. Order matters for some databases; use a
     *                    {@code LinkedHashSet} or {@code List} to preserve insertion order.
     * @throws IllegalArgumentException if {@code columnNames} is {@code null}, empty, yields no elements when iterated,
     *                                  contains a {@code null}, empty,
     *                                  or blank entry, a qualified (dotted) column name, unquoted non-whitespace control characters,
     *                                  a name with unmatched quotes or brackets, quotes/brackets that do not delimit the whole name,
     *                                  an unquoted dollar-quote delimiter ({@code $$} or {@code $tag$}),
     *                                  a quoted name with an ambiguous backslash-escaped closing quote or an escaped {@code ]]}
     *                                  followed by a SQL comment token, quote delimiter, or dollar-quote delimiter, a name containing
     *                                  {@code ,}, {@code (}, or {@code )}, an unquoted name containing whitespace or another character
     *                                  that cannot appear in an unquoted identifier (such as {@code ;}, {@code ?}, {@code *}, {@code :} or {@code -}),
     *                                  a numeric literal or an unquoted name containing a positional parameter marker such as {@code $1},
     *                                  a single-quoted ({@code '...'}) name,
     *                                  or an unquoted name containing a SQL comment
     *                                  token ({@code --}, {@code //}, {@code #} outside a {@code ##name} identifier, or {@code /*}),
     *                                  including the start of a closed or nested block comment
     */
    @Beta
    public Using(final Collection<String> columnNames) {
        this(prepare(columnNames));
    }

    private Using(final Prepared prepared) {
        super(Operator.USING, prepared.condition);

        this.columnNames = prepared.columnNames;
    }

    // A subclass can expose an operand unrelated to the columns passed to its constructor.
    // Preserve the checked operand for the renderer's expression path, without reading it again.
    static Using captured(final Condition operand) {
        return new Using(new Prepared(null, operand));
    }

    /**
     * Returns the validated column names this USING clause joins on, in the order they were supplied.
     * The returned list contains the unqualified column names (no table prefixes) that were passed to
     * the constructor, after validation. This is a convenient structured alternative to inspecting the
     * parenthesized column-list expression returned by {@link #condition()} (for example
     * {@code (company_id, branch_id)}; only rendering this {@code Using} itself ({@link #toString()},
     * {@link #toSql(NamingPolicy)}) adds the {@code USING} keyword).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Using using = new Using("company_id", "branch_id");
     * List<String> cols = using.columnNames();
     * // cols = ["company_id", "branch_id"]
     *
     * // Edge: the returned list is immutable
     * cols.add("extra");   // throws UnsupportedOperationException
     *
     * // Edge: an uninitialized instance (created only via the package-private default
     * // constructor, e.g. during Kryo deserialization) returns an empty list
     * }</pre>
     *
     * @return an immutable list of the unqualified column names in supplied order, or an empty immutable
     *         list for an uninitialized instance produced by the package-private default constructor
     */
    public ImmutableList<String> columnNames() {
        if (columnNames == null) {
            return ImmutableList.empty();
        }

        // Memoized like Join.joinEntities(); the underlying list never changes after construction.
        ImmutableList<String> view = cachedColumnNamesView;

        if (view == null) {
            view = ImmutableList.wrap(columnNames);
            cachedColumnNamesView = view;
        }

        return view;
    }

    /**
     * Converts this USING clause to its SQL representation with each validated column name rendered
     * independently according to the specified naming policy. Rendering columns individually prevents
     * dialect-specific syntax in one column (such as a bracket-quoted identifier starting with {@code [:})
     * from swallowing later columns, and avoids expression tokenization on plain and delimited column names.
     *
     * @param namingPolicy the naming policy to apply to unquoted identifiers; if {@code null},
     *                     {@link NamingPolicy#NO_CHANGE} is used
     * @return the SQL representation of this USING clause
     */
    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        if (getClass() != Using.class || columnNames == null || columnNames.isEmpty()) {
            return super.toSql(namingPolicy);
        }

        final NamingPolicy effectiveNamingPolicy = namingPolicy == null ? NamingPolicy.NO_CHANGE : namingPolicy;
        final int size = columnNames.size();

        if (size == 1) {
            return Operator.USING.sqlToken() + " (" + renderUsingColumn(columnNames.get(0), effectiveNamingPolicy) + ")";
        }

        final long estimatedCapacity = Operator.USING.sqlToken().length() + 3L + size * 16L;
        final StringBuilder sb = new StringBuilder(estimatedCapacity > Integer.MAX_VALUE - 8 ? 64 : (int) estimatedCapacity);
        sb.append(Operator.USING.sqlToken()).append(" (");

        for (int i = 0; i < size; i++) {
            final String rendered = renderUsingColumn(columnNames.get(i), effectiveNamingPolicy);

            if (i > 0) {
                // Avoid emitting ",  col" when the next column already kept a leading whitespace separator.
                sb.append(rendered.startsWith(" ") ? "," : ", ");
            }

            sb.append(rendered);
        }

        return sb.append(')').toString();
    }

    private static String renderUsingColumn(final String columnName, final NamingPolicy namingPolicy) {
        final int len = columnName.length();
        if (namingPolicy == NamingPolicy.NO_CHANGE && !isSqlWhitespaceOrUnicodeSpace(columnName.charAt(0))
                && !isSqlWhitespaceOrUnicodeSpace(columnName.charAt(len - 1))) {
            return columnName;
        }

        if (len < 64 && SqlExpression.isSimpleIdentifier(columnName)) {
            if (!SqlExpression.isIdentifierStart(columnName.charAt(0)) || SqlExpression.isSqlKeyword(columnName)) {
                return columnName;
            }

            return QueryUtil.convertIdentifier(columnName, namingPolicy);
        }

        int start = 0;
        int end = len;
        while (start < end && isSqlWhitespaceOrUnicodeSpace(columnName.charAt(start))) {
            start++;
        }
        while (end > start && isSqlWhitespaceOrUnicodeSpace(columnName.charAt(end - 1))) {
            end--;
        }

        final String trimmed = start == 0 && end == len ? columnName : columnName.substring(start, end);
        final String rendered;

        if (namingPolicy == NamingPolicy.NO_CHANGE || isDelimiterStart(trimmed.charAt(0))) {
            // Validated single names under NO_CHANGE and single delimited identifiers (e.g. "[a--b]", "[:a--b]", "\"a/* x */\"")
            // are kept verbatim without SqlExpression allocation/tokenization.
            rendered = trimmed;
        } else if (trimmed.length() < 64 && SqlExpression.isSimpleIdentifier(trimmed)) {
            rendered = !SqlExpression.isIdentifierStart(trimmed.charAt(0)) || SqlExpression.isSqlKeyword(trimmed) ? trimmed
                    : QueryUtil.convertIdentifier(trimmed, namingPolicy);
        } else {
            rendered = SqlExpression.of(trimmed).toSql(namingPolicy);
        }

        if (start == 0 && end == len) {
            return rendered;
        }

        return (start > 0 ? " " : "") + rendered + (end < len ? " " : "");
    }

    private record Prepared(List<String> columnNames, Condition condition) {
    }

    /**
     * Prepares USING columns from an array.
     *
     * @param columnNames the names to copy
     * @return a validated column and expression snapshot
     * @throws IllegalArgumentException if {@code columnNames} is null or empty, a name is null, empty,
     *         blank, qualified, contains a comma or parentheses, has an unmatched quote or bracket,
     *         or contains an unquoted SQL comment token
     */
    private static Prepared prepare(final String... columnNames) {
        N.checkArgNotEmpty(columnNames, cs.columnNames);

        if (columnNames.length == 1) {
            final String single = columnNames[0];
            validateColumnName(single);
            final List<String> copy = Collections.singletonList(single);
            return new Prepared(copy, createUsingConditionFromSnapshot(copy));
        }

        final List<String> copy = new ArrayList<>(columnNames.length);

        for (final String columnName : columnNames) {
            validateColumnName(columnName);
            copy.add(columnName);
        }

        // No re-check of the snapshot: the array's length is fixed, so the first check guarantees
        // at least one (validated) element was copied.
        return new Prepared(copy, createUsingConditionFromSnapshot(copy));
    }

    /**
     * Prepares USING columns from a collection.
     *
     * @param columnNames the names to copy
     * @return a validated column and expression snapshot
     * @throws IllegalArgumentException if {@code columnNames} is null, empty, or yields no elements,
     *         a name is null, empty, blank, qualified, contains a comma or parentheses, has an
     *         unmatched quote or bracket, or contains an unquoted SQL comment token
     */
    private static Prepared prepare(final Collection<String> columnNames) {
        N.checkArgNotEmpty(columnNames, cs.columnNames);

        String single = null;
        List<String> copy = null;

        // Validate and copy in the same pass. Besides avoiding redundant iteration, this keeps the
        // structured accessor and rendered expression consistent for live/custom collections.
        for (final String columnName : columnNames) {
            validateColumnName(columnName);

            if (single == null) {
                single = columnName;
            } else {
                if (copy == null) {
                    copy = new ArrayList<>(Math.max(columnNames.size(), 2));
                    copy.add(single);
                }
                copy.add(columnName);
            }
        }

        // Re-check the snapshot: a live collection can report a non-zero size yet yield no elements
        // while being copied.
        if (copy == null) {
            if (single == null) {
                throw new IllegalArgumentException("'" + cs.columnNames + "' cannot be null or empty");
            }
            copy = Collections.singletonList(single);
        }

        return new Prepared(copy, createUsingConditionFromSnapshot(copy));
    }

    /**
     * Creates a condition expression for the USING clause from an array of column names.
     * This static factory is a retained package-private helper: main code builds the condition
     * through {@code prepare(...)}. It constructs the appropriate condition expression for the
     * USING clause from the provided column names.
     *
     * <p><b>Internal Usage Example:</b></p>
     * <pre>{@code
     * // Internal helper — not part of the public API
     * // Single column - always parenthesized
     * Condition singleCol = Using.createUsingCondition("customer_id");
     * // singleCol.toString() returns "(customer_id)"; a Using wrapper renders it as USING (customer_id)
     *
     * // Multiple columns
     * Condition multiCol = Using.createUsingCondition("customer_id", "order_date");
     * // multiCol.toString() returns "(customer_id, order_date)"; rendered as USING (customer_id, order_date)
     * }</pre>
     *
     * @param columnNames array of column names. Must not be {@code null} or empty, and names must not be blank,
     *                    qualified (cannot contain a {@code .}), or multi-column (cannot contain {@code ,},
     *                    {@code (}, or {@code )}).
     * @return a condition representing the USING clause
     * @throws IllegalArgumentException if {@code columnNames} is {@code null}, empty, contains a {@code null}, empty,
     *                                  or blank entry, a qualified (dotted) column name, unquoted non-whitespace control characters,
     *                                  a name with unmatched quotes or brackets, quotes/brackets that do not delimit the whole name,
     *                                  an unquoted dollar-quote delimiter ({@code $$} or {@code $tag$}),
     *                                  a quoted name with an ambiguous backslash-escaped closing quote or an escaped {@code ]]}
     *                                  followed by a SQL comment token, quote delimiter, or dollar-quote delimiter, a name containing
     *                                  {@code ,}, {@code (}, or {@code )}, an unquoted name containing whitespace or another character
     *                                  that cannot appear in an unquoted identifier (such as {@code ;}, {@code ?}, {@code *}, {@code :} or {@code -}),
     *                                  a numeric literal or an unquoted name containing a positional parameter marker such as {@code $1},
     *                                  a single-quoted ({@code '...'}) name,
     *                                  or an unquoted name containing a SQL comment
     *                                  token ({@code --}, {@code //}, {@code #} outside a {@code ##name} identifier, or {@code /*}),
     *                                  including the start of a closed or nested block comment
     */
    static Condition createUsingCondition(final String... columnNames) {
        return prepare(columnNames).condition;
    }

    /**
     * Creates a condition expression for the USING clause from a collection of column names.
     * This static factory is a retained package-private helper: main code builds the condition
     * through {@code prepare(...)}. It constructs the appropriate condition expression for the
     * USING clause from the provided column collection.
     *
     * <p><b>Internal Usage Example:</b></p>
     * <pre>{@code
     * // Internal helper — not part of the public API
     * // Single column collection - always parenthesized
     * List<String> singleCol = Collections.singletonList("tenant_id");
     * Condition singleCondition = Using.createUsingCondition(singleCol);
     * // singleCondition.toString() returns "(tenant_id)"; a Using wrapper renders it as USING (tenant_id)
     *
     * // Multiple columns collection
     * List<String> multiCols = Arrays.asList("tenant_id", "user_id");
     * Condition multiCondition = Using.createUsingCondition(multiCols);
     * // multiCondition.toString() returns "(tenant_id, user_id)"; rendered as USING (tenant_id, user_id)
     * }</pre>
     *
     * @param columnNames collection of column names. Must not be {@code null} or empty, and names must not be blank,
     *                    qualified (cannot contain a {@code .}), or multi-column (cannot contain {@code ,},
     *                    {@code (}, or {@code )}).
     * @return a condition representing the USING clause
     * @throws IllegalArgumentException if {@code columnNames} is {@code null}, empty, contains a {@code null}, empty,
     *                                  or blank entry, a qualified (dotted) column name, unquoted non-whitespace control characters,
     *                                  a name with unmatched quotes or brackets, quotes/brackets that do not delimit the whole name,
     *                                  an unquoted dollar-quote delimiter ({@code $$} or {@code $tag$}),
     *                                  a quoted name with an ambiguous backslash-escaped closing quote or an escaped {@code ]]}
     *                                  followed by a SQL comment token, quote delimiter, or dollar-quote delimiter, a name containing
     *                                  {@code ,}, {@code (}, or {@code )}, an unquoted name containing whitespace or another character
     *                                  that cannot appear in an unquoted identifier (such as {@code ;}, {@code ?}, {@code *}, {@code :} or {@code -}),
     *                                  a numeric literal or an unquoted name containing a positional parameter marker such as {@code $1},
     *                                  a single-quoted ({@code '...'}) name,
     *                                  or an unquoted name containing a SQL comment
     *                                  token ({@code --}, {@code //}, {@code #} outside a {@code ##name} identifier, or {@code /*}),
     *                                  including the start of a closed or nested block comment
     */
    static Condition createUsingCondition(final Collection<String> columnNames) {
        return prepare(columnNames).condition;
    }

    /**
     * Renders the validated USING columns.
     *
     * @param columnNames the validated non-empty column snapshot
     * @return the parenthesized USING expression
     */
    private static Condition createUsingConditionFromSnapshot(final List<String> columnNames) {
        // Validated names contain no parentheses or commas, so the list is always parenthesized here, even for one column.
        final String columnList = columnNames.size() == 1 ? "(" + columnNames.get(0) + ")" : "(" + String.join(", ", columnNames) + ")";
        return Filters.expr(columnList);
    }

    /**
     * Validates one unqualified USING column.
     *
     * @param columnName the name to validate
     * @throws IllegalArgumentException if {@code columnName} is null, empty, blank, has an unmatched
     *         quote or bracket, contains non-delimiting quotes/brackets or a dollar-quote delimiter,
     *         contains an unquoted SQL comment, or contains a dot, comma or parenthesis, is single-quoted, or is unquoted and
     *         a numeric literal, contains a {@code $<digit>} positional marker, whitespace, a hyphen or another character
     *         that cannot appear in an unquoted identifier
     */
    private static void validateColumnName(final String columnName) {
        if (isBlankOrControlOrSpace(columnName)) {
            throw new IllegalArgumentException("columnName in columnNames must not be null, empty, or blank");
        }

        if (columnName.indexOf('.') >= 0) {
            // Deliberately a plain dot test: this runs before any entity mapping, so it can judge only the
            // caller's own spelling. A quoted identifier that contains a dot ("a.b") is a legal USING column
            // and the query builder accepts it, because that check inspects the rendered name. The message
            // points there rather than loosening a guard that fails safe.
            throw new IllegalArgumentException("USING column names must be unqualified, but was: " + columnName
                    + ". A quoted identifier that contains a dot is refused here too; pass that form to the query builder's using(...), "
                    + "which validates the rendered column name instead");
        }

        // Reject list/grouping punctuation: a name like "a, b" would render as USING (a, b) while
        // columnNames() reports the single element ["a, b"] — pass the columns individually instead.
        if (columnName.indexOf(',') >= 0 || columnName.indexOf('(') >= 0 || columnName.indexOf(')') >= 0) {
            throw new IllegalArgumentException("USING column names must be single column names without ',', '(' or ')'");
        }

        // Check separately before joining. An opening quote, bracket, or dollar-quote in one name could otherwise
        // close in the next or swallow the rest of the USING list (for example "a[b']", "q'[a's", "$$a", "##$$a").
        final String name = stripWhitespacePadding(columnName);
        final boolean hasComment = hasCommentOpener(name);

        if (name.charAt(0) == '\'') {
            // '...' is a string literal in standard SQL, never a column name (only MySQL's ANSI_QUOTES-off mode and
            // the like blur this); the identifier delimiters are "...", `...` and [...].
            throw new IllegalArgumentException("A single-quoted string literal is not a USING column name: " + columnName);
        }

        if (isDelimiterStart(name.charAt(0))) {
            checkDelimitedColumn(columnName, name, hasComment);
            return;
        }

        if (hasComment && !isGlobalIdentifier(name)) {
            throw new IllegalArgumentException("SQL comment token is not allowed in USING column names: " + columnName);
        }

        // Track whether the current unquoted token began with a PostgreSQL/H2 identifier-start character:
        // a '$' inside such an identifier (e.g. "customer$us$id", "col1$us$id", "v$session") continues the identifier
        // rather than opening a dollar-quoted literal, whereas leading "$$a"/"$tag$a", "##$$a", "a $$b", or "$1$tag$a"
        // (where "$1" is a positional parameter, not an identifier) DO open a dollar quote in PostgreSQL/H2.
        boolean inIdentifier = false;
        // Inner whitespace ("a b", "a AS b"), operators, placeholders, wildcards and separators (?, :id, *, ;) would
        // render several tokens inside USING (...) while columnNames() reports one name. Reported after the scan, so
        // the more specific errors above keep their precedence (e.g. the dollar quote of "a $$b").
        boolean singleName = true;
        boolean positionalMarker = false;

        for (int i = 0, len = name.length(); i < len;) {
            final int cp = name.codePointAt(i);
            final int charCount = Character.charCount(cp);
            final char ch = name.charAt(i);

            if (isNonSqlWhitespaceControl(ch)) {
                throw new IllegalArgumentException("Control characters are not allowed outside quoted USING column names: " + columnName);
            } else if (ch == ']') {
                throw new IllegalArgumentException("Unmatched closing bracket in USING column name: " + columnName);
            } else if (isDelimiterStart(ch)) {
                throw new IllegalArgumentException("Quotes or brackets are only allowed when delimiting a USING column name: " + columnName);
            } else if (ch == '$' && !inIdentifier && startsDollarQuote(name, i)) {
                throw new IllegalArgumentException("Dollar-quote delimiter is not allowed in USING column names: " + columnName);
            }

            // "$1" outside an identifier is a PostgreSQL positional parameter, not a name ("col$1" stays valid).
            positionalMarker = positionalMarker || ch == '$' && !inIdentifier && i + 1 < len && name.charAt(i + 1) >= '0' && name.charAt(i + 1) <= '9';
            // A hyphen is an operator ("a-b" is a - b), never part of an unquoted name.
            singleName = singleName && isUnquotedNameCodePoint(cp);
            inIdentifier = inIdentifier ? isIdentifierPartCodePoint(cp) : isIdentifierStartCodePoint(cp);
            i += charCount;
        }

        // Like the single-name rule, reported after the scan so the dollar-quote error of "1$$a" or "$1$tag$a" keeps precedence.
        // MySQL permits digit-led names, so defer the dialect-specific restriction to the builder.
        if (name.charAt(0) >= '0' && name.charAt(0) <= '9' && !QueryUtil.isDigitLedColumnName(name, 0)) {
            throw new IllegalArgumentException("A numeric literal is not a USING column name: " + columnName);
        }

        if (positionalMarker) {
            throw new IllegalArgumentException("Positional parameter marker is not allowed in USING column names: " + columnName);
        }

        if (!singleName) {
            throw new IllegalArgumentException("USING column names must each be a single column name: " + columnName);
        }
    }

    private static boolean isIdentifierStartCodePoint(final int cp) {
        return (cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z') || cp == '_' || (cp >= 0x80 && Character.isJavaIdentifierStart(cp));
    }

    private static boolean isIdentifierPartCodePoint(final int cp) {
        // Use Character.isJavaIdentifierPart (excluding ignorable controls/format characters) for non-ASCII
        // characters so Unicode combining marks (e.g. U+0301 in "cafe\u0301$us$id") keep an unquoted identifier
        // unbroken, matching PostgreSQL/H2 identifier continuation while still rejecting Unicode spaces.
        return (cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z') || (cp >= '0' && cp <= '9') || cp == '_' || cp == '$'
                || (cp >= 0x80 && Character.isJavaIdentifierPart(cp) && !Character.isIdentifierIgnorable(cp));
    }

    // Characters of an unquoted column name: identifier parts, '#' and '@' (as in SQL Server's ##global and @-names),
    // and any other non-space character from U+0080 up, as the query builder's using(...) accepts.
    private static boolean isUnquotedNameCodePoint(final int cp) {
        return isIdentifierPartCodePoint(cp) || cp == '#' || cp == '@' || cp >= 0x80 && !Character.isWhitespace(cp) && !Character.isSpaceChar(cp);
    }

    private static boolean isDelimiterStart(final char ch) {
        return ch == '"' || ch == '\'' || ch == '`' || ch == '[';
    }

    // Matches PostgreSQL/H2 dollar-quote openers ("$$" or "$tag$") at non-identifier boundaries (like "$$a",
    // "$tag$a", "##$$a", or "$1$tag$a"), while valid dollar-containing identifiers like "v$session" or "customer$us$id" stay valid.
    private static boolean startsDollarQuote(final String text, final int pos) {
        final int len = text.length();
        final int next = pos + 1;

        if (next >= len) {
            return false;
        }

        final char first = text.charAt(next);

        if (first == '$') {
            return true;
        }

        if (!isDollarTagStart(first)) {
            return false;
        }

        for (int i = next + 1; i < len; i++) {
            final char ch = text.charAt(i);

            if (ch == '$') {
                return true;
            }

            if (!isDollarTagPart(ch)) {
                return false;
            }
        }

        return false;
    }

    private static boolean isDollarTagStart(final char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || ch == '_' || ch >= 0x80;
    }

    private static boolean isDollarTagPart(final char ch) {
        return isDollarTagStart(ch) || (ch >= '0' && ch <= '9');
    }

    // Validates that a delimiter-starting column name is a single, cleanly closed delimited identifier with no
    // trailing tokens, no ambiguous backslash escapes, and no SQLite-exposed comment tokens after "]]".
    private static void checkDelimitedColumn(final String originalColumnName, final String trimmed, final boolean hasComment) {
        final char open = trimmed.charAt(0);
        final char close = open == '[' ? ']' : open;
        final int len = trimmed.length();
        int lastCommentOpener = -2;
        int lastDelimiter = -2;
        int lastDollarQuote = -2;

        // Keep empty delimited names for SQLite. The enclosing builder checks the rendered list for its target.
        for (int i = 1; i < len; i++) {
            if (trimmed.charAt(i) != close) {
                continue;
            }

            if (close != ']' && trimmed.charAt(i - 1) == '\\') {
                int start = i - 1;
                while (start > 0 && trimmed.charAt(start - 1) == '\\') {
                    start--;
                }
                if (((i - start) & 1) != 0) {
                    throw new IllegalArgumentException("Ambiguous quoted USING column name: " + originalColumnName);
                }
            }

            if (i + 1 < len && trimmed.charAt(i + 1) == close) {
                // SQLite does not escape "]]" inside [...] and would expose any comment opener, quote delimiter,
                // or dollar-quote delimiter after the first ']'.
                if (close == ']') {
                    if (hasComment) {
                        if (lastCommentOpener == -2) {
                            lastCommentOpener = lastCommentOpenerIndex(trimmed);
                        }
                        if (lastCommentOpener >= i + 2) {
                            throw new IllegalArgumentException("Ambiguous quoted USING column name: " + originalColumnName);
                        }
                    }
                    if (lastDelimiter == -2) {
                        lastDelimiter = lastDelimiterIndex(trimmed);
                    }
                    if (lastDelimiter >= i + 2) {
                        throw new IllegalArgumentException("Ambiguous quoted USING column name: " + originalColumnName);
                    }
                    if (lastDollarQuote == -2) {
                        lastDollarQuote = lastDollarQuoteIndex(trimmed);
                    }
                    if (lastDollarQuote >= i + 2) {
                        throw new IllegalArgumentException("Ambiguous quoted USING column name: " + originalColumnName);
                    }
                }
                i++;
            } else if (i == len - 1) {
                return;
            } else if (hasComment && lastCommentOpenerIndex(trimmed) > i) {
                throw new IllegalArgumentException("SQL comment token is not allowed in USING column names: " + originalColumnName);
            } else {
                throw new IllegalArgumentException("Quotes or brackets must delimit the entire USING column name: " + originalColumnName);
            }
        }

        throw new IllegalArgumentException("Unclosed quote or bracket in USING column name: " + originalColumnName);
    }

    private static int lastDelimiterIndex(final String text) {
        for (int j = text.length() - 1; j >= 1; j--) {
            if (isDelimiterStart(text.charAt(j))) {
                return j;
            }
        }
        return -1;
    }

    private static int lastDollarQuoteIndex(final String text) {
        if (text.indexOf('$') < 0) {
            return -1;
        }
        for (int j = text.length() - 2; j >= 1; j--) {
            if (text.charAt(j) == '$' && startsDollarQuote(text, j)) {
                return j;
            }
        }
        return -1;
    }

    // Strip only whitespace characters recognized by SQL or normalized to space by SqlExpression (such as U+00A0),
    // never non-whitespace control characters like NUL, SOH or DEL that would remain raw in the generated SQL.
    private static String stripWhitespacePadding(final String text) {
        int start = 0;
        int end = text.length();
        while (start < end && isSqlWhitespaceOrUnicodeSpace(text.charAt(start))) {
            start++;
        }
        while (end > start && isSqlWhitespaceOrUnicodeSpace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(start, end);
    }

    private static boolean isSqlWhitespaceOrUnicodeSpace(final char ch) {
        return ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\f' || ch > 0x7F && (Character.isWhitespace(ch) || Character.isSpaceChar(ch));
    }

    private static boolean isNonSqlWhitespaceControl(final char ch) {
        return Character.isISOControl(ch) && ch != '\t' && ch != '\n' && ch != '\r' && ch != '\f';
    }

    private static boolean hasCommentOpener(final String text) {
        return text.indexOf("--") >= 0 || text.indexOf("/*") >= 0 || text.indexOf('#') >= 0 || text.indexOf("//") >= 0;
    }

    private static int lastCommentOpenerIndex(final String text) {
        return Math.max(Math.max(text.lastIndexOf("--"), text.lastIndexOf("/*")), Math.max(text.lastIndexOf('#'), text.lastIndexOf("//")));
    }

    private static boolean isGlobalIdentifier(final String name) {
        final int len = name.length();
        if (len <= 2 || name.charAt(0) != '#' || name.charAt(1) != '#') {
            return false;
        }
        for (int i = 2; i < len;) {
            final int cp = name.codePointAt(i);
            if (!Character.isJavaIdentifierPart(cp) || Character.isIdentifierIgnorable(cp)) {
                return false;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    /**
     * Checks a USING column name or column list for unpaired delimiters. A doubled closing delimiter
     * represents one literal character inside a quoted name, including {@code ]]} inside brackets.
     *
     * <p><b>Usage Examples</b></p>
     * <pre>{@code
     * Using.checkBalancedQuotes("[account]]id], tenant");   // valid escaped bracket
     * Using.checkBalancedQuotes("[account");                // throws IllegalArgumentException
     * }</pre>
     *
     * @param columnName the non-null column text
     * @throws IllegalArgumentException if {@code columnName} is {@code null} or a quote or bracket is unmatched
     */
    @Internal
    public static void checkBalancedQuotes(final String columnName) {
        N.checkArgNotNull(columnName, "columnName");

        char close = 0;

        for (int i = 0, len = columnName.length(); i < len; i++) {
            final char ch = columnName.charAt(i);

            if (close != 0) {
                if (ch == close) {
                    if (i + 1 < len && columnName.charAt(i + 1) == close) {
                        i++;
                    } else {
                        close = 0;
                    }
                }
            } else if (ch == '"' || ch == '\'' || ch == '`') {
                close = ch;
            } else if (ch == '[') {
                close = ']';
            } else if (ch == ']') {
                throw new IllegalArgumentException("Unmatched closing bracket in USING column name: " + columnName);
            }
        }

        if (close != 0) {
            throw new IllegalArgumentException("Unclosed quote or bracket in USING column name: " + columnName);
        }
    }
}
