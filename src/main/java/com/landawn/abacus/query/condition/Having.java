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
 * Represents a HAVING clause in SQL queries.
 * The HAVING clause filters grouped or aggregate results based on grouping expressions, aggregate
 * expressions, or both. It is typically used with GROUP BY, but SQL also permits HAVING without
 * GROUP BY, in which case the qualifying input is treated as a single group.
 *
 * <p>Use {@link Where} to filter the input rows before grouping. For instance, a
 * {@code WHERE active = true} clause restricts the rows counted by {@code COUNT(*)}.
 * A subsequent {@code HAVING COUNT(*) > 5} keeps groups with at least six active rows.
 * The database chooses the physical execution order.</p>
 *
 * <p>Common use cases for HAVING:</p>
 * <ul>
 *   <li>Finding groups with counts above/below a threshold</li>
 *   <li>Filtering based on sum, average, min, or max values</li>
 *   <li>Identifying outlier groups in statistical analysis</li>
 *   <li>Enforcing business rules on aggregated data</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Find departments with more than 5 employees
 * Having moreThan5 = new Having(Filters.greaterThan("COUNT(*)", 5));
 * // SQL: HAVING COUNT(*) > 5
 *
 * // Find categories with average price above 100
 * Having avgPriceHigh = new Having(Filters.greaterThan("AVG(price)", 100));
 * // SQL: HAVING AVG(price) > 100
 *
 * // Find customers with total orders over 10000
 * Having bigSpenders = new Having(Filters.greaterThan("SUM(order_total)", 10000));
 * // SQL: HAVING SUM(order_total) > 10000
 *
 * // Complex HAVING with multiple conditions
 * Having complex = new Having(
 *     Filters.and(
 *         Filters.greaterThan("COUNT(*)", 10),
 *         Filters.lessThan("AVG(age)", 40),
 *         Filters.greaterThanOrEqual("SUM(revenue)", 50000)
 *     )
 * );
 * // SQL: HAVING ((COUNT(*) > 10) AND (AVG(age) < 40) AND (SUM(revenue) >= 50000))
 *
 * // Combine GROUP BY and HAVING conditions for a grouped-aggregate query
 * GroupBy groupBy = new GroupBy("department");
 * // SQL: GROUP BY department
 * Having having = new Having(Filters.and(
 *     Filters.greaterThan("COUNT(*)", 5),
 *     Filters.greaterThan("AVG(salary)", 50000)
 * ));
 * // SQL: HAVING ((COUNT(*) > 5) AND (AVG(salary) > 50000))
 * }</pre>
 *
 * @see Clause
 * @see Condition
 * @see GroupBy
 * @see Where
 */
public class Having extends Clause {
    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Having instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Having() {
    }

    /**
     * Creates a new HAVING clause with the specified condition.
     * The condition is applied after grouping/aggregation.
     * This allows filtering based on aggregate function results such as COUNT, SUM,
     * AVG, MIN, and MAX.
     *
     * <p>The condition typically involves aggregate functions and comparison operators.
     * Multiple conditions can be combined using composable operators (AND, OR, NOT)
     * to build complex filtering logic on grouped data.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filter groups where the sum of sales exceeds 10000
     * Having highSales = new Having(Filters.greaterThan("SUM(sales)", 10000));
     * // SQL: HAVING SUM(sales) > 10000
     *
     * // Filter groups with at least 3 members
     * Having minCount = new Having(Filters.greaterThanOrEqual("COUNT(*)", 3));
     * // SQL: HAVING COUNT(*) >= 3
     *
     * // Filter groups with average value in range
     * Having avgRange = new Having(
     *     Filters.and(
     *         Filters.greaterThanOrEqual("AVG(score)", 60),
     *         Filters.lessThanOrEqual("AVG(score)", 90)
     *     )
     * );
     * // SQL: HAVING ((AVG(score) >= 60) AND (AVG(score) <= 90))
     *
     * // Filter groups with maximum value check
     * Having maxCheck = new Having(Filters.lessThan("MAX(temperature)", 100));
     * // SQL: HAVING MAX(temperature) < 100
     *
     * // Multiple aggregate conditions
     * Having multipleAggs = new Having(
     *     Filters.and(
     *         Filters.greaterThan("COUNT(DISTINCT customer_id)", 10),
     *         Filters.greaterThanOrEqual("SUM(amount)", 5000),
     *         Filters.between("AVG(rating)", 3.0, 5.0)
     *     )
     * );
     * // SQL: HAVING ((COUNT(DISTINCT customer_id) > 10) AND (SUM(amount) >= 5000) AND (AVG(rating) BETWEEN 3.0 AND 5.0))
     * }</pre>
     *
     * @param condition the condition to apply in the HAVING clause. Must not be {@code null}.
     * @throws IllegalArgumentException if {@code condition} is {@code null}, or is or contains a condition with a null operator,
     *             a {@link Criteria}, a standalone {@link SubQuery}, another clause, an
     *             {@code ON}/{@code USING} condition, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
     *             operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
     *             a {@link SqlExpression} whose text begins with a recognized clause (such as {@code WHERE}) or with {@code ON}/{@code USING},
     *             or a {@link SqlExpression} with no SQL tokens, an unterminated block comment, a MySQL executable comment hiding a
     *             delimiter, or a MyBatis {@code #{...}} marker whose body holds a quote, comment or escape character (or an escaped
     *             <code>\#{</code>) — none of which can be nested inside a clause.
     *             An empty {@link Junction} is accepted and renders its Boolean identity (for example {@code HAVING 1 = 0})
     */
    public Having(final Condition condition) {
        super(Operator.HAVING, condition);
    }

    /**
     * Trusted package-private constructor used by internal callers ({@link Criteria}) after
     * validating {@code validatedCondition}, avoiding redundant re-validation.
     */
    Having(final Condition validatedCondition, final boolean trusted) {
        super(Operator.HAVING, validatedCondition, trusted);
    }
}
