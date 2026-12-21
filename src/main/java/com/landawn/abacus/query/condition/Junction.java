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

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;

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
 * <p>The public constructors accept boolean predicates and throw {@link IllegalArgumentException}
 * for {@link Criteria} and clause conditions such as WHERE or ORDER BY. Fluent composition
 * can reuse validation of built-in operands whose predicate structure is fixed.
 * When a junction is composed again, custom operands are rechecked even inside nested junctions
 * and negations, because a custom implementation can change which children it exposes.
 * Sibling branches may share operands. A child that points back to an ancestor creates a cycle
 * and causes validation to throw {@link IllegalArgumentException}.</p>
 * 
 * <p>This class serves as the parent for specific junction types:</p>
 * <ul>
 *   <li>{@link And} - combines conditions with logical AND (all must be true)</li>
 *   <li>{@link Or} - combines conditions with logical OR (at least one must be true)</li>
 * </ul>
 * 
 * <p>Key features:</p>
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

    /** True when the validated operand tree has a fixed predicate structure. */
    private transient boolean operandsValidated;

    /**
     * For a validated standard junction that is not {@link #operandsValidated}: the operands that lack a stable
     * predicate shape and must be rechecked when the junction is composed again. {@code null} when unknown
     * (trusted or deserialized instances) or when there are none.
     */
    private transient volatile UnstableOperand unstableOperands;

    /**
     * The conditions combined by this junction, in the order they are joined in the generated SQL.
     * Set once in the constructor and not modified afterwards; the public constructors store a
     * defensive copy of the caller-supplied conditions. Exposed to callers as an immutable view
     * via {@link #conditions()}.
     */
    final List<Condition> conditions;

    /** Lazily memoized immutable view of {@link #conditions} (performance only). */
    private transient volatile ImmutableList<Condition> cachedConditionsView;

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

    // Flat And.and / Or.or chaining must also recheck custom descendants. Carry forward the
    // validated prefix for built-in predicates so appending one operand needs only one new check.
    // The prefix's operands without a stable predicate shape are carried forward too, so a chain
    // that holds a custom condition rechecks only those operands instead of the whole prefix
    // (which made an n-step chain quadratic).
    Junction(final Junction previous, final Condition extra, final String method) {
        super(previous.operator);
        UnstableOperand unstable = null;
        if (!previous.hasValidatedOperands()) {
            unstable = previous.unstableOperands;
            if (unstable == null) {
                // Unknown set (trusted factory or deserialized prefix): walk it once, then cache
                // the unstable subset back on previous so branching from it stays linear.
                validateComposableOperand(previous, method);
                unstable = collectUnstableOperands(previous.conditions);
                if (unstable != null) {
                    previous.unstableOperands = unstable;
                }
            } else {
                // Stable operands cannot change shape. A custom operand can, so recheck it; a cycle
                // back through the prefix also revisits that operand, so its own check detects it.
                for (UnstableOperand u = unstable; u != null; u = u.next()) {
                    if (containsNonPredicateComponent(u.condition())) {
                        // Throw here with the message a full walk of the prefix produces. Re-walking instead would ask
                        // the custom operand again, and one that answers differently the second time would slip through.
                        throw new IllegalArgumentException(
                                "Condition " + describeForMessage(previous) + " cannot be used in composable method '" + method + "'");
                    }
                }
            }
        }
        validateComposableOperand(extra, method);
        conditions = previous.conditions.isEmpty() ? List.of(extra) : new AppendedOperands(previous.conditions, extra);
        if (!hasStablePredicateShape(extra)) {
            unstable = new UnstableOperand(extra, unstable);
        }
        unstableOperands = unstable;
        operandsValidated = unstable == null;
    }

    /** A persistent (shared-tail) list of operands that lack a stable predicate shape, newest first. */
    private record UnstableOperand(Condition condition, UnstableOperand next) {
    }

    private static UnstableOperand collectUnstableOperands(final List<Condition> operands) {
        UnstableOperand unstable = null;
        if (operands instanceof RandomAccess) {
            for (int i = 0, size = operands.size(); i < size; i++) {
                final Condition operand = operands.get(i);
                if (!hasStablePredicateShape(operand)) {
                    unstable = new UnstableOperand(operand, unstable);
                }
            }
        } else {
            for (final Condition operand : operands) {
                if (!hasStablePredicateShape(operand)) {
                    unstable = new UnstableOperand(operand, unstable);
                }
            }
        }
        return unstable;
    }

    /**
     * Checks a trusted factory's operand list in a single pass without walking any subtree: rejects {@code null}
     * elements and non-predicate {@link SqlExpression}s, and returns whether every operand has a stable predicate
     * shape (allowing callers to mark {@code operandsValidated} without a second traversal).
     */
    static boolean checkTrustedOperands(final List<? extends Condition> operands) {
        boolean allStable = true;
        if (operands instanceof RandomAccess) {
            for (int i = 0, size = operands.size(); i < size; i++) {
                final Condition operand = operands.get(i);
                N.checkArgNotNull(operand, cs.condition);
                if (operand instanceof SqlExpression && containsNonPredicateComponent(operand)) {
                    throw new IllegalArgumentException("Condition " + describeForMessage(operand) + " cannot be used in a junction constructor");
                }
                if (allStable && !hasStablePredicateShape(operand)) {
                    allStable = false;
                }
            }
        } else {
            for (final Condition operand : operands) {
                N.checkArgNotNull(operand, cs.condition);
                if (operand instanceof SqlExpression && containsNonPredicateComponent(operand)) {
                    throw new IllegalArgumentException("Condition " + describeForMessage(operand) + " cannot be used in a junction constructor");
                }
                if (allStable && !hasStablePredicateShape(operand)) {
                    allStable = false;
                }
            }
        }
        return allStable;
    }

    /** Normalizes non-RandomAccess lists so indexed operations in Junction and SqlBuilder stay linear. */
    static List<? extends Condition> ensureRandomAccess(final List<? extends Condition> operands) {
        if (operands instanceof RandomAccess) {
            return operands;
        }
        return operands.isEmpty() ? Collections.emptyList() : new ArrayList<>(operands);
    }

    final void setOperandsValidated() {
        operandsValidated = true;
    }

    /**
     * Appending to an immutable AND or OR cannot change its earlier versions. Copying the entire
     * list on each append costs quadratic space over the life of a chain. Share each prefix until
     * the first indexed read, then flatten it iteratively and release the superseded links.
     */
    private static final class AppendedOperands extends AbstractList<Condition> implements RandomAccess {
        private final Condition last;
        private final int size;
        private volatile List<Condition> prefix;

        // Collection serializers such as Kryo rebuild lists by calling a no-arg constructor
        // and adding the elements in order. Only those instances have no separate last element.
        @SuppressWarnings("unused")
        private AppendedOperands() {
            prefix = new ArrayList<>();
            last = null;
            size = 0;
        }

        AppendedOperands(final List<Condition> prefix, final Condition last) {
            this.prefix = prefix;
            this.last = last;
            size = prefix.size() + 1;
        }

        @Override
        public int size() {
            return last == null ? prefix.size() : size;
        }

        @Override
        public void add(final int index, final Condition element) {
            if (last != null) {
                throw new UnsupportedOperationException();
            }
            prefix.add(index, Objects.requireNonNull(element));
            modCount++;
        }

        @Override
        public Condition get(final int index) {
            if (last == null) {
                return prefix.get(index);
            }
            Objects.checkIndex(index, size);
            if (index == size - 1) {
                return last;
            }

            List<Condition> current = prefix;
            if (current instanceof final AppendedOperands parent && parent.last != null) {
                final Condition[] flat = new Condition[size - 1];
                int end = flat.length;
                while (current instanceof final AppendedOperands link && link.last != null) {
                    flat[--end] = link.last;
                    current = link.prefix;
                }

                int i = 0;
                for (final Condition condition : current) {
                    flat[i++] = condition;
                }

                // Concurrent readers can compute equivalent snapshots. Publish only complete arrays.
                current = Arrays.asList(flat);
                prefix = current;
            }
            return current.get(index);
        }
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
     *             a {@link SqlExpression} whose text begins with a recognized clause (such as {@code WHERE}) or with {@code ON}/{@code USING},
     *             or a {@link SqlExpression} with no SQL tokens or an unterminated block comment, or if the condition tree contains a cycle
     */
    public Junction(final Operator operator, final Condition... conditions) {
        super(operator);
        validateJunctionOperator(operator);
        if (N.isEmpty(conditions)) {
            this.conditions = Collections.emptyList();
        } else if (conditions.length == 1) {
            final Condition first = conditions[0];
            N.checkArgNotNull(first, cs.condition);
            this.conditions = List.of(first);
        } else {
            this.conditions = Arrays.asList(conditions.clone());
        }
        operandsValidated = validateConstructorOperands();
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
     *             a {@link SqlExpression} whose text begins with a recognized clause (such as {@code WHERE}) or with {@code ON}/{@code USING},
     *             or a {@link SqlExpression} with no SQL tokens or an unterminated block comment, or if the condition tree contains a cycle
     */
    public Junction(final Operator operator, final Collection<? extends Condition> conditions) {
        super(operator);
        validateJunctionOperator(operator);
        if (conditions == null || conditions == Collections.EMPTY_LIST || conditions == Collections.EMPTY_SET
                || (conditions instanceof ImmutableList<?> && conditions.isEmpty())) {
            this.conditions = Collections.emptyList();
        } else {
            // Copy in a single pass so a live collection with a stale size() is still snapshotted once.
            final List<Condition> copy = new ArrayList<>(conditions);
            this.conditions = copy.isEmpty() ? Collections.emptyList() : copy;
        }
        operandsValidated = validateConstructorOperands();
    }

    static boolean isStandardJunction(final Condition condition) {
        final Class<?> type = condition.getClass();
        return type == And.class || type == Or.class || type == Junction.class;
    }

    // Trusted construction and deserialization skip the initial check. Validate those lists once
    // on demand, without materializing public immutable views for an entire tree. Subclasses can
    // override conditions() and must always take the full check. A fixed, validated
    // predicate tree also cannot contain an ON or USING connector.
    final Iterator<Condition> operandsToCheck() {
        if (!isStandardJunction(this)) {
            final List<Condition> view = conditions();
            return view == null ? Collections.emptyIterator() : view.iterator();
        }
        return operandsValidated ? Collections.emptyIterator() : conditions.iterator();
    }

    final boolean hasValidatedOperands() {
        return operandsValidated && isStandardJunction(this);
    }

    final void markOperandsValidated() {
        if (operandsValidated || !isStandardJunction(this)) {
            return;
        }

        // The factories supply both immutable lists and ArrayLists. Use direct access for
        // those lists while keeping a linear walk for other caller-owned implementations.
        if (conditions instanceof RandomAccess) {
            for (int i = 0, size = conditions.size(); i < size; i++) {
                if (!hasStablePredicateShape(conditions.get(i))) {
                    return;
                }
            }
        } else {
            for (final Condition child : conditions) {
                if (!hasStablePredicateShape(child)) {
                    return;
                }
            }
        }
        operandsValidated = true;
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

    // The constructors snapshot the entire sequence before any callback. Even an operator()
    // implementation can modify the caller's list or array while validating the first operand.
    private boolean validateConstructorOperands() {
        final boolean standard = isStandardJunction(this);
        UnstableOperand unstable = null;
        for (final Condition condition : conditions) {
            N.checkArgNotNull(condition, cs.condition);
            if (containsNonPredicateComponent(condition)) {
                throw new IllegalArgumentException("Condition " + describeForMessage(condition) + " cannot be used in a junction constructor");
            }
            if (standard && !hasStablePredicateShape(condition)) {
                unstable = new UnstableOperand(condition, unstable);
            }
        }
        unstableOperands = unstable;
        return standard && unstable == null;
    }

    /**
     * Returns this junction's root condition list: direct field access for standard {@code Junction}/{@code And}/{@code Or}
     * instances, or virtual {@link #conditions()} dispatch for custom subclasses that override it.
     */
    private List<Condition> rootConditions() {
        if (isStandardJunction(this)) {
            return conditions;
        }

        final List<Condition> view = conditions();
        return view == null ? Collections.emptyList() : view;
    }

    /**
     * Returns all parameters from all conditions in this junction.
     * This method visits built-in junctions iteratively, collecting parameters from their
     * children in encounter order. The order of parameters matches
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
        final List<Condition> root = rootConditions();
        if (root.isEmpty()) {
            return ImmutableList.empty();
        }

        // Default lazy capacity avoids backing-array allocation when no child binds parameters and avoids
        // small-array resize steps when walking nested 2-child trees.
        final List<Object> parameters = root.size() > 10 ? new ArrayList<>(root.size()) : new ArrayList<>();

        appendChildParameters(root, parameters);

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
        final List<Condition> root = rootConditions();
        if (!root.isEmpty()) {
            appendChildParameters(root, out);
        }
    }

    private void appendChildParameters(final List<Condition> root, final List<Object> out) {
        // Walk built-in NOT and Junction/And/Or trees iteratively using (list, nextIndex) frames
        // bounded by nesting depth (not sibling width) so deeply nested chains never overflow the
        // JVM stack, while still routing user subclasses through appendParametersOf.
        ArrayList<List<Condition>> listStack = null;
        int[] indexStack = null;
        List<Condition> currentList = root;
        int index = 0;

        while (true) {
            if (index < currentList.size()) {
                final Condition child = Not.unwrap(currentList.get(index++));

                if (child == null) {
                    continue;
                }

                if (isStandardJunction(child)) {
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
        final List<Condition> root = rootConditions();
        // Capture the operator once so an override cannot mix AND and OR in one junction.
        Operator currentOperator = operator();
        if (root.isEmpty()) {
            return identitySql(currentOperator);
        }

        // Use one buffer even when junctions alternate with NOT. A run of negations needs only
        // a count of closing parentheses on the enclosing junction's frame, regardless of depth.
        record Parent(Operator operator, List<Condition> conditions, int nextIndex, int negations, Parent parent) {
        }

        final StringBuilder sb = new StringBuilder(safeCapacity(root.size(), 32, 32));
        Parent parent = null;
        List<Condition> currentConditions = root;
        int index = 0;
        boolean isFirst = true;

        while (true) {
            if (index == currentConditions.size()) {
                if (isFirst) {
                    sb.append(identitySql(currentOperator));
                } else {
                    sb.append(_PARENTHESIS_R);
                }

                if (parent == null) {
                    return sb.toString();
                }

                sb.repeat(_PARENTHESIS_R, parent.negations() + 1); // negations followed by the parent's operand wrapper
                currentOperator = parent.operator();
                currentConditions = parent.conditions();
                index = parent.nextIndex();
                parent = parent.parent();
                isFirst = false;
                continue;
            }

            Condition condition = currentConditions.get(index++);
            if (condition == null) {
                continue;
            }

            if (isFirst) {
                sb.append(_PARENTHESIS_L);
            } else {
                sb.append(_SPACE).append(currentOperator).append(_SPACE);
            }

            sb.append(_PARENTHESIS_L);
            int negations = 0;
            while (Not.isStandard(condition)) {
                sb.append("NOT (");
                condition = ((Not) condition).condition();
                negations++;
            }
            if (isStandardJunction(condition)) {
                parent = new Parent(currentOperator, currentConditions, index, negations, parent);
                final Junction nested = (Junction) condition;
                currentOperator = nested.operator;
                currentConditions = nested.conditions;
                index = 0;
                isFirst = true;
            } else {
                sb.append(QueryUtil.terminateLineComment(String.valueOf(condition.toSql(effectiveNamingPolicy))));
                sb.repeat(_PARENTHESIS_R, negations + 1);
                isFirst = false;
            }
        }
    }

    /**
     * SQL has no universally supported Boolean literal syntax, so numeric equality predicates are
     * used for the empty-set identities: a conjunction over no operands is true, while a disjunction
     * over no operands is false. A null operator only occurs on an uninitialized serialization instance.
     */
    private static String identitySql(final Operator operator) {
        if (operator == Operator.AND) {
            return "1 = 1";
        }

        if (operator == Operator.OR) {
            return "1 = 0";
        }

        return Strings.EMPTY;
    }

    /**
     * Computes the hash code for this junction based on its operator and conditions.
     * The hash code is consistent with equals() - junctions with the same operator
     * and conditions will have the same hash code.
     * It is recomputed on every call because a child condition may retain mutable parameter values.
     * Within a call, a shared built-in junction is hashed once and its hash contributes at every occurrence.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Junction a = new Junction(Operator.AND, new Equal("status", "active"));
     * Junction b = new Junction(Operator.AND, new Equal("status", "active"));
     * boolean sameHash = a.hashCode() == b.hashCode();   // true (same operator and conditions)
     * }</pre>
     *
     * @return hash code based on operator and condition list
     */
    @Override
    public int hashCode() {
        // Reproduce List.hashCode and each wrapper's zero-hash rule. Subclasses keep their own hashCode.
        record Parent(Junction junction, List<Condition> conditions, int next, int hash, int negations, Parent previous) {
        }

        Parent parent = null;
        IdentityHashMap<Junction, Integer> hashes = null;
        Junction current = this;
        List<Condition> currentConditions = rootConditions();
        int index = 0;
        int listHash = 1;

        while (true) {
            if (index < currentConditions.size()) {
                Condition child = currentConditions.get(index++);
                int negations = 0;
                while (Not.isStandard(child)) {
                    child = ((Not) child).condition();
                    negations++;
                }
                if (child instanceof final Junction nested && isStandardJunction(nested)) {
                    // An XOR shares its inputs across both branches, possibly under different
                    // numbers of NOTs. Reuse just the junction hash and apply each wrapper locally.
                    if (hashes != null) {
                        final Integer hash = hashes.get(nested);
                        if (hash != null) {
                            listHash = 31 * listHash + Not.wrapHash(hash, negations);
                            continue;
                        }
                    } else if (hasJunctionSibling(currentConditions, index)) {
                        hashes = new IdentityHashMap<>();
                    }
                    parent = new Parent(current, currentConditions, index, listHash, negations, parent);
                    current = nested;
                    currentConditions = nested.conditions;
                    index = 0;
                    listHash = 1;
                } else {
                    listHash = 31 * listHash + Not.wrapHash(Objects.hashCode(child), negations);
                }
                continue;
            }

            final int value = 31 * (31 * 17 + Objects.hashCode(current.operator())) + listHash;
            final int hash = value == 0 ? 1 : value;
            if (parent == null) {
                return hash;
            }
            if (hashes != null) {
                hashes.put(current, hash);
            }

            current = parent.junction();
            currentConditions = parent.conditions();
            index = parent.next();
            listHash = 31 * parent.hash() + Not.wrapHash(hash, parent.negations());
            parent = parent.previous();
        }
    }

    // A flat junction or a chain with one nested junction at each level cannot revisit
    // a subtree. Only allocate lookup tables when a second branch makes sharing possible.
    private static boolean hasJunctionSibling(final List<Condition> siblings, final int next) {
        for (int i = next; i < siblings.size(); i++) {
            final Condition sibling = Not.unwrap(siblings.get(i));
            if (sibling instanceof Junction && isStandardJunction(sibling)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks if this junction is equal to another object.
     * Two junctions are considered equal if they have the exact same runtime class and operator,
     * and contain the same conditions in the same order. Sharing an operand among branches
     * has the same effect as repeating an equal operand in each branch.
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

        final Junction rightRoot = (Junction) obj;
        List<Condition> leftConditions = rootConditions();
        List<Condition> rightConditions = rightRoot.rootConditions();
        if (operator() != rightRoot.operator() || leftConditions.size() != rightConditions.size()) {
            return false;
        }

        record Parent(List<Condition> leftConditions, List<Condition> rightConditions, int next, Parent previous) {
        }

        // One shared branch can face several different peers. Track both identities, without
        // calling the very equals or hashCode methods whose traversal we are bounding.
        record Comparison(Junction left, Junction right) {
            @Override
            public boolean equals(final Object obj) {
                return obj instanceof final Comparison pair && left == pair.left && right == pair.right;
            }

            @Override
            public int hashCode() {
                return 31 * System.identityHashCode(left) + System.identityHashCode(right);
            }
        }

        Parent parent = null;
        Set<Comparison> compared = null;
        int index = 0;

        while (true) {
            if (index == leftConditions.size()) {
                if (parent == null) {
                    return true;
                }
                leftConditions = parent.leftConditions();
                rightConditions = parent.rightConditions();
                index = parent.next();
                parent = parent.previous();
                continue;
            }

            Condition a = leftConditions.get(index);
            Condition b = rightConditions.get(index++);
            while (a != b && Not.isStandard(a)) {
                if (!Not.isStandard(b)) {
                    return false;
                }
                a = ((Not) a).condition();
                b = ((Not) b).condition();
            }
            if (a == b) {
                continue;
            }
            if (a instanceof final Junction nested && isStandardJunction(nested)) {
                if (b == null || a.getClass() != b.getClass()) {
                    return false;
                }
                final Junction nestedRight = (Junction) b;
                if (nested.operator() != nestedRight.operator() || nested.conditions.size() != nestedRight.conditions.size()) {
                    return false;
                }
                if (compared == null && hasJunctionSibling(leftConditions, index)) {
                    compared = new HashSet<>();
                }
                if (compared != null && !compared.add(new Comparison(nested, nestedRight))) {
                    continue;
                }
                // No return frame is needed for a final child. This also keeps a
                // right-deep comparison with no branching constant in space.
                if (index < leftConditions.size()) {
                    parent = new Parent(leftConditions, rightConditions, index, parent);
                }
                leftConditions = nested.conditions;
                rightConditions = nestedRight.conditions;
                index = 0;
            } else if (!Objects.equals(a, b)) {
                return false;
            }
        }
    }
}
