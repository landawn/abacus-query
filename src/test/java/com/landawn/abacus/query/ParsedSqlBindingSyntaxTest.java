package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class ParsedSqlBindingSyntaxTest {
    @Nested
    class InputValidation {
        @Test
        void testParseRejectsBlankSqlDirectlyAndThroughSqlMapper() {
            final SqlMapper mapper = new SqlMapper();
            for (final String blank : List.of("\u00A0", "\u2007", "\u202F", "\u3000\u007F\u00A0")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(blank));
                assertThrows(IllegalArgumentException.class, () -> mapper.add("blank", blank));
                assertTrue(mapper.isEmpty());

                final String xml = "<sqlMapper><sql id=\"blank\"><![CDATA[" + blank + "]]></sql></sqlMapper>";
                final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                        () -> SqlMapper.loadFrom(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))));
                assertTrue(error.getMessage().contains("definition 'blank'"));
            }
        }
    }

    @Nested
    class MyBatisKeys {
        @Test
        void testInvalidMarkersCannotConsumeBracesFromDollarQuotedText() {
            for (final String sql : List.of("SELECT #{a AND d = $$}$$", "SELECT ARRAY[#{a, d = $$}$$]", "SELECT ARRAY[$$]$$, #{a] + x}")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
            }
            assertEquals(List.of("x"), ParsedSql.parse("SELECT ARRAY[$$]$$, #{x}]").namedParameters());
        }

        @Test
        void testMyBatisOptionsAndBracketedKeysStayInsideTheirBindings() {
            final ParsedSql sql = ParsedSql.parse("SELECT #{a, option=?} + #{row[0]}, arr[#{ids[1]}]");
            assertEquals("SELECT ? + ?, arr[?]", sql.parameterizedSql());
            assertEquals(List.of("a", "row[0]", "ids[1]"), sql.namedParameters());
            assertArrayEquals(new int[0], sql.positionalParameterOffsets());

            final ParsedSql paths = ParsedSql.parse("SELECT #{[a]}, #{a.[b]}, #{a[?]}");
            assertEquals("SELECT ?, ?, ?", paths.parameterizedSql());
            assertEquals(List.of("[a]", "a.[b]", "a[?]"), paths.namedParameters());

            final ParsedSql adjacent = ParsedSql.parse("SELECT #{a}#{b, jdbcType=BIGINT}.[amount]");
            assertEquals("SELECT ? ?.[amount]", adjacent.parameterizedSql());
            assertEquals(List.of("a", "b"), adjacent.namedParameters());
        }

        @Test
        void testParseMyBatisCommentsContainingQuotesOrDelimitersDoNotDistortNameExtraction() {
            final ParsedSql blockQuote = ParsedSql.parse("SELECT ARRAY[#{/* ' */id:VARCHAR}]");
            assertEquals(List.of("id"), blockQuote.namedParameters());
            assertEquals("SELECT ARRAY[?]", blockQuote.parameterizedSql());

            final ParsedSql hintQuote = ParsedSql.parse("SELECT #{id /*+ ' */ :VARCHAR}");
            assertEquals(List.of("id"), hintQuote.namedParameters());
            assertEquals("SELECT ?", hintQuote.parameterizedSql());

            final ParsedSql lineCommentQuote = ParsedSql.parse("SELECT ARRAY[#{id -- '\n, jdbcType=VARCHAR}]");
            assertEquals(List.of("id"), lineCommentQuote.namedParameters());
            assertEquals("SELECT ARRAY[?]", lineCommentQuote.parameterizedSql());

            final ParsedSql blockColon = ParsedSql.parse("SELECT ARRAY[#{/* : */id:VARCHAR}]");
            assertEquals(List.of("id"), blockColon.namedParameters());
            assertEquals("SELECT ARRAY[?]", blockColon.parameterizedSql());
        }

        @Test
        void testParseMyBatisQuotedMapKeysKeepDelimitersBeforeMetadata() {
            for (final String name : List.of("map['x:y']", "map[\"a,b\"]", "map[`a:b,c`]", "map['it''s,ok:}'].id", "row['a,b']['c:d']")) {
                final ParsedSql select = ParsedSql.parse("SELECT #{" + name + ":VARCHAR}, ARRAY[#{" + name + ", jdbcType=VARCHAR}]");
                assertEquals(List.of(name, name), select.namedParameters());
                assertEquals("SELECT ?, ARRAY[?]", select.parameterizedSql());
                assertEquals(2, select.parameterCount());

                final ParsedSql call = ParsedSql.parse("{#{ " + name + ", mode=OUT } = call p(#{arg})}");
                assertEquals(List.of(name, "arg"), call.namedParameters());
                assertEquals("{? = call p(?)}", call.parameterizedSql());
            }
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT #{map['x:\u200B']}"));

            // Quoted map keys split across multiple tokens keep their delimiters before metadata too.
            final ParsedSql splitColon = ParsedSql.parse("SELECT #{ map['a:b'] : VARCHAR }");
            assertEquals(List.of("map['a:b']"), splitColon.namedParameters());
            assertEquals("SELECT ?", splitColon.parameterizedSql());

            final ParsedSql splitComma = ParsedSql.parse("SELECT #{ map['a b:c'], jdbcType=VARCHAR }");
            assertEquals(List.of("map['a b:c']"), splitComma.namedParameters());
            assertEquals("SELECT ?", splitComma.parameterizedSql());
        }

        @Test
        void testParseNonbreakingSpacesFollowTheOtherMyBatisWhitespaceRules() {
            for (final String space : List.of("\u00A0", "\u2007", "\u202F")) {
                final String blank = "#{" + space + "}";
                final String splitBlank = "#{ " + space + " }";
                final ParsedSql parsed = ParsedSql
                        .parse("SELECT " + blank + ", " + splitBlank + ", #{" + space + "id" + space + ":INTEGER}, ARRAY[#{" + space + "x" + space + "}]");
                assertEquals(List.of("id", "x"), parsed.namedParameters());
                assertEquals("SELECT " + blank + ", " + splitBlank + ", ?, ARRAY[?]", parsed.parameterizedSql());
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT #{" + space + ", mode=OUT}"));
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT #{" + space + "\u0000id}"));
            }
        }
    }

    @Nested
    class QuotedAndCommentedTokens {
        @Test
        void testAdjacentDollarQuotesCannotEndASubscriptOrExposeMarkers() {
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
        void testALoneDollarTagAfterACompleteLiteralDoesNotHideTheNextBinding() {
            final String sql = "SELECT ARRAY[$$first$$$tag$, :visible]";
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(List.of("visible"), parsed.namedParameters());
            assertEquals(sql.replace(":visible", "?"), parsed.parameterizedSql());
        }

        @Test
        void testRetainedCommentsDoNotSetTheFollowingLinesCommentState() {
            for (final String prefix : List.of("SELECT credit --debit // note\n", "SELECT credit --#\n", "SELECT 1 /* /* # */ */ ",
                    "SELECT a // c --debit\n")) {
                final ParsedSql parsed = ParsedSql.parse(prefix + "WHERE id = :id /* a\nb */ AND x = 1");
                assertEquals(List.of("id"), parsed.namedParameters());
                assertTrue(parsed.parameterizedSql().endsWith("WHERE id = ? AND x = 1"), parsed.parameterizedSql());
            }
        }

        @Test
        void testSecondDollarQuoteCanContinueAcrossAHashLine() {
            // PostgreSQL reads '#' as XOR. MySQL ends its comment at the newline and sees the binding.
            final String query = "SELECT x # $a$x$a$$b$\n ?\n $b$\nFROM t WHERE a = :a";
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(query));
            assertEquals(List.of("a"), ParsedSql.parse("SELECT x # $a$x$a$$b$' $b$\nFROM t WHERE a = :a").namedParameters());
        }

        @Test
        void testTableHintsBeforeTempTablesRetainTheRestOfTheQuery() {
            for (final String table : List.of(".dbo.t WITH (NOLOCK)", "..t TABLESAMPLE (10 PERCENT)", "s, .dbo.t WITH (NOLOCK)")) {
                final String prefix = "SELECT * FROM " + table + ", #temp WHERE id = ";
                assertEquals(prefix + "?", ParsedSql.parse(prefix + ":id").parameterizedSql(), table);
                assertEquals(List.of("id"), ParsedSql.parse(prefix + ":id").namedParameters(), table);
            }
        }

        @Test
        void testUnmatchedTagsAndTypedStringsKeepFollowingBindings() {
            for (final String value : List.of("$$total", "$tag$total", "q'-42'", "nQ'!no closer'", "q'.5'")) {
                final String prefix = "SELECT " + value + " FROM t WHERE id=";
                assertEquals(List.of("id"), ParsedSql.parse(prefix + ":id").namedParameters(), value);
                assertEquals(List.of("id"), ParsedSql.parse(prefix + "#{id}").namedParameters(), value);
                assertArrayEquals(new int[] { prefix.length() }, ParsedSql.parse(prefix + "?").positionalParameterOffsets(), value);
            }
            assertEquals(List.of("id"), ParsedSql.parse("SELECT $$?$$, $q$:x$q$, q'!it's ?!', :id").namedParameters());
        }
    }

    @Nested
    class JsonAndOperators {
        @Test
        void testExplicitOperatorSymbolsDoNotAddPositionalBindings() {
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
        void testJsonKeysAndQuotedValuesDoNotAddBindings() {
            final String prefix = "SELECT ARRAY[JSON_OBJECT('k':$$?$$), ";
            assertArrayEquals(new int[] { prefix.length() }, ParsedSql.parse(prefix + "?]").positionalParameterOffsets());
            assertEquals(List.of("key"), ParsedSql.parse("SELECT ARRAY[JSON_OBJECT(:key:$$?$$)]").namedParameters());
            for (final String sql : List.of("SELECT JSON_OBJECT($$k$$:val)", "SELECT ARRAY[JSON_OBJECT($$k$$:val)]")) {
                assertEquals(sql, ParsedSql.parse(sql).parameterizedSql());
                assertEquals(0, ParsedSql.parse(sql).parameterCount());
            }
            for (final String key : List.of("a[0]", "map['k']")) {
                final ParsedSql json = ParsedSql.parse("SELECT JSON_OBJECT(#{" + key + "}:[a#{b}]) FROM t");
                assertEquals(List.of(key), json.namedParameters());
                assertEquals("SELECT JSON_OBJECT(?:[a#{b}]) FROM t", json.parameterizedSql());
            }
        }

        @Test
        void testOperatorClosingParenthesisIntroducesTheRightOperand() {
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
    }

    @Nested
    class RepeatedNames {
        @Test
        void testMarkerOrderWithRepeatedNamesAndNestedOperators() {
            final ParsedSql named = ParsedSql.parse("SELECT 'a', :item, :item, :Item, :other, :item", null);
            assertEquals(List.of("item", "item", "Item", "other", "item"), named.namedParameters());
            assertEquals("SELECT 'a', ?, ?, ?, ?, ?", named.parameterizedSql());
            final String nested = "SELECT ?- " + "(".repeat(24) + "?::line" + ")".repeat(24) + ", '??', ?";
            final ParsedSql parsed = ParsedSql.parse(nested, null);
            assertEquals(2, parsed.parameterCount());
            assertTrue(Arrays.equals(new int[] { nested.indexOf("?::"), nested.lastIndexOf('?') }, parsed.positionalParameterOffsets()));
            assertEquals(1, ParsedSql.parse("SELECT '?' AS c, ?", null).parameterCount());
            assertEquals(2, ParsedSql.parse("SELECT ?- ((?::line)", null).parameterCount());
        }
    }

    @Nested
    class ParameterOffsets {
        @Test
        void testParseLazilyResolvedOffsetsStayIndependentForDenseAndSparseBindings() {
            for (final int count : new int[] { 2, 4096 }) {
                final String sql = "SELECT ARRAY[" + "?,".repeat(count - 1) + "?], qty[?] /* gap */ FROM orders WHERE id = ?";
                final ParsedSql parsed = ParsedSql.parse("   " + sql + "  ");
                final int[] expected = new int[count + 2];
                int position = -1;
                for (int i = 0; i < expected.length; i++) {
                    position = sql.indexOf('?', position + 1);
                    expected[i] = position;
                }
                assertEquals(expected.length, parsed.parameterCount());
                final int[] offsets = parsed.positionalParameterOffsets();
                assertArrayEquals(expected, offsets);
                offsets[0] = -1;
                assertArrayEquals(expected, parsed.positionalParameterOffsets());
            }

            final String mixed = "SELECT ARRAY['?', ?], doc ? 'key', /* ? */ ? FROM orders";
            assertArrayEquals(new int[] { mixed.indexOf("?]"), mixed.lastIndexOf('?') }, ParsedSql.parse(mixed).positionalParameterOffsets());
        }

        @Test
        void testPositionalOffsetsInSubscriptsAndUnfinishedJsonExpressions() {
            final String array = "SELECT ARRAY[? -- ?\n, ?]";
            assertArrayEquals(new int[] { array.indexOf('?'), array.lastIndexOf('?') }, ParsedSql.parse(array).positionalParameterOffsets());
            for (final String sql : List.of("SELECT JSON_OBJECT(KEY ?", "SELECT JSON_OBJECT(KEY value ? COALESCE(", "SELECT JSON_OBJECT(KEY value ? foo",
                    "SELECT ARRAY[JSON_OBJECT(KEY value ? arr[idx] VALUE ?)]", "SELECT arr[?", "SELECT ARRAY[? ,", "SELECT ?- ?::text []::line",
                    "SELECT cost$usd[?]")) {
                assertArrayEquals(new int[] { sql.lastIndexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets(), sql);
            }
        }
    }
}
