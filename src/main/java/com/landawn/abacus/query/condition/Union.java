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
 * Represents a UNION clause in SQL queries.
 * This class is used to combine the results of two or more SELECT statements,
 * automatically removing duplicate rows from the result set.
 *
 * <p>The UNION operator is a set operation that merges results from multiple queries into a single
 * result set. Unlike UNION ALL, it performs duplicate elimination, which can impact performance
 * but ensures that each row in the result set is unique.</p>
 *
 * <p>Key characteristics of UNION:</p>
 * <ul>
 *   <li>Automatically removes duplicate rows from the combined result set</li>
 *   <li>All SELECT statements must have the same number of columns</li>
 *   <li>Corresponding columns must have compatible data types</li>
 *   <li>Column names from the first SELECT are used in the result</li>
 *   <li>Usually costs more than UNION ALL because duplicate elimination requires additional work</li>
 *   <li>Result order is not guaranteed unless ORDER BY is specified</li>
 *   <li>For row comparison purposes, two {@code NULL} values in the same column position are
 *       treated as equal (SQL set-operation semantics, unlike regular {@code =} comparisons)</li>
 * </ul>
 *
 * <p>When to use UNION vs UNION ALL:</p>
 * <ul>
 *   <li>Use UNION when you need to eliminate duplicates from combined results</li>
 *   <li>Use UNION when merging data from overlapping sources</li>
 *   <li>Use UNION ALL when duplicates are acceptable or impossible; it skips the duplicate-elimination step</li>
 *   <li>Use UNION ALL when combining data from distinct, non-overlapping sources</li>
 * </ul>
 *
 * <p>Common use cases for UNION:</p>
 * <ul>
 *   <li>Combining similar data from different tables (e.g., active and archived records)</li>
 *   <li>Merging results from different conditions that might overlap</li>
 *   <li>Creating unified views of partitioned data</li>
 *   <li>Consolidating data from multiple sources where uniqueness matters</li>
 * </ul>
 *
 * <p>Performance considerations:</p>
 * <ul>
 *   <li>UNION performs an implicit DISTINCT operation, commonly implemented with sorting or hashing</li>
 *   <li>For large result sets, that duplicate-elimination step is work UNION ALL does not do</li>
 *   <li>If you know there are no duplicates, use UNION ALL to skip the duplicate-elimination step</li>
 *   <li>Consider adding indexes on columns used in UNION queries</li>
 * </ul>
 *
 * <p>Database support:</p>
 * <ul>
 *   <li>All major databases support UNION: MySQL, PostgreSQL, Oracle, SQL Server, SQLite, DB2</li>
 *   <li>UNION is part of the SQL standard and widely portable</li>
 *   <li>Performance characteristics may vary by database implementation</li>
 * </ul>
 *
 * <p>Relationship to other set operations:</p>
 * <ul>
 *   <li>UNION combines rows from both queries, removing duplicates</li>
 *   <li>UNION ALL combines rows from both queries, keeping duplicates</li>
 *   <li>INTERSECT returns only rows that appear in both queries</li>
 *   <li>EXCEPT/MINUS returns rows from first query that don't appear in second query</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Combine customers from different cities, removing duplicates
 * SubQuery laCustomers = Filters.subQuery("SELECT id, name FROM customers WHERE city='LA'");
 * Union union = new Union(laCustomers);
 * // When added to a query that already has "SELECT id, name FROM customers WHERE city='NY'":
 * // SQL: SELECT id, name FROM customers WHERE city='NY'
 * //             UNION
 * //             SELECT id, name FROM customers WHERE city='LA'
 * // An identical (id, name) row from both result sets appears only once
 *
 * // Combine active and inactive users, ensuring no duplicates
 * SubQuery inactiveUsers = Filters.subQuery("SELECT user_id, email FROM inactive_users");
 * Union allUsers = new Union(inactiveUsers);
 * // Combined with an active-users query, an identical (user_id, email) row is returned once
 *
 * // Merge current and historical data
 * SubQuery pastOrders = Filters.subQuery("SELECT order_id, customer_id FROM orders WHERE year = 2023");
 * Union allOrders = new Union(pastOrders);
 * // When combined with current orders, only completely identical (order_id, customer_id) rows are deduplicated
 * }</pre>
 *
 * @see UnionAll
 * @see Intersect
 * @see Except
 * @see Minus
 * @see SubQuery
 * @see Clause
 */
public class Union extends Clause {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Union instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Union() {
    }

    /**
     * Creates a new UNION clause with the specified subquery.
     * The UNION operation will combine results from the main query and this subquery,
     * automatically removing duplicate rows. Both queries must have the same number of
     * columns with compatible data types.
     *
     * <p>The UNION operator is useful when you need to merge data from different sources
     * or conditions while ensuring result uniqueness. It performs duplicate elimination
     * which may impact performance for large result sets.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Combine customers from different regions
     * SubQuery eastCustomers = Filters.subQuery("SELECT customer_id, name FROM customers WHERE region = 'East'");
     * Union union = new Union(eastCustomers);
     * // When added to a query that has West region:
     * // SELECT customer_id, name FROM customers WHERE region = 'West'
     * // UNION
     * // SELECT customer_id, name FROM customers WHERE region = 'East'
     * // Duplicates are automatically removed
     *
     * // Merge active and inactive users
     * SubQuery inactiveUsers = Filters.subQuery("SELECT user_id, email FROM inactive_users");
     * Union allUsers = new Union(inactiveUsers);
     * // When combined with active users query, returns complete list without duplicates
     *
     * // Combine current and historical orders
     * SubQuery historicalOrders = Filters.subQuery("SELECT order_id, total FROM archived_orders");
     * Union allOrders = new Union(historicalOrders);
     * // When combined with current orders, removes duplicate (order_id, total) rows; rows with
     * // the same order_id but a different total remain distinct
     * }</pre>
     *
     * @param subQuery the subquery to perform the UNION operation with (must not be {@code null}). The subquery must
     *            have the same number of columns with compatible types as the main query. It is not checked here to be a
     *            {@code SELECT} query (raw subquery text is kept verbatim); the query builders reject a non-{@code SELECT}
     *            operand when this clause, or a {@link Criteria} carrying it, is appended.
     * @throws IllegalArgumentException if {@code subQuery} is {@code null} or reports a {@code null} operator
     * @see UnionAll
     * @see Intersect
     * @see Except
     * @see Minus
     */
    public Union(final SubQuery subQuery) {
        super(Operator.UNION, checkSubQuery(subQuery), true);
    }

    /**
     * Returns the subquery used by this UNION clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Retrieve the wrapped subquery
     * SubQuery subQuery = Filters.subQuery("SELECT id, name FROM customers WHERE region = 'East'");
     * Union union = new Union(subQuery);
     * SubQuery retrieved = union.subQuery();
     * // returns the subquery passed to the constructor
     *
     * // The wrapped subquery is also what condition() returns
     * boolean sameAsCondition = union.subQuery() == union.condition();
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
