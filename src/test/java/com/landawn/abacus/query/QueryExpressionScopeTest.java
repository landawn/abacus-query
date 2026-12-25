package com.landawn.abacus.query;

import static com.landawn.abacus.util.NamingPolicy.SNAKE_CASE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.CharBuffer;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class QueryExpressionScopeTest {
    @Nested
    class UnicodeIdentifiers {
        @Test
        void testUnicodeIdentifierRejectsTruncatedTriviaOnEitherSideOfEscapeKeyword() {
            final String sql = "U&\"field\" UESCAPE '!'";
            assertEquals(-1, QueryUtil.unicodeQuotedIdentifierEnd(sql, 0, true, start -> -1));
            assertEquals(-1, QueryUtil.unicodeQuotedIdentifierEnd(sql, 0, true, start -> start < 10 ? 10 : -1));
            assertEquals(sql.length(), QueryUtil.unicodeQuotedIdentifierEnd(sql, 0, true, start -> start + 1));
        }
    }

    @Nested
    class MyBatisMarkers {
        @Test
        void testAmbiguousMarkersInBracketedExpressions() {
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[0]} + #{b[1]} + #{c[2]}]"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[b[0]]} + #{b[1]}]"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[0]} + #{b[1]"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[0]} + #{b[1]} + 'x']"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("ARRAY[#{map[ 'a''b' \t ]}, #{map[\"b\"]}]"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map['a'''b']}"));
            for (final String delimiter : List.of("'", "\"", "\u0060", "[", "$", "--", "/*", "//", "*/")) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[0]} " + delimiter + "]"), delimiter);
            }
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("[#{a[0]} / 2]"));
        }

        @Test
        void testAmbiguousMarkersInCharBufferRespectTheStartingPosition() {
            final CharBuffer input = CharBuffer.wrap("prefix #tmp #{map[0]} + #{a/*b*/} #");
            final int start = input.toString().indexOf("#{a");
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(input, -1, true, true));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(input, start, true, true));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(input, start + 1, true, true));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(CharBuffer.wrap("##table #{map[0]} #"), 0, true, true));
            assertEquals(0, input.position());
        }

        @Test
        void testAmbiguousMarkersInMapKeysAndDollarTags() {
            for (final String key : List.of("a]b", "a[b", "a\"b", "a'''b")) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map['" + key + "']}"), key);
            }
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map[\"a'b\"]}"));
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("#{map['key' }"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{map[\t'key'\t]}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{map['']}"));
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{x,\n jdbcType=VARCHAR,\n mode=IN}"));
            for (final String tag : List.of("$$", "$a1$", "$tag_2$")) {
                final String marker = "#{id, " + tag + "}";
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(marker, 0, true, true), marker);
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(marker, 0, true, false), marker);
            }
            for (final String name : List.of("id$a1$", "A$tag$", "1$tag$", "_$tag$", "$a1!", "$a1")) {
                assertFalse(QueryUtil.hasAmbiguousMyBatisMarker("#{" + name + "}"), name);
            }
        }

        @Test
        void testAmbiguousMarkersRespectCommentEndAndEscapedPrefix() {
            final String sql = "-- old comment\n'https://example' = #{id,\n jdbcType=INTEGER}";
            assertFalse(QueryUtil.hasAmbiguousMyBatisMarker(sql));
            // A delimiter on the previous line could leave a region open under a different comment convention.
            for (final String delimiter : List.of("/*", "$", "[", "'", "\"", "\u0060")) {
                assertTrue(QueryUtil.hasAmbiguousMyBatisMarker("-- " + delimiter + "\n'https://example' = #{id,\n jdbcType=INTEGER}"), delimiter);
            }
            final String escaped = "\\#{text} 'https://example' = #{id,\n jdbcType=INTEGER}";
            assertTrue(QueryUtil.hasAmbiguousMyBatisMarker(escaped, escaped.indexOf('}') + 1, true, true, new QueryUtil.MyBatisMarkerContext()));
            assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! #{id */ }"));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! #{id} */"));
        }
    }

    @Nested
    class ExecutableComments {
        @Test
        void testExecutableCommentsRespectMySqlLineCommentBoundaries() {
            for (final String comment : List.of("#", "-- ", "--\t", "--\u007f")) {
                assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! 1 */ " + comment + " /*! ' */"), comment);
                assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! 1 */ " + comment + "\n /*M! ' */"), comment);
            }
            assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! 1 */ --x /*! ' */"));
            assertTrue(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! -- */"));
            assertFalse(QueryUtil.hasExecutableCommentHidingDelimiter("SELECT /*! - */"));
        }
    }

    @Nested
    class NameConversion {
        @Test
        void testConvertPropNameAppliesNamingPolicyWithinHashTableUnions() {
            final String sql = "(SELECT userAlias.firstName FROM #people userAlias UNION SELECT userAlias.lastName FROM #archive userAlias)";
            assertEquals("(SELECT user_alias.first_name FROM #people user_alias UNION SELECT user_alias.last_name FROM #archive user_alias)",
                    QueryUtil.convertPropName(sql, SNAKE_CASE));
            final String caseVariants = "(SELECT uD.firstName FROM #people uD UNION SELECT UD.lastName FROM #archive UD)";
            assertEquals("(SELECT u_d.first_name FROM #people u_d UNION SELECT ud.last_name FROM #archive ud)",
                    QueryUtil.convertPropName(caseVariants, SNAKE_CASE));
        }
    }

    @Nested
    class DollarQuotes {
        @Test
        void testDollarTagGluedToAnIdentifierCannotStartALiteral() {
            final String source = "firstName$$text$$";
            final StringBuilder sql = new StringBuilder();
            assertEquals(-1, QueryUtil.appendRawExpression(sql, source, List.of("firstName", "$$text$$"), SqlParser.tokenizer(), false, word -> "col_" + word,
                    word -> word));
            assertEquals("col_firstName$$text$$", sql.toString());
        }

        @Test
        void testUnmatchedDollarTagPreservesLaterDelimitersAndSpaces() {
            final String source = "$unmatched$ \u2003firstName + $q$ innerName\u2003moreName $q$ \u2003lastName";
            final var tokenizer = SqlParser.tokenizer();
            final StringBuilder sql = new StringBuilder();
            assertEquals(0, QueryUtil.appendRawExpression(sql, source, tokenizer.tokenize(source), tokenizer, false, SNAKE_CASE::convert, SNAKE_CASE::convert));
            assertEquals(source, sql.toString());
        }
    }

    @Nested
    class NestedNamesAndModifiers {
        @Test
        void testIncompleteModifiersAreRenderedAsColumnNames() {
            assertEquals("count(col_distinct", renderMapped("count(distinct"));
            assertEquals("count(distinct col_id)", renderMapped("count(distinct id)"));
            assertEquals("sum(col_ALL ", renderMapped("sum(ALL "));
            assertEquals("col_interval col_days", renderMapped("interval days"));
            assertEquals("col_interval :qty", renderMapped("interval :qty"));
            assertEquals("col_x + interval 3 day", renderMapped("x + interval 3 day"));
            assertEquals("col_id::type#{open", renderMapped("id::type#{open"));
        }

        @Test
        void testNestedAliasShadowingStopsAtFunctionArguments() {
            final String source = "(SELECT a.firstName FROM f(a.id) a)";
            final StringBuilder sql = new StringBuilder();
            final var tokenizer = SqlParser.tokenizer();
            QueryUtil.appendRawExpression(sql, source, tokenizer.tokenize(source), tokenizer, false, word -> "outer_" + word,
                    word -> QueryUtil.convertIdentifier(word, SNAKE_CASE), null, (word, names) -> word.contains(".") && !names.usesUnqualified("a"), false,
                    false);
            assertEquals("(select a.first_name from f(outer_a.id) a)", sql.toString());
        }

        @Test
        void testNestedExpressionsDistinguishLocalColumnsFromOuterReferences() {
            final String source = "(SELECT ownerId, ownerId.firstName FROM people)";
            final StringBuilder sql = new StringBuilder();
            final var tokenizer = SqlParser.tokenizer();
            QueryUtil.appendRawExpression(sql, source, tokenizer.tokenize(source), tokenizer, false, word -> "outer_" + word, SNAKE_CASE::convert, null,
                    (word, names) -> !names.usesUnqualified("ownerId"), false, false);
            assertEquals("(select owner_id, owner_id.first_name from people)", sql.toString());
        }

        @Test
        void testRepeatedAliasesInsideUnionHaveLocalScope() {
            final var tokenizer = SqlParser.tokenizer();
            for (final String alias : List.of("uD", "UD")) {
                final String source = "(SELECT uD.id FROM people uD UNION SELECT " + alias + ".id FROM archive " + alias + ")";
                final StringBuilder sql = new StringBuilder();
                QueryUtil.appendRawExpression(sql, source, tokenizer.tokenize(source), tokenizer, false, word -> "outer_" + word,
                        word -> QueryUtil.convertIdentifier(word, SNAKE_CASE), null, (word, names) -> word.contains(".") && !names.usesUnqualified("uD"), false,
                        false);
                final String rendered = SNAKE_CASE.convert(alias);
                assertEquals("(select u_d.id from people u_d union select " + rendered + ".id from archive " + rendered + ")", sql.toString());
            }
        }
    }

    @Nested
    class DigitLedColumns {
        @Test
        void testDigitLedColumnUsesTheRequestedOffset() {
            assertFalse(QueryUtil.isDigitLedColumnName("1.name", 2));
            assertFalse(QueryUtil.isDigitLedColumnName("t.0x1a", 2));
            assertTrue(QueryUtil.isDigitLedColumnName("t.0X1a", 2));
            assertTrue(QueryUtil.isDigitLedColumnName("t.0b10flag", 2));
            for (final String number : List.of("0", "0x7eE", "0b01", "1e3", "1.2e-3")) {
                assertFalse(QueryUtil.isDigitLedColumnName("t." + number, 2), number);
            }
            for (final String name : List.of("0x", "0x_f", "0x7FG", "0B10", "0b7", "1e", "1e3t", "1_foo", "2$part")) {
                assertTrue(QueryUtil.isDigitLedColumnName("t." + name, 2), name);
            }
        }
    }

    @Nested
    class SortKeys {
        @Test
        void testEmptySortItemBeforeAnUnclosedRegion() {
            for (final String tail : List.of("'unterminated", "\"column", "#{field", "$tag$literal")) {
                assertTrue(QueryUtil.hasEmptySortListItem("id, , " + tail), tail);
            }
            assertFalse(QueryUtil.hasEmptySortListItem("id, #{field, jdbcType=INTEGER}"));
        }
    }

    private static String renderMapped(final String source) {
        final var tokenizer = SqlParser.tokenizer();
        final StringBuilder sql = new StringBuilder();
        QueryUtil.appendRawExpression(sql, source, tokenizer.tokenize(source), tokenizer, false, word -> "col_" + word, word -> "attr_" + word);
        return sql.toString();
    }
}
