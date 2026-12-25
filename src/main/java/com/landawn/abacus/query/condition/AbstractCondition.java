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

import static com.landawn.abacus.util.SK.COMMA_SPACE;
import static com.landawn.abacus.util.SK.SPACE;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Date;
import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.SortDirection;
import com.landawn.abacus.query.SqlParser;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Abstract base class for all condition implementations.
 * This class provides common functionality for conditions including operator storage,
 * utility methods for SQL representation, and property name formatting.
 *
 * <p>{@code AbstractCondition} serves as the foundation for the condition hierarchy, implementing
 * the {@link Condition} interface. Logical-composition helpers ({@code and()}, {@code or()},
 * {@code not()}, {@code xor()}) are provided by the {@link ComposableCondition} subclass, not by
 * this class directly; instances of {@code AbstractCondition} that do not also extend
 * {@code ComposableCondition} (e.g. clause types like {@link Where}, {@link OrderBy}) cannot be
 * combined with logical operators.</p>
 *
 * <p>Key features:</p>
 * <ul>
 *   <li>Immutable operator storage after construction</li>
 *   <li>Static utility helpers for parameter and property-name formatting (used by subclasses)</li>
 *   <li>Default {@link #toString()} that delegates to {@link #toSql(NamingPolicy)} with
 *       {@link NamingPolicy#NO_CHANGE}</li>
 * </ul>
 *
 * @see Condition
 * @see ComposableCondition
 * @see Operator
 */
public abstract class AbstractCondition implements Condition {

    /** Portable decimal, integer, or scientific-notation literal syntax accepted when a {@link Number} is rendered inline. */
    private static final Pattern SQL_NUMBER_LITERAL_PATTERN = Pattern.compile("[+-]?(?:(?:\\d+(?:\\.\\d*)?)|(?:\\.\\d+))(?:[eE][+-]?\\d+)?");

    /** The operators representing SQL query clauses (WHERE, JOIN, GROUP BY, set operations, etc.); see {@link #isClause(Operator)}. */
    private static final EnumSet<Operator> clauseOperators = EnumSet.of(Operator.JOIN, Operator.LEFT_JOIN, Operator.RIGHT_JOIN, Operator.FULL_JOIN,
            Operator.CROSS_JOIN, Operator.INNER_JOIN, Operator.NATURAL_JOIN, Operator.WHERE, Operator.GROUP_BY, Operator.HAVING, Operator.ORDER_BY,
            Operator.LIMIT, Operator.OFFSET, Operator.FOR_UPDATE, Operator.UNION_ALL, Operator.UNION, Operator.INTERSECT, Operator.EXCEPT, Operator.MINUS);

    /**
     * The SQL spellings ({@link Operator#sqlToken()}) of {@code clauseOperators}, used directly by
     * {@link #isClause(String)} and {@code mayStartMultiWordClauseToken(String)}.
     */
    private static final String[] clauseTokens = clauseOperators.stream().map(Operator::sqlToken).toArray(String[]::new);

    /**
     * The operator for this condition.
     * This field is immutable once set in the constructor and defines
     * the type of operation this condition represents.
     */
    protected final Operator operator;

    // Construction-only hint for owned array operands. Unknown (zero, including after
    // deserialization) uses the general traversal. A shared array in any operand
    // enables memoization for the whole condition, including both bounds or all IN rows.
    private static final byte UNSHARED_ARRAYS = 1;
    private static final byte SHARED_ARRAYS = 2;
    private transient byte arraySharing;

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized AbstractCondition instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    AbstractCondition() {
        operator = null;
    }

    /**
     * Creates a new {@code AbstractCondition} with the specified operator.
     * The operator is immutable once set and defines the behavior of this condition.
     * Subclass constructors must supply a non-{@code null} operator.
     *
     * @param operator the operator for this condition (must not be {@code null})
     * @throws IllegalArgumentException if {@code operator} is {@code null}
     */
    protected AbstractCondition(final Operator operator) {
        this.operator = N.checkArgNotNull(operator, cs.operator);
    }

    /**
     * Checks if the given operator is a valid clause operator.
     * Clause operators represent major SQL query components like WHERE, JOIN, GROUP BY, etc.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * boolean result1 = isClause(Operator.WHERE);      // true
     * boolean result2 = isClause(Operator.ORDER_BY);   // true
     * boolean result3 = isClause(Operator.LEFT_JOIN);  // true
     * boolean result4 = isClause(Operator.EQUAL);      // false
     * boolean result5 = isClause(Operator.AND);        // false
     * boolean result6 = isClause((Operator) null);     // false
     * }</pre>
     *
     * @param operator the operator to check (may be {@code null})
     * @return {@code true} if the operator is a clause operator, {@code false} otherwise
     */
    protected static boolean isClause(final Operator operator) {
        return operator != null && clauseOperators.contains(operator);
    }

    /**
     * Checks if the given operator is a JOIN operator: {@code JOIN}, {@code LEFT JOIN},
     * {@code RIGHT JOIN}, {@code FULL JOIN}, {@code CROSS JOIN}, {@code INNER JOIN}, or
     * {@code NATURAL JOIN}. Shared by {@link Join} (which requires such an operator) and
     * {@link Clause} (which rejects it).
     *
     * @param operator the operator to check (may be {@code null})
     * @return {@code true} if the operator is a JOIN operator, {@code false} otherwise
     */
    protected static boolean isJoinOperator(final Operator operator) {
        return operator == Operator.JOIN || operator == Operator.LEFT_JOIN || operator == Operator.RIGHT_JOIN || operator == Operator.FULL_JOIN
                || operator == Operator.CROSS_JOIN || operator == Operator.INNER_JOIN || operator == Operator.NATURAL_JOIN;
    }

    /**
     * Checks if the given string is the SQL spelling of a clause operator, case-insensitively.
     *
     * <p>Only the SQL token counts, not the Java enum alias that {@link Operator#of(String)} also
     * accepts: {@code ORDER BY} starts a clause, while {@code order_by} is an ordinary identifier even
     * though {@code Operator.of("order_by")} resolves to {@link Operator#ORDER_BY}. Without that
     * distinction a column literally named {@code order_by} or {@code union_all} would be misread as the
     * start of a clause.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * boolean result1 = isClause("WHERE");      // true
     * boolean result2 = isClause("ORDER BY");   // true
     * boolean result3 = isClause("group by");   // true (case-insensitive)
     * boolean result4 = isClause("order_by");   // false (enum alias, not SQL spelling)
     * boolean result5 = isClause("=");          // false
     * boolean result6 = isClause("AND");        // false
     * }</pre>
     *
     * @param operator the operator string to check (may be {@code null} or empty)
     * @return {@code true} if the operator string is the SQL spelling of a clause operator, {@code false} otherwise
     */
    protected static boolean isClause(final String operator) {
        if (Strings.isEmpty(operator)) {
            return false;
        }

        for (final String token : clauseTokens) {
            if (equalsAsciiIgnoreCase(token, operator)) {
                return true;
            }
        }

        return false;
    }

    /** Matches an uppercase ASCII token without folding Unicode lookalikes into SQL keywords. */
    private static boolean equalsAsciiIgnoreCase(final String upperAsciiToken, final String candidate) {
        return candidate != null && candidate.length() == upperAsciiToken.length() && regionMatchesAsciiIgnoreCase(upperAsciiToken, 0, candidate);
    }

    /**
     * Checks whether the slice of the all-uppercase ASCII {@code upperAsciiToken} starting at {@code offset} matches
     * {@code word} using ASCII-only case folding.
     */
    private static boolean regionMatchesAsciiIgnoreCase(final String upperAsciiToken, final int offset, final String word) {
        for (int i = 0, len = word.length(); i < len; i++) {
            final char tc = upperAsciiToken.charAt(offset + i);
            final char wc = word.charAt(i);

            if (tc != wc && (wc < 'a' || wc > 'z' || (wc - ('a' - 'A')) != tc)) {
                return false;
            }
        }

        return true;
    }

    /**
     * Checks whether {@code firstWord + " " + secondWord} matches any two-word token in {@link #clauseTokens},
     * ignoring ASCII case and without allocating the concatenated string.
     */
    private static boolean isTwoWordClause(final String firstWord, final String secondWord) {
        final int firstLen = firstWord.length();
        final int totalLen = firstLen + 1 + secondWord.length();

        for (final String token : clauseTokens) {
            if (token.length() == totalLen && token.charAt(firstLen) == ' ' && regionMatchesAsciiIgnoreCase(token, 0, firstWord)
                    && regionMatchesAsciiIgnoreCase(token, firstLen + 1, secondWord)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Whether {@code word} equals, ignoring ASCII case, the first word of a multi-word clause token such as
     * {@code ORDER BY} or {@code LEFT JOIN}: a necessary condition for {@code word + " " + next} to be a clause token.
     */
    private static boolean mayStartMultiWordClauseToken(final String word) {
        final int len = word.length();

        for (final String token : clauseTokens) {
            if (token.length() > len && token.charAt(len) == ' ' && regionMatchesAsciiIgnoreCase(token, 0, word)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Checks if the given condition is a clause condition.
     * A condition's {@link Condition#operator() operator} is checked first (including for {@link SqlExpression}
     * subclasses that override {@code operator()}). If the operator is not a clause operator and the condition is an
     * {@link SqlExpression}, the leading keyword(s) of its (non-empty) literal are inspected instead — one-word clauses ({@code WHERE}, {@code UNION}, …),
     * two-word clauses ({@code ORDER BY}, {@code LEFT JOIN}, …), the optional {@code OUTER} form
     * ({@code LEFT OUTER JOIN}), and multi-word {@code NATURAL} joins ({@code NATURAL LEFT [OUTER] JOIN},
     * {@code NATURAL INNER JOIN}, …) are all recognized, case-insensitively and skipping leading SQL comments.
     * This check recognizes builder clauses. A leading {@code SELECT} or {@code FROM} does not by itself
     * make an expression a clause, and callers remain responsible for the SQL syntax.
     *
     * <p>{@code WHERE}, {@code HAVING}, {@code UNION} and {@code JOIN} always start a clause. {@code LIMIT}, {@code OFFSET},
     * {@code MINUS}, {@code EXCEPT} and {@code INTERSECT} can also be column names. They are treated as a column when a
     * comparison, Boolean, containment, JSON or predicate operator follows ({@code offset > 5}, {@code minus IS NULL},
     * {@code minus ? 'key'}) or when a subscript is attached ({@code minus[1]}). Forms that supply a row count remain
     * clauses ({@code OFFSET @@ROWCOUNT ROWS}, {@code LIMIT ? WITH TIES}). Anything else, such as {@code offset + 1 > 3},
     * counts as a clause; quote the identifier to avoid that.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Where whereClause = new Where(Filters.equal("status", "active"));
     * boolean result1 = isClause(whereClause);   // true
     *
     * OrderBy orderByClause = new OrderBy("name");
     * boolean result2 = isClause(orderByClause);   // true
     *
     * Equal equalCond = Filters.equal("age", 25);
     * boolean result3 = isClause(equalCond);   // false
     *
     * boolean result4 = isClause((Condition) null);   // false
     * }</pre>
     *
     * @param cond the condition to check
     * @return {@code true} if the condition is a clause — either by its clause operator, or, for an
     *         {@link SqlExpression}, by the leading keyword(s) of its literal; {@code false} if null or
     *         not a clause
     */
    protected static boolean isClause(final Condition cond) {
        // Check operator() first so SqlExpression subclasses overriding operator() to a clause cannot bypass detection.
        return cond != null
                && (isClause(cond.operator()) || cond instanceof final SqlExpression expr && classifyPredicateLiteral(expr.literal()) == SQL_EXPR_CLAUSE);
    }

    private enum ExpressionPosition {
        PREDICATE, SCALAR, SORT_KEY
    }

    /**
     * Implements {@link #isClause(Condition)} for a non-empty {@link SqlExpression} literal whose first token
     * ({@code SqlParser.nextToken(literal, 0)}) the caller already read. That token must not contain a space
     * {@link #containsNonAsciiSpace(String)} reports; the rest of the text may, unless {@code normalizedNonAsciiSpaces} is set.
     */
    private static boolean isClauseLiteral(final String literal, final String rawFirstToken, final boolean normalizedNonAsciiSpaces,
            final ExpressionPosition position) {
        // SqlParser.nextToken keeps a quoted region glued to the preceding word ("BY\"id\"", "WHERE\"x\"", "JOIN[t]"
        // are single tokens), so only the keyword part of each token is compared.
        final String firstToken = keywordPart(rawFirstToken);
        final boolean oneWordClause = isClause(firstToken);

        if (oneWordClause) {
            // WHERE, HAVING, UNION and JOIN are reserved everywhere, so they always start a clause without
            // needing to scan a second token (also keeps "WHERE ~ flags & 4 = 0" from looking like a binary regex op),
            // except when used as a bare keyword-named sort/grouping column (e.g. "ORDER BY where DESC", "GROUP BY where").
            if (isReservedEverywhere(firstToken)) {
                return !(position == ExpressionPosition.SORT_KEY && isBareSortKey(literal, rawFirstToken, firstToken, normalizedNonAsciiSpaces));
            }

            // A non-reserved one-word keyword directly followed by a subscript ("minus[1] + 2 > 0", "offset[1]::int > 5")
            // is an array column, not a clause: no clause keyword is ever immediately followed by '['.
            if (rawFirstToken.length() > firstToken.length() && rawFirstToken.charAt(firstToken.length()) == '[') {
                return false;
            }

            if (!normalizedNonAsciiSpaces && containsNonAsciiSpace(literal)) {
                final String normalized = normalizeSpacesForTokenChecks(literal);
                return isClauseLiteral(normalized, SqlParser.nextToken(normalized, 0), true, position);
            }

            // nextTokenEndIndex mirrors nextToken's comment-skipping scan; a raw indexOf(firstToken) could bind to
            // an earlier occurrence of the token inside a leading SQL comment and misread the second token.
            final int secondTokenStart = SqlParser.nextTokenEndIndex(literal, 0);
            final String rawSecondToken = SqlParser.nextToken(literal, secondTokenStart);

            final boolean limit = equalsAsciiIgnoreCase("LIMIT", firstToken);
            final boolean pagination = limit || equalsAsciiIgnoreCase("OFFSET", firstToken);

            if (rawFirstToken.length() == firstToken.length()) {
                if ("?".equals(rawSecondToken) || "@@".equals(rawSecondToken) || equalsAsciiIgnoreCase("ISNULL", rawSecondToken)) {
                    // A JSON key makes '?' a binary predicate even in a WHERE expression. In
                    // OFFSET ? ROWS the same token binds a row count and must stay a clause.
                    final int operatorEnd = SqlParser.nextTokenEndIndex(literal, secondTokenStart);
                    final String key = SqlParser.nextToken(literal, operatorEnd);
                    if (equalsAsciiIgnoreCase("ISNULL", rawSecondToken)) {
                        // SQL Server can compute a count with ISNULL(...). SQLite's postfix ISNULL takes no arguments.
                        return pagination && "(".equals(key);
                    }
                    if ("@@".equals(rawSecondToken)) {
                        // @@ROWCOUNT can be a count, but @@to_tsquery(...) is a text search operator and a function,
                        // and @@query AND enabled / @@query = true are PostgreSQL full-text predicates.
                        if (!pagination || operatorEnd == literal.length() || !Character.isUnicodeIdentifierPart(literal.codePointAt(operatorEnd))) {
                            return false;
                        }
                        final int nextStart = SqlParser.nextTokenEndIndex(literal, operatorEnd);
                        final String next = SqlParser.nextToken(literal, nextStart);
                        if ("(".equals(next) || isPredicateOperatorToken(literal, next, nextStart)) {
                            return false;
                        }
                        return position == ExpressionPosition.PREDICATE || hasClauseOperand(literal, firstToken, rawSecondToken, position);
                    }
                    return !canFollowJsonQuestionOperator(key) || pagination && followsPaginationCount(literal, operatorEnd, key, limit);
                }
                // A count can start with a name that also spells a pattern operator. Only examine
                // the first such name, not a NOT MATCH predicate or every link in a chain of operators.
                if (pagination
                        && (equalsAsciiIgnoreCase("MATCH", rawSecondToken) || equalsAsciiIgnoreCase("GLOB", rawSecondToken)
                                || equalsAsciiIgnoreCase("RLIKE", rawSecondToken) || equalsAsciiIgnoreCase("REGEXP", rawSecondToken))
                        && hasClauseOperand(literal, firstToken, rawSecondToken, position)) {
                    return true;
                }
                // A direction or list separator identifies an unreserved column name. Keep
                // OFFSET 5, OFFSET ? ROWS and other actual clauses out of the sort-key slot.
                if ((position != ExpressionPosition.PREDICATE && continuesScalarExpression(literal, firstToken, rawSecondToken, position))
                        || (position == ExpressionPosition.SORT_KEY && isSortKeyFollower(literal, secondTokenStart, rawSecondToken))) {
                    return false;
                }
            }

            // A one-word clause keyword that is non-reserved in some databases (OFFSET in MySQL/SQL Server, MINUS
            // outside Oracle) can be an unquoted column name. Directly followed by a comparison or predicate
            // operator ("offset > 5", "minus IS NULL", "offset REGEXP 'x'") it is an identifier: no clause keyword
            // is ever followed by one (see isPredicateOperatorToken for the ambiguous cases).
            return !isPredicateOperatorToken(literal, rawSecondToken, secondTokenStart);
        }

        // Neither a one-word clause nor the head of a multi-word one ("ORDER" of ORDER BY): no later token can make
        // the literal a clause, so the second token is never read. This is the common case ("status = 1", "name").
        // FETCH is a column name too. Only its two pagination forms start a clause.
        final boolean fetch = equalsAsciiIgnoreCase("FETCH", firstToken);
        if (!fetch && !mayStartMultiWordClauseToken(firstToken)) {
            return false;
        }

        if (!normalizedNonAsciiSpaces && containsNonAsciiSpace(literal)) {
            final String normalized = normalizeSpacesForTokenChecks(literal);
            return isClauseLiteral(normalized, SqlParser.nextToken(normalized, 0), true, position);
        }

        final int secondTokenStart = SqlParser.nextTokenEndIndex(literal, 0);
        final String rawSecondToken = SqlParser.nextToken(literal, secondTokenStart);
        final String secondToken = keywordPart(rawSecondToken);

        if (Strings.isEmpty(secondToken)) {
            return false;
        }

        if (fetch ? equalsAsciiIgnoreCase("FIRST", secondToken) || equalsAsciiIgnoreCase("NEXT", secondToken) : isTwoWordClause(firstToken, secondToken)) {
            return true;
        }

        // LEFT/RIGHT/FULL OUTER JOIN uses an optional third keyword that is not present in
        // the canonical Operator token (LEFT JOIN, RIGHT JOIN, FULL JOIN).
        if (isOuterJoinDirection(firstToken) && equalsAsciiIgnoreCase("OUTER", secondToken)) {
            final int thirdTokenStart = SqlParser.nextTokenEndIndex(literal, secondTokenStart);
            final String thirdToken = keywordPart(SqlParser.nextToken(literal, thirdTokenStart));

            return equalsAsciiIgnoreCase("JOIN", thirdToken);
        }

        // Standard SQL allows NATURAL [INNER | LEFT [OUTER] | RIGHT [OUTER] | FULL [OUTER]] JOIN
        // in addition to the canonical two-word NATURAL JOIN token.
        if (equalsAsciiIgnoreCase("NATURAL", firstToken)) {
            final boolean isOuterDir = isOuterJoinDirection(secondToken);

            if (isOuterDir || equalsAsciiIgnoreCase("INNER", secondToken)) {
                final int thirdTokenStart = SqlParser.nextTokenEndIndex(literal, secondTokenStart);
                final String thirdToken = keywordPart(SqlParser.nextToken(literal, thirdTokenStart));

                if (equalsAsciiIgnoreCase("JOIN", thirdToken)) {
                    return true;
                }

                if (isOuterDir && equalsAsciiIgnoreCase("OUTER", thirdToken)) {
                    final int fourthTokenStart = SqlParser.nextTokenEndIndex(literal, thirdTokenStart);
                    final String fourthToken = keywordPart(SqlParser.nextToken(literal, fourthTokenStart));

                    return equalsAsciiIgnoreCase("JOIN", fourthToken);
                }
            }
        }

        return false;
    }

    // In GROUP BY / ORDER BY, a bare keyword-named column ("where", "on", "having", "union", "join", "using")
    // followed only by EOF, a comma, or a valid sort modifier sequence is accepted across all dialects, whereas
    // multi-token clause prefixes ("WHERE desc = 'foo'", "ON desc = b.desc", "HAVING nulls > 0") stay rejected.
    private static boolean isBareSortKey(final String tokenSource, final String rawFirstToken, final String firstToken,
            final boolean normalizedNonAsciiSpaces) {
        if (rawFirstToken.length() != firstToken.length()) {
            return false;
        }
        final String src = !normalizedNonAsciiSpaces && containsNonAsciiSpace(tokenSource) ? normalizeSpacesForTokenChecks(tokenSource) : tokenSource;
        final int secondTokenStart = SqlParser.nextTokenEndIndex(src, 0);
        return isSortKeyFollower(src, secondTokenStart, SqlParser.nextToken(src, secondTokenStart));
    }

    // Validate the full trailing sort-modifier sequence [COLLATE <name>[.<name>]] [ASC|DESC] [NULLS (FIRST|LAST)]
    // ending at EOF or ','. Checking only the first following token would accept clauses whose predicate column
    // happens to be named desc/nulls/collate (e.g. "WHERE desc = 'foo'", "HAVING nulls > 0", "WHERE nulls").
    private static boolean isSortKeyFollower(final String src, final int secondTokenStart, final String rawSecondToken) {
        if (rawSecondToken.isEmpty() || ",".equals(rawSecondToken)) {
            return true;
        }

        int pos = secondTokenStart;
        String tok = rawSecondToken;

        if (equalsAsciiIgnoreCase("COLLATE", tok)) {
            pos = SqlParser.nextTokenEndIndex(src, pos);
            tok = SqlParser.nextToken(src, pos);
            if (!isCollationNameToken(tok)) {
                return false;
            }
            // Allow schema/catalog-qualified collation names (e.g. pg_catalog."default" or "pg_catalog"."default").
            while (true) {
                final boolean trailingDot = tok.endsWith(".");
                pos = SqlParser.nextTokenEndIndex(src, pos);
                tok = SqlParser.nextToken(src, pos);
                if (trailingDot) {
                    if (!isCollationNameToken(tok)) {
                        return false;
                    }
                } else if (tok.length() > 1 && tok.charAt(0) == '.') {
                    // After a quoted qualifier the tokenizer keeps the dot with the next name (."default").
                    tok = tok.substring(1);
                    if (!isCollationNameToken(tok)) {
                        return false;
                    }
                } else if (".".equals(tok)) {
                    pos = SqlParser.nextTokenEndIndex(src, pos);
                    tok = SqlParser.nextToken(src, pos);
                    if (!isCollationNameToken(tok)) {
                        return false;
                    }
                } else {
                    break;
                }
            }
        }

        if (equalsAsciiIgnoreCase("ASC", tok) || equalsAsciiIgnoreCase("DESC", tok)) {
            pos = SqlParser.nextTokenEndIndex(src, pos);
            tok = SqlParser.nextToken(src, pos);
        }

        if (equalsAsciiIgnoreCase("NULLS", tok)) {
            pos = SqlParser.nextTokenEndIndex(src, pos);
            tok = SqlParser.nextToken(src, pos);
            if (!equalsAsciiIgnoreCase("FIRST", tok) && !equalsAsciiIgnoreCase("LAST", tok)) {
                return false;
            }
            pos = SqlParser.nextTokenEndIndex(src, pos);
            tok = SqlParser.nextToken(src, pos);
        }

        return tok.isEmpty() || ",".equals(tok);
    }

    private static boolean isCollationNameToken(final String token) {
        if (token.isEmpty()) {
            return false;
        }
        final char first = token.charAt(0);
        if (first == '"' || first == '\'' || first == '`' || first == '[') {
            return true;
        }
        final int cp = token.codePointAt(0);
        if (cp != '_' && !Character.isUnicodeIdentifierStart(cp)) {
            return false;
        }
        // Reject SQL boolean/predicate/sort keywords that would turn "WHERE collate ISNULL" or "WHERE collate ASC"
        // into an accepted bare sort key.
        return !equalsAsciiIgnoreCase("ASC", token) && !equalsAsciiIgnoreCase("DESC", token) && !equalsAsciiIgnoreCase("NULLS", token)
                && !equalsAsciiIgnoreCase("AND", token) && !equalsAsciiIgnoreCase("OR", token) && !equalsAsciiIgnoreCase("NOT", token)
                && !equalsAsciiIgnoreCase("IS", token) && !equalsAsciiIgnoreCase("IN", token) && !equalsAsciiIgnoreCase("LIKE", token)
                && !equalsAsciiIgnoreCase("ILIKE", token) && !equalsAsciiIgnoreCase("BETWEEN", token) && !equalsAsciiIgnoreCase("ISNULL", token)
                && !equalsAsciiIgnoreCase("NOTNULL", token) && !equalsAsciiIgnoreCase("REGEXP", token) && !equalsAsciiIgnoreCase("RLIKE", token)
                && !equalsAsciiIgnoreCase("GLOB", token) && !equalsAsciiIgnoreCase("MATCH", token) && !equalsAsciiIgnoreCase("SIMILAR", token)
                && !equalsAsciiIgnoreCase("SOUNDS", token);
    }

    /**
     * Guards {@link ParsedSql#canFollowJsonQuestionOperator(String)} against an unpaired UTF-16 surrogate right
     * after {@code ':'} so {@link #isClause(Condition)} can classify arbitrary {@link SqlExpression} literals
     * without throwing.
     */
    private static boolean canFollowJsonQuestionOperator(final String token) {
        if (token.length() >= 2 && token.charAt(0) == ':' && hasUnpairedSurrogateAt(token, 1)) {
            return false;
        }
        return ParsedSql.canFollowJsonQuestionOperator(token);
    }

    private static boolean hasUnpairedSurrogateAt(final String text, final int index) {
        final char ch = text.charAt(index);
        return Character.isLowSurrogate(ch)
                || Character.isHighSurrogate(ch) && (index + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(index + 1)));
    }

    /** A name such as LOCK can be a JSON key. Only the clause following a row count resolves the ambiguity. */
    private static boolean followsPaginationCount(final String literal, final int start, final String word, final boolean limit) {
        if (!limit && (equalsAsciiIgnoreCase("ROW", word) || equalsAsciiIgnoreCase("ROWS", word))) {
            return true;
        }
        if (equalsAsciiIgnoreCase("WITH", word) || equalsAsciiIgnoreCase("LOCK", word) || equalsAsciiIgnoreCase("FORMAT", word)
                || equalsAsciiIgnoreCase("SETTINGS", word)) {
            final int end = SqlParser.nextTokenEndIndex(literal, start);
            final String next = SqlParser.nextToken(literal, end);
            if (equalsAsciiIgnoreCase("WITH", word)) {
                return equalsAsciiIgnoreCase("TIES", next);
            }
            if (equalsAsciiIgnoreCase("LOCK", word)) {
                if (!equalsAsciiIgnoreCase("IN", next)) {
                    return false;
                }
                final int inEnd = SqlParser.nextTokenEndIndex(literal, end);
                if (!equalsAsciiIgnoreCase("SHARE", SqlParser.nextToken(literal, inEnd))) {
                    return false;
                }
                final int shareEnd = SqlParser.nextTokenEndIndex(literal, inEnd);
                return equalsAsciiIgnoreCase("MODE", SqlParser.nextToken(literal, shareEnd));
            }
            // Reject word predicate operators (ISNULL, NOTNULL, ILIKE, REGEXP, MATCH, SIMILAR TO, ...)
            // that ParsedSql.canFollowJsonQuestionOperator allows as identifier-like keys.
            return !next.isEmpty() && Character.isUnicodeIdentifierStart(next.codePointAt(0)) && canFollowJsonQuestionOperator(next)
                    && !isPredicateOperatorToken(literal, next, end);
        }
        return false;
    }

    /** Whether {@code word} (at {@code start} in {@code literal}) starts a clause that follows a LIMIT/OFFSET count. */
    private static boolean continuesPaginationClause(final String literal, final int start, final String word, final boolean limit) {
        if (equalsAsciiIgnoreCase("FOR", word) || (limit ? equalsAsciiIgnoreCase("OFFSET", word)
                : equalsAsciiIgnoreCase("LIMIT", word) || equalsAsciiIgnoreCase("ROW", word) || equalsAsciiIgnoreCase("ROWS", word)
                        || equalsAsciiIgnoreCase("FETCH", word))) {
            return true;
        }
        return followsPaginationCount(literal, start, word, limit);
    }

    /** Distinguishes a scalar expression starting with an unreserved identifier such as {@code offset} from a clause. */
    private static boolean continuesScalarExpression(final String literal, final String keyword, final String token, final ExpressionPosition position) {
        if ("(".equals(token) || "+".equals(token) || "-".equals(token)) {
            return !hasClauseOperand(literal, keyword, token, position);
        }

        // A cast uses ::, whereas a lone colon can begin a bind parameter in "LIMIT :count".
        if (token.isEmpty() || ".+-*/%^&|~[".indexOf(token.charAt(0)) >= 0) {
            return true;
        }

        return switch (token) {
            case "::", "<<", ">>", "#>", "#>>", "#-" -> true;
            default -> equalsAsciiIgnoreCase("COLLATE", token) || equalsAsciiIgnoreCase("AT", token) || equalsAsciiIgnoreCase("DIV", token)
                    || equalsAsciiIgnoreCase("MOD", token);
        };
    }

    /** A sign, function call, or ambiguous identifier may begin a row count or be part of a scalar expression. */
    private static boolean hasClauseOperand(final String literal, final String keyword, final String token, final ExpressionPosition position) {
        final boolean limit = equalsAsciiIgnoreCase("LIMIT", keyword);
        final boolean offset = equalsAsciiIgnoreCase("OFFSET", keyword);
        final SqlParser.TokenCursor cursor = SqlParser.cursor(literal);
        cursor.next(); // clause-like identifier
        cursor.next(); // opening parenthesis, sign, @@ prefix, or possible count identifier

        if (!limit && !offset) {
            // EXCEPT, INTERSECT and MINUS take a query, possibly inside several pairs of parentheses.
            return "(".equals(token) && startsSetQuery(cursor);
        }

        // A pagination suffix may follow the name directly (OFFSET match ROWS) or only after
        // an expression (LIMIT match(1) + 2 OFFSET 10). Ignore suffixes inside argument lists.
        int depth = "(".equals(token) ? 1 : 0;
        boolean bareName = depth == 0 && !"+".equals(token) && !"-".equals(token) && !"@@".equals(token);
        boolean afterValue = bareName;
        while (cursor.next()) {
            final String word = cursor.token();
            if ("(".equals(word)) {
                depth++;
            } else if (")".equals(word)) {
                // Clamp depth at 0 so an unmatched ')' cannot drop depth negative and hide trailing pagination clauses.
                if (depth > 0) {
                    depth--;
                }
                afterValue = depth == 0;
            } else if (depth == 0) {
                // LIMIT match, 10 is always a count pair. Once a sort expression has
                // continued past the name, a comma starts another independent sort item.
                if (",".equals(word)) {
                    return limit && afterValue && (bareName || position != ExpressionPosition.SORT_KEY);
                }
                if (afterValue && continuesPaginationClause(literal, cursor.startIndex(), word, limit)) {
                    return true;
                }
                // An operator can introduce a column named "rows" or "offset". Look at the end
                // so that a variable such as @count can still supply the row count; ':' covers "::" casts and ":=".
                afterValue = ".+-*/%^&|~!=<>#@:".indexOf(word.charAt(word.length() - 1)) < 0 && !expectsOperandAfter(word);
            }
            bareName = false;
        }
        return false;
    }

    // Word operators, CASE branches and SIMILAR TO can introduce a column named rows or offset.
    // END still completes a value, so the ROWS in "OFFSET + CASE ... END ROWS" is a suffix.
    private static boolean expectsOperandAfter(final String word) {
        return switch (word.length()) {
            case 2 -> equalsAsciiIgnoreCase("OR", word) || equalsAsciiIgnoreCase("IS", word) || equalsAsciiIgnoreCase("IN", word)
                    || equalsAsciiIgnoreCase("TO", word);
            case 3 -> equalsAsciiIgnoreCase("AND", word) || equalsAsciiIgnoreCase("XOR", word) || equalsAsciiIgnoreCase("DIV", word)
                    || equalsAsciiIgnoreCase("MOD", word) || equalsAsciiIgnoreCase("NOT", word);
            case 4 -> equalsAsciiIgnoreCase("LIKE", word) || equalsAsciiIgnoreCase("GLOB", word) || equalsAsciiIgnoreCase("FROM", word)
                    || equalsAsciiIgnoreCase("CASE", word) || equalsAsciiIgnoreCase("WHEN", word) || equalsAsciiIgnoreCase("THEN", word)
                    || equalsAsciiIgnoreCase("ELSE", word);
            case 5 -> equalsAsciiIgnoreCase("ILIKE", word) || equalsAsciiIgnoreCase("RLIKE", word) || equalsAsciiIgnoreCase("MATCH", word);
            case 6 -> equalsAsciiIgnoreCase("REGEXP", word);
            case 7 -> equalsAsciiIgnoreCase("BETWEEN", word) || equalsAsciiIgnoreCase("COLLATE", word);
            default -> false;
        };
    }

    private static boolean startsSetQuery(final SqlParser.TokenCursor cursor) {
        int depth = 1;
        boolean query = false;
        while (cursor.next()) {
            final String word = cursor.token();
            if ("(".equals(word)) {
                depth++;
            } else if (!query) {
                final String head = keywordPart(word);
                query = equalsAsciiIgnoreCase("SELECT", head) || equalsAsciiIgnoreCase("WITH", head) || equalsAsciiIgnoreCase("VALUES", head)
                        || equalsAsciiIgnoreCase("TABLE", head);
                if (!query || depth == 1) {
                    return query;
                }
            } else if (")".equals(word) && --depth == 0) {
                return true;
            } else if (depth == 1 && ",".equals(word)) {
                // The first argument may continue after the subquery, as in
                // MINUS((SELECT 1) + f(a, b), c). Only a comma at call depth separates arguments.
                return false;
            }
        }
        return query;
    }

    /** Returns {@code true} for the three outer-join directions ({@code LEFT}, {@code RIGHT}, {@code FULL}). */
    private static boolean isOuterJoinDirection(final String keyword) {
        return equalsAsciiIgnoreCase("LEFT", keyword) || equalsAsciiIgnoreCase("RIGHT", keyword) || equalsAsciiIgnoreCase("FULL", keyword);
    }

    /**
     * Reports whether {@code token} (the token after a leading clause-like keyword, scanned from
     * {@code tokenStart} in {@code literal}) is a comparison or predicate operator: a symbolic comparison
     * ({@code =}, {@code ==}, {@code !=}, {@code <>}, {@code <}, {@code <=}, {@code >}, {@code >=}, {@code <=>},
     * {@code ^=}, {@code !<}, {@code !>}, {@code ~}, {@code !~}, {@code ~*}, {@code !~*}), {@code IS}, {@code IN},
     * a Boolean, containment or JSON operator, {@code ISNULL}, {@code NOTNULL}, {@code LIKE}, {@code ILIKE},
     * {@code BETWEEN}, {@code REGEXP}, {@code RLIKE}, {@code GLOB}, {@code MATCH}, {@code SIMILAR TO},
     * or the {@code NOT} form of one of the word predicates ({@code NOT IN}, {@code NOT REGEXP}, …). A word operator
     * glued to a quoted operand ({@code LIKE'x%'}, which the tokenizer returns as one token) is recognized as well.
     */
    private static boolean isPredicateOperatorToken(final String literal, String token, int tokenStart) {
        boolean afterNot = false;
        boolean negate = false;

        while (!token.isEmpty()) {
            // A quoted operand can be glued to its operator ("LIKE'x%'"). Check only the keyword and
            // avoid folding non-ASCII identifiers such as "l\u0131ke" into SQL operators.
            final String word = keywordPart(token);
            if (word.length() > 7) { // BETWEEN and SIMILAR are the longest operators.
                return negate;
            }
            for (int i = 0; i < word.length(); i++) {
                if (word.charAt(i) > 0x7F) {
                    return negate;
                }
            }

            final boolean gluedOperand = word.length() < token.length();
            switch (word.toUpperCase(Locale.ROOT)) {
                case "=", "==", "!=", "<>", "<", "<=", ">", ">=", "<=>", "^=", "!<", "!>", "!~", "~*", "!~*", "IS", "ISNULL", "NOTNULL", "AND", "OR", "XOR", "&&", "@>", "<@", "@?", "?|", "?&":
                    return !afterNot != negate;

                case "~": {
                    // "~" can also be unary bitwise NOT. Only a following space or quoted string identifies a binary match.
                    final int end = SqlParser.nextTokenEndIndex(literal, tokenStart);
                    final boolean match = !afterNot && end < literal.length() && (Character.isWhitespace(literal.charAt(end)) || literal.charAt(end) == '\'');
                    return match != negate;
                }

                case "IN", "LIKE", "ILIKE", "BETWEEN":
                    return !negate;

                case "REGEXP", "RLIKE", "GLOB", "MATCH": {
                    // These can also be column names. Each needs a nonempty operand that is not itself an
                    // operator. Accumulate the negations instead of recursing once per ambiguous token.
                    if (gluedOperand) {
                        return !negate;
                    }
                    tokenStart = SqlParser.nextTokenEndIndex(literal, tokenStart);
                    token = SqlParser.nextToken(literal, tokenStart);
                    if (token.isEmpty()) {
                        return negate;
                    }
                    negate = !negate;
                    afterNot = false;
                    break;
                }

                case "SIMILAR": {
                    final boolean match = !gluedOperand
                            && equalsAsciiIgnoreCase("TO", keywordPart(SqlParser.nextToken(literal, SqlParser.nextTokenEndIndex(literal, tokenStart))));
                    return match != negate;
                }

                case "NOT":
                    if (afterNot || gluedOperand) {
                        return negate;
                    }
                    tokenStart = SqlParser.nextTokenEndIndex(literal, tokenStart);
                    token = SqlParser.nextToken(literal, tokenStart);
                    afterNot = true;
                    break;

                default:
                    return negate;
            }
        }

        return negate;
    }

    /**
     * Returns {@code true} for a one-word clause keyword that is reserved in standard SQL and in every supported
     * database ({@code WHERE}, {@code HAVING}, {@code UNION}, {@code JOIN}), so it can never be an unquoted identifier.
     */
    private static boolean isReservedEverywhere(final String keyword) {
        return equalsAsciiIgnoreCase("WHERE", keyword) || equalsAsciiIgnoreCase("HAVING", keyword) || equalsAsciiIgnoreCase("UNION", keyword)
                || equalsAsciiIgnoreCase("JOIN", keyword);
    }

    /** Returns the word part of {@code token} before a glued quoted region ({@code BY"id"} → {@code BY}), or {@code token} itself. */
    static String keywordPart(final String token) {
        final int quoteIndex = indexOfQuoteChar(token);
        return quoteIndex > 0 ? token.substring(0, quoteIndex) : token;
    }

    /** Returns the index of the first quote character ({@code '}, {@code "}, {@code `}, or {@code [}) in {@code token}, or {@code -1}. */
    private static int indexOfQuoteChar(final String token) {
        for (int i = 0, len = token.length(); i < len; i++) {
            final char ch = token.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`' || ch == '[') {
                return i;
            }
        }

        return -1;
    }

    /**
     * Checks whether the given condition is an {@code ON} or {@code USING} join connector.
     * The condition's {@link Condition#operator() operator} is checked first (including for {@link SqlExpression}
     * subclasses that override {@code operator()}); if it does not match and {@code cond} is an {@link SqlExpression},
     * the first word of its (non-empty) literal is inspected.
     *
     * @param cond the condition to check (may be {@code null})
     * @return {@code true} if {@code cond} is an {@code ON}/{@code USING} connector, {@code false}
     *         otherwise (including for a {@code null} {@code cond})
     */
    protected static boolean isOnOrUsing(final Condition cond) {
        // Check operator() first so SqlExpression subclasses overriding operator() to ON/USING cannot bypass detection.
        return cond != null && (isOnOrUsing(cond.operator())
                || cond instanceof final SqlExpression expr && classifyPredicateLiteral(expr.literal()) == SQL_EXPR_ON_OR_USING);
    }

    /**
     * Checks whether the given condition is one of the explicit quantified-subquery operand types
     * ({@link Any}, {@link All}, or {@link Some}) with its matching operator.
     *
     * @param cond the condition to check (may be {@code null})
     * @return {@code true} if {@code cond} is an {@link All}, {@link Any}, or {@link Some} instance whose operator is the
     *         matching {@code ALL}/{@code ANY}/{@code SOME}; {@code false} otherwise (including for a {@code null} {@code cond}
     *         or a custom condition that merely carries one of those operators)
     */
    protected static boolean isQuantifiedSubQueryOperand(final Condition cond) {
        return (cond instanceof All || cond instanceof Any || cond instanceof Some) && matchesQuantifier(cond, cond.operator());
    }

    private static boolean matchesQuantifier(final Condition operand, final Operator op) {
        return operand instanceof All && op == Operator.ALL || operand instanceof Any && op == Operator.ANY || operand instanceof Some && op == Operator.SOME;
    }

    /**
     * Checks whether the given operator is a quantified-subquery operator
     * ({@code ANY}, {@code ALL}, or {@code SOME}).
     *
     * @param operator the operator to check (may be {@code null})
     * @return {@code true} if {@code operator} is {@code ALL}, {@code ANY}, or {@code SOME}; {@code false} otherwise
     */
    protected static boolean isQuantifiedSubQueryOperator(final Operator operator) {
        return operator == Operator.ALL || operator == Operator.ANY || operator == Operator.SOME;
    }

    /**
     * Checks whether the given operator is an {@code ON} or {@code USING} join connector.
     *
     * @param operator the operator to check (may be {@code null})
     * @return {@code true} if {@code operator} is {@code ON} or {@code USING}; {@code false} otherwise
     */
    protected static boolean isOnOrUsing(final Operator operator) {
        return operator == Operator.ON || operator == Operator.USING;
    }

    /**
     * Checks whether the given word matches the {@code ON} or {@code USING} keyword, ignoring case.
     *
     * @param word the word to check (may be {@code null})
     * @return {@code true} if {@code word} equals {@code "ON"} or {@code "USING"} (case-insensitive);
     *         {@code false} otherwise (including for a {@code null} {@code word})
     */
    protected static boolean isOnOrUsing(final String word) {
        return equalsAsciiIgnoreCase("ON", word) || equalsAsciiIgnoreCase("USING", word);
    }

    /**
     * Checks whether the given operator is a SQL set operation ({@code UNION}, {@code UNION ALL},
     * {@code INTERSECT}, {@code EXCEPT}, or {@code MINUS}).
     */
    static boolean isSetOperation(final Operator operator) {
        return operator == Operator.UNION || operator == Operator.UNION_ALL || operator == Operator.INTERSECT || operator == Operator.EXCEPT
                || operator == Operator.MINUS;
    }

    /**
     * Returns {@code true} for characters that {@code QueryUtil.isControlOrSpaceChar(char)} treats as
     * blank/space but {@code SqlParser}'s tokenizer does not split on (ASCII controls/DEL other than
     * {@code \t}, {@code \n}, {@code \r}, {@code \f}, such as vertical tab {@code \u000B}, plus
     * non-ASCII Unicode whitespace and space separators).
     */
    private static boolean isNonTokenizerSpace(final char ch) {
        if (ch >= ' ' && ch < 0x7F) {
            return false;
        }

        return ch <= 0x7F ? ch != '\t' && ch != '\n' && ch != '\r' && ch != '\f' : Character.isWhitespace(ch) || Character.isSpaceChar(ch);
    }

    /** Returns {@code true} when {@code text} contains any non-tokenizer control/whitespace or Unicode space separator. */
    static boolean containsNonAsciiSpace(final String text) {
        for (int i = 0, len = text.length(); i < len; i++) {
            if (isNonTokenizerSpace(text.charAt(i))) {
                return true;
            }
        }

        return false;
    }

    /**
     * Makes a temporary copy for keyword recognition only. Normalizing spaces even inside quoted
     * regions leaves them inside the same token and avoids a second, incomplete SQL lexer (a quote
     * inside a comment used to hide the following whitespace). Rendering always uses the original.
     */
    static String normalizeSpacesForTokenChecks(final String text) {
        StringBuilder normalized = null;
        for (int i = 0, len = text.length(); i < len; i++) {
            if (isNonTokenizerSpace(text.charAt(i))) {
                if (normalized == null) {
                    normalized = new StringBuilder(text);
                }
                normalized.setCharAt(i, SK._SPACE);
            }
        }
        return normalized == null ? text : normalized.toString();
    }

    /**
     * Tests whether a condition tree contains a component that cannot stand as a SQL predicate.
     * In addition to checking the root, this method descends into junctions and unary wrappers so
     * custom {@link Cell} and {@link ComposableCell} subclasses cannot hide a clause, join connector,
     * quantified-subquery operand, standalone {@link SubQuery}, {@link SqlExpression} that is blank, comment-only,
     * contains an unterminated block comment, an ambiguous MyBatis {@code #{...}} marker (or escaped <code>\#{</code>),
     * or a MySQL executable comment hiding a delimiter, {@link Criteria},
     * or null operator. {@link Exists} and {@link NotExists} are complete predicates, so their
     * necessarily wrapped subqueries are not treated as standalone operands. Empty junctions are
     * complete predicates through their Boolean identities ({@code 1 = 1} / {@code 1 = 0}) and are accepted.
     *
     * @param cond the condition tree to inspect; {@code null} counts as an invalid component
     * @return {@code true} if {@code cond} or a nested component is not a valid predicate component
     * @throws IllegalArgumentException if a cycle is encountered while checking the condition tree
     */
    protected static boolean containsNonPredicateComponent(final Condition cond) {
        return checkPredicate(cond, PredicateCheck.VALIDATE, null) == null;
    }

    // Only exact built-in leaves have a fixed predicate role. A subclass may override operator(),
    // literal() or a child accessor, so every enclosing wrapper must keep checking it on composition.
    private static final Set<Class<?>> STABLE_PREDICATES = Set.of(Binary.class, Equal.class, NotEqual.class, LessThan.class, LessThanOrEqual.class,
            GreaterThan.class, GreaterThanOrEqual.class, Like.class, NotLike.class, Is.class, IsNot.class, IsNull.class, IsNotNull.class, IsInfinite.class,
            IsNotInfinite.class, IsNaN.class, IsNotNaN.class, Between.class, NotBetween.class, In.class, NotIn.class, InSubQuery.class, NotInSubQuery.class,
            Exists.class, NotExists.class, SqlExpression.class);

    static boolean hasStablePredicateShape(final Condition validated) {
        if (validated instanceof final Junction junction) {
            return junction.hasValidatedOperands();
        }
        if (validated instanceof final Not not) {
            return not.hasValidatedOperand();
        }
        return STABLE_PREDICATES.contains(validated.getClass());
    }

    private enum PredicateCheck {
        VALIDATE, CAPTURE
    }

    /**
     * Validates a predicate and captures overridable literals and wrapper operands for one render, leaving the caller's predicate reusable.
     *
     * @param condition the predicate to capture
     * @param clauseName the clause name for diagnostics
     * @param prepare prepares operators and comments for validation, or {@code null} for the default rules
     * @return the checked predicate, with any dynamic expressions replaced by their validated values
     * @throws IllegalArgumentException if the condition is not a predicate
     */
    @Internal
    public static Condition snapshotPredicate(final Condition condition, final String clauseName, final UnaryOperator<String> prepare) {
        return snapshotPredicate(condition, null, clauseName, prepare);
    }

    static Condition snapshotPredicate(final Condition condition, final Operator capturedRootOperator, final String clauseName,
            final UnaryOperator<String> prepare) {
        final Condition checked = checkPredicate(N.checkArgNotNull(condition, cs.condition), PredicateCheck.CAPTURE, prepare, capturedRootOperator);
        if (checked == null) {
            throw invalidPredicate(condition, clauseName);
        }
        return checked;
    }

    /**
     * Captures the operand of a GROUP BY or ORDER BY clause for one render. A direct
     * sort key can include a direction or list, while nested predicates retain their own rules.
     *
     * @param clause the sort clause being rendered
     * @param operator the captured sort operator
     * @param prepare dialect-specific preparation for validation, or {@code null} for the default rules
     * @return the validated sort operand
     * @throws IllegalArgumentException if the operand is missing or invalid
     */
    @Internal
    public static Condition snapshotSortOperand(final Clause clause, final Operator operator, final UnaryOperator<String> prepare) {
        final Condition current = N.checkArgNotNull(clause.condition(), cs.condition);
        if (!(current instanceof final SqlExpression expr)) {
            return snapshotPredicate(current, operator.toString(), prepare);
        }
        if (prepare == null && expr.getClass() == SqlExpression.class) {
            return clause.validateCurrentOperand(operator, expr);
        }
        final SqlExpression checked = predicateOperator(expr) == null ? null : checkedExpression(expr, true, prepare, ExpressionPosition.SORT_KEY);
        if (checked == null) {
            throw invalidPredicate(expr, operator.toString());
        }
        return checked;
    }

    static IllegalArgumentException invalidPredicate(final Condition cond, final String clauseName) {
        final String reason = cond instanceof final SqlExpression expr && classifyPredicateLiteral(expr.literal()) == SQL_EXPR_UNTERMINATED_BLOCK_COMMENT
                ? "it contains " + unterminatedBlockCommentDefect(expr.literal())
                : "use a predicate without clause, quantified, ON, or USING operators (a blank expression is not a predicate)";
        return new IllegalArgumentException(clauseName + " condition type " + describeForMessage(cond) + " is not allowed: " + reason);
    }

    private static Condition checkPredicate(final Condition root, final PredicateCheck check, final UnaryOperator<String> prepare) {
        return checkPredicate(root, check, prepare, null);
    }

    // Validate in postorder. A shared subtree needs only one check per traversal, even when
    // checking dialect-specific syntax. A later traversal must still see custom accessor changes.
    // Return null for a rejected component, otherwise the original tree or its rendering snapshot.
    private static Condition checkPredicate(final Condition root, final PredicateCheck check, final UnaryOperator<String> prepare,
            final Operator capturedRootOperator) {
        final boolean capture = check == PredicateCheck.CAPTURE;
        Condition current = root;
        PredicateFrame pending = null;

        // The root doubles as an in-progress marker. Finished entries hold the original
        // node or its rendering snapshot, so both branches of an XOR can reuse the result.
        IdentityHashMap<Condition, Condition> visited = null;

        while (true) {
            Condition checked = visited == null ? null : visited.get(current);
            if (pending != null && (current == root || checked == root)) {
                throw new IllegalArgumentException("Cyclic condition tree");
            }
            if (checked == null) {
                checked = current;
                final Operator operator = pending == null && capturedRootOperator != null && current == root
                        ? validatePredicateOperator(current, capturedRootOperator)
                        : predicateOperator(current);
                if (operator == null) {
                    return null;
                }
                if (current instanceof final SqlExpression expr) {
                    checked = checkedExpression(expr, capture, prepare, ExpressionPosition.PREDICATE);
                    if (checked == null) {
                        return null;
                    }
                } else if (current instanceof Exists || current instanceof NotExists) {
                    // Validate Exists/NotExists explicitly because needsOperandCheck skips unwrapping their SubQuery;
                    // reject cycles, mismatched/null operators, uninitialized/non-SubQuery operands, and snapshot custom subclasses.
                    final Operator expectedOp = current instanceof Exists ? Operator.EXISTS : Operator.NOT_EXISTS;
                    if (operator != expectedOp) {
                        return null;
                    }
                    final Condition sub = ((ComposableCell) current).condition();
                    if (sub == current || sub == root || (visited != null && visited.get(sub) == root)) {
                        throw new IllegalArgumentException("Cyclic condition tree");
                    }
                    if (!(sub instanceof final SubQuery subQuery) || subQuery.operator() == null) {
                        return null;
                    }
                    if (capture && current.getClass() != Exists.class && current.getClass() != NotExists.class) {
                        checked = current instanceof Exists ? new Exists(subQuery) : new NotExists(subQuery);
                    }
                }

                // A previously validated tree still needs the target dialect's lexical checks.
                final Iterator<Condition> children = current instanceof final Junction junction
                        ? prepare != null && junction.hasValidatedOperands() ? junction.conditions.iterator() : junction.operandsToCheck()
                        : null;
                final boolean unwrap = current instanceof Cell || current instanceof ComposableCell cell && needsOperandCheck(cell, prepare != null);
                if (unwrap || children != null && children.hasNext()) {
                    // The root is compared directly. Shallow predicates need no identity map.
                    if (pending != null) {
                        if (visited == null) {
                            visited = new IdentityHashMap<>(4);
                        }
                        visited.put(current, root);
                    }
                    pending = new PredicateFrame(current, children, pending, capture ? operator : null);
                    if (children != null) {
                        current = children.next();
                    } else {
                        current = current instanceof final Cell cell ? cell.condition() : ((ComposableCell) current).condition();
                    }
                    continue;
                }

                if (current instanceof final Junction junction) {
                    if (prepare == null && check == PredicateCheck.VALIDATE) {
                        junction.markOperandsValidated();
                    } else if (capture && !Junction.isStandardJunction(junction)) {
                        // Even an empty junction's Boolean identity depends on its captured operator.
                        checked = new Junction(operator, List.of(), true);
                    }
                }
            }
            while (pending != null) {
                if (pending.captured != null) {
                    pending.captured.add(checked);
                }
                if (checked != current) {
                    if (visited == null) {
                        visited = new IdentityHashMap<>(4);
                    }
                    visited.put(current, checked);
                    pending.changed = true;
                }
                if (pending.siblings != null && pending.siblings.hasNext()) {
                    break;
                }
                current = pending.parent;
                checked = pending.changed ? pending.rebuild(checked) : current;
                if (pending.previous != null && !pending.changed) {
                    visited.put(current, current);
                }
                // Only cache dialect-neutral validation: a dialect preparer (prepare != null) may accept syntax such as
                // PostgreSQL ARRAY[#{ids[0]}, 'x'] that must not poison later dialect-neutral validation checks.
                if (prepare == null && (check == PredicateCheck.VALIDATE || pending.changed)) {
                    if (checked instanceof final Junction junction) {
                        junction.markOperandsValidated();
                    } else if (checked instanceof final Not not) {
                        not.markOperandValidated();
                    }
                }
                pending = pending.previous;
            }
            if (pending == null) {
                return checked;
            }
            current = pending.siblings.next();
        }
    }

    // Only a junction with potentially dynamic children needs a list. Unary wrappers can
    // use the completed child directly, and unchanged branches retain their original identity.
    private static final class PredicateFrame {
        final Condition parent;
        final Iterator<Condition> siblings;
        final PredicateFrame previous;
        final Operator operator;
        final List<Condition> captured;
        boolean changed;

        PredicateFrame(final Condition parent, final Iterator<Condition> siblings, final PredicateFrame previous, final Operator operator) {
            this.parent = parent;
            this.siblings = siblings;
            this.previous = previous;
            this.operator = operator;
            captured = operator != null && siblings != null && !hasStablePredicateShape(parent) ? new ArrayList<>() : null;
            // Capture a custom operator even when the wrapper inherits an immutable operand
            // list. A second operator() call could change AND to OR or even a clause keyword.
            changed = operator != null && (parent instanceof Junction ? !Junction.isStandardJunction(parent) : parent.getClass() != Not.class);
        }

        Condition rebuild(final Condition child) {
            if (parent instanceof Junction) {
                if (parent instanceof And && operator == Operator.AND) {
                    return new And(captured, true);
                }
                if (parent instanceof Or && operator == Operator.OR) {
                    return new Or(captured, true);
                }
                return new Junction(operator, captured, true);
            }
            if (parent instanceof Not && operator == Operator.NOT) {
                return new Not(child, true);
            }
            // Keep the wrapper family: ComposableCell renders "op (child)" while Cell renders "op child",
            // so rebuilding a custom ComposableCell as a Cell would drop the grouping and change precedence.
            if (parent instanceof ComposableCell) {
                return new ComposableCell(operator, child) {
                };
            }
            return new Cell(operator, child) {
            };
        }
    }

    private static boolean needsOperandCheck(final ComposableCell cell, final boolean dialectCheck) {
        // EXISTS owns a required subquery. Treating it as a standalone predicate would reject it.
        return !(cell instanceof Exists || cell instanceof NotExists || !dialectCheck && cell instanceof final Not not && not.hasValidatedOperand());
    }

    // nextToken deliberately reads block comments flat. Before classifying a condition,
    // hide complete nested comments so their contents cannot invent or conceal a clause.
    static String withoutNestedComments(final String literal) {
        final int first = literal.indexOf("/*");
        if (first < 0 || literal.indexOf("/*", first + 2) < 0) {
            return literal;
        }

        final List<String> tokens = QueryUtil.tokenizeExpression(literal);
        boolean nested = false;
        for (int i = 0; i < tokens.size(); i++) {
            final String token = tokens.get(i);
            if (token.startsWith("/*") && token.indexOf("/*", 2) >= 0) {
                tokens.set(i, SK.SPACE);
                nested = true;
            }
        }
        return nested ? String.join("", tokens) : literal;
    }

    static final int SQL_EXPR_VALID = 0;
    static final int SQL_EXPR_ON_OR_USING = 1;
    static final int SQL_EXPR_EMPTY = 2;
    static final int SQL_EXPR_CLAUSE = 3;
    static final int SQL_EXPR_UNTERMINATED_BLOCK_COMMENT = 4;

    /**
     * Classifies a {@link SqlExpression} for clause, {@code ON}/{@code USING},
     * empty-predicate, and unterminated block-comment checks. Also honors non-{@code EMPTY} overridden
     * operators on {@code SqlExpression} subclasses.
     *
     * @param expr the expression to classify
     * @param enclosingClause the clause that holds the expression, or {@code null} for a plain predicate. A bare
     *        keyword-named column ({@code offset DESC}) is valid only as a GROUP BY or ORDER BY operand
     * @return the expression classification used by {@link Clause}
     * @throws IllegalArgumentException if a sort or grouping list contains an empty item
     */
    static int classifySqlExpression(final SqlExpression expr, final Operator enclosingClause) {
        final Operator op = expr.operator();

        if (isOnOrUsing(op)) {
            return SQL_EXPR_ON_OR_USING;
        }

        if (op == null || isClause(op) || isQuantifiedSubQueryOperator(op)) {
            return SQL_EXPR_CLAUSE;
        }

        final boolean sortKey = enclosingClause == Operator.GROUP_BY || enclosingClause == Operator.ORDER_BY;
        return classifySqlLiteral(expr.literal(), sortKey ? ExpressionPosition.SORT_KEY : ExpressionPosition.PREDICATE);
    }

    // Subqueries decide whether to insert WHERE using the same literal they checked for blank text.
    static int classifyPredicateLiteral(final String literal) {
        return classifySqlLiteral(literal, ExpressionPosition.PREDICATE);
    }

    /**
     * Prepares a literal for the clause checks after validating its markers and block comments under the target
     * dialect. A plain {@link UnaryOperator} still requires dialect-neutral validation.
     */
    @Internal
    @FunctionalInterface
    public interface DialectExpressionPreparer extends UnaryOperator<String> {
    }

    private static int classifySqlLiteral(final String literal, final ExpressionPosition position) {
        return classifySqlLiteral(literal, position, null);
    }

    private static int classifySqlLiteral(final String original, final ExpressionPosition position, final UnaryOperator<String> prepare) {
        final String literal = prepare == null ? original : prepare.apply(original);
        if (Strings.isEmpty(literal)) {
            return SQL_EXPR_EMPTY;
        }

        final String checked = withoutNestedComments(literal);
        final String rawFirstToken = SqlParser.nextToken(checked, 0);
        final String tokenSource;
        final String firstToken;
        final boolean normalized;

        if (containsNonAsciiSpace(rawFirstToken)) {
            tokenSource = normalizeSpacesForTokenChecks(checked);
            firstToken = SqlParser.nextToken(tokenSource, 0);
            normalized = true;
        } else {
            tokenSource = checked;
            firstToken = rawFirstToken;
            normalized = false;
        }

        final String firstKeyword = keywordPart(firstToken);
        if (isOnOrUsing(firstKeyword) && !(position == ExpressionPosition.SORT_KEY && isBareSortKey(tokenSource, firstToken, firstKeyword, normalized))) {
            return SQL_EXPR_ON_OR_USING;
        }

        if (isEmptyLiteral(literal, rawFirstToken)) {
            // An unclosed block comment ("/* x"), ambiguous MyBatis marker, or executable comment hiding a delimiter
            // yields no SQL tokens; classify it specifically instead of reporting blank/comment-only.
            if (!(prepare instanceof DialectExpressionPreparer)
                    && (QueryUtil.hasUnterminatedBlockComment(literal) || QueryUtil.hasExecutableCommentHidingDelimiter(literal))) {
                return SQL_EXPR_UNTERMINATED_BLOCK_COMMENT;
            }
            return SQL_EXPR_EMPTY;
        }

        if (isClauseLiteral(tokenSource, firstToken, normalized, position)) {
            return SQL_EXPR_CLAUSE;
        }

        // Running the portable scan again would treat PostgreSQL arrays as bracket identifiers and
        // a SQLite column E followed by an ordinary string as a PostgreSQL escape string.
        // Rendering keeps a MySQL executable comment as written (MySQL runs its body), so without a known dialect a body
        // that opens a quote or comment fails closed like an open block comment (see unterminatedBlockCommentDefect).
        if (!(prepare instanceof DialectExpressionPreparer)
                && (QueryUtil.hasUnterminatedBlockComment(literal) || QueryUtil.hasExecutableCommentHidingDelimiter(literal))) {
            return SQL_EXPR_UNTERMINATED_BLOCK_COMMENT;
        }

        // A raw SqlExpression can carry the same comma-separated list as the String constructors.
        // Check the captured text once. Dialect-aware builders check their actual rendered list separately.
        if (position == ExpressionPosition.SORT_KEY && !(prepare instanceof DialectExpressionPreparer) && QueryUtil.hasEmptySortListItem(literal)) {
            throw new IllegalArgumentException("Missing column in sort or grouping expression: " + literal);
        }

        return SQL_EXPR_VALID;
    }

    /** Returns a non-empty class name for error messages, falling back to binary name for anonymous subclasses. */
    static String typeName(final Condition cond) {
        final String simpleName = cond.getClass().getSimpleName();
        return simpleName.isEmpty() ? cond.getClass().getName() : simpleName;
    }

    private static Operator predicateOperator(final Condition cond) {
        if (cond == null) {
            return null;
        }
        return validatePredicateOperator(cond, cond.operator());
    }

    private static Operator validatePredicateOperator(final Condition cond, final Operator op) {
        // A subclass can report a predicate operator even though it still represents a clause,
        // connector or standalone subquery operand. Validate the role as well as the operator.
        if (cond == null || cond instanceof Criteria || cond instanceof SubQuery || cond instanceof Join || cond instanceof Clause || cond instanceof On
                || cond instanceof Using || cond instanceof AbstractQuantifiedSubQuery) {
            return null;
        }

        if (op == null || isClause(op) || isOnOrUsing(op) || isQuantifiedSubQueryOperator(op)) {
            return null;
        }
        // A Junction subclass overriding operator() to a non-AND/OR operator cannot render or rebuild validly.
        if (cond instanceof Junction && op != Operator.AND && op != Operator.OR) {
            return null;
        }
        return op;
    }

    private static SqlExpression checkedExpression(final SqlExpression expr, final boolean capture, final UnaryOperator<String> prepare,
            final ExpressionPosition position) {
        final String literal = expr.literal();
        final int classification = literal == null ? SQL_EXPR_EMPTY : classifySqlLiteral(literal, position, prepare);
        if (classification != SQL_EXPR_VALID) {
            // Boolean predicate checks must still return false. Rendering can report the actual marker or comment defect
            // using the captured text, without reading a custom expression a second time; the generic "condition type is
            // not allowed" message would call "a = 1 /* x" blank or a clause. Skip the dialect-neutral MyBatis marker
            // check when a DialectExpressionPreparer already validated markers under the target dialect's rules.
            if (capture && literal != null && (classification == SQL_EXPR_UNTERMINATED_BLOCK_COMMENT
                    || !(prepare instanceof DialectExpressionPreparer) && literal.contains("#{") && QueryUtil.hasAmbiguousMyBatisMarker(literal))) {
                throw new IllegalArgumentException("SQL expression must not contain " + unterminatedBlockCommentDefect(literal) + ": " + literal);
            }
            return null;
        }
        // A subclass can override literal() or toSql(), so a capture renders exactly the validated text.
        // Nothing is lost by the swap: SqlExpression.parameters() is final and always empty.
        return capture && expr.getClass() != SqlExpression.class ? SqlExpression.of(literal) : expr;
    }

    /**
     * Validates an expression for a scalar value position and returns the exact literal that passed
     * validation. Callers rendering a custom expression should use that result directly because a
     * second call to {@link SqlExpression#literal()} can expose a different value.
     *
     * @param expr the expression to validate
     * @param argumentName the value argument's name for diagnostics
     * @return the original, unmodified SQL text
     * @throws IllegalArgumentException if the expression is null or uninitialized, its operator is
     *         structural or quantified, or its text is blank, contains only comments, starts with a
     *         clause or join connector, or includes an unterminated block comment, an ambiguous MyBatis
     *         {@code #{...}} marker (or escaped <code>\#{</code>), or a MySQL executable comment hiding a delimiter
     */
    @Internal
    public static String validateScalarExpression(final SqlExpression expr, final String argumentName) {
        return validateScalarExpression(expr, argumentName, null);
    }

    /**
     * Applies the target dialect's lexical rules to the validation text only.
     *
     * @param expr the scalar expression to capture
     * @param argumentName the value argument's name for diagnostics
     * @param prepare prepares operators and comments for validation, or {@code null} for the default rules
     * @return the original literal for rendering
     * @throws IllegalArgumentException if the expression is invalid in a scalar position
     */
    @Internal
    public static String validateScalarExpression(final SqlExpression expr, final String argumentName, final UnaryOperator<String> prepare) {
        final String name = argumentName == null ? cs.expr : argumentName;
        N.checkArgNotNull(expr, name);
        final Operator op = expr.operator();
        if (op == null) {
            throw new IllegalArgumentException(name + " must not be an uninitialized Condition with a null operator: " + describeForMessage(expr));
        }
        if (isClause(op) || isOnOrUsing(op) || isQuantifiedSubQueryOperator(op)) {
            throw new IllegalArgumentException(name + " requires a scalar expression, but got operator " + op);
        }

        final String literal = expr.literal();
        if (isBlankOrControlOrSpace(literal)) {
            throw new IllegalArgumentException(name + " must not be a blank SqlExpression");
        }

        // Common column names and keyword literals (TRUE, NULL, CURRENT_DATE) need no tokenization;
        // custom non-dialect preparers must still run on simple identifiers. The bare '?' of Filters.QME is one plain token.
        if ((prepare == null || prepare instanceof DialectExpressionPreparer) && (SK.QUESTION_MARK.equals(literal)
                || literal.length() < 64 && SqlExpression.isSimpleIdentifier(literal) && !isReservedEverywhere(literal) && !isOnOrUsing(literal))) {
            return literal;
        }

        return switch (classifySqlLiteral(literal, ExpressionPosition.SCALAR, prepare)) {
            case SQL_EXPR_VALID -> literal;
            case SQL_EXPR_EMPTY -> throw new IllegalArgumentException(name + " must not be a comment-only SqlExpression");
            case SQL_EXPR_UNTERMINATED_BLOCK_COMMENT -> throw new IllegalArgumentException(
                    name + " must not contain " + unterminatedBlockCommentDefect(literal) + ": " + literal);
            default -> throw new IllegalArgumentException(name + " must not be a SQL clause or join connector: " + literal);
        };
    }

    // The operator and subquery must be the ones rendered by the caller. Each accessor
    // can be overridden independently of the values supplied to the constructor.
    static SubQuery validateQuantifiedOperand(final Condition operand, final Operator op, final String argumentName) {
        if (!(operand instanceof final AbstractQuantifiedSubQuery quantified) || !matchesQuantifier(operand, op)
                || !(quantified.condition() instanceof final SubQuery subQuery)) {
            throw new IllegalArgumentException(argumentName + " must wrap an initialized scalar SubQuery: " + describeForMessage(operand));
        }

        validateSubQuerySelectArity(1, subQuery);
        return subQuery;
    }

    /**
     * Validates a value that will be rendered in a scalar/value position. Ordinary predicates and
     * query-structural conditions cannot be used as scalar values: rendering one there would produce
     * malformed or ambiguously grouped SQL such as {@code x > y = 1}.
     *
     * <p>The only condition objects accepted here are the explicit scalar escape hatch
     * {@link SqlExpression}, a scalar {@link SubQuery}, and a direct quantified
     * {@link All}/{@link Any}/{@link Some} operand. Quantified operands require additional
     * context-specific validation by the caller. A raw {@code SqlExpression} may contain a column
     * reference or a compound scalar expression. Leading clauses, join connectors, blank or comment-only
     * expressions and unterminated block comments are rejected. Callers remain responsible for the
     * remaining SQL syntax.</p>
     *
     * <p>Each scalar position requires a single-column subquery, including comparison operands,
     * BETWEEN bounds, and individual IN/NOT IN values or tuple elements. A structured {@link SubQuery}
     * with a known, non-wildcard projection is checked here. Raw SQL and wildcard projections have
     * unknown arity, so their column count is left to the database.</p>
     *
     * <p>For tuple membership, use {@link InSubQuery} or {@link NotInSubQuery} with a collection of
     * compared properties; those APIs require one selected column per property. {@link Exists} and
     * {@link NotExists} test row existence and do not require a single-column projection.</p>
     *
     * <p>A {@link NamedProperty} is rejected too: it names a column, but in a value position it would be
     * rendered as a quoted string literal or bound as an opaque object; a column reference on the right-hand
     * side is written as a {@link SqlExpression} such as {@code Filters.expr("b")}.</p>
     *
     * <p>Every rejection here applies to a {@link Condition} or {@link NamedProperty} operand only; any other value
     * (including {@code null}) is returned unchanged. The IN/NOT IN and row-value list validators rely on this to skip
     * other elements without building their positional names (see {@code isRejectableValueOperand}),
     * so that predicate must be widened if a check on another kind of value is ever added here.</p>
     *
     * @param <T> the operand type
     * @param operand the value-position operand to validate; may be {@code null} or a non-condition value
     * @param argumentName the argument name used in an exception message
     * @return {@code operand}, unchanged
     * @throws IllegalArgumentException if the operand is a {@link NamedProperty} or an unsupported condition,
     *                                  an expression fails {@link #validateScalarExpression(SqlExpression, String)},
     *                                  a structured subquery has a known projection arity other than one, or an
     *                                  {@code ALL}/{@code ANY}/{@code SOME} operand does not wrap a {@link SubQuery} or
     *                                  wraps one whose known projection arity is not one
     */
    protected static <T> T validateValueOperand(final T operand, final String argumentName) {
        return validateValueOperand(operand, argumentName, true);
    }

    private static <T> T validateValueOperand(final T operand, final String argumentName, final boolean quantifiedAllowed) {
        if (operand instanceof final NamedProperty namedProperty) {
            // A NamedProperty names a column, but in a value position it would be rendered as a quoted string literal
            // (a = 'b') or bound as an opaque object, silently comparing against its text instead of the column.
            throw new IllegalArgumentException(
                    argumentName + " must not be a NamedProperty; for a column reference use Filters.expr(\"" + namedProperty.propName() + "\")");
        }

        if (operand instanceof final SqlExpression expr) {
            validateScalarExpression(expr, argumentName);
        } else if (operand instanceof final SubQuery query) {
            validateSubQuerySelectArity(1, query);
        } else if (operand instanceof final Condition condition) {
            if (!(condition instanceof All || condition instanceof Any || condition instanceof Some)) {
                throw new IllegalArgumentException(argumentName + (quantifiedAllowed
                        ? " must be a literal value, SqlExpression, scalar SubQuery, or a directly supported ALL/ANY/SOME operand, not a predicate or query clause: "
                        : " must be a literal value, SqlExpression, or scalar SubQuery, not a predicate or query clause: ") + condition.getClass().getName());
            }
            if (!quantifiedAllowed) {
                throw new IllegalArgumentException(
                        argumentName + " must not be an ALL/ANY/SOME operand; quantified operands require a direct scalar-comparison RHS");
            }
            validateQuantifiedOperand(condition, condition.operator(), argumentName);
        }

        return operand;
    }

    // A custom wrapper can return a different condition on every read. Check this particular
    // value before the cast, preserving null for uninitialized serialization instances.
    static SubQuery asSubQuery(final Condition current, final Operator operator) {
        if (current == null || current instanceof SubQuery) {
            return (SubQuery) current;
        }
        throw new IllegalArgumentException(operator + " requires a SubQuery operand");
    }

    /**
     * Checks that a subquery operand is present and initialized.
     *
     * @param subQuery the subquery to check
     * @return {@code subQuery}, unchanged
     * @throws IllegalArgumentException if {@code subQuery} is {@code null} or has a {@code null} operator (an
     *         uninitialized serialization-framework instance)
     */
    static SubQuery checkSubQuery(final SubQuery subQuery) {
        N.checkArgNotNull(subQuery, cs.subQuery);

        if (subQuery.operator() == null) {
            throw new IllegalArgumentException("subQuery operator must not be null");
        }

        return subQuery;
    }

    /**
     * Validates the arity of a structured subquery when its projection is known. Raw SQL and
     * wildcard projections are deliberately left unchecked because their result shape cannot be
     * determined reliably here. Scalar value operands and quantified {@code ALL}/{@code ANY}/{@code SOME}
     * operands require one column. {@link InSubQuery} and {@link NotInSubQuery} require one column per
     * compared property, which permits matching multi-column tuple projections. {@link Exists} and
     * {@link NotExists} do not constrain projection width and do not use this validation.
     *
     * <p>This checks selected-property metadata; it does not parse raw query text, expand wildcard
     * projections, or determine how many rows a subquery returns. Each unambiguous top-level select item
     * counts as one column, even if a custom subquery returns a comma-separated list as one property.
     * Dialect-dependent text, such as a comma on a possible MySQL {@code #} comment line, only sets a minimum:
     * it is rejected when the columns that every dialect reads already exceed {@code expectedArity}.</p>
     *
     * @param expectedArity the number of columns required by the enclosing SQL construct
     * @param subQuery the subquery whose explicit structured projection is inspected
     * @throws IllegalArgumentException if {@code subQuery} is {@code null} or has a {@code null} operator, if a known
     *         projection has a different number of columns, or if a dialect-dependent one has more columns than required
     */
    static void validateSubQuerySelectArity(final int expectedArity, final SubQuery subQuery) {
        checkSubQuery(subQuery);

        final Collection<String> exposed = subQuery.selectPropNames();
        validateProjectionWidth(expectedArity, exposed);
        if (subQuery.getClass() != SubQuery.class) {
            // SubQuery.toSql uses its owned projection. A subclass can expose a shorter
            // list through selectPropNames(), which must not hide the actual width.
            final Collection<String> rendered = subQuery.ownedSelectPropNames();
            if (rendered != exposed) {
                validateProjectionWidth(expectedArity, rendered);
            }
        }
    }

    private static void validateProjectionWidth(final int expectedArity, final Collection<String> subQuerySelectPropNames) {
        if (subQuerySelectPropNames != null) {
            final int width = projectionWidth(subQuerySelectPropNames);

            // A negative width is only a minimum: the database checks the rest, unless it is already too large.
            if (width >= 0 ? width != expectedArity : -width > expectedArity) {
                throw new IllegalArgumentException("The number of selected columns in subQuery (" + (width < 0 ? "at least " : "") + Math.abs(width)
                        + ") must match the required arity (" + expectedArity + ")");
            }
        }
    }

    /** Returns the number of selected columns, or the negated minimum if a wildcard or dialect-dependent text leaves it open. */
    private static int projectionWidth(final Collection<String> selectPropNames) {
        int width = 0;
        boolean exact = true;
        for (final String property : selectPropNames) {
            // A wildcard has an unknown width. Check it in this pass so a custom projection
            // is inspected once and ordinary lists need only one iterator.
            if (property != null && property.indexOf('*') >= 0 && ("*".equals(property) || containsWildcardToken(property.trim()))) {
                return -1;
            }

            final int count = scanProjectionItems(property, null);
            exact &= count > 0;
            width += Math.abs(count);
        }
        return exact ? width : -width;
    }

    /**
     * Counts top-level items and, for a list of at least two, optionally appends each one to the
     * projection snapshot. This keeps alias boundaries and arity checks consistent. Ambiguous
     * dialect-specific text stays intact and has unknown width ({@code -1}).
     *
     * <p>A comma on a possible {@code #} comment line is dialect-dependent too: {@code "id, flags # 1, name"} selects
     * three columns in PostgreSQL, where {@code #} is XOR, and two in MySQL. The items around that line are still split,
     * so each keeps its own name mapping and alias, but the line stays in one item and only a minimum is returned.</p>
     *
     * @param item the select item or comma-separated list
     * @param split receives the items if there are at least two, otherwise nothing; may be {@code null}
     * @return the number of columns, or the negated minimum (at least one) if dialects disagree on it
     */
    static int scanProjectionItems(final String item, final List<String> split) {
        if (item == null || item.indexOf(',') < 0) {
            return 1;
        }
        if (hasAmbiguousProjectionSyntax(item)) {
            return -1;
        }

        // The synthetic FROM context reads a #temp qualifier as SQL Server does. Use source
        // offsets rather than rejoining tokens, which would lose quotes, whitespace and comments.
        final String prefix = "FROM ";
        final SqlParser.TokenCursor cursor = QueryUtil.projectionCursor(prefix + item);
        cursor.next(); // FROM
        int depth = 0;
        int count = 1;
        int start = 0;
        int markerEnd = -1;
        final int lastBrace = item.lastIndexOf('}');
        final boolean mayHoldHashLine = item.indexOf('#') >= 0;
        int previousEnd = 0;
        int minimum = 0; // the items up to the first '#' line holding a comma, which every dialect reads alike; 0 if none

        while (cursor.next()) {
            final int index = cursor.startIndex() - prefix.length();
            // A key can be glued to a qualifier, or start in the token that closed the
            // preceding marker. A comma inside its JDBC options never separates columns.
            final int end = cursor.endIndex() - prefix.length();
            if (mayHoldHashLine && minimum == 0 && skipsHashLineWithComma(item, previousEnd, index)) {
                minimum = count;
            }
            previousEnd = end;
            for (int i = Math.max(index, markerEnd); i < end && i < lastBrace; i++) {
                final char ch = item.charAt(i);
                if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK || ch == '[') {
                    break; // The cursor ends the token after its quoted or bracketed part.
                }
                if (ch == '#' && item.startsWith("#{", i)) {
                    markerEnd = item.indexOf('}', i + 2) + 1;
                    i = markerEnd - 1;
                }
            }
            if ((index < markerEnd) || (cursor.endIndex() - cursor.startIndex() != 1)) {
                continue;
            }

            final char ch = item.charAt(index);
            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                // Clamp at 0 so an unmatched ')' cannot underflow depth and hide later top-level commas.
                if (depth > 0) {
                    depth--;
                }
            } else if (ch == ',' && depth == 0) {
                if (split != null) {
                    split.add(QueryUtil.stripControlAndSpacePadding(item.substring(start, index)));
                }
                start = index + 1;
                count++;
            }
        }

        if (split != null && count > 1) {
            split.add(QueryUtil.stripControlAndSpacePadding(item.substring(start)));
        }
        if (mayHoldHashLine && minimum == 0 && skipsHashLineWithComma(item, previousEnd, item.length())) {
            minimum = count;
        }
        return minimum == 0 ? count : -minimum;
    }

    /**
     * Whether the whitespace and comments between two cursor tokens include a {@code #} line that holds a comma. MySQL skips
     * that line, PostgreSQL reads {@code #} as XOR and SQL Server a {@code #temp} name, so the comma can separate columns.
     */
    private static boolean skipsHashLineWithComma(final String item, final int from, final int to) {
        for (int i = from; i < to; i++) {
            final char ch = item.charAt(i);

            if (ch == '/') {
                i = item.indexOf("*/", i + 2) + 1;
                if (i == 0) {
                    return false;
                }
            } else if (ch == '-' || ch == '#') {
                for (i++; i < to && item.charAt(i) != '\n' && item.charAt(i) != '\r'; i++) {
                    if (ch == '#' && item.charAt(i) == ',') {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    // Look for dialect-dependent syntax before adding any items to the caller's list. In
    // particular, '$$' inside a string or comment must not hide an unrelated projection comma.
    private static boolean hasAmbiguousProjectionSyntax(final String item) {
        if (item.contains("//")) {
            // H2 reads the remainder of the line as a comment, while DuckDB can read // as division.
            // Splitting at a comma on that line could move comment text into the next SELECT item.
            // Prepend "FROM " to match scanProjectionItems' '#' comment vs #temp classification.
            for (final String token : QueryUtil.tokenizeCommentedExpression("FROM " + item)) {
                if (token.startsWith("//") && token.indexOf(',') >= 0) {
                    return true;
                }
            }
        }

        final int first = item.indexOf("/*");
        if (item.indexOf('$') < 0 && item.indexOf('\\') < 0 && (first < 0 || item.indexOf("/*", first + 2) < 0)) {
            return false;
        }

        // Keep block comments to detect nesting. The cursor reads them flat and skips line comments.
        for (final String token : SqlParser.tokenize("-- Keep comments\nFROM " + item)) {
            if (token.startsWith("/*")) {
                if (token.indexOf("/*", 2) >= 0) {
                    return true;
                }
            } else if (hasBackslashBeforeQuote(token) || hasDollarQuoteOrSubstitution(token)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasDollarQuoteOrSubstitution(final String token) {
        final int last = token.lastIndexOf('$');
        if (last < 0) {
            return false;
        }

        // A subscript is one token and can itself contain several quoted values.
        final QueryUtil.QuotedRegions quotes = new QueryUtil.QuotedRegions(token);
        for (int i = 0; i <= last; i++) {
            final char ch = token.charAt(i);
            if (ch == '\'' || ch == '"' || ch == '`') {
                i = quotes.closingIndex(i, true, true);
            } else if (ch == '$' && (token.startsWith("${", i) || QueryUtil.dollarQuoteEnd(token, i) != 0)) {
                return true;
            }
        }

        return false;
    }

    private static boolean hasBackslashBeforeQuote(final String text) {
        for (int i = 0, limit = text.length() - 1; i < limit; i++) {
            if (text.charAt(i) == '\\') {
                final char next = text.charAt(i + 1);

                if (next == '\'' || next == '"' || next == '`') {
                    return true;
                }
            }
        }

        return false;
    }

    /**
     * Returns whether a select item contains a projection wildcard: a top-level {@code *} that starts
     * the item; follows {@code DISTINCT}, {@code DISTINCTROW}, {@code ALL}, a comma, or a qualifier dot (not the
     * decimal point of a numeric literal such as {@code 1.}); or has no right operand, so it cannot be a
     * multiplication (it ends the item or precedes a comma or a column modifier such as {@code EXCEPT (col)},
     * {@code EXCLUDE col} or {@code REPLACE (expr AS col)}). This also handles {@code DISTINCT ON (id) *}
     * and {@code TOP 10 *}. Stars in {@code COUNT(*)} and multiplication expressions have a known width.
     *
     * @param selectItem the trimmed select item, which contains a {@code '*'} character
     * @return {@code true} if the item projects a wildcard
     */
    private static boolean containsWildcardToken(final String selectItem) {
        // Whitespace and comments can separate a qualifier from its wildcard, or follow '*'.
        // Tokenize away that trivia while keeping quoted literals/identifiers intact, so COUNT(*)
        // and a column literally named "users.*" still have a known projection width, and a comment
        // containing ".*" ("id -- x.*") cannot hide one. The synthetic FROM context reads a #temp
        // qualifier as SQL Server does instead of as a MySQL hash comment. This only decides whether
        // arity can be checked here: SqlBuilder still rejects a comment token in a select item when
        // the query is built, and renders a #temp qualifier only under a SQL Server dialect.
        // The tokenizer keeps a bare qualifier's dot on the qualifier ("t." then "*"), but emits it
        // separately after a delimited one ("[t]", "." then "*").
        final List<String> tokens = SqlParser.tokenize("FROM " + selectItem);
        String prev = null;
        int depth = 0;

        for (int i = 1; i < tokens.size(); i++) {
            final String token = tokens.get(i);

            if (Strings.isBlank(token)) {
                continue;
            }

            if ("(".equals(token)) {
                depth++;
            } else if (")".equals(token)) {
                // Clamp at 0 so an unmatched ')' cannot underflow depth and hide a trailing top-level wildcard.
                if (depth > 0) {
                    depth--;
                }
            } else if ("*".equals(token) && depth == 0
                    && (prev == null || isWildcardQualifierToken(prev) || ",".equals(prev) || equalsAsciiIgnoreCase("DISTINCT", prev)
                            || equalsAsciiIgnoreCase("DISTINCTROW", prev) || equalsAsciiIgnoreCase("ALL", prev) || hasNoRightOperand(tokens, i + 1))) {
                return true;
            }

            prev = token;
        }

        return false;
    }

    /**
     * Whether {@code token} ends with a qualifier dot ({@code t.}, {@code #t.}, or the lone {@code .} the tokenizer emits
     * after a quoted qualifier) rather than with the decimal point of a numeric literal ({@code 1.}, {@code 10.}).
     */
    private static boolean isWildcardQualifierToken(final String token) {
        return token.endsWith(".") && !Character.isDigit(token.charAt(0));
    }

    /**
     * Whether the {@code *} before {@code tokens[from]} ends the item or precedes a wildcard column modifier.
     * Check the modifier's arguments because {@code price * exclude} and {@code price * REPLACE(name, 'a', 'b')}
     * multiply by a column and a function, respectively.
     */
    private static boolean hasNoRightOperand(final List<String> tokens, final int from) {
        String modifier = null;

        for (int i = from; i < tokens.size(); i++) {
            final String token = tokens.get(i);
            if (Strings.isBlank(token)) {
                continue;
            }

            if (modifier != null) {
                // EXCEPT takes a list. EXCLUDE can also name a single column.
                final int ch = token.codePointAt(0);
                return ch == '(' || equalsAsciiIgnoreCase("EXCLUDE", modifier) && !equalsAsciiIgnoreCase("AS", token)
                        && (Character.isUnicodeIdentifierStart(ch) || ch == '_' || ch == '"' || ch == '`' || ch == '[');
            }

            if (equalsAsciiIgnoreCase("EXCEPT", token) || equalsAsciiIgnoreCase("EXCLUDE", token)) {
                modifier = token;
            } else {
                return ",".equals(token) || equalsAsciiIgnoreCase("REPLACE", token) && isReplaceColumnModifierList(tokens, i + 1);
            }
        }

        return modifier == null;
    }

    /**
     * Whether the tokens from {@code from} open a parenthesized list holding a top-level {@code AS}, as the
     * {@code * REPLACE (expr AS col, ...)} column modifier does and the {@code REPLACE(str, from, to)} function never does.
     */
    private static boolean isReplaceColumnModifierList(final List<String> tokens, final int from) {
        int depth = 0;

        for (int i = from; i < tokens.size(); i++) {
            final String token = tokens.get(i);

            if (Strings.isBlank(token)) {
                continue;
            }

            if ("(".equals(token)) {
                depth++;
            } else if (depth == 0) {
                return false; // REPLACE not followed by a list
            } else if (")".equals(token)) {
                if (--depth == 0) {
                    return false;
                }
            } else if (depth == 1 && equalsAsciiIgnoreCase("AS", token)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Validates a value-position operand and additionally rejects an {@code ALL}/{@code ANY}/{@code SOME}
     * quantified operand. Quantifiers are incomplete SQL fragments that are valid only as the direct
     * right-hand side of a compatible scalar comparison; they are not scalar values for BETWEEN bounds
     * or IN/NOT IN value lists.
     *
     * <p>As in {@link #validateValueOperand(Object, String)}, every rejection here applies to a
     * {@link Condition} or {@link NamedProperty} operand only: the list validators skip every other element (see
     * {@code isRejectableValueOperand}), which must be widened if a check on another kind of value is ever added.</p>
     *
     * <p><b>Usage Examples</b></p>
     * <pre>{@code
     * AbstractCondition.validateNonQuantifiedValueOperand(7, "value");                     // returns 7
     * AbstractCondition.validateNonQuantifiedValueOperand(Filters.eq("id", 1), "value");   // throws IllegalArgumentException
     * }</pre>
     *
     * @param <T> the operand type
     * @param operand the operand to validate
     * @param argumentName the argument name used in an exception message
     * @return {@code operand}, unchanged
     * @throws IllegalArgumentException if {@code operand} is a {@link NamedProperty}, or a condition other than a {@link SqlExpression} or
     *                                  {@link SubQuery} (including an {@code ALL}/{@code ANY}/{@code SOME} quantified
     *                                  operand), is a {@link SqlExpression} with no SQL token, a leading clause or join
     *                                  connector, an unterminated block comment, an ambiguous MyBatis {@code #{...}} marker
     *                                  (or escaped <code>\#{</code>), or a MySQL executable comment hiding a delimiter, or is
     *                                  a structured subquery whose known projection arity is not one
     */
    @Internal
    public static <T> T validateNonQuantifiedValueOperand(final T operand, final String argumentName) {
        return validateValueOperand(operand, argumentName, false);
    }

    /**
     * Validates one element of a two-dimensional row/tuple list without eagerly concatenating the indexed
     * argument name unless {@code operand} is actually rejected.
     */
    static <T> T validateNonQuantifiedValueOperand(final T operand, final String argumentName, final int rowIndex, final int elementIndex) {
        if (isRejectableValueOperand(operand)) {
            validateNonQuantifiedValueOperand(operand, (argumentName == null ? cs.values : argumentName) + "[" + rowIndex + "][" + elementIndex + "]");
        }

        return operand;
    }

    /**
     * Validates one element of a value list exactly like {@link #validateNonQuantifiedValueOperand(Object, String)},
     * reporting a rejected element as {@code argumentName[index]} (for example {@code values[2]}).
     *
     * @param <T> the operand type
     * @param operand the element to validate
     * @param argumentName the argument name of the enclosing list, used as the prefix in an exception message
     * @param index the position of {@code operand} in the enclosing list
     * @return {@code operand}, unchanged
     * @throws IllegalArgumentException under the conditions documented for
     *                                  {@link #validateNonQuantifiedValueOperand(Object, String)}
     */
    static <T> T validateNonQuantifiedValueOperand(final T operand, final String argumentName, final int index) {
        if (isRejectableValueOperand(operand)) {
            validateNonQuantifiedValueOperand(operand, (argumentName == null ? cs.values : argumentName) + "[" + index + "]");
        }

        return operand;
    }

    /**
     * Returns whether {@link #validateValueOperand(Object, String)} or {@link #validateNonQuantifiedValueOperand(Object, String)}
     * can reject the operand at all.
     * Every rejection there applies to a {@link Condition} or {@link NamedProperty} operand only, so the list validators build their
     * positional {@code name[index]} message just for such elements instead of once per element of a
     * (possibly huge) IN membership list or per row-value tuple. Must be widened if either validator ever
     * gains a rejection for a non-condition value; otherwise the list validators would silently skip it.
     */
    static boolean isRejectableValueOperand(final Object operand) {
        return operand instanceof Condition || operand instanceof NamedProperty;
    }

    /**
     * Snapshots mutable JDK value types whose later mutation would otherwise change a condition's
     * rendering, equality, or hash code. Nested object arrays are copied iteratively so primitive
     * arrays, dates, and calendars at any depth are protected. An array keeps its runtime type unless
     * it cannot store a custom clone or a widened child array, in which case it becomes an {@code Object[]}.
     * Other application-defined objects are retained by reference because this layer has no reliable
     * general-purpose copy contract for them.
     *
     * @param value the value to snapshot; may be {@code null}
     * @return a defensive copy for an array, {@link Date}, or {@link Calendar}; otherwise {@code value}
     * @throws IllegalArgumentException if an object array contains a direct or indirect cycle
     */
    protected static Object snapshotMutableValue(final Object value) {
        return ConditionValues.snapshot(value);
    }

    // Only constructors record the shape. Defensive copies returned to callers must
    // never update it, and the owned arrays themselves are never exposed.
    final Object snapshotOperand(final Object value) {
        if (value instanceof final Object[] array) {
            final ConditionValues.ArraySnapshot snapshot = ConditionValues.copyArray(array);
            if (arraySharing != SHARED_ARRAYS) {
                arraySharing = snapshot.shared() ? SHARED_ARRAYS : UNSHARED_ARRAYS;
            }
            return snapshot.values();
        }
        return snapshotMutableValue(value);
    }

    final int operandHash(final Object value, final int structuralDepth) {
        return ConditionValues.hash(value, structuralDepth, arraySharing == UNSHARED_ARRAYS);
    }

    final boolean sameOperand(final Object left, final Object right, final int structuralDepth) {
        return ConditionValues.same(left, right, structuralDepth, arraySharing == UNSHARED_ARRAYS);
    }

    /**
     * Returns whether {@link #snapshotMutableValue(Object)} produces a defensive copy for the value.
     *
     * @param value the value to inspect; may be {@code null}
     * @return {@code true} for arrays, dates, and calendars
     */
    protected static boolean isSnapshotMutableValue(final Object value) {
        return value != null && (value.getClass().isArray() || value instanceof Date || value instanceof Calendar);
    }

    /**
     * Converts a parameter value to its SQL representation for use in condition strings.
     * Handles special cases like strings (adds quotes) and conditions (recursive SQL rendering).
     * Returns Java {@code null} when the parameter is {@code null}.
     *
     * <p>This utility method is used internally by condition implementations to format
     * parameter values consistently across the framework.</p>
     *
     * <p>Formatting rules:</p>
     * <ul>
     *   <li>{@code null} returns {@code null}</li>
     *   <li>Strings are wrapped in single quotes, with each embedded single quote doubled according
     *       to the SQL standard (e.g., {@code John} -&gt; {@code 'John'}; {@code O'Brien} -&gt;
     *       {@code 'O''Brien'}). Double quotes and backslashes are preserved.</li>
     *   <li>{@link Condition} values use the recursive {@link Condition#toSql(NamingPolicy)} rendering; a {@link SubQuery} is additionally
     *       wrapped in parentheses. The keyword sentinels {@code IsNull.NULL}, {@code IsNaN.NAN}, {@code IsInfinite.INFINITE}
     *       and the Boolean {@code IS}/{@code IS NOT} operands ({@code TRUE}/{@code FALSE}) are emitted verbatim as
     *       {@code NULL}, {@code NAN}, {@code INFINITE}, {@code TRUE} and {@code FALSE}, unaffected by the naming policy.
     *       Trailing line comments in rendered conditions
     *       are terminated with a newline before embedding the result.</li>
     *   <li>{@link Number} values must produce a decimal, integer, or scientific-notation literal from
     *       {@code toString()}, and {@link Boolean} values are emitted without quoting.
     *       {@link Float#NaN}/{@link Double#NaN}/infinity values cause an {@link IllegalArgumentException} because
     *       they have no portable SQL literal form; use {@link IsNaN}/{@link IsInfinite} instead.</li>
     *   <li>A {@code java.sql.Date}, {@code java.sql.Time}, {@code java.sql.Timestamp}, other {@code java.util.Date}, or
     *       {@link Calendar} is rendered as a quoted local date/time literal ({@code 'yyyy-MM-dd'}, {@code 'HH:mm:ss'},
     *       {@code 'yyyy-MM-dd HH:mm:ss.f...'}), i.e. the wall-clock fields a JDBC driver binds; see
     *       {@code localDateTimeText(Object)}.</li>
     *   <li>Any other object (characters, byte arrays, {@code java.time} values, custom types, etc.) is converted via
     *       {@link N#stringOf(Object)} and wrapped as a SQL-standard string literal. This guarantees
     *       syntactically balanced quoting, but not that the target database can convert the resulting
     *       text to a particular column type.</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * formatParameter("John", NamingPolicy.NO_CHANGE);                              // Returns: 'John'
     * formatParameter(123, NamingPolicy.NO_CHANGE);                                 // Returns: 123
     * formatParameter(null, NamingPolicy.NO_CHANGE);                                // Returns: null (Java null)
     * formatParameter(subCondition, NamingPolicy.NO_CHANGE);                        // Returns: subCondition.toSql(policy)
     * formatParameter(java.sql.Date.valueOf("2020-01-02"), NamingPolicy.NO_CHANGE); // Returns: '2020-01-02'
     * }</pre>
     *
     * @param parameter the parameter value to convert; may be {@code null}
     * @param namingPolicy the naming policy to apply to property names within nested {@link Condition}s.
     *                     May be {@code null}; nested {@code Condition} implementations treat a
     *                     {@code null} policy as {@link NamingPolicy#NO_CHANGE}.
     * @return the SQL representation of the parameter, or {@code null} if {@code parameter} is {@code null}
     * @throws IllegalArgumentException if {@code parameter} is a {@code NaN} or infinite {@link Float}/{@link Double},
     *                                  or a {@link Number} whose text is not a valid numeric literal, or if rendering a
     *                                  nested {@link Condition} rejects one of its own values for the same reasons, or a nested
     *                                  {@link SubQuery} has an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    protected static String formatParameter(final Object parameter, final NamingPolicy namingPolicy) {
        if (parameter == null) {
            return null;
        }

        if (parameter instanceof String) {
            return SK._SINGLE_QUOTE + escapeStringLiteral((String) parameter) + SK._SINGLE_QUOTE;
        }

        if (parameter instanceof Condition) {
            if (parameter == IsNull.NULL) { //NOSONAR
                return "NULL";
            } else if (parameter == IsNaN.NAN) { //NOSONAR
                return "NAN";
            } else if (parameter == IsInfinite.INFINITE) { //NOSONAR
                return "INFINITE";
            } else if (parameter == Binary.SQL_TRUE) { //NOSONAR
                return "TRUE";
            } else if (parameter == Binary.SQL_FALSE) { //NOSONAR
                return "FALSE";
            } else {
                final String conditionString = QueryUtil.terminateLineComment(String.valueOf(((Condition) parameter).toSql(namingPolicy)));

                if (parameter instanceof SubQuery) {
                    return SK.PARENTHESIS_L + conditionString + SK.PARENTHESIS_R;
                }

                return conditionString;
            }
        }

        if (parameter instanceof Number) {
            return formatNumberLiteral((Number) parameter);
        }

        if (parameter instanceof Boolean) {
            return parameter.toString();
        }

        // Date, LocalDateTime, Character, byte[], custom types, etc.: emit a quoted, escaped string literal.
        final String localDateTime = localDateTimeText(parameter);

        return SK._SINGLE_QUOTE + escapeStringLiteral(localDateTime != null ? localDateTime : N.stringOf(parameter)) + SK._SINGLE_QUOTE;
    }

    /**
     * Returns the local wall-clock text of a {@code java.util.Date}-family or {@link Calendar} value, as a JDBC driver binds
     * it: {@code java.sql.Date} as {@code yyyy-MM-dd}, {@code java.sql.Time} as {@code HH:mm:ss}, and {@code java.sql.Timestamp},
     * and any other {@code java.util.Date} or a {@code Calendar} as {@code yyyy-MM-dd HH:mm:ss.f...}. A {@code Calendar} is rendered
     * at its instant in the JVM time zone, exactly as it is bound as a parameter ({@code new Timestamp(calendar.getTimeInMillis())}),
     * not in the calendar's own zone.
     *
     * <p>{@link N#stringOf(Object)} renders these values as a UTC instant ({@code 2020-01-02T08:00:00.000Z} for the local
     * date {@code 2020-01-02} in a UTC-8 JVM). A database reading such a literal into a {@code DATE}, {@code TIME} or
     * {@code TIMESTAMP} column drops or ignores the zone, so the inlined value silently shifts by the JVM's UTC offset
     * (another day, another hour), unlike the same value bound as a parameter.</p>
     *
     * @param value the value to render
     * @return the local date/time text, or {@code null} if {@code value} is not a {@code java.util.Date} or {@code Calendar}
     */
    static String localDateTimeText(final Object value) {
        if (value instanceof java.sql.Date || value instanceof java.sql.Time || value instanceof java.sql.Timestamp) {
            // These toString() implementations print the local wall-clock fields in JDBC escape format.
            return value.toString();
        }

        if (value instanceof final Date date) {
            return new java.sql.Timestamp(date.getTime()).toString();
        }

        if (value instanceof final Calendar calendar) {
            // Same instant and zone as the bound parameter; rendering the calendar's own zone fields would differ from it and
            // could land in a JVM-zone daylight-saving gap.
            return new java.sql.Timestamp(calendar.getTimeInMillis()).toString();
        }

        return null;
    }

    /**
     * Escapes a string for inclusion as the body of a single-quoted SQL-standard string literal.
     * Each embedded single quote is represented by two single quotes. Double quotes and backslashes
     * are ordinary characters inside a standard single-quoted literal and are preserved. This helper is used by
     * {@link #formatParameter(Object, NamingPolicy)} and by {@link SqlExpression#renderValue(Object)};
     * callers must still emit the surrounding {@code '} quotes.
     *
     * <p>Parameterized builders remain preferable for runtime values because some database modes assign
     * non-standard meanings to backslash characters.</p>
     *
     * @param str the raw string contents; {@code null} yields an empty string and an empty string
     *            is returned unchanged
     * @return the escaped string body, suitable for inclusion between two single quotes; never {@code null}
     */
    protected static String escapeStringLiteral(final String str) {
        // SQL quote doubling is independent of backslash-escape modes and does not corrupt double quotes.
        return str == null ? Strings.EMPTY : str.replace("'", "''");
    }

    /**
     * Throws {@link IllegalArgumentException} if {@code value} is a {@link Float} or {@link Double}
     * that is {@code NaN} or infinite. {@code NaN} and infinity have no portable SQL literal form;
     * callers should use {@link IsNaN}/{@link IsInfinite} conditions instead. This guard is applied
     * inside {@link #formatNumberLiteral(Number)}, which backs both
     * {@link #formatParameter(Object, NamingPolicy)} and {@link SqlExpression#renderValue(Object)},
     * so a misuse fails fast at SQL-render time rather than silently producing invalid SQL such as
     * {@code WHERE x = NaN}.
     *
     * @param value the value to check; non-numeric or finite values are ignored
     * @throws IllegalArgumentException if {@code value} is a {@code NaN} or infinite {@link Float} or {@link Double}
     */
    protected static void checkFiniteNumber(final Object value) {
        if (value instanceof Double) {
            final double d = (Double) value;
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                throw new IllegalArgumentException("NaN/Infinity has no portable SQL literal; use IsNaN / IsInfinite condition instead. Got: " + d);
            }
        } else if (value instanceof Float) {
            final float f = (Float) value;
            if (Float.isNaN(f) || Float.isInfinite(f)) {
                throw new IllegalArgumentException("NaN/Infinity has no portable SQL literal; use IsNaN / IsInfinite condition instead. Got: " + f);
            }
        }
    }

    /**
     * Returns a validated portable SQL numeric literal. A custom {@link Number} implementation is
     * not allowed to smuggle arbitrary SQL through its {@link Number#toString()} implementation;
     * expressions must be supplied explicitly as {@link SqlExpression}s instead.
     *
     * @param value the number to render (must not be {@code null})
     * @return the validated numeric literal
     * @throws IllegalArgumentException if {@code value} is {@code null} or non-finite, or its text is not a decimal,
     *                                  integer, or scientific-notation literal
     * @throws RuntimeException if the supplied Number's {@code toString()} implementation throws an unchecked exception
     */
    protected static String formatNumberLiteral(final Number value) {
        N.checkArgNotNull(value, cs.value);
        checkFiniteNumber(value);

        final String literal = value.toString();

        // Exact-class check: these JDK numeric types' toString() (after checkFiniteNumber for Double/Float)
        // always satisfies SQL_NUMBER_LITERAL_PATTERN, so skip the per-number Matcher allocation; subclasses
        // and custom Number implementations still get checked.
        final Class<?> cls = value.getClass();

        if (cls == Integer.class || cls == Long.class || cls == Double.class || cls == Float.class || cls == Short.class || cls == Byte.class
                || cls == BigDecimal.class || cls == BigInteger.class || cls == AtomicInteger.class || cls == AtomicLong.class) {
            return literal;
        }

        if (literal == null || !SQL_NUMBER_LITERAL_PATTERN.matcher(literal).matches()) {
            throw new IllegalArgumentException("Number.toString() did not produce a valid SQL numeric literal: " + literal);
        }

        return literal;
    }

    /**
     * Appends this condition's bound parameters, in {@link #parameters()} order, to the supplied list.
     * Composites append child parameters into a single list owned by the outermost caller.
     * Built-in junctions and negations traverse the tree iteratively, keeping work linear in the
     * size of a deeply nested tree such as {@code cond = Filters.and(cond, next)} in a loop.
     * The default implementation simply appends {@link #parameters()}, which is correct for every leaf
     * condition and for any composite that does not override it.
     *
     * <p>Overrides must append exactly the elements that {@link #parameters()} would return, in the same order.
     * The composites call this hook only on their children, never from their own {@code parameters()}, so it
     * is consulted only for a nested condition, and an override written as {@code out.addAll(parameters())}
     * cannot recurse into itself.
     * A subclass that overrides only {@link #parameters()} (and not this hook) stays authoritative: the
     * composites detect that its {@code parameters()} is declared below the class that declares this hook and
     * fall back to {@code parameters()} for it, so such an override is honoured whether the condition is the
     * outermost one or nested at any depth. A subclass that overrides both must keep them consistent.</p>
     *
     * @param out the list to append to (must not be {@code null})
     */
    protected void appendParametersTo(final List<Object> out) {
        out.addAll(parameters());
    }

    /**
     * Per-class memo of whether {@link #appendParametersTo(List)} reflects every override of {@link #parameters()}
     * in the runtime class: {@code true} when {@code parameters()} is declared no lower in the hierarchy than the
     * hook, i.e. the hook was declared by (or below) the class that last defined {@code parameters()};
     * {@code false} when {@code parameters()} was overridden below the class that declares the hook (for example
     * an {@code And} subclass overriding only {@code parameters()}, with {@code Junction}'s hook above it). Such
     * a {@code parameters()} override must stay authoritative, so for it the composites fall back to
     * {@code out.addAll(parameters())} instead of the hook. {@code false} is always a correct answer, so any
     * reflection failure yields it. One reflective lookup per class, then a cache hit.
     */
    private static final ClassValue<Boolean> HOOK_REFLECTS_PARAMETERS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(final Class<?> type) {
            try {
                final Class<?> parametersOwner = type.getMethod("parameters").getDeclaringClass();
                Class<?> hookOwner = type;

                while (hookOwner != AbstractCondition.class) {
                    try {
                        hookOwner.getDeclaredMethod("appendParametersTo", List.class);
                        break;
                    } catch (final NoSuchMethodException | SecurityException e) {
                        hookOwner = hookOwner.getSuperclass();
                    }
                }

                return parametersOwner.isAssignableFrom(hookOwner) ? Boolean.TRUE : Boolean.FALSE;
            } catch (final NoSuchMethodException | SecurityException | LinkageError e) {
                // getMethod/getDeclaredMethod resolve every type named in the class's method signatures, so a user
                // subclass that is otherwise usable (lazy linking) but declares a method naming a class absent at
                // runtime throws NoClassDefFoundError here - and again on every call, since ClassValue does not cache
                // a throw. Fall back to parameters() (FALSE) rather than breaking every enclosing parameters() call.
                return Boolean.FALSE;
            }
        }
    };

    /**
     * Appends the bound parameters of {@code condition} to {@code out}, recursing through
     * {@link #appendParametersTo(List)} when the condition is an {@link AbstractCondition} whose hook reflects
     * its {@link #parameters()} (see {@code HOOK_REFLECTS_PARAMETERS}) and falling back to
     * {@code condition.parameters()} otherwise. A {@code null} condition contributes nothing.
     *
     * @param condition the condition whose parameters to append, may be {@code null}
     * @param out the list to append to (must not be {@code null})
     */
    protected static void appendParametersOf(final Condition condition, final List<Object> out) {
        // SqlExpression.parameters() is final and always empty, so every subclass contributes nothing too.
        if (condition == null || condition instanceof SqlExpression) {
            return;
        }

        if (condition instanceof AbstractCondition && HOOK_REFLECTS_PARAMETERS.get(condition.getClass())) {
            ((AbstractCondition) condition).appendParametersTo(out);
        } else {
            out.addAll(condition.parameters());
        }
    }

    /** Computes an overflow-safe {@link StringBuilder} initial capacity for {@code count * factor}. */
    static int safeCapacity(final int count, final int factor, final int fallback) {
        if (count <= 0) {
            return fallback;
        }
        final long estimated = (long) count * factor;
        return estimated > Integer.MAX_VALUE - 8 ? fallback : (int) estimated;
    }

    // A live view may shrink between size() and iteration. Bound only the initial allocation
    // so a stale estimate cannot exhaust the heap before the first few names are read.
    static int nameCountHint(final Collection<String> names) {
        return Math.clamp(names.size(), 2, 4096);
    }

    /**
     * Creates a comma-separated string of property names for use in ORDER BY or GROUP BY clauses.
     * This is an internal helper method used by {@link OrderBy} and {@link GroupBy} constructors.
     *
     * <p>This method is protected and not intended for direct use by application code.
     * Use the public {@link OrderBy} or {@link GroupBy} constructors instead.</p>
     *
     * <p>A valid sort key is not {@code null}, blank or comment-only, has no empty top-level comma-separated item
     * ({@code "a,"}), does not start with a SQL clause or join connector ({@code "LIMIT 10"}, {@code "ON a = b"}), and
     * contains no unterminated block comment, ambiguous MyBatis {@code #{...}} marker, or MySQL executable comment hiding
     * a delimiter. A bare keyword naming a column ({@code "limit"}) is valid. Two keys are the same if they are equal
     * after surrounding whitespace and control characters are removed.</p>
     *
     * @param propNames the property names, in order
     * @return a comma-separated string of property names suitable for use in a sort/grouping clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or a name is not a valid sort key or is repeated
     */
    protected static String createSortSpec(final String... propNames) {
        N.checkArgNotEmpty(propNames, cs.propNames);

        if (propNames.length == 1) {
            checkSortPropName(propNames[0]);
            return QueryUtil.terminateLineComment(propNames[0]);
        }

        if (propNames.length == 2) {
            final String first = propNames[0];
            final String second = propNames[1];
            checkSortPropName(first);
            checkSortPropName(second);
            if (sameSortKey(first, second)) {
                throw new IllegalArgumentException("Duplicate property name: " + second);
            }
            return QueryUtil.terminateLineComment(first) + COMMA_SPACE + QueryUtil.terminateLineComment(second);
        }

        return joinSortKeys(Arrays.asList(propNames), Strings.EMPTY);
    }

    /**
     * Creates a comma-separated string of property names from a collection for use in ORDER BY or GROUP BY clauses,
     * validating and rendering in one traversal without an intermediate array copy.
     *
     * @param propNames the property names, in iteration order
     * @return a comma-separated string of property names suitable for use in a sort/grouping clause
     * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields no elements when iterated,
     *                                  or a name is not a valid sort key or is repeated (see {@link #createSortSpec(String...)})
     */
    protected static String createSortSpec(final Collection<String> propNames) {
        return joinSortKeys(propNames, Strings.EMPTY);
    }

    /** Validates the names and joins them with {@code ", "}, appending {@code suffix} (empty, or a space and a direction) to each. */
    private static String joinSortKeys(final Collection<String> propNames, final String suffix) {
        N.checkArgNotEmpty(propNames, cs.propNames);

        // A live collection can change size. Let the iterator determine whether a separator is needed.
        final Iterator<String> it = propNames.iterator();

        if (!it.hasNext()) {
            throw new IllegalArgumentException(cs.propNames + " must not be empty");
        }

        final String first = it.next();
        checkSortPropName(first);

        if (!it.hasNext()) {
            return QueryUtil.terminateLineComment(first).concat(suffix);
        }

        final String second = it.next();
        checkSortPropName(second);
        final String firstKey = sortKey(first);
        final String secondKey = sortKey(second);
        if (firstKey.equals(secondKey)) {
            throw new IllegalArgumentException("Duplicate property name: " + second);
        }

        if (!it.hasNext()) {
            return QueryUtil.terminateLineComment(first) + suffix + COMMA_SPACE + QueryUtil.terminateLineComment(second) + suffix;
        }

        final int countHint = nameCountHint(propNames);
        final StringBuilder sb = new StringBuilder(safeCapacity(countHint, 16 + suffix.length(), 64));
        final Set<String> seen = N.newHashSet(countHint);
        seen.add(firstKey);
        seen.add(secondKey);
        sb.append(QueryUtil.terminateLineComment(first)).append(suffix).append(COMMA_SPACE).append(QueryUtil.terminateLineComment(second)).append(suffix);

        do {
            final String next = it.next();
            checkDistinctPropName(seen, next);
            sb.append(COMMA_SPACE).append(QueryUtil.terminateLineComment(next)).append(suffix);
        } while (it.hasNext());

        return sb.toString();
    }

    /**
     * Creates a sort expression for a single property with the given direction,
     * for use in ORDER BY or GROUP BY clauses.
     * This is an internal helper method used by {@link OrderBy} and {@link GroupBy} constructors.
     *
     * <p>This method is protected and not intended for direct use by application code.
     * Use the public {@link OrderBy} or {@link GroupBy} constructors instead.</p>
     *
     * @param propName the property name
     * @param direction the sort direction (must not be {@code null})
     * @return a string of the form {@code "propName direction"} suitable for a sort/grouping clause
     * @throws IllegalArgumentException if {@code propName} is not a valid sort key (see {@link #createSortSpec(String...)}),
     *                                  or {@code direction} is {@code null}
     */
    protected static String createSortSpec(final String propName, final SortDirection direction) {
        checkSortPropName(propName);

        if (direction == null) {
            throw new IllegalArgumentException("direction must not be null");
        }
        return QueryUtil.terminateLineComment(propName) + SPACE + direction;
    }

    /**
     * Creates a sort expression for multiple properties, all using the same direction,
     * for use in ORDER BY or GROUP BY clauses.
     * This is an internal helper method used by {@link OrderBy} and {@link GroupBy} constructors.
     * Property names are validated and rendered in one traversal, so rendering uses exactly the
     * validated snapshot even when the supplied collection is live.
     *
     * <p>This method is protected and not intended for direct use by application code.
     * Use the public {@link OrderBy} or {@link GroupBy} constructors instead.</p>
     *
     * @param propNames the property names, in iteration order
     * @param direction the sort direction to apply to all properties (must not be {@code null})
     * @return a comma-separated string of {@code "propName direction"} entries
     * @throws IllegalArgumentException if {@code propNames} is {@code null}, empty, or yields no elements when iterated,
     *                                  a name is not a valid sort key or is repeated (see {@link #createSortSpec(String...)}),
     *                                  or {@code direction} is {@code null}
     */
    protected static String createSortSpec(final Collection<String> propNames, final SortDirection direction) {
        final String spec = joinSortKeys(propNames, SPACE + direction);

        // Checked last so that an invalid name is reported first, as in the single-name overload.
        if (direction == null) {
            throw new IllegalArgumentException("direction must not be null");
        }

        return spec;
    }

    /**
     * Creates a sort expression from a map of property names to their individual sort directions,
     * for use in ORDER BY or GROUP BY clauses.
     * This is an internal helper method used by {@link OrderBy} and {@link GroupBy} constructors.
     *
     * <p>Entries are consumed once in iteration order. Use a {@link java.util.LinkedHashMap} to
     * preserve the desired column order in a public {@link OrderBy} or {@link GroupBy} constructor.</p>
     *
     * @param orders map of property names to their sort directions
     * @return a comma-separated string of {@code "propName direction"} entries in map iteration order
     * @throws IllegalArgumentException if {@code orders} is {@code null}, empty, yields no entries when iterated, or contains a {@code null} entry
     *                                  or direction, or a key is not a valid sort key (see {@link #createSortSpec(String...)}) or names the
     *                                  same property as another key (such as {@code "a"} and {@code " a"})
     */
    protected static String createSortSpec(final Map<String, SortDirection> orders) {
        return createSortSpec(orders, cs.orders);
    }

    static String createSortSpec(final Map<String, SortDirection> orders, final String argName) {
        N.checkArgNotNull(orders, argName);

        // AbstractMap can obtain a new entry view for both isEmpty() and size(). Grow from a small
        // buffer and let the single iteration determine the actual columns and whether any exist.
        final StringBuilder sb = new StringBuilder(32);
        String first = null;
        Set<String> seen = null; // allocated only once a second key arrives

        for (final Map.Entry<String, SortDirection> entry : orders.entrySet()) {
            N.checkArgNotNull(entry, cs.entry);

            final String propName = entry.getKey();
            final SortDirection direction = entry.getValue();

            checkSortEntry(propName, direction);

            // Map keys are distinct, but "a" and " a" are different keys naming the same column: reject them like the
            // list overloads do.
            if (first == null) {
                first = propName;
            } else {
                if (seen == null) {
                    seen = N.newHashSet();
                    seen.add(sortKey(first));
                }
                if (!seen.add(sortKey(propName))) {
                    throw new IllegalArgumentException("Duplicate property name: " + propName);
                }
            }

            if (!sb.isEmpty()) {
                sb.append(COMMA_SPACE);
            }

            sb.append(QueryUtil.terminateLineComment(propName));
            sb.append(SPACE);
            sb.append(direction);
        }

        if (sb.isEmpty()) {
            throw new IllegalArgumentException(argName + " must not be empty");
        }

        return sb.toString();
    }

    /**
     * Tests whether an expression literal is "empty": {@code null}, or blank or containing only SQL
     * comments and whitespace, so tokenization produces no operand. Used by the predicate classifier
     * and the {@link SqlExpression} helpers.
     * A leading {@code #name} or {@code ##name} is ambiguous without a dialect and is retained
     * because it can reference a SQL Server temporary table; the SQL Server query builders render it
     * verbatim, while other dialects reject it when rendering. A {@code #name} that follows a comment
     * is not retained, because SQL Server builders reject a temporary-table expression containing a
     * comment token.
     *
     * @param literal the expression literal to test (may be {@code null})
     * @return {@code true} if {@code literal} is {@code null}, blank, or comment-only
     */
    static boolean isEmptyLiteral(final String literal) {
        if (literal == null || literal.isEmpty()) {
            return true;
        }

        // Fast path for ordinary identifier/number/wildcard starts: none can open a SQL comment or whitespace run.
        final char first = literal.charAt(0);
        if ((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z') || (first >= '0' && first <= '9') || first == '_' || first == '*') {
            return false;
        }

        return !QueryUtil.startsWithTemporaryTableName(literal) && !QueryUtil.hasSqlTokenOutsideComments(literal);
    }

    /** Avoid a second scan when the predicate classifier has already found an ordinary token. */
    private static boolean isEmptyLiteral(final String literal, final String rawFirstToken) {
        if (rawFirstToken.isEmpty()) {
            return !QueryUtil.startsWithTemporaryTableName(literal);
        }

        // nextToken skips comments but can return Unicode spaces or control characters as a token.
        return isBlankOrControlOrSpace(rawFirstToken) && isEmptyLiteral(literal);
    }

    static boolean isBlankOrControlOrSpace(final String text) {
        return QueryUtil.isBlankOrControlOrSpaceOnly(text);
    }

    /** {@link #sqlFragmentProblem(String)}: the fragment is {@code null}, empty, or only whitespace/control characters. */
    static final int BLANK_SQL_FRAGMENT = 1;

    /** {@link #sqlFragmentProblem(String)}: the fragment consists only of SQL comments (see {@link #isEmptyLiteral(String)}). */
    static final int COMMENT_ONLY_SQL_FRAGMENT = 2;

    /**
     * {@link #sqlFragmentProblem(String)}: the fragment contains an unterminated block comment, or a MyBatis marker that
     * {@link QueryUtil#hasUnterminatedBlockComment(String)} rejects (see {@link #unterminatedBlockCommentDefect(String)}).
     */
    static final int UNTERMINATED_COMMENT_SQL_FRAGMENT = 3;

    /**
     * Names the defect of text that {@link QueryUtil#hasUnterminatedBlockComment(String)} rejected, for a
     * "must not contain ..." message. That check also rejects a MyBatis <code>#{...}</code> marker whose body could open or
     * close a quote or comment ({@code a = #{b,jdbcTypeName='} AND c = 1 -- '}) and an escaped <code>\#{</code>
     * ({@link QueryUtil#hasAmbiguousMyBatisMarker(String)}, run first under the same readings), so text holding such a
     * marker failed on it and is reported with the query builders' and {@code DynamicQuery}'s wording
     * ({@link QueryUtil#ambiguousMyBatisMarkerDefect()}). Predicate classification also rejects a MySQL executable comment
     * whose body opens a quote or comment ({@link QueryUtil#hasExecutableCommentHidingDelimiter(String)}), which is named
     * when the text has no open block comment; any other text failed on a block comment.
     *
     * @param text the rejected text
     * @return the defect, starting with an article
     */
    static String unterminatedBlockCommentDefect(final String text) {
        if (text != null && text.contains("#{") && QueryUtil.hasAmbiguousMyBatisMarker(text)) {
            return QueryUtil.ambiguousMyBatisMarkerDefect();
        }

        if (text != null && text.indexOf('!') >= 0 && !QueryUtil.hasUnterminatedBlockComment(text) && QueryUtil.hasExecutableCommentHidingDelimiter(text)) {
            return QueryUtil.executableCommentHidingDelimiterDefect();
        }

        return "an unterminated block comment";
    }

    /**
     * Classifies a raw SQL fragment that is emitted verbatim (an expression, a function argument), running the
     * blank, comment-only and unterminated-block-comment checks in that order. Callers build their own message from the
     * result, so nothing is allocated for a valid fragment.
     *
     * @param fragment the fragment to check; may be {@code null}
     * @return {@code 0} if the fragment is valid, otherwise {@link #BLANK_SQL_FRAGMENT}, {@link #COMMENT_ONLY_SQL_FRAGMENT},
     *         or {@link #UNTERMINATED_COMMENT_SQL_FRAGMENT}
     */
    static int sqlFragmentProblem(final String fragment) {
        if (isBlankOrControlOrSpace(fragment)) {
            return BLANK_SQL_FRAGMENT;
        }

        if (isEmptyLiteral(fragment)) {
            return QueryUtil.hasUnterminatedBlockComment(fragment) ? UNTERMINATED_COMMENT_SQL_FRAGMENT : COMMENT_ONLY_SQL_FRAGMENT;
        }

        return QueryUtil.hasUnterminatedBlockComment(fragment) ? UNTERMINATED_COMMENT_SQL_FRAGMENT : 0;
    }

    /**
     * Validates that the given condition is a valid operand for composable operations (AND, OR, NOT, XOR).
     * Conditions that are or recursively contain a {@link Criteria}, a standalone {@link SubQuery}, a SQL clause (WHERE, ORDER BY, etc.), an
     * {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison
     * wrapping one, such as {@code a = ANY (subquery)}, is accepted), a {@link SqlExpression} with no SQL tokens, an unterminated block comment,
     * an ambiguous MyBatis {@code #{...}} marker (or escaped <code>\#{</code>), or a MySQL executable comment hiding a delimiter, a cyclic condition tree,
     * or a {@code null} operator
     * (including a {@code null} {@code cond}) cannot participate in logical composition. An empty
     * {@link Junction} is accepted: it composes through its Boolean identity ({@code 1 = 1} / {@code 1 = 0}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Valid operand - comparison condition
     * Condition eq = Filters.equal("status", "active");
     * validateComposableOperand(eq, "and");   // Returns eq
     *
     * // Invalid operand - throws IllegalArgumentException
     * Condition where = new Where(eq);
     * validateComposableOperand(where, "and");   // Throws IllegalArgumentException
     * }</pre>
     *
     * @param cond the condition to validate; may be {@code null} (will trigger the exception)
     * @param methodName the name of the composable method being called (for error messages)
     * @return {@code cond} unchanged, after validation succeeds
     * @throws IllegalArgumentException if {@code cond} is {@code null}, is a cyclic condition tree, or is or recursively contains a condition
     *                                  with a {@code null} operator, a {@link Criteria}, a standalone {@link SubQuery}, a SQL clause, an
     *                                  {@code ON}/{@code USING} connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand
     *                                  (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
     *                                  or a {@link SqlExpression} with no SQL tokens, an unterminated block comment, an ambiguous MyBatis
     *                                  {@code #{...}} marker (or escaped <code>\#{</code>), or a MySQL executable comment hiding a delimiter
     */
    protected static Condition validateComposableOperand(final Condition cond, final String methodName) {
        N.checkArgNotNull(cond, cs.condition);

        if (containsNonPredicateComponent(cond)) {
            throw new IllegalArgumentException("Condition " + describeForMessage(cond) + " cannot be used in composable method '" + methodName + "'");
        }

        return cond;
    }

    /**
     * Describes a rejected condition for an exception message: its type name, the text of a {@link SqlExpression}, and
     * its operator. SubQuery, Criteria and SqlExpression normally carry the {@link Operator#EMPTY} operator, which would
     * render as an unhelpful {@code "operator ''"}, so an empty operator is omitted.
     *
     * @param cond the condition to describe (must not be {@code null})
     * @return a short description such as {@code Equal with operator '='}, {@code SubQuery}, or {@code SqlExpression "..."}
     */
    static String describeForMessage(final Condition cond) {
        final String type = cond instanceof final SqlExpression expr ? typeName(cond) + " \"" + expr.literal() + "\"" : typeName(cond);
        final Operator operator = cond.operator();

        if (operator == null) {
            return type + " with a null operator";
        }

        return operator == Operator.EMPTY ? type : type + " with operator '" + operator + "'";
    }

    /**
     * Validates that the given property name is non-{@code null}, non-empty, not blank or control/space-only,
     * does not consist solely of SQL comments (while preserving a leading SQL Server {@code #name}/{@code ##name}
     * temporary-table reference), and does not contain an unterminated {@code /*} block comment or an ambiguous
     * MyBatis {@code #{...}} marker (or escaped <code>\#{</code>). Used by subclass
     * constructors, sort/grouping helpers and the {@code Filters} factories to reject invalid property/column names
     * consistently, with the same messages.
     *
     * <p>This method is for library-internal use only; it is public solely so that the {@code Filters} factories in
     * another package can share it. It is not part of the supported API and may change without notice.</p>
     *
     * @param propName the property name to validate
     * @throws IllegalArgumentException if {@code propName} is {@code null}, empty, blank, comment-only, or contains an
     *         unterminated block comment or an ambiguous MyBatis {@code #{...}} marker (or escaped <code>\#{</code>)
     */
    @Internal
    public static void checkPropName(final String propName) {
        if (isBlankOrControlOrSpace(propName)) {
            throw new IllegalArgumentException("Property name must not be null, empty, or blank");
        }

        if (isEmptyLiteral(propName)) {
            if (QueryUtil.hasUnterminatedBlockComment(propName)) {
                throw new IllegalArgumentException("Property name must not contain " + unterminatedBlockCommentDefect(propName) + ": \"" + propName + "\"");
            }
            throw new IllegalArgumentException("Property name must not consist only of SQL comments: \"" + propName + "\"");
        }

        if (QueryUtil.hasUnterminatedBlockComment(propName)) {
            throw new IllegalArgumentException("Property name must not contain " + unterminatedBlockCommentDefect(propName) + ": \"" + propName + "\"");
        }
    }

    /**
     * Validates the operator of a value-list or subquery membership condition ({@link AbstractIn},
     * {@link AbstractInSubQuery}).
     *
     * @param operator the membership operator to validate
     * @return {@code operator}, unchanged
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is neither {@link Operator#IN} nor {@link Operator#NOT_IN}
     */
    static Operator validateMembershipOperator(final Operator operator) {
        N.checkArgNotNull(operator, cs.operator);

        if (operator != Operator.IN && operator != Operator.NOT_IN) {
            throw new IllegalArgumentException("Only IN and NOT_IN are supported: " + operator);
        }

        return operator;
    }

    /**
     * Checks whether every scalar value or tuple cell contributes one ordinary binding
     * without a nested condition or defensive copy. Only exact built-in conditions can
     * guarantee that the values accessor exposes the data inspected at construction.
     * Tuple rows still require flattening in row order.
     *
     * @param condition the membership condition
     * @return {@code true} if the builder can skip scanning individual values for nested conditions
     */
    @Internal
    public static boolean hasPlainMembershipValues(final Condition condition) {
        if (condition instanceof final AbstractIn in) {
            return (in.getClass() == In.class || in.getClass() == NotIn.class) && in.hasPlainValues();
        }

        return condition instanceof final Binary binary && binary.hasPlainMembershipList();
    }

    /** Writes common IN-list literals directly into the output buffer without a temporary string for each element. */
    static void appendMembershipLiteral(final StringBuilder sb, final Object value, final NamingPolicy namingPolicy) {
        if (value instanceof final Integer number) {
            sb.append(number.intValue());
        } else if (value instanceof final Long number) {
            sb.append(number.longValue());
        } else if (value instanceof Short || value instanceof Byte) {
            sb.append(((Number) value).intValue());
        } else if (value instanceof final String text) {
            sb.append(SK._SINGLE_QUOTE);
            int start = 0;
            for (int quote = text.indexOf(SK._SINGLE_QUOTE); quote >= 0; quote = text.indexOf(SK._SINGLE_QUOTE, start)) {
                sb.append(text, start, quote + 1).append(SK._SINGLE_QUOTE);
                start = quote + 1;
            }
            sb.append(text, start, text.length()).append(SK._SINGLE_QUOTE);
        } else {
            // Preserve finite-number checks, custom Number validation and nested condition rendering.
            sb.append(formatParameter(value, namingPolicy));
        }
    }

    /**
     * Appends membership bindings in encounter order. A subclass of {@link Binary} can report a membership operator
     * for an ordinary collection, so the constructor may never have examined the elements.
     */
    static void appendMembershipParameters(final List<Object> out, final Collection<?> values) {
        for (final Object value : values) {
            if (value instanceof final Condition condition) {
                appendParametersOf(condition, out);
            } else {
                out.add(snapshotMutableValue(value));
            }
        }
    }

    /** An owned array and the results of validating its elements in a single pass. */
    record NormalizedMembership(Object[] values, boolean copyValuesOnRead, boolean hasExpression, boolean rebuildParametersPerCall) {
    }

    // Callers supply a private array (toArray() or clone()). Validation can invoke user code
    // that modifies the original list or array. Only the owned snapshot is checked and stored.
    final NormalizedMembership normalizeMembershipValues(final Object[] rawSnapshot, final Operator op, final String argumentName) {
        N.checkArgNotEmpty(rawSnapshot, argumentName);
        // Widen covariant arrays returned by Collection.toArray() so storing a base-class Date/Calendar clone cannot throw ArrayStoreException.
        final Object[] snapshot = rawSnapshot.getClass() == Object[].class ? rawSnapshot : Arrays.copyOf(rawSnapshot, rawSnapshot.length, Object[].class);
        boolean hasMutable = false;
        boolean hasPlainExpression = false;
        boolean hasDynamicCondition = false;

        for (int i = 0; i < snapshot.length; i++) {
            final Object value = snapshot[i];
            if (value == null) {
                if (cs.propValue.equals(argumentName)) {
                    throw new IllegalArgumentException(argumentName + "[" + i + "] must not be null for " + op);
                }
                throw new IllegalArgumentException(argumentName + " must not contain null elements; null found at index " + i);
            }

            validateNonQuantifiedValueOperand(value, argumentName, i);

            if (isSnapshotMutableValue(value)) {
                hasMutable = true;
                snapshot[i] = snapshotOperand(value);
            } else if (value instanceof SqlExpression) {
                // SqlExpression.parameters() is final, so every expression (subclasses included) is parameterless.
                hasPlainExpression = true;
            } else if (value instanceof Condition) {
                hasDynamicCondition = true;
            }
        }

        return new NormalizedMembership(snapshot, hasMutable, hasPlainExpression, hasMutable || hasDynamicCondition);
    }

    /**
     * Defensively copies the compared property names of a membership condition ({@link AbstractIn},
     * {@link AbstractInSubQuery}) and validates that the collection is non-{@code null} and non-empty and that
     * every element passes {@link #checkPropName(String)}.
     *
     * @param propNames the property names to copy and validate
     * @return a private copy of {@code propNames} in iteration order, for use behind an immutable view
     * @throws IllegalArgumentException if {@code propNames} is {@code null} or empty, or if any element is
     *         {@code null}, empty, blank, comment-only, or contains an unterminated block comment
     */
    static List<String> copyAndValidateMembershipPropNames(final Collection<String> propNames) {
        N.checkArgNotNull(propNames, cs.propNames);

        final List<String> copy = new ArrayList<>(nameCountHint(propNames));
        for (final String propName : propNames) {
            checkPropName(propName);
            copy.add(propName);
        }

        N.checkArgNotEmpty(copy, cs.propNames);
        return copy;
    }

    /**
     * Validates one property name of a sort or grouping specification, as described by {@link #createSortSpec(String...)}.
     * Rejecting an empty comma-separated item keeps an appended {@link SortDirection} from masking it as {@code "a, DESC"}.
     */
    private static void checkSortPropName(final String propName) {
        // One bare word is always a valid sort key, even one spelled like a clause keyword (see isBareSortKey).
        if (propName != null && SqlExpression.isSimpleIdentifier(propName)) {
            return;
        }

        checkPropName(propName);

        // Align string/collection/map sort constructors with OrderBy(Condition)/GroupBy(Condition) and all
        // dialect builders: reject multi-token clause prefixes ("ORDER BY id", "WHERE x = 1", "LIMIT 10")
        // and MySQL executable comments hiding delimiters, while keeping bare keyword-named columns ("where", "offset").
        final int classification = classifySqlLiteral(propName, ExpressionPosition.SORT_KEY, null);
        if (classification == SQL_EXPR_UNTERMINATED_BLOCK_COMMENT) {
            throw new IllegalArgumentException("Property name must not contain " + unterminatedBlockCommentDefect(propName) + ": \"" + propName + "\"");
        }
        if (classification != SQL_EXPR_VALID) {
            throw new IllegalArgumentException("Sort or grouping property name must not be a SQL clause or join connector: \"" + propName + "\"");
        }
    }

    /**
     * Validates one property and direction pair of a sort specification.
     *
     * @param propName the property name
     * @param direction the direction associated with the property
     * @throws IllegalArgumentException if {@code propName} is not a valid sort key (see {@link #createSortSpec(String...)}),
     *                                  or if {@code direction} is {@code null}
     */
    static void checkSortEntry(final String propName, final SortDirection direction) {
        checkSortPropName(propName);

        if (direction == null) {
            throw new IllegalArgumentException("SortDirection for '" + propName + "' must not be null");
        }
    }

    /**
     * Validates a property name of a sort/grouping list and records it in {@code seen}. Every
     * {@code createSortSpec} overload rejects a repeated key the same way, by its {@code sortKey}
     * (the pair/triple forms compare their keys directly, and the {@code Map} form rejects distinct keys such as
     * {@code "a"} and {@code " a"} that are equal after trimming).
     *
     * @param seen the names accepted so far
     * @param propName the property name
     * @throws IllegalArgumentException if {@code propName} is not a valid sort key (see {@link #createSortSpec(String...)}) or is already in {@code seen}
     */
    private static void checkDistinctPropName(final Set<String> seen, final String propName) {
        checkSortPropName(propName);

        if (!seen.add(sortKey(propName))) {
            throw new IllegalArgumentException("Duplicate property name: " + propName);
        }
    }

    /**
     * The identity of a sort/grouping key for the duplicate check: the name without surrounding whitespace / control
     * padding ({@code "a"} and {@code " a"} name the same column), compared case-sensitively.
     */
    private static String sortKey(final String propName) {
        return QueryUtil.stripControlAndSpacePadding(propName);
    }

    private static boolean sameSortKey(final String propName1, final String propName2) {
        return sortKey(propName1).equals(sortKey(propName2));
    }

    /**
     * Validates two distinct property/direction pairs in signature order and formats them as a comma-separated
     * sort specification without allocating an intermediate map or varargs array.
     *
     * @param propName1 the first property name
     * @param direction1 the first sort direction
     * @param propName2 the second property name
     * @param direction2 the second sort direction
     * @return the formatted sort specification {@code "propName1 direction1, propName2 direction2"}
     * @throws IllegalArgumentException if either property name is invalid, either direction is {@code null}, or both property names are
     *                                  equal once surrounding whitespace / control padding is ignored ({@code "a"} and {@code " a"})
     */
    static String createSortSpec(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2) {
        checkSortEntry(propName1, direction1);
        checkSortEntry(propName2, direction2);

        if (sameSortKey(propName1, propName2)) {
            throw new IllegalArgumentException("Duplicate property name: " + propName2);
        }

        return QueryUtil.terminateLineComment(propName1) + SPACE + direction1 + COMMA_SPACE + QueryUtil.terminateLineComment(propName2) + SPACE + direction2;
    }

    /**
     * Validates three distinct property/direction pairs in signature order and formats them as a comma-separated
     * sort specification without allocating an intermediate map or varargs array.
     *
     * @param propName1 the first property name
     * @param direction1 the first sort direction
     * @param propName2 the second property name
     * @param direction2 the second sort direction
     * @param propName3 the third property name
     * @param direction3 the third sort direction
     * @return the formatted sort specification {@code "propName1 direction1, propName2 direction2, propName3 direction3"}
     * @throws IllegalArgumentException if any property name is invalid, any direction is {@code null}, or any two property names are
     *                                  equal once surrounding whitespace / control padding is ignored ({@code "a"} and {@code " a"})
     */
    static String createSortSpec(final String propName1, final SortDirection direction1, final String propName2, final SortDirection direction2,
            final String propName3, final SortDirection direction3) {
        checkSortEntry(propName1, direction1);
        checkSortEntry(propName2, direction2);

        if (sameSortKey(propName1, propName2)) {
            throw new IllegalArgumentException("Duplicate property name: " + propName2);
        }

        checkSortEntry(propName3, direction3);

        if (sameSortKey(propName1, propName3) || sameSortKey(propName2, propName3)) {
            throw new IllegalArgumentException("Duplicate property name: " + propName3);
        }

        return QueryUtil.terminateLineComment(propName1) + SPACE + direction1 + COMMA_SPACE + QueryUtil.terminateLineComment(propName2) + SPACE + direction2
                + COMMA_SPACE + QueryUtil.terminateLineComment(propName3) + SPACE + direction3;
    }

    /**
     * Returns the operator for this condition.
     * The operator defines the type of operation (e.g., EQUAL, GREATER_THAN, AND, OR).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Equal eq = new Equal("status", "active");
     * Operator op1 = eq.operator();   // Operator.EQUAL
     *
     * GreaterThan gt = new GreaterThan("age", 18);
     * Operator op2 = gt.operator();   // Operator.GREATER_THAN
     * }</pre>
     *
     * @return the operator for this condition
     */
    @Override
    public Operator operator() {
        return operator;
    }

    /**
     * Returns a SQL representation of this condition using the default naming policy.
     * This method delegates to {@link #toSql(NamingPolicy)} with {@link NamingPolicy#NO_CHANGE}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Equal eq = new Equal("name", "John");
     * String s1 = eq.toString();   // "name = 'John'"
     *
     * // Binary rendering (inherited by Equal): a null value with = renders as IS NULL
     * Equal nullEq = new Equal("deletedAt", (Object) null);
     * String s2 = nullEq.toString();   // "deletedAt IS NULL"
     * }</pre>
     *
     * @return a SQL representation of this condition
     * @throws IllegalArgumentException if rendering this condition rejects a non-finite number, an invalid
     *         numeric literal, or a structured subquery with an invalid entity class
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Override
    public String toString() {
        return toSql(NamingPolicy.NO_CHANGE);
    }

}
