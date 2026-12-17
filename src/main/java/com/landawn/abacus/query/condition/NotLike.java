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
 * Represents a NOT LIKE condition in SQL queries for pattern exclusion.
 * This condition is used to search for values that do NOT match a specified pattern.
 *
 * <p>The NOT LIKE operator is the opposite of the LIKE operator. It returns {@code true} when
 * the value does not match the specified pattern. This is particularly useful for
 * excluding records based on pattern matching.</p>
 *
 * <p>The NOT LIKE operator supports two standard SQL wildcards:</p>
 * <ul>
 *   <li>{@code %} (percent sign): Matches any sequence of zero or more characters</li>
 *   <li>{@code _} (underscore): Matches any single character</li>
 * </ul>
 *
 * <p>Common use cases:</p>
 * <ul>
 *   <li>Exclude records with specific prefixes or suffixes</li>
 *   <li>Filter out temporary or test data</li>
 *   <li>Remove records matching unwanted patterns</li>
 *   <li>Exclude specific file types or formats</li>
 * </ul>
 *
 * <p>Performance considerations:</p>
 * <ul>
 *   <li>Index use for {@code NOT LIKE} is database- and index-specific; do not assume that a
 *       literal prefix makes the exclusion predicate index-efficient</li>
 *   <li>A leading {@code %} usually prevents a range scan on an ordinary B-tree index</li>
 *   <li>Consider alternative approaches for complex exclusion patterns</li>
 *   <li>Case sensitivity depends on database collation settings</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Exclude names starting with 'John'
 * NotLike condition1 = new NotLike("name", "John%");
 * // SQL: name NOT LIKE 'John%'
 *
 * // Exclude emails from gmail domain
 * NotLike condition2 = new NotLike("email", "%@gmail.com");
 * // SQL: email NOT LIKE '%@gmail.com'
 *
 * // Exclude 3-letter codes
 * NotLike condition3 = new NotLike("code", "___");
 * // SQL: code NOT LIKE '___'
 * }</pre>
 * 
 * @see Binary
 * @see Like
 * @see Condition
 */
public class NotLike extends Binary {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized NotLike instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    NotLike() {
    }

    /**
     * Creates a new NOT LIKE condition for the specified property and pattern.
     * The condition evaluates to true when the property value does not match the given pattern.
     *
     * <p>The pattern can include SQL wildcards ({@code %} and {@code _}) for flexible matching.
     * Case sensitivity depends on the database's collation settings.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Exclude products with 'temp' in the name
     * NotLike notLike = new NotLike("productName", "%temp%");
     * // SQL: productName NOT LIKE '%temp%'
     *
     * // Exclude files with .tmp extension
     * NotLike notLike2 = new NotLike("filename", "%.tmp");
     * // SQL: filename NOT LIKE '%.tmp'
     *
     * // Exclude codes starting with 'TEST'
     * NotLike testExclude = new NotLike("code", "TEST%");
     * // SQL: code NOT LIKE 'TEST%'
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the pattern to match against (typically a {@link String} containing
     *                  {@code %} and/or {@code _} wildcards; may also be an explicit {@link SqlExpression}
     *                  or scalar {@link SubQuery}). Use {@code %} to match any sequence of characters and
     *                  {@code _} to match a single character.
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, or
     *                                  {@code propValue} is {@code null}, an ordinary predicate or query
     *                                  clause, a {@link SqlExpression} with no SQL tokens, that starts with a recognized clause (such as {@code WHERE})
     *                                  or {@code ON}/{@code USING}, or that contains an unterminated block comment, or a quantified {@link All}/{@link Any}/{@link Some} operand;
     *                                  or if a structured subquery has a known, non-wildcard projection with a column count other than one;
     *                                  or if {@code propValue} is a {@link NamedProperty} or a cyclic object array
     */
    public NotLike(final String propName, final Object propValue) {
        super(propName, Operator.NOT_LIKE, propValue);
    }
}
