package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.AbstractMap;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DynamicQueryFragmentTest {

    @Nested
    class FragmentBoundaries {

        @ParameterizedTest(name = "Open quote before {0}")
        @ValueSource(strings = { "color IN ('#a', '')", "color IN ('#a', '#-')", "color IN ('#a','#b')", "color IN ('#a', 'b')", "color = B'#foo'",
                "color = b'#foo'", "color = q'[a#b]'", "color = Q'[a#b]'", "a = '?# x'", "color = '#='", "a = 'z--'", "a = 'x''#tag'", "a = '#x' || '#y'",
                "\"x y\" = '#a'", "\"a\"\"b\" = '#a'", "x='a -- ' AND y=' -- '" })
        void testCommentExposedByEarlierQuoteEndsBeforeFollowingPredicate(final String fragment) {
            // The first apostrophe can close the previous literal and expose a line comment.
            final var builder = DynamicQuery.builder();
            builder.where().append("v = 'open").and(fragment).and("id = ?");
            assertEquals("WHERE v = 'open AND " + fragment + "\n AND id = ?", builder.build());
        }

        @Test
        void testEscapedDelimitersAndLiteralPrefixesAcrossFragments() {
            assertFalse(continues("", "field"));
            assertFalse(continues("field", ""));
            for (final String quote : List.of("]", "'", "\"", "`")) {
                assertTrue(continues("value" + quote, quote + "tail"), quote);
            }
            for (final String prefix : List.of("Q", "q", "E", "e", "B", "b")) {
                assertTrue(continues(prefix, "'text'"), prefix);
            }
            assertTrue(continues("x", "Q'[text]'"));
            assertTrue(continues("$", "e'text'"));
            assertTrue(continues("é", "B'text'"));
            assertTrue(continues("$", "_part9$"));
            assertFalse(continues("$E", "'text'"));
            assertFalse(continues("name", "'text'"));
            assertFalse(continues("x", "z:"));
            assertFalse(continues("=", "e'text'"));
            assertFalse(continues("x", "B"));
            assertFalse(continues("x", "bound"));
        }

        @Test
        void testBracketScannerDistinguishesArithmeticFromCompactComments() {
            for (final String text : List.of("[id]-", "[id]-1", "[id]--", "[id]--x", "[id]--x/")) {
                assertFalse(DynamicQuery.mayEndInsideOpenRegion(text), text);
            }
            for (final String text : List.of("[id]--x//", "[id]--x--", "[id]--x`")) {
                assertTrue(DynamicQuery.mayEndInsideOpenRegion(text), text);
            }
        }

        @Test
        void testDollarQuoteScannerDistinguishesCommentTerminators() {
            for (final String text : List.of("$$ok$$-", "$$ok$$/", "$$ok$$--", "$$ok$$--x", "$$ok$$--\r\n", "$$ok$$#\r\n", "$$ok$$// note", "$$ok$$ [a/b-c]",
                    "$$ok$$ /* / - -- */", "$$ok$$ `name`")) {
                assertFalse(DynamicQuery.mayEndInsideOpenRegion(text), text);
            }
            for (final String text : List.of("$$ok$$--\r", "$$ok$$#\r", "$$ok$$ [abc]]", "$$ok$$ /* /* */", "`open")) {
                assertTrue(DynamicQuery.mayEndInsideOpenRegion(text), text);
            }
            // A delimiter inside a bracket identifier can be visible to a dialect without bracket quoting.
            for (final String marker : List.of("/*", "--", "//", "#", "'", "\"", "`", "[", "$")) {
                assertTrue(DynamicQuery.mayEndInsideOpenRegion("$$ok$$ [a" + marker + "b]"), marker);
            }
        }
    }

    @Nested
    class SelectAliases {

        @Test
        void testAliasSnapshotRejectsMalformedEntriesBeforeAppending() {
            final var builder = DynamicQuery.builder();
            final var select = builder.select().append("id");
            final Map<String, String> missingEntry = new AbstractMap<>() {
                @Override
                public Set<Entry<String, String>> entrySet() {
                    return Collections.singleton(null);
                }
            };
            assertEquals("Entry in columnAliases must not be null",
                    assertThrows(IllegalArgumentException.class, () -> select.append(missingEntry)).getMessage());
            assertThrows(IllegalArgumentException.class, () -> select.append(Collections.singletonMap(null, "alias")));
            select.append("name");
            assertEquals("SELECT id, name", builder.build());
        }

        @Test
        void testAliasSnapshotSpansMultipleBufferGrowthSteps() {
            final Map<String, String> aliases = new LinkedHashMap<>();
            final StringBuilder expected = new StringBuilder("SELECT id");
            for (int i = 0; i < 1024; i++) {
                aliases.put("metric_" + i, "value_" + i);
                expected.append(", metric_").append(i).append(" AS value_").append(i);
            }
            final var builder = DynamicQuery.builder();
            builder.select().append("id").append(aliases);
            assertEquals(expected.toString(), builder.build());
        }
    }

    @Nested
    class FromRollback {

        @Test
        void testFromRejectsClosingAnAmbiguousMarkerAndRestoresTheFragment() {
            final var builder = DynamicQuery.builder();
            final var from = builder.from().append("items #{key");
            final long mark = from.snapshot();
            assertThrows(IllegalArgumentException.class, () -> from.append("value = '1'}"));
            assertEquals(mark, from.snapshot());
            assertEquals("FROM items #{key\n", builder.build());
        }
    }

    @Nested
    class ClauseAssembly {

        @Test
        void testGroupByCanLeadAQuerySuffix() {
            final var builder = DynamicQuery.builder();
            builder.having().append("count(*) > ?");
            builder.groupBy().append(List.of("account", "category"));
            builder.orderBy().append("category");
            assertEquals("GROUP BY account, category HAVING count(*) > ? ORDER BY category", builder.build());
        }

        @Test
        void testPaginationAndTrailingClausesRespectExistingSeparators() {
            final var builder = DynamicQuery.builder();
            builder.orderBy().append("id ");
            assertEquals("ORDER BY id LIMIT 3 FOR UPDATE NOWAIT", builder.limit(3).append("FOR UPDATE ").append("NOWAIT").build());
        }

        @Test
        void testPlaceholderFrameCanCompleteAQuotedMarkerOrLineComment() {
            final var quoted = DynamicQuery.builder();
            quoted.where().append("a = '#").appendPlaceholders(1, "{literal}' AND id = ", "");
            assertEquals("WHERE a = '#{literal}' AND id = ?", quoted.build());

            final var comment = DynamicQuery.builder();
            comment.where().append("id = /").appendPlaceholders(1, "/ trace", "");
            assertEquals("WHERE id = // trace\n?", comment.build());

            final var ambiguous = DynamicQuery.builder();
            ambiguous.where().append("a = #{x").and("b = '1'}");
            assertThrows(IllegalArgumentException.class, () -> ambiguous.where().appendPlaceholders(1, "", ""));
            assertThrows(IllegalArgumentException.class, ambiguous::build);
        }
    }

    private static boolean continues(final String left, final String right) {
        return DynamicQuery.mayContinuePrecedingToken(new StringBuilder(left).append(right), left.length(), right);
    }
}
