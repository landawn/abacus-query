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

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.N;

/**
 * Represents a composable OR condition that combines multiple conditions.
 * The OR condition evaluates to true if at least one of its child conditions evaluates to true.
 * 
 * <p>This class extends {@link Junction} and provides a fluent API for building complex OR conditions.
 * The OR operator follows standard SQL evaluation rules where the entire expression is true if
 * any single condition is true.
 * An empty, initialized OR therefore renders as the portable false predicate {@code 1 = 0}.</p>
 * 
 * <p>Key characteristics:</p>
 * <ul>
 *   <li>Returns true if ANY child condition is true</li>
 *   <li>Returns false only if ALL child conditions are false</li>
 *   <li>Can combine any types of composable conditions</li>
 *   <li>Can be nested with other composable operators (AND, NOT)</li>
 *   <li>Supports chaining for readability via {@link #or(Condition)}</li>
 *   <li>Maintains order of conditions for predictable SQL generation</li>
 *   <li>Whether the database short-circuits evaluation is engine-dependent</li>
 * </ul>
 *
 * <p>Relationship to other composable operators:</p>
 * <ul>
 *   <li>OR requires at least one condition to be true</li>
 *   <li>AND requires all conditions to be true</li>
 *   <li>NOT negates a condition</li>
 *   <li>XOR is available via the {@link ComposableCondition#xor(Condition)} method, requiring exactly one of two conditions to be true</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Create OR with multiple conditions
 * Or or = new Or(
 *     Filters.equal("status", "active"),
 *     Filters.equal("status", "pending"),
 *     Filters.equal("status", "review")
 * );
 * // SQL: ((status = 'active') OR (status = 'pending') OR (status = 'review'))
 *
 * // Build OR condition fluently
 * Or or2 = new Or(Filters.greaterThan("age", 65))
 *     .or(Filters.lessThan("age", 18));
 * // SQL: ((age > 65) OR (age < 18))
 * }</pre>
 *
 * @see Junction
 * @see And
 * @see Not
 * @see Condition
 */
public class Or extends Junction {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Or instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Or() {
    }

    /**
     * Creates a new OR condition with the specified conditions.
     * All provided conditions will be combined using the OR operator.
     *
     * <p>The OR expression is true if any single child condition is true. Evaluation
     * order at the database level depends on the SQL engine. This constructor accepts
     * a variable number of conditions for convenience.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Find users in specific cities
     * Or or = new Or(
     *     Filters.equal("city", "New York"),
     *     Filters.equal("city", "Los Angeles"),
     *     Filters.equal("city", "Chicago")
     * );
     * // SQL: ((city = 'New York') OR (city = 'Los Angeles') OR (city = 'Chicago'))
     *
     * // Complex OR with different condition types
     * Or complexOr = new Or(
     *     Filters.like("email", "%@gmail.com"),
     *     Filters.like("email", "%@yahoo.com"),
     *     Filters.isNull("email")
     * );
     * // SQL: ((email LIKE '%@gmail.com') OR (email LIKE '%@yahoo.com') OR (email IS NULL))
     * }</pre>
     *
     * @param conditions the conditions to combine with OR logic; may be {@code null} or empty
     * @throws IllegalArgumentException if any element in {@code conditions} is {@code null}, or if any
     *             element is or contains a {@link Criteria}, a null or clause operator (WHERE, JOIN variants, ORDER_BY, etc.),
     *             an {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             a {@link SqlExpression} whose text begins with a recognized clause (such as {@code WHERE}) or with {@code ON}/{@code USING},
     *             or a {@link SqlExpression} with no SQL tokens or an unterminated block comment, or if the condition tree contains a cycle
     */
    public Or(final Condition... conditions) {
        super(Operator.OR, conditions);
    }

    /**
     * Creates a new OR condition with a collection of conditions.
     * This constructor is useful when conditions are built dynamically.
     *
     * <p>All conditions in the collection will be combined using the OR operator.
     * The collection is copied internally so that subsequent changes to the original
     * collection do not affect this condition.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Dynamic condition building
     * List<String> searchNames = Arrays.asList("name1", "name2");
     * List<Condition> conditions = new ArrayList<>();
     * for (String name : searchNames) {
     *     conditions.add(Filters.like("name", "%" + name + "%"));
     * }
     * Or or = new Or(conditions);
     * // SQL: ((name LIKE '%name1%') OR (name LIKE '%name2%'))
     *
     * // Combining existing conditions (use an ordered collection to preserve iteration order)
     * List<Condition> statusConditions = new ArrayList<>();
     * statusConditions.add(Filters.equal("status", "active"));
     * statusConditions.add(Filters.equal("status", "pending"));
     * Or statusOr = new Or(statusConditions);
     * // SQL: ((status = 'active') OR (status = 'pending'))
     * }</pre>
     *
     * @param conditions the collection of conditions to combine with OR logic; may be {@code null} or empty
     * @throws IllegalArgumentException if any element in {@code conditions} is {@code null}, or if any
     *             element is or contains a {@link Criteria}, a null or clause operator (WHERE, JOIN variants, ORDER_BY, etc.),
     *             an {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             a {@link SqlExpression} whose text begins with a recognized clause (such as {@code WHERE}) or with {@code ON}/{@code USING},
     *             or a {@link SqlExpression} with no SQL tokens or an unterminated block comment, or if the condition tree contains a cycle
     */
    public Or(final Collection<? extends Condition> conditions) {
        super(Operator.OR, conditions);
    }

    /**
     * Trusted package-private constructor used by internal composition helpers to avoid repeated validation.
     * Behavior is identical to the public collection constructor; only the redundant per-element
     * re-validation is skipped. The supplied list is taken over directly (not copied), so callers
     * must pass a private, freshly created (or unmodifiable) list that they will not mutate afterwards.
     *
     * @param validatedConditions an already-validated list of conditions owned by this junction
     * @param marker disambiguation marker (ignored)
     */
    Or(final List<? extends Condition> validatedConditions, final boolean marker) {
        super(Operator.OR, validatedConditions, marker);
    }

    /**
     * Internal factory used by framework helpers (such as {@link com.landawn.abacus.query.Filters}) that
     * have already constructed and validated an owned list of composable conditions, avoiding redundant
     * list copies and subtree re-validation.
     *
     * @param validatedConditions an already-validated, caller-owned list of conditions (must not be {@code null} or contain {@code null} elements) that will not be mutated afterwards
     * @return a new {@link Or} wrapping {@code validatedConditions} directly
     * @throws IllegalArgumentException if {@code validatedConditions} is {@code null}, contains a {@code null} element, or
     *             contains a {@link SqlExpression} that is not a predicate (one whose text begins with a recognized clause (such as {@code WHERE}) or with
     *             {@code ON}/{@code USING}, has no SQL tokens, or has an unterminated block comment)
     */
    @Internal
    public static Or ofValidated(final List<? extends Condition> validatedConditions) {
        N.checkArgNotNull(validatedConditions, cs.conditions);
        final List<? extends Condition> list = ensureRandomAccess(validatedConditions);
        final boolean allStable = checkTrustedOperands(list);
        final Or result = new Or(list, true);
        if (allStable) {
            result.setOperandsValidated();
        }
        return result;
    }

    /**
     * Package-private fast path for callers that already own a {@link java.util.RandomAccess} list containing
     * exclusively freshly created exact built-in stable predicates (such as {@link NamedProperty#equalsAny}),
     * avoiding redundant O(N) operand scans and {@code STABLE_PREDICATES} lookups.
     */
    static Or ofTrustedStableBuiltins(final List<? extends Condition> validatedConditions) {
        final Or result = new Or(validatedConditions, true);
        result.setOperandsValidated();
        return result;
    }

    private Or(final Or previous, final Condition extra) {
        super(previous, extra, "or");
    }

    /**
     * Creates a new OR condition by adding another condition to this OR.
     * This method returns a new Or instance containing all existing conditions plus the new one.
     *
     * <p>This method provides a fluent interface for building OR conditions incrementally.
     * Each call returns a new OR instance, preserving immutability. The new condition
     * is added to the end of the existing conditions.</p>
     *
     * <p>This override may be invoked on an empty {@code Or}; adding the first operand replaces the
     * practical role of its false identity while preserving the ordinary condition list representation.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Build condition step by step
     * Or or = new Or(Filters.equal("type", "A"))
     *     .or(Filters.equal("type", "B"))
     *     .or(Filters.equal("type", "C"));
     * // SQL: ((type = 'A') OR (type = 'B') OR (type = 'C'))
     *
     * // Add conditions conditionally
     * Or baseOr = new Or(Filters.equal("status", "active"));
     * boolean includeInactive = true;
     * boolean includePending = false;
     * if (includeInactive) {
     *     baseOr = baseOr.or(Filters.equal("status", "inactive"));
     * }
     * if (includePending) {
     *     baseOr = baseOr.or(Filters.equal("status", "pending"));
     * }
     * // With these flag values, SQL is:
     * // ((status = 'active') OR (status = 'inactive'))
     * }</pre>
     *
     * @param condition the condition to add to this OR. Must not be {@code null} and must be
     *             composable (i.e. must not be or contain a {@link Criteria}, a {@link Clause}, an {@code ON}/{@code USING} connector,
     *             a bare {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand, a standalone {@link SubQuery},
     *             or an expression with no SQL tokens or an unterminated block comment).
     * @return a new {@link Or} condition containing all existing conditions plus the new one
     * @throws IllegalArgumentException if {@code this} is non-composable, if {@code condition} is {@code null}, or if {@code condition} is or contains a
     *             non-composable component — a condition with a {@code null} operator, a {@link Criteria}, a {@link Clause}
     *             condition (such as {@link Where} or {@link OrderBy}), an {@code ON}/{@code USING} connector, a
     *             {@link SqlExpression} whose text begins with a recognized clause (such as {@code WHERE}) or with {@code ON}/{@code USING}, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens
     *             or an unterminated block comment, or if the condition tree contains a cycle
     */
    @Override
    public Or or(final Condition condition) {
        // Delegate to ComposableCondition.or when this is a subclass (preserving its overridden behavior)
        // or an uninitialized serialization instance.
        if (getClass() != Or.class || operator != Operator.OR) {
            return super.or(condition);
        }

        return new Or(this, condition);
    }
}
