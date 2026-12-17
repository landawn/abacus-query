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
 * Represents a condition that checks if a property value is NULL.
 * This class extends {@link Is} to provide a specialized condition for NULL checks,
 * which is one of the most fundamental conditions in SQL queries. NULL checking
 * is essential for proper data handling as NULL represents the absence of a value,
 * distinct from empty string, zero, or false.
 *
 * <p>In SQL, NULL has special properties:</p>
 * <ul>
 *   <li>NULL is not equal to anything, including itself (NULL = NULL evaluates to UNKNOWN, not TRUE)</li>
 *   <li>Any arithmetic operation with NULL results in NULL</li>
 *   <li>Standard aggregates such as SUM, AVG, MIN, MAX, and COUNT(expression) ignore NULL inputs,
 *       while COUNT(*) counts rows</li>
 *   <li>NULL values require special IS NULL/IS NOT NULL operators for comparison</li>
 * </ul>
 * 
 * <p>This condition is essential for:</p>
 * <ul>
 *   <li>Finding missing or unset data</li>
 *   <li>Data quality checks and validation</li>
 *   <li>Handling optional fields in queries</li>
 *   <li>Filtering results from outer joins</li>
 *   <li>Implementing business logic for incomplete data</li>
 * </ul>
 * 
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Check if email is null
 * IsNull emailCheck = new IsNull("email");
 * // SQL: email IS NULL
 * 
 * // Find customers without phone numbers
 * IsNull phoneCheck = new IsNull("phone_number");
 * // SQL: phone_number IS NULL
 * 
 * // Find unassigned tasks
 * IsNull assigneeCheck = new IsNull("assigned_to");
 * // SQL: assigned_to IS NULL
 * 
 * // Combine with other conditions
 * And incompleteProfile = new And(
 *     new IsNull("profile_picture"),
 *     new IsNull("bio"),
 *     new IsNotNull("user_id")
 * );
 * }</pre>
 * 
 * @see Binary
 * @see Is
 * @see IsNot
 * @see IsNotNull
 * @see IsNaN
 * @see IsNotNaN
 * @see IsInfinite
 * @see IsNotInfinite
 * @see Condition
 */
public class IsNull extends Is {

    /**
     * Shared SqlExpression instance representing NULL.
     * This constant is used internally to represent the NULL value in SQL.
     * It is shared across instances and referenced by {@link IsNotNull} to reduce
     * memory overhead and ensure consistency in SQL generation.
     */
    static final SqlExpression NULL = SqlExpression.of("NULL");

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized IsNull instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    IsNull() {
    }

    /**
     * Creates a new IsNull condition for the specified property.
     * This condition generates an {@code IS NULL} SQL clause to check if the property value is NULL,
     * which represents the absence of a value in the database. NULL is distinctly different
     * from empty strings, zero values, or false boolean values.
     *
     * <p>The generated SQL uses the {@code IS NULL} operator (not {@code = NULL}) because
     * {@code NULL} comparisons have special semantics in SQL: {@code NULL = NULL} evaluates to
     * UNKNOWN (which behaves as {@code false} in WHERE clauses), whereas {@code NULL IS NULL}
     * correctly evaluates to {@code true}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * IsNull birthdateCheck = new IsNull("birth_date");
     * // SQL: birth_date IS NULL
     * }</pre>
     *
     * @param propName the name of the property/column to check (must not be {@code null}, empty, or blank)
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment
     */
    public IsNull(final String propName) {
        super(propName, NULL, true);
    }

}
