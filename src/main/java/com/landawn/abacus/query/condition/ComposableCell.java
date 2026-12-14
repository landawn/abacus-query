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

import java.util.List;

import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * A composable variant of {@link Cell} that supports logical composition via AND/OR/NOT/XOR operations.
 * Like Cell, it wraps another condition with an operator, but extends {@link ComposableCondition}
 * instead of {@link AbstractCondition}, enabling logical composition with other conditions.
 * Unlike {@link Cell}, the wrapped condition is always enclosed in parentheses in the rendered output:
 * {@code OPERATOR (cond)}.
 *
 * <p>Concrete subclasses include {@link Not}, {@link Exists}, {@link NotExists}, {@link All}, {@link Any},
 * and {@link Some}.</p>
 *
 * <p><b>&#9888;&#65039;</b> {@link All}, {@link Any}, and {@link Some} are quantified right-hand operands and
 * cannot themselves be combined as boolean predicates.</p>
 *
 * @see Cell
 * @see ComposableCondition
 * @see Not
 * @see Exists
 * @see NotExists
 */
public abstract class ComposableCell extends ComposableCondition {

    /**
     * The wrapped condition. This field is immutable once set in the constructor.
     * The bundled subclasses read it through {@link #condition()}. Typed accessors such as
     * {@link All#subQuery()} check the returned operand before casting it.
     */
    private final Condition condition;

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized ComposableCell instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    ComposableCell() {
        this.condition = null;
    }

    /**
     * Creates a new {@code ComposableCell} with the specified operator and condition.
     *
     * <p>This constructor is typically invoked by subclass constructors such as
     * {@link Not}, {@link Exists}, {@link NotExists}, {@link All}, {@link Any}, and {@link Some}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Subclasses pass a fixed operator; the rendered form is "OPERATOR (condition)"
     * ComposableCell not = new Not(Filters.eq("status", "active"));
     * // not.toString() returns "NOT (status = 'active')"
     *
     * ComposableCell exists = new Exists(Filters.subQuery("SELECT id FROM orders"));
     * // exists.toString() returns "EXISTS (SELECT id FROM orders)"
     *
     * // Edge: a null condition is rejected
     * ComposableCell bad = new Not((Condition) null);   // throws IllegalArgumentException
     *
     * // Edge: an uninitialized instance (null operator) renders the literal "null" for the operator
     * }</pre>
     *
     * @param operator the operator to apply to the condition (must not be {@code null})
     * @param condition the condition to wrap (must not be {@code null}); for an {@code ALL},
     *                  {@code ANY}, or {@code SOME} operator this must be a {@link SubQuery} whose
     *                  known, non-wildcard structured projection contains exactly one column;
     *                  raw SQL and wildcard projection arity are left to the database
     * @throws IllegalArgumentException if {@code operator} or {@code condition} is {@code null}, or if a quantified
     *                                  operator does not wrap a {@link SubQuery}, or its known, non-wildcard projection
     *                                  contains a number of columns other than one
     */
    protected ComposableCell(final Operator operator, final Condition condition) {
        super(operator);
        this.condition = validateWrappedCondition(operator, condition);
    }

    /**
     * Validates the condition a {@code ComposableCell} is about to wrap: it must be non-{@code null}, and for a
     * quantified {@code ALL}/{@code ANY}/{@code SOME} operator it must additionally be a {@link SubQuery} whose
     * known, non-wildcard structured projection selects exactly one column.
     *
     * @param operator the operator this cell applies to the wrapped condition (may be {@code null})
     * @param condition the condition to wrap
     * @return the validated condition
     * @throws IllegalArgumentException if {@code condition} is {@code null}, or if {@code operator} is
     *         {@code ALL}, {@code ANY}, or {@code SOME} and {@code condition} is not a {@link SubQuery},
     *         or its known, non-wildcard projection contains a number of columns other than one
     */
    private static Condition validateWrappedCondition(final Operator operator, final Condition condition) {
        N.checkArgNotNull(condition, cs.condition);

        if (isQuantifiedSubQueryOperator(operator)) {
            if (!(condition instanceof SubQuery) || condition.operator() == null) {
                throw new IllegalArgumentException(operator + " must wrap an initialized SubQuery");
            }

            validateSubQuerySelectArity(1, (SubQuery) condition);
        }

        return condition;
    }

    /**
     * Returns the wrapped condition.
     * Callers that need a more specific subtype must cast explicitly.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Condition eq = Filters.equal("status", "active");
     * Not notCond = new Not(eq);
     * Equal inner = (Equal) notCond.condition();
     * // inner.toString() returns "status = 'active'"
     *
     * SubQuery sub = Filters.subQuery("SELECT id FROM orders");
     * Exists exists = new Exists(sub);
     * Condition c = exists.condition();
     * // c == sub (the same wrapped SubQuery is returned)
     *
     * // Edge: the wrapped condition is returned as-is; an incompatible cast fails
     * Like bad = (Like) notCond.condition();   // throws ClassCastException
     * }</pre>
     *
     * @return the wrapped condition; never {@code null} for instances created via the protected
     *         constructor, but may be {@code null} for uninitialized instances produced by the
     *         package-private default constructor (e.g., during Kryo deserialization)
     */
    public Condition condition() {
        return condition;
    }

    /**
     * Returns the parameters from the wrapped condition.
     * This method delegates to the wrapped condition's parameters method on every call (the result is
     * not memoized here), so mutable parameter values such as arrays are defensively copied per caller
     * exactly as the wrapped condition does.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Not not = new Not(Filters.between("age", 18, 65));
     * not.parameters();          // returns [18, 65]
     *
     * Not single = new Not(Filters.eq("active", true));
     * single.parameters();       // returns [true]
     *
     * // Edge: a wrapped SubQuery with no bound parameters yields an empty list
     * Exists exists = new Exists(Filters.subQuery("SELECT 1"));
     * exists.parameters();       // returns [] (empty, immutable)
     *
     * // Edge: the returned list reflects the wrapped condition only and is immutable
     * }</pre>
     *
     * @return an immutable list of parameters from the wrapped condition, or an empty immutable list if no condition is set
     */
    @Override
    public ImmutableList<Object> parameters() {
        final Condition cond = Not.unwrap(condition());
        return (cond == null) ? ImmutableList.empty() : cond.parameters();
    }

    /**
     * Appends the wrapped condition's parameters to the supplied list, recursing through
     * {@link AbstractCondition#appendParametersTo(List)} so a nested composite shares the caller's list.
     *
     * @param out the list to append to (must not be {@code null})
     */
    @Override
    protected void appendParametersTo(final List<Object> out) {
        appendParametersOf(Not.unwrap(condition()), out);
    }

    /**
     * Converts this {@code ComposableCell} to its SQL representation using the specified naming policy.
     * The output format is: {@code OPERATOR (condition_string)}
     * (the inner condition is always enclosed in parentheses).
     * If the operator is {@code null} (only possible for an uninitialized instance), the literal
     * {@code "null"} is rendered in place of the operator.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Not not = new Not(Filters.eq("status", "active"));
     * not.toSql(NamingPolicy.NO_CHANGE);   // returns "NOT (status = 'active')"
     *
     * Exists exists = new Exists(Filters.subQuery("SELECT 1"));
     * exists.toSql(NamingPolicy.NO_CHANGE); // returns "EXISTS (SELECT 1)"
     *
     * // Edge: naming policy rewrites property names in the wrapped condition
     * Not w = new Not(Filters.eq("firstName", "John"));
     * w.toSql(NamingPolicy.SNAKE_CASE);    // returns "NOT (first_name = 'John')"
     *
     * // Edge: a null naming policy falls back to NO_CHANGE; an uninitialized
     * // instance (null operator) renders the literal "null" for the operator
     * }</pre>
     *
     * @param namingPolicy the naming policy to apply to property names within the wrapped condition;
     *                     if {@code null}, {@link com.landawn.abacus.util.NamingPolicy#NO_CHANGE} is used
     * @return a SQL representation of this ComposableCell
     * @throws IllegalArgumentException if rendering the wrapped condition rejects one of its values (for example a
     *                                  {@code NaN} or infinite {@link Float}/{@link Double}), or if a wrapped
     *                                  {@link SubQuery} cannot be rendered, as documented for {@link SubQuery#toSql(NamingPolicy)}
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        return toSqlWithOperator(namingPolicy, operator());
    }

    @Override
    final String toSqlWithOperator(final NamingPolicy namingPolicy, final Operator op) {
        final NamingPolicy effectiveNamingPolicy = namingPolicy == null ? NamingPolicy.NO_CHANGE : namingPolicy;
        final Condition cond = condition();
        final String conditionString = cond == null ? "" : QueryUtil.terminateLineComment(String.valueOf(cond.toSql(effectiveNamingPolicy)));
        final String opStr = op == null ? Strings.NULL : op.toString();
        return opStr + SK._SPACE + SK._PARENTHESIS_L + conditionString + SK._PARENTHESIS_R;
    }

    /**
     * Returns the hash code of this ComposableCell, based on the operator and wrapped condition.
     * It is recomputed on every call because a wrapped condition may retain and expose mutable
     * parameter values; memoizing its hash could make equal cells report different hash codes after
     * such a value is mutated.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Not a = new Not(Filters.eq("status", "active"));
     * Not b = new Not(Filters.eq("status", "active"));
     * boolean sameHash = a.hashCode() == b.hashCode();   // true (same operator and condition)
     * }</pre>
     *
     * @return hash code based on operator and wrapped condition
     */
    @Override
    public int hashCode() {
        final Operator op = operator();
        final Condition cond = condition();
        int h = 17;
        h = (h * 31) + ((op == null) ? 0 : op.hashCode());
        h = (h * 31) + ((cond == null) ? 0 : cond.hashCode());

        return h == 0 ? 1 : h;
    }

    /**
     * Checks if this ComposableCell is equal to another object.
     * Two ComposableCells are equal if they are of the same runtime class and have the same
     * operator and wrapped condition. Different concrete subclasses of {@code ComposableCell}
     * are never equal, even when their operator and wrapped condition are equal.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Not a = new Not(Filters.eq("status", "active"));
     * Not b = new Not(Filters.eq("status", "active"));
     * a.equals(b);    // returns true
     *
     * // Edge: different wrapped condition -> not equal
     * Not c = new Not(Filters.eq("status", "inactive"));
     * a.equals(c);    // returns false
     *
     * // Edge: different concrete subclass -> never equal, even with equal operator/condition
     * SubQuery sub = Filters.subQuery("SELECT 1");
     * Exists exists = new Exists(sub);
     * NotExists notExists = new NotExists(sub);
     * exists.equals(notExists);   // returns false
     *
     * a.equals(null); // returns false
     * }</pre>
     *
     * @param obj the object to compare with
     * @return {@code true} if the objects are equal, {@code false} otherwise
     */
    @Override
    public boolean equals(final Object obj) {
        if (this == obj) {
            return true;
        }

        if (obj == null || getClass() != obj.getClass()) {
            return false;
        }

        final ComposableCell other = (ComposableCell) obj;
        return N.equals(operator(), other.operator()) && N.equals(condition(), other.condition());
    }
}
