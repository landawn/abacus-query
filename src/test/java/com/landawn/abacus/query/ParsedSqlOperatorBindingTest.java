package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.TestBase;

public class ParsedSqlOperatorBindingTest extends TestBase {
    @Test
    void testBlankMarkerBetweenPositionalBindings() {
        final ParsedSql joined = ParsedSql.parse("SELECT ? , #{ } FROM t WHERE b = ?");
        assertEquals(2, joined.parameterCount());
        assertEquals("SELECT ? , #{ } FROM t WHERE b = ?", joined.parameterizedSql());
    }

    @Test
    void testBlankMyBatisMarkerIsNotBound() {
        final ParsedSql blankMarker = ParsedSql.parse("SELECT #{} FROM dual");
        assertEquals(0, blankMarker.parameterCount());
        assertTrue(blankMarker.parameterizedSql().contains("#{}"), blankMarker.parameterizedSql());
    }

    @Test
    void testIncompleteSubscriptPreservesMarkerText() {
        // An incomplete comma-separated subscript falls through to the general classifier.
        final ParsedSql openSubscript = ParsedSql.parse("SELECT ARRAY[?, FROM t");
        assertTrue(openSubscript.parameterizedSql().contains("ARRAY[?,"), openSubscript.parameterizedSql());
    }

    @Test
    void testJsonOperatorBeforeQuotedKey() {
        // "doc ? 'key'" is a JSON operator, not a positional binding.
        final ParsedSql json = ParsedSql.parse("SELECT doc ? 'key' FROM t");
        assertEquals(0, json.parameterCount());
        assertTrue(json.parameterizedSql().contains("doc ?"), json.parameterizedSql());
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @MethodSource("postfixAndSubscriptBindings")
    void testPostfixClausesAndSubscripts(final String sql, final int count) {
        assertEquals(count, ParsedSql.parse(sql).parameterCount());
    }

    private static Stream<Arguments> postfixAndSubscriptBindings() {
        return Stream.of(Arguments.of("SELECT ARRAY[?, ] FROM t", 1), Arguments.of("SELECT * FROM t WHERE name ILIKE ? COLLATE \"C\"", 1),
                Arguments.of("SELECT sum(x) OVER (ORDER BY d RANGE BETWEEN ? PRECEDING AND ? FOLLOWING) FROM t", 2), Arguments.of("SELECT ?::line FROM t", 1),
                Arguments.of("SELECT sum(x) OVER (ORDER BY d RANGE ?) FROM t", 1));
    }
}
