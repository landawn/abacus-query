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
 * Represents a BETWEEN condition in SQL queries.
 * The BETWEEN operator selects values within a given range, inclusive of both endpoints.
 *
 * <p>The BETWEEN condition is a convenient way to filter data within a range.
 * It's equivalent to: property &gt;= minValue AND property &lt;= maxValue.
 * The condition evaluates to true if: minValue &lt;= propertyValue &lt;= maxValue.</p>
 *
 * <p>BETWEEN can be used with various data types:</p>
 * <ul>
 *   <li>Numbers: BETWEEN 1 AND 100</li>
 *   <li>Dates: BETWEEN '2023-01-01' AND '2023-12-31'</li>
 *   <li>Strings: BETWEEN 'A' AND 'M' (ordered according to the database collation)</li>
 * </ul>
 *
 * <p>The bounds are neither reordered nor compared by this class. With reversed non-null bounds
 * ({@code minValue > maxValue}), standard (asymmetric) {@code BETWEEN} matches no rows.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Numeric range
 * Between ageRange = new Between("age", 18, 65);
 * // SQL: age BETWEEN 18 AND 65
 *
 * // Date range for 2024
 * Between yearRange = new Between("orderDate",
 *     LocalDate.of(2024, 1, 1),
 *     LocalDate.of(2024, 12, 31));
 * // SQL: orderDate BETWEEN '2024-01-01' AND '2024-12-31'
 *
 * // Price range with subqueries
 * SubQuery minPrice = Filters.subQuery("SELECT MIN(price) FROM products");
 * SubQuery maxPrice = Filters.subQuery("SELECT MAX(price) FROM products");
 * Between priceRange = new Between("price", minPrice, maxPrice);
 * // SQL: price BETWEEN (SELECT MIN(price) FROM products) AND (SELECT MAX(price) FROM products)
 *
 * // String range (database collation order)
 * Between nameRange = new Between("lastName", "A", "M");
 * // SQL: lastName BETWEEN 'A' AND 'M'
 * }</pre>
 *
 * @see AbstractBetween
 * @see NotBetween
 * @see Condition
 */
public class Between extends AbstractBetween {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Between instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Between() {
    }

    /**
     * Creates a new BETWEEN condition.
     * The condition checks if the property value falls within the specified range, inclusive.
     *
     * <p><b>&#9888;&#65039;</b> If the property value, or a subquery/expression bound, evaluates to SQL {@code NULL}, SQL three-valued
     * logic makes the predicate never true (UNKNOWN or false).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Check if age is between 18 and 65 (inclusive)
     * Between ageRange = new Between("age", 18, 65);
     *
     * // Use with subqueries for a dynamic range
     * SubQuery avgMinus10 = Filters.subQuery("SELECT AVG(score) - 10 FROM scores");
     * SubQuery avgPlus10 = Filters.subQuery("SELECT AVG(score) + 10 FROM scores");
     * Between nearAverage = new Between("score", avgMinus10, avgPlus10);
     * // SQL: score BETWEEN (SELECT AVG(score) - 10 FROM scores) AND (SELECT AVG(score) + 10 FROM scores)
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param minValue the non-{@code null} minimum value (inclusive); a literal value, explicit
     *                 {@link SqlExpression}, or scalar {@link SubQuery}
     * @param maxValue the non-{@code null} maximum value (inclusive); a literal value, explicit
     *                 {@link SqlExpression}, or scalar {@link SubQuery}
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment; either bound
     *                                  is {@code null}; or a bound is a {@link NamedProperty}, another predicate, query clause, JOIN,
     *                                  ON/USING connector, or quantified {@link All}/{@link Any}/{@link Some} operand, or a {@link SqlExpression} with no SQL tokens, that starts with a recognized clause (such as {@code WHERE})
     *                                  or {@code ON}/{@code USING}, or that contains an unterminated block comment;
     *                                  or if a structured subquery bound has a known, non-wildcard projection with a column count other than one;
     *                                  or if either bound is a cyclic object array
     */
    public Between(final String propName, final Object minValue, final Object maxValue) {
        super(propName, Operator.BETWEEN, minValue, maxValue);
    }
}
