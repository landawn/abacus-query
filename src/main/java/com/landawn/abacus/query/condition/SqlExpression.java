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

import static com.landawn.abacus.util.SK.ABS;
import static com.landawn.abacus.util.SK.ACOS;
import static com.landawn.abacus.util.SK.AMPERSAND;
import static com.landawn.abacus.util.SK.ASIN;
import static com.landawn.abacus.util.SK.ASTERISK;
import static com.landawn.abacus.util.SK.ATAN;
import static com.landawn.abacus.util.SK.AVG;
import static com.landawn.abacus.util.SK.CEIL;
import static com.landawn.abacus.util.SK.CIRCUMFLEX;
import static com.landawn.abacus.util.SK.COMMA_SPACE;
import static com.landawn.abacus.util.SK.CONCAT;
import static com.landawn.abacus.util.SK.COS;
import static com.landawn.abacus.util.SK.COUNT;
import static com.landawn.abacus.util.SK.EXP;
import static com.landawn.abacus.util.SK.FLOOR;
import static com.landawn.abacus.util.SK.LENGTH;
import static com.landawn.abacus.util.SK.LN;
import static com.landawn.abacus.util.SK.LOG;
import static com.landawn.abacus.util.SK.LOWER;
import static com.landawn.abacus.util.SK.LPAD;
import static com.landawn.abacus.util.SK.LTRIM;
import static com.landawn.abacus.util.SK.MAX;
import static com.landawn.abacus.util.SK.MIN;
import static com.landawn.abacus.util.SK.MINUS;
import static com.landawn.abacus.util.SK.MOD;
import static com.landawn.abacus.util.SK.PERCENT;
import static com.landawn.abacus.util.SK.PLUS;
import static com.landawn.abacus.util.SK.POWER;
import static com.landawn.abacus.util.SK.REPLACE;
import static com.landawn.abacus.util.SK.RPAD;
import static com.landawn.abacus.util.SK.RTRIM;
import static com.landawn.abacus.util.SK.SIGN;
import static com.landawn.abacus.util.SK.SIN;
import static com.landawn.abacus.util.SK.SLASH;
import static com.landawn.abacus.util.SK.SQRT;
import static com.landawn.abacus.util.SK.SUBSTR;
import static com.landawn.abacus.util.SK.SUM;
import static com.landawn.abacus.util.SK.TAN;
import static com.landawn.abacus.util.SK.TRIM;
import static com.landawn.abacus.util.SK.UPPER;
import static com.landawn.abacus.util.SK.VERTICAL_BAR;
import static com.landawn.abacus.util.SK._SINGLE_QUOTE;

import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.SqlParser;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Represents a raw SQL expression that can be used in queries.
 * This class allows the inclusion of arbitrary SQL expressions, functions, and literals
 * in query conditions. It also provides utility methods for building SQL expressions
 * and mathematical/string functions.
 *
 * <p>Each call to {@link #of(String)} creates an independent instance. Expressions are deliberately
 * not interned: raw expression text is often generated dynamically, and retaining every distinct
 * value in a process-wide cache would cause unbounded memory growth.</p>
 *
 * <p>The class provides numerous static helper methods for creating common SQL expression
 * strings, including arithmetic operations, string functions, mathematical functions, and
 * comparison operations. Most of these helpers return raw SQL fragments as {@link String}
 * (suitable for passing back into {@link #of(String)} or {@link Filters#expr(String)}),
 * not {@code SqlExpression} instances.</p>
 *
 * <p>Function and operator helpers emit their SQL names and symbols as written, without translating them for the
 * target dialect; for example, SQL Server spells {@code CEIL}, {@code SUBSTR}, {@code LN} and {@code LENGTH} as
 * {@code CEILING}, {@code SUBSTRING}, {@code LOG} and {@code LEN}.</p>
 *
 * <p>Arithmetic and bitwise helpers group predicate objects used as Boolean operands.
 * When an operand is a compound {@code SqlExpression}, include any parentheses needed to preserve its
 * meaning; for example, {@code multiply(of("(price + tax)"), 2)} produces {@code (price + tax) * 2}.
 * A plain Java string is a quoted value in these helpers, so wrap SQL fragments with {@link #of(String)}.</p>
 *
 * <p>When used as a predicate or a value in another condition, an expression must contain a SQL token
 * and no unterminated block comment. The unterminated block-comment guard also rejects ambiguous MyBatis
 * {@code #{...}} markers (whose body holds a quote, comment, or escape character, or an escaped <code>\#{</code>),
 * and scalar {@code SqlExpression} operands additionally reject MySQL executable comments hiding a delimiter
 * ({@link QueryUtil#hasExecutableCommentHidingDelimiter(String)}). Leading clauses and join connectors such as
 * {@code WHERE} or {@code ON} are rejected in these positions and for {@code SqlExpression} operands in static helpers.
 * Raw SQL strings such as the column argument of {@link #equal(String, Object)} receive only blank
 * and comment checks. Supply trusted SQL fragments in those positions.</p>
 *
 * <p>When a helper appends generated SQL after a raw operand, it terminates any trailing line comment
 * with a newline so the comment cannot consume an operator, separator, or closing parenthesis. The final
 * operand of a comparison or arithmetic helper is terminated too, so SQL a caller appends to the returned
 * string ({@code equal("a", of("b -- c")) + " AND tenant_id = 1"}) is never swallowed by the comment.
 * Quoted comment markers and comments that already end with a line break are preserved. Only {@code --} and
 * {@code #} comments are recognized: an H2 {@code //} line comment in a raw operand is not terminated by these
 * dialect-neutral helpers ({@code equal("a", of("x//c"))} renders {@code a = x//c}), so do not end an operand with one
 * when targeting H2.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Simple expression
 * SqlExpression expr = SqlExpression.of("price * 0.9");
 * 
 * // Using in a condition
 * Condition discountPrice = Filters.expr("price * 0.9 < 100");
 * 
 * // SQL functions
 * String upperName = SqlExpression.upper("name");
 * String avgPrice = SqlExpression.avg("price");
 * 
 * // Complex expressions (use SqlExpression.of() for column references to avoid quoting)
 * String complex = SqlExpression.plus(SqlExpression.of("base_price"), SqlExpression.of("tax"), SqlExpression.of("shipping"));
 * // Returns: "base_price + tax + shipping"
 * }</pre>
 *
 * @see AbstractCondition
 * @see ComposableCondition
 * @see Filters#expr(String)
 * @see Operator#EMPTY
 */
public class SqlExpression extends ComposableCondition {

    /** Lowercase {@code "null"} literal used when rendering a null value (distinct from SQL {@code IS NULL} / {@code IS NOT NULL}). */
    static final String NULL_STRING = Strings.NULL;

    /** SQL token for the bitwise left-shift operator used by {@link #leftShift(Object...)}. */
    private static final String LEFT_SHIFT = "<<";

    /** SQL token for the bitwise right-shift operator used by {@link #rightShift(Object...)}. */
    private static final String RIGHT_SHIFT = ">>";

    /**
     * Lazy holder for SQL keyword lookup and naming-policy converters so loading {@code SqlExpression}
     * (e.g. for {@code Filters.QME} or {@code Binary.SQL_TRUE}) does not eagerly trigger {@link QueryUtil#sqlKeywords()}'s
     * reflective scan on pure parameterized paths.
     */
    private static final class NamingSupport {
        static final Set<String> SQL_KEY_WORDS;
        static final UnaryOperator<String>[] CONVERTERS_BY_POLICY;

        static {
            // The shared registry also contains punctuation and compound tokens such as COUNT(*).
            // Only identifier tokens reach this converter. Build their lookup once off the hot path.
            final Set<String> keywords = N.newHashSet(QueryUtil.sqlKeywords().size());
            for (final String token : QueryUtil.sqlKeywords()) {
                if (!token.isEmpty() && isIdentifierStart(token.charAt(0)) && isSimpleIdentifier(token)) {
                    keywords.add(token);
                }
            }
            keywords.add("UESCAPE"); // Retain the expression renderer's spelling for Unicode literal escapes.
            SQL_KEY_WORDS = Set.copyOf(keywords);

            final NamingPolicy[] policies = NamingPolicy.values();
            @SuppressWarnings("unchecked")
            final UnaryOperator<String>[] converters = (UnaryOperator<String>[]) new UnaryOperator<?>[policies.length];

            for (final NamingPolicy policy : policies) {
                converters[policy.ordinal()] = policy == NamingPolicy.NO_CHANGE ? UnaryOperator.identity()
                        : word -> isSqlKeyword(word) ? word : QueryUtil.convertIdentifier(word, policy);
            }

            CONVERTERS_BY_POLICY = converters;
        }
    }

    /**
     * The raw SQL expression text.
     * May be {@code null} only for an uninitialized instance created by the package-private
     * default constructor (e.g., during Kryo deserialization).
     */
    final String literal;

    /** The longest {@link #literal} whose tokens are memoized in {@link #cachedParsedLiteral}. */
    private static final int MAX_CACHED_LITERAL_LENGTH = 1024;

    /** Lazily memoized {@link QueryUtil#tokenizeExpression(String)} result for a short {@link #literal}. */
    private transient volatile List<String> cachedParsedLiteral;

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized {@code SqlExpression} instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    SqlExpression() {
        literal = null;
    }

    /**
     * Constructs a new {@code SqlExpression} with the specified raw SQL expression text.
     * The text can contain any valid SQL expression, including functions, operators,
     * column references, and complex expressions.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlExpression expr1 = new SqlExpression("CURRENT_TIMESTAMP");
     * SqlExpression expr2 = new SqlExpression("price * quantity");
     * SqlExpression expr3 = new SqlExpression("CASE WHEN status = 'ACTIVE' THEN 1 ELSE 0 END");
     * SqlExpression expr4 = new SqlExpression("COALESCE(middle_name, '')");
     * // expr4.toString() returns: "COALESCE(middle_name, '')"
     * }</pre>
     *
     * @param literal the raw SQL expression text (must not be {@code null})
     * @throws IllegalArgumentException if {@code literal} is {@code null}
     */
    public SqlExpression(final String literal) {
        super(Operator.EMPTY);

        N.checkArgNotNull(literal, cs.literal);

        this.literal = literal;
    }

    /**
     * Returns the raw SQL text represented by this expression.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlExpression expr = new SqlExpression("price * quantity");
     * String literal = expr.literal();   // Returns "price * quantity"
     *
     * SqlExpression expr2 = SqlExpression.of("CURRENT_TIMESTAMP");
     * String literal2 = expr2.literal();   // Returns "CURRENT_TIMESTAMP"
     * }</pre>
     *
     * @return the SQL expression string; never {@code null} for instances created via the public
     *         constructor or {@link #of(String)}, but may be {@code null} for uninitialized instances
     *         produced by the package-private default constructor (e.g., during Kryo deserialization)
     */
    public String literal() {
        return literal;
    }

    /**
     * Creates a {@code SqlExpression} instance for the given expression text.
     * The factory is equivalent to invoking {@link #SqlExpression(String)} and does not intern
     * instances or retain expression text in a global cache.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlExpression expr1 = SqlExpression.of("CURRENT_DATE");
     * SqlExpression expr2 = SqlExpression.of("CURRENT_DATE");
     * // expr1.equals(expr2), but expr1 != expr2
     * 
     * SqlExpression calc = SqlExpression.of("price * 1.1");
     * // Reuse the same expression in multiple places
     * }</pre>
     *
     * @param literal the raw SQL expression text (must not be {@code null})
     * @return a new {@code SqlExpression} instance for the given text
     * @throws IllegalArgumentException if {@code literal} is {@code null}
     */
    public static SqlExpression of(final String literal) {
        return new SqlExpression(literal);
    }

    /**
     * Creates an equality expression between the given expression and a value.
     * This is useful for building dynamic SQL conditions programmatically.
     * If {@code value} is {@code null}, the result is rendered as {@code "expr IS NULL"} instead of {@code "expr = null"}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.equal("age", 25);
     * // Returns: "age = 25"
     *
     * String expr2 = SqlExpression.equal("status", "active");
     * // Returns: "status = 'active'"
     *
     * String expr3 = SqlExpression.equal("middle_name", null);
     * // Returns: "middle_name IS NULL"
     * }</pre>
     *
     * @param expr the left-hand side of the equality
     * @param value the right-hand side value; may be {@code null} (renders as {@code IS NULL})
     * @return a SQL representation of the equality expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String equal(final String expr, final Object value) { //NOSONAR
        return link(Operator.EQUAL, expr, value);
    }

    /**
     * Creates an equality expression between the given expression and a value.
     * Alias for {@link #equal(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.eq("user_id", 123);
     * // Returns: "user_id = 123"
     * }</pre>
     *
     * @param expr the left-hand side of the equality
     * @param value the right-hand side value; may be {@code null} (renders as {@code IS NULL})
     * @return a SQL representation of the equality expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Beta
    public static String eq(final String expr, final Object value) {
        return equal(expr, value);
    }

    /**
     * Creates a not-equal expression between the given expression and a value.
     * If {@code value} is {@code null}, the result is rendered as {@code "expr IS NOT NULL"} instead of {@code "expr != null"}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.notEqual("status", "INACTIVE");
     * // Returns: "status != 'INACTIVE'"
     *
     * String expr2 = SqlExpression.notEqual("count", 0);
     * // Returns: "count != 0"
     *
     * String expr3 = SqlExpression.notEqual("email", null);
     * // Returns: "email IS NOT NULL"
     * }</pre>
     *
     * @param expr the left-hand side of the inequality
     * @param value the right-hand side value; may be {@code null} (renders as {@code IS NOT NULL})
     * @return a SQL representation of the not-equal expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String notEqual(final String expr, final Object value) {
        return link(Operator.NOT_EQUAL, expr, value);
    }

    /**
     * Creates a not-equal expression between the given expression and a value.
     * Alias for {@link #notEqual(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.ne("type", "guest");
     * // Returns: "type != 'guest'"
     * }</pre>
     *
     * @param expr the left-hand side of the inequality
     * @param value the right-hand side value; may be {@code null} (renders as {@code IS NOT NULL})
     * @return a SQL representation of the not-equal expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Beta
    public static String ne(final String expr, final Object value) {
        return notEqual(expr, value);
    }

    /**
     * Creates a greater-than expression between the given expression and a value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.greaterThan("salary", 50000);
     * // Returns: "salary > 50000"
     * 
     * String expr2 = SqlExpression.greaterThan("created_date", "2024-01-01");
     * // Returns: "created_date > '2024-01-01'"
     * }</pre>
     *
     * @param expr the left-hand side of the comparison
     * @param value the right-hand side value; must not be {@code null} (use {@link #isNull(String)} to test for {@code NULL})
     * @return a SQL representation of the greater-than expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is {@code null}, a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String greaterThan(final String expr, final Object value) {
        return link(Operator.GREATER_THAN, expr, value);
    }

    /**
     * Creates a greater-than expression between the given expression and a value.
     * Alias for {@link #greaterThan(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.gt("age", 18);
     * // Returns: "age > 18"
     * }</pre>
     *
     * @param expr the left-hand side of the comparison
     * @param value the right-hand side value; must not be {@code null} (use {@link #isNull(String)} to test for {@code NULL})
     * @return a SQL representation of the greater-than expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is {@code null}, a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Beta
    public static String gt(final String expr, final Object value) {
        return greaterThan(expr, value);
    }

    /**
     * Creates a greater-than-or-equal expression between the given expression and a value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.greaterThanOrEqual("score", 60);
     * // Returns: "score >= 60"
     * }</pre>
     *
     * @param expr the left-hand side of the comparison
     * @param value the right-hand side value; must not be {@code null} (use {@link #isNull(String)} to test for {@code NULL})
     * @return a SQL representation of the greater-than-or-equal expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is {@code null}, a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String greaterThanOrEqual(final String expr, final Object value) {
        return link(Operator.GREATER_THAN_OR_EQUAL, expr, value);
    }

    /**
     * Creates a greater-than-or-equal expression between the given expression and a value.
     * Alias for {@link #greaterThanOrEqual(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.ge("quantity", 1);
     * // Returns: "quantity >= 1"
     * }</pre>
     *
     * @param expr the left-hand side of the comparison
     * @param value the right-hand side value; must not be {@code null} (use {@link #isNull(String)} to test for {@code NULL})
     * @return a SQL representation of the greater-than-or-equal expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is {@code null}, a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Beta
    public static String ge(final String expr, final Object value) {
        return greaterThanOrEqual(expr, value);
    }

    /**
     * Creates a less-than expression between the given expression and a value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.lessThan("price", 100);
     * // Returns: "price < 100"
     * }</pre>
     *
     * @param expr the left-hand side of the comparison
     * @param value the right-hand side value; must not be {@code null} (use {@link #isNull(String)} to test for {@code NULL})
     * @return a SQL representation of the less-than expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is {@code null}, a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String lessThan(final String expr, final Object value) {
        return link(Operator.LESS_THAN, expr, value);
    }

    /**
     * Creates a less-than expression between the given expression and a value.
     * Alias for {@link #lessThan(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.lt("stock", 10);
     * // Returns: "stock < 10"
     * }</pre>
     *
     * @param expr the left-hand side of the comparison
     * @param value the right-hand side value; must not be {@code null} (use {@link #isNull(String)} to test for {@code NULL})
     * @return a SQL representation of the less-than expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is {@code null}, a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Beta
    public static String lt(final String expr, final Object value) {
        return lessThan(expr, value);
    }

    /**
     * Creates a less-than-or-equal expression between the given expression and a value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.lessThanOrEqual("discount", 50);
     * // Returns: "discount <= 50"
     * }</pre>
     *
     * @param expr the left-hand side of the comparison
     * @param value the right-hand side value; must not be {@code null} (use {@link #isNull(String)} to test for {@code NULL})
     * @return a SQL representation of the less-than-or-equal expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is {@code null}, a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String lessThanOrEqual(final String expr, final Object value) {
        return link(Operator.LESS_THAN_OR_EQUAL, expr, value);
    }

    /**
     * Creates a less-than-or-equal expression between the given expression and a value.
     * Alias for {@link #lessThanOrEqual(String, Object)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.le("temperature", 32);
     * // Returns: "temperature <= 32"
     * }</pre>
     *
     * @param expr the left-hand side of the comparison
     * @param value the right-hand side value; must not be {@code null} (use {@link #isNull(String)} to test for {@code NULL})
     * @return a SQL representation of the less-than-or-equal expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code value} is {@code null}, a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, an invalid quantified {@link All}/{@link Any}/{@link Some}
     *             operand, a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Beta
    public static String le(final String expr, final Object value) {
        return lessThanOrEqual(expr, value);
    }

    /**
     * Creates a BETWEEN expression for the given expression with min and max values.
     * The BETWEEN operator is inclusive on both ends.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.between("age", 18, 65);
     * // Returns: "age BETWEEN 18 AND 65"
     * 
     * String expr2 = SqlExpression.between("price", 10.0, 50.0);
     * // Returns: "price BETWEEN 10.0 AND 50.0"
     * }</pre>
     *
     * @param expr the expression to test
     * @param minValue the minimum value (inclusive); must not be {@code null}
     * @param maxValue the maximum value (inclusive); must not be {@code null}
     * @return a SQL representation of the BETWEEN expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code minValue} or {@code maxValue} is {@code null}, a {@link NamedProperty}, a blank or comment-only
     *             {@link SqlExpression}, an {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code minValue} or {@code maxValue} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String between(final String expr, final Object minValue, final Object maxValue) {
        return link(Operator.BETWEEN, expr, minValue, maxValue);
    }

    /**
     * Creates a NOT BETWEEN expression for the given expression with min and max values.
     * A value satisfies {@code NOT BETWEEN min AND max} when it is strictly less than {@code min}
     * or strictly greater than {@code max}. With ordered, non-null bounds, both boundary values
     * are excluded. Bounds are emitted in the supplied order and are not compared or reordered.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.notBetween("age", 18, 65);
     * // Returns: "age NOT BETWEEN 18 AND 65"
     *
     * String expr2 = SqlExpression.notBetween("price", 10.0, 50.0);
     * // Returns: "price NOT BETWEEN 10.0 AND 50.0"
     * }</pre>
     *
     * @param expr the expression to test
     * @param minValue the lower bound of the excluded range (inclusive); must not be {@code null}
     * @param maxValue the upper bound of the excluded range (inclusive); must not be {@code null}
     * @return a SQL representation of the NOT BETWEEN expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment,
     *             or if {@code minValue} or {@code maxValue} is {@code null}, a {@link NamedProperty}, a blank or comment-only
     *             {@link SqlExpression}, an {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code minValue} or {@code maxValue} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String notBetween(final String expr, final Object minValue, final Object maxValue) {
        return link(Operator.NOT_BETWEEN, expr, minValue, maxValue);
    }

    /**
     * Creates a LIKE expression for pattern matching.
     * Use SQL wildcards: % for any sequence of characters, _ for any single character.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.like("name", "John%");
     * // Returns: "name LIKE 'John%'"
     * 
     * String expr2 = SqlExpression.like("email", "%@gmail.com");
     * // Returns: "email LIKE '%@gmail.com'"
     * 
     * String expr3 = SqlExpression.like("code", "A__");
     * // Returns: "code LIKE 'A__'" (matches 'A' followed by exactly 2 characters)
     * }</pre>
     *
     * @param expr the expression to match
     * @param value the pattern to match against (can include % and _ wildcards); must not be {@code null}
     *              (use {@link #isNull(String)} to test for {@code NULL})
     * @return a SQL representation of the LIKE expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment, or if {@code value} is {@code null}
     */
    public static String like(final String expr, final String value) {
        return link(Operator.LIKE, expr, value);
    }

    /**
     * Creates a LIKE expression for pattern matching against a dynamic pattern operand such as a
     * {@link SqlExpression} or scalar {@link SubQuery}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.like("name", SqlExpression.of("CONCAT(prefix, '%')"));
     * // Returns: "name LIKE CONCAT(prefix, '%')"
     * }</pre>
     *
     * @param expr the expression to match
     * @param value the pattern operand (such as a {@link String}, {@link SqlExpression}, or scalar {@link SubQuery});
     *              must not be {@code null}
     * @return a SQL representation of the LIKE expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment, or if {@code value} is {@code null},
     *                                  a {@link NamedProperty}, a blank/comment-only/unterminated {@link SqlExpression},
     *                                  an invalid or non-scalar {@link SubQuery}, an uninitialized {@link Condition}, a structural clause/{@link Criteria}/join connector,
     *                                  a quantified subquery operand, a non-finite/non-numeric {@link Number}, a {@link Condition}
     *                                  whose rendering rejects one of its own values, or a nested {@link SubQuery} with an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String like(final String expr, final Object value) {
        return link(Operator.LIKE, expr, value);
    }

    /**
     * Creates a NOT LIKE expression for pattern matching.
     * Use SQL wildcards: % for any sequence of characters, _ for any single character.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.notLike("name", "John%");
     * // Returns: "name NOT LIKE 'John%'"
     *
     * String expr2 = SqlExpression.notLike("email", "%@gmail.com");
     * // Returns: "email NOT LIKE '%@gmail.com'"
     * }</pre>
     *
     * @param expr the expression to match
     * @param value the pattern to exclude (can include % and _ wildcards); must not be {@code null}
     *              (use {@link #isNotNull(String)} to test for non-{@code NULL})
     * @return a SQL representation of the NOT LIKE expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment, or if {@code value} is {@code null}
     */
    public static String notLike(final String expr, final String value) {
        return link(Operator.NOT_LIKE, expr, value);
    }

    /**
     * Creates a NOT LIKE expression for pattern matching against a dynamic pattern operand such as a
     * {@link SqlExpression} or scalar {@link SubQuery}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.notLike("name", SqlExpression.of("CONCAT(prefix, '%')"));
     * // Returns: "name NOT LIKE CONCAT(prefix, '%')"
     * }</pre>
     *
     * @param expr the expression to match
     * @param value the pattern operand to exclude (such as a {@link String}, {@link SqlExpression}, or scalar {@link SubQuery});
     *              must not be {@code null}
     * @return a SQL representation of the NOT LIKE expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment, or if {@code value} is {@code null},
     *                                  a {@link NamedProperty}, a blank/comment-only/unterminated {@link SqlExpression},
     *                                  an invalid or non-scalar {@link SubQuery}, an uninitialized {@link Condition}, a structural clause/{@link Criteria}/join connector,
     *                                  a quantified subquery operand, a non-finite/non-numeric {@link Number}, a {@link Condition}
     *                                  whose rendering rejects one of its own values, or a nested {@link SubQuery} with an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String notLike(final String expr, final Object value) {
        return link(Operator.NOT_LIKE, expr, value);
    }

    /**
     * Creates an IS NULL expression for the specified expression.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.isNull("email");          // Returns: "email IS NULL"
     * String expr2 = SqlExpression.isNull("middle_name");   // Returns: "middle_name IS NULL"
     * }</pre>
     *
     * @param expr the expression to check for null
     * @return a SQL representation of the IS NULL expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String isNull(final String expr) {
        checkExpr(expr);
        return QueryUtil.terminateLineComment(expr) + SK._SPACE + SK.IS_NULL;
    }

    /**
     * Creates an IS NOT NULL expression for the specified expression.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.isNotNull("email");    // Returns: "email IS NOT NULL"
     * String expr2 = SqlExpression.isNotNull("phone");   // Returns: "phone IS NOT NULL"
     * }</pre>
     *
     * @param expr the expression to check for not null
     * @return a SQL representation of the IS NOT NULL expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String isNotNull(final String expr) {
        checkExpr(expr);
        return QueryUtil.terminateLineComment(expr) + SK._SPACE + SK.IS_NOT_NULL;
    }

    /**
     * Creates a SQL expression that tests whether the specified string expression is either
     * {@code NULL} or the empty string.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.isNullOrEmpty("description");
     * // Returns: "(description IS NULL OR description = '')"
     * }</pre>
     *
     * @param expr the column reference or expression to check
     * @return a parenthesized {@code IS NULL OR = ''} expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String isNullOrEmpty(final String expr) {
        checkExpr(expr);

        final String terminatedExpr = QueryUtil.terminateLineComment(expr);
        return "(" + terminatedExpr + " IS NULL OR " + terminatedExpr + " = '')";
    }

    /**
     * Creates a SQL expression that tests whether the specified string expression is both
     * non-{@code NULL} and different from the empty string. On Oracle, where {@code ''} is {@code NULL}, the
     * {@code != ''} comparison is never true, so the rendered predicate matches no rows there; use
     * {@link #isNotNull(String)} for Oracle.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.isNotNullAndNotEmpty("name");
     * // Returns: "(name IS NOT NULL AND name != '')"
     * }</pre>
     *
     * @param expr the column reference or expression to check
     * @return a parenthesized {@code IS NOT NULL AND != ''} expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String isNotNullAndNotEmpty(final String expr) {
        checkExpr(expr);

        final String terminatedExpr = QueryUtil.terminateLineComment(expr);
        return "(" + terminatedExpr + " IS NOT NULL AND " + terminatedExpr + " != '')";
    }

    /**
     * Creates an AND expression combining multiple expressions.
     * All conditions must be true for the AND expression to be true.
     *
     * <p>This is a static helper that returns a {@link String}; it never combines with a receiver expression.
     * To compose condition objects, use {@link ComposableCondition#and(Condition)} or {@link Filters#and(Condition...)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.allOf("active = true", "age > 18", "status = 'APPROVED'");
     * // Returns: "(active = true) AND (age > 18) AND (status = 'APPROVED')"
     *
     * String expr2 = SqlExpression.allOf("verified = 1", "email IS NOT NULL");
     * // Returns: "(verified = 1) AND (email IS NOT NULL)"
     * }</pre>
     *
     * @param exprs the expressions to combine with AND; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the AND expression, or an empty string if no expressions are supplied
     * @throws IllegalArgumentException if any element of {@code exprs} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String allOf(final String... exprs) {
        return link2(Operator.AND, exprs);
    }

    /**
     * Creates an OR expression combining multiple expressions.
     * At least one condition must be true for the OR expression to be true.
     *
     * <p>This is a static helper that returns a {@link String}; it never combines with a receiver expression.
     * To compose condition objects, use {@link ComposableCondition#or(Condition)} or {@link Filters#or(Condition...)}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.anyOf("status = 'active'", "status = 'pending'", "priority = 1");
     * // Returns: "(status = 'active') OR (status = 'pending') OR (priority = 1)"
     * }</pre>
     *
     * @param exprs the expressions to combine with OR; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the OR expression, or an empty string if no expressions are supplied
     * @throws IllegalArgumentException if any element of {@code exprs} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String anyOf(final String... exprs) {
        return link2(Operator.OR, exprs);
    }

    /**
     * Creates an addition expression for the given objects.
     * Concatenates all values with the + operator.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use SqlExpression.of() for column references to avoid single-quote wrapping
     * String expr = SqlExpression.plus(SqlExpression.of("price"), SqlExpression.of("tax"), SqlExpression.of("shipping"));
     * // Returns: "price + tax + shipping"
     *
     * String expr2 = SqlExpression.plus(SqlExpression.of("base_salary"), 5000, SqlExpression.of("bonus"));
     * // Returns: "base_salary + 5000 + bonus"
     * }</pre>
     *
     * @param operands the values to add; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the addition expression, or an empty string if no operands are supplied
     * @throws IllegalArgumentException if any value is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any value is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String plus(final Object... operands) {
        return link(PLUS, operands);
    }

    /**
     * Creates a subtraction expression for the given objects.
     * Subtracts each subsequent value from the first.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use SqlExpression.of() for column references to avoid single-quote wrapping
     * String expr = SqlExpression.subtract(SqlExpression.of("total"), SqlExpression.of("discount"), SqlExpression.of("tax_credit"));
     * // Returns: "total - discount - tax_credit"
     *
     * String expr2 = SqlExpression.subtract(SqlExpression.of("price"), 10);
     * // Returns: "price - 10"
     * }</pre>
     *
     * @param operands the values to subtract; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the subtraction expression, or an empty string if no operands are supplied
     * @throws IllegalArgumentException if any value is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any value is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String subtract(final Object... operands) {
        return link(MINUS, operands);
    }

    /**
     * Creates a subtraction expression for the given objects.
     * This is a deprecated alias for {@link #subtract(Object...)} and produces identical output.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use SqlExpression.of() for column references to avoid single-quote wrapping
     * String expr = SqlExpression.minus(SqlExpression.of("total"), SqlExpression.of("discount"));
     * // Returns: "total - discount"
     *
     * String expr2 = SqlExpression.minus(SqlExpression.of("price"), 10);
     * // Returns: "price - 10"
     *
     * String none = SqlExpression.minus();
     * // Returns: "" (no operands)
     *
     * SqlExpression.minus(SqlExpression.of("x"), Double.NaN);
     * // throws IllegalArgumentException (NaN has no portable SQL literal)
     * }</pre>
     *
     * @param operands the values to subtract; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the subtraction expression, or an empty string if no operands are supplied
     * @throws IllegalArgumentException if any value is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any value is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     * @deprecated Use {@link #subtract(Object...)} instead to avoid confusion with the SQL {@code MINUS} set operation.
     */
    @Deprecated
    public static String minus(final Object... operands) {
        return subtract(operands);
    }

    /**
     * Creates a multiplication expression for the given objects.
     * Multiplies all values together.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use SqlExpression.of() for column references to avoid single-quote wrapping
     * String expr = SqlExpression.multiply(SqlExpression.of("price"), SqlExpression.of("quantity"), SqlExpression.of("tax_rate"));
     * // Returns: "price * quantity * tax_rate"
     *
     * String expr2 = SqlExpression.multiply(SqlExpression.of("hours"), 60);
     * // Returns: "hours * 60"
     * }</pre>
     *
     * @param operands the values to multiply; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the multiplication expression, or an empty string if no operands are supplied
     * @throws IllegalArgumentException if any value is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any value is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String multiply(final Object... operands) {
        return link(ASTERISK, operands);
    }

    /**
     * Creates a division expression for the given objects.
     * Divides the first value by each subsequent value.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use SqlExpression.of() for column references to avoid single-quote wrapping
     * String expr = SqlExpression.divide(SqlExpression.of("total"), SqlExpression.of("count"));
     * // Returns: "total / count"
     *
     * String expr2 = SqlExpression.divide(SqlExpression.of("distance"), SqlExpression.of("time"), 60);
     * // Returns: "distance / time / 60"
     * }</pre>
     *
     * @param operands the values to divide; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the division expression, or an empty string if no operands are supplied
     * @throws IllegalArgumentException if any value is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any value is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String divide(final Object... operands) {
        return link(SLASH, operands);
    }

    /**
     * Creates a modulus expression for the given objects.
     * Returns the remainder of division operations.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use SqlExpression.of() for column references to avoid single-quote wrapping
     * String expr = SqlExpression.modulus(SqlExpression.of("value"), 10);
     * // Returns: "value % 10"
     *
     * String expr2 = SqlExpression.modulus(SqlExpression.of("id"), SqlExpression.of("batch_size"));
     * // Returns: "id % batch_size"
     * }</pre>
     *
     * @param operands the values for modulus operation; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the modulus expression, or an empty string if no operands are supplied
     * @throws IllegalArgumentException if any value is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any value is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String modulus(final Object... operands) {
        return link(PERCENT, operands);
    }

    /**
     * Creates a left shift expression for the given objects.
     * Shifts bits to the left.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use SqlExpression.of() for column references to avoid single-quote wrapping
     * String expr = SqlExpression.leftShift(SqlExpression.of("flags"), 2);
     * // Returns: "flags << 2"
     * }</pre>
     *
     * @param operands the values for left shift operation; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the left shift expression, or an empty string if no operands are supplied
     * @throws IllegalArgumentException if any value is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any value is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String leftShift(final Object... operands) {
        return link(LEFT_SHIFT, operands);
    }

    /**
     * Creates a right shift expression for the given objects.
     * Shifts bits to the right.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use SqlExpression.of() for column references to avoid single-quote wrapping
     * String expr = SqlExpression.rightShift(SqlExpression.of("value"), 4);
     * // Returns: "value >> 4"
     * }</pre>
     *
     * @param operands the values for right shift operation; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the right shift expression, or an empty string if no operands are supplied
     * @throws IllegalArgumentException if any value is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any value is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String rightShift(final Object... operands) {
        return link(RIGHT_SHIFT, operands);
    }

    /**
     * Creates a bitwise AND expression for the given objects.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use SqlExpression.of() for column references to avoid single-quote wrapping
     * String expr = SqlExpression.bitwiseAnd(SqlExpression.of("permissions"), SqlExpression.of("mask"));
     * // Returns: "permissions & mask"
     *
     * String expr2 = SqlExpression.bitwiseAnd(SqlExpression.of("flags"), 0xFF);
     * // Returns: "flags & 255"
     * }</pre>
     *
     * @param operands the values for bitwise AND operation; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the bitwise AND expression, or an empty string if no operands are supplied
     * @throws IllegalArgumentException if any value is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any value is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String bitwiseAnd(final Object... operands) {
        return link(AMPERSAND, operands);
    }

    /**
     * Creates a bitwise OR expression for the given objects.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use SqlExpression.of() for column references to avoid single-quote wrapping
     * String expr = SqlExpression.bitwiseOr(SqlExpression.of("flags1"), SqlExpression.of("flags2"));
     * // Returns: "flags1 | flags2"
     * }</pre>
     *
     * @param operands the values for bitwise OR operation; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the bitwise OR expression, or an empty string if no operands are supplied
     * @throws IllegalArgumentException if any value is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any value is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String bitwiseOr(final Object... operands) {
        return link(VERTICAL_BAR, operands);
    }

    /**
     * Creates a bitwise XOR expression for the given objects.
     * The {@code ^} operator is emitted as written and is not translated for the target dialect: it is bitwise XOR in
     * MySQL and SQL Server, but exponentiation in PostgreSQL (whose bitwise XOR operator is {@code #}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Use SqlExpression.of() for column references to avoid single-quote wrapping
     * String expr = SqlExpression.bitwiseXor(SqlExpression.of("value1"), SqlExpression.of("value2"));
     * // Returns: "value1 ^ value2"
     * }</pre>
     *
     * @param operands the values for bitwise XOR operation; a {@code null} or empty array yields an empty string
     * @return a SQL representation of the bitwise XOR expression, or an empty string if no operands are supplied
     * @throws IllegalArgumentException if any value is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized {@link Condition},
     *             an uninitialized or non-scalar {@link SubQuery}, a quantified {@link All}/{@link Any}/{@link Some} operand,
     *             a structural clause/{@link Criteria}/join connector, a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any value is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String bitwiseXor(final Object... operands) {
        return link(CIRCUMFLEX, operands);
    }

    /**
     * Rejects a {@code null}, empty, blank, or comment-only SQL fragment passed as the {@code expr} argument of the
     * static helpers ({@link #equal(String, Object)}, {@link #isNull(String)}, ...), so the text
     * {@code null}, or nothing at all, is never emitted in place of a column reference.
     *
     * @param expr the SQL fragment to validate
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, consists only of SQL comments,
     *                                  or contains an unterminated block comment
     */
    private static void checkExpr(final String expr) {
        switch (sqlFragmentProblem(expr)) {
            case BLANK_SQL_FRAGMENT -> throw new IllegalArgumentException("expr must not be null or blank");
            case COMMENT_ONLY_SQL_FRAGMENT -> throw new IllegalArgumentException("expr must not consist only of SQL comments: " + expr);
            case UNTERMINATED_COMMENT_SQL_FRAGMENT -> throw new IllegalArgumentException(
                    "expr must not contain " + unterminatedBlockCommentDefect(expr) + ": " + expr);
            default -> {
                // valid
            }
        }
    }

    // An explicitly customized toSql remains authoritative. Subclasses inheriting a
    // library renderer can use its checked-operator path without calling operator() again.
    private static final ClassValue<Boolean> STANDARD_OPERAND_RENDERER = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            try {
                final Class<?> owner = type.getMethod("toSql", NamingPolicy.class).getDeclaringClass();
                return owner == Binary.class || owner == AbstractBetween.class || owner == AbstractIn.class || owner == AbstractInSubQuery.class
                        || owner == Cell.class || owner == ComposableCell.class || owner == Not.class || owner == Junction.class;
            } catch (final NoSuchMethodException | SecurityException | LinkageError e) {
                return false;
            }
        }
    };

    /**
     * Validates and renders an operand once. A custom expression can return different literals on
     * successive calls, so a separate rendering pass could insert SQL that was never checked.
     *
     * @param operand the operand to validate; any other value (including {@code null}) is accepted
     * @param argumentName the argument name used in the exception message
     * @param allowQuantified whether {@link All}, {@link Any}, and {@link Some} operands are allowed in this position
     * @return the rendered SQL with any trailing line comment terminated
     * @throws IllegalArgumentException if the operand is invalid for this position
     */
    private static String renderOperand(final Object operand, final String argumentName, final boolean allowQuantified) {
        if (operand instanceof final NamedProperty namedProperty) {
            throw new IllegalArgumentException(
                    argumentName + " must not be a NamedProperty; for a column reference use Filters.expr(\"" + namedProperty.propName() + "\")");
        }

        if (operand instanceof final SqlExpression expr) {
            return QueryUtil.terminateLineComment(validateScalarExpression(expr, argumentName));
        }

        if (operand instanceof final SubQuery subQuery) {
            validateSubQuerySelectArity(1, subQuery);
        } else if (operand instanceof final Condition cond) {
            final boolean standardRenderer = (cond instanceof ComposableCondition || cond instanceof Cell)
                    && (hasStablePredicateShape(cond) || STANDARD_OPERAND_RENDERER.get(cond.getClass()));
            if (standardRenderer && (cond instanceof Junction || cond instanceof Not)) {
                // Snapshot nested predicates as a unit, including the root operator.
                return SK.PARENTHESIS_L + QueryUtil.terminateLineComment(renderValue(snapshotPredicate(cond, argumentName, null))) + SK.PARENTHESIS_R;
            }
            final Operator op = cond.operator();
            if (op == null) {
                throw new IllegalArgumentException(argumentName + " must not be an uninitialized Condition with a null operator: " + describeForMessage(cond));
            }

            if (cond instanceof AbstractQuantifiedSubQuery || isQuantifiedSubQueryOperator(op)) {
                if (!allowQuantified) {
                    throw new IllegalArgumentException(
                            argumentName + " must not be a quantified subquery operand in this expression: " + describeForMessage(cond));
                }

                final SubQuery checked = validateQuantifiedOperand(cond, op, argumentName);
                return op.sqlToken() + SK._SPACE + renderValue(checked);
            } else if (cond instanceof Clause || cond instanceof Join || cond instanceof On || cond instanceof Using || cond instanceof Criteria || isClause(op)
                    || isOnOrUsing(op)) {
                throw new IllegalArgumentException(argumentName + " must not be a SQL clause, Criteria, or join connector: " + describeForMessage(cond));
            } else if (cond instanceof Junction || cond instanceof ComposableCell || cond instanceof Cell) {
                // Validate and snapshot custom Junctions (e.g. overriding toSql), Exists/NotExists, and
                // Cell/ComposableCell wrappers using the already-captured root operator so nested clauses,
                // non-SubQuery operands, invalid expressions, or cycles are rejected without re-reading cond.operator().
                final Condition checked = snapshotPredicate(cond, op, argumentName, null);
                final String rendered = standardRenderer ? renderValue(checked) : renderValue(cond);
                return SK.PARENTHESIS_L + QueryUtil.terminateLineComment(String.valueOf(rendered)) + SK.PARENTHESIS_R;
            } else {
                // A Boolean predicate is a legal scalar in some dialects. Group it to preserve
                // precedence and avoid producing a chained comparison such as "x = y = 1". This
                // covers custom Condition/AbstractCondition implementations as well as composables.
                final String rendered = standardRenderer ? ((ComposableCondition) cond).toSqlWithOperator(NamingPolicy.NO_CHANGE, op) : renderValue(cond);
                return SK.PARENTHESIS_L + QueryUtil.terminateLineComment(String.valueOf(rendered)) + SK.PARENTHESIS_R;
            }
        }

        // String.valueOf retains the documented literal "null" for a custom renderer that returns null.
        return QueryUtil.terminateLineComment(String.valueOf(renderValue(operand)));
    }

    /**
     * Links a literal with a value using the specified operator.
     *
     * <p>If {@code value} is {@code null}, this method substitutes a null-aware form:
     * {@link Operator#EQUAL} renders as {@code "literal IS NULL"}, while
     * {@link Operator#NOT_EQUAL} and {@link Operator#NOT_EQUAL_ANSI} render as
     * {@code "literal IS NOT NULL"}; any other operator rejects a {@code null} value, since a comparison
     * with {@code NULL} is never true. A non-null value is rendered via {@code renderOperand}: a predicate
     * {@link Condition} is parenthesized, an allowed quantified operand renders as {@code ANY|ALL|SOME (subquery)},
     * other values use {@link #renderValue(Object)}, and a trailing line comment is terminated.</p>
     *
     * @param operator the non-null operator to use
     * @param literal the left-hand side literal
     * @param value the right-hand side value; may be {@code null} only for {@link Operator#EQUAL},
     *              {@link Operator#NOT_EQUAL} and {@link Operator#NOT_EQUAL_ANSI}
     * @return a SQL representation of the linked expression
     * @throws IllegalArgumentException if {@code operator} is {@code null}; if {@code literal} is {@code null}, empty, blank, comment-only,
     *             or contains an unterminated block comment; if {@code value} is {@code null} for any other operator than
     *             {@link Operator#EQUAL}, {@link Operator#NOT_EQUAL} or {@link Operator#NOT_EQUAL_ANSI};
     *             or if {@code value} is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression}, an
     *             {@link SqlExpression} containing an unterminated block comment, an uninitialized or non-scalar {@link SubQuery},
     *             a structural clause/{@link Criteria}/join connector, a quantified subquery operand with a non-comparison operator,
     *             or a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code value} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    static String link(final Operator operator, final String literal, final Object value) {
        N.checkArgNotNull(operator, cs.operator);
        checkExpr(literal);

        if (value == null) {
            if (operator == Operator.EQUAL) {
                return QueryUtil.terminateLineComment(literal) + SK._SPACE + SK.IS_NULL;
            } else if (operator == Operator.NOT_EQUAL || operator == Operator.NOT_EQUAL_ANSI) {
                return QueryUtil.terminateLineComment(literal) + SK._SPACE + SK.IS_NOT_NULL;
            }

            throw new IllegalArgumentException("value must not be null for " + operator + "; use an IS NULL/IS NOT NULL condition instead");
        }

        return QueryUtil.terminateLineComment(literal) + SK._SPACE + operator.sqlToken() + SK._SPACE
                + renderOperand(value, cs.value, Binary.QUANTIFIED_COMPARISON_OPERATORS.contains(operator));
    }

    /**
     * Renders a range expression of the form {@code "literal <op> min AND max"}.
     * Used by {@link #between(String, Object, Object)} and {@link #notBetween(String, Object, Object)};
     * the connector between {@code min} and {@code max} is always the literal {@code AND}.
     * Both {@code min} and {@code max} are rendered via {@code renderOperand}: a predicate {@link Condition} is
     * parenthesized, other values use {@link #renderValue(Object)}, and a trailing line comment in either is terminated.
     *
     * @param operator the non-null range operator (typically {@link Operator#BETWEEN})
     * @param literal the left-hand side literal
     * @param min the non-null lower bound value
     * @param max the non-null upper bound value
     * @return the rendered SQL fragment
     * @throws IllegalArgumentException if {@code operator} is {@code null}; if {@code literal} is {@code null}, empty, blank, comment-only,
     *             or contains an unterminated block comment; if {@code min} or {@code max} is {@code null};
     *             or if {@code min} or {@code max} is a {@link NamedProperty}, a blank or comment-only {@link SqlExpression},
     *             an {@link SqlExpression} containing an unterminated block comment, an uninitialized or non-scalar {@link SubQuery},
     *             a structural clause/{@link Criteria}/join connector, a quantified subquery operand, or a {@code NaN} or infinite {@link Float}/{@link Double},
     *             or a {@link Number} whose text is not a valid numeric literal,
     *             or if {@code min} or {@code max} is a {@link Condition} whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    static String link(final Operator operator, final String literal, final Object min, final Object max) {
        N.checkArgNotNull(operator, cs.operator);
        checkExpr(literal);
        N.checkArgNotNull(min, cs.minValue);
        N.checkArgNotNull(max, cs.maxValue);

        return QueryUtil.terminateLineComment(literal) + SK._SPACE + operator.sqlToken() + SK._SPACE + renderOperand(min, cs.minValue, false) + SK._SPACE
                + SK.AND + SK._SPACE + renderOperand(max, cs.maxValue, false);
    }

    /**
     * Joins multiple literals using the specified operator's SQL token as the separator.
     * Each separator is surrounded by spaces (e.g. {@code " AND "}). Every literal is
     * parenthesized so an operand containing a lower-precedence operator retains its meaning.
     * A {@code null} or empty array yields an empty string.
     *
     * @param operator the operator whose {@link Operator#sqlToken() sqlToken} is used as the separator;
     *                 may be {@code null} when fewer than two literals are supplied because no separator is emitted
     * @param literals the literals to join
     * @return the joined string
     * @throws IllegalArgumentException if {@code operator} is {@code null} and at least two literals are supplied,
     *                                  or if any element of {@code literals} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    static String link2(final Operator operator, final String... literals) {
        if (N.isEmpty(literals)) {
            return Strings.EMPTY;
        }

        final String opToken = literals.length > 1 ? N.checkArgNotNull(operator, cs.operator).sqlToken() : null;
        long capacity = (long) literals.length * 3 + (opToken == null ? 0 : (long) (literals.length - 1) * (opToken.length() + 2));

        for (int i = 0; i < literals.length; i++) {
            final String elem = literals[i];

            switch (sqlFragmentProblem(elem)) {
                case BLANK_SQL_FRAGMENT -> throw new IllegalArgumentException("exprs[" + i + "] must not be null or blank");
                case COMMENT_ONLY_SQL_FRAGMENT -> throw new IllegalArgumentException("exprs[" + i + "] must not consist only of SQL comments: " + elem);
                case UNTERMINATED_COMMENT_SQL_FRAGMENT -> throw new IllegalArgumentException(
                        "exprs[" + i + "] must not contain " + unterminatedBlockCommentDefect(elem) + ": " + elem);
                default -> {
                    // valid
                }
            }

            capacity += elem.length();
        }

        final StringBuilder sb = new StringBuilder(capacity > Integer.MAX_VALUE - 8 ? 64 : (int) capacity);

        for (int i = 0; i < literals.length; i++) {
            if (i > 0) {
                sb.append(SK._SPACE);
                sb.append(opToken);
                sb.append(SK._SPACE);
            }

            // Parenthesizing each operand preserves its internal precedence when callers
            // nest OR inside AND (or vice versa) without requiring an expression parser here.
            sb.append('(');
            sb.append(QueryUtil.terminateLineComment(literals[i]));
            sb.append(')');
        }

        return sb.toString();
    }

    /**
     * Joins the SQL representations of multiple objects using the given operator symbol.
     * Each object is rendered through {@code renderOperand} (a predicate {@link Condition} is parenthesized, other
     * values use {@link #renderValue(Object)}), and the {@code linkedSymbol}
     * is padded with a space on each side.
     * Every rendered operand that ends inside a {@code --} or {@code #} line comment, the last one included, is
     * followed by a line feed, so text a caller appends to the result ({@code plus(a, b) + " > 10"}) is never swallowed
     * by the comment.
     *
     * @param linkedSymbol the non-null operator symbol to use for linking (e.g. {@code "+"}, {@code "*"}, {@code "&"})
     * @param objects the objects to link; a {@code null} or empty array yields an empty string
     * @return the joined SQL expression string, or an empty string if no objects are supplied
     * @throws IllegalArgumentException if {@code linkedSymbol} is {@code null}, or if any object is a {@link NamedProperty},
     *             a blank or comment-only {@link SqlExpression}, an {@link SqlExpression} containing an unterminated block comment,
     *             an uninitialized or non-scalar {@link SubQuery}, a structural clause/{@link Criteria}/join connector,
     *             a quantified subquery operand, or a {@link Float} or {@link Double} that is {@code NaN} or infinite,
     *             or a {@link Number} whose text is not a valid numeric literal, or if any object is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    static String link(final String linkedSymbol, final Object... objects) {
        N.checkArgNotNull(linkedSymbol, "linkedSymbol");

        if (N.isEmpty(objects)) {
            return Strings.EMPTY;
        }

        if (objects.length == 1) {
            return renderOperand(objects[0], "operands[0]", false);
        }

        final long estimatedCapacity = objects.length * (16L + linkedSymbol.length());
        final StringBuilder sb = new StringBuilder(estimatedCapacity > Integer.MAX_VALUE - 8 ? 64 : (int) estimatedCapacity);

        for (int i = 0; i < objects.length; i++) {
            if (i > 0) {
                sb.append(SK._SPACE).append(linkedSymbol).append(SK._SPACE);
            }

            final Object operand = objects[i];
            // Only condition and property validation uses the indexed argument label.
            final String label = operand instanceof Condition || operand instanceof NamedProperty ? "operands[" + i + "]" : cs.value;
            sb.append(renderOperand(operand, label, false));
        }

        return sb.toString();
    }

    /**
     * Converts a value to its SQL representation.
     * This method performs SQL escaping and formatting:
     * <ul>
     *   <li>{@code null} values become the string {@code "null"}</li>
     *   <li>Strings are wrapped in single quotes and escaped via {@link AbstractCondition#escapeStringLiteral(String)}:
     *       each embedded single quote is doubled ({@code '} becomes {@code ''}) per the SQL standard; double quotes
     *       and backslashes are ordinary characters inside a single-quoted literal and are copied verbatim (a backslash
     *       does not shield a following quote, so {@code a\'b} renders as {@code 'a\''b'}). Some database modes assign
     *       non-standard meanings to backslash characters (for example MySQL without {@code NO_BACKSLASH_ESCAPES}), where
     *       a copied backslash can escape the closing quote; prefer a parameterized builder for such values</li>
     *   <li>{@link Number} values must render as decimal, integer, or scientific-notation literals;
     *       {@code NaN}/infinite {@link Float}/{@link Double} values and non-numeric custom text are rejected.
     *       {@link Boolean} values are converted via {@code toString()} without quoting.</li>
     *   <li>{@link SqlExpression} objects return their literal SQL text (or {@code "null"} if the literal is {@code null})</li>
     *   <li>{@link Condition} values render through {@link Condition#toSql(NamingPolicy)} with
     *       {@link NamingPolicy#NO_CHANGE}; {@link SubQuery} SQL is wrapped in parentheses, with a newline
     *       inserted before the closing parenthesis if the SQL ends inside a line comment. Diagnostic
     *       {@code toString()} overrides do not affect the generated SQL</li>
     *   <li>An {@link SqlExpression} literal or non-subquery {@link Condition} rendering is returned as-is, so it can
     *       end inside a {@code --} or {@code #} line comment; a caller appending further SQL after the result must
     *       terminate that comment first (the helpers in this class do)</li>
     *   <li>A {@code java.sql.Date}, {@code java.sql.Time}, {@code java.sql.Timestamp}, other {@code java.util.Date}, or
     *       {@code Calendar} is rendered as its quoted local date/time text ({@code '2020-01-02'}, {@code '03:04:05'},
     *       {@code '2020-01-02 03:04:05.0'}), matching the wall-clock fields a JDBC driver binds</li>
     *   <li>Other objects are converted via {@link N#stringOf(Object)}, then quoted and escaped</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlExpression.renderValue("text");                         // returns "'text'"
     * SqlExpression.renderValue("O'Brien");                      // returns "'O''Brien'" (single quote doubled)
     * SqlExpression.renderValue("say \"hi\"");                   // returns "'say \"hi\"'" (double quote left as-is)
     * SqlExpression.renderValue(123);                            // returns "123"
     * SqlExpression.renderValue(45.67);                          // returns "45.67"
     * SqlExpression.renderValue(null);                           // returns "null"
     * SqlExpression.renderValue(true);                           // returns "true"
     * SqlExpression.renderValue(false);                          // returns "false"
     * SqlExpression.renderValue(new SqlExpression("COUNT(*)"));  // returns "COUNT(*)" (the expression's literal)
     * SqlExpression.renderValue(Double.NaN);                     // throws IllegalArgumentException
     * }</pre>
     *
     * @param value the value to render
     * @return the SQL representation of the value, or {@code null} if a custom non-subquery
     *         {@link Condition} renderer returns {@code null}; helpers composing that result emit the literal {@code "null"}
     * @throws IllegalArgumentException if {@code value} is a {@link NamedProperty} (use {@link #of(String)} for a column reference),
     *             a {@link Float} or {@link Double} that is {@code NaN} or infinite
     *             (these have no portable SQL literal form; use {@link IsNaN}/{@link IsInfinite} instead), or a
     *             {@link Number} whose text is not a valid numeric literal, or if {@code value} is a {@link Condition}
     *             whose rendering rejects one of its own values for the same reasons,
     *             or a nested {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    public static String renderValue(final Object value) {
        if (value == null) {
            return NULL_STRING;
        }

        if (value instanceof final NamedProperty namedProperty) {
            throw new IllegalArgumentException(
                    "value must not be a NamedProperty; for a column reference use Filters.expr(\"" + namedProperty.propName() + "\")");
        }

        if (value instanceof String) {
            return (_SINGLE_QUOTE + AbstractCondition.escapeStringLiteral((String) value) + _SINGLE_QUOTE);
        } else if (value instanceof Number) {
            return AbstractCondition.formatNumberLiteral((Number) value);
        } else if (value instanceof Boolean) {
            return value.toString();
        } else if (value instanceof SqlExpression) {
            final String exprLiteral = ((SqlExpression) value).literal();
            return exprLiteral != null ? exprLiteral : NULL_STRING;
        } else if (value instanceof Condition) {
            final String conditionStr = ((Condition) value).toSql(NamingPolicy.NO_CHANGE);

            if (value instanceof SubQuery) {
                return SK.PARENTHESIS_L + QueryUtil.terminateLineComment(String.valueOf(conditionStr)) + SK.PARENTHESIS_R;
            }

            return conditionStr;
        } else {
            // A java.util.Date/Calendar would otherwise render as a UTC instant ("...T08:00:00.000Z"), which shifts the
            // inlined value by the JVM's UTC offset once the database reads it as a local date/time.
            final String localDateTime = AbstractCondition.localDateTimeText(value);

            return (_SINGLE_QUOTE + AbstractCondition.escapeStringLiteral(localDateTime != null ? localDateTime : N.stringOf(value)) + _SINGLE_QUOTE);
        }
    }

    /**
     * Creates a COUNT function expression.
     * {@code COUNT(*)} counts rows; {@code COUNT(expr)} counts non-null expression values.
     * Supply {@code DISTINCT expr} to count distinct non-null values.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.count("*");                      // Returns: "COUNT(*)"
     * String expr2 = SqlExpression.count("id");                    // Returns: "COUNT(id)"
     * String expr3 = SqlExpression.count("DISTINCT department");   // Returns: "COUNT(DISTINCT department)"
     * }</pre>
     *
     * @param expr the expression to count
     * @return a COUNT function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String count(final String expr) {
        return function(COUNT, expr);
    }

    /**
     * Creates an AVG (average) function expression.
     * AVG returns the average value of a numeric column.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.avg("salary");   // Returns: "AVG(salary)"
     * String expr2 = SqlExpression.avg("age");     // Returns: "AVG(age)"
     * }</pre>
     *
     * @param expr the expression to average
     * @return an AVG function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String avg(final String expr) {
        return function(AVG, expr);
    }

    /**
     * Creates a SUM function expression.
     * SUM returns the total sum of a numeric column.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.sum("amount");              // Returns: "SUM(amount)"
     * String expr2 = SqlExpression.sum("quantity * price");   // Returns: "SUM(quantity * price)"
     * }</pre>
     *
     * @param expr the expression to sum
     * @return a SUM function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String sum(final String expr) {
        return function(SUM, expr);
    }

    /**
     * Creates a MIN function expression.
     * MIN returns the smallest value in a set.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.min("price");           // Returns: "MIN(price)"
     * String expr2 = SqlExpression.min("created_date");   // Returns: "MIN(created_date)"
     * }</pre>
     *
     * @param expr the expression to find minimum
     * @return a MIN function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String min(final String expr) {
        return function(MIN, expr);
    }

    /**
     * Creates a MAX function expression.
     * MAX returns the largest value in a set.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.max("score");         // Returns: "MAX(score)"
     * String expr2 = SqlExpression.max("last_login");   // Returns: "MAX(last_login)"
     * }</pre>
     *
     * @param expr the expression to find maximum
     * @return a MAX function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String max(final String expr) {
        return function(MAX, expr);
    }

    /**
     * Creates an ABS (absolute value) function expression.
     * ABS returns the absolute (non-negative) value of a number.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.abs("balance");        // Returns: "ABS(balance)"
     * String expr2 = SqlExpression.abs("temperature");   // Returns: "ABS(temperature)"
     * }</pre>
     *
     * @param expr the expression to get absolute value of
     * @return an ABS function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String abs(final String expr) {
        return function(ABS, expr);
    }

    /**
     * Creates an ACOS (arc cosine) function expression.
     * ACOS returns the angle (in radians) whose cosine is the given number.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.acos("0.5");             // Returns: "ACOS(0.5)"
     * String expr2 = SqlExpression.acos("cosine_value");   // Returns: "ACOS(cosine_value)"
     * }</pre>
     *
     * @param expr the expression to calculate arc cosine of
     * @return an ACOS function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String acos(final String expr) {
        return function(ACOS, expr);
    }

    /**
     * Creates an ASIN (arc sine) function expression.
     * ASIN returns the angle (in radians) whose sine is the given number.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.asin("0.5");           // Returns: "ASIN(0.5)"
     * String expr2 = SqlExpression.asin("sine_value");   // Returns: "ASIN(sine_value)"
     * }</pre>
     *
     * @param expr the expression to calculate arc sine of
     * @return an ASIN function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String asin(final String expr) {
        return function(ASIN, expr);
    }

    /**
     * Creates an ATAN (arc tangent) function expression.
     * ATAN returns the angle (in radians) whose tangent is the given number.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.atan("1");                // Returns: "ATAN(1)"
     * String expr2 = SqlExpression.atan("tangent_value");   // Returns: "ATAN(tangent_value)"
     * }</pre>
     *
     * @param expr the expression to calculate arc tangent of
     * @return an ATAN function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String atan(final String expr) {
        return function(ATAN, expr);
    }

    /**
     * Creates a CEIL (ceiling) function expression.
     * CEIL returns the smallest integer greater than or equal to a number.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.ceil("4.2");      // Returns: "CEIL(4.2)"
     * String expr2 = SqlExpression.ceil("price");   // Returns: "CEIL(price)"
     * }</pre>
     *
     * @param expr the expression to round up
     * @return a CEIL function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String ceil(final String expr) {
        return function(CEIL, expr);
    }

    /**
     * Creates a COS (cosine) function expression.
     * COS returns the cosine of an angle in radians.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.cos("3.14159");   // Returns: "COS(3.14159)"
     * String expr2 = SqlExpression.cos("angle");    // Returns: "COS(angle)"
     * }</pre>
     *
     * @param expr the expression to calculate cosine of
     * @return a COS function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String cos(final String expr) {
        return function(COS, expr);
    }

    /**
     * Creates an EXP (exponential) function expression.
     * EXP returns e raised to the power of the given number.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.exp("2");              // Returns: "EXP(2)"
     * String expr2 = SqlExpression.exp("growth_rate");   // Returns: "EXP(growth_rate)"
     * }</pre>
     *
     * @param expr the expression to calculate exponential of
     * @return an EXP function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String exp(final String expr) {
        return function(EXP, expr);
    }

    /**
     * Creates a FLOOR function expression.
     * FLOOR returns the largest integer less than or equal to a number.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.floor("4.8");        // Returns: "FLOOR(4.8)"
     * String expr2 = SqlExpression.floor("average");   // Returns: "FLOOR(average)"
     * }</pre>
     *
     * @param expr the expression to round down
     * @return a FLOOR function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String floor(final String expr) {
        return function(FLOOR, expr);
    }

    /**
     * Creates a LOG function expression with specified base.
     * LOG returns the logarithm of a number to the specified base. The base is emitted first
     * ({@code LOG(base, value)}, as in PostgreSQL, Oracle and MySQL); SQL Server's {@code LOG(value, base)} takes the
     * arguments in the opposite order.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.log("10", "100");     // Returns: "LOG(10, 100)"
     * String expr2 = SqlExpression.log("2", "value");   // Returns: "LOG(2, value)"
     * }</pre>
     *
     * @param base the logarithm base
     * @param value the value to calculate logarithm of
     * @return a LOG function string
     * @throws IllegalArgumentException if {@code base} or {@code value} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String log(final String base, final String value) {
        return function(LOG, base, value);
    }

    /**
     * Creates an LN (natural logarithm) function expression.
     * LN returns the natural logarithm (base e) of a number.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.ln("10");       // Returns: "LN(10)"
     * String expr2 = SqlExpression.ln("value");   // Returns: "LN(value)"
     * }</pre>
     *
     * @param expr the expression to calculate natural logarithm of
     * @return an LN function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String ln(final String expr) {
        return function(LN, expr);
    }

    /**
     * Creates a MOD (modulo) function expression.
     * MOD returns the remainder of division.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.mod("10", "3");             // Returns: "MOD(10, 3)"
     * String expr2 = SqlExpression.mod("id", "batch_size");   // Returns: "MOD(id, batch_size)"
     * }</pre>
     *
     * @param dividend the dividend
     * @param divisor the divisor
     * @return a MOD function string
     * @throws IllegalArgumentException if {@code dividend} or {@code divisor} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String mod(final String dividend, final String divisor) {
        return function(MOD, dividend, divisor);
    }

    /**
     * Creates a POWER function expression.
     * POWER returns a number raised to the power of another number.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.power("2", "10");             // Returns: "POWER(2, 10)"
     * String expr2 = SqlExpression.power("base", "exponent");   // Returns: "POWER(base, exponent)"
     * }</pre>
     *
     * @param base the base
     * @param exponent the exponent
     * @return a POWER function string
     * @throws IllegalArgumentException if {@code base} or {@code exponent} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String power(final String base, final String exponent) {
        return function(POWER, base, exponent);
    }

    /**
     * Creates a SIGN function expression.
     * SIGN returns -1, 0, or 1 depending on the sign of the number.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.sign("-5");         // Returns: "SIGN(-5)"
     * String expr2 = SqlExpression.sign("balance");   // Returns: "SIGN(balance)"
     * }</pre>
     *
     * @param expr the expression to get sign of
     * @return a SIGN function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String sign(final String expr) {
        return function(SIGN, expr);
    }

    /**
     * Creates a SIN (sine) function expression.
     * SIN returns the sine of an angle in radians.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.sin("1.5708");   // Returns: "SIN(1.5708)"
     * String expr2 = SqlExpression.sin("angle");   // Returns: "SIN(angle)"
     * }</pre>
     *
     * @param expr the expression to calculate sine of
     * @return a SIN function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String sin(final String expr) {
        return function(SIN, expr);
    }

    /**
     * Creates a SQRT (square root) function expression.
     * SQRT returns the square root of a number.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.sqrt("16");      // Returns: "SQRT(16)"
     * String expr2 = SqlExpression.sqrt("area");   // Returns: "SQRT(area)"
     * }</pre>
     *
     * @param expr the expression to calculate square root of
     * @return a SQRT function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String sqrt(final String expr) {
        return function(SQRT, expr);
    }

    /**
     * Creates a TAN (tangent) function expression.
     * TAN returns the tangent of an angle in radians.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.tan("0.7854");   // Returns: "TAN(0.7854)"
     * String expr2 = SqlExpression.tan("angle");   // Returns: "TAN(angle)"
     * }</pre>
     *
     * @param expr the expression to calculate tangent of
     * @return a TAN function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String tan(final String expr) {
        return function(TAN, expr);
    }

    /**
     * Creates a CONCAT function expression that concatenates two operands.
     * The two arguments are emitted verbatim inside {@code CONCAT(...)}; pass a column
     * reference as-is, and pre-quote any literal string values (e.g. {@code "' '"}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.concat("firstName", "' '");
     * // Returns: "CONCAT(firstName, ' ')"
     *
     * String expr2 = SqlExpression.concat("city", "', '");
     * // Returns: "CONCAT(city, ', ')"
     * }</pre>
     *
     * @param expr1 the first SQL expression (column reference or pre-quoted literal)
     * @param expr2 the second SQL expression (column reference or pre-quoted literal)
     * @return a CONCAT function string of the form {@code CONCAT(expr1, expr2)}
     * @throws IllegalArgumentException if {@code expr1} or {@code expr2} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String concat(final String expr1, final String expr2) {
        return function(CONCAT, expr1, expr2);
    }

    /**
     * Creates a REPLACE function expression.
     * REPLACE substitutes occurrences of a substring within a string.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.replace("email", "'@'", "'_at_'");
     * // Returns: "REPLACE(email, '@', '_at_')"
     * 
     * String expr2 = SqlExpression.replace("phone", "'-'", "''");
     * // Returns: "REPLACE(phone, '-', '')"
     * }</pre>
     *
     * @param expr the SQL expression to search in
     * @param oldString the SQL expression for the substring to search for, emitted verbatim (pre-quote a literal string, e.g. {@code "'@'"})
     * @param replacement the SQL expression for the replacement, emitted verbatim (pre-quote a literal string, e.g. {@code "'_at_'"})
     * @return a REPLACE function string
     * @throws IllegalArgumentException if {@code expr}, {@code oldString}, or {@code replacement} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String replace(final String expr, final String oldString, final String replacement) {
        return function(REPLACE, expr, oldString, replacement);
    }

    /**
     * Creates a LENGTH function expression.
     * The unit depends on the database: for example, MySQL counts bytes rather than characters.
     * This method emits {@code LENGTH(expr)} without translating it for the target dialect.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.length("name");           // Returns: "LENGTH(name)"
     * String expr2 = SqlExpression.length("description");   // Returns: "LENGTH(description)"
     * }</pre>
     *
     * @param expr the SQL expression whose length is returned
     * @return a LENGTH function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String length(final String expr) {
        return function(LENGTH, expr);
    }

    /**
     * Creates a SUBSTR function expression starting from a position.
     * SUBSTR extracts a substring starting at the specified position.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.substr("phone", 1);   // Returns: "SUBSTR(phone, 1)"
     * String expr2 = SqlExpression.substr("code", 3);   // Returns: "SUBSTR(code, 3)"
     * }</pre>
     *
     * @param expr the SQL expression to extract from
     * @param fromIndex the starting position (1-based)
     * @return a SUBSTR function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String substr(final String expr, final int fromIndex) {
        return function(SUBSTR, expr, fromIndex);
    }

    /**
     * Creates a SUBSTR function expression with start position and length.
     * SUBSTR extracts a substring of specified length starting at the given position.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.substr("phone", 1, 3);   // Returns: "SUBSTR(phone, 1, 3)"
     * String expr2 = SqlExpression.substr("zip", 1, 5);    // Returns: "SUBSTR(zip, 1, 5)"
     * }</pre>
     *
     * @param expr the SQL expression to extract from
     * @param fromIndex the starting position (1-based)
     * @param length the number of characters to extract
     * @return a SUBSTR function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String substr(final String expr, final int fromIndex, final int length) {
        return function(SUBSTR, expr, fromIndex, length);
    }

    /**
     * Creates a TRIM function expression.
     * TRIM removes leading and trailing spaces from a string.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.trim("input");        // Returns: "TRIM(input)"
     * String expr2 = SqlExpression.trim("user_name");   // Returns: "TRIM(user_name)"
     * }</pre>
     *
     * @param expr the SQL expression to trim
     * @return a TRIM function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String trim(final String expr) {
        return function(TRIM, expr);
    }

    /**
     * Creates an LTRIM (left trim) function expression.
     * LTRIM removes leading spaces from a string.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.ltrim("comment");    // Returns: "LTRIM(comment)"
     * String expr2 = SqlExpression.ltrim("address");   // Returns: "LTRIM(address)"
     * }</pre>
     *
     * @param expr the SQL expression to left trim
     * @return an LTRIM function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String ltrim(final String expr) {
        return function(LTRIM, expr);
    }

    /**
     * Creates an RTRIM (right trim) function expression.
     * RTRIM removes trailing spaces from a string.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.rtrim("code");           // Returns: "RTRIM(code)"
     * String expr2 = SqlExpression.rtrim("description");   // Returns: "RTRIM(description)"
     * }</pre>
     *
     * @param expr the SQL expression to right trim
     * @return an RTRIM function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String rtrim(final String expr) {
        return function(RTRIM, expr);
    }

    /**
     * Creates an LPAD (left pad) function expression.
     * LPAD pads a string on the left to a specified length with a given string.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.lpad("id", 10, "'0'");     // Returns: "LPAD(id, 10, '0')"
     * String expr2 = SqlExpression.lpad("code", 5, "' '");   // Returns: "LPAD(code, 5, ' ')"
     * }</pre>
     *
     * @param expr the SQL expression to pad
     * @param length the total length after padding
     * @param padExpr the SQL expression to pad with, emitted verbatim (pre-quote a literal string, e.g. {@code "'0'"})
     * @return an LPAD function string
     * @throws IllegalArgumentException if {@code expr} or {@code padExpr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String lpad(final String expr, final int length, final String padExpr) {
        return function(LPAD, expr, length, padExpr);
    }

    /**
     * Creates an RPAD (right pad) function expression.
     * RPAD pads a string on the right to a specified length with a given string.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.rpad("name", 20, "' '");    // Returns: "RPAD(name, 20, ' ')"
     * String expr2 = SqlExpression.rpad("code", 10, "'X'");   // Returns: "RPAD(code, 10, 'X')"
     * }</pre>
     *
     * @param expr the SQL expression to pad
     * @param length the total length after padding
     * @param padExpr the SQL expression to pad with, emitted verbatim (pre-quote a literal string, e.g. {@code "' '"})
     * @return an RPAD function string
     * @throws IllegalArgumentException if {@code expr} or {@code padExpr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String rpad(final String expr, final int length, final String padExpr) {
        return function(RPAD, expr, length, padExpr);
    }

    /**
     * Creates a LOWER function expression.
     * LOWER converts all characters in a string to lowercase.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.lower("email");      // Returns: "LOWER(email)"
     * String expr2 = SqlExpression.lower("COUNTRY");   // Returns: "LOWER(COUNTRY)"
     * }</pre>
     *
     * @param expr the SQL expression to convert to lowercase
     * @return a LOWER function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String lower(final String expr) {
        return function(LOWER, expr);
    }

    /**
     * Creates an UPPER function expression.
     * UPPER converts all characters in a string to uppercase.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String expr = SqlExpression.upper("name");            // Returns: "UPPER(name)"
     * String expr2 = SqlExpression.upper("country_code");   // Returns: "UPPER(country_code)"
     * }</pre>
     *
     * @param expr the SQL expression to convert to uppercase
     * @return an UPPER function string
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, blank, comment-only,
     *                                  or contains an unterminated block comment
     */
    public static String upper(final String expr) {
        return function(UPPER, expr);
    }

    /**
     * Returns an empty list as expressions have no parameters.
     * Expressions are literal SQL strings and don't have bindable parameters.
     *
     * <p>This method is {@code final}: the condition model and the query builders render every
     * {@code SqlExpression} (including subclasses) as raw SQL and never bind parameters for it,
     * so a subclass cannot attach bind values.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * ImmutableList<Object> params = SqlExpression.of("price * quantity").parameters();   // returns []
     * boolean empty = params.isEmpty();                                                   // returns true
     * SqlExpression.of("id = 5").parameters();                                            // returns [] (value is part of the literal, not a parameter)
     * }</pre>
     *
     * @return an empty immutable list
     */
    @Override
    public final ImmutableList<Object> parameters() {
        return ImmutableList.empty();
    }

    @Override
    protected final void appendParametersTo(final List<Object> out) {
        // SqlExpression carries no bind parameters.
    }

    private static String function(final String functionName, final String arg) {
        checkFunctionArg(functionName, 1, arg);

        return functionName + SK._PARENTHESIS_L + QueryUtil.terminateLineComment(arg) + SK._PARENTHESIS_R;
    }

    private static String function(final String functionName, final String arg1, final String arg2) {
        checkFunctionArg(functionName, 1, arg1);
        checkFunctionArg(functionName, 2, arg2);

        return functionName + SK._PARENTHESIS_L + QueryUtil.terminateLineComment(arg1) + COMMA_SPACE + QueryUtil.terminateLineComment(arg2) + SK._PARENTHESIS_R;
    }

    private static String function(final String functionName, final String arg1, final String arg2, final String arg3) {
        checkFunctionArg(functionName, 1, arg1);
        checkFunctionArg(functionName, 2, arg2);
        checkFunctionArg(functionName, 3, arg3);

        return functionName + SK._PARENTHESIS_L + QueryUtil.terminateLineComment(arg1) + COMMA_SPACE + QueryUtil.terminateLineComment(arg2) + COMMA_SPACE
                + QueryUtil.terminateLineComment(arg3) + SK._PARENTHESIS_R;
    }

    private static String function(final String functionName, final String arg1, final int arg2) {
        checkFunctionArg(functionName, 1, arg1);

        return functionName + SK._PARENTHESIS_L + QueryUtil.terminateLineComment(arg1) + COMMA_SPACE + arg2 + SK._PARENTHESIS_R;
    }

    private static String function(final String functionName, final String arg1, final int arg2, final int arg3) {
        checkFunctionArg(functionName, 1, arg1);

        return functionName + SK._PARENTHESIS_L + QueryUtil.terminateLineComment(arg1) + COMMA_SPACE + arg2 + COMMA_SPACE + arg3 + SK._PARENTHESIS_R;
    }

    private static String function(final String functionName, final String arg1, final int arg2, final String arg3) {
        checkFunctionArg(functionName, 1, arg1);
        checkFunctionArg(functionName, 3, arg3);

        return functionName + SK._PARENTHESIS_L + QueryUtil.terminateLineComment(arg1) + COMMA_SPACE + arg2 + COMMA_SPACE + QueryUtil.terminateLineComment(arg3)
                + SK._PARENTHESIS_R;
    }

    private static void checkFunctionArg(final String functionName, final int argNumber, final String arg) {
        switch (sqlFragmentProblem(arg)) {
            case BLANK_SQL_FRAGMENT -> throw new IllegalArgumentException("Argument " + argNumber + " of " + functionName + "() must not be null or blank");
            case COMMENT_ONLY_SQL_FRAGMENT -> throw new IllegalArgumentException(
                    "Argument " + argNumber + " of " + functionName + "() must not be blank or consist only of SQL comments");
            case UNTERMINATED_COMMENT_SQL_FRAGMENT -> throw new IllegalArgumentException(
                    "Argument " + argNumber + " of " + functionName + "() must not contain " + unterminatedBlockCommentDefect(arg) + ": " + arg);
            default -> {
                // valid
            }
        }
    }

    /**
     * Returns whether the given word is a registered SQL keyword.
     * Null and truth-value literals ({@code NULL}, {@code TRUE}, {@code FALSE}, {@code UNKNOWN}) and {@code DEFAULT}
     * match in any ASCII case. Other keywords match case-sensitively,
     * so lower-case columns such as {@code order} still follow the naming policy.
     *
     * @param word the token to check; may be {@code null}
     * @return {@code true} if {@code word} is a registered SQL keyword; {@code false} for {@code null}
     */
    static boolean isSqlKeyword(final String word) {
        // Set.copyOf sets throw NullPointerException from contains(null).
        return word != null && (NamingSupport.SQL_KEY_WORDS.contains(word) || QueryUtil.isSqlLiteralKeyword(word));
    }

    /**
     * Returns the shared identifier converter for {@code namingPolicy}.
     *
     * @param namingPolicy the naming policy to apply, or {@code null} for {@link NamingPolicy#NO_CHANGE}
     * @return the precomputed identifier converter
     */
    static UnaryOperator<String> converter(final NamingPolicy namingPolicy) {
        return NamingSupport.CONVERTERS_BY_POLICY[(namingPolicy == null ? NamingPolicy.NO_CHANGE : namingPolicy).ordinal()];
    }

    /**
     * Returns whether the given character can start a SQL identifier.
     *
     * @param ch the character to check
     * @return {@code true} if {@code ch} is an ASCII letter or an underscore ({@code '_'})
     */
    static boolean isIdentifierStart(final char ch) {
        return Strings.isAsciiAlpha(ch) || ch == '_';
    }

    /**
     * Returns whether the literal consists only of ASCII letters, digits and underscores, so that it is at most
     * one identifier (or one keyword, or one digit-leading token) for the tokenizer. Unlike
     * {@link QueryUtil#SIMPLE_COLUMN_NAME_PATTERN} this rejects {@code '-'} (a hyphen may be SQL subtraction
     * and must be split into operands by the tokenizer) and allocates no {@code Matcher}.
     *
     * @param literal the non-empty literal to check
     * @return {@code true} if every character is in {@code [A-Za-z0-9_]}
     */
    static boolean isSimpleIdentifier(final String literal) {
        final int len = literal.length();
        if (len == 0) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            final char ch = literal.charAt(i);

            if (!(isIdentifierStart(ch) || (ch >= '0' && ch <= '9'))) {
                return false;
            }
        }

        return true;
    }

    /**
     * Returns the string form of this expression, with the naming policy applied to any
     * identifiers (column or property names) that can be detected within the literal.
     * Function names, quoted strings (including prefixed literals such as {@code N'text'}), delimited
     * identifiers ({@code "name"}, {@code `name`}, {@code [name]}, including the delimited part of a qualified
     * name such as {@code t."firstName"}, whose unquoted qualifier is still converted), SQL
     * variables (such as {@code @name}), parameter placeholders ({@code ?}, {@code :name},
     * {@code #{name}}, {@code ${name}}), and numeric literals are left unchanged by the naming policy.
     * When a token glues more than a name together, only its leading name is converted:
     * {@code unitPrice::numeric(10, 2)} renders as {@code unit_price::numeric(10, 2)} under {@code SNAKE_CASE}
     * (the cast type is kept, including a quoted one such as {@code ::"OrderStatus"}),
     * {@code myTags[:tagIndex]} as {@code my_tags[:tagIndex]}, and {@code log_${month}} keeps its marker. The
     * interior of an array subscript or constructor is rendered like a nested expression:
     * {@code ARRAY[firstName, 2]} renders as {@code ARRAY[first_name, 2]}. If that interior contains a comment or
     * {@code #} outside a string literal, it is copied unchanged. A column that follows a delimited qualifier is
     * converted ({@code "T".firstName} renders as {@code "T".first_name}), and so is one that follows a glued marker
     * and a dot (<code>log_${month}.createdAt</code> renders as <code>log_${month}.created_at</code>).
     * A PostgreSQL dollar-quoted string ({@code $$...$$}, {@code $tag$...$tag$}) that starts a word is copied as written,
     * whitespace and words included ({@code $$aB cD$$} stays {@code $$aB cD$$} under {@code SNAKE_CASE}), in a
     * subscript or array constructor too ({@code ARRAY[$$a  b$$]}). From one whose text a
     * server without dollar quotes reads differently, because it holds a quote character, a {@code [}, a {@code #} or a
     * comment opener ({@code $$it's$$}), or that is never closed, the rest of the literal (in a subscript, at least the rest of
     * the subscript) is copied exactly as written, as described below for a backslash before a quote.
     * Bind names and MyBatis attributes inside a {@code #{...}} or {@code ${...}} marker are also
     * protected when the marker contains whitespace; tokenization can still normalize whitespace
     * runs. A marker without a closing <code>'}'</code> is not a binding and is converted like ordinary SQL. Recognized SQL
     * keyword tokens are also left unchanged when written in their canonical upper-case form
     * (for example {@code CURRENT_DATE}). Null and truth-value literals ({@code NULL}, {@code TRUE}, {@code FALSE},
     * {@code UNKNOWN}) and {@code DEFAULT} stay unchanged in any case (for example {@code false} or {@code dEfAuLt}).
     * Other lower-case tokens follow the naming policy as identifiers.
     * An upper-case keyword outside that registry (such as {@code CASE}, {@code WHEN} or {@code INTERVAL})
     * is converted like an identifier too; for a keyword without an underscore this changes only its letter case,
     * which SQL ignores ({@code CASE WHEN isActive THEN 1 END} renders as {@code case when is_active then 1 end}
     * under {@code SNAKE_CASE}). Leading and trailing underscore runs of an identifier are preserved and only the
     * part between them is converted (see {@link QueryUtil#convertIdentifier(String, NamingPolicy)}),
     * so {@code _firstName} renders as {@code _first_name} and {@code _1} stays {@code _1}.
     * A literal that is not a single simple identifier is tokenized by
     * {@link QueryUtil#tokenizeExpression(String)} and reassembled from its tokens. Runs of whitespace
     * collapse to a single space. A line break between two string literals is kept, because adjacent
     * literals are concatenated only across one. Complete nested block comments are preserved as written.
     * MySQL/MariaDB executable comments ({@code /*!...*}{@code /}, {@code /*M!...*}{@code /}) and optimizer hints
     * ({@code /*+...*}{@code /}) are kept as written, since a database runs them; predicate validation without a dialect
     * rejects an executable comment whose body opens a quote or comment ({@link QueryUtil#hasExecutableCommentHidingDelimiter(String)}).
     * Ordinary SQL comments are stripped. This includes
     * MySQL-style {@code #} line comments: outside a {@code FROM}/{@code JOIN} temp-table position and
     * the {@code #{...}}, {@code #>}, {@code #>>} and {@code #-} forms, a {@code #} and the rest of the
     * line are dropped, so PostgreSQL's {@code #} bitwise-XOR operator cannot be used inside an
     * expression literal. An expression whose whole text is consumed this way renders as the empty
     * string. Standard predicate and scalar-value constructors reject unambiguous comment-only
     * expressions, such as {@code -- comment} or {@code # comment}. A leading
     * {@code #name} or {@code ##name} is retained during construction because it can reference a
     * SQL Server temporary table; use a SQL Server query builder to render that form, since this
     * dialect-neutral rendering still treats {@code #name} as a hash comment and converts the name in
     * {@code ##name} like an identifier ({@code ##tmpTable} renders as {@code ##tmp_table} under {@code SNAKE_CASE}).
     * The tokenizer reads a backslash before a quote as an escape, as MySQL does. In standard SQL the backslash
     * is an ordinary character, and {@link #renderValue(Object)} renders the value {@code C:\} as {@code 'C:\'}.
     * Where the two readings place a quote boundary differently, this rendering cannot tell which one applies. The
     * first token whose extent depends on the reading, and all the text after it, is therefore copied exactly as
     * written: no conversion, no comment stripping, no whitespace collapsing. Without this, a quoted value would
     * be converted as an identifier, or a {@code --} inside a later string would be dropped as a comment.
     * PostgreSQL {@code E'...'} strings honor backslash escapes under both readings and are not affected.
     * A non-ASCII space glued inside a word (such as the ideographic space U+3000 or NBSP), which the tokenizer
     * does not split at, is emitted as one plain space and the words around it are rendered separately; quoted
     * text, markers, subscripts, tokens starting with {@code $} and verbatim text keep such characters as written.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * SqlExpression.of("firstName").toSql(NamingPolicy.SNAKE_CASE);          // returns "first_name"
     * SqlExpression.of("_firstName").toSql(NamingPolicy.SNAKE_CASE);         // returns "_first_name"
     * SqlExpression.of("firstName = 'John'").toSql(NamingPolicy.SNAKE_CASE); // returns "first_name = 'John'" (identifier converted, quoted literal kept)
     * SqlExpression.of("price-tax").toSql(NamingPolicy.CAMEL_CASE);          // returns "price-tax" (SQL subtraction preserved; each operand converted independently)
     * SqlExpression.of("price  *  2").toSql(NamingPolicy.NO_CHANGE);         // returns "price * 2" (parser path collapses whitespace runs)
     * SqlExpression.of("firstName").toSql(NamingPolicy.NO_CHANGE);           // returns "firstName"
     * SqlExpression.of("firstName").toSql(null);                             // returns "firstName" (null defaults to NO_CHANGE)
     * SqlExpression.of("").toSql(NamingPolicy.NO_CHANGE);                    // returns "" (empty literal)
     * // an uninitialized instance (null literal, only possible via deserialization) returns "null"
     * }</pre>
     *
     * @param namingPolicy the naming policy to apply to detected identifiers;
     *                     if {@code null}, {@link NamingPolicy#NO_CHANGE} is used
     * @return the expression string with identifiers converted according to the naming policy
     */
    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        final NamingPolicy effectiveNamingPolicy = namingPolicy == null ? NamingPolicy.NO_CHANGE : namingPolicy;
        // Dispatch through literal() for subclasses so overridden literals match validation and renderValue(),
        // and bypass cachedParsedLiteral because a subclass override may be dynamic.
        final boolean exact = getClass() == SqlExpression.class;
        final String currentLiteral = exact ? literal : literal();

        if (currentLiteral == null) {
            return NULL_STRING;
        } else if (currentLiteral.isEmpty()) {
            return Strings.EMPTY;
        }

        // The length cutoff only bounds the isSimpleIdentifier scan; it is not a correctness guard, since the
        // tokenizer path below renders a lone [A-Za-z0-9_]+ token identically for every length and policy.
        // AbstractQueryBuilder.appendStringExpr/isSimpleColumnName mirror this fast path.
        if (currentLiteral.length() < 64 && isSimpleIdentifier(currentLiteral)) {
            // Mirror the parse path below: identifiers starting with an ASCII letter or underscore are
            // naming-policy converted (leading/trailing underscore runs preserved by QueryUtil.convertIdentifier);
            // a digit-leading token (e.g. "2faCode") passes through unchanged.
            // Hyphen-containing literals (e.g. "price-tax", SQL subtraction) are rejected by isSimpleIdentifier:
            // CAMEL_CASE/SNAKE_CASE conversion would swallow the '-', so they take the parser path below,
            // which converts each operand independently.
            if (effectiveNamingPolicy == NamingPolicy.NO_CHANGE || !isIdentifierStart(currentLiteral.charAt(0)) || isSqlKeyword(currentLiteral)) {
                return currentLiteral;
            }

            return QueryUtil.convertIdentifier(currentLiteral, effectiveNamingPolicy);
        }

        List<String> words = exact ? cachedParsedLiteral : null;

        if (words == null) {
            words = QueryUtil.tokenizeExpression(currentLiteral);

            // Only short literals on exact SqlExpression instances keep their tokens: the token list costs
            // several times the literal's size (an 80K-char IN list retains ~650 KB per instance).
            if (exact && currentLiteral.length() <= MAX_CACHED_LITERAL_LENGTH) {
                cachedParsedLiteral = words;
            }
        }

        final StringBuilder sb = new StringBuilder(currentLiteral.length() + 16);
        // The token loop is shared with the query builders (QueryUtil.appendRawExpression), so both rendering
        // paths treat markers, literals, glued subscripts/casts and escape-dependent quotes identically. This
        // dialect-neutral rendering cannot know whether a backslash escapes a quote, so it checks both readings.
        final UnaryOperator<String> converter = NamingSupport.CONVERTERS_BY_POLICY[effectiveNamingPolicy.ordinal()];

        QueryUtil.appendRawExpression(sb, currentLiteral, words, SqlParser.tokenizer(), false, converter, converter);

        return sb.toString();
    }

    /**
     * Computes the hash code based on the literal string.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * int hash = new SqlExpression("price * quantity").hashCode();                  // "price * quantity".hashCode()
     * boolean sameHash = hash == SqlExpression.of("price * quantity").hashCode();   // true (same literal)
     * }</pre>
     *
     * @return the hash code of the literal, or {@code 0} if the literal is {@code null}
     *         (only possible for an uninitialized instance produced by the package-private
     *         default constructor, e.g., during Kryo deserialization)
     */
    @Override
    public int hashCode() {
        final String currentLiteral = getClass() == SqlExpression.class ? literal : literal();
        return (currentLiteral == null) ? 0 : currentLiteral.hashCode();
    }

    /**
     * Checks if this expression equals another object.
     * Two expressions are equal if they have the exact same runtime class and literal string.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * new SqlExpression("a + b").equals(new SqlExpression("a + b"));   // returns true (same literal)
     * SqlExpression.of("a + b").equals(SqlExpression.of("a + b"));     // returns true (same literal)
     * new SqlExpression("a + b").equals(new SqlExpression("a - b"));   // returns false (different literal)
     * new SqlExpression("a + b").equals("a + b");                      // returns false (not an SqlExpression)
     * }</pre>
     *
     * @param obj the object to compare with
     * @return {@code true} if the objects have the same runtime class and literal string
     */
    @Override
    public boolean equals(final Object obj) {
        if (this == obj) {
            return true;
        }

        if (obj == null || getClass() != obj.getClass()) {
            return false;
        }

        final SqlExpression other = (SqlExpression) obj;
        final String currentLiteral = getClass() == SqlExpression.class ? literal : literal();
        final String otherLiteral = other.getClass() == SqlExpression.class ? other.literal : other.literal();
        return N.equals(currentLiteral, otherLiteral);
    }
}
