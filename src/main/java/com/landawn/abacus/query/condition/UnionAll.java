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
 * Represents a UNION ALL clause in SQL queries.
 * 
 * <p>The UNION ALL operator is used to combine the result sets of two or more SELECT statements.
 * Unlike UNION, UNION ALL includes all rows from all queries, including duplicates.
 * Avoiding duplicate elimination generally makes UNION ALL cheaper than UNION.</p>
 * 
 * <p>Key characteristics:</p>
 * <ul>
 *   <li>Preserves all rows from all queries, including duplicates</li>
 *   <li>No duplicate-elimination work; actual performance remains plan- and database-dependent</li>
 *   <li>Does not impose an ordering on the combined result (use ORDER BY if a specific order is needed)</li>
 *   <li>All SELECT statements must have the same number of columns with compatible data types</li>
 *   <li>Column names from the first query are used in the result</li>
 * </ul>
 * 
 * <p>When to use UNION ALL vs UNION:</p>
 * <ul>
 *   <li>Use UNION ALL when you want all results or know there are no duplicates</li>
 *   <li>Use UNION ALL when duplicates don't matter; it skips the duplicate-elimination step</li>
 *   <li>Use UNION ALL when combining data from different sources that won't overlap</li>
 *   <li>Use UNION when you need distinct results</li>
 * </ul>
 *
 * <p>Performance considerations:</p>
 * <ul>
 *   <li>UNION ALL skips the duplicate-elimination step required by UNION</li>
 *   <li>The set operation itself needs no deduplication sort/hash, although surrounding query
 *       operations may still sort, hash, or materialize rows</li>
 *   <li>Preserves all rows (including duplicates) without ordering guarantees</li>
 *   <li>Use UNION ALL whenever duplicates are acceptable or known to be impossible</li>
 *   <li>Consider UNION ALL when combining partitioned or non-overlapping data</li>
 * </ul>
 *
 * <p>Database support:</p>
 * <ul>
 *   <li>All major databases support UNION ALL: MySQL, PostgreSQL, Oracle, SQL Server, SQLite, DB2</li>
 *   <li>UNION ALL is part of the SQL standard and widely portable</li>
 *   <li>Execution costs and optimizer choices vary by database, query shape, and downstream operations</li>
 * </ul>
 *
 * <p>Relationship to other set operations:</p>
 * <ul>
 *   <li>UNION ALL combines rows from both queries, keeping duplicates</li>
 *   <li>UNION combines rows from both queries, removing duplicates</li>
 *   <li>INTERSECT returns only rows that appear in both queries</li>
 *   <li>EXCEPT/MINUS returns rows from first query that don't appear in second query</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Get all transactions from both tables, including duplicates
 * SubQuery archivedTransactions = Filters.subQuery("SELECT * FROM archived_transactions WHERE year = 2024");
 * UnionAll unionAll = new UnionAll(archivedTransactions);
 * // When combined with current transactions query:
 * // SQL: SELECT * FROM transactions WHERE year = 2024
 * //             UNION ALL
 * //             SELECT * FROM archived_transactions WHERE year = 2024
 *
 * // Combine active and inactive records
 * SubQuery inactiveUsers = Filters.subQuery("SELECT id, name, 'inactive' as status FROM inactive_users");
 * UnionAll allUsers = new UnionAll(inactiveUsers);
 * // When combined with active users query, keeps all records including any duplicates
 * }</pre>
 * 
 * @see Union
 * @see Intersect
 * @see Except
 * @see Minus
 * @see SubQuery
 * @see Clause
 */
public class UnionAll extends Clause {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized UnionAll instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    UnionAll() {
    }

    /**
     * Creates a new UNION ALL clause with the specified subquery.
     * The UNION ALL operation will combine results from the main query and this subquery,
     * keeping all rows including duplicates. It skips UNION's duplicate-elimination step.
     *
     * <p>The subquery must return the same number of columns as the main query,
     * and the data types must be compatible. The column names from the first query
     * in the UNION ALL operation will be used for the final result set.</p>
     *
     * <p>Use UNION ALL when you know there are no duplicates in the combined result,
     * or when you want to preserve all rows regardless of duplication. It is commonly cheaper than
     * UNION for large result sets, but actual performance depends on the database and query plan.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Combine orders from multiple regions
     * SubQuery eastOrders = Filters.subQuery("SELECT order_id, amount FROM orders WHERE region = 'EAST'");
     * UnionAll allOrders = new UnionAll(eastOrders);
     * // When combined with West region query:
     * // SELECT order_id, amount FROM orders WHERE region = 'WEST'
     * // UNION ALL
     * // SELECT order_id, amount FROM orders WHERE region = 'EAST'
     * // Keeps all orders, including any duplicates
     *
     * // Merge current and archived transactions
     * SubQuery archivedTxns = Filters.subQuery("SELECT txn_id, date, amount FROM archived_transactions");
     * UnionAll allTxns = new UnionAll(archivedTxns);
     * // Combines with current transactions, preserving all records
     *
     * // Combine data from partitioned tables
     * SubQuery q2Data = Filters.subQuery("SELECT * FROM sales_q2");
     * UnionAll allSales = new UnionAll(q2Data);
     * // When combined with a "SELECT * FROM sales_q1" query, efficiently combines quarterly data without duplicate check
     * }</pre>
     *
     * @param subQuery the subquery to perform the UNION ALL operation with (must not be {@code null}). The subquery
     *            must have the same number of columns with compatible types as the main query. It is not checked here to be a
     *            {@code SELECT} query (raw subquery text is kept verbatim); the query builders reject a non-{@code SELECT}
     *            operand when this clause, or a {@link Criteria} carrying it, is appended.
     * @throws IllegalArgumentException if {@code subQuery} is {@code null} or reports a {@code null} operator
     * @see Union
     * @see Intersect
     * @see Except
     * @see Minus
     */
    public UnionAll(final SubQuery subQuery) {
        super(Operator.UNION_ALL, checkSubQuery(subQuery), true);
    }

    /**
     * Returns the subquery used by this UNION ALL clause.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Retrieve the wrapped subquery
     * SubQuery subQuery = Filters.subQuery("SELECT order_id, amount FROM orders WHERE region = 'EAST'");
     * UnionAll unionAll = new UnionAll(subQuery);
     * SubQuery retrieved = unionAll.subQuery();
     * // returns the subquery passed to the constructor
     *
     * // The wrapped subquery is also what condition() returns
     * boolean sameAsCondition = unionAll.subQuery() == unionAll.condition();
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
