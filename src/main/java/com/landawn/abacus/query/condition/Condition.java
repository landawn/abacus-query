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

import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;

/**
 * The base interface for all query conditions.
 * Standard conditions are structurally stable objects that represent various types of query criteria,
 * such as equality checks, comparisons, composable operations, and SQL clauses.
 *
 * <p>This interface defines the contract that all conditions must follow, providing
 * methods for operator access, parameter management, and SQL representation.
 * Composable operations (AND, OR, NOT, XOR) are available on the abstract implementation
 * {@link ComposableCondition}. Conditions are designed to be composable, allowing
 * complex queries to be built from simple building blocks.</p>
 *
 * <p><b>Type-system note:</b> {@code Condition} is the legacy umbrella for several different SQL-node
 * roles: boolean predicates, scalar/raw expressions, quantified operands, subqueries, and whole clauses.
 * It does not mean “boolean predicate”, and a method accepting this type may support only a documented
 * subset. New APIs should prefer a role-specific type or a deliberately named raw-SQL escape hatch;
 * existing APIs validate roles at construction time.</p>
 *
 * <p>Standard implementations do not expose mutable condition structure after construction. This interface
 * intentionally does not claim the general-purpose {@code Immutable} marker: parameter values and custom
 * {@code Condition} implementations cannot be deep-copied in general, and their state may affect rendering,
 * equality, or hash codes. Callers must not mutate retained values while a condition is in use.</p>
 *
 * <p>Common implementations include:</p>
 * <ul>
 *   <li><b>Comparison conditions:</b> {@code Equal}, {@code NotEqual}, {@code GreaterThan},
 *       {@code LessThan}, {@code GreaterThanOrEqual}, {@code LessThanOrEqual}</li>
 *   <li><b>Range conditions:</b> {@code Between}, {@code NotBetween}</li>
 *   <li><b>Pattern matching:</b> {@code Like}, {@code NotLike}</li>
 *   <li><b>Null checks:</b> {@code IsNull}, {@code IsNotNull}</li>
 *   <li><b>Collection operations:</b> {@code In}, {@code NotIn}</li>
 *   <li><b>Composable operations:</b> {@code And}, {@code Or}, {@code Not}</li>
 *   <li><b>SQL clauses and criteria:</b> {@code Where}, {@code Having}, {@code GroupBy}, {@code OrderBy}, {@code Join}, {@code Criteria}</li>
 *   <li><b>Subquery operations:</b> {@code SubQuery}, {@code InSubQuery}, {@code NotInSubQuery}, {@code Exists}, {@code NotExists}, {@code All}, {@code Any}, {@code Some}</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Create conditions via Filters factory
 * Condition ageCondition = Filters.greaterThan("age", 18);
 * Condition statusCondition = Filters.equal("status", "active");
 *
 * // Combine conditions using Filters.and() / Filters.or()
 * Condition combined = Filters.and(ageCondition, statusCondition);
 *
 * // Use in queries
 * var query = PSC.select("*")
 *     .from("users")
 *     .where(combined)
 *     .build();
 *
 * // Inspect the condition's values in SQL order
 * ImmutableList<Object> params = combined.parameters();   // [18, "active"]
 * }</pre>
 *
 * @see Filters
 * @see AbstractCondition
 * @see ComposableCondition
 */
public interface Condition {
    /**
     * Returns the operator associated with this condition.
     * The operator determines the type of comparison or operation performed.
     *
     * <p>Each condition has exactly one operator that defines its behavior.
     * For example, an Equal condition has the EQUAL operator, while an
     * And condition has the AND operator.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Condition eq = Filters.equal("status", "active");
     * Operator op = eq.operator();   // Operator.EQUAL
     *
     * Condition between = Filters.between("age", 18, 65);
     * Operator betweenOp = between.operator();   // Operator.BETWEEN
     *
     * Condition combined = Filters.and(eq, between);
     * Operator andOp = combined.operator();   // Operator.AND
     * }</pre>
     *
     * @return the operator for this condition; standard constructed implementations return a
     *         non-{@code null} value (a {@code null} is possible only in an uninitialized
     *         serialization-framework instance or a non-conforming custom implementation)
     */
    Operator operator();

    /**
     * Returns the values carried by this condition in SQL encounter order. Nested conditions
     * contribute their own values. A plain {@link SqlExpression} contributes none, even if its
     * text contains a placeholder. Use the built query's SQL and parameters together for execution.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Condition eq = Filters.equal("name", "John");
     * ImmutableList<Object> params = eq.parameters();   // ["John"]
     *
     * Condition between = Filters.between("age", 18, 65);
     * ImmutableList<Object> rangeParams = between.parameters();   // [18, 65]
     *
     * Condition combined = Filters.and(eq, between);
     * ImmutableList<Object> allParams = combined.parameters();   // ["John", 18, 65]
     * }</pre>
     *
     * @return an immutable list of parameter values; never {@code null} (an empty list is returned
     *         when there are no parameters)
     */
    ImmutableList<Object> parameters();

    /**
     * Returns a diagnostic SQL representation of this condition using the specified naming policy.
     * Standard comparisons inline their values. Raw and builder-backed subqueries can still contain
     * placeholders, so the result may include both literals and placeholders.
     * The naming policy determines how property names are formatted in the output.
     * Standard renderers terminate trailing {@code --} and {@code #} line comments in embedded
     * fragments before appending operators, separators, or closing parentheses. Supply your own
     * line break after an H2 {@code //} comment in a raw fragment.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Condition eq = Filters.equal("firstName", "John");
     *
     * // No change to property names
     * String noChange = eq.toSql(NamingPolicy.NO_CHANGE);       // "firstName = 'John'"
     *
     * // Convert to lower case with underscores (snake_case)
     * String lower = eq.toSql(NamingPolicy.SNAKE_CASE);   // "first_name = 'John'"
     *
     * // Convert to upper case with underscores (SCREAMING_SNAKE_CASE)
     * String upper = eq.toSql(NamingPolicy.SCREAMING_SNAKE_CASE);   // "FIRST_NAME = 'John'"
     * }</pre>
     *
     * @param namingPolicy the policy for formatting property names; a {@code null} naming policy is
     *                     treated as {@link NamingPolicy#NO_CHANGE} by the standard implementations
     * @return a SQL representation of this condition
     * @throws IllegalArgumentException if this condition, or a condition nested in it, holds a value that cannot be
     *                                  rendered (for example a {@code NaN} or infinite {@link Float}/{@link Double}),
     *                                  or if a {@link SubQuery} it contains cannot be rendered, as documented for
     *                                  {@link SubQuery#toSql(NamingPolicy)}
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    String toSql(NamingPolicy namingPolicy);
}
