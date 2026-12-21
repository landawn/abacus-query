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

import java.util.Objects;

import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.util.NamingPolicy;

/**
 * Represents a logical NOT condition in SQL queries.
 * This class negates the result of a composable predicate, reversing its boolean logic.
 * It is a fundamental composable condition used to invert query conditions.
 * A chain of built-in negations preserves every grouping level when rendered and delegates
 * parameter collection to the underlying predicate. Subclasses retain their own behavior.
 *
 * <p>The NOT operator is particularly useful for:</p>
 * <ul>
 *   <li>Negating complex conditions without rewriting them</li>
 *   <li>Creating more readable queries by expressing what you don't want</li>
 *   <li>Inverting existing conditions dynamically</li>
 *   <li>Building flexible query builders that can toggle conditions</li>
 * </ul>
 * 
 * <p>Truth table (SQL three-valued logic):</p>
 * <ul>
 *   <li>{@code NOT TRUE = FALSE}</li>
 *   <li>{@code NOT FALSE = TRUE}</li>
 *   <li>{@code NOT UNKNOWN = UNKNOWN} (when the operand evaluates to {@code NULL}/{@code UNKNOWN})</li>
 * </ul>
 *
 * <p>Relationship to other composable operators:</p>
 * <ul>
 *   <li>NOT negates a condition (reverses its boolean value)</li>
 *   <li>AND requires all conditions to be true</li>
 *   <li>OR requires at least one condition to be true</li>
 *   <li>XOR is available via the {@link ComposableCondition#xor(Condition)} method, requiring exactly one of two conditions to be true</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // NOT with LIKE - find names that don't contain "test"
 * Like likeCondition = new Like("name", "%test%");
 * Not notLike = new Not(likeCondition);
 * // SQL: NOT (name LIKE '%test%')
 *
 * // NOT with IN - exclude specific departments
 * In deptCondition = new In("department_id", Arrays.asList(10, 20, 30));
 * Not notInDepts = new Not(deptCondition);
 * // SQL: NOT (department_id IN (10, 20, 30))
 *
 * // NOT with complex condition - find orders that are NOT (high priority AND urgent)
 * And complexCondition = new And(
 *     new Equal("priority", "HIGH"),
 *     new Equal("status", "URGENT")
 * );
 * Not notUrgentHigh = new Not(complexCondition);
 * // SQL: NOT (((priority = 'HIGH') AND (status = 'URGENT')))
 *
 * // NOT with EXISTS subquery
 * SubQuery hasOrders = new SubQuery("SELECT 1 FROM orders WHERE orders.customer_id = customers.id");
 * Exists existsCondition = new Exists(hasOrders);
 * Not noOrders = new Not(existsCondition);
 * // SQL: NOT (EXISTS (SELECT 1 FROM orders WHERE orders.customer_id = customers.id))
 * }</pre>
 * 
 * @see ComposableCell
 * @see And
 * @see Or
 * @see NotIn
 * @see NotBetween
 */
public class Not extends ComposableCell {

    // A validated NOT can skip its subtree on subsequent checks only if all predicate roles are fixed.
    private transient boolean operandValidated;

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Not instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Not() {
    }

    /**
     * Creates a new NOT condition that negates the specified condition.
     * The resulting condition will be true when the input condition is false,
     * and false when the input condition is true. Under SQL three-valued logic, an
     * {@code UNKNOWN} input remains {@code UNKNOWN}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Simple negation
     * Equal isActive = new Equal("active", true);
     * Not isInactive = new Not(isActive);
     * // SQL: NOT (active = true)
     *
     * // Negating BETWEEN
     * Between ageRange = new Between("age", 18, 65);
     * Not outsideRange = new Not(ageRange);
     * // SQL: NOT (age BETWEEN 18 AND 65)
     *
     * // Negating OR condition
     * Or multiStatus = new Or(
     *     new Equal("status", "PENDING"),
     *     new Equal("status", "PROCESSING")
     * );
     * Not notPendingOrProcessing = new Not(multiStatus);
     * // SQL: NOT (((status = 'PENDING') OR (status = 'PROCESSING')))
     * }</pre>
     *
     * @param condition the condition to be negated; must not be {@code null}. May be any composable condition,
     *             including simple comparisons, logical junctions ({@link And}, {@link Or}),
     *             or subquery predicates such as {@link Exists}, {@link NotExists}, or {@link InSubQuery}.
     *             It must not be a clause condition (such as
     *             {@link Where} or {@link Having}); such conditions are rejected as non-composable.
     * @throws IllegalArgumentException if {@code condition} is {@code null}, or if {@code condition} is or contains a non-composable component —
     *             a condition with a {@code null} operator, a {@link Criteria}, a SQL clause condition (for example {@link Where}, {@link Having},
     *             {@link OrderBy}, or a {@link Join}), an {@code ON}/{@code USING} connector, a {@link SqlExpression} whose text begins with a
     *             SQL clause keyword or with {@code ON}/{@code USING}, an {@code ANY}/{@code ALL}/{@code SOME}
     *             quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
     *             a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens or an unterminated block comment,
     *             or if the condition tree contains a cycle.
     *             An empty {@link Junction} is accepted and negates its Boolean identity (for example {@code NOT (1 = 1)})
     */
    public Not(final Condition condition) {
        super(Operator.NOT, validateComposableOperand(condition, "not"));
        operandValidated = hasStablePredicateShape(condition);
    }

    final boolean hasValidatedOperand() {
        return operandValidated && getClass() == Not.class;
    }

    // Called after the wrapped condition has passed validation, including for a
    // deserialized NOT or an internal NOT introduced by an XOR expansion.
    final void markOperandValidated() {
        if (getClass() == Not.class) {
            operandValidated = hasStablePredicateShape(condition());
        }
    }

    /**
     * Trusted package-private constructor used by package-internal composition helpers (such as
     * {@link ComposableCondition#xor(Condition)}) after validating the operand once, avoiding
     * redundant recursive validation of the already-validated condition subtree.
     *
     * @param validatedCondition an already-validated, non-{@code null} composable condition
     * @param marker disambiguation marker (ignored)
     */
    @SuppressWarnings("unused")
    Not(final Condition validatedCondition, final boolean marker) {
        super(Operator.NOT, validatedCondition);
    }

    // Only exact, initialized Not nodes are transparent during traversal. A subclass can override
    // its renderer, parameters or value semantics, so it must always receive normal dispatch.
    static boolean isStandard(final Condition condition) {
        return condition != null && condition.getClass() == Not.class && condition.operator() == Operator.NOT && ((Not) condition).condition() != null;
    }

    static Condition unwrap(Condition operand) {
        while (isStandard(operand)) {
            operand = ((Not) operand).condition();
        }
        return operand;
    }

    // Reproduce ComposableCell.hashCode() at every level, including its zero-hash substitution.
    static int wrapHash(int hash, final int depth) {
        for (int i = 0; i < depth; i++) {
            hash += 31 * (31 * 17 + Operator.NOT.hashCode());
            if (hash == 0) {
                hash = 1;
            }
        }
        return hash;
    }

    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        if (!isStandard(this) || !isStandard(condition())) {
            return super.toSql(namingPolicy);
        }

        Condition operand = condition();
        int depth = 1;
        do {
            operand = ((Not) operand).condition();
            depth++;
        } while (isStandard(operand));

        final String sql = QueryUtil.terminateLineComment(String.valueOf(operand.toSql(namingPolicy == null ? NamingPolicy.NO_CHANGE : namingPolicy)));
        return new StringBuilder(sql.length() + depth * 6).repeat("NOT (", depth).append(sql).repeat(')', depth).toString();
    }

    @Override
    public int hashCode() {
        if (!isStandard(this) || !isStandard(condition())) {
            return super.hashCode();
        }

        Condition operand = condition();
        int depth = 1;
        do {
            operand = ((Not) operand).condition();
            depth++;
        } while (isStandard(operand));

        return wrapHash(Objects.hashCode(operand), depth);
    }

    @Override
    public boolean equals(final Object obj) {
        if (this == obj) {
            return true;
        }
        if (!isStandard(this) || !isStandard(condition())) {
            return super.equals(obj);
        }

        Condition a = this;
        Condition b = obj instanceof final Not other ? other : null;
        while (a != b && isStandard(a)) {
            if (!isStandard(b)) {
                return false;
            }
            a = ((Not) a).condition();
            b = ((Not) b).condition();
        }
        return a == b || Objects.equals(a, b);
    }
}
