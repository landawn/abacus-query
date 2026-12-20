package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

class SqlBindingRegressionTest {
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
    void testParseMyBatisCommentsContainingQuotesOrDelimitersDoNotDistortNameExtraction() {
        final ParsedSql blockQuote = ParsedSql.parse("SELECT ARRAY[#{/* ' */id:VARCHAR}]");
        assertEquals(List.of("/* ' */id"), blockQuote.namedParameters());
        assertEquals("SELECT ARRAY[?]", blockQuote.parameterizedSql());

        final ParsedSql hintQuote = ParsedSql.parse("SELECT #{id /*+ ' */ :VARCHAR}");
        assertEquals(List.of("id /*+ ' */"), hintQuote.namedParameters());
        assertEquals("SELECT ?", hintQuote.parameterizedSql());

        final ParsedSql lineCommentQuote = ParsedSql.parse("SELECT ARRAY[#{id -- '\n, jdbcType=VARCHAR}]");
        assertEquals(List.of("id -- '"), lineCommentQuote.namedParameters());
        assertEquals("SELECT ARRAY[?]", lineCommentQuote.parameterizedSql());

        final ParsedSql blockColon = ParsedSql.parse("SELECT ARRAY[#{/* : */id:VARCHAR}]");
        assertEquals(List.of("/* : */id"), blockColon.namedParameters());
        assertEquals("SELECT ARRAY[?]", blockColon.parameterizedSql());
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
