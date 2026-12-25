package com.landawn.abacus.query.condition;

import static com.landawn.abacus.util.NamingPolicy.SNAKE_CASE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Identifier conversion and SQL token boundaries around comments, expressions and markers. */
class SqlExpressionFragmentTest {

    @Test
    void testFunctionArgumentsTerminateCommentsInOrder() {
        assertEquals("COUNT(id -- tail\n)", SqlExpression.count("id -- tail"));
        assertEquals("CONCAT(a -- one\n, b -- two\n)", SqlExpression.concat("a -- one", "b -- two"));
        assertEquals("REPLACE(a -- one\n, b -- two\n, c -- three\n)", SqlExpression.replace("a -- one", "b -- two", "c -- three"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> SqlExpression.replace("a", "", "")).getMessage().contains("Argument 2"));
    }

    @Test
    void testNestedCommentsAndBracedSuffixesPreserveTokenBoundaries() {
        final String comment = "/* a /* b */ c */";
        for (final String literal : List.of("$$x  y$$", "'x'\n'y'", "'C:\\'")) {
            assertEquals(comment + " first_name = " + literal, SqlExpression.of(comment + " firstName = " + literal).toSql(SNAKE_CASE));
        }
        assertEquals("first_name " + comment, SqlExpression.of("firstName " + comment + " -- note").toSql(SNAKE_CASE));
        assertEquals("first_name", SqlExpression.of("firstName /* ordinary */").toSql(SNAKE_CASE));
        assertEquals("a$E'x\\' || 'myCol' AND firstName = 1", SqlExpression.of("a$E'x\\' || 'myCol' AND firstName = 1").toSql(SNAKE_CASE));
        assertEquals("${schema}.${table}.first_name", SqlExpression.of("${schema}.${table}.firstName").toSql(SNAKE_CASE));
        assertEquals("${table}.first_name:: myType", SqlExpression.of("${table}.firstName:: myType").toSql(SNAKE_CASE));
        assertEquals("${table}.first_name::mySchema . myType", SqlExpression.of("${table}.firstName::mySchema . myType").toSql(SNAKE_CASE));
        assertEquals("#{val}:: myType", SqlExpression.of("#{val}:: myType").toSql(SNAKE_CASE));
    }

    @ParameterizedTest(name = "[{index}] name {0}")
    @ValueSource(strings = { "t.`#{a`", "t.[#{a]", "\"T\".`#{a`", "\"T\".[#{a]" })
    void testDelimitedNamesKeepMarkerPrefixesVerbatim(final String name) {
        assertEquals(name + ", first_name = #{b}", SqlExpression.of(name + ", firstName = #{b}").toSql(SNAKE_CASE));
    }

    @ParameterizedTest(name = "[{index}] SQL {0}")
    @ValueSource(strings = { "CAST(x AS ${schema}.myType)", "CAST(x AS ${a}.${b}.myType)", "x :: ${schema}.myType", "x collate ${schema}.myCollation" })
    void testCastTypesAndCollationsWithMarkersRemainVerbatim(final String expr) {
        assertEquals(expr, SqlExpression.of(expr).toSql(SNAKE_CASE));
    }

    @Test
    void testNestedMarkerOperatorsDoNotChangeColumnBoundaries() {
        assertEquals("#{a}#{b::c} . first_name", SqlExpression.of("#{a}#{b::c} . firstName").toSql(SNAKE_CASE));
        assertEquals("#{items}[sort_idx]:: myType", SqlExpression.of("#{items}[sortIdx]:: myType").toSql(SNAKE_CASE));
    }

    @ParameterizedTest(name = "[{index}] prefix {0}")
    @ValueSource(strings = { "${schema}.${table}.arr", "#{a}#{b}" })
    void testSubscriptsAfterMarkersUseTheNamingPolicy(final String prefix) {
        assertEquals(prefix + "[first_idx][second_idx]", SqlExpression.of(prefix + "[firstIdx][secondIdx]").toSql(SNAKE_CASE));
    }
}
