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
 * Represents a composable AND condition that combines multiple conditions.
 * All conditions within an AND must evaluate to true for the AND condition to be true.
 * 
 * <p>The AND condition is one of the fundamental composable operations in query building,
 * allowing you to combine multiple criteria where all must be satisfied. It follows
 * standard boolean algebra rules where the result is true only when all operands are true.
 * An empty, initialized AND therefore renders as the portable true predicate {@code 1 = 1}.</p>
 * 
 * <p>Key characteristics:</p>
 * <ul>
 *   <li>Can combine any types of composable conditions</li>
 *   <li>Can be nested with other composable operators (OR, NOT)</li>
 *   <li>Supports chaining for readability via {@link #and(Condition)}</li>
 *   <li>Maintains order of conditions for predictable SQL generation</li>
 *   <li>Whether the database short-circuits evaluation is engine-dependent</li>
 * </ul>
 *
 * <p>Relationship to other composable operators:</p>
 * <ul>
 *   <li>AND requires all conditions to be true</li>
 *   <li>OR requires at least one condition to be true</li>
 *   <li>NOT negates a condition</li>
 *   <li>XOR is available via the {@link ComposableCondition#xor(Condition)} method, requiring exactly one of two conditions to be true</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Create an AND condition with multiple sub-conditions
 * And and = new And(
 *     Filters.equal("status", "active"),
 *     Filters.greaterThan("age", 18),
 *     Filters.lessThan("age", 65)
 * );
 * // SQL: ((status = 'active') AND (age > 18) AND (age < 65))
 *
 * // Chain additional conditions
 * And extended = and.and(Filters.equal("country", "USA"));
 * // SQL: ((status = 'active') AND (age > 18) AND (age < 65) AND (country = 'USA'))
 *
 * // Create from a collection
 * List<Condition> conditions = Arrays.asList(
 *     Filters.isNotNull("email"),
 *     Filters.equal("verified", true)
 * );
 * And fromList = new And(conditions);
 * }</pre>
 * 
 * @see Junction
 * @see Or
 * @see Not
 * @see Condition
 */
public class And extends Junction {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized And instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    And() {
    }

    /**
     * Creates a new AND condition with the specified conditions.
     * All provided conditions must be true for this AND condition to evaluate to true.
     * 
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Simple AND with two conditions
     * And and = new And(
     *     Filters.equal("department", "Sales"),
     *     Filters.greaterThanOrEqual("salary", 50000)
     * );
     * // SQL: ((department = 'Sales') AND (salary >= 50000))
     *
     * // Complex AND with multiple conditions
     * And complex = new And(
     *     Filters.equal("status", "active"),
     *     Filters.between("age", 25, 65),
     *     Filters.in("role", Arrays.asList("Manager", "Director")),
     *     Filters.isNotNull("email")
     * );
     * // SQL: ((status = 'active') AND (age BETWEEN 25 AND 65) AND (role IN ('Manager', 'Director')) AND (email IS NOT NULL))
     * }</pre>
     *
     * @param conditions the conditions to combine with AND logic; may be {@code null} or empty
     * @throws IllegalArgumentException if any element in {@code conditions} is {@code null}, or if any
     *             element is or contains a {@link Criteria}, a null or clause operator (WHERE, JOIN variants, ORDER_BY, etc.),
     *             an {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             a {@link SqlExpression} whose text begins with a recognized clause (such as {@code WHERE}) or with {@code ON}/{@code USING},
     *             or a {@link SqlExpression} with no SQL tokens or an unterminated block comment, or if the condition tree contains a cycle
     */
    public And(final Condition... conditions) {
        super(Operator.AND, conditions);
    }

    /**
     * Creates a new AND condition with the specified collection of conditions.
     * All conditions in the collection must be true for this AND condition to evaluate to true.
     * The collection is copied internally so that subsequent changes to the original collection
     * do not affect this condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Build conditions dynamically
     * List<Condition> conditions = new ArrayList<>();
     * conditions.add(Filters.equal("status", "active"));
     * conditions.add(Filters.isNotNull("email"));
     * boolean includeAgeFilter = false;
     * if (includeAgeFilter) {
     *     conditions.add(Filters.greaterThan("age", 21));
     * }
     *
     * And and = new And(conditions);
     * // With includeAgeFilter == false, SQL is:
     * // ((status = 'active') AND (email IS NOT NULL))
     * }</pre>
     *
     * @param conditions the collection of conditions to combine with AND logic; may be {@code null} or empty
     * @throws IllegalArgumentException if any element in {@code conditions} is {@code null}, or if any
     *             element is or contains a {@link Criteria}, a null or clause operator (WHERE, JOIN variants, ORDER_BY, etc.),
     *             an {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             a {@link SqlExpression} whose text begins with a recognized clause (such as {@code WHERE}) or with {@code ON}/{@code USING},
     *             or a {@link SqlExpression} with no SQL tokens or an unterminated block comment, or if the condition tree contains a cycle
     */
    public And(final Collection<? extends Condition> conditions) {
        super(Operator.AND, conditions);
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
    And(final List<? extends Condition> validatedConditions, final boolean marker) {
        super(Operator.AND, validatedConditions, marker);
    }

    /**
     * Internal factory used by framework helpers (such as {@link com.landawn.abacus.query.Filters}) that
     * have already constructed and validated an owned list of composable conditions, avoiding redundant
     * list copies and subtree re-validation.
     *
     * @param validatedConditions an already-validated, caller-owned list of conditions (must not be {@code null} or contain {@code null} elements) that will not be mutated afterwards
     * @return a new {@link And} wrapping {@code validatedConditions} directly
     * @throws IllegalArgumentException if {@code validatedConditions} is {@code null}, contains a {@code null} element, or
     *             contains a {@link SqlExpression} that is not a predicate (one whose text begins with a recognized clause (such as {@code WHERE}) or with
     *             {@code ON}/{@code USING}, has no SQL tokens, or has an unterminated block comment)
     */
    @Internal
    public static And ofValidated(final List<? extends Condition> validatedConditions) {
        N.checkArgNotNull(validatedConditions, cs.conditions);
        final List<? extends Condition> list = ensureRandomAccess(validatedConditions);
        final boolean allStable = checkTrustedOperands(list);
        final And result = new And(list, true);
        if (allStable) {
            result.setOperandsValidated();
        }
        return result;
    }

    /**
     * Package-private fast path for callers that already own a {@link java.util.RandomAccess} list containing
     * exclusively validated, stable built-in predicates (for example {@link Criteria.Builder#build()} when no
     * custom predicates were accumulated), skipping both operand scanning and {@code STABLE_PREDICATES} lookups.
     */
    static And ofTrustedStableBuiltins(final List<? extends Condition> validatedConditions) {
        final And result = new And(validatedConditions, true);
        result.setOperandsValidated();
        return result;
    }

    private And(final And previous, final Condition extra) {
        super(previous, extra, "and");
    }

    /**
     * Creates a new AND condition by adding another condition to this AND.
     * This method returns a new AND instance containing all existing conditions plus the new one.
     *
     * <p>This method provides a fluent interface for building AND conditions incrementally.
     * Each call returns a new AND instance, preserving immutability. The new condition
     * is added to the end of the existing conditions.</p>
     *
     * <p>This override may be invoked on an empty {@code And}; adding the first operand replaces the
     * practical role of its true identity while preserving the ordinary condition list representation.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Start with a basic AND
     * And and = new And(Filters.equal("status", "active"));
     *
     * // Add more conditions through chaining
     * And extended = and
     *     .and(Filters.greaterThan("score", 80))
     *     .and(Filters.lessThan("attempts", 3))
     *     .and(Filters.equal("verified", true));
     * // SQL: ((status = 'active') AND (score > 80) AND (attempts < 3) AND (verified = true))
     *
     * // Original 'and' is unchanged
     * // extended is a new instance with all conditions
     * }</pre>
     *
     * @param condition the condition to add to this AND. Must not be {@code null} and must be
     *             composable (i.e. must not be or contain a {@link Criteria}, a {@link Clause}, an {@code ON}/{@code USING} connector,
     *             a bare {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand, a standalone {@link SubQuery},
     *             or an expression with no SQL tokens or an unterminated block comment).
     * @return a new {@link And} condition containing all existing conditions plus the new one
     * @throws IllegalArgumentException if {@code this} is non-composable, if {@code condition} is {@code null}, or if {@code condition} is or contains a
     *             non-composable component — a condition with a {@code null} operator, a {@link Criteria}, a {@link Clause}
     *             condition (such as {@link Where} or {@link OrderBy}), an {@code ON}/{@code USING} connector, a
     *             {@link SqlExpression} whose text begins with a recognized clause (such as {@code WHERE}) or with {@code ON}/{@code USING}, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens
     *             or an unterminated block comment, or if the condition tree contains a cycle
     */
    @Override
    public And and(final Condition condition) {
        // Delegate to ComposableCondition.and when this is a subclass (preserving its overridden behavior)
        // or an uninitialized serialization instance.
        if (getClass() != And.class || operator != Operator.AND) {
            return super.and(condition);
        }

        return new And(this, condition);
    }
}
