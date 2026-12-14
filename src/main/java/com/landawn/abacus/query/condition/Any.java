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
 * Represents the SQL ANY operator for use with subqueries.
 * The ANY operator returns {@code true} if the comparison is true for ANY of the values returned by the subquery.
 *
 * <p>ANY is typically used with comparison operators (=, !=, &gt;, &lt;, &gt;=, &lt;=) and a subquery.
 * The condition is satisfied if the comparison is true for at least one value from the subquery.
 * This provides a powerful way to compare a value against a set of values returned by a subquery.</p>
 *
 * <p>Common usage patterns:</p>
 * <ul>
 *   <li>salary &gt; ANY (subquery) - true if salary is greater than at least one value from subquery</li>
 *   <li>price &lt;= ANY (subquery) - true if price is less than or equal to at least one value</li>
 *   <li>id = ANY (subquery) - equivalent to id IN (subquery)</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Find products with price greater than ANY product in category 'Electronics'
 * SubQuery electronicsQuery = Filters.subQuery(
 *     "SELECT price FROM products WHERE category = 'Electronics'"
 * );
 * Any anyPrice = new Any(electronicsQuery);
 * Condition aboveAny = Filters.greaterThan("price", anyPrice);
 * // SQL: price > ANY (SELECT price FROM products WHERE category = 'Electronics')
 *
 * // Find employees whose salary equals ANY manager salary
 * SubQuery managerSalaries = Filters.subQuery(
 *     "SELECT salary FROM employees WHERE is_manager = true"
 * );
 * Any anyManagerSalary = new Any(managerSalaries);
 * Condition matchesManager = Filters.equal("salary", anyManagerSalary);
 * // SQL: salary = ANY (SELECT salary FROM employees WHERE is_manager = true)
 * }</pre>
 *
 * <p>Behavior with different operators:</p>
 * <ul>
 *   <li>= ANY: true if equal to any value in the subquery (equivalent to IN)</li>
 *   <li>&gt; ANY: true if greater than at least one value (greater than the minimum)</li>
 *   <li>&lt; ANY: true if less than at least one value (less than the maximum)</li>
 *   <li>!= ANY: true if different from at least one value</li>
 *   <li>&gt;= ANY: true if greater than or equal to at least one value (greater than or equal to the minimum)</li>
 *   <li>&lt;= ANY: true if less than or equal to at least one value (less than or equal to the maximum)</li>
 * </ul>
 *
 * <p><b>&#9888;&#65039;</b> When the subquery returns no rows, {@code x op ANY (...)} is {@code false}
 * for every operator. With returned {@code NULL} values, the result is unknown unless another
 * comparison is true.</p>
 *
 * <p>A structured subquery with a known, non-wildcard projection must select exactly one column.
 * Raw SQL and wildcard projections cannot be checked for arity and are left to the database.</p>
 *
 * <p>Relationship to ALL and SOME:</p>
 * <ul>
 *   <li>ANY and SOME are functionally equivalent - both return true if condition matches at least one value</li>
 *   <li>ALL requires the condition to be true for all values</li>
 *   <li>For a nonempty subquery, a true ALL comparison also makes ANY/SOME true; for an empty
 *       subquery, ANY/SOME is false while ALL is true</li>
 * </ul>
 *
 * <p><b>&#9888;&#65039;</b> Although this class extends {@link ComposableCell}, the inherited composition methods
 * ({@code and()}, {@code or()}, {@code not()}, {@code xor()}) are unavailable for ANY conditions and throw
 * {@link IllegalArgumentException}, because a quantified-subquery operand can only appear as the
 * right-hand side of a comparison.</p>
 *
 * @see All
 * @see Some
 * @see SubQuery
 * @see ComposableCell
 */
public class Any extends ComposableCell {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Any instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Any() {
    }

    /**
     * Creates a new ANY condition with the specified subquery.
     * The ANY operator is used in conjunction with comparison operators to test
     * if the comparison is true for any value returned by the subquery.
     * A structured subquery with an explicit, non-wildcard projection must project exactly one
     * property because a scalar comparison cannot consume a multi-column row value. Raw SQL and
     * wildcard projections have unknown arity and are accepted without inspection.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery budgetQuery = Filters.subQuery(
     *     "SELECT budget FROM departments WHERE region = 'West'"
     * );
     * Any anyBudget = new Any(budgetQuery);
     * anyBudget.toString();
     * // returns "ANY (SELECT budget FROM departments WHERE region = 'West')"
     * // Typically used as the right-hand value of a comparison, e.g.:
     * //   WHERE expense > ANY (SELECT budget FROM departments WHERE region = 'West')
     * // Matches expenses greater than at least one department budget in the West region.
     *
     * // A null subquery is rejected
     * Any bad = new Any((SubQuery) null);
     * // throws IllegalArgumentException
     * }</pre>
     *
     * @param subQuery the subquery that returns values to compare against (must not be {@code null});
     *                 a structured subquery with an explicit, non-wildcard projection must select
     *                 exactly one property
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}, reports a {@code null} operator, or is a structured
     *                                  subquery with a known, non-wildcard projection arity other than one
     */
    public Any(final SubQuery subQuery) {
        super(Operator.ANY, checkSubQuery(subQuery));
    }

    /**
     * Returns the subquery used by this ANY condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Retrieve the wrapped subquery
     * SubQuery subQuery = Filters.subQuery("SELECT price FROM products WHERE category = 'Electronics'");
     * Any any = new Any(subQuery);
     * SubQuery retrieved = any.subQuery();
     * // returns the subquery passed to the constructor
     *
     * // The wrapped subquery is also what condition() returns
     * boolean sameAsCondition = any.subQuery() == any.condition();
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
