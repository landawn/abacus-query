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
 * Represents a LIKE condition in SQL queries for pattern matching.
 * This class is used to create conditions that perform pattern matching on string values
 * using SQL LIKE syntax with wildcards. The LIKE operator provides flexible string matching
 * capabilities that go beyond simple equality checks, making it essential for search
 * functionality and text filtering.
 *
 * <p>The LIKE operator supports two standard SQL wildcards:</p>
 * <ul>
 *   <li>{@code %} (percent sign): Matches any sequence of zero or more characters</li>
 *   <li>{@code _} (underscore): Matches any single character</li>
 * </ul>
 * 
 * <p>Common use cases include:</p>
 * <ul>
 *   <li>Searching for partial matches in text fields</li>
 *   <li>Finding records that start with, end with, or contain specific patterns</li>
 *   <li>Implementing flexible search functionality</li>
 *   <li>Pattern validation (e.g., email format, phone number patterns)</li>
 *   <li>Autocomplete and type-ahead features</li>
 * </ul>
 * 
 * <p>Performance considerations:</p>
 * <ul>
 *   <li>With ordinary B-tree indexes, a leading {@code %} generally prevents an index range scan;
 *       database-specific text or expression indexes may behave differently</li>
 *   <li>Patterns starting with literal characters are more likely to benefit from an index</li>
 *   <li>Consider full-text search for complex text searching needs</li>
 *   <li>Case sensitivity depends on database collation settings</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Find all names starting with "John"
 * Like startsWithJohn = new Like("name", "John%");
 * // SQL: name LIKE 'John%'
 * // Matches: "John", "Johnson", "Johnny", etc.
 *
 * // Find all products containing "phone" anywhere in the name
 * Like phoneProducts = new Like("product_name", "%phone%");
 * // SQL: product_name LIKE '%phone%'
 * // Matches: "Telephone", "Smartphone", "Headphones", etc. ("iPhone" only under a case-insensitive collation)
 *
 * // Find all 5-letter words starting with 'A' and ending with 'E'
 * Like pattern = new Like("word", "A___E");
 * // SQL: word LIKE 'A___E'
 * // Matches: "APPLE", "ANKLE", "ANGLE", etc.
 * }</pre>
 * 
 * @see Binary
 * @see NotLike
 * @see Condition
 */
public class Like extends Binary {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Like instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Like() {
    }

    /**
     * Creates a new LIKE condition with the specified property name and pattern.
     * The pattern should include SQL wildcards ({@code %} or {@code _}) for pattern matching.
     * If special characters need to be matched literally, they should be escaped
     * according to your database's escape syntax. Case sensitivity depends on the
     * database's collation settings.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Starts with pattern - may permit an index range scan
     * Like startsWith = new Like("title", "The%");
     * // Matches: "The Great Gatsby", "The Lord of the Rings", "The", etc.
     *
     * // Contains pattern - an ordinary B-tree index usually cannot provide a range scan
     * Like contains = new Like("description", "%important%");
     * // Matches: "This is important", "unimportant details", etc.
     *
     * // Specific character positions using underscore
     * Like pattern = new Like("code", "A_B_C");
     * // Matches: "A1B2C", "AXBYC", "A-B-C", etc.
     *
     * // Escape special characters if needed (syntax varies by database)
     * Like escaped = new Like("path", "%\\_%");   // To match literal underscore
     * // SQL: path LIKE '%\_%'
     * // Note: Like never renders an ESCAPE clause. Backslash is the default LIKE escape in
     * // MySQL and PostgreSQL; on databases without a default escape character use an explicit
     * // expression instead, e.g. Filters.expr("path LIKE '%!_%' ESCAPE '!'").
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the pattern to match (typically a {@link String} containing {@code %} and/or
     *                  {@code _} wildcards; may also be an explicit {@link SqlExpression} or scalar
     *                  {@link SubQuery}). Use {@code %} to match any sequence of characters and {@code _}
     *                  to match a single character.
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, or
     *                                  {@code propValue} is {@code null}, an ordinary predicate or query
     *                                  clause, a {@link SqlExpression} with no SQL tokens, that starts with a recognized clause (such as {@code WHERE})
     *                                  or {@code ON}/{@code USING}, or that contains an unterminated block comment, or a quantified {@link All}/{@link Any}/{@link Some} operand;
     *                                  or if a structured subquery has a known, non-wildcard projection with a column count other than one;
     *                                  or if {@code propValue} is a {@link NamedProperty} or a cyclic object array
     */
    public Like(final String propName, final Object propValue) {
        super(propName, Operator.LIKE, propValue);
    }
}
