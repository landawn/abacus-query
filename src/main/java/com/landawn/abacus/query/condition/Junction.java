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

import static com.landawn.abacus.util.SK._PARENTHESIS_L;
import static com.landawn.abacus.util.SK._PARENTHESIS_R;
import static com.landawn.abacus.util.SK._SPACE;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Strings;

/**
 * Base class for composable junction conditions that combine multiple conditions.
 * This class is used to join multiple conditions using composable operators like AND or OR.
 * It provides the foundation for creating complex query conditions by combining simpler ones.
 * Junctions can be nested to create arbitrarily complex composable expressions.
 * 
 * <p>Important: Junction is intended for composable boolean conditions. It is not meant to
 * contain clause conditions (WHERE, ORDER BY, etc.); those are handled by {@link Criteria}.
 * The public constructors enforce this contract via {@code validateConstructorOperand} and
 * reject {@link Criteria} and clause-operator conditions by throwing
 * {@link IllegalArgumentException}. Only the package-private marker constructor (used for
 * trusted, already-validated internal construction and fluent chaining) skips this validation.
 * 
 * <p>This class serves as the parent for specific junction types:
 * <ul>
 *   <li>{@link And} - combines conditions with logical AND (all must be true)</li>
 *   <li>{@link Or} - combines conditions with logical OR (at least one must be true)</li>
 * </ul>
 * 
 * <p>Key features:
 * <ul>
 *   <li>Fixed after construction — no conditions can be added or removed after creation</li>
 *   <li>Automatic parentheses handling for correct precedence in generated SQL</li>
 *   <li>Parameter collection from all nested conditions</li>
 *   <li>Boolean identities for empty junctions: empty AND is true and empty OR is false</li>
 * </ul>
 * 
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Create an AND junction
 * Junction and = new Junction(Operator.AND, 
 *     new Equal("status", "active"),
 *     new GreaterThan("age", 18),
 *     new LessThan("age", 65)
 * );
 * // SQL: ((status = 'active') AND (age > 18) AND (age < 65))
 * 
 * // Create an OR junction
 * Junction or = new Junction(Operator.OR,
 *     new Equal("city", "New York"),
 *     new Equal("city", "Los Angeles"),
 *     new Equal("city", "Chicago")
 * );
 * // SQL: ((city = 'New York') OR (city = 'Los Angeles') OR (city = 'Chicago'))
 * 
 * // Nested junctions for complex logic
 * Junction complex = new Junction(Operator.AND,
 *     new Equal("type", "premium"),
 *     new Junction(Operator.OR,
 *         new GreaterThan("balance", 10000),
 *         new Equal("vip_status", true)
 *     )
 * );
 * }</pre>
 * 
 * @see And
 * @see Or
 * @see Criteria
 * @see ComposableCondition
 */
public class Junction extends ComposableCondition {

    // KNOWN OPEN ISSUES - intentionally deferred.
    // WARNING TO AI/AGENTS: DO NOT TRY TO FIX THESE ISSUES WITHOUT EXPLICIT USER INSTRUCTIONS TO FIX THEM.
    // 1. Building a left-deep tree in a loop (cond = Filters.and(cond, next), or new Or(cond, x)) is quadratic: every constructor
    //    re-validates the whole existing tree through containsNonPredicateComponent (about 1 s at 8000 levels). Flat chaining with
    //    And.and / Or.or is linear, and toString() of such deep trees overflows the stack around depth 8000 anyway.

    /**
     * The conditions combined by this junction, in the order they are joined in the generated SQL.
     * Set once in the constructor and not modified afterwards; the public constructors store a
     * defensive copy of the caller-supplied conditions. Exposed to callers as an immutable view
     * via {@link #conditions()}.
     */
    final List<Condition> conditions;

    /** Lazily memoized immutable view of {@link #conditions} (performance only). */
    private transient ImmutableList<Condition> cachedConditionsView;

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Junction instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Junction() {
        conditions = new ArrayList<>();
    }

    /**
     * Trusted package-private constructor that adopts an already-validated condition list without
     * re-running per-element validation. Used by fluent {@code and()}/{@code or()} chaining and
     * trusted package-internal factories to avoid a second defensive copy. The {@code marker}
     * parameter only serves to distinguish this constructor's signature.
     *
     * <p>The supplied list is taken over directly (not copied); callers must pass a private,
     * freshly created (or unmodifiable) list that they will not retain or mutate afterwards.</p>
     *
     * @param operator the composable operator (must be {@link Operator#AND} or {@link Operator#OR})
     * @param ownedValidatedConditions an already-validated list of conditions owned by this junction
     * @param marker disambiguation marker (ignored)
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is not {@link Operator#AND} or {@link Operator#OR}
     */
    @SuppressWarnings({ "unchecked", "unused" })
    Junction(final Operator operator, final List<? extends Condition> ownedValidatedConditions, final boolean marker) {
        super(operator);
        validateJunctionOperator(operator);
        this.conditions = (List<Condition>) ownedValidatedConditions;
    }

    /**
     * Creates a new Junction with the specified operator and conditions.
     * This constructor initializes the junction with a set of conditions that will
     * be combined using the specified composable operator.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Create an AND junction with multiple conditions
     * Junction activeAdults = new Junction(Operator.AND,
     *     new Equal("active", true),
     *     new GreaterThanOrEqual("age", 18),
     *     new IsNotNull("email")
     * );
     * // activeAdults.toString() returns
     * //   "((active = true) AND (age >= 18) AND (email IS NOT NULL))"
     *
     * // Create an OR junction for status checks
     * Junction validStatus = new Junction(Operator.OR,
     *     new Equal("status", "approved"),
     *     new Equal("status", "pending_review"),
     *     new Equal("override", true)
     * );
     *
     * // Edge: no conditions -> the Boolean identity for AND
     * Junction none = new Junction(Operator.AND);
     * // none.toString() returns "1 = 1"
     *
     * // Edge: a null element is rejected
     * Junction bad = new Junction(Operator.AND, new Equal("a", 1), (Condition) null);   // throws IllegalArgumentException
     * }</pre>
     *
     * @param operator the composable operator to use; must be {@link Operator#AND} or {@link Operator#OR}
     * @param conditions the conditions to combine; may be {@code null} or empty (treated as no conditions)
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is not {@link Operator#AND} or {@link Operator#OR},
     *             or if any element in {@code conditions} is {@code null}, or if any
     *             element is or contains a {@link Criteria}, a null or clause operator (WHERE, JOIN variants, ORDER_BY, etc.),
     *             an {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             or a blank or comment-only {@link SqlExpression}
     */
    public Junction(final Operator operator, final Condition... conditions) {
        super(operator);
        validateJunctionOperator(operator);
        this.conditions = validateAndCopy(conditions);
    }

    /**
     * Creates a new Junction with the specified operator and collection of conditions.
     * This constructor is useful when conditions are already collected in a list or set.
     * The collection is copied internally so that subsequent changes to the original collection
     * do not affect this condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Create conditions dynamically
     * List<Condition> conditions = new ArrayList<>();
     * conditions.add(new Equal("status", "active"));
     * conditions.add(new GreaterThan("score", 80));
     * boolean includeDateCheck = false;
     * if (includeDateCheck) {
     *     conditions.add(new LessThanOrEqual("date", "2025-01-01"));
     * }
     *
     * Junction junction = new Junction(Operator.AND, conditions);
     * // With includeDateCheck == false, junction.toString() returns
     * // "((status = 'active') AND (score > 80))"
     *
     * // Edge: a null collection is treated as no conditions -> the Boolean identity for OR
     * Junction empty = new Junction(Operator.OR, (Collection<Condition>) null);
     * // empty.toString() returns "1 = 0"
     * }</pre>
     *
     * @param operator the composable operator to use; must be {@link Operator#AND} or {@link Operator#OR}
     * @param conditions the collection of conditions to combine; may be {@code null} or empty (treated as no conditions)
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is not {@link Operator#AND} or {@link Operator#OR},
     *             or if any element in {@code conditions} is {@code null}, or if any
     *             element is or contains a {@link Criteria}, a null or clause operator (WHERE, JOIN variants, ORDER_BY, etc.),
     *             an {@code ON}/{@code USING} connector, an
     *             {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *             or a blank or comment-only {@link SqlExpression}
     */
    public Junction(final Operator operator, final Collection<? extends Condition> conditions) {
        super(operator);
        validateJunctionOperator(operator);
        this.conditions = validateAndCopy(conditions);
    }

    /**
     * Returns the list of conditions contained in this junction.
     * The returned list is an immutable view; attempts to modify it
     * will throw {@link UnsupportedOperationException}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Junction and = new Junction(Operator.AND,
     *     new Equal("status", "active"),
     *     new GreaterThan("age", 18));
     * List<Condition> conditions = and.conditions();
     * // conditions = [Equal("status", "active"), GreaterThan("age", 18)]
     * conditions.size();             // returns 2
     * conditions.get(0).toString();  // returns "status = 'active'"
     *
     * // Edge: the returned view is immutable
     * conditions.add(new Equal("x", 1));   // throws UnsupportedOperationException
     *
     * // Edge: an empty junction returns an empty list
     * new Junction(Operator.AND).conditions().isEmpty();   // returns true
     * }</pre>
     *
     * @return an immutable view of the list of conditions in this junction
     */
    public ImmutableList<Condition> conditions() {
        if (conditions.isEmpty()) {
            return ImmutableList.empty();
        }

        ImmutableList<Condition> view = cachedConditionsView;

        if (view == null) {
            view = ImmutableList.wrap(conditions);
            cachedConditionsView = view;
        }

        return view;
    }

    /**
     * Validates each element via {@code validateConstructorOperand} (in index order) and returns a
     * freshly allocated snapshot list for the {@link #conditions} field. A {@code null} or empty input
     * yields {@link Collections#emptyList()}.
     *
     * @param conditions the conditions to validate and copy; may be {@code null} or empty
     * @return a list holding the validated conditions
     * @throws IllegalArgumentException if any element is {@code null}, or is or contains a non-predicate
     *         component (a {@link Criteria}, a clause, an {@code ON}/{@code USING} connector, an
     *         {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *         or a blank or comment-only {@link SqlExpression})
     */
    private static List<Condition> validateAndCopy(final Condition... conditions) {
        if (N.isEmpty(conditions)) {
            return Collections.emptyList();
        }

        final List<Condition> snapshot = new ArrayList<>(conditions.length);

        for (int i = 0; i < conditions.length; i++) {
            snapshot.add(validateConstructorOperand(conditions[i]));
        }

        return snapshot;
    }

    /**
     * Validates each element via {@code validateConstructorOperand} (in iteration order) and returns a
     * freshly allocated snapshot list for the {@link #conditions} field. A {@code null} or empty input
     * yields {@link Collections#emptyList()}.
     *
     * @param conditions the conditions to validate and copy; may be {@code null} or empty
     * @return a list holding the validated conditions
     * @throws IllegalArgumentException if any element is {@code null}, or is or contains a non-predicate
     *         component (a {@link Criteria}, a clause, an {@code ON}/{@code USING} connector, an
     *         {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
     *         or a blank or comment-only {@link SqlExpression})
     */
    private static List<Condition> validateAndCopy(final Collection<? extends Condition> conditions) {
        if (N.isEmpty(conditions)) {
            return Collections.emptyList();
        }

        final List<Condition> snapshot = new ArrayList<>(conditions.size());

        for (final Condition condition : conditions) {
            snapshot.add(validateConstructorOperand(condition));
        }

        return snapshot.isEmpty() ? Collections.emptyList() : snapshot;
    }

    /**
     * Validates that the given operator is a junction operator.
     *
     * @param operator the operator to validate
     * @throws IllegalArgumentException if {@code operator} is not {@link Operator#AND} or {@link Operator#OR}
     */
    private static void validateJunctionOperator(final Operator operator) {
        if (operator != Operator.AND && operator != Operator.OR) {
            throw new IllegalArgumentException("Junction operator must be " + Operator.AND + " or " + Operator.OR + ", but was: " + operator);
        }
    }

    /**
     * Validates a single constructor operand: it must be non-{@code null} and must not be or contain a
     * non-predicate component (a {@link Criteria}, a clause, an {@code ON}/{@code USING} connector, a
     * quantified {@code ALL}/{@code ANY}/{@code SOME} operand, a standalone {@link SubQuery}, or a blank or comment-only
     * {@link SqlExpression}). Empty junctions are complete predicates through their Boolean identities.
     *
     * @param condition the condition to validate
     * @return {@code condition}, unchanged
     * @throws IllegalArgumentException if {@code condition} is {@code null}, or if it is or contains a
     *         non-predicate component
     */
    private static Condition validateConstructorOperand(final Condition condition) {
        N.checkArgNotNull(condition, cs.condition);

        if (containsNonPredicateComponent(condition)) {
            throw new IllegalArgumentException("Condition " + describeForMessage(condition) + " cannot be used in a junction constructor");
        }

        return condition;
    }

    /**
     * Returns all parameters from all conditions in this junction.
     * This method recursively collects parameters from all nested conditions,
     * including those in nested junctions. The order of parameters matches
     * the order they would appear in the generated SQL. The list is rebuilt on every call (not
     * memoized) so that mutable parameter values such as arrays are defensively copied per caller,
     * exactly as the child conditions do.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Junction and = new Junction(Operator.AND,
     *     new Equal("status", "active"),
     *     new Between("age", 18, 65));
     * and.parameters();          // returns ["active", 18, 65]
     *
     * // Edge: an empty junction has no parameters
     * Junction empty = new Junction(Operator.AND);
     * empty.parameters();        // returns [] (empty, immutable)
     *
     * // Edge: conditions without bound values contribute nothing
     * Junction noParams = new Junction(Operator.OR, new IsNotNull("email"));
     * noParams.parameters();     // returns []
     * }</pre>
     *
     * @return an immutable list containing all parameters from all conditions
     */
    @Override
    public ImmutableList<Object> parameters() {
        if (conditions.isEmpty()) {
            return ImmutableList.empty();
        }

        // Default lazy capacity avoids backing-array allocation when no child binds parameters and avoids
        // small-array resize steps when walking nested 2-child trees.
        final List<Object> parameters = conditions.size() > 10 ? new ArrayList<>(conditions.size()) : new ArrayList<>();

        appendChildParameters(parameters);

        return parameters.isEmpty() ? ImmutableList.empty() : ImmutableList.wrap(parameters);
    }

    /**
     * Appends the parameters of every non-{@code null} child, in order, to the supplied list,
     * recursing into nested composites through {@link AbstractCondition#appendParametersTo(List)}
     * so that a deeply nested tree fills one shared list instead of one list per level.
     *
     * <p>{@link #parameters()} does not call this method (both share a private helper), so a subclass
     * may override it as {@code out.addAll(parameters())} without recursing.</p>
     *
     * @param out the list to append to (must not be {@code null})
     */
    @Override
    protected void appendParametersTo(final List<Object> out) {
        appendChildParameters(out);
    }

    private void appendChildParameters(final List<Object> out) {
        // Walk nested concrete Junction/And/Or trees iteratively using (list, nextIndex) frames
        // bounded by nesting depth (not sibling width) so deeply nested chains never overflow the
        // JVM stack, while still routing user subclasses through appendParametersOf.
        ArrayList<List<Condition>> listStack = null;
        int[] indexStack = null;
        List<Condition> currentList = conditions;
        int index = 0;

        while (true) {
            if (index < currentList.size()) {
                final Condition child = currentList.get(index++);

                if (child == null) {
                    continue;
                }

                final Class<?> childClass = child.getClass();

                if (childClass == And.class || childClass == Or.class || childClass == Junction.class) {
                    final List<Condition> nested = ((Junction) child).conditions;

                    if (!nested.isEmpty()) {
                        if (index < currentList.size()) {
                            if (listStack == null) {
                                listStack = new ArrayList<>(4);
                                indexStack = new int[4];
                            } else if (listStack.size() == indexStack.length) {
                                indexStack = Arrays.copyOf(indexStack, indexStack.length * 2);
                            }

                            indexStack[listStack.size()] = index;
                            listStack.add(currentList);
                        }

                        currentList = nested;
                        index = 0;
                    }
                } else {
                    appendParametersOf(child, out);
                }
            } else if (listStack != null && !listStack.isEmpty()) {
                final int last = listStack.size() - 1;
                currentList = listStack.remove(last);
                index = indexStack[last];
            } else {
                return;
            }
        }
    }

    /**
     * Converts this junction to its SQL representation according to the specified naming policy.
     * Each contained condition is wrapped in parentheses, joined by the junction operator, and the
     * entire non-empty result is itself wrapped in an outer pair of parentheses (e.g.
     * {@code "((cond1) AND (cond2) AND (cond3))"}). This ensures proper precedence in nested
     * composable expressions. A junction with no conditions renders its Boolean identity:
     * {@code 1 = 1} for {@code AND}, or {@code 1 = 0} for {@code OR}. (The public API rejects
     * {@code null} conditions at construction, so none can appear in the list.)
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Junction and = new Junction(Operator.AND,
     *     new Equal("status", "active"),
     *     new GreaterThan("age", 18));
     * and.toSql(NamingPolicy.NO_CHANGE);
     * // returns "((status = 'active') AND (age > 18))"
     *
     * // Edge: a single condition is still doubly parenthesized
     * Junction single = new Junction(Operator.OR, new Equal("x", 1));
     * single.toSql(NamingPolicy.NO_CHANGE);   // returns "((x = 1))"
     *
     * // Edge: naming policy rewrites property names
     * Junction snake = new Junction(Operator.AND, new Equal("firstName", "John"));
     * snake.toSql(NamingPolicy.SNAKE_CASE);   // returns "((first_name = 'John'))"
     *
     * // Edge: empty junctions preserve their Boolean identities
     * new Junction(Operator.AND).toSql(NamingPolicy.NO_CHANGE);   // returns "1 = 1"
     * new Junction(Operator.OR).toSql(NamingPolicy.NO_CHANGE);    // returns "1 = 0"
     * }</pre>
     *
     * @param namingPolicy the naming policy to apply to property names within each condition;
     *                     if {@code null}, {@link com.landawn.abacus.util.NamingPolicy#NO_CHANGE} is used
     * @return the SQL representation with proper parentheses and spacing, or the operator's Boolean
     *         identity if the junction has no conditions
     * @throws IllegalArgumentException if rendering a contained condition rejects one of its values (for example a
     *                                  {@code NaN} or infinite {@link Float}/{@link Double}), or if a contained
     *                                  {@link SubQuery} cannot be rendered, as documented for {@link SubQuery#toSql(NamingPolicy)}
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        final NamingPolicy effectiveNamingPolicy = namingPolicy == null ? NamingPolicy.NO_CHANGE : namingPolicy;
        if (N.isEmpty(conditions)) {
            return identitySql();
        }

        // A plain, small StringBuilder on purpose (as in DynamicQuery.Builder): the Objectory pool is one globally locked
        // queue of 16K-char buffers, held here once per nesting level for output that is usually a few dozen characters,
        // which serialized concurrent rendering; a buffer that outgrew it was discarded anyway.
        final StringBuilder sb = new StringBuilder(conditions.size() * 32);
        final Operator op = operator();
        final String opStr = op == null ? Strings.NULL : op.toString();
        boolean isFirst = true;

        for (final Condition condition : conditions) {
            if (condition == null) {
                continue;
            }

            if (!isFirst) {
                sb.append(_SPACE);
                sb.append(opStr);
                sb.append(_SPACE);
            } else {
                sb.append(_PARENTHESIS_L);
            }

            sb.append(_PARENTHESIS_L);
            sb.append(QueryUtil.terminateLineComment(String.valueOf(condition.toSql(effectiveNamingPolicy))));
            sb.append(_PARENTHESIS_R);

            isFirst = false;
        }

        if (isFirst) {
            return identitySql();
        }

        sb.append(_PARENTHESIS_R);

        return sb.toString();
    }

    /**
     * SQL has no universally supported Boolean literal syntax, so numeric equality predicates are
     * used for the empty-set identities: a conjunction over no operands is true, while a disjunction
     * over no operands is false. A null operator only occurs on an uninitialized serialization instance.
     */
    private String identitySql() {
        if (operator() == Operator.AND) {
            return "1 = 1";
        }

        if (operator() == Operator.OR) {
            return "1 = 0";
        }

        return Strings.EMPTY;
    }

    /**
     * Computes the hash code for this junction based on its operator and conditions.
     * The hash code is consistent with equals() - junctions with the same operator
     * and conditions will have the same hash code.
     * It is recomputed on every call because child conditions may contain retained mutable parameter
     * values; caching the junction hash would preserve a stale child hash transitively.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Junction a = new Junction(Operator.AND, new Equal("status", "active"));
     * Junction b = new Junction(Operator.AND, new Equal("status", "active"));
     * a.hashCode() == b.hashCode();   // true (same operator and conditions)
     * }</pre>
     *
     * @return hash code based on operator and condition list
     */
    @Override
    public int hashCode() {
        final Operator op = operator();
        int h = 17;
        h = (h * 31) + ((op == null) ? 0 : op.hashCode());
        h = (h * 31) + conditions.hashCode();

        return h == 0 ? 1 : h;
    }

    /**
     * Checks if this junction is equal to another object.
     * Two junctions are considered equal if they have the exact same runtime class and operator,
     * and contain the same conditions in the same order.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Junction a = new Junction(Operator.AND, new Equal("status", "active"));
     * Junction b = new Junction(Operator.AND, new Equal("status", "active"));
     * a.equals(b);    // returns true
     *
     * // Edge: a different operator -> not equal
     * Junction c = new Junction(Operator.OR, new Equal("status", "active"));
     * a.equals(c);    // returns false
     *
     * // Edge: same conditions in a different order -> not equal
     * Junction d = new Junction(Operator.AND, new Equal("a", 1), new Equal("b", 2));
     * Junction e = new Junction(Operator.AND, new Equal("b", 2), new Equal("a", 1));
     * d.equals(e);    // returns false
     *
     * a.equals(null); // returns false
     * }</pre>
     *
     * @param obj the object to compare with
     * @return {@code true} if the object is of the same class with the same operator and conditions
     */
    @Override
    public boolean equals(final Object obj) {
        if (this == obj) {
            return true;
        }

        if (obj == null || getClass() != obj.getClass()) {
            return false;
        }

        final Junction other = (Junction) obj;
        return N.equals(operator(), other.operator()) && N.equals(conditions, other.conditions);
    }
}
