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

/**
 * Represents the SQL SOME operator for use with subqueries.
 * The SOME operator returns {@code true} if the comparison is true for at least one
 * value returned by the subquery. It's functionally equivalent to the ANY operator
 * in SQL. The operator is used with a comparison operator (=, !=, &gt;, &lt;, &gt;=, &lt;=)
 * to compare a value against a set of values from a subquery.
 *
 * <p>Comparison behavior:</p>
 * <ul>
 *   <li>= SOME: true if equal to any value in the subquery (equivalent to IN)</li>
 *   <li>&gt; SOME: true if greater than at least one value (greater than the minimum)</li>
 *   <li>&lt; SOME: true if less than at least one value (less than the maximum)</li>
 *   <li>!= SOME: true if different from at least one value</li>
 *   <li>&gt;= SOME: true if greater than or equal to at least one value (greater than or equal to the minimum)</li>
 *   <li>&lt;= SOME: true if less than or equal to at least one value (less than or equal to the maximum)</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Find employees earning more than SOME managers
 * SubQuery managerSalaries = Filters.subQuery("SELECT salary FROM employees WHERE role = 'manager'");
 * Some someCondition = new Some(managerSalaries);
 * Condition earnsMore = Filters.greaterThan("salary", someCondition);
 * // SQL: salary > SOME (SELECT salary FROM employees WHERE role = 'manager')
 *
 * // Find products cheaper than SOME competitor products
 * SubQuery competitorPrices = Filters.subQuery("SELECT price FROM competitor_products");
 * Some somePrice = new Some(competitorPrices);
 * Condition cheaper = Filters.lessThan("price", somePrice);
 * // SQL: price < SOME (SELECT price FROM competitor_products)
 * }</pre>
 *
 * <p><b>&#9888;&#65039;</b> When the subquery returns no rows, {@code x op SOME (...)} is {@code false}
 * for every operator. With returned {@code NULL} values, the result is unknown unless another
 * comparison is true.</p>
 *
 * <p>A structured subquery with a known, non-wildcard projection must select exactly one column.
 * Raw SQL and wildcard projections cannot be checked for arity and are left to the database.</p>
 *
 * <p>Relationship to ANY and ALL:</p>
 * <ul>
 *   <li>SOME and ANY are functionally equivalent - both return true if condition matches at least one value</li>
 *   <li>ALL requires the condition to be true for all values</li>
 *   <li>For a nonempty subquery, a true ALL comparison also makes SOME/ANY true; for an empty
 *       subquery, SOME/ANY is false while ALL is true</li>
 * </ul>
 *
 * <p><b>&#9888;&#65039;</b> Although this class extends {@link ComposableCell}, the inherited composition methods
 * ({@code and()}, {@code or()}, {@code not()}, {@code xor()}) are unavailable for SOME conditions and throw
 * {@link IllegalArgumentException}, because a quantified-subquery operand can only appear as the
 * right-hand side of a comparison.</p>
 *
 * @see All
 * @see Any
 * @see SubQuery
 * @see ComposableCell
 */
public class Some extends ComposableCell {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Some instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Some() {
    }

    /**
     * Creates a new SOME condition with the specified subquery.
     * The SOME operator must be used with a comparison operator in the containing condition.
     * A structured subquery with an explicit, non-wildcard projection must project exactly one
     * property because a scalar comparison cannot consume a multi-column row value. Raw SQL and
     * wildcard projections have unknown arity and are accepted without inspection.
     *
     * <p>The SOME operator is typically used in scenarios where you want to find records
     * that meet a criterion compared to at least one value from another dataset. It's
     * particularly useful for finding records that exceed minimum thresholds or fall
     * below maximum limits from a dynamic set of values.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery deptBudgets = Filters.subQuery("SELECT budget FROM departments");
     * Some someCondition = new Some(deptBudgets);
     * someCondition.toString();
     * // returns "SOME (SELECT budget FROM departments)"
     * // Typically used as the right-hand value of a comparison, e.g.:
     * //   WHERE project_cost < SOME (SELECT budget FROM departments)
     * // Matches projects that cost less than at least one department's budget.
     *
     * // A null subquery is rejected
     * Some bad = new Some((SubQuery) null);
     * // throws IllegalArgumentException
     * }</pre>
     *
     * @param subQuery the subquery that returns values to compare against (must not be {@code null});
     *                 a structured subquery with an explicit, non-wildcard projection must select
     *                 exactly one property
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}, reports a {@code null} operator, or is a structured
     *                                  subquery with a known, non-wildcard projection arity other than one
     */
    public Some(final SubQuery subQuery) {
        super(Operator.SOME, checkSubQuery(subQuery));
    }

    /**
     * Returns the subquery used by this SOME condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Retrieve the wrapped subquery
     * SubQuery subQuery = Filters.subQuery("SELECT salary FROM employees WHERE role = 'manager'");
     * Some some = new Some(subQuery);
     * SubQuery retrieved = some.subQuery();
     * // returns the subquery passed to the constructor
     *
     * // The wrapped subquery is also what condition() returns
     * boolean sameAsCondition = some.subQuery() == some.condition();
     * // returns true
     * }</pre>
     *
     * @return the {@link SubQuery} supplied at construction time, or {@code null} for an uninitialized
     *         serialization-framework instance
     * @throws IllegalArgumentException if an overridden {@link #condition()} returns a non-subquery operand
     */
    public SubQuery subQuery() {
        return asSubQuery(condition(), operator);
    }
}
