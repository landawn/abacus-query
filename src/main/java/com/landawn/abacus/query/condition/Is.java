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
 * Represents an SQL {@code IS} predicate (e.g. {@code IS NULL}).
 * This class is used to create conditions that test a property using the SQL {@code IS} operator,
 * which is used for {@code NULL}, Boolean truth values (including the standard {@code UNKNOWN}), and explicit
 * database-specific SQL expressions such as {@code NAN} or {@code INFINITE}.
 *
 * <p>The {@code IS} operator differs from the equals ({@code =}) operator in that it properly handles
 * SQL three-valued logic for these special values. The most common use case is checking for
 * {@code NULL} values, though it also applies to floating-point special values in databases that
 * support them.</p>
 *
 * <p>Prefer the dedicated subclasses ({@link IsNull}, {@link IsNaN}, {@link IsInfinite}) over
 * {@code Is} directly when checking for those well-known values. Arbitrary strings and numbers
 * are rejected because forms such as {@code column IS 'value'} and {@code column IS 5} are not
 * portable SQL predicates; use equality or an explicit {@link SqlExpression} as appropriate.</p>
 *
 * <p>Common use cases:</p>
 * <ul>
 *   <li>Custom IS expressions such as the standard boolean test {@code IS UNKNOWN} or database-specific keywords</li>
 *   <li>Building IS predicates programmatically when the right-hand side is dynamic</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Check if a property is null (prefer IsNull class)
 * Is nullCheck = new Is("email", null);
 * // SQL: email IS NULL
 *
 * // Standard SQL boolean truth value (UNKNOWN)
 * SqlExpression customExpr = Filters.expr("UNKNOWN");
 * Is unknownCheck = new Is("status", customExpr);
 * // SQL: status IS UNKNOWN
 * }</pre>
 *
 * @see Binary
 * @see IsNot
 * @see IsNull
 * @see IsNotNull
 * @see IsNaN
 * @see IsNotNaN
 * @see IsInfinite
 * @see IsNotInfinite
 * @see Condition
 */
public class Is extends Binary {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Is instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Is() {
    }

    /**
     * Trusted package-private constructor for the constant keyword sentinels ({@code NULL}, {@code NAN},
     * {@code INFINITE}) of {@link IsNull}, {@link IsNaN} and {@link IsInfinite}. The property name is still
     * validated; only the re-validation of the constant, already-valid sentinel expression is skipped.
     */
    Is(final String propName, final SqlExpression constantSentinel, @SuppressWarnings("unused") final boolean trusted) {
        super(checkedPropName(propName), Operator.IS, constantSentinel, false, false, false);
    }

    /** Validates {@code propName} like the public constructors and returns it, so it can be used in a {@code super(...)} call. */
    static String checkedPropName(final String propName) {
        checkPropName(propName);
        return propName;
    }

    /**
     * Creates a new {@code IS} condition with the specified property name and right-hand value.
     * The generated SQL takes the form {@code propName IS propValue}, where {@code propValue} is
     * {@code null}, a Boolean, or an {@link SqlExpression} representing a special SQL keyword such
     * as {@code NULL}, {@code TRUE}, or {@code UNKNOWN}.
     *
     * <p>If {@code propValue} is the Java {@code null} reference, the generated SQL collapses to
     * {@code propName IS NULL}. A Boolean is normalized at construction to the SQL keyword expression
     * {@code TRUE}/{@code FALSE}, so it is rendered inline ({@code propName IS TRUE}) by every rendering
     * path, contributes no bind parameter, and makes {@code new Is("x", true)} equal to
     * {@code Filters.isTrue("x")}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Check for NULL (though IsNull is preferred)
     * Is nullCheck = new Is("phone_number", null);
     * // SQL: phone_number IS NULL
     *
     * // Boolean truth value: rendered as a keyword, never bound as a parameter
     * Is activeCheck = new Is("active", true);
     * // SQL: active IS TRUE   (parameters: [])
     *
     * // Standard SQL boolean truth value (UNKNOWN)
     * SqlExpression unknownExpr = Filters.expr("UNKNOWN");
     * Is triStateCheck = new Is("verification_status", unknownExpr);
     * // SQL: verification_status IS UNKNOWN
     * }</pre>
     *
     * @param propName the name of the property/column to check (must not be {@code null}, empty, or blank)
     * @param propValue the right-hand value of the IS predicate; must be {@code null} (renders as
     *            {@code IS NULL}), a Boolean (normalized to the {@code TRUE}/{@code FALSE} keyword), or an
     *            explicit {@link SqlExpression} containing a SQL token for a SQL keyword
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, or if
     *                                  {@code propValue} is not {@code null}, a Boolean, or an
     *                                  {@link SqlExpression}, or is a {@link SqlExpression} with no SQL tokens, that starts with a recognized clause (such as {@code WHERE})
     *                                  or {@code ON}/{@code USING}, or that contains an unterminated block comment
     */
    public Is(final String propName, final Object propValue) {
        super(propName, Operator.IS, propValue);
    }
}
