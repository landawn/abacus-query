package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ParsedSqlMarkerContextTest {

    @Nested
    class ProceduralStatements {

        @ParameterizedTest(name = "Truncated PL/SQL header {0}")
        @ValueSource(strings = { "<<", "<<main", "<<main>>", "CREATE", "CREATE OR REPLACE", "BEGIN /* open" })
        void testPartialProceduralHeaderDoesNotInventATerminator(final String header) {
            final ParsedSql parsed = ParsedSql.parse(header + ";");
            assertFalse(parsed.isDataOperation());
            assertEquals(header, parsed.parameterizedSql());
            assertEquals(0, parsed.parameterCount());
        }
    }

    @Nested
    class SubscriptOffsets {

        @Test
        void testSubscriptOffsetsExcludeQualifiedIdentifiersAndMyBatisPropertyPaths() {
            for (final String sql : List.of("SELECT #{key, jdbcType=VARCHAR}::[name], arr[?]", "SELECT #{x[2]}.abc[?]", "SELECT #{x[2]}.[foo], arr[?]")) {
                assertArrayEquals(new int[] { sql.lastIndexOf('[') }, ParsedSql.subscriptOpeningOffsets(sql, SqlParser.tokenizer()), sql);
            }
        }

        @Test
        void testSubscriptOffsetsResumeAfterMalformedMarkerContinuation() {
            final String sql = "SELECT #{ a 'bad' }[?]";
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql));
            // The offset scanner only locates brackets. Malformed marker diagnostics belong to parse().
            assertArrayEquals(new int[] { sql.lastIndexOf('[') }, ParsedSql.subscriptOpeningOffsets(sql, SqlParser.tokenizer()));
        }

        @Test
        void testSubscriptExplicitOperatorLeavesRightHandBinding() {
            for (final String sql : List.of("SELECT ARRAY[doc OPERATOR(pg_catalog.?) ?]", "SELECT ARRAY[doc OPERATOR(??) ?]")) {
                assertBindings(sql, sql.lastIndexOf('?'));
            }
        }

        @Test
        void testSubscriptGeometricCastRecognizesOnlyScalarLineValues() {
            assertBindings("SELECT arr[?| item::line ARRAY [ 3 ]::line]");
            for (final String sql : List.of("SELECT arr[?| item::line ARRAY [ 3 ]::text]", "SELECT arr[?| item::line ARRAY [n]]",
                    "SELECT arr[?| CAST(x AS line[])]")) {
                assertBindings(sql, sql.indexOf('?'));
            }
        }
    }

    @Nested
    class RowLimits {

        @ParameterizedTest(name = "Incomplete count expression {0}")
        @ValueSource(strings = { "SELECT TOP((SELECT ?", "SELECT TOP(ABS(?+1", "SELECT TOP(?+1", "SELECT TOP(1) ?", "SELECT TOP(SELECT ?" })
        void testIncompleteRowLimitStillExposesTheParameter(final String sql) {
            // A fragment parser may see the statement before the expression or projection is complete.
            assertBindings(sql, sql.indexOf('?'));
        }

        @Test
        void testProjectionBindingAfterRowLimitExpression() {
            for (final String sql : List.of("SELECT TOP(@n) WITH TIES ?", "SELECT TOP(.1) PERCENT ?", "SELECT TOP(@@n) ?")) {
                assertBindings(sql, sql.indexOf('?'));
            }
            final String counted = "SELECT TOP(?) WITH TIES ?";
            assertBindings(counted, counted.indexOf('?'), counted.lastIndexOf('?'));
        }

        @Test
        void testSkipWithMalformedMyBatisKeyRejectsUnfinishedBindings() {
            for (final String sql : List.of("SELECT SKIP ? #{", "SELECT SKIP ? #{ 'bad' }", "SELECT SKIP ? #{ @", "SELECT SKIP ? #{key")) {
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
                assertTrue(failure.getMessage().contains("Malformed iBatis/MyBatis parameter"), failure.getMessage());
            }
        }
    }

    @Nested
    class JsonOperatorsAndClauses {

        @ParameterizedTest(name = "Clause-like column in {0}")
        @ValueSource(strings = { "SELECT CASE WHEN offset ? 'x' THEN limit ? 'y' ELSE minus ? 'z' END", "SELECT * FROM t WHERE a IS DISTINCT FROM offset ? 'k'",
                "SELECT * FROM t WHERE a IS NOT DISTINCT FROM limit ? 'k'", "SELECT * FROM t WHERE NOT limit ? 'k'",
                "SELECT * FROM t GROUP BY id HAVING offset ? 'k'", "SELECT CASE LIMIT ? 'key' WHEN true THEN 1 END",
                "SELECT * FROM t WHERE name LIKE offset ? 'x'", "SELECT * FROM t WHERE name ILIKE limit ? 'x'", "SELECT range ? 'key', groups ? 'value'" })
        void testClauseKeywordsCanNameJsonOperands(final String sql) {
            assertBindings(sql);
        }

        @ParameterizedTest(name = "JSON key expression {0}")
        @ValueSource(strings = { "doc ? escape", "doc ? escape alias", "_utf8 ? N'abc'", "_utf8 ? regexp", "doc ? escape OPERATOR(pg_catalog.||) 'x'",
                "doc ? escape OVERLAPS ('x', 'y')", "_utf8 ? sounds alike", "_utf8 ? sounds likeable", "_utf8 ? member offer" })
        void testJsonKeyCanResembleAnEscapeClauseOrCharacterSetOperator(final String projection) {
            assertBindings("SELECT " + projection);
        }

        @Test
        void testEscapeExpressionCanSupplyAnotherBinding() {
            final String sql = "SELECT name LIKE _utf8 ? ESCAPE ?";
            assertBindings(sql, sql.indexOf('?'), sql.lastIndexOf('?'));
            for (final String pattern : List.of("SELECT name ILIKE _utf8 ? ESCAPE ('%')", "SELECT name LIKE _utf8 ? ESCAPE $$!$$",
                    "SELECT name LIKE _utf8 ? ESCAPE U&'x'")) {
                assertBindings(pattern, pattern.indexOf('?'));
            }
            for (final String key : List.of("#{sep}", ":sep")) {
                final String mixed = "SELECT name LIKE _utf8 ? ESCAPE " + key;
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(mixed));
                assertTrue(failure.getMessage().contains("Cannot mix parameter styles"), failure.getMessage());
            }
        }

        @ParameterizedTest(name = "JSON query continuation {0}")
        @ValueSource(strings = { "INTERSECT SELECT ?", "EXCEPT SELECT ?", "ORDER BY ?", "LIMIT ?", "OFFSET ?", "FETCH FIRST ? ROWS ONLY", "RETURNING json" })
        void testJsonArrayParenthesizedQueryKeepsBindingsInSourceOrder(final String continuation) {
            final String sql = "SELECT JSON_ARRAY((SELECT ?) " + continuation + ")";
            assertBindings(sql, IntStream.range(0, sql.length()).filter(i -> sql.charAt(i) == '?').toArray());
        }

        @Test
        void testJsonArrayScalarSubqueryCanBeFollowedByAValue() {
            final String sql = "SELECT JSON_ARRAY((SELECT ?), ? FORMAT JSON)";
            assertBindings(sql, sql.indexOf('?'), sql.lastIndexOf('?'));
        }

        @Test
        void testJsonConstructorsDistinguishKeysFromValueOptions() {
            for (final String name : List.of("format", "without", "absent")) {
                assertBindings("SELECT JSON_ARRAY(doc ? " + name + ")");
            }
            for (final String fragment : List.of("format", "without", "absent on")) {
                assertBindings("SELECT JSON_ARRAY(doc ? " + fragment);
            }
            for (final String sql : List.of("SELECT JSON_ARRAY(doc ? NULL ON NULL)", "SELECT JSON_SCALAR(?)",
                    "SELECT JSON_ARRAY(WITH x AS (SELECT ?) SELECT * FROM x)")) {
                assertBindings(sql, sql.indexOf('?'));
            }
            final String values = "SELECT JSON_ARRAY(VALUES (?), (?))";
            assertBindings(values, values.indexOf('?'), values.lastIndexOf('?'));
        }

        @Test
        void testJsonObjectValueColumnBeforeTypedKeyBinding() {
            final ParsedSql parsed = ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? #{k:VARCHAR, javaType=String} VALUE 1)");
            assertEquals("SELECT JSON_OBJECT(KEY value ? ? VALUE 1)", parsed.parameterizedSql());
            assertEquals(List.of("k"), parsed.namedParameters());
            assertEquals(1, parsed.parameterCount());
        }

        @Test
        void testValuesParameterRemainsABindingBeforePostfixClauses() {
            for (final String sql : List.of("SELECT (VALUES ?", "SELECT (VALUES ? FORMAT JSON)", "SELECT (VALUES ? COLLATE \"C\")",
                    "SELECT (VALUES ? AT TIME ZONE 'UTC')")) {
                assertBindings(sql, sql.indexOf('?'));
            }
        }

        @Test
        void testCanFollowJsonQuestionOperatorDistinguishesKeysFromClauses() {
            for (final String key : List.of("row", "rows", "first", "last", "next", "lower", "key", "'key'", "`key`", "\"key\"", "[key]", "$$key$$", "N'key'",
                    "?", "?|", "(key)", ":key", "#{key}")) {
                assertTrue(ParsedSql.canFollowJsonQuestionOperator(key), key);
            }
            for (final String clause : List.of(":", "::", "AS", "BY", "IS", "IN", "AND", "FOR", "NOT", "ASC", "TOP", "ALL", "ANY", "FROM", "JOIN", "THEN",
                    "DESC", "ONLY", "SOME", "ORDER", "UNION", "MINUS", "USING", "NULLS", "HAVING", "OFFSET", "EXCEPT", "RETURNING", "INTERSECT", "AS`alias`")) {
                assertFalse(ParsedSql.canFollowJsonQuestionOperator(clause), clause);
            }
        }
    }

    @Nested
    class GeometricOperators {

        @ParameterizedTest(name = "Binding before {0}")
        @ValueSource(strings = { "value::line [1]::text", "value::text [1]", "value::int ARRAY []", "item::line[1]", "value::pg_catalog.",
                "value::line [2][3]::text", "line'(0,0),(1,1)'::text", "line", "item::pg_catalog", "value::time without" })
        void testGeometricOperatorRequiresExplicitScalarType(final String operand) {
            final String sql = "SELECT ?| " + operand;
            assertBindings(sql, sql.indexOf('?'));
        }

        @Test
        void testGeometricOperandCanCarryItsOwnBinding() {
            final String scalar = "SELECT ?| CAST(? AS pg_catalog.line)";
            assertBindings(scalar, scalar.lastIndexOf('?'));
            for (final String sql : List.of("SELECT ?| CAST(? AS pg_catalog.line[])", "SELECT ?| CAST(? AS pg_catalog.line ARRAY)")) {
                assertBindings(sql, sql.indexOf('?'), sql.lastIndexOf('?'));
            }
        }

        @Test
        void testGeometricOperatorWithTypedMyBatisBinding() {
            for (final String cast : List.of("::line", " ::lseg")) {
                final ParsedSql parsed = ParsedSql.parse("SELECT ?| #{value, jdbcType=OTHER}" + cast);
                assertEquals("SELECT ?| ?" + cast, parsed.parameterizedSql());
                assertEquals(List.of("value"), parsed.namedParameters());
                assertEquals(1, parsed.parameterCount());
            }
            // Without a geometric cast, ?| starts with a positional binding and mixing styles is rejected.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ?| #{value, jdbcType=OTHER}"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ?| #{value, jdbcType=OTHER} ::int"));
        }

        @ParameterizedTest(name = "Geometric operator before {0}")
        @ValueSource(strings = { "value::line [1]::line", "value::text [1]::lseg", "value::text ARRAY [2]::line", "value::pg_catalog.line",
                "value::line [2][3]::lseg", "value::int [ 3 ]::line", "value::char varying::line", "value::bit varying::line",
                "data::time(3) with time zone::line", "value::time without time zone::line", "line'(0,0),(1,1)'::lseg", "point(x)::line",
                "line U&'(0,0),(1,1)'", "line n'(0,0),(1,1)'", "line e'(0,0),(1,1)'", "line N'(0,0),(1,1)'", "U&'(0,0),(1,1)'::line" })
        void testGeometricCastUsesFinalScalarType(final String operand) {
            final String sql = "SELECT ?| " + operand + " FROM t WHERE id = ?";
            assertBindings(sql, sql.lastIndexOf('?'));
        }
    }

    private static void assertBindings(final String sql, final int... offsets) {
        final ParsedSql parsed = ParsedSql.parse(sql);
        assertTrue(parsed.isDataOperation(), sql);
        assertEquals(sql, parsed.parameterizedSql(), sql);
        assertEquals(offsets.length, parsed.parameterCount(), sql);
        assertArrayEquals(offsets, parsed.positionalParameterOffsets(), sql);
        assertTrue(parsed.namedParameters().isEmpty(), sql);
    }
}
