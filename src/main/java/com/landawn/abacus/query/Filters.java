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

package com.landawn.abacus.query;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.condition.All;
import com.landawn.abacus.query.condition.And;
import com.landawn.abacus.query.condition.Any;
import com.landawn.abacus.query.condition.Between;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.CrossJoin;
import com.landawn.abacus.query.condition.Equal;
import com.landawn.abacus.query.condition.Except;
import com.landawn.abacus.query.condition.Exists;
import com.landawn.abacus.query.condition.FullJoin;
import com.landawn.abacus.query.condition.GreaterThan;
import com.landawn.abacus.query.condition.GreaterThanOrEqual;
import com.landawn.abacus.query.condition.GroupBy;
import com.landawn.abacus.query.condition.Having;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.InSubQuery;
import com.landawn.abacus.query.condition.InnerJoin;
import com.landawn.abacus.query.condition.Intersect;
import com.landawn.abacus.query.condition.Is;
import com.landawn.abacus.query.condition.IsInfinite;
import com.landawn.abacus.query.condition.IsNaN;
import com.landawn.abacus.query.condition.IsNot;
import com.landawn.abacus.query.condition.IsNotInfinite;
import com.landawn.abacus.query.condition.IsNotNaN;
import com.landawn.abacus.query.condition.IsNotNull;
import com.landawn.abacus.query.condition.IsNull;
import com.landawn.abacus.query.condition.Join;
import com.landawn.abacus.query.condition.Junction;
import com.landawn.abacus.query.condition.LeftJoin;
import com.landawn.abacus.query.condition.LessThan;
import com.landawn.abacus.query.condition.LessThanOrEqual;
import com.landawn.abacus.query.condition.Like;
import com.landawn.abacus.query.condition.Limit;
import com.landawn.abacus.query.condition.Minus;
import com.landawn.abacus.query.condition.NamedProperty;
import com.landawn.abacus.query.condition.NaturalJoin;
import com.landawn.abacus.query.condition.Not;
import com.landawn.abacus.query.condition.NotBetween;
import com.landawn.abacus.query.condition.NotEqual;
import com.landawn.abacus.query.condition.NotExists;
import com.landawn.abacus.query.condition.NotIn;
import com.landawn.abacus.query.condition.NotInSubQuery;
import com.landawn.abacus.query.condition.NotLike;
import com.landawn.abacus.query.condition.On;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.Or;
import com.landawn.abacus.query.condition.OrderBy;
import com.landawn.abacus.query.condition.RightJoin;
import com.landawn.abacus.query.condition.Some;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Union;
import com.landawn.abacus.query.condition.UnionAll;
import com.landawn.abacus.query.condition.Using;
import com.landawn.abacus.query.condition.Where;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Factory class for creating SQL {@link Condition} objects used in query construction.
 * Provides methods for all standard SQL comparison, logical, pattern matching, and subquery operations.
 *
 * <p>Unless an example explicitly uses a builder, its SQL fragment shows the condition's standalone
 * literal rendering. A parameterized or named {@link SqlBuilder} renders ordinary values as
 * placeholders and collects their bindings instead. Parameterless comparison factories such as
 * {@link #equal(String)} use {@link #QME} and do not supply a binding value.</p>
 *
 * <p><b>Warning:</b> Value-based methods (e.g., {@code equal}, {@code in}, {@code between}) capture structured
 * values that are later rendered according to the {@link SqlBuilder} policy. APIs that accept raw SQL fragments
 * (e.g., {@code expr(...)}) treat those fragments as SQL rather than bind values; detected identifiers may still
 * be converted by the builder's naming policy. Raw fragments must not be built from untrusted data.</p>
 *
 * <p><b>API Categories:</b></p>
 * <ul>
 *   <li><b>Comparison:</b> {@code equal/eq}, {@code notEqual/ne}, {@code greaterThan/gt}, {@code lessThan/lt},
 *       {@code greaterThanOrEqual/ge}, {@code lessThanOrEqual/le}</li>
 *   <li><b>Range/Collection:</b> {@code between}, {@code notBetween}, {@code in}, {@code notIn}
 *       (range/keyword factories intentionally have <b>no</b> short alias; the former {@code bt}
 *       alias for {@code between} was removed)</li>
 *   <li><b>Pattern Matching:</b> {@code like}, {@code notLike}, {@code contains}, {@code notContains},
 *       {@code startsWith}, {@code notStartsWith}, {@code endsWith}, {@code notEndsWith}</li>
 *   <li><b>Null/Boolean Checks:</b> {@code isNull}, {@code isNotNull}, {@code isTrue}, {@code isFalse}</li>
 *   <li><b>Logical:</b> {@code and}, {@code or}, {@code not}</li>
 *   <li><b>Subquery:</b> {@code subQuery}, {@code exists}, {@code notExists}, {@code in(String, SubQuery)}, {@code notIn(String, SubQuery)}</li>
 *   <li><b>Joins:</b> {@code join}, {@code leftJoin}, {@code rightJoin}, {@code innerJoin},
 *       {@code fullJoin}, {@code crossJoin}, {@code naturalJoin}</li>
 *   <li><b>Clauses:</b> {@code where}, {@code having}, {@code groupBy}, {@code orderBy},
 *       {@code limit}, {@code on}, {@code using}</li>
 *   <li><b>Set operations:</b> {@code union}, {@code unionAll}, {@code intersect}, {@code except}, {@code minus}</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Basic conditions
 * Condition active = Filters.equal("status", "ACTIVE");
 * Condition adult = Filters.greaterThanOrEqual("age", 18);
 *
 * // Composite conditions
 * Condition filter = Filters.and(
 *     Filters.equal("department", "Engineering"),
 *     Filters.or(
 *         Filters.greaterThan("salary", 75000),
 *         Filters.equal("level", "Senior")
 *     ),
 *     Filters.isNotNull("manager_id")
 * );
 *
 * // Collection and range
 * Condition statusFilter = Filters.in("status", Arrays.asList("PENDING", "APPROVED"));
 * Condition priceRange = Filters.between("price", 100.0, 500.0);
 * }</pre>
 *
 * @see Condition
 * @see SqlExpression
 * @see SqlBuilder
 */
public final class Filters {
    /**
     * A SQL expression representing a question mark literal ({@code ?}) for use in parameterized SQL queries.
     * This constant is used when creating conditions with placeholders for prepared statements.
     * Its standalone representation is {@code ?}; a {@link SqlBuilder} renders the placeholder using
     * its SQL policy, for example {@code :age} for a named-SQL equality on {@code age}. The placeholder
     * contributes no value to the condition's or builder's parameter list, so the execution layer must
     * supply its binding separately.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Create a parameterized condition; the parameterless equal(String) overload uses QME internally
     * Equal condition = Filters.equal("age");
     * }</pre>
     *
     */
    public static final SqlExpression QME = SqlExpression.of(SK.QUESTION_MARK);

    /** A SQL expression representing {@code "1 < 2"} which always evaluates to {@code true}. */
    private static final SqlExpression ALWAYS_TRUE = SqlExpression.of("1 < 2");

    /** A SQL expression representing {@code "1 > 2"} which always evaluates to {@code false}. */
    private static final SqlExpression ALWAYS_FALSE = SqlExpression.of("1 > 2");

    /** SQL boolean literals used by {@link #isTrue(String)} and {@link #isFalse(String)}. */
    private static final SqlExpression SQL_TRUE = SqlExpression.of("TRUE");
    private static final SqlExpression SQL_FALSE = SqlExpression.of("FALSE");

    /**
     * Prevents instantiation of this utility class; all members are static.
     */
    private Filters() {
        // utility class
    }

    /**
     * Returns a condition that always evaluates to true.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Condition condition = includeFilter ? Filters.equal("status", "active")
     *                                    : Filters.alwaysTrue();
     * // Filters.alwaysTrue() renders the literal: 1 < 2
     * }</pre>
     *
     * @return an {@link SqlExpression} that always evaluates to true (1 &lt; 2)
     * @deprecated dangerous; could silently bypass all filtering, returning all rows.
     *             Avoid using this method; restructure the conditional logic instead.
     */
    @Deprecated
    public static SqlExpression alwaysTrue() {
        return ALWAYS_TRUE;
    }

    /**
     * Returns a condition that always evaluates to false.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Condition condition = excludeAll ? Filters.alwaysFalse()
     *                                  : Filters.equal("status", "active");
     * // Filters.alwaysFalse() renders the literal: 1 > 2
     * }</pre>
     *
     * @return an {@link SqlExpression} that always evaluates to false (1 &gt; 2)
     * @deprecated dangerous; could silently return zero rows.
     *             Avoid using this method; restructure the conditional logic instead.
     */
    @Deprecated
    public static SqlExpression alwaysFalse() {
        return ALWAYS_FALSE;
    }

    /**
     * Creates (or returns a cached) {@link NamedProperty} instance representing a property/column name.
     * This is used to reference database columns through a dedicated value object that exposes a
     * fluent condition-building API. Instances are cached by {@link NamedProperty#of(String)} so
     * repeated calls with the same name can reuse an instance.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NamedProperty prop = Filters.namedProperty("user_name");
     * // Renders as: user_name
     * }</pre>
     *
     * @param propName the name of the property/column (must not be {@code null}, empty, or blank)
     * @return a {@link NamedProperty} instance
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    @Beta
    public static NamedProperty namedProperty(final String propName) {
        return NamedProperty.of(propName);
    }

    /**
     * Creates an {@link SqlExpression} from a string literal.
     * This allows for custom SQL expressions to be included in queries.
     *
     * <p><b>Warning:</b> The literal is treated as SQL rather than as a bind value. A builder may
     * still apply its naming policy to detected identifiers. Do not pass unsanitized user input —
     * use parameterized condition factories (e.g. {@link #equal(String, Object)}) instead to avoid
     * SQL injection.</p>
     *
     * <p>Equivalent to {@link SqlExpression#of(String)}: each call creates an independent instance; expression
     * text is neither interned nor cached.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlExpression expr = Filters.expr("UPPER(name) = 'JOHN'");
     * // SQL fragment: UPPER(name) = 'JOHN'
     * }</pre>
     *
     * @param literal the SQL expression as a string (must not be {@code null})
     * @return an {@link SqlExpression} instance
     * @throws IllegalArgumentException if {@code literal} is {@code null}
     */
    public static SqlExpression expr(final String literal) {
        return SqlExpression.of(literal);
    }

    /**
     * Creates a negation condition that represents the logical {@code NOT} of the provided condition.
     *
     * <p>This method creates a {@link Not} condition that inverts the result of the wrapped condition.
     * It can be used to negate any other condition type, such as {@link Equal}, {@link Like}, {@link In}, {@link Between}, etc.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Create a NOT LIKE condition
     * Like likeCondition = Filters.like("name", "%test%");
     * Not notLike = Filters.not(likeCondition);
     * // SQL fragment: NOT (name LIKE '%test%')
     *
     * // Create a NOT IN condition
     * Not notIn = Filters.not(Filters.in("status", Arrays.asList("inactive", "deleted")));
     * // SQL fragment: NOT (status IN ('inactive', 'deleted'))
     *
     * // Create a NOT BETWEEN condition
     * Not notBetween = Filters.not(Filters.between("age", 18, 65));
     * // SQL fragment: NOT (age BETWEEN 18 AND 65)
     *
     * // Create a complex negated condition
     * Not complexNot = Filters.not(Filters.and(
     *     Filters.equal("status", "active"),
     *     Filters.greaterThan("age", 18),
     *     Filters.like("email", "%@company.com")
     * ));
     * // SQL fragment: NOT (((status = 'active') AND (age > 18) AND (email LIKE '%@company.com')))
     * }</pre>
     *
     * @param condition the condition to negate (must not be {@code null} and must be a composable condition)
     * @return a {@link Not} condition that wraps and negates the provided condition
     * @throws IllegalArgumentException if {@code condition} is {@code null}, or is or contains a non-composable component — a
     *             condition with a {@code null} operator, a Criteria, a clause
     *             (for example {@code WHERE}, {@code HAVING}, or {@code ORDER BY}), an {@code ON}/{@code USING} connector,
     *             an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery}, or a blank or comment-only
     *             {@link SqlExpression}
     * @see Not
     * @see Condition
     */
    public static Not not(final Condition condition) {
        return new Not(condition);
    }

    /**
     * Creates a {@link Binary} condition with the specified property name, operator, and value.
     * This is a general factory for creating conditions with a binary comparison/membership
     * {@link Operator}, useful when one of the convenience factories (e.g. {@link #equal(String, Object)},
     * {@link #greaterThan(String, Object)}) does not cover the desired operator.
     *
     * <p>The {@code operator} must be a valid binary comparison or membership operator: one of
     * {@link Operator#EQUAL}, {@link Operator#NOT_EQUAL}, {@link Operator#NOT_EQUAL_ANSI},
     * {@link Operator#GREATER_THAN}, {@link Operator#GREATER_THAN_OR_EQUAL}, {@link Operator#LESS_THAN},
     * {@link Operator#LESS_THAN_OR_EQUAL}, {@link Operator#LIKE}, {@link Operator#NOT_LIKE},
     * {@link Operator#IS}, {@link Operator#IS_NOT}, {@link Operator#IN}, or {@link Operator#NOT_IN}.
     * Structural operators (such as {@code WHERE}, {@code JOIN}, {@code AND}, {@code OR},
     * {@code UNION}, {@code BETWEEN}, {@code EXISTS}) are <b>not</b> binary {@code propName OP value}
     * predicates and are rejected with an {@link IllegalArgumentException}.</p>
     *
     * <p>The result is always a plain {@link Binary}, never one of the typed subclasses (such as {@link Equal}
     * or {@link In}) returned by the convenience factories. Condition equality is class-sensitive, so
     * {@code Filters.binary("x", Operator.EQUAL, 1)} is not {@code equals} to {@code Filters.equal("x", 1)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Binary condition = Filters.binary("price", Operator.GREATER_THAN, 100);
     * // SQL fragment: price > 100
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param operator the binary comparison or membership operator to use (must not be {@code null}; structural operators are rejected)
     * @param propValue the value to compare against: a literal, an {@link SqlExpression}, or a scalar
     *                  {@link SubQuery}. {@code null} is accepted only for {@code EQUAL}, {@code NOT_EQUAL},
     *                  {@code NOT_EQUAL_ANSI}, {@code IS} and {@code IS_NOT} (rendering {@code IS NULL}/{@code IS NOT NULL});
     *                  {@code IS}/{@code IS_NOT} otherwise accept only a {@code Boolean} (normalized to the
     *                  {@code TRUE}/{@code FALSE} keyword, never a bind parameter) or an {@link SqlExpression} —
     *                  the {@link SqlExpression} is rendered verbatim, so this overload (unlike
     *                  {@link #binary(String, Operator)}) still lets {@code Filters.QME} through and produces the
     *                  unbindable {@code propName IS ?}; for
     *                  {@code IN}/{@code NOT_IN} a non-empty {@link Collection} or array without {@code null}
     *                  elements (copied defensively), an {@link SqlExpression}, or a single-column {@link SubQuery}
     * @return a {@link Binary} condition
     * @throws IllegalArgumentException if {@code operator} is {@code null}; if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank; if {@code operator}
     *                                  is not a valid binary comparison/membership operator (e.g. a structural
     *                                  operator); if {@code propValue} is {@code null} for any operator other than
     *                                  {@code EQUAL}, {@code NOT_EQUAL}, {@code NOT_EQUAL_ANSI}, {@code IS} or {@code IS_NOT};
     *                                  if an {@code IS}/{@code IS_NOT} operand is not {@code null}, a {@code Boolean}, or an
     *                                  {@link SqlExpression}; if, for an {@code IN}/{@code NOT_IN} operator, {@code propValue}
     *                                  is not a non-empty {@link Collection}, a non-empty array, or a {@link Condition}, or the
     *                                  collection or array contains a {@code null} element; if a condition-valued operand is
     *                                  any other {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or
     *                                  {@code ON}/{@code USING} connector) or a blank or comment-only {@link SqlExpression}; or if an
     *                                  {@link All}/{@link Any}/{@link Some} operand is used anywhere other than the direct
     *                                  RHS of a compatible scalar comparison; or if {@code propValue}, or an element of an
     *                                  {@code IN}/{@code NOT_IN} collection or array, is a cyclic object array
     */
    public static Binary binary(final String propName, final Operator operator, final Object propValue) {
        return new Binary(propName, operator, propValue);
    }

    /**
     * Creates a parameterized {@link Binary} condition for use with prepared statements.
     * The condition uses a question mark ({@code ?}) placeholder in place of the value, which is
     * provided later when the statement is executed. This is the parameterized counterpart of
     * {@link #binary(String, Operator, Object)}, mirroring pairs such as
     * {@link #equal(String, Object)} / {@link #equal(String)}.
     *
     * <p><b>Note:</b> {@link Operator#IN}, {@link Operator#NOT_IN}, {@link Operator#IS} and {@link Operator#IS_NOT} are
     * rejected because this scalar-placeholder form would otherwise render invalid SQL such as {@code propName IN ?} or
     * {@code propName IS ?}. Use {@link #in(String, Object...)} or {@link #notIn(String, Object...)} for membership tests,
     * and {@link #is(String, Object)} / {@link #isNot(String, Object)} (or {@link #isNull(String)},
     * {@link #isNotNull(String)}, {@link #isTrue(String)}, {@link #isFalse(String)}) for {@code IS} predicates.
     * The guard covers this overload only: the 3-arg {@link #binary(String, Operator, Object)} form (and
     * {@link #is(String, Object)}) deliberately accepts an explicit {@link SqlExpression} right-hand side, so
     * {@code binary("x", Operator.IS, Filters.QME)} still renders {@code x IS ?} — with that escape hatch the
     * caller owns the rendered SQL.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Binary condition = Filters.binary("price", Operator.GREATER_THAN);
     * // SQL fragment: price > ?
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param operator the binary comparison operator to use (must not be {@code null}; membership, {@code IS}/{@code IS NOT},
     *                 and structural operators are rejected)
     * @return a {@link Binary} condition with a {@code ?} placeholder value
     * @throws IllegalArgumentException if {@code operator} is {@code null}, if {@code propName} is {@code null}, empty, or blank,
     *                                  or if {@code operator} is {@code IN}, {@code NOT_IN}, {@code IS}, {@code IS_NOT}, or is not a valid
     *                                  binary comparison operator
     * @see #binary(String, Operator, Object)
     */
    public static Binary binary(final String propName, final Operator operator) {
        if (operator == Operator.IN || operator == Operator.NOT_IN) {
            throw new IllegalArgumentException("Use Filters.in(...) or Filters.notIn(...) for membership conditions");
        }

        if (operator == Operator.IS || operator == Operator.IS_NOT) {
            throw new IllegalArgumentException(
                    "Use Filters.is(...)/isNot(...) (or isNull/isNotNull/isTrue/isFalse) for IS predicates; 'propName IS ?' is not valid SQL");
        }

        return new Binary(propName, operator, QME);
    }

    /**
     * Creates an equality condition ({@code =}) for the specified property and value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Equal condition = Filters.equal("username", "john_doe");
     * // SQL fragment: username = 'john_doe'
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the value to compare for equality: a literal, {@code null} (renders as {@code IS NULL}),
     *                  an {@link SqlExpression}, a scalar {@link SubQuery}, or a direct {@link All}/{@link Any}/{@link Some} operand
     * @return an {@link Equal} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other {@link Condition}
     *                                  (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING} connector, or a
     *                                  nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue} is a cyclic
     *                                  object array
     */
    public static Equal equal(final String propName, final Object propValue) { //NOSONAR
        return new Equal(propName, propValue);
    }

    /**
     * Creates a parameterized equality condition for use with prepared statements.
     * The value will be represented by a question mark ({@code ?}) placeholder.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Equal condition = Filters.equal("user_id");
     * // SQL fragment: user_id = ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link Equal} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static Equal equal(final String propName) {//NOSONAR
        return equal(propName, QME);
    }

    /**
     * Creates an equality condition ({@code =}) for the specified property and value.
     * This is a shorthand alias for {@link #equal(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Equal condition = Filters.eq("status", "active");
     * // SQL fragment: status = 'active'
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the value to compare for equality: a literal, {@code null} (renders as {@code IS NULL}),
     *                  an {@link SqlExpression}, a scalar {@link SubQuery}, or a direct {@link All}/{@link Any}/{@link Some} operand
     * @return an {@link Equal} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other {@link Condition}
     *                                  (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING} connector, or a
     *                                  nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue} is a cyclic
     *                                  object array
     */
    public static Equal eq(final String propName, final Object propValue) {
        return equal(propName, propValue);
    }

    /**
     * Creates a parameterized equality condition for use with prepared statements.
     * This is a shorthand alias for {@link #equal(String)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Equal condition = Filters.eq("email");
     * // SQL fragment: email = ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link Equal} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static Equal eq(final String propName) {
        return equal(propName);
    }

    /**
     * Creates an {@code OR} condition from a map where each entry represents a property-value equality check
     * across <b>different</b> columns/properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> props = new LinkedHashMap<>();
     * props.put("name", "John");
     * props.put("email", "john@example.com");
     * Or condition = Filters.anyEqual(props);
     * // SQL fragment: ((name = 'John') OR (email = 'john@example.com'))
     * }</pre>
     *
     * <p>Note: despite the similar name, this is a different operation from
     * {@link NamedProperty#equalsAny(Object...)}: {@code anyEqual} tests one value for each of
     * several properties, while {@code equalsAny} tests several candidate values for one property.</p>
     *
     * @param props map of property names to values (must not be empty). Entries are consumed once during
     *              this call; later additions, removals, and value replacements in the map do not affect
     *              the returned condition. Mutable value objects follow {@link Binary}'s copying rules
     * @return an {@link Or} condition
     * @throws IllegalArgumentException if {@code props} is {@code null} or empty, or any property name key is {@code null}, empty, or blank;
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     * @see NamedProperty#equalsAny(Object...)
     */
    public static Or anyEqual(final Map<String, ?> props) {
        return or(equalConditions(props, "'props' cannot be null or empty"));
    }

    /**
     * Creates an {@code OR} condition from an entity object using its selectable top-level properties.
     * Each selected property of the entity will be included as an equality check in the {@code OR} condition
     * across <b>different</b> columns/properties.
     *
     * <p>Properties whose value is {@code null} are included too and render as {@code propName IS NULL}
     * (see {@link #equal(String, Object)}), so any row with one of those columns {@code NULL} matches; use
     * {@link #anyEqual(Object, Collection)} to restrict the properties.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User("John", "john@example.com");
     * Or condition = Filters.anyEqual(user);
     * // If User's only selectable properties are name followed by email:
     * // SQL fragment: ((name = 'John') OR (email = 'john@example.com'))
     * }</pre>
     *
     * @param entity the entity object whose properties will be used
     * @return an {@link Or} condition
     * @throws IllegalArgumentException if {@code entity} is {@code null}, is a map (use {@link #anyEqual(Map)}),
     *                                  or its class is not a bean class or declares no selectable property;
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading a selected bean property or invoking its getter fails
     */
    public static Or anyEqual(final Object entity) {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgument(!(entity instanceof Map), "entity must be a bean object; use anyEqual(Map) for maps");

        final List<String> propNames = selectablePropNames(entity.getClass());
        return or(equalConditions(entity, checkReadableProperties(entity.getClass(), propNames), propNames));
    }

    /**
     * Creates an {@code OR} condition from an entity object using only the specified properties.
     * Each property forms an equality check in the {@code OR} condition
     * across <b>different</b> columns/properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User("John", "john@example.com", 25);
     * Or condition = Filters.anyEqual(user, Arrays.asList("name", "email"));
     * // Only uses name and email, ignores age
     * }</pre>
     *
     * @param entity the entity object
     * @param includedPropNames the property names to include (must not be empty). Names are consumed once
     *                          during this call; subsequent mutations do not affect the returned condition
     * @return an {@link Or} condition
     * @throws IllegalArgumentException if {@code entity} is {@code null} or is a map, or if
     *                                  {@code includedPropNames} is {@code null}, empty, or contains a
     *                                  {@code null}, empty, blank, or unreadable name; if the class of
     *                                  {@code entity} is not a bean class (declares no bean property);
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading a selected bean property or invoking its getter fails
     */
    public static Or anyEqual(final Object entity, final Collection<String> includedPropNames) {
        return or(equalConditions(entity, includedPropNames));
    }

    /**
     * Creates an {@code OR} condition with two property-value pairs
     * across <b>different</b> columns/properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Or condition = Filters.anyEqual("name", "John", "email", "john@example.com");
     * // SQL fragment: ((name = 'John') OR (email = 'john@example.com'))
     * }</pre>
     *
     * @param propName1 first property name
     * @param propValue1 first property value
     * @param propName2 second property name
     * @param propValue2 second property value
     * @return an {@link Or} condition
     * @throws IllegalArgumentException if any property name is {@code null}, empty, or blank;
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     */
    public static Or anyEqual(final String propName1, final Object propValue1, final String propName2, final Object propValue2) {
        return equal(propName1, propValue1).or(equal(propName2, propValue2));
    }

    /**
     * Creates an {@code OR} condition with three property-value pairs
     * across <b>different</b> columns/properties.
     *
     * <p>This is the largest positional-pair overload. For more than three pairs, prefer the map-based
     * {@link #anyEqual(Map)} form (using a {@link java.util.LinkedHashMap} to preserve order): pairing
     * names and values positionally becomes increasingly error-prone as the argument count grows, since a
     * transposed name/value is not caught by the compiler.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Or condition = Filters.anyEqual("status", "active", "type", "premium", "verified", true);
     * // SQL fragment: ((status = 'active') OR (type = 'premium') OR (verified = true))
     * }</pre>
     *
     * @param propName1 first property name
     * @param propValue1 first property value
     * @param propName2 second property name
     * @param propValue2 second property value
     * @param propName3 third property name
     * @param propValue3 third property value
     * @return an {@link Or} condition
     * @throws IllegalArgumentException if any property name is {@code null}, empty, or blank;
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     */
    public static Or anyEqual(final String propName1, final Object propValue1, final String propName2, final Object propValue2, final String propName3,
            final Object propValue3) {
        return or(equal(propName1, propValue1), equal(propName2, propValue2), equal(propName3, propValue3));
    }

    /**
     * Creates an {@code AND} condition from a map where each entry represents a property-value equality check
     * across <b>different</b> columns/properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> props = new LinkedHashMap<>();
     * props.put("status", "active");
     * props.put("type", "premium");
     * And condition = Filters.allEqual(props);
     * // SQL fragment: ((status = 'active') AND (type = 'premium'))
     * }</pre>
     *
     * @param props map of property names to values (must not be empty). Entries are consumed once during
     *              this call; later additions, removals, and value replacements in the map do not affect
     *              the returned condition. Mutable value objects follow {@link Binary}'s copying rules
     * @return an {@link And} condition
     * @throws IllegalArgumentException if {@code props} is {@code null} or empty, or any property name key is {@code null}, empty, or blank;
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     */
    public static And allEqual(final Map<String, ?> props) {
        return and(equalConditions(props, "'props' cannot be null or empty"));
    }

    /**
     * Builds one {@link Equal} condition per entry of the given property map, in the map's iteration order.
     * Each entry is read once during this call, so concurrent mutation of a live map cannot desynchronize
     * validation and iteration.
     *
     * @param props map of property names to values (must not be {@code null} or empty, and every key must
     *              be a non-{@code null} {@link String})
     * @param emptyErrorMessage exception message used if {@code props} or its materialized entry snapshot is empty
     * @return a non-empty list of {@link Equal} conditions, one per map entry
     * @throws IllegalArgumentException if {@code props} is {@code null} or empty, if any entry is {@code null},
     *                                  if any key is not a non-blank {@link String}, or if any value is rejected by
     *                                  {@link #equal(String, Object)}
     */
    private static List<Condition> equalConditions(final Map<?, ?> props, final String emptyErrorMessage) {
        if (N.isEmpty(props)) {
            throw new IllegalArgumentException(emptyErrorMessage);
        }

        final List<Condition> conditions = new ArrayList<>(props.size());

        // Read each entry once so live maps cannot desynchronize branch selection, allocation and iteration.
        for (final Map.Entry<?, ?> prop : props.entrySet()) {
            N.checkArgument(prop != null, "Map entries must not be null");
            final Object propName = prop.getKey();
            N.checkArgument(propName instanceof String, "Map keys must be non-null String values: %s", propName);
            conditions.add(equal((String) propName, prop.getValue()));
        }

        if (conditions.isEmpty()) {
            throw new IllegalArgumentException(emptyErrorMessage);
        }

        return conditions;
    }

    /**
     * Creates an {@code AND} condition from an entity object using its selectable top-level properties.
     * Each selected property of the entity will be included as an equality check in the {@code AND} condition
     * across <b>different</b> columns/properties.
     *
     * <p>Properties whose value is {@code null} are included too and render as {@code propName IS NULL}
     * (see {@link #equal(String, Object)}), and unset primitive properties contribute their default value (for
     * example {@code status = 0}); use {@link #allEqual(Object, Collection)} to restrict the properties.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User("John", "john@example.com", 25);
     * And condition = Filters.allEqual(user);
     * // If User's only selectable properties are name, email and age, in that order:
     * // SQL fragment: ((name = 'John') AND (email = 'john@example.com') AND (age = 25))
     * }</pre>
     *
     * @param entity the entity object whose properties will be used
     * @return an {@link And} condition
     * @throws IllegalArgumentException if {@code entity} is {@code null}, is a map (use {@link #allEqual(Map)}),
     *                                  or its class is not a bean class or declares no selectable property;
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading a selected bean property or invoking its getter fails
     */
    public static And allEqual(final Object entity) {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgument(!(entity instanceof Map), "entity must be a bean object; use allEqual(Map) for maps");

        final List<String> propNames = selectablePropNames(entity.getClass());
        return and(equalConditions(entity, checkReadableProperties(entity.getClass(), propNames), propNames));
    }

    /**
     * Creates an {@code AND} condition from an entity object using only the specified properties.
     * Each property forms an equality check in the {@code AND} condition
     * across <b>different</b> columns/properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User("John", "john@example.com", 25);
     * And condition = Filters.allEqual(user, Arrays.asList("email", "age"));
     * // Only uses email and age, ignores name
     * }</pre>
     *
     * @param entity the entity object
     * @param includedPropNames the property names to include (must not be empty). Names are consumed once
     *                          during this call; subsequent mutations do not affect the returned condition
     * @return an {@link And} condition
     * @throws IllegalArgumentException if {@code entity} is {@code null} or is a map, or if
     *                                  {@code includedPropNames} is {@code null}, empty, or contains a
     *                                  {@code null}, empty, blank, or unreadable name; if the class of
     *                                  {@code entity} is not a bean class (declares no bean property);
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading a selected bean property or invoking its getter fails
     */
    public static And allEqual(final Object entity, final Collection<String> includedPropNames) {
        return and(equalConditions(entity, includedPropNames));
    }

    /**
     * Builds one {@link Equal} condition per requested property of the given entity bean, reading each
     * property value from the bean. This is the shared implementation behind the entity-based
     * {@code anyEqual}/{@code allEqual}/{@code anyOfAllEqual} overloads.
     *
     * @param entity the bean whose property values are read (must not be {@code null} or a {@link Map})
     * @param includedPropNames the property names to read (must not be {@code null} or empty)
     * @return a non-empty list of {@link Equal} conditions, one per included property name
     * @throws IllegalArgumentException if {@code entity} is {@code null} or a {@link Map}, if
     *                                  {@code includedPropNames} is {@code null} or empty, if the class of
     *                                  {@code entity} is not a bean class, if {@code includedPropNames} contains a
     *                                  {@code null}, empty, blank, or unreadable name, or if a property value is
     *                                  rejected by {@link #equal(String, Object)}
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading a selected bean property or invoking its getter fails
     */
    private static List<Condition> equalConditions(final Object entity, final Collection<String> includedPropNames) {
        N.checkArgNotNull(entity, cs.entity);
        N.checkArgument(!(entity instanceof Map), "entity must be a bean object; use the map overload for maps");
        N.checkArgNotEmpty(includedPropNames, cs.includedPropNames);
        final List<String> propNameSnapshot = new ArrayList<>(includedPropNames);
        N.checkArgNotEmpty(propNameSnapshot, cs.includedPropNames);

        for (final String propName : propNameSnapshot) {
            N.checkArgument(!Strings.isBlank(propName), "Property name must not be null, empty, or blank");
        }

        return equalConditions(entity, checkReadableProperties(entity.getClass(), propNameSnapshot), propNameSnapshot);
    }

    /**
     * Resolved bean metadata and direct {@link PropInfo} slots for a fixed property-name list;
     * a slot is {@code null} when the corresponding property name is a nested path that must be
     * read through {@link BeanInfo#getPropValue(Object, String)}.
     */
    private record ResolvedEntityProps(BeanInfo beanInfo, PropInfo[] propInfos) {
    }

    /**
     * Builds one {@link Equal} condition per property from an entity whose property names were
     * already validated by {@link #checkReadableProperties(Class, List)}.
     *
     * @param entity the non-null bean whose property values are read
     * @param resolvedProps the resolved entity metadata returned by {@code checkReadableProperties}
     * @param propNames the non-empty, already-resolved property names to read
     * @return a non-empty list of {@link Equal} conditions, one per property name
     * @throws IllegalArgumentException if a property value is rejected by {@link #equal(String, Object)}
     * @throws RuntimeException if reading a selected bean property or invoking its getter fails
     */
    private static List<Condition> equalConditions(final Object entity, final ResolvedEntityProps resolvedProps, final List<String> propNames) {
        final int size = propNames.size();
        final List<Condition> conditions = new ArrayList<>(size);
        final BeanInfo entityInfo = resolvedProps.beanInfo;
        final PropInfo[] propInfos = resolvedProps.propInfos;

        for (int i = 0; i < size; i++) {
            final String propName = propNames.get(i);
            final PropInfo propInfo = propInfos[i];
            final Object propValue = propInfo != null ? propInfo.getPropValue(entity) : entityInfo.getPropValue(entity, propName);
            conditions.add(equal(propName, propValue));
        }

        return conditions;
    }

    /**
     * Resolves every requested property for {@code entityClass} before any bean getter is invoked.
     *
     * @param entityClass the non-null entity class whose metadata is inspected
     * @param propNames the non-null, nonblank property names to resolve
     * @return the resolved entity metadata and direct {@link PropInfo} slots used to read the properties
     * @throws IllegalArgumentException if the entity class has invalid bean metadata or a property name cannot be resolved
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    private static ResolvedEntityProps checkReadableProperties(final Class<?> entityClass, final List<String> propNames) {
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);
        final int size = propNames.size();
        final PropInfo[] propInfos = new PropInfo[size];

        for (int i = 0; i < size; i++) {
            final String propName = propNames.get(i);
            final PropInfo propInfo = entityInfo.getPropInfo(propName);

            if (propInfo == null) {
                N.checkArgument(!entityInfo.getPropInfoChain(propName).isEmpty(), "No getter method found with property name: %s in class: %s", propName,
                        entityInfo.canonicalClassName);
            }

            propInfos[i] = propInfo;
        }

        return new ResolvedEntityProps(entityInfo, propInfos);
    }

    /**
     * Creates an {@code AND} condition with two property-value pairs
     * across <b>different</b> columns/properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.allEqual("status", "active", "type", "premium");
     * // SQL fragment: ((status = 'active') AND (type = 'premium'))
     * }</pre>
     *
     * @param propName1 first property name
     * @param propValue1 first property value
     * @param propName2 second property name
     * @param propValue2 second property value
     * @return an {@link And} condition
     * @throws IllegalArgumentException if any property name is {@code null}, empty, or blank;
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     */
    public static And allEqual(final String propName1, final Object propValue1, final String propName2, final Object propValue2) {
        return equal(propName1, propValue1).and(equal(propName2, propValue2));
    }

    /**
     * Creates an {@code AND} condition with three property-value pairs
     * across <b>different</b> columns/properties.
     *
     * <p>This is the largest positional-pair overload. For more than three pairs, prefer the map-based
     * {@link #allEqual(Map)} form (using a {@link java.util.LinkedHashMap} to preserve order): pairing
     * names and values positionally becomes increasingly error-prone as the argument count grows, since a
     * transposed name/value is not caught by the compiler.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.allEqual("status", "active", "type", "premium", "verified", true);
     * // SQL fragment: ((status = 'active') AND (type = 'premium') AND (verified = true))
     * }</pre>
     *
     * @param propName1 first property name
     * @param propValue1 first property value
     * @param propName2 second property name
     * @param propValue2 second property value
     * @param propName3 third property name
     * @param propValue3 third property value
     * @return an {@link And} condition
     * @throws IllegalArgumentException if any property name is {@code null}, empty, or blank;
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     */
    public static And allEqual(final String propName1, final Object propValue1, final String propName2, final Object propValue2, final String propName3,
            final Object propValue3) {
        return and(equal(propName1, propValue1), equal(propName2, propValue2), equal(propName3, propValue3));
    }

    /**
     * Creates an {@code OR} of per-row {@code AND}-of-equals conditions &mdash; i.e. a "match any row" filter, where a row
     * matches when <em>all</em> of its columns equal the given values. Each non-null property map contributes the equivalent
     * of {@link #allEqual(Map)}, while each non-null entity contributes the equivalent of
     * {@link #allEqual(Object, Collection)} over the selected properties. Those per-element {@code AND} groups are combined
     * with {@code OR}; this is literally "any-of-{@code allEqual}".
     *
     * <p>If the first non-null element is a {@link Map}, all non-null elements must be maps with non-null
     * {@link String} keys. Otherwise, every non-null element must be an entity rather than a map, and all
     * properties selected from the first entity's class are used. The outer collection is snapshotted before
     * its element kind is determined.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, Object> activePremium = new LinkedHashMap<>();
     * activePremium.put("status", "active");
     * activePremium.put("type", "premium");
     * Map<String, Object> verifiedTrial = new LinkedHashMap<>();
     * verifiedTrial.put("status", "trial");
     * verifiedTrial.put("verified", true);
     * Set<Map<String, Object>> propsSet = new LinkedHashSet<>();
     * propsSet.add(activePremium);
     * propsSet.add(verifiedTrial);
     * Or mapCondition = Filters.anyOfAllEqual(propsSet);
     * // Results in: ((((status = 'active') AND (type = 'premium'))) OR (((status = 'trial') AND (verified = true))))
     *
     * List<User> users = Arrays.asList(
     *     new User("John", "john@example.com"),
     *     new User("Jane", "jane@example.com")
     * );
     * Or entityCondition = Filters.anyOfAllEqual(users);
     * // If User's only selectable properties are name followed by email, results in:
     * // ((((name = 'John') AND (email = 'john@example.com'))) OR (((name = 'Jane') AND (email = 'jane@example.com'))))
     * }</pre>
     *
     * @param entitiesOrPropMaps collection of property maps or entity objects (must not be empty)
     * @return an {@link Or} condition
     * @throws IllegalArgumentException if {@code entitiesOrPropMaps} is {@code null} or empty, if all elements are {@code null}, if maps and entities
     *                                  are mixed, if a map is empty, if a map key is not a non-blank {@link String}, if the first entity class is not a
     *                                  bean class or declares no selectable property, or if a selected property is unreadable
     *                                  from an entity;
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading a selected bean property or invoking its getter fails
     * @see #anyOfAllEqual(Collection, Collection)
     * @see #anyEqual(Map)
     * @see #allEqual(Map)
     */
    @Beta
    public static Or anyOfAllEqual(final Collection<?> entitiesOrPropMaps) {
        N.checkArgNotNull(entitiesOrPropMaps, cs.entitiesOrPropMaps);
        final ArrayList<?> elements = new ArrayList<>(entitiesOrPropMaps);
        N.checkArgNotEmpty(elements, cs.entitiesOrPropMaps);

        final Object firstNonNull = N.firstNonNull(elements).orElseThrow(() -> new IllegalArgumentException("All specified entities/maps are null."));

        if (firstNonNull instanceof Map) {
            final List<Condition> condList = new ArrayList<>(elements.size());

            for (final Object entityOrMap : elements) {
                if (entityOrMap != null) {
                    N.checkArgument(entityOrMap instanceof Map, "All non-null elements must be Map when the first non-null element is Map");
                    condList.add(and(equalConditions((Map<?, ?>) entityOrMap, "Map elements of entitiesOrPropMaps must not be empty")));
                }
            }

            return or(condList);
        }

        return anyOfAllEqualSnapshot(elements, selectablePropNames(firstNonNull.getClass()), true);
    }

    /**
     * Returns the selectable top-level property names of an entity class, rejecting a class that has none
     * with a message naming the class (instead of the downstream 'includedPropNames' check).
     *
     * @param entityClass the entity class whose selectable properties are listed
     * @return the non-empty, immutable list of selectable top-level property names
     * @throws IllegalArgumentException if {@code entityClass} is not a bean class or declares no selectable property
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    private static ImmutableList<String> selectablePropNames(final Class<?> entityClass) {
        final ImmutableList<String> propNames = QueryUtil.selectPropNames(entityClass, false, null);
        N.checkArgument(N.notEmpty(propNames), "Entity class %s declares no selectable property", entityClass.getName());
        return propNames;
    }

    /**
     * Creates an {@code OR} of per-row {@code AND}-of-equals conditions &mdash; a "match any row" filter &mdash; using only the
     * specified properties of each entity. Each non-null entity contributes one {@code AND} of {@code column = value} equalities
     * over {@code includedPropNames}, and those per-entity {@code AND} groups are combined with {@code OR}. This is the
     * property-restricted form of {@link #anyOfAllEqual(Collection)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<User> users = Arrays.asList(new User("John", "active"), new User("Jane", "trial"));
     * Or condition = Filters.anyOfAllEqual(users, Arrays.asList("name", "status"));
     * // Only uses name and status properties from each user
     * // Results in: ((((name = 'John') AND (status = 'active'))) OR (((name = 'Jane') AND (status = 'trial'))))
     * }</pre>
     *
     * @param entities collection of entity objects (must not be empty)
     * @param includedPropNames the property names to include (must not be empty). Both input collections are
     *                          snapshotted during the call
     * @return an {@link Or} condition
     * @throws IllegalArgumentException if {@code entities} or {@code includedPropNames} is {@code null} or empty,
     *                                  all entities are null, an element is a map, an entity's class is not a bean class,
     *                                  or a property name is {@code null}, empty, blank, or not readable;
     *                                  if a condition-valued entry is invalid as a scalar operand, including a structured
     *                                  {@link SubQuery} whose known, non-wildcard projection contains more than one column;
     *                                  or if a value is a cyclic object array
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading a selected bean property or invoking its getter fails
     * @see #anyOfAllEqual(Collection)
     * @see #allEqual(Object, Collection)
     */
    @Beta
    public static Or anyOfAllEqual(final Collection<?> entities, final Collection<String> includedPropNames) {
        N.checkArgNotNull(entities, cs.entities);
        final ArrayList<?> entitySnapshot = new ArrayList<>(entities);

        return anyOfAllEqualSnapshot(entitySnapshot, includedPropNames, false);
    }

    /**
     * Builds the entity form from an owned snapshot, so the single-argument overload need not copy its snapshot again.
     * All row metadata is validated before reading any values, including when rows have different runtime classes.
     *
     * @param <T> the row type captured from the owned snapshot
     * @param entitySnapshot the non-null, privately owned list of rows; surviving rows are compacted into its prefix
     * @param includedPropNames requested names, snapshotted after validating the rows unless {@code trustedPropNames} is {@code true}
     * @param trustedPropNames {@code true} when {@code includedPropNames} is an already-validated immutable list from {@link #selectablePropNames(Class)}
     * @return the OR of the non-null rows' equality groups
     */
    private static <T> Or anyOfAllEqualSnapshot(final ArrayList<T> entitySnapshot, final Collection<String> includedPropNames, final boolean trustedPropNames) {
        N.checkArgNotEmpty(entitySnapshot, cs.entities);

        int nonNullCount = 0;

        for (int i = 0, size = entitySnapshot.size(); i < size; i++) {
            final T entity = entitySnapshot.get(i);

            if (entity != null) {
                N.checkArgument(!(entity instanceof Map), "All non-null elements must be entity objects; maps require the map overload");

                // Only previously read positions are overwritten; the private list preserves row order for later passes.
                if (nonNullCount != i) {
                    entitySnapshot.set(nonNullCount, entity);
                }

                nonNullCount++;
            }
        }

        N.checkArgument(nonNullCount > 0, "All specified entities are null.");

        final List<String> propNameSnapshot;

        if (trustedPropNames) {
            propNameSnapshot = (List<String>) includedPropNames;
        } else {
            N.checkArgNotNull(includedPropNames, cs.includedPropNames);
            propNameSnapshot = new ArrayList<>(includedPropNames);
            N.checkArgNotEmpty(propNameSnapshot, cs.includedPropNames);

            for (final String propName : propNameSnapshot) {
                N.checkArgument(!Strings.isBlank(propName), "Property name must not be null, empty, or blank");
            }
        }

        // Fast-path homogeneous collections with a single cached (Class, ResolvedEntityProps),
        // falling back to a per-class map only when rows have multiple runtime classes.
        final Class<?> firstClass = entitySnapshot.get(0).getClass();
        final ResolvedEntityProps firstResolved = checkReadableProperties(firstClass, propNameSnapshot);
        Map<Class<?>, ResolvedEntityProps> resolvedByClass = null;

        for (int i = 1; i < nonNullCount; i++) {
            final Class<?> entityClass = entitySnapshot.get(i).getClass();

            if (entityClass != firstClass) {
                if (resolvedByClass == null) {
                    resolvedByClass = new HashMap<>(4);
                    resolvedByClass.put(firstClass, firstResolved);
                }

                if (!resolvedByClass.containsKey(entityClass)) {
                    resolvedByClass.put(entityClass, checkReadableProperties(entityClass, propNameSnapshot));
                }
            }
        }

        final List<Condition> condList = new ArrayList<>(nonNullCount);

        if (resolvedByClass == null) {
            for (int i = 0; i < nonNullCount; i++) {
                condList.add(and(equalConditions(entitySnapshot.get(i), firstResolved, propNameSnapshot)));
            }
        } else {
            for (int i = 0; i < nonNullCount; i++) {
                final T entity = entitySnapshot.get(i);
                condList.add(and(equalConditions(entity, resolvedByClass.get(entity.getClass()), propNameSnapshot)));
            }
        }

        return or(condList);
    }

    /**
     * Creates a {@code BETWEEN}-like condition using greater-than ({@code gt}) and less-than ({@code lt}) comparisons.
     * The result is: {@code propName > minValue AND propName < maxValue}.
     *
     * <p>Abbreviations: {@code gt} = {@link #greaterThan(String, Object) greaterThan},
     * {@code lt} = {@link #lessThan(String, Object) lessThan}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.gtAndLt("age", 18, 65);
     * // SQL fragment: ((age > 18) AND (age < 65))
     * }</pre>
     *
     * @param propName the property/column name
     * @param minValue the minimum value (exclusive, must not be {@code null})
     * @param maxValue the maximum value (exclusive, must not be {@code null})
     * @return an {@link And} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code minValue}
     *                                  or {@code maxValue} is {@code null} or a blank or comment-only {@link SqlExpression}, or if either is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if either is a
     *                                  cyclic object array
     */
    public static And gtAndLt(final String propName, final Object minValue, final Object maxValue) {
        return gt(propName, minValue).and(lt(propName, maxValue));
    }

    /**
     * Creates a parameterized {@code BETWEEN}-like condition for prepared statements.
     * The result is: {@code propName > ? AND propName < ?}.
     *
     * <p>Abbreviations: {@code gt} = {@link #greaterThan(String) greaterThan},
     * {@code lt} = {@link #lessThan(String) lessThan}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.gtAndLt("price");
     * // SQL fragment: ((price > ?) AND (price < ?))
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link And} condition with parameter placeholders
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static And gtAndLt(final String propName) {
        return gt(propName).and(lt(propName));
    }

    /**
     * Creates a {@code BETWEEN}-like condition using greater-than-or-equal ({@code ge}) and less-than ({@code lt}) comparisons.
     * The result is: {@code propName >= minValue AND propName < maxValue}.
     *
     * <p>Abbreviations: {@code ge} = {@link #greaterThanOrEqual(String, Object) greaterThanOrEqual},
     * {@code lt} = {@link #lessThan(String, Object) lessThan}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.geAndLt("price", 100, 500);
     * // SQL fragment: ((price >= 100) AND (price < 500))
     * }</pre>
     *
     * @param propName the property/column name
     * @param minValue the minimum value (inclusive, must not be {@code null})
     * @param maxValue the maximum value (exclusive, must not be {@code null})
     * @return an {@link And} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code minValue}
     *                                  or {@code maxValue} is {@code null} or a blank or comment-only {@link SqlExpression}, or if either is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if either is a
     *                                  cyclic object array
     */
    public static And geAndLt(final String propName, final Object minValue, final Object maxValue) {
        return ge(propName, minValue).and(lt(propName, maxValue));
    }

    /**
     * Creates a parameterized {@code BETWEEN}-like condition for prepared statements.
     * The result is: {@code propName >= ? AND propName < ?}.
     *
     * <p>Abbreviations: {@code ge} = {@link #greaterThanOrEqual(String) greaterThanOrEqual},
     * {@code lt} = {@link #lessThan(String) lessThan}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.geAndLt("score");
     * // SQL fragment: ((score >= ?) AND (score < ?))
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link And} condition with parameter placeholders
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static And geAndLt(final String propName) {
        return ge(propName).and(lt(propName));
    }

    /**
     * Creates a {@code BETWEEN}-like condition using greater-than-or-equal ({@code ge}) and less-than-or-equal ({@code le}) comparisons.
     * The result is: {@code propName >= minValue AND propName <= maxValue}.
     *
     * <p>Abbreviations: {@code ge} = {@link #greaterThanOrEqual(String, Object) greaterThanOrEqual},
     * {@code le} = {@link #lessThanOrEqual(String, Object) lessThanOrEqual}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.geAndLe("date", "2023-01-01", "2023-12-31");
     * // SQL fragment: ((date >= '2023-01-01') AND (date <= '2023-12-31'))
     * }</pre>
     *
     * @param propName the property/column name
     * @param minValue the minimum value (inclusive, must not be {@code null})
     * @param maxValue the maximum value (inclusive, must not be {@code null})
     * @return an {@link And} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code minValue}
     *                                  or {@code maxValue} is {@code null} or a blank or comment-only {@link SqlExpression}, or if either is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if either is a
     *                                  cyclic object array
     */
    public static And geAndLe(final String propName, final Object minValue, final Object maxValue) {
        return ge(propName, minValue).and(le(propName, maxValue));
    }

    /**
     * Creates a parameterized {@code BETWEEN}-like condition for prepared statements.
     * The result is: {@code propName >= ? AND propName <= ?}.
     *
     * <p>Abbreviations: {@code ge} = {@link #greaterThanOrEqual(String) greaterThanOrEqual},
     * {@code le} = {@link #lessThanOrEqual(String) lessThanOrEqual}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.geAndLe("amount");
     * // SQL fragment: ((amount >= ?) AND (amount <= ?))
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link And} condition with parameter placeholders
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static And geAndLe(final String propName) {
        return ge(propName).and(le(propName));
    }

    /**
     * Creates a {@code BETWEEN}-like condition using greater-than ({@code gt}) and less-than-or-equal ({@code le}) comparisons.
     * The result is: {@code propName > minValue AND propName <= maxValue}.
     *
     * <p>Abbreviations: {@code gt} = {@link #greaterThan(String, Object) greaterThan},
     * {@code le} = {@link #lessThanOrEqual(String, Object) lessThanOrEqual}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.gtAndLe("score", 0, 100);
     * // SQL fragment: ((score > 0) AND (score <= 100))
     * }</pre>
     *
     * @param propName the property/column name
     * @param minValue the minimum value (exclusive, must not be {@code null})
     * @param maxValue the maximum value (inclusive, must not be {@code null})
     * @return an {@link And} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code minValue}
     *                                  or {@code maxValue} is {@code null} or a blank or comment-only {@link SqlExpression}, or if either is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if either is a
     *                                  cyclic object array
     */
    public static And gtAndLe(final String propName, final Object minValue, final Object maxValue) {
        return gt(propName, minValue).and(le(propName, maxValue));
    }

    /**
     * Creates a parameterized {@code BETWEEN}-like condition for prepared statements.
     * The result is: {@code propName > ? AND propName <= ?}.
     *
     * <p>Abbreviations: {@code gt} = {@link #greaterThan(String) greaterThan},
     * {@code le} = {@link #lessThanOrEqual(String) lessThanOrEqual}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.gtAndLe("temperature");
     * // SQL fragment: ((temperature > ?) AND (temperature <= ?))
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link And} condition with parameter placeholders
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static And gtAndLe(final String propName) {
        return gt(propName).and(le(propName));
    }

    /**
     * Converts an {@link EntityId} to an {@link And} condition where each key-value pair becomes an equality check.
     * {@link EntityId} typically represents a composite primary key.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * EntityId id = EntityId.of("companyId", 1, "userId", 100);
     * And condition = Filters.idToCond(id);
     * // SQL fragment: ((companyId = 1) AND (userId = 100))
     * // (EntityId orders its keys by natural, case-sensitive String order, regardless of insertion order)
     * }</pre>
     *
     * @param entityId the {@link EntityId} containing key-value pairs (must not be {@code null}). Entries are
     *                 consumed once as key/value pairs during this call
     * @return an {@link And} condition
     * @throws IllegalArgumentException if {@code entityId} is {@code null} or contains no keys, or if a key/value pair
     *                                  is rejected by {@link #equal(String, Object)} (for example an empty or blank key,
     *                                  or a value that is invalid as a scalar operand or is a cyclic object array)
     */
    public static And idToCond(final EntityId entityId) {
        N.checkArgNotNull(entityId, cs.entityId);

        final List<Condition> conditions = new ArrayList<>(entityId.size());

        for (final Map.Entry<String, Object> entry : entityId.entrySet()) {
            conditions.add(equal(entry.getKey(), entry.getValue()));
        }

        N.checkArgNotEmpty(conditions, cs.entityId);
        return and(conditions);
    }

    /**
     * Converts a collection of {@link EntityId}s to an {@link Or} condition where each {@link EntityId} becomes an {@link And} condition.
     * Useful for querying multiple entities by their composite keys.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<EntityId> ids = Arrays.asList(
     *     EntityId.of("companyId", 1, "userId", 100),
     *     EntityId.of("companyId", 2, "userId", 200)
     * );
     * Or condition = Filters.idToCond(ids);
     * // Results in: ((((companyId = 1) AND (userId = 100))) OR (((companyId = 2) AND (userId = 200))))
     * }</pre>
     *
     * @param entityIds collection of {@link EntityId}s (must not be {@code null}, empty, or contain {@code null})
     * @return an {@link Or} condition
     * @throws IllegalArgumentException if {@code entityIds} is {@code null}, empty, contains {@code null}, or contains an
     *         {@link EntityId} with no keys or with a key/value pair rejected by {@link #equal(String, Object)}
     */
    public static Or idToCond(final Collection<? extends EntityId> entityIds) {
        N.checkArgNotNull(entityIds, cs.entityIds);

        final List<Condition> conditions = new ArrayList<>(entityIds.size());

        for (final EntityId entityId : entityIds) {
            N.checkArgument(entityId != null, "entityIds must not contain null");
            conditions.add(idToCond(entityId));
        }

        N.checkArgNotEmpty(conditions, cs.entityIds);
        return or(conditions);
    }

    /**
     * Converts an {@link EntityId} to an {@link And} condition where each key-value pair becomes an equality check.
     * {@link EntityId} typically represents a composite primary key.
     *
     * @param entityId the {@link EntityId} containing key-value pairs (must not be {@code null})
     * @return an {@link And} condition
     * @throws IllegalArgumentException if {@code entityId} is {@code null} or contains no keys, or if a key/value pair
     *                                  is rejected by {@link #equal(String, Object)}
     * @deprecated the digit-abbreviation name is inconsistent with this class's spelled-out naming
     *             convention; use {@link #idToCond(EntityId)} instead
     */
    @Deprecated
    public static And id2Cond(final EntityId entityId) {
        return idToCond(entityId);
    }

    /**
     * Converts a collection of {@link EntityId}s to an {@link Or} condition where each {@link EntityId} becomes an {@link And} condition.
     * Useful for querying multiple entities by their composite keys.
     *
     * @param entityIds collection of {@link EntityId}s (must not be {@code null}, empty, or contain {@code null})
     * @return an {@link Or} condition
     * @throws IllegalArgumentException if {@code entityIds} is {@code null}, empty, contains {@code null},
     *         or contains an {@link EntityId} with no keys or with a key/value pair rejected by {@link #equal(String, Object)}
     * @deprecated the digit-abbreviation name is inconsistent with this class's spelled-out naming
     *             convention; use {@link #idToCond(Collection)} instead
     */
    @Deprecated
    public static Or id2Cond(final Collection<? extends EntityId> entityIds) {
        return idToCond(entityIds);
    }

    /**
     * Creates a not-equal condition ({@code !=}) for the specified property and value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotEqual condition = Filters.notEqual("status", "deleted");
     * // SQL fragment: status != 'deleted'
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the value to compare for inequality: a literal, {@code null} (renders as {@code IS NOT NULL}),
     *                  an {@link SqlExpression}, a scalar {@link SubQuery}, or a direct {@link All}/{@link Any}/{@link Some} operand
     * @return a {@link NotEqual} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other {@link Condition}
     *                                  (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING} connector, or a
     *                                  nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue} is a cyclic
     *                                  object array
     */
    public static NotEqual notEqual(final String propName, final Object propValue) {
        return new NotEqual(propName, propValue);
    }

    /**
     * Creates a parameterized not-equal condition for use with prepared statements.
     * The value will be represented by a question mark ({@code ?}) placeholder.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotEqual condition = Filters.notEqual("user_type");
     * // SQL fragment: user_type != ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link NotEqual} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static NotEqual notEqual(final String propName) {
        return notEqual(propName, QME);
    }

    /**
     * Creates a not-equal condition ({@code !=}) for the specified property and value.
     * This is a shorthand alias for {@link #notEqual(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotEqual condition = Filters.ne("status", "inactive");
     * // SQL fragment: status != 'inactive'
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the value to compare for inequality: a literal, {@code null} (renders as {@code IS NOT NULL}),
     *                  an {@link SqlExpression}, a scalar {@link SubQuery}, or a direct {@link All}/{@link Any}/{@link Some} operand
     * @return a {@link NotEqual} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other {@link Condition}
     *                                  (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING} connector, or a
     *                                  nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue} is a cyclic
     *                                  object array
     */
    public static NotEqual ne(final String propName, final Object propValue) {
        return notEqual(propName, propValue);
    }

    /**
     * Creates a parameterized not-equal condition for use with prepared statements.
     * This is a shorthand alias for {@link #notEqual(String)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotEqual condition = Filters.ne("category");
     * // SQL fragment: category != ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link NotEqual} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static NotEqual ne(final String propName) {
        return notEqual(propName);
    }

    /**
     * Creates a greater-than condition ({@code >}) for the specified property and value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GreaterThan condition = Filters.greaterThan("age", 18);
     * // SQL fragment: age > 18
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the value to compare against: a literal, an {@link SqlExpression}, a scalar {@link SubQuery},
     *                  or a direct {@link All}/{@link Any}/{@link Some} operand (must not be {@code null}; use
     *                  {@link #isNull(String)} / {@link #isNotNull(String)} for null tests)
     * @return a {@link GreaterThan} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is {@code null} or a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue}
     *                                  is a cyclic object array
     */
    public static GreaterThan greaterThan(final String propName, final Object propValue) {
        return new GreaterThan(propName, propValue);
    }

    /**
     * Creates a parameterized greater-than condition for use with prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GreaterThan condition = Filters.greaterThan("salary");
     * // SQL fragment: salary > ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link GreaterThan} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static GreaterThan greaterThan(final String propName) {
        return greaterThan(propName, QME);
    }

    /**
     * Creates a greater-than condition ({@code >}) for the specified property and value.
     * This is a shorthand alias for {@link #greaterThan(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GreaterThan condition = Filters.gt("price", 100);
     * // SQL fragment: price > 100
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the value to compare against: a literal, an {@link SqlExpression}, a scalar {@link SubQuery},
     *                  or a direct {@link All}/{@link Any}/{@link Some} operand (must not be {@code null}; use
     *                  {@link #isNull(String)} / {@link #isNotNull(String)} for null tests)
     * @return a {@link GreaterThan} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is {@code null} or a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue}
     *                                  is a cyclic object array
     */
    public static GreaterThan gt(final String propName, final Object propValue) {
        return greaterThan(propName, propValue);
    }

    /**
     * Creates a parameterized greater-than condition for use with prepared statements.
     * This is a shorthand alias for {@link #greaterThan(String)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GreaterThan condition = Filters.gt("quantity");
     * // SQL fragment: quantity > ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link GreaterThan} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static GreaterThan gt(final String propName) {
        return greaterThan(propName);
    }

    /**
     * Creates a greater-than-or-equal condition ({@code >=}) for the specified property and value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GreaterThanOrEqual condition = Filters.greaterThanOrEqual("score", 60);
     * // SQL fragment: score >= 60
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the value to compare against: a literal, an {@link SqlExpression}, a scalar {@link SubQuery},
     *                  or a direct {@link All}/{@link Any}/{@link Some} operand (must not be {@code null}; use
     *                  {@link #isNull(String)} / {@link #isNotNull(String)} for null tests)
     * @return a {@link GreaterThanOrEqual} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is {@code null} or a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue}
     *                                  is a cyclic object array
     */
    public static GreaterThanOrEqual greaterThanOrEqual(final String propName, final Object propValue) {
        return new GreaterThanOrEqual(propName, propValue);
    }

    /**
     * Creates a parameterized greater-than-or-equal condition for use with prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GreaterThanOrEqual condition = Filters.greaterThanOrEqual("min_age");
     * // SQL fragment: min_age >= ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link GreaterThanOrEqual} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static GreaterThanOrEqual greaterThanOrEqual(final String propName) {
        return greaterThanOrEqual(propName, QME);
    }

    /**
     * Creates a greater-than-or-equal condition ({@code >=}) for the specified property and value.
     * This is a shorthand alias for {@link #greaterThanOrEqual(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GreaterThanOrEqual condition = Filters.ge("level", 5);
     * // SQL fragment: level >= 5
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the value to compare against: a literal, an {@link SqlExpression}, a scalar {@link SubQuery},
     *                  or a direct {@link All}/{@link Any}/{@link Some} operand (must not be {@code null}; use
     *                  {@link #isNull(String)} / {@link #isNotNull(String)} for null tests)
     * @return a {@link GreaterThanOrEqual} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is {@code null} or a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue}
     *                                  is a cyclic object array
     */
    public static GreaterThanOrEqual ge(final String propName, final Object propValue) {
        return greaterThanOrEqual(propName, propValue);
    }

    /**
     * Creates a parameterized greater-than-or-equal condition for use with prepared statements.
     * This is a shorthand alias for {@link #greaterThanOrEqual(String)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GreaterThanOrEqual condition = Filters.ge("rating");
     * // SQL fragment: rating >= ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link GreaterThanOrEqual} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static GreaterThanOrEqual ge(final String propName) {
        return greaterThanOrEqual(propName);
    }

    /**
     * Creates a less-than condition ({@code <}) for the specified property and value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LessThan condition = Filters.lessThan("age", 65);
     * // SQL fragment: age < 65
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the value to compare against: a literal, an {@link SqlExpression}, a scalar {@link SubQuery},
     *                  or a direct {@link All}/{@link Any}/{@link Some} operand (must not be {@code null}; use
     *                  {@link #isNull(String)} / {@link #isNotNull(String)} for null tests)
     * @return a {@link LessThan} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is {@code null} or a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue}
     *                                  is a cyclic object array
     */
    public static LessThan lessThan(final String propName, final Object propValue) {
        return new LessThan(propName, propValue);
    }

    /**
     * Creates a parameterized less-than condition for use with prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LessThan condition = Filters.lessThan("max_price");
     * // SQL fragment: max_price < ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link LessThan} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static LessThan lessThan(final String propName) {
        return lessThan(propName, QME);
    }

    /**
     * Creates a less-than condition ({@code <}) for the specified property and value.
     * This is a shorthand alias for {@link #lessThan(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LessThan condition = Filters.lt("stock", 10);
     * // SQL fragment: stock < 10
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the value to compare against: a literal, an {@link SqlExpression}, a scalar {@link SubQuery},
     *                  or a direct {@link All}/{@link Any}/{@link Some} operand (must not be {@code null}; use
     *                  {@link #isNull(String)} / {@link #isNotNull(String)} for null tests)
     * @return a {@link LessThan} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is {@code null} or a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue}
     *                                  is a cyclic object array
     */
    public static LessThan lt(final String propName, final Object propValue) {
        return lessThan(propName, propValue);
    }

    /**
     * Creates a parameterized less-than condition for use with prepared statements.
     * This is a shorthand alias for {@link #lessThan(String)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LessThan condition = Filters.lt("expiry_date");
     * // SQL fragment: expiry_date < ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link LessThan} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static LessThan lt(final String propName) {
        return lessThan(propName);
    }

    /**
     * Creates a less-than-or-equal condition ({@code <=}) for the specified property and value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LessThanOrEqual condition = Filters.lessThanOrEqual("discount", 50);
     * // SQL fragment: discount <= 50
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the value to compare against: a literal, an {@link SqlExpression}, a scalar {@link SubQuery},
     *                  or a direct {@link All}/{@link Any}/{@link Some} operand (must not be {@code null}; use
     *                  {@link #isNull(String)} / {@link #isNotNull(String)} for null tests)
     * @return a {@link LessThanOrEqual} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is {@code null} or a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue}
     *                                  is a cyclic object array
     */
    public static LessThanOrEqual lessThanOrEqual(final String propName, final Object propValue) {
        return new LessThanOrEqual(propName, propValue);
    }

    /**
     * Creates a parameterized less-than-or-equal condition for use with prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LessThanOrEqual condition = Filters.lessThanOrEqual("max_attempts");
     * // SQL fragment: max_attempts <= ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link LessThanOrEqual} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static LessThanOrEqual lessThanOrEqual(final String propName) {
        return lessThanOrEqual(propName, QME);
    }

    /**
     * Creates a less-than-or-equal condition ({@code <=}) for the specified property and value.
     * This is a shorthand alias for {@link #lessThanOrEqual(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LessThanOrEqual condition = Filters.le("priority", 3);
     * // SQL fragment: priority <= 3
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the value to compare against: a literal, an {@link SqlExpression}, a scalar {@link SubQuery},
     *                  or a direct {@link All}/{@link Any}/{@link Some} operand (must not be {@code null}; use
     *                  {@link #isNull(String)} / {@link #isNotNull(String)} for null tests)
     * @return a {@link LessThanOrEqual} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue}
     *                                  is {@code null} or a blank or comment-only {@link SqlExpression}, or if {@code propValue} is any other
     *                                  {@link Condition} (an ordinary predicate, Criteria, clause, JOIN or {@code ON}/{@code USING}
     *                                  connector, or a nested {@link All}/{@link Any}/{@link Some} operand); or if {@code propValue}
     *                                  is a cyclic object array
     */
    public static LessThanOrEqual le(final String propName, final Object propValue) {
        return lessThanOrEqual(propName, propValue);
    }

    /**
     * Creates a parameterized less-than-or-equal condition for use with prepared statements.
     * This is a shorthand alias for {@link #lessThanOrEqual(String)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LessThanOrEqual condition = Filters.le("weight");
     * // SQL fragment: weight <= ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link LessThanOrEqual} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static LessThanOrEqual le(final String propName) {
        return lessThanOrEqual(propName);
    }

    /**
     * Creates a {@link Between} condition for the specified property and range values.
     * The condition is inclusive on both ends.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Between condition = Filters.between("age", 18, 65);
     * // SQL fragment: age BETWEEN 18 AND 65
     * }</pre>
     *
     * @param propName the property/column name
     * @param minValue the minimum value (inclusive, must not be {@code null})
     * @param maxValue the maximum value (inclusive, must not be {@code null})
     * @return a {@link Between} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if either bound is
     *                                  {@code null} or a blank or comment-only {@link SqlExpression}, or if either bound is any other {@link Condition}
     *                                  than an {@link SqlExpression} or a scalar {@link SubQuery} (an ordinary predicate, Criteria,
     *                                  clause, JOIN or {@code ON}/{@code USING} connector, or an {@link All}/{@link Any}/{@link Some} operand);
     *                                  or if either bound is a cyclic object array
     */
    public static Between between(final String propName, final Object minValue, final Object maxValue) {
        return new Between(propName, minValue, maxValue);
    }

    /**
     * Creates a parameterized {@link Between} condition for use with prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Between condition = Filters.between("price");
     * // SQL fragment: price BETWEEN ? AND ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link Between} condition with parameter placeholders
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static Between between(final String propName) {
        return new Between(propName, QME, QME);
    }

    /**
     * Creates a {@link NotBetween} condition for the specified property and range values.
     * The excluded range is inclusive on both ends.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotBetween condition = Filters.notBetween("temperature", -10, 40);
     * // SQL fragment: temperature NOT BETWEEN -10 AND 40
     * // True when temperature < -10 OR temperature > 40
     * }</pre>
     *
     * @param propName the property/column name
     * @param minValue the minimum value of the excluded range (inclusive, must not be {@code null})
     * @param maxValue the maximum value of the excluded range (inclusive, must not be {@code null})
     * @return a {@link NotBetween} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if either bound is
     *                                  {@code null} or a blank or comment-only {@link SqlExpression}, or if either bound is any other {@link Condition}
     *                                  than an {@link SqlExpression} or a scalar {@link SubQuery} (an ordinary predicate, Criteria,
     *                                  clause, JOIN or {@code ON}/{@code USING} connector, or an {@link All}/{@link Any}/{@link Some} operand);
     *                                  or if either bound is a cyclic object array
     */
    public static NotBetween notBetween(final String propName, final Object minValue, final Object maxValue) {
        return new NotBetween(propName, minValue, maxValue);
    }

    /**
     * Creates a parameterized {@link NotBetween} condition for use with prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotBetween condition = Filters.notBetween("score");
     * // SQL fragment: score NOT BETWEEN ? AND ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link NotBetween} condition with parameter placeholders
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static NotBetween notBetween(final String propName) {
        return new NotBetween(propName, QME, QME);
    }

    /**
     * Creates a {@link Like} condition for pattern matching.
     * Use SQL wildcards ({@code %} for any characters, {@code _} for single character) in the pattern.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Like condition = Filters.like("email", "%@gmail.com");
     * // SQL fragment: email LIKE '%@gmail.com'
     * }</pre>
     *
     * @param propName the property/column name
     * @param pattern the pattern to match (can include SQL wildcards); must not be {@code null}
     * @return a {@link Like} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code pattern} is {@code null}
     */
    public static Like like(final String propName, final String pattern) {
        return new Like(propName, pattern);
    }

    /**
     * Creates a {@link Like} condition with a non-string operand such as an expression or subquery.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Like condition = Filters.like("email", Filters.expr("CONCAT(domain, '%')"));
     * // SQL fragment: email LIKE CONCAT(domain, '%')
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the operand to compare with {@code LIKE}: a literal, an {@link SqlExpression}, or a scalar
     *                  {@link SubQuery} (must not be {@code null})
     * @return a {@link Like} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue} is
     *                                  {@code null}, a blank or comment-only {@link SqlExpression}, or an {@link All}/{@link Any}/{@link Some} operand, or if
     *                                  {@code propValue} is any other {@link Condition} (an ordinary predicate, Criteria, clause,
     *                                  JOIN or {@code ON}/{@code USING} connector); or if {@code propValue} is a cyclic object array
     */
    public static Like like(final String propName, final Object propValue) {
        return new Like(propName, propValue);
    }

    /**
     * Creates a parameterized {@link Like} condition for use with prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Like condition = Filters.like("name");
     * // SQL fragment: name LIKE ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link Like} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static Like like(final String propName) {
        return new Like(propName, QME);
    }

    /**
     * Creates a {@link NotLike} condition for pattern matching exclusion.
     * Use SQL wildcards ({@code %} for any characters, {@code _} for single character) in the pattern.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotLike condition = Filters.notLike("filename", "%.tmp");
     * // SQL fragment: filename NOT LIKE '%.tmp'
     * }</pre>
     *
     * @param propName the property/column name
     * @param pattern the pattern to exclude (can include SQL wildcards); must not be {@code null}
     * @return a {@link NotLike} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code pattern} is {@code null}
     */
    public static NotLike notLike(final String propName, final String pattern) {
        return new NotLike(propName, pattern);
    }

    /**
     * Creates a {@link NotLike} condition with a non-string operand such as an expression or subquery.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotLike condition = Filters.notLike("email", Filters.expr("CONCAT('%', blocked_domain)"));
     * // SQL fragment: email NOT LIKE CONCAT('%', blocked_domain)
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the operand to compare with {@code NOT LIKE}: a literal, an {@link SqlExpression}, or a scalar
     *                  {@link SubQuery} (must not be {@code null})
     * @return a {@link NotLike} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code propValue} is
     *                                  {@code null}, a blank or comment-only {@link SqlExpression}, or an {@link All}/{@link Any}/{@link Some} operand, or if
     *                                  {@code propValue} is any other {@link Condition} (an ordinary predicate, Criteria, clause,
     *                                  JOIN or {@code ON}/{@code USING} connector); or if {@code propValue} is a cyclic object array
     */
    public static NotLike notLike(final String propName, final Object propValue) {
        return new NotLike(propName, propValue);
    }

    /**
     * Creates a parameterized {@link NotLike} condition for use with prepared statements.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotLike condition = Filters.notLike("description");
     * // SQL fragment: description NOT LIKE ?
     * }</pre>
     *
     * @param propName the property/column name
     * @return a {@link NotLike} condition with a parameter placeholder
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     * @see com.landawn.abacus.query.SqlBuilder
     */
    public static NotLike notLike(final String propName) {
        return new NotLike(propName, QME);
    }

    /**
     * Creates a {@link Like} condition that checks if the property contains the specified value.
     * Automatically wraps the value with {@code %} wildcards.
     * Wildcard characters ({@code %}, {@code _}) already present in {@code propValue} are not
     * escaped and remain active in the generated {@code LIKE} pattern.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Like condition = Filters.contains("description", "java");
     * // SQL fragment: description LIKE '%java%'
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the value to search for (must not be {@code null})
     * @return a {@link Like} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, or if {@code propValue} is {@code null}
     */
    public static Like contains(final String propName, final String propValue) {
        checkPropName(propName);
        N.checkArgNotNull(propValue, cs.propValue);
        return new Like(propName, SK._PERCENT + propValue + SK._PERCENT);
    }

    /**
     * Creates a {@link NotLike} condition that checks if the property does not contain the specified value.
     * Automatically wraps the value with {@code %} wildcards.
     * Wildcard characters ({@code %}, {@code _}) already present in {@code propValue} are not
     * escaped and remain active in the generated {@code LIKE} pattern.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotLike condition = Filters.notContains("tags", "deprecated");
     * // SQL fragment: tags NOT LIKE '%deprecated%'
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the value to exclude (must not be {@code null})
     * @return a {@link NotLike} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, or if {@code propValue} is {@code null}
     */
    public static NotLike notContains(final String propName, final String propValue) {
        checkPropName(propName);
        N.checkArgNotNull(propValue, cs.propValue);
        return new NotLike(propName, SK._PERCENT + propValue + SK._PERCENT);
    }

    /**
     * Creates a {@link Like} condition that checks if the property starts with the specified value.
     * Automatically appends a {@code %} wildcard.
     * Wildcard characters ({@code %}, {@code _}) already present in {@code propValue} are not
     * escaped and remain active in the generated {@code LIKE} pattern.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Like condition = Filters.startsWith("name", "John");
     * // SQL fragment: name LIKE 'John%'
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the prefix to search for (must not be {@code null})
     * @return a {@link Like} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, or if {@code propValue} is {@code null}
     */
    public static Like startsWith(final String propName, final String propValue) {
        checkPropName(propName);
        N.checkArgNotNull(propValue, cs.propValue);
        return new Like(propName, propValue + SK._PERCENT);
    }

    /**
     * Creates a {@link NotLike} condition that checks if the property does not start with the specified value.
     * Automatically appends a {@code %} wildcard.
     * Wildcard characters ({@code %}, {@code _}) already present in {@code propValue} are not
     * escaped and remain active in the generated {@code LIKE} pattern.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotLike condition = Filters.notStartsWith("code", "TEST");
     * // SQL fragment: code NOT LIKE 'TEST%'
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the prefix to exclude (must not be {@code null})
     * @return a {@link NotLike} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, or if {@code propValue} is {@code null}
     */
    public static NotLike notStartsWith(final String propName, final String propValue) {
        checkPropName(propName);
        N.checkArgNotNull(propValue, cs.propValue);
        return new NotLike(propName, propValue + SK._PERCENT);
    }

    /**
     * Creates a {@link Like} condition that checks if the property ends with the specified value.
     * Automatically prepends a {@code %} wildcard.
     * Wildcard characters ({@code %}, {@code _}) already present in {@code propValue} are not
     * escaped and remain active in the generated {@code LIKE} pattern.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Like condition = Filters.endsWith("email", "@company.com");
     * // SQL fragment: email LIKE '%@company.com'
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the suffix to search for (must not be {@code null})
     * @return a {@link Like} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, or if {@code propValue} is {@code null}
     */
    public static Like endsWith(final String propName, final String propValue) {
        checkPropName(propName);
        N.checkArgNotNull(propValue, cs.propValue);
        return new Like(propName, SK._PERCENT + propValue);
    }

    /**
     * Creates a {@link NotLike} condition that checks if the property does not end with the specified value.
     * Automatically prepends a {@code %} wildcard.
     * Wildcard characters ({@code %}, {@code _}) already present in {@code propValue} are not
     * escaped and remain active in the generated {@code LIKE} pattern.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotLike condition = Filters.notEndsWith("filename", ".tmp");
     * // SQL fragment: filename NOT LIKE '%.tmp'
     * }</pre>
     *
     * @param propName the property/column name
     * @param propValue the suffix to exclude (must not be {@code null})
     * @return a {@link NotLike} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, or if {@code propValue} is {@code null}
     */
    public static NotLike notEndsWith(final String propName, final String propValue) {
        checkPropName(propName);
        N.checkArgNotNull(propValue, cs.propValue);
        return new NotLike(propName, SK._PERCENT + propValue);
    }

    /**
     * Creates an {@link IsNull} condition to check if a property value is null.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * IsNull condition = Filters.isNull("deleted_at");
     * // SQL fragment: deleted_at IS NULL
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link IsNull} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static IsNull isNull(final String propName) {
        return new IsNull(propName);
    }

    /**
     * Creates a condition to check if a property is null or empty string.
     * This combines {@code IS NULL} and {@code = ''} checks with {@code OR}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Or condition = Filters.isNullOrEmpty("description");
     * // SQL fragment: ((description IS NULL) OR (description = ''))
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link Or} condition combining null and empty checks
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    @Beta
    public static Or isNullOrEmpty(final String propName) {
        return isNull(propName).or(equal(propName, ""));
    }

    /**
     * Creates a condition to check if a property is null or zero.
     * This combines {@code IS NULL} and {@code = 0} checks with {@code OR}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Or condition = Filters.isNullOrZero("quantity");
     * // SQL fragment: ((quantity IS NULL) OR (quantity = 0))
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link Or} condition combining null and zero checks
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    @Beta
    public static Or isNullOrZero(final String propName) {
        return isNull(propName).or(equal(propName, 0));
    }

    /**
     * Creates an {@link IsNotNull} condition to check if a property value is not null.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * IsNotNull condition = Filters.isNotNull("created_at");
     * // SQL fragment: created_at IS NOT NULL
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link IsNotNull} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static IsNotNull isNotNull(final String propName) {
        return new IsNotNull(propName);
    }

    /**
     * Creates a compound condition to check that a property is neither null nor an empty string.
     * On Oracle, where {@code ''} is {@code NULL}, the {@code != ''} comparison is never true, so this
     * condition matches no rows there; use {@link #isNotNull(String)} for Oracle.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.isNotNullAndNotEmpty("email");
     * // SQL fragment: ((email IS NOT NULL) AND (email != ''))
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link And} condition combining not-null and not-empty checks
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    @Beta
    public static And isNotNullAndNotEmpty(final String propName) {
        return isNotNull(propName).and(notEqual(propName, ""));
    }

    /**
     * Creates a compound condition to check that a property is neither null nor zero.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.isNotNullAndNotZero("quantity");
     * // SQL fragment: ((quantity IS NOT NULL) AND (quantity != 0))
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link And} condition combining not-null and non-zero checks
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    @Beta
    public static And isNotNullAndNotZero(final String propName) {
        return isNotNull(propName).and(notEqual(propName, 0));
    }

    /**
     * Creates a condition to check if a numeric property value is {@code NaN} (Not a Number).
     * This is specific to floating-point columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * IsNaN condition = Filters.isNaN("calculation_result");
     * // SQL fragment: calculation_result IS NAN
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link IsNaN} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static IsNaN isNaN(final String propName) {
        return new IsNaN(propName);
    }

    /**
     * Creates a condition to check if a numeric property value is not {@code NaN}.
     * This is specific to floating-point columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * IsNotNaN condition = Filters.isNotNaN("temperature");
     * // SQL fragment: temperature IS NOT NAN
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link IsNotNaN} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static IsNotNaN isNotNaN(final String propName) {
        return new IsNotNaN(propName);
    }

    /**
     * Creates a condition to check if a numeric property value is infinite.
     * This is specific to floating-point columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * IsInfinite condition = Filters.isInfinite("ratio");
     * // SQL fragment: ratio IS INFINITE
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link IsInfinite} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static IsInfinite isInfinite(final String propName) {
        return new IsInfinite(propName);
    }

    /**
     * Creates a condition to check if a numeric property value is not infinite.
     * This is specific to floating-point columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * IsNotInfinite condition = Filters.isNotInfinite("percentage");
     * // SQL fragment: percentage IS NOT INFINITE
     * }</pre>
     *
     * @param propName the property/column name
     * @return an {@link IsNotInfinite} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static IsNotInfinite isNotInfinite(final String propName) {
        return new IsNotInfinite(propName);
    }

    /**
     * Creates an {@link Is} condition (SQL {@code IS} predicate) for the specified property and value.
     * Unlike equality ({@code =}), {@code IS} is used for special SQL keywords like {@code NULL},
     * {@code NAN}, {@code INFINITE}, or {@code UNKNOWN}. Prefer the dedicated factories
     * ({@link #isNull(String)}, {@link #isNaN(String)}, {@link #isInfinite(String)}) for those well-known cases.
     *
     * <p>If {@code propValue} is Java {@code null}, the rendered SQL collapses to {@code propName IS NULL}.
     * Otherwise {@code propValue} must be a {@link Boolean} or an {@link SqlExpression} naming the desired SQL
     * keyword. A {@code Boolean} is normalized to the {@code TRUE}/{@code FALSE} keyword at construction, so it is
     * never emitted as a bind parameter by the parameterized/named builders: {@code Filters.is("x", true)} renders
     * {@code x IS TRUE} and is equal to {@link #isTrue(String) isTrue("x")}. Any other value (a String, a number,
     * a {@link SubQuery}, ...) is rejected.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Is condition = Filters.is("status", Filters.expr("UNKNOWN"));
     * // SQL fragment: status IS UNKNOWN
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the right-hand value; must be {@code null} (renders as {@code IS NULL}), a {@link Boolean}
     *                  (normalized to {@code IS TRUE}/{@code IS FALSE}, no bind parameter), or an {@link SqlExpression}
     *                  naming the SQL keyword
     * @return an {@link Is} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code propValue}
     *                                  is a blank or comment-only {@link SqlExpression} or is not {@code null}, a {@code Boolean}, or an {@link SqlExpression}
     */
    public static Is is(final String propName, final Object propValue) {
        return new Is(propName, propValue);
    }

    /**
     * Creates an {@code IS TRUE} predicate without turning the boolean literal into a bind parameter.
     * The target database must support SQL boolean literals and the {@code IS TRUE} predicate.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Is condition = Filters.isTrue("active");
     * // SQL fragment: active IS TRUE
     * }</pre>
     *
     * @param propName the property or column to test
     * @return an {@link Is} condition rendering {@code propName IS TRUE}
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static Is isTrue(final String propName) {
        return is(propName, SQL_TRUE);
    }

    /**
     * Creates an {@code IS FALSE} predicate without turning the boolean literal into a bind parameter.
     * The target database must support SQL boolean literals and the {@code IS FALSE} predicate.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Is condition = Filters.isFalse("deleted");
     * // SQL fragment: deleted IS FALSE
     * }</pre>
     *
     * @param propName the property or column to test
     * @return an {@link Is} condition rendering {@code propName IS FALSE}
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank
     */
    public static Is isFalse(final String propName) {
        return is(propName, SQL_FALSE);
    }

    /**
     * Creates an {@link IsNot} condition (SQL {@code IS NOT} predicate) for the specified property and value.
     * Unlike inequality ({@code !=}), {@code IS NOT} is used for special SQL keywords like {@code NULL},
     * {@code NAN}, {@code INFINITE}, or {@code UNKNOWN}. Prefer the dedicated factories
     * ({@link #isNotNull(String)}, {@link #isNotNaN(String)}, {@link #isNotInfinite(String)}) for those
     * well-known cases.
     *
     * <p>If {@code propValue} is Java {@code null}, the rendered SQL collapses to
     * {@code propName IS NOT NULL}. Otherwise {@code propValue} must be a {@link Boolean} or an
     * {@link SqlExpression} naming the desired SQL keyword. A {@code Boolean} is normalized to the
     * {@code TRUE}/{@code FALSE} keyword at construction, so it is never emitted as a bind parameter by the
     * parameterized/named builders: {@code Filters.isNot("x", false)} renders {@code x IS NOT FALSE}. Any other
     * value (a String, a number, a {@link SubQuery}, ...) is rejected.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * IsNot condition = Filters.isNot("status", Filters.expr("UNKNOWN"));
     * // SQL fragment: status IS NOT UNKNOWN
     * }</pre>
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param propValue the right-hand value; must be {@code null} (renders as {@code IS NOT NULL}), a {@link Boolean}
     *                  (normalized to {@code IS NOT TRUE}/{@code IS NOT FALSE}, no bind parameter), or an
     *                  {@link SqlExpression} naming the SQL keyword
     * @return an {@link IsNot} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code propValue}
     *                                  is a blank or comment-only {@link SqlExpression} or is not {@code null}, a {@code Boolean}, or an {@link SqlExpression}
     */
    public static IsNot isNot(final String propName, final Object propValue) {
        return new IsNot(propName, propValue);
    }

    /**
     * Creates an {@link Or} junction combining multiple conditions.
     * At least one condition must be true for the {@code OR} to be true.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Or condition = Filters.or(
     *     Filters.equal("status", "active"),
     *     Filters.greaterThan("priority", 5),
     *     Filters.isNull("deleted_at")
     * );
     * // Results in: ((status = 'active') OR (priority > 5) OR (deleted_at IS NULL))
     * }</pre>
     *
     * @param conditions the array of conditions to combine with {@code OR}; {@code null} or empty
     *                   is permitted and yields the false identity {@code 1 = 0}
     * @return an {@link Or} junction
     * @throws IllegalArgumentException if any element of {@code conditions} is {@code null}, or is or contains a Criteria,
     *             a condition with a {@code null} operator, a clause (WHERE, JOIN variants, ORDER BY, etc.), an
     *             {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             or a blank or comment-only {@link SqlExpression}
     */
    public static Or or(final Condition... conditions) {
        return new Or(conditions);
    }

    /**
     * Creates an {@link Or} junction combining multiple conditions from a collection.
     * At least one condition must be true for the {@code OR} to be true.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Condition> conditions = Arrays.asList(
     *     Filters.equal("type", "admin"),
     *     Filters.equal("type", "moderator")
     * );
     * Or condition = Filters.or(conditions);
     * // Results in: ((type = 'admin') OR (type = 'moderator'))
     * }</pre>
     *
     * @param conditions the collection of conditions to combine with {@code OR}; {@code null} or
     *                   empty is permitted and yields the false identity {@code 1 = 0}
     * @return an {@link Or} junction
     * @throws IllegalArgumentException if any element of {@code conditions} is {@code null}, or is or contains a Criteria,
     *             a condition with a {@code null} operator, a clause (WHERE, JOIN variants, ORDER BY, etc.), an
     *             {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             or a blank or comment-only {@link SqlExpression}
     */
    public static Or or(final Collection<? extends Condition> conditions) {
        return new Or(conditions);
    }

    /**
     * Creates an {@link And} junction combining multiple conditions.
     * All conditions must be true for the {@code AND} to be true.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * And condition = Filters.and(
     *     Filters.equal("status", "active"),
     *     Filters.greaterThanOrEqual("age", 18),
     *     Filters.isNotNull("email")
     * );
     * // Results in: ((status = 'active') AND (age >= 18) AND (email IS NOT NULL))
     * }</pre>
     *
     * @param conditions the array of conditions to combine with {@code AND}; {@code null} or
     *                   empty is permitted and yields the true identity {@code 1 = 1}
     * @return an {@link And} junction
     * @throws IllegalArgumentException if any element of {@code conditions} is {@code null}, or is or contains a Criteria,
     *             a condition with a {@code null} operator, a clause (WHERE, JOIN variants, ORDER BY, etc.), an
     *             {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             or a blank or comment-only {@link SqlExpression}
     */
    public static And and(final Condition... conditions) {
        return new And(conditions);
    }

    /**
     * Creates an {@link And} junction combining multiple conditions from a collection.
     * All conditions must be true for the {@code AND} to be true.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Condition> conditions = Arrays.asList(
     *     Filters.between("price", 10, 100),
     *     Filters.equal("in_stock", true)
     * );
     * And condition = Filters.and(conditions);
     * // Results in: ((price BETWEEN 10 AND 100) AND (in_stock = true))
     * }</pre>
     *
     * @param conditions the collection of conditions to combine with {@code AND}; {@code null} or
     *                   empty is permitted and yields the true identity {@code 1 = 1}
     * @return an {@link And} junction
     * @throws IllegalArgumentException if any element of {@code conditions} is {@code null}, or is or contains a Criteria,
     *             a condition with a {@code null} operator, a clause (WHERE, JOIN variants, ORDER BY, etc.), an
     *             {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             or a blank or comment-only {@link SqlExpression}
     */
    public static And and(final Collection<? extends Condition> conditions) {
        return new And(conditions);
    }

    /**
     * Creates a {@link Junction} combining multiple conditions with the given operator, which must be
     * {@link Operator#AND} or {@link Operator#OR}. This is useful when the operator is chosen at runtime;
     * for a fixed operator prefer {@link #and(Condition...)} or {@link #or(Condition...)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Junction condition = Filters.junction(Operator.OR,
     *     Filters.equal("flag1", true),
     *     Filters.equal("flag2", true)
     * );
     * // Results in: ((flag1 = true) OR (flag2 = true))
     * }</pre>
     *
     * @param operator the junction operator; must be {@link Operator#AND} or {@link Operator#OR}
     * @param conditions the array of conditions to combine; {@code null} or empty is permitted and yields
     *                   {@code 1 = 1} for AND or {@code 1 = 0} for OR
     * @return a {@link Junction} with the specified operator
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is not {@link Operator#AND} or {@link Operator#OR},
     *             or if any element of {@code conditions} is {@code null}, or is or contains a Criteria, a condition
     *             with a {@code null} operator, a clause (WHERE, JOIN variants, ORDER BY, etc.), an
     *             {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             or a blank or comment-only {@link SqlExpression}
     */
    @Beta
    public static Junction junction(final Operator operator, final Condition... conditions) {
        return new Junction(operator, conditions);
    }

    /**
     * Creates a {@link Junction} combining conditions from a collection with the given operator, which must be
     * {@link Operator#AND} or {@link Operator#OR}. This is useful when the operator is chosen at runtime;
     * for a fixed operator prefer {@link #and(Collection)} or {@link #or(Collection)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<Condition> conditionsList = Arrays.asList(Filters.equal("flag1", true), Filters.equal("flag2", true));
     * Junction condition = Filters.junction(Operator.OR, conditionsList);
     * // Results in: ((flag1 = true) OR (flag2 = true))
     * }</pre>
     *
     * @param operator the junction operator; must be {@link Operator#AND} or {@link Operator#OR}
     * @param conditions the collection of conditions to combine; {@code null} or empty is permitted and yields
     *                   {@code 1 = 1} for AND or {@code 1 = 0} for OR
     * @return a {@link Junction} with the specified operator
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is not {@link Operator#AND} or {@link Operator#OR},
     *             or if any element of {@code conditions} is {@code null}, or is or contains a Criteria, a condition
     *             with a {@code null} operator, a clause (WHERE, JOIN variants, ORDER BY, etc.), an
     *             {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as
     *             {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             or a blank or comment-only {@link SqlExpression}
     */
    @Beta
    public static Junction junction(final Operator operator, final Collection<? extends Condition> conditions) {
        return new Junction(operator, conditions);
    }

    /**
     * Creates a {@link Where} clause with the specified condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Where where = Filters.where(Filters.equal("active", true));
     * // Results in SQL like: WHERE active = true
     * }</pre>
     *
     * @param condition the condition for the {@code WHERE} clause (must not be {@code null})
     * @return a {@link Where} clause
     * @throws IllegalArgumentException if {@code condition} is {@code null}, has a null operator, is or contains a Criteria, is a standalone {@link SubQuery} or another clause, contains an {@code ON}/{@code USING} condition or an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), or is a blank or comment-only {@link SqlExpression} — none of which can be nested inside a clause
     */
    public static Where where(final Condition condition) {
        return new Where(condition);
    }

    /**
     * Creates a {@link Where} clause from a raw SQL expression string.
     * Useful for custom SQL expressions.
     *
     * <p><b>Warning:</b> {@code expr} is SQL text, not a bind value. When rendered by a configured
     * SqlBuilder, detected identifiers may still be converted according to its naming policy. Do not
     * build it from untrusted input; prefer {@link #where(Condition)} with parameterized conditions.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Where where = Filters.where("YEAR(created_date) = 2023");
     * // Results in SQL like: WHERE YEAR(created_date) = 2023
     * }</pre>
     *
     * @param expr the SQL expression as a string (must not be {@code null}, empty, or blank)
     * @return a {@link Where} clause
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank (rejected up front,
     *         with the same {@code 'expr' cannot be null or empty or blank} message as {@code Criteria.Builder.where(String)}),
     *         if {@code expr} contains only SQL comments, or if {@code expr} begins with a SQL clause keyword (for
     *         example {@code WHERE}, {@code ORDER BY}, {@code LEFT [OUTER] JOIN}, {@code UNION}) or an
     *         {@code ON}/{@code USING} connector, which cannot be nested inside a clause
     */
    public static Where where(final String expr) {
        N.checkArgNotBlank(expr, cs.expr);

        return new Where(expr(expr));
    }

    /**
     * Creates a {@link GroupBy} clause with ascending order for a single property.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GroupBy groupBy = Filters.groupByAsc("department");
     * // Results in SQL like: GROUP BY department ASC
     * }</pre>
     *
     * @param propOrColumnName the property/column name to group by ascending
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), or if {@code propOrColumnName}
     *                                  begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or
     *                                  {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively as a whole token
     *                                  (so {@code where_x} is accepted), which cannot be nested inside a clause
     */
    public static GroupBy groupByAsc(final String propOrColumnName) {
        return new GroupBy(propOrColumnName, SortDirection.ASC);
    }

    /**
     * Creates a {@link GroupBy} clause with ascending order for the specified properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GroupBy groupBy = Filters.groupByAsc("department", "role");
     * // Results in SQL like: GROUP BY department ASC, role ASC
     * }</pre>
     *
     * @param propNames the property/column names to group by ascending
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static GroupBy groupByAsc(final String... propNames) {
        return new GroupBy(propNames == null ? Collections.emptyList() : Arrays.asList(propNames), SortDirection.ASC);
    }

    /**
     * Creates a {@link GroupBy} clause with ascending order for properties from a collection.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("department", "role");
     * GroupBy groupBy = Filters.groupByAsc(columns);
     * // Results in SQL like: GROUP BY department ASC, role ASC
     * }</pre>
     *
     * @param propNames collection of property/column names to group by ascending
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields an empty snapshot,
     *                                  or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static GroupBy groupByAsc(final Collection<String> propNames) {
        return new GroupBy(propNames, SortDirection.ASC);
    }

    /**
     * Creates a {@link GroupBy} clause with descending order for a single property.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GroupBy groupBy = Filters.groupByDesc("sales");
     * // Results in SQL like: GROUP BY sales DESC
     * }</pre>
     *
     * @param propOrColumnName the property/column name to group by descending
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), or if {@code propOrColumnName}
     *                                  begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or
     *                                  {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively as a whole token
     *                                  (so {@code where_x} is accepted), which cannot be nested inside a clause
     */
    public static GroupBy groupByDesc(final String propOrColumnName) {
        return new GroupBy(propOrColumnName, SortDirection.DESC);
    }

    /**
     * Creates a {@link GroupBy} clause with descending order for the specified properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GroupBy groupBy = Filters.groupByDesc("sales", "region");
     * // Results in SQL like: GROUP BY sales DESC, region DESC
     * }</pre>
     *
     * @param propNames the property/column names to group by descending
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static GroupBy groupByDesc(final String... propNames) {
        return new GroupBy(propNames == null ? Collections.emptyList() : Arrays.asList(propNames), SortDirection.DESC);
    }

    /**
     * Creates a {@link GroupBy} clause with descending order for properties from a collection.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("sales", "region");
     * GroupBy groupBy = Filters.groupByDesc(columns);
     * // Results in SQL like: GROUP BY sales DESC, region DESC
     * }</pre>
     *
     * @param propNames collection of property/column names to group by descending
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields an empty snapshot,
     *                                  or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static GroupBy groupByDesc(final Collection<String> propNames) {
        return new GroupBy(propNames, SortDirection.DESC);
    }

    /**
     * Creates a {@link GroupBy} clause with the specified property names.
     * Groups results by the given columns without appending a sort direction.
     * Use an {@link OrderBy} clause when the result rows require a defined order.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GroupBy groupBy = Filters.groupBy("department", "role");
     * // Results in SQL like: GROUP BY department, role
     * }</pre>
     *
     * @param propNames the property/column names to group by
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static GroupBy groupBy(final String... propNames) {
        return new GroupBy(propNames);
    }

    /**
     * Creates a {@link GroupBy} clause with properties from a collection.
     * Groups results by the given columns without appending a sort direction.
     * Use an {@link OrderBy} clause when the result rows require a defined order.
     * To append a sort direction to every grouping column, use {@link #groupBy(Collection, SortDirection)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("country", "city");
     * GroupBy groupBy = Filters.groupBy(columns);
     * // Results in SQL like: GROUP BY country, city
     * }</pre>
     *
     * @param propNames collection of property/column names to group by
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static GroupBy groupBy(final Collection<String> propNames) {
        return new GroupBy(propNames);
    }

    /**
     * Creates a {@link GroupBy} clause with properties and specified sort direction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GroupBy groupBy = Filters.groupBy(Arrays.asList("sales", "region"), SortDirection.DESC);
     * // Results in SQL like: GROUP BY sales DESC, region DESC
     * }</pre>
     *
     * @param propNames collection of property/column names to group by
     * @param direction the sort direction ({@code ASC} or {@code DESC})
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields an empty snapshot,
     *                                  if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), if {@code direction} is {@code null},
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static GroupBy groupBy(final Collection<String> propNames, final SortDirection direction) {
        return new GroupBy(propNames, direction);
    }

    /**
     * Creates a {@link GroupBy} clause with a single property and sort direction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GroupBy groupBy = Filters.groupBy("category", SortDirection.DESC);
     * // Results in SQL like: GROUP BY category DESC
     * }</pre>
     *
     * @param propName the property/column name to group by
     * @param direction the sort direction ({@code ASC} or {@code DESC})
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), if {@code direction} is {@code null},
     *                                  or if {@code propName} begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static GroupBy groupBy(final String propName, final SortDirection direction) {
        return new GroupBy(propName, direction);
    }

    /**
     * Creates a {@link GroupBy} clause with two properties and their respective sort directions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GroupBy groupBy = Filters.groupBy("year", SortDirection.DESC, "month", SortDirection.ASC);
     * // Results in SQL like: GROUP BY year DESC, month ASC
     * }</pre>
     *
     * @param propName1 first property name
     * @param direction1 first property sort direction
     * @param propName2 second property name
     * @param direction2 second property sort direction
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if a property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), or its direction is {@code null}
     *                                  (null, empty or blank names and null directions are checked pair by pair in signature order), if the names are not distinct, or if {@code propName1} begins with a SQL clause
     *                                  keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with
     *                                  {@code ON}/{@code USING}, matched case-insensitively as a whole token (so {@code where_x} is
     *                                  accepted), which cannot be nested inside a clause
     */
    public static GroupBy groupBy(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2) {
        checkSortEntry(propName1, direction1);
        checkSortEntry(propName2, direction2);
        checkDistinctPropNames(propName1, propName2);

        return groupBy(N.asMap(propName1, direction1, propName2, direction2));
    }

    /**
     * Creates a {@link GroupBy} clause with three properties and their respective sort directions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GroupBy groupBy = Filters.groupBy("country", SortDirection.ASC, "state", SortDirection.ASC, "city", SortDirection.DESC);
     * // Results in SQL like: GROUP BY country ASC, state ASC, city DESC
     * }</pre>
     *
     * @param propName1 first property name
     * @param direction1 first property sort direction
     * @param propName2 second property name
     * @param direction2 second property sort direction
     * @param propName3 third property name
     * @param direction3 third property sort direction
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if a property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), or its direction is {@code null}
     *                                  (null, empty or blank names and null directions are checked pair by pair in signature order), if the names are not distinct, or if {@code propName1} begins with a SQL clause
     *                                  keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with
     *                                  {@code ON}/{@code USING}, matched case-insensitively as a whole token (so {@code where_x} is
     *                                  accepted), which cannot be nested inside a clause
     */
    public static GroupBy groupBy(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2,
            final String propName3, final SortDirection direction3) {
        checkSortEntry(propName1, direction1);
        checkSortEntry(propName2, direction2);
        checkSortEntry(propName3, direction3);
        checkDistinctPropNames(propName1, propName2, propName3);

        return groupBy(N.asMap(propName1, direction1, propName2, direction2, propName3, direction3));
    }

    /**
     * Creates a {@link GroupBy} clause from a map of property names to sort directions.
     * The map should be a {@link java.util.LinkedHashMap} to preserve insertion order.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, SortDirection> orders = new LinkedHashMap<>();
     * orders.put("department", SortDirection.ASC);
     * orders.put("salary", SortDirection.DESC);
     * GroupBy groupBy = Filters.groupBy(orders);
     * // Results in SQL like: GROUP BY department ASC, salary DESC
     * }</pre>
     *
     * @param groupings map of property names to sort directions (should be a {@link java.util.LinkedHashMap} to preserve order)
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code groupings} is {@code null} or empty, if any map entry is {@code null},
     *                                  if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), if any sort direction is {@code null},
     *                                  or if the first key begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static GroupBy groupBy(final Map<String, SortDirection> groupings) {
        return new GroupBy(groupings);
    }

    /**
     * Creates a {@link GroupBy} clause with a custom condition.
     * Allows for complex {@code GROUP BY} expressions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * GroupBy groupBy = Filters.groupBy(
     *     Filters.expr("YEAR(order_date), MONTH(order_date)")
     * );
     * // Results in SQL like: GROUP BY YEAR(order_date), MONTH(order_date)
     * }</pre>
     *
     * @param condition the grouping condition (must not be {@code null})
     * @return a {@link GroupBy} clause
     * @throws IllegalArgumentException if {@code condition} is {@code null}, has a null operator, is or contains a Criteria, is a standalone {@link SubQuery} or another clause, contains an {@code ON}/{@code USING} condition or an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), or is a blank or comment-only {@link SqlExpression} — none of which can be nested inside a clause
     */
    public static GroupBy groupBy(final Condition condition) {
        return new GroupBy(condition);
    }

    /**
     * Creates a {@link Having} clause with the specified condition.
     * {@code HAVING} is used to filter grouped results.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Having having = Filters.having(Filters.greaterThan("COUNT(*)", 5));
     * // Results in SQL like: HAVING COUNT(*) > 5
     * }</pre>
     *
     * @param condition the condition for the {@code HAVING} clause (must not be {@code null})
     * @return a {@link Having} clause
     * @throws IllegalArgumentException if {@code condition} is {@code null}, has a null operator, is or contains a Criteria, is a standalone {@link SubQuery} or another clause, contains an {@code ON}/{@code USING} condition or an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), or is a blank or comment-only {@link SqlExpression} — none of which can be nested inside a clause
     */
    public static Having having(final Condition condition) {
        return new Having(condition);
    }

    /**
     * Creates a {@link Having} clause from a raw SQL expression string.
     * Useful for aggregate function conditions.
     *
     * <p><b>Warning:</b> {@code expr} is SQL text, not a bind value. When rendered by a configured
     * SqlBuilder, detected identifiers may still be converted according to its naming policy. Do not
     * build it from untrusted input; prefer {@link #having(Condition)} with parameterized conditions.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Having having = Filters.having("SUM(amount) > 1000");
     * // Results in SQL like: HAVING SUM(amount) > 1000
     * }</pre>
     *
     * @param expr the SQL expression as a string (must not be {@code null}, empty, or blank)
     * @return a {@link Having} clause
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank (rejected up front,
     *         with the same {@code 'expr' cannot be null or empty or blank} message as {@code Criteria.Builder.having(String)}),
     *         if {@code expr} contains only SQL comments, or if {@code expr} begins with a SQL clause keyword (for
     *         example {@code WHERE}, {@code ORDER BY}, {@code LEFT [OUTER] JOIN}, {@code UNION}) or an
     *         {@code ON}/{@code USING} connector, which cannot be nested inside a clause
     */
    public static Having having(final String expr) {
        N.checkArgNotBlank(expr, cs.expr);

        return new Having(expr(expr));
    }

    /**
     * Creates an {@link OrderBy} clause with ascending order for a single property.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OrderBy orderBy = Filters.orderByAsc("created_date");
     * // Results in SQL like: ORDER BY created_date ASC
     * }</pre>
     *
     * @param propOrColumnName the property/column name to order by ascending
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), or if {@code propOrColumnName}
     *                                  begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or
     *                                  {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively as a whole token
     *                                  (so {@code where_x} is accepted), which cannot be nested inside a clause
     */
    public static OrderBy orderByAsc(final String propOrColumnName) {
        return new OrderBy(propOrColumnName, SortDirection.ASC);
    }

    /**
     * Creates an {@link OrderBy} clause with ascending order for the specified properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OrderBy orderBy = Filters.orderByAsc("created_date", "id");
     * // Results in SQL like: ORDER BY created_date ASC, id ASC
     * }</pre>
     *
     * @param propNames the property/column names to order by ascending
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static OrderBy orderByAsc(final String... propNames) {
        return new OrderBy(propNames == null ? Collections.emptyList() : Arrays.asList(propNames), SortDirection.ASC);
    }

    /**
     * Creates an {@link OrderBy} clause with ascending order for properties from a collection.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("priority", "created_date");
     * OrderBy orderBy = Filters.orderByAsc(columns);
     * // Results in SQL like: ORDER BY priority ASC, created_date ASC
     * }</pre>
     *
     * @param propNames collection of property/column names to order by ascending
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields an empty snapshot,
     *                                  or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static OrderBy orderByAsc(final Collection<String> propNames) {
        return new OrderBy(propNames, SortDirection.ASC);
    }

    /**
     * Creates an {@link OrderBy} clause with descending order for a single property.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OrderBy orderBy = Filters.orderByDesc("score");
     * // Results in SQL like: ORDER BY score DESC
     * }</pre>
     *
     * @param propOrColumnName the property/column name to order by descending
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), or if {@code propOrColumnName}
     *                                  begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or
     *                                  {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively as a whole token
     *                                  (so {@code where_x} is accepted), which cannot be nested inside a clause
     */
    public static OrderBy orderByDesc(final String propOrColumnName) {
        return new OrderBy(propOrColumnName, SortDirection.DESC);
    }

    /**
     * Creates an {@link OrderBy} clause with descending order for the specified properties.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OrderBy orderBy = Filters.orderByDesc("score", "timestamp");
     * // Results in SQL like: ORDER BY score DESC, timestamp DESC
     * }</pre>
     *
     * @param propNames the property/column names to order by descending
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static OrderBy orderByDesc(final String... propNames) {
        return new OrderBy(propNames == null ? Collections.emptyList() : Arrays.asList(propNames), SortDirection.DESC);
    }

    /**
     * Creates an {@link OrderBy} clause with descending order for properties from a collection.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("amount", "date");
     * OrderBy orderBy = Filters.orderByDesc(columns);
     * // Results in SQL like: ORDER BY amount DESC, date DESC
     * }</pre>
     *
     * @param propNames collection of property/column names to order by descending
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields an empty snapshot,
     *                                  or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static OrderBy orderByDesc(final Collection<String> propNames) {
        return new OrderBy(propNames, SortDirection.DESC);
    }

    /**
     * Creates an {@link OrderBy} clause with the specified property names.
     * Orders results by the given columns; no explicit sort direction keyword is emitted, so SQL's default ordering direction applies.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OrderBy orderBy = Filters.orderBy("last_name", "first_name");
     * // Results in SQL like: ORDER BY last_name, first_name
     * }</pre>
     *
     * @param propNames the property/column names to order by
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static OrderBy orderBy(final String... propNames) {
        return new OrderBy(propNames);
    }

    /**
     * Creates an {@link OrderBy} clause with properties from a collection. No explicit sort direction keyword is emitted; SQL's default
     * ordering direction applies.
     *
     * <p>The iteration order of the collection determines the sort priority. Use an order-preserving collection (such as {@link List} or
     * {@link java.util.LinkedHashSet}) to guarantee predictable ordering.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> columns = Arrays.asList("name", "age");
     * OrderBy orderBy = Filters.orderBy(columns);
     * // Results in SQL like: ORDER BY name, age
     * }</pre>
     *
     * @param propNames collection of property/column names to order by
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment),
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static OrderBy orderBy(final Collection<String> propNames) {
        return new OrderBy(propNames);
    }

    /**
     * Creates an {@link OrderBy} clause with properties and specified sort direction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OrderBy orderBy = Filters.orderBy(Arrays.asList("price", "rating"), SortDirection.DESC);
     * // Results in SQL like: ORDER BY price DESC, rating DESC
     * }</pre>
     *
     * @param propNames collection of property/column names to order by
     * @param direction the sort direction ({@code ASC} or {@code DESC})
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields an empty snapshot,
     *                                  if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), if {@code direction} is {@code null},
     *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static OrderBy orderBy(final Collection<String> propNames, final SortDirection direction) {
        return new OrderBy(propNames, direction);
    }

    /**
     * Creates an {@link OrderBy} clause with a single property and sort direction.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OrderBy orderBy = Filters.orderBy("modified_date", SortDirection.DESC);
     * // Results in SQL like: ORDER BY modified_date DESC
     * }</pre>
     *
     * @param propName the property/column name to order by
     * @param direction the sort direction ({@code ASC} or {@code DESC})
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), if {@code direction} is {@code null},
     *                                  or if {@code propName} begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static OrderBy orderBy(final String propName, final SortDirection direction) {
        return new OrderBy(propName, direction);
    }

    /**
     * Creates an {@link OrderBy} clause with two properties and their respective sort directions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OrderBy orderBy = Filters.orderBy("status", SortDirection.ASC, "priority", SortDirection.DESC);
     * // Results in SQL like: ORDER BY status ASC, priority DESC
     * }</pre>
     *
     * @param propName1 first property name
     * @param direction1 first property sort direction
     * @param propName2 second property name
     * @param direction2 second property sort direction
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if a property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), or its direction is {@code null}
     *                                  (null, empty or blank names and null directions are checked pair by pair in signature order), if the names are not distinct, or if {@code propName1} begins with a SQL clause
     *                                  keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with
     *                                  {@code ON}/{@code USING}, matched case-insensitively as a whole token (so {@code where_x} is
     *                                  accepted), which cannot be nested inside a clause
     */
    public static OrderBy orderBy(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2) {
        checkSortEntry(propName1, direction1);
        checkSortEntry(propName2, direction2);
        checkDistinctPropNames(propName1, propName2);

        return orderBy(N.asMap(propName1, direction1, propName2, direction2));
    }

    /**
     * Creates an {@link OrderBy} clause with three properties and their respective sort directions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OrderBy orderBy = Filters.orderBy("year", SortDirection.DESC, "month", SortDirection.DESC, "day", SortDirection.ASC);
     * // Results in SQL like: ORDER BY year DESC, month DESC, day ASC
     * }</pre>
     *
     * @param propName1 first property name
     * @param direction1 first property sort direction
     * @param propName2 second property name
     * @param direction2 second property sort direction
     * @param propName3 third property name
     * @param direction3 third property sort direction
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if a property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), or its direction is {@code null}
     *                                  (null, empty or blank names and null directions are checked pair by pair in signature order), if the names are not distinct, or if {@code propName1} begins with a SQL clause
     *                                  keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with
     *                                  {@code ON}/{@code USING}, matched case-insensitively as a whole token (so {@code where_x} is
     *                                  accepted), which cannot be nested inside a clause
     */
    public static OrderBy orderBy(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2,
            final String propName3, final SortDirection direction3) {
        checkSortEntry(propName1, direction1);
        checkSortEntry(propName2, direction2);
        checkSortEntry(propName3, direction3);
        checkDistinctPropNames(propName1, propName2, propName3);

        return orderBy(N.asMap(propName1, direction1, propName2, direction2, propName3, direction3));
    }

    /**
     * Validates one property/direction pair before a multi-property sort is assembled.
     *
     * @param propName the property name
     * @param direction the sort direction
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an
     *         unterminated block comment (see {@link #checkPropName(String)}), or {@code direction} is {@code null}
     */
    private static void checkSortEntry(final String propName, final SortDirection direction) {
        checkPropName(propName);

        if (direction == null) {
            throw new IllegalArgumentException("SortDirection for '" + propName + "' must not be null");
        }
    }

    /**
     * Validates a property name before a helper checks its other arguments, with the rules the condition constructors
     * apply: not {@code null}, empty, blank or control/space-only; not comment-only, where a leading SQL Server
     * {@code #name}/{@code ##name} temporary-table reference ({@code "#t.name"}) is a name rather than a MySQL
     * {@code #} comment; and no unterminated block comment.
     *
     * @param propName the property name to validate
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an
     *         unterminated block comment
     */
    private static void checkPropName(final String propName) {
        if (QueryUtil.isBlankOrControlOrSpaceOnly(propName)) {
            throw new IllegalArgumentException("Property name must not be null, empty, or blank");
        }

        if (!QueryUtil.hasSqlTokenOutsideComments(propName) && !QueryUtil.startsWithTemporaryTableName(propName)) {
            throw new IllegalArgumentException("Property name must not consist only of SQL comments: " + propName);
        }

        if (QueryUtil.hasUnterminatedBlockComment(propName)) {
            throw new IllegalArgumentException("Property name must not contain an unterminated block comment: " + propName);
        }
    }

    private static void checkDistinctPropNames(final String propName1, final String propName2) {
        if (propName1 != null && propName1.equals(propName2)) {
            throw new IllegalArgumentException("Duplicate property name: " + propName1);
        }
    }

    private static void checkDistinctPropNames(final String propName1, final String propName2, final String propName3) {
        checkDistinctPropNames(propName1, propName2);
        checkDistinctPropNames(propName1, propName3);
        checkDistinctPropNames(propName2, propName3);
    }

    /**
     * Creates an {@link OrderBy} clause from a map of property names to sort directions.
     * The map should be a {@link java.util.LinkedHashMap} to preserve insertion order.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, SortDirection> orders = new LinkedHashMap<>();
     * orders.put("category", SortDirection.ASC);
     * orders.put("price", SortDirection.DESC);
     * orders.put("name", SortDirection.ASC);
     * OrderBy orderBy = Filters.orderBy(orders);
     * // Results in SQL like: ORDER BY category ASC, price DESC, name ASC
     * }</pre>
     *
     * @param orders map of property names to sort directions (should be a {@link java.util.LinkedHashMap} to preserve order)
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code orders} is {@code null} or empty, if any map entry is {@code null},
     *                                  if any property name is {@code null}, empty, blank, or comment-only (or ends inside an unterminated block comment), if any sort direction is {@code null},
     *                                  or if the first key begins with a SQL clause keyword (for example {@code WHERE},
     *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
     *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
     *                                  inside a clause
     */
    public static OrderBy orderBy(final Map<String, SortDirection> orders) {
        return new OrderBy(orders);
    }

    /**
     * Creates an {@link OrderBy} clause with a custom condition.
     * Allows for complex {@code ORDER BY} expressions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * OrderBy orderBy = Filters.orderBy(
     *     Filters.expr("CASE WHEN status = 'urgent' THEN 1 ELSE 2 END, created_date DESC")
     * );
     * // Results in SQL like: ORDER BY CASE WHEN status = 'urgent' THEN 1 ELSE 2 END, created_date DESC
     * }</pre>
     *
     * @param condition the ordering condition (must not be {@code null})
     * @return an {@link OrderBy} clause
     * @throws IllegalArgumentException if {@code condition} is {@code null}, has a null operator, is or contains a Criteria, is a standalone {@link SubQuery} or another clause, contains an {@code ON}/{@code USING} condition or an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), or is a blank or comment-only {@link SqlExpression} — none of which can be nested inside a clause
     */
    public static OrderBy orderBy(final Condition condition) {
        return new OrderBy(condition);
    }

    /**
     * Creates an {@link On} clause for JOIN operations with the specified condition.
     *
     * <p>A String value passed to {@link #equal(String, Object)} is a data value:
     * {@code equal("users.id", "orders.user_id")} compares {@code users.id} with the literal
     * {@code 'orders.user_id'} (or its bind parameter). To compare two
     * columns, use {@link #on(String, String)} or {@link #expr(String)} as shown below.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * On on = Filters.on(Filters.expr("users.id = orders.user_id"));
     * // Results in SQL like: ON users.id = orders.user_id
     * }</pre>
     *
     * @param condition the join condition (must not be {@code null})
     * @return an {@link On} clause
     * @throws IllegalArgumentException if {@code condition} is {@code null}, has a {@code null} operator, or is/contains a Criteria, another clause, an {@code ON}/{@code USING} condition, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
     */
    public static On on(final Condition condition) {
        return new On(condition);
    }

    /**
     * Creates an {@link On} clause from a raw SQL expression string for JOIN operations.
     *
     * <p><b>Warning:</b> the expression is SQL text rather than a bind value. When rendered by a
     * configured SqlBuilder, detected identifiers may still be converted according to its naming policy.
     * Do not build it from untrusted input — use {@link #on(Condition)} with parameterized conditions instead.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * On on = Filters.on("users.department_id = departments.id AND users.active = true");
     * // Results in SQL like: ON users.department_id = departments.id AND users.active = true
     * }</pre>
     *
     * @param expr the join condition as a string (must not be {@code null}, empty, or blank)
     * @return an {@link On} clause
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank (rejected up front,
     *         with the same {@code 'expr' cannot be null or empty or blank} message as {@link #where(String)}),
     *         if {@code expr} contains only SQL comments, or if {@code expr} begins with a SQL clause keyword (for
     *         example {@code WHERE}, {@code ORDER BY}, {@code LEFT [OUTER] JOIN}, {@code UNION}) or an
     *         {@code ON}/{@code USING} connector, which is not a predicate and cannot be used as a join condition
     */
    public static On on(final String expr) {
        N.checkArgNotBlank(expr, cs.expr);

        return new On(expr(expr));
    }

    /**
     * Creates an {@link On} clause for a simple equality join between two columns.
     *
     * <p><b>Note:</b> unlike {@code SqlBuilder}'s {@code on(String...)} — where each argument is a
     * complete boolean expression and multiple arguments are joined with {@code AND} — the two strings
     * here are <em>column names</em> forming a single equality {@code ON leftPropName = rightPropName}.
     * To pass a complete expression, use {@link #on(String)} instead.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * On on = Filters.on("user_id", "id");
     * // Results in SQL like: ON user_id = id
     * }</pre>
     *
     * @param leftPropName the first column name
     * @param rightPropName the second column name to join with
     * @return an {@link On} clause
     * @throws IllegalArgumentException if {@code leftPropName} or {@code rightPropName} is {@code null}, empty, or blank,
     *                                  consists only of SQL comments, or contains an unterminated block comment
     */
    public static On on(final String leftPropName, final String rightPropName) {
        return new On(leftPropName, rightPropName);
    }

    /**
     * Creates an {@link On} clause from a map of column pairs for JOIN operations.
     * Each entry represents an equality join condition between two columns; multiple entries
     * are combined with {@code AND}. Use a {@link java.util.LinkedHashMap} to preserve the
     * order of the equality conditions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Map<String, String> joinPairs = new LinkedHashMap<>();
     * joinPairs.put("orders.user_id", "users.id");
     * joinPairs.put("orders.product_id", "products.id");
     * On on = Filters.on(joinPairs);
     * // Generates: ON ((orders.user_id = users.id) AND (orders.product_id = products.id))
     * }</pre>
     *
     * @param propNamePairs map of column name pairs for joining (should be a
     *                     {@link java.util.LinkedHashMap} to preserve order; must not be {@code null} or empty)
     * @return an {@link On} clause
     * @throws IllegalArgumentException if {@code propNamePairs} is {@code null}, empty, or contains a {@code null} entry,
     *                                  a {@code null}, empty, or blank column name, or a column name consisting only of SQL comments or containing an unterminated block comment
     */
    public static On on(final Map<String, String> propNamePairs) {
        return new On(propNamePairs);
    }

    /**
     * Creates a USING clause for JOIN operations with the specified columns.
     * USING is an alternative to ON when joining tables on columns with the same name.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Using usingClause = Filters.using("user_id", "department_id");
     * // Results in SQL like: USING (user_id, department_id)
     * }</pre>
     *
     * @param columnNames the column names used for joining
     * @return a {@link Using} clause
     * @throws IllegalArgumentException if {@code columnNames} is {@code null}, empty, contains a {@code null}, empty, or blank element, a qualified (dotted) column name, or a name containing {@code ,}, {@code (}, or {@code )},
     *                                  or an unquoted name containing a SQL comment token ({@code --}, {@code #}, or {@code /*})
     */
    @Beta
    public static Using using(final String... columnNames) {
        return new Using(columnNames);
    }

    /**
     * Creates a USING clause from a collection of column names for JOIN operations.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> cols = Arrays.asList("user_id", "department_id");
     * Using usingClause = Filters.using(cols);
     * // Results in SQL like: USING (user_id, department_id)
     * }</pre>
     *
     * @param columnNames collection of column names used for joining
     * @return a {@link Using} clause
     * @throws IllegalArgumentException if {@code columnNames} is {@code null}, empty, contains a {@code null}, empty, or blank element, a qualified (dotted) column name, or a name containing {@code ,}, {@code (}, or {@code )},
     *                                  or an unquoted name containing a SQL comment token ({@code --}, {@code #}, or {@code /*})
     */
    @Beta
    public static Using using(final Collection<String> columnNames) {
        return new Using(columnNames);
    }

    /**
     * Creates a {@link Join} clause for the specified entity/table without a join condition.
     *
     * <p><b>This factory always throws {@link IllegalArgumentException}:</b> a qualified {@code JOIN} requires an
     * {@code ON}/{@code USING} predicate, so a {@link Join} cannot be built from an entity name alone. Use
     * {@link #join(String, Condition)} with {@link #on(String, String)} / {@link #using(String...)} to supply the
     * predicate, or {@link #crossJoin(String)} for an unconditional join.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filters.join("orders") always throws; supply the predicate instead:
     * Join join = Filters.join("orders", Filters.on("users.id", "orders.user_id"));
     * // Results in SQL like: JOIN orders ON users.id = orders.user_id
     * }</pre>
     *
     * @param joinEntity the entity/table name to join
     * @return never returns normally
     * @throws IllegalArgumentException always: if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment that is reported
     *                                  first; otherwise because a qualified {@code JOIN} requires a non-null
     *                                  {@code ON}/{@code USING} predicate
     * @deprecated always throws; use {@link #join(String, Condition)} or {@link #crossJoin(String)} instead
     */
    @Deprecated
    public static Join join(final String joinEntity) {
        return new Join(joinEntity);
    }

    /**
     * Creates a {@link Join} clause with the specified entity and join condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Join join = Filters.join("orders",
     *     Filters.on("users.id", "orders.user_id"));
     * // Results in SQL like: JOIN orders ON users.id = orders.user_id
     * }</pre>
     *
     * @param joinEntity the entity/table name to join
     * @param joinCondition the join condition (must not be {@code null}); a plain predicate is rendered with an {@code ON}
     *                      prefix, an {@link On}/{@link Using} supplies its own keyword — use {@link #crossJoin(String)} /
     *                      {@link #naturalJoin(String)} for a join without an explicit condition
     * @return a {@link Join} clause
     * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment; if {@code joinCondition} is {@code null};
     *                                  or if {@code joinCondition} is or contains a
     *                                  {@link com.landawn.abacus.query.condition.Criteria Criteria}, a null operator, a SQL clause,
     *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested ON/USING
     *                                  connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone
     *                                  {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
     */
    public static Join join(final String joinEntity, final Condition joinCondition) {
        return new Join(joinEntity, joinCondition);
    }

    /**
     * Creates a {@link Join} clause with multiple entities and a join condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Join join = Filters.join(Arrays.asList("orders", "products"),
     *     Filters.on("orders.product_id", "products.id"));
     * // Results in SQL like: JOIN (orders CROSS JOIN products) ON orders.product_id = products.id
     * }</pre>
     *
     * @param joinEntities collection of entity/table names to join
     * @param joinCondition the join condition (must not be {@code null}); a plain predicate is rendered with an {@code ON}
     *                      prefix, an {@link On}/{@link Using} supplies its own keyword — use {@link #crossJoin(String)} /
     *                      {@link #naturalJoin(String)} for a join without an explicit condition
     * @return a {@link Join} clause
     * @throws IllegalArgumentException if {@code joinEntities} is {@code null}, empty, or contains a {@code null}/empty/blank element or an element containing an unterminated block comment;
     *                                  if {@code joinCondition} is {@code null}; or if {@code joinCondition} is or contains a
     *                                  {@link com.landawn.abacus.query.condition.Criteria Criteria}, a null operator, a SQL clause,
     *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested ON/USING
     *                                  connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone
     *                                  {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
     */
    public static Join join(final Collection<String> joinEntities, final Condition joinCondition) {
        return new Join(joinEntities, joinCondition);
    }

    /**
     * Creates a {@link LeftJoin} clause for the specified entity/table without a join condition.
     *
     * <p><b>This factory always throws {@link IllegalArgumentException}:</b> a qualified {@code LEFT JOIN} requires an
     * {@code ON}/{@code USING} predicate, so a {@link LeftJoin} cannot be built from an entity name alone. Use
     * {@link #leftJoin(String, Condition)} with {@link #on(String, String)} / {@link #using(String...)} to supply the
     * predicate, or {@link #crossJoin(String)} for an unconditional join.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filters.leftJoin("orders") always throws; supply the predicate instead:
     * LeftJoin join = Filters.leftJoin("orders", Filters.on("users.id", "orders.user_id"));
     * // Results in SQL like: LEFT JOIN orders ON users.id = orders.user_id
     * }</pre>
     *
     * @param joinEntity the entity/table name to join
     * @return never returns normally
     * @throws IllegalArgumentException always: if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment that is reported
     *                                  first; otherwise because a qualified {@code LEFT JOIN} requires a non-null
     *                                  {@code ON}/{@code USING} predicate
     * @deprecated always throws; use {@link #leftJoin(String, Condition)} or {@link #crossJoin(String)} instead
     */
    @Deprecated
    public static LeftJoin leftJoin(final String joinEntity) {
        return new LeftJoin(joinEntity);
    }

    /**
     * Creates a LEFT JOIN clause with the specified entity and join condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LeftJoin join = Filters.leftJoin("orders",
     *     Filters.on("users.id", "orders.user_id"));
     * // Results in SQL like: LEFT JOIN orders ON users.id = orders.user_id
     * }</pre>
     *
     * @param joinEntity the entity/table name to left join
     * @param joinCondition the join condition (must not be {@code null}); a plain predicate is rendered with an {@code ON}
     *                      prefix, an {@link On}/{@link Using} supplies its own keyword — use {@link #crossJoin(String)} /
     *                      {@link #naturalJoin(String)} for a join without an explicit condition
     * @return a {@link LeftJoin} clause
     * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment; if {@code joinCondition} is {@code null};
     *                                  or if {@code joinCondition} is or contains a
     *                                  {@link com.landawn.abacus.query.condition.Criteria Criteria}, a null operator, a SQL clause,
     *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested ON/USING
     *                                  connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone
     *                                  {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
     */
    public static LeftJoin leftJoin(final String joinEntity, final Condition joinCondition) {
        return new LeftJoin(joinEntity, joinCondition);
    }

    /**
     * Creates a LEFT JOIN clause with multiple entities and a join condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * LeftJoin join = Filters.leftJoin(Arrays.asList("orders", "order_items"),
     *     Filters.on("orders.id", "order_items.order_id"));
     * // Results in SQL like: LEFT JOIN (orders CROSS JOIN order_items) ON orders.id = order_items.order_id
     * }</pre>
     *
     * @param joinEntities collection of entity/table names to left join
     * @param joinCondition the join condition (must not be {@code null}); a plain predicate is rendered with an {@code ON}
     *                      prefix, an {@link On}/{@link Using} supplies its own keyword — use {@link #crossJoin(String)} /
     *                      {@link #naturalJoin(String)} for a join without an explicit condition
     * @return a {@link LeftJoin} clause
     * @throws IllegalArgumentException if {@code joinEntities} is {@code null}, empty, or contains a {@code null}/empty/blank element or an element containing an unterminated block comment;
     *                                  if {@code joinCondition} is {@code null}; or if {@code joinCondition} is or contains a
     *                                  {@link com.landawn.abacus.query.condition.Criteria Criteria}, a null operator, a SQL clause,
     *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested ON/USING
     *                                  connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone
     *                                  {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
     */
    public static LeftJoin leftJoin(final Collection<String> joinEntities, final Condition joinCondition) {
        return new LeftJoin(joinEntities, joinCondition);
    }

    /**
     * Creates a {@link RightJoin} clause for the specified entity/table without a join condition.
     *
     * <p><b>This factory always throws {@link IllegalArgumentException}:</b> a qualified {@code RIGHT JOIN} requires an
     * {@code ON}/{@code USING} predicate, so a {@link RightJoin} cannot be built from an entity name alone. Use
     * {@link #rightJoin(String, Condition)} with {@link #on(String, String)} / {@link #using(String...)} to supply the
     * predicate, or {@link #crossJoin(String)} for an unconditional join.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filters.rightJoin("users") always throws; supply the predicate instead:
     * RightJoin join = Filters.rightJoin("users", Filters.on("orders.user_id", "users.id"));
     * // Results in SQL like: RIGHT JOIN users ON orders.user_id = users.id
     * }</pre>
     *
     * @param joinEntity the entity/table name to join
     * @return never returns normally
     * @throws IllegalArgumentException always: if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment that is reported
     *                                  first; otherwise because a qualified {@code RIGHT JOIN} requires a non-null
     *                                  {@code ON}/{@code USING} predicate
     * @deprecated always throws; use {@link #rightJoin(String, Condition)} or {@link #crossJoin(String)} instead
     */
    @Deprecated
    public static RightJoin rightJoin(final String joinEntity) {
        return new RightJoin(joinEntity);
    }

    /**
     * Creates a RIGHT JOIN clause with the specified entity and join condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * RightJoin join = Filters.rightJoin("users",
     *     Filters.on("orders.user_id", "users.id"));
     * // Results in SQL like: RIGHT JOIN users ON orders.user_id = users.id
     * }</pre>
     *
     * @param joinEntity the entity/table name to right join
     * @param joinCondition the join condition (must not be {@code null}); a plain predicate is rendered with an {@code ON}
     *                      prefix, an {@link On}/{@link Using} supplies its own keyword — use {@link #crossJoin(String)} /
     *                      {@link #naturalJoin(String)} for a join without an explicit condition
     * @return a {@link RightJoin} clause
     * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment; if {@code joinCondition} is {@code null};
     *                                  or if {@code joinCondition} is or contains a
     *                                  {@link com.landawn.abacus.query.condition.Criteria Criteria}, a null operator, a SQL clause,
     *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested ON/USING
     *                                  connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone
     *                                  {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
     */
    public static RightJoin rightJoin(final String joinEntity, final Condition joinCondition) {
        return new RightJoin(joinEntity, joinCondition);
    }

    /**
     * Creates a RIGHT JOIN clause with multiple entities and a join condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * RightJoin join = Filters.rightJoin(Arrays.asList("departments", "locations"),
     *     Filters.on("departments.location_id", "locations.id"));
     * // Results in SQL like: RIGHT JOIN (departments CROSS JOIN locations) ON departments.location_id = locations.id
     * }</pre>
     *
     * @param joinEntities collection of entity/table names to right join
     * @param joinCondition the join condition (must not be {@code null}); a plain predicate is rendered with an {@code ON}
     *                      prefix, an {@link On}/{@link Using} supplies its own keyword — use {@link #crossJoin(String)} /
     *                      {@link #naturalJoin(String)} for a join without an explicit condition
     * @return a {@link RightJoin} clause
     * @throws IllegalArgumentException if {@code joinEntities} is {@code null}, empty, or contains a {@code null}/empty/blank element or an element containing an unterminated block comment;
     *                                  if {@code joinCondition} is {@code null}; or if {@code joinCondition} is or contains a
     *                                  {@link com.landawn.abacus.query.condition.Criteria Criteria}, a null operator, a SQL clause,
     *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested ON/USING
     *                                  connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone
     *                                  {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
     */
    public static RightJoin rightJoin(final Collection<String> joinEntities, final Condition joinCondition) {
        return new RightJoin(joinEntities, joinCondition);
    }

    /**
     * Creates a CROSS JOIN clause for the specified entity/table.
     * Returns the Cartesian product of both tables.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * CrossJoin join = Filters.crossJoin("colors");
     * // Results in SQL like: CROSS JOIN colors
     * }</pre>
     *
     * @param joinEntity the entity/table name to cross join
     * @return a {@link CrossJoin} clause
     * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment
     */
    public static CrossJoin crossJoin(final String joinEntity) {
        return new CrossJoin(joinEntity);
    }

    /**
     * Creates a conditionless CROSS JOIN for multiple entities.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * CrossJoin join = Filters.crossJoin(Arrays.asList("colors", "sizes"));
     * // Results in SQL like: CROSS JOIN (colors CROSS JOIN sizes)
     * }</pre>
     *
     * @param joinEntities the entity/table names to cross join
     * @return a {@link CrossJoin} clause
     * @throws IllegalArgumentException if {@code joinEntities} is {@code null}, empty, or contains a null, empty, or blank name or a name containing an unterminated block comment
     */
    public static CrossJoin crossJoin(final Collection<String> joinEntities) {
        return new CrossJoin(joinEntities);
    }

    /**
     * Creates a {@link FullJoin} clause for the specified entity/table without a join condition.
     *
     * <p><b>This factory always throws {@link IllegalArgumentException}:</b> a qualified {@code FULL JOIN} requires an
     * {@code ON}/{@code USING} predicate, so a {@link FullJoin} cannot be built from an entity name alone. Use
     * {@link #fullJoin(String, Condition)} with {@link #on(String, String)} / {@link #using(String...)} to supply the
     * predicate, or {@link #crossJoin(String)} for an unconditional join.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filters.fullJoin("employees") always throws; supply the predicate instead:
     * FullJoin join = Filters.fullJoin("employees", Filters.on("departments.id", "employees.dept_id"));
     * // Results in SQL like: FULL JOIN employees ON departments.id = employees.dept_id
     * }</pre>
     *
     * @param joinEntity the entity/table name to join
     * @return never returns normally
     * @throws IllegalArgumentException always: if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment that is reported
     *                                  first; otherwise because a qualified {@code FULL JOIN} requires a non-null
     *                                  {@code ON}/{@code USING} predicate
     * @deprecated always throws; use {@link #fullJoin(String, Condition)} or {@link #crossJoin(String)} instead
     */
    @Deprecated
    public static FullJoin fullJoin(final String joinEntity) {
        return new FullJoin(joinEntity);
    }

    /**
     * Creates a FULL JOIN clause with the specified entity and join condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * FullJoin join = Filters.fullJoin("employees",
     *     Filters.on("departments.id", "employees.dept_id"));
     * // Results in SQL like: FULL JOIN employees ON departments.id = employees.dept_id
     * }</pre>
     *
     * @param joinEntity the entity/table name to full join
     * @param joinCondition the join condition (must not be {@code null}); a plain predicate is rendered with an {@code ON}
     *                      prefix, an {@link On}/{@link Using} supplies its own keyword — use {@link #crossJoin(String)} /
     *                      {@link #naturalJoin(String)} for a join without an explicit condition
     * @return a {@link FullJoin} clause
     * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment; if {@code joinCondition} is {@code null};
     *                                  or if {@code joinCondition} is or contains a
     *                                  {@link com.landawn.abacus.query.condition.Criteria Criteria}, a null operator, a SQL clause,
     *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested ON/USING
     *                                  connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone
     *                                  {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
     */
    public static FullJoin fullJoin(final String joinEntity, final Condition joinCondition) {
        return new FullJoin(joinEntity, joinCondition);
    }

    /**
     * Creates a FULL JOIN clause with multiple entities and a join condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * FullJoin join = Filters.fullJoin(Arrays.asList("employees", "contractors"),
     *     Filters.on("employees.project_id", "contractors.project_id"));
     * // Results in SQL like: FULL JOIN (employees CROSS JOIN contractors) ON employees.project_id = contractors.project_id
     * }</pre>
     *
     * @param joinEntities collection of entity/table names to full join
     * @param joinCondition the join condition (must not be {@code null}); a plain predicate is rendered with an {@code ON}
     *                      prefix, an {@link On}/{@link Using} supplies its own keyword — use {@link #crossJoin(String)} /
     *                      {@link #naturalJoin(String)} for a join without an explicit condition
     * @return a {@link FullJoin} clause
     * @throws IllegalArgumentException if {@code joinEntities} is {@code null}, empty, or contains a {@code null}/empty/blank element or an element containing an unterminated block comment;
     *                                  if {@code joinCondition} is {@code null}; or if {@code joinCondition} is or contains a
     *                                  {@link com.landawn.abacus.query.condition.Criteria Criteria}, a null operator, a SQL clause,
     *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested ON/USING
     *                                  connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone
     *                                  {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
     */
    public static FullJoin fullJoin(final Collection<String> joinEntities, final Condition joinCondition) {
        return new FullJoin(joinEntities, joinCondition);
    }

    /**
     * Creates an {@link InnerJoin} clause for the specified entity/table without a join condition.
     *
     * <p><b>This factory always throws {@link IllegalArgumentException}:</b> a qualified {@code INNER JOIN} requires an
     * {@code ON}/{@code USING} predicate, so an {@link InnerJoin} cannot be built from an entity name alone. Use
     * {@link #innerJoin(String, Condition)} with {@link #on(String, String)} / {@link #using(String...)} to supply the
     * predicate, or {@link #crossJoin(String)} for an unconditional join.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Filters.innerJoin("products") always throws; supply the predicate instead:
     * InnerJoin join = Filters.innerJoin("products", Filters.on("order_items.product_id", "products.id"));
     * // Results in SQL like: INNER JOIN products ON order_items.product_id = products.id
     * }</pre>
     *
     * @param joinEntity the entity/table name to join
     * @return never returns normally
     * @throws IllegalArgumentException always: if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment that is reported
     *                                  first; otherwise because a qualified {@code INNER JOIN} requires a non-null
     *                                  {@code ON}/{@code USING} predicate
     * @deprecated always throws; use {@link #innerJoin(String, Condition)} or {@link #crossJoin(String)} instead
     */
    @Deprecated
    public static InnerJoin innerJoin(final String joinEntity) {
        return new InnerJoin(joinEntity);
    }

    /**
     * Creates an INNER JOIN clause with the specified entity and join condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * InnerJoin join = Filters.innerJoin("products",
     *     Filters.on("order_items.product_id", "products.id"));
     * // Results in SQL like: INNER JOIN products ON order_items.product_id = products.id
     * }</pre>
     *
     * @param joinEntity the entity/table name to inner join
     * @param joinCondition the join condition (must not be {@code null}); a plain predicate is rendered with an {@code ON}
     *                      prefix, an {@link On}/{@link Using} supplies its own keyword — use {@link #crossJoin(String)} /
     *                      {@link #naturalJoin(String)} for a join without an explicit condition
     * @return an {@link InnerJoin} clause
     * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment; if {@code joinCondition} is {@code null};
     *                                  or if {@code joinCondition} is or contains a
     *                                  {@link com.landawn.abacus.query.condition.Criteria Criteria}, a null operator, a SQL clause,
     *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested ON/USING
     *                                  connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone
     *                                  {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
     */
    public static InnerJoin innerJoin(final String joinEntity, final Condition joinCondition) {
        return new InnerJoin(joinEntity, joinCondition);
    }

    /**
     * Creates an INNER JOIN clause with multiple entities and a join condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * InnerJoin join = Filters.innerJoin(Arrays.asList("orders", "order_details"),
     *     Filters.on("orders.id", "order_details.order_id"));
     * // Results in SQL like: INNER JOIN (orders CROSS JOIN order_details) ON orders.id = order_details.order_id
     * }</pre>
     *
     * @param joinEntities collection of entity/table names to inner join
     * @param joinCondition the join condition (must not be {@code null}); a plain predicate is rendered with an {@code ON}
     *                      prefix, an {@link On}/{@link Using} supplies its own keyword — use {@link #crossJoin(String)} /
     *                      {@link #naturalJoin(String)} for a join without an explicit condition
     * @return an {@link InnerJoin} clause
     * @throws IllegalArgumentException if {@code joinEntities} is {@code null}, empty, or contains a {@code null}/empty/blank element or an element containing an unterminated block comment;
     *                                  if {@code joinCondition} is {@code null}; or if {@code joinCondition} is or contains a
     *                                  {@link com.landawn.abacus.query.condition.Criteria Criteria}, a null operator, a SQL clause,
     *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested ON/USING
     *                                  connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone
     *                                  {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
     */
    public static InnerJoin innerJoin(final Collection<String> joinEntities, final Condition joinCondition) {
        return new InnerJoin(joinEntities, joinCondition);
    }

    /**
     * Creates a NATURAL JOIN clause for the specified entity/table.
     * Automatically joins tables based on columns with the same name.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NaturalJoin join = Filters.naturalJoin("departments");
     * // Results in SQL like: NATURAL JOIN departments
     * }</pre>
     *
     * @param joinEntity the entity/table name to natural join
     * @return a {@link NaturalJoin} clause
     * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment
     */
    public static NaturalJoin naturalJoin(final String joinEntity) {
        return new NaturalJoin(joinEntity);
    }

    /**
     * Creates a conditionless NATURAL JOIN for multiple entities.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NaturalJoin join = Filters.naturalJoin(Arrays.asList("employees", "departments"));
     * // Results in SQL like: NATURAL JOIN (employees CROSS JOIN departments)
     * }</pre>
     *
     * @param joinEntities the entity/table names to natural join
     * @return a {@link NaturalJoin} clause
     * @throws IllegalArgumentException if {@code joinEntities} is {@code null}, empty, or contains a null, empty, or blank name or a name containing an unterminated block comment
     */
    public static NaturalJoin naturalJoin(final Collection<String> joinEntities) {
        return new NaturalJoin(joinEntities);
    }

    /**
     * Creates an IN condition with an array of boolean values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In condition = Filters.in("active", new boolean[] {true, false});
     * // SQL fragment: active IN (true, false)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of boolean values
     * @return an {@link In} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static In in(final String propName, final boolean[] values) {
        return in(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates an IN condition with an array of char values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In condition = Filters.in("grade", new char[] {'A', 'B', 'C'});
     * // SQL fragment: grade IN ('A', 'B', 'C')
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of char values
     * @return an {@link In} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static In in(final String propName, final char[] values) {
        return in(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates an IN condition with an array of byte values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In condition = Filters.in("flag", new byte[] {0, 1, 2});
     * // SQL fragment: flag IN (0, 1, 2)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of byte values
     * @return an {@link In} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static In in(final String propName, final byte[] values) {
        return in(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates an IN condition with an array of short values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In condition = Filters.in("level", new short[] {1, 2, 3});
     * // SQL fragment: level IN (1, 2, 3)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of short values
     * @return an {@link In} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static In in(final String propName, final short[] values) {
        return in(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates an IN condition with an array of integer values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In condition = Filters.in("user_id", new int[] {1, 2, 3, 4});
     * // SQL fragment: user_id IN (1, 2, 3, 4)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of integer values
     * @return an {@link In} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static In in(final String propName, final int[] values) {
        return in(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates an IN condition with an array of long values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In condition = Filters.in("order_id", new long[] {1001L, 1002L, 1003L});
     * // SQL fragment: order_id IN (1001, 1002, 1003)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of long values
     * @return an {@link In} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static In in(final String propName, final long[] values) {
        return in(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates an IN condition with an array of float values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In condition = Filters.in("ratio", new float[] {0.25f, 0.5f, 0.75f});
     * // SQL fragment: ratio IN (0.25, 0.5, 0.75)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of float values
     * @return an {@link In} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static In in(final String propName, final float[] values) {
        return in(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates an IN condition with an array of double values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In condition = Filters.in("price", new double[] {9.99, 19.99, 29.99});
     * // SQL fragment: price IN (9.99, 19.99, 29.99)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of double values
     * @return an {@link In} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static In in(final String propName, final double[] values) {
        return in(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates an IN condition with an array of object values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In condition = Filters.in("status", new String[] {"active", "pending", "approved"});
     * // SQL fragment: status IN ('active', 'pending', 'approved')
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of non-{@code null} values; a single {@link Collection} or array argument (other than
     *            {@code byte[]}, which stays one binary value) is treated as the value list itself, so
     *            {@code in(p, (Object) List.of(1, 2))} renders {@code p IN (1, 2)}; to compare against a single collection-valued
     *            value, wrap it: {@code in(p, List.of(list))}. An {@code Object[]} holding exactly one array or collection is
     *            unpacked the same way. A lone {@link SubQuery} is not unpacked: it stays one scalar-subquery value
     *            ({@code p IN ((subquery))}); use {@link #in(String, SubQuery)} for subquery membership
     * @return an {@link In} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code values} is
     *                                  {@code null}, empty, or contains {@code null}, or if any element is a {@link Condition} other than a
     *                                  {@link SqlExpression} containing a SQL token or a scalar {@link SubQuery} (predicates, clauses, JOIN/ON/USING connectors and
     *                                  {@link All}/{@link Any}/{@link Some} operands are all rejected); or if an element of {@code values}
     *                                  is a cyclic object array
     */
    public static In in(final String propName, final Object... values) {
        return in(propName, values == null ? (Collection<?>) null : toInValues(values));
    }

    /**
     * Converts the varargs of {@link #in(String, Object...)} / {@link #notIn(String, Object...)} to the IN value list.
     * A lone {@link Collection} or array argument is the value list itself, not one IN value: a value statically typed
     * {@code Object} (e.g. read from a {@code Map<String, Object>} of filters) selects the varargs overload even when it
     * holds a collection, which would otherwise render {@code id IN (?)} bound to the whole collection.
     * Unlike {@link #binary(String, Operator, Object)} with {@code IN}, which unpacks any array, a lone {@code byte[]} stays a
     * single (binary) value here: {@code in(String, byte[])} is the overload for byte membership.
     *
     * @param values the non-{@code null} varargs array
     * @return the lone collection itself, a list of the elements of a lone non-{@code byte[]} array, or a fixed-size
     *         list view of {@code values}
     */
    private static Collection<?> toInValues(final Object[] values) {
        if (values.length == 1) {
            final Object single = values[0];

            if (single instanceof final Collection<?> c) {
                return c;
            }

            if (single instanceof final Object[] arr) {
                return Arrays.asList(arr);
            }

            if (single instanceof final boolean[] arr) {
                return primitiveArrayAsList(arr);
            }

            if (single instanceof final char[] arr) {
                return primitiveArrayAsList(arr);
            }

            if (single instanceof final short[] arr) {
                return primitiveArrayAsList(arr);
            }

            if (single instanceof final int[] arr) {
                return primitiveArrayAsList(arr);
            }

            if (single instanceof final long[] arr) {
                return primitiveArrayAsList(arr);
            }

            if (single instanceof final float[] arr) {
                return primitiveArrayAsList(arr);
            }

            if (single instanceof final double[] arr) {
                return primitiveArrayAsList(arr);
            }
        }

        return Arrays.asList(values);
    }

    private static Collection<?> primitiveArrayAsList(final boolean[] values) {
        if (values == null) {
            return null;
        }

        return values.length == 0 ? Collections.emptyList() : new AbstractList<Boolean>() {
            @Override
            public Boolean get(final int index) {
                return values[index];
            }

            @Override
            public int size() {
                return values.length;
            }
        };
    }

    private static Collection<?> primitiveArrayAsList(final char[] values) {
        if (values == null) {
            return null;
        }

        return values.length == 0 ? Collections.emptyList() : new AbstractList<Character>() {
            @Override
            public Character get(final int index) {
                return values[index];
            }

            @Override
            public int size() {
                return values.length;
            }
        };
    }

    private static Collection<?> primitiveArrayAsList(final byte[] values) {
        if (values == null) {
            return null;
        }

        return values.length == 0 ? Collections.emptyList() : new AbstractList<Byte>() {
            @Override
            public Byte get(final int index) {
                return values[index];
            }

            @Override
            public int size() {
                return values.length;
            }
        };
    }

    private static Collection<?> primitiveArrayAsList(final short[] values) {
        if (values == null) {
            return null;
        }

        return values.length == 0 ? Collections.emptyList() : new AbstractList<Short>() {
            @Override
            public Short get(final int index) {
                return values[index];
            }

            @Override
            public int size() {
                return values.length;
            }
        };
    }

    private static Collection<?> primitiveArrayAsList(final int[] values) {
        if (values == null) {
            return null;
        }

        return values.length == 0 ? Collections.emptyList() : new AbstractList<Integer>() {
            @Override
            public Integer get(final int index) {
                return values[index];
            }

            @Override
            public int size() {
                return values.length;
            }
        };
    }

    private static Collection<?> primitiveArrayAsList(final long[] values) {
        if (values == null) {
            return null;
        }

        return values.length == 0 ? Collections.emptyList() : new AbstractList<Long>() {
            @Override
            public Long get(final int index) {
                return values[index];
            }

            @Override
            public int size() {
                return values.length;
            }
        };
    }

    private static Collection<?> primitiveArrayAsList(final float[] values) {
        if (values == null) {
            return null;
        }

        return values.length == 0 ? Collections.emptyList() : new AbstractList<Float>() {
            @Override
            public Float get(final int index) {
                return values[index];
            }

            @Override
            public int size() {
                return values.length;
            }
        };
    }

    private static Collection<?> primitiveArrayAsList(final double[] values) {
        if (values == null) {
            return null;
        }

        return values.length == 0 ? Collections.emptyList() : new AbstractList<Double>() {
            @Override
            public Double get(final int index) {
                return values[index];
            }

            @Override
            public int size() {
                return values.length;
            }
        };
    }

    /**
     * Creates an IN condition with a collection of values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> categories = Arrays.asList("electronics", "books", "toys");
     * In condition = Filters.in("category", categories);
     * // SQL fragment: category IN ('electronics', 'books', 'toys')
     * }</pre>
     *
     * @param propName the property/column name
     * @param values collection of non-{@code null} values
     * @return an {@link In} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code values} is
     *                                  {@code null}, empty, or contains {@code null}, or if any element is a {@link Condition} other than a
     *                                  {@link SqlExpression} containing a SQL token or a scalar {@link SubQuery} (predicates, clauses, JOIN/ON/USING connectors and
     *                                  {@link All}/{@link Any}/{@link Some} operands are all rejected); or if an element of {@code values}
     *                                  is a cyclic object array
     */
    public static In in(final String propName, final Collection<?> values) {
        return new In(propName, values);
    }

    /**
     * Creates a row value constructor IN condition.
     * The tuple of property values must match one of the supplied value rows.
     *
     * <p>Each element of {@code valueRows} is one row and may be supplied as a {@link Collection} or other
     * {@link Iterable}, an object array, a {@link Map} (looked up by property name) or a bean (read by
     * property name). Every requested map key or bean property must exist, and every resolved tuple
     * element must be non-{@code null}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In condition = Filters.in(Arrays.asList("first_name", "last_name"),
     *         Arrays.asList(Arrays.asList("John", "Doe"), Arrays.asList("Jane", "Roe")));
     * // SQL fragment: (first_name, last_name) IN (('John', 'Doe'), ('Jane', 'Roe'))
     * }</pre>
     *
     * <p><b>Portability note:</b> the row value-list form is supported by MySQL, PostgreSQL,
     * Oracle and DB2, but <i>not</i> by SQL Server (rewrite the composite comparison with
     * {@code EXISTS} or a join there).</p>
     *
     * @param propNames the property/column names (must not be {@code null} or empty and must not contain {@code null}/blank names)
     * @param valueRows collection of value rows; each row must resolve to exactly {@code propNames.size()} non-{@code null} values.
     *               A row may be a {@link Collection}, {@link Iterable}, object array, {@link Map} or bean
     * @return an {@link In} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propNames} is {@code null}/empty or contains any {@code null}/blank name,
     *                                  if {@code valueRows} is {@code null} or empty, if any row is {@code null} or of an
     *                                  unsupported type, if a positional row's width does not match {@code propNames.size()},
     *                                  if a map key or bean property is missing/unreadable, or if a row element is {@code null},
     *                                  or if any row element is a {@link Condition} other than a {@link SqlExpression} containing a SQL token
     *                                  or a scalar {@link SubQuery} (predicates, clauses, JOIN/ON/USING connectors and
     *                                  {@link All}/{@link Any}/{@link Some} operands are all rejected); or if a row element
     *                                  is a cyclic object array
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading a selected bean property or invoking its getter fails
     */
    public static In in(final Collection<String> propNames, final Collection<?> valueRows) {
        return new In(propNames, valueRows);
    }

    /**
     * Creates an IN condition with a subquery.
     * The property value must be in the result set of the subquery.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT id FROM active_users");
     * InSubQuery condition = Filters.in("user_id", subQuery);
     * // SQL fragment: user_id IN (SELECT id FROM active_users)
     * }</pre>
     *
     * @param propName the property/column name
     * @param subQuery the subquery to check against
     * @return an {@link InSubQuery} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, if {@code subQuery} is {@code null},
     *                                  or if {@code subQuery} is a structured subquery whose known, non-wildcard projection
     *                                  selects a number of columns other than 1
     */
    public static InSubQuery in(final String propName, final SubQuery subQuery) {
        return new InSubQuery(propName, subQuery);
    }

    /**
     * Creates an IN condition with multiple properties and a subquery.
     * Used for composite key comparisons.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT user_id, order_id FROM recent_orders");
     * InSubQuery condition = Filters.in(Arrays.asList("user_id", "order_id"), subQuery);
     * // SQL fragment: (user_id, order_id) IN (SELECT user_id, order_id FROM recent_orders)
     * }</pre>
     *
     * @param propNames collection of property/column names
     * @param subQuery the subquery to check against
     * @return an {@link InSubQuery} condition
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty or contains a {@code null}, empty, or blank name,
     *                                  if {@code subQuery} is {@code null}, or if {@code subQuery} is a structured subquery
     *                                  whose known, non-wildcard projection selects a number of columns that does not match {@code propNames.size()}
     */
    public static InSubQuery in(final Collection<String> propNames, final SubQuery subQuery) {
        return new InSubQuery(propNames, subQuery);
    }

    /**
     * Creates a NOT IN condition with an array of boolean values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotIn condition = Filters.notIn("active", new boolean[] {false});
     * // SQL fragment: active NOT IN (false)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of boolean values to exclude
     * @return a {@link NotIn} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static NotIn notIn(final String propName, final boolean[] values) {
        return notIn(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates a NOT IN condition with an array of char values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotIn condition = Filters.notIn("grade", new char[] {'D', 'F'});
     * // SQL fragment: grade NOT IN ('D', 'F')
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of char values to exclude
     * @return a {@link NotIn} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static NotIn notIn(final String propName, final char[] values) {
        return notIn(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates a NOT IN condition with an array of byte values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotIn condition = Filters.notIn("flag", new byte[] {0, 1});
     * // SQL fragment: flag NOT IN (0, 1)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of byte values to exclude
     * @return a {@link NotIn} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static NotIn notIn(final String propName, final byte[] values) {
        return notIn(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates a NOT IN condition with an array of short values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotIn condition = Filters.notIn("level", new short[] {0, 9});
     * // SQL fragment: level NOT IN (0, 9)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of short values to exclude
     * @return a {@link NotIn} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static NotIn notIn(final String propName, final short[] values) {
        return notIn(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates a NOT IN condition with an array of integer values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotIn condition = Filters.notIn("status_code", new int[] {404, 500, 503});
     * // SQL fragment: status_code NOT IN (404, 500, 503)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of integer values to exclude
     * @return a {@link NotIn} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static NotIn notIn(final String propName, final int[] values) {
        return notIn(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates a NOT IN condition with an array of long values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotIn condition = Filters.notIn("excluded_ids", new long[] {110L, 120L, 130L});
     * // SQL fragment: excluded_ids NOT IN (110, 120, 130)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of long values to exclude
     * @return a {@link NotIn} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static NotIn notIn(final String propName, final long[] values) {
        return notIn(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates a NOT IN condition with an array of float values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotIn condition = Filters.notIn("ratio", new float[] {0.0f, 1.0f});
     * // SQL fragment: ratio NOT IN (0.0, 1.0)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of float values to exclude
     * @return a {@link NotIn} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static NotIn notIn(final String propName, final float[] values) {
        return notIn(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates a NOT IN condition with an array of double values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotIn condition = Filters.notIn("discount", new double[] {0.0, 100.0});
     * // SQL fragment: discount NOT IN (0.0, 100.0)
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of double values to exclude
     * @return a {@link NotIn} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, or if {@code values} is {@code null} or empty
     */
    public static NotIn notIn(final String propName, final double[] values) {
        return notIn(propName, primitiveArrayAsList(values));
    }

    /**
     * Creates a NOT IN condition with an array of object values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotIn condition = Filters.notIn("role", new String[] {"guest", "banned"});
     * // SQL fragment: role NOT IN ('guest', 'banned')
     * }</pre>
     *
     * @param propName the property/column name
     * @param values array of non-{@code null} values to exclude; a single {@link Collection} or array argument (other than
     *            {@code byte[]}, which stays one binary value) is treated as the value list itself, so
     *            {@code notIn(p, (Object) List.of(1, 2))} renders {@code p NOT IN (1, 2)}; to compare against a single collection-valued
     *            value, wrap it: {@code notIn(p, List.of(list))}. An {@code Object[]} holding exactly one array or collection is
     *            unpacked the same way. A lone {@link SubQuery} is not unpacked: it stays one scalar-subquery value
     *            ({@code p NOT IN ((subquery))}); use {@link #notIn(String, SubQuery)} for subquery membership
     * @return a {@link NotIn} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code values} is
     *                                  {@code null}, empty, or contains {@code null}, or if any element is a {@link Condition} other than a
     *                                  {@link SqlExpression} containing a SQL token or a scalar {@link SubQuery} (predicates, clauses, JOIN/ON/USING connectors and
     *                                  {@link All}/{@link Any}/{@link Some} operands are all rejected); or if an element of {@code values}
     *                                  is a cyclic object array
     */
    public static NotIn notIn(final String propName, final Object... values) {
        return notIn(propName, values == null ? (Collection<?>) null : toInValues(values));
    }

    /**
     * Creates a NOT IN condition with a collection of values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * List<String> excludedCountries = Arrays.asList("XX", "YY");
     * NotIn condition = Filters.notIn("country_code", excludedCountries);
     * // SQL fragment: country_code NOT IN ('XX', 'YY')
     * }</pre>
     *
     * @param propName the property/column name
     * @param values collection of non-{@code null} values to exclude
     * @return a {@link NotIn} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propName} is {@code null}, empty, or blank, if {@code values} is
     *                                  {@code null}, empty, or contains {@code null}, or if any element is a {@link Condition} other than a
     *                                  {@link SqlExpression} containing a SQL token or a scalar {@link SubQuery} (predicates, clauses, JOIN/ON/USING connectors and
     *                                  {@link All}/{@link Any}/{@link Some} operands are all rejected); or if an element of {@code values}
     *                                  is a cyclic object array
     */
    public static NotIn notIn(final String propName, final Collection<?> values) {
        return new NotIn(propName, values);
    }

    /**
     * Creates a row value constructor NOT IN condition.
     * The tuple of property values must not match any of the supplied value rows.
     *
     * <p>Each element of {@code valueRows} is one row and may be supplied as a {@link Collection} or other
     * {@link Iterable}, an object array, a {@link Map} (looked up by property name) or a bean (read by
     * property name). Every requested map key or bean property must exist, and every resolved tuple
     * element must be non-{@code null}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * NotIn condition = Filters.notIn(Arrays.asList("first_name", "last_name"),
     *         Arrays.asList(Arrays.asList("John", "Doe"), Arrays.asList("Jane", "Roe")));
     * // SQL fragment: (first_name, last_name) NOT IN (('John', 'Doe'), ('Jane', 'Roe'))
     * }</pre>
     *
     * <p><b>Portability note:</b> the row value-list form is supported by MySQL, PostgreSQL,
     * Oracle and DB2, but <i>not</i> by SQL Server (rewrite the composite comparison with
     * {@code NOT EXISTS} or a join there).</p>
     *
     * @param propNames the property/column names (must not be {@code null} or empty and must not contain {@code null}/blank names)
     * @param valueRows collection of value rows to exclude; each row must resolve to exactly {@code propNames.size()}
     *               non-{@code null} values. A row may be a {@link Collection}, {@link Iterable}, object array, {@link Map} or bean
     * @return a {@link NotIn} condition
     * @throws IllegalArgumentException if a scalar subquery operand has a known, non-wildcard projection
     *                                  with more than one column; if {@code propNames} is {@code null}/empty or contains any {@code null}/blank name,
     *                                  if {@code valueRows} is {@code null} or empty, if any row is {@code null} or of an
     *                                  unsupported type, if a positional row's width does not match {@code propNames.size()},
     *                                  if a map key or bean property is missing/unreadable, or if a row element is {@code null},
     *                                  or if any row element is a {@link Condition} other than a {@link SqlExpression} containing a SQL token
     *                                  or a scalar {@link SubQuery} (predicates, clauses, JOIN/ON/USING connectors and
     *                                  {@link All}/{@link Any}/{@link Some} operands are all rejected); or if a row element
     *                                  is a cyclic object array
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading a selected bean property or invoking its getter fails
     */
    public static NotIn notIn(final Collection<String> propNames, final Collection<?> valueRows) {
        return new NotIn(propNames, valueRows);
    }

    /**
     * Creates a NOT IN condition with a subquery.
     * The property value must not be in the result set of the subquery.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT id FROM blacklisted_users");
     * NotInSubQuery condition = Filters.notIn("user_id", subQuery);
     * // SQL fragment: user_id NOT IN (SELECT id FROM blacklisted_users)
     * }</pre>
     *
     * @param propName the property/column name
     * @param subQuery the subquery to check against
     * @return a {@link NotInSubQuery} condition
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, or blank, if {@code subQuery} is {@code null},
     *                                  or if {@code subQuery} is a structured subquery whose known, non-wildcard projection
     *                                  selects a number of columns other than 1
     */
    public static NotInSubQuery notIn(final String propName, final SubQuery subQuery) {
        return new NotInSubQuery(propName, subQuery);
    }

    /**
     * Creates a NOT IN condition with multiple properties and a subquery.
     * Used for composite key exclusions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT user_id, product_id FROM returns");
     * NotInSubQuery condition = Filters.notIn(Arrays.asList("user_id", "product_id"), subQuery);
     * // SQL fragment: (user_id, product_id) NOT IN (SELECT user_id, product_id FROM returns)
     * }</pre>
     *
     * @param propNames collection of property/column names
     * @param subQuery the subquery to check against
     * @return a {@link NotInSubQuery} condition
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty or contains a {@code null}, empty, or blank name,
     *                                  if {@code subQuery} is {@code null}, or if {@code subQuery} is a structured subquery
     *                                  whose known, non-wildcard projection selects a number of columns that does not match {@code propNames.size()}
     */
    public static NotInSubQuery notIn(final Collection<String> propNames, final SubQuery subQuery) {
        return new NotInSubQuery(propNames, subQuery);
    }

    /**
     * Creates an ALL condition for comparison with all values from a subquery.
     * The condition is true if the comparison is true for all values returned by the subquery.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT salary FROM employees WHERE dept = 'IT'");
     * All condition = Filters.all(subQuery);
     * // This factory only wraps the subquery as: ALL (SELECT salary FROM employees WHERE dept = 'IT').
     * // When used as the RHS of a comparison such as gt, the full fragment renders:
     * // salary > ALL (SELECT salary FROM employees WHERE dept = 'IT')
     * }</pre>
     *
     * @param subQuery the subquery
     * @return an {@link All} condition
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}, or if it has a known,
     *                                  non-wildcard structured projection selecting other than one column
     */
    public static All all(final SubQuery subQuery) {
        return new All(subQuery);
    }

    /**
     * Creates an ANY condition for comparison with any value from a subquery.
     * The condition is true if the comparison is true for at least one value returned by the subquery.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT price FROM products WHERE category = 'electronics'");
     * Any condition = Filters.any(subQuery);
     * // This factory only wraps the subquery as: ANY (SELECT price FROM products WHERE category = 'electronics').
     * // When used as the RHS of a comparison such as lt, the full fragment renders:
     * // price < ANY (SELECT price FROM products WHERE category = 'electronics')
     * }</pre>
     *
     * @param subQuery the subquery
     * @return an {@link Any} condition
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}, or if it has a known,
     *                                  non-wildcard structured projection selecting other than one column
     */
    public static Any any(final SubQuery subQuery) {
        return new Any(subQuery);
    }

    /**
     * Creates a SOME condition for comparison with some values from a subquery.
     * SOME is functionally equivalent to ANY.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT score FROM exams WHERE student_id = 123");
     * Some condition = Filters.some(subQuery);
     * // This factory only wraps the subquery as: SOME (SELECT score FROM exams WHERE student_id = 123).
     * // When used as the RHS of a comparison such as le, the full fragment renders:
     * // passing_score <= SOME (SELECT score FROM exams WHERE student_id = 123)
     * }</pre>
     *
     * @param subQuery the subquery
     * @return a {@link Some} condition
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}, or if it has a known,
     *                                  non-wildcard structured projection selecting other than one column
     */
    public static Some some(final SubQuery subQuery) {
        return new Some(subQuery);
    }

    /**
     * Creates an EXISTS condition to check if a subquery returns any rows.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT 1 FROM orders WHERE orders.user_id = users.id");
     * Exists condition = Filters.exists(subQuery);
     * // SQL fragment: EXISTS (SELECT 1 FROM orders WHERE orders.user_id = users.id)
     * }</pre>
     *
     * @param subQuery the subquery to check
     * @return an {@link Exists} condition
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}
     */
    public static Exists exists(final SubQuery subQuery) {
        return new Exists(subQuery);
    }

    /**
     * Creates a NOT EXISTS condition to check if a subquery returns no rows.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT 1 FROM archived_users WHERE archived_users.id = users.id");
     * NotExists condition = Filters.notExists(subQuery);
     * // SQL fragment: NOT EXISTS (SELECT 1 FROM archived_users WHERE archived_users.id = users.id)
     * }</pre>
     *
     * @param subQuery the subquery to check
     * @return a {@link NotExists} condition
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}
     */
    public static NotExists notExists(final SubQuery subQuery) {
        return new NotExists(subQuery);
    }

    /**
     * Creates a UNION clause to combine results from a subquery.
     * UNION removes duplicate rows from the combined result set.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT id FROM archived_users");
     * Union union = Filters.union(subQuery);
     * // Results in SQL like: UNION SELECT id FROM archived_users
     * }</pre>
     *
     * @param subQuery the subquery to union with
     * @return a {@link Union} clause
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}
     */
    public static Union union(final SubQuery subQuery) {
        return new Union(subQuery);
    }

    /**
     * Creates a UNION ALL clause to combine results from a subquery.
     * UNION ALL keeps all rows including duplicates.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT name FROM inactive_products");
     * UnionAll unionAll = Filters.unionAll(subQuery);
     * // Results in SQL like: UNION ALL SELECT name FROM inactive_products
     * }</pre>
     *
     * @param subQuery the subquery to union with
     * @return a {@link UnionAll} clause
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}
     */
    public static UnionAll unionAll(final SubQuery subQuery) {
        return new UnionAll(subQuery);
    }

    /**
     * Creates an EXCEPT clause to subtract results from a subquery.
     * Returns rows from the first query that are not in the second query.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT id FROM blacklisted_customers");
     * Except except = Filters.except(subQuery);
     * // Results in SQL like: EXCEPT SELECT id FROM blacklisted_customers
     * }</pre>
     *
     * @param subQuery the subquery to subtract
     * @return an {@link Except} clause
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}
     */
    public static Except except(final SubQuery subQuery) {
        return new Except(subQuery);
    }

    /**
     * Creates an INTERSECT clause to find common results with a subquery.
     * Returns only rows that appear in both queries.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT product_id FROM discounted_items");
     * Intersect intersect = Filters.intersect(subQuery);
     * // Results in SQL like: INTERSECT SELECT product_id FROM discounted_items
     * }</pre>
     *
     * @param subQuery the subquery to intersect with
     * @return an {@link Intersect} clause
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}
     */
    public static Intersect intersect(final SubQuery subQuery) {
        return new Intersect(subQuery);
    }

    /**
     * Creates a MINUS clause to subtract results from a subquery.
     * MINUS is similar to EXCEPT but is used in some databases like Oracle.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("SELECT id FROM deleted_records");
     * Minus minus = Filters.minus(subQuery);
     * // Results in SQL like: MINUS SELECT id FROM deleted_records
     * }</pre>
     *
     * @param subQuery the subquery to subtract
     * @return a {@link Minus} clause
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}
     */
    public static Minus minus(final SubQuery subQuery) {
        return new Minus(subQuery);
    }

    /**
     * Creates a SubQuery from an entity class with selected properties and condition.
     * If {@code condition} is not already a {@link com.landawn.abacus.query.condition.Criteria Criteria}
     * or a clause (such as {@link Where}), it is automatically wrapped in a {@code WHERE} clause at
     * construction time; {@code condition()} on the returned subquery returns the wrapping {@link Where}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery(User.class,
     *     Arrays.asList("id", "name"),
     *     Filters.equal("active", true));
     * // Generates: SELECT id, name FROM User WHERE active = true
     * }</pre>
     *
     * @param entityClass the entity class representing the table (must not be {@code null})
     * @param propNames collection of property names to select (must not be {@code null} or empty, and must not contain
     *                  {@code null}, empty, or blank elements)
     * @param condition the WHERE condition for the subquery; may be {@code null} for no WHERE clause.
     *                  A blank {@link SqlExpression} or an empty {@link com.landawn.abacus.query.condition.Criteria Criteria}
     *                  is likewise treated as no filter; an empty {@link Junction} is preserved as its Boolean identity
     *                  (for example {@code WHERE 1 = 1})
     * @return a {@link SubQuery}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, if {@code propNames} is
     *         {@code null} or empty, contains a {@code null}, empty, or blank element, if {@code condition}
     *         uses an {@code ON}/{@code USING} operator, if {@code condition} is a
     *         {@link com.landawn.abacus.query.condition.Criteria Criteria} carrying a SELECT modifier
     *         (e.g. {@code DISTINCT}), or if {@code condition} is an {@code ANY}/{@code ALL}/{@code SOME}
     *         quantified-subquery operand or a standalone {@link SubQuery}
     *         (neither of which can be nested inside the generated {@code WHERE} clause), or if a nonblank
     *         {@code condition} expression contains only SQL comments
     */
    public static SubQuery subQuery(final Class<?> entityClass, final Collection<String> propNames, final Condition condition) {
        return new SubQuery(entityClass, propNames, condition);
    }

    /**
     * Creates a structured single-property subquery for an entity class.
     *
     * <p>An ordinary predicate is wrapped in a {@link Where} clause. A clause or non-empty
     * {@link com.landawn.abacus.query.condition.Criteria Criteria} is retained as supplied, and
     * {@code null} means no trailing condition.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery(User.class, "id", Filters.equal("active", true));
     * // Generates: SELECT id FROM User WHERE active = true
     * }</pre>
     *
     * @param entityClass the entity class (must not be {@code null})
     * @param propName the property to select (must not be {@code null}, empty, or blank)
     * @param condition the optional query condition; may be {@code null} (a blank {@link SqlExpression} or an empty
     *                  {@link com.landawn.abacus.query.condition.Criteria Criteria} is likewise treated as no filter)
     * @return a structured subquery
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, if {@code propName} is
     *         {@code null}, empty, or blank, if {@code condition} uses an {@code ON}/{@code USING} operator, if
     *         {@code condition} is a {@link com.landawn.abacus.query.condition.Criteria Criteria} carrying a SELECT
     *         modifier (e.g. {@code DISTINCT}), or if {@code condition} is an {@code ANY}/{@code ALL}/{@code SOME}
     *         quantified-subquery operand or a standalone {@link SubQuery}
     *         (neither of which can be nested inside the generated {@code WHERE} clause), or if a nonblank
     *         {@code condition} expression contains only SQL comments
     */
    public static SubQuery subQuery(final Class<?> entityClass, final String propName, final Condition condition) {
        return new SubQuery(entityClass, propName, condition);
    }

    /**
     * Creates a SubQuery from an entity class with selected properties and a raw SQL condition string.
     *
     * <p><b>Warning:</b> {@code expr} is SQL text rather than a bind value. When rendered by a configured
     * SqlBuilder, detected identifiers may still be converted according to its naming policy. Do not build
     * it from untrusted input — use {@link #subQuery(Class, Collection, Condition)} with parameterized conditions instead.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery(Product.class,
     *     Arrays.asList("id", "price"),
     *     "category = 'electronics' AND in_stock = true");
     * // Generates: SELECT id, price FROM Product WHERE category = 'electronics' AND in_stock = true
     * }</pre>
     *
     * @param entityClass the entity class representing the table (must not be {@code null})
     * @param propNames collection of property names to select (must not be {@code null} or empty, and must not contain
     *                  {@code null}, empty, or blank elements)
     * @param expr the WHERE condition as a raw SQL string (must not be {@code null}; may be empty or blank for no filter
     *             condition; text that itself begins with a clause keyword such as {@code WHERE ...} or {@code ORDER BY ...}
     *             is appended verbatim rather than wrapped in {@code WHERE})
     * @return a {@link SubQuery}
     * @throws IllegalArgumentException if {@code entityClass} is {@code null},
     *         if {@code propNames} is {@code null} or empty, contains a {@code null}, empty, or blank element,
     *         or if {@code expr} is {@code null}, or if {@code expr} begins with an {@code ON}/{@code USING} keyword
     *         (not a valid subquery filter), or if a nonblank {@code expr} contains only SQL comments
     * @see #subQuery(String, Collection, String)
     */
    public static SubQuery subQuery(final Class<?> entityClass, final Collection<String> propNames, final String expr) {
        // Validate the earlier arguments first: expr(null) would otherwise fail before them, naming its internal 'literal' parameter.
        final SubQuery subQuery = new SubQuery(entityClass, propNames, expr == null ? null : expr(expr));
        N.checkArgNotNull(expr, cs.expr);

        return subQuery;
    }

    /**
     * Creates a SubQuery from an entity name with selected properties and condition.
     * If {@code condition} is not already a {@link com.landawn.abacus.query.condition.Criteria Criteria}
     * or a clause (such as {@link Where}), it is automatically wrapped in a {@code WHERE} clause at
     * construction time; {@code condition()} on the returned subquery returns the wrapping {@link Where}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("users",
     *     Arrays.asList("id", "email"),
     *     Filters.like("email", "%@company.com"));
     * // Generates: SELECT id, email FROM users WHERE email LIKE '%@company.com'
     * }</pre>
     *
     * @param entityName the entity/table name (must not be {@code null}, empty, or blank)
     * @param propNames collection of property names to select (must not be {@code null} or empty, and must not contain
     *                  {@code null}, empty, or blank elements)
     * @param condition the WHERE condition for the subquery; may be {@code null} for no WHERE clause.
     *                  A blank {@link SqlExpression} or an empty {@link com.landawn.abacus.query.condition.Criteria Criteria}
     *                  is likewise treated as no filter; an empty {@link Junction} is preserved as its Boolean identity
     *                  (for example {@code WHERE 1 = 1})
     * @return a {@link SubQuery}
     * @throws IllegalArgumentException if {@code entityName} is {@code null}, empty, or blank, if
     *         {@code propNames} is {@code null} or empty, contains a {@code null}, empty, or blank element,
     *         if {@code condition} uses an {@code ON}/{@code USING} operator, if {@code condition} is a
     *         {@link com.landawn.abacus.query.condition.Criteria Criteria} carrying a SELECT modifier
     *         (e.g. {@code DISTINCT}), or if {@code condition} is an {@code ANY}/{@code ALL}/{@code SOME}
     *         quantified-subquery operand or a standalone {@link SubQuery}
     *         (neither of which can be nested inside the generated {@code WHERE} clause), or if a nonblank
     *         {@code condition} expression contains only SQL comments
     */
    public static SubQuery subQuery(final String entityName, final Collection<String> propNames, final Condition condition) {
        return new SubQuery(entityName, propNames, condition);
    }

    /**
     * Creates a structured single-property subquery for an entity name.
     *
     * <p>An ordinary predicate is wrapped in a {@link Where} clause. A clause or non-empty
     * {@link com.landawn.abacus.query.condition.Criteria Criteria} is retained as supplied, and
     * {@code null} means no trailing condition.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("users", "id", Filters.equal("active", true));
     * // Generates: SELECT id FROM users WHERE active = true
     * }</pre>
     *
     * @param entityName the entity/table name (must not be {@code null}, empty, or blank)
     * @param propName the property to select (must not be {@code null}, empty, or blank)
     * @param condition the optional query condition; may be {@code null} (a blank {@link SqlExpression} or an empty
     *                  {@link com.landawn.abacus.query.condition.Criteria Criteria} is likewise treated as no filter)
     * @return a structured subquery
     * @throws IllegalArgumentException if {@code entityName} or {@code propName} is {@code null}, empty,
     *         or blank, if {@code condition} uses an {@code ON}/{@code USING} operator, if {@code condition} is a
     *         {@link com.landawn.abacus.query.condition.Criteria Criteria} carrying a SELECT modifier
     *         (e.g. {@code DISTINCT}), or if {@code condition} is an {@code ANY}/{@code ALL}/{@code SOME}
     *         quantified-subquery operand or a standalone {@link SubQuery}
     *         (neither of which can be nested inside the generated {@code WHERE} clause), or if a nonblank
     *         {@code condition} expression contains only SQL comments
     */
    public static SubQuery subQuery(final String entityName, final String propName, final Condition condition) {
        return new SubQuery(entityName, propName, condition);
    }

    /**
     * Creates a SubQuery from an entity name with selected properties and a raw SQL condition string.
     *
     * <p><b>Warning:</b> {@code expr} is SQL text rather than a bind value. When rendered by a configured
     * SqlBuilder, detected identifiers may still be converted according to its naming policy. Do not build
     * it from untrusted input — use {@link #subQuery(String, Collection, Condition)} with parameterized conditions instead.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("products",
     *     Arrays.asList("id", "price"),
     *     "category = 'electronics' AND in_stock = true");
     * // Generates: SELECT id, price FROM products WHERE category = 'electronics' AND in_stock = true
     * }</pre>
     *
     * @param entityName the entity/table name (must not be {@code null}, empty, or blank)
     * @param propNames collection of property names to select (must not be {@code null} or empty, and must not contain
     *                  {@code null}, empty, or blank elements)
     * @param expr the WHERE condition as a raw SQL string (must not be {@code null}; may be empty or blank for no filter
     *             condition; text that itself begins with a clause keyword such as {@code WHERE ...} or {@code ORDER BY ...}
     *             is appended verbatim rather than wrapped in {@code WHERE})
     * @return a {@link SubQuery}
     * @throws IllegalArgumentException if {@code entityName} is {@code null}, empty, or blank,
     *         if {@code propNames} is {@code null} or empty, contains a {@code null}, empty, or blank element,
     *         or if {@code expr} is {@code null}, or if {@code expr} begins with an {@code ON}/{@code USING} keyword
     *         (not a valid subquery filter), or if a nonblank {@code expr} contains only SQL comments
     */
    public static SubQuery subQuery(final String entityName, final Collection<String> propNames, final String expr) {
        // Validate the earlier arguments first: expr(null) would otherwise fail before them, naming its internal 'literal' parameter.
        final SubQuery subQuery = new SubQuery(entityName, propNames, expr == null ? null : expr(expr));
        N.checkArgNotNull(expr, cs.expr);

        return subQuery;
    }

    /**
     * Creates a SubQuery from an entity name and raw SQL.
     * This method allows for complete control over the subquery SQL.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery("orders",
     *     "SELECT COUNT(*) FROM orders WHERE user_id = 42");
     * // Generates: SELECT COUNT(*) FROM orders WHERE user_id = 42   (entityName is not used to build the SQL,
     * //   but it is retained and participates in equals/hashCode)
     * }</pre>
     *
     * @param entityName the entity/table name (not used to build the subquery when the full SQL is
     *                   supplied; may be {@code null} or empty)
     * @param sql the complete SQL for the subquery (must not be {@code null}, empty, or blank)
     * @return a {@link SubQuery}
     * @throws IllegalArgumentException if {@code sql} is {@code null}, empty, or blank; contains malformed placeholder text
     *         such as an unclosed {@code #{...}} marker; contains a named ({@code :name}) or MyBatis {@code #{...}} placeholder;
     *         contains a positional {@code ?} placeholder (this overload carries no bindings); or contains an unterminated
     *         block comment
     * @see #subQuery(String)
     * @deprecated when the full SQL is supplied, {@code entityName} is not used to build the
     *             subquery; use {@link #subQuery(String)} instead.
     */
    @Deprecated
    public static SubQuery subQuery(final String entityName, final String sql) {
        return new SubQuery(entityName, sql);
    }

    /**
     * Creates a SubQuery from raw SQL.
     * This provides complete control over the subquery content.
     *
     * <p><b>Warning:</b> {@code sql} is included verbatim in the generated query. Do not build it
     * from untrusted input. This overload rejects parameter placeholders; use
     * {@link #subQuery(String, Collection)} for positional JDBC bindings.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery(
     *     "SELECT user_id FROM orders WHERE total > 1000 GROUP BY user_id"
     * );
     * // Generates: SELECT user_id FROM orders WHERE total > 1000 GROUP BY user_id
     * }</pre>
     *
     * @param sql the complete SQL for the subquery (must not be {@code null}, empty, or blank)
     * @return a {@link SubQuery}
     * @throws IllegalArgumentException if {@code sql} is {@code null}, empty, or blank; contains malformed placeholder text
     *         such as an unclosed {@code #{...}} marker; contains a named ({@code :name}) or MyBatis {@code #{...}} placeholder;
     *         contains a positional {@code ?} placeholder (this overload carries no bindings); or contains an unterminated
     *         block comment
     */
    public static SubQuery subQuery(final String sql) {
        return new SubQuery(sql);
    }

    /**
     * Creates a raw SubQuery with positional JDBC bindings. The complete SQL is retained verbatim;
     * {@code parameters} is defensively copied and must have exactly one value for each positional
     * {@code ?} placeholder in encounter order.
     *
     * <p>The supplied SQL accepts only positional placeholders. When this subquery is embedded in a
     * {@link SqlBuilder}, those placeholders are converted to the builder's named or MyBatis parameter
     * style, or their values are inlined for a raw-SQL policy. To capture SQL that already has generated
     * named placeholders and their collision metadata, use {@link SqlBuilder#toSubQuery()}.
     * As with every raw SQL API, the SQL structure itself must not come from untrusted input.</p>
     *
     * <p>A {@link SqlExpression} binding is written into the SQL verbatim, and a raw {@link SubQuery} binding as
     * {@code (sql)} with its own bindings taking its place, so they render the same under every SQL policy
     * (see {@link SubQuery#SubQuery(String, Collection)}).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery subQuery = Filters.subQuery(
     *     "SELECT user_id FROM orders WHERE status = ? AND total > ?",
     *     Arrays.asList("OPEN", 100));
     * // parameters(): ["OPEN", 100]
     *
     * SubQuery recent = Filters.subQuery(
     *     "SELECT user_id FROM orders WHERE created < ? AND total > ?",
     *     Arrays.asList(SqlExpression.of("CURRENT_DATE"), 100));
     * // rawSql(): SELECT user_id FROM orders WHERE created < CURRENT_DATE AND total > ?
     * // parameters(): [100]
     * }</pre>
     *
     * @param sql complete raw query-expression text (must not be {@code null}, empty, or blank)
     * @param parameters positional binding values in placeholder encounter order (must not be {@code null});
     *                   individual values may be {@code null}
     * @return a raw {@link SubQuery} carrying an immutable binding snapshot
     * @throws IllegalArgumentException if {@code sql} is {@code null}, empty, or blank; {@code parameters} is {@code null};
     *         the SQL contains malformed placeholder text such as an unclosed {@code #{...}} marker; contains an unterminated
     *         block comment; a named ({@code :name}) or MyBatis {@code #{...}} marker is present; the placeholder and binding counts differ;
     *         the SQL is not a statement {@link ParsedSql} recognizes (a query such as {@code SELECT}, {@code WITH},
     *         {@code VALUES} or {@code TABLE}, or a DML statement) but contains a {@code ?} outside quoted text and comments;
     *         an object-array binding contains a direct or indirect cycle; a binding is a {@link SqlExpression} that is
     *         blank, comment-only, or contains parameter markers of its own (such as {@link #QME}); or a binding is any
     *         other {@link Condition} (a predicate, or a structured or builder-backed subquery)
     */
    public static SubQuery subQuery(final String sql, final Collection<?> parameters) {
        return new SubQuery(sql, parameters);
    }

    //    /**
    //     * Finalizes and consumes a {@link SqlBuilder}, validates that its result is a complete, read-only
    //     * SELECT, and captures it as a reusable subquery. The snapshot retains the rendered SQL, parameter
    //     * values, SQL policy, and generated-placeholder metadata so an enclosing builder can preserve
    //     * binding order and safely rename colliding named parameters without modifying the snapshot.
    //     *
    //     * <p>After the {@code null} check succeeds, finalization begins before SELECT validation. The source
    //     * builder is therefore consumed whether snapshot creation succeeds or its built SQL is rejected.
    //     * If the captured SQL contains generated placeholders, a parent builder must use the same SQL policy;
    //     * that compatibility is checked when the snapshot is composed into the parent.</p>
    //     *
    //     * <p><b>Usage Example:</b></p>
    //     * <pre>{@code
    //     * SubQuery paidOrders = Filters.subQuery(
    //     *     PSC.select("userId").from("orders").where(Filters.gt("total", 100)));
    //     * }</pre>
    //     *
    //     * @param sqlBuilder the builder to finalize and capture; consumed once finalization begins
    //     * @return a reusable builder-backed subquery snapshot
    //     * @throws IllegalArgumentException if {@code sqlBuilder} is {@code null}, or its built statement is blank,
    //     *                                  is not a complete SELECT, or is not read-only
    //     * @throws IllegalStateException if the builder is incomplete or was already consumed
    //     */
    //    public static SubQuery subQuery(final SqlBuilder sqlBuilder) {
    //        N.checkArgNotNull(sqlBuilder, cs.sqlBuilder);
    //        return sqlBuilder.buildSubQuery();
    //    }

    /**
     * Creates a {@link Limit} clause to restrict the number of rows returned.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Limit limit = Filters.limit(10);
     * // Results in SQL like: LIMIT 10
     * }</pre>
     *
     * @param count the maximum number of rows to return (must be non-negative)
     * @return a {@link Limit} clause
     * @throws IllegalArgumentException if {@code count} is negative
     */
    public static Limit limit(final int count) {
        return new Limit(count);
    }

    /**
     * Creates a {@link Limit} clause with a count and offset.
     * Used for pagination of results. Note the parameter order is {@code (count, offset)} —
     * the first argument is the maximum number of rows to return, and the second is the number
     * of rows to skip. When {@code offset == 0}, it renders like {@link #limit(int)}: the {@code OFFSET} clause is
     * omitted, except on SQL Server, whose {@code FETCH} pagination always needs {@code OFFSET 0 ROWS}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Limit limit = Filters.limit(20, 10);
     * // Results in SQL like: LIMIT 20 OFFSET 10 (skip 10, take 20)
     * }</pre>
     *
     * @param count the maximum number of rows to return (must be non-negative)
     * @param offset the number of rows to skip (must be non-negative)
     * @return a {@link Limit} clause
     * @throws IllegalArgumentException if {@code count} or {@code offset} is negative
     */
    public static Limit limit(final int count, final int offset) {
        return new Limit(count, offset);
    }

    /**
     * Creates a LIMIT clause from a string expression, normalizing and validating it against a fixed grammar.
     * The expression is trimmed, its internal whitespace collapsed and its SQL keywords upper-cased; a
     * {@code "LIMIT "} prefix is prepended when it begins with a digit. It must be one of {@code LIMIT count},
     * {@code LIMIT count OFFSET offset}, MySQL's {@code LIMIT offset, count}, or the SQL:2008
     * {@code [OFFSET offset ROW[S]] FETCH FIRST|NEXT count ROW[S] ONLY} forms, where every number is a
     * non-negative integer literal. Placeholders ({@code ?}, {@code :name}, <code>#{name}</code>) are rejected
     * because a {@link Limit} cannot carry their bindings. An integer literal outside the {@code int} range is
     * retained as an unresolved expression (see {@link Limit#isResolved()}). See {@link Limit#Limit(String)}
     * for full details.
     *
     * <p>When rendered by a SQL builder, a resolved expression is emitted in the target dialect's pagination
     * syntax (so MySQL's comma form and the {@code FETCH} forms are re-rendered per dialect). An unresolved
     * (out-of-range) expression keeps its literal numbers: a builder whose dialect paginates with {@code FETCH}
     * (Oracle, DB2, SQL Server) re-renders a {@code LIMIT}-form expression, including MySQL's comma form, in that
     * syntax, and SQL Server additionally normalizes a {@code FETCH}-form expression to
     * {@code OFFSET ... ROWS FETCH NEXT ... ROWS ONLY}; on {@code LIMIT}-style dialects MySQL's comma form
     * {@code LIMIT 20, 99999999999} is rendered as {@code LIMIT 99999999999 OFFSET 20}, and on MySQL/MariaDB and
     * SQLite, which have no {@code FETCH} clause, a {@code FETCH}-form expression is rendered as
     * {@code LIMIT count [OFFSET offset]}; every other unresolved form is emitted verbatim.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Limit limit = Filters.limit("10 OFFSET 20");
     * // Renders as: LIMIT 10 OFFSET 20
     * }</pre>
     *
     * @param expr the limit expression as a string (must not be {@code null}, empty, or blank, and must match
     *             one of the accepted forms)
     * @return a {@link Limit} clause
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, contains a placeholder,
     *                                  or is not one of the accepted forms
     */
    public static Limit limit(final String expr) {
        return new Limit(expr);
    }
}
