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

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.N;

/**
 * Abstract base class for SQL clause conditions.
 * Clauses represent major SQL query components like WHERE, HAVING, GROUP BY, ORDER BY, etc.
 * Unlike regular conditions, clauses cannot be combined using AND/OR/NOT operations.
 *
 * <p>A Clause is a special type of {@link Cell} that represents a complete SQL clause.
 * While regular conditions can be combined with composable operators (AND, OR, NOT),
 * clauses are standalone components that structure the query.</p>
 *
 * <p>This design enforces proper SQL structure - you cannot, for example, AND two
 * WHERE clauses together. Instead, you combine the conditions within a single WHERE clause.</p>
 *
 * <p>Direct {@code toSql} rendering of a set-operation clause emits its subquery text without adding
 * grouping parentheses. Raw query operands must include any isolation required by the target database
 * when they contain their own ORDER BY, LIMIT, or set operations; a derived-table SELECT such as
 * {@code SELECT * FROM (SELECT id FROM items ORDER BY id LIMIT 5) branch} can isolate such a branch.</p>
 *
 * <p>Common subclasses include:</p>
 * <ul>
 *   <li>{@link Where} - WHERE clause for filtering rows</li>
 *   <li>{@link Having} - HAVING clause for filtering grouped results</li>
 *   <li>{@link GroupBy} - GROUP BY clause for grouping rows</li>
 *   <li>{@link OrderBy} - ORDER BY clause for sorting results</li>
 *   <li>{@link Limit} - LIMIT clause for restricting result count</li>
 *   <li>{@link Union}, {@link UnionAll}, {@link Intersect}, {@link Except}, {@link Minus} - Set operations</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Clauses are typically used through their specific implementations
 * Where where = new Where(Filters.equal("status", "active"));
 * Having having = new Having(Filters.greaterThan("COUNT(*)", 5));
 * OrderBy orderBy = new OrderBy("created_date", SortDirection.DESC);
 *
 * // Add them to criteria
 * Criteria criteria = Criteria.builder()
 *     .where(Filters.equal("status", "active"))    // Correct usage
 *     .having(Filters.greaterThan("COUNT(*)", 5))
 *     .build();
 *
 * // Cannot combine clauses with AND/OR/NOT
 * // where.and(having);   // This will not compile -- Clause does not have and()/or() methods
 *
 * // Instead, combine conditions within a clause
 * Where complexWhere = new Where(
 *     Filters.and(
 *         Filters.equal("status", "active"),
 *         Filters.greaterThan("age", 18)
 *     )
 * );
 * }</pre>
 *
 * @see Condition
 * @see Criteria
 * @see Union
 * @see UnionAll
 * @see Intersect
 * @see Except
 * @see Minus
 */
public abstract class Clause extends Cell {

    /** True only when this instance was constructed through a validated constructor (resets to false on deserialization). */
    private transient final boolean validatedOperand;

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Clause instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Clause() {
        validatedOperand = false;
    }

    /**
     * Creates a new {@code Clause} with the specified operator and condition.
     * The Clause wraps the given condition and applies the specified operator to it.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // WHERE clause wrapping a condition
     * Where where = new Where(Filters.equal("status", "active"));
     *
     * // HAVING clause wrapping an aggregate condition
     * Having having = new Having(Filters.greaterThan("COUNT(*)", 5));
     * // SQL: HAVING COUNT(*) > 5
     * }</pre>
     *
     * @param operator the SQL clause operator to apply to the condition (must not be {@code null}), such as
     *                 {@code WHERE}, {@code GROUP_BY}, or {@code HAVING}
     * @param condition the condition to wrap (must not be {@code null})
     * @throws IllegalArgumentException if {@code operator} is {@code null}, is not a SQL clause operator, is a JOIN operator
     *         (JOINs use {@link Join} rather than this prefix-wrapper representation), or if {@code condition} is
     *         {@code null}, is a cyclic condition tree, is a {@link Criteria} or another clause (e.g. {@code WHERE}, {@code HAVING}), is a
     *         standalone {@link SubQuery} except as the required operand of a set-operation clause, is not an initialized
     *         {@link SubQuery} when the operator is a set operation, is or contains an {@code ON}/{@code USING}
     *         condition, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand, or another non-predicate
     *         component (including a null operator), or is or contains a {@link SqlExpression} whose text begins with a
     *         SQL clause keyword or with {@code ON}/{@code USING}, or one with no SQL tokens, an unterminated block comment,
     *         a MySQL executable comment hiding a delimiter, or a
     *         MyBatis {@code #{...}} marker whose body holds a quote, comment or escape character (or an escaped <code>\#{</code>)
     *         — none of which can be nested inside a clause. A raw GROUP BY or ORDER BY list must also have
     *         no empty top-level item. An empty {@link Junction} is accepted and renders its
     *         Boolean identity ({@code 1 = 1} / {@code 1 = 0})
     */
    protected Clause(final Operator operator, final Condition condition) {
        super(operator, validateClauseOperand(operator, condition));
        validatedOperand = true;
    }

    /**
     * Package-private constructor that skips re-validation only when {@code trusted} is {@code true}
     * (for subclasses that already validated {@code operator} and {@code validatedCondition}).
     */
    Clause(final Operator operator, final Condition validatedCondition, final boolean trusted) {
        super(operator, trusted ? validatedCondition : validateClauseOperand(operator, validatedCondition));
        validatedOperand = true;
    }

    /**
     * Validates the operator and operand of a clause.
     *
     * @param operator the clause operator
     * @param cond the condition to wrap
     * @return the validated condition
     * @throws IllegalArgumentException if {@code operator} is null, is not a clause operator, or is a JOIN
     *         operator; if {@code cond} is null; if a set operation does not wrap an initialized SubQuery; if another
     *         clause wraps a condition containing a non-predicate component; or if a {@link SqlExpression} operand starts
     *         with a clause keyword or {@code ON}/{@code USING}, has no SQL tokens, or has an unterminated block comment or an
     *         ambiguous MyBatis {@code #{...}} marker. A raw sort or grouping list with an empty item is also rejected
     */
    static Condition validateClauseOperand(final Operator operator, final Condition cond) {
        N.checkArgNotNull(operator, cs.operator);

        if (!isClause(operator)) {
            throw new IllegalArgumentException("Clause operator must be a SQL clause operator, but was: " + operator);
        }

        if (isJoinOperator(operator)) {
            throw new IllegalArgumentException("JOIN operators must be represented by Join, not Clause: " + operator);
        }

        N.checkArgNotNull(cond, cs.condition);

        if (isSetOperation(operator)) {
            if (!(cond instanceof SubQuery) || cond.operator() == null) {
                throw new IllegalArgumentException("Set-operation clause " + operator + " requires an initialized SubQuery operand");
            }

            return cond;
        }

        if (cond instanceof final SqlExpression expr) {
            // Name the actual defect: "/* x */" and "a = 1 /* x" are not nested clauses.
            switch (classifySqlExpression(expr, operator)) {
                case SQL_EXPR_VALID -> {
                    return cond;
                }
                case SQL_EXPR_EMPTY -> throw new IllegalArgumentException(
                        "Condition " + describeForMessage(cond) + " has no SQL tokens (blank or comment-only) and cannot be wrapped in a clause");
                case SQL_EXPR_UNTERMINATED_BLOCK_COMMENT -> {
                    final String defect = unterminatedBlockCommentDefect(expr.literal());
                    // The marker message ends in "\#{", so a comma keeps the clause suffix readable.
                    throw new IllegalArgumentException("Condition " + describeForMessage(cond) + " contains " + defect
                            + (defect.endsWith("{") ? ", and" : " and") + " cannot be wrapped in a clause");
                }
                default -> throw new IllegalArgumentException("Condition " + describeForMessage(cond) + " cannot be nested inside a clause"
                    // A subclass can be rejected for its operator alone, whatever its text says.
                        + (expr.operator() == Operator.EMPTY
                                ? ": a raw expression must not begin with a clause or join keyword; pass only the clause body to the"
                                        + " method or constructor for that clause"
                                : ""));
            }
        }

        if (containsNonPredicateComponent(cond)) {
            // Operator.EMPTY renders as "", so an SqlExpression or SubQuery operand would otherwise produce
            // "Condition with operator '' cannot be nested inside a clause". Describe the condition itself.
            throw new IllegalArgumentException("Condition " + describeForMessage(cond) + " cannot be nested inside a clause");
        }

        return cond;
    }

    /**
     * Checks the captured operand before a criteria object is published or a query is rendered.
     * Subclasses can override {@link #condition()} or change a predicate after construction.
     *
     * @param operator the captured clause operator that will be rendered
     * @param current the operand that will be used, read once by the caller
     * @return the validated operand
     * @throws IllegalArgumentException if {@code operator} is {@code null}, is not a clause operator, or is a JOIN operator;
     *         if {@code current} is {@code null} or is a cyclic condition tree; if a set operation does not wrap an initialized {@link SubQuery}; if
     *         {@code current} is or contains a non-predicate component; or if {@code current} is a {@link SqlExpression} that
     *         starts with a clause keyword or {@code ON}/{@code USING}, has no SQL tokens, or has an unterminated block comment,
     *         a MySQL executable comment hiding a delimiter, or an ambiguous MyBatis {@code #{...}} marker (or escaped <code>\#{</code>).
     *         A raw sort or grouping list with an empty item is also rejected
     */
    @Internal
    public final Condition validateCurrentOperand(final Operator operator, final Condition current) {
        if (validatedOperand && operator != null && current != null && operator == this.operator && current == super.condition()
                && hasStablePredicateShape(current)) {
            return current;
        }
        return validateClauseOperand(operator, current);
    }
}
