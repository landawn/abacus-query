package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.ParsedSql;

class PaginationExpressionTest {
    @Test
    void testClauseNamesAsJsonColumnsKeepBindingsAcrossBuilderAndParser() {
        for (final String expression : List.of("offset ? 'rows'", "limit ? rows", "limit ? format", "offset ?| ARRAY['id']", "limit ?& ARRAY['key']")) {
            final var result = Dsl.PSC.select("*").from("t").where(new And(SqlExpression.of(expression), new Equal("id", 123))).build();
            final String sql = "SELECT * FROM t WHERE (" + expression + ") AND (id = ?)";
            assertEquals(sql, result.query());
            assertEquals(List.of(123), result.parameters());
            assertEquals(1, ParsedSql.parse(result.query()).parameterCount(), expression);
            assertEquals(result.parameters(), new SubQuery(result.query(), result.parameters()).parameters());
            assertEquals(sql.replace("id = ?", "id = 123"), new SubQuery(result.query(), List.of(SqlExpression.of("123"))).rawSql());
        }
    }

    @Test
    void testJsonColumnNamesWithNamedKeysAndComments() {
        for (final String sql : List.of("SELECT limit ? :key FROM t WHERE id = :id", "SELECT * FROM t WHERE offset /* op */ ? :key AND id = :id",
                "SELECT ARRAY[limit ? :key] FROM t WHERE id = :id", "SELECT * FROM t WHERE active AND (offset ? :key) AND id = :id")) {
            assertEquals(List.of("key", "id"), ParsedSql.parse(sql).namedParameters(), sql);
        }
    }

    @Test
    void testMatchCountExpressionsKeepTheirPaginationSuffix() {
        for (final String text : List.of("OFFSET match + 1 ROWS", "OFFSET match + (2 * 3) ROWS FETCH NEXT 5 ROWS ONLY", "LIMIT match + 1 OFFSET 10",
                "LIMIT match(1) OFFSET 10", "LIMIT match::int OFFSET 10", "LIMIT match(1, 2) + 3 FOR UPDATE", "OFFSET glob + 1 ROWS",
                "LIMIT regexp(1) WITH TIES", "OFFSET rlike - 1 ROW")) {
            final SqlExpression clause = SqlExpression.of(text);
            assertTrue(AbstractCondition.isClause(clause), text);
            assertEquals("SELECT id FROM t " + text, new SubQuery("t", "id", clause).toString());
            assertThrows(IllegalArgumentException.class, () -> new Where(clause), text);
            assertThrows(IllegalArgumentException.class, () -> new Equal("id", clause), text);
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(clause), text);
        }
    }

    @Test
    void testMatchPredicatesIgnoreNestedClausesAndLaterSortKeys() {
        for (final String text : List.of("offset MATCH 'abc'", "offset MATCH (SELECT value FROM t LIMIT 1)", "offset MATCH 'abc' AND rows > 0",
                "limit MATCH 'abc' OR offset = 3", "offset NOT MATCH 'abc'")) {
            final SqlExpression predicate = SqlExpression.of(text);
            assertFalse(AbstractCondition.isClause(predicate), text);
            assertEquals("WHERE " + text, new Where(predicate).toString());
        }
        assertEquals("ORDER BY limit MATCH 'abc', offset DESC", new OrderBy(SqlExpression.of("limit MATCH 'abc', offset DESC")).toString());
    }

    @Test
    void testPaginationCountsStillBindWhenJsonOperatorsArePresent() {
        for (final String tail : List.of("LIMIT ? OFFSET ?", "LIMIT ? LOCK IN SHARE MODE", "LIMIT ? WITH TIES", "LIMIT ? FORMAT JSON", "LIMIT ?-1",
                "OFFSET ? ROWS", "OFFSET ? ROW", "OFFSET ? ROWS FETCH NEXT ? ROWS ONLY")) {
            final String prefix = "SELECT * FROM t WHERE offset ? 'key' ORDER BY id ";
            final int count = tail.indexOf('?') == tail.lastIndexOf('?') ? 1 : 2;
            assertEquals(count, ParsedSql.parse(prefix + tail).parameterCount(), tail);
            final SubQuery query = new SubQuery(prefix + tail, Collections.nCopies(count, SqlExpression.of("10")));
            assertEquals(prefix + tail.replace("?", "10"), query.rawSql(), tail);
        }
    }
}
