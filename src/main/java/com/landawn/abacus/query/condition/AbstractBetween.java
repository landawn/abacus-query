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

import java.util.ArrayList;
import java.util.List;

import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Abstract base class for BETWEEN and NOT BETWEEN conditions in SQL queries.
 * This class provides all shared implementation for range-based conditions,
 * similar to how {@link Binary} serves as the base for {@link Equal}, {@link NotEqual}, etc.
 *
 * <p>The only difference between {@link Between} and {@link NotBetween} is the operator
 * ({@code BETWEEN} vs {@code NOT BETWEEN}). All fields, getters, and methods
 * for parameters, string rendering, hashing, and equality are identical.</p>
 *
 * <p>Arrays, {@link java.util.Date} values, and {@link java.util.Calendar} values are snapshotted
 * on construction and defensively copied when exposed. Other application-defined mutable bounds
 * are retained by reference; callers must not mutate them while the condition is in use.</p>
 *
 * @see Between
 * @see NotBetween
 * @see ComposableCondition
 */
public abstract class AbstractBetween extends ComposableCondition {

    /**
     * The property/column name checked by this condition.
     * It is {@code null} only for an uninitialized instance created by a serialization
     * framework like Kryo.
     */
    final String propName;

    /**
     * The lower bound of the range; inclusive for {@code BETWEEN}, and the lower edge of the
     * excluded range for {@code NOT_BETWEEN}. May be a non-null literal value, a
     * {@link SqlExpression}, or a scalar {@link SubQuery}.
     */
    private final Object minValue;

    /**
     * The upper bound of the range; inclusive for {@code BETWEEN}, and the upper edge of the
     * excluded range for {@code NOT_BETWEEN}. May be a non-null literal value, a
     * {@link SqlExpression}, or a scalar {@link SubQuery}.
     */
    private final Object maxValue;

    /**
     * Whether {@link #parameters()} must rebuild its result on every call. Arrays, dates, calendars and
     * nested conditions that supply parameters require defensive copies. All {@link SqlExpression}
     * instances, including subclasses, have an empty parameter list. The bounds are immutable after
     * construction, so this decision is made once.
     */
    private final boolean rebuildParametersPerCall;

    /** Lazily memoized parameters (performance only; unused when {@link #rebuildParametersPerCall} is {@code true}). */
    private transient volatile ImmutableList<Object> cachedParameters;

    /**
     * Default constructor for serialization frameworks like Kryo.
     */
    AbstractBetween() {
        propName = null;
        minValue = null;
        maxValue = null;
        rebuildParametersPerCall = false;
    }

    /**
     * Creates a new BETWEEN or NOT BETWEEN condition.
     * A structured subquery bound with a known, non-wildcard projection must select exactly one column;
     * raw SQL and wildcard projection arity are left to the database.
     * The minimum bound is fully validated before the maximum bound.
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param operator the operator ({@link Operator#BETWEEN} or {@link Operator#NOT_BETWEEN})
     * @param minValue the lower bound of the range; inclusive for {@code BETWEEN}, and the lower edge of the
     *                 excluded range for {@code NOT_BETWEEN} (values strictly below it match); may be a
     *                 non-null literal value, an explicit {@link SqlExpression}, or a scalar
     *                 {@link SubQuery} whose parameters will be spliced into {@link #parameters()}
     * @param maxValue the upper bound of the range; inclusive for {@code BETWEEN}, and the upper edge of the
     *                 excluded range for {@code NOT_BETWEEN} (values strictly above it match); may be a
     *                 non-null literal value, an explicit {@link SqlExpression}, or a scalar
     *                 {@link SubQuery} whose parameters will be spliced into {@link #parameters()}
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is neither {@link Operator#BETWEEN} nor {@link Operator#NOT_BETWEEN},
     *                                  if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *                                  if either bound is {@code null}, a {@link NamedProperty}, an ordinary predicate or query clause,
     *                                  a {@link SqlExpression} with no SQL tokens, that starts with a recognized clause (such as {@code WHERE})
     *                                  or {@code ON}/{@code USING}, or that contains an unterminated block comment, an ambiguous MyBatis {@code #{...}}
     *                                  marker (or escaped <code>\#{</code>), or a MySQL executable comment hiding a delimiter, an {@link All}, {@link Any}, or {@link Some}
     *                                  quantified operand, an uninitialized {@link SubQuery} or a structured {@link SubQuery} with a known, non-wildcard
     *                                  projection with a column count other than one, or if either bound is a cyclic object array
     */
    protected AbstractBetween(final String propName, final Operator operator, final Object minValue, final Object maxValue) {
        super(validateOperator(operator));

        checkPropName(propName);
        N.checkArgNotNull(minValue, cs.minValue);
        validateNonQuantifiedValueOperand(minValue, cs.minValue);
        final Object minValueSnapshot = snapshotOperand(minValue);

        N.checkArgNotNull(maxValue, cs.maxValue);
        validateNonQuantifiedValueOperand(maxValue, cs.maxValue);
        final Object maxValueSnapshot = snapshotOperand(maxValue);

        this.propName = propName;
        this.minValue = minValueSnapshot;
        this.maxValue = maxValueSnapshot;
        this.rebuildParametersPerCall = requiresPerCallParameters(this.minValue) || requiresPerCallParameters(this.maxValue);
    }

    /**
     * Detects whether returning a memoized parameter list would expose a known mutable value: an array,
     * {@code Date} or {@code Calendar} bound, or a nested {@link Condition} whose spliced-in parameters may
     * themselves be per-call defensive copies (excluding {@link SqlExpression}, whose final {@code parameters()} is always
     * empty, subclasses included). Evaluated once at construction into {@link #rebuildParametersPerCall}.
     */
    private static boolean requiresPerCallParameters(final Object bound) {
        return isSnapshotMutableValue(bound) || (bound instanceof Condition && !(bound instanceof SqlExpression));
    }

    /**
     * Validates the operator used by a range condition.
     *
     * @param operator the range operator to validate
     * @return the validated operator
     * @throws IllegalArgumentException if {@code operator} is null or is neither BETWEEN nor NOT_BETWEEN
     */
    private static Operator validateOperator(final Operator operator) {
        N.checkArgNotNull(operator, cs.operator);

        if (operator != Operator.BETWEEN && operator != Operator.NOT_BETWEEN) {
            throw new IllegalArgumentException("Only BETWEEN and NOT_BETWEEN are supported: " + operator);
        }

        return operator;
    }

    /**
     * Returns the property name being checked in this BETWEEN or NOT BETWEEN condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Between between = new Between("age", 18, 65);
     * String prop = between.propName();   // "age"
     * }</pre>
     *
     * @return the property name, or {@code null} for an uninitialized serialization-framework instance
     */
    public String propName() {
        return propName;
    }

    /**
     * Returns the lower bound of the range without an unchecked generic cast. For {@link Between} this is the
     * inclusive lower bound; for {@link NotBetween} this is the lower bound of the excluded range.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Between between = new Between("age", 18, 65);
     * Object min = between.minValue();   // 18
     * }</pre>
     *
     * @return the configured minimum value, which may be a literal, a {@link SqlExpression}, or a
     *         scalar {@link SubQuery}; known mutable JDK values are returned as defensive copies;
     *         {@code null} is returned only for an uninitialized serialization-framework instance
     * @see #minValueAs(Class)
     */
    public Object minValue() {
        return snapshotMutableValue(minValue);
    }

    /**
     * Returns the lower bound of the range converted to {@code valueType} via {@link N#convert(Object, Class)}.
     *
     * <p>If the stored bound is already an instance of {@code valueType}, it is returned directly (with
     * known mutable JDK values defensively copied). If the stored bound is {@code null} (an uninitialized
     * serialization-framework instance), the default value of {@code valueType} is returned ({@code null} for
     * reference types, or {@code 0}/{@code false}/etc. for primitive types).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Between between = new Between("age", 18, 65);
     * Integer min = between.minValueAs(Integer.class);   // 18
     * Long minLong = between.minValueAs(Long.class);     // 18L
     * String minStr = between.minValueAs(String.class);  // "18"
     * }</pre>
     *
     * @param <T> the target type of the minimum value
     * @param valueType the target class to convert the minimum value to (must not be {@code null})
     * @return the minimum value converted to {@code valueType}, or the default value of {@code valueType}
     *         for an uninitialized instance; known mutable JDK values are returned as defensive copies
     * @throws IllegalArgumentException if {@code valueType} is {@code null} or the minimum value cannot be converted to {@code valueType}
     * @throws NumberFormatException if the minimum value cannot be parsed into a numeric {@code valueType}
     * @see #minValue()
     * @see N#convert(Object, Class)
     */
    public <T> T minValueAs(final Class<T> valueType) {
        N.checkArgNotNull(valueType, cs.valueType);
        return N.convert(snapshotMutableValue(minValue), valueType);
    }

    /**
     * Returns the upper bound of the range without an unchecked generic cast. For {@link Between} this is the
     * inclusive upper bound; for {@link NotBetween} this is the upper bound of the excluded range.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Between between = new Between("age", 18, 65);
     * Object max = between.maxValue();   // 65
     * }</pre>
     *
     * @return the configured maximum value, which may be a literal, a {@link SqlExpression}, or a
     *         scalar {@link SubQuery}; known mutable JDK values are returned as defensive copies;
     *         {@code null} is returned only for an uninitialized serialization-framework instance
     * @see #maxValueAs(Class)
     */
    public Object maxValue() {
        return snapshotMutableValue(maxValue);
    }

    /**
     * Returns the upper bound of the range converted to {@code valueType} via {@link N#convert(Object, Class)}.
     *
     * <p>If the stored bound is already an instance of {@code valueType}, it is returned directly (with
     * known mutable JDK values defensively copied). If the stored bound is {@code null} (an uninitialized
     * serialization-framework instance), the default value of {@code valueType} is returned ({@code null} for
     * reference types, or {@code 0}/{@code false}/etc. for primitive types).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Between between = new Between("age", 18, 65);
     * Integer max = between.maxValueAs(Integer.class);   // 65
     * Long maxLong = between.maxValueAs(Long.class);     // 65L
     * String maxStr = between.maxValueAs(String.class);  // "65"
     * }</pre>
     *
     * @param <T> the target type of the maximum value
     * @param valueType the target class to convert the maximum value to (must not be {@code null})
     * @return the maximum value converted to {@code valueType}, or the default value of {@code valueType}
     *         for an uninitialized instance; known mutable JDK values are returned as defensive copies
     * @throws IllegalArgumentException if {@code valueType} is {@code null} or the maximum value cannot be converted to {@code valueType}
     * @throws NumberFormatException if the maximum value cannot be parsed into a numeric {@code valueType}
     * @see #maxValue()
     * @see N#convert(Object, Class)
     */
    public <T> T maxValueAs(final Class<T> valueType) {
        N.checkArgNotNull(valueType, cs.valueType);
        return N.convert(snapshotMutableValue(maxValue), valueType);
    }

    /**
     * Returns the parameters for this condition.
     * Returns a list containing the minimum and maximum values in that order.
     * If either bound is a {@link Condition} (typically a {@link SubQuery}), its parameters are
     * spliced in place of the bound itself.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Literal bounds -> [min, max]
     * Between between = new Between("age", 18, 65);
     * List<Object> p1 = between.parameters();   // [18, 65]
     *
     * // A Condition bound has its parameters spliced in
     * SubQuery sub = Filters.subQuery("config", Arrays.asList("minAge"), Filters.eq("active", true));
     * Between subBound = new Between("age", sub, 65);
     * List<Object> p2 = subBound.parameters();   // [true, 65]
     * }</pre>
     *
     * <p>The result is memoized only when each bound is a plain scalar (neither an array, {@code Date},
     * {@code Calendar} nor a nested {@link Condition}) or a {@link SqlExpression} (subclasses included).
     * For any other bound, a fresh list is built on every call, holding fresh defensive copies of any
     * array/{@code Date}/{@code Calendar} values (including those spliced in from a nested condition).
     * Mutating one of these defensive copies does not affect this condition or a later call; other
     * application-defined mutable values remain shared by reference.</p>
     *
     * @return an immutable list containing {@code [minValue, maxValue]}, or their respective
     *         parameters spliced in where a bound is itself a {@link Condition}, or an empty immutable
     *         list for an uninitialized instance; known mutable JDK bounds are returned as defensive copies
     */
    @Override
    public ImmutableList<Object> parameters() {
        // Check operator() and bounds before cachedParameters so a subclass toggling operator()
        // stays consistent with appendParametersTo() and never returns stale memoized values.
        if (operator() == null || minValue == null || maxValue == null) {
            return ImmutableList.empty();
        }

        if (rebuildParametersPerCall) {
            return computeParameters();
        }

        ImmutableList<Object> result = cachedParameters;

        if (result == null) {
            result = computeParameters();
            cachedParameters = result;
        }

        return result;
    }

    /**
     * Appends this range condition's bound parameters ({@code minValue}, then {@code maxValue}) to
     * {@code out}, recursing into nested condition bounds via {@link #appendParametersOf(Condition, List)}.
     * Uninitialized deserialization instances (missing operator or bounds) append nothing.
     *
     * @param out the list to append to (must not be {@code null})
     */
    @Override
    protected void appendParametersTo(final List<Object> out) {
        // Uninitialized deserialization instances (or subclasses overriding operator() on one) have no valid bounds.
        if (operator() == null || minValue == null || maxValue == null) {
            return;
        }

        if (!rebuildParametersPerCall && !(minValue instanceof Condition) && !(maxValue instanceof Condition)) {
            out.add(minValue);
            out.add(maxValue);
            return;
        }

        appendBoundsParameters(out);
    }

    private ImmutableList<Object> computeParameters() {
        if (!rebuildParametersPerCall) {
            // When !rebuildParametersPerCall, any Condition bound is a parameterless SqlExpression.
            final boolean minExpr = minValue instanceof SqlExpression;
            final boolean maxExpr = maxValue instanceof SqlExpression;
            if (minExpr && maxExpr) {
                return ImmutableList.empty();
            }
            if (minExpr) {
                return ImmutableList.of(maxValue);
            }
            if (maxExpr) {
                return ImmutableList.of(minValue);
            }
            return ImmutableList.of(minValue, maxValue);
        }

        final List<Object> parameters = new ArrayList<>(2);
        appendBoundsParameters(parameters);

        return parameters.isEmpty() ? ImmutableList.empty() : ImmutableList.wrap(parameters);
    }

    private void appendBoundsParameters(final List<Object> out) {
        if (minValue instanceof Condition) {
            appendParametersOf((Condition) minValue, out);
        } else {
            out.add(snapshotMutableValue(minValue));
        }

        if (maxValue instanceof Condition) {
            appendParametersOf((Condition) maxValue, out);
        } else {
            out.add(snapshotMutableValue(maxValue));
        }
    }

    /**
     * Converts this condition to its SQL representation.
     * The format is: {@code propertyName BETWEEN minValue AND maxValue}
     * (or {@code NOT BETWEEN} for {@link NotBetween}).
     * If the operator is {@code null} (only possible for an uninitialized instance), the literal
     * {@code "null"} is rendered in place of the operator.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Numeric bounds are unquoted
     * Between between = new Between("age", 18, 65);
     * String s1 = between.toSql(NamingPolicy.NO_CHANGE);   // "age BETWEEN 18 AND 65"
     *
     * // NotBetween uses the NOT BETWEEN operator
     * NotBetween nb = new NotBetween("age", 18, 65);
     * String s2 = nb.toSql(NamingPolicy.NO_CHANGE);   // "age NOT BETWEEN 18 AND 65"
     *
     * // String bounds are single-quoted; a null naming policy uses NO_CHANGE
     * Between str = new Between("name", "A", "M");
     * String s3 = str.toSql(null);   // "name BETWEEN 'A' AND 'M'"
     * }</pre>
     *
     * @param namingPolicy the naming policy to apply to the property name (an expression property name is converted as
     *                     {@link QueryUtil#convertPropName(String, NamingPolicy)} describes) and to any nested
     *                     {@link SqlExpression} or {@link SubQuery} bounds;
     *                     if {@code null}, {@link com.landawn.abacus.util.NamingPolicy#NO_CHANGE} is used
     * @return a SQL representation of this condition
     * @throws IllegalArgumentException if either bound is a {@code NaN} or infinite {@link Float}/{@link Double},
     *                                  or a {@link Number} whose text is not a valid numeric literal, or if a
     *                                  {@link SubQuery} bound cannot be rendered, as documented for
     *                                  {@link SubQuery#toSql(NamingPolicy)}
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
        final String opStr = op == null ? Strings.NULL : op.toString();

        final String propSql = QueryUtil.terminateLineComment(String.valueOf(QueryUtil.convertPropName(propName(), effectiveNamingPolicy)));
        final String minSql = formatParameter(minValue, effectiveNamingPolicy);
        final String maxSql = formatParameter(maxValue, effectiveNamingPolicy);

        return propSql + SK._SPACE + opStr + SK._SPACE + minSql + SK._SPACE + SK.AND + SK._SPACE + maxSql;
    }

    /**
     * Returns the hash code of this condition.
     * The value is recomputed on every call because application-defined mutable bounds are retained
     * by reference. Arrays, dates, and calendars cannot be mutated through this condition because
     * they are snapshotted and defensively copied.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Same property/operator/bounds -> equal hash codes
     * Between a = new Between("age", 18, 65);
     * Between b = new Between("age", 18, 65);
     * boolean same = a.hashCode() == b.hashCode();   // true
     * }</pre>
     *
     * @return hash code based on property name, operator, and range values
     */
    @Override
    public int hashCode() {
        final String name = propName();
        final Operator op = operator();
        int h = 17;
        h = (h * 31) + ((name == null) ? 0 : name.hashCode());
        h = (h * 31) + ((op == null) ? 0 : op.hashCode());
        h = (h * 31) + operandHash(minValue, 0);
        h = (h * 31) + operandHash(maxValue, 0);

        return h;
    }

    /**
     * Checks if this condition is equal to another object.
     * Two conditions are equal if they have the exact same runtime class, property name,
     * operator, minValue, and maxValue. Array bounds are compared and hashed by content,
     * including nested arrays.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Between a = new Between("age", 18, 65);
     * Between b = new Between("age", 18, 65);
     * boolean eq = a.equals(b);   // true
     *
     * // Different upper bound -> not equal
     * boolean neMax = a.equals(new Between("age", 18, 99));   // false
     *
     * // Different operator (BETWEEN vs NOT BETWEEN) -> not equal
     * boolean neOp = a.equals(new NotBetween("age", 18, 65));   // false
     *
     * // Non-AbstractBetween object -> not equal
     * boolean neType = a.equals("age");   // false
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

        final AbstractBetween other = (AbstractBetween) obj;
        return N.equals(propName(), other.propName()) && N.equals(operator(), other.operator()) && sameOperand(minValue, other.minValue, 0)
                && sameOperand(maxValue, other.maxValue, 0);
    }
}
