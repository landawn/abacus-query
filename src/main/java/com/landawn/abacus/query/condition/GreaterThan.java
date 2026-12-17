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
 * Represents a greater-than (&gt;) comparison condition in SQL queries.
 * This class is used to create conditions that check if a property value is greater than
 * a specified value. The greater-than operator is fundamental for implementing exclusive
 * lower bounds, range queries, and various filtering scenarios.
 *
 * <p>Common use cases include:</p>
 * <ul>
 *   <li>Setting exclusive lower bounds on numeric values</li>
 *   <li>Date comparisons (after a certain date)</li>
 *   <li>String comparisons using the database column's collation</li>
 *   <li>Implementing exclusive range queries when combined with LessThan</li>
 *   <li>Age requirements, threshold checks, and minimum validations</li>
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
 * // Check if age is greater than 18
 * GreaterThan adults = new GreaterThan("age", 18);
 * // SQL: age > 18
 *
 * // Check if price is greater than 99.99
 * GreaterThan premium = new GreaterThan("price", 99.99);
 * // SQL: price > 99.99
 *
 * // Check if date is after a start date
 * GreaterThan afterStart = new GreaterThan("start_date", "2023-01-01");
 * // SQL: start_date > '2023-01-01'
 *
 * // Combine with LessThan for exclusive range
 * And priceRange = new And(
 *     new GreaterThan("price", 10.00),
 *     new LessThan("price", 100.00)
 * );
 * // SQL: ((price > 10.0) AND (price < 100.0))
 * }</pre>
 *
 * @see Binary
 * @see GreaterThanOrEqual
 * @see LessThan
 * @see Condition
 */
public class GreaterThan extends Binary {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized GreaterThan instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    GreaterThan() {
    }

    /**
     * Creates a new GreaterThan condition.
     * The condition evaluates to true when the property value is strictly greater than the specified value.
     * 
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Check if salary is above 50000
     * GreaterThan salaryCondition = new GreaterThan("salary", 50000);
     * 
     * // Check if temperature exceeds threshold
     * GreaterThan tempCondition = new GreaterThan("temperature", 100);
     * 
     * // Check if date is after a specific date
     * GreaterThan dateCondition = new GreaterThan("expiryDate", LocalDate.of(2024, 12, 31));
     * 
     * // Use with subquery - find products priced above average
     * SubQuery avgPrice = Filters.subQuery("SELECT AVG(price) FROM products");
     * GreaterThan aboveAverage = new GreaterThan("price", avgPrice);
     * // SQL: price > (SELECT AVG(price) FROM products)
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
    public GreaterThan(final String propName, final Object propValue) {
        super(propName, Operator.GREATER_THAN, propValue);
    }
}
