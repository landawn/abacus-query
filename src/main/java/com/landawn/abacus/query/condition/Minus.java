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

/**
 * Represents a MINUS clause in SQL queries (also known as EXCEPT in some databases).
 * This class implements the set difference operation, returning rows from the first query
 * that are not present in the second query (subquery).
 * This type always renders the {@code MINUS} keyword; it does not translate the operation by
 * dialect. Use {@link Except} when the target database requires {@code EXCEPT}.
 *
 * <p>Key characteristics of MINUS/EXCEPT:</p>
 * <ul>
 *   <li>Removes duplicate rows automatically (returns DISTINCT results)</li>
 *   <li>Both queries must have the same number of columns</li>
 *   <li>Corresponding columns must have compatible data types</li>
 *   <li>Column names don't need to match, but column position/order matters</li>
 *   <li>For row comparison purposes, two {@code NULL} values in the same column position are
 *       treated as equal (SQL set-operation semantics, unlike regular {@code =} comparisons)</li>
 * </ul>
 *
 * <p>Common use cases:</p>
 * <ul>
 *   <li>Finding records that exist in one table but not another</li>
 *   <li>Identifying missing data or gaps</li>
 *   <li>Data validation and comparison between datasets</li>
 *   <li>Finding customers without orders, products never sold, etc.</li>
 * </ul>
 *
 * <p>When to use MINUS vs other approaches:</p>
 * <ul>
 *   <li>Use MINUS for clean, declarative set difference operations</li>
 *   <li>Use MINUS when comparing entire row structures (multiple columns)</li>
 *   <li>Consider NOT EXISTS for better performance in some cases</li>
 *   <li>Consider LEFT JOIN with NULL check for single-table differences</li>
 *   <li>Use NOT IN for simple single-column exclusions (but beware of NULL values)</li>
 * </ul>
 *
 * <p>Performance considerations:</p>
 * <ul>
 *   <li>Set difference includes duplicate elimination, commonly implemented with sorting or hashing</li>
 *   <li>Performance depends on result set sizes and database optimization</li>
 *   <li>Indexes on columns used in both queries can significantly improve performance</li>
 *   <li>For large datasets, NOT EXISTS may outperform MINUS in some databases</li>
 *   <li>Consider the cardinality of both result sets when choosing an approach</li>
 * </ul>
 *
 * <p>Database support:</p>
 * <ul>
 *   <li>Oracle accepts the MINUS keyword emitted by this class (Oracle 21c+ also accepts EXCEPT)</li>
 *   <li>PostgreSQL, SQL Server, SQLite, DB2 and MySQL 8.0.31+ spell set difference EXCEPT; use {@link Except} there</li>
 *   <li>MySQL before 8.0.31 supports neither; rewrite with {@code NOT EXISTS} or an outer join with a NULL check</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Find customers who have never placed an order
 * SubQuery customersWithOrders = Filters.subQuery("SELECT DISTINCT customer_id FROM orders");
 * Minus customersWithoutOrders = new Minus(customersWithOrders);
 * // When combined with all customers query:
 * // SELECT customer_id FROM customers
 * // MINUS
 * // SELECT DISTINCT customer_id FROM orders
 *
 * // Find products not sold in the last month
 * SubQuery soldProducts = Filters.subQuery(
 *     "SELECT DISTINCT product_id FROM order_items WHERE order_date > CURRENT_DATE - INTERVAL '1' MONTH"
 * );
 * Minus unsoldProducts = new Minus(soldProducts);
 * // When combined with all products query, returns products not in sales
 *
 * // Find employees not assigned to any project
 * SubQuery assignedEmployees = Filters.subQuery("SELECT DISTINCT employee_id FROM project_assignments");
 * Minus unassignedEmployees = new Minus(assignedEmployees);
 * // When combined with all employees query, returns unassigned employees
 * }</pre>
 *
 * <p>Relationship to other set operations:</p>
 * <ul>
 *   <li>MINUS and EXCEPT are functionally equivalent (MINUS is the traditional Oracle spelling; EXCEPT is the
 *       SQL-standard spelling, which Oracle 21c+ also accepts)</li>
 *   <li>UNION combines rows from both queries, removing duplicates</li>
 *   <li>UNION ALL combines rows from both queries, keeping duplicates</li>
 *   <li>INTERSECT returns only rows that appear in both queries</li>
 *   <li>MINUS/EXCEPT returns rows from first query that don't appear in second query</li>
 * </ul>
 *
 * @see Except
 * @see Union
 * @see UnionAll
 * @see Intersect
 * @see SubQuery
 * @see Clause
 */
public class Minus extends Clause {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Minus instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Minus() {
    }

    /**
     * Creates a new MINUS clause with the specified subquery.
     * The MINUS operation returns rows from the main query that are not present in this subquery,
     * performing a set difference operation (A - B). The result automatically excludes duplicates.
     *
     * <p>The MINUS operator performs a set difference operation, equivalent to A - B in set theory.
     * Only rows that appear in the first query but not in the second query will be returned.
     * Both queries must have compatible column structures (same number of columns with compatible types).
     * MINUS is functionally equivalent to EXCEPT and is primarily used in Oracle databases.</p>
     *
     * <p>MINUS is useful for identifying gaps, finding missing data, or determining records
     * that exist in one dataset but not another. Common use cases include finding customers
     * without orders, products never sold, or employees not assigned to projects.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find products that are in inventory but have never been sold
     * SubQuery soldProducts = Filters.subQuery("SELECT product_id FROM sales");
     * Minus unsoldProducts = new Minus(soldProducts);
     * // When used with a query selecting from inventory:
     * // SELECT product_id FROM inventory
     * // MINUS
     * // SELECT product_id FROM sales
     * // Returns product_id values in inventory but not in sales
     *
     * // Find active employees not assigned to any project
     * SubQuery assignedEmployees = Filters.subQuery("SELECT employee_id FROM project_assignments");
     * Minus unassigned = new Minus(assignedEmployees);
     * // SELECT employee_id FROM employees WHERE status = 'ACTIVE'
     * // MINUS
     * // SELECT employee_id FROM project_assignments
     * // Returns active employees with no project assignments
     *
     * // Find customers who have never placed an order
     * SubQuery customersWithOrders = Filters.subQuery("SELECT DISTINCT customer_id FROM orders");
     * Minus customersWithoutOrders = new Minus(customersWithOrders);
     * // SELECT customer_id FROM customers
     * // MINUS
     * // SELECT DISTINCT customer_id FROM orders
     * // Returns customers who have never ordered
     *
     * // Find skills not required for a position
     * SubQuery requiredSkills = Filters.subQuery("SELECT skill_id FROM position_requirements WHERE position_id = 5");
     * Minus optionalSkills = new Minus(requiredSkills);
     * // SELECT skill_id FROM all_skills
     * // MINUS
     * // SELECT skill_id FROM position_requirements WHERE position_id = 5
     * }</pre>
     *
     * @param subQuery the subquery to perform the MINUS operation with (must not be {@code null}). The subquery must
     *            have the same number of columns with compatible types as the main query. It is not checked here to be a
     *            {@code SELECT} query (raw subquery text is kept verbatim); the query builders reject a non-{@code SELECT}
     *            operand when this clause, or a {@link Criteria} carrying it, is appended.
     * @throws IllegalArgumentException if {@code subQuery} is {@code null} or reports a {@code null} operator
     * @see Except
     * @see Union
     * @see UnionAll
     * @see Intersect
     */
    public Minus(final SubQuery subQuery) {
        super(Operator.MINUS, checkSubQuery(subQuery), true);
    }

    /**
     * Returns the subquery used by this MINUS clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Retrieve the wrapped subquery
     * SubQuery subQuery = Filters.subQuery("SELECT product_id FROM sales");
     * Minus minus = new Minus(subQuery);
     * SubQuery retrieved = minus.subQuery();
     * // returns the subquery passed to the constructor
     *
     * // The wrapped subquery is also what condition() returns
     * boolean sameAsCondition = minus.subQuery() == minus.condition();
     * // returns true
     * }</pre>
     *
     * @return the {@link SubQuery} supplied at construction time, or {@code null} for an uninitialized
     *         serialization-framework instance
     * @throws IllegalArgumentException if an overridden {@link #condition()} returns a non-subquery operand
     */
    public SubQuery subQuery() {
        return asSubQuery(condition(), operator);
    }
}
