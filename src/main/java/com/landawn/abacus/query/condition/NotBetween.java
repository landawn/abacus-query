/*
 * Copyright (C) 2021 HaiYang Li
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
 * Represents a NOT BETWEEN condition in SQL queries.
 * With ordered bounds, the NOT BETWEEN operator selects values outside a given range, excluding both endpoints.
 * It's the logical opposite of the {@link Between} operator and is useful for excluding ranges of values.
 *
 * <p>The NOT BETWEEN condition is equivalent to: property &lt; minValue OR property &gt; maxValue.
 * The condition evaluates to true if the property value falls strictly outside the specified range
 * (i.e., less than minValue or greater than maxValue).</p>
 *
 * <p>The bounds are neither reordered nor compared by this class. Reversed non-null bounds make
 * {@code NOT BETWEEN} true for every non-null comparable value, including the two boundary values.</p>
 *
 * <p>Common use cases include:</p>
 * <ul>
 *   <li>Excluding values within a specific range</li>
 *   <li>Finding outliers or extreme values</li>
 *   <li>Filtering out normal operating ranges to find anomalies</li>
 *   <li>Implementing "outside business hours" logic</li>
 * </ul>
 *
 * <p><b>&#9888;&#65039;</b> Important notes:</p>
 * <ul>
 *   <li>When the bounds are ordered ({@code minValue <= maxValue}), BETWEEN is inclusive on both sides,
 *       so NOT BETWEEN excludes rows whose value equals
 *       either {@code minValue} or {@code maxValue}</li>
 *   <li>Works with numbers, strings, dates, and other comparable types</li>
 *   <li>Can use expressions or subqueries as range boundaries</li>
 *   <li>NULL values: if the column value is NULL the predicate is UNKNOWN (treated as false in a
 *       WHERE clause). A NULL boundary does <i>not</i> force UNKNOWN — because NOT BETWEEN is
 *       equivalent to {@code property < minValue OR property > maxValue}, a row can still match on
 *       the other bound (for example, value 5 with {@code minValue = 10} and a {@code maxValue} subquery/expression
 *       that evaluates to NULL matches; Java {@code null} bounds are rejected at construction)</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Exclude normal temperature range
 * NotBetween abnormalTemp = new NotBetween("temperature", 36.0, 37.5);
 * // SQL: temperature NOT BETWEEN 36.0 AND 37.5
 *
 * // Find orders outside business hours (before 9 AM or after 5 PM)
 * NotBetween outsideHours = new NotBetween("order_hour", 9, 17);
 * // SQL: order_hour NOT BETWEEN 9 AND 17
 *
 * // Exclude mid-range salaries
 * NotBetween salaryRange = new NotBetween("salary", 50000, 100000);
 * // SQL: salary NOT BETWEEN 50000 AND 100000
 *
 * // Using with date strings
 * NotBetween dateRange = new NotBetween("order_date", "2024-01-01", "2024-12-31");
 * // SQL: order_date NOT BETWEEN '2024-01-01' AND '2024-12-31'
 * }</pre>
 *
 * @see AbstractBetween
 * @see Between
 * @see Condition
 */
public class NotBetween extends AbstractBetween {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized NotBetween instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    NotBetween() {
    }

    /**
     * Creates a new NOT BETWEEN condition.
     * The condition matches rows where the property value is less than {@code minValue}
     * OR greater than {@code maxValue} — i.e., outside the inclusive {@code [minValue, maxValue]}
     * range. When the bounds are ordered ({@code minValue <= maxValue}), values exactly equal
     * to either boundary do not match. The bounds are not reordered; reversed non-null bounds
     * match every non-null comparable value.
     *
     * <p><b>&#9888;&#65039;</b> If the property value is SQL {@code NULL}, SQL three-valued logic
     * makes the predicate UNKNOWN (treated as false in a WHERE clause). A {@code NULL} bound does
     * <i>not</i> force UNKNOWN — a row can still match on the other bound.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find products with extreme prices (very cheap or very expensive)
     * NotBetween priceRange = new NotBetween("price", 10.0, 1000.0);
     * // SQL: price NOT BETWEEN 10.0 AND 1000.0
     * // Matches: price < 10.0 OR price > 1000.0
     *
     * // Find events outside regular working days (assuming Sunday = 1, Saturday = 7)
     * NotBetween workdays = new NotBetween("day_of_week", 2, 6);   // Monday = 2, Friday = 6
     * // SQL: day_of_week NOT BETWEEN 2 AND 6
     * // Matches: Sunday (1) and Saturday (7)
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param minValue the non-{@code null} lower bound to exclude; a literal value, explicit
     *                 {@link SqlExpression}, or scalar {@link SubQuery}
     * @param maxValue the non-{@code null} upper bound to exclude; a literal value, explicit
     *                 {@link SqlExpression}, or scalar {@link SubQuery}
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment; either bound
     *                                  is {@code null}; or a bound is a {@link NamedProperty}, another predicate, query clause, JOIN,
     *                                  ON/USING connector, or quantified {@link All}/{@link Any}/{@link Some} operand, or a {@link SqlExpression} with no SQL tokens, that starts with a recognized clause (such as {@code WHERE})
     *                                  or {@code ON}/{@code USING}, or that contains an unterminated block comment;
     *                                  or if a structured subquery bound has a known, non-wildcard projection with a column count other than one;
     *                                  or if either bound is a cyclic object array
     */
    public NotBetween(final String propName, final Object minValue, final Object maxValue) {
        super(propName, Operator.NOT_BETWEEN, minValue, maxValue);
    }
}
