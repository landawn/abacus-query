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

import java.util.Collection;

/**
 * Represents a NATURAL JOIN clause in SQL queries.
 * 
 * <p>A NATURAL JOIN automatically joins tables based on all columns with the same names 
 * in both tables. It's a special type of equi-join where the join predicate arises 
 * implicitly by comparing all columns in both tables that have the same column names.
 * Under standard joined-table semantics, the joined table exposes one unqualified join column for
 * each common name; explicit qualified projections remain under the query author's control.</p>
 * 
 * <p>Key characteristics:</p>
 * <ul>
 *   <li>Automatically identifies common column names</li>
 *   <li>Performs equality comparison on all matching columns</li>
 *   <li>Coalesces each same-named pair in the joined table's unqualified output</li>
 *   <li>No explicit join condition needed for matching columns</li>
 *   <li>Does not accept an explicit {@code ON}/{@code USING} or filter condition</li>
 * </ul>
 * 
 * <p>Important considerations:</p>
 * <ul>
 *   <li>Schema changes can silently affect query behavior</li>
 *   <li>Adding columns with common names changes join semantics</li>
 *   <li>Less explicit than other join types</li>
 *   <li>May join on unintended columns if naming conventions overlap</li>
 *   <li>Best used when table relationships are well-defined and stable</li>
 *   <li>Not supported by SQL Server, which has no {@code NATURAL JOIN}; use an explicit {@link On} condition there</li>
 * </ul>
 * 
 * <p>Because the join predicate is implicit, this class exposes no constructor that accepts an
 * {@code ON}, {@code USING}, or filter condition. To apply an additional filter, place it in the
 * enclosing query's {@code WHERE} clause instead.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Simple natural join - automatically joins on common column names
 * NaturalJoin join1 = new NaturalJoin("employees");
 * // SQL: NATURAL JOIN employees
 * // Automatically joins on any columns with identical names
 *
 * // Multiple tables natural join
 * List<String> tables = Arrays.asList("employees", "departments");
 * NaturalJoin multiJoin = new NaturalJoin(tables);
 * // SQL: NATURAL JOIN (employees CROSS JOIN departments)
 * }</pre>
 *
 * @see Join
 * @see InnerJoin
 * @see LeftJoin
 * @see RightJoin
 * @see FullJoin
 * @see CrossJoin
 * @see On
 * @see Using
 */
public class NaturalJoin extends Join {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized NaturalJoin instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    NaturalJoin() {
    }

    /**
     * Creates a NATURAL JOIN clause for the specified table or entity.
     * The join will automatically use all columns with matching names between the tables.
     *
     * <p>This constructor creates a pure natural join without additional conditions.
     * The database engine will identify all columns with identical names in both tables
     * and create an implicit equality condition for each pair.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // If 'orders' and 'customers' both have 'customer_id' column
     * NaturalJoin join = new NaturalJoin("customers");
     * // SQL: NATURAL JOIN customers
     * // Automatically joins on orders.customer_id = customers.customer_id
     * }</pre>
     *
     * @param joinEntity the table or entity to join with. Can include alias (e.g., "orders o").
     * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment, or contains a top-level {@code ON}/{@code USING} connector
     */
    public NaturalJoin(final String joinEntity) {
        super(Operator.NATURAL_JOIN, joinEntity);
    }

    /**
     * Creates a NATURAL JOIN clause with multiple tables/entities.
     * The rendered SQL is {@code NATURAL JOIN (t1 CROSS JOIN t2 ...)}; a single-element collection renders
     * bare, without the parentheses.
     * The parenthesized {@code CROSS JOIN} tree is a standard joined-table operand; note that the natural
     * join then matches on all column names shared between the left side and the combined columns of the
     * listed tables, and a name shared by two listed tables makes the join ambiguous on most databases.
     * Prefer chaining individual {@link NaturalJoin} clauses.
     *
     * <p>Because a NATURAL JOIN derives its join predicate implicitly, no condition is needed; this is
     * a convenience for joining the supplied entities without an explicit condition.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Join customers, orders, and products naturally
     * List<String> tables = Arrays.asList("customers", "orders", "products");
     * NaturalJoin join = new NaturalJoin(tables);
     * // SQL: NATURAL JOIN (customers CROSS JOIN orders CROSS JOIN products)
     * }</pre>
     *
     * @param joinEntities the collection of tables or entities to join with.
     * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, or contains {@code null}, empty, blank, or comment-only elements, an element containing an unterminated block comment, or an element containing a top-level {@code ON}/{@code USING} connector
     */
    public NaturalJoin(final Collection<String> joinEntities) {
        super(Operator.NATURAL_JOIN, joinEntities, null);
    }

}
