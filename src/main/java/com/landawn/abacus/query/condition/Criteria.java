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

import com.landawn.abacus.annotation.Beta;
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
 * A container representing a complete SQL query structure composed of multiple clauses
 * ({@link Join}, {@link Where}, {@link GroupBy}, {@link Having}, {@link OrderBy}, {@link Limit},
 * and set operations like {@link Union}/{@link UnionAll}/{@link Intersect}/{@link Except}/{@link Minus}).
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

    private final String selectModifier;

    private final List<Condition> conditions;

    /** Bitmask of clause categories present in {@link #conditions}, for O(1) absent-clause short-circuiting. */
    private final byte clauseMask;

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
     * parameters it reports).
     *
     * @param selectModifier the SELECT modifier (e.g., {@code DISTINCT}); {@code null}, empty, or blank means none,
     *                       and any surrounding whitespace is stripped
     * @param conditions the list of conditions representing the query clauses; defensively copied
     * @throws IllegalArgumentException if {@code selectModifier} contains an unterminated block comment, or if
     *                                  {@code conditions} is {@code null}, contains {@code null}, contains a
     *                                  condition whose operator is {@code null} or is not a clause-level operator,
     *                                  contains a condition that is not an instance of the clause type its operator
     *                                  requires, or contains more than one WHERE, GROUP BY, HAVING, ORDER BY, or LIMIT clause
     */
    Criteria(String selectModifier, List<Condition> conditions) {
        super(Operator.EMPTY);
        N.checkArgNotNull(conditions, cs.conditions);

        if (selectModifier != null && QueryUtil.hasUnterminatedBlockComment(selectModifier)) {
            throw new IllegalArgumentException("selectModifier must not contain an unterminated block comment: " + selectModifier);
        }

        final int size = conditions.size();
        final List<Condition> conditionsCopy = size == 0 ? Collections.emptyList()
                : (size == 1 ? Collections.singletonList(conditions.get(0)) : new ArrayList<>(conditions));
        // 5-bit mask tracking the singleton clauses (WHERE, GROUP BY, HAVING, ORDER BY, LIMIT) without allocating a Set.
        int seenSingletons = 0;
        int presentClauses = 0;

        for (final Condition condition : conditionsCopy) {
            validateCriteriaCondition(condition);

            final Operator op = condition.operator();
            final int bit = singletonClauseBit(op);

            if (bit != 0) {
                if ((seenSingletons & bit) != 0) {
                    throw new IllegalArgumentException("Duplicate " + op + " clause in Criteria");
                }

                seenSingletons |= bit;
            }

            presentClauses |= clauseCategoryBit(op);
        }

        // strip(), not trim(): the blank test is Strings.isBlank (Character.isWhitespace), so trim() would keep a
        // modifier padded with EM SPACE (U+2003, above U+0020) while an all-EM-SPACE one normalizes to null.
        this.selectModifier = Strings.isBlank(selectModifier) ? null : selectModifier.strip();
        this.conditions = conditionsCopy;
        this.clauseMask = (byte) presentClauses;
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
            Join first = null;
            List<Join> joins = null;

            for (final Condition cond : this.conditions) {
                if (cond instanceof final Join join) {
                    if (first == null) {
                        first = join;
                    } else {
                        if (joins == null) {
                            joins = new ArrayList<>(4);
                            joins.add(first);
                        }

                        joins.add(join);
                    }
                }
            }

            view = joins != null ? ImmutableList.wrap(joins) : (first != null ? ImmutableList.wrap(Collections.singletonList(first)) : ImmutableList.empty());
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
        return (clauseMask & MASK_WHERE) == 0 ? null : (Where) find(Operator.WHERE);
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
        return (clauseMask & MASK_GROUP_BY) == 0 ? null : (GroupBy) find(Operator.GROUP_BY);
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
        return (clauseMask & MASK_HAVING) == 0 ? null : (Having) find(Operator.HAVING);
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
            Clause first = null;
            List<Clause> result = null;

            for (final Condition cond : this.conditions) {
                if (isSetOperator(cond.operator())) {
                    final Clause clause = (Clause) cond;

                    if (first == null) {
                        first = clause;
                    } else {
                        if (result == null) {
                            result = new ArrayList<>(4);
                            result.add(first);
                        }

                        result.add(clause);
                    }
                }
            }

            view = result != null ? ImmutableList.wrap(result) : (first != null ? ImmutableList.wrap(Collections.singletonList(first)) : ImmutableList.empty());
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
        return (clauseMask & MASK_ORDER_BY) == 0 ? null : (OrderBy) find(Operator.ORDER_BY);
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
        return (clauseMask & MASK_LIMIT) == 0 ? null : (Limit) find(Operator.LIMIT);
    }

    /**
     * Returns all conditions (clauses) in this criteria in the order they were added.
     * A singleton clause (WHERE, GROUP BY, HAVING, ORDER BY, LIMIT) that was set more than once on the
     * builder keeps the position of its first setting. This order does not affect {@link #toSql(NamingPolicy)}
     * or {@link #parameters()}, which always follow SQL clause order, but it does affect {@link #equals(Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria.builder().build().conditions();   // returns [] (empty list)
     *
     * Criteria c = Criteria.builder().where(Filters.eq("a", 1)).orderBy("b").build();
     * c.conditions().size();                      // returns 2
     * c.conditions().clear();                     // throws UnsupportedOperationException (unmodifiable view)
     * }</pre>
     *
     * @return an immutable list of all conditions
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
        if (operator == null || (clauseMask & clauseCategoryBit(operator)) == 0) {
            return ImmutableList.empty();
        }

        Condition first = null;
        List<Condition> result = null;

        for (final Condition cond : this.conditions) {
            if (cond.operator() == operator) {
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
        final int size = this.conditions.size();

        if (size == 0) {
            return;
        }

        if (size == 1) {
            appendParametersOf(this.conditions.get(0), out);
            return;
        }

        // Single pass: JOINs come first in SQL clause order so their parameters can be emitted directly
        // without allocating an intermediate list; later clauses are held in locals/lists and emitted in order.
        Condition where = null;
        Condition groupBy = null;
        Condition having = null;
        Condition firstSetOp = null;
        List<Condition> setOperations = null;
        Condition orderBy = null;
        Condition limit = null;

        for (final Condition cond : this.conditions) {
            final Operator op = cond.operator();

            if (cond instanceof Join) {
                appendParametersOf(cond, out);
            } else if (op == Operator.WHERE) {
                if (where == null) {
                    where = cond;
                }
            } else if (op == Operator.GROUP_BY) {
                if (groupBy == null) {
                    groupBy = cond;
                }
            } else if (op == Operator.HAVING) {
                if (having == null) {
                    having = cond;
                }
            } else if (op == Operator.ORDER_BY) {
                if (orderBy == null) {
                    orderBy = cond;
                }
            } else if (op == Operator.LIMIT) {
                if (limit == null) {
                    limit = cond;
                }
            } else if (isSetOperator(op)) {
                if (firstSetOp == null) {
                    firstSetOp = cond;
                } else {
                    if (setOperations == null) {
                        setOperations = new ArrayList<>(4);
                        setOperations.add(firstSetOp);
                    }
                    setOperations.add(cond);
                }
            }
        }

        appendParametersOf(where, out);
        appendParametersOf(groupBy, out);
        appendParametersOf(having, out);

        if (setOperations != null) {
            for (final Condition cond : setOperations) {
                appendParametersOf(cond, out);
            }
        } else {
            appendParametersOf(firstSetOp, out);
        }

        appendParametersOf(orderBy, out);
        appendParametersOf(limit, out);
    }

    /**
     * Returns a SQL representation of this Criteria using the specified naming policy.
     * Clauses are emitted in SQL order: select modifier, JOINs, WHERE, GROUP BY, HAVING,
     * set operations (UNION/UNION ALL/INTERSECT/EXCEPT/MINUS), ORDER BY, LIMIT. Each clause is prefixed by a
     * leading space, so a non-empty result starts with a space.
     * A trailing line comment in a custom select modifier is terminated before any following clause;
     * the stored modifier returned by {@link #selectModifier()} is unchanged.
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
     *                                  {@code NaN} or infinite {@link Float}/{@link Double}), or if a nested
     *                                  {@link SubQuery} cannot be rendered, as documented for {@link SubQuery#toSql(NamingPolicy)}
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        final int size = this.conditions.size();

        if (size == 0) {
            return Strings.isEmpty(this.selectModifier) ? Strings.EMPTY : SK.SPACE + this.selectModifier;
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
        final StringBuilder sb = new StringBuilder(modifierCapacity + (size << 5));

        if (modifierSql != null) {
            sb.append(SK._SPACE).append(modifierSql);
        }

        // Single pass: JOINs immediately follow selectModifier in SQL order so they can be appended directly
        // without allocating an intermediate list; remaining clauses are emitted in SQL order afterwards.
        Condition where = null;
        Condition groupBy = null;
        Condition having = null;
        Condition firstSetOp = null;
        List<Condition> setOperations = null;
        Condition orderBy = null;
        Condition limit = null;

        for (final Condition cond : this.conditions) {
            final Operator op = cond.operator();

            if (cond instanceof Join) {
                appendClauseSql(sb, cond, effectiveNamingPolicy);
            } else if (op == Operator.WHERE) {
                if (where == null) {
                    where = cond;
                }
            } else if (op == Operator.GROUP_BY) {
                if (groupBy == null) {
                    groupBy = cond;
                }
            } else if (op == Operator.HAVING) {
                if (having == null) {
                    having = cond;
                }
            } else if (op == Operator.ORDER_BY) {
                if (orderBy == null) {
                    orderBy = cond;
                }
            } else if (op == Operator.LIMIT) {
                if (limit == null) {
                    limit = cond;
                }
            } else if (isSetOperator(op)) {
                if (firstSetOp == null) {
                    firstSetOp = cond;
                } else {
                    if (setOperations == null) {
                        setOperations = new ArrayList<>(4);
                        setOperations.add(firstSetOp);
                    }
                    setOperations.add(cond);
                }
            }
        }

        appendClauseSql(sb, where, effectiveNamingPolicy);
        appendClauseSql(sb, groupBy, effectiveNamingPolicy);
        appendClauseSql(sb, having, effectiveNamingPolicy);

        if (setOperations != null) {
            for (final Condition setOp : setOperations) {
                appendClauseSql(sb, setOp, effectiveNamingPolicy);
            }
        } else {
            appendClauseSql(sb, firstSetOp, effectiveNamingPolicy);
        }

        appendClauseSql(sb, orderBy, effectiveNamingPolicy);
        appendClauseSql(sb, limit, effectiveNamingPolicy);

        return sb.toString();
    }

    private static void appendClauseSql(final StringBuilder sb, final Condition cond, final NamingPolicy namingPolicy) {
        if (cond != null) {
            sb.append(SK._SPACE).append(QueryUtil.terminateLineComment(String.valueOf(cond.toSql(namingPolicy))));
        }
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
     * c1.hashCode() == c2.hashCode();   // returns true (equal criteria share a hash code)
     * }</pre>
     *
     * @return hash code based on the select modifier and the ordered conditions list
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
     * and ordered list of conditions. The comparison is order-sensitive: criteria that set the same clauses
     * in a different order (for example {@code where(...).orderBy(...)} versus {@code orderBy(...).where(...)})
     * are not equal, even though they render the same SQL and parameters. Re-setting a singleton clause keeps
     * its original position, so replacement history alone does not affect equality.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Criteria c1 = Criteria.builder().where(Filters.eq("a", 1)).build();
     * Criteria c2 = Criteria.builder().where(Filters.eq("a", 1)).build();
     * c1.equals(c2);               // returns true
     * c1.equals(c1);               // returns true (reflexive)
     * c1.equals(null);             // returns false
     * c1.equals("not a Criteria"); // returns false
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

    /**
     * Returns the first condition in this criteria whose operator equals the given operator.
     *
     * @param operator the operator to look up (must not be {@code null})
     * @return the first matching condition, or {@code null} if none is present
     */
    private Condition find(final Operator operator) {
        return findConditionByOperator(conditions, operator);
    }

    /**
     * Returns the first condition in the given list whose operator equals the given operator.
     *
     * @param conds the conditions to search (must not be {@code null})
     * @param operator the operator to look up
     * @return the first matching condition, or {@code null} if none is present
     */
    private static Condition findConditionByOperator(final List<Condition> conds, final Operator operator) {
        for (final Condition cond : conds) {
            if (cond.operator() == operator) {
                return cond;
            }
        }

        return null;
    }

    /**
     * Validates that the given condition is acceptable as a clause of a {@code Criteria}: it must
     * not be {@code null}, must report a clause-level operator (a join, WHERE, GROUP BY, HAVING,
     * set operation, ORDER BY, or LIMIT), and must be an instance of the condition type required
     * by that operator.
     *
     * @param cond the condition to validate (must not be {@code null})
     * @throws IllegalArgumentException if {@code cond} is {@code null}, reports a {@code null} or
     *         non-clause operator, or is not an instance of the condition type its operator requires
     */
    private static void validateCriteriaCondition(final Condition cond) {
        // the message names the public parameter ('condition' on Criteria.Builder.add/where/... and the Clause
        // validators), not this private one, so all null-clause reports read alike
        N.checkArgNotNull(cond, cs.condition);
        final Operator operator = cond.operator();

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
    }

    /**
     * Returns the condition type required for the given clause-level operator
     * (e.g. {@link Where} for {@link Operator#WHERE}, {@link Join} for any join operator).
     *
     * @param operator the operator to map
     * @return the required condition type, or {@code null} if {@code operator} is not a clause-level operator
     */
    private static Class<? extends Condition> expectedCriteriaConditionType(final Operator operator) {
        switch (operator) {
            case JOIN:
            case LEFT_JOIN:
            case RIGHT_JOIN:
            case FULL_JOIN:
            case CROSS_JOIN:
            case INNER_JOIN:
            case NATURAL_JOIN:
                return Join.class;
            case WHERE:
                return Where.class;
            case GROUP_BY:
                return GroupBy.class;
            case HAVING:
                return Having.class;
            case ORDER_BY:
                return OrderBy.class;
            case LIMIT:
                return Limit.class;
            case UNION:
                return Union.class;
            case UNION_ALL:
                return UnionAll.class;
            case INTERSECT:
                return Intersect.class;
            case EXCEPT:
                return Except.class;
            case MINUS:
                return Minus.class;
            default:
                return null;
        }
    }

    /**
     * Returns whether the given operator is a SQL set-operation operator
     * ({@code UNION}, {@code UNION ALL}, {@code INTERSECT}, {@code EXCEPT}, or {@code MINUS}).
     *
     * @param operator the operator to test
     * @return {@code true} if the operator is a set-operation operator, {@code false} otherwise
     */
    private static boolean isSetOperator(final Operator operator) {
        return operator == Operator.UNION_ALL || operator == Operator.UNION || operator == Operator.INTERSECT || operator == Operator.EXCEPT
                || operator == Operator.MINUS;
    }

    /**
     * Returns the single-bit mask (1, 2, 4, 8, or 16) representing a singleton clause operator
     * (WHERE, GROUP BY, HAVING, ORDER BY, LIMIT), or {@code 0} for non-singleton operators.
     *
     * @param operator the operator to map
     * @return a single-bit mask for a singleton clause, or {@code 0} otherwise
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

    private static int singletonClauseBit(final Operator operator) {
        if (operator == Operator.WHERE) {
            return 1;
        } else if (operator == Operator.GROUP_BY) {
            return 1 << 1;
        } else if (operator == Operator.HAVING) {
            return 1 << 2;
        } else if (operator == Operator.ORDER_BY) {
            return 1 << 3;
        } else if (operator == Operator.LIMIT) {
            return 1 << 4;
        }

        return 0;
    }

    /**
     * Returns whether the given operator identifies a singleton clause — one that may occur at
     * most once in a {@code Criteria}: WHERE, GROUP BY, HAVING, ORDER BY, or LIMIT. JOINs and
     * set operations are not singleton clauses and may accumulate.
     *
     * @param operator the operator to test
     * @return {@code true} if the operator identifies a singleton clause, {@code false} otherwise
     */
    private static boolean isSingletonClause(final Operator operator) {
        return singletonClauseBit(operator) != 0;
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
     *         or no longer matches the clause type required by its operator
     */
    public Builder toBuilder() {
        final Builder builder = new Builder();

        builder.selectModifier(this.selectModifier);
        builder.addConditions(this.conditions);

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
     * {@link #add(Condition)}), replaces the previous clause in place, keeping its position in
     * {@link Criteria#conditions()}.
     * For JOINs and set operations, multiple calls accumulate.</p>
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
    @Beta
    public static final class Builder {

        private String selectModifier = null;

        private final List<Condition> conditions = new ArrayList<>();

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
         * @throws IllegalArgumentException if {@code columnNames} contains an unterminated block comment
         */
        public Builder distinctOn(final String columnNames) {
            // An unclosed "/*" would silently turn DISTINCT ON (...) into a plain DISTINCT (or swallow the select list), so reject it.
            if (columnNames != null && QueryUtil.hasUnterminatedBlockComment(columnNames)) {
                throw new IllegalArgumentException("columnNames must not contain an unterminated block comment: " + columnNames);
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
         * An empty or blank string is treated as no modifier (normalized to {@code null}), and surrounding
         * whitespace is stripped, so the stored modifier is not necessarily the string that was passed in:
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
         * @throws IllegalArgumentException if {@code selectModifier} contains an unterminated block comment, which
         *         would swallow every clause rendered after it
         */
        public Builder selectModifier(final String selectModifier) {
            if (selectModifier != null && QueryUtil.hasUnterminatedBlockComment(selectModifier)) {
                throw new IllegalArgumentException("selectModifier must not contain an unterminated block comment: " + selectModifier);
            }

            // Normalize blank to null so a Criteria built with selectModifier("") equals one built with
            // no modifier at all -- the two already render identically and share a hash code. Surrounding
            // whitespace is stripped so selectModifier(" DISTINCT ") renders (and compares) like distinct();
            // strip() rather than trim() to match the Character.isWhitespace notion used by Strings.isBlank.
            this.selectModifier = Strings.isBlank(selectModifier) ? null : selectModifier.strip();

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
         *         a join whose operator is null or is not a JOIN operator
         */
        public Builder join(final Join... joins) {
            N.checkArgNotNull(joins, cs.joins);

            addConditions(joins);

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
         * @param joins the collection of JOIN clauses to add
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code joins} is {@code null}, contains {@code null}, or contains
         *         a join whose operator is null or is not a JOIN operator
         */
        public Builder join(final Collection<Join> joins) {
            N.checkArgNotNull(joins, cs.joins);

            final List<Join> joinsCopy = new ArrayList<>(joins.size());

            for (final Object elem : joins) {
                N.checkArgNotNull(elem, cs.condition);

                if (!(elem instanceof final Join join)) {
                    throw new IllegalArgumentException("Expected Join element in joins, but was: " + elem.getClass().getName());
                }

                checkCondition(join);
                joinsCopy.add(join);
            }

            for (final Join join : joinsCopy) {
                addCondition(join);
            }

            return this;
        }

        /**
         * Adds a plain JOIN (no explicit type keyword) to this criteria, without a join condition.
         *
         * <p>This overload always throws {@link IllegalArgumentException}: a qualified join requires an
         * {@code ON}/{@code USING} predicate, so a condition-less plain {@code JOIN} cannot be built.
         * Use {@link #join(String, Condition)} to supply the predicate, or {@link #crossJoin(String)} for an
         * unconditional join.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.builder().join("orders");   // throws IllegalArgumentException
         *
         * // Supply the join predicate instead:
         * Criteria c = Criteria.builder().join("orders", Filters.on("users.id", "orders.user_id")).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " JOIN orders ON users.id = orders.user_id"
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @return this Builder instance for method chaining (never reached; this overload always throws)
         * @throws IllegalArgumentException always: if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment, that is reported first;
         *                                  otherwise it is thrown because a qualified join requires a non-{@code null} {@code ON}/{@code USING} predicate
         * @deprecated always throws {@link IllegalArgumentException}; use {@link #join(String, Condition)} or
         *             {@link #crossJoin(String)} instead.
         */
        @Deprecated
        public Builder join(final String joinEntity) {
            addValidatedCondition(new Join(joinEntity));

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
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment, if {@code joinCondition}
         *                                  is {@code null} (qualified joins require an ON/USING predicate), or if
         *                                  {@code joinCondition} is or contains a {@link Criteria}, a {@code null} operator, a SQL clause,
         *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested
         *                                  {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
         *                                  operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
         *                                  a standalone {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
         */
        public Builder join(final String joinEntity, final Condition joinCondition) {
            addValidatedCondition(new Join(joinEntity, joinCondition));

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
         *                                  {@code null}, empty, or blank elements or an element containing an unterminated block comment, if {@code joinCondition} is {@code null}
         *                                  (qualified joins require an ON/USING predicate), or if {@code joinCondition} is or contains a
         *                                  {@link Criteria}, a {@code null} operator, a SQL clause, an {@link SqlExpression} whose text begins
         *                                  with {@code ON} or {@code USING}, a nested {@code ON}/{@code USING} connector, an
         *                                  {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one,
         *                                  such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
         *                                  or a blank or comment-only {@link SqlExpression}
         */
        public Builder join(final Collection<String> joinEntities, final Condition joinCondition) {
            addValidatedCondition(new Join(joinEntities, joinCondition));

            return this;
        }

        /**
         * Adds an INNER JOIN to this criteria, without a join condition.
         *
         * <p>This overload always throws {@link IllegalArgumentException}: a qualified join requires an
         * {@code ON}/{@code USING} predicate, so a condition-less {@code INNER JOIN} cannot be built.
         * Use {@link #innerJoin(String, Condition)} to supply the predicate, or {@link #crossJoin(String)} for an
         * unconditional join.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.builder().innerJoin("orders");   // throws IllegalArgumentException
         *
         * // Supply the join predicate instead:
         * Criteria c = Criteria.builder().innerJoin("orders", Filters.on("users.id", "orders.user_id")).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " INNER JOIN orders ON users.id = orders.user_id"
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @return this Builder instance for method chaining (never reached; this overload always throws)
         * @throws IllegalArgumentException always: if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment, that is reported first;
         *                                  otherwise it is thrown because a qualified join requires a non-{@code null} {@code ON}/{@code USING} predicate
         * @deprecated always throws {@link IllegalArgumentException}; use {@link #innerJoin(String, Condition)} or
         *             {@link #crossJoin(String)} instead.
         */
        @Deprecated
        public Builder innerJoin(final String joinEntity) {
            addValidatedCondition(new InnerJoin(joinEntity));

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
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment, if {@code joinCondition}
         *                                  is {@code null} (qualified joins require an ON/USING predicate), or if
         *                                  {@code joinCondition} is or contains a {@link Criteria}, a {@code null} operator, a SQL clause,
         *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested
         *                                  {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
         *                                  operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
         *                                  a standalone {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
         */
        public Builder innerJoin(final String joinEntity, final Condition joinCondition) {
            addValidatedCondition(new InnerJoin(joinEntity, joinCondition));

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
         *                                  {@code null}, empty, or blank elements or an element containing an unterminated block comment, if {@code joinCondition} is {@code null}
         *                                  (qualified joins require an ON/USING predicate), or if {@code joinCondition} is or contains a
         *                                  {@link Criteria}, a {@code null} operator, a SQL clause, an {@link SqlExpression} whose text begins
         *                                  with {@code ON} or {@code USING}, a nested {@code ON}/{@code USING} connector, an
         *                                  {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one,
         *                                  such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
         *                                  or a blank or comment-only {@link SqlExpression}
         */
        public Builder innerJoin(final Collection<String> joinEntities, final Condition joinCondition) {
            addValidatedCondition(new InnerJoin(joinEntities, joinCondition));

            return this;
        }

        /**
         * Adds a LEFT JOIN to this criteria, without a join condition.
         *
         * <p>This overload always throws {@link IllegalArgumentException}: a qualified join requires an
         * {@code ON}/{@code USING} predicate, so a condition-less {@code LEFT JOIN} cannot be built.
         * Use {@link #leftJoin(String, Condition)} to supply the predicate, or {@link #crossJoin(String)} for an
         * unconditional join.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.builder().leftJoin("orders");   // throws IllegalArgumentException
         *
         * // Supply the join predicate instead:
         * Criteria c = Criteria.builder().leftJoin("orders", Filters.on("users.id", "orders.user_id")).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " LEFT JOIN orders ON users.id = orders.user_id"
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @return this Builder instance for method chaining (never reached; this overload always throws)
         * @throws IllegalArgumentException always: if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment, that is reported first;
         *                                  otherwise it is thrown because a qualified join requires a non-{@code null} {@code ON}/{@code USING} predicate
         * @deprecated always throws {@link IllegalArgumentException}; use {@link #leftJoin(String, Condition)} or
         *             {@link #crossJoin(String)} instead.
         */
        @Deprecated
        public Builder leftJoin(final String joinEntity) {
            addValidatedCondition(new LeftJoin(joinEntity));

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
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment, if {@code joinCondition}
         *                                  is {@code null} (qualified joins require an ON/USING predicate), or if
         *                                  {@code joinCondition} is or contains a {@link Criteria}, a {@code null} operator, a SQL clause,
         *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested
         *                                  {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
         *                                  operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
         *                                  a standalone {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
         */
        public Builder leftJoin(final String joinEntity, final Condition joinCondition) {
            addValidatedCondition(new LeftJoin(joinEntity, joinCondition));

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
         *                                  {@code null}, empty, or blank elements or an element containing an unterminated block comment, if {@code joinCondition} is {@code null}
         *                                  (qualified joins require an ON/USING predicate), or if {@code joinCondition} is or contains a
         *                                  {@link Criteria}, a {@code null} operator, a SQL clause, an {@link SqlExpression} whose text begins
         *                                  with {@code ON} or {@code USING}, a nested {@code ON}/{@code USING} connector, an
         *                                  {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one,
         *                                  such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
         *                                  or a blank or comment-only {@link SqlExpression}
         */
        public Builder leftJoin(final Collection<String> joinEntities, final Condition joinCondition) {
            addValidatedCondition(new LeftJoin(joinEntities, joinCondition));

            return this;
        }

        /**
         * Adds a RIGHT JOIN to this criteria, without a join condition.
         *
         * <p>This overload always throws {@link IllegalArgumentException}: a qualified join requires an
         * {@code ON}/{@code USING} predicate, so a condition-less {@code RIGHT JOIN} cannot be built.
         * Use {@link #rightJoin(String, Condition)} to supply the predicate, or {@link #crossJoin(String)} for an
         * unconditional join.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.builder().rightJoin("orders");   // throws IllegalArgumentException
         *
         * // Supply the join predicate instead:
         * Criteria c = Criteria.builder().rightJoin("orders", Filters.on("users.id", "orders.user_id")).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " RIGHT JOIN orders ON users.id = orders.user_id"
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @return this Builder instance for method chaining (never reached; this overload always throws)
         * @throws IllegalArgumentException always: if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment, that is reported first;
         *                                  otherwise it is thrown because a qualified join requires a non-{@code null} {@code ON}/{@code USING} predicate
         * @deprecated always throws {@link IllegalArgumentException}; use {@link #rightJoin(String, Condition)} or
         *             {@link #crossJoin(String)} instead.
         */
        @Deprecated
        public Builder rightJoin(final String joinEntity) {
            addValidatedCondition(new RightJoin(joinEntity));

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
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment, if {@code joinCondition}
         *                                  is {@code null} (qualified joins require an ON/USING predicate), or if
         *                                  {@code joinCondition} is or contains a {@link Criteria}, a {@code null} operator, a SQL clause,
         *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested
         *                                  {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
         *                                  operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
         *                                  a standalone {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
         */
        public Builder rightJoin(final String joinEntity, final Condition joinCondition) {
            addValidatedCondition(new RightJoin(joinEntity, joinCondition));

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
         *                                  {@code null}, empty, or blank elements or an element containing an unterminated block comment, if {@code joinCondition} is {@code null}
         *                                  (qualified joins require an ON/USING predicate), or if {@code joinCondition} is or contains a
         *                                  {@link Criteria}, a {@code null} operator, a SQL clause, an {@link SqlExpression} whose text begins
         *                                  with {@code ON} or {@code USING}, a nested {@code ON}/{@code USING} connector, an
         *                                  {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one,
         *                                  such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
         *                                  or a blank or comment-only {@link SqlExpression}
         */
        public Builder rightJoin(final Collection<String> joinEntities, final Condition joinCondition) {
            addValidatedCondition(new RightJoin(joinEntities, joinCondition));

            return this;
        }

        /**
         * Adds a FULL JOIN to this criteria, without a join condition.
         *
         * <p>This overload always throws {@link IllegalArgumentException}: a qualified join requires an
         * {@code ON}/{@code USING} predicate, so a condition-less {@code FULL JOIN} cannot be built.
         * Use {@link #fullJoin(String, Condition)} to supply the predicate, or {@link #crossJoin(String)} for an
         * unconditional join.
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria.builder().fullJoin("orders");   // throws IllegalArgumentException
         *
         * // Supply the join predicate instead:
         * Criteria c = Criteria.builder().fullJoin("orders", Filters.on("users.id", "orders.user_id")).build();
         * c.toSql(NamingPolicy.NO_CHANGE);   // returns " FULL JOIN orders ON users.id = orders.user_id"
         * }</pre>
         *
         * @param joinEntity the table or entity to join
         * @return this Builder instance for method chaining (never reached; this overload always throws)
         * @throws IllegalArgumentException always: if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment, that is reported first;
         *                                  otherwise it is thrown because a qualified join requires a non-{@code null} {@code ON}/{@code USING} predicate
         * @deprecated always throws {@link IllegalArgumentException}; use {@link #fullJoin(String, Condition)} or
         *             {@link #crossJoin(String)} instead.
         */
        @Deprecated
        public Builder fullJoin(final String joinEntity) {
            addValidatedCondition(new FullJoin(joinEntity));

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
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment, if {@code joinCondition}
         *                                  is {@code null} (qualified joins require an ON/USING predicate), or if
         *                                  {@code joinCondition} is or contains a {@link Criteria}, a {@code null} operator, a SQL clause,
         *                                  an {@link SqlExpression} whose text begins with {@code ON} or {@code USING}, a nested
         *                                  {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
         *                                  operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
         *                                  a standalone {@link SubQuery}, or a blank or comment-only {@link SqlExpression}
         */
        public Builder fullJoin(final String joinEntity, final Condition joinCondition) {
            addValidatedCondition(new FullJoin(joinEntity, joinCondition));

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
         *                                  {@code null}, empty, or blank elements or an element containing an unterminated block comment, if {@code joinCondition} is {@code null}
         *                                  (qualified joins require an ON/USING predicate), or if {@code joinCondition} is or contains a
         *                                  {@link Criteria}, a {@code null} operator, a SQL clause, an {@link SqlExpression} whose text begins
         *                                  with {@code ON} or {@code USING}, a nested {@code ON}/{@code USING} connector, an
         *                                  {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one,
         *                                  such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery},
         *                                  or a blank or comment-only {@link SqlExpression}
         */
        public Builder fullJoin(final Collection<String> joinEntities, final Condition joinCondition) {
            addValidatedCondition(new FullJoin(joinEntities, joinCondition));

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
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment
         */
        public Builder crossJoin(final String joinEntity) {
            addValidatedCondition(new CrossJoin(joinEntity));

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
         * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, or contains {@code null}, empty, or blank elements or an element containing an unterminated block comment
         */
        public Builder crossJoin(final Collection<String> joinEntities) {
            addValidatedCondition(new CrossJoin(joinEntities));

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
         * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, or blank, or contains an unterminated block comment
         */
        public Builder naturalJoin(final String joinEntity) {
            addValidatedCondition(new NaturalJoin(joinEntity));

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
         * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, or contains {@code null}, empty, or blank elements or an element containing an unterminated block comment
         */
        public Builder naturalJoin(final Collection<String> joinEntities) {
            addValidatedCondition(new NaturalJoin(joinEntities));

            return this;
        }

        /**
         * Sets or replaces the WHERE clause.
         * If a WHERE clause already exists, it will be replaced.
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
         * @throws IllegalArgumentException if {@code condition} is {@code null}, is a {@link Criteria},
         *                                  uses {@code ON}/{@code USING}, is an empty predicate (a blank or comment-only
         *                                  {@link SqlExpression}), is an {@code ANY}/{@code ALL}/{@code SOME}
         *                                  quantified operand, is a standalone {@link SubQuery}, reports a {@code null} operator,
         *                                  reports the {@code WHERE} operator without being a {@link Where}, or is a clause condition
         *                                  with an operator other than {@code WHERE} (an {@link SqlExpression} whose literal
         *                                  begins with a clause keyword such as {@code WHERE} or {@code ORDER BY} counts as a
         *                                  clause condition and is rejected as well; pass only the predicate text)
         */
        public Builder where(final Condition condition) {
            N.checkArgNotNull(condition, cs.condition);

            validateClauseCondition(condition, Operator.WHERE, "where");

            if (condition.operator() == Operator.WHERE) {
                addValidatedCondition(condition);
            } else {
                addValidatedCondition(new Where(condition));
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
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, or comment-only, or if it starts with a
         *                                  clause keyword (e.g. {@code WHERE}, {@code ORDER BY}, {@code GROUP BY},
         *                                  {@code HAVING}, {@code LIMIT}, a JOIN or set-operation keyword) or with an
         *                                  {@code ON}/{@code USING} connector — pass only the predicate text, without
         *                                  the clause keyword
         */
        public Builder where(final String expr) {
            N.checkArgNotBlank(expr, cs.expr);

            addValidatedCondition(new Where(Filters.expr(expr)));

            return this;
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
         * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment, or if {@code propOrColumnName}
         *                                  begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or
         *                                  {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively as a whole token
         *                                  (so {@code where_x} is accepted), which cannot be nested inside a clause
         */
        public Builder groupByAsc(final String propOrColumnName) {
            addValidatedCondition(Filters.groupByAsc(propOrColumnName));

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
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or contains {@code null}, empty, blank, or comment-only elements or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder groupByAsc(final String... propNames) {
            addValidatedCondition(Filters.groupByAsc(propNames));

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
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or contains {@code null}, empty, blank, or comment-only elements or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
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
         * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment, or if {@code propOrColumnName}
         *                                  begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or
         *                                  {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively as a whole token
         *                                  (so {@code where_x} is accepted), which cannot be nested inside a clause
         */
        public Builder groupByDesc(final String propOrColumnName) {
            addValidatedCondition(Filters.groupByDesc(propOrColumnName));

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
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or contains {@code null}, empty, blank, or comment-only elements or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder groupByDesc(final String... propNames) {
            addValidatedCondition(Filters.groupByDesc(propNames));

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
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or contains {@code null}, empty, blank, or comment-only elements or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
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
         * @throws IllegalArgumentException if {@code condition} is {@code null}, is a {@link Criteria},
         *                                  uses {@code ON}/{@code USING}, is an empty predicate (a blank or comment-only
         *                                  {@link SqlExpression}), is an {@code ANY}/{@code ALL}/{@code SOME}
         *                                  quantified operand, is a standalone {@link SubQuery}, reports a {@code null} operator,
         *                                  reports the {@code GROUP_BY} operator without being a {@link GroupBy}, or is a clause condition
         *                                  with an operator other than {@code GROUP_BY} (an {@link SqlExpression} whose literal
         *                                  begins with a clause keyword counts as a clause condition and is rejected as well;
         *                                  pass only the grouping text). An empty {@link Junction} is
         *                                  accepted and renders its Boolean identity (for example {@code GROUP BY 1 = 1})
         */
        public Builder groupBy(final Condition condition) {
            N.checkArgNotNull(condition, cs.condition);

            validateClauseCondition(condition, Operator.GROUP_BY, "groupBy");

            if (condition.operator() == Operator.GROUP_BY) {
                addValidatedCondition(condition);
            } else {
                addValidatedCondition(new GroupBy(condition));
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
         * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or contains a {@code null}, empty, blank, or comment-only element or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder groupBy(final String... propNames) {
            addValidatedCondition(new GroupBy(propNames));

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
         * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, or comment-only or contains an unterminated block comment, if {@code direction} is {@code null},
         *                                  or if {@code propName} begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder groupBy(final String propName, final SortDirection direction) {
            addValidatedCondition(new GroupBy(propName, direction));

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
         * @param propName the first property name to group by
         * @param direction the sort direction for the first property
         * @param propName2 the second property name to group by
         * @param direction2 the sort direction for the second property
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if a property name is {@code null}, empty, blank, or comment-only or contains an unterminated block comment, or its sort direction is {@code null}
         *                                  (pairs are checked in signature order), if the two property names are equal, or if
         *                                  {@code propName} begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN},
         *                                  {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively
         *                                  as a whole token (so {@code where_x} is accepted), which cannot be nested inside a clause
         */
        public Builder groupBy(final String propName, final SortDirection direction, final String propName2, final SortDirection direction2) {
            checkSortEntry(propName, direction);
            checkSortEntry(propName2, direction2);
            checkNoDuplicatePropName(propName, propName2);

            addValidatedCondition(new GroupBy(Filters.expr(formatSortPair(propName, direction) + SK.COMMA_SPACE + formatSortPair(propName2, direction2))));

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
         * @param propName the first property name to group by
         * @param direction the sort direction for the first property
         * @param propName2 the second property name to group by
         * @param direction2 the sort direction for the second property
         * @param propName3 the third property name to group by
         * @param direction3 the sort direction for the third property
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if a property name is {@code null}, empty, blank, or comment-only or contains an unterminated block comment, or its sort direction is {@code null}
         *                                  (pairs are checked in signature order), if any two property names are equal, or if
         *                                  {@code propName} begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN},
         *                                  {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively
         *                                  as a whole token (so {@code where_x} is accepted), which cannot be nested inside a clause
         */
        public Builder groupBy(final String propName, final SortDirection direction, final String propName2, final SortDirection direction2,
                final String propName3, final SortDirection direction3) {
            checkSortEntry(propName, direction);
            checkSortEntry(propName2, direction2);
            checkSortEntry(propName3, direction3);
            checkNoDuplicatePropName(propName, propName2, propName3);

            addValidatedCondition(new GroupBy(Filters.expr(formatSortPair(propName, direction) + SK.COMMA_SPACE + formatSortPair(propName2, direction2)
                    + SK.COMMA_SPACE + formatSortPair(propName3, direction3))));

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
         * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or contains a {@code null}, empty, blank, or comment-only element or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder groupBy(final Collection<String> propNames) {
            N.checkArgNotEmpty(propNames, cs.propNames);

            addValidatedCondition(new GroupBy(propNames));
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
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or contains {@code null}, empty, blank, or comment-only elements or an element containing an unterminated block comment,
         *                                  if {@code direction} is {@code null}, or if the first property name begins with a SQL clause
         *                                  keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with
         *                                  {@code ON}/{@code USING}, matched case-insensitively as a whole token (so {@code where_x} is
         *                                  accepted), which cannot be nested inside a clause
         */
        public Builder groupBy(final Collection<String> propNames, final SortDirection direction) {
            addValidatedCondition(new GroupBy(propNames, direction));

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
         * @throws IllegalArgumentException if {@code groupings} is {@code null}, empty, contains a {@code null} entry,
         *                                  or contains {@code null}, empty, blank, or comment-only keys, keys containing an unterminated block comment,
         *                                  or {@code null} values, or if the first key begins with a SQL clause keyword (for example
         *                                  {@code WHERE}, {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING},
         *                                  matched case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be
         *                                  nested inside a clause
         */
        public Builder groupBy(final Map<String, SortDirection> groupings) {
            addValidatedCondition(new GroupBy(groupings));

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
         * @throws IllegalArgumentException if {@code condition} is {@code null}, is a {@link Criteria},
         *                                  uses {@code ON}/{@code USING}, is an empty predicate (a blank or comment-only
         *                                  {@link SqlExpression}), is an {@code ANY}/{@code ALL}/{@code SOME}
         *                                  quantified operand, is a standalone {@link SubQuery}, reports a {@code null} operator,
         *                                  reports the {@code HAVING} operator without being a {@link Having}, or is a clause condition
         *                                  with an operator other than {@code HAVING} (an {@link SqlExpression} whose literal
         *                                  begins with a clause keyword counts as a clause condition and is rejected as well;
         *                                  pass only the predicate text)
         */
        public Builder having(final Condition condition) {
            N.checkArgNotNull(condition, cs.condition);

            validateClauseCondition(condition, Operator.HAVING, "having");

            if (condition.operator() == Operator.HAVING) {
                addValidatedCondition(condition);
            } else {
                addValidatedCondition(new Having(condition));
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
         * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, or comment-only, or if it starts with a
         *                                  clause keyword (e.g. {@code WHERE}, {@code ORDER BY}, {@code GROUP BY},
         *                                  {@code HAVING}, {@code LIMIT}, a JOIN or set-operation keyword) or with an
         *                                  {@code ON}/{@code USING} connector — pass only the predicate text, without
         *                                  the clause keyword
         */
        public Builder having(final String expr) {
            N.checkArgNotBlank(expr, cs.expr);

            addValidatedCondition(new Having(Filters.expr(expr)));

            return this;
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
         * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment, or if {@code propOrColumnName}
         *                                  begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or
         *                                  {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively as a whole token
         *                                  (so {@code where_x} is accepted), which cannot be nested inside a clause
         */
        public Builder orderByAsc(final String propOrColumnName) {
            addValidatedCondition(Filters.orderByAsc(propOrColumnName));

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
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or contains {@code null}, empty, blank, or comment-only elements or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder orderByAsc(final String... propNames) {
            addValidatedCondition(Filters.orderByAsc(propNames));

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
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or contains {@code null}, empty, blank, or comment-only elements or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder orderByAsc(final Collection<String> propNames) {
            addValidatedCondition(Filters.orderByAsc(propNames));

            return this;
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
         * @throws IllegalArgumentException if {@code propOrColumnName} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment, or if {@code propOrColumnName}
         *                                  begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or
         *                                  {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively as a whole token
         *                                  (so {@code where_x} is accepted), which cannot be nested inside a clause
         */
        public Builder orderByDesc(final String propOrColumnName) {
            addValidatedCondition(Filters.orderByDesc(propOrColumnName));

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
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or contains {@code null}, empty, blank, or comment-only elements or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder orderByDesc(final String... propNames) {
            addValidatedCondition(Filters.orderByDesc(propNames));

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
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or contains {@code null}, empty, blank, or comment-only elements or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder orderByDesc(final Collection<String> propNames) {
            addValidatedCondition(Filters.orderByDesc(propNames));

            return this;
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
         * @throws IllegalArgumentException if {@code condition} is {@code null}, is a {@link Criteria},
         *                                  uses {@code ON}/{@code USING}, is an empty predicate (a blank or comment-only
         *                                  {@link SqlExpression}), is an {@code ANY}/{@code ALL}/{@code SOME}
         *                                  quantified operand, is a standalone {@link SubQuery}, reports a {@code null} operator,
         *                                  reports the {@code ORDER_BY} operator without being an {@link OrderBy}, or is a clause condition
         *                                  with an operator other than {@code ORDER_BY} (an {@link SqlExpression} whose literal
         *                                  begins with a clause keyword counts as a clause condition and is rejected as well;
         *                                  pass only the ordering text). An empty {@link Junction} is
         *                                  accepted and renders its Boolean identity (for example {@code ORDER BY 1 = 0})
         */
        public Builder orderBy(final Condition condition) {
            N.checkArgNotNull(condition, cs.condition);

            validateClauseCondition(condition, Operator.ORDER_BY, "orderBy");

            if (condition.operator() == Operator.ORDER_BY) {
                addValidatedCondition(condition);
            } else {
                addValidatedCondition(new OrderBy(condition));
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
         * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or contains a {@code null}, empty, blank, or comment-only element or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder orderBy(final String... propNames) {
            addValidatedCondition(new OrderBy(propNames));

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
         * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, or comment-only or contains an unterminated block comment, if {@code direction} is {@code null},
         *                                  or if {@code propName} begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder orderBy(final String propName, final SortDirection direction) {
            addValidatedCondition(new OrderBy(propName, direction));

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
         * @param propName the first property name to order by
         * @param direction the sort direction for the first property
         * @param propName2 the second property name to order by
         * @param direction2 the sort direction for the second property
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if a property name is {@code null}, empty, blank, or comment-only or contains an unterminated block comment, or its sort direction is {@code null}
         *                                  (pairs are checked in signature order), if the two property names are equal, or if
         *                                  {@code propName} begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN},
         *                                  {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively
         *                                  as a whole token (so {@code where_x} is accepted), which cannot be nested inside a clause
         */
        public Builder orderBy(final String propName, final SortDirection direction, final String propName2, final SortDirection direction2) {
            checkSortEntry(propName, direction);
            checkSortEntry(propName2, direction2);
            checkNoDuplicatePropName(propName, propName2);

            addValidatedCondition(new OrderBy(Filters.expr(formatSortPair(propName, direction) + SK.COMMA_SPACE + formatSortPair(propName2, direction2))));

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
         * @param propName the first property name to order by
         * @param direction the sort direction for the first property
         * @param propName2 the second property name to order by
         * @param direction2 the sort direction for the second property
         * @param propName3 the third property name to order by
         * @param direction3 the sort direction for the third property
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if a property name is {@code null}, empty, blank, or comment-only or contains an unterminated block comment, or its sort direction is {@code null}
         *                                  (pairs are checked in signature order), if any two property names are equal, or if
         *                                  {@code propName} begins with a SQL clause keyword (for example {@code WHERE}, {@code JOIN},
         *                                  {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched case-insensitively
         *                                  as a whole token (so {@code where_x} is accepted), which cannot be nested inside a clause
         */
        public Builder orderBy(final String propName, final SortDirection direction, final String propName2, final SortDirection direction2,
                final String propName3, final SortDirection direction3) {
            checkSortEntry(propName, direction);
            checkSortEntry(propName2, direction2);
            checkSortEntry(propName3, direction3);
            checkNoDuplicatePropName(propName, propName2, propName3);

            addValidatedCondition(new OrderBy(Filters.expr(formatSortPair(propName, direction) + SK.COMMA_SPACE + formatSortPair(propName2, direction2)
                    + SK.COMMA_SPACE + formatSortPair(propName3, direction3))));

            return this;
        }

        private static String formatSortPair(final String propName, final SortDirection direction) {
            return QueryUtil.terminateLineComment(propName) + SK.SPACE + direction;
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
         * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or contains a {@code null}, empty, blank, or comment-only element or an element containing an unterminated block comment,
         *                                  or if the first property name begins with a SQL clause keyword (for example {@code WHERE},
         *                                  {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING}, matched
         *                                  case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be nested
         *                                  inside a clause
         */
        public Builder orderBy(final Collection<String> propNames) {
            N.checkArgNotEmpty(propNames, cs.propNames);

            addValidatedCondition(new OrderBy(propNames));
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
         * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or contains {@code null}, empty, blank, or comment-only elements or an element containing an unterminated block comment,
         *                                  if {@code direction} is {@code null}, or if the first property name begins with a SQL clause
         *                                  keyword (for example {@code WHERE}, {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with
         *                                  {@code ON}/{@code USING}, matched case-insensitively as a whole token (so {@code where_x} is
         *                                  accepted), which cannot be nested inside a clause
         */
        public Builder orderBy(final Collection<String> propNames, final SortDirection direction) {
            addValidatedCondition(new OrderBy(propNames, direction));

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
         * @throws IllegalArgumentException if {@code orders} is {@code null}, empty, contains a {@code null} entry,
         *                                  or contains {@code null}, empty, blank, or comment-only keys, keys containing an unterminated block comment,
         *                                  or {@code null} values, or if the first key begins with a SQL clause keyword (for example
         *                                  {@code WHERE}, {@code JOIN}, {@code LIMIT}, or {@code UNION}) or with {@code ON}/{@code USING},
         *                                  matched case-insensitively as a whole token (so {@code where_x} is accepted), which cannot be
         *                                  nested inside a clause
         */
        public Builder orderBy(final Map<String, SortDirection> orders) {
            addValidatedCondition(new OrderBy(orders));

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
         * @throws IllegalArgumentException if {@code limit} is {@code null} or does not report the LIMIT operator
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
            addValidatedCondition(Filters.limit(count));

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
            addValidatedCondition(Filters.limit(count, offset));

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
            addValidatedCondition(Filters.limit(expr));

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
         * @throws IllegalArgumentException if {@code subQuery} is {@code null}
         */
        public Builder union(final SubQuery subQuery) {
            addValidatedCondition(new Union(subQuery));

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
         * @throws IllegalArgumentException if {@code subQuery} is {@code null}
         */
        public Builder unionAll(final SubQuery subQuery) {
            addValidatedCondition(new UnionAll(subQuery));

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
         * @throws IllegalArgumentException if {@code subQuery} is {@code null}
         */
        public Builder intersect(final SubQuery subQuery) {
            addValidatedCondition(new Intersect(subQuery));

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
         * @throws IllegalArgumentException if {@code subQuery} is {@code null}
         */
        public Builder except(final SubQuery subQuery) {
            addValidatedCondition(new Except(subQuery));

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
         * @throws IllegalArgumentException if {@code subQuery} is {@code null}
         */
        public Builder minus(final SubQuery subQuery) {
            addValidatedCondition(new Minus(subQuery));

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
         *       the matching set-operation method, using the wrapped sub-query</li>
         *   <li>a {@link Join} (any join operator) is added as a join &mdash; joins accumulate and are not replaced</li>
         *   <li>any other (non-clause) condition is treated as a predicate and wrapped in a {@code WHERE} clause</li>
         * </ul>
         *
         * <p>As with the dedicated clause methods, adding a {@code WHERE}, {@code GROUP_BY}, {@code HAVING},
         * {@code ORDER_BY} or {@code LIMIT} clause <b>replaces</b> any existing clause of the same kind.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Criteria c = Criteria.builder()
         *     .add(Filters.equal("status", "active"))   // -> WHERE status = 'active'
         *     .add(new OrderBy("createdDate"))          // -> ORDER BY createdDate
         *     .add(new Limit(10))                       // -> LIMIT 10
         *     .build();
         * }</pre>
         *
         * @param condition the condition to add (must not be {@code null})
         * @return this Builder instance for method chaining
         * @throws IllegalArgumentException if {@code condition} is {@code null}, reports a {@code null} operator,
         *         is a nested {@link Criteria}, uses an
         *         {@code ON}/{@code USING} operator, is an {@code ANY}/{@code ALL}/{@code SOME} quantified operand,
         *         is a standalone {@link SubQuery},
         *         is an empty predicate (a blank or comment-only {@link SqlExpression}), reports a routed
         *         operator without being the corresponding clause type, or is a clause condition that cannot be
         *         routed: an {@link SqlExpression} whose literal begins with a clause keyword (for example
         *         {@code LIMIT 10}), or a non-{@link Join} condition reporting a JOIN, {@code OFFSET}, or
         *         {@code FOR UPDATE} operator
         */
        public Builder add(final Condition condition) {
            N.checkArgNotNull(condition, cs.condition);

            final Operator conditionOperator = condition.operator();

            if (conditionOperator == null) {
                throw new IllegalArgumentException("Invalid condition for Criteria: operator must not be null");
            }

            switch (conditionOperator) {
                case LIMIT:
                    limit(requireConditionType(condition, Limit.class));
                    break;

                case ORDER_BY:
                    orderBy(condition);
                    break;

                case GROUP_BY:
                    groupBy(condition);
                    break;

                case HAVING:
                    having(condition);
                    break;

                case WHERE:
                    where(condition);
                    break;

                case UNION:
                    checkSubQuery(requireConditionType(condition, Union.class).subQuery());
                    addValidatedCondition(condition);
                    break;

                case UNION_ALL:
                    checkSubQuery(requireConditionType(condition, UnionAll.class).subQuery());
                    addValidatedCondition(condition);
                    break;

                case INTERSECT:
                    checkSubQuery(requireConditionType(condition, Intersect.class).subQuery());
                    addValidatedCondition(condition);
                    break;

                case EXCEPT:
                    checkSubQuery(requireConditionType(condition, Except.class).subQuery());
                    addValidatedCondition(condition);
                    break;

                case MINUS:
                    checkSubQuery(requireConditionType(condition, Minus.class).subQuery());
                    addValidatedCondition(condition);
                    break;

                case JOIN, LEFT_JOIN, RIGHT_JOIN, FULL_JOIN, CROSS_JOIN, INNER_JOIN, NATURAL_JOIN:
                    addValidatedCondition(requireConditionType(condition, Join.class));
                    break;

                default:
                    validateClauseCondition(condition, Operator.WHERE, "add");
                    addValidatedCondition(new Where(condition));
                    break;
            }

            return this;
        }

        /**
         * Casts the given condition to the expected type, or rejects it.
         *
         * @param <T> the expected condition type
         * @param cond the condition to check
         * @param expectedType the condition type required for the condition's operator
         * @return {@code cond} cast to {@code expectedType}
         * @throws IllegalArgumentException if {@code cond} is not an instance of {@code expectedType}
         */
        private static <T extends Condition> T requireConditionType(final Condition cond, final Class<T> expectedType) {
            if (!expectedType.isInstance(cond)) {
                throw new IllegalArgumentException("Invalid condition for operator " + cond.operator() + ": expected " + expectedType.getSimpleName()
                        + " but was " + cond.getClass().getSimpleName());
            }

            return expectedType.cast(cond);
        }

        /**
         * Rejects a repeated property name in the fixed-arity {@code groupBy}/{@code orderBy} overloads.
         * Those overloads are backed by a map keyed on the property name, so a repeated name would otherwise
         * collapse silently (keeping only the last sort direction). {@code null} names are skipped; the
         * overloads reject them first through {@code checkSortEntry}.
         *
         * @param propNames the property names supplied to the overload, in call order
         * @throws IllegalArgumentException if any two of the given names are equal
         */
        private static void checkNoDuplicatePropName(final String... propNames) {
            for (int i = 0; i < propNames.length; i++) {
                if (propNames[i] == null) {
                    continue;
                }

                for (int j = i + 1; j < propNames.length; j++) {
                    if (propNames[i].equals(propNames[j])) {
                        throw new IllegalArgumentException("Duplicate property name: " + propNames[i]);
                    }
                }
            }
        }

        /**
         * Validates that the given condition can be wrapped in (or used directly as) the clause
         * identified by {@code expectedOperator}: it must not be a nested {@link Criteria}, an
         * {@code ON}/{@code USING} condition, or an empty predicate; and if it is itself a clause
         * condition, its operator must equal {@code expectedOperator} and its type must be the
         * clause implementation that operator requires.
         *
         * @param cond the condition to validate (must not be {@code null})
         * @param expectedOperator the operator of the target clause
         * @param methodName the name of the calling builder method, used in error messages
         * @throws IllegalArgumentException if {@code cond} is a nested {@link Criteria}, uses an
         *         {@code ON}/{@code USING} operator, is an empty predicate, or is a clause condition
         *         whose operator or type does not match the target clause
         */
        private void validateClauseCondition(final Condition cond, final Operator expectedOperator, final String methodName) {
            if (cond instanceof Criteria) {
                throw new IllegalArgumentException("Invalid condition for " + methodName + ": nested Criteria is not supported");
            }

            if (isOnOrUsing(cond)) {
                throw new IllegalArgumentException("Invalid condition for " + methodName + ": ON/USING conditions are not supported");
            }

            if (isEmptyPredicate(cond)) {
                throw new IllegalArgumentException("Invalid condition for " + methodName + ": empty predicates are not supported");
            }

            if (isClause(cond)) {
                if (cond.operator() != expectedOperator) {
                    // An SqlExpression whose literal begins with a clause keyword is treated as a clause, but its
                    // operator is Operator.EMPTY (which renders as ""); describe the condition itself so the
                    // message never trails off with nothing after "but got".
                    final String actual = cond instanceof SqlExpression ? cond.getClass().getSimpleName() + " \"" + ((SqlExpression) cond).literal() + "\""
                            : cond.getClass().getSimpleName() + " with operator " + cond.operator();

                    throw new IllegalArgumentException("Invalid condition for " + methodName + ": expected " + expectedOperator
                            + " or non-clause condition, but got " + actual
                            + (cond instanceof SqlExpression
                                    ? "; a raw expression must not begin with a clause keyword: pass only the clause body to the builder method for that clause"
                                    : ""));
                }

                if (!(cond instanceof Clause)) {
                    throw new IllegalArgumentException("Invalid condition for " + methodName + ": operator " + expectedOperator + " requires a Clause");
                }

                final Class<? extends Clause> expectedClauseType = expectedClauseType(expectedOperator);

                if (expectedClauseType != null && !expectedClauseType.isInstance(cond)) {
                    throw new IllegalArgumentException("Invalid condition for " + methodName + ": operator " + expectedOperator + " requires "
                            + expectedClauseType.getSimpleName() + ", but got " + cond.getClass().getName());
                }
            }
        }

        /**
         * Returns the {@link Clause} implementation required for the given singleton clause
         * operator (WHERE, GROUP BY, HAVING, or ORDER BY).
         *
         * @param operator the operator to map
         * @return the required clause type, or {@code null} if the operator has no specific clause
         *         type requirement
         */
        private static Class<? extends Clause> expectedClauseType(final Operator operator) {
            if (operator == Operator.WHERE) {
                return Where.class;
            } else if (operator == Operator.GROUP_BY) {
                return GroupBy.class;
            } else if (operator == Operator.HAVING) {
                return Having.class;
            } else if (operator == Operator.ORDER_BY) {
                return OrderBy.class;
            }

            return null;
        }

        /**
         * Validates that the given collection of conditions is not {@code null} and that each element
         * is a valid clause-level condition (has a clause operator and the correct implementation type).
         *
         * @param conditions the conditions to validate; must not be {@code null}
         * @throws IllegalArgumentException if {@code conditions} is {@code null}, or if any element is {@code null}, reports a
         *         {@code null} or non-clause operator, or is not an instance of the condition type its operator requires
         */
        private void checkConditions(final Collection<? extends Condition> conditions) {
            N.checkArgNotNull(conditions, cs.conditions);

            for (final Condition cond : conditions) {
                checkCondition(cond);
            }
        }

        /**
         * Validates that the given array of conditions is not {@code null} and that each element
         * is a valid clause-level condition (has a clause operator and the correct implementation type).
         *
         * @param conditions the conditions to validate; must not be {@code null}
         * @throws IllegalArgumentException if {@code conditions} is {@code null}, or if any element is {@code null}, reports a
         *         {@code null} or non-clause operator, or is not an instance of the condition type its operator requires
         */
        private void checkConditions(final Condition... conditions) {
            N.checkArgNotNull(conditions, cs.conditions);

            for (final Condition cond : conditions) {
                checkCondition(cond);
            }
        }

        /**
         * Validates that a single condition is a valid clause-level condition for a {@code Criteria};
         * see the {@link Criteria} constructor for the exact rules.
         *
         * @param cond the condition to validate (must not be {@code null})
         * @throws IllegalArgumentException if {@code cond} is {@code null}, reports a {@code null} or non-clause operator,
         *         or is not an instance of the condition type its operator requires
         */
        private void checkCondition(final Condition cond) {
            validateCriteriaCondition(cond);
        }

        /**
         * Adds a single condition to this builder. If the condition is a singleton clause
         * (WHERE, GROUP BY, HAVING, ORDER BY, or LIMIT), any previously added clause of the same
         * kind is replaced in place (keeping its position in {@link Criteria#conditions()}); otherwise the
         * condition is appended.
         *
         * @param cond the condition to add; assumed already validated by {@link #checkCondition(Condition)}
         */
        private void addCondition(final Condition cond) {
            if (isSingletonClause(cond.operator())) {
                final Operator operator = cond.operator();

                for (int i = 0, size = conditions.size(); i < size; i++) {
                    if (conditions.get(i).operator() == operator) {
                        // Replace in place so the clause keeps its position; equals()/hashCode() compare the
                        // ordered list, so re-setting a clause must not depend on replacement history.
                        conditions.set(i, cond);
                        return;
                    }
                }
            }

            conditions.add(cond);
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
            checkCondition(cond);
            addCondition(cond);
        }

        /**
         * Validates and adds the given conditions to this builder; singleton clauses replace any
         * existing clause of the same kind, all others are appended in order.
         *
         * @param conditions the conditions to add (must not be {@code null})
         * @throws IllegalArgumentException if {@code conditions} is {@code null}, or if any element is {@code null}, reports a
         *         {@code null} or non-clause operator, or is not an instance of the condition type its operator requires
         */
        private void addConditions(final Condition... conditions) {
            N.checkArgNotNull(conditions, cs.conditions);

            final Condition[] conditionsCopy = conditions.clone();
            checkConditions(conditionsCopy);

            for (final Condition cond : conditionsCopy) {
                addCondition(cond);
            }
        }

        /**
         * Validates and adds the given conditions to this builder; singleton clauses replace any
         * existing clause of the same kind, all others are appended in order.
         *
         * @param conditions the conditions to add (must not be {@code null})
         * @throws IllegalArgumentException if {@code conditions} is {@code null}, or if any element is {@code null}, reports a
         *         {@code null} or non-clause operator, or is not an instance of the condition type its operator requires
         */
        private void addConditions(final Collection<? extends Condition> conditions) {
            N.checkArgNotNull(conditions, cs.conditions);

            final List<? extends Condition> conditionsCopy = new ArrayList<>(conditions);
            checkConditions(conditionsCopy);

            for (final Condition cond : conditionsCopy) {
                addCondition(cond);
            }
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
         *         no longer matches the clause type required by its operator, or duplicates a singleton clause
         */
        public Criteria build() {
            return new Criteria(this.selectModifier, conditions);
        }

        //    /**
        //     * Backward-compatible alias type for {@link Builder}.
        //     *
        //     * <p>This nested type is retained for source compatibility with existing
        //     * code that references {@code Filters.Builder.CB} explicitly.</p>
        //     */
        //    public static final class CB extends Builder {
        //
        //        private CB() {
        //            // utility class.
        //        }
        //    }
    }
}
