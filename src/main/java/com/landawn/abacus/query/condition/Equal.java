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
 * Represents an equality (=) condition in SQL queries.
 * This condition checks if a property value equals a specified value.
 *
 * <p>The Equal condition is one of the most fundamental and commonly used conditions
 * in database queries. It performs exact matching between a column value and a
 * specified value, supporting various data types (strings, numbers, dates, booleans)
 * as well as subqueries.</p>
 *
 * <p>Key features:</p>
 * <ul>
 *   <li>Exact value matching</li>
 *   <li>NULL comparison support ({@link IsNull} is preferred for clarity)</li>
 *   <li>Support for subquery comparisons</li>
 *   <li>Case sensitivity for string comparisons is database-dependent</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Simple equality check
 * Equal statusCheck = new Equal("status", "active");
 * // SQL: status = 'active'
 *
 * // Numeric comparison
 * Equal idCheck = new Equal("userId", 12345);
 * // SQL: userId = 12345
 *
 * // Date comparison
 * Equal dateCheck = new Equal("createdDate", LocalDate.of(2024, 1, 1));
 * // SQL: createdDate = '2024-01-01'
 *
 * // Null check (though IsNull is preferred for clarity)
 * Equal nullCheck = new Equal("deletedDate", null);
 * // SQL: deletedDate IS NULL
 *
 * // Subquery comparison
 * SubQuery maxSalary = Filters.subQuery("SELECT MAX(salary) FROM employees");
 * Equal maxSalaryCheck = new Equal("salary", maxSalary);
 * // SQL: salary = (SELECT MAX(salary) FROM employees)
 * }</pre>
 *
 * @see Binary
 * @see NotEqual
 * @see IsNull
 * @see Condition
 */
public class Equal extends Binary {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Equal instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Equal() {
    }

    /**
     * Creates a new Equal condition.
     * The condition evaluates to true when the property value exactly matches the specified value.
     * 
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // String equality
     * Equal nameCheck = new Equal("name", "John");
     * 
     * // Numeric equality
     * Equal countCheck = new Equal("count", 0);
     * 
     * // Boolean equality
     * Equal activeCheck = new Equal("isActive", true);
     * 
     * // Date equality
     * Equal dateCheck = new Equal("birthDate", LocalDate.of(1990, 1, 1));
     * 
     * // Subquery equality - find employees with average salary
     * SubQuery avgSalary = Filters.subQuery("SELECT AVG(salary) FROM employees");
     * Equal avgCheck = new Equal("salary", avgSalary);
     * // SQL: salary = (SELECT AVG(salary) FROM employees)
     * }</pre>
     * 
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the value to compare against; may be {@code null} (renders as {@code IS NULL}),
     *                  a literal value, an explicit {@link SqlExpression}, a scalar {@link SubQuery}, or a
     *                  direct {@link All}/{@link Any}/{@link Some} operand
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, or if
     *                                  {@code propValue} is an ordinary predicate or query clause (any
     *                                  {@link Condition} other than an {@link SqlExpression}, a scalar
     *                                  {@link SubQuery}, or a direct {@link All}/{@link Any}/{@link Some} operand),
     *                                  or a {@link SqlExpression} with no SQL tokens, that starts with a recognized clause (such as {@code WHERE})
     *                                  or {@code ON}/{@code USING}, or that contains an unterminated block comment; or if a structured subquery has a known,
     *                                  non-wildcard projection with a column count other than one; or if {@code propValue}
     *                                  is a {@link NamedProperty} or a cyclic object array
     */
    public Equal(final String propName, final Object propValue) {
        super(propName, Operator.EQUAL, propValue);
    }

    /**
     * Trusted package-private constructor for already-validated property names and plain scalar or
     * exact {@link SqlExpression} values (used by {@link On} and {@link NamedProperty#equalsAny}).
     */
    Equal(final String validatedPropName, final Object validatedScalarOrExpr, @SuppressWarnings("unused") final boolean trusted) {
        super(validatedPropName, Operator.EQUAL, validatedScalarOrExpr, false, false, false);
    }

    private Equal(final String validatedPropName, final Object validatedValue, final boolean copyValuesOnRead, final boolean rebuildParametersPerCall,
            @SuppressWarnings("unused") final boolean trusted) {
        super(validatedPropName, Operator.EQUAL, validatedValue, copyValuesOnRead, false, rebuildParametersPerCall);
    }

    /**
     * Creates an Equal for an already-validated property name and a condition operand that already passed
     * {@code validateValueOperand} (an {@link SqlExpression}, scalar {@link SubQuery} or direct
     * {@link All}/{@link Any}/{@link Some} operand). Mirrors the public constructor's state for such an operand
     * without re-running the validation (used by {@link NamedProperty#equalsAny}).
     */
    static Equal ofValidatedOperand(final String validatedPropName, final Condition validatedOperand) {
        // Same per-call parameter policy as Binary's public constructor: only a SqlExpression operand is not rebuilt per call.
        return new Equal(validatedPropName, validatedOperand, false, !(validatedOperand instanceof SqlExpression), true);
    }

    /**
     * Creates an Equal for an already-validated property name and a snapshot-mutable value (array, {@code Date}, or
     * {@code Calendar}), defensively copying the value (and rejecting cyclic object arrays) without re-validating
     * {@code validatedPropName} (used by {@link NamedProperty#equalsAny}).
     */
    static Equal ofMutableValue(final String validatedPropName, final Object mutableValue) {
        return new Equal(validatedPropName, snapshotMutableValue(mutableValue), true, true, true);
    }
}
