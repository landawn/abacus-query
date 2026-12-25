package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.ParsedSql;

/** Distinguishing pagination and set clauses from columns used as scalar expressions or predicates. */
class PaginationExpressionTest extends TestBase {

    @ParameterizedTest(name = "[{index}] SQL {0}")
    @ValueSource(strings = { "OFFSET match + 1 ROWS", "OFFSET match + (2 * 3) ROWS FETCH NEXT 5 ROWS ONLY", "LIMIT match + 1 OFFSET 10",
            "LIMIT match(1) OFFSET 10", "LIMIT match::int OFFSET 10", "LIMIT match(1, 2) + 3 FOR UPDATE", "OFFSET glob + 1 ROWS", "LIMIT regexp(1) WITH TIES",
            "OFFSET rlike - 1 ROW" })
    void testMatchCountExpressionsKeepTheirPaginationSuffix(final String text) {
        final SqlExpression clause = SqlExpression.of(text);
        assertTrue(AbstractCondition.isClause(clause), text);
        assertEquals("SELECT id FROM t " + text, new SubQuery("t", "id", clause).toString());
        assertThrows(IllegalArgumentException.class, () -> new Where(clause), text);
        assertThrows(IllegalArgumentException.class, () -> new Equal("id", clause), text);
        assertThrows(IllegalArgumentException.class, () -> new OrderBy(clause), text);
    }

    @ParameterizedTest(name = "[{index}] SQL {0}")
    @ValueSource(strings = { "LIMIT ?", "LIMIT ? OFFSET ?", "LIMIT @@ROWCOUNT", "OFFSET @@ROWCOUNT", "OFFSET ? ROW", "OFFSET ? ROWS",
            "OFFSET ? FETCH FIRST 1 ROW ONLY", "OFFSET @@count ROWS", "MINUS SELECT id FROM archive", "WHERE minus ISNULL" })
    void testActualPaginationAndSetClausesKeepTheirOriginalRole(final String text) {
        final SqlExpression clause = SqlExpression.of(text);
        assertTrue(AbstractCondition.isClause(clause), text);
        assertThrows(IllegalArgumentException.class, () -> new Where(clause), text);
        assertEquals("SELECT id FROM t " + text, new SubQuery("t", "id", clause).toString());
    }

    @ParameterizedTest(name = "[{index}] SQL {0}")
    @ValueSource(strings = { "LIMIT ? LOCK IN SHARE MODE", "limit ? lock /* gap */ in share mode", "LIMIT ? WITH TIES", "LIMIT ? FORMAT JSON",
            "LIMIT ? SETTINGS max_threads=2", "LIMIT @@ROWCOUNT LOCK IN SHARE MODE", "LIMIT @@ROWCOUNT WITH TIES", "LIMIT @@ROWCOUNT FORMAT JSON",
            "LIMIT @@ROWCOUNT SETTINGS max_threads=2", "OFFSET @@ROWCOUNT ROWS", "OFFSET ISNULL(@skip, 0) ROWS FETCH NEXT 5 ROWS ONLY",
            "OFFSET ISNULL /* gap */ (@n, 0) ROWS", "OFFSET match ROWS", "OFFSET match ROW", "LIMIT match OFFSET 10", "LIMIT match FOR UPDATE",
            "LIMIT match, 10", "LIMIT match WITH TIES", "LIMIT match LOCK IN SHARE MODE", "LIMIT match FORMAT JSON", "LIMIT match SETTINGS max_threads=2" })
    void testPaginationCountsRemainClausesInEveryExpressionPosition(final String text) {
        final SqlExpression clause = SqlExpression.of(text);
        assertTrue(AbstractCondition.isClause(clause), text);
        assertThrows(IllegalArgumentException.class, () -> new Where(clause), text);
        assertThrows(IllegalArgumentException.class, () -> new Equal("id", clause), text);
        assertThrows(IllegalArgumentException.class, () -> new OrderBy(clause), text);
        assertEquals("SELECT id FROM t " + text.replace("/* gap */ ", ""), new SubQuery("t", "id", clause).toString());
    }

    @Test
    void testIsClauseDoesNotThrowOnUnpairedSurrogateAfterQuestionMarkColon() {
        for (final String text : List.of("minus ? :\uD800", "minus ? :\uDC00", "offset ? :\uD800")) {
            final SqlExpression expr = SqlExpression.of(text);
            assertTrue(AbstractCondition.isClause(expr), text);
        }
    }

    @ParameterizedTest(name = "[{index}] SQL {0}")
    @ValueSource(strings = { "offset MATCH 'abc'", "offset MATCH (SELECT value FROM t LIMIT 1)", "offset MATCH 'abc' AND rows > 0",
            "limit MATCH 'abc' OR offset = 3", "offset NOT MATCH 'abc'" })
    void testMatchPredicatesIgnoreNestedClauses(final String text) {
        final SqlExpression predicate = SqlExpression.of(text);
        assertFalse(AbstractCondition.isClause(predicate), text);
        assertEquals("WHERE " + text, new Where(predicate).toString());
    }

    @Test
    void testMatchPredicatesDoNotConsumeLaterSortKeys() {
        assertEquals("ORDER BY limit MATCH 'abc', offset DESC", new OrderBy(SqlExpression.of("limit MATCH 'abc', offset DESC")).toString());
    }

    @ParameterizedTest(name = "Scalar expression {0}")
    @ValueSource(strings = { "offset @@ to_tsquery('hello')", "offset @@query", "minus + 1", "limit DIV 2", "limit AT TIME ZONE 'UTC'",
            "offset + price BETWEEN rows AND 8", "offset + cost IS rows", "offset + amount IN rows", "offset + label LIKE rows", "offset + amount XOR rows",
            "offset + amount RLIKE rows", "offset + label ILIKE rows", "offset + amount GLOB rows" })
    void testScalarOperatorsDoNotMakeRowsAPaginationSuffix(final String text) {
        assertEquals(text, AbstractCondition.validateScalarExpression(SqlExpression.of(text), "value"));
    }

    @ParameterizedTest(name = "[{index}] SQL {0}")
    @ValueSource(strings = { "minus ISNULL", "minus NOTNULL", "minus MATCH 'abc'", "minus NOT MATCH 'abc'", "minus AND enabled", "minus OR enabled",
            "minus && tags", "minus @> tags", "minus <@ tags", "minus @@ query", "minus @? '$.id'", "minus ? 'key'", "minus ?| keys", "minus ?& keys",
            "offset ISNULL", "offset MATCH 'abc'", "offset NOT MATCH 'abc'", "offset @@to_tsquery('a')", "offset @@query AND enabled", "offset @@query OR flag",
            "offset @@query = true", "offset @@query IS NOT NULL", "offset @@query ISNULL", "limit @@query ISNULL", "limit @@query AND active = 1",
            "limit ? lock", "limit ? with", "limit ? lock in (1, 2)", "LIMIT ? LOCK IN SHARE", "limit ? format", "limit ? format AND x = 1",
            "limit ? format ISNULL", "limit ? format NOTNULL", "limit ? format ILIKE 'a'", "limit ? format REGEXP 'a'", "limit ? format RLIKE 'a'",
            "limit ? format GLOB 'a'", "limit ? format MATCH 'a'", "limit ? format SIMILAR TO 'a'", "limit ? format XOR flag", "limit ? rows",
            "offset ? 'rows'" })
    void testClauseLikeIdentifiersStillIntroducePredicates(final String text) {
        final SqlExpression predicate = SqlExpression.of(text);
        assertFalse(AbstractCondition.isClause(predicate), text);
        assertEquals("WHERE " + text, new Where(predicate).toString());
        assertEquals("id = " + text, new Equal("id", predicate).toString());
        assertEquals("ORDER BY " + text, new OrderBy(predicate).toString());
        assertEquals("SELECT id FROM t WHERE " + text, new SubQuery("t", "id", predicate).toString());
        assertEquals(" WHERE " + text, Criteria.builder().add(predicate).build().toString());
    }

    @Test
    void testLimitDigitBoundsAndMixedCase() {
        final Limit maximum = new Limit("oFfSeT 0002147483647\tRoWs  FeTcH NeXt 002147483647 rOw OnLy");
        assertTrue(maximum.isResolved());
        assertEquals(Integer.MAX_VALUE, maximum.count());
        assertEquals(Integer.MAX_VALUE, maximum.offset());
        assertEquals("OFFSET 0002147483647 ROWS FETCH NEXT 002147483647 ROW ONLY", maximum.expression());
        final Limit largeOffset = new Limit("limit 1 offset 0002147483648");
        assertFalse(largeOffset.isResolved());
        assertEquals("0002147483648", largeOffset.offsetLiteral());
        assertFalse(new Limit("LIMIT " + "9".repeat(100)).isResolved());
        assertThrows(IllegalArgumentException.class, () -> new Limit("l\u0131mit 1"));
    }

    @ParameterizedTest(name = "[{index}] SQL {0}")
    @ValueSource(strings = { "offset ? 'rows'", "limit ? rows", "limit ? format", "offset ?| ARRAY['id']", "limit ?& ARRAY['key']" })
    void testClauseNamesAsJsonColumnsKeepBindingsAcrossBuilderAndParser(final String expression) {
        final var result = Dsl.PSC.select("*").from("t").where(new And(SqlExpression.of(expression), new Equal("id", 123))).build();
        final String sql = "SELECT * FROM t WHERE (" + expression + ") AND (id = ?)";
        assertEquals(sql, result.query());
        assertEquals(List.of(123), result.parameters());
        assertEquals(1, ParsedSql.parse(result.query()).parameterCount(), expression);
        assertEquals(result.parameters(), new SubQuery(result.query(), result.parameters()).parameters());
        assertEquals(sql.replace("id = ?", "id = 123"), new SubQuery(result.query(), List.of(SqlExpression.of("123"))).rawSql());
    }

    @ParameterizedTest(name = "[{index}] SQL {0}")
    @ValueSource(strings = { "SELECT limit ? :key FROM t WHERE id = :id", "SELECT * FROM t WHERE offset /* op */ ? :key AND id = :id",
            "SELECT ARRAY[limit ? :key] FROM t WHERE id = :id", "SELECT * FROM t WHERE active AND (offset ? :key) AND id = :id" })
    void testJsonColumnNamesWithNamedKeysAndComments(final String sql) {
        assertEquals(List.of("key", "id"), ParsedSql.parse(sql).namedParameters(), sql);
    }

    @ParameterizedTest(name = "[{index}] tail {0}")
    @ValueSource(strings = { "LIMIT ? OFFSET ?", "LIMIT ? LOCK IN SHARE MODE", "LIMIT ? WITH TIES", "LIMIT ? FORMAT JSON", "LIMIT ?-1", "OFFSET ? ROWS",
            "OFFSET ? ROW", "OFFSET ? ROWS FETCH NEXT ? ROWS ONLY" })
    void testPaginationCountsStillBindWhenJsonOperatorsArePresent(final String tail) {
        final String prefix = "SELECT * FROM t WHERE offset ? 'key' ORDER BY id ";
        final int count = tail.indexOf('?') == tail.lastIndexOf('?') ? 1 : 2;
        assertEquals(count, ParsedSql.parse(prefix + tail).parameterCount(), tail);
        final SubQuery query = new SubQuery(prefix + tail, Collections.nCopies(count, SqlExpression.of("10")));
        assertEquals(prefix + tail.replace("?", "10"), query.rawSql(), tail);
    }

    @Test
    void testBuilderRendersJsonQuestionMarkAfterMinusAsAPredicate() {
        assertEquals("SELECT id FROM t WHERE minus ? 'key'", Dsl.PSC.select("id").from("t").where(SqlExpression.of("minus ? 'key'")).build().query());
    }
}
