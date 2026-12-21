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
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.SortDirection;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Collects the clauses that follow a query's FROM table, including {@link Join}, {@link Where},
 * {@link GroupBy}, {@link Having}, {@link OrderBy}, {@link Limit}, and set operations such as
 * {@link Union} and {@link Intersect}. An optional {@linkplain #selectModifier() SELECT modifier}
 * is applied separately when the criteria are appended to a query builder.
 *
 * <p>Instances are structurally immutable once built: the constituent-condition list is defensively
 * copied at construction time and never mutated post-construction, and all collection accessors ({@link #conditions()},
 * {@link #joins()}, {@link #setOperations()}, {@link #findConditions(Operator)}) return
 * unmodifiable lists. As with other composite conditions, callers should not mutate custom condition
 * elements after construction.</p>
 *
 * <p>Instances are created via {@link #builder()}. Each clause is independent and should not
 * be nested inside another clause; compose multiple clauses within a single {@code Criteria}.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * Criteria criteria = Criteria.builder()
 *     .join("orders", new On("users.id", "orders.user_id"))
 *     .where(Filters.and(
 *         Filters.equal("users.status", "active"),
 *         Filters.greaterThan("orders.amount", 100)
 *     ))
 *     .groupBy("users.department")
 *     .having(Filters.greaterThan("COUNT(*)", 5))
 *     .orderBy("COUNT(*)", SortDirection.DESC)
 *     .limit(10)
 *     .build();
 * }</pre>
 *
 * @see Condition
 * @see Filters
 * @see Clause
 * @see #builder()
 */
public class Criteria extends AbstractCondition {

    private static final int MASK_JOIN = 1;
    private static final int MASK_WHERE = 1 << 1;
    private static final int MASK_GROUP_BY = 1 << 2;
    private static final int MASK_HAVING = 1 << 3;
    private static final int MASK_SET_OP = 1 << 4;
    private static final int MASK_ORDER_BY = 1 << 5;
    private static final int MASK_LIMIT = 1 << 6;
    /** The category bits of the clauses that may occur at most once: WHERE, GROUP BY, HAVING, ORDER BY and LIMIT. */
    private static final int SINGLETON_MASK = MASK_WHERE | MASK_GROUP_BY | MASK_HAVING | MASK_ORDER_BY | MASK_LIMIT;

    private final String selectModifier;

    private final List<Condition> conditions;

    /** Bitmask of clause categories present in {@link #conditions}, for O(1) absent-clause short-circuiting. */
    private final byte clauseMask;

    // An index derived from conditions. Keep the serialized fields compatible with earlier Criteria objects.
    private transient int joinCount;

    /** Lazily memoized unmodifiable JOIN view (performance only). */
    private transient ImmutableList<Join> cachedJoinsView;

    /** Lazily memoized unmodifiable set-operations view (performance only). */
    private transient ImmutableList<Clause> cachedSetOperationsView;

    /** Lazily memoized immutable conditions view (performance only). */
    private transient ImmutableList<Condition> cachedConditionsView;

    /**
     * Default constructor for serialization frameworks like Kryo.
     */
    Criteria() {
        super(Operator.EMPTY);
        this.selectModifier = null;
        this.conditions = Collections.emptyList();
        this.clauseMask = 0;
    }

    /**
     * Creates a new Criteria instance with the specified select modifier and condition list.
     * This constructor is package-private; use {@link #builder()} to construct instances.
     * The supplied {@code conditions} list is defensively copied so subsequent changes to the
     * caller's list cannot change this condition's clause membership (and therefore the SQL and
     * parameters it reports). The copy is stably sorted into SQL clause order (JOINs, WHERE, GROUP BY, HAVING,
     * set operations, ORDER BY, LIMIT), so JOINs and set operations keep their relative order.
     *
     * @param selectModifier the SELECT modifier (e.g., {@code DISTINCT}); {@code null}, empty, or blank means none,
     *                       and any surrounding whitespace is stripped
     * @param conditions the list of conditions representing the query clauses; defensively copied
     * @throws IllegalArgumentException if {@code selectModifier} contains an unterminated block comment or an ambiguous
     *                                  MyBatis {@code #{...}} marker, or if {@code conditions} is {@code null}, contains
     *                                  {@code null}, contains a condition whose operator is {@code null} or is not a
     *                                  clause-level operator, contains a condition that is not an instance of the clause
     *                                  type its operator requires, contains a join or clause with an invalid operand/state
     *                                  or invalid/inconsistent set-operation subquery, or contains more than one WHERE,
     *                                  GROUP BY, HAVING, ORDER BY, or LIMIT clause
     */
    Criteria(final String selectModifier, final List<Condition> conditions) {
        this(selectModifier, conditions, false, null);
    }

    Criteria(final String selectModifier, final List<Condition> conditions, final boolean selectModifierNormalized, final Where prevalidatedWhere) {
        super(Operator.EMPTY);
        N.checkArgNotNull(conditions, cs.conditions);

        this.selectModifier = selectModifierNormalized ? selectModifier : normalizeSelectModifier(selectModifier);

        final int size = conditions.size();
        final List<Condition> conditionsCopy = size == 0 ? Collections.emptyList()
                : (size == 1 ? Collections.singletonList(conditions.get(0)) : new ArrayList<>(conditions));
        int presentClauses = 0;
        int joins = 0;
        int highestBit = 0;
        boolean outOfSqlOrder = false;

        for (final Condition condition : conditionsCopy) {
            final Operator op = condition == prevalidatedWhere && prevalidatedWhere != null ? Operator.WHERE : validateCriteriaCondition(condition);
            final int bit = clauseCategoryBit(op);
            if (bit == MASK_JOIN) {
                joins++;
            }

            if ((bit & SINGLETON_MASK & presentClauses) != 0) {
                throw new IllegalArgumentException("Duplicate " + op + " clause in Criteria");
            }

            if (bit < highestBit) {
                outOfSqlOrder = true;
            } else {
                highestBit = bit;
            }

            presentClauses |= bit;
        }

        // Store the clauses in SQL clause order (the category bits ascend in that order), so equals()/hashCode()
        // do not depend on the order the builder methods were called in: toSql() and parameters() follow SQL
        // order anyway. The sort is stable, so JOINs and set operations, whose relative order is significant,
        // keep the order they were added in.
        if (outOfSqlOrder) {
            conditionsCopy.sort((a, b) -> Integer.compare(validatedCategoryBit(a), validatedCategoryBit(b)));
        }

        this.conditions = conditionsCopy;
        this.clauseMask = (byte) presentClauses;
        this.joinCount = joins;
    }

    private static String normalizeSelectModifier(final String modifier) {
        if (modifier == null) {
            return null;
        }

        // Keep Criteria in sync with the builder's blank-fragment check, including non-breaking spaces.
        final String stripped = QueryUtil.stripControlAndSpacePadding(modifier);

        if (Strings.isEmpty(stripped)) {
            return null;
        }

        if (QueryUtil.hasUnterminatedBlockComment(stripped)) {
            throw new IllegalArgumentException("selectModifier must not contain " + unterminatedBlockCommentDefect(stripped) + ": " + modifier);
        }

        return stripped;
    }

    /**
     * Returns the SELECT modifier (e.g., {@code DISTINCT}, {@code DISTINCTROW},
     * {@code DISTINCT ON (col1, col2)}, or any custom modifier set via
     * {@link Builder#selectModifier(String)}), or {@code null} if none was set.
     * {@code SqlBuilder.append(Condition)} applies this modifier to its current SELECT segment when
     * the appended condition is a {@code Criteria}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria.builder().build().selectModifier();                              // returns null
     * Criteria.builder().distinct().build().selectModifier();                   // returns "DISTINCT"
     * Criteria.builder().distinctOn("a, b").build().selectModifier();           // returns "DISTINCT ON (a, b)"
     * Criteria.builder().selectModifier(" DISTINCT ").build().selectModifier(); // returns "DISTINCT" (stripped)
     * }</pre>
     *
     * @return the SELECT modifier with any surrounding whitespace stripped (an empty or blank modifier is
     *         normalized to {@code null}, so this does not necessarily round-trip the string that was set),
     *         or {@code null} if not set
     * @see Builder#distinct()
     * @see Builder#distinctOn(String)
     * @see Builder#distinctRow()
     * @see Builder#selectModifier(String)
     */
    public String selectModifier() {
        return selectModifier;
    }

    /**
     * Returns all JOIN clauses (JOIN, INNER JOIN, LEFT JOIN, RIGHT JOIN, FULL JOIN, CROSS JOIN, NATURAL JOIN)
     * in the order they were added.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria.builder().build().joins();   // returns [] (empty list)
     *
     * Criteria c = Criteria.builder()
     *     .join("orders", Filters.on("users.id", "orders.user_id"))
     *     .innerJoin("items", Filters.on("orders.id", "items.order_id"))
     *     .build();
     * c.joins().size();                     // returns 2
     * c.joins().add(null);                  // throws UnsupportedOperationException (unmodifiable view)
     * }</pre>
     *
     * @return an immutable list of {@link Join} conditions; empty if none exist
     */
    public ImmutableList<Join> joins() {
        if ((clauseMask & MASK_JOIN) == 0) {
            return ImmutableList.empty();
        }

        ImmutableList<Join> view = cachedJoinsView;

        if (view == null) {
            view = copyClauseRange(0, joinCount(), Join.class);
            cachedJoinsView = view;
        }

        return view;
    }

    /**
     * Returns the WHERE clause, or {@code null} if none was set.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria.builder().build().where();   // returns null
     *
     * Criteria c = Criteria.builder().where(Filters.eq("a", 1)).build();
     * c.where().operator();                 // returns Operator.WHERE
     * }</pre>
     *
     * @return the {@link Where} clause, or {@code null}
     */
    public Where where() {
        return (Where) singletonClause(MASK_WHERE);
    }

    /**
     * Returns the GROUP BY clause, or {@code null} if none was set.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria.builder().build().groupBy();   // returns null
     *
     * Criteria c = Criteria.builder().groupBy("dept").build();
     * c.groupBy().operator();                 // returns Operator.GROUP_BY
     * }</pre>
     *
     * @return the {@link GroupBy} clause, or {@code null}
     */
    public GroupBy groupBy() {
        return (GroupBy) singletonClause(MASK_GROUP_BY);
    }

    /**
     * Returns the HAVING clause, or {@code null} if none was set.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria.builder().build().having();   // returns null
     *
     * Criteria c = Criteria.builder().having(Filters.greaterThan("COUNT(*)", 5)).build();
     * c.having().operator();                 // returns Operator.HAVING
     * }</pre>
     *
     * @return the {@link Having} clause, or {@code null}
     */
    public Having having() {
        return (Having) singletonClause(MASK_HAVING);
    }

    /**
     * Returns all set operations (UNION, UNION ALL, INTERSECT, EXCEPT, MINUS) in the order they were added.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria.builder().build().setOperations();   // returns [] (empty list)
     *
     * Criteria c = Criteria.builder().union(Filters.subQuery("SELECT id FROM t")).build();
     * c.setOperations().size();                     // returns 1
     * }</pre>
     *
     * @return an immutable list of set operation clauses; empty if none exist
     */
    public ImmutableList<Clause> setOperations() {
        if ((clauseMask & MASK_SET_OP) == 0) {
            return ImmutableList.empty();
        }

        ImmutableList<Clause> view = cachedSetOperationsView;

        if (view == null) {
            view = copyClauseRange(clauseStart(MASK_SET_OP), clauseStart(MASK_ORDER_BY), Clause.class);
            cachedSetOperationsView = view;
        }

        return view;
    }

    /**
     * Returns the ORDER BY clause, or {@code null} if none was set.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria.builder().build().orderBy();   // returns null
     *
     * Criteria c = Criteria.builder().orderBy("name").build();
     * c.orderBy().operator();                 // returns Operator.ORDER_BY
     * }</pre>
     *
     * @return the {@link OrderBy} clause, or {@code null}
     */
    public OrderBy orderBy() {
        return (OrderBy) singletonClause(MASK_ORDER_BY);
    }

    /**
     * Returns the LIMIT clause, or {@code null} if none was set.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria.builder().build().limit();   // returns null
     *
     * Criteria c = Criteria.builder().limit(10).build();
     * c.limit().toSql(NamingPolicy.NO_CHANGE);   // returns "LIMIT 10"
     * }</pre>
     *
     * @return the {@link Limit} clause, or {@code null}
     */
    public Limit limit() {
        return (Limit) singletonClause(MASK_LIMIT);
    }

    /**
     * Returns all conditions (clauses) in this criteria in SQL clause order: JOINs, WHERE, GROUP BY, HAVING,
     * set operations, ORDER BY, LIMIT &mdash; the order in which {@link #toSql(NamingPolicy)} renders them and
     * {@link #parameters()} collects their parameters. JOINs and set operations keep the order they were added in;
     * otherwise the order in which the clauses were set on the builder does not matter.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria.builder().build().conditions();   // returns [] (empty list)
     *
     * Criteria c = Criteria.builder().orderBy("b").where(Filters.eq("a", 1)).build();
     * c.conditions().size();                      // returns 2
     * c.conditions().get(0).operator();           // returns Operator.WHERE (SQL clause order)
     * c.conditions().clear();                     // throws UnsupportedOperationException (unmodifiable view)
     * }</pre>
     *
     * @return an immutable list of all conditions, in SQL clause order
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
     * Returns all conditions whose {@link Condition#operator()} equals the given operator,
     * in the order they were added. Singleton clauses such as WHERE and ORDER BY occur at most once;
     * multiple JOINs and set operations such as UNION accumulate.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria c = Criteria.builder()
     *     .join("o1", Filters.on("a", "b"))
     *     .join("o2", Filters.on("c", "d"))
     *     .where(Filters.eq("a", 1))
     *     .build();
     * c.findConditions(Operator.JOIN).size();    // returns 2 (JOINs accumulate)
     * c.findConditions(Operator.WHERE).size();   // returns 1
     * c.findConditions(Operator.HAVING);         // returns [] (no HAVING present)
     * c.findConditions(null);                    // returns [] (null never matches an operator)
     * }</pre>
     *
     * @param operator the operator to match (may be {@code null}, in which case this returns an
     *                 empty list since a {@code Criteria} rejects conditions with a null operator at construction)
     * @return an immutable list of matching conditions; empty if none found
     */
    public ImmutableList<Condition> findConditions(final Operator operator) {
        final int targetBit = clauseCategoryBit(operator);

        if (targetBit == 0 || (clauseMask & targetBit) == 0) {
            return ImmutableList.empty();
        }

        if ((targetBit & SINGLETON_MASK) != 0) {
            return ImmutableList.wrap(Collections.singletonList(conditions.get(clauseStart(targetBit))));
        }

        final int from = targetBit == MASK_JOIN ? 0 : clauseStart(MASK_SET_OP);
        final int to = targetBit == MASK_JOIN ? joinCount() : clauseStart(MASK_ORDER_BY);
        Condition first = null;
        List<Condition> result = null;

        for (int i = from; i < to; i++) {
            final Condition cond = conditions.get(i);
            if (cond.operator() != operator) {
                continue;
            }

            if (first == null) {
                first = cond;
            } else {
                if (result == null) {
                    result = new ArrayList<>(4);
                    result.add(first);
                }
                result.add(cond);
            }
        }

        return result != null ? ImmutableList.wrap(result) : (first != null ? ImmutableList.wrap(Collections.singletonList(first)) : ImmutableList.empty());
    }

    /**
     * Collects parameters from all conditions in SQL clause order:
     * JOIN, WHERE, GROUP BY, HAVING, set operations, ORDER BY, LIMIT.
     * The list is built afresh on every call (it is not memoized here, even for a single clause), so mutable parameter
     * values such as arrays or {@code Date}s come from the constituent conditions' own per-call defensive
     * copies and are never shared between callers.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria.builder().build().parameters();   // returns [] (empty list)
     *
     * Criteria c = Criteria.builder().where(Filters.eq("status", "active")).limit(10).build();
     * c.parameters();   // returns ["active"] (the literal LIMIT count carries no parameter)
     * }</pre>
     *
     * @return an immutable list of all parameters collected from the constituent clauses;
     *         empty if this criteria has no conditions or if none of the conditions carry parameters
     */
    @Override
    public ImmutableList<Object> parameters() {
        if (this.conditions.isEmpty()) {
            return ImmutableList.empty();
        }

        // Always a new list, even for a single clause: a caller's earlier result must not change with a clause's state.
        final List<Object> parameters = new ArrayList<>();

        appendClauseParameters(parameters);

        return parameters.isEmpty() ? ImmutableList.empty() : ImmutableList.wrap(parameters);
    }

    /**
     * Appends the parameters of the constituent clauses, in SQL clause order (JOINs, WHERE, GROUP BY,
     * HAVING, set operations, ORDER BY, LIMIT), to the supplied list, recursing into nested composites
     * through {@link AbstractCondition#appendParametersTo(List)} so the whole tree fills one shared list.
     *
     * <p>{@link #parameters()} does not call this method (both share a private helper), so a subclass
     * may override it as {@code out.addAll(parameters())} without recursing.</p>
     *
     * @param out the list to append to (must not be {@code null})
     */
    @Override
    protected void appendParametersTo(final List<Object> out) {
        appendClauseParameters(out);
    }

    private void appendClauseParameters(final List<Object> out) {
        // The constructor stores the clauses in SQL clause order.
        for (final Condition cond : this.conditions) {
            appendParametersOf(cond, out);
        }
    }

    /**
     * Returns a SQL representation of this Criteria using the specified naming policy.
     * Clauses are emitted in SQL order: select modifier, JOINs, WHERE, GROUP BY, HAVING,
     * set operations (UNION/UNION ALL/INTERSECT/EXCEPT/MINUS), ORDER BY, LIMIT. Each clause is prefixed by a
     * leading space, so a non-empty result starts with a space.
     * A trailing line comment in a custom select modifier is terminated with a newline, even when no clause
     * follows (the stored modifier returned by {@link #selectModifier()} is unchanged), and a trailing line comment
     * in any rendered clause is likewise terminated with a newline so callers may safely append SQL.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria c = Criteria.builder().where(Filters.eq("firstName", "John")).build();
     * c.toSql(NamingPolicy.NO_CHANGE);    // returns " WHERE firstName = 'John'"
     * c.toSql(NamingPolicy.SNAKE_CASE);   // returns " WHERE first_name = 'John'"
     * }</pre>
     *
     * @param namingPolicy the naming policy to apply to property names within each clause; {@code null}
     *                     is normalized to {@link NamingPolicy#NO_CHANGE} before rendering each clause
     * @return a SQL representation of this Criteria
     * @throws IllegalArgumentException if rendering a clause's condition rejects one of its values (for example a
     *                                  {@code NaN} or infinite {@link Float}/{@link Double}), if a hash comment removes a complete
     *                                  {@code GROUP BY} or {@code ORDER BY} item, or if a nested
     *                                  {@link SubQuery} cannot be rendered, as documented for {@link SubQuery#toSql(NamingPolicy)}
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        final int size = this.conditions.size();

        if (size == 0) {
            return Strings.isEmpty(this.selectModifier) ? Strings.EMPTY : SK.SPACE + QueryUtil.terminateLineComment(this.selectModifier);
        }

        final NamingPolicy effectiveNamingPolicy = namingPolicy == null ? NamingPolicy.NO_CHANGE : namingPolicy;

        if (size == 1) {
            final String clauseSql = QueryUtil.terminateLineComment(String.valueOf(this.conditions.get(0).toSql(effectiveNamingPolicy)));

            if (Strings.isEmpty(this.selectModifier)) {
                return SK.SPACE + clauseSql;
            }

            return SK.SPACE + QueryUtil.terminateLineComment(this.selectModifier) + SK.SPACE + clauseSql;
        }

        // Compute terminated modifier once so any appended '\n' is included in the initial StringBuilder capacity.
        final String modifierSql = Strings.isEmpty(this.selectModifier) ? null : QueryUtil.terminateLineComment(this.selectModifier);
        final int modifierCapacity = modifierSql == null ? 0 : 1 + modifierSql.length();
        final long estimatedCapacity = modifierCapacity + ((long) size << 5);
        final StringBuilder sb = new StringBuilder(estimatedCapacity > Integer.MAX_VALUE - 8 ? 64 : (int) estimatedCapacity);

        if (modifierSql != null) {
            sb.append(SK._SPACE).append(modifierSql);
        }

        // The constructor stores the clauses in SQL clause order.
        for (final Condition cond : this.conditions) {
            sb.append(SK._SPACE).append(QueryUtil.terminateLineComment(String.valueOf(cond.toSql(effectiveNamingPolicy))));
        }

        return sb.toString();
    }

    /**
     * Returns the hash code of this Criteria, based on its select modifier and conditions list.
     * It is recomputed on every call because child conditions may contain retained mutable parameter
     * values; caching the composite hash would preserve a stale child hash transitively.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria c1 = Criteria.builder().where(Filters.eq("a", 1)).build();
     * Criteria c2 = Criteria.builder().where(Filters.eq("a", 1)).build();
     * boolean sameHash = c1.hashCode() == c2.hashCode();   // returns true (equal criteria share a hash code)
     * }</pre>
     *
     * @return hash code based on the select modifier and the conditions list (in SQL clause order)
     */
    @Override
    public int hashCode() {
        int h = 17;
        h = (h * 31) + (Strings.isEmpty(selectModifier) ? 0 : selectModifier.hashCode());
        h = (h * 31) + conditions.hashCode();

        return h == 0 ? 1 : h;
    }

    /**
     * Checks whether this Criteria is equal to another object.
     * Two instances are equal if they have the exact same runtime class, select modifier,
     * and conditions in SQL clause order (see {@link #conditions()}). The order in which the clauses were set on
     * the builder does not matter (for example {@code where(...).orderBy(...)} equals {@code orderBy(...).where(...)}),
     * except among JOINs and among set operations, whose relative order is significant in the rendered SQL.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria c1 = Criteria.builder().where(Filters.eq("a", 1)).build();
     * Criteria c2 = Criteria.builder().where(Filters.eq("a", 1)).build();
     * c1.equals(c2);               // returns true
     * c1.equals(c1);               // returns true (reflexive)
     * c1.equals(null);             // returns false
     * c1.equals("not a Criteria"); // returns false
     *
     * Criteria c3 = Criteria.builder().where(Filters.eq("a", 1)).orderBy("b").build();
     * Criteria c4 = Criteria.builder().orderBy("b").where(Filters.eq("a", 1)).build();
     * c3.equals(c4);               // returns true (clauses are compared in SQL clause order)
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

        final Criteria other = (Criteria) obj;
        return N.equals(other.selectModifier, selectModifier) && N.equals(other.conditions, conditions);
    }

    private Condition singletonClause(final int bit) {
        return (clauseMask & bit) == 0 ? null : conditions.get(clauseStart(bit));
    }

    // Validation establishes the concrete clause type. Re-reading an overridable operator()
    // while sorting could invalidate the mask-based indexes or break the comparator contract.
    private static int validatedCategoryBit(final Condition condition) {
        return switch (condition) {
            case Join ignored -> MASK_JOIN;
            case Where ignored -> MASK_WHERE;
            case GroupBy ignored -> MASK_GROUP_BY;
            case Having ignored -> MASK_HAVING;
            case OrderBy ignored -> MASK_ORDER_BY;
            case Limit ignored -> MASK_LIMIT;
            default -> MASK_SET_OP;
        };
    }

    private int joinCount() {
        int count = joinCount;
        if (count == 0 && (clauseMask & MASK_JOIN) != 0) {
            // A deserialized object still has its clause order, so one prefix scan restores the index.
            while (count < conditions.size() && conditions.get(count) instanceof Join) {
                count++;
            }
            joinCount = count;
        }
        return count;
    }

    // SQL order places all JOINs first and all set operations between HAVING and ORDER BY.
    // Count the preceding singleton clauses from the left or the trailing ones from the right.
    // This also gives the insertion point for an absent ORDER BY, the end of the set operations.
    private int clauseStart(final int bit) {
        final int precedingBits = bit - 1;
        return bit <= MASK_SET_OP ? joinCount() + Integer.bitCount(clauseMask & SINGLETON_MASK & precedingBits)
                : conditions.size() - Integer.bitCount(clauseMask & ~precedingBits);
    }

    // Return a compact, independent slice. A subList could retain an unrelated, large WHERE tree.
    private <T extends Condition> ImmutableList<T> copyClauseRange(final int from, final int to, final Class<T> type) {
        if (to == from + 1) {
            return ImmutableList.wrap(Collections.singletonList(type.cast(conditions.get(from))));
        }

        final List<T> result = new ArrayList<>(to - from);
        for (int i = from; i < to; i++) {
            result.add(type.cast(conditions.get(i)));
        }
        return ImmutableList.wrap(result);
    }

    /**
     * Validates that the given condition is acceptable as a clause of a {@code Criteria}: it must
     * not be {@code null}, must report a clause-level operator (a join, WHERE, GROUP BY, HAVING,
     * set operation, ORDER BY, or LIMIT), and must be an instance of the condition type required
     * by that operator.
     *
     * @param cond the condition to validate (must not be {@code null})
     * @return the validated operator, read once in case it is provided by a custom condition
     * @throws IllegalArgumentException if {@code cond} is {@code null}, reports a {@code null} or
     *         non-clause operator, does not match its required clause type, or exposes invalid
     *         or inconsistent set-operation subqueries
     */
    private static Operator validateCriteriaCondition(final Condition cond) {
        // the message names the public parameter ('condition' on Criteria.Builder.add/where/... and the Clause
        // validators), not this private one, so all null-clause reports read alike
        N.checkArgNotNull(cond, cs.condition);
        return validateCriteriaCondition(cond, cond.operator());
    }

    static Operator validateCriteriaCondition(final Condition cond, final Operator operator) {
        N.checkArgNotNull(cond, cs.condition);

        if (operator == null) {
            throw new IllegalArgumentException("Invalid condition for Criteria: operator must not be null");
        }

        final Class<? extends Condition> expectedType = expectedCriteriaConditionType(operator);

        if (expectedType == null) {
            throw new IllegalArgumentException(
                    "Invalid operator '" + operator + "' for Criteria. Expected a join, WHERE, GROUP BY, HAVING, set operation, ORDER BY, or LIMIT clause");
        }

        if (!expectedType.isInstance(cond)) {
            final String requiredType = Clause.class.isAssignableFrom(expectedType) ? "Clause (specifically " + expectedType.getSimpleName() + ")"
                    : expectedType.getSimpleName();
            throw new IllegalArgumentException("Condition with operator '" + operator + "' must be an instance of " + requiredType);
        }

        if (isSetOperation(operator)) {
            // Builders render condition(), while set-operation subclasses can independently
            // override subQuery(). Check the wrapped value before any typed accessor casts it.
            final SubQuery query = checkSubQuery(asSubQuery(((Clause) cond).condition(), operator));
            if (cond.getClass() != expectedType && cond instanceof final AbstractSetOperation setOp) {
                final SubQuery exposed = setOp.subQuery();
                if (exposed != query) {
                    checkSubQuery(exposed);
                    // An independently created, equal query is fine. Conflicting SQL or bindings
                    // would make inspecting subQuery() misleading about the query actually run.
                    if (!query.equals(exposed)) {
                        throw new IllegalArgumentException(operator + " must expose the same subquery from condition() and subQuery()");
                    }
                }
            }
        } else if (cond instanceof final Join join) {
            // Validate Join entities, condition policy, and custom/mutated predicates upfront so Builder.join/add,
            // Criteria(...), and toBuilder() all reject malformed or mutated joins atomically.
            join.validateCurrentState(operator);
        } else if (cond instanceof final Clause clause) {
            // Validate non-set-op Clause operands eagerly here too so Builder setters/add fail atomically without
            // overwriting existing clauses or pending WHERE predicates, and toBuilder() catches mutated operands.
            clause.validateCurrentOperand(operator, clause.condition());
            // A subclass may expose a valid condition while the count used for pagination is missing.
            // Reject it before replacing an existing LIMIT, including through add() and structured subqueries.
            if (clause instanceof Limit limit && limit.countLiteral() == null) {
                throw new IllegalArgumentException("Criteria limit must be an initialized Limit clause");
            }
        }

        return operator;
    }

    /**
     * Returns the condition type required for the given clause-level operator
     * (e.g. {@link Where} for {@link Operator#WHERE}, {@link Join} for any join operator).
     *
     * @param operator the operator to map
     * @return the required condition type, or {@code null} if {@code operator} is not a clause-level operator
     */
    static Class<? extends Condition> expectedCriteriaConditionType(final Operator operator) {
        return switch (operator) {
            case JOIN, LEFT_JOIN, RIGHT_JOIN, FULL_JOIN, CROSS_JOIN, INNER_JOIN, NATURAL_JOIN -> Join.class;
            case WHERE -> Where.class;
            case GROUP_BY -> GroupBy.class;
            case HAVING -> Having.class;
            case ORDER_BY -> OrderBy.class;
            case LIMIT -> Limit.class;
            case UNION -> Union.class;
            case UNION_ALL -> UnionAll.class;
            case INTERSECT -> Intersect.class;
            case EXCEPT -> Except.class;
            case MINUS -> Minus.class;
            default -> null;
        };
    }

    /**
     * Returns the {@code clauseMask} category bit for the given operator: {@code MASK_JOIN} for any JOIN operator,
     * {@code MASK_SET_OP} for any set operation, and the matching {@code MASK_WHERE}, {@code MASK_GROUP_BY},
     * {@code MASK_HAVING}, {@code MASK_ORDER_BY} or {@code MASK_LIMIT} bit for a singleton clause.
     * The bits ascend in SQL clause order, which the constructor relies on to sort the clauses.
     *
     * @param operator the operator to map (may be {@code null})
     * @return the category bit, or {@code 0} for {@code null} or a non-clause operator
     */
    private static int clauseCategoryBit(final Operator operator) {
        if (operator == null) {
            return 0;
        }

        return switch (operator) {
            case JOIN, LEFT_JOIN, RIGHT_JOIN, FULL_JOIN, CROSS_JOIN, INNER_JOIN, NATURAL_JOIN -> MASK_JOIN;
            case WHERE -> MASK_WHERE;
            case GROUP_BY -> MASK_GROUP_BY;
            case HAVING -> MASK_HAVING;
            case UNION, UNION_ALL, INTERSECT, EXCEPT, MINUS -> MASK_SET_OP;
            case ORDER_BY -> MASK_ORDER_BY;
            case LIMIT -> MASK_LIMIT;
            default -> 0;
        };
    }

    /**
     * Creates a new {@link Builder} pre-populated with this criteria's select modifier and conditions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria original = Criteria.builder().distinct().where(Filters.eq("a", 1)).build();
     * Criteria copy = original.toBuilder().build();
     * copy.equals(original);   // returns true (a faithful copy)
     * }</pre>
     *
     * @return a new mutable Builder initialized from this criteria
     * @throws IllegalArgumentException if a stored condition reports a null or non-clause operator,
     *         no longer matches the clause type required by its operator, has an invalid join or clause operand/state,
     *         or is a set-operation clause that exposes an invalid subquery or a {@code subQuery()} that differs from
     *         its wrapped {@code condition()}
     */
    public Builder toBuilder() {
        final Builder builder = new Builder();
        builder.selectModifier = this.selectModifier;

        for (final Condition cond : this.conditions) {
            validateCriteriaCondition(cond);
        }

        builder.conditions.addAll(this.conditions);

        return builder;
    }

    /**
     * Creates a new Criteria builder.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria criteria = Criteria.builder()
     *     .where(Filters.equal("status", "active"))
     *     .orderBy("name")
     *     .limit(50)
     *     .build();
     * }</pre>
     *
     * @return a new Builder instance
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * A mutable builder for constructing {@link Criteria} instances with a fluent API.
     *
     * <p>For singleton clauses (WHERE, GROUP BY, HAVING, ORDER BY, LIMIT), setting the same clause
     * again, through any of its methods (for example {@code groupBy(...)} then {@code groupByAsc(...)}, or
     * {@link #add(Condition)} with a clause object such as a {@link Where}), replaces the previous clause.
     * The exception is {@link #add(Condition)} with a plain predicate, which is ANDed into an existing WHERE clause.
     * For JOINs and set operations, multiple calls accumulate.</p>
     *
     * <p>Wherever a method documents rejecting text or a {@link SqlExpression} that contains an unterminated block comment,
     * the same check also rejects a MyBatis {@code #{...}} marker whose body holds a quote, comment or escape character,
     * or an escaped <code>\#{</code> (for example {@code a = #{b,jdbcTypeName='} AND c = 1 -- '}): MyBatis replaces such a
     * marker with {@code ?}, which changes where quotes and comments end.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria criteria = Criteria.builder()
     *     .where(Filters.equal("status", "active"))
     *     .orderBy("name")
     *     .limit(50)
     *     .build();
     * }</pre>
     *
     * @see Criteria#builder()
     */
    public static final class Builder {

        private String selectModifier = null;

        private final List<Condition> conditions = new ArrayList<>();

        // Keep successive add(predicate) calls linear. Only build() needs to snapshot this list.
        // An explicit WHERE replacement discards it.
        private ArrayList<Condition> pendingWherePredicates;

        // A custom operand can change its role between add() calls. Recheck just those operands
        // so that one custom predicate doesn't require scanning all the accumulated stable ones.
        private List<Condition> pendingPredicateChecks;

        /**
         * Creates a new {@code Builder} instance.
         * This constructor is package-private; use {@link Criteria#builder()} (or
         * {@link Criteria#toBuilder()}) to obtain an instance.
         */
        Builder() {
            // utility/builder class
        }

        /**
         * Sets the DISTINCT modifier for the query.
         * The modifier is stored on the built {@code Criteria}. When the criteria is appended to
         * a {@code SqlBuilder}, it is applied to that builder's current {@code SELECT} segment.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .distinct()
         *     .where(Filters.equal("status", "active"))
         *     .build();
         * c.selectModifier();                 // returns "DISTINCT"
         * c.toSql(NamingPolicy.NO_CHANGE);    // returns " DISTINCT WHERE status = 'active'"
         * }</pre>
         *
         * @return this Builder instance for method chaining
         * @see #distinctOn(String)
         */
        public Builder distinct() {
            selectModifier = SK.DISTINCT;

            return this;
        }

        /**
         * Sets the PostgreSQL-style {@code DISTINCT ON} modifier with specific expressions.
         * The database dialect used to execute the generated SQL must support this syntax.
         * If {@code columnNames} is {@code null}, empty, blank, consists only of Unicode space (such as {@code U+00A0})
         * or ASCII control characters, or consists only of SQL comments, a plain {@code DISTINCT} modifier is used.
         * A trailing line comment in {@code columnNames} is terminated with a newline before the closing parenthesis.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.builder().distinctOn("department, location").build().selectModifier();
         * // returns "DISTINCT ON (department, location)"
         *
         * Criteria.builder().distinctOn("city").build().selectModifier();   // returns "DISTINCT ON (city)"
         *
         * // null, empty, or blank falls back to a plain DISTINCT (no parentheses).
         * Criteria.builder().distinctOn(null).build().selectModifier();     // returns "DISTINCT"
         * Criteria.builder().distinctOn("").build().selectModifier();       // returns "DISTINCT"
         * Criteria.builder().distinctOn("\u00A0").build().selectModifier(); // returns "DISTINCT" (no-break space only)
         * }</pre>
         *
         * @param columnNames the expressions for {@code DISTINCT ON}; if {@code null}, empty, blank, Unicode-space-only,
         *                    control-character-only, or comment-only, plain {@code DISTINCT} is used
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code columnNames} contains an unterminated block comment or an ambiguous
         *         MyBatis {@code #{...}} marker (see {@link Builder})
         */
        public Builder distinctOn(final String columnNames) {
            // An unclosed "/*" would silently turn DISTINCT ON (...) into a plain DISTINCT (or swallow the select list), so reject it.
            if (columnNames != null && QueryUtil.hasUnterminatedBlockComment(columnNames)) {
                throw new IllegalArgumentException("columnNames must not contain " + unterminatedBlockCommentDefect(columnNames) + ": " + columnNames);
            }

            // Comment-only or Unicode-space-only text ("-- x", "/* x */", "-- Keep comments\n/* x */", "\u00A0") is treated like
            // blank text, as AbstractQueryBuilder.distinctOn does; otherwise it would render the invalid "DISTINCT ON ()".
            selectModifier = !QueryUtil.hasSqlTokenOutsideComments(columnNames) ? SK.DISTINCT
                    : SK.DISTINCT + " ON (" + QueryUtil.terminateLineComment(columnNames) + ")";

            return this;
        }

        /**
         * Sets the DISTINCTROW modifier for the query.
         * DISTINCTROW is similar to DISTINCT but may have database-specific behavior.
         * Like {@link #distinct()}, the modifier is applied to the current {@code SELECT}
         * when this criteria is appended to a {@code SqlBuilder}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .distinctRow()
         *     .where(Filters.equal("active", true))
         *     .build();
         * c.selectModifier();   // returns "DISTINCTROW"
         * }</pre>
         *
         * @return this Builder instance for method chaining
         */
        public Builder distinctRow() {
            selectModifier = SK.DISTINCTROW;

            return this;
        }

        /**
         * Sets a custom SELECT modifier.
         * This allows for database-specific modifiers not covered by other methods.
         * Leading and trailing ASCII controls, whitespace and Unicode spaces are stripped. An empty
         * result clears the modifier. For example,
         * {@code selectModifier(" DISTINCT ")} is equivalent to {@link #distinct()} (same rendered SQL,
         * same {@code equals}/{@code hashCode}). Internal spacing is preserved.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.builder().selectModifier("SQL_CALC_FOUND_ROWS").build().selectModifier();
         * // returns "SQL_CALC_FOUND_ROWS"
         *
         * // Surrounding whitespace is stripped.
         * Criteria.builder().selectModifier("  DISTINCT  ").build().selectModifier();  // returns "DISTINCT"
         *
         * // Passing null (or an empty/blank string) clears any previously set modifier.
         * Criteria.builder().selectModifier(null).build().selectModifier();   // returns null
         * }</pre>
         *
         * @param selectModifier the custom SELECT modifier; {@code null}, empty, or blank means no modifier,
         *                       and any surrounding whitespace is stripped
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code selectModifier} contains an unterminated block comment or an ambiguous
         *         MyBatis {@code #{...}} marker (see {@link Builder}), which would swallow or corrupt every clause rendered after it
         */
        public Builder selectModifier(final String selectModifier) {
            this.selectModifier = normalizeSelectModifier(selectModifier);

            return this;
        }

        /**
         * Clears any previously configured SELECT modifier ({@code DISTINCT}, {@code DISTINCTROW},
         * {@code DISTINCT ON (...)}, or custom modifier). Equivalent to {@code selectModifier(null)}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder().distinct().where(Filters.eq("active", true)).build()
         *     .toBuilder().clearSelectModifier().build();
         * c.selectModifier();   // returns null
         * }</pre>
         *
         * @return this Builder instance for method chaining
         */
        public Builder clearSelectModifier() {
            this.selectModifier = null;

            return this;
        }

        /**
         * Adds JOIN clauses to this criteria.
         * Multiple joins can be added in a single call.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .join(
         *         new LeftJoin("orders", new On("users.id", "orders.user_id")),
         *         new InnerJoin("products", new On("orders.product_id", "products.id"))
         *     )
         *     .build();
         * c.joins().size();   // returns 2
         *
         * // Passing no joins is a no-op.
         * Criteria empty = Criteria.builder().join(new Join[0]).build();
         * empty.joins();      // returns [] (empty list)
         * }</pre>
         *
         * @param joins the JOIN clauses to add
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joins} is {@code null}, contains {@code null}, or contains
         *         a join whose operator is null or is not a JOIN operator, or whose entities or join condition are invalid
         */
        public Builder join(final Join... joins) {
            N.checkArgNotNull(joins, cs.joins);

            if (joins.length == 0) {
                return this;
            }

            if (joins.length == 1) {
                final Join join = joins[0];
                validateCriteriaCondition(join);
                conditions.add(join);
                return this;
            }

            final Join[] joinsCopy = joins.clone();

            for (final Join join : joinsCopy) {
                validateCriteriaCondition(join);
            }

            Collections.addAll(conditions, joinsCopy);

            return this;
        }

        /**
         * Adds JOIN clauses to this criteria.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * List<Join> joins = Arrays.asList(
         *     new LeftJoin("orders", new On("users.id", "orders.user_id")),
         *     new RightJoin("payments", new On("orders.id", "payments.order_id"))
         * );
         * Criteria c = Criteria.builder().join(joins).build();
         * c.joins().size();   // returns 2
         *
         * // An empty collection is a no-op.
         * Criteria empty = Criteria.builder().join(new ArrayList<Join>()).build();
         * empty.joins();      // returns [] (empty list)
         * }</pre>
         *
         * @param joins the collection of JOIN clauses to add (a collection of a {@link Join} subtype, such as a
         *              {@code List<LeftJoin>}, is accepted)
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joins} is {@code null}, contains {@code null}, or contains
         *         a join whose operator is null or is not a JOIN operator, or whose entities or join condition are invalid
         */
        public Builder join(final Collection<? extends Join> joins) {
            N.checkArgNotNull(joins, cs.joins);

            // Read all entries before an overridden operator() can change the caller's list.
            final Object[] snapshot = joins.toArray();
            for (final Object elem : snapshot) {
                N.checkArgNotNull(elem, cs.condition);
                if (!(elem instanceof final Join join)) {
                    throw new IllegalArgumentException("Expected Join element in joins, but was: " + elem.getClass().getName());
                }
                validateCriteriaCondition(join);
            }

            for (final Object elem : snapshot) {
                conditions.add((Join) elem);
            }

            return this;
        }

        /**
         * Adds a plain JOIN (no explicit type keyword) with a condition to this criteria.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria criteria = Criteria.builder()
         *     .join("orders", new On("users.id", "orders.user_id"))
         *     .where(Filters.equal("users.status", "active"))
         *     .build();
         * // SQL: JOIN orders ON users.id = orders.user_id WHERE users.status = 'active'
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @param joinCondition the join condition (must not be {@code null}); an {@link On}/{@link Using} connector or a plain predicate
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment,
         *                                  or contains a top-level {@code ON}/{@code USING} connector, if {@code joinCondition}
         *                                  is {@code null} (qualified joins require an ON/USING predicate), or if
         *                                  {@code joinCondition} is or contains a {@link Criteria}, a {@code null} operator, a SQL clause,
         *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested
         *                                  {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
         *                                  operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
         *                                  a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
         */
        public Builder join(final String joinEntity, final Condition joinCondition) {
            conditions.add(new Join(joinEntity, joinCondition));

            return this;
        }

        /**
         * Adds a plain JOIN (no explicit type keyword) with multiple entities and a condition to this criteria.
         * Multiple entities are combined as a parenthesized {@code CROSS JOIN} tree; a single entity is rendered bare.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Collection<String> tables = Arrays.asList("orders", "order_items");
         * Criteria c = Criteria.builder()
         *     .join(tables, new On("id", "order_id"))
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " JOIN (orders CROSS JOIN order_items) ON id = order_id"
         *
         * // A single-element collection is rendered without parentheses.
         * Criteria c2 = Criteria.builder().join(Arrays.asList("orders"), new On("a", "b")).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " JOIN orders ON a = b"
         * }</pre>
         *
         * @param joinEntities the collection of tables/entities to join
         * @param joinCondition the join condition (must not be {@code null}); an {@link On}/{@link Using} connector or a plain predicate
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, contains
         *                                  {@code null}, empty, blank, or comment-only elements, an element containing an unterminated block comment, or an
         *                                  element containing a top-level {@code ON}/{@code USING} connector, if {@code joinCondition} is {@code null}
         *                                  (qualified joins require an ON/USING predicate), or if {@code joinCondition} is or contains a
         *                                  {@link Criteria}, a {@code null} operator, a SQL clause, an {@link SqlExpression} whose text begins
         *                                  with {@code ON} or {@code USING}, a nested {@code ON}/{@code USING} connector, an
         *                                  {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one,
         *                                  such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
         *                                  or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
         */
        public Builder join(final Collection<String> joinEntities, final Condition joinCondition) {
            conditions.add(new Join(joinEntities, joinCondition));

            return this;
        }

        /**
         * Adds an INNER JOIN with a condition to this criteria.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .innerJoin("orders", Filters.on("users.id", "orders.user_id"))
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " INNER JOIN orders ON users.id = orders.user_id"
         *
         * // The ON value is treated as a property reference, so it is rendered unquoted.
         * Criteria c2 = Criteria.builder().innerJoin("orders", Filters.on("a", "b")).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " INNER JOIN orders ON a = b"
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @param joinCondition the join condition (must not be {@code null}); an {@link On}/{@link Using} connector or a plain predicate
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment,
         *                                  or contains a top-level {@code ON}/{@code USING} connector, if {@code joinCondition}
         *                                  is {@code null} (qualified joins require an ON/USING predicate), or if
         *                                  {@code joinCondition} is or contains a {@link Criteria}, a {@code null} operator, a SQL clause,
         *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested
         *                                  {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
         *                                  operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
         *                                  a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
         */
        public Builder innerJoin(final String joinEntity, final Condition joinCondition) {
            conditions.add(new InnerJoin(joinEntity, joinCondition));

            return this;
        }

        /**
         * Adds an INNER JOIN with multiple entities and a condition.
         * Multiple entities are combined as a parenthesized {@code CROSS JOIN} tree; a single entity is rendered bare.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .innerJoin(Arrays.asList("orders", "order_items"), Filters.on("id", "order_id"))
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " INNER JOIN (orders CROSS JOIN order_items) ON id = order_id"
         *
         * // A single-element collection is rendered without parentheses.
         * Criteria c2 = Criteria.builder().innerJoin(Arrays.asList("orders"), Filters.on("a", "b")).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " INNER JOIN orders ON a = b"
         * }</pre>
         *
         * @param joinEntities the collection of tables/entities to join
         * @param joinCondition the join condition (must not be {@code null}); an {@link On}/{@link Using} connector or a plain predicate
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, contains
         *                                  {@code null}, empty, blank, or comment-only elements, an element containing an unterminated block comment, or an
         *                                  element containing a top-level {@code ON}/{@code USING} connector, if {@code joinCondition} is {@code null}
         *                                  (qualified joins require an ON/USING predicate), or if {@code joinCondition} is or contains a
         *                                  {@link Criteria}, a {@code null} operator, a SQL clause, an {@link SqlExpression} whose text begins
         *                                  with {@code ON} or {@code USING}, a nested {@code ON}/{@code USING} connector, an
         *                                  {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one,
         *                                  such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
         *                                  or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
         */
        public Builder innerJoin(final Collection<String> joinEntities, final Condition joinCondition) {
            conditions.add(new InnerJoin(joinEntities, joinCondition));

            return this;
        }

        /**
         * Adds a LEFT JOIN with a condition to this criteria.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .leftJoin("orders", Filters.on("users.id", "orders.user_id"))
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " LEFT JOIN orders ON users.id = orders.user_id"
         *
         * Criteria c2 = Criteria.builder().leftJoin("orders", Filters.on("a", "b")).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " LEFT JOIN orders ON a = b"
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @param joinCondition the join condition (must not be {@code null}); an {@link On}/{@link Using} connector or a plain predicate
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment,
         *                                  or contains a top-level {@code ON}/{@code USING} connector, if {@code joinCondition}
         *                                  is {@code null} (qualified joins require an ON/USING predicate), or if
         *                                  {@code joinCondition} is or contains a {@link Criteria}, a {@code null} operator, a SQL clause,
         *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested
         *                                  {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
         *                                  operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
         *                                  a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
         */
        public Builder leftJoin(final String joinEntity, final Condition joinCondition) {
            conditions.add(new LeftJoin(joinEntity, joinCondition));

            return this;
        }

        /**
         * Adds a LEFT JOIN with multiple entities and a condition.
         * Multiple entities are combined as a parenthesized {@code CROSS JOIN} tree; a single entity is rendered bare.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .leftJoin(Arrays.asList("orders", "items"), Filters.on("a", "b"))
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " LEFT JOIN (orders CROSS JOIN items) ON a = b"
         *
         * // A single-element collection is rendered without parentheses.
         * Criteria c2 = Criteria.builder().leftJoin(Arrays.asList("orders"), Filters.on("a", "b")).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " LEFT JOIN orders ON a = b"
         * }</pre>
         *
         * @param joinEntities the collection of tables/entities to join
         * @param joinCondition the join condition (must not be {@code null}); an {@link On}/{@link Using} connector or a plain predicate
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, contains
         *                                  {@code null}, empty, blank, or comment-only elements, an element containing an unterminated block comment, or an
         *                                  element containing a top-level {@code ON}/{@code USING} connector, if {@code joinCondition} is {@code null}
         *                                  (qualified joins require an ON/USING predicate), or if {@code joinCondition} is or contains a
         *                                  {@link Criteria}, a {@code null} operator, a SQL clause, an {@link SqlExpression} whose text begins
         *                                  with {@code ON} or {@code USING}, a nested {@code ON}/{@code USING} connector, an
         *                                  {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one,
         *                                  such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
         *                                  or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
         */
        public Builder leftJoin(final Collection<String> joinEntities, final Condition joinCondition) {
            conditions.add(new LeftJoin(joinEntities, joinCondition));

            return this;
        }

        /**
         * Adds a RIGHT JOIN with a condition to this criteria.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .rightJoin("orders", Filters.on("users.id", "orders.user_id"))
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " RIGHT JOIN orders ON users.id = orders.user_id"
         *
         * Criteria c2 = Criteria.builder().rightJoin("orders", Filters.on("a", "b")).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " RIGHT JOIN orders ON a = b"
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @param joinCondition the join condition (must not be {@code null}); an {@link On}/{@link Using} connector or a plain predicate
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment,
         *                                  or contains a top-level {@code ON}/{@code USING} connector, if {@code joinCondition}
         *                                  is {@code null} (qualified joins require an ON/USING predicate), or if
         *                                  {@code joinCondition} is or contains a {@link Criteria}, a {@code null} operator, a SQL clause,
         *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested
         *                                  {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
         *                                  operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
         *                                  a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
         */
        public Builder rightJoin(final String joinEntity, final Condition joinCondition) {
            conditions.add(new RightJoin(joinEntity, joinCondition));

            return this;
        }

        /**
         * Adds a RIGHT JOIN with multiple entities and a condition.
         * Multiple entities are combined as a parenthesized {@code CROSS JOIN} tree; a single entity is rendered bare.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .rightJoin(Arrays.asList("orders", "items"), Filters.on("a", "b"))
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " RIGHT JOIN (orders CROSS JOIN items) ON a = b"
         *
         * // A single-element collection is rendered without parentheses.
         * Criteria c2 = Criteria.builder().rightJoin(Arrays.asList("orders"), Filters.on("a", "b")).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " RIGHT JOIN orders ON a = b"
         * }</pre>
         *
         * @param joinEntities the collection of tables/entities to join
         * @param joinCondition the join condition (must not be {@code null}); an {@link On}/{@link Using} connector or a plain predicate
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, contains
         *                                  {@code null}, empty, blank, or comment-only elements, an element containing an unterminated block comment, or an
         *                                  element containing a top-level {@code ON}/{@code USING} connector, if {@code joinCondition} is {@code null}
         *                                  (qualified joins require an ON/USING predicate), or if {@code joinCondition} is or contains a
         *                                  {@link Criteria}, a {@code null} operator, a SQL clause, an {@link SqlExpression} whose text begins
         *                                  with {@code ON} or {@code USING}, a nested {@code ON}/{@code USING} connector, an
         *                                  {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one,
         *                                  such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
         *                                  or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
         */
        public Builder rightJoin(final Collection<String> joinEntities, final Condition joinCondition) {
            conditions.add(new RightJoin(joinEntities, joinCondition));

            return this;
        }

        /**
         * Adds a FULL JOIN with a condition to this criteria.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .fullJoin("orders", Filters.on("users.id", "orders.user_id"))
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " FULL JOIN orders ON users.id = orders.user_id"
         *
         * Criteria c2 = Criteria.builder().fullJoin("orders", Filters.on("a", "b")).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " FULL JOIN orders ON a = b"
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @param joinCondition the join condition (must not be {@code null}); an {@link On}/{@link Using} connector or a plain predicate
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment,
         *                                  or contains a top-level {@code ON}/{@code USING} connector, if {@code joinCondition}
         *                                  is {@code null} (qualified joins require an ON/USING predicate), or if
         *                                  {@code joinCondition} is or contains a {@link Criteria}, a {@code null} operator, a SQL clause,
         *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested
         *                                  {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
         *                                  operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
         *                                  a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
         */
        public Builder fullJoin(final String joinEntity, final Condition joinCondition) {
            conditions.add(new FullJoin(joinEntity, joinCondition));

            return this;
        }

        /**
         * Adds a FULL JOIN with multiple entities and a condition.
         * Multiple entities are combined as a parenthesized {@code CROSS JOIN} tree; a single entity is rendered bare.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .fullJoin(Arrays.asList("orders", "items"), Filters.on("a", "b"))
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " FULL JOIN (orders CROSS JOIN items) ON a = b"
         *
         * // A single-element collection is rendered without parentheses.
         * Criteria c2 = Criteria.builder().fullJoin(Arrays.asList("orders"), Filters.on("a", "b")).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " FULL JOIN orders ON a = b"
         * }</pre>
         *
         * @param joinEntities the collection of tables/entities to join
         * @param joinCondition the join condition (must not be {@code null}); an {@link On}/{@link Using} connector or a plain predicate
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, contains
         *                                  {@code null}, empty, blank, or comment-only elements, an element containing an unterminated block comment, or an
         *                                  element containing a top-level {@code ON}/{@code USING} connector, if {@code joinCondition} is {@code null}
         *                                  (qualified joins require an ON/USING predicate), or if {@code joinCondition} is or contains a
         *                                  {@link Criteria}, a {@code null} operator, a SQL clause, an {@link SqlExpression} whose text begins
         *                                  with {@code ON} or {@code USING}, a nested {@code ON}/{@code USING} connector, an
         *                                  {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one,
         *                                  such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
         *                                  or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
         */
        public Builder fullJoin(final Collection<String> joinEntities, final Condition joinCondition) {
            conditions.add(new FullJoin(joinEntities, joinCondition));

            return this;
        }

        /**
         * Adds a CROSS JOIN to this criteria.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder().crossJoin("colors").build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " CROSS JOIN colors"
         *
         * Criteria c2 = Criteria.builder().crossJoin("colors").where(Filters.eq("a", 1)).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " CROSS JOIN colors WHERE a = 1"
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment,
         *                                  or contains a top-level {@code ON}/{@code USING} connector
         */
        public Builder crossJoin(final String joinEntity) {
            conditions.add(new CrossJoin(joinEntity));

            return this;
        }

        /**
         * Adds a conditionless CROSS JOIN for multiple entities.
         * Multiple entities are combined as a parenthesized {@code CROSS JOIN} tree; a single entity is rendered bare.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder().crossJoin(Arrays.asList("colors", "sizes")).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " CROSS JOIN (colors CROSS JOIN sizes)"
         *
         * // A single-element collection is rendered without parentheses.
         * Criteria c2 = Criteria.builder().crossJoin(Arrays.asList("colors")).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " CROSS JOIN colors"
         * }</pre>
         *
         * @param joinEntities the collection of tables/entities to join
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, or contains {@code null}, empty, blank, or comment-only elements, an element
         *                                  containing an unterminated block comment, or an element containing a top-level {@code ON}/{@code USING} connector
         */
        public Builder crossJoin(final Collection<String> joinEntities) {
            conditions.add(new CrossJoin(joinEntities));

            return this;
        }

        /**
         * Adds a NATURAL JOIN to this criteria.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder().naturalJoin("employees").build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " NATURAL JOIN employees"
         *
         * Criteria c2 = Criteria.builder().naturalJoin("employees").where(Filters.eq("a", 1)).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " NATURAL JOIN employees WHERE a = 1"
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment,
         *                                  or contains a top-level {@code ON}/{@code USING} connector
         */
        public Builder naturalJoin(final String joinEntity) {
            conditions.add(new NaturalJoin(joinEntity));

            return this;
        }

        /**
         * Adds a conditionless NATURAL JOIN for multiple entities.
         * Multiple entities are combined as a parenthesized {@code CROSS JOIN} tree; a single entity is rendered bare.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder().naturalJoin(Arrays.asList("employees", "departments")).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " NATURAL JOIN (employees CROSS JOIN departments)"
         *
         * // A single-element collection is rendered without parentheses.
         * Criteria c2 = Criteria.builder().naturalJoin(Arrays.asList("employees")).build();
         * c2.toSql(NamingPolicy.NO_CHANGE);   // returns " NATURAL JOIN employees"
         * }</pre>
         *
         * @param joinEntities the collection of tables/entities to join
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, or contains {@code null}, empty, blank, or comment-only elements, an element
         *                                  containing an unterminated block comment, or an element containing a top-level {@code ON}/{@code USING} connector
         */
        public Builder naturalJoin(final Collection<String> joinEntities) {
            conditions.add(new NaturalJoin(joinEntities));

            return this;
        }

        /**
         * Sets or replaces the WHERE clause.
         * If a WHERE clause already exists, it will be replaced (to AND a predicate into the existing
         * WHERE clause instead, use {@link #add(Condition)}).
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .where(Filters.and(Filters.equal("status", "active"), Filters.greaterThan("age", 18)))
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " WHERE ((status = 'active') AND (age > 18))"
         *
         * // Edge cases:
         * Criteria.builder().where((Condition) null);   // throws IllegalArgumentException
         * Criteria.builder().where(new GroupBy("x"));   // throws IllegalArgumentException (wrong clause)
         * }</pre>
         *
         * @param condition the WHERE condition (must not be {@code null}); if its operator is already
         *             {@link Operator#WHERE} it is added directly, otherwise it is wrapped in a {@link Where}
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code condition} is {@code null}, is or contains a {@link Criteria},
         *                                  uses or contains {@code ON}/{@code USING}, is or contains a {@link SqlExpression} with no SQL tokens
         *                                  or an unterminated block comment or ambiguous MyBatis {@code #{...}} marker (see {@link Builder}),
         *                                  is or contains an {@code ANY}/{@code ALL}/{@code SOME}
         *                                  quantified operand, is or contains a standalone {@link SubQuery}, reports or contains a {@code null} operator,
         *                                  reports the {@code WHERE} operator without being a {@link Where}, or is or contains a clause condition
         *                                  with an operator other than {@code WHERE} (an {@link SqlExpression} whose literal
         *                                  begins with a clause keyword such as {@code WHERE} or {@code ORDER BY} counts as a
         *                                  clause condition and is rejected as well; pass only the predicate text)
         */
        public Builder where(final Condition condition) {
            N.checkArgNotNull(condition, cs.condition);

            final Operator op = condition.operator();
            validateClauseCondition(condition, op, Operator.WHERE, "where");

            if (op == Operator.WHERE) {
                addValidatedCondition(condition, op);
            } else if (condition.getClass() == SqlExpression.class) {
                // This exact SqlExpression instance already passed the clause validation above.
                addCondition(new Where(condition, true));
            } else {
                addCondition(new Where(condition));
            }

            return this;
        }

        /**
         * Sets or replaces the WHERE clause using a string expression.
         * Useful for complex conditions that are easier to express as SQL.
         * If a WHERE clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder().where("age > 18 AND status = 'active'").build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " WHERE age > 18 AND status = 'active'"
         *
         * // Edge cases:
         * Criteria.builder().where((String) null);   // throws IllegalArgumentException
         * Criteria.builder().where("");              // throws IllegalArgumentException
         * }</pre>
         *
         * @param expr the WHERE condition as a string (must not be {@code null}, empty, or blank)
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, contains an unterminated block comment
         *                                  or an ambiguous MyBatis {@code #{...}} marker (see {@link Builder}),
         *                                  or starts with a
         *                                  clause keyword (e.g. {@code WHERE}, {@code ORDER BY}, {@code GROUP BY},
         *                                  {@code HAVING}, {@code LIMIT}, a JOIN or set-operation keyword) or with an
         *                                  {@code ON}/{@code USING} connector — pass only the predicate text, without
         *                                  the clause keyword
         */
        public Builder where(final String expr) {
            if (isBlankOrControlOrSpace(expr)) {
                throw new IllegalArgumentException("'" + cs.expr + "' cannot be null or empty or blank");
            }

            // Delegate so a rejected text gets the same clause-specific diagnostic as where(Filters.expr(expr)).
            return where(Filters.expr(expr));
        }

        /**
         * Sets or replaces the GROUP BY clause with a single column in ascending order.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .groupByAsc("category");
         * // SQL: GROUP BY category ASC
         * }</pre>
         *
         * @param propOrColumnName the property or column name to group by ascending
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only,
         *                                  or contains an unterminated block comment or an empty comma-separated item at the top level
         */
        public Builder groupByAsc(final String propOrColumnName) {
            addCondition(Filters.groupByAsc(propOrColumnName));

            return this;
        }

        /**
         * Sets or replaces the GROUP BY clause with ascending order.
         * Convenience method that groups by all specified columns in ascending order.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .groupByAsc("category", "brand");
         * // SQL: GROUP BY category ASC, brand ASC
         * }</pre>
         *
         * @param propNames the property names to group by ascending
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder groupByAsc(final String... propNames) {
            addCondition(Filters.groupByAsc(propNames));

            return this;
        }

        /**
         * Sets or replaces the GROUP BY clause with ascending order.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * List<String> groupCols = Arrays.asList("category", "brand");
         * Criteria.Builder builder = Criteria.builder()
         *     .groupByAsc(groupCols);
         * // SQL: GROUP BY category ASC, brand ASC
         * }</pre>
         *
         * @param propNames the collection of property names to group by ascending
         *                  (use an ordered collection such as {@link List} or {@link java.util.LinkedHashSet}
         *                  to preserve the column order)
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields no elements,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder groupByAsc(final Collection<String> propNames) {
            return groupBy(propNames, SortDirection.ASC);
        }

        /**
         * Sets or replaces the GROUP BY clause with a single column in descending order.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .groupByDesc("sales");
         * // SQL: GROUP BY sales DESC
         * }</pre>
         *
         * @param propOrColumnName the property or column name to group by descending
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only,
         *                                  or contains an unterminated block comment or an empty comma-separated item at the top level
         */
        public Builder groupByDesc(final String propOrColumnName) {
            addCondition(Filters.groupByDesc(propOrColumnName));

            return this;
        }

        /**
         * Sets or replaces the GROUP BY clause with descending order.
         * Convenience method that groups by all specified columns in descending order.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .groupByDesc("sales", "region");
         * // SQL: GROUP BY sales DESC, region DESC
         * }</pre>
         *
         * @param propNames the property names to group by descending
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder groupByDesc(final String... propNames) {
            addCondition(Filters.groupByDesc(propNames));

            return this;
        }

        /**
         * Sets or replaces the GROUP BY clause with descending order.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * List<String> groupCols = Arrays.asList("sales", "region");
         * Criteria.Builder builder = Criteria.builder()
         *     .groupByDesc(groupCols);
         * // SQL: GROUP BY sales DESC, region DESC
         * }</pre>
         *
         * @param propNames the collection of property names to group by descending
         *                  (use an ordered collection such as {@link List} or {@link java.util.LinkedHashSet}
         *                  to preserve the column order)
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields no elements,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder groupByDesc(final Collection<String> propNames) {
            return groupBy(propNames, SortDirection.DESC);
        }

        /**
         * Sets or replaces the GROUP BY clause.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder().groupBy(Filters.expr("YEAR(order_date)")).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " GROUP BY YEAR(order_date)"
         *
         * Criteria.builder().groupBy((Condition) null);   // throws IllegalArgumentException
         * }</pre>
         *
         * @param condition the GROUP BY condition (must not be {@code null}); if its operator is already
         *             {@link Operator#GROUP_BY} it is added directly, otherwise it is wrapped in a {@link GroupBy}
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code condition} is {@code null}, is or contains a {@link Criteria},
         *                                  uses or contains {@code ON}/{@code USING}, is or contains a {@link SqlExpression} with no SQL tokens
         *                                  or an unterminated block comment or ambiguous MyBatis {@code #{...}} marker (see {@link Builder}),
         *                                  is or contains an {@code ANY}/{@code ALL}/{@code SOME}
         *                                  quantified operand, is or contains a standalone {@link SubQuery}, reports or contains a {@code null} operator,
         *                                  reports the {@code GROUP_BY} operator without being a {@link GroupBy}, or is or contains a clause condition
         *                                  with an operator other than {@code GROUP_BY} (an {@link SqlExpression} whose literal
         *                                  begins with a recognized clause such as {@code WHERE} or {@code ORDER BY} is rejected as well;
         *                                  pass only the grouping text). An empty {@link Junction} is
         *                                  accepted and renders its Boolean identity (for example {@code GROUP BY 1 = 1})
         */
        public Builder groupBy(final Condition condition) {
            N.checkArgNotNull(condition, cs.condition);

            final Operator op = condition.operator();
            validateClauseCondition(condition, op, Operator.GROUP_BY, "groupBy");

            if (op == Operator.GROUP_BY) {
                addValidatedCondition(condition, op);
            } else if (condition.getClass() == SqlExpression.class) {
                addCondition(new GroupBy(condition, true));
            } else {
                addCondition(new GroupBy(condition));
            }

            return this;
        }

        /**
         * Sets or replaces the GROUP BY clause with property names.
         * Groups results by the specified columns (no explicit sort direction is emitted).
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .groupBy("department", "location", "role");
         * // SQL: GROUP BY department, location, role
         * }</pre>
         *
         * @param propNames the property names to group by
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder groupBy(final String... propNames) {
            addCondition(new GroupBy(propNames));

            return this;
        }

        /**
         * Sets or replaces the GROUP BY clause with a property and sort direction.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .groupBy("total_sales", SortDirection.DESC);
         * // SQL: GROUP BY total_sales DESC
         * }</pre>
         *
         * @param propName the property name to group by
         * @param direction the sort direction
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, or comment-only,
         *                                  if it contains an unterminated block comment or an empty comma-separated item at the top level,
         *                                  or if {@code direction} is {@code null}
         */
        public Builder groupBy(final String propName, final SortDirection direction) {
            addCondition(new GroupBy(propName, direction));

            return this;
        }

        /**
         * Sets or replaces the GROUP BY clause with two properties and their sort directions.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .groupBy("year", SortDirection.DESC, "month", SortDirection.ASC);
         * // SQL: GROUP BY year DESC, month ASC
         * }</pre>
         *
         * @param propName1 the first property name to group by
         * @param direction1 the sort direction for the first property
         * @param propName2 the second property name to group by
         * @param direction2 the sort direction for the second property
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment, an empty comma-separated item at the top level, a leading SQL clause or
         *                                  join connector, or a MySQL executable comment hiding a delimiter,
         *                                  if a direction is {@code null}, or if names repeat after stripping surrounding whitespace
         *                                  and control padding. Pairs are validated and checked for duplicates incrementally in
         *                                  signature order using case-sensitive comparison (for example, {@code "a"} and {@code " a"} match)
         */
        public Builder groupBy(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2) {
            addCondition(GroupBy.of(propName1, direction1, propName2, direction2));

            return this;
        }

        /**
         * Sets or replaces the GROUP BY clause with three properties and their sort directions.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .groupBy("country", SortDirection.ASC, "state", SortDirection.ASC, "city", SortDirection.DESC);
         * // SQL: GROUP BY country ASC, state ASC, city DESC
         * }</pre>
         *
         * @param propName1 the first property name to group by
         * @param direction1 the sort direction for the first property
         * @param propName2 the second property name to group by
         * @param direction2 the sort direction for the second property
         * @param propName3 the third property name to group by
         * @param direction3 the sort direction for the third property
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment, an empty comma-separated item at the top level, a leading SQL clause or
         *                                  join connector, or a MySQL executable comment hiding a delimiter,
         *                                  if a direction is {@code null}, or if names repeat after stripping surrounding whitespace
         *                                  and control padding. Pairs are validated and checked for duplicates incrementally in
         *                                  signature order using case-sensitive comparison (for example, {@code "a"} and {@code " a"} match)
         */
        public Builder groupBy(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2,
                final String propName3, final SortDirection direction3) {
            addCondition(GroupBy.of(propName1, direction1, propName2, direction2, propName3, direction3));

            return this;
        }

        /**
         * Sets or replaces the GROUP BY clause with multiple properties.
         * Groups results by the specified columns (no explicit sort direction is emitted).
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * List<String> groupCols = Arrays.asList("region", "product_type");
         * Criteria c = Criteria.builder().groupBy(groupCols).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " GROUP BY region, product_type"
         *
         * Criteria.builder().groupBy((Collection<String>) null);   // throws IllegalArgumentException
         * }</pre>
         *
         * @param propNames the collection of property names to group by
         *                  (use an ordered collection such as {@link List} or {@link java.util.LinkedHashSet}
         *                  to preserve the column order; must not be {@code null} or empty)
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields no elements,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder groupBy(final Collection<String> propNames) {
            addCondition(new GroupBy(propNames));

            return this;
        }

        /**
         * Sets or replaces the GROUP BY clause with multiple properties and sort direction.
         * All properties will use the same sort direction.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * List<String> groupCols = Arrays.asList("category", "brand");
         * Criteria.Builder builder = Criteria.builder()
         *     .groupBy(groupCols, SortDirection.DESC);
         * // SQL: GROUP BY category DESC, brand DESC
         * }</pre>
         *
         * @param propNames the collection of property names to group by
         *                  (use an ordered collection such as {@link List} or {@link java.util.LinkedHashSet}
         *                  to preserve the column order)
         * @param direction the sort direction for all properties
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields no elements,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  if names repeat after stripping surrounding whitespace and control padding,
         *                                  or if {@code direction} is {@code null}
         */
        public Builder groupBy(final Collection<String> propNames, final SortDirection direction) {
            addCondition(new GroupBy(propNames, direction));

            return this;
        }

        /**
         * Sets or replaces the GROUP BY clause with custom sort directions per property.
         * The map should be a LinkedHashMap to preserve order.
         * If a GROUP BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Map<String, SortDirection> grouping = new LinkedHashMap<>();
         * grouping.put("department", SortDirection.ASC);
         * grouping.put("salary_range", SortDirection.DESC);
         * grouping.put("years_experience", SortDirection.DESC);
         * Criteria.Builder builder = Criteria.builder()
         *     .groupBy(grouping);
         * // SQL: GROUP BY department ASC, salary_range DESC, years_experience DESC
         * }</pre>
         *
         * @param groupings a map of property names to sort directions
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code groupings} is {@code null}, yields no entries, or contains a null entry or direction,
         *                                  if a key is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if keys match after stripping surrounding whitespace and control padding
         *                                  (such as {@code "a"} and {@code " a"})
         */
        public Builder groupBy(final Map<String, SortDirection> groupings) {
            addCondition(new GroupBy(groupings));

            return this;
        }

        /**
         * Sets or replaces the HAVING clause.
         * HAVING is used to filter grouped results after GROUP BY.
         * If a HAVING clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .groupBy("department")
         *     .having(Filters.and(Filters.greaterThan("COUNT(*)", 10), Filters.lessThan("AVG(salary)", 100000)))
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);
         * // returns " GROUP BY department HAVING ((COUNT(*) > 10) AND (AVG(salary) < 100000))"
         *
         * Criteria.builder().having((Condition) null);   // throws IllegalArgumentException
         * }</pre>
         *
         * @param condition the HAVING condition (must not be {@code null}); if its operator is already
         *             {@link Operator#HAVING} it is added directly, otherwise it is wrapped in a {@link Having}
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code condition} is {@code null}, is or contains a {@link Criteria},
         *                                  uses or contains {@code ON}/{@code USING}, is or contains a {@link SqlExpression} with no SQL tokens
         *                                  or an unterminated block comment or ambiguous MyBatis {@code #{...}} marker (see {@link Builder}),
         *                                  is or contains an {@code ANY}/{@code ALL}/{@code SOME}
         *                                  quantified operand, is or contains a standalone {@link SubQuery}, reports or contains a {@code null} operator,
         *                                  reports the {@code HAVING} operator without being a {@link Having}, or is or contains a clause condition
         *                                  with an operator other than {@code HAVING} (an {@link SqlExpression} whose literal
         *                                  begins with a recognized clause such as {@code WHERE} or {@code ORDER BY} is rejected as well;
         *                                  pass only the predicate text)
         */
        public Builder having(final Condition condition) {
            N.checkArgNotNull(condition, cs.condition);

            final Operator op = condition.operator();
            validateClauseCondition(condition, op, Operator.HAVING, "having");

            if (op == Operator.HAVING) {
                addValidatedCondition(condition, op);
            } else if (condition.getClass() == SqlExpression.class) {
                addCondition(new Having(condition, true));
            } else {
                addCondition(new Having(condition));
            }

            return this;
        }

        /**
         * Sets or replaces the HAVING clause using a string expression.
         * Useful for aggregate function conditions.
         * If a HAVING clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .groupBy("product_category")
         *     .having("SUM(revenue) > 10000 AND COUNT(*) > 5")
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);
         * // returns " GROUP BY product_category HAVING SUM(revenue) > 10000 AND COUNT(*) > 5"
         *
         * Criteria.builder().having("");   // throws IllegalArgumentException
         * }</pre>
         *
         * @param expr the HAVING condition as a string (must not be {@code null}, empty, or blank)
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, contains an unterminated block comment
         *                                  or an ambiguous MyBatis {@code #{...}} marker (see {@link Builder}),
         *                                  or starts with a
         *                                  clause keyword (e.g. {@code WHERE}, {@code ORDER BY}, {@code GROUP BY},
         *                                  {@code HAVING}, {@code LIMIT}, a JOIN or set-operation keyword) or with an
         *                                  {@code ON}/{@code USING} connector — pass only the predicate text, without
         *                                  the clause keyword
         */
        public Builder having(final String expr) {
            if (isBlankOrControlOrSpace(expr)) {
                throw new IllegalArgumentException("'" + cs.expr + "' cannot be null or empty or blank");
            }

            // Delegate so a rejected text gets the same clause-specific diagnostic as having(Filters.expr(expr)).
            return having(Filters.expr(expr));
        }

        /**
         * Sets or replaces the ORDER BY clause with a single column in ascending order.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .orderByAsc("lastName");
         * // SQL: ORDER BY lastName ASC
         * }</pre>
         *
         * @param propOrColumnName the property or column name to order by ascending
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only,
         *                                  or contains an unterminated block comment or an empty comma-separated item at the top level
         */
        public Builder orderByAsc(final String propOrColumnName) {
            addCondition(Filters.orderByAsc(propOrColumnName));

            return this;
        }

        /**
         * Sets or replaces the ORDER BY clause with ascending order.
         * Convenience method that sorts all specified columns in ascending order.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .orderByAsc("lastName", "firstName", "middleName");
         * // SQL: ORDER BY lastName ASC, firstName ASC, middleName ASC
         * }</pre>
         *
         * @param propNames the property names to order by ascending
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder orderByAsc(final String... propNames) {
            addCondition(Filters.orderByAsc(propNames));

            return this;
        }

        /**
         * Sets or replaces the ORDER BY clause with ascending order.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * List<String> sortCols = Arrays.asList("country", "state", "city");
         * Criteria.Builder builder = Criteria.builder()
         *     .orderByAsc(sortCols);
         * // SQL: ORDER BY country ASC, state ASC, city ASC
         * }</pre>
         *
         * @param propNames the collection of property names to order by ascending
         *                  (use an ordered collection such as {@link List} or {@link java.util.LinkedHashSet}
         *                  to preserve the column order)
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields no elements,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder orderByAsc(final Collection<String> propNames) {
            return orderBy(propNames, SortDirection.ASC);
        }

        /**
         * Sets or replaces the ORDER BY clause with a single column in descending order.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .orderByDesc("score");
         * // SQL: ORDER BY score DESC
         * }</pre>
         *
         * @param propOrColumnName the property or column name to order by descending
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only,
         *                                  or contains an unterminated block comment or an empty comma-separated item at the top level
         */
        public Builder orderByDesc(final String propOrColumnName) {
            addCondition(Filters.orderByDesc(propOrColumnName));

            return this;
        }

        /**
         * Sets or replaces the ORDER BY clause with descending order.
         * Convenience method that sorts all specified columns in descending order.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .orderByDesc("score", "createdDate");
         * // SQL: ORDER BY score DESC, createdDate DESC
         * }</pre>
         *
         * @param propNames the property names to order by descending
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder orderByDesc(final String... propNames) {
            addCondition(Filters.orderByDesc(propNames));

            return this;
        }

        /**
         * Sets or replaces the ORDER BY clause with descending order.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * List<String> sortCols = Arrays.asList("revenue", "profit");
         * Criteria.Builder builder = Criteria.builder()
         *     .orderByDesc(sortCols);
         * // SQL: ORDER BY revenue DESC, profit DESC
         * }</pre>
         *
         * @param propNames the collection of property names to order by descending
         *                  (use an ordered collection such as {@link List} or {@link java.util.LinkedHashSet}
         *                  to preserve the column order)
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields no elements,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder orderByDesc(final Collection<String> propNames) {
            return orderBy(propNames, SortDirection.DESC);
        }

        /**
         * Sets or replaces the ORDER BY clause.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder().orderBy(Filters.expr("created_date DESC")).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " ORDER BY created_date DESC"
         *
         * Criteria.builder().orderBy((Condition) null);   // throws IllegalArgumentException
         * }</pre>
         *
         * @param condition the ORDER BY condition (must not be {@code null}); if its operator is already
         *             {@link Operator#ORDER_BY} it is added directly, otherwise it is wrapped in an {@link OrderBy}
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code condition} is {@code null}, is or contains a {@link Criteria},
         *                                  uses or contains {@code ON}/{@code USING}, is or contains a {@link SqlExpression} with no SQL tokens
         *                                  or an unterminated block comment or ambiguous MyBatis {@code #{...}} marker (see {@link Builder}),
         *                                  is or contains an {@code ANY}/{@code ALL}/{@code SOME}
         *                                  quantified operand, is or contains a standalone {@link SubQuery}, reports or contains a {@code null} operator,
         *                                  reports the {@code ORDER_BY} operator without being an {@link OrderBy}, or is or contains a clause condition
         *                                  with an operator other than {@code ORDER_BY} (an {@link SqlExpression} whose literal
         *                                  begins with a recognized clause such as {@code WHERE} or {@code ORDER BY} is rejected as well;
         *                                  pass only the ordering text). An empty {@link Junction} is
         *                                  accepted and renders its Boolean identity (for example {@code ORDER BY 1 = 0})
         */
        public Builder orderBy(final Condition condition) {
            N.checkArgNotNull(condition, cs.condition);

            final Operator op = condition.operator();
            validateClauseCondition(condition, op, Operator.ORDER_BY, "orderBy");

            if (op == Operator.ORDER_BY) {
                addValidatedCondition(condition, op);
            } else if (condition.getClass() == SqlExpression.class) {
                addCondition(new OrderBy(condition, true));
            } else {
                addCondition(new OrderBy(condition));
            }

            return this;
        }

        /**
         * Sets or replaces the ORDER BY clause with property names.
         * Orders by the specified columns using the default (ascending) direction; no explicit
         * {@code ASC} keyword is emitted.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .orderBy("department", "lastName", "firstName");
         * // SQL: ORDER BY department, lastName, firstName
         * }</pre>
         *
         * @param propNames the property names to order by
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder orderBy(final String... propNames) {
            addCondition(new OrderBy(propNames));

            return this;
        }

        /**
         * Sets or replaces the ORDER BY clause with a property and sort direction.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .orderBy("createdDate", SortDirection.DESC);
         * // SQL: ORDER BY createdDate DESC
         * }</pre>
         *
         * @param propName the property name to order by
         * @param direction the sort direction
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, or comment-only,
         *                                  if it contains an unterminated block comment or an empty comma-separated item at the top level,
         *                                  or if {@code direction} is {@code null}
         */
        public Builder orderBy(final String propName, final SortDirection direction) {
            addCondition(new OrderBy(propName, direction));

            return this;
        }

        /**
         * Sets or replaces the ORDER BY clause with two properties and their sort directions.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .orderBy("priority", SortDirection.DESC, "createdDate", SortDirection.ASC);
         * // SQL: ORDER BY priority DESC, createdDate ASC
         * }</pre>
         *
         * @param propName1 the first property name to order by
         * @param direction1 the sort direction for the first property
         * @param propName2 the second property name to order by
         * @param direction2 the sort direction for the second property
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment, an empty comma-separated item at the top level, a leading SQL clause or
         *                                  join connector, or a MySQL executable comment hiding a delimiter,
         *                                  if a direction is {@code null}, or if names repeat after stripping surrounding whitespace
         *                                  and control padding. Pairs are validated and checked for duplicates incrementally in
         *                                  signature order using case-sensitive comparison (for example, {@code "a"} and {@code " a"} match)
         */
        public Builder orderBy(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2) {
            addCondition(OrderBy.of(propName1, direction1, propName2, direction2));

            return this;
        }

        /**
         * Sets or replaces the ORDER BY clause with three properties and their sort directions.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.Builder builder = Criteria.builder()
         *     .orderBy("category", SortDirection.ASC, "price", SortDirection.DESC, "name", SortDirection.ASC);
         * // SQL: ORDER BY category ASC, price DESC, name ASC
         * }</pre>
         *
         * @param propName1 the first property name to order by
         * @param direction1 the sort direction for the first property
         * @param propName2 the second property name to order by
         * @param direction2 the sort direction for the second property
         * @param propName3 the third property name to order by
         * @param direction3 the sort direction for the third property
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment, an empty comma-separated item at the top level, a leading SQL clause or
         *                                  join connector, or a MySQL executable comment hiding a delimiter,
         *                                  if a direction is {@code null}, or if names repeat after stripping surrounding whitespace
         *                                  and control padding. Pairs are validated and checked for duplicates incrementally in
         *                                  signature order using case-sensitive comparison (for example, {@code "a"} and {@code " a"} match)
         */
        public Builder orderBy(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2,
                final String propName3, final SortDirection direction3) {
            addCondition(OrderBy.of(propName1, direction1, propName2, direction2, propName3, direction3));

            return this;
        }

        /**
         * Sets or replaces the ORDER BY clause with multiple properties.
         * Orders by the specified columns using the default (ascending) direction; no explicit
         * {@code ASC} keyword is emitted.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * List<String> sortCols = Arrays.asList("country", "state", "city");
         * Criteria c = Criteria.builder().orderBy(sortCols).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " ORDER BY country, state, city"
         *
         * Criteria.builder().orderBy((Collection<String>) null);   // throws IllegalArgumentException
         * }</pre>
         *
         * @param propNames the collection of property names to order by
         *                  (use an ordered collection such as {@link List} or {@link java.util.LinkedHashSet}
         *                  to preserve the column order; must not be {@code null} or empty)
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields no elements,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if names repeat after stripping surrounding whitespace and control padding
         */
        public Builder orderBy(final Collection<String> propNames) {
            addCondition(new OrderBy(propNames));

            return this;
        }

        /**
         * Sets or replaces the ORDER BY clause with multiple properties and sort direction.
         * All properties will use the same sort direction.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * List<String> sortCols = Arrays.asList("score", "rating");
         * Criteria.Builder builder = Criteria.builder()
         *     .orderBy(sortCols, SortDirection.DESC);
         * // SQL: ORDER BY score DESC, rating DESC
         * }</pre>
         *
         * @param propNames the collection of property names to order by
         *                  (use an ordered collection such as {@link List} or {@link java.util.LinkedHashSet}
         *                  to preserve the column order)
         * @param direction the sort direction for all properties
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields no elements,
         *                                  if a name is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  if names repeat after stripping surrounding whitespace and control padding,
         *                                  or if {@code direction} is {@code null}
         */
        public Builder orderBy(final Collection<String> propNames, final SortDirection direction) {
            addCondition(new OrderBy(propNames, direction));

            return this;
        }

        /**
         * Sets or replaces the ORDER BY clause with custom sort directions per property.
         * The map should be a LinkedHashMap to preserve order.
         * If an ORDER BY clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Map<String, SortDirection> ordering = new LinkedHashMap<>();
         * ordering.put("priority", SortDirection.DESC);
         * ordering.put("createdDate", SortDirection.DESC);
         * ordering.put("name", SortDirection.ASC);
         * Criteria.Builder builder = Criteria.builder()
         *     .orderBy(ordering);
         * // SQL: ORDER BY priority DESC, createdDate DESC, name ASC
         * }</pre>
         *
         * @param orders a map of property names to sort directions
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code orders} is {@code null}, yields no entries, or contains a null entry or direction,
         *                                  if a key is {@code null}, empty, blank, or comment-only, or contains an unterminated
         *                                  block comment or an empty comma-separated item at the top level,
         *                                  or if keys match after stripping surrounding whitespace and control padding
         *                                  (such as {@code "a"} and {@code " a"})
         */
        public Builder orderBy(final Map<String, SortDirection> orders) {
            addCondition(new OrderBy(orders));

            return this;
        }

        /**
         * Sets or replaces the LIMIT clause.
         * If a LIMIT clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder().limit(Filters.limit(100)).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " LIMIT 100"
         *
         * Criteria.builder().limit((Limit) null);   // throws IllegalArgumentException
         * }</pre>
         *
         * @param limit the LIMIT condition (must not be {@code null}); its operator must be
         *             {@link Operator#LIMIT}, as supplied by the public {@link Limit} constructors
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code limit} is {@code null}, does not report the LIMIT operator,
        *         or has an invalid/uninitialized operand or a missing {@link Limit#countLiteral() count literal}
         */
        public Builder limit(final Limit limit) {
            N.checkArgNotNull(limit, cs.limit);

            addValidatedCondition(limit);

            return this;
        }

        /**
         * Sets or replaces the LIMIT clause with a count.
         * Limits the number of rows returned by the query.
         * If a LIMIT clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria criteria = Criteria.builder()
         *     .where(Filters.equal("status", "active"))
         *     .limit(10)
         *     .build();
         * // SQL: WHERE status = 'active' LIMIT 10
         * }</pre>
         *
         * @param count the maximum number of results to return
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code count} is negative
         */
        public Builder limit(final int count) {
            addCondition(Filters.limit(count));

            return this;
        }

        /**
         * Sets or replaces the LIMIT clause with count and offset.
         * Used for pagination — returns up to {@code count} rows, skipping {@code offset} rows.
         * If a LIMIT clause already exists, it will be replaced.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * // Page 3 with 20 items per page (take 20, skip 40)
         * Criteria criteria = Criteria.builder()
         *     .orderBy("id")
         *     .limit(20, 40)
         *     .build();
         * // SQL: ORDER BY id LIMIT 20 OFFSET 40
         * }</pre>
         *
         * @param count the maximum number of results to return
         * @param offset the number of rows to skip
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code count} or {@code offset} is negative
         */
        public Builder limit(final int count, final int offset) {
            addCondition(Filters.limit(count, offset));

            return this;
        }

        /**
         * Sets or replaces the LIMIT clause using a string expression.
         * The expression is formatted (whitespace collapsed, keywords upper-cased) and validated against the
         * accepted limit grammar; see {@link Limit#Limit(String)}.
         * If a LIMIT clause already exists, it will be replaced.
         * When rendered by a SQL builder, the parsed count/offset is re-emitted in that builder dialect's
         * pagination syntax whichever accepted form was passed (for example
         * {@code OFFSET m ROWS FETCH NEXT n ROWS ONLY} on Oracle, DB2 or SQL Server, {@code LIMIT n OFFSET m}
         * elsewhere); an expression whose numbers exceed the {@code int} range is re-rendered only when it is a
         * generic {@code LIMIT count [OFFSET offset]} or MySQL {@code LIMIT offset, count} form (SQL Server builders
         * also normalize such a {@code FETCH}-form expression, and MySQL, MariaDB and SQLite builders, which have no
         * {@code FETCH} clause, render it as {@code LIMIT count [OFFSET offset]}); any other out-of-range form is emitted as written.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder().limit("10 OFFSET 20").build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " LIMIT 10 OFFSET 20"
         *
         * // Placeholders are not accepted: each count or offset must be a non-negative integer literal.
         * Criteria.builder().limit("? OFFSET ?");   // throws IllegalArgumentException
         * }</pre>
         *
         * @param expr the LIMIT expression as a string (must not be {@code null}, empty, or blank)
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, not an accepted limit form,
         *                                  or contains a placeholder
         */
        public Builder limit(final String expr) {
            if (isBlankOrControlOrSpace(expr)) {
                throw new IllegalArgumentException("'" + cs.expr + "' cannot be null or empty or blank");
            }

            addCondition(Filters.limit(expr));

            return this;
        }

        /**
         * Adds a UNION operation with a subquery.
         * UNION combines results and removes duplicates.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * SubQuery archivedUsers = Filters.subQuery("SELECT * FROM archived_users WHERE active = true");
         * Criteria c = Criteria.builder()
         *     .where(Filters.equal("status", "active"))
         *     .union(archivedUsers)
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);
         * // returns " WHERE status = 'active' UNION SELECT * FROM archived_users WHERE active = true"
         *
         * c.setOperations().size();   // returns 1 (further set-operation calls accumulate in order)
         * }</pre>
         *
         * @param subQuery the subquery to union with (must not be {@code null})
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code subQuery} is {@code null} or reports a {@code null} operator
         */
        public Builder union(final SubQuery subQuery) {
            conditions.add(new Union(subQuery));

            return this;
        }

        /**
         * Adds a UNION ALL operation with a subquery.
         * UNION ALL combines results and keeps duplicates.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * SubQuery pendingOrders = Filters.subQuery("SELECT * FROM pending_orders");
         * Criteria c = Criteria.builder()
         *     .where(Filters.equal("status", "completed"))
         *     .unionAll(pendingOrders)
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);
         * // returns " WHERE status = 'completed' UNION ALL SELECT * FROM pending_orders"
         * }</pre>
         *
         * @param subQuery the subquery to union with (must not be {@code null})
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code subQuery} is {@code null} or reports a {@code null} operator
         */
        public Builder unionAll(final SubQuery subQuery) {
            conditions.add(new UnionAll(subQuery));

            return this;
        }

        /**
         * Adds an INTERSECT operation with a subquery.
         * INTERSECT returns only rows that appear in both result sets.
         *
         * <p><b>Operator precedence:</b> set operators are emitted flat, in call order. PostgreSQL, SQL Server, DB2,
         * MySQL 8.0.31+ and MariaDB bind {@code INTERSECT} tighter than {@code UNION}/{@code EXCEPT}/{@code MINUS}, so a
         * {@code union(...)} followed by {@code intersect(...)} evaluates as {@code A UNION (B INTERSECT C)} there, while
         * Oracle and SQLite evaluate left to right.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * SubQuery premiumUsers = Filters.subQuery("SELECT user_id FROM premium_members");
         * Criteria c = Criteria.builder()
         *     .where(Filters.equal("active", true))
         *     .intersect(premiumUsers)
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);
         * // returns " WHERE active = true INTERSECT SELECT user_id FROM premium_members"
         * }</pre>
         *
         * @param subQuery the subquery to intersect with (must not be {@code null})
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code subQuery} is {@code null} or reports a {@code null} operator
         */
        public Builder intersect(final SubQuery subQuery) {
            conditions.add(new Intersect(subQuery));

            return this;
        }

        /**
         * Adds an EXCEPT operation with a subquery.
         * EXCEPT returns rows from the first query that do not appear in the second.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * SubQuery excludedUsers = Filters.subQuery("SELECT user_id FROM blacklist");
         * Criteria c = Criteria.builder()
         *     .where(Filters.equal("status", "active"))
         *     .except(excludedUsers)
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);
         * // returns " WHERE status = 'active' EXCEPT SELECT user_id FROM blacklist"
         * }</pre>
         *
         * @param subQuery the right-hand subquery for the EXCEPT operation (must not be {@code null})
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code subQuery} is {@code null} or reports a {@code null} operator
         */
        public Builder except(final SubQuery subQuery) {
            conditions.add(new Except(subQuery));

            return this;
        }

        /**
         * Adds a MINUS operation with a subquery.
         * MINUS is equivalent to EXCEPT in some databases (like Oracle).
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * SubQuery inactiveUsers = Filters.subQuery("SELECT user_id FROM inactive_users");
         * Criteria c = Criteria.builder()
         *     .where(Filters.equal("registered", true))
         *     .minus(inactiveUsers)
         *     .build();
         * c.toSql(NamingPolicy.NO_CHANGE);
         * // returns " WHERE registered = true MINUS SELECT user_id FROM inactive_users"
         * }</pre>
         *
         * @param subQuery the right-hand subquery for the MINUS operation (must not be {@code null})
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code subQuery} is {@code null} or reports a {@code null} operator
         */
        public Builder minus(final SubQuery subQuery) {
            conditions.add(new Minus(subQuery));

            return this;
        }

        /**
         * Adds a condition to this builder, routing it to the appropriate clause based on its operator.
         * This is a convenience entry point that dispatches on {@link Condition#operator()}:
         * <ul>
         *   <li>{@code LIMIT} &rarr; {@link #limit(Limit)}</li>
         *   <li>{@code ORDER_BY} &rarr; {@link #orderBy(Condition)}</li>
         *   <li>{@code GROUP_BY} &rarr; {@link #groupBy(Condition)}</li>
         *   <li>{@code HAVING} &rarr; {@link #having(Condition)}</li>
         *   <li>{@code WHERE} &rarr; {@link #where(Condition)}</li>
         *   <li>{@code UNION}, {@code UNION_ALL}, {@code INTERSECT}, {@code EXCEPT}, {@code MINUS} &rarr;
         *       the given clause instance itself is added (not re-wrapped, so a subclass of {@link Union} etc. is kept), after
         *       its sub-query is checked; set operations accumulate like the matching set-operation methods</li>
         *   <li>a {@link Join} (any join operator) is added as a join &mdash; joins accumulate and are not replaced</li>
         *   <li>any other (non-clause) condition is treated as a predicate: it becomes the {@code WHERE} clause, or is
         *       ANDed into the existing {@code WHERE} clause</li>
         * </ul>
         *
         * <p>As with the dedicated clause methods, adding a {@code WHERE}, {@code GROUP_BY}, {@code HAVING},
         * {@code ORDER_BY} or {@code LIMIT} clause object (such as a {@link Where} or a {@link Limit}) <b>replaces</b>
         * any existing clause of the same kind. A plain predicate is instead <b>ANDed</b> into an existing
         * {@code WHERE} clause, so successive {@code add(predicate)} calls accumulate filters.
         * Custom predicates are checked again when combined with another filter. A rejected
         * addition leaves the previously accumulated filters in place.
         * Each {@link #build()} produces an independent snapshot. Use {@link #where(Condition)} to
         * replace the {@code WHERE} clause, including any accumulated predicates.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .add(Filters.equal("status", "active"))   // -> WHERE status = 'active'
         *     .add(Filters.greaterThan("age", 18))      // -> WHERE ((status = 'active') AND (age > 18))
         *     .add(new OrderBy("createdDate"))          // -> ORDER BY createdDate
         *     .add(new Limit(10))                       // -> LIMIT 10
         *     .build();
         * }</pre>
         *
         * @param condition the condition to add (must not be {@code null})
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code condition} is {@code null}, reports a {@code null} operator,
         *         is or contains a nested {@link Criteria}, uses or contains an
         *         {@code ON}/{@code USING} operator, is or contains an {@code ANY}/{@code ALL}/{@code SOME} quantified operand,
         *         is or contains a standalone {@link SubQuery},
         *         is or contains a {@link SqlExpression} with no SQL tokens or an unterminated block comment or ambiguous MyBatis
         *         {@code #{...}} marker (see {@link Builder}), reports a routed
         *         operator without being the corresponding clause type, is a set-operation clause whose {@code subQuery()} is
         *         {@code null}, reports a {@code null} operator, or differs from its wrapped {@code condition()},
         *         is a clause condition that cannot be
         *         routed (an {@link SqlExpression} whose literal begins with a clause keyword such as
         *         {@code LIMIT 10}, or a non-{@link Join} condition reporting a JOIN, {@code OFFSET}, or
         *         {@code FOR UPDATE} operator), or a previously accumulated custom {@code WHERE} predicate has changed
         *         and is no longer valid
         */
        public Builder add(final Condition condition) {
            N.checkArgNotNull(condition, cs.condition);

            final Operator conditionOperator = condition.operator();

            if (conditionOperator == null) {
                throw new IllegalArgumentException("Invalid condition for Criteria: operator must not be null");
            }

            switch (conditionOperator) {
                case LIMIT, ORDER_BY, GROUP_BY, HAVING, WHERE, UNION, UNION_ALL, INTERSECT, EXCEPT, MINUS, JOIN, LEFT_JOIN, RIGHT_JOIN, FULL_JOIN, CROSS_JOIN, INNER_JOIN, NATURAL_JOIN -> addValidatedCondition(
                        requireConditionType(condition, conditionOperator, expectedCriteriaConditionType(conditionOperator)), conditionOperator);
                default -> {
                    validateClauseCondition(condition, conditionOperator, null, "add");
                    addPredicateToWhere(condition);
                }
            }

            return this;
        }

        /**
         * Removes all configured JOIN clauses from this builder.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria stripped = existing.toBuilder().clearJoins().build();
         * }</pre>
         *
         * @return this Builder instance for method chaining
         */
        public Builder clearJoins() {
            removeClausesByCategory(MASK_JOIN);

            return this;
        }

        /**
         * Removes any configured WHERE clause and any pending WHERE predicates accumulated via {@link #add(Condition)}.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria unfiltered = existing.toBuilder().clearWhere().build();
         * }</pre>
         *
         * @return this Builder instance for method chaining
         */
        public Builder clearWhere() {
            removeSingletonClause(MASK_WHERE);
            pendingWherePredicates = null;
            pendingPredicateChecks = null;

            return this;
        }

        /**
         * Removes any configured GROUP BY clause from this builder.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria ungrouped = existing.toBuilder().clearGroupBy().build();
         * }</pre>
         *
         * @return this Builder instance for method chaining
         */
        public Builder clearGroupBy() {
            removeSingletonClause(MASK_GROUP_BY);

            return this;
        }

        /**
         * Removes any configured HAVING clause from this builder.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria withoutHaving = existing.toBuilder().clearHaving().build();
         * }</pre>
         *
         * @return this Builder instance for method chaining
         */
        public Builder clearHaving() {
            removeSingletonClause(MASK_HAVING);

            return this;
        }

        /**
         * Removes all configured set-operation clauses ({@code UNION}, {@code UNION ALL}, {@code INTERSECT},
         * {@code EXCEPT}, {@code MINUS}) from this builder.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria singleQuery = existing.toBuilder().clearSetOperations().build();
         * }</pre>
         *
         * @return this Builder instance for method chaining
         */
        public Builder clearSetOperations() {
            removeClausesByCategory(MASK_SET_OP);

            return this;
        }

        /**
         * Removes any configured ORDER BY clause from this builder. Useful with {@link Criteria#toBuilder()} when
         * deriving a {@code COUNT(*)} criteria from a sorted query criteria.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria countCriteria = pagedCriteria.toBuilder().clearOrderBy().clearLimit().build();
         * }</pre>
         *
         * @return this Builder instance for method chaining
         */
        public Builder clearOrderBy() {
            removeSingletonClause(MASK_ORDER_BY);

            return this;
        }

        /**
         * Removes any configured LIMIT clause from this builder. Useful with {@link Criteria#toBuilder()} when
         * deriving a {@code COUNT(*)} criteria from a paginated query criteria.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria countCriteria = pagedCriteria.toBuilder().clearOrderBy().clearLimit().build();
         * }</pre>
         *
         * @return this Builder instance for method chaining
         */
        public Builder clearLimit() {
            removeSingletonClause(MASK_LIMIT);

            return this;
        }

        private void removeSingletonClause(final int category) {
            final int index = indexOfClause(category);
            if (index >= 0) {
                conditions.remove(index);
            }
        }

        private void removeClausesByCategory(final int category) {
            conditions.removeIf(c -> validatedCategoryBit(c) == category);
        }

        /**
         * Sets {@code predicate} as the WHERE clause, or ANDs it into the existing WHERE clause.
         *
         * <p>Only {@link #add(Condition)} with a plain predicate combines: replacing would silently drop an earlier
         * filter, for example a tenant filter added before an id filter, and so widen the DELETE or UPDATE the
         * criteria is appended to. An explicit {@link Where} passed to {@code add}, and {@link #where(Condition)},
         * still replace the WHERE clause.</p>
         *
         * @param predicate the predicate to add; already checked by {@code validateClauseCondition}
         * @throws IllegalArgumentException if {@code predicate} cannot be the operand of a WHERE clause
         */
        private void addPredicateToWhere(final Condition predicate) {
            final boolean validatedSqlExpr = predicate.getClass() == SqlExpression.class;

            if (pendingWherePredicates != null) {
                if (!validatedSqlExpr) {
                    Clause.validateClauseOperand(Operator.WHERE, predicate);
                }
                if (pendingPredicateChecks != null) {
                    for (final Condition operand : pendingPredicateChecks) {
                        Clause.validateClauseOperand(Operator.WHERE, operand);
                    }
                }
                appendWherePredicate(predicate);
                return;
            }

            final int whereIndex = indexOfClause(MASK_WHERE);
            if (whereIndex < 0) {
                addCondition(validatedSqlExpr ? new Where(predicate, true) : new Where(predicate));
                return;
            }

            // Validate before changing the builder so a failed add leaves all earlier filters intact.
            if (!validatedSqlExpr) {
                Clause.validateClauseOperand(Operator.WHERE, predicate);
            }
            final Where existing = (Where) conditions.get(whereIndex);
            if (existing.getClass() != Where.class) {
                validateCriteriaCondition(existing);
            }
            final Condition previous = existing.condition();
            if (existing.getClass() != Where.class || previous instanceof And && previous.getClass() != And.class) {
                // Custom accessors and overridden and() methods must still be honored immediately.
                final Condition combined = previous instanceof final And and ? and.and(predicate) : Filters.and(previous, predicate);
                addCondition(new Where(combined));
                return;
            }

            if (!hasStablePredicateShape(previous)) {
                Clause.validateClauseOperand(Operator.WHERE, previous);
            }

            // Flatten only the existing AND, as And.and() does. The incoming predicate is a single
            // operand even when it is itself a junction, so its original grouping is preserved.
            if (previous instanceof final And and) {
                pendingWherePredicates = new ArrayList<>(and.conditions.size() + 1);
                if (and.hasValidatedOperands()) {
                    pendingWherePredicates.addAll(and.conditions);
                } else {
                    for (final Condition operand : and.conditions) {
                        appendWherePredicate(operand);
                    }
                }
            } else {
                pendingWherePredicates = new ArrayList<>(4);
                appendWherePredicate(previous);
            }
            appendWherePredicate(predicate);
        }

        private void appendWherePredicate(final Condition predicate) {
            pendingWherePredicates.add(predicate);
            if (!hasStablePredicateShape(predicate)) {
                if (pendingPredicateChecks == null) {
                    pendingPredicateChecks = new ArrayList<>(2);
                }
                // Avoid re-checking the exact same custom predicate reference K times on repeated adds.
                for (int i = 0, size = pendingPredicateChecks.size(); i < size; i++) {
                    if (pendingPredicateChecks.get(i) == predicate) {
                        return;
                    }
                }
                pendingPredicateChecks.add(predicate);
            }
        }

        /**
         * Casts the given condition to the expected type, or rejects it.
         *
         * @param <T> the expected condition type
         * @param cond the condition to check
         * @param operator the already-captured operator of {@code cond}, used in error messages
         * @param expectedType the condition type required for the condition's operator
         * @return {@code cond} cast to {@code expectedType}
         * @throws IllegalArgumentException if {@code cond} is not an instance of {@code expectedType}
         */
        private static <T extends Condition> T requireConditionType(final Condition cond, final Operator operator, final Class<T> expectedType) {
            if (!expectedType.isInstance(cond)) {
                throw new IllegalArgumentException(
                        "Invalid condition for operator " + operator + ": expected " + expectedType.getSimpleName() + " but was " + typeName(cond));
            }

            return expectedType.cast(cond);
        }

        /**
         * Validates that the given condition can be wrapped in (or used directly as) the clause
         * identified by {@code expectedOperator} (or routed by {@link #add(Condition)} when
         * {@code expectedOperator} is {@code null}): it must not be a nested {@link Criteria}, an
         * {@code ON}/{@code USING} condition, an empty predicate, or a {@link SqlExpression} with an
         * unterminated block comment; and if it is itself a clause condition, its operator must equal
         * {@code expectedOperator} and its type must be the clause implementation that operator requires.
         *
         * @param cond the condition to validate (must not be {@code null})
         * @param condOp the captured operator of {@code cond}, read once by the caller
         * @param expectedOperator the operator of the target clause, or {@code null} when validating a non-routed predicate in {@code add()}
         * @param methodName the name of the calling builder method, used in error messages
         * @throws IllegalArgumentException if {@code cond} is a nested {@link Criteria}, uses an
         *         {@code ON}/{@code USING} operator, is an empty predicate, has an unterminated block comment,
         *         or is a clause condition whose operator or type does not match the target clause
         */
        private void validateClauseCondition(final Condition cond, final Operator condOp, final Operator expectedOperator, final String methodName) {
            if (cond instanceof Criteria) {
                throw new IllegalArgumentException("Invalid condition for " + methodName + ": nested Criteria is not supported");
            }

            if (cond instanceof final SqlExpression expr) {
                if (isOnOrUsing(condOp)) {
                    throw new IllegalArgumentException("Invalid condition for " + methodName + ": ON/USING conditions are not supported");
                }
                if (condOp == null || isClause(condOp) || isQuantifiedSubQueryOperator(condOp)) {
                    final String actual = typeName(cond) + " with operator " + condOp;
                    if (expectedOperator == null) {
                        throw new IllegalArgumentException("Invalid condition for " + methodName + ": unsupported clause condition " + actual);
                    }
                    throw new IllegalArgumentException(
                            "Invalid condition for " + methodName + ": expected " + expectedOperator + " or non-clause condition, but got " + actual);
                }

                // Read literal() once so a custom SqlExpression subclass cannot return different text to classification and diagnostics.
                final String literal = expr.literal();
                switch (classifySqlLiteral(literal, expectedOperator)) {
                    case SQL_EXPR_ON_OR_USING -> throw new IllegalArgumentException(
                            "Invalid condition for " + methodName + ": ON/USING conditions are not supported");
                    case SQL_EXPR_EMPTY -> throw new IllegalArgumentException("Invalid condition for " + methodName + ": empty predicates are not supported");
                    case SQL_EXPR_UNTERMINATED_BLOCK_COMMENT -> throw Clause.unterminatedBlockCommentOperand(cond, literal);
                    case SQL_EXPR_CLAUSE -> {
                        final String actual = typeName(cond) + " \"" + literal + "\"";
                        if (expectedOperator == null) {
                            throw new IllegalArgumentException("Invalid condition for " + methodName + ": unsupported clause condition " + actual
                                    + "; a raw expression must not begin with a clause keyword: pass only the clause body to the builder method for that clause");
                        }
                        throw new IllegalArgumentException("Invalid condition for " + methodName + ": expected " + expectedOperator
                                + " or non-clause condition, but got " + actual
                                + "; a raw expression must not begin with a clause keyword: pass only the clause body to the builder method for that clause");
                    }
                    default -> {
                        return;
                    }
                }
            }

            if (cond instanceof On || cond instanceof Using || isOnOrUsing(condOp)) {
                throw new IllegalArgumentException("Invalid condition for " + methodName + ": ON/USING conditions are not supported");
            }

            if (cond instanceof Clause || cond instanceof Join || isClause(condOp)) {
                if (expectedOperator == null) {
                    throw new IllegalArgumentException(
                            "Invalid condition for " + methodName + ": unsupported clause condition " + typeName(cond) + " with operator " + condOp);
                }

                if (condOp != expectedOperator) {
                    throw new IllegalArgumentException("Invalid condition for " + methodName + ": expected " + expectedOperator
                            + " or non-clause condition, but got " + typeName(cond) + " with operator " + condOp);
                }

                if (!(cond instanceof Clause)) {
                    throw new IllegalArgumentException("Invalid condition for " + methodName + ": operator " + expectedOperator + " requires a Clause");
                }

                final Class<? extends Condition> expectedClauseType = expectedCriteriaConditionType(expectedOperator);

                if (expectedClauseType != null && !expectedClauseType.isInstance(cond)) {
                    throw new IllegalArgumentException("Invalid condition for " + methodName + ": operator " + expectedOperator + " requires "
                            + expectedClauseType.getSimpleName() + ", but got " + cond.getClass().getName());
                }
            }
        }

        // The concrete clause type fixes its category. Re-reading an overridable operator() here
        // could replace a WHERE with a LIMIT or mistake a JOIN for a WHERE. build() rechecks roles.
        private int indexOfClause(final int category) {
            for (int i = 0, size = conditions.size(); i < size; i++) {
                if (validatedCategoryBit(conditions.get(i)) == category) {
                    return i;
                }
            }
            return -1;
        }

        /**
         * Adds a single condition to this builder. If the condition is a singleton clause
         * (WHERE, GROUP BY, HAVING, ORDER BY, or LIMIT), any previously added clause of the same
         * kind is replaced; otherwise the condition is appended.
         *
         * @param cond the condition to add; assumed already validated by {@link Criteria#validateCriteriaCondition(Condition)}
         */
        private void addCondition(final Condition cond) {
            final int category = validatedCategoryBit(cond);
            final int index = (category & SINGLETON_MASK) == 0 ? -1 : indexOfClause(category);
            if (index < 0) {
                conditions.add(cond);
            } else {
                conditions.set(index, cond);
            }
            if (category == MASK_WHERE) {
                pendingWherePredicates = null;
                pendingPredicateChecks = null;
            }
        }

        /**
         * Validates and adds a single condition to this builder; singleton clauses replace any
         * existing clause of the same kind, all others are appended in order.
         *
         * @param cond the condition to add (must not be {@code null})
         * @throws IllegalArgumentException if {@code cond} is {@code null}, reports a {@code null} or non-clause
         *         operator, or is not an instance of the condition type its operator requires
         */
        private void addValidatedCondition(final Condition cond) {
            validateCriteriaCondition(cond);
            addCondition(cond);
        }

        private void addValidatedCondition(final Condition cond, final Operator capturedOperator) {
            validateCriteriaCondition(cond, capturedOperator);
            addCondition(cond);
        }

        /**
         * Builds and returns the Criteria instance from the configured conditions.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria criteria = Criteria.builder()
         *     .where(Filters.equal("active", true))
         *     .orderBy("createdDate", SortDirection.DESC)
         *     .limit(100)
         *     .build();
         * }</pre>
         *
         * @return a new Criteria instance
         * @throws IllegalArgumentException if a stored condition reports a null or non-clause operator,
         *         no longer matches the clause type required by its operator, duplicates a singleton clause, or
         *         a join or clause operand has changed and no longer represents a valid predicate, expression,
         *         join, or set-operation subquery
         */
        public Criteria build() {
            Where materializedWhere = null;
            if (pendingWherePredicates != null) {
                // Re-validate only custom/unstable predicates (stable built-ins were validated on add).
                if (pendingPredicateChecks != null) {
                    for (final Condition operand : pendingPredicateChecks) {
                        Clause.validateClauseOperand(Operator.WHERE, operand);
                    }
                }
                // Snapshot into a compact list and clear pending state via addCondition(Where), so a later
                // add() cannot mutate an already published Criteria instance.
                pendingWherePredicates.trimToSize();
                final And combined = pendingPredicateChecks == null ? And.ofTrustedStableBuiltins(pendingWherePredicates)
                        : new And(pendingWherePredicates, true);
                materializedWhere = new Where(combined, true);
                addCondition(materializedWhere);
            }
            return new Criteria(this.selectModifier, conditions, true, materializedWhere);
        }
    }
}
