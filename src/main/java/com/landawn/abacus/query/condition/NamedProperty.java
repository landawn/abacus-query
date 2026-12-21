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
import java.util.Collection;
import java.util.List;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Strings;

/**
 * A utility class that provides a fluent API for creating SQL conditions based on a property name.
 * Instances are lightweight value objects compared by property name; {@link #of(String)} is equivalent to
 * {@link #NamedProperty(String) new NamedProperty(name)} and does not cache instances.
 *
 * <p>NamedProperty simplifies the creation of various SQL conditions by providing convenient
 * methods that automatically include the property name. Instead of repeatedly specifying the
 * property name in each condition, you create a NamedProperty once and use it to build multiple
 * conditions fluently.</p>
 *
 * <p>Membership methods ({@code in}/{@code notIn}) reject null elements; {@code equalsAny}
 * accepts null elements and creates {@code IS NULL} predicates for them. Pattern helpers such as
 * {@code startsWith}, {@code endsWith}, and {@code contains} add {@code %} wildcards but do not
 * escape {@code %} or {@code _} supplied by the caller; those characters retain SQL LIKE semantics.</p>
 *
 * <p>Use {@link Filters#expr(String)} to refer to another column in a comparison. A {@code NamedProperty}
 * cannot serve as a value. A scalar {@link SqlExpression} must contain SQL tokens, have closed block
 * comments and start without a clause or join connector. Numeric values are retained for binding, including
 * non-finite floating-point values. Rendering an unsupported numeric literal with
 * {@link Condition#toSql(com.landawn.abacus.util.NamingPolicy)} throws {@link IllegalArgumentException}.</p>
 *
 * <p>Key features:</p>
 * <ul>
 *   <li>Fluent API for creating various SQL conditions</li>
 *   <li>Support for generic binary comparisons ({@code binary}) and comparison operators ({@code equal/eq}, {@code notEqual/ne}, {@code greaterThan/gt}, {@code greaterThanOrEqual/ge}, {@code lessThan/lt}, {@code lessThanOrEqual/le}, {@code is}, {@code isNot}), including parameterless {@code ?} placeholder overloads</li>
 *   <li>Support for pattern matching ({@code like}, {@code notLike}, {@code startsWith}, {@code notStartsWith}, {@code endsWith}, {@code notEndsWith}, {@code contains}, {@code notContains})</li>
 *   <li>Support for null, empty, zero, boolean, NaN, and infinity checks ({@code isNull}, {@code isNotNull}, {@code isNullOrEmpty}, {@code isNotNullAndNotEmpty}, {@code isNullOrZero}, {@code isNotNullAndNotZero}, {@code isTrue}, {@code isFalse}, {@code isNotTrue}, {@code isNotFalse}, {@code isNaN}, {@code isNotNaN}, {@code isInfinite}, {@code isNotInfinite})</li>
 *   <li>Support for range operations ({@code between}, {@code notBetween}, {@code gtAndLt}, {@code geAndLt}, {@code geAndLe}, {@code gtAndLe}) and set operations ({@code in}, {@code notIn}), with set operations offering overloads for {@code Object[]}, all eight primitive array types ({@code boolean[]}, {@code char[]}, {@code byte[]}, {@code short[]}, {@code int[]}, {@code long[]}, {@code float[]}, {@code double[]}), {@link Collection}, and {@link SubQuery}</li>
 *   <li>Convenience methods for OR combinations ({@code equalsAny}) with overloads for {@code Object[]}, all eight primitive array types ({@code boolean[]}, {@code char[]}, {@code byte[]}, {@code short[]}, {@code int[]}, {@code long[]}, {@code float[]}, {@code double[]}), and {@link Collection}</li>
 * </ul>
 *
 * <p>Wherever a method documents rejecting text that contains an unterminated block comment, the same check also
 * rejects an ambiguous MyBatis {@code #{...}} marker (whose body holds a quote, comment or escape character) or an
 * escaped <code>\#{</code>, and scalar {@link SqlExpression} operands additionally reject expressions starting with a
 * SQL clause keyword or {@code ON}/{@code USING} connector.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Create a named property
 * NamedProperty age = NamedProperty.of("age");
 * NamedProperty status = NamedProperty.of("status");
 * NamedProperty name = NamedProperty.of("name");
 *
 * // Use it to create various conditions
 * Condition c1 = age.equal(25);                       // age = 25
 * Condition c2 = age.greaterThan(18);                 // age > 18
 * Condition c3 = age.between(20, 30);                 // age BETWEEN 20 AND 30
 * Condition c4 = age.in(Arrays.asList(25, 30, 35));   // age IN (25, 30, 35)
 *
 * // Pattern matching conditions
 * Condition c5 = name.like("John%");     // name LIKE 'John%'
 * Condition c6 = name.startsWith("J");   // name LIKE 'J%'
 * Condition c7 = name.contains("oh");    // name LIKE '%oh%'
 *
 * // Null checks
 * Condition c8 = status.isNotNull();   // status IS NOT NULL
 *
 * // Chain conditions with OR
 * Or orCondition = age.equalsAny(25, 30, 35);   // ((age = 25) OR (age = 30) OR (age = 35))
 *
 * // Combine conditions for complex queries via Filters.and / Filters.or
 * Condition complex = Filters.and(age.greaterThan(18), status.equal("active"));
 * // SQL: ((age > 18) AND (status = 'active'))
 *
 * // Combine multiple conditions for use in a WHERE clause
 * Condition where = Filters.and(age.greaterThanOrEqual(21), status.in("active", "pending"));
 * // SQL: ((age >= 21) AND (status IN ('active', 'pending')))
 * }</pre>
 *
 * @see Condition
 * @see Filters
 */
@Beta
public class NamedProperty {

    /**
     * The property name this NamedProperty is bound to.
     * Set once at construction and used as the property/column name in every condition
     * created by this instance. May be {@code null} only for uninitialized instances produced
     * by the package-private default constructor (e.g., during Kryo deserialization).
     */
    // for Kryo
    final String propName;

    /**
     * Default constructor for serialization frameworks like Kryo.
     */
    NamedProperty() {
        this.propName = null;
    }

    /**
     * Creates a NamedProperty with the specified property name.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty age = new NamedProperty("age");
     * }</pre>
     *
     * @param propName the property name; must not be {@code null}, empty, blank, comment-only, or contain an unterminated block comment or ambiguous MyBatis {@code #{...}} marker
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment or ambiguous MyBatis {@code #{...}} marker
     */
    public NamedProperty(final String propName) {
        AbstractCondition.checkPropName(propName);

        this.propName = propName;
    }

    /**
     * Creates a NamedProperty for the specified property name.
     * Equivalent to {@link #NamedProperty(String) new NamedProperty(propName)}: each call returns a new instance,
     * and instances for the same name are {@linkplain #equals(Object) equal}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty username = NamedProperty.of("username");
     * NamedProperty status = NamedProperty.of("status");
     *
     * // Invalid usage - throws IllegalArgumentException
     * try {
     *     NamedProperty invalid = NamedProperty.of("");
     * } catch (IllegalArgumentException e) {
     *     // Handle empty property name
     * }
     * }</pre>
     *
     * @param propName the property name (must not be {@code null}, empty, blank, comment-only, or contain an unterminated block comment or ambiguous MyBatis {@code #{...}} marker)
     * @return a new NamedProperty instance
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment or ambiguous MyBatis {@code #{...}} marker
     */
    public static NamedProperty of(final String propName) {
        return new NamedProperty(propName);
    }

    /**
     * Returns the property name associated with this NamedProperty.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty age = NamedProperty.of("age");
     * String name = age.propName();   // Returns "age"
     * }</pre>
     *
     * @return the property name, or {@code null} only for an uninitialized instance created by a serialization framework
     */
    public String propName() {
        return propName;
    }

    /**
     * Creates a binary comparison condition for this property with the specified operator and value.
     * Supports any binary comparison operator including ANSI inequality ({@link Operator#NOT_EQUAL_ANSI}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("status").binary(Operator.NOT_EQUAL_ANSI, "deleted");   // status <> 'deleted'
     * NamedProperty.of("price").binary(Operator.GREATER_THAN, 100);            // price > 100
     * }</pre>
     *
     * @param operator the binary comparison operator (must not be {@code null})
     * @param value the value to compare against
     * @return a {@link Binary} condition for this property
     * @throws IllegalArgumentException if {@code operator} is {@code null} or not a valid comparison operator,
     *                                  or if {@code value} is not a valid operand for {@code operator}
     * @see Binary
     * @see Filters#binary(String, Operator, Object)
     */
    public Binary binary(final Operator operator, final Object value) {
        return Filters.binary(propName, operator, value);
    }

    /**
     * Creates a parameterized binary comparison condition ({@code ?} placeholder) for this property with the specified operator.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("price").binary(Operator.GREATER_THAN);   // price > ?
     * }</pre>
     *
     * @param operator the binary comparison operator (must not be {@code null}; membership, {@code IS}/{@code IS NOT},
     *                 and structural operators are rejected)
     * @return a parameterized {@link Binary} condition for this property
     * @throws IllegalArgumentException if {@code operator} is {@code null}, {@code IN}, {@code NOT_IN}, {@code IS},
     *                                  {@code IS_NOT}, or not a valid comparison operator
     * @see Binary
     * @see Filters#binary(String, Operator)
     */
    public Binary binary(final Operator operator) {
        return Filters.binary(propName, operator);
    }

    /**
     * Creates an EQUAL condition for this property.
     * This is a convenience method that generates an equality comparison condition
     * using the property name already stored in this NamedProperty instance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("status").equal("active");   // status = 'active'
     * NamedProperty.of("count").equal(5);           // count = 5
     * }</pre>
     *
     * @param value the value to compare against. Can be of any type compatible with the property;
     *              {@code null} renders as {@code IS NULL}.
     * @return an Equal condition for this property
     * @throws IllegalArgumentException if {@code value} is an invalid {@link SqlExpression} (no SQL tokens, leading clause or {@code ON}/{@code USING} connector,
     *                                  unterminated block comment, or ambiguous MyBatis {@code #{...}} marker), a {@link Condition} (other than an
     *                                  {@link SqlExpression}, a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some}
     *                                  operand), a structured {@link SubQuery} whose known, non-wildcard projection does not
     *                                  contain exactly one column, a cyclic object array, or a {@link NamedProperty}
     * @see Equal
     * @see Filters#equal(String, Object)
     */
    public Equal equal(final Object value) {
        return Filters.equal(propName, value);
    }

    /**
     * Creates a parameterized EQUAL condition ({@code propName = ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("user_id").equal();   // user_id = ?
     * }</pre>
     *
     * @return an Equal condition with a {@code ?} placeholder
     * @see Filters#equal(String)
     */
    public Equal equal() {
        return Filters.equal(propName);
    }

    /**
     * Creates an EQUAL condition for this property.
     * This is a shorthand alias for {@link #equal(Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("status").eq("active");   // status = 'active'
     * NamedProperty.of("count").eq(5);           // count = 5
     * }</pre>
     *
     * @param value the value to compare against; {@code null} renders as {@code IS NULL}
     * @return an Equal condition for this property
     * @throws IllegalArgumentException if {@code value} is an invalid {@link SqlExpression} (no SQL tokens, leading clause or {@code ON}/{@code USING} connector,
     *                                  unterminated block comment, or ambiguous MyBatis {@code #{...}} marker), a {@link Condition} (other than an
     *                                  {@link SqlExpression}, a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some}
     *                                  operand), a structured {@link SubQuery} whose known, non-wildcard projection does not
     *                                  contain exactly one column, a cyclic object array, or a {@link NamedProperty}
     * @see #equal(Object)
     */
    public Equal eq(final Object value) {
        return equal(value);
    }

    /**
     * Creates a parameterized EQUAL condition ({@code propName = ?}) for prepared statements.
     * Shorthand alias for {@link #equal()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("email").eq();   // email = ?
     * }</pre>
     *
     * @return an Equal condition with a {@code ?} placeholder
     * @see Filters#eq(String)
     */
    public Equal eq() {
        return Filters.eq(propName);
    }

    /**
     * Creates an OR condition with multiple EQUAL checks for this property.
     * This is a convenience method that generates multiple equality conditions combined with OR logic.
     * Each value in the array is compared for equality with the property, and the results are ORed together.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("color").equalsAny("red", "green", "blue");
     * // SQL: ((color = 'red') OR (color = 'green') OR (color = 'blue'))
     *
     * NamedProperty.of("priority").equalsAny(1, 2, 3);
     * // SQL: ((priority = 1) OR (priority = 2) OR (priority = 3))
     *
     * NamedProperty.of("x").equalsAny();   // throws IllegalArgumentException (empty values)
     * }</pre>
     *
     * <p>Note: despite the similar name, this is a different operation from
     * {@link com.landawn.abacus.query.Filters#anyEqual(java.util.Map) Filters.anyEqual}:
     * {@code equalsAny} tests several candidate values for this one property, while
     * {@code anyEqual} tests one value for each of several properties.</p>
     *
     * @param values array of values to check equality against. Each value will be tested with OR logic.
     *               Must not be {@code null} or empty. A lone {@link Collection} or array passed as
     *               {@code Object} supplies the value list, except that {@code (Object) bytes} for a
     *               {@code byte[]} compares a single binary value. Calling {@link #equalsAny(byte[])}
     *               directly compares the individual bytes.
     * @return an Or condition containing multiple Equal conditions
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty, or a lone {@link Collection} yields no elements when iterated,
     *                                  or if an element is an invalid {@link SqlExpression} (no SQL tokens, leading clause or {@code ON}/{@code USING} connector,
     *                                  unterminated block comment, or ambiguous MyBatis {@code #{...}} marker),
     *                                  a {@link Condition} (other than an {@link SqlExpression}, a scalar {@link SubQuery} or a direct
     *                                  {@link All}/{@link Any}/{@link Some} operand), a structured {@link SubQuery} whose known,
     *                                  non-wildcard projection does not contain exactly one column, a cyclic object array, or a {@link NamedProperty}
     * @see Or
     * @see Equal
     * @see com.landawn.abacus.query.Filters#anyEqual(java.util.Map)
     */
    public Or equalsAny(final Object... values) {
        AbstractCondition.checkPropName(propName);
        N.checkArgNotEmpty(values, cs.values);

        // A collection or array statically typed Object (e.g. read from a Map<String, Object> of filters) selects this
        // varargs overload; it is the value list, not one value to compare against ("id = '[1, 2]'").
        if (values.length == 1 && values[0] instanceof final Collection<?> c) {
            return equalsAny(c);
        }

        if (values.length == 1 && values[0] != null && values[0].getClass().isArray() && !(values[0] instanceof byte[])) {
            return switch (values[0]) {
                case final boolean[] a -> equalsAny(a);
                case final char[] a -> equalsAny(a);
                case final short[] a -> equalsAny(a);
                case final int[] a -> equalsAny(a);
                case final long[] a -> equalsAny(a);
                case final float[] a -> equalsAny(a);
                case final double[] a -> equalsAny(a);
                case final Object[] a -> equalsAnyArray(a.length <= 1 ? a : a.clone());
                default -> throw new AssertionError("Unexpected array type: " + values[0].getClass().getName());
            };
        }

        // A 1-element array has no later slot that custom operand validation could mutate.
        return equalsAnyArray(values.length == 1 ? values : values.clone());
    }

    // Callers already checked propName and pass a private snapshot (or 1-element array): validating an element can run
    // custom code (e.g. an overridden SqlExpression.literal()) that could otherwise rewrite a later slot of the array.
    private Or equalsAnyArray(final Object[] values) {
        N.checkArgNotEmpty(values, cs.values);

        final List<Condition> conditions = new ArrayList<>(values.length);

        for (int i = 0; i < values.length; i++) {
            final Object propValue = values[i];

            if (AbstractCondition.isRejectableValueOperand(propValue)) {
                // Validate once, reporting a rejected element by its list position like in/notIn ("values[i] ..."),
                // then skip the public constructor's identical re-validation (a custom operand could answer differently).
                AbstractCondition.validateValueOperand(propValue, cs.values + "[" + i + "]");
                conditions.add(Equal.ofValidatedOperand(propName, (Condition) propValue));
            } else if (AbstractCondition.isSnapshotMutableValue(propValue)) {
                // Arrays, dates and calendars need defensive copies and per-call parameter policy, without re-checking propName.
                conditions.add(Equal.ofMutableValue(propName, propValue));
            } else {
                conditions.add(new Equal(propName, propValue, true));
            }
        }

        return Or.ofTrustedStableBuiltins(conditions);
    }

    /**
     * Creates an OR condition with multiple EQUAL checks for this property using primitive boolean values.
     * Each value in the array is compared for equality with the property, and the results are ORed together.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("active").equalsAny(new boolean[]{true, false});
     * // SQL: ((active = true) OR (active = false))
     * }</pre>
     *
     * @param values primitive boolean values to check. Must not be {@code null} or empty.
     * @return an Or condition containing multiple Equal conditions
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see Or
     * @see Equal
     */
    public Or equalsAny(final boolean[] values) {
        AbstractCondition.checkPropName(propName);
        N.checkArgNotEmpty(values, cs.values);

        final List<Condition> conditions = new ArrayList<>(values.length);

        for (final boolean propValue : values) {
            conditions.add(new Equal(propName, propValue, true));
        }

        return Or.ofTrustedStableBuiltins(conditions);
    }

    /**
     * Creates an OR condition with multiple EQUAL checks for this property using primitive char values.
     * Each value in the array is compared for equality with the property, and the results are ORed together.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("grade").equalsAny(new char[]{'A', 'B', 'C'});
     * // SQL: ((grade = 'A') OR (grade = 'B') OR (grade = 'C'))
     * }</pre>
     *
     * @param values primitive char values to check. Must not be {@code null} or empty.
     * @return an Or condition containing multiple Equal conditions
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see Or
     * @see Equal
     */
    public Or equalsAny(final char[] values) {
        AbstractCondition.checkPropName(propName);
        N.checkArgNotEmpty(values, cs.values);

        final List<Condition> conditions = new ArrayList<>(values.length);

        for (final char propValue : values) {
            conditions.add(new Equal(propName, propValue, true));
        }

        return Or.ofTrustedStableBuiltins(conditions);
    }

    /**
     * Creates an OR condition with multiple EQUAL checks for this property using primitive byte values.
     * Each value in the array is compared for equality with the property, and the results are ORed together.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("flag").equalsAny(new byte[]{0, 1, 2});
     * // SQL: ((flag = 0) OR (flag = 1) OR (flag = 2))
     * }</pre>
     *
     * @param values primitive byte values to check. Must not be {@code null} or empty.
     * @return an Or condition containing multiple Equal conditions
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see Or
     * @see Equal
     */
    public Or equalsAny(final byte[] values) {
        AbstractCondition.checkPropName(propName);
        N.checkArgNotEmpty(values, cs.values);

        final List<Condition> conditions = new ArrayList<>(values.length);

        for (final byte propValue : values) {
            conditions.add(new Equal(propName, propValue, true));
        }

        return Or.ofTrustedStableBuiltins(conditions);
    }

    /**
     * Creates an OR condition with multiple EQUAL checks for this property using primitive short values.
     * Each value in the array is compared for equality with the property, and the results are ORed together.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("level").equalsAny(new short[]{1, 2, 3});
     * // SQL: ((level = 1) OR (level = 2) OR (level = 3))
     * }</pre>
     *
     * @param values primitive short values to check. Must not be {@code null} or empty.
     * @return an Or condition containing multiple Equal conditions
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see Or
     * @see Equal
     */
    public Or equalsAny(final short[] values) {
        AbstractCondition.checkPropName(propName);
        N.checkArgNotEmpty(values, cs.values);

        final List<Condition> conditions = new ArrayList<>(values.length);

        for (final short propValue : values) {
            conditions.add(new Equal(propName, propValue, true));
        }

        return Or.ofTrustedStableBuiltins(conditions);
    }

    /**
     * Creates an OR condition with multiple EQUAL checks for this property using primitive int values.
     * Each value in the array is compared for equality with the property, and the results are ORed together.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("priority").equalsAny(new int[]{1, 2, 3});
     * // SQL: ((priority = 1) OR (priority = 2) OR (priority = 3))
     * }</pre>
     *
     * @param values primitive int values to check. Must not be {@code null} or empty.
     * @return an Or condition containing multiple Equal conditions
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see Or
     * @see Equal
     */
    public Or equalsAny(final int[] values) {
        AbstractCondition.checkPropName(propName);
        N.checkArgNotEmpty(values, cs.values);

        final List<Condition> conditions = new ArrayList<>(values.length);

        for (final int propValue : values) {
            conditions.add(new Equal(propName, propValue, true));
        }

        return Or.ofTrustedStableBuiltins(conditions);
    }

    /**
     * Creates an OR condition with multiple EQUAL checks for this property using primitive long values.
     * Each value in the array is compared for equality with the property, and the results are ORed together.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("user_id").equalsAny(new long[]{1001L, 1002L, 1003L});
     * // SQL: ((user_id = 1001) OR (user_id = 1002) OR (user_id = 1003))
     * }</pre>
     *
     * @param values primitive long values to check. Must not be {@code null} or empty.
     * @return an Or condition containing multiple Equal conditions
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see Or
     * @see Equal
     */
    public Or equalsAny(final long[] values) {
        AbstractCondition.checkPropName(propName);
        N.checkArgNotEmpty(values, cs.values);

        final List<Condition> conditions = new ArrayList<>(values.length);

        for (final long propValue : values) {
            conditions.add(new Equal(propName, propValue, true));
        }

        return Or.ofTrustedStableBuiltins(conditions);
    }

    /**
     * Creates an OR condition with multiple EQUAL checks for this property using primitive float values.
     * Each value in the array is compared for equality with the property, and the results are ORed together.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("ratio").equalsAny(new float[]{0.25f, 0.5f, 0.75f});
     * // SQL: ((ratio = 0.25) OR (ratio = 0.5) OR (ratio = 0.75))
     * }</pre>
     *
     * @param values primitive float values to check. Must not be {@code null} or empty.
     * @return an Or condition containing multiple Equal conditions
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see Or
     * @see Equal
     */
    public Or equalsAny(final float[] values) {
        AbstractCondition.checkPropName(propName);
        N.checkArgNotEmpty(values, cs.values);

        final List<Condition> conditions = new ArrayList<>(values.length);

        for (final float propValue : values) {
            conditions.add(new Equal(propName, propValue, true));
        }

        return Or.ofTrustedStableBuiltins(conditions);
    }

    /**
     * Creates an OR condition with multiple EQUAL checks for this property using primitive double values.
     * Each value in the array is compared for equality with the property, and the results are ORed together.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("rate").equalsAny(new double[]{1.5, 2.0, 2.5});
     * // SQL: ((rate = 1.5) OR (rate = 2.0) OR (rate = 2.5))
     * }</pre>
     *
     * @param values primitive double values to check. Must not be {@code null} or empty.
     * @return an Or condition containing multiple Equal conditions
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see Or
     * @see Equal
     */
    public Or equalsAny(final double[] values) {
        AbstractCondition.checkPropName(propName);
        N.checkArgNotEmpty(values, cs.values);

        final List<Condition> conditions = new ArrayList<>(values.length);

        for (final double propValue : values) {
            conditions.add(new Equal(propName, propValue, true));
        }

        return Or.ofTrustedStableBuiltins(conditions);
    }

    /**
     * Creates an OR condition with multiple EQUAL checks for this property using a collection.
     * This is similar to {@link #equalsAny(Object...)} but accepts a collection instead of varargs.
     * Useful when the values are already in a collection or list.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> cities = Arrays.asList("New York", "Los Angeles", "Chicago");
     * NamedProperty.of("city").equalsAny(cities);
     * // SQL: ((city = 'New York') OR (city = 'Los Angeles') OR (city = 'Chicago'))
     *
     * List<Integer> validIds = List.of(10, 20, 30);
     * NamedProperty.of("department_id").equalsAny(validIds);
     * // SQL: ((department_id = 10) OR (department_id = 20) OR (department_id = 30))
     * }</pre>
     *
     * @param values collection of values to check equality against. Each value will be tested with OR logic.
     *               Must not be {@code null} or empty, and must still yield at least one element when iterated.
     * @return an Or condition containing multiple Equal conditions
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty, or yields no elements when iterated, or if an
     *                                  element is an invalid {@link SqlExpression} (no SQL tokens, leading clause or {@code ON}/{@code USING} connector,
     *                                  unterminated block comment, or ambiguous MyBatis {@code #{...}} marker), a {@link Condition} (other than an {@link SqlExpression},
     *                                  a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some} operand), a
     *                                  structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly one column,
     *                                  a cyclic object array, or a {@link NamedProperty}
     * @see Or
     * @see Equal
     */
    public Or equalsAny(final Collection<?> values) {
        AbstractCondition.checkPropName(propName);
        N.checkArgNotEmpty(values, cs.values);

        // Read the whole list before an Equal constructor can invoke a custom value's accessors.
        return equalsAnyArray(values.toArray());
    }

    /**
     * Creates a NOT EQUAL condition for this property.
     * This generates a condition that checks if the property value is not equal to the specified value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("status").notEqual("deleted");   // status != 'deleted'
     * NamedProperty.of("count").notEqual(0);            // count != 0
     * }</pre>
     *
     * @param value the value to compare against. Can be of any type compatible with the property.
     * @return a NotEqual condition for this property ({@code null} renders as {@code IS NOT NULL})
     * @throws IllegalArgumentException if {@code value} is a {@link SqlExpression} with no SQL tokens or an unterminated block comment, a {@link Condition} (other than an
     *                                  {@link SqlExpression}, a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some}
     *                                  operand), a structured {@link SubQuery} whose known, non-wildcard projection does not
     *                                  contain exactly one column, a cyclic object array, or a {@link NamedProperty}
     * @see NotEqual
     * @see Filters#notEqual(String, Object)
     */
    public NotEqual notEqual(final Object value) {
        return Filters.notEqual(propName, value);
    }

    /**
     * Creates a parameterized NOT EQUAL condition ({@code propName != ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("status").notEqual();   // status != ?
     * }</pre>
     *
     * @return a NotEqual condition with a {@code ?} placeholder
     * @see Filters#notEqual(String)
     */
    public NotEqual notEqual() {
        return Filters.notEqual(propName);
    }

    /**
     * Creates a NOT EQUAL condition for this property.
     * This is a shorthand alias for {@link #notEqual(Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("status").ne("deleted");   // status != 'deleted'
     * NamedProperty.of("count").ne(0);            // count != 0
     * }</pre>
     *
     * @param value the value to compare against
     * @return a NotEqual condition for this property ({@code null} renders as {@code IS NOT NULL})
     * @throws IllegalArgumentException if {@code value} is a {@link SqlExpression} with no SQL tokens or an unterminated block comment, a {@link Condition} (other than an
     *                                  {@link SqlExpression}, a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some}
     *                                  operand), a structured {@link SubQuery} whose known, non-wildcard projection does not
     *                                  contain exactly one column, a cyclic object array, or a {@link NamedProperty}
     * @see #notEqual(Object)
     */
    public NotEqual ne(final Object value) {
        return notEqual(value);
    }

    /**
     * Creates a parameterized NOT EQUAL condition ({@code propName != ?}) for prepared statements.
     * Shorthand alias for {@link #notEqual()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("status").ne();   // status != ?
     * }</pre>
     *
     * @return a NotEqual condition with a {@code ?} placeholder
     * @see Filters#ne(String)
     */
    public NotEqual ne() {
        return Filters.ne(propName);
    }

    /**
     * Creates a GREATER THAN condition for this property.
     * This generates a condition that checks if the property value is strictly greater than the specified value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").greaterThan(18);        // age > 18
     * NamedProperty.of("price").greaterThan(99.99);   // price > 99.99
     * }</pre>
     *
     * @param value the value to compare against. Can be numeric, date, string, or any comparable type.
     * @return a GreaterThan condition for this property
     * @throws IllegalArgumentException if {@code value} is {@code null} (use {@code isNull()}/{@code isNotNull()} instead),
     *                                  a {@link SqlExpression} with no SQL tokens or an unterminated block comment, a {@link Condition} (other than an {@link SqlExpression},
     *                                  a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some} operand), a
     *                                  structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly one column,
     *                                  a cyclic object array, or a {@link NamedProperty}
     * @see GreaterThan
     * @see Filters#greaterThan(String, Object)
     */
    public GreaterThan greaterThan(final Object value) {
        return Filters.greaterThan(propName, value);
    }

    /**
     * Creates a parameterized GREATER THAN condition ({@code propName > ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").greaterThan();   // age > ?
     * }</pre>
     *
     * @return a GreaterThan condition with a {@code ?} placeholder
     * @see Filters#greaterThan(String)
     */
    public GreaterThan greaterThan() {
        return Filters.greaterThan(propName);
    }

    /**
     * Creates a GREATER THAN condition for this property.
     * This is a shorthand alias for {@link #greaterThan(Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").gt(18);        // age > 18
     * NamedProperty.of("price").gt(99.99);   // price > 99.99
     * }</pre>
     *
     * @param value the value to compare against
     * @return a GreaterThan condition for this property
     * @throws IllegalArgumentException if {@code value} is {@code null} (use {@code isNull()}/{@code isNotNull()} instead),
     *                                  a {@link SqlExpression} with no SQL tokens or an unterminated block comment, a {@link Condition} (other than an {@link SqlExpression},
     *                                  a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some} operand), a
     *                                  structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly one column,
     *                                  a cyclic object array, or a {@link NamedProperty}
     * @see #greaterThan(Object)
     */
    public GreaterThan gt(final Object value) {
        return greaterThan(value);
    }

    /**
     * Creates a parameterized GREATER THAN condition ({@code propName > ?}) for prepared statements.
     * Shorthand alias for {@link #greaterThan()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").gt();   // age > ?
     * }</pre>
     *
     * @return a GreaterThan condition with a {@code ?} placeholder
     * @see Filters#gt(String)
     */
    public GreaterThan gt() {
        return Filters.gt(propName);
    }

    /**
     * Creates a GREATER THAN OR EQUAL condition for this property.
     * This generates a condition that checks if the property value is greater than or equal to the specified value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("score").greaterThanOrEqual(60);   // score >= 60
     * NamedProperty.of("age").greaterThanOrEqual(21);     // age >= 21
     * }</pre>
     *
     * @param value the value to compare against. Can be numeric, date, string, or any comparable type.
     * @return a GreaterThanOrEqual condition for this property
     * @throws IllegalArgumentException if {@code value} is {@code null} (use {@code isNull()}/{@code isNotNull()} instead),
     *                                  a {@link SqlExpression} with no SQL tokens or an unterminated block comment, a {@link Condition} (other than an {@link SqlExpression},
     *                                  a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some} operand), a
     *                                  structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly one column,
     *                                  a cyclic object array, or a {@link NamedProperty}
     * @see GreaterThanOrEqual
     * @see Filters#greaterThanOrEqual(String, Object)
     */
    public GreaterThanOrEqual greaterThanOrEqual(final Object value) {
        return Filters.greaterThanOrEqual(propName, value);
    }

    /**
     * Creates a parameterized GREATER THAN OR EQUAL condition ({@code propName >= ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("score").greaterThanOrEqual();   // score >= ?
     * }</pre>
     *
     * @return a GreaterThanOrEqual condition with a {@code ?} placeholder
     * @see Filters#greaterThanOrEqual(String)
     */
    public GreaterThanOrEqual greaterThanOrEqual() {
        return Filters.greaterThanOrEqual(propName);
    }

    /**
     * Creates a GREATER THAN OR EQUAL condition for this property.
     * This is a shorthand alias for {@link #greaterThanOrEqual(Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("score").ge(60);   // score >= 60
     * NamedProperty.of("age").ge(21);     // age >= 21
     * }</pre>
     *
     * @param value the value to compare against
     * @return a GreaterThanOrEqual condition for this property
     * @throws IllegalArgumentException if {@code value} is {@code null} (use {@code isNull()}/{@code isNotNull()} instead),
     *                                  a {@link SqlExpression} with no SQL tokens or an unterminated block comment, a {@link Condition} (other than an {@link SqlExpression},
     *                                  a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some} operand), a
     *                                  structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly one column,
     *                                  a cyclic object array, or a {@link NamedProperty}
     * @see #greaterThanOrEqual(Object)
     */
    public GreaterThanOrEqual ge(final Object value) {
        return greaterThanOrEqual(value);
    }

    /**
     * Creates a parameterized GREATER THAN OR EQUAL condition ({@code propName >= ?}) for prepared statements.
     * Shorthand alias for {@link #greaterThanOrEqual()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("score").ge();   // score >= ?
     * }</pre>
     *
     * @return a GreaterThanOrEqual condition with a {@code ?} placeholder
     * @see Filters#ge(String)
     */
    public GreaterThanOrEqual ge() {
        return Filters.ge(propName);
    }

    /**
     * Creates a LESS THAN condition for this property.
     * This generates a condition that checks if the property value is strictly less than the specified value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("price").lessThan(100);   // price < 100
     * NamedProperty.of("age").lessThan(18);      // age < 18
     * }</pre>
     *
     * @param value the value to compare against. Can be numeric, date, string, or any comparable type.
     * @return a LessThan condition for this property
     * @throws IllegalArgumentException if {@code value} is {@code null} (use {@code isNull()}/{@code isNotNull()} instead),
     *                                  a {@link SqlExpression} with no SQL tokens or an unterminated block comment, a {@link Condition} (other than an {@link SqlExpression},
     *                                  a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some} operand), a
     *                                  structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly one column,
     *                                  a cyclic object array, or a {@link NamedProperty}
     * @see LessThan
     * @see Filters#lessThan(String, Object)
     */
    public LessThan lessThan(final Object value) {
        return Filters.lessThan(propName, value);
    }

    /**
     * Creates a parameterized LESS THAN condition ({@code propName < ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("price").lessThan();   // price < ?
     * }</pre>
     *
     * @return a LessThan condition with a {@code ?} placeholder
     * @see Filters#lessThan(String)
     */
    public LessThan lessThan() {
        return Filters.lessThan(propName);
    }

    /**
     * Creates a LESS THAN condition for this property.
     * This is a shorthand alias for {@link #lessThan(Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("price").lt(100);   // price < 100
     * NamedProperty.of("age").lt(18);      // age < 18
     * }</pre>
     *
     * @param value the value to compare against
     * @return a LessThan condition for this property
     * @throws IllegalArgumentException if {@code value} is {@code null} (use {@code isNull()}/{@code isNotNull()} instead),
     *                                  a {@link SqlExpression} with no SQL tokens or an unterminated block comment, a {@link Condition} (other than an {@link SqlExpression},
     *                                  a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some} operand), a
     *                                  structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly one column,
     *                                  a cyclic object array, or a {@link NamedProperty}
     * @see #lessThan(Object)
     */
    public LessThan lt(final Object value) {
        return lessThan(value);
    }

    /**
     * Creates a parameterized LESS THAN condition ({@code propName < ?}) for prepared statements.
     * Shorthand alias for {@link #lessThan()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("price").lt();   // price < ?
     * }</pre>
     *
     * @return a LessThan condition with a {@code ?} placeholder
     * @see Filters#lt(String)
     */
    public LessThan lt() {
        return Filters.lt(propName);
    }

    /**
     * Creates a LESS THAN OR EQUAL condition for this property.
     * This generates a condition that checks if the property value is less than or equal to the specified value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("quantity").lessThanOrEqual(10);   // quantity <= 10
     * NamedProperty.of("age").lessThanOrEqual(65);        // age <= 65
     * }</pre>
     *
     * @param value the value to compare against. Can be numeric, date, string, or any comparable type.
     * @return a LessThanOrEqual condition for this property
     * @throws IllegalArgumentException if {@code value} is {@code null} (use {@code isNull()}/{@code isNotNull()} instead),
     *                                  a {@link SqlExpression} with no SQL tokens or an unterminated block comment, a {@link Condition} (other than an {@link SqlExpression},
     *                                  a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some} operand), a
     *                                  structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly one column,
     *                                  a cyclic object array, or a {@link NamedProperty}
     * @see LessThanOrEqual
     * @see Filters#lessThanOrEqual(String, Object)
     */
    public LessThanOrEqual lessThanOrEqual(final Object value) {
        return Filters.lessThanOrEqual(propName, value);
    }

    /**
     * Creates a parameterized LESS THAN OR EQUAL condition ({@code propName <= ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("quantity").lessThanOrEqual();   // quantity <= ?
     * }</pre>
     *
     * @return a LessThanOrEqual condition with a {@code ?} placeholder
     * @see Filters#lessThanOrEqual(String)
     */
    public LessThanOrEqual lessThanOrEqual() {
        return Filters.lessThanOrEqual(propName);
    }

    /**
     * Creates a LESS THAN OR EQUAL condition for this property.
     * This is a shorthand alias for {@link #lessThanOrEqual(Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("quantity").le(10);   // quantity <= 10
     * NamedProperty.of("age").le(65);        // age <= 65
     * }</pre>
     *
     * @param value the value to compare against
     * @return a LessThanOrEqual condition for this property
     * @throws IllegalArgumentException if {@code value} is {@code null} (use {@code isNull()}/{@code isNotNull()} instead),
     *                                  a {@link SqlExpression} with no SQL tokens or an unterminated block comment, a {@link Condition} (other than an {@link SqlExpression},
     *                                  a scalar {@link SubQuery} or a direct {@link All}/{@link Any}/{@link Some} operand), a
     *                                  structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly one column,
     *                                  a cyclic object array, or a {@link NamedProperty}
     * @see #lessThanOrEqual(Object)
     */
    public LessThanOrEqual le(final Object value) {
        return lessThanOrEqual(value);
    }

    /**
     * Creates a parameterized LESS THAN OR EQUAL condition ({@code propName <= ?}) for prepared statements.
     * Shorthand alias for {@link #lessThanOrEqual()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("quantity").le();   // quantity <= ?
     * }</pre>
     *
     * @return a LessThanOrEqual condition with a {@code ?} placeholder
     * @see Filters#le(String)
     */
    public LessThanOrEqual le() {
        return Filters.le(propName);
    }

    /**
     * Creates an IS condition for this property.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("deleted_at").is(null);   // deleted_at IS NULL
     * NamedProperty.of("active").is(true);       // active IS TRUE
     * }</pre>
     *
     * @param value the value for IS comparison ({@code null}, {@link Boolean}, or a {@link SqlExpression})
     * @return an Is condition for this property
     * @throws IllegalArgumentException if {@code value} is not {@code null}, a {@link Boolean}, or a valid {@link SqlExpression}
     * @see Is
     * @see Filters#is(String, Object)
     */
    public Is is(final Object value) {
        return Filters.is(propName, value);
    }

    /**
     * Creates an IS NOT condition for this property.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("deleted_at").isNot(null);   // deleted_at IS NOT NULL
     * NamedProperty.of("active").isNot(false);      // active IS NOT FALSE
     * }</pre>
     *
     * @param value the value for IS NOT comparison ({@code null}, {@link Boolean}, or a {@link SqlExpression})
     * @return an IsNot condition for this property
     * @throws IllegalArgumentException if {@code value} is not {@code null}, a {@link Boolean}, or a valid {@link SqlExpression}
     * @see IsNot
     * @see Filters#isNot(String, Object)
     */
    public IsNot isNot(final Object value) {
        return Filters.isNot(propName, value);
    }

    /**
     * Creates an {@code IS TRUE} condition for this property.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("active").isTrue();   // active IS TRUE
     * }</pre>
     *
     * @return an Is condition testing {@code IS TRUE}
     * @see Filters#isTrue(String)
     */
    public Is isTrue() {
        return Filters.isTrue(propName);
    }

    /**
     * Creates an {@code IS FALSE} condition for this property.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("archived").isFalse();   // archived IS FALSE
     * }</pre>
     *
     * @return an Is condition testing {@code IS FALSE}
     * @see Filters#isFalse(String)
     */
    public Is isFalse() {
        return Filters.isFalse(propName);
    }

    /**
     * Creates an {@code IS NOT TRUE} condition for this property.
     * Under SQL three-valued logic, {@code col IS NOT TRUE} matches both {@code FALSE} and {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("active").isNotTrue();   // active IS NOT TRUE
     * }</pre>
     *
     * @return an IsNot condition testing {@code IS NOT TRUE}
     * @see Filters#isNotTrue(String)
     */
    public IsNot isNotTrue() {
        return Filters.isNotTrue(propName);
    }

    /**
     * Creates an {@code IS NOT FALSE} condition for this property.
     * Under SQL three-valued logic, {@code col IS NOT FALSE} matches both {@code TRUE} and {@code NULL}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("deleted").isNotFalse();   // deleted IS NOT FALSE
     * }</pre>
     *
     * @return an IsNot condition testing {@code IS NOT FALSE}
     * @see Filters#isNotFalse(String)
     */
    public IsNot isNotFalse() {
        return Filters.isNotFalse(propName);
    }

    /**
     * Creates an IS NULL condition for this property.
     * This generates a condition that checks if the property value is NULL in the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("email").isNull();          // email IS NULL
     * NamedProperty.of("middle_name").isNull();    // middle_name IS NULL
     * NamedProperty.of("deleted_at").isNull();     // deleted_at IS NULL
     * }</pre>
     *
     * @return an IsNull condition for this property
     * @see IsNull
     * @see Filters#isNull(String)
     */
    public IsNull isNull() {
        return Filters.isNull(propName);
    }

    /**
     * Creates a condition matching {@code null} or empty values for this property.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("email").isNullOrEmpty();         // ((email IS NULL) OR (email = ''))
     * NamedProperty.of("description").isNullOrEmpty();   // ((description IS NULL) OR (description = ''))
     * }</pre>
     *
     * @return an OR condition combining null and empty checks
     * @see Filters#isNullOrEmpty(String)
     */
    public Or isNullOrEmpty() {
        return Filters.isNullOrEmpty(propName);
    }

    /**
     * Creates an IS NOT NULL condition for this property.
     * This generates a condition that checks if the property value is not NULL in the database.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("email").isNotNull();      // email IS NOT NULL
     * NamedProperty.of("phone").isNotNull();      // phone IS NOT NULL
     * NamedProperty.of("address").isNotNull();    // address IS NOT NULL
     * }</pre>
     *
     * @return an IsNotNull condition for this property
     * @see IsNotNull
     * @see Filters#isNotNull(String)
     */
    public IsNotNull isNotNull() {
        return Filters.isNotNull(propName);
    }

    /**
     * Creates a condition requiring this property to be both non-null and non-empty.
     * On Oracle, where {@code ''} is treated as {@code NULL}, the {@code != ''} comparison is never true,
     * so this predicate matches no rows there; use {@link #isNotNull()} for Oracle.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("email").isNotNullAndNotEmpty();   // ((email IS NOT NULL) AND (email != ''))
     * NamedProperty.of("phone").isNotNullAndNotEmpty();   // ((phone IS NOT NULL) AND (phone != ''))
     * }</pre>
     *
     * @return an AND condition combining non-null and non-empty checks
     * @see Filters#isNotNullAndNotEmpty(String)
     */
    public And isNotNullAndNotEmpty() {
        return Filters.isNotNullAndNotEmpty(propName);
    }

    /**
     * Creates a condition matching {@code null} or zero ({@code 0}) values for this numeric property.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("balance").isNullOrZero();   // ((balance IS NULL) OR (balance = 0))
     * }</pre>
     *
     * @return an OR condition combining null and zero checks
     * @see Filters#isNullOrZero(String)
     */
    public Or isNullOrZero() {
        return Filters.isNullOrZero(propName);
    }

    /**
     * Creates a condition requiring this numeric property to be both non-null and non-zero.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("balance").isNotNullAndNotZero();   // ((balance IS NOT NULL) AND (balance != 0))
     * }</pre>
     *
     * @return an AND condition combining non-null and non-zero checks
     * @see Filters#isNotNullAndNotZero(String)
     */
    public And isNotNullAndNotZero() {
        return Filters.isNotNullAndNotZero(propName);
    }

    /**
     * Creates an IS NAN condition for this property.
     * This generates a condition that checks if the floating-point property value is {@code NaN}
     * (Not-a-Number). This is specific to floating-point columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("calculation_result").isNaN();   // calculation_result IS NAN
     * NamedProperty.of("ratio").isNaN();                // ratio IS NAN
     * }</pre>
     *
     * @return an IsNaN condition for this property
     * @see IsNaN
     * @see Filters#isNaN(String)
     */
    public IsNaN isNaN() {
        return Filters.isNaN(propName);
    }

    /**
     * Creates an IS NOT NAN condition for this property.
     * This generates a condition that checks if the floating-point property value is not {@code NaN}
     * (Not-a-Number). This is specific to floating-point columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("temperature").isNotNaN();   // temperature IS NOT NAN
     * NamedProperty.of("ratio").isNotNaN();         // ratio IS NOT NAN
     * }</pre>
     *
     * @return an IsNotNaN condition for this property
     * @see IsNotNaN
     * @see Filters#isNotNaN(String)
     */
    public IsNotNaN isNotNaN() {
        return Filters.isNotNaN(propName);
    }

    /**
     * Creates an IS INFINITE condition for this property.
     * This generates a condition that checks if the floating-point property value is infinite.
     * This is specific to floating-point columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("ratio").isInfinite();     // ratio IS INFINITE
     * NamedProperty.of("balance").isInfinite();   // balance IS INFINITE
     * }</pre>
     *
     * @return an IsInfinite condition for this property
     * @see IsInfinite
     * @see Filters#isInfinite(String)
     */
    public IsInfinite isInfinite() {
        return Filters.isInfinite(propName);
    }

    /**
     * Creates an IS NOT INFINITE condition for this property.
     * This generates a condition that checks if the floating-point property value is not infinite.
     * This is specific to floating-point columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("percentage").isNotInfinite();   // percentage IS NOT INFINITE
     * NamedProperty.of("balance").isNotInfinite();      // balance IS NOT INFINITE
     * }</pre>
     *
     * @return an IsNotInfinite condition for this property
     * @see IsNotInfinite
     * @see Filters#isNotInfinite(String)
     */
    public IsNotInfinite isNotInfinite() {
        return Filters.isNotInfinite(propName);
    }

    /**
     * Creates a BETWEEN condition for this property.
     * This generates a condition that checks if the property value falls within the specified range (inclusive).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").between(18, 65);          // age BETWEEN 18 AND 65
     * NamedProperty.of("price").between(10.0, 100.0);   // price BETWEEN 10.0 AND 100.0
     * }</pre>
     *
     * @param minValue the minimum value (inclusive). Can be numeric, date, string, or any comparable type.
     * @param maxValue the maximum value (inclusive). Can be numeric, date, string, or any comparable type.
     * @return a Between condition for this property
     * @throws IllegalArgumentException if {@code minValue} or {@code maxValue} is {@code null}, a {@link SqlExpression} with no SQL tokens or an unterminated block comment,
     *                                  a {@link Condition} (other than an {@link SqlExpression} or a scalar {@link SubQuery}), a
     *                                  structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly one column,
     *                                  a cyclic object array, or a {@link NamedProperty}
     * @see Between
     * @see Filters#between(String, Object, Object)
     */
    public Between between(final Object minValue, final Object maxValue) {
        return Filters.between(propName, minValue, maxValue);
    }

    /**
     * Creates a parameterized BETWEEN condition ({@code propName BETWEEN ? AND ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").between();   // age BETWEEN ? AND ?
     * }</pre>
     *
     * @return a Between condition with {@code ?} placeholders
     * @see Filters#between(String)
     */
    public Between between() {
        return Filters.between(propName);
    }

    /**
     * Creates a NOT BETWEEN condition for this property.
     * This generates a condition that checks if the property value is outside the specified range.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").notBetween(18, 65);          // age NOT BETWEEN 18 AND 65
     * NamedProperty.of("price").notBetween(10.0, 100.0);   // price NOT BETWEEN 10.0 AND 100.0
     * }</pre>
     *
     * @param minValue the lower bound of the excluded range (this boundary is excluded when the bounds are ordered).
     *                 Can be numeric, date, string, or any comparable type.
     * @param maxValue the upper bound of the excluded range (this boundary is excluded when the bounds are ordered).
     *                 Can be numeric, date, string, or any comparable type.
     * @return a NotBetween condition for this property
     * @throws IllegalArgumentException if {@code minValue} or {@code maxValue} is {@code null}, a {@link SqlExpression} with no SQL tokens or an unterminated block comment,
     *                                  a {@link Condition} (other than an {@link SqlExpression} or a scalar {@link SubQuery}), a
     *                                  structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly one column,
     *                                  a cyclic object array, or a {@link NamedProperty}
     * @see NotBetween
     * @see Filters#notBetween(String, Object, Object)
     */
    public NotBetween notBetween(final Object minValue, final Object maxValue) {
        return Filters.notBetween(propName, minValue, maxValue);
    }

    /**
     * Creates a parameterized NOT BETWEEN condition ({@code propName NOT BETWEEN ? AND ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").notBetween();   // age NOT BETWEEN ? AND ?
     * }</pre>
     *
     * @return a NotBetween condition with {@code ?} placeholders
     * @see Filters#notBetween(String)
     */
    public NotBetween notBetween() {
        return Filters.notBetween(propName);
    }

    /**
     * Creates an open-interval range condition ({@code prop > minValue AND prop < maxValue}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").gtAndLt(18, 65);   // ((age > 18) AND (age < 65))
     * }</pre>
     *
     * @param minValue the exclusive lower bound (must not be {@code null})
     * @param maxValue the exclusive upper bound (must not be {@code null})
     * @return an And condition combining {@link GreaterThan} and {@link LessThan}
     * @throws IllegalArgumentException if {@code minValue} or {@code maxValue} is {@code null} or an invalid comparison operand
     * @see Filters#gtAndLt(String, Object, Object)
     */
    public And gtAndLt(final Object minValue, final Object maxValue) {
        return Filters.gtAndLt(propName, minValue, maxValue);
    }

    /**
     * Creates a parameterized open-interval range condition ({@code prop > ? AND prop < ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").gtAndLt();   // ((age > ?) AND (age < ?))
     * }</pre>
     *
     * @return an And condition with {@code ?} placeholders
     * @see Filters#gtAndLt(String)
     */
    public And gtAndLt() {
        return Filters.gtAndLt(propName);
    }

    /**
     * Creates a half-open range condition ({@code prop >= minValue AND prop < maxValue}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").geAndLt(18, 65);   // ((age >= 18) AND (age < 65))
     * }</pre>
     *
     * @param minValue the inclusive lower bound (must not be {@code null})
     * @param maxValue the exclusive upper bound (must not be {@code null})
     * @return an And condition combining {@link GreaterThanOrEqual} and {@link LessThan}
     * @throws IllegalArgumentException if {@code minValue} or {@code maxValue} is {@code null} or an invalid comparison operand
     * @see Filters#geAndLt(String, Object, Object)
     */
    public And geAndLt(final Object minValue, final Object maxValue) {
        return Filters.geAndLt(propName, minValue, maxValue);
    }

    /**
     * Creates a parameterized half-open range condition ({@code prop >= ? AND prop < ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").geAndLt();   // ((age >= ?) AND (age < ?))
     * }</pre>
     *
     * @return an And condition with {@code ?} placeholders
     * @see Filters#geAndLt(String)
     */
    public And geAndLt() {
        return Filters.geAndLt(propName);
    }

    /**
     * Creates a closed-interval range condition ({@code prop >= minValue AND prop <= maxValue}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").geAndLe(18, 65);   // ((age >= 18) AND (age <= 65))
     * }</pre>
     *
     * @param minValue the inclusive lower bound (must not be {@code null})
     * @param maxValue the inclusive upper bound (must not be {@code null})
     * @return an And condition combining {@link GreaterThanOrEqual} and {@link LessThanOrEqual}
     * @throws IllegalArgumentException if {@code minValue} or {@code maxValue} is {@code null} or an invalid comparison operand
     * @see Filters#geAndLe(String, Object, Object)
     */
    public And geAndLe(final Object minValue, final Object maxValue) {
        return Filters.geAndLe(propName, minValue, maxValue);
    }

    /**
     * Creates a parameterized closed-interval range condition ({@code prop >= ? AND prop <= ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").geAndLe();   // ((age >= ?) AND (age <= ?))
     * }</pre>
     *
     * @return an And condition with {@code ?} placeholders
     * @see Filters#geAndLe(String)
     */
    public And geAndLe() {
        return Filters.geAndLe(propName);
    }

    /**
     * Creates a half-open range condition ({@code prop > minValue AND prop <= maxValue}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").gtAndLe(18, 65);   // ((age > 18) AND (age <= 65))
     * }</pre>
     *
     * @param minValue the exclusive lower bound (must not be {@code null})
     * @param maxValue the inclusive upper bound (must not be {@code null})
     * @return an And condition combining {@link GreaterThan} and {@link LessThanOrEqual}
     * @throws IllegalArgumentException if {@code minValue} or {@code maxValue} is {@code null} or an invalid comparison operand
     * @see Filters#gtAndLe(String, Object, Object)
     */
    public And gtAndLe(final Object minValue, final Object maxValue) {
        return Filters.gtAndLe(propName, minValue, maxValue);
    }

    /**
     * Creates a parameterized half-open range condition ({@code prop > ? AND prop <= ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").gtAndLe();   // ((age > ?) AND (age <= ?))
     * }</pre>
     *
     * @return an And condition with {@code ?} placeholders
     * @see Filters#gtAndLe(String)
     */
    public And gtAndLe() {
        return Filters.gtAndLe(propName);
    }

    /**
     * Creates a LIKE condition for this property with a pattern string (including SQL {@code %}/{@code _} wildcards)
     * or dynamic operand such as a {@link SqlExpression} or scalar {@link SubQuery}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("name").like("John%");                                // name LIKE 'John%'
     * NamedProperty.of("name").like(Filters.expr("CONCAT(prefix, '%')"));    // name LIKE CONCAT(prefix, '%')
     * }</pre>
     *
     * @param value the pattern string or dynamic operand (must not be {@code null})
     * @return a Like condition for this property
     * @throws IllegalArgumentException if {@code value} is {@code null} or an invalid pattern operand
     * @see Like
     * @see Filters#like(String, Object)
     */
    public Like like(final Object value) {
        return Filters.like(propName, value);
    }

    /**
     * Creates a parameterized LIKE condition ({@code propName LIKE ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("name").like();   // name LIKE ?
     * }</pre>
     *
     * @return a Like condition with a {@code ?} placeholder
     * @see Filters#like(String)
     */
    public Like like() {
        return Filters.like(propName);
    }

    /**
     * Creates a NOT LIKE condition for this property with a pattern string (including SQL {@code %}/{@code _} wildcards)
     * or dynamic operand such as a {@link SqlExpression} or scalar {@link SubQuery}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("email").notLike("%@temp.com");                          // email NOT LIKE '%@temp.com'
     * NamedProperty.of("name").notLike(Filters.expr("CONCAT(prefix, '%')"));    // name NOT LIKE CONCAT(prefix, '%')
     * }</pre>
     *
     * @param value the pattern string or dynamic operand to exclude (must not be {@code null})
     * @return a NotLike condition for this property
     * @throws IllegalArgumentException if {@code value} is {@code null} or an invalid pattern operand
     * @see NotLike
     * @see Filters#notLike(String, Object)
     */
    public NotLike notLike(final Object value) {
        return Filters.notLike(propName, value);
    }

    /**
     * Creates a parameterized NOT LIKE condition ({@code propName NOT LIKE ?}) for prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("name").notLike();   // name NOT LIKE ?
     * }</pre>
     *
     * @return a NotLike condition with a {@code ?} placeholder
     * @see Filters#notLike(String)
     */
    public NotLike notLike() {
        return Filters.notLike(propName);
    }

    /**
     * Creates a LIKE condition that matches values starting with the specified prefix.
     * This is a convenience method that automatically appends the % wildcard to the value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("name").startsWith("John");   // name LIKE 'John%'
     * NamedProperty.of("code").startsWith("PRD");    // code LIKE 'PRD%'
     * }</pre>
     *
     * @param value the prefix to match. The % wildcard will be automatically appended.
     * @return a Like condition with % appended to the value
     * @throws IllegalArgumentException if {@code value} is {@code null}
     * @see Like
     * @see Filters#startsWith(String, String)
     */
    public Like startsWith(final String value) {
        return Filters.startsWith(propName, value);
    }

    /**
     * Creates a NOT LIKE condition that excludes values starting with the specified prefix.
     * This is a convenience method that automatically appends the % wildcard to the value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("name").notStartsWith("test");   // name NOT LIKE 'test%'
     * NamedProperty.of("code").notStartsWith("TMP");    // code NOT LIKE 'TMP%'
     * }</pre>
     *
     * @param value the prefix to exclude. The % wildcard will be automatically appended.
     * @return a NotLike condition with % appended to the value
     * @throws IllegalArgumentException if {@code value} is {@code null}
     * @see NotLike
     * @see Filters#notStartsWith(String, String)
     */
    public NotLike notStartsWith(final String value) {
        return Filters.notStartsWith(propName, value);
    }

    /**
     * Creates a LIKE condition that matches values ending with the specified suffix.
     * This is a convenience method that automatically prepends the % wildcard to the value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("email").endsWith("@example.com");   // email LIKE '%@example.com'
     * NamedProperty.of("filename").endsWith(".pdf");        // filename LIKE '%.pdf'
     * }</pre>
     *
     * @param value the suffix to match. The % wildcard will be automatically prepended.
     * @return a Like condition with % prepended to the value
     * @throws IllegalArgumentException if {@code value} is {@code null}
     * @see Like
     * @see Filters#endsWith(String, String)
     */
    public Like endsWith(final String value) {
        return Filters.endsWith(propName, value);
    }

    /**
     * Creates a NOT LIKE condition that excludes values ending with the specified suffix.
     * This is a convenience method that automatically prepends the % wildcard to the value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("email").notEndsWith("@temp.com");   // email NOT LIKE '%@temp.com'
     * NamedProperty.of("filename").notEndsWith(".tmp");     // filename NOT LIKE '%.tmp'
     * }</pre>
     *
     * @param value the suffix to exclude. The % wildcard will be automatically prepended.
     * @return a NotLike condition with % prepended to the value
     * @throws IllegalArgumentException if {@code value} is {@code null}
     * @see NotLike
     * @see Filters#notEndsWith(String, String)
     */
    public NotLike notEndsWith(final String value) {
        return Filters.notEndsWith(propName, value);
    }

    /**
     * Creates a LIKE condition that matches values containing the specified substring.
     * This is a convenience method that automatically adds % wildcards to both sides of the value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("description").contains("important");   // description LIKE '%important%'
     * NamedProperty.of("title").contains("query");             // title LIKE '%query%'
     * }</pre>
     *
     * @param value the substring to match. The % wildcard will be automatically added to both sides.
     * @return a Like condition with % on both sides of the value
     * @throws IllegalArgumentException if {@code value} is {@code null}
     * @see Like
     * @see Filters#contains(String, String)
     */
    public Like contains(final String value) {
        return Filters.contains(propName, value);
    }

    /**
     * Creates a NOT LIKE condition that excludes values containing the specified substring.
     * This is a convenience method that automatically adds % wildcards to both sides of the value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("description").notContains("deprecated");   // description NOT LIKE '%deprecated%'
     * NamedProperty.of("title").notContains("draft");              // title NOT LIKE '%draft%'
     * }</pre>
     *
     * @param value the substring to exclude. The % wildcard will be automatically added to both sides.
     * @return a NotLike condition with % on both sides of the value
     * @throws IllegalArgumentException if {@code value} is {@code null}
     * @see NotLike
     * @see Filters#notContains(String, String)
     */
    public NotLike notContains(final String value) {
        return Filters.notContains(propName, value);
    }

    /**
     * Creates an IN condition for this property with an array of values.
     * This generates a condition that checks if the property value matches any of the specified values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("status").in("active", "pending", "approved");
     * // SQL: status IN ('active', 'pending', 'approved')
     *
     * NamedProperty.of("priority").in(1, 2, 3);
     * // SQL: priority IN (1, 2, 3)
     * }</pre>
     *
     * @param values array of values to check membership against (must not be {@code null} or empty); a single
     *            {@link Collection} or array argument (other than {@code byte[]}) is the value list itself, as by
     *            {@link com.landawn.abacus.query.Filters#in(String, Object...)}
     * @return an In condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty, or contains a {@code null} element, a
     *                                  {@link Condition} (other than a {@link SqlExpression} containing a SQL token and no unterminated block comment or a scalar {@link SubQuery}),
     *                                  a structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly
     *                                  one column, a cyclic object array, or a {@link NamedProperty}
     * @see In
     * @see Filters#in(String, Object...)
     */
    public In in(final Object... values) {
        return Filters.in(propName, values);
    }

    /**
     * Creates an IN condition for this property with primitive boolean values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("active").in(new boolean[]{true, false});
     * // SQL: active IN (true, false)
     * }</pre>
     *
     * @param values primitive boolean values to check membership against. Must not be {@code null} or empty.
     * @return an In condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see In
     * @see Filters#in(String, boolean[])
     */
    public In in(final boolean[] values) {
        return Filters.in(propName, values);
    }

    /**
     * Creates an IN condition for this property with primitive char values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("grade").in(new char[]{'A', 'B', 'C'});
     * // SQL: grade IN ('A', 'B', 'C')
     * }</pre>
     *
     * @param values primitive char values to check membership against. Must not be {@code null} or empty.
     * @return an In condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see In
     * @see Filters#in(String, char[])
     */
    public In in(final char[] values) {
        return Filters.in(propName, values);
    }

    /**
     * Creates an IN condition for this property with primitive byte values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("flag").in(new byte[]{0, 1, 2});
     * // SQL: flag IN (0, 1, 2)
     * }</pre>
     *
     * @param values primitive byte values to check membership against. Must not be {@code null} or empty.
     * @return an In condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see In
     * @see Filters#in(String, byte[])
     */
    public In in(final byte[] values) {
        return Filters.in(propName, values);
    }

    /**
     * Creates an IN condition for this property with primitive short values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("level").in(new short[]{1, 2, 3});
     * // SQL: level IN (1, 2, 3)
     * }</pre>
     *
     * @param values primitive short values to check membership against. Must not be {@code null} or empty.
     * @return an In condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see In
     * @see Filters#in(String, short[])
     */
    public In in(final short[] values) {
        return Filters.in(propName, values);
    }

    /**
     * Creates an IN condition for this property with primitive int values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("priority").in(new int[]{1, 2, 3});
     * // SQL: priority IN (1, 2, 3)
     * }</pre>
     *
     * @param values primitive int values to check membership against. Must not be {@code null} or empty.
     * @return an In condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see In
     * @see Filters#in(String, int[])
     */
    public In in(final int[] values) {
        return Filters.in(propName, values);
    }

    /**
     * Creates an IN condition for this property with primitive long values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("user_id").in(new long[]{1001L, 1002L, 1003L});
     * // SQL: user_id IN (1001, 1002, 1003)
     * }</pre>
     *
     * @param values primitive long values to check membership against. Must not be {@code null} or empty.
     * @return an In condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see In
     * @see Filters#in(String, long[])
     */
    public In in(final long[] values) {
        return Filters.in(propName, values);
    }

    /**
     * Creates an IN condition for this property with primitive float values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("ratio").in(new float[]{0.25f, 0.5f, 0.75f});
     * // SQL: ratio IN (0.25, 0.5, 0.75)
     * }</pre>
     *
     * @param values primitive float values to check membership against. Must not be {@code null} or empty.
     * @return an In condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see In
     * @see Filters#in(String, float[])
     */
    public In in(final float[] values) {
        return Filters.in(propName, values);
    }

    /**
     * Creates an IN condition for this property with primitive double values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("rate").in(new double[]{1.5, 2.0, 2.5});
     * // SQL: rate IN (1.5, 2.0, 2.5)
     * }</pre>
     *
     * @param values primitive double values to check membership against. Must not be {@code null} or empty.
     * @return an In condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see In
     * @see Filters#in(String, double[])
     */
    public In in(final double[] values) {
        return Filters.in(propName, values);
    }

    /**
     * Creates an IN condition for this property with a collection of values.
     * This is similar to {@link #in(Object...)} but accepts a collection instead of varargs.
     * Useful when the values are already in a collection or list.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Integer> validIds = Arrays.asList(1, 2, 3, 4, 5);
     * NamedProperty.of("id").in(validIds);
     * // SQL: id IN (1, 2, 3, 4, 5)
     *
     * List<String> departments = Arrays.asList("Sales", "Marketing", "IT");
     * NamedProperty.of("department").in(departments);
     * // SQL: department IN ('Sales', 'Marketing', 'IT')
     * }</pre>
     *
     * @param values collection of values to check membership against (must not be {@code null} or empty)
     * @return an In condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty, or contains a {@code null} element, a
     *                                  {@link Condition} (other than a {@link SqlExpression} containing a SQL token and no unterminated block comment or a scalar {@link SubQuery}),
     *                                  a structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly
     *                                  one column, a cyclic object array, or a {@link NamedProperty}
     * @see In
     * @see Filters#in(String, Collection)
     */
    public In in(final Collection<?> values) {
        return Filters.in(propName, values);
    }

    /**
     * Creates an IN condition for this property with a subquery.
     * This generates a condition that checks if the property value is contained in the
     * result set returned by the specified subquery.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT id FROM active_users");
     * NamedProperty.of("user_id").in(subQuery);
     * // SQL: user_id IN (SELECT id FROM active_users)
     * }</pre>
     *
     * @param subQuery the subquery to check membership against (must not be {@code null}); if it has a
     *            known, non-wildcard structured projection, that projection must contain exactly one column
     * @return an InSubQuery condition for this property
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}, is uninitialized (reports a {@code null} operator),
     *             or has a known, non-wildcard structured projection with a column count other than one
     * @see InSubQuery
     * @see Filters#in(String, SubQuery)
     */
    public InSubQuery in(final SubQuery subQuery) {
        return Filters.in(propName, subQuery);
    }

    /**
     * Creates a NOT IN condition for this property with an array of values.
     * This generates a condition that checks if the property value does not match any of the specified values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("status").notIn("deleted", "archived");
     * // SQL: status NOT IN ('deleted', 'archived')
     *
     * NamedProperty.of("priority").notIn(4, 5);
     * // SQL: priority NOT IN (4, 5)
     * }</pre>
     *
     * @param values array of values to check non-membership against (must not be {@code null} or empty); a single
     *            {@link Collection} or array argument (other than {@code byte[]}) is the value list itself, as by
     *            {@link com.landawn.abacus.query.Filters#notIn(String, Object...)}
     * @return a NotIn condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty, or contains a {@code null} element, a
     *                                  {@link Condition} (other than a {@link SqlExpression} containing a SQL token and no unterminated block comment or a scalar {@link SubQuery}),
     *                                  a structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly
     *                                  one column, a cyclic object array, or a {@link NamedProperty}
     * @see NotIn
     * @see Filters#notIn(String, Object...)
     */
    public NotIn notIn(final Object... values) {
        return Filters.notIn(propName, values);
    }

    /**
     * Creates a NOT IN condition for this property with primitive boolean values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("active").notIn(new boolean[]{false});
     * // SQL: active NOT IN (false)
     * }</pre>
     *
     * @param values primitive boolean values to check non-membership against. Must not be {@code null} or empty.
     * @return a NotIn condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see NotIn
     * @see Filters#notIn(String, boolean[])
     */
    public NotIn notIn(final boolean[] values) {
        return Filters.notIn(propName, values);
    }

    /**
     * Creates a NOT IN condition for this property with primitive char values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("grade").notIn(new char[]{'D', 'F'});
     * // SQL: grade NOT IN ('D', 'F')
     * }</pre>
     *
     * @param values primitive char values to check non-membership against. Must not be {@code null} or empty.
     * @return a NotIn condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see NotIn
     * @see Filters#notIn(String, char[])
     */
    public NotIn notIn(final char[] values) {
        return Filters.notIn(propName, values);
    }

    /**
     * Creates a NOT IN condition for this property with primitive byte values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("flag").notIn(new byte[]{0, 1});
     * // SQL: flag NOT IN (0, 1)
     * }</pre>
     *
     * @param values primitive byte values to check non-membership against. Must not be {@code null} or empty.
     * @return a NotIn condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see NotIn
     * @see Filters#notIn(String, byte[])
     */
    public NotIn notIn(final byte[] values) {
        return Filters.notIn(propName, values);
    }

    /**
     * Creates a NOT IN condition for this property with primitive short values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("level").notIn(new short[]{0, 9});
     * // SQL: level NOT IN (0, 9)
     * }</pre>
     *
     * @param values primitive short values to check non-membership against. Must not be {@code null} or empty.
     * @return a NotIn condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see NotIn
     * @see Filters#notIn(String, short[])
     */
    public NotIn notIn(final short[] values) {
        return Filters.notIn(propName, values);
    }

    /**
     * Creates a NOT IN condition for this property with primitive int values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("priority").notIn(new int[]{4, 5});
     * // SQL: priority NOT IN (4, 5)
     * }</pre>
     *
     * @param values primitive int values to check non-membership against. Must not be {@code null} or empty.
     * @return a NotIn condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see NotIn
     * @see Filters#notIn(String, int[])
     */
    public NotIn notIn(final int[] values) {
        return Filters.notIn(propName, values);
    }

    /**
     * Creates a NOT IN condition for this property with primitive long values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("user_id").notIn(new long[]{999L, 1000L});
     * // SQL: user_id NOT IN (999, 1000)
     * }</pre>
     *
     * @param values primitive long values to check non-membership against. Must not be {@code null} or empty.
     * @return a NotIn condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see NotIn
     * @see Filters#notIn(String, long[])
     */
    public NotIn notIn(final long[] values) {
        return Filters.notIn(propName, values);
    }

    /**
     * Creates a NOT IN condition for this property with primitive float values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("ratio").notIn(new float[]{0.0f, 1.0f});
     * // SQL: ratio NOT IN (0.0, 1.0)
     * }</pre>
     *
     * @param values primitive float values to check non-membership against. Must not be {@code null} or empty.
     * @return a NotIn condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see NotIn
     * @see Filters#notIn(String, float[])
     */
    public NotIn notIn(final float[] values) {
        return Filters.notIn(propName, values);
    }

    /**
     * Creates a NOT IN condition for this property with primitive double values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("rate").notIn(new double[]{0.0, -1.0});
     * // SQL: rate NOT IN (0.0, -1.0)
     * }</pre>
     *
     * @param values primitive double values to check non-membership against. Must not be {@code null} or empty.
     * @return a NotIn condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty
     * @see NotIn
     * @see Filters#notIn(String, double[])
     */
    public NotIn notIn(final double[] values) {
        return Filters.notIn(propName, values);
    }

    /**
     * Creates a NOT IN condition for this property with a collection of values.
     * This is similar to {@link #notIn(Object...)} but accepts a collection instead of varargs.
     * Useful when the values are already in a collection or list.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Integer> excludedIds = Arrays.asList(100, 200, 300);
     * NamedProperty.of("id").notIn(excludedIds);
     * // SQL: id NOT IN (100, 200, 300)
     *
     * List<String> blockedDepartments = Arrays.asList("Temp", "Archived");
     * NamedProperty.of("department").notIn(blockedDepartments);
     * // SQL: department NOT IN ('Temp', 'Archived')
     * }</pre>
     *
     * @param values collection of values to check non-membership against (must not be {@code null} or empty)
     * @return a NotIn condition for this property
     * @throws IllegalArgumentException if {@code values} is {@code null} or empty, or contains a {@code null} element, a
     *                                  {@link Condition} (other than a {@link SqlExpression} containing a SQL token and no unterminated block comment or a scalar {@link SubQuery}),
     *                                  a structured {@link SubQuery} whose known, non-wildcard projection does not contain exactly
     *                                  one column, a cyclic object array, or a {@link NamedProperty}
     * @see NotIn
     * @see Filters#notIn(String, Collection)
     */
    public NotIn notIn(final Collection<?> values) {
        return Filters.notIn(propName, values);
    }

    /**
     * Creates a NOT IN condition for this property with a subquery.
     * This generates a condition that checks if the property value is not contained in the
     * result set returned by the specified subquery.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT id FROM blacklisted_users");
     * NamedProperty.of("user_id").notIn(subQuery);
     * // SQL: user_id NOT IN (SELECT id FROM blacklisted_users)
     * }</pre>
     *
     * @param subQuery the subquery to check non-membership against (must not be {@code null}); if it has a
     *            known, non-wildcard structured projection, that projection must contain exactly one column
     * @return a NotInSubQuery condition for this property
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}, is uninitialized (reports a {@code null} operator),
     *             or has a known, non-wildcard structured projection with a column count other than one
     * @see NotInSubQuery
     * @see Filters#notIn(String, SubQuery)
     */
    public NotInSubQuery notIn(final SubQuery subQuery) {
        return Filters.notIn(propName, subQuery);
    }

    /**
     * Generates the hash code for this NamedProperty based on the property name.
     * Two NamedProperty instances with the same property name will have the same hash code,
     * ensuring correct behavior in hash-based collections.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * int hash = NamedProperty.of("age").hashCode();                                  // "age".hashCode()
     * boolean sameName = hash == NamedProperty.of("age").hashCode();                  // true (same name)
     * boolean sameHashAfterCaseChange = hash == NamedProperty.of("Age").hashCode();   // false (different case)
     * }</pre>
     *
     * @return hash code of the property name
     */
    @Override
    public int hashCode() {
        return propName == null ? 0 : propName.hashCode();
    }

    /**
     * Checks if this NamedProperty is equal to another object.
     * Two instances are equal if they have the exact same runtime class and property name.
     * The property-name comparison is case-sensitive and requires an exact match.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * new NamedProperty("age").equals(new NamedProperty("age"));   // returns true (same name)
     * NamedProperty.of("age").equals(NamedProperty.of("age"));     // true — same property name (structural equality)
     * new NamedProperty("age").equals(new NamedProperty("Age"));   // returns false (case-sensitive)
     * new NamedProperty("age").equals("age");                      // returns false (not a NamedProperty)
     * }</pre>
     *
     * @param obj the object to compare with
     * @return {@code true} if the objects have the same runtime class and property name, {@code false} otherwise
     */
    @Override
    public boolean equals(final Object obj) {
        if (this == obj) {
            return true;
        }

        if (obj == null || getClass() != obj.getClass()) {
            return false;
        }

        return N.equals(((NamedProperty) obj).propName, propName);
    }

    /**
     * Returns the property name of this {@code NamedProperty}, or {@code "null"} for an uninitialized
     * serialization-framework instance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty.of("age").toString();          // returns "age"
     * NamedProperty.of("user.email").toString();   // returns "user.email" (returned verbatim, no quoting)
     * }</pre>
     *
     * @return the property name, or the string {@code "null"} for an uninitialized instance
     */
    @Override
    public String toString() {
        return propName == null ? Strings.NULL : propName;
    }

}
