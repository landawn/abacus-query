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

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Enumeration of SQL operators supported by the condition framework.
 *
 * <p>This enum defines all the operators that can be used in SQL conditions,
 * including comparison operators, composable operators, join types, and SQL clauses.
 * Each operator has a SQL representation that corresponds to its SQL syntax.
 * The {@link #of(String)} method provides case-insensitive lookup backed by a precomputed map.</p>
 *
 * <p>Categories of operators:</p>
 * <ul>
 *   <li><b>Comparison:</b> EQUAL, NOT_EQUAL, GREATER_THAN, LESS_THAN, etc.</li>
 *   <li><b>Composable:</b> AND, OR, NOT, XOR</li>
 *   <li><b>Range/Set:</b> BETWEEN, NOT_BETWEEN, IN, NOT_IN</li>
 *   <li><b>Pattern matching:</b> LIKE, NOT_LIKE</li>
 *   <li><b>IS tests:</b> IS, IS_NOT (NULL, TRUE/FALSE/UNKNOWN, NaN, infinity)</li>
 *   <li><b>Subquery:</b> EXISTS, NOT_EXISTS, ANY, SOME, ALL</li>
 *   <li><b>Join types:</b> JOIN, LEFT_JOIN, RIGHT_JOIN, FULL_JOIN, etc.</li>
 *   <li><b>Clauses:</b> WHERE, HAVING, GROUP_BY, ORDER_BY, etc.</li>
 *   <li><b>Set operations:</b> UNION, UNION_ALL, INTERSECT, EXCEPT, MINUS</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Direct operator usage
 * Operator op = Operator.EQUAL;
 * String propertyName = "age";
 * String sql = propertyName + " " + op.toString() + " ?";
 *
 * // Get operator by name
 * Operator gtOp = Operator.of(">");
 * Operator andOp = Operator.of("AND");
 *
 * // Check operator type
 * if (op == Operator.EQUAL) {
 *     // Handle equality logic
 * }
 * }</pre>
 *
 */
public enum Operator {
    /**
     * Equal operator (=).
     * Used for equality comparisons.
     */
    EQUAL(SK.EQUAL),

    /**
     * Not-equal operator ({@code !=}).
     * Used for inequality comparisons.
     */
    NOT_EQUAL(SK.NOT_EQUAL),

    /**
     * ANSI standard not equal operator ({@code <>}).
     * This is the SQL standard form; most databases also accept the non-standard {@code !=}.
     */
    NOT_EQUAL_ANSI(SK.NOT_EQUAL_ANSI),

    /**
     * NOT operator.
     * Used to negate conditions.
     */
    NOT(SK.NOT),

    /**
     * NOT operator symbol ({@code !}).
     * A non-standard programmatic token; prefer {@link #NOT} for standard SQL.
     * <p><b>&#9888;&#65039;</b> This is a parse-only token: {@link #of(String)} recognizes it, but no public
     * condition constructor or factory accepts it.</p>
     */
    NOT_OP(SK.EXCLAMATION),

    /**
     * XOR (exclusive OR) operator.
     * True when one operand is true and the other is false. An unknown operand makes the result unknown.
     * Parse-only token: recognized by {@code Operator.of(...)} but not accepted by any public condition
     * constructor or factory; {@link ComposableCondition#xor(Condition)} composes the equivalent AND/OR/NOT
     * expansion instead of using this operator.
     */
    XOR(SK.XOR),

    /**
     * LIKE operator.
     * Used for pattern matching with wildcards (% and _).
     */
    LIKE(SK.LIKE),

    /**
     * NOT LIKE operator.
     * Negation of LIKE for pattern exclusion.
     */
    NOT_LIKE(SK.NOT_LIKE),

    /**
     * AND operator.
     * All conditions must be true.
     */
    AND(SK.AND),

    /**
     * AND operator symbol ({@code &&}).
     * A non-standard programmatic token; prefer {@link #AND} for standard SQL.
     * Parse-only token: recognized by {@code Operator.of(...)} but not accepted by any public condition constructor or factory.
     */
    AND_OP(SK.AND_OP),

    /**
     * OR operator.
     * At least one condition must be true.
     */
    OR(SK.OR),

    /**
     * OR operator symbol ({@code ||}).
     * A non-standard programmatic token; note that in standard SQL {@code ||} is string concatenation —
     * use {@link #OR} for logical OR.
     * Parse-only token: recognized by {@code Operator.of(...)} but not accepted by any public condition constructor or factory.
     */
    OR_OP(SK.OR_OP),

    /**
     * Greater than operator ({@code >}).
     * Used for "greater than" comparisons.
     */
    GREATER_THAN(SK.GREATER_THAN),

    /**
     * Greater than or equal operator ({@code >=}).
     * Used for "greater than or equal" comparisons.
     */
    GREATER_THAN_OR_EQUAL(SK.GREATER_THAN_OR_EQUAL),

    /**
     * Less than operator ({@code <}).
     * Used for "less than" comparisons.
     */
    LESS_THAN(SK.LESS_THAN),

    /**
     * Less than or equal operator ({@code <=}).
     * Used for "less than or equal" comparisons.
     */
    LESS_THAN_OR_EQUAL(SK.LESS_THAN_OR_EQUAL),

    /**
     * BETWEEN operator.
     * Checks if value is within a range (inclusive).
     */
    BETWEEN(SK.BETWEEN),

    /**
     * NOT BETWEEN operator.
     * Checks if value is outside a range.
     */
    NOT_BETWEEN(SK.NOT + " " + SK.BETWEEN),

    /**
     * IS operator.
     * Used for {@code IS NULL} and the other {@code IS} tests, such as {@code IS TRUE}, {@code IS NAN}, or {@code IS INFINITE}.
     */
    IS(SK.IS),

    /**
     * IS NOT operator.
     * Used for {@code IS NOT NULL} and the other {@code IS NOT} tests, such as {@code IS NOT TRUE}, {@code IS NOT NAN}, or
     * {@code IS NOT INFINITE}.
     */
    IS_NOT(SK.IS_NOT),

    /**
     * EXISTS operator.
     * Checks if subquery returns any rows.
     */
    EXISTS(SK.EXISTS),

    /**
     * NOT EXISTS operator.
     * Checks if subquery returns no rows.
     */
    NOT_EXISTS(SK.NOT_EXISTS),

    /**
     * IN operator.
     * Checks if value is in a list or subquery result.
     */
    IN(SK.IN),

    /**
     * NOT IN operator.
     * Checks if value is not in a list or subquery result.
     */
    NOT_IN(SK.NOT_IN),

    /**
     * ANY operator.
     * Compares value with any value from subquery.
     */
    ANY(SK.ANY),

    /**
     * SOME operator.
     * Synonym for ANY operator.
     */
    SOME(SK.SOME),

    /**
     * ALL operator.
     * Compares value with all values from subquery.
     */
    ALL(SK.ALL),

    /**
     * ON operator.
     * Specifies join condition.
     */
    ON(SK.ON),

    /**
     * USING operator.
     * Specifies join columns with same names.
     */
    USING(SK.USING),

    /**
     * Basic JOIN operator.
     * Performs inner join by default.
     */
    JOIN(SK.JOIN),

    /**
     * LEFT JOIN operator (LEFT OUTER JOIN).
     * Returns all rows from the left table and matching rows from the right table;
     * unmatched right-side columns are {@code NULL}.
     */
    LEFT_JOIN(SK.LEFT_JOIN),

    /**
     * RIGHT JOIN operator (RIGHT OUTER JOIN).
     * Returns all rows from the right table and matching rows from the left table;
     * unmatched left-side columns are {@code NULL}.
     */
    RIGHT_JOIN(SK.RIGHT_JOIN),

    /**
     * FULL JOIN operator (FULL OUTER JOIN).
     * Returns all rows from both tables, with {@code NULL} on either side where no match exists.
     */
    FULL_JOIN(SK.FULL_JOIN),

    /**
     * CROSS JOIN operator.
     * Cartesian product of two tables.
     */
    CROSS_JOIN(SK.CROSS_JOIN),

    /**
     * INNER JOIN operator.
     * Returns only matching rows.
     */
    INNER_JOIN(SK.INNER_JOIN),

    /**
     * NATURAL JOIN operator.
     * Joins on all columns with same names.
     */
    NATURAL_JOIN(SK.NATURAL_JOIN),

    /**
     * WHERE clause operator.
     * Filters rows based on conditions.
     */
    WHERE(SK.WHERE),

    /**
     * HAVING clause operator.
     * Filters groups after GROUP BY.
     */
    HAVING(SK.HAVING),

    /**
     * GROUP BY clause operator.
     * Groups rows by specified columns.
     */
    GROUP_BY(SK.GROUP_BY),

    /**
     * ORDER BY clause operator.
     * Sorts result set.
     */
    ORDER_BY(SK.ORDER_BY),

    /**
     * LIMIT clause operator.
     * Limits number of returned rows.
     */
    LIMIT(SK.LIMIT),

    /**
     * OFFSET clause operator.
     * Skips specified number of rows.
     */
    OFFSET(SK.OFFSET),

    /**
     * FOR UPDATE clause operator.
     * Locks selected rows for update.
     */
    FOR_UPDATE(SK.FOR_UPDATE),

    /**
     * UNION operator.
     * Combines results, removes duplicates.
     */
    UNION(SK.UNION),

    /**
     * UNION ALL operator.
     * Combines results, keeps duplicates.
     */
    UNION_ALL(SK.UNION_ALL),

    /**
     * INTERSECT operator.
     * Returns common rows from queries.
     */
    INTERSECT(SK.INTERSECT),

    /**
     * EXCEPT operator.
     * Returns rows from first query not in second.
     */
    EXCEPT(SK.EXCEPT),

    /**
     * MINUS operator.
     * Synonym for EXCEPT (Oracle syntax).
     */
    MINUS(SK.EXCEPT_MINUS),

    /**
     * Empty operator (renders as an empty string).
     * Used as a placeholder by conditions that have no SQL operator token of their own,
     * such as {@link SqlExpression} (raw SQL fragments).
     */
    EMPTY(Strings.EMPTY);

    /**
     * The SQL representation of this operator.
     */
    private final String sqlToken;

    /**
     * Precomputed lookup table mapping each operator's SQL token and enum constant name
     * (both in original and lower case) to the corresponding {@link Operator}.
     * Built once during class initialization and used by {@link #of(String)}.
     */
    private static final Map<String, Operator> operatorMap;
    private static final int MAX_LOOKUP_LENGTH;

    static {
        final Operator[] values = Operator.values();
        final Map<String, Operator> tempMap = HashMap.newHashMap(values.length * 4);
        int maxLen = 0;

        for (final Operator value : values) {
            tempMap.put(value.sqlToken, value);
            tempMap.put(value.sqlToken.toLowerCase(Locale.ROOT), value);
            tempMap.put(value.name(), value);
            tempMap.put(value.name().toLowerCase(Locale.ROOT), value);
            maxLen = Math.max(maxLen, Math.max(value.sqlToken.length(), value.name().length()));
        }

        operatorMap = Map.copyOf(tempMap);
        MAX_LOOKUP_LENGTH = maxLen;
    }

    /**
     * Creates an Operator with the specified SQL representation.
     *
     * @param sqlToken the SQL representation of this operator
     */
    Operator(final String sqlToken) {
        this.sqlToken = sqlToken;
    }

    /**
     * Returns an Operator by its SQL representation or enum constant name (ASCII case-insensitive).
     *
     * <p>This method performs an ASCII case-insensitive lookup against a precomputed map built once
     * during class initialization, so resolution is a constant-time operation. It accepts both
     * the SQL token (such as {@code "="} or {@code ">"}) and the enum constant name (such as
     * {@code "EQUAL"} or {@code "GREATER_THAN"}), including word operators like {@code "AND"}
     * and {@code "OR"}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Look up symbolic operators
     * Operator eq = Operator.of("=");       // Operator.EQUAL
     * Operator gt = Operator.of(">");       // Operator.GREATER_THAN
     * Operator gte = Operator.of(">=");     // Operator.GREATER_THAN_OR_EQUAL
     *
     * // Look up word operators (case-insensitive)
     * Operator and = Operator.of("AND");    // Operator.AND
     * Operator or = Operator.of("or");      // Operator.OR
     * Operator like = Operator.of("LIKE");  // Operator.LIKE
     *
     * // Enum constant names are also accepted (case-insensitive)
     * Operator eq2 = Operator.of("EQUAL");           // Operator.EQUAL
     * Operator gt2 = Operator.of("greater_than");    // Operator.GREATER_THAN
     *
     * // Edge cases
     * Operator unknown = Operator.of("UNKNOWN");    // null (not a known token or name)
     * Operator empty = Operator.of("");             // Operator.EMPTY (its SQL token is "")
     * Operator nil = Operator.of(null);             // null
     * }</pre>
     *
     * @param name the SQL token or enum constant name. May be {@code null}; surrounding whitespace is not trimmed.
     * @return the corresponding Operator enum value, or {@code null} if {@code name} is {@code null} or not a known token/name
     */
    public static Operator of(final String name) {
        if (name == null || name.length() > MAX_LOOKUP_LENGTH) {
            return null;
        }

        final Operator value = operatorMap.get(name);

        if (value != null) {
            return value;
        }

        // All registered SQL tokens and enum names are pure ASCII, with both all-upper and all-lower spellings
        // already in operatorMap: only mixed-case ASCII inputs need lowercasing, and rejecting non-ASCII chars
        // prevents Unicode case-folding false positives (such as U+212A Kelvin 'K' folding to 'k').
        boolean hasUpper = false;
        boolean hasLower = false;

        for (int i = 0, len = name.length(); i < len; i++) {
            final char ch = name.charAt(i);

            if (ch > 0x7F) {
                return null;
            } else if (ch >= 'A' && ch <= 'Z') {
                hasUpper = true;
            } else if (ch >= 'a' && ch <= 'z') {
                hasLower = true;
            }
        }

        return hasUpper && hasLower ? operatorMap.get(name.toLowerCase(Locale.ROOT)) : null;
    }

    /**
     * Returns the SQL representation of this operator.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String eqToken = Operator.EQUAL.sqlToken();           // "="
     * String andToken = Operator.AND.sqlToken();            // "AND"
     * String betweenToken = Operator.BETWEEN.sqlToken();    // "BETWEEN"
     * String likeToken = Operator.LIKE.sqlToken();          // "LIKE"
     * String joinToken = Operator.LEFT_JOIN.sqlToken();     // "LEFT JOIN"
     * String emptyToken = Operator.EMPTY.sqlToken();        // "" (empty placeholder operator)
     * }</pre>
     *
     * @return the SQL representation of this operator (e.g., "=", "AND", "LIKE")
     */
    public String sqlToken() {
        return sqlToken;
    }

    /**
     * Returns the SQL representation of this operator.
     * This is equivalent to calling {@link #sqlToken()}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String eq = Operator.EQUAL.toString();                  // "="
     * String and = Operator.AND.toString();                   // "AND"
     * String gte = Operator.GREATER_THAN_OR_EQUAL.toString(); // ">="
     * String join = Operator.LEFT_JOIN.toString();            // "LEFT JOIN"
     * String empty = Operator.EMPTY.toString();               // "" (empty placeholder operator)
     *
     * // toString() always equals sqlToken()
     * boolean same = Operator.IN.toString().equals(Operator.IN.sqlToken()); // true
     * }</pre>
     *
     * @return the SQL representation of this operator (e.g., "=", "AND", "LIKE")
     */
    @Override
    public String toString() {
        return sqlToken;
    }
}
