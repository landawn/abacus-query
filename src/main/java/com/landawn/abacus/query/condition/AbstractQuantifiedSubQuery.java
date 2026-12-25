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

import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Abstract base class for SQL quantified subquery operands ({@link All}, {@link Any}, and {@link Some}).
 *
 * <p>A quantified subquery operand appears only on the right-hand side of a scalar comparison
 * ({@code column op ALL/ANY/SOME (subquery)}) and is not a standalone boolean predicate. Extending
 * {@link Cell} rather than {@link ComposableCell} enforces that distinction at compile time so
 * invalid compositions such as {@code all.and(...)} cannot be written.</p>
 *
 * <p>Unlike a plain {@link Cell}, rendering encloses the wrapped subquery in parentheses:
 * {@code OPERATOR (subquery)}.</p>
 *
 * @see All
 * @see Any
 * @see Some
 * @see SubQuery
 * @see Cell
 */
public abstract class AbstractQuantifiedSubQuery extends Cell {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized instance and should not be used directly
     * in application code.
     */
    AbstractQuantifiedSubQuery() {
    }

    /**
     * Creates a new quantified subquery operand with the specified operator and single-column subquery.
     *
     * @param operator the quantified operator ({@link Operator#ALL}, {@link Operator#ANY}, or {@link Operator#SOME})
     * @param subQuery the non-null subquery whose known, non-wildcard projection selects exactly one column
     * @throws IllegalArgumentException if {@code operator} is {@code null} or not a quantified operator, or if
     *                                  {@code subQuery} is {@code null}, reports a {@code null} operator, or is a
     *                                  structured subquery with a known, non-wildcard projection arity other than one
     */
    protected AbstractQuantifiedSubQuery(final Operator operator, final SubQuery subQuery) {
        super(validateQuantifiedOperator(operator), validateQuantifiedSubQuery(subQuery));
    }

    private static Operator validateQuantifiedOperator(final Operator operator) {
        N.checkArgNotNull(operator, cs.operator);

        if (!isQuantifiedSubQueryOperator(operator)) {
            throw new IllegalArgumentException("Quantified subquery operator must be ALL, ANY, or SOME, but was: " + operator);
        }

        return operator;
    }

    private static SubQuery validateQuantifiedSubQuery(final SubQuery subQuery) {
        validateSubQuerySelectArity(1, subQuery);
        return subQuery;
    }

    /**
     * Returns the wrapped subquery.
     *
     * @return the {@link SubQuery} supplied at construction time, or {@code null} for an uninitialized
     *         serialization-framework instance
     * @throws IllegalArgumentException if an overridden {@link #condition()} returns a non-subquery operand
     */
    public SubQuery subQuery() {
        return asSubQuery(condition(), operator());
    }

    /**
     * Converts this quantified subquery operand to its SQL representation using the specified naming policy.
     * The output format is {@code OPERATOR (subquery)} (always parenthesized). For an uninitialized
     * serialization-framework instance with a {@code null} operator and {@code null} subquery, this
     * renders {@code "null ()"}.
     *
     * @param namingPolicy the naming policy to apply to property names within the wrapped subquery;
     *                     if {@code null}, {@link NamingPolicy#NO_CHANGE} is used
     * @return a SQL representation of this quantified subquery operand
     * @throws IllegalArgumentException if the wrapped {@link SubQuery} cannot be rendered, as documented for
     *         {@link SubQuery#toSql(NamingPolicy)}
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        final NamingPolicy effectiveNamingPolicy = namingPolicy == null ? NamingPolicy.NO_CHANGE : namingPolicy;
        final Condition cond = condition();
        final String conditionString = cond == null ? "" : QueryUtil.terminateLineComment(String.valueOf(cond.toSql(effectiveNamingPolicy)));
        final Operator op = operator();
        final String opStr = op == null ? Strings.NULL : op.toString();
        return opStr + SK._SPACE + SK._PARENTHESIS_L + conditionString + SK._PARENTHESIS_R;
    }
}
