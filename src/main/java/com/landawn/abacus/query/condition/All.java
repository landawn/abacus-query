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
 * Represents the SQL ALL operator for use with subqueries.
 * The ALL operator returns {@code true} if the comparison is true for ALL values returned by the subquery.
 *
 * <p>ALL is used with comparison operators (=, !=, &gt;, &lt;, &gt;=, &lt;=) and a subquery.
 * The condition is satisfied only if the comparison is true for every value from the subquery.
 * This provides a way to ensure a value meets a criterion compared to an entire set of values.</p>
 *
 * <p>Common usage patterns:</p>
 * <ul>
 *   <li>salary &gt; ALL (subquery) - true if salary is greater than every value (greater than maximum)</li>
 *   <li>price &lt; ALL (subquery) - true if price is less than every value (less than minimum)</li>
 *   <li>score &gt;= ALL (subquery) - true if score is greater than or equal to all values</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Find products more expensive than ALL products in 'Electronics' category
 * SubQuery electronicsQuery = Filters.subQuery(
 *     "SELECT price FROM products WHERE category = 'Electronics'"
 * );
 * All allElectronics = new All(electronicsQuery);
 * Condition moreExpensive = Filters.greaterThan("price", allElectronics);
 * // SQL: price > ALL (SELECT price FROM products WHERE category = 'Electronics')
 *
 * // Find employees earning more than ALL managers
 * SubQuery managerSalaries = Filters.subQuery(
 *     "SELECT salary FROM employees WHERE is_manager = true"
 * );
 * All allManagers = new All(managerSalaries);
 * Condition higherSalary = Filters.greaterThan("salary", allManagers);
 * // SQL: salary > ALL (SELECT salary FROM employees WHERE is_manager = true)
 * }</pre>
 *
 * <p>Behavior with different operators:</p>
 * <ul>
 *   <li>&gt; ALL: true if greater than the maximum value in subquery</li>
 *   <li>&lt; ALL: true if less than the minimum value in subquery</li>
 *   <li>= ALL: true if equal to every value (only possible if all returned values are identical, or if the subquery returns no rows)</li>
 *   <li>!= ALL: true if different from every value (exactly equivalent to NOT IN, including its NULL behavior)</li>
 *   <li>&gt;= ALL: true if greater than or equal to the maximum value</li>
 *   <li>&lt;= ALL: true if less than or equal to the minimum value</li>
 * </ul>
 *
 * <p><b>&#9888;&#65039;</b> When the subquery returns no rows, {@code x op ALL (...)} is vacuously
 * {@code true} for every operator. With returned {@code NULL} values, the result is unknown unless
 * another comparison is false.</p>
 *
 * <p>A structured subquery with a known, non-wildcard projection must select exactly one column.
 * Raw SQL and wildcard projections cannot be checked for arity and are left to the database.</p>
 *
 * <p>Relationship to ANY and SOME:</p>
 * <ul>
 *   <li>ALL requires the condition to be true for every value in the subquery</li>
 *   <li>ANY and SOME require the condition to be true for at least one value (they are synonyms)</li>
 *   <li>For a nonempty subquery, a true ALL comparison also makes the corresponding ANY/SOME comparison true;
 *       for an empty subquery, ALL is true while ANY/SOME is false</li>
 * </ul>
 *
 * <p><b>&#9888;&#65039;</b> Although this class extends {@link ComposableCell}, the inherited composition methods
 * ({@code and()}, {@code or()}, {@code not()}, {@code xor()}) are unavailable for ALL conditions and throw
 * {@link IllegalArgumentException}, because a quantified-subquery operand can only appear as the
 * right-hand side of a comparison.</p>
 *
 * @see Any
 * @see Some
 * @see SubQuery
 * @see ComposableCell
 */
public class All extends ComposableCell {

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized All instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    All() {
    }

    /**
     * Creates a new ALL condition with the specified subquery.
     * The ALL operator ensures that a comparison is true for every value returned by the subquery.
     * A structured subquery with an explicit, non-wildcard projection must project exactly one
     * property because a scalar comparison cannot consume a multi-column row value. Raw SQL and
     * wildcard projections have unknown arity and are accepted without inspection.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SubQuery competitorPrices = Filters.subQuery(
     *     "SELECT price FROM competitor_products WHERE product_type = 'Premium'"
     * );
     * All allCompetitors = new All(competitorPrices);
     * allCompetitors.toString();
     * // returns "ALL (SELECT price FROM competitor_products WHERE product_type = 'Premium')"
     * // Typically used as the right-hand value of a comparison, e.g.:
     * //   WHERE our_price > ALL (SELECT price FROM competitor_products WHERE product_type = 'Premium')
     *
     * // A null subquery is rejected
     * All bad = new All((SubQuery) null);
     * // throws IllegalArgumentException
     * }</pre>
     *
     * @param subQuery the subquery that returns values to compare against (must not be {@code null});
     *                 a structured subquery with an explicit, non-wildcard projection must select
     *                 exactly one property
     * @throws IllegalArgumentException if {@code subQuery} is {@code null}, reports a {@code null} operator, or is a structured
     *                                  subquery with a known, non-wildcard projection arity other than one
     */
    public All(final SubQuery subQuery) {
        super(Operator.ALL, checkSubQuery(subQuery));
    }

    /**
     * Returns the subquery used by this ALL condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Retrieve the wrapped subquery
     * SubQuery subQuery = Filters.subQuery("SELECT price FROM products WHERE in_stock = true");
     * All all = new All(subQuery);
     * SubQuery retrieved = all.subQuery();
     * // returns the subquery passed to the constructor
     *
     * // The wrapped subquery is also what condition() returns
     * boolean sameAsCondition = all.subQuery() == all.condition();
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
