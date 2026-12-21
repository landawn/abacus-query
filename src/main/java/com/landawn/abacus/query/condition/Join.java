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

import static com.landawn.abacus.util.SK._SPACE;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.function.IntPredicate;
import java.util.function.UnaryOperator;

import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.SqlParser;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.Strings;

/**
 * A SQL join with one or more table references and an optional join condition.
 * Only {@link CrossJoin} and {@link NaturalJoin} omit the condition. Other joins accept
 * {@link On}, {@link Using}, or a predicate that the renderer prefixes with {@code ON}.
 *
 * <p>Supply the table reference and the condition separately. For example, pass
 * {@code "orders o"} and {@code new On("o.user_id", "u.id")}. A top-level {@code ON} or
 * {@code USING} in a table reference would introduce a second connector and is rejected.
 * Parenthesize a nested join to keep its connector within the table reference.</p>
 *
 * <p>Multiple table references form one parenthesized {@code CROSS JOIN} group.
 * The join condition applies to the entire group.</p>
 * 
 * <p>This class is typically not used directly. Instead, use one of its subclasses:
 * <ul>
 *   <li>{@link InnerJoin} - Returns only matching rows from both tables</li>
 *   <li>{@link LeftJoin} - Returns all rows from the left table and matching rows from the right</li>
 *   <li>{@link RightJoin} - Returns all rows from the right table and matching rows from the left</li>
 *   <li>{@link FullJoin} - Returns all rows from both tables</li>
 *   <li>{@link CrossJoin} - Returns the Cartesian product of rows from both tables</li>
 *   <li>{@link NaturalJoin} - Automatically joins on all columns with identical names</li>
 * </ul>
 * 
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Unconditional join: only CrossJoin and NaturalJoin can be built without a predicate
 * Join cross = new CrossJoin("orders");
 * // SQL: CROSS JOIN orders
 *
 * // Join with ON condition using On class
 * Join joinWithCondition = new Join("orders o",
 *     new On("customers.id", "o.customer_id"));
 * // SQL: JOIN orders o ON customers.id = o.customer_id
 *
 * // Join with SqlExpression for custom conditions
 * Join exprJoin = new Join("orders o",
 *     Filters.expr("customers.id = o.customer_id"));
 * // SQL: JOIN orders o ON customers.id = o.customer_id
 *
 * // Join multiple tables
 * Join multiJoin = new Join(Arrays.asList("orders o", "order_items oi"),
 *     new On("o.id", "oi.order_id"));
 * // SQL: JOIN (orders o CROSS JOIN order_items oi) ON o.id = oi.order_id
 * }</pre>
 * 
 * @see InnerJoin
 * @see LeftJoin
 * @see RightJoin
 * @see FullJoin
 * @see CrossJoin
 * @see NaturalJoin
 * @see On
 * @see Using
 * @see AbstractCondition
 */
public class Join extends AbstractCondition {

    private final List<String> joinEntities;

    private final Condition condition;

    /** Lazily memoized immutable view of {@link #joinEntities} (performance only). */
    private transient ImmutableList<String> cachedJoinEntitiesView;

    /**
     * {@code true} only for instances created through a validated constructor; {@code false} for uninitialized or
     * Kryo-deserialized instances so fast paths never skip validation on tampered deserialized fields.
     */
    private transient final boolean validatedState;

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized Join instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    Join() {
        joinEntities = null;
        condition = null;
        validatedState = false;
    }

    /**
     * Creates a JOIN clause with the specified operator and table or entity, without a join condition.
     * This protected constructor is used by subclasses to specify the join type while reusing the
     * common join logic. Only {@link Operator#CROSS_JOIN} and {@link Operator#NATURAL_JOIN} can be
     * built without a predicate; every other JOIN operator rejects the missing condition.
     *
     * @param operator the join operator; only {@link Operator#CROSS_JOIN} or {@link Operator#NATURAL_JOIN} succeeds here
     * @param joinEntity the table or entity to join with. Can include alias (e.g., "orders o").
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is not a JOIN operator; if {@code joinEntity} is
     *                                  {@code null}, empty, blank, or comment-only, contains an unterminated block comment, or contains a top-level {@code ON}/{@code USING} connector; or if {@code operator} is any JOIN operator other than
     *                                  {@link Operator#CROSS_JOIN} or {@link Operator#NATURAL_JOIN} (those require a non-{@code null}
     *                                  {@code ON}/{@code USING} predicate)
     */
    protected Join(final Operator operator, final String joinEntity) {
        this(operator, joinEntity, null);
    }

    /**
     * Creates a JOIN clause with a condition.
     * Uses the default JOIN operator with a join condition. This specifies how
     * the tables are related and which rows should be combined.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Join with ON condition
     * Join orderJoin = new Join("orders o",
     *     new On("customers.id", "o.customer_id"));
     * // SQL: JOIN orders o ON customers.id = o.customer_id
     *
     * // Join with SqlExpression for custom condition
     * Join exprJoin = new Join("orders o",
     *     Filters.expr("customers.id = o.customer_id"));
     * // SQL: JOIN orders o ON customers.id = o.customer_id
     *
     * // Join with complex condition using And
     * // Note: an And/Or that wraps an On/Using instance is rejected; combine plain
     * // predicates with Filters.expr instead.
     * Join complexJoin = new Join("products p",
     *     new And(
     *         Filters.expr("categories.id = p.category_id"),
     *         Filters.equal("p.active", true)
     *     ));
     * // SQL: JOIN products p ON ((categories.id = p.category_id) AND (p.active = true))
     * // Note: And wraps each child in parentheses and the whole junction in outer parentheses
     * }</pre>
     *
     * @param joinEntity the table or entity to join with. Can include alias (e.g., "orders o").
     * @param joinCondition the join condition; must not be {@code null}. A plain predicate is rendered with an {@code ON} prefix; an explicit
     *            {@link On} or {@code @Beta} {@link Using} supplies its own keyword.
     * @throws IllegalArgumentException if {@code joinEntity} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment, or contains a top-level {@code ON}/{@code USING} connector; if {@code joinCondition} is {@code null};
     *                                  or if {@code joinCondition} is or contains a
     *                                  {@link Criteria}, a null operator, a SQL clause, an {@link SqlExpression} whose text begins with
     *                                  {@code ON} or {@code USING}, a nested ON/USING connector, an {@code ANY}/{@code ALL}/{@code SOME}
     *                                  quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
     */
    public Join(final String joinEntity, final Condition joinCondition) {
        this(Operator.JOIN, joinEntity, joinCondition);
    }

    /**
     * Creates a JOIN clause with the specified operator, table or entity, and condition.
     * This protected constructor is used by subclasses to create specific join types
     * with conditions.
     * 
     * <p><b>Usage Example (subclass pattern):</b></p>
     * <pre>{@code
     * // Used internally by LeftJoin
     * public class LeftJoin extends Join {
     *     public LeftJoin(String joinEntity, Condition joinCondition) {
     *         super(Operator.LEFT_JOIN, joinEntity, joinCondition);
     *     }
     * }
     * }</pre>
     *
     * @param operator the join operator
     * @param joinEntity the table or entity to join with. Can include alias (e.g., "orders o").
     * @param joinCondition the join condition. A plain predicate is rendered with an {@code ON} prefix; an explicit
     *            {@link On} or {@code @Beta} {@link Using} supplies its own keyword. Must be {@code null} for
     *            {@link Operator#CROSS_JOIN}/{@link Operator#NATURAL_JOIN} and non-{@code null} for every other JOIN operator.
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is not a JOIN operator; if {@code joinEntity} is {@code null}, empty, blank, or comment-only, contains an unterminated block comment, or contains a top-level {@code ON}/{@code USING} connector;
     *                                  if {@code operator} is {@link Operator#CROSS_JOIN} or {@link Operator#NATURAL_JOIN} and
     *                                  {@code joinCondition} is non-{@code null}; if {@code operator} is any other JOIN operator and
     *                                  {@code joinCondition} is {@code null}; or if {@code joinCondition} is or contains a
     *                                  {@link Criteria}, a null operator, a SQL clause, an {@link SqlExpression} whose text begins with
     *                                  {@code ON} or {@code USING}, a nested ON/USING connector, an {@code ANY}/{@code ALL}/{@code SOME}
     *                                  quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
     */
    protected Join(final Operator operator, final String joinEntity, final Condition joinCondition) {
        super(operator);

        validateJoinOperator(operator);

        // Validate the entity before the condition policy so that a null/blank entity is reported as such
        // rather than as a missing (or unexpected) join predicate.
        checkJoinFragment(joinEntity, "joinEntity");
        validateJoinConditionPolicy(operator, joinCondition);
        final Condition validatedJoinCondition = validateJoinCondition(joinCondition);
        checkNoTopLevelJoinConnector(joinEntity, "joinEntity");

        this.joinEntities = Collections.singletonList(joinEntity);
        this.condition = validatedJoinCondition;
        this.validatedState = true;
    }

    /** Both the table reference and each side of an ON comparison must survive comment removal. */
    static void checkJoinFragment(final String fragment, final String argName) {
        switch (sqlFragmentProblem(fragment)) {
            case BLANK_SQL_FRAGMENT -> throw new IllegalArgumentException(argName + " must not be null, empty, or blank");
            case COMMENT_ONLY_SQL_FRAGMENT -> throw new IllegalArgumentException(argName + " must not consist only of SQL comments: " + fragment);
            case UNTERMINATED_COMMENT_SQL_FRAGMENT -> throw new IllegalArgumentException(
                    argName + " must not contain " + unterminatedBlockCommentDefect(fragment) + ": " + fragment);
            default -> {
                // Valid fragment.
            }
        }
        if (fragment.indexOf('!') >= 0 && QueryUtil.hasExecutableCommentHidingDelimiter(fragment)) {
            throw new IllegalArgumentException(argName + " must not contain " + QueryUtil.executableCommentHidingDelimiterDefect() + ": " + fragment);
        }
    }

    /**
     * Creates a JOIN clause with multiple tables or entities and a condition.
     * Uses the default JOIN operator. This form allows joining multiple tables
     * in a single join clause, though chaining individual joins is often clearer.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Join multiple tables with ON condition
     * List<String> tables = Arrays.asList("orders o", "customers c");
     * Join multiJoin = new Join(tables,
     *     new On("o.customer_id", "c.id"));
     * // SQL: JOIN (orders o CROSS JOIN customers c) ON o.customer_id = c.id
     *
     * // Join multiple tables with a compound condition built from SqlExpressions
     * Join exprMultiJoin = new Join(tables,
     *     new And(
     *         Filters.expr("o.customer_id = c.id"),
     *         Filters.expr("o.status = 'active'")
     *     ));
     * // SQL: JOIN (orders o CROSS JOIN customers c) ON ((o.customer_id = c.id) AND (o.status = 'active'))
     * }</pre>
     *
     * @param joinEntities the collection of tables or entities to join with.
     * @param joinCondition the join condition; must not be {@code null}. A plain predicate is rendered with an {@code ON} prefix; an explicit
     *            {@link On} or {@code @Beta} {@link Using} supplies its own keyword.
     * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, or contains {@code null}, empty, blank, or comment-only elements, an element containing an unterminated block comment, or an element containing a top-level {@code ON}/{@code USING} connector;
     *                                  if {@code joinCondition} is {@code null};
     *                                  or if {@code joinCondition} is or contains a {@link Criteria}, a null operator, a SQL clause,
     *                                  an {@link SqlExpression} whose text begins
     *                                  with {@code ON} or {@code USING}, a nested ON/USING connector, an {@code ANY}/{@code ALL}/{@code SOME}
     *                                  quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
     */
    public Join(final Collection<String> joinEntities, final Condition joinCondition) {
        this(Operator.JOIN, joinEntities, joinCondition);
    }

    /**
     * Creates a JOIN clause with the specified operator, multiple tables or entities, and condition.
     * This protected constructor provides the base implementation for all join operations,
     * allowing subclasses to specify their join type while reusing the common logic.
     * 
     * <p><b>Usage Example (subclass pattern):</b></p>
     * <pre>{@code
     * // Used internally by subclasses
     * public class RightJoin extends Join {
     *     public RightJoin(Collection<String> joinEntities, Condition joinCondition) {
     *         super(Operator.RIGHT_JOIN, joinEntities, joinCondition);
     *     }
     * }
     * }</pre>
     *
     * @param operator the join operator
     * @param joinEntities the collection of tables or entities to join with.
     * @param joinCondition the join condition. A plain predicate is rendered with an {@code ON} prefix; an explicit
     *            {@link On} or {@code @Beta} {@link Using} supplies its own keyword. Must be {@code null} for
     *            {@link Operator#CROSS_JOIN}/{@link Operator#NATURAL_JOIN} and non-{@code null} for every other JOIN operator.
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is not a JOIN operator; if {@code joinEntities} is
     *                                  {@code null} or empty, or contains {@code null}, empty, blank, or comment-only elements, an element containing an unterminated block comment, or an element containing a top-level {@code ON}/{@code USING} connector;
     *                                  if {@code operator} is {@link Operator#CROSS_JOIN} or {@link Operator#NATURAL_JOIN} and
     *                                  {@code joinCondition} is non-{@code null}; if {@code operator} is any other JOIN operator and
     *                                  {@code joinCondition} is {@code null}; or
     *                                  if {@code joinCondition} is or contains a {@link Criteria}, a null operator,
     *                                  a SQL clause, an {@link SqlExpression} whose text begins with {@code ON} or {@code USING},
     *                                  a nested ON/USING connector, an {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery
     *                                  operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted),
     *                                  a standalone {@link SubQuery}, or a {@link SqlExpression} with no SQL tokens or an unterminated block comment
     */
    protected Join(final Operator operator, final Collection<String> joinEntities, final Condition joinCondition) {
        this(operator, joinEntities, joinCondition, Join::validateJoinCondition);
    }

    private Join(final Operator operator, final Collection<String> joinEntities, final Condition joinCondition, final UnaryOperator<Condition> checkCondition) {
        super(operator);

        validateJoinOperator(operator);

        // Validate the entities before the condition policy so that a null/blank entity is reported as such
        // rather than as a missing (or unexpected) join predicate.
        final List<String> validatedJoinEntities = copyAndValidateJoinEntities(joinEntities);
        validateJoinConditionPolicy(operator, joinCondition);
        final Condition validatedJoinCondition = joinCondition == null ? null : checkCondition.apply(joinCondition);

        for (final String validatedJoinEntity : validatedJoinEntities) {
            checkNoTopLevelJoinConnector(validatedJoinEntity, "joinEntity in joinEntities");
        }

        this.joinEntities = validatedJoinEntities;
        this.condition = validatedJoinCondition;
        this.validatedState = true;
    }

    /**
     * Rejects a join entity that carries its own top-level {@code ON}/{@code USING} connector, such as
     * {@code "orders o ON o.user_id = u.id"}: rendered as written, it would put a second connector before this join's
     * own predicate ({@code LEFT JOIN orders o ON a = b ON x = y}), or a connector after a {@code CROSS}/{@code NATURAL}
     * join, which takes none. Checked after the condition policy, so a qualified join without a predicate still reports
     * the missing predicate first.
     *
     * <p>The scan is conservative: the tokenizer skips quoted text and comments, and parenthesized text (a derived table, or
     * a nested join written in parentheses) is not top-level. A SQL Server {@code #temp} name is read as a name rather than
     * as a MySQL hash comment, and a line comment ended by a lone {@code '\r'} ends there, so a connector visible under either
     * reading is rejected, as the query builders reject it for a {@link Criteria} join entity. The body of a MySQL/MariaDB
     * executable comment ({@code /*! ... *}{@code /}, {@code /*M! ... *}{@code /}) is read as SQL too, since those servers run it.</p>
     *
     * @param joinEntity the validated join entity
     * @param argName the argument name used in the exception message
     * @throws IllegalArgumentException if {@code joinEntity} contains a top-level {@code ON} or {@code USING} keyword
     */
    private static void checkNoTopLevelJoinConnector(final String joinEntity, final String argName) {
        // Common table names such as "transactions" contain the letters ON within a single identifier.
        if (SqlExpression.isSimpleIdentifier(joinEntity) && !isOnOrUsing(joinEntity)
                || !Strings.containsIgnoreCase(joinEntity, "on") && !Strings.containsIgnoreCase(joinEntity, "using")
                || isPlainWordsWithoutConnector(joinEntity)) {
            return;
        }

        // A non-tokenizer space glued to a keyword (e.g., NBSP or vertical tab between "o" and "ON") would otherwise hide it inside one token.
        final String normalized = normalizeSpacesForTokenChecks(joinEntity);
        final String text = "FROM " + normalized;
        // The synthetic FROM context reads a leading #temp name as SQL Server does instead of as a MySQL hash comment.
        checkJoinTokens(joinEntity, argName, text);
        // A nested comment can contain a line comment opener after its first closer.
        // Check the connector under both comment conventions.
        final String nested = withoutNestedComments(text);
        if (nested != text) {
            checkJoinTokens(joinEntity, argName, nested);
        }

        // Also scan under dialect-aware lexical readings that SqlParser.tokenize(GENERAL) does not model:
        // standard-SQL non-backslash quotes ("o\" ON ..."), dollar-quoted strings (fn($$'$$) ON ...),
        // marker-led bracket-quoted aliases ([?:a--] ON ...), MySQL non-comment dashes (--x ON ...),
        // H2 // line comments (// '\n ON ...), and lone-CR line-comment endings.
        // Pass the raw joinEntity (not space-normalized) so Unicode spaces after '--' (e.g. "--\u00A0ON")
        // are not converted into ASCII spaces that MySQL would treat as a line comment.
        // MySQL/MariaDB run the body of an executable comment ("/*! ON 1=1 */", "/*M! USING (x) */") as SQL, so read it
        // through as well: every other reading skips it as a comment.
        if (containsTopLevelJoinConnectorAcrossReadings(joinEntity)
                || QueryUtil.matchesExecutableComment(joinEntity, Join::containsTopLevelJoinConnectorAcrossReadings)) {
            throw new IllegalArgumentException(argName + " must not contain a top-level ON or USING connector; pass the join predicate as the join"
                    + " condition (a nested join must be parenthesized): " + joinEntity);
        }
    }

    /**
     * Whether {@code text} is only ASCII words (letters, digits, {@code '_'}) separated by spaces, tabs or dots, none of
     * which is {@code ON} or {@code USING} (ignoring case): such text has no quote, comment, group or other lexical construct,
     * so it has no top-level connector. This keeps common aliased names such as {@code "transactions t"} or
     * {@code "sessions AS s"}, which contain the letters "on", off the full lexical check.
     */
    private static boolean isPlainWordsWithoutConnector(final String text) {
        int wordStart = -1;

        for (int i = 0, len = text.length(); i <= len; i++) {
            final char ch = i < len ? text.charAt(i) : ' ';

            if (ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || ch == '_') {
                if (wordStart < 0) {
                    wordStart = i;
                }
            } else if (ch == ' ' || ch == '\t' || ch == '.') {
                if (wordStart >= 0 && (matchesAsciiWord(text, wordStart, i, "ON") || matchesAsciiWord(text, wordStart, i, "USING"))) {
                    return false;
                }

                wordStart = -1;
            } else {
                return false;
            }
        }

        return true;
    }

    private static boolean matchesAsciiWord(final String text, final int start, final int end, final String upperWord) {
        return end - start == upperWord.length() && text.regionMatches(true, start, upperWord, 0, upperWord.length());
    }

    private static boolean containsTopLevelJoinConnectorAcrossReadings(final String sql) {
        final boolean hasBackslash = sql.indexOf('\\') >= 0;
        final boolean hasBracket = sql.indexOf('[') >= 0;
        final boolean hasDollar = sql.indexOf('$') >= 0;
        final boolean hasSlashSlash = sql.contains("//");
        final boolean hasHash = sql.indexOf('#') >= 0;
        final int firstBlock = sql.indexOf("/*");
        // Nested block comments diverge from flat block comments only when a second "/*" appears.
        final boolean hasNestedBlock = firstBlock >= 0 && sql.indexOf("/*", firstBlock + 2) >= 0;
        final boolean hasCompactDashes = hasNonMySqlCommentDashes(sql);
        final boolean hasLoneCr = hasLoneCarriageReturn(sql);
        final boolean hasQuotes = sql.indexOf('\'') >= 0 || sql.indexOf('"') >= 0 || sql.indexOf('`') >= 0;
        final QueryUtil.QuotedRegions quotes = hasQuotes ? new QueryUtil.QuotedRegions(sql) : null;
        IntPredicate hashIdentifiers = null;

        // Standard SQL reading with SQL Server bracket-quoted identifiers (e.g. "(SELECT id FROM orders) [a'b] ON 1=1").
        if (scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, false, false, false, false, hasDollar, false, false, false, false, false, null)) {
            return true;
        }
        // Standard SQL reading with PostgreSQL array subscripts/constructors (e.g. "arr[']'] ... 'C:\' ON 1=1", "ARRAY[ARRAY[1]] ... ON 1=1").
        if (hasBracket
                && scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, false, false, false, false, hasDollar, false, false, true, false, false, null)) {
            return true;
        }
        // Standard SQL reading without dollar quotes (Oracle/SQL Server/SQLite where '$$' is not a quote).
        if (hasDollar
                && scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, false, false, false, false, false, false, false, false, false, false, null)) {
            return true;
        }
        // Standard SQL reading without PostgreSQL E'...' backslash escapes (e.g. SQLite column 'e' aliased '\').
        if (hasBackslash && (sql.contains("e'") || sql.contains("E'"))
                && scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, false, false, false, false, hasDollar, false, false, false, true, false, null)) {
            return true;
        }
        // BigQuery triple-quoted string literals ('''...''' / """...""").
        if ((sql.contains("'''") || sql.contains("\"\"\""))
                && scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, false, false, false, false, false, false, false, false, false, true, null)) {
            return true;
        }
        // Nested block comments (PostgreSQL / SQL Server / H2): check bracket identifiers first, then array subscripts and no-dollar.
        if (hasNestedBlock) {
            if (scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, true, false, false, false, hasDollar, false, false, false, false, false, null)) {
                return true;
            }
            if (hasBracket && scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, true, false, false, false, hasDollar, false, false, true, false, false,
                    null)) {
                return true;
            }
            if (hasDollar
                    && scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, true, false, false, false, false, false, false, false, false, false, null)) {
                return true;
            }
        }
        // H2 // line comments (with nested block comments and H2 '$$'-only dollar quotes).
        if (hasSlashSlash) {
            if (scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, true, false, true, false, hasDollar, true, false, false, false, false, null)) {
                return true;
            }
            if (hasBracket
                    && scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, true, false, true, false, hasDollar, true, false, true, false, false, null)) {
                return true;
            }
        }
        // Lone CR not ending a line comment (MySQL / SQLite).
        if (hasLoneCr
                && scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, false, false, false, false, false, false, true, false, false, false, null)) {
            return true;
        }
        if (hasHash) {
            hashIdentifiers = QueryUtil.hashPrefixedIdentifierMatcher(sql);
        }
        // Backslash-escaped strings/identifiers (MySQL / legacy PostgreSQL).
        if (hasBackslash && scanTopLevelJoinConnector(sql, quotes, QuoteMode.MYSQL, false, hasCompactDashes, false, hasHash, false, false, hasLoneCr, false,
                false, false, hashIdentifiers)) {
            return true;
        }
        // ANSI_QUOTES still honors backslash escapes in strings, but a double-quoted identifier
        // ends even after a backslash. Neither of the preceding readings handles that combination.
        if (hasBackslash && sql.contains("\\\"") && scanTopLevelJoinConnector(sql, quotes, QuoteMode.ANSI_QUOTES, false, hasCompactDashes, false, hasHash,
                false, false, hasLoneCr, false, false, false, hashIdentifiers)) {
            return true;
        }
        // MySQL NO_BACKSLASH_ESCAPES with non-comment dashes (--x) and # line comments (even when '\\' is present).
        if ((hasCompactDashes || hasHash) && scanTopLevelJoinConnector(sql, quotes, QuoteMode.STANDARD, false, hasCompactDashes, false, hasHash, false, false,
                hasLoneCr, false, false, false, hashIdentifiers)) {
            return true;
        }

        return false;
    }

    private enum QuoteMode {
        STANDARD, MYSQL, ANSI_QUOTES
    }

    // Scans for a depth-0 ON/USING keyword under one dialect reading. Unterminated quotes/comments return false
    // because another reading (or checkJoinTokens) handles dialects where the construct closes or is not a delimiter.
    private static boolean scanTopLevelJoinConnector(final String sql, final QueryUtil.QuotedRegions quotes, final QuoteMode mode,
            final boolean nestedBlockComments, final boolean mysqlDashComments, final boolean h2SlashComments, final boolean hashComments,
            final boolean dollarQuotes, final boolean h2DollarQuotes, final boolean lfOnlyLineComments, final boolean allowArraySubscripts,
            final boolean disableEscapeStrings, final boolean tripleQuotes, final IntPredicate hashIdentifiers) {
        final int len = sql.length();
        int depth = 0;
        int arrayBracketDepth = 0;
        boolean sawArraySubscript = false;
        boolean foundConnector = false;

        for (int i = 0; i < len; i++) {
            final char ch = sql.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`') {
                final int close;
                if (tripleQuotes && ch != '`' && i + 2 < len && sql.charAt(i + 1) == ch && sql.charAt(i + 2) == ch) {
                    close = closingTripleQuoteEnd(sql, i + 3, ch);
                } else if (disableEscapeStrings && ch == '\'') {
                    close = closingStandardQuoteEnd(sql, i + 1, ch);
                } else {
                    final boolean escapes = ch == '\'' && mode != QuoteMode.STANDARD || ch == '"' && mode == QuoteMode.MYSQL;
                    close = quotes.closingIndex(i, escapes, mode == QuoteMode.STANDARD);
                }
                if (close >= len) {
                    return false;
                }
                i = close;
                continue;
            }

            if (ch == '[') {
                // Under the array-subscript reading, keep PostgreSQL array subscripts/constructors (arr[']'], ARRAY[ARRAY[1]])
                // open so their quoted strings and nested brackets are scanned normally, while arrayBracketDepth > 0
                // still suppresses top-level ON/USING matching inside [...] (e.g. SQL Server "(SELECT ...) [ON]").
                if (allowArraySubscripts && (arrayBracketDepth > 0 || QueryUtil.mayStartArrayAccess(sql, i))) {
                    arrayBracketDepth++;
                    sawArraySubscript = true;
                    continue;
                }
                int j = i + 1;
                while (j < len) {
                    if (sql.charAt(j) == ']') {
                        if (j + 1 < len && sql.charAt(j + 1) == ']') {
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    j++;
                }
                if (j >= len) {
                    return false;
                }
                i = j;
                continue;
            }

            if (ch == ']') {
                if (arrayBracketDepth > 0) {
                    arrayBracketDepth--;
                    continue;
                }
                if (allowArraySubscripts) {
                    // An unmatched ']' invalidates the PostgreSQL array-subscript reading (for example,
                    // SQL Server "(SELECT id FROM orders) [a]] ON]" or "[a[b]] ON]" where "]]" escapes ']'),
                    // so discard this reading rather than treating text inside the bracket identifier as top-level.
                    return false;
                }
            }

            if (dollarQuotes && ch == '$') {
                final int end = QueryUtil.dollarQuoteEnd(sql, i, h2DollarQuotes);
                if (end < 0) {
                    return false;
                }
                if (end > 0) {
                    i = end - 1;
                    continue;
                }
            }

            if (ch == '-' && i + 1 < len && sql.charAt(i + 1) == '-') {
                if (!mysqlDashComments || i + 2 >= len || sql.charAt(i + 2) <= ' ' || sql.charAt(i + 2) == '\u007F') {
                    i = skipLineCommentEnd(sql, i + 2, lfOnlyLineComments);
                    continue;
                }
                // Advance by only 1 char on non-comment '--' so '--- note' still recognizes '-- note' at the next index.
                continue;
            }

            if (ch == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                final int closer = nestedBlockComments ? QueryUtil.nestedBlockCommentEnd(sql, i + 2) : sql.indexOf("*/", i + 2);
                if (closer < 0) {
                    return false;
                }
                i = closer + 1;
                continue;
            }

            if (h2SlashComments && ch == '/' && i + 1 < len && sql.charAt(i + 1) == '/') {
                i = skipLineCommentEnd(sql, i + 2, false);
                continue;
            }

            if (hashComments && ch == '#') {
                if (startsMySqlHashComment(sql, i, hashIdentifiers)) {
                    i = skipLineCommentEnd(sql, i + 1, lfOnlyLineComments);
                    continue;
                }
            }

            if (ch == '(') {
                depth++;
            } else if (ch == ')') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && arrayBracketDepth == 0 && (i == 0 || sql.charAt(i - 1) != '@' && !isJoinKeywordCodePoint(sql.codePointBefore(i)))) {
                if (matchesAsciiWordAt(sql, i, "ON", hashComments, hashIdentifiers) || matchesAsciiWordAt(sql, i, "USING", hashComments, hashIdentifiers)) {
                    if (!allowArraySubscripts || !sawArraySubscript) {
                        return true;
                    }
                    // After opening a '[' under the array-subscript reading, finish scanning to ensure the
                    // reading remains lexically balanced (no trailing unmatched ']' or unclosed quote from a
                    // SQL Server bracket-quoted alias such as "(SELECT id FROM orders) [a[b]] ON]").
                    foundConnector = true;
                }
            }
        }

        return foundConnector && arrayBracketDepth == 0;
    }

    private static int closingStandardQuoteEnd(final String sql, int index, final char quote) {
        final int len = sql.length();
        while (index < len) {
            if (sql.charAt(index) == quote) {
                if (index + 1 < len && sql.charAt(index + 1) == quote) {
                    index += 2;
                    continue;
                }
                return index;
            }
            index++;
        }
        return len;
    }

    private static int closingTripleQuoteEnd(final String sql, int index, final char quote) {
        final int len = sql.length();
        while (index + 2 < len) {
            final char ch = sql.charAt(index);
            if (ch == '\\') {
                index += 2;
                continue;
            }
            if (ch == quote && sql.charAt(index + 1) == quote && sql.charAt(index + 2) == quote) {
                return index + 2;
            }
            index++;
        }
        return len;
    }

    private static boolean startsMySqlHashComment(final String sql, final int index, final IntPredicate hashIdentifiers) {
        final char next = index + 1 < sql.length() ? sql.charAt(index + 1) : 0;
        // Do not treat MyBatis #{...}, PostgreSQL #>/#>>/#- operators, or SQL Server #temp/##temp identifiers
        // as MySQL '#' comments, which would otherwise swallow '(' in multiline derived tables.
        return next != '{' && next != '>' && next != '-' && (hashIdentifiers == null || !hashIdentifiers.test(index));
    }

    private static int skipLineCommentEnd(final String sql, int index, final boolean lfOnly) {
        final int len = sql.length();
        while (index < len) {
            final char c = sql.charAt(index);
            if (c == '\n' || (!lfOnly && c == '\r')) {
                return index;
            }
            index++;
        }
        return len - 1;
    }

    private static boolean hasNonMySqlCommentDashes(final String sql) {
        for (int i = sql.indexOf("--"); i >= 0; i = sql.indexOf("--", i + 2)) {
            if (i + 2 < sql.length()) {
                final char next = sql.charAt(i + 2);
                if (next > ' ' && next != '\u007F') {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasLoneCarriageReturn(final String sql) {
        for (int i = sql.indexOf('\r'); i >= 0; i = sql.indexOf('\r', i + 1)) {
            if (i + 1 >= sql.length() || sql.charAt(i + 1) != '\n') {
                return true;
            }
        }
        return false;
    }

    private static boolean isJoinKeywordCodePoint(final int cp) {
        // Combining marks and letter numbers can continue an identifier on either side of ON or USING.
        return cp == '$' || cp == '#' || Character.isUnicodeIdentifierPart(cp) && !Character.isISOControl(cp);
    }

    private static boolean matchesAsciiWordAt(final String sql, final int start, final String upperWord, final boolean hashComments,
            final IntPredicate hashIdentifiers) {
        final int wordLen = upperWord.length();
        final int end = start + wordLen;
        if (end > sql.length()) {
            return false;
        }
        for (int i = 0; i < wordLen; i++) {
            char ch = sql.charAt(start + i);
            if (ch >= 'a' && ch <= 'z') {
                ch -= ('a' - 'A');
            }
            if (ch != upperWord.charAt(i)) {
                return false;
            }
        }
        if (end == sql.length()) {
            return true;
        }
        // In MySQL mode, a '#' comment directly glued to ON/USING (e.g. "ON#c\n 1=1") terminates the keyword.
        if (hashComments && sql.charAt(end) == '#' && startsMySqlHashComment(sql, end, hashIdentifiers)) {
            return true;
        }
        return !isJoinKeywordCodePoint(sql.codePointAt(end));
    }

    private static void checkJoinTokens(final String joinEntity, final String argName, final String text) {
        final List<String> tokens = SqlParser.tokenize(text);
        int depth = 0;

        for (int i = 1, size = tokens.size(); i < size; i++) {
            final String token = tokens.get(i);

            if ("(".equals(token)) {
                depth++;
            } else if (")".equals(token)) {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0 && isOnOrUsing(keywordPart(token)) && !"@".equals(tokens.get(i - 1))) {
                // The tokenizer keeps ON"alias" together but separates the @ prefix of a SQL Server table variable.
                throw new IllegalArgumentException(argName + " must not contain a top-level ON or USING connector; pass the join predicate as the join"
                        + " condition (a nested join must be parenthesized): " + joinEntity);
            }
        }
    }

    private static void validateJoinOperator(final Operator operator) {
        if (!isJoinOperator(operator)) {
            throw new IllegalArgumentException(
                    "Join operator must be JOIN, LEFT JOIN, RIGHT JOIN, FULL JOIN, CROSS JOIN, INNER JOIN, or NATURAL JOIN, but was: " + operator);
        }
    }

    private static void validateJoinConditionPolicy(final Operator operator, final Condition joinCondition) {
        if (operator == Operator.CROSS_JOIN || operator == Operator.NATURAL_JOIN) {
            if (joinCondition != null) {
                throw new IllegalArgumentException(operator + " derives its row combinations without an explicit join condition");
            }
        } else if (joinCondition == null) {
            throw new IllegalArgumentException(operator + " requires a non-null ON/USING predicate; use CROSS JOIN for an unconditional join");
        }
    }

    /**
     * Checks an ON or USING connector or a raw predicate before rendering a join.
     *
     * @param condition the supplied connector or predicate
     * @param prepare prepares operators and comments for validation, or {@code null} for the default rules
     * @return the connector or predicate with its validated expressions captured
     * @throws IllegalArgumentException if the connector or predicate is invalid
     */
    @Internal
    public static Condition snapshotJoinCondition(final Condition condition, final UnaryOperator<String> prepare) {
        if (condition instanceof final On on) {
            return on.snapshotForRendering(prepare);
        }
        if (condition instanceof final Using using) {
            final Operator op = using.operator();
            if (op != Operator.USING) {
                throw new IllegalArgumentException("USING condition must have operator USING: " + op);
            }
            // Exact Using instances own a checked, immutable list. A custom accessor can
            // change between validation and rendering, including inside its expression.
            return using.getClass() == Using.class ? using : Using.captured(snapshotPredicate(using.condition(), "USING", prepare));
        }
        return snapshotPredicate(condition, "ON", prepare);
    }

    /**
     * Captures the operands of a customized join before a builder starts rendering the criteria.
     * Built-in joins with a fixed predicate shape only need the target dialect's lexical checks.
     *
     * @param prepare prepares operators and comments for validation, or {@code null} for the default rules
     * @return this join when its shape is fixed, otherwise a validated copy
     * @throws IllegalArgumentException if this join or its condition fails validation under the default or dialect-specific rules
     */
    @Internal
    public final Join snapshotForRendering(final UnaryOperator<String> prepare) {
        if (validatedState && isExactBuiltInJoin() && isJoinOperator(operator) && joinEntities != null && !joinEntities.isEmpty()) {
            final boolean conditionless = operator == Operator.CROSS_JOIN || operator == Operator.NATURAL_JOIN;
            if (condition == null) {
                if (conditionless) {
                    return this;
                }
            } else if (!conditionless) {
                if (condition.getClass() == Using.class) {
                    if (condition.operator() == Operator.USING && ((Using) condition).condition() != null) {
                        return this;
                    }
                } else {
                    final Condition predicate = condition.getClass() == On.class ? (condition.operator() == Operator.ON ? ((On) condition).condition() : null)
                            : condition;
                    if (predicate != null && hasStablePredicateShape(predicate)) {
                        if (prepare != null) {
                            snapshotPredicate(predicate, "ON", prepare);
                        }
                        return this;
                    }
                }
            }
        }

        // Both connectors already capture and validate their operands under the target dialect.
        return new Join(operator(), joinEntities(), condition(), connector -> snapshotJoinCondition(connector, prepare));
    }

    /**
     * Validates this join's entities, condition policy, and current condition predicate using an already-captured
     * {@code operator} (without re-reading {@link #operator()}), guarding {@code Criteria} and {@code SubQuery}
     * against uninitialized/custom {@code Join} subclasses or mutated predicates.
     */
    final void validateCurrentState(final Operator capturedOperator) {
        if (validatedState && isExactBuiltInJoin() && capturedOperator == operator && isJoinOperator(capturedOperator) && joinEntities != null
                && !joinEntities.isEmpty()) {
            final boolean conditionless = capturedOperator == Operator.CROSS_JOIN || capturedOperator == Operator.NATURAL_JOIN;
            if (condition == null) {
                if (conditionless) {
                    return;
                }
            } else if (!conditionless) {
                if (condition.getClass() == Using.class && condition.operator() == Operator.USING && ((Using) condition).condition() != null) {
                    return;
                }
                final Condition predicate = condition.getClass() == On.class ? (condition.operator() == Operator.ON ? ((On) condition).condition() : null)
                        : condition;
                if (predicate != null && hasStablePredicateShape(predicate)) {
                    return;
                }
            }
        }

        validateJoinOperator(capturedOperator);
        final List<String> validatedEntities = copyAndValidateJoinEntities(joinEntities());
        final Condition currentCondition = condition();
        validateJoinConditionPolicy(capturedOperator, currentCondition);
        validateJoinCondition(currentCondition);
        for (final String entity : validatedEntities) {
            checkNoTopLevelJoinConnector(entity, "joinEntity in joinEntities");
        }
    }

    private boolean isExactBuiltInJoin() {
        final Class<?> type = getClass();
        return type == Join.class || type == InnerJoin.class || type == LeftJoin.class || type == RightJoin.class || type == FullJoin.class
                || type == CrossJoin.class || type == NaturalJoin.class;
    }

    /**
     * Copies {@code joinEntities} into a new list, rejecting a {@code null} or empty collection and any
     * {@code null}, empty, blank, or comment-only element or element containing an unterminated block comment.
     *
     * @param joinEntities the tables or entities to join with
     * @return a private snapshot of the validated join entities (an {@code ArrayList} for several entities, an
     *         unmodifiable singleton list for one)
     * @throws IllegalArgumentException if {@code joinEntities} is {@code null} or empty, or contains a
     *         {@code null}, empty, blank, or comment-only element or an element containing an unterminated block comment
     */
    private static List<String> copyAndValidateJoinEntities(final Collection<String> joinEntities) {
        N.checkArgNotEmpty(joinEntities, cs.joinEntities);

        String single = null;
        List<String> copy = null;

        for (final String joinEntity : joinEntities) {
            checkJoinFragment(joinEntity, "joinEntity in joinEntities");

            if (single == null) {
                single = joinEntity;
            } else {
                if (copy == null) {
                    copy = new ArrayList<>(Math.max(joinEntities.size(), 2));
                    copy.add(single);
                }
                copy.add(joinEntity);
            }
        }

        if (copy != null) {
            return copy;
        }

        // Validate the owned snapshot as well as the source. A live or otherwise inconsistent
        // collection can report a non-zero size and still yield no elements while being copied.
        if (single == null) {
            throw new IllegalArgumentException("joinEntities must not yield an empty join-entity list");
        }

        return Collections.singletonList(single);
    }

    /**
     * Validates that {@code joinCondition} is usable as a join predicate: an {@link On} or {@link Using}
     * connector is unwrapped to the condition it carries, and the result must not be or contain a
     * non-predicate component (a {@link Criteria}, a SQL clause, a nested ON/USING connector, an
     * {@code ANY}/{@code ALL}/{@code SOME} quantified-subquery operand (a comparison wrapping one, such as {@code a = ANY (subquery)}, is accepted), a standalone {@link SubQuery}, or a
     * {@link SqlExpression} with no SQL tokens or an unterminated block comment).
     *
     * @param joinCondition the join condition; may be {@code null} (CROSS/NATURAL joins)
     * @return the validated join condition, or {@code null} when none was supplied
     * @throws IllegalArgumentException if the condition is or contains a non-predicate component
     */
    private static Condition validateJoinCondition(final Condition joinCondition) {
        if (joinCondition != null) {
            final Condition predicate = ((joinCondition instanceof On && joinCondition.operator() == Operator.ON)
                    || (joinCondition instanceof Using && joinCondition.operator() == Operator.USING)) ? ((Cell) joinCondition).condition() : joinCondition;

            // Even an exact On may contain a custom predicate whose operator or children have
            // changed since construction. Reuse the earlier check only for a stable operand.
            if (predicate != null && predicate != joinCondition && (joinCondition.getClass() == On.class || joinCondition.getClass() == Using.class)
                    && hasStablePredicateShape(predicate)) {
                return joinCondition;
            }

            if (containsNonPredicateComponent(predicate)) {
                throw new IllegalArgumentException("Join condition type " + joinCondition.getClass().getName()
                        + " is not allowed: use a predicate without clause, quantified, ON, or USING operators (a blank expression is not a predicate)");
            }
        }

        return joinCondition;
    }

    /**
     * Returns the list of tables or entities involved in this join.
     * Returns an immutable list of the tables that are being joined, including any aliases.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Single table join
     * Join join = new Join("orders o", new On("customers.id", "o.customer_id"));
     * List<String> entities = join.joinEntities();
     * // entities = ["orders o"]
     *
     * // Multi-table join
     * Join multiJoin = new Join(Arrays.asList("orders o", "order_items oi"),
     *     new On("o.id", "oi.order_id"));
     * List<String> multiEntities = multiJoin.joinEntities();
     * // multiEntities = ["orders o", "order_items oi"]
     *
     * // Edge: the returned list is immutable
     * entities.add("more");   // throws UnsupportedOperationException
     * }</pre>
     *
     * @return an immutable list of join entities, or an empty immutable list for an uninitialized instance
     *         produced by the package-private default constructor
     */
    public ImmutableList<String> joinEntities() {
        if (joinEntities == null) {
            return ImmutableList.empty();
        }

        ImmutableList<String> view = cachedJoinEntitiesView;

        if (view == null) {
            view = ImmutableList.wrap(joinEntities);
            cachedJoinEntitiesView = view;
        }

        return view;
    }

    /**
     * Returns the join condition.
     * Returns the condition that specifies how the tables are related, or {@code null} if no
     * condition was supplied at construction time. Callers that need a more specific subtype
     * must cast explicitly.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Join with ON condition
     * On onCondition = new On("customers.id", "o.customer_id");
     * Join join = new Join("orders o", onCondition);
     * On condition = (On) join.condition();
     * // condition == onCondition (the same On instance is returned)
     *
     * // Conditionless join type (only CrossJoin/NaturalJoin can be built without a predicate)
     * Join crossJoin = new CrossJoin("products");
     * Condition noCondition = crossJoin.condition();
     * // noCondition == null
     *
     * // Edge: the condition is returned as-is; an incompatible cast fails
     * Using bad = (Using) join.condition();   // throws ClassCastException
     * }</pre>
     *
     * @return the join condition, or {@code null} if no condition was specified
     */
    public Condition condition() {
        return condition;
    }

    /**
     * Returns whether this join has a condition.
     * Returns {@code true} if a condition was supplied at construction time, {@code false}
     * otherwise. Unlike {@link #condition()}, which requires a {@code null} check on its
     * result, this method gives a direct boolean answer &mdash; useful for the conditionless
     * {@link CrossJoin} and {@link NaturalJoin}, the only join types that can be built without
     * a predicate.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Join with ON condition
     * Join join = new Join("orders o", new On("customers.id", "o.customer_id"));
     * join.hasCondition();    // returns true
     *
     * // Conditionless join type
     * Join crossJoin = new CrossJoin("products");
     * crossJoin.hasCondition();   // returns false
     *
     * // Typical use: guard before unwrapping the condition
     * if (join.hasCondition()) {
     *     Condition c = join.condition();   // never null here
     * }
     * }</pre>
     *
     * @return {@code true} if this join has a condition, {@code false} otherwise
     */
    public boolean hasCondition() {
        return condition() != null;
    }

    /**
     * Returns all parameters from the join condition.
     * Returns any bound parameters used in the join condition. Returns an empty
     * list if there's no condition or the condition has no parameters.
     * This join does not memoize the list itself; it returns the join condition's own
     * {@link Condition#parameters()} result, which that condition may memoize when all of its values are
     * plain scalars. Mutable parameter values such as arrays or {@code Date}s come from the join
     * condition's own per-call defensive copies and are never shared between callers.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Condition with a bound value
     * Join valueJoin = new Join("products p", Filters.equal("p.active", true));
     * valueJoin.parameters();    // returns [true]
     *
     * // Edge: an ON condition compares columns and has no bound parameters
     * Join onJoin = new Join("orders o", new On("customers.id", "o.customer_id"));
     * onJoin.parameters();       // returns [] (empty, immutable)
     *
     * // Edge: conditionless join type -> empty list
     * new CrossJoin("products").parameters();   // returns []
     * }</pre>
     *
     * @return an immutable list of parameters from the condition, or an empty immutable list if no condition
     */
    @Override
    public ImmutableList<Object> parameters() {
        final Condition cond = condition();
        return (cond == null) ? ImmutableList.empty() : cond.parameters();
    }

    /**
     * Appends the join condition's bound parameters to the supplied list, recursing through
     * {@link AbstractCondition#appendParametersTo(List)} so an enclosing composite shares one list.
     *
     * @param out the list to append to (must not be {@code null})
     */
    @Override
    protected void appendParametersTo(final List<Object> out) {
        appendParametersOf(condition(), out);
    }

    /**
     * Converts this JOIN clause to its SQL representation, propagating the specified naming policy
     * to the join condition. The output format includes the join operator, the joined entities, and
     * the optional join condition; the join operator keyword and entity strings themselves are emitted
     * verbatim, with a newline added after an unterminated line comment so it cannot consume the next
     * join keyword, predicate, or closing parenthesis. The condition's SQL representation depends on its type (On, Using, SqlExpression, etc.).
     * A single join entity is rendered bare while multiple entities are combined as a parenthesized
     * {@code CROSS JOIN} tree (e.g. {@code "JOIN (orders o CROSS JOIN customers c) ..."}). A non-{@code On}/{@code Using} condition is
     * prepended with the {@code ON} keyword before being appended.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Join join = new Join("orders o", new On("customers.id", "o.customer_id"));
     * join.toSql(NamingPolicy.NO_CHANGE);
     * // returns "JOIN orders o ON customers.id = o.customer_id"
     *
     * // Edge: naming policy rewrites property names within the condition
     * Join snake = new Join("orders o", Filters.equal("firstName", "John"));
     * snake.toSql(NamingPolicy.SNAKE_CASE);
     * // returns "JOIN orders o ON first_name = 'John'"
     *
     * // Edge: conditionless join type -> just the operator and entity
     * new CrossJoin("products").toSql(NamingPolicy.NO_CHANGE);   // returns "CROSS JOIN products"
     * }</pre>
     *
     * @param namingPolicy the naming policy passed through to the join condition's {@link Condition#toSql(NamingPolicy)} method;
     *                     if {@code null}, it is normalized to {@link NamingPolicy#NO_CHANGE} before delegation
     * @return the SQL representation, e.g., "JOIN orders o ON customers.id = o.customer_id"
     * @throws IllegalArgumentException if rendering the join condition rejects one of its values (for example a
     *                                  {@code NaN} or infinite {@link Float}/{@link Double}), or if a nested
     *                                  {@link SubQuery} cannot be rendered, as documented for {@link SubQuery#toSql(NamingPolicy)}
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        final NamingPolicy effectiveNamingPolicy = namingPolicy == null ? NamingPolicy.NO_CHANGE : namingPolicy;
        final Operator op = operator();
        final List<String> entities = joinEntities();
        final Condition cond = condition();
        final boolean noEntities = entities == null || entities.isEmpty();

        if (op == null && noEntities) {
            // Default (Kryo) state: avoid emitting "null " with a trailing space.
            return cond == null ? Strings.NULL : Strings.NULL + _SPACE + cond.toSql(effectiveNamingPolicy);
        }

        final String opStr = (op == null) ? Strings.NULL : op.toString();
        final int entityCount = noEntities ? 0 : entities.size();

        if (entityCount == 1 && cond == null) {
            return opStr + _SPACE + QueryUtil.terminateLineComment(String.valueOf(entities.get(0)));
        }

        final String conditionString = cond == null ? null : cond.toSql(effectiveNamingPolicy);
        long estimatedCapacity = opStr.length() + (conditionString == null ? 0L : conditionString.length() + 5L);
        if (entityCount == 1) {
            estimatedCapacity += 1L + String.valueOf(entities.get(0)).length();
        } else if (entityCount > 1) {
            estimatedCapacity += 3L + (entityCount - 1) * 12L;
            for (int i = 0; i < entityCount; i++) {
                estimatedCapacity += String.valueOf(entities.get(i)).length();
            }
        }
        final StringBuilder sb = new StringBuilder(estimatedCapacity > Integer.MAX_VALUE - 8 ? 64 : (int) estimatedCapacity);
        sb.append(opStr);

        if (!noEntities) {
            sb.append(_SPACE);
            appendJoinEntitiesTo(sb, entities);
        }

        if (cond != null) {
            sb.append(_SPACE);
            // Only explicit connectors provide their own keyword. A custom predicate's operator()
            // can change after construction or even during the rendering above.
            if (!(cond instanceof On || cond instanceof Using)) {
                sb.append(Operator.ON).append(_SPACE);
            }
            sb.append(conditionString);
        }

        return sb.toString();
    }

    /**
     * Appends a multi-entity operand as a standard joined table. A parenthesized comma list in this
     * position is a MySQL extension and is rejected by several otherwise-supported SQL dialects.
     */
    private static void appendJoinEntitiesTo(final StringBuilder sb, final List<String> entities) {
        final int size = entities.size();

        if (size == 1) {
            sb.append(QueryUtil.terminateLineComment(String.valueOf(entities.get(0))));
            return;
        }

        sb.append('(');

        for (int i = 0; i < size; i++) {
            if (i > 0) {
                sb.append(" CROSS JOIN ");
            }

            sb.append(QueryUtil.terminateLineComment(String.valueOf(entities.get(i))));
        }

        sb.append(')');
    }

    /**
     * Computes the hash code for this JOIN clause.
     * The hash code is based on the operator, join entities, and condition,
     * ensuring consistent hashing for equivalent joins.
     * It is recomputed on every call because the join condition may contain retained mutable
     * parameter values; caching would preserve a stale transitive hash.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Join a = new Join("orders o", new On("a.id", "b.id"));
     * Join b = new Join("orders o", new On("a.id", "b.id"));
     * boolean sameHash = a.hashCode() == b.hashCode();   // true (same operator, entities, and condition)
     * }</pre>
     *
     * @return hash code based on operator, join entities, and condition
     */
    @Override
    public int hashCode() {
        final Operator op = operator();
        final List<String> entities = joinEntities();
        final Condition cond = condition();
        int h = 17;
        h = (h * 31) + ((op == null) ? 0 : op.hashCode());
        h = (h * 31) + ((entities == null || entities.isEmpty()) ? 0 : entities.hashCode());
        h = (h * 31) + ((cond == null) ? 0 : cond.hashCode());

        return h == 0 ? 1 : h;
    }

    /**
     * Checks if this JOIN clause is equal to another object.
     * Two Join instances are equal if they have the same operator, join entities,
     * and condition. Because the runtime class participates in the comparison (via a
     * {@code getClass()} check), a {@code Join} and a subclass such as {@link LeftJoin}
     * are never equal even with identical entities and condition.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Join a = new Join("orders o", new On("a.id", "b.id"));
     * Join b = new Join("orders o", new On("a.id", "b.id"));
     * a.equals(b);    // returns true
     *
     * // Edge: different join entity -> not equal
     * Join c = new Join("customers c", new On("a.id", "b.id"));
     * a.equals(c);    // returns false
     *
     * // Edge: a different join type (operator) -> not equal
     * Join left = new LeftJoin("orders o", new On("a.id", "b.id"));
     * a.equals(left); // returns false
     *
     * a.equals(null); // returns false
     * }</pre>
     *
     * @param obj the object to compare with
     * @return {@code true} if the object is of the same class with the same operator, entities, and condition
     */
    @Override
    public boolean equals(final Object obj) {
        if (this == obj) {
            return true;
        }

        if (obj == null || getClass() != obj.getClass()) {
            return false;
        }

        final Join other = (Join) obj;
        final List<String> entities = joinEntities();
        final List<String> otherEntities = other.joinEntities();
        final boolean sameEntities = (entities == null || entities.isEmpty()) ? (otherEntities == null || otherEntities.isEmpty())
                : N.equals(entities, otherEntities);
        return N.equals(operator(), other.operator()) && sameEntities && N.equals(condition(), other.condition());
    }
}
