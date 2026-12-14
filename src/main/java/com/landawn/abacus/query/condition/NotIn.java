/*
 * Copyright (C) 2020 HaiYang Li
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
 * Represents a NOT IN condition in SQL queries.
 * This condition checks if a property value is NOT contained in a specified collection of values.
 * It's the logical opposite of the IN operator and is useful for exclusion-based filtering.
 *
 * <p>The NOT IN operator is particularly useful for:</p>
 * <ul>
 *   <li>Excluding records with specific status values</li>
 *   <li>Filtering out test or system data</li>
 *   <li>Implementing blacklist-based filtering</li>
 *   <li>Finding records that don't match any value in a list</li>
 * </ul>
 *
 * <p><b>Important considerations:</b></p>
 * <ul>
 *   <li>Membership values must be non-{@code null}. This avoids SQL's surprising behavior where a
 *       {@code NOT IN} list containing {@code NULL} excludes every otherwise nonmatching row. A null
 *       column still evaluates to unknown; express any desired null-column behavior explicitly</li>
 *   <li>Performance: for large lists, consider using NOT EXISTS or a LEFT JOIN / IS NULL pattern</li>
 *   <li>The values collection is copied during construction to prevent external modifications</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Exclude inactive statuses
 * List<String> inactiveStatuses = Arrays.asList("deleted", "archived", "suspended");
 * NotIn condition = new NotIn("status", inactiveStatuses);
 * // SQL: status NOT IN ('deleted', 'archived', 'suspended')
 *
 * // Exclude specific department IDs
 * Set<Integer> excludedDepts = new LinkedHashSet<>(Arrays.asList(10, 20, 30));
 * NotIn deptCondition = new NotIn("department_id", excludedDepts);
 * // SQL: department_id NOT IN (10, 20, 30)
 *
 * // Exclude test users
 * List<String> testEmails = Arrays.asList("test@example.com", "demo@example.com");
 * NotIn emailCondition = new NotIn("email", testEmails);
 * // SQL: email NOT IN ('test@example.com', 'demo@example.com')
 * }</pre>
 *
 * @see AbstractIn
 * @see In
 * @see NotInSubQuery
 */
public class NotIn extends AbstractIn {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized NotIn instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    NotIn() {
    }

    /**
     * Creates a new NOT IN condition for the specified property and collection of values.
     * The condition matches records where the property value is not equal to any of the
     * provided values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Exclude specific product categories
     * List<String> excludedCategories = Arrays.asList("discontinued", "internal", "test");
     * NotIn notIn = new NotIn("category", excludedCategories);
     * // SQL: category NOT IN ('discontinued', 'internal', 'test')
     *
     * // Exclude test users by ID
     * Set<Integer> testUserIds = new LinkedHashSet<>(Arrays.asList(1, 2, 999));
     * NotIn excludeUsers = new NotIn("user_id", testUserIds);
     * // SQL: user_id NOT IN (1, 2, 999)
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param values the collection of values that the property should NOT match
     *               (must not be {@code null}, empty, or contain {@code null}); the collection is copied internally to prevent external modifications,
     *               and array, {@code Date} and {@code Calendar} elements are snapshotted at construction.
     *               A condition-valued element must be a {@link SqlExpression} containing a SQL token and no unterminated block comment or a scalar {@link SubQuery}
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, if {@code values} is
     *                                  {@code null}, empty, or contains {@code null}, or if any element is a {@link NamedProperty} or a
     *                                  {@link Condition} other than a {@link SqlExpression} containing a SQL token and no unterminated block comment or a scalar
     *                                  {@link SubQuery} (predicates, clauses, {@link Criteria}, JOIN/ON/USING connectors
     *                                  and {@link All}/{@link Any}/{@link Some} quantified operands are all rejected),
     *                                  or if a scalar {@link SubQuery} has a known, non-wildcard projection with a column count other than one,
     *                                  or if an element is a cyclic object array
     */
    public NotIn(final String propName, final Collection<?> values) {
        super(propName, Operator.NOT_IN, values);
    }

    private NotIn(final String propName, final Object primitiveValues) {
        super(propName, Operator.NOT_IN, primitiveValues);
    }

    /**
     * Boxes the elements of a primitive array for the corresponding {@link com.landawn.abacus.query.Filters} overload.
     *
     * @param propName the property or column name
     * @param values a nonempty primitive array, including a {@code byte[]} interpreted as individual bytes
     * @return a new {@link NotIn} condition with the boxed values in encounter order
     * @throws IllegalArgumentException if the name is invalid or {@code values} is not a nonempty primitive array
     */
    @Internal
    public static NotIn ofPrimitiveArray(final String propName, final Object values) {
        return new NotIn(propName, values);
    }

    /**
     * Creates a single-column condition from an existing list of scalar values.
     *
     * @param propName the property or column name
     * @param validatedPlainScalars a nonempty list of scalar values
     * @return a new {@link NotIn} condition holding a defensive snapshot of the values
     * @throws IllegalArgumentException if the property name or value list is invalid
     */
    @Internal
    public static NotIn ofPlainScalars(final String propName, final List<Object> validatedPlainScalars) {
        return new NotIn(propName, validatedPlainScalars);
    }

    /**
     * Creates a new row value constructor NOT IN condition. The condition matches records
     * whose tuple of property values does not match any of the supplied value rows. Each element of
     * {@code valueRows} must resolve to exactly {@code propNames.size()} non-{@code null} values. A row may be supplied as a
     * {@link Collection} or other {@link Iterable}, an object array, a {@link Map} (which must contain
     * every property-name key) or a bean (read by property name).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Exclude specific (first_name, last_name) pairs supplied as lists
     * NotIn nameFilter = new NotIn(Arrays.asList("first_name", "last_name"),
     *         Arrays.asList(Arrays.asList("John", "Doe"), Arrays.asList("Jane", "Roe")));
     * // SQL: (first_name, last_name) NOT IN (('John', 'Doe'), ('Jane', 'Roe'))
     *
     * // Explicit one-column row value form
     * NotIn idFilter = new NotIn(Arrays.asList("id"), Arrays.asList(Arrays.asList(1), Arrays.asList(2)));
     * // SQL: (id) NOT IN ((1), (2))
     * }</pre>
     *
     * <p><b>&#9888;&#65039;</b> The multi-column row value-list form is supported by MySQL, PostgreSQL,
     * Oracle and DB2, but <i>not</i> by SQL Server (rewrite the composite comparison with
     * {@code NOT EXISTS} or a join there).</p>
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
    public NotIn(final Collection<String> propNames, final Collection<?> valueRows) {
        super(propNames, Operator.NOT_IN, valueRows);
    }
}
