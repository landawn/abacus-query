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
 * Represents a less-than (&lt;) comparison condition in SQL queries.
 * This class is used to create conditions that check if a property value is less than
 * a specified value. The less-than operator is fundamental for implementing exclusive
 * upper bounds, range queries, and various filtering scenarios.
 *
 * <p>Common use cases include:</p>
 * <ul>
 *   <li>Setting exclusive upper bounds on numeric values</li>
 *   <li>Date comparisons (before a certain date)</li>
 *   <li>String comparisons using the database column's collation</li>
 *   <li>Implementing exclusive range queries when combined with GreaterThan</li>
 *   <li>Age restrictions, expiration checks, and limit validations</li>
 * </ul>
 *
 * <p>The operator works with various data types:</p>
 * <ul>
 *   <li>Numbers: Natural numeric comparison</li>
 *   <li>Dates/Times: Chronological comparison</li>
 *   <li>Strings: Order determined by the database collation</li>
 *   <li>Other SQL types for which the selected database defines ordering</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Check if age is less than 18
 * LessThan underAge = new LessThan("age", 18);
 * // SQL: age < 18
 * 
 * // Check if price is less than 99.99
 * LessThan priceLimit = new LessThan("price", 99.99);
 * // SQL: price < 99.99
 * 
 * // Check if date is before a deadline
 * LessThan beforeDeadline = new LessThan("submit_date", "2023-12-31");
 * // SQL: submit_date < '2023-12-31'
 * 
 * // Combine with GreaterThan for exclusive range
 * And priceRange = new And(
 *     new GreaterThan("price", 10.00),
 *     new LessThan("price", 100.00)
 * );
 * // SQL: ((price > 10.0) AND (price < 100.0))
 * }</pre>
 * 
 * @see Binary
 * @see LessThanOrEqual
 * @see GreaterThan
 * @see Condition
 */
public class LessThan extends Binary {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized LessThan instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    LessThan() {
    }

    /**
     * Creates a new LessThan condition.
     * This condition checks if the property value is less than the specified value,
     * providing an exclusive upper bound check. The comparison excludes the boundary value itself.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Check for minors (under 18)
     * LessThan minorCheck = new LessThan("age", 18);
     * // SQL: age < 18
     *
     * // Ensure salary is below threshold
     * LessThan salaryLimit = new LessThan("salary", 50000);
     * // SQL: salary < 50000
     *
     * // Find items expiring before tomorrow
     * LessThan expiringItems = new LessThan("expiry_date", LocalDate.now().plusDays(1));
     * // SQL: expiry_date < '<tomorrow>'  (value depends on current date)
     *
     * // Temperature below freezing
     * LessThan freezing = new LessThan("temperature", 0);
     * // SQL: temperature < 0
     *
     * // Use with subquery - find products priced below average
     * SubQuery avgPrice = Filters.subQuery("SELECT AVG(price) FROM products");
     * LessThan belowAverage = new LessThan("price", avgPrice);
     * // SQL: price < (SELECT AVG(price) FROM products)
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the non-{@code null} literal value, explicit {@link SqlExpression}, scalar
     *                  {@link SubQuery}, or direct {@link All}/{@link Any}/{@link Some} operand to compare against
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment; {@code propValue}
     *                                  is {@code null}, an ordinary predicate or query clause, or a {@link SqlExpression} with no SQL tokens,
     *                                  that starts with a recognized clause (such as {@code WHERE})
     *                                  or {@code ON}/{@code USING}, or that contains an unterminated block comment; or if a structured subquery has a known,
     *                                  non-wildcard projection with a column count other than one; or if {@code propValue}
     *                                  is a {@link NamedProperty} or a cyclic object array
     */
    public LessThan(final String propName, final Object propValue) {
        super(propName, Operator.LESS_THAN, propValue);
    }
}
