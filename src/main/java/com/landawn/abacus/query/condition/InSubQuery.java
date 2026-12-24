/*
 * Copyright (C) 2020 HaiYang Li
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

import java.util.Collection;

/**
 * Tests whether a column or tuple matches a row returned by a subquery.
 * An empty subquery makes {@code IN} false even when the tested value is null.
 * A match makes it true. With no match, it is unknown if any row comparison is
 * unknown and false otherwise. For example, {@code 2 IN (1, NULL)} is unknown.
 *
 * <p>The IN subquery condition is particularly useful when:</p>
 * <ul>
 *   <li>Filtering based on dynamic result sets from other tables</li>
 *   <li>Avoiding joins when only checking existence</li>
 *   <li>Working with correlated or uncorrelated subqueries</li>
 *   <li>Checking multiple column combinations against subquery results</li>
 * </ul>
 *
 * <p>This condition supports two forms:</p>
 * <ul>
 *   <li>Single column: {@code column IN (SELECT ... FROM ...)}</li>
 *   <li>Multiple columns: {@code (column1, column2) IN (SELECT col1, col2 FROM ...)}</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Single column IN subquery - find orders from premium customers
 * SubQuery premiumCustomers = Filters.subQuery("SELECT customer_id FROM customers WHERE status = 'premium'");
 * InSubQuery condition = new InSubQuery("customer_id", premiumCustomers);
 * // SQL: customer_id IN (SELECT customer_id FROM customers WHERE status = 'premium')
 *
 * // Multiple columns IN subquery - find employees in specific department/location combinations
 * SubQuery validAssignments = Filters.subQuery("SELECT dept_id, location_id FROM allowed_assignments");
 * InSubQuery multiColumn = new InSubQuery(Arrays.asList("department_id", "location_id"), validAssignments);
 * // SQL: (department_id, location_id) IN (SELECT dept_id, location_id FROM allowed_assignments)
 * }</pre>
 *
 * @see AbstractInSubQuery
 * @see NotInSubQuery
 * @see In
 * @see Exists
 * @see SubQuery
 */
public class InSubQuery extends AbstractInSubQuery {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized InSubQuery instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    InSubQuery() {
    }

    /**
     * Creates an IN subquery condition for a single property.
     * Use this constructor when checking if a single column value exists in the subquery result.
     * The subquery must return a single column of compatible type.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find all products in active categories
     * SubQuery activeCategories = Filters.subQuery("SELECT category_id FROM categories WHERE active = true");
     * InSubQuery condition = new InSubQuery("category_id", activeCategories);
     * // SQL: category_id IN (SELECT category_id FROM categories WHERE active = true)
     *
     * // Find employees in departments with high budgets
     * SubQuery richDepts = Filters.subQuery("SELECT dept_id FROM departments WHERE budget > 1000000");
     * InSubQuery condition2 = new InSubQuery("department_id", richDepts);
     * // SQL: department_id IN (SELECT dept_id FROM departments WHERE budget > 1000000)
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param subQuery the subquery that returns the values to check against (must not be {@code null});
     *            if it has an explicit structured projection without a wildcard (such as {@code *} or {@code qualifier.*}), it must select
     *            exactly one column; raw SQL and wildcard projections cannot be arity-checked here
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, if {@code subQuery} is {@code null} or reports a {@code null} operator,
     *             or if the subquery has a known, non-wildcard structured projection whose column count is not 1
     */
    public InSubQuery(final String propName, final SubQuery subQuery) {
        super(propName, Operator.IN, subQuery);
    }

    /**
     * Creates an IN subquery condition for one or more properties.
     * Use this constructor for composite key checks or when multiple columns need to match
     * the subquery results. The subquery must return the same number of columns in the same order.
     * A single-element {@code propNames} collection is accepted and is equivalent to
     * {@link #InSubQuery(String, SubQuery)} (rendering {@code prop IN (...)} without outer column parentheses).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find employees assigned to valid department/location combinations
     * List<String> columns = Arrays.asList("dept_id", "loc_id");
     * SubQuery validCombinations = Filters.subQuery(
     *     "SELECT department_id, location_id FROM dept_locations WHERE active = 'Y'"
     * );
     * InSubQuery condition = new InSubQuery(columns, validCombinations);
     * // SQL: (dept_id, loc_id) IN (SELECT department_id, location_id FROM dept_locations WHERE active = 'Y')
     * }</pre>
     *
     * <p><b>&#9888;&#65039;</b> The multi-column {@code (p1, p2) IN (SELECT ...)} form is supported by MySQL, PostgreSQL,
     * Oracle and DB2, but <i>not</i> by SQL Server (rewrite it with {@code EXISTS} and a correlated predicate there).</p>
     *
     * @param propNames the property/column names to check (must not be {@code null} or empty and must not contain {@code null}, empty, or blank elements).
     *            Their order must match the column order in the subquery.
     * @param subQuery the subquery that returns the values to check against (must not be {@code null}).
     *            If it has an explicit structured projection without a wildcard (such as {@code *} or {@code qualifier.*}), it must select
     *            exactly {@code propNames.size()} columns. Raw SQL and wildcard projections cannot be arity-checked here.
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, if any element is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             if {@code subQuery} is {@code null} or reports a {@code null} operator, or if the subquery has a known, non-wildcard structured projection
     *             whose number of selected columns does not match {@code propNames.size()}
     */
    public InSubQuery(final Collection<String> propNames, final SubQuery subQuery) {
        super(propNames, Operator.IN, subQuery);
    }
}
