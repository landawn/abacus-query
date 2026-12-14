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
import java.util.List;
import java.util.Map;

import com.landawn.abacus.annotation.Internal;

/**
 * Represents an IN condition in SQL queries.
 * This class is used to check if a property value matches any value in a specified collection.
 * It's equivalent to multiple OR conditions but more concise and often more efficient.
 * The IN operator is one of the most commonly used SQL operators for filtering data.
 *
 * <p>The IN condition is particularly useful for:</p>
 * <ul>
 *   <li>Checking membership in a list of values</li>
 *   <li>Filtering by multiple possible values efficiently</li>
 *   <li>Replacing multiple OR conditions with cleaner syntax</li>
 *   <li>Working with results from subqueries (see {@link InSubQuery})</li>
 *   <li>Implementing dynamic filters based on user selections</li>
 * </ul>
 *
 * <p>Membership values must be non-{@code null}. This prevents the surprising three-valued-logic
 * behavior of an SQL list containing {@code NULL}; use an explicit {@link IsNull} predicate when
 * null-column semantics are intended.</p>
 *
 * <p>Performance considerations:</p>
 * <ul>
 *   <li>Most databases optimize IN conditions well for small to medium lists</li>
 *   <li>For very large lists, consider using a temporary table and JOIN</li>
 *   <li>Some databases have limits on the number of values in an IN clause</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Check if status is one of several values
 * In statusCheck = new In("status", Arrays.asList("active", "pending", "approved"));
 * // SQL: status IN ('active', 'pending', 'approved')
 *
 * // Check if user_id is in a list
 * In userFilter = new In("user_id", Arrays.asList(1, 2, 3, 5, 8));
 * // SQL: user_id IN (1, 2, 3, 5, 8)
 *
 * // Filter by categories
 * Set<String> categories = new LinkedHashSet<>(Arrays.asList("electronics", "computers"));
 * In categoryFilter = new In("category", categories);
 * // SQL: category IN ('electronics', 'computers')
 * }</pre>
 *
 * @see AbstractIn
 * @see NotIn
 * @see InSubQuery
 */
public class In extends AbstractIn {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized In instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    In() {
    }

    /**
     * Creates a new IN condition for the specified property and collection of values.
     * The condition matches records where the property value is equal to any of the
     * provided values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filter by multiple categories
     * Set<String> categories = new LinkedHashSet<>(Arrays.asList("electronics", "computers", "phones"));
     * In categoryFilter = new In("category", categories);
     * // SQL: category IN ('electronics', 'computers', 'phones')
     *
     * // Filter by specific IDs
     * List<Long> ids = Arrays.asList(101L, 102L, 103L);
     * In idFilter = new In("product_id", ids);
     * // SQL: product_id IN (101, 102, 103)
     *
     * // Filter by enum values
     * List<String> priorities = Arrays.asList("HIGH", "CRITICAL");
     * In priorityFilter = new In("priority", priorities);
     * // SQL: priority IN ('HIGH', 'CRITICAL')
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param values the collection of values to check against (must not be {@code null}, empty, or contain {@code null});
     *               the collection is copied internally to prevent external modifications, and array,
     *               {@code Date} and {@code Calendar} elements are snapshotted at construction. A
     *               condition-valued element must be a {@link SqlExpression} containing a SQL token and no unterminated block comment or a scalar {@link SubQuery}
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, if {@code values}
     *                                  is {@code null}, empty, or contains {@code null}, or if any element is a {@link NamedProperty} or a
     *                                  {@link Condition} other than a {@link SqlExpression} containing a SQL token and no unterminated block comment or a scalar
     *                                  {@link SubQuery} (predicates, clauses, {@link Criteria}, JOIN/ON/USING connectors
     *                                  and {@link All}/{@link Any}/{@link Some} quantified operands are all rejected),
     *                                  or if a scalar {@link SubQuery} has a known, non-wildcard projection with a column count other than one,
     *                                  or if an element is a cyclic object array
     */
    public In(final String propName, final Collection<?> values) {
        super(propName, Operator.IN, values);
    }

    private In(final String propName, final Object primitiveValues) {
        super(propName, Operator.IN, primitiveValues);
    }

    /**
     * Boxes the elements of a primitive array for the corresponding {@link com.landawn.abacus.query.Filters} overload.
     *
     * @param propName the property or column name
     * @param values a nonempty primitive array, including a {@code byte[]} interpreted as individual bytes
     * @return a new {@link In} condition with the boxed values in encounter order
     * @throws IllegalArgumentException if the name is invalid or {@code values} is not a nonempty primitive array
     */
    @Internal
    public static In ofPrimitiveArray(final String propName, final Object values) {
        return new In(propName, values);
    }

    /**
     * Creates a single-column condition from an existing list of scalar values.
     *
     * @param propName the property or column name
     * @param validatedPlainScalars a nonempty list of scalar values
     * @return a new {@link In} condition holding a defensive snapshot of the values
     * @throws IllegalArgumentException if the property name or value list is invalid
     */
    @Internal
    public static In ofPlainScalars(final String propName, final List<Object> validatedPlainScalars) {
        return new In(propName, validatedPlainScalars);
    }

    /**
     * Creates a new row value constructor IN condition. The condition matches records
     * where the tuple of property values matches any of the supplied value rows. Each element of {@code valueRows}
     * must resolve to exactly {@code propNames.size()} values. A row may be supplied as a {@link Collection}
     * or other {@link Iterable}, an object array, a {@link Map} (which must contain every property-name
     * key) or a bean (read by property name). Every resolved row element must be non-{@code null}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Match (first_name, last_name) pairs supplied as lists
     * In nameFilter = new In(Arrays.asList("first_name", "last_name"),
     *         Arrays.asList(Arrays.asList("John", "Doe"), Arrays.asList("Jane", "Roe")));
     * // SQL: (first_name, last_name) IN (('John', 'Doe'), ('Jane', 'Roe'))
     *
     * // Explicit one-column row value form
     * In idFilter = new In(Arrays.asList("id"), Arrays.asList(Arrays.asList(1), Arrays.asList(2)));
     * // SQL: (id) IN ((1), (2))
     *
     * // A row supplied as a map keyed by property name
     * In fromMaps = new In(Arrays.asList("first_name", "last_name"),
     *         Arrays.asList(N.asMap("first_name", "John", "last_name", "Doe")));
     * // SQL: (first_name, last_name) IN (('John', 'Doe'))
     * }</pre>
     *
     * <p><b>&#9888;&#65039;</b> The multi-column row value-list form is supported by MySQL, PostgreSQL,
     * Oracle and DB2, but <i>not</i> by SQL Server (rewrite the composite comparison with
     * {@code EXISTS} or a join there).</p>
     *
     * @param propNames the property/column names (must not be {@code null} or empty and must not contain {@code null}, empty, or blank names)
     * @param valueRows the collection of value rows (must not be {@code null} or empty); each row must be
     *               non-{@code null} and resolve to exactly {@code propNames.size()} values. A row may be a
     *               {@link Collection}, {@link Iterable}, object array, {@link Map} or bean. Map rows
     *               must contain every requested property key; a condition-valued element must be a
     *               {@link SqlExpression} containing a SQL token and no unterminated block comment or a scalar {@link SubQuery}
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty or contains any {@code null}, empty, blank, comment-only, or unclosed-comment name,
     *                                  if {@code valueRows} is {@code null} or empty, if any row is {@code null} or of an
     *                                  unsupported type, if a positional row's width does not match {@code propNames.size()},
     *                                  if a map row is missing a requested key, if a row element is {@code null},
     *                                  if a bean row does not expose a requested property, or if any row element is a {@link NamedProperty} or a
     *                                  {@link Condition} other than a {@link SqlExpression} containing a SQL token and no unterminated block comment or a scalar
     *                                  {@link SubQuery} (predicates, clauses, {@link Criteria}, JOIN/ON/USING connectors
     *                                  and {@link All}/{@link Any}/{@link Some} quantified operands are all rejected),
     *                                  or if a scalar {@link SubQuery} has a known, non-wildcard projection with a column count other than one,
     *                                  or if a row element is a cyclic object array
     * @throws RuntimeException if inspecting bean-row metadata or invoking a requested property getter fails
     */
    public In(final Collection<String> propNames, final Collection<?> valueRows) {
        super(propNames, Operator.IN, valueRows);
    }
}
