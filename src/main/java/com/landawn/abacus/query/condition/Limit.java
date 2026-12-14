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

import java.util.List;
import java.util.Locale;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Models a SQL row-limiting clause.
 *
 * <p>The numeric constructors render the internal form {@code LIMIT count [OFFSET offset]}.
 * This syntax is not supported by every database; dialect-aware query builders translate the numeric literals.
 * The expression constructor accepts and normalizes the following forms:</p>
 * <ul>
 *   <li>{@code LIMIT count}</li>
 *   <li>{@code LIMIT count OFFSET offset}</li>
 *   <li>MySQL {@code LIMIT offset, count}</li>
 *   <li>SQL:2008 {@code [OFFSET offset ROW[S]] FETCH FIRST|NEXT count ROW[S] ONLY}</li>
 * </ul>
 *
 * <p>Each count or offset in an expression must be a non-negative integer literal. Placeholder-bearing
 * expressions are rejected because this condition has no safe way to attach their bindings, and dialect
 * conversion can change placeholder encounter order. An integer outside the {@code int} range is retained
 * as an unresolved expression; use {@link #isResolved()}, {@link #resolvedCount()}, and
 * {@link #resolvedOffset()} when the distinction matters.</p>
 *
 * <p>{@link #toSql(NamingPolicy)} returns this object's normalized representation. Dialect-aware builders
 * can translate the literals even when the count or offset exceeds {@link Integer#MAX_VALUE}.</p>
 *
 * <p>All two-argument numeric APIs use {@code (count, offset)} order, including
 * {@link com.landawn.abacus.query.AbstractQueryBuilder#limit(int, int)},
 * {@link Criteria.Builder#limit(int, int)}, and
 * {@link com.landawn.abacus.query.DynamicQuery.Builder#limit(int, int)}.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * new Limit(10);                                         // LIMIT 10
 * new Limit(20, 50);                                     // LIMIT 20 OFFSET 50
 * new Limit("OFFSET 50 ROWS FETCH NEXT 20 ROWS ONLY");   // count() -> 20; offset() -> 50
 * new Limit("20, 10");                                   // MySQL form: toString() -> "LIMIT 20, 10"; count() -> 10; offset() -> 20
 * new Limit("? OFFSET ?");                               // throws: raw placeholders cannot carry bindings
 * new Limit("LIMIT 1.0");                                // throws IllegalArgumentException
 * }</pre>
 *
 * @see Clause
 */
public class Limit extends Clause {

    private final int count;

    private final int offset;

    private final String expr;

    private final boolean isResolved;

    /**
     * Creates an uninitialized instance for serialization frameworks like Kryo.
     *
     * <p>Application code should use one of the public constructors.</p>
     */
    Limit() {
        count = 0;
        offset = 0;
        expr = null;
        isResolved = false;
    }

    /**
     * Creates {@code LIMIT count} with no offset.
     *
     * <p>A count of zero is valid and renders as {@code LIMIT 0}.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Limit firstTen = new Limit(10);
     * String sql = firstTen.toSql(NamingPolicy.NO_CHANGE);   // LIMIT 10
     * }</pre>
     *
     * @param count maximum number of rows to return; must be non-negative
     * @throws IllegalArgumentException if {@code count} is negative
     */
    public Limit(final int count) {
        this(count, 0);
    }

    /**
     * Creates {@code LIMIT count OFFSET offset}.
     *
     * <p>When {@code offset} is zero, the {@code OFFSET} portion is omitted.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Limit page = new Limit(10, 20);
     * String sql = page.toSql(NamingPolicy.NO_CHANGE);   // LIMIT 10 OFFSET 20
     *
     * Limit zeroOffset = new Limit(10, 0);
     * String sql2 = zeroOffset.toSql(NamingPolicy.NO_CHANGE);   // LIMIT 10
     * }</pre>
     *
     * @param count maximum number of rows to return; must be non-negative
     * @param offset number of rows to skip; must be non-negative
     * @throws IllegalArgumentException if {@code count} or {@code offset} is negative
     */
    public Limit(final int count, final int offset) {
        super(Operator.LIMIT, new SqlExpression(offset == 0 ? String.valueOf(N.checkArgNotNegative(count, cs.count))
                : N.checkArgNotNegative(count, cs.count) + " OFFSET " + N.checkArgNotNegative(offset, cs.offset)), true);

        this.count = count;
        this.offset = offset;
        this.expr = null;
        this.isResolved = true;
    }

    /**
     * Creates a row-limiting clause from a validated SQL expression.
     *
     * <p>The accepted forms are listed in the class description. Leading and trailing whitespace is removed,
     * internal whitespace is collapsed, and pagination keywords are converted to upper case. An expression beginning with a number is interpreted as a
     * {@code LIMIT} expression, so {@code "10 OFFSET 20"} becomes {@code "LIMIT 10 OFFSET 20"}. The MySQL comma form is
     * always spelled {@code LIMIT offset, count}, so {@code "10,5"} and {@code "LIMIT 10 , 5"} both become {@code "LIMIT 10, 5"}.</p>
     *
     * <p>If every slot is an {@code int}-range integer, the count and offset are resolved. Otherwise the
     * normalized expression is retained but its numeric values remain unresolved. Floating-point and negative
     * numbers, placeholders, misspelled keywords, and unrelated SQL are rejected.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * new Limit("10 OFFSET 20");                         // LIMIT 10 OFFSET 20
     * new Limit("20, 10");                               // LIMIT 20, 10
     * new Limit("OFFSET 5 ROWS FETCH NEXT 20 ROWS ONLY");
     * new Limit("? OFFSET ?");                          // throws IllegalArgumentException
     * }</pre>
     *
     * <p><b>API note:</b> {@link #toSql(NamingPolicy)} returns the normalized expression. SQL builders may
     * render it using the target dialect's pagination syntax.</p>
     *
     * @param expr the row-limiting expression. Must not be {@code null}, empty, or blank, and must match a supported form.
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank, or is not a supported limit form
     */
    public Limit(final String expr) {
        this(prepare(expr));
    }

    private Limit(final Prepared prepared) {
        super(Operator.LIMIT, new SqlExpression(prepared.conditionExpr), true);

        this.expr = prepared.expr;
        this.count = prepared.count;
        this.offset = prepared.offset;
        this.isResolved = prepared.resolved;
    }

    /**
     * Immutable carrier for the values a {@link Limit#Limit(String)} needs, computed once by {@link Limit#prepare(String)}
     * so they can be handed to the private constructor before its mandatory {@code super(...)} call.
     */
    private record Prepared(String conditionExpr, String expr, int count, int offset, boolean resolved) {
    }

    /**
     * Formats {@code expr} (see {@link #normalizeAndFormat(String)}), validates it against the accepted
     * grammar, and, when every number slot is an integer literal, parses its {@code count}/{@code offset}.
     * The wrapped-condition expression is built from the count/offset slot tokens in canonical
     * {@code count [OFFSET offset]} order (so it always starts with a number slot and never collides with a
     * clause keyword such as {@code OFFSET}).
     *
     * @param expr the raw expression passed to {@link #Limit(String)}
     * @return the prepared values for the private constructor
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank, or is not one of the
     *         accepted limit forms
     */
    private static Prepared prepare(final String expr) {
        final String formattedExpr = normalizeAndFormat(expr);
        final String[] slots = matchSlots(formattedExpr);

        if (slots == null) {
            throw new IllegalArgumentException("Invalid LIMIT expression. Supported forms are"
                    + " 'LIMIT n', 'LIMIT n OFFSET m', 'LIMIT offset, count' and '[OFFSET m ROWS] FETCH FIRST|NEXT n ROWS ONLY',"
                    + " where each number is a non-negative integer literal; placeholders are not supported");
        }

        final String countToken = slots[0];
        final String offsetToken = slots[1];
        // The MySQL "LIMIT offset, count" form is the only accepted form with a comma; the grammar allows a space on either
        // side of it, so spell it one way ("LIMIT 10,5", "LIMIT 10 , 5" -> "LIMIT 10, 5") for equals()/hashCode() and rendering.
        final String normalizedExpr = formattedExpr.indexOf(',') >= 0 ? SK.LIMIT + _SPACE + offsetToken + SK.COMMA_SPACE + countToken : formattedExpr;
        final String conditionExpr = offsetToken == null ? countToken : countToken + _SPACE + SK.OFFSET + _SPACE + offsetToken;

        final Integer count = toInt(countToken);
        final Integer offset = offsetToken == null ? Integer.valueOf(0) : toInt(offsetToken);

        // An integer literal that overflows int remains a validated raw numeric expression. It can still be
        // rendered without truncation, but cannot be exposed through the int-valued accessors.
        if (count == null || offset == null) {
            return new Prepared(conditionExpr, normalizedExpr, Integer.MAX_VALUE, 0, false);
        }

        return new Prepared(conditionExpr, normalizedExpr, count, offset, true);
    }

    /**
     * Returns the normalized expression supplied to {@link #Limit(String)}.
     *
     * <p>The expression is retained even when its count and offset were successfully resolved. Numeric
     * constructors do not create an expression.</p>
     *
     * @return the normalized expression, or {@code null} if this instance was created numerically
     * @see #hasExpression()
     */
    public String expression() {
        return expr;
    }

    /**
     * Tests whether this instance was created from an expression.
     *
     * @return {@code true} if {@link #expression()} is non-null
     * @see #isResolved()
     */
    public boolean hasExpression() {
        return expr != null;
    }

    /**
     * Returns the maximum number of rows to return.
     *
     * <p><b>API note:</b> Prefer {@link #resolvedCount()} when {@link Integer#MAX_VALUE} could be a
     * legitimate count.</p>
     *
     * @return the resolved count, {@link Integer#MAX_VALUE} when an expression is unresolved (even when only its
     *         offset is out of the {@code int} range), or zero for an uninitialized serialization instance
     */
    public int count() {
        return count;
    }

    /**
     * Returns the number of rows to skip.
     *
     * <p><b>API note:</b> Use {@link #resolvedOffset()} to distinguish a resolved zero from an unresolved
     * expression.</p>
     *
     * @return the resolved offset, or zero when no offset is specified, the expression is unresolved,
     *         or this is an uninitialized serialization instance
     */
    public int offset() {
        return offset;
    }

    /**
     * Tests whether both the count and offset are available as {@code int} values.
     *
     * <p>Numeric constructors always produce a resolved limit. For an expression, both integers
     * must fit in an {@code int}. An uninitialized serialization instance is unresolved.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Limit largest = new Limit(Integer.MAX_VALUE);
     * largest.isResolved();                              // true
     * Limit oversized = new Limit("LIMIT 5 OFFSET 99999999999");
     * oversized.isResolved();                           // false
     * oversized.resolvedCount().isEmpty();              // true, even though 5 fits
     * }</pre>
     *
     * @return {@code true} if {@link #resolvedCount()} and {@link #resolvedOffset()} are both present
     */
    public boolean isResolved() {
        return isResolved;
    }

    /**
     * Returns the row count when this limit is resolved, that is, when both its count and its offset can be
     * represented as an {@code int}. An expression whose offset alone overflows (for example
     * {@code "LIMIT 5 OFFSET 99999999999"}) is unresolved, so its count is not reported here either.
     *
     * @return the resolved count, or an empty optional for an unresolved expression or an uninitialized serialization instance
     */
    public OptionalInt resolvedCount() {
        return isResolved() ? OptionalInt.of(count) : OptionalInt.empty();
    }

    /**
     * Returns the row offset when this limit is resolved, that is, when both its count and its offset can be
     * represented as an {@code int}.
     *
     * @return the resolved offset, or an empty optional for an unresolved expression or an uninitialized serialization instance
     */
    public OptionalInt resolvedOffset() {
        return isResolved() ? OptionalInt.of(offset) : OptionalInt.empty();
    }

    /**
     * Returns the exact count digits, including leading zeros supplied in an expression. Unlike
     * {@link #resolvedCount()}, this accessor also works for literals outside the {@code int} range.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * new Limit("LIMIT 0003, 9999999999").countLiteral();   // returns "9999999999"
     * new Limit(5).countLiteral();                          // returns "5"
     * }</pre>
     *
     * @return the count literal, or {@code null} for an uninitialized serialization instance
     */
    public String countLiteral() {
        final String numbers = numericLiterals();
        final int separator = numbers == null ? -1 : numbers.indexOf(_SPACE);
        return separator < 0 ? numbers : numbers.substring(0, separator);
    }

    /**
     * Returns the offset digits even when either number exceeds {@link Integer#MAX_VALUE}.
     * Expression inputs preserve an explicit zero. Numeric constructors omit a zero offset.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * new Limit("LIMIT 0003, 9999999999").offsetLiteral();   // returns "0003"
     * new Limit(5).offsetLiteral();                          // returns null
     * }</pre>
     *
     * @return the offset literal, or {@code null} when absent or uninitialized
     */
    public String offsetLiteral() {
        final String numbers = numericLiterals();
        final int separator = numbers == null ? -1 : numbers.lastIndexOf(_SPACE);
        return separator < 0 ? null : numbers.substring(separator + 1);
    }

    private String numericLiterals() {
        // The constructor stores "count[ OFFSET offset]" in the cell. Read that validated
        // expression directly, since a subclass can expose a different condition() view.
        final SqlExpression numbers = (SqlExpression) super.condition();
        return numbers == null ? null : numbers.literal();
    }

    /**
     * Returns an empty parameter list.
     *
     * @return an empty immutable list
     */
    @Override
    public ImmutableList<Object> parameters() {
        return ImmutableList.empty();
    }

    /**
     * Appends nothing: a {@code Limit} never carries bound parameters (see {@link #parameters()}), so the
     * wrapped expression must not be walked by the inherited {@link Cell} implementation.
     *
     * @param out the list to append to (must not be {@code null}); left unchanged
     */
    @Override
    protected void appendParametersTo(final List<Object> out) {
        // intentionally empty
    }

    /**
     * Returns the normalized, dialect-independent SQL representation.
     *
     * <ul>
     *   <li>An expression-based instance returns its normalized {@link #expression()}.</li>
     *   <li>A numeric instance returns {@code LIMIT count}, followed by {@code OFFSET offset} when the
     *       offset is greater than zero.</li>
     *   <li>An uninitialized serialization instance returns {@code "null"}.</li>
     * </ul>
     *
     * <p>The naming policy has no effect because a limit contains no identifiers. Dialect-specific pagination
     * conversion is performed by SQL builders, not by this method.</p>
     *
     * @param namingPolicy naming policy; ignored and may be {@code null}
     * @return normalized SQL for this limit, or {@code "null"} for an uninitialized instance
     */
    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        if (Strings.isNotEmpty(expr)) {
            return expr;
        }

        // Uninitialized instance (e.g., from Kryo default constructor): render the operator
        // consistently with Cell.toString instead of pretending to be "LIMIT 0".
        if (operator() == null) {
            return Strings.NULL;
        }

        return offset > 0 ? SK.LIMIT + _SPACE + count + _SPACE + SK.OFFSET + _SPACE + offset : SK.LIMIT + _SPACE + count;
    }

    /**
     * Returns a hash code based on the operator and either the normalized expression or the numeric count and offset.
     *
     * @return this limit's hash code
     */
    @Override
    public int hashCode() {
        int h = 17;
        final Operator op = operator();
        h = (h * 31) + ((op == null) ? 0 : op.hashCode());

        if (Strings.isNotEmpty(expr)) {
            return (h * 31) + expr.hashCode();
        } else {
            h = (h * 31) + count;
            return (h * 31) + offset;
        }
    }

    /**
     * Compares limits by representation and value.
     *
     * <p>Expression-based limits compare their normalized expressions; numeric limits compare count and offset.
     * The two representations are intentionally not equal even when they produce identical SQL text.
     * The exact runtime class also participates in equality.</p>
     *
     * @param obj object to compare
     * @return {@code true} if {@code obj} has the same runtime class, operator, and representation
     */
    @Override
    public boolean equals(final Object obj) {
        if (this == obj) {
            return true;
        }

        if (obj == null || getClass() != obj.getClass()) {
            return false;
        }

        final Limit other = (Limit) obj;

        if (!N.equals(operator(), other.operator())) {
            return false;
        }

        if (Strings.isNotEmpty(expr)) {
            return Strings.isNotEmpty(other.expr) && expr.equals(other.expr);
        } else {
            return Strings.isEmpty(other.expr) && (count == other.count) && (offset == other.offset);
        }
    }

    /** SQL keywords upper-cased by {@link #normalizeAndFormat(String)}. */
    private static final Set<String> KEYWORDS = Set.of("LIMIT", "OFFSET", "FETCH", "FIRST", "NEXT", "ROW", "ROWS", "ONLY");

    /**
     * Matches the {@code LIMIT}-family forms: {@code LIMIT count}, {@code LIMIT count OFFSET offset}, and
     * MySQL's {@code LIMIT offset, count}. Group 1 is the leading slot, group 2 the MySQL trailing count
     * slot, group 3 the {@code OFFSET} slot; each slot is an ASCII integer literal ({@code \d+}).
     * Keywords are already normalized to uppercase by {@link #normalizeAndFormat(String)}.
     */
    private static final Pattern LIMIT_FAMILY_PATTERN = Pattern.compile("LIMIT (\\d+)(?: ?, ?(\\d+)| OFFSET (\\d+))?");

    /**
     * Matches the SQL:2008 {@code FETCH}-family forms: {@code FETCH FIRST|NEXT count ROW[S] ONLY} optionally
     * preceded by {@code OFFSET offset ROW[S]}. Group 1 is the optional {@code OFFSET} slot, group 2 the
     * {@code FETCH} count slot; each slot is an ASCII integer literal ({@code \d+}).
     */
    private static final Pattern FETCH_FAMILY_PATTERN = Pattern.compile("(?:OFFSET (\\d+) ROWS? )?FETCH (?:FIRST|NEXT) (\\d+) ROWS? ONLY");

    /**
     * Validates {@code expr} against the accepted grammar and, on success, returns its count/offset slot
     * tokens as {@code [countToken, offsetToken]} (where {@code offsetToken} is {@code null} when no offset
     * is present). Returns {@code null} when {@code expr} matches none of the accepted forms.
     *
     * @param expr the normalized, formatted expression
     * @return the {@code [countToken, offsetToken]} slot tokens, or {@code null} if the form is not recognized
     */
    private static String[] matchSlots(final String expr) {
        if (expr.startsWith("LIMIT ")) {
            final Matcher limitMatcher = LIMIT_FAMILY_PATTERN.matcher(expr);

            if (!limitMatcher.matches()) {
                return null;
            }

            final String first = limitMatcher.group(1);
            final String count = limitMatcher.group(2);
            // Only MySQL's comma form puts the offset before the count.
            return count != null ? new String[] { count, first } : new String[] { first, limitMatcher.group(3) };
        }

        final Matcher fetchMatcher = FETCH_FAMILY_PATTERN.matcher(expr);

        if (fetchMatcher.matches()) {
            // "[OFFSET offset ROWS] FETCH FIRST|NEXT count ROWS ONLY".
            return new String[] { fetchMatcher.group(2), fetchMatcher.group(1) };
        }

        return null;
    }

    /**
     * Parses a slot token as a non-negative {@code int}, or returns {@code null} when the integer literal
     * overflows {@code int} (in which case the value stays unresolved).
     *
     * @param token a count/offset slot token: a non-empty run of ASCII digits (a {@code \d+} group of the grammar patterns)
     * @return the parsed value, or {@code null} if the token overflows {@code int}
     */
    private static Integer toInt(final String token) {
        try {
            return Integer.parseInt(token);
        } catch (final NumberFormatException e) {
            return null;
        }
    }

    /**
     * Normalizes and formats a raw limit expression: trims it, collapses internal whitespace runs to a single
     * space, prepends {@code "LIMIT "} when it starts with a bare number, and upper-cases the SQL keywords
     * ({@code LIMIT}, {@code OFFSET}, {@code FETCH}, {@code FIRST}, {@code NEXT}, {@code ROW[S]}, {@code ONLY}).
     *
     * @param expr the raw expression
     * @return the normalized, formatted expression
     * @throws IllegalArgumentException if {@code expr} is {@code null}, empty, or blank
     */
    private static String normalizeAndFormat(final String expr) {
        if (Strings.isEmpty(expr)) {
            throw new IllegalArgumentException("Limit expression must not be null, empty, or blank");
        }

        // Trim only ASCII whitespace (\s), NOT String.trim() which silently strips non-whitespace
        // control characters such as NUL (\u0000), BEL (\u0007), or ESC (\u001B) that are rejected internally.
        int start = 0;
        int end = expr.length();

        while (start < end && isAsciiWhitespace(expr.charAt(start))) {
            start++;
        }

        while (end > start && isAsciiWhitespace(expr.charAt(end - 1))) {
            end--;
        }

        if (start == end) {
            throw new IllegalArgumentException("Limit expression must not be null, empty, or blank");
        }

        final String trimmed = (start == 0 && end == expr.length()) ? expr : expr.substring(start, end);
        final String formatted = collapseAndUpperCaseKeywords(trimmed);

        return shouldPrefixLimit(formatted) ? SK.LIMIT + _SPACE + formatted : formatted;
    }

    /**
     * Collapses internal whitespace runs to a single space and upper-cases whole-word SQL keywords in a
     * segment. Leading/trailing whitespace is preserved as a single space.
     *
     * @param segment the expression segment to normalize
     * @return the collapsed, keyword-upper-cased segment
     */
    private static String collapseAndUpperCaseKeywords(final String segment) {
        final int len = segment.length();

        if (!needsNormalization(segment)) {
            return segment;
        }

        final StringBuilder sb = new StringBuilder(len);
        int i = 0;

        while (i < len) {
            if (isAsciiWhitespace(segment.charAt(i))) {
                sb.append(' ');

                while (++i < len && isAsciiWhitespace(segment.charAt(i))) {
                    // collapse contiguous whitespace runs into a single space
                }
            } else {
                final int tokenStart = i;

                while (++i < len && !isAsciiWhitespace(segment.charAt(i))) {
                    // advance to end of token
                }

                final int tokenLen = i - tokenStart;

                // Every character must be an ASCII letter: Unicode case folding would otherwise turn a non-keyword into one
                // (U+0131 dotless i in "l\u0131m\u0131t" upper-cases to 'I'; the U+FB01 ligature in "\uFB01rst" to "FI").
                if (tokenLen >= 3 && tokenLen <= 6 && isAsciiAlphaToken(segment, tokenStart, i)) {
                    final String token = segment.substring(tokenStart, i);
                    final String upper = token.toUpperCase(Locale.ROOT);
                    sb.append(KEYWORDS.contains(upper) ? upper : token);
                } else {
                    sb.append(segment, tokenStart, i);
                }
            }
        }

        return sb.toString();
    }

    // Canonical uppercase clauses and bare numbers can reuse the input without copying or splitting it.
    private static boolean needsNormalization(final String segment) {
        for (int i = 0, len = segment.length(); i < len; i++) {
            final char ch = segment.charAt(i);
            if (ch >= 'a' && ch <= 'z' || isAsciiWhitespace(ch) && (ch != ' ' || i > 0 && segment.charAt(i - 1) == ' ')) {
                return true;
            }
        }

        return false;
    }

    /** Returns {@code true} if every character of {@code segment[start, end)} is an ASCII letter. */
    private static boolean isAsciiAlphaToken(final String segment, final int start, final int end) {
        for (int k = start; k < end; k++) {
            if (!Strings.isAsciiAlpha(segment.charAt(k))) {
                return false;
            }
        }

        return true;
    }

    /** Matches Java's default regex {@code \s} character class ({@code [ \t\n\x0B\f\r]}). */
    private static boolean isAsciiWhitespace(final char ch) {
        return ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\f' || ch == '\u000B';
    }

    /**
     * Tests whether a formatted expression begins with a bare number slot, in which case a
     * {@code "LIMIT "} prefix is prepended so the expression matches the {@code LIMIT}-family grammar.
     *
     * @param expr the formatted expression; must be non-empty
     * @return {@code true} if a {@code "LIMIT "} prefix should be prepended
     */
    private static boolean shouldPrefixLimit(final String expr) {
        final char firstChar = expr.charAt(0);

        return firstChar >= '0' && firstChar <= '9';
    }
}
