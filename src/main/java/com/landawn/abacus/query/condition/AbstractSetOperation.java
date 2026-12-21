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

import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.N;

/**
 * Abstract base class for SQL set-operation clauses ({@link Union}, {@link UnionAll},
 * {@link Intersect}, {@link Except}, and {@link Minus}).
 *
 * <p>Each concrete subclass combines the enclosing query with a single {@link SubQuery}
 * operand using its fixed set operator.</p>
 *
 * @see Union
 * @see UnionAll
 * @see Intersect
 * @see Except
 * @see Minus
 * @see Clause
 * @see SubQuery
 */
public abstract class AbstractSetOperation extends Clause {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized instance and should not be used directly
     * in application code.
     */
    AbstractSetOperation() {
    }

    /**
     * Creates a new set-operation clause with the specified set operator and subquery.
     *
     * @param operator the set operator ({@link Operator#UNION}, {@link Operator#UNION_ALL},
     *                 {@link Operator#INTERSECT}, {@link Operator#EXCEPT}, or {@link Operator#MINUS})
     * @param subQuery the subquery operand (must not be {@code null} or uninitialized)
     * @throws IllegalArgumentException if {@code operator} is {@code null} or not a set operator,
     *                                  or if {@code subQuery} is {@code null} or reports a {@code null} operator
     */
    protected AbstractSetOperation(final Operator operator, final SubQuery subQuery) {
        super(validateSetOperator(operator), checkSubQuery(subQuery), true);
    }

    private static Operator validateSetOperator(final Operator operator) {
        N.checkArgNotNull(operator, cs.operator);

        if (!isSetOperation(operator)) {
            throw new IllegalArgumentException("Set-operation operator must be UNION, UNION ALL, INTERSECT, EXCEPT, or MINUS, but was: " + operator);
        }

        return operator;
    }

    /**
     * Returns the subquery used by this set-operation clause.
     *
     * @return the {@link SubQuery} supplied at construction time, or {@code null} for an uninitialized
     *         serialization-framework instance
     * @throws IllegalArgumentException if an overridden {@link #condition()} returns a non-subquery operand
     */
    public SubQuery subQuery() {
        return asSubQuery(condition(), operator());
    }
}
