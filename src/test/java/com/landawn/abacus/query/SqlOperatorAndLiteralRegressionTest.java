package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

class SqlOperatorAndLiteralRegressionTest {

    @Test
    void explicitOperatorSymbolsDoNotAddPositionalBindings() {
        for (final String operator : List.of("OPERATOR(?)", "operator ( ? )", "OPERATOR(pg_catalog.?)", "OPERATOR(\"pg_catalog\".?)",
                "OPERATOR(pg_catalog /* schema */ . ?|)", "OPERATOR(pg_catalog.?&)")) {
            final String prefix = "SELECT doc " + operator + " ";
            assertEquals(0, ParsedSql.parse(prefix + "keys FROM docs").parameterCount(), operator);

            final ParsedSql named = ParsedSql.parse(prefix + ":keys FROM docs");
            assertEquals(List.of("keys"), named.namedParameters(), operator);
            assertEquals(1, named.parameterCount(), operator);
            assertEquals("SELECT doc " + operator.replace(" /* schema */", "") + " ? FROM docs", named.parameterizedSql(), operator);

            final ParsedSql mybatis = ParsedSql.parse(prefix + "#{keys} FROM docs");
            assertEquals(named.parameterizedSql(), mybatis.parameterizedSql(), operator);
            assertEquals(named.namedParameters(), mybatis.namedParameters(), operator);
        }
    }

    @Test
    void operatorClosingParenthesisIntroducesTheRightOperand() {
        for (final String operator : List.of("?", "??", "??|", "@??", "||", "=")) {
            final String sql = "SELECT ? OPERATOR(pg_catalog." + operator + ") ? result FROM docs";
            assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets(), sql);
        }
        final String array = "SELECT ARRAY[doc OPERATOR(pg_catalog.?) ?, doc OPERATOR(pg_catalog.??) ?||'x']";
        assertArrayEquals(new int[] { array.indexOf("?, "), array.lastIndexOf('?') }, ParsedSql.parse(array).positionalParameterOffsets());

        // A function named operator still takes an ordinary parameter.
        assertEquals(3, ParsedSql.parse("SELECT operator(?), app.operator(?), app . operator(?) FROM docs").parameterCount());
        assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT operator(?) FROM docs WHERE id = :id"));
    }

    @Test
    void adjacentDollarQuotesCannotEndASubscriptOrExposeMarkers() {
        for (final String literals : List.of("$$first$$$$] ? :hidden #{hidden}$$", "$x$first$x$$y$] ? :hidden #{hidden}$y$",
                "$x$" + "a".repeat(1024) + "$x$$$second$$$$] ? :hidden #{hidden}$$")) {
            final String group = "ARRAY[" + literals + ", :visible]";
            final String sql = "SELECT " + group + " FROM t";
            assertEquals(group, SqlParser.nextToken(sql, 6));
            assertEquals(sql.indexOf(" FROM"), SqlParser.nextTokenEndIndex(sql, 6));
            assertEquals(sql.indexOf("FROM"), SqlParser.indexOfToken(sql, "FROM"));
            assertEquals(List.of("SELECT", " ", group, " ", "FROM", " ", "t"), SqlParser.tokenize(sql));

            final ParsedSql named = ParsedSql.parse(sql);
            assertEquals(List.of("visible"), named.namedParameters());
            final String positional = sql.replace(":visible", "?");
            assertEquals(positional, named.parameterizedSql());
            assertArrayEquals(new int[] { positional.lastIndexOf('?') }, ParsedSql.parse(positional).positionalParameterOffsets());

            final ParsedSql mybatis = ParsedSql.parse(sql.replace(":visible", "#{visible}"));
            assertEquals(positional, mybatis.parameterizedSql());
            assertEquals(List.of("visible"), mybatis.namedParameters());
        }
    }

    @Test
    void secondDollarQuoteCanContinueAcrossAHashLine() {
        // PostgreSQL reads '#' as XOR. MySQL ends its comment at the newline and sees the binding.
        final String query = "SELECT x # $a$x$a$$b$\n ?\n $b$\nFROM t WHERE a = :a";
        assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(query));
        assertEquals(List.of("a"), ParsedSql.parse("SELECT x # $a$x$a$$b$' $b$\nFROM t WHERE a = :a").namedParameters());
    }

    @Test
    void aLoneDollarTagAfterACompleteLiteralDoesNotHideTheNextBinding() {
        final String sql = "SELECT ARRAY[$$first$$$tag$, :visible]";
        final ParsedSql parsed = ParsedSql.parse(sql);
        assertEquals(List.of("visible"), parsed.namedParameters());
        assertEquals(sql.replace(":visible", "?"), parsed.parameterizedSql());
    }
}
