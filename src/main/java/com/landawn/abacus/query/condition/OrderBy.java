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
import java.util.Map;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SortDirection;

/**
 * Represents an ORDER BY clause in SQL queries, used to specify the sort order of query results.
 *
 * <p>The ORDER BY clause sorts the result set by one or more columns in ascending (ASC)
 * or descending (DESC) order. By default, sorting is in ascending order if not specified.
 * The order of columns in the ORDER BY clause determines the priority of sorting.</p>
 *
 * <p>A direction applies once per supplied key. For example,
 * {@code new OrderBy("region, city", SortDirection.DESC)} produces {@code ORDER BY region, city DESC}.
 * To sort both columns descending, pass {@code List.of("region", "city")} with that direction.
 * The order of rows tied on all keys is unspecified. Include a unique key for deterministic pagination.</p>
 *
 * <p>Key features:</p>
 * <ul>
 *   <li>Single or multiple column sorting</li>
 *   <li>Ascending (ASC) or descending (DESC) order</li>
 *   <li>Mixed sort directions for different columns</li>
 *   <li>Support for expressions and custom conditions</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Simple ordering by single column (default ASC)
 * OrderBy orderBy1 = new OrderBy("lastName");
 * // SQL: ORDER BY lastName
 *
 * // Multiple columns
 * OrderBy orderBy2 = new OrderBy("lastName", "firstName");
 * // SQL: ORDER BY lastName, firstName
 *
 * // With sort direction
 * OrderBy orderBy3 = new OrderBy("salary", SortDirection.DESC);
 * // SQL: ORDER BY salary DESC
 *
 * // Multiple columns with same direction
 * OrderBy orderBy4 = new OrderBy(Arrays.asList("created", "modified"), SortDirection.DESC);
 * // SQL: ORDER BY created DESC, modified DESC
 *
 * // Mixed directions using LinkedHashMap
 * Map<String, SortDirection> orders = new LinkedHashMap<>();
 * orders.put("priority", SortDirection.DESC);
 * orders.put("created", SortDirection.ASC);
 * OrderBy orderBy5 = new OrderBy(orders);
 * // SQL: ORDER BY priority DESC, created ASC
 * }</pre>
 *
 * <p>Standalone rendering rejects a sort key that disappears when a hash comment is stripped.
 * Use a SQL Server dialect builder for temporary-table identifiers such as {@code #temp.id}.</p>
 *
 * @see Clause
 * @see SortDirection
 * @see GroupBy
 * @see Filters#expr(String)
 */
public class OrderBy extends Clause {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized OrderBy instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    OrderBy() {
    }

    /**
     * Creates an ORDER BY clause with a custom condition.
     * This allows for complex ordering expressions beyond simple column names.
     *
     * <p>Use this constructor when you need to order by calculated values,
     * case expressions, or other complex SQL expressions.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Order by CASE expression
     * Condition expr = Filters.expr("CASE WHEN status='urgent' THEN 1 ELSE 2 END");
     * OrderBy orderBy = new OrderBy(expr);
     * // SQL: ORDER BY CASE WHEN status='urgent' THEN 1 ELSE 2 END
     *
     * // Order by calculated field
     * Condition calcExpr = Filters.expr("(price * quantity) DESC");
     * OrderBy totalOrder = new OrderBy(calcExpr);
     * // SQL: ORDER BY (price * quantity) DESC
     * }</pre>
     *
     * @param condition the ordering condition. Must not be {@code null}.
     * @throws IllegalArgumentException if {@code condition} is {@code null}, is a cyclic condition tree, has (or recursively contains) a null operator,
     *             is or contains a {@link Criteria}, a standalone {@link SubQuery}, or another clause, is or contains an
     *             {@code ON}/{@code USING} condition or an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
     *             operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), or is or contains a {@link SqlExpression}
     *             whose text begins with a recognized clause (such as {@code WHERE}) or with {@code ON}/{@code USING}
     *             (except a bare keyword-named sort column such as {@code "where DESC"} or {@code "limit"}), or one with no SQL tokens,
     *             an unterminated block comment, a MySQL executable comment hiding a delimiter, or an ambiguous MyBatis {@code #{...}} marker
     *             (or escaped <code>\#{</code>). A sort expression with an empty top-level item,
     *             such as {@code "priority, , created"}, is also rejected.
     *             An empty {@link Junction} is accepted and renders its Boolean identity (for example {@code ORDER BY 1 = 0})
     * @see Filters#expr(String)
     */
    public OrderBy(final Condition condition) {
        super(Operator.ORDER_BY, condition);
    }

    /**
     * Creates an ORDER BY clause with multiple property names.
     * All properties will be sorted in ascending order by default (no explicit direction keyword is emitted).
     *
     * <p>The order of properties in the parameter list determines the sort priority.
     * The first property has the highest priority, followed by subsequent properties.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Multi-level sort with default ASC direction
     * OrderBy orderBy = new OrderBy("country", "state", "city");
     * // SQL: ORDER BY country, state, city
     *
     * // Hierarchical sorting
     * OrderBy hierarchical = new OrderBy("department", "team", "lastName", "firstName");
     * // SQL: ORDER BY department, team, lastName, firstName
     * }</pre>
     *
     * @param propNames variable number of property names to sort by. Must not be {@code null} or empty and must not contain {@code null}, empty, or blank elements.
     * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or contains {@code null}, empty, blank, or comment-only elements,
     *                                  an element that contains an unterminated block comment, a MySQL executable comment hiding a delimiter, an ambiguous MyBatis
     *                                  {@code #{...}} marker (or escaped <code>\#{</code>), a leading multi-token clause or join connector, or an empty comma-separated item,
     *                                  or repeats a property name after stripping surrounding whitespace and control padding
     */
    public OrderBy(final String... propNames) {
        super(Operator.ORDER_BY, SqlExpression.of(AbstractCondition.createSortSpec(propNames)), true);
    }

    /**
     * Creates an ORDER BY clause with multiple property names supplied as a collection.
     * All properties will be sorted in ascending order by default, matching the behavior
     * of {@link #OrderBy(String...)} (no explicit direction keyword is emitted).
     *
     * <p>The iteration order of the collection determines the sort priority. The first
     * property has the highest priority, followed by subsequent properties. Use an
     * order-preserving collection (such as {@code List} or {@code LinkedHashSet}) to
     * guarantee a predictable ordering.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Multi-level sort with default ASC direction
     * OrderBy orderBy = new OrderBy(Arrays.asList("country", "state", "city"));
     * // SQL: ORDER BY country, state, city
     *
     * // Hierarchical sorting
     * List<String> cols = Arrays.asList("department", "team", "lastName", "firstName");
     * OrderBy hierarchical = new OrderBy(cols);
     * // SQL: ORDER BY department, team, lastName, firstName
     * }</pre>
     *
     * @param propNames the collection of property names to sort by, in iteration order. Must not be {@code null} or empty and must not contain {@code null},
     *                  empty, or blank elements.
     * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, yields no elements when iterated, or contains {@code null}, empty, blank, or comment-only elements,
     *                                  an element that contains an unterminated block comment, a MySQL executable comment hiding a delimiter, an ambiguous MyBatis
     *                                  {@code #{...}} marker (or escaped <code>\#{</code>), a leading multi-token clause or join connector, or an empty comma-separated item,
     *                                  or repeats a property name after stripping surrounding whitespace and control padding
     */
    public OrderBy(final Collection<String> propNames) {
        super(Operator.ORDER_BY, SqlExpression.of(AbstractCondition.createSortSpec(propNames)), true);
    }

    /**
     * Creates an ORDER BY clause with a single property and sort direction.
     * This is the most common use case for ordering query results.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Sort by price descending
     * OrderBy orderBy = new OrderBy("price", SortDirection.DESC);
     * // SQL: ORDER BY price DESC
     *
     * // Sort by date ascending
     * OrderBy dateOrder = new OrderBy("created_date", SortDirection.ASC);
     * // SQL: ORDER BY created_date ASC
     * }</pre>
     *
     * @param propOrColumnName the property or column name to sort by. Must not be {@code null}, empty, or blank.
     * @param direction the sort direction (ASC or DESC). Must not be {@code null}.
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only, contains an unterminated
     *                                  block comment, a MySQL executable comment hiding a delimiter, an ambiguous MyBatis {@code #{...}} marker
     *                                  (or escaped <code>\#{</code>), a leading multi-token clause or join connector, or an empty comma-separated item,
     *                                  or if {@code direction} is {@code null}
     */
    public OrderBy(final String propOrColumnName, final SortDirection direction) {
        super(Operator.ORDER_BY, SqlExpression.of(AbstractCondition.createSortSpec(propOrColumnName, direction)), true);
    }

    /**
     * Creates an ORDER BY clause with multiple properties and a single sort direction.
     * All properties will use the same sort direction.
     *
     * <p>This is useful when you want to sort by multiple columns in the same direction,
     * such as sorting multiple date fields in descending order.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Sort multiple date fields in descending order
     * List<String> dateFields = Arrays.asList("created", "updated", "published");
     * OrderBy orderBy = new OrderBy(dateFields, SortDirection.DESC);
     * // SQL: ORDER BY created DESC, updated DESC, published DESC
     *
     * // Sort name fields in ascending order
     * List<String> nameFields = Arrays.asList("lastName", "firstName", "middleName");
     * OrderBy nameOrder = new OrderBy(nameFields, SortDirection.ASC);
     * // SQL: ORDER BY lastName ASC, firstName ASC, middleName ASC
     * }</pre>
     *
     * @param propNames collection of property names to sort by. Must not be {@code null} or empty and must not contain {@code null}, empty, or blank elements.
     * @param direction the sort direction to apply to all properties. Must not be {@code null}.
     * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, yields no elements when iterated, or contains
     *                                  {@code null}, empty, blank, or comment-only elements, an element that contains an unterminated
     *                                  block comment, a MySQL executable comment hiding a delimiter, an ambiguous MyBatis {@code #{...}} marker
     *                                  (or escaped <code>\#{</code>), a leading multi-token clause or join connector, or an empty comma-separated item,
     *                                  or repeats a property name after stripping surrounding whitespace and control padding,
     *                                  or if {@code direction} is {@code null}
     */
    public OrderBy(final Collection<String> propNames, final SortDirection direction) {
        super(Operator.ORDER_BY, SqlExpression.of(AbstractCondition.createSortSpec(propNames, direction)), true);
    }

    /**
     * Creates an ORDER BY clause with properties having different sort directions.
     * This provides maximum flexibility for complex sorting requirements.
     *
     * <p>The map should maintain insertion order (use LinkedHashMap) to ensure
     * predictable sort priority. Each entry maps a property name to its sort direction.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Requires: import java.util.LinkedHashMap;
     * Map<String, SortDirection> orders = new LinkedHashMap<>();
     * orders.put("isActive", SortDirection.DESC);   // Active records first
     * orders.put("priority", SortDirection.DESC);   // High priority first
     * orders.put("created", SortDirection.ASC);     // Oldest first
     * OrderBy orderBy = new OrderBy(orders);
     * // SQL: ORDER BY isActive DESC, priority DESC, created ASC
     * }</pre>
     *
     * @param orders a map of property names to their respective sort directions; should be a
     *               {@code LinkedHashMap} (or another order-preserving map) so that the sort priority
     *               matches insertion order. Must not be {@code null} or empty; keys must not be {@code null}, empty, or blank and values must not be
     *               {@code null}.
     * @throws IllegalArgumentException if {@code orders} is {@code null}, empty, yields no entries when iterated, contains a {@code null} entry,
     *                                  or contains {@code null}, empty, blank, or comment-only keys, keys that contain an unterminated
     *                                  block comment, a MySQL executable comment hiding a delimiter, an ambiguous MyBatis {@code #{...}} marker
     *                                  (or escaped <code>\#{</code>), a leading multi-token clause or join connector, or an empty comma-separated item,
     *                                  {@code null} values, or two distinct keys that are equal once
     *                                  surrounding whitespace and control padding is ignored (such as {@code "a"} and {@code " a"})
     */
    public OrderBy(final Map<String, SortDirection> orders) {
        super(Operator.ORDER_BY, SqlExpression.of(AbstractCondition.createSortSpec(orders)), true);
    }

    /**
     * Trusted package-private constructor used by {@code of(...)}
     * after validating {@code validatedCondition}, avoiding redundant re-validation.
     */
    OrderBy(final Condition validatedCondition, final boolean trusted) {
        super(Operator.ORDER_BY, validatedCondition, trusted);
    }

    /**
     * Internal factory used by {@link Filters} and {@link Criteria} to construct a 2-column {@code ORDER BY}
     * clause without allocating an intermediate {@link Map} or re-validating formatted sort pairs.
     *
     * @param propName1 the first property name
     * @param direction1 the first sort direction
     * @param propName2 the second property name
     * @param direction2 the second sort direction
     * @return a new {@link OrderBy} for the two distinct property/direction pairs
     * @throws IllegalArgumentException if either property name is invalid, either direction is {@code null}, or both property names are equal
     *                                  once surrounding whitespace and control padding is ignored ({@code "a"} and {@code " a"})
     */
    @Internal
    public static OrderBy of(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2) {
        return new OrderBy(SqlExpression.of(AbstractCondition.createSortSpec(propName1, direction1, propName2, direction2)), true);
    }

    /**
     * Internal factory used by {@link Filters} and {@link Criteria} to construct a 3-column {@code ORDER BY}
     * clause without allocating an intermediate {@link Map} or re-validating formatted sort pairs.
     *
     * @param propName1 the first property name
     * @param direction1 the first sort direction
     * @param propName2 the second property name
     * @param direction2 the second sort direction
     * @param propName3 the third property name
     * @param direction3 the third sort direction
     * @return a new {@link OrderBy} for the three distinct property/direction pairs
     * @throws IllegalArgumentException if any property name is invalid, any direction is {@code null}, or any two property names are equal
     *                                  once surrounding whitespace and control padding is ignored ({@code "a"} and {@code " a"})
     */
    @Internal
    public static OrderBy of(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2,
            final String propName3, final SortDirection direction3) {
        return new OrderBy(SqlExpression.of(AbstractCondition.createSortSpec(propName1, direction1, propName2, direction2, propName3, direction3)), true);
    }
}
