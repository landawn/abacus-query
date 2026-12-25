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
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.N;

/**
 * Represents an ON clause used in SQL JOIN operations.
 * The ON clause specifies the join condition between tables, providing maximum flexibility
 * for defining how tables should be related in a join operation.
 *
 * <p>Key features of ON clause:
 * <ul>
 *   <li>Supports joins on columns with different names</li>
 *   <li>Allows complex join conditions with AND/OR logic</li>
 *   <li>Can include additional filtering conditions beyond equality</li>
 *   <li>Supports expressions and functions in join conditions</li>
 *   <li>More flexible than USING clause but more verbose</li>
 * </ul>
 *
 * <p>Common usage patterns:
 * <ul>
 *   <li>Simple foreign key joins: {@code t1.id = t2.foreign_id}</li>
 *   <li>Composite key joins: multiple equality conditions with AND</li>
 *   <li>Range joins: using BETWEEN or inequality operators</li>
 *   <li>Conditional joins: including business logic in the join</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Simple column equality join
 * On on1 = new On("orders.customer_id", "customers.id");
 * // SQL: ON orders.customer_id = customers.id
 *
 * // Used in a JOIN
 * InnerJoin join = new InnerJoin("customers", on1);
 * // SQL: INNER JOIN customers ON orders.customer_id = customers.id
 *
 * // Complex condition combining multiple expressions in a single ON
 * On complexJoin = new On(Filters.and(
 *     Filters.expr("o.customer_id = c.id"),
 *     Filters.expr("o.order_date > c.registration_date")
 * ));
 * LeftJoin leftJoin = new LeftJoin("customers c", complexJoin);
 * // SQL: LEFT JOIN customers c ON ((o.customer_id = c.id) AND (o.order_date > c.registration_date))
 *
 * // Multiple join conditions using Map (composite key)
 * Map<String, String> joinMap = new LinkedHashMap<>();
 * joinMap.put("emp.department_id", "dept.id");
 * joinMap.put("emp.location_id", "dept.location_id");
 * On on3 = new On(joinMap);
 * // The wrapped condition is an And of two Equals, which renders as:
 * // ON ((emp.department_id = dept.id) AND (emp.location_id = dept.location_id))
 *
 * // Join with an additional filter inside the ON condition
 * On filteredJoin = new On(Filters.and(
 *     Filters.expr("products.category_id = categories.id"),
 *     Filters.equal("categories.active", true)
 * ));
 * RightJoin rightJoin = new RightJoin("categories", filteredJoin);
 * // SQL: RIGHT JOIN categories ON ((products.category_id = categories.id) AND (categories.active = true))
 * }</pre>
 *
 * @see Using
 * @see Join
 * @see InnerJoin
 * @see LeftJoin
 * @see RightJoin
 * @see FullJoin
 * @see CrossJoin
 * @see NaturalJoin
 * @see Cell
 */
public class On extends Cell {

    // False on deserialized/uninitialized instances so Join never skips validating a tampered operand.
    private transient final boolean validatedState;

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized On instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    On() {
        validatedState = false;
    }

    /**
     * Creates an ON clause with a custom condition.
     * This is the most flexible constructor, accepting any predicate that is acyclic and does not
     * contain a clause, connector, quantified-subquery operand, or {@link SqlExpression} with no SQL tokens,
     * an unterminated block comment, an ambiguous MyBatis {@code #{...}} marker (or escaped <code>\#{</code>),
     * or a MySQL executable comment hiding a delimiter. It is typically used for
     * complex joins that go beyond simple column equality.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Simple equality using SqlExpression
     * On on1 = new On(Filters.expr("a.id = b.a_id"));
     * InnerJoin join1 = new InnerJoin("table_b b", on1);
     * // SQL: INNER JOIN table_b b ON a.id = b.a_id
     *
     * // Complex multi-condition join
     * Condition complexCondition = Filters.and(
     *     Filters.expr("orders.customer_id = customers.id"),
     *     Filters.between("orders.order_date", "2024-01-01", "2024-12-31"),
     *     Filters.notEqual("customers.status", "DELETED")
     * );
     * On on2 = new On(complexCondition);
     * LeftJoin join2 = new LeftJoin("customers", on2);
     * // SQL: LEFT JOIN customers ON ((orders.customer_id = customers.id) AND
     * //      (orders.order_date BETWEEN '2024-01-01' AND '2024-12-31') AND
     * //      (customers.status != 'DELETED'))
     *
     * // Range join for salary bands
     * Condition rangeJoin = Filters.and(
     *     Filters.expr("emp.salary >= salary_grades.min_salary"),
     *     Filters.expr("emp.salary <= salary_grades.max_salary")
     * );
     * On on3 = new On(rangeJoin);
     * InnerJoin join3 = new InnerJoin("salary_grades", on3);
     * // SQL: INNER JOIN salary_grades ON ((emp.salary >= salary_grades.min_salary)
     * //      AND (emp.salary <= salary_grades.max_salary))
     * }</pre>
     *
     * @param condition the join condition. Any non-clause, non-{@code null} predicate is allowed, including
     *            {@link SqlExpression}, {@link Equal}, {@link And}, {@link Or}, or {@link Between}.
     *            Must not be {@code null}.
     * @throws IllegalArgumentException if {@code condition} is {@code null}, is a cyclic condition tree, or is or contains a {@link Criteria},
     *                                  a null operator, a SQL clause, an {@code ON}/{@code USING} connector, a standalone
     *                                  {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (one that is not
     *                                  the direct right-hand side of a comparison such as {@code a = ANY (...)}), a
     *                                  standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens, an unterminated block comment,
     *                                  an ambiguous MyBatis {@code #{...}} marker (or escaped <code>\#{</code>), or a MySQL executable comment hiding a delimiter.
     *                                  An empty {@link Junction} is accepted and renders its Boolean identity (for example {@code ON 1 = 1})
     */
    public On(final Condition condition) {
        super(Operator.ON, validateOnCondition(condition));
        validatedState = true;
    }

    private On(final Condition validatedCondition, final boolean trusted) {
        super(Operator.ON, validatedCondition);
        validatedState = trusted;
    }

    final boolean hasValidatedState() {
        return validatedState && getClass() == On.class;
    }

    // Read customized operands once. The ordinary constructor would apply dialect-neutral
    // comment rules to a predicate already checked under the target dialect.
    final On snapshotForRendering(final UnaryOperator<String> prepare) {
        final Operator op = operator();
        if (op != Operator.ON) {
            throw new IllegalArgumentException("ON condition must have operator ON: " + op);
        }

        final Condition current = condition();
        if (current == null) {
            throw new IllegalArgumentException("ON condition must not be null");
        }
        final Condition checked = snapshotPredicate(current, "ON", prepare);
        return hasValidatedState() && checked == current ? this : new On(checked, prepare == null);
    }

    /**
     * Validates an ON predicate.
     *
     * @param cond the predicate to wrap
     * @return the validated predicate
     * @throws IllegalArgumentException if {@code cond} is null or contains a null operator, Criteria,
     *         clause, ON/USING connector, quantified operand, standalone SubQuery, or SqlExpression with no SQL tokens or an unterminated block comment
     */
    private static Condition validateOnCondition(final Condition cond) {
        N.checkArgNotNull(cond, cs.condition);

        if (containsNonPredicateComponent(cond)) {
            throw invalidPredicate(cond, "ON");
        }

        return cond;
    }

    /**
     * Creates an ON clause for simple column equality between tables.
     * This is a convenience constructor for the most common join scenario
     * where you're joining on equal values between two columns.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Basic foreign key join
     * On on1 = new On("orders.customer_id", "customers.id");
     * InnerJoin join1 = new InnerJoin("customers", on1);
     * // SQL: INNER JOIN customers ON orders.customer_id = customers.id
     *
     * // Join with table aliases
     * On on2 = new On("o.product_id", "p.id");
     * LeftJoin join2 = new LeftJoin("products p", on2);
     * // SQL: LEFT JOIN products p ON o.product_id = p.id
     *
     * // Self-join scenario
     * On on3 = new On("emp1.manager_id", "emp2.employee_id");
     * LeftJoin join3 = new LeftJoin("employees emp2", on3);
     * // SQL: LEFT JOIN employees emp2 ON emp1.manager_id = emp2.employee_id
     * }</pre>
     *
     * @param leftPropName the column name from the first table (can include table name/alias)
     * @param rightPropName the column name from the second table (can include table name/alias). Treated as a
     *            column expression rather than a string literal. A SQL Server {@code #temp} column reference
     *            (such as {@code #temp.id}) is accepted, but is meaningful only in a SQL Server query builder. The
     *            dialect-neutral {@link #toString()} reads it as a {@code #} line comment
     *            ({@code new On("a.id", "#temp.id").toString()} returns {@code "ON a.id = "}); a PostgreSQL builder reads
     *            {@code #} as an operator and emits the text, and the other builders reject it. On the left side,
     *            {@code toString()} keeps the reference as written.
     * @throws IllegalArgumentException if {@code leftPropName} or {@code rightPropName} is {@code null}, empty, or blank,
     *                                  consists only of SQL comments, contains an unterminated block comment, an ambiguous MyBatis
     *                                  {@code #{...}} marker, or a MySQL executable comment hiding a delimiter, or starts with a
     *                                  recognized clause (such as {@code WHERE}) or {@code ON}/{@code USING}
     */
    public On(final String leftPropName, final String rightPropName) {
        this(createOnCondition(leftPropName, rightPropName), true);
    }

    /**
     * Creates an ON clause with multiple column equality conditions.
     * All conditions in the map are combined with AND. This is useful for
     * composite key joins or when multiple columns must match between tables.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Composite primary key join
     * Map<String, String> compositeKey = new LinkedHashMap<>();
     * compositeKey.put("order_items.order_id", "orders.id");
     * compositeKey.put("order_items.customer_id", "orders.customer_id");
     * On on1 = new On(compositeKey);
     * InnerJoin join1 = new InnerJoin("orders", on1);
     * // SQL: INNER JOIN orders ON ((order_items.order_id = orders.id)
     * //                             AND (order_items.customer_id = orders.customer_id))
     *
     * // Multi-column natural key join
     * Map<String, String> naturalKey = new LinkedHashMap<>();
     * naturalKey.put("addresses.country_code", "countries.code");
     * naturalKey.put("addresses.region_code", "countries.region_code");
     * On on2 = new On(naturalKey);
     * LeftJoin join2 = new LeftJoin("countries", on2);
     * // SQL: LEFT JOIN countries ON ((addresses.country_code = countries.code)
     * //                                AND (addresses.region_code = countries.region_code))
     *
     * // Three-column composite join
     * Map<String, String> tripleKey = new LinkedHashMap<>();
     * tripleKey.put("t1.col1", "t2.col1");
     * tripleKey.put("t1.col2", "t2.col2");
     * tripleKey.put("t1.col3", "t2.col3");
     * On on3 = new On(tripleKey);
     * // SQL: ON ((t1.col1 = t2.col1) AND (t1.col2 = t2.col2) AND (t1.col3 = t2.col3))
     * }</pre>
     *
     * @param propNamePairs map of column pairs where the key is from the first table and the value is from the second
     *            table. The entries are validated and snapshotted in one iteration. Order is preserved if a
     *            {@code LinkedHashMap} is used.
     * @throws IllegalArgumentException if {@code propNamePairs} is {@code null}, empty, or contains a null entry,
     *                                  {@code null}, empty, or blank keys or values, or a key or value consisting only of SQL comments,
     *                                  containing an unterminated block comment, an ambiguous MyBatis {@code #{...}} marker, or a MySQL
     *                                  executable comment hiding a delimiter, or starting with a recognized clause (such as {@code WHERE})
     *                                  or {@code ON}/{@code USING}
     */
    public On(final Map<String, String> propNamePairs) {
        this(createOnCondition(propNamePairs), true);
    }

    /**
     * Creates an ON condition for simple column equality.
     * This static factory method is used internally (package-private helper) to create Equal conditions
     * for the convenience constructors.
     *
     * <p><b>Internal Usage Example:</b></p>
     * <pre>{@code
     * // Internal helper — not part of the public API
     * Condition joinCondition = On.createOnCondition("users.id", "posts.user_id");
     * // Creates: Equal("users.id", SqlExpression("posts.user_id"))
     * }</pre>
     *
     * @param leftPropName the first column name (used as the property side of the Equal)
     * @param rightPropName the second column name (wrapped as an {@link SqlExpression}, so it is rendered as a
     *            column reference rather than a quoted literal)
     * @return an {@link Equal} condition comparing the two columns
     * @throws IllegalArgumentException if {@code leftPropName} or {@code rightPropName} is {@code null}, empty, or blank,
     *                                  consists only of SQL comments, contains an unterminated block comment, an ambiguous MyBatis
     *                                  {@code #{...}} marker, or a MySQL executable comment hiding a delimiter, or starts with a
     *                                  recognized clause (such as {@code WHERE}) or {@code ON}/{@code USING}
     */
    static Condition createOnCondition(final String leftPropName, final String rightPropName) {
        final boolean leftFast = isSimpleQualifiedIdentifier(leftPropName);
        if (!leftFast) {
            Join.checkJoinFragment(leftPropName, "leftPropName");
        }
        final boolean rightFast = isSimpleQualifiedIdentifier(rightPropName);
        if (!rightFast) {
            Join.checkJoinFragment(rightPropName, "rightPropName");
        }

        // Validate both sides symmetrically as scalar column expressions so neither side can smuggle a leading
        // SQL clause or ON/USING connector (e.g. "ON ON a.id = b.id"), while skipping tokenization for common
        // ASCII qualified identifiers like "orders.customer_id".
        if (!leftFast) {
            validateScalarExpression(SqlExpression.of(leftPropName), "leftPropName");
        }
        final SqlExpression right = SqlExpression.of(rightPropName);
        if (!rightFast) {
            validateScalarExpression(right, "rightPropName");
        }
        return new Equal(leftPropName, right, true);
    }

    private static boolean isSimpleQualifiedIdentifier(final String text) {
        if (text == null) {
            return false;
        }
        final int len = text.length();
        if (len == 0 || len >= 64) {
            return false;
        }
        boolean sawDot = false;
        boolean segmentStart = true;
        for (int i = 0; i < len; i++) {
            final char ch = text.charAt(i);
            if (ch == '.') {
                if (segmentStart) {
                    return false;
                }
                sawDot = true;
                segmentStart = true;
            } else if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9') || ch == '_') {
                segmentStart = false;
            } else {
                return false;
            }
        }
        if (segmentStart) {
            return false;
        }
        return sawDot || !isOnOrUsing(text) && !isClause(text);
    }

    /**
     * Creates an ON condition from multiple column pairs.
     * This static factory method is used internally (package-private helper).
     * If only one pair is provided, returns a simple Equal condition.
     * If multiple pairs are provided, combines them with AND.
     *
     * <p><b>Internal Usage Example:</b></p>
     * <pre>{@code
     * // Internal helper — not part of the public API
     * Map<String, String> joinColumns = new LinkedHashMap<>();
     * joinColumns.put("t1.col1", "t2.col1");
     * joinColumns.put("t1.col2", "t2.col2");
     * Condition condition = On.createOnCondition(joinColumns);
     * // Creates: And(Equal("t1.col1", SqlExpression("t2.col1")),
     * //              Equal("t1.col2", SqlExpression("t2.col2")))
     * }</pre>
     *
     * @param propNamePairs map of column name pairs. Its entries are validated and snapshotted in one
     *            iteration, so the returned condition is internally consistent even for a live map
     * @return a single Equal condition or an And condition combining multiple equalities
     * @throws IllegalArgumentException if {@code propNamePairs} is {@code null}, empty, or contains a null entry,
     *                                  {@code null}, empty, or blank keys or values, or a key or value consisting only of SQL comments,
     *                                  containing an unterminated block comment, an ambiguous MyBatis {@code #{...}} marker, or a MySQL
     *                                  executable comment hiding a delimiter, or starting with a recognized clause (such as {@code WHERE})
     *                                  or {@code ON}/{@code USING}
     */
    static Condition createOnCondition(final Map<String, String> propNamePairs) {
        if (propNamePairs == null) {
            throw new IllegalArgumentException("propNamePairs must not be null or empty");
        }

        Condition first = null;
        List<Condition> conds = null;

        // Even a capacity hint from AbstractMap.size() can acquire a second entry view.
        // Allocate the list only once the iterator has supplied two pairs.
        for (final Map.Entry<String, String> entry : propNamePairs.entrySet()) {
            if (entry == null) {
                throw new IllegalArgumentException("propNamePairs must not contain a null entry");
            }

            final Condition next = createOnCondition(entry.getKey(), entry.getValue());

            if (first == null) {
                first = next;
            } else {
                if (conds == null) {
                    conds = new ArrayList<>(2);
                    conds.add(first);
                }
                conds.add(next);
            }
        }

        if (conds != null) {
            final And and = new And(conds, true);
            and.markOperandsValidated();
            return and;
        }

        if (first == null) {
            throw new IllegalArgumentException("propNamePairs must not be null or empty");
        }

        return first;
    }
}
