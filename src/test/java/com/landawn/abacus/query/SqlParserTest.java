package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.IntPredicate;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

public class SqlParserTest extends TestBase {
    private static final SqlParser.Tokenizer BATCHES = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSemicolonlessBatches(true).build());

    private static final String RECURSIVE_CTE = "WITH RECURSIVE c(id) AS (SELECT 1 UNION ALL SELECT id + 1 FROM c WHERE id < 2) ";

    @Nested
    class TokenizerConfiguration {
        // The hash is now precomputed at construction; it must keep matching equals() and the original formula.
        @Test
        void testTokenizerConfigPrecomputedHashCodeMatchesEquality() {
            final SqlParser.TokenizerConfig custom = SqlParser.tokenizerConfigBuilder().withSeparator("::").withSemicolonlessBatches(true).build();
            final SqlParser.TokenizerConfig same = SqlParser.tokenizerConfigBuilder().withSeparator("::").withSemicolonlessBatches(true).build();

            assertEquals(custom, same);
            assertEquals(custom.hashCode(), same.hashCode());
            assertEquals(31 * custom.separators().hashCode() + Boolean.hashCode(true), custom.hashCode());
            assertEquals(SqlDialect.builder().tokenizerConfig(custom).build().hashCode(), SqlDialect.builder().tokenizerConfig(same).build().hashCode());
        }

        @Test
        void testTokenizerConfigSemicolonlessBatchesFlag() {
            final SqlParser.TokenizerConfig defaults = SqlParser.defaultTokenizerConfig();
            final SqlParser.TokenizerConfig batches = SqlParser.tokenizerConfigBuilder().withSemicolonlessBatches(true).build();

            assertFalse(defaults.semicolonlessBatches());
            assertTrue(batches.semicolonlessBatches());
            assertEquals(defaults.separators(), batches.separators());
            assertNotEquals(defaults, batches);
            assertNotEquals(defaults.hashCode(), batches.hashCode());
            assertTrue(batches.toString().contains("semicolonlessBatches=true"));

            // the flag survives toBuilder(), an unchanged builder reuses its instance, and switching it off restores equality
            assertTrue(batches.toBuilder().build().semicolonlessBatches());
            assertSame(batches, batches.toBuilder().build());
            assertEquals(defaults, batches.toBuilder().withSemicolonlessBatches(false).build());
            assertSame(defaults, SqlParser.tokenizerConfigBuilder().withSemicolonlessBatches(false).build());
            assertTrue(batches.toBuilder().withSeparator("::").build().semicolonlessBatches());
        }

        @Test
        void testTokenizerBuilderSnapshotsStayIndependentAfterRepeatedBuilds() {
            final SqlParser.TokenizerConfig original = SqlParser.defaultTokenizerConfig();
            final SqlParser.TokenizerConfig.Builder builder = original.toBuilder();
            final SqlParser.TokenizerConfig unchanged = builder.build();
            final SqlParser.TokenizerConfig first = builder.withSeparator("~>").withSeparator('~').build();
            final SqlParser.TokenizerConfig second = builder.withSeparator("~>>").withoutSeparator('~').build();
            final SqlParser.TokenizerConfig third = builder.withoutSeparator("~>").build();

            // Building transfers ownership of the mutable set; a later mutation must copy it again.
            assertEquals(original, unchanged);
            assertFalse(original.separators().contains("~>"));
            assertTrue(first.separators().contains("~"));
            assertFalse(first.separators().contains("~>>"));
            assertFalse(second.separators().contains("~"));
            assertTrue(second.separators().contains("~>"));
            assertFalse(third.separators().contains("~>"));
            assertTrue(third.separators().contains("~>>"));
            assertEquals(List.of("x", "~>", ">", "y"), SqlParser.tokenizer(first).tokenize("x~>>y"));
            assertEquals(List.of("x", "~>>", "y"), SqlParser.tokenizer(second).tokenize("x~>>y"));
            assertThrows(UnsupportedOperationException.class, () -> first.separators().add("bad"));
            assertEquals(third, builder.build());
        }

        @Test
        void testTokenizerConfig_multiCharFirstCharFastRejectIsScoped() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("::").build());
            assertTrue(tokenizer.tokenize("a::b").contains("::"));
            assertFalse(SqlParser.tokenize("a::b").contains("::"));
        }

        // ----------------------------------------------------------------------------------------------
        // TokenizerConfig -- non-ASCII separator paths
        // ----------------------------------------------------------------------------------------------

        @Test
        void testTokenizerConfig_nonAsciiChar() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator('§').build());

            assertEquals(Arrays.asList("a", "§", "b"), tokenizer.tokenize("a§b"));
        }

        @Test
        void testTokenizerConfig_nonAsciiMultiCharString() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("→→").build());

            assertEquals(Arrays.asList("a", "→→", "b"), tokenizer.tokenize("a→→b"));
        }

        @Test
        void testTokenizerConfigIsImmutable() {
            final SqlParser.TokenizerConfig.Builder builder = SqlParser.tokenizerConfigBuilder().withSeparator("::");
            final SqlParser.TokenizerConfig config = builder.build();

            assertThrows(UnsupportedOperationException.class, () -> config.separators().add("$$"));
            assertTrue(config.separators().contains("::"));

            builder.withSeparator("$$");
            assertFalse(config.separators().contains("$$"), "A built configuration must not share mutable state with its builder");
        }

        @Test
        @SuppressWarnings("deprecation")
        void testTokenizerConfigOwnsBuilderCreationAndSupportsDerivation() {
            final SqlParser.TokenizerConfig defaults = SqlParser.TokenizerConfig.builder().build();
            final SqlParser.TokenizerConfig base = SqlParser.TokenizerConfig.builder().withSeparator("::").build();
            final SqlParser.TokenizerConfig derived = base.toBuilder().withSeparator("$$").withoutSeparator("::").build();

            assertEquals(SqlParser.defaultTokenizerConfig(), defaults);
            assertEquals(defaults, SqlParser.tokenizerConfigBuilder().build(), "The deprecated parser-level factory remains compatible");
            assertTrue(base.separators().contains("::"));
            assertFalse(base.separators().contains("$$"));
            assertFalse(derived.separators().contains("::"));
            assertTrue(derived.separators().contains("$$"));
        }

        @Test
        void testTokenizerConfigRejectsEmptyString() {
            assertThrows(IllegalArgumentException.class, () -> SqlParser.tokenizerConfigBuilder().withSeparator(""));
        }

        @Test
        void testTokenizerConfigStringWithNewLeadingChar() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("$$").build());
            List<String> tokens = tokenizer.tokenize("SELECT$$FROM$$users");
            assertEquals(Arrays.asList("SELECT", "$$", "FROM", "$$", "users"), tokens);
        }

        @Test
        void testTokenizerConfigurationsAreIsolated() {
            final SqlParser.Tokenizer colonTokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("::").build());
            final SqlParser.Tokenizer dollarTokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("$$").build());

            assertTrue(colonTokenizer.tokenize("a::b").contains("::"));
            assertFalse(dollarTokenizer.tokenize("a::b").contains("::"));
            assertTrue(dollarTokenizer.tokenize("a$$b").contains("$$"));
            assertFalse(colonTokenizer.tokenize("a$$b").contains("$$"));
        }

        @Test
        void testTokenizerDerivedBucketsKeepUnicodeAndCaseVariantsIndependent() {
            final SqlParser.TokenizerConfig first = SqlParser.TokenizerConfig.builder()
                    .withSeparator("π>")
                    .withSeparator("π>>")
                    .withSeparator("😀>")
                    .withSeparator("order by")
                    .build();
            final SqlParser.TokenizerConfig second = first.toBuilder().withoutSeparator("π>>").withSeparator("😀>>").build();
            final SqlParser.Tokenizer firstTokenizer = SqlParser.tokenizer(first);
            final SqlParser.Tokenizer secondTokenizer = SqlParser.tokenizer(second);
            assertEquals(List.of("x", "π>>", "y"), firstTokenizer.tokenize("xπ>>y"));
            assertEquals(List.of("x", "π>", ">", "y"), secondTokenizer.tokenize("xπ>>y"));
            assertEquals(List.of("x", "😀>", ">", "y"), firstTokenizer.tokenize("x😀>>y"));
            assertEquals(List.of("x", "😀>>", "y"), secondTokenizer.tokenize("x😀>>y"));
            // Case-insensitive composite fallback must survive a configuration rebuild, too.
            for (final SqlParser.Tokenizer tokenizer : List.of(firstTokenizer, secondTokenizer)) {
                assertEquals(2, tokenizer.indexOfToken("x ORDER /* c */ BY y order by z", "ORDER BY"));
            }
        }

        @Test
        void testTokenizerWithStringSeparator() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("<=>").withSeparator("::").build());
            List<String> tokens = tokenizer.tokenize("SELECT <=> value :: text");
            assertTrue(tokens.contains("<=>"));
            assertTrue(tokens.contains("::"));
        }

        @Test
        void testTokenizerConfigRemovalRejectsNullOrEmptyString() {
            assertThrows(IllegalArgumentException.class, () -> SqlParser.tokenizerConfigBuilder().withoutSeparator(null));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.tokenizerConfigBuilder().withoutSeparator(""));
        }

        @Test
        void testTokenizerConfigWithoutSpaceTreatsCompositeTextAsOneToken() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withoutSeparator(' ').build());

            assertEquals(Arrays.asList("ORDER BY"), tokenizer.tokenize("ORDER BY"));
            assertEquals(0, tokenizer.indexOfToken("ORDER BY", "ORDER BY"));
            assertEquals("ORDER BY", tokenizer.nextToken("ORDER BY", 0));
            assertEquals(8, tokenizer.nextTokenEndIndex("ORDER BY", 0));
        }

        @Test
        void testTokenizerBulkQuotedTextPreservesEscapeParityAndDoubledDelimiters() {
            for (final char opening : new char[] { '\'', '"', (char) 96, '[' }) {
                final char closing = opening == '[' ? ']' : opening;
                for (int backslashes = 0; backslashes <= 8; backslashes++) {
                    // Odd runs escape ordinary quotes; brackets always close, even after a backslash.
                    final boolean escaped = opening != '[' && (backslashes & 1) != 0;
                    final String quoted = opening + "a" + "\\".repeat(backslashes) + closing + (escaped ? "b" + closing : "");
                    final String sql = "SELECT " + quoted + " FROM t";
                    assertEquals(List.of("SELECT", " ", quoted, " ", "FROM", " ", "t"), SqlParser.tokenize(sql), sql);
                    assertEquals(quoted, SqlParser.nextToken(sql, 7), sql);
                    assertEquals(7 + quoted.length(), SqlParser.nextTokenEndIndex(sql, 7), sql);
                }
                final String doubled = opening + "a" + closing + closing + "b" + closing;
                assertEquals(List.of(doubled, " ", "x"), SqlParser.tokenize(doubled + " x"), doubled);
                assertEquals(doubled, SqlParser.nextToken(doubled + " x", 0), doubled);
                for (final String incomplete : List.of(opening + "tail", opening + "tail\\", opening + "a" + closing + closing)) {
                    assertEquals(List.of(incomplete), SqlParser.tokenize(incomplete), incomplete);
                    assertEquals(incomplete, SqlParser.nextToken(incomplete, 0), incomplete);
                    assertEquals(incomplete.length(), SqlParser.nextTokenEndIndex(incomplete, 0), incomplete);
                }
            }
        }

        @Test
        void testTokenizerConfigSemicolonlessBatchesLeaveHashTokenizationUnchanged() {
            final String sql = "label:UPDATE #note ignored\nFROM t";
            assertEquals(List.of("label:UPDATE", " ", "FROM", " ", "t"), SqlParser.tokenize(sql));
            assertEquals(SqlParser.tokenize(sql), BATCHES.tokenize(sql));
            assertEquals(-1, BATCHES.indexOfToken(sql, "#note"));
            assertEquals("FROM", BATCHES.nextToken(sql, sql.indexOf('#')));

            // Only the read predicates interpret a label followed by a second T-SQL statement.
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT 1 label:UPDATE #t SET x = 1"));
        }

        @Test
        void testTokenizerInstanceMethods_nullInputsThrowIllegalArgument() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();

            assertThrows(IllegalArgumentException.class, () -> tokenizer.tokenize(null));
            assertThrows(IllegalArgumentException.class, () -> tokenizer.indexOfToken(null, "SELECT"));
            assertThrows(IllegalArgumentException.class, () -> tokenizer.indexOfToken("SELECT 1", null));
            assertThrows(IllegalArgumentException.class, () -> tokenizer.indexOfToken(null, "SELECT", 0));
            assertThrows(IllegalArgumentException.class, () -> tokenizer.indexOfToken("SELECT 1", null, 0));
            assertThrows(IllegalArgumentException.class, () -> tokenizer.indexOfToken(null, "SELECT", 0, true));
            assertThrows(IllegalArgumentException.class, () -> tokenizer.indexOfToken("SELECT 1", null, 0, true));
            assertThrows(IllegalArgumentException.class, () -> tokenizer.nextToken(null, 0));
            assertThrows(IllegalArgumentException.class, () -> tokenizer.nextTokenEndIndex(null, 0));

            // The lexical classifiers stay null-tolerant.
            assertFalse(tokenizer.isSyntacticallyReadQuery(null));
            assertFalse(tokenizer.isReadOrInsertQuery(null));
        }

        @Test
        void testCompositeSearchReusesTypedStringLookahead() {
            // None of the repeated q-prefixed typed strings has an Oracle closing delimiter.
            // All components can share the first failed search for that delimiter.
            final String pattern = "q'ordinary' ".repeat(16_384) + "q'[it's here]' AS label";
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertEquals(7, SqlParser.indexOfToken("SELECT " + pattern, pattern)));
        }

        @Test
        void testIndexOfToken3Arg_defaultsToCaseInsensitive() {
            String sql = "select * from users";

            assertEquals(0, SqlParser.indexOfToken(sql, "SELECT", 0));
        }

        // The legacy SQL Server hint after an alias ("t1 o (NOLOCK)") used the list element's budget, so the #temp table
        // after the comma became a MySQL comment that hid the rest of its line.
        @Test
        void testLegacyTableHintAfterAliasKeepsFollowingTempTable() {
            for (final String sql : List.of("SELECT * FROM t1 o (NOLOCK), #t WHERE id = ?", "SELECT * FROM [t1] [o] (NOLOCK), #t WHERE id = ?",
                    "SELECT * FROM t0 JOIN t2 p (NOLOCK), #t WHERE id = ?", "UPDATE o SET flag = 1 FROM Orders o (NOLOCK), #t i WHERE o.id = i.id")) {
                assertTrue(SqlParser.tokenize(sql).contains("#t"), sql);
                assertTrue(SqlParser.tokenize(sql).contains("WHERE"), sql);
            }

            // Not a FROM-list element: the '#' still opens a comment.
            assertFalse(SqlParser.tokenize("INSERT INTO t(a) VALUES (1), #comment").contains("#comment"));
            assertFalse(SqlParser.tokenize("SELECT a, b c (x), #c FROM t").contains("#c"));

            // Where MySQL reads a comment that the temp-table reading would take for SQL, the read-only gate stays closed.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT * FROM a b (c), #x '\n t2 WHERE 1=1; DELETE FROM t; -- '"));
        }

        @Test
        void testPartitionSelectionBeforeHashComment() {
            for (final String table : List.of("t PARTITION (p0)", "db.t partition(p0,p1)", "t PARTITION /* hint */ (p0)")) {
                final String sql = "SELECT * FROM " + table + ", #c :a\n t2 WHERE id = :b";
                assertFalse(SqlParser.tokenize(sql).contains("#c"), table);
                assertEquals(List.of("b"), ParsedSql.parse(sql).namedParameters(), table);
            }
            final String delete = "DELETE t FROM t PARTITION (p0), #c\n t2 WHERE t.id = t2.id AND t.id = ?";
            assertEquals(delete.replace("#c\n ", ""), ParsedSql.parse(delete).parameterizedSql());
            final String consecutive = "SELECT * FROM t PARTITION (p0), # :a\n # :b\n t2 WHERE id=:id";
            assertEquals(List.of("id"), ParsedSql.parse(consecutive).namedParameters());
        }

        @Test
        void testWhitespaceTokenSearchAndConfigCopies() {
            final String text = "x  \t y /* ignored */ z";
            final var defaults = SqlParser.defaultTokenizerConfig();
            final var config = defaults.toBuilder().withSeparator("  ").build();
            final var batches = config.toBuilder().withSemicolonlessBatches(true).build();
            assertEquals(config, batches.toBuilder().withSemicolonlessBatches(false).build());
            assertEquals(config.hashCode(), batches.toBuilder().withSemicolonlessBatches(false).build().hashCode());
            assertEquals(defaults.toBuilder().withSemicolonlessBatches(true).withSeparator("  ").build().hashCode(), batches.hashCode());
            final var tokenizer = SqlParser.tokenizer(batches);
            assertEquals(1, tokenizer.indexOfToken(text, "  ", 0, true));
            assertEquals(3, tokenizer.indexOfToken(text, "\t", 0, true));
            assertEquals(4, tokenizer.indexOfToken(text, " ", 0, false));
            assertEquals(text.length() - 1, tokenizer.indexOfToken(text, "Z", 0, false));
            assertEquals(-1, tokenizer.indexOfToken(text, "ignored", 0, true));
        }

        @Test
        void testTokenizerConfigMultipleNonAsciiSingleCharNoAsciiMultiCharAndEquals() {
            // Multiple non-ASCII single-char separators populate the same LinkedHashSet.
            final var nonAsciiCfg = SqlParser.TokenizerConfig.builder().withSeparator('§').withSeparator('€').build();
            final var nonAsciiTok = SqlParser.tokenizer(nonAsciiCfg);
            assertEquals(List.of("a", "§", "b", "€", "c"), nonAsciiTok.tokenize("a§b€c"));

            // Removing all multi-char separators leaves matchableAsciiMultiChar null during construction.
            final var singleOnlyBuilder = SqlParser.TokenizerConfig.builder();
            for (final String sep : SqlParser.defaultTokenizerConfig().separators()) {
                if (sep.length() > 1) {
                    singleOnlyBuilder.withoutSeparator(sep);
                }
            }
            final var singleOnlyCfg = singleOnlyBuilder.build();
            assertFalse(singleOnlyCfg.separators().contains(">="));
            assertTrue(singleOnlyCfg.separators().contains(">"));
            assertEquals(List.of("a", ">", "=", "b"), SqlParser.tokenizer(singleOnlyCfg).tokenize("a>=b"));

            // Cover all equals() branches: self, non-TokenizerConfig, null, different separators, different flag.
            assertEquals(nonAsciiCfg, nonAsciiCfg);
            assertNotEquals(nonAsciiCfg, "not-a-config");
            assertNotEquals(nonAsciiCfg, null);
            assertNotEquals(nonAsciiCfg, nonAsciiCfg.toBuilder().withSeparator("::").build());
            assertNotEquals(nonAsciiCfg, nonAsciiCfg.toBuilder().withSemicolonlessBatches(true).build());
        }
    }

    @Nested
    class ArgumentValidation {
        @Test
        void testPublicParserValidationStillRunsBeforeEmptyOrOutOfRangeReturns() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            assertThrows(IllegalArgumentException.class, () -> SqlParser.indexOfToken("", null, Integer.MAX_VALUE));
            assertThrows(IllegalArgumentException.class, () -> tokenizer.indexOfToken("", null, Integer.MAX_VALUE));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.nextToken(null, Integer.MAX_VALUE));
            assertThrows(IllegalArgumentException.class, () -> tokenizer.nextTokenEndIndex(null, Integer.MAX_VALUE));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.isFunctionName(null, -1));
        }
    }

    @Nested
    class SeparatorMatching {
        @Test
        void testSeparatorLookupReturnsFalseForNullRegardlessOfCaseSensitivity() {
            final SqlParser.TokenizerConfig punctuation = SqlParser.defaultTokenizerConfig();
            assertFalse(punctuation.isConfiguredSeparator(null, true));
            assertFalse(punctuation.isConfiguredSeparator(null, false));

            final SqlParser.TokenizerConfig words = punctuation.toBuilder().withSeparator("AND").build();
            assertFalse(words.isConfiguredSeparator(null, true));
            assertFalse(words.isConfiguredSeparator(null, false));
        }

        @Test
        void testAsciiScanningHonorsCustomWordAndWhitespaceSeparators() {
            // Preclassified ASCII characters are ordinary only in this exact immutable configuration.
            final SqlParser.Tokenizer words = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("AND").build());
            assertEquals(java.util.List.of("foo", "AND", "bar"), words.tokenize("fooANDbar"));
            assertEquals("foo", words.nextToken("fooANDbar", 0));
            assertEquals(3, words.nextTokenEndIndex("fooANDbar", 0));
            assertEquals(6, words.indexOfToken("fooANDbar", "bar"));

            final SqlParser.Tokenizer spaces = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withoutSeparator(' ').withSeparator("xy").build());
            assertEquals(java.util.List.of("a b", "xy", "c"), spaces.tokenize("a bxyc"));
            assertEquals("a b", spaces.nextToken("a bxyc", 0));
            assertEquals(3, spaces.nextTokenEndIndex("a bxyc", 0));
            assertEquals(0, spaces.indexOfToken("a bxyc", "a b"));
            assertEquals(java.util.List.of("N'x'", "xy", "q"), spaces.tokenize("N'x'xyq"));
        }

        @Test
        void testChainedSubscriptWithQuotedBracketIsOneSearchTokenWithLetterSeparators() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("order by").build());
            final String subscript = "[']', :id]";
            final String sql = "SELECT x[1]" + subscript + " FROM t";
            assertEquals(sql.indexOf(subscript), tokenizer.indexOfToken(sql, subscript));
            assertEquals(sql.indexOf(subscript), tokenizer.indexOfToken(sql, "  " + subscript + "  "));
        }

        @Test
        void testCompositeSearchMixesSeparateAndJoinedSpellingsWithoutPartialMatches() {
            final SqlParser.Tokenizer tokenizer = SqlParser
                    .tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("left join").withSeparator("order by").withSeparator("order by key").build());
            for (final String sql : List.of("x left join y ORDER BY z", "x LEFT JOIN y order by z", "x left join y order /* gap */ by z")) {
                for (final String pattern : List.of("left join y order by", "LEFT JOIN y ORDER BY", "LEFT JOIN y order by")) {
                    assertEquals(2, tokenizer.indexOfToken(sql, pattern), sql + " / " + pattern);
                    assertEquals(-1, tokenizer.indexOfToken(sql, pattern, 3), sql);
                }
            }
            assertEquals(-1, tokenizer.indexOfToken("x left join y order by key", "LEFT JOIN y ORDER BY"));
            assertEquals(-1, tokenizer.indexOfToken("x left join y", "JOIN y"));
            assertEquals(2, tokenizer.indexOfToken("x left join y order\tby", "left join y order by", 0, true));
            assertEquals(-1, tokenizer.indexOfToken("x left join y ORDER BY", "left join y order by", 0, true));
            assertEquals(13, tokenizer.indexOfToken("x left join  join y", "JOIN y"));
        }

        @Test
        void testCompositeSearchSkipsWhitespaceOnlySeparators() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("\r\n").withSeparator("  ").build());
            final String sql = "SELECT a FROM t ORDER\r\n  /* gap */ BY [first name]";
            final int order = sql.indexOf("ORDER");
            assertEquals(order, tokenizer.indexOfToken(sql, "order by"));
            assertEquals(order, tokenizer.indexOfToken(sql, "ORDER  BY\r\n[first name]", order, true));
            assertEquals(-1, tokenizer.indexOfToken(sql, "ORDER BY", order + 1));
            assertEquals(0, tokenizer.indexOfToken("a b c d e f\r\n  g h i", "a b c d e f g h i"));
            assertEquals(0, tokenizer.indexOfToken("a #note\n  b", "a b"));

            // An explicit search or cursor still sees each complete configured separator.
            assertEquals(sql.indexOf("\r\n"), tokenizer.indexOfToken(sql, "\r\n"));
            assertEquals("\r\n", tokenizer.nextToken(sql, sql.indexOf("\r\n")));
            assertEquals(sql.indexOf("  "), tokenizer.indexOfToken(sql, "  "));
        }

        @Test
        void testCompositeSeparatorContinuationsScaleWithRepeatedLateMismatches() {
            final String target = "left outer join missing";
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(target).build());
            final StringBuilder sql = new StringBuilder("SELECT t.x FROM t");
            for (int i = 0; i < 12_000; i++) {
                sql.append(" LEFT OUTER JOIN t t").append(i).append(" ON t").append(i).append(".x = t.x");
            }
            final String withoutMatch = sql.toString();
            final int matchIndex = sql.length() + 1;
            final String withMatch = sql.append(" LEFT OUTER JOIN missing matched ON matched.x = t.x").toString();

            // Every candidate matches three components before its table name differs. Rescanning from zero
            // for each matched component is quadratic even when failed-candidate retries already resume locally.
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertEquals(-1, tokenizer.indexOfToken(withoutMatch, target));
                assertEquals(matchIndex, tokenizer.indexOfToken(withMatch, target));
                assertEquals(matchIndex, SqlParser.indexOfToken(withMatch, "LEFT OUTER JOIN missing"));
            });
        }

        @Test
        void testCompositeSeparatorSearchResumesAtBoundariesAndKeepsOverlappingCandidates() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("left left join").build());
            final String sql = "LEFT nope 'LEFT LEFT JOIN' /* LEFT LEFT JOIN */ LEFT LEFT LEFT /* gap */ JOIN # hidden\n x";
            final int matchIndex = sql.indexOf("LEFT LEFT LEFT") + "LEFT ".length();

            // Retrying after the first LEFT must retain the overlapping candidate beginning at the next
            // LEFT. Public fromIndex values inside a quote, comment, or token still require an initial scan.
            for (final int fromIndex : new int[] { -1, 0, 2, sql.indexOf("'LEFT") + 1, sql.indexOf("/* LEFT") + 3, matchIndex }) {
                assertEquals(matchIndex, tokenizer.indexOfToken(sql, "left left join", fromIndex, false));
                assertEquals(matchIndex, SqlParser.indexOfToken(sql, "LEFT LEFT JOIN", fromIndex, true));
            }
            assertEquals(-1, tokenizer.indexOfToken(sql, "left left join", matchIndex + 1, false));
            assertEquals(-1, SqlParser.indexOfToken(sql, "LEFT LEFT JOIN", matchIndex + 1, true));

            // Restarting at a known boundary must preserve the source context for hash-prefixed tables.
            assertEquals(16, SqlParser.indexOfToken("SELECT x FROM y FROM /* gap */ #temp", "FROM #temp"));
        }

        @Test
        void testConfiguredCompositeSeparatorSearchFindsDifferentSqlCasing() {
            // Separator recognition is case-sensitive, but token search must also find the separately
            // tokenized spelling. Exercise both an emitted separator and a composite SQL token.
            for (final String separator : List.of("order by", "ORDER BY", "Order By")) {
                final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(separator).build());

                for (final String spelling : List.of("order by", "ORDER BY", "Order By", " order by ", "\tORDER BY\n")) {
                    for (final String clause : List.of("order by", "ORDER BY", "Order By", "ORDER  BY", "ORDER\tBY", "ORDER /* gap */ BY",
                            "ORDER -- gap\n BY")) {
                        final String sql = "SELECT x FROM t " + clause + " x";
                        assertEquals(16, tokenizer.indexOfToken(sql, spelling, 0, false), separator + ": " + sql + " / " + spelling);
                        assertEquals(16, tokenizer.indexOfToken(sql, spelling, 16, false), sql);
                        assertEquals(-1, tokenizer.indexOfToken(sql, spelling, 17, false), sql);
                    }
                }
            }

            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("order by").build());
            assertEquals(16, tokenizer.indexOfToken("SELECT x FROM t ORDER BY x", "ORDER BY", 0, true));
            assertEquals(-1, tokenizer.indexOfToken("SELECT x FROM t ORDER BY x", "order by", 0, true));
            assertEquals(16, tokenizer.indexOfToken("SELECT x FROM t order by x", "order by", 0, true));
            assertEquals(-1, tokenizer.indexOfToken("SELECT x FROM t order by x", "ORDER BY", 0, true));
        }

        @Test
        void testConfiguredCompositeSeparatorSearchReturnsEarliestWholeMatch() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("order by").build());

            for (final String sql : List.of("x ORDER BY y order by z", "x order by y ORDER BY z")) {
                final int second = sql.indexOf(" y ") + 3;
                for (final String spelling : List.of("ORDER BY", "order by", "Order By")) {
                    assertEquals(2, tokenizer.indexOfToken(sql, spelling), sql);
                    assertEquals(2, tokenizer.indexOfToken(sql, spelling, 2), sql);
                    assertEquals(second, tokenizer.indexOfToken(sql, spelling, 3), sql);
                    assertEquals(second, tokenizer.indexOfToken(sql, spelling, second), sql);
                    assertEquals(-1, tokenizer.indexOfToken(sql, spelling, second + 1), sql);
                }
            }

            final String sql = "'ORDER BY' /* order by */ preORDER BY ORDER BYpost ORDER /* gap */ BY";
            assertEquals(sql.lastIndexOf("ORDER"), tokenizer.indexOfToken(sql, "ORDER BY"));
            assertEquals(-1, tokenizer.indexOfToken("'ORDER BY' /* order by */ preORDER BY ORDER BYpost", "ORDER BY"));

            final SqlParser.Tokenizer longest = SqlParser
                    .tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("order by").withSeparator("order byx").build());
            assertEquals(-1, longest.indexOfToken("x order byx y", "ORDER BY"));
        }

        @Test
        void testConfiguredCompositeSeparatorSearchScalesWithRepeatedNearMatches() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("left join").build());
            final StringBuilder sql = new StringBuilder("SELECT t.x FROM t");
            for (int i = 0; i < 12_000; i++) {
                sql.append(" LEFT OUTER JOIN t t").append(i).append(" ON t").append(i).append(".x = t.x");
            }
            final String withoutMatch = sql.toString();
            final int matchIndex = sql.length() + 1;
            final String withMatch = sql.append(" LEFT /* gap */ JOIN t matched ON matched.x = t.x").toString();

            // The old fallback restarted at zero for every LEFT, taking quadratic time. This generous
            // bound checks scalability, not nanosecond performance, for both absent and late matches.
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertEquals(-1, tokenizer.indexOfToken(withoutMatch, "left join"));
                assertEquals(matchIndex, tokenizer.indexOfToken(withMatch, "left join"));
                assertEquals(matchIndex, SqlParser.indexOfToken(withMatch, "LEFT JOIN"));
            });
        }

        @Test
        void testConfiguredSeparatorSearchHonorsCaseInsensitivity() {
            // A separator holding letters must be findable under caseSensitive=false in any spelling, exactly
            // like every other token; the verbatim-separator lookup must not silently become case-sensitive.
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(" aa").build());
            final String sql = "x aavalue";

            assertEquals(List.of("x", " aa", "value"), tokenizer.tokenize(sql));

            for (final String spelling : List.of(" aa", " AA", " Aa")) {
                assertEquals(1, tokenizer.indexOfToken(sql, spelling, 0, false), spelling);
            }

            assertEquals(1, tokenizer.indexOfToken(sql, " aa", 0, true));
            assertEquals(-1, tokenizer.indexOfToken(sql, " AA", 0, true));
            assertEquals(-1, tokenizer.indexOfToken(sql, "aa", 0, false));

            // A punctuation-only configuration keeps the plain set probe and is unaffected.
            final SqlParser.Tokenizer punctuation = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(" +").build());
            assertEquals(1, punctuation.indexOfToken("x +value", " +", 0, false));
            assertEquals(1, punctuation.indexOfToken("x +value", " +", 0, true));
        }

        @Test
        void testConfiguredSeparatorSearchUsesUnicodeCaseComparison() {
            // Lowercasing alone disagrees with equalsIgnoreCase for sigma and Turkish I; UTF-16 char
            // classification also misses supplementary letters and case-bearing non-letter symbols.
            final String[][] spellings = { { " \u03a3", " \u03c2" }, { " \u0130", " i" }, { " I", " \u0131" }, { " S", " \u017f" },
                    { " \ud801\udc00", " \ud801\udc28" }, { " \u2160", " \u2170" } };

            for (final String[] pair : spellings) {
                final String separator = pair[0];
                final String alternate = pair[1];
                final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(separator).build());
                final String sql = "x" + separator + "value";

                assertTrue(separator.equalsIgnoreCase(alternate));
                assertEquals(List.of("x", separator, "value"), tokenizer.tokenize(sql));
                assertEquals(1, tokenizer.indexOfToken(sql, alternate, 0, false));
                assertEquals(-1, tokenizer.indexOfToken(sql, alternate, 0, true));
                assertEquals(1, tokenizer.indexOfToken(sql, separator, 0, true));
                assertEquals(-1, tokenizer.indexOfToken(sql, alternate, 2, false));
                assertEquals(-1, tokenizer.indexOfToken(sql, alternate.trim(), 0, false));
            }
        }

        @Test
        void testConfiguredSeparatorsIgnoreUnmatchableTextAndNull() {
            // unmatchable configured multi-char separators are ignored and null lookup returns false.
            final SqlParser.TokenizerConfig unmatchableCfg = SqlParser.TokenizerConfig.builder().withSeparator("= '1'").build();
            assertFalse(unmatchableCfg.isConfiguredSeparator("= '1'", true));
            assertFalse(unmatchableCfg.isConfiguredSeparator("= '1'", false));
            assertFalse(unmatchableCfg.isConfiguredSeparator(null, false));
            assertFalse(unmatchableCfg.isConfiguredSeparator(null, true));
        }

        @Test
        void testCustomHashSeparatorIsUsedByBackwardHashContextScan() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("#!").build());
            final String sql = "SELECT #! 1 FROM #tmp WHERE id = 1";
            final int tempTableStart = sql.indexOf("#tmp");

            final List<String> tokens = tokenizer.tokenize(sql);
            assertTrue(tokens.contains("#!"));
            assertTrue(tokens.contains("#tmp"));
            assertTrue(tokens.contains("WHERE"));
            assertEquals(tempTableStart, tokenizer.indexOfToken(sql, "#tmp"));
            assertEquals("#tmp", tokenizer.nextToken(sql, tempTableStart));
            assertEquals(tempTableStart + 4, tokenizer.nextTokenEndIndex(sql, tempTableStart));
        }

        @Test
        void testTokenizeOmitsRedundantSpaceBeforeConfiguredSeparator() {
            // Tokenizer: a configured separator after a removed block comment needs no extra space, nor does one after a quote.
            final SqlParser.Tokenizer emSpace = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator('\u2003').build());
            assertEquals(List.of("a", "\u2003", "b"), emSpace.tokenize("a/**/\u2003b"));
            assertEquals(List.of("SELECT", " ", "'x'", " ", "\u2003b"), SqlParser.tokenize("SELECT 'x'/**/\u2003b"));
        }

        // ----------------------------------------------------------------------------------------------
        // instance-scoped tokenizer configuration
        // ----------------------------------------------------------------------------------------------

        @Test
        void testTokenizerConfigCanAddAndRemoveSeparators() {
            final SqlParser.Tokenizer withCustom = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("::").withSeparator('$').build());
            final SqlParser.Tokenizer withoutDefaults = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withoutSeparator("##").build());

            assertEquals(Arrays.asList("a", "::", "b"), withCustom.tokenize("a::b"));
            assertEquals(Arrays.asList("a", "$", "b"), withCustom.tokenize("a$b"));
            assertEquals(1, withCustom.indexOfToken("a::b", "::"));
            assertEquals("::", withCustom.nextToken("a::b", 1));
            assertEquals(3, withCustom.nextTokenEndIndex("a::b", 1));
            assertFalse(withoutDefaults.tokenize("1##2").contains("##"));
            assertTrue(SqlParser.tokenize("1##2").contains("##"));
        }

        @Test
        void testTokenizerConfigCharSeparator() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator('$').build());
            List<String> tokens = tokenizer.tokenize("SELECT$FROM$users");
            assertEquals(Arrays.asList("SELECT", "$", "FROM", "$", "users"), tokens);
            assertEquals(Arrays.asList("SELECT$FROM$users"), SqlParser.tokenize("SELECT$FROM$users"));
        }

        @Test
        void testTokenizerConfigLongestCustomSeparatorAndSupplementaryUnicode() {
            final SqlParser.Tokenizer longest = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("::").withSeparator(":::").build());
            final SqlParser.Tokenizer withoutLongest = SqlParser
                    .tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("::").withSeparator(":::").withoutSeparator(":::").build());
            final SqlParser.Tokenizer unicode = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("😀").build());

            assertEquals(Arrays.asList("a", ":::", "b"), longest.tokenize("a:::b"));
            assertEquals(Arrays.asList("a", "::", ":b"), withoutLongest.tokenize("a:::b"));
            assertEquals(Arrays.asList("a", "😀", "b"), unicode.tokenize("a😀b"));
        }

        @Test
        void testTokenizerConfigLongSeparatorString() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("~~~~").build());
            List<String> tokens = tokenizer.tokenize("SELECT~~~~FROM~~~~users");
            assertEquals(Arrays.asList("SELECT", "~~~~", "FROM", "~~~~", "users"), tokens);
        }

        @Test
        void testTokenizerConfigRejectsNullSeparator() {
            assertThrows(IllegalArgumentException.class, () -> SqlParser.tokenizerConfigBuilder().withSeparator((String) null));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.tokenizer(null));
        }

        @Test
        void testTokenizerConfigStringSeparator() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator(":::").build());
            List<String> tokens = tokenizer.tokenize("SELECT:::FROM:::users");
            assertEquals(Arrays.asList("SELECT", ":::", "FROM", ":::", "users"), tokens);
        }

        @Test
        void testTokenizerConfiguredQuoteSeparatorsDoNotSplitQuotedRegions() {
            final SqlParser.Tokenizer tokenizer = SqlParser
                    .tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator('\'').withSeparator('"').withSeparator('`').withSeparator('[').build());
            final String sql = "'a b' \"c d\" `e f` [g h]";
            final List<String> quotedTokens = Arrays.asList("'a b'", "\"c d\"", "`e f`", "[g h]");

            assertEquals(SqlParser.tokenize(sql), tokenizer.tokenize(sql));

            for (final String quotedToken : quotedTokens) {
                final int start = sql.indexOf(quotedToken);

                assertEquals(start, tokenizer.indexOfToken(sql, quotedToken));
                assertEquals(quotedToken, tokenizer.nextToken(sql, start));
                assertEquals(start + quotedToken.length(), tokenizer.nextTokenEndIndex(sql, start));
                assertEquals(List.of("name", " ", quotedToken), tokenizer.tokenize("name/* gap */" + quotedToken));
            }

            for (final String[] testCase : new String[][] { { "N'", "N'a b'" }, { "N\"", "N\"a b\"" }, { "N`", "N`a b`" }, { "N[", "N[a b]" } }) {
                final SqlParser.Tokenizer prefixedLiteralTokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator(testCase[0]).build());
                final String prefixedLiteral = testCase[1];

                assertEquals(Arrays.asList(prefixedLiteral), prefixedLiteralTokenizer.tokenize(prefixedLiteral));
                assertEquals(0, prefixedLiteralTokenizer.indexOfToken(prefixedLiteral, prefixedLiteral));
                assertEquals(prefixedLiteral, prefixedLiteralTokenizer.nextToken(prefixedLiteral, 0));
                assertEquals(prefixedLiteral.length(), prefixedLiteralTokenizer.nextTokenEndIndex(prefixedLiteral, 0));
            }

            final SqlParser.Tokenizer closingBracketTokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("N]").build());
            assertEquals(Arrays.asList("N]", "tail"), closingBracketTokenizer.tokenize("N]tail"));
            assertEquals(0, closingBracketTokenizer.indexOfToken("N]tail", "N]"));
            assertEquals("N]", closingBracketTokenizer.nextToken("N]tail", 0));
            assertEquals(2, closingBracketTokenizer.nextTokenEndIndex("N]tail", 0));
        }

        @Test
        void testTokenizerConfiguredSeparatorsDoNotSwallowInteriorCommentOpeners() {
            // A comment takes precedence over separators, so a separator holding "--" or "/*" after its first character never
            // matches: the comment it would run into is still skipped.
            final SqlParser.Tokenizer dashTokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("<--").build());
            assertEquals(Arrays.asList("a", " ", "<", " ", "b"), dashTokenizer.tokenize("a <-- e\nb"));
            assertEquals(-1, dashTokenizer.indexOfToken("a <-- e\nb", "<--"));
            assertEquals(-1, dashTokenizer.indexOfToken("a <-- e\nb", "e"));

            final SqlParser.Tokenizer blockTokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("</*").build());
            assertEquals(Arrays.asList("a", " ", "<", " ", "b"), blockTokenizer.tokenize("a </* e */b"));
            assertEquals(-1, blockTokenizer.indexOfToken("a </* e */b", "e"));

            // The same rule applies to separators that start with a non-ASCII character (a separate match table).
            final SqlParser.Tokenizer euroDashTokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("€--").build());
            assertEquals(Arrays.asList("a", " ", "€", " ", "b"), euroDashTokenizer.tokenize("a €-- e\nb"));
            assertEquals(-1, euroDashTokenizer.indexOfToken("a €-- e\nb", "€--"));
            assertEquals(-1, euroDashTokenizer.indexOfToken("a €-- e\nb", "e"));

            final SqlParser.Tokenizer euroBlockTokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("€/*").build());
            assertEquals(Arrays.asList("a", " ", "€", " ", "b"), euroBlockTokenizer.tokenize("a €/* e */b"));
            assertEquals(-1, euroBlockTokenizer.indexOfToken("a €/* e */b", "e"));

            final SqlParser.Tokenizer euroArrowTokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("€-").build());
            assertEquals(Arrays.asList("a", " ", "€-", " ", "b"), euroArrowTokenizer.tokenize("a €- b"));
            assertEquals(Arrays.asList("a", " ", "€", " ", "b"), euroArrowTokenizer.tokenize("a €-- e\nb"));

            // A separator that merely ends where a comment opener starts is unaffected.
            final SqlParser.Tokenizer arrowTokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("<-").build());
            assertEquals(Arrays.asList("a", " ", "<-", " ", "b"), arrowTokenizer.tokenize("a <- b"));
            assertEquals(Arrays.asList("a", " ", "<", " ", "b"), arrowTokenizer.tokenize("a <-- e\nb"));
        }

        @Test
        void testTokenizerLetterBearingSeparatorMatchesInsideWord() {
            // Documented: separator matching is a literal character-sequence comparison with no identifier-boundary
            // check, and separator recognition itself is case-sensitive.
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("AND").build());

            assertEquals(Arrays.asList("b", "AND"), tokenizer.tokenize("bAND"));
            assertEquals(Arrays.asList("a", " ", "and", " ", "b"), tokenizer.tokenize("a and b"));
        }

        @Test
        void testTokenizerQuoteCrossingCandidateDoesNotHideShorterSeparator() {
            final SqlParser.Tokenizer tokenizer = SqlParser
                    .tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("~").withSeparator("~'").withSeparator("~[").build());
            for (final String quoted : List.of("'text'", "[text]")) {
                final String sql = "x~" + quoted;
                assertEquals(List.of("x", "~", quoted), tokenizer.tokenize(sql), sql);
                assertEquals("~", tokenizer.nextToken(sql, 1), sql);
                assertEquals(2, tokenizer.nextTokenEndIndex(sql, 1), sql);
                assertEquals(1, tokenizer.indexOfToken(sql, "~", 0, true), sql);
            }
        }

        @Test
        void testTokenizerSeparatorBucketsKeepLongestMatchesAndUnicode() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder()
                    .withSeparator("~>")
                    .withSeparator("~>>")
                    .withSeparator("~>>>")
                    .withSeparator("π>")
                    .withSeparator("π>>")
                    .withSeparator("😀>")
                    .withSeparator("😀>>")
                    .withSeparator(" +")
                    .withSeparator(" ++")
                    .build());
            for (final String separator : List.of("~>", "~>>", "~>>>", "π>", "π>>", "😀>", "😀>>", " +", " ++")) {
                // A shorter candidate shares the same first character; suffix truncation must still find it.
                for (final String suffix : List.of("y", "")) {
                    final String sql = "x" + separator + suffix;
                    assertEquals(suffix.isEmpty() ? List.of("x", separator) : List.of("x", separator, "y"), tokenizer.tokenize(sql), sql);
                    assertEquals(separator, tokenizer.nextToken(sql, 1), sql);
                    assertEquals(1 + separator.length(), tokenizer.nextTokenEndIndex(sql, 1), sql);
                    assertEquals(1, tokenizer.indexOfToken(sql, separator, 0, true), sql);
                    assertEquals(1, tokenizer.indexOfToken(sql, separator, 0, false), sql);
                }
            }
        }

        @Test
        @SuppressWarnings("deprecation")
        void testTokenizerSyntacticallyReadQueryUsesConfiguredHashOperator() throws NoSuchMethodException {
            final String sql = "SELECT 1 #foo ; UPDATE t SET x=1";
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("#foo").build());

            // Under the built-in configuration, #foo would start a MySQL line comment that hides the rest of
            // this line; because the identifier-shaped "#foo" could equally be a SQL Server temp table and a ';'
            // sits inside the would-be comment, the gate fails closed instead of trusting the comment.
            // The custom configuration makes #foo an operator, exposing the later UPDATE directly.
            assertFalse(SqlParser.isSyntacticallyReadQuery(sql));
            assertFalse(tokenizer.isSyntacticallyReadQuery(sql));
            assertFalse(tokenizer.isReadOnlyQuery(sql));
            assertTrue(
                    java.lang.reflect.Modifier.isPublic(SqlParser.Tokenizer.class.getDeclaredMethod("isSyntacticallyReadQuery", String.class).getModifiers()));
            assertTrue(java.lang.reflect.Modifier.isPublic(SqlParser.Tokenizer.class.getDeclaredMethod("isReadOnlyQuery", String.class).getModifiers()));
        }

        @Test
        void testWhitespacePrefixedSeparatorsAreConsistentAcrossScanners() {
            for (final String separator : List.of(" +", "\t=>", "\n~", "\r!", "\f%")) {
                final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(separator).build());
                final String sql = "x" + separator + "value";
                assertEquals(List.of("x", separator, "value"), tokenizer.tokenize(sql));
                assertEquals(separator, tokenizer.nextToken(sql, 1));
                assertEquals(1 + separator.length(), tokenizer.nextTokenEndIndex(sql, 1));

                // Token search agrees with the three scanners above: the separator is found at the leading
                // whitespace it is spelled with, both case-sensitively and case-insensitively.
                assertEquals(1, tokenizer.indexOfToken(sql, separator));
                assertEquals(1, tokenizer.indexOfToken(sql, separator, 0));
                assertEquals(1, tokenizer.indexOfToken(sql, separator, 1, true));
                assertEquals(-1, tokenizer.indexOfToken(sql, separator, 2, true));

                // The trimmed spelling is deliberately not found: the tokenizer never emits it as a token here,
                // because the longest configured separator wins and it starts at the whitespace.
                assertEquals(-1, tokenizer.indexOfToken(sql, separator.trim()));

                assertEquals(0, tokenizer.indexOfToken(sql, "x"));
                assertEquals(1 + separator.length(), tokenizer.indexOfToken(sql, "value"));
            }
        }

        @Test
        void testTokenizerConfigNoOpSeparatorEditsReuseTheSnapshot() {
            final SqlParser.TokenizerConfig defaults = SqlParser.defaultTokenizerConfig();
            final SqlParser.TokenizerConfig.Builder builder = defaults.toBuilder()
                    .withSeparator('?')
                    .withSeparator("->")
                    .withoutSeparator(':')
                    .withoutSeparator("::");
            assertSame(defaults, builder.build());

            final SqlParser.TokenizerConfig custom = builder.withSeparator("::").withoutSeparator('?').build();
            assertSame(custom, builder.withSeparator("::").withoutSeparator('?').build());
            final SqlParser.TokenizerConfig batches = builder.withSemicolonlessBatches(true).withSeparator("::").build();
            assertTrue(batches.semicolonlessBatches());
            assertSame(custom.separators(), batches.separators());
            assertFalse(custom.separators().contains("?"));
            assertTrue(defaults.separators().contains("?"));
        }

        // Regression: removing a block comment before a Java-whitespace character that is not a configured separator (EM SPACE,
        // VT) merged the tokens around the comment, so a rebuilt "a/**/<EM SPACE>b" became the single name "a<EM SPACE>b".
        @Test
        void testBlockCommentBoundaryBeforeNonSeparatorWhitespace() {
            for (final int whitespace : new int[] { 0x2003, 0x000B, 0x3000 }) {
                final String word = Character.toString(whitespace) + "b";
                assertEquals(List.of("SELECT", " ", "a", " ", word, " ", "FROM", " ", "t"), SqlParser.tokenize("SELECT a/**/" + word + " FROM t"));
            }

            assertEquals(List.of("SELECT", " ", "a", " ", "b"), SqlParser.tokenize("SELECT a/**/ b"));
            assertEquals(List.of("SELECT", " ", "a", " ", "b"), SqlParser.tokenize("SELECT a/**/\tb"));
            // A whitespace character removed from the separators is a word character, which needs the boundary as well.
            final SqlParser.Tokenizer noTab = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withoutSeparator('\t').build());
            assertEquals(List.of("a", " ", "\tb"), noTab.tokenize("a/**/\tb"));
        }

        @Test
        void testIsSeparator() {
            assertEquals(List.of("SELECT", " ", "*", " ", "FROM", " ", "users"), SqlParser.tokenize("SELECT * FROM users"));
        }

        @Test
        void testIsSeparator_HashAfterNonIdentifierContext() {
            // Outside a table context the '#' opens a MySQL comment that runs to the end of the line.
            assertEquals(List.of("SELECT", " ", "("), SqlParser.tokenize("SELECT (#tmp)"));
        }

        @Test
        void testIsSeparator_HashAtEnd() {
            assertEquals(List.of("SELECT", " "), SqlParser.tokenize("SELECT #"));
        }

        @Test
        void testIsSeparatorHashForTempTable() {
            assertEquals(List.of("SELECT", " ", "*", " ", "FROM", " ", "#tmp"), SqlParser.tokenize("SELECT * FROM #tmp"));
        }

        @Test
        void testParenthesisInsideCustomSeparatorStaysPaired() {
            // The derived table must be seen as closed, or '#t' after it is read as a MySQL comment and lost.
            final List<String> tokens = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("->(").build())
                    .tokenize("SELECT * FROM (SELECT x->(1)) d, #t");
            assertEquals("#t", tokens.get(tokens.size() - 1), tokens.toString());
        }

        @Test
        void testIndexOfTokenFindsExplicitWhitespaceSeparators() {
            // Explicit separator searches use source characters, including repeated and leading whitespace.
            for (final String separator : List.of(" ", "\t", "\n", "\r", "\f")) {
                final String sql = separator + "x" + separator + separator + "y" + separator;
                for (final boolean caseSensitive : new boolean[] { false, true }) {
                    assertEquals(6, SqlParser.indexOfToken("SELECT" + separator + "a", separator, 0, caseSensitive));
                    assertEquals(0, SqlParser.indexOfToken(sql, separator, -1, caseSensitive));
                    assertEquals(2, SqlParser.indexOfToken(sql, separator, 1, caseSensitive));
                    assertEquals(3, SqlParser.indexOfToken(sql, separator, 3, caseSensitive));
                    assertEquals(5, SqlParser.indexOfToken(sql, separator, 4, caseSensitive));
                    assertEquals(-1, SqlParser.indexOfToken(sql, separator, 6, caseSensitive));

                    final String quoted = "'" + separator + "'/*" + separator + "*/" + separator + "a";
                    assertEquals(quoted.lastIndexOf(separator), SqlParser.indexOfToken(quoted, separator, 0, caseSensitive));
                }

                final SqlParser.Tokenizer longest = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(separator + "->").build());
                assertEquals(-1, longest.indexOfToken("x" + separator + "->y", separator));
                assertEquals(1, longest.indexOfToken("x" + separator + "->y", separator + "->"));
            }

            final SqlParser.Tokenizer withoutTab = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withoutSeparator('\t').build());
            assertEquals(-1, withoutTab.indexOfToken("x\ty", "\t"));
        }

        @Test
        void testDefaultTokenizerWhitespaceSetIsConsistentAcrossApis() {
            final SqlParser.TokenizerConfig defaults = SqlParser.defaultTokenizerConfig();
            final char[] supportedWhitespace = { ' ', '\t', '\r', '\n', '\f' };

            for (final char whitespace : supportedWhitespace) {
                final String sql = "SELECT" + whitespace + "FROM";
                final String message = "whitespace U+" + String.format("%04X", (int) whitespace);

                assertTrue(defaults.separators().contains(String.valueOf(whitespace)), message);
                assertEquals(Arrays.asList("SELECT", " ", "FROM"), SqlParser.tokenize(sql), message);
                assertEquals(7, SqlParser.indexOfToken(sql, "FROM"), message);
                assertEquals("FROM", SqlParser.nextToken(sql, 6), message);
                assertEquals(sql.length(), SqlParser.nextTokenEndIndex(sql, 6), message);
            }

            final String combined = "SELECT \t\r\n\fvalue";
            assertEquals(Arrays.asList("SELECT", " ", "value"), SqlParser.tokenize(combined));
            assertEquals(combined.indexOf("value"), SqlParser.indexOfToken(combined, "value"));
            assertNextTokenConsistency(combined);

            final String formFeedSql = "SELECT\fFROM";
            final SqlParser.Tokenizer withoutFormFeed = SqlParser.tokenizer(defaults.toBuilder().withoutSeparator('\f').build());
            assertEquals(Arrays.asList(formFeedSql), withoutFormFeed.tokenize(formFeedSql));
            assertEquals(-1, withoutFormFeed.indexOfToken(formFeedSql, "FROM"));
            assertEquals(formFeedSql, withoutFormFeed.nextToken(formFeedSql, 0));
            assertEquals(formFeedSql.length(), withoutFormFeed.nextTokenEndIndex(formFeedSql, 0));

            final String verticalTabSql = "SELECT\u000BFROM";
            assertFalse(defaults.separators().contains("\u000B"));
            assertEquals(Arrays.asList(verticalTabSql), SqlParser.tokenize(verticalTabSql));
            assertEquals(-1, SqlParser.indexOfToken(verticalTabSql, "FROM"));
            assertEquals(verticalTabSql, SqlParser.nextToken(verticalTabSql, 0));
            assertEquals(verticalTabSql.length(), SqlParser.nextTokenEndIndex(verticalTabSql, 0));
        }

        @Test
        void testIsSeparator_hashPrefixedIdentifierAfterComments() {
            assertTrue(SqlParser.tokenize("FROM /* temp */ #tmp").contains("#tmp"));
            assertTrue(SqlParser.tokenize("FROM -- temp\n#tmp").contains("#tmp"));
        }

        @Test
        void testIsSeparatorHash() {
            assertTrue(SqlParser.tokenize("SELECT * FROM users WHERE id = #{userId}").contains("#{userId}"));
        }

        @Test
        void testGlobalSeparatorMutationApisAreRemoved() {
            assertThrows(NoSuchMethodException.class, () -> SqlParser.class.getMethod("registerSeparator", char.class));
            assertThrows(NoSuchMethodException.class, () -> SqlParser.class.getMethod("registerSeparator", String.class));
            assertThrows(NoSuchMethodException.class, () -> SqlParser.class.getMethod("unregisterSeparator", char.class));
            assertThrows(NoSuchMethodException.class, () -> SqlParser.class.getMethod("unregisterSeparator", String.class));
            assertThrows(NoSuchMethodException.class, () -> SqlParser.class.getMethod("resetSeparators"));
        }
    }

    @Nested
    class TokenCursor {
        @Test
        void testCursorBoundsAndTextAreIndependentAndLazy() throws Exception {
            final String sql = " /* lead */ SELECT value -- tail\r\nFROM #temp";
            final SqlParser.TokenCursor cursor = SqlParser.cursor(sql);
            final var text = SqlParser.TokenCursor.class.getDeclaredField("token");
            final var context = SqlParser.TokenCursor.class.getDeclaredField("memo");
            text.setAccessible(true);
            context.setAccessible(true);

            assertNoCurrentToken(cursor);
            assertNull(context.get(cursor));
            for (final String expected : List.of("SELECT", "value", "FROM", "#temp")) {
                assertTrue(cursor.next());
                assertEquals(sql.indexOf(expected), cursor.startIndex());
                assertEquals(sql.indexOf(expected) + expected.length(), cursor.endIndex());
                assertNull(text.get(cursor), "Bounds-only access must not materialize token text");
                assertEquals(expected, cursor.token());
                assertSame(cursor.token(), cursor.token());
                if (!expected.startsWith("#")) {
                    assertNull(context.get(cursor), "Ordinary tokens need no context memo");
                }
            }
            assertNotNull(context.get(cursor));
            assertFalse(cursor.next());
            assertNoCurrentToken(cursor);
            assertFalse(cursor.next());
            assertNull(text.get(cursor));
        }

        @Test
        void testCursorEmptyInputAndValidation() {
            assertThrows(IllegalArgumentException.class, () -> SqlParser.cursor(null));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.tokenizer().cursor(null));
            for (final String sql : List.of("", " \t\r\n", "-- Keep comments\n/* retained only by tokenize */", "/* unfinished")) {
                final SqlParser.TokenCursor cursor = SqlParser.cursor(sql);
                assertNoCurrentToken(cursor);
                assertFalse(cursor.next(), sql);
                assertFalse(cursor.next(), sql);
                assertNoCurrentToken(cursor);
            }
        }

        @Test
        void testCursorReleasesMemoAtExhaustionWithoutDroppingSource() throws Exception {
            final var context = SqlParser.TokenCursor.class.getDeclaredField("memo");
            final var source = SqlParser.TokenCursor.class.getDeclaredField("sql");
            final var configuration = SqlParser.TokenCursor.class.getDeclaredField("tokenizerConfig");
            for (final var field : List.of(context, source, configuration)) {
                field.setAccessible(true);
            }

            for (final String sql : List.of("FROM #temp /* tail */", "SELECT x[0] [1] -- tail")) {
                final SqlParser.TokenCursor cursor = SqlParser.cursor(sql);
                Object activeMemo = null;
                while (cursor.next()) {
                    activeMemo = context.get(cursor);
                }
                assertNotNull(activeMemo, "The walk must have allocated context before exhaustion");
                assertNull(context.get(cursor), "An exhausted cursor must release its context tables");
                assertSame(sql, source.get(cursor));
                assertSame(SqlParser.defaultTokenizerConfig(), configuration.get(cursor));
                assertNoCurrentToken(cursor);
                assertFalse(cursor.next());
                assertNull(context.get(cursor));
                assertNoCurrentToken(cursor);
            }

            // The first advance can create context while skipping a hash comment, then reach EOF.
            final SqlParser.TokenCursor commentOnly = SqlParser.cursor("# trailing comment");
            assertFalse(commentOnly.next());
            assertNull(context.get(commentOnly));
            assertNoCurrentToken(commentOnly);
        }

        @Test
        void testCursorCustomSeparatorsAndIndependentPositions() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(" ->").withSeparator("AND").build());
            final String sql = "alpha ->betaANDgamma";
            final SqlParser.TokenCursor first = tokenizer.cursor(sql);
            final SqlParser.TokenCursor second = tokenizer.cursor(sql);
            int end = 0;
            for (final String expected : List.of("alpha", " ->", "beta", "AND", "gamma")) {
                assertTrue(first.next());
                assertEquals(end, first.startIndex());
                end += expected.length();
                assertEquals(end, first.endIndex());
                assertEquals(expected, first.token());
            }
            assertFalse(first.next());
            assertTrue(second.next());
            assertEquals("alpha", second.token());
            assertEquals(0, second.startIndex());
            assertEquals(List.of("alpha", " ->", "beta", "AND", "gamma"), tokenizer.tokenize(sql));

            final SqlParser.Tokenizer newlines = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("\n->").build());
            assertCursorTokens(newlines, "a\n->b", List.of("a", "\n->", "b"));
            // next-token APIs consume a line-comment terminator even if it could begin a custom separator.
            assertCursorTokens(newlines, "a-- comment\n->b", List.of("a", "->", "b"));
            assertCursorTokens(SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withoutSeparator(' ').build()), "a b", List.of("a b"));
        }

        @Test
        void testCursorRetainsContextAcrossHashAndBracketWalks() throws Exception {
            final StringBuilder tables = new StringBuilder("SELECT 1 FROM #t0");
            final StringBuilder aliases = new StringBuilder("SELECT [order-id0] [alias-id0]");
            for (int i = 1; i < 256; i++) {
                tables.append(", #t").append(i);
                aliases.append(", [order-id").append(i).append("] [alias-id").append(i).append(']');
            }
            final var context = SqlParser.TokenCursor.class.getDeclaredField("memo");
            context.setAccessible(true);
            for (final String sql : List.of(tables.toString(), aliases.toString(), "SELECT x[0]" + " /* gap */ [1]".repeat(256),
                    "SELECT [a]]b] [c], x[1] -- c\n[2 /* ] */], [q] [:id /* ] */] FROM [t]")) {
                final List<String> expected = SqlParser.tokenize(sql).stream().filter(token -> !token.isBlank()).toList();
                final List<String> actual = new ArrayList<>();
                final SqlParser.TokenCursor cursor = SqlParser.cursor(sql);
                Object memo = null;
                while (cursor.next()) {
                    actual.add(cursor.token());
                    assertEquals(cursor.token(), sql.substring(cursor.startIndex(), cursor.endIndex()));
                    final Object current = context.get(cursor);
                    if (memo != null) {
                        assertSame(memo, current, "The complete walk must reuse its contextual scan");
                    } else {
                        memo = current;
                    }
                }
                assertNotNull(memo);
                assertEquals(expected, actual, sql);
            }
        }

        @Test
        void testCursorRetainsTheBoundsOfLongQuotedExpressions() {
            final String literal = "q'[" + "x".repeat(1100) + "]'";
            final String sql = "SELECT " + literal + ", [total]]cost]";
            final SqlParser.TokenCursor cursor = SqlParser.cursor(sql);
            for (final String token : List.of("SELECT", literal, ",", "[total]]cost]")) {
                assertTrue(cursor.next());
                assertEquals(token, cursor.token());
                assertEquals(token, sql.substring(cursor.startIndex(), cursor.endIndex()));
            }
            assertFalse(cursor.next());
        }
    }

    @Nested
    class Tokenization {
        @Test
        void testTokenSpellingAndLongestSeparatorSurviveSharedWordLookup() {
            final SqlParser.Tokenizer custom = SqlParser
                    .tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("?x").withSeparator("?xy").withSeparator("?xyz").withSeparator("ü>").build());
            final String sql = "select SeLect SELECT SelecT SELXCT selectx FROM from x?xy?xyz?xü>y?";
            assertEquals("", SqlParser.tokenText(sql, 2, 2));
            final List<String> expected = List.of("select", " ", "SeLect", " ", "SELECT", " ", "SelecT", " ", "SELXCT", " ", "selectx", " ", "FROM", " ",
                    "from", " ", "x", "?xy", "?xyz", "?x", "ü>", "y", "?");
            assertEquals(expected, custom.tokenize(sql));
            final SqlParser.TokenCursor cursor = custom.cursor(sql);
            for (final String token : expected) {
                if (!token.equals(" ")) {
                    assertTrue(cursor.next());
                    assertEquals(token, cursor.token());
                    assertEquals(token, sql.substring(cursor.startIndex(), cursor.endIndex()));
                }
            }
            assertFalse(cursor.next());
        }

        @Test
        void testParseComplexQuery() {
            String sql = "SELECT u.id, u.name, COUNT(o.id) as order_count " + "FROM users u " + "LEFT JOIN orders o ON u.id = o.user_id "
                    + "WHERE u.status = 'active' AND u.created_date > '2020-01-01' " + "GROUP BY u.id, u.name " + "HAVING COUNT(o.id) > 5 "
                    + "ORDER BY order_count DESC " + "LIMIT 10";
            List<String> tokens = SqlParser.tokenize(sql);
            assertNotNull(tokens);
            assertTrue(tokens.size() > 10);
        }

        @Test
        void testParseComplexSQL() {
            String sql = "WITH RECURSIVE cte AS (" + "SELECT id, parent_id, name FROM categories WHERE parent_id IS NULL " + "UNION ALL "
                    + "SELECT c.id, c.parent_id, c.name FROM categories c " + "INNER JOIN cte ON c.parent_id = cte.id" + ") SELECT * FROM cte ORDER BY name";

            List<String> tokens = SqlParser.tokenize(sql);

            // Verify key SQL keywords are parsed
            assertTrue(tokens.contains("WITH"));
            assertTrue(tokens.contains("RECURSIVE"));
            assertFalse(tokens.contains("UNION ALL"));
            assertFalse(tokens.contains("INNER JOIN"));
            assertFalse(tokens.contains("ORDER BY"));
            assertFalse(tokens.contains("IS NULL"));
        }

        @Test
        void testParseEmptyString() {
            String sql = "";
            List<String> tokens = SqlParser.tokenize(sql);
            assertNotNull(tokens);
            assertTrue(tokens.isEmpty());
        }

        @Test
        void testParseSelectWithColumns() {
            String sql = "SELECT id, name, email FROM users";
            List<String> tokens = SqlParser.tokenize(sql);
            assertNotNull(tokens);
            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains("id"));
            assertTrue(tokens.contains(","));
            assertTrue(tokens.contains("name"));
            assertTrue(tokens.contains("email"));
        }

        @Test
        void testParseSimpleSelect() {
            String sql = "SELECT * FROM users";
            List<String> tokens = SqlParser.tokenize(sql);
            assertNotNull(tokens);
            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains("FROM"));
            assertTrue(tokens.contains("users"));
        }

        @Test
        void testParseSimpleSQL() {
            // Test basic SELECT statement
            String sql = "SELECT * FROM users";
            List<String> tokens = SqlParser.tokenize(sql);

            assertNotNull(tokens);
            assertEquals(Arrays.asList("SELECT", " ", "*", " ", "FROM", " ", "users"), tokens);

            // Test with WHERE clause
            sql = "SELECT name, age FROM users WHERE age > 25";
            tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains("name"));
            assertTrue(tokens.contains(","));
            assertTrue(tokens.contains("age"));
            assertTrue(tokens.contains("FROM"));
            assertTrue(tokens.contains("users"));
            assertTrue(tokens.contains("WHERE"));
            assertTrue(tokens.contains(">"));
            assertTrue(tokens.contains("25"));
        }

        @Test
        void testParseWhitespace() {
            // Test multiple spaces, tabs, line endings, and form feeds
            String sql = "SELECT   *\t\tFROM\nusers\r\nWHERE\f\t id = 1";
            List<String> tokens = SqlParser.tokenize(sql);

            // Should normalize whitespace to single spaces
            assertEquals("SELECT", tokens.get(0));
            assertEquals(" ", tokens.get(1));
            assertEquals("*", tokens.get(2));
            assertEquals(" ", tokens.get(3));
            assertEquals("FROM", tokens.get(4));
            assertEquals(" ", tokens.get(5));
            assertEquals("users", tokens.get(6));
            assertEquals(" ", tokens.get(7));
            assertEquals("WHERE", tokens.get(8));
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @MethodSource("sqlClauseTokenizationCases")
        void testTokenizeSqlClausesIncludesExpectedTokens(final String sql, final List<String> expectedTokens) {
            final List<String> tokens = SqlParser.tokenize(sql);
            assertNotNull(tokens);
            for (final String expected : expectedTokens) {
                assertTrue(tokens.contains(expected), () -> "Expected token '" + expected + "' in " + tokens);
            }
        }

        @Test
        void testTokenize_MultiDimensionalArrayConstructorIsOneToken() {
            assertEquals(Arrays.asList("SELECT", " ", "ARRAY[[1,2],[3,4]]", " ", "AS", " ", "m"), SqlParser.tokenize("SELECT ARRAY[[1,2],[3,4]] AS m"));
        }

        @Test
        void testTokenizeOrderByKeepsKeywordsSeparate() {
            String sql = "SELECT * FROM users WHERE age > 25 ORDER BY name";
            List<String> tokens = SqlParser.tokenize(sql);
            assertNotNull(tokens);
            assertFalse(tokens.isEmpty());
            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains("FROM"));
            assertTrue(tokens.contains("users"));
            assertTrue(tokens.contains("WHERE"));
            // Javadoc shows "ORDER" and "BY" as separate tokens in parse() output
            assertTrue(tokens.contains("ORDER"));
            assertTrue(tokens.contains("BY"));
            assertTrue(tokens.contains("name"));
        }

        @Test
        void testTokenizeSelectExample() {
            List<String> tokens = SqlParser.tokenize("SELECT name, age FROM users WHERE age >= 18");
            assertNotNull(tokens);
            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains("name"));
            assertTrue(tokens.contains(","));
            assertTrue(tokens.contains("age"));
            assertTrue(tokens.contains("FROM"));
            assertTrue(tokens.contains("users"));
            assertTrue(tokens.contains("WHERE"));
            assertTrue(tokens.contains(">="));
            assertTrue(tokens.contains("18"));
        }

        @Test
        void testCycleMarkTypeModifiersAllowParenthesizedConstants() {
            for (final String marks : List.of("TO numeric((3), 0) '1' DEFAULT numeric((3), 0) '0'", "TO numeric(((3)), ((0))) '1' DEFAULT 0",
                    "TO 1 DEFAULT numeric(/* precision */ (3), (0)) '0'")) {
                assertSuffixReadAndMutationClassification("CYCLE id SET seen " + marks + " USING path ");
            }
        }

        @Test
        void testTokenNavigationMethodsAreHardRenamed() throws NoSuchMethodException {
            assertEquals(int.class, SqlParser.class.getMethod("indexOfToken", String.class, String.class).getReturnType());
            assertEquals(String.class, SqlParser.class.getMethod("nextToken", String.class, int.class).getReturnType());
            assertEquals(int.class, SqlParser.class.getMethod("nextTokenEndIndex", String.class, int.class).getReturnType());

            assertThrows(NoSuchMethodException.class, () -> SqlParser.class.getMethod("indexOfWord", String.class, String.class));
            assertThrows(NoSuchMethodException.class, () -> SqlParser.class.getMethod("nextWord", String.class, int.class));
            assertThrows(NoSuchMethodException.class, () -> SqlParser.class.getMethod("nextWordEnd", String.class, int.class));
        }

        private static Stream<Arguments> sqlClauseTokenizationCases() {
            return Stream.of(Arguments.of("SELECT * FROM users WHERE age BETWEEN 18 AND 65", List.of("BETWEEN", "AND")),
                    Arguments.of("SELECT * FROM users WHERE id = 1 FOR UPDATE", List.of("FOR", "UPDATE")),
                    Arguments.of("SELECT department, COUNT(*) FROM employees GROUP BY department", List.of("GROUP", "BY")),
                    Arguments.of("SELECT department, COUNT(*) FROM employees GROUP BY department HAVING COUNT(*) > 5", List.of("HAVING")),
                    Arguments.of("SELECT * FROM users WHERE id IN (1, 2, 3)", List.of("IN", "(", ",")),
                    Arguments.of("SELECT * FROM users u LEFT JOIN orders o ON u.id = o.user_id", List.of("LEFT", "JOIN", "ON")),
                    Arguments.of("SELECT * FROM users WHERE name LIKE 'John%'", List.of("LIKE")),
                    Arguments.of("SELECT * FROM users WHERE status != 'deleted'", List.of("!=")),
                    Arguments.of("SELECT * FROM users WHERE status <> 'deleted'", List.of("<>")),
                    Arguments.of("SELECT * FROM users WHERE name NOT LIKE 'John%'", List.of("NOT", "LIKE")),
                    Arguments.of("SELECT * FROM users ORDER BY name ASC", List.of("ORDER", "BY")),
                    Arguments.of("SELECT * FROM users WHERE (age > 18 AND status = 'active')", List.of("(", ")")),
                    Arguments.of("SELECT * FROM users WHERE id IN (SELECT user_id FROM orders)", List.of("SELECT", "IN")),
                    Arguments.of("SELECT id FROM users UNION SELECT id FROM accounts", List.of("UNION")),
                    Arguments.of("SELECT id FROM users UNION ALL SELECT id FROM accounts", List.of("UNION", "ALL")),
                    Arguments.of("SELECT * FROM users WHERE age > 18", List.of("WHERE", "age", ">", "18")));
        }

        @Test
        void testTokenizeDenseSpansRebuiltLineCommentsAndBlockCommentBoundaries() {
            // denseTokenSpan sampling with placeholders and non-ASCII characters beyond 128 chars.
            final String manyPlaceholders = "SELECT " + "?, ".repeat(90) + "?";
            final List<String> placeholderTokens = SqlParser.tokenizeForParameters(manyPlaceholders);
            assertEquals(91, placeholderTokens.stream().filter("?"::equals).count());

            final String nonAsciiLong = "SELECT " + "é".repeat(200) + " FROM t";
            assertEquals(List.of("SELECT", " ", "é".repeat(200), " ", "FROM", " ", "t"), SqlParser.tokenize(nonAsciiLong));

            // tokenizeForRebuild: retained '#' comments before/after SQL text, at EOF, with space, and with lone CR.
            assertEquals(List.of("SELECT", " ", "1"), SqlParser.tokenizeForRebuild("/* c */ #leading\nSELECT 1"));
            assertEquals(List.of("SELECT", " ", "1", " ", "#\n"), SqlParser.tokenizeForRebuild("/* c */ SELECT 1 #"));
            assertEquals(List.of("SELECT", " ", "1", " ", "# note"), SqlParser.tokenizeForRebuild("SELECT 1 # note"));
            assertEquals(List.of("SELECT", " ", "1", " ", "#note\r"), SqlParser.tokenizeForRebuild("SELECT 1 #note\r"));

            // tokenizeForRebuild: lone-CR '--' comments exercising cached lineFeedAfterLoneCr and holdsOnlyCommentsUpTo.
            assertEquals(List.of("SELECT", " ", "1", " ", "--x\r", "--y\r"), SqlParser.tokenizeForRebuild("SELECT 1 --x\r--y\r"));
            assertTrue(SqlParser.tokenizeForRebuild("SELECT 1 --x\r--y\rSELECT 2\n").stream().anyMatch(t -> t.startsWith("--x\r")));
            assertTrue(SqlParser.tokenizeForRebuild("SELECT 1 -- a\r- b\nSELECT 2").stream().anyMatch(t -> t.startsWith("-- a\r")));
            assertTrue(SqlParser.tokenizeForRebuild("SELECT 1 -- a\r--b\nSELECT 2").stream().anyMatch(t -> t.startsWith("-- a\r")));
            assertEquals(List.of("SELECT", " ", "1", " ", "SELECT", " ", "2"), SqlParser.tokenizeForRebuild("SELECT 1 -- a\r-- b\r\nSELECT 2"));
            assertEquals(List.of("SELECT", " ", "1", " "), SqlParser.tokenizeForRebuild("SELECT 1 -- a\r-- b"));
            assertTrue(SqlParser.tokenizeForRebuild("SELECT 1 -- a\r/ b\nSELECT 2").stream().anyMatch(t -> t.startsWith("-- a\r")));
            assertTrue(SqlParser.tokenizeForRebuild("SELECT 1 -- a\r/* unclosed\nSELECT 2").stream().anyMatch(t -> t.startsWith("-- a\r")));
            assertEquals(List.of("SELECT", " ", "1", " ", "SELECT", " ", "2"), SqlParser.tokenizeForRebuild("SELECT 1 -- a\r/* a / b */\nSELECT 2"));
            assertTrue(SqlParser.tokenizeForRebuild("SELECT 1 -- a\r/* a /* b */\nSELECT 2").stream().anyMatch(t -> t.startsWith("-- a\r")));

            // appendSpaceAfterSkippedBlockCommentIfNeeded, isCodeBlockComment, isSeparator, wouldMergeAcrossComment.
            assertEquals(List.of("a", "-", "b"), SqlParser.tokenize("a/* c */-b"));
            assertEquals(List.of("a", "-"), SqlParser.tokenize("a/* c */-"));
            assertEquals(List.of("-", " ", "-", "b"), SqlParser.tokenize("-/* c */-b"));
            assertEquals(List.of("?", " ", "?"), SqlParser.tokenize("?/* c */?"));
            assertEquals(List.of("a", "--b"), SqlParser.tokenizeForParameters("a/* c */--b"));
            assertTrue(SqlParser.tokenizeForRebuild("a/* c */-- b\nc").contains("c"));
            assertEquals(List.of("a"), SqlParser.tokenize("a/* c */#"));
            assertEquals(List.of("a", " ", "#{p}"), SqlParser.tokenize("a/* c */#{p}"));
            assertTrue(SqlParser.tokenizeForRebuild("a/* c */#note\nb").contains("#note\n"));
            assertEquals(List.of("a", "#", "b"), SqlParser.tokenizeExpression("a/* c */#b", SqlParser.tokenizer(), true));
            final var braceTok = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator('{').build());
            assertEquals(List.of("a", "#", " ", "{", "b"), SqlParser.tokenizeExpression("a#/* c */{b", braceTok, true));
            assertEquals(List.of("a", "#>", "b"), SqlParser.tokenize("a/* c */#>b"));
            assertEquals(List.of("SELECT", " ", "*", " ", "FROM", " ", "#t"), SqlParser.tokenize("SELECT * FROM /* c */#t"));
            assertEquals(List.of("SELECT", " ", "a"), SqlParser.tokenize("SELECT a/* c */#t"));
            assertEquals(List.of("a", "/", "b"), SqlParser.tokenize("a/* c *//b"));
            assertEquals(List.of("a", "/"), SqlParser.tokenize("a/* c *//"));
            assertEquals(List.of("a", "/*m! x */"), SqlParser.tokenizeForRebuild("a/* c *//*m! x */"));
            assertEquals(List.of("a"), SqlParser.tokenizeForRebuild("a/* c *//*M"));
            assertEquals(List.of("a", " ", "b"), SqlParser.tokenizeForRebuild("a/* c *//*Mx */b"));
            assertEquals(List.of("SELECT", " "), SqlParser.tokenize("SELECT #"));

            // Wave 2: denseTokenSpan (>= 512 chars with dense prefix + trailing spaces/non-ASCII), retained hash & partition comma,
            // holdsOnlyCommentsUpTo EOF '-'/'/' and '* ', isSeparator multi-char, wouldMergeAcrossComment '/*' & '#+'.
            final String denseSpaces = "a, ".repeat(60) + " ".repeat(520) + "z";
            final List<String> denseSpaceTokens = SqlParser.tokenize(denseSpaces);
            assertEquals("z", denseSpaceTokens.get(denseSpaceTokens.size() - 1));
            final String denseNonAscii = "a, ".repeat(60) + "é".repeat(520);
            final List<String> denseNonAsciiTokens = SqlParser.tokenize(denseNonAscii);
            assertEquals("é".repeat(520), denseNonAsciiTokens.get(denseNonAsciiTokens.size() - 1));

            assertEquals(List.of("/*+ h */", " "), SqlParser.tokenizeForRebuild("/*+ h */ #c\n"));
            assertTrue(SqlParser.tokenizeForRebuild("/*+ h */ , #c\n").contains("#c\n"));
            assertTrue(SqlParser.tokenizeForRebuild("/*+ h */ ), #c\n").contains("#c\n"));
            assertTrue(SqlParser.tokenizeForRebuild("PARTITION (p0), #c\n").contains("#c\n"));
            assertTrue(SqlParser.tokenizeForRebuild("SELECT * FROM t (a)), #c\n").contains("#c\n"));
            assertFalse(SqlParser.tokenizeForRebuild("SELECT * FROM t PARTITION /*+ h */ (p0) /*+ h */, /*+ h */ #c\n").contains("#c\n"));
            assertFalse(SqlParser.tokenizeForRebuild("SELECT * FROM t a, #c\n").contains("#c\n"));
            assertTrue(SqlParser.tokenizeForRebuild("SELECT * FROM t #c\n").contains("#c\n"));

            assertTrue(SqlParser.tokenizeForRebuild("SELECT 1 -- a\r-").stream().anyMatch(t -> t.startsWith("-- a\r")));
            assertTrue(SqlParser.tokenizeForRebuild("SELECT 1 -- a\r/").stream().anyMatch(t -> t.startsWith("-- a\r")));
            assertEquals(List.of("SELECT", " ", "1", " ", "SELECT", " ", "2"), SqlParser.tokenizeForRebuild("SELECT 1 -- a\r/* a * b */\nSELECT 2"));

            assertEquals(List.of("a", "#"), SqlParser.tokenizeExpression("a/* c */#", SqlParser.tokenizer(), true));
            final var colonTok = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("::").build());
            assertEquals(List.of("a", "::", "b"), colonTok.tokenize("a/* c */::b"));
            assertEquals(List.of("a", "/", " ", "*", "b"), SqlParser.tokenize("a//* c */*b"));
            assertEquals(List.of("a", "#", "+", "b"), SqlParser.tokenizeExpression("a#/* c */+b", SqlParser.tokenizer(), true));
        }
    }

    @Nested
    class TokenStorage {
        @Test
        void testRepeatedWordsPreserveCollidingNamesAndCustomSeparators() {
            final String sql = "SELECT alpha, alXha FROM t WHERE " + "a.id = :id OR a.xd = :md OR ".repeat(64) + "a.id = :id";
            // These pairs have identical lengths and end characters. A recent-word hit needs an exact match.
            final List<String> tokens = SqlParser.tokenize(sql);
            assertEquals(sql, String.join("", tokens));
            assertEquals(65, tokens.stream().filter(":id"::equals).count());
            assertEquals(64, tokens.stream().filter(":md"::equals).count());
            final var custom = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(", ").withSeparator(" = ").build());
            final List<String> withCompoundSeparators = custom.tokenize(sql);
            assertTrue(withCompoundSeparators.contains(", "));
            assertTrue(withCompoundSeparators.contains(" = "));
            assertEquals(sql, String.join("", withCompoundSeparators));
        }

        @Test
        void testSparseSqlDoesNotChangeTokenContents() {
            final String content = "a".repeat(1024 * 1024);
            final String literal = "'" + content + "'";

            assertEquals(List.of(content), SqlParser.tokenize(content));
            assertEquals(List.of(literal), SqlParser.tokenize(literal));
            assertEquals(List.of("SELECT", " ", "1"), SqlParser.tokenize("/*" + content + "*/ SELECT 1"));
            assertEquals(List.of("SELECT", " ", "1"), SqlParser.tokenize("--" + content + "\nSELECT 1"));
            assertEquals(List.of(), SqlParser.tokenize("/*" + content + "*/"));
        }

        @Test
        void testTokenListGrowthAcrossSparseAndDenseSections() {
            final String literal = "'" + "x".repeat(8192) + "'";
            final String values = QueryUtil.placeholders(2048);
            for (final String sql : List.of(literal + ", " + values, values + ", " + literal)) {
                final List<String> tokens = SqlParser.tokenize(sql);
                assertEquals(sql, String.join("", tokens));
                assertEquals(2048, tokens.stream().filter("?"::equals).count());
                tokens.add("extra");
                assertEquals("extra", tokens.getLast());
            }
        }

        @Test
        void testDenseSqlGrowsBeyondTheInitialTokenCapacity() {
            final int count = 20000;
            final List<String> expected = new ArrayList<>(count * 2 + 1);

            for (int i = 0; i < count; i++) {
                expected.add("x");
                expected.add(",");
            }

            expected.add("x");
            assertEquals(expected, SqlParser.tokenize("x,".repeat(count) + "x"));
        }

        @Test
        void testDenseTailAfterSparsePrefixAvoidsRepeatedTokenArrayGrowth() {
            final com.sun.management.ThreadMXBean counter = allocationCounter();

            final String padding = "x".repeat(8192);
            for (final int count : new int[] { 1024, 2048 }) {
                final String values = QueryUtil.placeholders(count);
                final long denseBytes = tokenizationBytes(counter, values, count);
                final String select = "SELECT * FROM users WHERE user_id IN (" + values + ")";
                for (final String sql : List.of(select, "/*" + padding + "*/ " + select, "-- " + padding + "\n" + values, " ".repeat(8192) + values,
                        "SELECT " + "a".repeat(200) + " FROM t WHERE id IN (" + values + ")")) {
                    final long bytes = tokenizationBytes(counter, sql, count);
                    // A short SELECT or a discarded comment should cost much less than another token array.
                    assertTrue(bytes < denseBytes * 3 / 2, "Allocated " + bytes + " bytes vs " + denseBytes + " bytes without a prefix");
                }

                // A quoted prefix also retains a copy of the literal, potentially in UTF-16.
                final long literalBytes = tokenizationBytes(counter, "SELECT '" + padding + "', " + values, count);
                assertTrue(literalBytes < denseBytes * 3 / 2 + 2L * padding.length(), "Allocated " + literalBytes + " bytes with a literal prefix");
            }
        }

        @Test
        void testLastIdentifierDoesNotTriggerSpeculativeTokenArrayGrowth() {
            final com.sun.management.ThreadMXBean counter = allocationCounter();
            final String[] columns = java.util.stream.IntStream.range(0, 46).mapToObj(i -> "column_" + i).toArray(String[]::new);
            final String prefix = "SELECT " + String.join(", ", columns) + " FROM t WHERE id IN (" + QueryUtil.placeholders(283) + ") ORDER BY ";
            // The shorter identifier starts with just one slot left in the estimated array. Both names need only that one slot.
            final long longer = tokenizationBytes(counter, prefix + "long_user_id", 283);
            final long shorter = tokenizationBytes(counter, prefix + "user_id", 283);
            assertTrue(shorter < longer * 5 / 4, "Allocated " + shorter + " bytes vs " + longer + " bytes with a longer identifier");
        }

        @Test
        void testSparseSuffixDoesNotReserveOneTokenPerCharacter() {
            final com.sun.management.ThreadMXBean counter = allocationCounter();
            final String padding = "x".repeat(5000);
            for (final int count : new int[] { 100, 1000 }) {
                final String select = "SELECT * FROM t WHERE id IN (" + QueryUtil.placeholders(count) + ")";
                final long denseBytes = tokenizationBytes(counter, select, count);
                for (final String suffix : List.of(" /*" + padding + "*/", " /*" + "a,b,".repeat(1250) + "*/", " -- " + padding, " ".repeat(5000))) {
                    final long bytes = tokenizationBytes(counter, select + suffix, count);
                    assertTrue(bytes < denseBytes * 3 / 2, "Allocated " + bytes + " bytes vs " + denseBytes + " bytes without a suffix");
                }

                // Only the literal itself needs space proportional to the padding, possibly in UTF-16.
                final long literalBytes = tokenizationBytes(counter, select + " AND notes = '" + padding + "'", count);
                assertTrue(literalBytes < denseBytes * 3 / 2 + 2L * padding.length(), "Allocated " + literalBytes + " bytes with a literal suffix");
            }

            // A short comment between dense lists should not force a second large allocation.
            final String values = QueryUtil.placeholders(1000);
            final long uninterrupted = tokenizationBytes(counter, values + ", " + values, 2000);
            final long interrupted = tokenizationBytes(counter, values + ", /*" + "x".repeat(256) + "*/ " + values, 2000);
            assertTrue(interrupted < uninterrupted * 5 / 4, "Allocated " + interrupted + " bytes vs " + uninterrupted + " bytes without a comment");
        }

        private static com.sun.management.ThreadMXBean allocationCounter() {
            final java.lang.management.ThreadMXBean threadBean = java.lang.management.ManagementFactory.getThreadMXBean();
            assumeTrue(threadBean instanceof com.sun.management.ThreadMXBean, "per-thread allocation counter unavailable");
            final com.sun.management.ThreadMXBean counter = (com.sun.management.ThreadMXBean) threadBean;
            assumeTrue(counter.isThreadAllocatedMemorySupported() && counter.isThreadAllocatedMemoryEnabled() && counter.getCurrentThreadAllocatedBytes() >= 0,
                    "per-thread allocation counter unsupported or disabled");
            return counter;
        }

        private static long tokenizationBytes(final com.sun.management.ThreadMXBean counter, final String sql, final int count) {
            final List<String> expected = SqlParser.tokenize(sql);
            assertEquals(count, expected.stream().filter("?"::equals).count());
            long minimum = Long.MAX_VALUE;
            for (int i = 0; i < 5; i++) {
                final long before = counter.getCurrentThreadAllocatedBytes();
                final List<String> actual = SqlParser.tokenize(sql);
                minimum = Math.min(minimum, counter.getCurrentThreadAllocatedBytes() - before);
                assertEquals(expected, actual);
            }
            return minimum;
        }
    }

    @Nested
    class OperatorsAndParameters {
        @Test
        void testParseComplexOperators() {
            // Test multi-character operators
            String sql = "SELECT * WHERE a != b AND c <=> d AND e || f AND g && h";
            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("!="));
            assertTrue(tokens.contains("<=>"));
            assertTrue(tokens.contains("||"));
            assertTrue(tokens.contains("&&"));

            // Test assignment operators
            sql = "UPDATE table SET a += 1, b -= 2, c *= 3, d /= 4";
            tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("+="));
            assertTrue(tokens.contains("-="));
            assertTrue(tokens.contains("*="));
            assertTrue(tokens.contains("/="));
        }

        @Test
        void testParseMyBatisParameters() {
            // Test MyBatis/iBatis parameter syntax
            String sql = "SELECT * FROM users WHERE id = #{userId} AND name = #{userName}";
            List<String> tokens = SqlParser.tokenize(sql);

            // # should not be separated when followed by {
            assertTrue(tokens.contains("#{userId}"));
            assertTrue(tokens.contains("#{userName}"));
        }

        @Test
        void testParseOperators() {
            // Test various operators
            String sql = "SELECT * FROM users WHERE age >= 18 AND status != 'inactive' OR role IN ('admin', 'user')";
            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains(">="));
            assertTrue(tokens.contains("!="));
            assertTrue(tokens.contains("IN"));
            assertTrue(tokens.contains("AND"));
            assertTrue(tokens.contains("OR"));

            // Test more operators
            sql = "SELECT * WHERE a = b AND c <> d AND e <= f AND g < h AND i > j AND k >> l";
            tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("="));
            // assertTrue(tokens.contains("<>"));
            assertTrue(tokens.contains("<="));
            assertTrue(tokens.contains("<"));
            assertTrue(tokens.contains(">"));
            assertTrue(tokens.contains(">>"));
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @MethodSource("operatorTokenizationCases")
        void testTokenizeOperatorsIncludesExpectedTokens(final String sql, final List<String> expectedTokens) {
            final List<String> tokens = SqlParser.tokenize(sql);
            assertNotNull(tokens);
            for (final String expected : expectedTokens) {
                assertTrue(tokens.contains(expected), () -> "Expected operator token '" + expected + "' in " + tokens);
            }
        }

        @Test
        void testParseWithPostgresJsonQuestionAndOperator() {
            List<String> tokens = SqlParser.tokenize("SELECT * FROM events WHERE payload ?& array['a']");
            assertTrue(tokens.contains("?&"), "PostgreSQL JSONB ?& operator must stay a single token: " + tokens);
            assertFalse(tokens.contains("?"), "PostgreSQL JSONB ?& operator must not be split into a JDBC placeholder: " + tokens);
        }

        // ----------------------------------------------------------------------------------------------
        // parse -- multi-character operator longest-match-first
        // ----------------------------------------------------------------------------------------------

        @Test
        void testParse_longestMultiCharOperatorWins() {
            assertTrue(SqlParser.tokenize("a >>= b").contains(">>="));
            assertTrue(SqlParser.tokenize("a >> b").contains(">>"));
            assertTrue(SqlParser.tokenize("a ->> b").contains("->>"));
            assertTrue(SqlParser.tokenize("a #>> b").contains("#>>"));
            // Oracle outer-join marker is a registered 3-char separator.
            assertTrue(SqlParser.tokenize("WHERE a (+) = b").contains("(+)"));
        }

        private static Stream<Arguments> operatorTokenizationCases() {
            return Stream.of(Arguments.of("SELECT * WHERE a ~= b AND c ^= d AND e :: text AND f @> g", List.of("~=", "^=", "::", "@>")),
                    Arguments.of("SELECT price * quantity + tax - discount FROM orders", List.of("*", "+", "-")),
                    Arguments.of("SELECT value & mask FROM data", List.of("&")), Arguments.of("SELECT id % 10 FROM users", List.of("%")),
                    Arguments.of("SELECT * FROM users WHERE age >= 18 AND age <= 65", List.of(">=", "<=")),
                    Arguments.of("SELECT * FROM users WHERE age >= 18 AND status = 'active'", List.of(">=", "AND", "=")));
        }
    }

    @Nested
    class CommentTokens {
        @Test
        void testParse_blockCommentBodyStartingWithSlashIsFullyConsumed() {
            // The whole "/*/x*/" is a single comment -> nothing is emitted.
            assertTrue(SqlParser.tokenize("/*/x*/").isEmpty());
            // "b" is inside an unterminated comment (opened by "/*/ b"), so only "a" + space remain.
            assertEquals(Arrays.asList("a", " "), SqlParser.tokenize("a /*/ b"));
            // The comment is stripped and the surrounding tokens survive (no stray "path", "*", "/").
            assertEquals("SELECT 1 FROM t", String.join("", SqlParser.tokenize("SELECT 1 /*/path*/ FROM t")));
        }

        // Cover comment-retention and hash-prefixed temp table parsing branches.
        @Test
        void testParse_KeepCommentsDirective() {
            String sql = "-- Keep comments\nSELECT /* keep me */ name FROM users";

            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains("/* keep me */"));
        }

        @Test
        void testParse_keepCommentsRetainsMultipleBlockComments() {
            String sql = "-- Keep comments\nSELECT /* a */ 1 /* b */ FROM t";
            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("/* a */"));
            assertTrue(tokens.contains("/* b */"));
        }

        @Test
        void testParse_keepCommentsRetainsSlashBodyBlockCommentAsOneToken() {
            final List<String> tokens = SqlParser.tokenize("-- Keep comments\nSELECT /*/x*/ FROM t");

            assertTrue(tokens.contains("/*/x*/"), "the whole /*/x*/ must be kept as a single comment token: " + tokens);
        }

        @Test
        void testParse_keepCommentsStillStripsLineComments() {
            // The "-- Keep comments" marker keeps block comments but line/hash comments are always stripped.
            String sql = "-- Keep comments\nSELECT 1 -- gone\n/* kept */ FROM t # also gone\n";
            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("/* kept */"));
            assertFalse(tokens.stream().anyMatch(w -> w.contains("gone")));
        }

        @Test
        void testParse_unterminatedBlockCommentDoesNotThrow() {
            List<String> tokens = SqlParser.tokenize("SELECT 1 /* unterminated");

            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains("1"));
        }

        // ----------------------------------------------------------------------------------------------
        // A couple of extra parse()/isFunctionName edge paths for completeness.
        // ----------------------------------------------------------------------------------------------

        @Test
        void testParse_unterminatedSingleQuoteKeepsRemainderAsOneToken() {
            // An unterminated quote swallows the rest of the input as a single token (documented behavior).
            List<String> tokens = SqlParser.tokenize("SELECT 'oops FROM t");

            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.stream().anyMatch(w -> w.startsWith("'oops")));
        }

        @Test
        void testParseComments() {
            // Test single-line comments
            String sql = "SELECT * FROM users -- This is a comment\nWHERE id = 1";
            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains("WHERE"));
            assertFalse(tokens.stream().anyMatch(w -> w.contains("This is a comment")));

            // Test multi-line comments
            sql = "SELECT * /* multi-line\ncomment */ FROM users";
            tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains("FROM"));
            assertFalse(tokens.stream().anyMatch(w -> w.contains("multi-line")));
        }

        @Test
        void testPostgreSqlJsonPathOperatorsAreNotCommentsOrParameters() {
            final String removePath = "SELECT payload #- '{address,city}' FROM events WHERE id = ?";
            final List<String> removePathWords = SqlParser.tokenize(removePath);

            assertTrue(removePathWords.contains("#-"), removePathWords.toString());
            assertTrue(removePathWords.contains("WHERE"), removePathWords.toString());
            assertEquals(1, ParsedSql.parse(removePath).parameterCount());

            final String pathPredicate = "SELECT payload @? '$.items[*] ? (@.price > 10)' FROM events WHERE id = ?";
            final List<String> pathPredicateWords = SqlParser.tokenize(pathPredicate);

            assertTrue(pathPredicateWords.contains("@?"), pathPredicateWords.toString());
            assertEquals(1, ParsedSql.parse(pathPredicate).parameterCount());
        }

        @Test
        void testTokenize_BlockCommentsPreserveSeparatedOperatorBoundaries() {
            assertEquals(List.of("SELECT", " ", "1", "-", " ", "-", "2"), SqlParser.tokenize("SELECT 1-/* c */-2"));
            assertEquals(List.of("SELECT", " ", "1", "/", " ", "*", "2"), SqlParser.tokenize("SELECT 1//* c */*2"));
            assertEquals(List.of("SELECT", " ", "1", "<", " ", "=", "2"), SqlParser.tokenize("SELECT 1</* c */=2"));
            assertEquals(List.of("SELECT", " ", "1", "-", " ", "-", "2"), SqlParser.tokenize("SELECT 1-/* a *//* b */-2"));

            final SqlParser.Tokenizer custom = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("+~+").build());
            assertEquals(List.of("SELECT", " ", "1", "+", " ", "~", "+", "2"), custom.tokenize("SELECT 1+/* c */~+2"));
            assertEquals(List.of("SELECT", " ", "1", "+", "~", " ", "+", "2"), custom.tokenize("SELECT 1+~/* c */+2"));
            assertEquals(List.of("SELECT", " ", "(", ")"), SqlParser.tokenize("SELECT (/* c */)"));
            assertEquals(List.of("SELECT", " ", "doc", " ", "?", " ", "?"), SqlParser.tokenize("SELECT doc ?/* c */?"));
            assertEquals(List.of("SELECT", " ", "doc", " ", "?", " ", "?"), SqlParser.tokenize("SELECT doc ?/* c *//* d */?"));
        }

        @Test
        void testTokenizeDropsAdjacentBlockAndTrailingLineComments() {
            // skipped block comment immediately before stripped line comment at EOF emits no spurious trailing space.
            assertEquals(List.of("SELECT", " ", "1", "-"), SqlParser.tokenize("SELECT 1-/* c */-- tail"));
        }

        @Test
        void testParse_lineCommentsInsideListElementsAreCrossed() {
            // Line comments within a list element (between name and alias, AS, or function arguments)
            // must be crossed so a valid FROM-list temp table is kept...
            for (final String sql : List.of("SELECT * FROM t1 -- comment\n a1, #t2", "SELECT * FROM t1 AS -- comment\n a1, #t2",
                    "SELECT * FROM fn -- comment\n (1) a1, #t2")) {
                assertTrue(SqlParser.tokenize(sql).contains("#t2"), sql);
                assertEquals(sql.indexOf("#t2"), SqlParser.indexOfToken(sql, "#t2"), sql);
            }

            // ...and comment text like "-- '" cannot pair with an earlier quote to expose a fake FROM anchor.
            for (final String sql : List.of("SELECT 'FROM' -- '\n a, #t", "SELECT 'FROM' -- '\n AS a, #t")) {
                assertFalse(SqlParser.tokenize(sql).contains("#t"), sql);
                assertEquals(-1, SqlParser.indexOfToken(sql, "#t"), sql);
            }
        }

        @Test
        void testQualificationDotsProtectBracketedNamesAcrossTrivia() {
            for (final String gap : List.of(" ", " /* note */ ", " -- note\n", "\n")) {
                for (final String name : List.of("[:x/*]", "[?--]", "[?]]tail]", "[:x'quote]")) {
                    final String sql = "SELECT t." + gap + name + " FROM t";
                    assertTrue(SqlParser.tokenize(sql).contains(name), sql);
                    assertEquals(name, SqlParser.nextToken(sql, sql.indexOf('[')), sql);
                    assertEquals(sql.lastIndexOf("FROM"), SqlParser.indexOfToken(sql, "FROM"), sql);
                }
            }
        }

        @Test
        void testTokenizeForRebuildKeepsLoneCarriageReturnLineCommentThroughLineFeed() {
            // MySQL/SQLite/CockroachDB end "--" only at '\n': text after a lone '\r' must not become a separate SQL token.
            assertTrue(SqlParser.tokenizeForRebuild("DELETE FROM t WHERE id = ? -- only one row\r OR 1 = 1\n").contains("-- only one row\r OR 1 = 1\n"));
            assertTrue(SqlParser.tokenizeForRebuild("UPDATE t SET a = a --x\r OR 1 = 1\nWHERE id = ?").contains("--x\r OR 1 = 1\n"));
            assertTrue(SqlParser.tokenizeForRebuild("/* x */ # head\r DELETE FROM t\nWHERE id = ?").contains("# head\r DELETE FROM t\n"));
            assertTrue(SqlParser.tokenizeForRebuild("-- head\r DELETE FROM t").contains("-- head\r DELETE FROM t"));

            // CRLF, and only whitespace after the lone CR, read the same everywhere: the comment is dropped as before.
            assertFalse(String.join("", SqlParser.tokenizeForRebuild("DELETE FROM t WHERE id = ? -- c\r\n OR 1 = 1")).contains("--"));
            assertFalse(String.join("", SqlParser.tokenizeForRebuild("DELETE FROM t WHERE id = ? -- c\r  \nAND x = 1")).contains("--"));
            assertTrue(SqlParser.tokenizeForRebuild("UPDATE t SET a = a --x\r\nWHERE id = ?").contains("--x\r\n"));
            // A kept compact "--x" line with no later LF: the comment runs to the end either way, so it still ends at the CR.
            assertTrue(SqlParser.tokenizeForRebuild("UPDATE t SET a = a --x\r OR 1 = 1").contains("--x\r"));
        }

        @Test
        void testLeadingContentAndCommentsWithCustomSeparators() {
            final var custom = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("name").withSeparator(" +").build());
            for (final var tokenizer : List.of(SqlParser.tokenizer(), custom)) {
                assertTrue(QueryUtil.hasSqlTokenOutsideComments(tokenizer, "\u0000\u00a0 name /* outer /* inner */ tail */"));
                assertTrue(QueryUtil.hasSqlTokenOutsideComments(tokenizer, " +"));
                assertTrue(QueryUtil.hasSqlTokenOutsideComments(tokenizer, "-- first\n/* second */value"));
                assertFalse(QueryUtil.hasSqlTokenOutsideComments(tokenizer, " /* outer /* inner */ tail */ -- comment"));
                assertFalse(QueryUtil.hasSqlTokenOutsideComments(tokenizer, "\u0000\u00a0\u007f"));
                assertFalse(QueryUtil.hasSqlTokenOutsideComments(tokenizer, "# only a comment"));
            }
        }

        @Test
        void testBlockCommentFollowedByHashCommentOrBinding() {
            assertEquals(List.of("id"), SqlParser.tokenize("id/* hint */# trailing"));
            assertEquals(List.of("id", " ", "#{key}"), SqlParser.tokenize("id/* hint */#{key}"));
            assertEquals(List.of("id", " ", "next"), SqlParser.tokenize("id/* hint */# trailing\nnext"));
            final var config = SqlParser.TokenizerConfig.builder().withSeparator("+=>").withSeparator("+=!>").withSeparator("+@>").build();
            assertFalse(config.matchesCaseInsensitiveSeparator(null));
            final var tokenizer = SqlParser.tokenizer(config);
            assertEquals(List.of("+", " ", "=", ">"), tokenizer.tokenize("+/* x */=>"));
            assertEquals(List.of("+", "!>"), tokenizer.tokenize("+/* x */!>"));
            assertEquals(List.of("+", "@", " ", ">"), tokenizer.tokenize("+@/* x */>"));
            assertEquals(List.of("+", "*", ">"), tokenizer.tokenize("+*/* x */>"));
        }

        @Test
        void testCommentTokensDistinguishEmptyTextFromPaddedWords() {
            assertTrue(SqlParser.isCommentOrSpaceToken("/* note */"));
            assertTrue(SqlParser.isCommentOrSpaceToken("-- note"));
            assertTrue(SqlParser.isCommentOrSpaceToken(""));
            assertTrue(SqlParser.isCommentOrSpaceToken(null));
            assertFalse(SqlParser.isCommentOrSpaceToken(" x"));
        }
    }

    @Nested
    class HashIdentifiersAndTableSources {
        @Test
        void testDropTableIfExistsKeepsTempTableName() {
            assertEquals(List.of("DROP", " ", "TABLE", " ", "IF", " ", "EXISTS", " ", "#tmp"), SqlParser.tokenize("DROP TABLE IF EXISTS #tmp"));
            assertEquals(21, SqlParser.indexOfToken("DROP TABLE IF EXISTS #tmp", "#tmp"));
            assertEquals("#b", SqlParser.tokenize("drop table /* c */ if -- c\n exists tempdb..#a, #b").getLast());
            // Without TABLE IF before it, EXISTS introduces no table name.
            for (final String sql : List.of("WHERE EXISTS #note", "WHERE IF EXISTS #note", "DROP VIEW IF EXISTS #note", "SELECT t.table IF EXISTS #note")) {
                assertEquals(-1, SqlParser.indexOfToken(sql, "#note"), sql);
            }
        }

        // Regression: the memo's line-comment pass classified a temp table that follows a line comment ("FROM -- c\n#t") as a
        // comment opener, contradicting the tokenizer; a later backward walk then anchored "-- d\n#u" to FROM and kept "#u".
        @Test
        void testHashAfterLineCommentIsNotAnchoredThroughEarlierTempTableLine() {
            final List<String> tokens = SqlParser.tokenize("SELECT * FROM -- c\n#t WHERE a = 1 -- d\n#u");
            assertTrue(tokens.contains("#t"), tokens.toString());
            assertFalse(tokens.contains("#u"), tokens.toString());
            assertEquals(-1, SqlParser.indexOfToken("SELECT * FROM -- c\n#t WHERE a = 1 -- d\n#u x WHERE", "WHERE", 30));
        }

        @Test
        void testOperatorsNeverConsumeTheHashOfAnAdjacentMybatisBinding() {
            for (final String prefix : List.of("?", "#")) {
                final String sql = "doc " + prefix + "#{key} FROM t";
                final List<String> expected = List.of("doc", " ", prefix, "#{key}", " ", "FROM", " ", "t");
                assertEquals(expected, SqlParser.tokenize(sql), sql);
                assertEquals(expected, SqlParser.tokenizeForParameters(sql), sql);
                assertEquals(prefix, SqlParser.nextToken(sql, 4));
                assertEquals(5, SqlParser.nextTokenEndIndex(sql, 4));
                assertEquals(5, SqlParser.indexOfToken(sql, "#{key}"));
                assertEquals(-1, SqlParser.indexOfToken(sql, prefix + "#"));
                final SqlParser.TokenCursor cursor = SqlParser.cursor(sql);
                for (final String token : List.of("doc", prefix, "#{key}", "FROM", "t")) {
                    assertTrue(cursor.next());
                    assertEquals(token, cursor.token());
                    assertEquals(token, sql.substring(cursor.startIndex(), cursor.endIndex()));
                }
                assertFalse(cursor.next());
            }

            final SqlParser.Tokenizer custom = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("@@#").build());
            assertEquals(List.of("doc", "@@", "#{key}"), custom.tokenize("doc@@#{key}"));
            assertEquals(List.of("doc", "@@#", "key"), custom.tokenize("doc@@#key"));
            assertEquals(List.of("doc", "?#", "key", " ", "##", " ", "value"), SqlParser.tokenize("doc?#key ## value"));
        }

        @Test
        void testParse_earlierHashTempTableDoesNotHideLaterHashTempTable() {
            final List<String> tokens = SqlParser.tokenize("UPDATE #t1 SET x = 1 FROM #t2");

            assertTrue(tokens.contains("#t1"), tokens.toString());
            assertTrue(tokens.contains("#t2"), tokens.toString());
        }

        @Test
        void testParse_HashPrefixedIdentifier() {
            String sql = "SELECT * FROM #temp_users WHERE id = 1";

            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("#temp_users"));
            assertTrue(tokens.contains("WHERE"));
        }

        @Test
        void testParse_hashPrefixedIdentifierAfterComments() {
            List<String> blockCommentWords = SqlParser.tokenize("SELECT * FROM /* temp */ #tmp WHERE id = 1");
            List<String> tightBlockCommentWords = SqlParser.tokenize("SELECT * FROM/* temp */#tmp WHERE id = 1");
            List<String> lineCommentWords = SqlParser.tokenize("SELECT * FROM -- temp\n#tmp WHERE id = 1");

            assertTrue(blockCommentWords.contains("#tmp"));
            assertTrue(blockCommentWords.contains("WHERE"));
            assertTrue(tightBlockCommentWords.contains("#tmp"));
            assertTrue(tightBlockCommentWords.contains("WHERE"));
            assertTrue(lineCommentWords.contains("#tmp"));
            assertTrue(lineCommentWords.contains("WHERE"));
        }

        // ----------------------------------------------------------------------------------------------
        // Hash-prefixed identifiers in comma-separated lists (2026-07-10): a '#' element after a comma
        // in a list governed by FROM/JOIN/INTO/UPDATE/TABLE is an identifier, not a MySQL hash comment.
        // Outside those contexts (e.g. a SELECT list) a '#' after a comma is still a comment.
        // ----------------------------------------------------------------------------------------------

        @Test
        void testParse_hashTempTableAfterCommaInFromListIsKept() {
            // Regression: "#t2 WHERE id = 1" used to be swallowed as a MySQL hash comment because the
            // backward scan from '#t2' landed on ',' instead of the FROM keyword.
            final List<String> tokens = SqlParser.tokenize("SELECT * FROM #t1, #t2 WHERE id = 1");

            assertTrue(tokens.contains("#t1"), tokens.toString());
            assertTrue(tokens.contains("#t2"), tokens.toString());
            assertTrue(tokens.contains("WHERE"), tokens.toString());
            assertTrue(tokens.contains("1"), tokens.toString());
        }

        @Test
        void testParse_hashTempTableAfterDmlTopClauseIsKept() {
            final List<String> insertWords = SqlParser.tokenize("INSERT TOP (10) #stage (id) VALUES (1)");
            final List<String> deleteWords = SqlParser.tokenize("DELETE TOP (25) PERCENT #stage WHERE id = 1");
            final List<String> mergeWords = SqlParser.tokenize("MERGE TOP 5 #stage USING source ON 1 = 1 WHEN MATCHED THEN DELETE");

            assertTrue(insertWords.contains("#stage"), insertWords.toString());
            assertTrue(deleteWords.contains("#stage"), deleteWords.toString());
            assertTrue(mergeWords.contains("#stage"), mergeWords.toString());
        }

        @Test
        void testParse_hashTempTableAfterUpdateTopClauseIsKept() {
            // "UPDATE TOP (n) #tmp SET ..." is idiomatic T-SQL; #stage and the SET clause must survive.
            final List<String> updateWords = SqlParser.tokenize("UPDATE TOP (10) #stage SET x = 1");
            final List<String> percentWords = SqlParser.tokenize("UPDATE TOP (25) PERCENT #stage SET x = 1");

            assertTrue(updateWords.contains("#stage"), updateWords.toString());
            assertTrue(updateWords.contains("SET"), updateWords.toString());
            assertTrue(percentWords.contains("#stage"), percentWords.toString());
            assertTrue(percentWords.contains("SET"), percentWords.toString());
        }

        @Test
        void testParse_hashTempTableAsImplicitDmlTargetIsKept() {
            final List<String> insertWords = SqlParser.tokenize("INSERT #stage (id) VALUES (1)");
            final List<String> deleteWords = SqlParser.tokenize("DELETE #stage WHERE id = 1");
            final List<String> mergeWords = SqlParser.tokenize("MERGE #stage USING source ON 1 = 1 WHEN MATCHED THEN DELETE");

            assertTrue(insertWords.contains("#stage"), insertWords.toString());
            assertTrue(insertWords.contains("VALUES"), insertWords.toString());
            assertTrue(deleteWords.contains("#stage"), deleteWords.toString());
            assertTrue(deleteWords.contains("WHERE"), deleteWords.toString());
            assertTrue(mergeWords.contains("#stage"), mergeWords.toString());
            assertTrue(mergeWords.contains("USING"), mergeWords.toString());
        }

        @Test
        void testParse_hashTempTableJoinChainStillKept() {
            // The keyword-adjacent (comma-less) recognition is unchanged.
            final List<String> tokens = SqlParser.tokenize("SELECT * FROM #t1 JOIN #t2 ON a = b");

            assertTrue(tokens.contains("#t1"), tokens.toString());
            assertTrue(tokens.contains("#t2"), tokens.toString());
        }

        @Test
        void testParse_hashTempTableListAcrossLinesIsKept() {
            // The backward walk may cross a newline between the comma and the earlier list elements.
            final List<String> tokens = SqlParser.tokenize("SELECT * FROM #t1,\n#t2 WHERE id = 1");

            assertTrue(tokens.contains("#t2"), tokens.toString());
            assertTrue(tokens.contains("WHERE"), tokens.toString());
        }

        @Test
        void testParse_hashTempTableListAfterIntoKeepsTail() {
            final List<String> tokens = SqlParser.tokenize("SELECT a INTO #t1, #t2 FROM x");

            assertTrue(tokens.contains("#t2"), tokens.toString());
            assertTrue(tokens.contains("FROM"), tokens.toString());
            assertTrue(tokens.contains("x"), tokens.toString());
        }

        @Test
        void testParseHashJsonOperatorsAreNotComments() {
            String sql = "SELECT payload #> '{meta,status}' AS status_json FROM docs WHERE payload #>> '{meta,status}' = 'active'";
            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("#>"));
            assertTrue(tokens.contains("#>>"));
            assertTrue(tokens.contains("FROM"));
            assertTrue(tokens.contains("WHERE"));
            assertTrue(tokens.contains("'active'"));
        }

        @Test
        void testParseHashTempTableIsNotComment() {
            String sql = "SELECT * FROM #tmp WHERE id = :id";
            List<String> tokens = SqlParser.tokenize(sql);
            String joined = String.join("", tokens);

            assertTrue(joined.contains("#tmp"));
            assertTrue(tokens.contains("WHERE"));
            assertTrue(tokens.contains(":id"));
        }

        @Test
        void testParseWithDoubleHashOperator() {
            List<String> tokens = SqlParser.tokenize("SELECT 1 ## 2");
            assertTrue(tokens.contains("##"));
        }

        // a trailing WITH (...) hint, TABLESAMPLE (...) clause or alias column list does not stop the FROM-list walk.
        @Test
        void testTempTableAfterTableHintSampleOrAliasColumnsInFromList() {
            for (final String sql : List.of("SELECT * FROM t1 WITH (NOLOCK), #t2 WHERE x = ?", "SELECT * FROM #t1 WITH (NOLOCK), #t2 WHERE x = ?",
                    "SELECT * FROM t1 AS a WITH (NOLOCK), #t2 WHERE x = ?", "SELECT * FROM (VALUES (1), (2)) AS v(a), #t2 WHERE x = ?",
                    "SELECT * FROM t1 TABLESAMPLE (10 PERCENT), #t2 WHERE x = ?",
                    "SELECT * FROM t1 a TABLESAMPLE SYSTEM (10) WITH (NOLOCK), #t2 WHERE x = ?")) {
                final List<String> tokens = SqlParser.tokenize(sql);
                assertTrue(tokens.contains("#t2"), sql);
                assertTrue(tokens.contains("?"), sql);
            }

            // Any other parenthesized group still ends the walk, so these '#' stay MySQL comments.
            assertFalse(SqlParser.tokenize("/* values */ (1, 2), #old\n(3, 4)").contains("#old"));
            assertFalse(SqlParser.tokenize("INSERT INTO t VALUES (1), #c\n(2)").contains("#c"));
            assertFalse(SqlParser.tokenize("SELECT a, f(x), #c\nFROM t").contains("#c"));
            assertFalse(SqlParser.tokenize("SELECT a FROM t WHERE b IN (1), #c\n").contains("#c"));
        }

        // V1-5: a REPEATABLE (seed) group after TABLESAMPLE (...) belongs to the sampling clause and does not stop the walk either.
        @Test
        void testTempTableAfterTableSampleRepeatableInFromList() {
            for (final String sql : List.of("SELECT * FROM t TABLESAMPLE (10 PERCENT) REPEATABLE (5), #t2 WHERE x = ?",
                    "SELECT * FROM t AS a TABLESAMPLE SYSTEM (10) REPEATABLE /* seed */ (5), #t2 WHERE x = ?",
                    "SELECT * FROM t TABLESAMPLE BERNOULLI (10) REPEATABLE (5) WITH (NOLOCK), #t2 WHERE x = ?")) {
                final List<String> tokens = SqlParser.tokenize(sql);
                assertTrue(tokens.contains("#t2"), sql);
                assertTrue(tokens.contains("?"), sql);
                assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
            }

            // REPEATABLE (...) without a sampling clause before it, or a second one, still ends the walk.
            assertFalse(SqlParser.tokenize("SELECT * FROM t REPEATABLE (5), #c\n").contains("#c"));
            assertFalse(SqlParser.tokenize("SELECT * FROM t TABLESAMPLE (1) REPEATABLE (5) REPEATABLE (6), #c\n").contains("#c"));
        }

        @Test
        void testTokenizeDistinguishesMergeSourceFromHashComment() {
            // Zero-trivia '#' glued to a keyword-shaped identifier ("merge#todo") is a comment, whereas leading-dot SQL Server
            // MERGE targets ("MERGE .dbo.t USING #s") preserve the "#s" temp-table source.
            assertFalse(SqlParser.tokenize("SELECT merge#todo :x\nFROM pulls").contains("#todo"));
            assertTrue(SqlParser.tokenize("MERGE .dbo.t USING #s ON 1 = 1 WHEN MATCHED THEN DELETE").contains("#s"));
        }

        @Test
        void testTokenizeTempTableAfterNestedSubscript() {
            // Subscripts with nested ']]' or quotes containing ']'/')' do not corrupt group or line-comment matching.
            assertEquals(Arrays.asList("DELETE", " ", "TOP", " ", "(", "data['a]b)']", ")", " ", "#t"), SqlParser.tokenize("DELETE TOP (data['a]b)']) #t"));
            assertTrue(SqlParser.tokenize("SELECT 1 FROM (SELECT ARRAY[[1]]) a, #t").contains("#t"));
        }

        @Test
        void testTokenizeTempTableAfterPotentialCommentOpeners() {
            // Non-nesting block comment with an inner "/*" still skips back to its earliest opener so "#t" after FROM is kept.
            assertTrue(SqlParser.tokenize("SELECT 1 FROM /* /tmp/* */ #t").contains("#t"));
            // ...but never to a "/*" inside an earlier string literal, quoted name or line comment: the walk cannot know
            // whether that one is quoted, so it stops at any character that could end such a region.
            assertTrue(SqlParser.tokenize("SELECT '/*' FROM /* c */ #t WHERE id = 1").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT '/*' FROM /* /tmp/* */ #t WHERE id = 1").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT `/*` FROM /* c */ #t WHERE id = 1").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT 1 -- /*\nFROM /* c */ #t WHERE id = 1").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT 1 # /*\nFROM /* c */ #t WHERE id = 1").contains("#t"));
            // A line break alone does not stop the walk: a multi-line comment still starts at its first opener.
            assertTrue(SqlParser.tokenize("SELECT 1 FROM /* wildcards\n/tmp/* */ #t WHERE id = 1").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT 1 FROM /* a\r\nb /* c\n/tmp/* */ #t WHERE id = 1").contains("#t"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT '/*' FROM /* c */ #t; DELETE FROM x"));
        }

        @Test
        void testHashTableAfterFunctionAliasColumnList() {
            for (final String source : List.of("dbo.rows_for(1) r(id)", "[dbo].[rows_for](1) [r](id)", "t, f(1) /* gap */ v(x)")) {
                final String sql = "SELECT * FROM " + source + ", #temp WHERE id = :id";
                assertEquals(sql.indexOf("#temp"), SqlParser.indexOfToken(sql, "#temp"), sql);
                assertEquals(List.of("id"), ParsedSql.parse(sql).namedParameters(), sql);
            }
            // A '#' comment, not a temporary table: kept as written, so the marker on it is ambiguous.
            ParsedSqlTest.assertAmbiguousHashLine("INSERT INTO t(x) VALUES (1), #note :ignored\n (2)");
        }

        @Test
        void testParse_hashTempTableAfterJoinedSourcePreservesTableContext() {
            for (final String source : List.of("JOIN b ON a.id = b.id", "LEFT JOIN [source] AS [b] ON [a].[id] = [b].[id]",
                    "JOIN (SELECT id FROM b) d ON a.id /* lhs */ = -- rhs\n d.id", "JOIN b ON (a.id=b.id AND b.flag=1)", "JOIN b ON a.id=b.id, c")) {
                final String sql = "SELECT * FROM a " + source + ", #stage s WHERE s.id = 1";
                assertEquals(sql.indexOf("#stage"), SqlParser.indexOfToken(sql, "#stage"), sql);
                assertEquals("#stage", SqlParser.nextToken(sql, sql.indexOf("#stage")), sql);
                assertTrue(SqlParser.tokenize(sql).contains("WHERE"), sql);
            }

            for (final String prefix : List.of("SELECT a.id=b.id", "SELECT (a.id=b.id)", "SELECT * FROM a WHERE x=y",
                    "SELECT * FROM a JOIN b ON a.id=b.id ORDER BY b.id", "SELECT * FROM a JOIN b ON a.id=b.id WHERE a.id=b.id",
                    "SELECT * FROM a JOIN b ON a.id=b.id GROUP BY (a.id)", "SELECT t.join b ON a.id=b.id")) {
                final String sql = prefix + ", #note ignored\nnext";
                assertEquals(-1, SqlParser.indexOfToken(sql, "#note"), sql);
                assertEquals("next", SqlParser.nextToken(sql, sql.indexOf("#note")), sql);
            }
        }

        @Test
        void testGlobalHashTempTablesRemainIdentifiersInDmlTargetsAndFromLists() {
            assertTrue(SqlParser.tokenize("INSERT ##target VALUES (1)").contains("##target"));
            assertTrue(SqlParser.tokenize("DELETE ##target WHERE id = 1").contains("##target"));
            assertTrue(SqlParser.tokenize("MERGE TOP (1) ##target USING source ON 1 = 1").contains("##target"));
            assertTrue(SqlParser.tokenize("SELECT * FROM schema.table t, ##global_temp").contains("##global_temp"));
            assertTrue(SqlParser.tokenize("SELECT * INTO ##global_temp FROM source").contains("##global_temp"));
        }

        @Test
        void testHashTablesAfterUnicodeIdentifiers() {
            for (final String source : List.of("cafe\u0301", "dbo.fn\u0301(1, 2) a", "t AS cafe\u0301", "dbo.\uD801\uDC00", "dbo.x\uD801\uDC00 AS a")) {
                final String sql = "SELECT * FROM " + source + ", #temp WHERE id = :id";
                assertTrue(SqlParser.tokenize(sql).contains("#temp"), sql);
                assertEquals(sql.indexOf("#temp"), SqlParser.indexOfToken(sql, "#temp"), sql);
                assertEquals("#temp", SqlParser.nextToken(sql, sql.indexOf("#temp")), sql);
                assertEquals(sql.replace(":id", "?"), ParsedSql.parse(sql).parameterizedSql(), sql);
            }

            for (final String name : List.of("#\uD801\uDC00", "##\uD801\uDC00", "#@temp", "##@temp")) {
                final String sql = "SELECT '?' FROM " + name + " WHERE id = ?";
                // '@' remains a separate operator token even inside a table name.
                final String token = name.contains("@") ? name.substring(0, name.indexOf('@')) : name;
                assertTrue(SqlParser.tokenize(sql).contains(token), sql);
                assertEquals(sql.indexOf(name), SqlParser.indexOfToken(sql, token), sql);
                assertEquals(token, SqlParser.nextToken(sql, sql.indexOf(name)), sql);
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
                assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                if (!name.startsWith("##")) {
                    // A '#' comment there, kept as written, so the marker on it is ambiguous.
                    ParsedSqlTest.assertAmbiguousHashLine("SELECT 1 " + name + " :ignored\nFROM t");
                }
            }
        }

        @Test
        void testHashTablesWithOmittedLeadingQualifiers() {
            for (final String sql : List.of("SELECT * FROM ..#t WHERE id = :id", "SELECT * FROM .dbo.#t WHERE id = :id",
                    "SELECT * FROM src JOIN .#t ON src.id = :id", "SELECT * FROM src, . /* gap */ [dbo].#t WHERE id = :id", "UPDATE TOP (1) ..#t SET k = :id",
                    "UPDATE .#t SET k = :id", "MERGE INTO .#t USING ..#s ON t.id = :id")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
                assertTrue(parsed.parameterizedSql().contains("#t"), sql);
                assertTrue(parsed.parameterizedSql().endsWith("= ?"), sql);
            }
            for (final String sql : List.of("SELECT x, ..#note :ignored\n y FROM t", "SELECT * FROM a JOIN b USING .#note :ignored\n (id)")) {
                assertEquals(-1, SqlParser.indexOfToken(sql, ":ignored"), sql);
                ParsedSqlTest.assertAmbiguousHashLine(sql);
            }
        }

        // ----------------------------------------------------------------------------------------------
        // Block comment whose body starts with '/' (e.g. "/*/x*/") must NOT end one char early: the
        // opening '*' must not be reused as the closing '*'. Regression for all four char scanners.
        // ----------------------------------------------------------------------------------------------

        // Regression: the backward walk from '#' treated a "*/" at the end of a line comment as a block-comment closer and
        // jumped past the FROM keyword, so the temp table (and the rest of its line) was dropped as a MySQL comment.
        @Test
        void testHashTempTableAfterLineCommentContainingCommentCloserIsKept() {
            assertTrue(SqlParser.tokenize("SELECT * FROM -- */\n#t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT * FROM -- end */\n#t WHERE a = 1").contains("WHERE"));
            assertEquals(23, SqlParser.indexOfToken("SELECT * FROM -- */\n#t WHERE a = 1", "WHERE"));

            // A real block comment before the hash is still crossed.
            assertTrue(SqlParser.tokenize("SELECT * FROM /* c */\n#t").contains("#t"));
        }

        @Test
        void testParse_hashTempTableAfterBlockCommentFollowingKeyword() {
            // The keyword may be separated from the #temp identifier by a block comment.
            assertTrue(SqlParser.tokenize("SELECT * FROM /* c */ #tmp").contains("#tmp"));
        }

        @Test
        void testParse_hashTempTableAfterForUpdateIsKept() {
            // Pre-existing behavior pinned: UPDATE is a general context keyword, so a '#' right after
            // a locking "FOR UPDATE" clause is classified as an identifier, not a MySQL comment.
            assertTrue(SqlParser.tokenize("SELECT * FROM t WHERE id = 1 FOR UPDATE #lock").contains("#lock"));
        }

        @Test
        void testParse_hashTempTableAfterLineCommentFollowingKeyword() {
            // ...or by a line comment ending in a newline.
            assertTrue(SqlParser.tokenize("SELECT * FROM -- pick one\n#tmp").contains("#tmp"));
        }

        @Test
        void testParse_hashTempTableListElementsWithAliasesAreKept() {
            // The list element before the comma may carry an alias ("#t1 a1" / "#t1 AS a1"), and the
            // first element may be a plain (non-'#') table name.
            assertTrue(SqlParser.tokenize("SELECT * FROM #t1 a1, #t2 WHERE id = 1").contains("#t2"));
            assertTrue(SqlParser.tokenize("SELECT * FROM #t1 AS a1, #t2 WHERE id = 1").contains("#t2"));
            assertTrue(SqlParser.tokenize("SELECT * FROM t1, #t2 WHERE id = 1").contains("#t2"));
        }

        @Test
        void testParse_jsonOperatorBeforeHashTempTableKeepsTempTable() {
            assertTrue(SqlParser.tokenize("SELECT a #> b FROM #tmp").contains("#tmp"));
        }

        @Test
        void testParse_manyHashTempTablesOnOneLineCompletesQuickly() {
            // Perf regression guard (2026-07-10): each '#' on a single long line pays a backward scan;
            // pre-fix the scan ran twice per '#' plus a redundant re-scan (~0.36s/parse for this 25KB
            // statement; ~0.1s after). The generous bound only guards against gross (worse-than-
            // quadratic) regressions without being flaky on slow machines.
            final StringBuilder sb = new StringBuilder("SELECT * FROM #t0");

            for (int i = 1; i <= 800; i++) {
                sb.append(" JOIN #t").append(i).append(" ON t").append(i - 1).append(".id = t").append(i).append(".id");
            }

            final String sql = sb.toString();

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (int i = 0; i < 3; i++) {
                    assertTrue(SqlParser.tokenize(sql).contains("#t800"));
                }
            });
        }

        // ----------------------------------------------------------------------------------------------
        // A non-comment '#' earlier on the line (MyBatis #{...}, a #>/#>> operator, or an earlier
        // #temp identifier) must NOT cause a later hash-prefixed temp table to be dropped as a comment.
        // ----------------------------------------------------------------------------------------------

        @Test
        void testParse_myBatisMarkerBeforeHashTempTableKeepsTempTable() {
            assertTrue(SqlParser.tokenize("SELECT #{x} FROM #tmp").contains("#tmp"));
        }

        @Test
        void testTempTableAfterDerivedTableWithAliasColumnList() {
            for (final String alias : List.of("AS [v]", "AS /* quoted */ \"v\"", "[v]]2]", "v", "AS v")) {
                final String sql = "SELECT * FROM (VALUES (1)) " + alias + " /* names */ (id), #temp WHERE x = :x";
                assertTrue(SqlParser.tokenize(sql).contains("#temp"), sql);
                assertEquals(sql.indexOf("#temp"), SqlParser.indexOfToken(sql, "#temp"), sql);
                assertEquals("#temp", SqlParser.nextToken(sql, sql.indexOf("#temp")), sql);
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertTrue(parsed.parameterizedSql().endsWith(", #temp WHERE x = ?"), sql);
                assertEquals(List.of("x"), parsed.namedParameters(), sql);
            }

            assertFalse(SqlParser.tokenize("SELECT f(x) AS [v], #note\n :id").contains("#note"));
            assertFalse(SqlParser.tokenize("SELECT * FROM t WHERE x IN (1), #note\n :id").contains("#note"));
        }

        @Test
        void testPartitionAndJoinOperandsBeforeHashTableName() {
            final String partition = "SELECT * FROM t PARTITION (p1) /* partition */ , # comment\n p2";
            assertEquals("SELECT * FROM t PARTITION (p1) , p2", String.join("", SqlParser.tokenizeForRebuild(partition)));
            for (final String operand : List.of("#{value}", "#{map['id'],jdbcType=INTEGER}", "?", ":value")) {
                final String sql = "SELECT * FROM t JOIN u ON t.id = " + operand + ", #stage";
                assertTrue(SqlParser.tokenize(sql).contains("#stage"), sql);
            }
            for (final String operand : List.of("}", "x}", "x}y}", "{x}", "#{}", "*/}", "#{x}}")) {
                final String sql = "SELECT * FROM t JOIN u ON t.id = " + operand + ", #stage";
                assertFalse(SqlParser.tokenize(sql).contains("#stage"), sql);
            }
            for (final String fragment : List.of("a = x", "a AS b(c)", "a b(c)")) {
                assertFalse(SqlParser.tokenize(fragment + ", #stage").contains("#stage"), fragment);
            }
        }

        @Test
        void testHashIdentifierBackwardContextJoinBindingAndTrailerBranches() {
            // joinBindingStart + findOpeningQuoteBackward: odd backslashes, even backslashes, doubled quotes, unmatched quote, stray */.
            assertTrue(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = #{map['a\\'b''c']}, #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = #{map[a\\\\'k']}, #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = #{map[\"k\"]}, #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = #{map[`k`]}, #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = #{a\r b}, #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = #{a/b}, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = #{map[$$a'$$]}, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = #{a */ b}, #t").contains("#t"));

            // afterPartitionSelectionComma edge shapes.
            assertFalse(SqlParser.tokenize(", #c").contains("#c"));
            assertFalse(SqlParser.tokenize("), #c").contains("#c"));
            assertFalse(SqlParser.tokenize("PARTITION (p0), #c").contains("#c"));
            assertFalse(SqlParser.tokenize("SELECT * FROM t (a)), #c").contains("#c"));
            assertFalse(SqlParser.tokenize("SELECT * FROM t PARTITION /* c */ (p0) /* c */, /* c */ #c").contains("#c"));

            // Hash-identifier context boundary, join equality, introducer, DML target, MERGE USING, and list trailers.
            assertFalse(SqlParser.tokenize("#t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT a. #c1\n #c2\n FROM t").contains("#c2"));
            assertFalse(SqlParser.tokenize("SELECT 1. #c").contains("#c"));
            assertTrue(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = (1), #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM a ON a.id = b.id, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM a x.JOIN b ON a.id = b.id, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = x}, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id ?, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("?, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("EXISTS #t").contains("#t"));
            assertFalse(SqlParser.tokenize("IF EXISTS #t").contains("#t"));
            assertFalse(SqlParser.tokenize("x.TABLE IF EXISTS #t").contains("#t"));
            assertFalse(SqlParser.tokenize("APPLY #t").contains("#t"));
            assertFalse(SqlParser.tokenize("TOP 10 #t").contains("#t"));
            assertFalse(SqlParser.tokenize("x.INSERT TOP 10 #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT TOP 10 #t").contains("#t"));
            assertFalse(SqlParser.tokenize("USING #t").contains("#t"));
            assertFalse(SqlParser.tokenize("MERGE t WITH (NOLOCK) WITH (HOLDLOCK) USING #t").contains("#t"));
            assertFalse(SqlParser.tokenize("(NOLOCK) USING #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM a.b.c.d.#t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM #a.#t").contains("#t"));
            assertFalse(SqlParser.tokenize("##a.#t").contains("#t"));
            assertFalse(SqlParser.tokenize("..#t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT 1.FROM #t").contains("#t"));
            assertFalse(SqlParser.tokenize("t1, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM t1 a WITH (NOLOCK) WITH (HOLDLOCK), #t").contains("#t"));
            assertFalse(SqlParser.tokenize("(SELECT 1), #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT * FROM AS.b, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("#a, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("WITH (NOLOCK), #t").contains("#t"));
            assertFalse(SqlParser.tokenize("REPEATABLE (5), #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM t1 TABLESAMPLE (10) REPEATABLE (5) REPEATABLE (6), #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM ) a (c1), #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT * FROM 1(x) a (c1), #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT * FROM t1 TABLESAMPLE BERNOULLI (10), #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT * FROM t1 CROSS APPLY (SELECT 1) a (c1), #t").contains("#t"));

            // Memoized backward comment-skipping restarts across multiple long line comments.
            final String multiLineGap = "SELECT * FROM t1, -- " + "x".repeat(40) + "\n-- " + "y".repeat(40) + "\n-- " + "z".repeat(40) + "\n#t";
            assertTrue(SqlParser.tokenize(multiLineGap).contains("#t"));

            // Wave 2: top-level quote inside #{...}, single-# at index 0, global ##a list element, non-SYSTEM/BERNOULLI TABLESAMPLE, join edge shapes.
            assertTrue(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = #{'k'}, #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT * FROM ##a, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("#a.#t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM t1 TABLESAMPLE OTHER (10), #t").contains("#t"));
            assertFalse(SqlParser.tokenize("ON a.id = b.id, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("(b) ON a.id = b.id, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = }, #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT * FROM a JOIN b ON ?, #t").contains("#t"));
        }
    }

    @Nested
    class HashCommentBoundaries {
        @Test
        void testHashCommentAfterClosingParenthesis_memoizedTokensMatchUnmemoizedResult() {
            // The token streams below were recorded from the pre-memoization tokenizer (small row counts
            // it could still finish): the memo must be a pure optimization.
            assertEquals(Arrays.asList("INSERT", " ", "INTO", " ", "t", " ", "(", "a", ")", " ", "VALUES", " ", "(", "1", ")", " ", ",", " ", "(", "2", ")",
                    " ", ",", " ", "(", "3", ")", " ", ",", " ", "(", "4", ")", " "), SqlParser.tokenize(multiRowInsertWithHashCommentPerRow(4)));
            assertEquals(Arrays.asList("INSERT", " ", "INTO", " ", "t", " ", "(", "a", ")", " ", "VALUES", " ", "(", "1", ")", ",", " ", "(", "2", ")", ",",
                    " ", "(", "3", ")", ",", " ", "(", "4", ")"), SqlParser.tokenize("INSERT INTO t (a) VALUES (1), #row1\n(2), #row2\n(3), #row3\n(4)"));
            // Identifier contexts are still recognized after a parenthesized list element.
            assertEquals(Arrays.asList("FROM", " ", "(", "SELECT", " ", "1", ")", " ", "d", ",", " ", "#t"), SqlParser.tokenize("FROM (SELECT 1) d, #t"));
            assertEquals(Arrays.asList("FROM", " ", "t1", ",", " ", "(", "SELECT", " ", "1", " ", ")", " ", "d", ",", " ", "#t2"),
                    SqlParser.tokenize("FROM t1, (SELECT 1 #c\n) d, #t2"));
            assertEquals(Arrays.asList("DELETE", " ", "TOP", " ", "(", "1", ")", " ", "#t"), SqlParser.tokenize("DELETE TOP (1) #t"));
            assertEquals(Arrays.asList("x", " ", "IN", " ", "(", "1", ",", "2", ")", " "), SqlParser.tokenize("x IN (1,2) #c"));
        }

        @Test
        void testParse_hashAfterCommaInSelectListStaysComment() {
            // SELECT is not a hash-identifier context keyword, so "SELECT a, #..." remains a MySQL
            // hash comment even though a comma precedes the '#'.
            final List<String> tokens = SqlParser.tokenize("SELECT a, #comment\nFROM t");

            assertFalse(tokens.contains("#comment"), tokens.toString());
            assertTrue(tokens.contains("FROM"), tokens.toString());
        }

        @Test
        void testParse_hashCommentAfterCommaSeparatedTempTablesIsStripped() {
            // The backward line-comment scan must classify "#t2" in "FROM #t1, #t2" as an identifier
            // (same comma-list walk as the forward scan), so the genuine trailing hash comment is
            // still recognized and stripped instead of being kept as tokens.
            final List<String> tokens = SqlParser.tokenize("SELECT * FROM #t1, #t2 WHERE x = (SELECT 1) #note rest");

            assertTrue(tokens.contains("#t1"), tokens.toString());
            assertTrue(tokens.contains("#t2"), tokens.toString());
            assertTrue(tokens.contains("WHERE"), tokens.toString());
            assertTrue(tokens.stream().noneMatch(w -> w.contains("note")), tokens.toString());
            assertTrue(tokens.stream().noneMatch(w -> w.contains("rest")), tokens.toString());
        }

        @Test
        void testParse_hashCommentAfterCommaWithoutIdentifierContextStillStripped() {
            // Regression guard: a comma whose backward walk anchors at a non-context keyword (SELECT)
            // still yields the comment classification.
            final List<String> tokens = SqlParser.tokenize("SELECT a, #comment\nFROM t");

            assertTrue(tokens.contains("FROM"), tokens.toString());
            assertTrue(tokens.stream().noneMatch(w -> w.contains("comment")), tokens.toString());
        }

        @Test
        void testParse_hashCommentAfterHashLikeTokenIsStripped() {
            List<String> afterMyBatisWords = SqlParser.tokenize("SELECT * FROM #{table} #comment\nWHERE id = 1");
            List<String> afterTempTableWords = SqlParser.tokenize("SELECT * FROM #tmp\n#comment\nWHERE id = 1");

            assertFalse(afterMyBatisWords.contains("#comment"));
            assertTrue(afterMyBatisWords.contains("WHERE"));
            assertFalse(afterTempTableWords.contains("#comment"));
            assertTrue(afterTempTableWords.contains("WHERE"));
        }

        @Test
        void testParse_hashCommentAfterUpdateSetClauseRemainsComment() {
            // Only the target position directly after UPDATE [TOP (n)] is identifier context; a '#'
            // later in the statement is still a MySQL hash comment.
            final List<String> tokens = SqlParser.tokenize("UPDATE stage SET x = 1 #comment\nWHERE id = 1");

            assertFalse(tokens.contains("#comment"), tokens.toString());
            assertTrue(tokens.contains("WHERE"), tokens.toString());
        }

        @Test
        void testParse_hashCommentDirectlyAfterCommaSeparatedTempTablesEndsAtNewline() {
            // Same asymmetry, comment directly after the temp-table list: "#note" is a comment ending
            // at the newline, and the next line's WHERE clause must survive.
            final List<String> tokens = SqlParser.tokenize("SELECT * FROM #t1, #t2 #note\nWHERE x = 1");

            assertTrue(tokens.contains("#t1"), tokens.toString());
            assertTrue(tokens.contains("#t2"), tokens.toString());
            assertTrue(tokens.contains("WHERE"), tokens.toString());
            assertTrue(tokens.stream().noneMatch(w -> w.contains("note")), tokens.toString());
        }

        @Test
        void testParse_hashCommentsOutsideDmlTargetPositionRemainComments() {
            final List<String> insertWords = SqlParser.tokenize("INSERT INTO stage (id) #comment\nVALUES (1)");
            final List<String> deleteWords = SqlParser.tokenize("DELETE FROM stage #comment\nWHERE id = 1");
            final List<String> mergeWords = SqlParser.tokenize("MERGE stage #comment\nUSING source ON stage.id = source.id");
            final List<String> selectWords = SqlParser.tokenize("SELECT INSERT, #comment\nFROM source");

            assertFalse(insertWords.contains("#comment"), insertWords.toString());
            assertTrue(insertWords.contains("VALUES"), insertWords.toString());
            assertFalse(deleteWords.contains("#comment"), deleteWords.toString());
            assertTrue(deleteWords.contains("WHERE"), deleteWords.toString());
            assertFalse(mergeWords.contains("#comment"), mergeWords.toString());
            assertTrue(mergeWords.contains("USING"), mergeWords.toString());
            assertFalse(selectWords.contains("#comment"), selectWords.toString());
            assertTrue(selectWords.contains("FROM"), selectWords.toString());
        }

        @Test
        void testParse_InlineBlockCommentAfterToken() {
            String sql = "SELECT col/* hidden */FROM users";

            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("col"));
            assertTrue(tokens.contains("FROM"));
            assertEquals("SELECT col FROM users", String.join("", tokens));
            assertFalse(tokens.stream().anyMatch(e -> e.contains("hidden")));
        }

        // Exercise uncovered parser branches around inline comments, quoted tokens, and backtracking.
        @Test
        void testParse_InlineDashCommentAfterToken() {
            String sql = "SELECT col-- hidden\nFROM users";

            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("col"));
            assertTrue(tokens.contains("FROM"));
            assertFalse(tokens.stream().anyMatch(e -> e.contains("hidden")));
        }

        @Test
        void testParse_realHashCommentStillStripped() {
            // A genuine MySQL '#' comment must still be stripped (the fix must not over-correct).
            final List<String> tokens = SqlParser.tokenize("SELECT 1 # trailing comment\nFROM t");

            assertTrue(tokens.contains("FROM"));
            assertTrue(tokens.stream().noneMatch(w -> w.contains("trailing")));
        }

        @Test
        void testParseHashCommentAtLineStartWithoutSpace() {
            String sql = "#ignore :fake ?\nSELECT * FROM users WHERE id = :userId";
            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains(":userId"));
            assertFalse(tokens.stream().anyMatch(w -> w.contains("fake")));
            assertFalse(tokens.contains("?"));
        }

        @Test
        void testParseHashComments() {
            String sql = "SELECT * FROM users WHERE id = :userId # ignore :fake ?\nAND status = :status";
            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains("AND"));
            assertFalse(tokens.stream().anyMatch(w -> w.contains("fake")));
            assertFalse(tokens.contains("?"));
        }

        @Test
        void testParseHashCommentsWithoutSpace() {
            String sql = "SELECT * FROM users WHERE id = :userId#ignore :fake ?\nAND status = :status";
            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("SELECT"));
            assertTrue(tokens.contains("AND"));
            assertFalse(tokens.stream().anyMatch(w -> w.contains("fake")));
            assertFalse(tokens.contains("?"));
        }

        @Test
        void testPlaceholderGluedToHashCommentIsADocumentedAmbiguity() {
            // Unlike "--" and "/*", '#' is a legal character in a PostgreSQL operator name, so "?#" is that
            // dialect's intersection operator while MySQL reads a comment. The tokenizer keeps the operator
            // reading; this pins it so a future change is deliberate.
            final List<String> tokens = SqlParser.tokenize("SELECT * FROM t WHERE id = ?# the id\nAND name = ?");

            assertTrue(tokens.contains("?#"), tokens.toString());
            assertEquals(2, java.util.Collections.frequency(tokens, "?") + java.util.Collections.frequency(tokens, "?#"), tokens.toString());

            // a spaced '#' is an ordinary MySQL comment
            assertFalse(SqlParser.tokenize("SELECT 1 # c\nFROM t").contains("c"));
        }

        @Test
        void testDotOutsideTableContextDoesNotExposeHashComments() {
            for (final String prefix : List.of("SELECT x.", "SELECT x, db . ", "SELECT * FROM t WHERE t.", "SELECT [x] . /* gap */ ",
                    "SELECT * FROM t JOIN u USING db.", "UPDATE t SET a = dbo.")) {
                final String sql = prefix + "#note :ignored\nid = :id";
                assertEquals(-1, SqlParser.indexOfToken(sql, ":ignored"), sql);
                assertEquals("id", SqlParser.nextToken(sql, sql.indexOf("#note")), sql);
                // The '#' line is kept as written (PostgreSQL reads '#' as XOR), so its marker is ambiguous.
                ParsedSqlTest.assertAmbiguousHashLine(sql);
                final ParsedSql parsed = ParsedSql.parse(prefix + "#note ignored\nid = :id");
                assertTrue(parsed.parameterizedSql().contains("#note ignored\n"), sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
            }
        }

        @Test
        void testConsecutiveHashCommentLinesAreRebuiltInLinearTime() {
            // Each kept '#' line asked whether it follows a PARTITION list by walking back over all lines above it.
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                for (final String unit : List.of("# c\n", "  # c\n", "#  AND old_col = 1\n", "/*! x */ # c\n")) {
                    for (final String prefix : List.of("SELECT 1\n", "SELECT * FROM t PARTITION (p0),\n")) {
                        SqlParser.tokenizeForRebuild(prefix + unit.repeat(60_000) + " p1");
                    }
                }
            });
            final String dropped = String.join("", SqlParser.tokenizeForRebuild("SELECT * FROM t PARTITION (p1), # c\n # c\n p2"));
            assertEquals("SELECT * FROM t PARTITION (p1), p2", dropped);
            final String kept = String.join("", SqlParser.tokenizeForRebuild("SELECT f(1), # c\n # d\n p2, # e\n x PARTITION (p1), # f\n p3"));
            assertTrue(kept.contains("# c\n") && kept.contains("# d\n") && kept.contains("# e\n") && !kept.contains("# f"), kept);
        }

        // Regression: USING was a hash-identifier position for every statement, so an identifier-shaped MySQL comment after a
        // join's USING (or MySQL's multi-table DELETE ... USING) was kept as a temp table and its line break normalized away,
        // letting the comment swallow the column list and the WHERE clause on MySQL. Only a MERGE source is a table position.
        @Test
        void testHashCommentAfterNonMergeUsingIsStillAComment() {
            // ParsedSql keeps a '#' line after SQL as written, so its line break survives and MySQL still reads a comment.
            assertEquals("SELECT * FROM a JOIN b USING #comment\n(id) WHERE x = ?",
                    ParsedSql.parse("SELECT * FROM a JOIN b USING #comment\n(id) WHERE x = ?").parameterizedSql());
            assertFalse(SqlParser.tokenize("SELECT * FROM a JOIN b USING #comment\n(id) WHERE x = ?").contains("#comment"));
            assertEquals("DELETE FROM t1 USING #note\n t1 JOIN t2 ON t1.id = t2.id WHERE t2.x = ?",
                    ParsedSql.parse("DELETE FROM t1 USING #note\n t1 JOIN t2 ON t1.id = t2.id WHERE t2.x = ?").parameterizedSql());
            assertFalse(SqlParser.tokenize("DELETE FROM t1 USING #note\n t1 JOIN t2 ON t1.id = t2.id WHERE t2.x = ?").contains("#note"));

            // A join's USING inside a MERGE source subquery is a join's USING as well.
            assertEquals("MERGE INTO t USING (SELECT * FROM a JOIN b USING #c\n(id)) s ON t.id = s.id WHEN MATCHED THEN DELETE",
                    ParsedSql.parse("MERGE INTO t USING (SELECT * FROM a JOIN b USING #c\n(id)) s ON t.id = s.id WHEN MATCHED THEN DELETE").parameterizedSql());
        }

        @Test
        void testParse_hashAfterCommaOutsideListContextsStaysComment() {
            // A comma inside SET assignments, IN (...) value lists or GROUP BY lists does not make a
            // following '#' an identifier: the walk stops at '=', '(' or the non-context keyword.
            assertFalse(SqlParser.tokenize("UPDATE t SET a = 1, #note\nb = 2").contains("#note"));
            assertFalse(SqlParser.tokenize("SELECT * FROM t WHERE x IN (1, #c\n)").contains("#c"));
            assertFalse(SqlParser.tokenize("GROUP BY a, b, #c\nHAVING x = 1").contains("#c"));
        }

        @Test
        void testParse_hashTempTableAfterBlockCommentContainingHashBeforeKeyword() {
            // A block comment containing '#' (or '--') BEFORE the FROM/JOIN keyword on the same line
            // must not derail the hash-prefixed-identifier heuristic: the '#' inside the block comment
            // is not a line-comment start, so the following '#tmp' temp-table identifier is kept.
            assertTrue(SqlParser.tokenize("/* # */ FROM #tmp WHERE id = 1").contains("#tmp"));
            assertTrue(SqlParser.tokenize("SELECT /* # */ FROM #tmp WHERE id = 1").contains("#tmp"));
            assertTrue(SqlParser.tokenize("/* -- */ FROM #tmp WHERE id = 1").contains("#tmp"));
            assertTrue(SqlParser.tokenize("FROM x /* # */ JOIN #tmp WHERE id = 1").contains("#tmp"));
            // The trailing WHERE clause (same line, after #tmp) must survive too.
            assertTrue(SqlParser.tokenize("/* # */ FROM #tmp WHERE id = 1").contains("WHERE"));
        }

        @Test
        void testParse_lineCommentTextNeverAnchorsHashListContext() {
            // The comma-list walk landed inside the line comment, whose "FROM" made the '#' a temp-table name.
            assertFalse(SqlParser.tokenize("SELECT -- FROM\n a, #t y\nFROM u").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT # FROM\n a, #t y\nFROM u").contains("#t"));

            // The walk now steps over a line comment between list elements, so the real anchor decides, whatever the
            // comment says: the FROM list keeps its temp table (it used to be dropped as a comment after "-- main").
            for (final String comment : new String[] { "-- JOIN", "-- main", "-- SELECT", "-- */", "# note", "-- a\n -- b" }) {
                final String sql = "SELECT * FROM t0, " + comment + "\n t1, #t2 x\nWHERE a = ?";
                assertTrue(SqlParser.tokenize(sql).contains("#t2"), sql);
                // ParsedSql keeps a '#' line after SQL as written (PostgreSQL reads '#' as XOR).
                assertEquals(comment.startsWith("#") ? "SELECT * FROM t0, # note\n t1, #t2 x WHERE a = ?" : "SELECT * FROM t0, t1, #t2 x WHERE a = ?",
                        ParsedSql.parse(sql).parameterizedSql(), sql);
            }

            assertTrue(SqlParser.tokenize("SELECT * FROM t0, -- c\n t1, -- d\n t2, #t3 x").contains("#t3"));
            assertFalse(SqlParser.tokenize("SELECT a, -- FROM t\n b, #c d\nFROM u").contains("#c"));

            // A real list context, also with a line comment before the '#' itself, is unchanged.
            assertTrue(SqlParser.tokenize("SELECT * FROM t1, -- c\n #t2").contains("#t2"));
            assertTrue(SqlParser.tokenize("SELECT * FROM t0, t1, #t2 x").contains("#t2"));
            assertTrue(SqlParser.tokenize("SELECT * FROM /* c */ t0, #t2 x").contains("#t2"));
        }
    }

    @Nested
    class QualifiedHashTableSources {
        // Regression: a MERGE source ("USING #s") was not a hash-identifier position, so "#s ..." was dropped as a MySQL
        // comment and ParsedSql emitted the truncated "MERGE INTO t USING" without the statement's parameter.
        @Test
        void testMergeUsingHashTempTableSourceIsIdentifier() {
            for (final String target : List.of("t@x", "dbo.t@x", "t AS a@x", "dbo.t@x WITH (HOLDLOCK) AS a@x", "@table")) {
                final String merge = "MERGE INTO " + target + " USING #s AS s ON 1 = 1 WHEN MATCHED THEN UPDATE SET a = ?";
                assertEquals(merge.indexOf("#s"), SqlParser.indexOfToken(merge, "#s"), merge);
                assertEquals(merge, ParsedSql.parse(merge).parameterizedSql(), merge);
                assertEquals(1, ParsedSql.parse(merge).parameterCount(), merge);
            }
            assertTrue(SqlParser.tokenize("SELECT * FROM dbo.t@x AS a@x, #tmp").contains("#tmp"));
            assertFalse(SqlParser.tokenize("SELECT @from #comment\nFROM t").contains("#comment"));

            final String sql = "MERGE INTO t USING #s AS s ON t.id = s.id WHEN MATCHED THEN UPDATE SET a = ?";
            assertTrue(SqlParser.tokenize(sql).contains("#s"), SqlParser.tokenize(sql).toString());
            assertEquals(sql.indexOf("#s"), SqlParser.indexOfToken(sql, "#s"));
            assertEquals(sql, ParsedSql.parse(sql).parameterizedSql());
            assertEquals(1, ParsedSql.parse(sql).parameterCount());
            assertTrue(SqlParser.tokenize("MERGE t USING ##s s ON 1 = 1").contains("##s"));

            // The other shapes of a MERGE target: TOP, INTO, a schema-qualified or bracketed name, an alias and table hints.
            for (final String merge : List.of("MERGE TOP (10) INTO dbo.t AS tgt USING #s AS src ON tgt.id = src.id WHEN MATCHED THEN UPDATE SET a = ?",
                    "MERGE TOP (10) PERCENT [dbo].[t] tgt USING #s src ON tgt.id = src.id WHEN MATCHED THEN UPDATE SET a = ?",
                    "MERGE INTO t WITH (HOLDLOCK) AS tgt USING #s AS src ON tgt.id = src.id WHEN MATCHED THEN UPDATE SET a = ?",
                    "MERGE INTO t WITH (HOLDLOCK) USING #s AS src ON t.id = src.id WHEN MATCHED THEN UPDATE SET a = ?",
                    "MERGE INTO \"t\" /* target */ USING\n#s src ON 1 = 1 WHEN MATCHED THEN UPDATE SET a = ?")) {
                final String parameterized = ParsedSql.parse(merge).parameterizedSql();
                assertTrue(parameterized.contains("USING #s") && parameterized.endsWith("SET a = ?"), parameterized);
                assertTrue(SqlParser.tokenize(merge).contains("#s"), merge);
                assertEquals(1, ParsedSql.parse(merge).parameterCount(), merge);
            }

            // MySQL JOIN ... USING (cols) is unaffected, and a hash comment that is not identifier-shaped still ends the line
            // (ParsedSql keeps a '#' line after SQL as written, line break included, since PostgreSQL reads '#' as XOR).
            assertEquals("SELECT * FROM a JOIN b USING (id) WHERE x = ? # c",
                    ParsedSql.parse("SELECT * FROM a JOIN b USING (id) WHERE x = ? # c").parameterizedSql());
            assertEquals("SELECT * FROM a JOIN b USING # c\n(id)", ParsedSql.parse("SELECT * FROM a JOIN b USING # c\n(id)").parameterizedSql());
            assertFalse(SqlParser.tokenize("SELECT * FROM a JOIN b USING # c\n(id)").contains("# c"));
        }

        @Test
        void testParse_hashTempTableAfterApplyIsKept() {
            for (final String source : List.of("CROSS APPLY #t", "Outer /* gap */ apply tempdb..#t", "CROSS -- gap\n APPLY .dbo.#t",
                    "OUTER APPLY dbo.fn(a.id) AS v, #t", "CROSS APPLY x, #t")) {
                final String sql = "SELECT * FROM a " + source + " WHERE id = 1";
                assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE"), sql);
                assertTrue(SqlParser.tokenize(sql).contains("WHERE"), sql);
            }

            for (final String prefix : List.of("SELECT apply", "SELECT a.cross apply", "SELECT :outer apply", "SELECT a AS apply")) {
                assertEquals("FROM", SqlParser.nextToken(prefix + " #note ignored\nFROM t", prefix.length()), prefix);
            }
        }

        @Test
        void testQualifiedHashIdentifiersKeepTableContextAcrossTriviaAndLists() {
            final String table = "[tempdb] /* db */ . -- no schema\n . /* gap */ #items";
            for (final String sql : List.of("SELECT * FROM t, " + table + " WHERE id = :id",
                    "SELECT * FROM dbo.#first a JOIN " + table + " b ON a.id = b.id WHERE b.id = :id",
                    "UPDATE TOP (2) " + table + " SET active = 1 WHERE id = :id",
                    "MERGE INTO dbo.#target AS a USING " + table + " AS b ON a.id = b.id WHEN MATCHED THEN UPDATE SET id = :id")) {
                assertEquals("#items", SqlParser.nextToken(sql, sql.indexOf("#items")), sql);
                assertEquals(sql.indexOf("#items"), SqlParser.indexOfToken(sql, "#items"), sql);
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertTrue(parsed.parameterizedSql().endsWith(sql.substring(sql.indexOf("#items")).replace(":id", "?")), sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
            }

            final String sql = "SELECT * FROM tempdb..#first, dbo.#second AS s, #third WHERE x = ?";
            assertTrue(SqlParser.tokenize(sql).containsAll(List.of("tempdb..#first", "dbo.#second", "#third")), sql);
            assertEquals(sql, ParsedSql.parse(sql).parameterizedSql());
        }

        // Regression: whitespace around qualification dots or an omitted schema hid the MERGE target from the backward
        // scan, so the source and every following parameter were discarded as a hash comment.
        @ParameterizedTest
        @ValueSource(strings = { "dbo . t", "dbo. t", "dbo .t", "db..t", "db . . t", "db . dbo . t", "[dbo] . [t]", "[db] . . [t]", "\"dbo\" . \"t\"",
                "`dbo` . `t`", "server...t", "server . . . t" })
        void testMergeUsingHashTempTableAfterQualifiedTarget(final String target) {
            for (final String source : List.of("#s", "##s")) {
                for (final String marker : List.of("?", ":value", "#{value}")) {
                    final String prefix = "MERGE INTO " + target + " USING " + source + " AS s ON t.id = s.id WHEN MATCHED THEN UPDATE SET a = ";
                    final String sql = prefix + marker;
                    assertTrue(SqlParser.tokenize(sql).contains(source), sql);
                    assertEquals(sql.indexOf(source), SqlParser.indexOfToken(sql, source), sql);
                    assertEquals(source, SqlParser.nextToken(sql, sql.indexOf(source)), sql);

                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(prefix + "?", parsed.parameterizedSql(), sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                    assertEquals("?".equals(marker) ? List.of() : List.of("value"), parsed.namedParameters(), sql);
                }
            }
        }

        @Test
        void testMergeUsingHashTempTableAfterQualifiedTargetWithComments() {
            // Trivia may surround either dot, including a dot representing an omitted schema. Keep the alias, hints and
            // TOP handling intact while crossing that trivia; comments must not become part of a qualifier.
            for (final String[] target : new String[][] { { "dbo /* left */ . /* right */ t", "dbo . t" }, { "dbo -- left\n. -- right\nt", "dbo . t" },
                    { "db /* left */ . /* schema */ . /* right */ t", "db . . t" }, { "[db] -- left\n. -- schema\n. [t]", "[db] . . [t]" } }) {
                final String suffix = " WITH (HOLDLOCK) AS tgt USING #s AS src ON tgt.id = src.id WHEN MATCHED THEN UPDATE SET a = :value";
                final String sql = "MERGE TOP (10) INTO " + target[0] + suffix;
                assertTrue(SqlParser.tokenize(sql).contains("#s"), sql);
                assertEquals(sql.indexOf("#s"), SqlParser.indexOfToken(sql, "#s"), sql);

                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals("MERGE TOP (10) INTO " + target[1] + suffix.replace(":value", "?"), parsed.parameterizedSql(), sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertEquals(List.of("value"), parsed.namedParameters(), sql);
            }
        }

        // A qualified #target must survive the scan so MERGE can also recognize its USING #source.
        @ParameterizedTest
        @CsvSource({ "dbo.#t, #s, ?", "tempdb..#t, #s, :value", "tempdb.dbo.#t, #s, #{value}", "dbo . #t, #s, :value", "[tempdb] . . #t, ##s, #{value}" })
        void testMergeWithQualifiedHashTarget(final String target, final String source, final String marker) {
            assertMergePreservesQualifiedHashTarget(target, source, marker);
        }

        @ParameterizedTest
        @CsvSource({ "dbo.##t, ?", "tempdb..##t, :value", "tempdb.dbo.##t, #{value}" })
        void testQualifiedGlobalTempTablesKeepStatementsAndBindings(final String table, final String marker) {
            assertMergePreservesQualifiedHashTarget(table, "##s", marker);
            assertSelectPreservesQualifiedHashTable(table);
        }

        @Test
        void testQualifiedHashScanReusesTheSameCommentContext() {
            final String sql = "SELECT \"" + "x".repeat(20_000) + "\"." + "#comment ignored\n".repeat(8_000) + "id FROM t WHERE id = :id";
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertEquals(List.of("id"), ParsedSql.parse(sql).namedParameters()));
        }

        @ParameterizedTest
        @ValueSource(strings = { "dbo.#t", "tempdb..#t", "tempdb.dbo.#t", "server.tempdb.dbo.#t", "[tempdb].[dbo].#t", "\"tempdb\"..#t" })
        void testSelectFromQualifiedHashTable(final String table) {
            assertSelectPreservesQualifiedHashTable(table);
        }
    }

    @Nested
    class QuotedTokensAndSubscripts {
        @Test
        void testBackslashOperandOfEscapeIsAWholeLiteral() {
            // The operand of ESCAPE is one character, so its backslash cannot escape the closing quote in any dialect.
            assertEquals(List.of("a", " ", "LIKE", " ", "?", " ", "ESCAPE", " ", "'\\'", " ", "AND", " ", "b", " ", "=", " ", "'x'"),
                    SqlParser.tokenize("a LIKE ? ESCAPE '\\' AND b = 'x'"));
            for (final String escape : List.of("ESCAPE '\\'", "escape\n'\\'", "ESCAPE'\\'", "ESCAPE N'\\'", "{escape '\\'}", "ESCAPE /* gap */ '\\'",
                    "ESCAPE -- comment\n N'\\'", "ESCAPE /* one */ /* two */ '\\'")) {
                final String sql = "SELECT * FROM t WHERE a LIKE 'x' " + escape + " ORDER BY id";
                assertEquals(sql.indexOf("ORDER BY"), SqlParser.indexOfToken(sql, "ORDER BY"), sql);
                final List<String> tokens = new ArrayList<>();
                final SqlParser.TokenCursor cursor = SqlParser.cursor(sql);
                while (cursor.next()) {
                    tokens.add(cursor.token());
                }
                final List<String> expected = new ArrayList<>(SqlParser.tokenize(sql));
                expected.removeIf(" "::equals);
                assertEquals(expected, tokens, sql);
            }
            // An ESCAPE operand inside a subscript or a TOP expression must not hide the closing delimiter either.
            assertEquals("#t", SqlParser.tokenize("DELETE TOP ((SELECT 1 WHERE a LIKE 'x' ESCAPE '\\')) #t").getLast());

            // Elsewhere the backslash still escapes, and MySQL's two-character spelling and the doubled quote are unchanged.
            assertEquals(List.of("UESCAPE", " ", "'\\' x'"), SqlParser.tokenize("UESCAPE '\\' x'"));
            assertEquals(List.of("a", " ", "=", " ", "'\\' x'"), SqlParser.tokenize("a = '\\' x'"));
            assertEquals(List.of("ESCAPE", " ", "'\\\\'", " ", "x"), SqlParser.tokenize("ESCAPE '\\\\' x"));
            assertEquals(List.of("ESCAPE", " ", "'\\''", " ", "x"), SqlParser.tokenize("ESCAPE '\\'' x"));
        }

        @Test
        void testOracleAlternativeLiteralsHaveOneSharedTokenBoundary() {
            for (final String literal : List.of("q'[it's ? -- FROM ] still here]'", "Nq'<can't FROM /*x*/>'", "q'!it's FROM !'",
                    "q'\uD83C\uDF15it's FROM\uD83C\uDF15'")) {
                final String sql = "SELECT " + literal + " FROM dual";
                assertEquals(List.of("SELECT", " ", literal, " ", "FROM", " ", "dual"), SqlParser.tokenize(sql), sql);
                assertEquals(literal, SqlParser.nextToken(sql, 6));
                assertEquals(7 + literal.length(), SqlParser.nextTokenEndIndex(sql, 6));
                assertEquals(sql.lastIndexOf("FROM"), SqlParser.indexOfToken(sql, "FROM"));
                assertEquals(7, SqlParser.indexOfToken(sql, literal));
            }
        }

        @Test
        void testParseBackslashEscapedQuote() {
            // Backslash-escaped single quote (MySQL style) should keep the string intact.
            String sql = "SELECT * FROM t WHERE x = 'O\\'Brien'";
            List<String> tokens = SqlParser.tokenize(sql);
            assertTrue(tokens.stream().anyMatch(w -> w.equals("'O\\'Brien'")),
                    "Expected the backslash-escaped quote to keep the literal as a single token, got: " + tokens);
        }

        @Test
        void testParseBackslashEscapedQuoteThenClosingQuote() {
            // Regression: a backslash-escaped quote (\') immediately followed by the real closing
            // quote must terminate the string literal. Previously the doubled-quote ('') check won
            // over the pending backslash escape, so the literal stayed open and swallowed the rest
            // of the SQL (FROM/t never became separate tokens).
            String sql = "SELECT 'a\\'' FROM t";
            List<String> tokens = SqlParser.tokenize(sql);
            assertTrue(tokens.contains("'a\\''"), "Expected the escaped-quote-then-closing-quote literal as a single token, got: " + tokens);
            assertTrue(tokens.contains("FROM"), "FROM must be parsed as a separate token (string terminated), got: " + tokens);
            assertTrue(tokens.contains("t"), "table name must be parsed as a separate token, got: " + tokens);
        }

        @Test
        void testParseDoubledQuoteEscape() {
            // SQL-standard doubled-quote escape.
            String sql = "SELECT 'O''Brien' FROM dual";
            List<String> tokens = SqlParser.tokenize(sql);
            assertTrue(tokens.contains("'O''Brien'"));
        }

        @Test
        void testParseQuotedIdentifiers() {
            // Test single quotes
            String sql = "SELECT * FROM users WHERE name = 'John Doe'";
            List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("'John Doe'"));

            // Test double quotes
            sql = "SELECT * FROM users WHERE name = \"John Doe\"";
            tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("\"John Doe\""));

            // Test escaped quotes
            sql = "SELECT * FROM users WHERE name = 'John\\'s'";
            tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.stream().anyMatch(w -> w.contains("John\\'s")));

            // Test SQL-standard escaped quote by doubling delimiter
            sql = "SELECT * FROM users WHERE name = 'it''s me'";
            tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("'it''s me'"));
        }

        @Test
        void testParseWithDoubleQuotes() {
            String sql = "SELECT \"first name\" FROM users";
            List<String> tokens = SqlParser.tokenize(sql);
            assertNotNull(tokens);
            assertTrue(tokens.stream().anyMatch(w -> w.contains("first name")));
        }

        @Test
        void testParseWithQuotedString() {
            String sql = "SELECT * FROM users WHERE name = 'John Doe'";
            List<String> tokens = SqlParser.tokenize(sql);
            assertNotNull(tokens);
            assertTrue(tokens.stream().anyMatch(w -> w.contains("John Doe")));
        }

        @Test
        void testJsonValueColumnsStayQuotedAcrossTokenApis() {
            for (final String separator : List.of(":", " : ", ": /* gap */ ", ": -- gap\n")) {
                for (final String column : List.of("[:x'quote]", "[?--]", "[:x/*]", "[:x]] :hidden]")) {
                    final String sql = "SELECT JSON_OBJECT(:key" + separator + column + ") FROM t";
                    assertEquals(sql.indexOf("FROM"), SqlParser.indexOfToken(sql, "FROM"), sql);
                    assertEquals(column, SqlParser.nextToken(sql, sql.indexOf('[')), sql);
                    assertTrue(SqlParser.tokenize(sql).contains("FROM"), sql);
                    assertEquals(-1, SqlParser.indexOfToken(sql, ":hidden"), sql);
                }
            }
        }

        // The optional UESCAPE clause of a U&"..." SEARCH/CYCLE name (plain, E'...' or dollar-quoted, after comments) is
        // consumed with the name.
        @Test
        void testUnicodeEscapedSuffixNamesConsumeTheirEscapeClause() {
            for (final String suffix : List.of("SEARCH DEPTH FIRST BY U&\"i!0064\" UESCAPE '!' SET ord ",
                    "SEARCH BREADTH FIRST BY id SET u&\"up!0064ate\" /* name */ uescape /* escape */ '!' ",
                    "CYCLE U&\"i!0064\" UESCAPE E'!' SET seen USING path ", "CYCLE id SET U&\"in!0073ert\" UESCAPE '!' USING path ",
                    "CYCLE id SET seen USING U&\"pa!0074h\" UESCAPE $escape$!$escape$ ",
                    "CYCLE id SET seen USING U&\"pa!0074h\" -- name\n UESCAPE e'\\041' ")) {
                assertSuffixReadAndMutationClassification(suffix);
            }
        }

        // Regression: a PostgreSQL U&"..." name in a SEARCH/CYCLE clause was consumed only through its U, so valid SELECTs
        // lost their verb.
        @Test
        void testUnicodeEscapedSuffixNamesPreserveReadAndMutationClassification() {
            for (final String suffix : List.of("SEARCH DEPTH FIRST BY U&\"id\" SET ord ", "SEARCH BREADTH FIRST BY u&\"i\\0064\" SET U&\"up\\0064ate\" ",
                    "SEARCH DEPTH FIRST BY id SET U&\"or\"\"der\" ", "CYCLE U&\"id\" SET seen USING path ", "CYCLE id SET U&\"insert\" USING path ",
                    "CYCLE id SET seen USING u&\"pa\\0074h\" ")) {
                assertSuffixReadAndMutationClassification(suffix);
            }
        }

        @Test
        void testMarkerLedSubscriptsWithNonSeparatorWhitespace() {
            // The tokenizer keeps non-separator spaces in the token even after stripping a comment.
            for (final String space : List.of("\u2003", "\u3000")) {
                final String index = space + "[:index]";
                assertEquals(List.of("SELECT", " ", "a", " ", index), SqlParser.tokenizeForParameters("SELECT a/* hint */" + index));
            }
            assertEquals(List.of("index"), ParsedSql.parse("SELECT a/* hint */[:index]").namedParameters());
            assertEquals(List.of("index"), ParsedSql.parse("SELECT x+[:index]").namedParameters());
        }

        @Test
        void testSubscriptEscapeMemoArrayGroupsAndBracketHelperBranches() {
            // Hits isJavaWhitespaceRange returning false when non-whitespace prefix precedes marker-led '[' in parameter mode.
            assertEquals(List.of("SELECT", " ", "t.[:a/*c*/]"), SqlParser.tokenizeForParameters("SELECT t.[:a/*c*/]"));

            // Hits HashScanMemo.isSubscriptBracket with TokenMode.PARAMETERS and dollar-quoted literals before '['.
            final List<String> paramEscapeTokens = SqlParser.tokenizeForParameters("SELECT $$a$$, [col] FROM t WHERE x LIKE 'a' ESCAPE /* c */ '\\'");
            assertTrue(paramEscapeTokens.contains("$$a$$"));
            assertTrue(paramEscapeTokens.contains("[col]"));
            assertTrue(paramEscapeTokens.contains("'\\'"));
            final List<String> paramBoundaryTokens = SqlParser.tokenizeForParameters("SELECT $$a$$[1], $x, [col] FROM t WHERE x LIKE 'a' ESCAPE /* c */ '\\'");
            assertTrue(paramBoundaryTokens.contains("$$a$$"));
            assertTrue(paramBoundaryTokens.contains("[col]"));

            // Hits isBackslashEscapeOperand, isEscapeKeywordAt, and commentedEscapeOperands branches.
            assertEquals(List.of("ESCAPE", " ", "'\\'"), SqlParser.tokenize("ESCAPE '\\'"));
            assertTrue(SqlParser.tokenize("SELECT a LIKE 'x' ESCAPE n'\\'").contains("n'\\'"));
            assertEquals(List.of("SELECT", " ", "a", " ", "LIKE", " ", "'x'", " ", "ESCAPE"), SqlParser.tokenize("SELECT a LIKE 'x' ESCAPE"));
            assertTrue(SqlParser.tokenize("SELECT \"d\", `b`, a[b[1]], [:p], [id], ], a[$$s$$], $1 FROM t WHERE x LIKE 'a' ESCAPE /* c */ n'\\'")
                    .contains("n'\\'"));
            assertTrue(SqlParser.tokenize("SELECT 1 FROM t WHERE x LIKE 'a' ESCAPE /* c */ N'x'").contains("N'x'"));
            assertTrue(SqlParser.tokenize("SELECT 1 FROM t WHERE x LIKE 'a' ESCAPE /* c */ Nx").contains("Nx"));

            // hasSplitArrayIndex, ArrayGroups.endsWithArray, and followsStandaloneArrayKeyword.
            assertFalse(SqlParser.hasSplitArrayIndex(List.of("(", "arr[]", ")", "[1]", "[a")));
            assertTrue(SqlParser.hasSplitArrayIndex(List.of("(", "arr[]", ")", "[1][2]")));
            assertFalse(SqlParser.hasSplitArrayIndex(List.of("(", "arr[]", ")", "[1]", "[2]")));
            assertFalse(SqlParser.hasSplitArrayIndex(List.of(")", "[1]")));
            assertFalse(SqlParser.hasSplitArrayIndex(List.of("(", "foo[1]", ")", "[2]")));
            assertFalse(SqlParser.hasSplitArrayIndex(List.of("(", "ARRAY[1][2]", ")", "[3]")));
            assertFalse(SqlParser.hasSplitArrayIndex(List.of("(", "arr[]", "[1]", ")", "[2]")));
            assertFalse(SqlParser.hasSplitArrayIndex(List.of("(", "arr[]", "x", ")", "[2]")));
            assertTrue(SqlParser.expressionArrayBrackets("t. ARRAY [1]").isEmpty());
            assertTrue(SqlParser.expressionArrayBrackets("x: ARRAY [1]").isEmpty());

            // isGluedSubscript, isCommentOrSpaceToken, isRetainedHashCommentToken, followsBracketIdentifierPrefix, isMarkerLedSubscript.
            assertFalse(SqlParser.isGluedSubscript("\u0001[1]", 1));
            assertTrue(SqlParser.isGluedSubscript("\uD800[1]", 1));
            assertTrue(SqlParser.isGluedSubscript("a_[1]", 2));
            assertTrue(SqlParser.isGluedSubscript("a$[1]", 2));
            assertTrue(SqlParser.isGluedSubscript("}[1]", 1));
            assertFalse(SqlParser.isCommentOrSpaceToken("/"));
            assertFalse(SqlParser.isCommentOrSpaceToken("//"));
            assertTrue(SqlParser.isCommentOrSpaceToken("//a\r"));
            assertTrue(SqlParser.isCommentOrSpaceToken("//a\n"));
            assertTrue(SqlParser.isRetainedHashCommentToken("#a\r"));
            assertTrue(SqlParser.isRetainedHashCommentToken("# a"));
            assertFalse(SqlParser.isRetainedHashCommentToken("#a"));
            assertFalse(SqlParser.isRetainedHashCommentToken("#"));
            assertTrue(SqlParser.followsBracketIdentifierPrefix(List.of("t.  "), 1));
            assertFalse(SqlParser.followsBracketIdentifierPrefix(List.of("   "), 1));
            assertEquals(List.of("[?"), SqlParser.tokenize("[?"));
            assertEquals(List.of("[?a]"), SqlParser.tokenize("[?a]"));

            // quoteMemoFor, needsQuoteMemo, combining marks, and parameterAlternativeQuoteEnd.
            assertNotNull(SqlParser.quoteMemoFor("Q'x'" + " ".repeat(1025)));
            assertNotNull(SqlParser.quoteMemoFor("$" + " ".repeat(1025)));
            assertNotNull(SqlParser.quoteMemoFor("'\\'" + " ".repeat(1025)));
            assertNull(SqlParser.quoteMemoFor(" ".repeat(1030)));
            final String pad = " ".repeat(1030);
            assertTrue(SqlParser.tokenize("SELECT 'x'" + pad + "FROM t").contains("'x'"));
            assertTrue(SqlParser.tokenizeForParameters("SELECT $$x$$" + pad + "FROM t").contains("$$x$$"));
            assertEquals(List.of("SELECT", " ", "q'[a'b\u0301"), SqlParser.tokenizeForParameters("SELECT q'[a'b\u0301"));
            assertTrue(SqlParser.tokenizeForParameters("SELECT q'[a'b\u093E ").contains("q'[a'b\u093E "));
            assertEquals(List.of("SELECT", " ", "q'[a'", "bc]"), SqlParser.tokenizeForParameters("SELECT q'[a'bc]"));

            // isSubscriptChainResetLocally, previousNonWhitespaceIndex, isSimpleBracketContentChar, subscriptEndIndex.
            assertEquals(List.of("/", " ", "[1]"), SqlParser.tokenize("/ [1]"));
            assertEquals(List.of("a", "/", " ", "[1]"), SqlParser.tokenize("a/ [1]"));
            assertEquals(List.of("a]", " ", "[1]"), SqlParser.tokenize("a] [1]"));
            for (final char special : new char[] { '\'', '"', '`', '$', '/', '*', '-', '#', '\n', '\r', '[' }) {
                final String probe = "[a" + special + "b] [1]";
                assertFalse(SqlParser.tokenize(probe).isEmpty(), probe);
            }
            assertEquals(List.of("-", " ", "[1]"), SqlParser.tokenize("- \n[1]"));
            assertEquals(List.of("a", "-", "b", " ", "[1]"), SqlParser.tokenize("a-b\n[1]"));
            assertEquals(List.of("/", " ", "[1]"), SqlParser.tokenizeCommentedExpression("/ \n[1]", SqlParser.tokenizer()));
            assertEquals(List.of("a", "/", "b", " ", "[1]"), SqlParser.tokenizeCommentedExpression("a/b\n[1]", SqlParser.tokenizer()));
            assertTrue(SqlParser.tokenizeCommentedExpression("a//b\n[1]", SqlParser.tokenizer()).contains("[1]"));
            assertEquals(List.of("x[a/b]"), SqlParser.tokenize("x[a/b]"));
            assertEquals(List.of("x[a/]"), SqlParser.tokenize("x[a/]"));
            assertEquals(List.of("x[a-b]"), SqlParser.tokenize("x[a-b]"));
            assertEquals(List.of("x[a-]"), SqlParser.tokenize("x[a-]"));

            // HashScanMemo.isStandaloneMarker, isSubscriptBracket, lineCommentOpenerAt, extendPass, markParenthesis.
            assertEquals(List.of("[:a/*]"), SqlParser.tokenize("[:a/*]"));
            assertEquals(List.of("t.", " ", "[:a/*]"), SqlParser.tokenize("t. [:a/*]"));
            assertTrue(SqlParser.tokenize("SELECT \"a\", `b`, a/b, a-b FROM t; x[1] [2]").contains("[2]"));
            assertTrue(SqlParser.tokenizeCommentedExpression("SELECT a // c\n [1]", SqlParser.tokenizer()).contains("[1]"));
            assertTrue(SqlParser.tokenizeExpression("SELECT a # b [1] FROM #t", SqlParser.tokenizer(), true).contains("[1]"));
            final var doubleSpaceTok = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("  ").build());
            assertTrue(doubleSpaceTok.tokenize("x[1]  [2] FROM a JOIN b ON (a.id = b.id), #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT ) ) FROM #t").contains("#t"));
            assertFalse(SqlParser.tokenize("SELECT a[1 FROM #t").contains("#t"));

            // Wave 2: ArrayGroups non-ARRAY 5-letter prefix & bare bracket, needsQuoteMemo / mayHaveAlternativeCloser on >1024 inputs,
            // unclosed subscript ending in '/' or '-', full commentedEscapeOperands N/n branches + trailing ESCAPE,
            // HashScanMemo.isSubscriptBracket / extendPass / lineCommentOpenerAt edge modes.
            assertFalse(SqlParser.hasSplitArrayIndex(List.of("(", "FOOBA[1]", ")", "[2]")));
            assertFalse(SqlParser.hasSplitArrayIndex(List.of("(", "[1]", ")", "[2]")));
            assertEquals("x[1]", SqlParser.nextToken("SELECT " + " ".repeat(1030) + "x[1]", 1037));
            assertTrue(SqlParser.tokenize("SELECT \"a\" " + " ".repeat(1030) + "q'[a]' '\\''").contains("\"a\""));
            assertTrue(SqlParser.tokenize("SELECT q'[a' q'[b' " + " ".repeat(1030) + "FROM t").contains("q'[a'"));
            assertEquals(List.of("x[a/"), SqlParser.tokenize("x[a/"));
            assertEquals(List.of("x[a-"), SqlParser.tokenize("x[a-"));
            assertTrue(SqlParser.tokenize(
                    "SELECT 1 FROM t WHERE a LIKE '1' ESCAPE N'x' AND b LIKE '2' ESCAPE n'y' AND c LIKE '3' ESCAPE Nx AND d LIKE '4' ESCAPE nx AND e LIKE '5' ESCAPE /* c */ '\\' AND f = ESCAPE")
                    .contains("'\\'"));
            assertTrue(SqlParser.tokenizeForParameters("SELECT $$a$$, [:p], [col] FROM t WHERE x LIKE 'a' ESCAPE /* c */ '\\'").contains("[:p]"));
            assertTrue(SqlParser.tokenizeCommentedExpression("SELECT a -- c\n FROM #t", SqlParser.tokenizer()).contains("#t"));
            assertTrue(SqlParser.tokenizeCommentedExpression("SELECT a // c\n FROM #t", SqlParser.tokenizer()).contains("#t"));
            assertTrue(SqlParser.tokenizeForParameters("SELECT $$a$$[1] FROM #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT x[1] [2] FROM #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT [:p] FROM #t").contains("#t"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT #t.a FROM #t; SELECT 1"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT # FROM t"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT 1 #"));
        }
    }

    @Nested
    class IndexOfToken {
        @Test
        void testIndexOfToken() {
            String sql = "SELECT * FROM users WHERE age > 18";
            int index = SqlParser.indexOfToken(sql, "WHERE", 0, false);
            assertTrue(index >= 0);
            assertEquals("WHERE", sql.substring(index, index + 5));
        }

        // ----------------------------------------------------------------------------------------------
        // indexOfToken(String, String) -- 2-arg convenience overload
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIndexOfToken2Arg_findsCaseInsensitiveFromStart() {
            String sql = "SELECT * FROM users WHERE name = 'John' ORDER BY age";

            assertEquals(0, SqlParser.indexOfToken(sql, "SELECT"));
            assertEquals(sql.indexOf("FROM"), SqlParser.indexOfToken(sql, "FROM"));
            // Default is case-insensitive.
            assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "where"));
            // Composite keyword.
            assertEquals(sql.indexOf("ORDER"), SqlParser.indexOfToken(sql, "ORDER BY"));
        }

        @Test
        void testIndexOfToken2Arg_notFoundReturnsMinusOne() {
            String sql = "SELECT * FROM users";

            assertEquals(-1, SqlParser.indexOfToken(sql, "WHERE"));
        }

        @Test
        void testIndexOfToken3Arg_negativeFromIndexTreatedAsZero() {
            String sql = "SELECT * FROM users";

            assertEquals(0, SqlParser.indexOfToken(sql, "SELECT", -10));
        }

        // ----------------------------------------------------------------------------------------------
        // indexOfToken(String, String, int) -- 3-arg convenience overload
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIndexOfToken3Arg_respectsFromIndex() {
            String sql = "SELECT name FROM users WHERE name = 'x' OR name = 'y'";

            int first = SqlParser.indexOfToken(sql, "name", 0);
            assertTrue(first >= 0);

            int second = SqlParser.indexOfToken(sql, "name", first + 1);
            assertTrue(second > first);

            int third = SqlParser.indexOfToken(sql, "name", second + 1);
            assertTrue(third > second);
        }

        @Test
        void testIndexOfToken_BlockCommentAfterMismatchedToken() {
            String sql = "value/* hidden */WHERE id = 1";

            assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE", 0, false));
        }

        @Test
        void testIndexOfToken_DashCommentAfterMismatchedToken() {
            String sql = "value-- hidden\nWHERE id = 1";

            assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE", 0, false));
        }

        @Test
        void testIndexOfToken_doesNotMatchKeywordInsideSlashBodyComment() {
            // FROM is inside the "/*/FROM*/" comment; the only real keyword is the trailing SELECT.
            final String sql = "/*/FROM*/ SELECT 1";

            assertEquals(-1, SqlParser.indexOfToken(sql, "FROM", 0, false));
            assertEquals(sql.indexOf("SELECT"), SqlParser.indexOfToken(sql, "SELECT", 0, false));
        }

        @Test
        void testIndexOfToken_FromIndexInsideBlockCommentSkipsToLaterToken() {
            String sql = "SELECT /* hidden WHERE token */ id FROM users WHERE id = 1";
            int fromIndex = sql.indexOf("WHERE token");

            assertEquals(sql.lastIndexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE", fromIndex, false));
        }

        @Test
        void testIndexOfToken_FromIndexInsideQuotedLiteralSkipsToLaterToken() {
            String sql = "SELECT 'hidden WHERE token' FROM users WHERE id = 1";
            int fromIndex = sql.indexOf("WHERE token");

            assertEquals(sql.lastIndexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE", fromIndex, false));
        }

        @Test
        void testIndexOfToken_MatchStartUsesMatchedTokenLength() {
            // Match-start is derived from the token found in the SQL (temp.length()), not only from the
            // search string length, so the returned index is the true start of that token.
            final String sql = "SELECT * FROM users WHERE age > 18";
            final int index = SqlParser.indexOfToken(sql, "where", 0, false);

            assertEquals(sql.indexOf("WHERE"), index);
            assertEquals("WHERE", sql.substring(index, index + 5));
        }

        @Test
        void testIndexOfToken_QuotedTokenWithBackslashEscape() {
            String sql = "SELECT 'John\\'s' FROM users";

            assertEquals(sql.indexOf("'John\\'s'"), SqlParser.indexOfToken(sql, "'John\\'s'", 0, true));
        }

        @Test
        void testIndexOfToken_TrailingTokenAtEnd() {
            String sql = "SELECT FROM";

            assertEquals(sql.length() - "FROM".length(), SqlParser.indexOfToken(sql, "FROM", 0, false));
        }

        @Test
        void testIndexOfTokenAfterAStrayCommentCloser() {
            // stray "*/" after a closed block comment must not jump back over FROM and misclassify #comment as #temp.
            assertEquals(-1, SqlParser.indexOfToken("SELECT * FROM /* c */ t */ #comment", "#comment"));
        }

        @Test
        void testIndexOfTokenAfterBackslashEscapedQuoteThenClosingQuote() {
            // The escaped-then-closing quote terminates the literal, so a keyword after it is found.
            String sql = "WHERE x = 'a\\'' AND y = 1";
            int idx = SqlParser.indexOfToken(sql, "AND", 0, false);
            assertTrue(idx > 0, "AND after a terminated escaped-quote literal must be found, got index: " + idx);
        }

        @Test
        void testIndexOfTokenAfterOverlappingCommentClosers() {
            // Overlapping "/*/" closers in earliestCoveringBlockCommentOpenerEnd must not misclassify subsequent #temp or #comment.
            final String tempAfterOverlap = "SELECT /*/*/ FROM /* c */ #t";
            assertEquals(tempAfterOverlap.indexOf("#t"), SqlParser.indexOfToken(tempAfterOverlap, "#t"));
            assertEquals(-1, SqlParser.indexOfToken("FROM /*/*/ SELECT /* c */ #comment", "#comment"));
        }

        @Test
        void testIndexOfTokenCaseInsensitive() {
            String sql = "SELECT * FROM users WHERE age > 18";
            int index = SqlParser.indexOfToken(sql, "where", 0, false);
            assertTrue(index >= 0);
        }

        @Test
        void testIndexOfTokenCaseSensitive() {
            String sql = "SELECT * FROM users WHERE age > 18";
            int index = SqlParser.indexOfToken(sql, "where", 0, true);
            assertEquals(-1, index);
        }

        @Test
        void testIndexOfTokenExample() {
            String sql = "SELECT * FROM users WHERE name = 'John' ORDER BY age";
            int index = SqlParser.indexOfToken(sql, "ORDER BY", 0, false);
            assertTrue(index >= 0, "ORDER BY should be found in the SQL");
            int whereIndex = SqlParser.indexOfToken(sql, "WHERE", 0, false);
            assertTrue(whereIndex >= 0, "WHERE should be found in the SQL");
            assertTrue(whereIndex < index, "WHERE should come before ORDER BY");
        }

        @Test
        void testIndexOfTokenFromPosition() {
            String sql = "SELECT * FROM users WHERE age > 18 AND status = 'active'";
            int firstAnd = SqlParser.indexOfToken(sql, "AND", 0, false);
            assertTrue(firstAnd > 0);
        }

        @Test
        void testIndexOfTokenIsNotMatchingSubstring() {
            // indexOfToken must respect token boundaries: searching for "JOIN" must NOT match inside RIGHTJOIN.
            String sql = "SELECT * FROM t1 RIGHTJOIN t2 ON ...";
            int idx = SqlParser.indexOfToken(sql, "JOIN", 0, false);
            // The only token in this SQL containing JOIN is "RIGHTJOIN" itself, which is not a separate token.
            assertEquals(-1, idx, "indexOfToken('JOIN') must not match the substring inside identifier RIGHTJOIN");
        }

        @Test
        void testIndexOfTokenMatchesQuotedTokensContainingSpaces() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
            final String sql = "SELECT 'a b', \"First Name\", `Last Name`, [Display ]] Name] FROM users";

            assertEquals(sql.indexOf("'a b'"), tokenizer.indexOfToken(sql, "'a b'"));
            assertEquals(sql.indexOf("\"First Name\""), tokenizer.indexOfToken(sql, "\"First Name\""));
            assertEquals(sql.indexOf("`Last Name`"), tokenizer.indexOfToken(sql, "`Last Name`"));
            assertEquals(sql.indexOf("[Display ]] Name]"), tokenizer.indexOfToken(sql, "[Display ]] Name]"));

            // The static default facade has the same corrected token contract.
            assertEquals(sql.indexOf("[Display ]] Name]"), SqlParser.indexOfToken(sql, "[Display ]] Name]"));
        }

        @Test
        void testIndexOfTokenNotFound() {
            String sql = "SELECT * FROM users";
            int index = SqlParser.indexOfToken(sql, "WHERE", 0, false);
            assertEquals(-1, index);
        }

        @Test
        void testIndexOfTokenWithNegativeFromIndex() {
            String sql = "SELECT * FROM users WHERE age > 18";
            int index = SqlParser.indexOfToken(sql, "SELECT", -5, false);
            assertEquals(0, index);
        }

        @Test
        void testIndexWordMultipleOccurrences() {
            String sql = "SELECT name FROM users WHERE name = 'John' OR name = 'Jane'";
            int firstIndex = SqlParser.indexOfToken(sql, "name", 0, false);
            int secondIndex = SqlParser.indexOfToken(sql, "name", firstIndex + 1, false);
            assertTrue(firstIndex >= 0);
            assertTrue(secondIndex > firstIndex);
        }

        @Test
        void testIndexWordOperators() {
            String sql = "SELECT * WHERE a = b AND c != d OR e >= f";

            // Test finding operators
            assertEquals(17, SqlParser.indexOfToken(sql, "=", 0, false));
            assertEquals(27, SqlParser.indexOfToken(sql, "!=", 0, false));
            assertEquals(sql.indexOf(">="), SqlParser.indexOfToken(sql, ">=", 0, false));
        }

        @Test
        void testIndexWordQuoted() {
            // Test token inside quotes
            String sql = "SELECT * FROM users WHERE name = 'SELECT something'";

            // Should find the first SELECT, not the one in quotes
            assertEquals(0, SqlParser.indexOfToken(sql, "SELECT", 0, false));

            // Should find the quoted SELECT when searching from appropriate position
            int firstSelect = SqlParser.indexOfToken(sql, "SELECT", 0, false);
            int secondSelect = SqlParser.indexOfToken(sql, "SELECT", firstSelect + 1, false);
            assertEquals(-1, secondSelect);

            // Test escaped quote in SQL-standard form (two single quotes) inside a string literal
            sql = "SELECT * FROM users WHERE note = 'it''s SELECT here'";
            assertEquals(-1, SqlParser.indexOfToken(sql, "SELECT", 1, false));
        }

        @Test
        void testIndexOfTokenScanComponentsAndAsciiKeywordEdgeCases() {
            assertEquals(7, SqlParser.indexOfToken("SELECT [a", "[a"));
            assertEquals(-1, SqlParser.indexOfToken("SELECT [a FROM t", "[a"));
            final String longUpperQPattern = "Q'ordinary' " + "x ".repeat(600) + "y";
            assertEquals(7, SqlParser.indexOfToken("SELECT " + longUpperQPattern, longUpperQPattern));
            final String longPlainPattern = "x ".repeat(600) + "y";
            assertEquals(7, SqlParser.indexOfToken("SELECT " + longPlainPattern, longPlainPattern));

            // Separators beginning or ending with whitespace in scanTokenComponents.
            final var leadWsTok = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(" ->").build());
            assertEquals(0, leadWsTok.indexOfToken("a -> b", "a -> b"));
            final var trailWsTok = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("-> ").build());
            assertEquals(0, trailWsTok.indexOfToken("a -> b", "a -> b"));

            assertEquals(-1, SqlParser.indexOfToken("SELECT a", "SELECT a b"));
            assertEquals("", SqlParser.nextToken("SELECT #", 7));
            assertFalse(SqlParser.matchesAsciiKeyword("SELECT", -1, 5, "SELECT"));
            assertFalse(SqlParser.matchesAsciiKeyword("SELECT", 2, 8, "SELECT"));
            assertFalse(SqlParser.matchesAsciiKeyword("SELECT", -1, -1, ""));
            assertFalse(SqlParser.matchesAsciiKeyword("SELECT", 9, 9, ""));

            // Wave 2: scanTokenComponents lowercase q' on >1024 pattern, and composite search toIndex truncation.
            final String longLowerQPattern = "q'ordinary' " + "x ".repeat(600) + "y";
            assertEquals(7, SqlParser.indexOfToken("SELECT " + longLowerQPattern, longLowerQPattern));
            final var orderByTok = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("order by").build());
            assertEquals(2, orderByTok.indexOfToken("x order by y ORDER BY z", "ORDER BY"));
            assertEquals(2, orderByTok.indexOfToken("x order by ORDER BY", "ORDER BY"));
        }
    }

    @Nested
    class CompositeTokenSearch {
        // inside a composite search a configured separator holding whitespace is also found as the token emitted for it.
        @Test
        void testIndexOfTokenCompositeFindsWhitespaceBearingSeparatorToken() {
            final SqlParser.Tokenizer orderBy = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("order by").build());
            assertEquals(9, orderBy.indexOfToken("select a order by x", "order by x", 0, true));
            assertEquals(9, orderBy.indexOfToken("select a order by x", "order by x", 0, false));
            assertEquals(9, orderBy.indexOfToken("select a order by x", "ORDER BY x", 0, false));
            assertEquals(7, orderBy.indexOfToken("select a order by x", "a order by x", 0, true));
            assertEquals(9, orderBy.indexOfToken("select a order by [x y]", "order by [x y]", 0, true));
            assertEquals(-1, orderBy.indexOfToken("select a ORDER BY x", "order by x", 0, true));
            // Either spelling may come first; the earlier match is reported.
            assertEquals(9, orderBy.indexOfToken("select a ORDER BY x, b order by x", "order by x", 0, false));
            assertEquals(23, orderBy.indexOfToken("select a ORDER BY x, b order by x", "order by x", 0, true));

            final SqlParser.Tokenizer mixed = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("order by").withSeparator("AND").build());
            assertEquals(7, mixed.indexOfToken("SELECT total order by amount", "total ORDER BY amount", 0, false));
            assertEquals(-1, mixed.indexOfToken("SELECT total order by amount", "total ORDER DESC amount", 0, false));

            final SqlParser.Tokenizer arrow = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator(" ->").build());
            assertEquals(8, arrow.indexOfToken("select a -> b", " -> b", 0, true));
        }

        @Test
        void testIndexOfTokenCompositeWithWhitespaceBearingSeparatorStillSplitsIt() {
            // A configured separator containing whitespace is not a quoted component, so its spelling may vary in the SQL.
            final SqlParser.Tokenizer orderBy = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("order by").build());
            assertEquals(7, orderBy.indexOfToken("SELECT x ORDER BY y", "x order by", 0, false));
            assertEquals(7, orderBy.indexOfToken("SELECT x order  by y", "x order by", 0, false));
            assertEquals(7, orderBy.indexOfToken("SELECT x order\nby y", "x order by", 0, false));

            final SqlParser.Tokenizer arrow = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator(" ->").build());
            assertEquals(7, arrow.indexOfToken("SELECT a->b FROM t", "a  -> b", 0, false));
        }

        @Test
        void testIndexOfTokenHonorsWhitespaceAroundOperators() {
            // Whitespace-prefixed/suffixed separators and non-case-variant multi-word separators work in indexOfToken.
            final SqlParser.Tokenizer customTok = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(" ->").withSeparator("- >").build());
            assertTrue(customTok.indexOfToken("SELECT a -> b FROM t", " ->", 0, true) >= 0);
            assertTrue(customTok.indexOfToken("SELECT a - > b FROM t", "- >", 0, false) >= 0);
            assertEquals(-1, SqlParser.indexOfToken("SELECT 1", ""));
        }

        @Test
        void testIndexOfTokenWithWhitespaceBearingSeparatorsAndCompositeFallback() {
            final SqlParser.Tokenizer byTok = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(" BY").build());
            final String upperSql = "SELECT * FROM t ORDER BY id";
            assertEquals(upperSql.indexOf("ORDER BY"), byTok.indexOfToken(upperSql, "ORDER BY"));
            assertEquals(upperSql.indexOf("ORDER BY"), byTok.indexOfToken(upperSql, "order by"));

            final String lowerSql = "SELECT * FROM t order by id";
            assertEquals(lowerSql.indexOf("order by"), byTok.indexOfToken(lowerSql, "ORDER BY"));
            assertEquals(lowerSql.indexOf("order by"), byTok.indexOfToken(lowerSql, "order by"));

            final String wideSql = "SELECT * FROM t ORDER  BY id";
            assertEquals(wideSql.indexOf("ORDER  BY"), byTok.indexOfToken(wideSql, "order by"));

            // Multiple whitespace-bearing separators match independently in any mix of separator/split forms.
            final SqlParser.Tokenizer byNullsTok = SqlParser
                    .tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(" BY").withSeparator(" NULLS").build());
            for (final String sql : List.of("ORDER BY red nulls last", "order by red NULLS last", "ORDER BY red NULLS last", "order by red nulls last")) {
                assertEquals(0, byNullsTok.indexOfToken(sql, "order by red nulls last", 0, false), sql);
                assertEquals(0, byNullsTok.indexOfToken(sql, "ORDER BY red NULLS last", 0, false), sql);
                assertEquals(0, byNullsTok.indexOfToken(sql, "ORDER BY red nulls last", 0, false), sql);
            }
            assertEquals(0, byNullsTok.indexOfToken("ORDER\tBY red NULLS last", "ORDER BY red NULLS last", 0, true));
            assertEquals(-1, byNullsTok.indexOfToken("ORDER BY red nulls last", "ORDER BY red NULLS last", 0, true));
            final SqlParser.Tokenizer threeMixed = SqlParser
                    .tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(" BY").withSeparator(" NULLS").withSeparator(" ->").build());
            assertEquals(7, threeMixed.indexOfToken("SELECT ORDER BY a -> b nulls last", "order by a -> b nulls last", 0, false));
            assertEquals(7, threeMixed.indexOfToken("SELECT order by a->b NULLS last", "ORDER BY a -> b NULLS last", 0, false));

            // "- >" triggers compositeFallback in case-insensitive mode (including finding an earlier spaced match).
            final SqlParser.Tokenizer dashGtTok = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("- >").build());
            final String singleSpaced = "SELECT a - > b FROM t";
            assertEquals(singleSpaced.indexOf("- >"), dashGtTok.indexOfToken(singleSpaced, "- >", 0, false));
            final String doubleSpaced = "SELECT a -  > b FROM t";
            assertEquals(doubleSpaced.indexOf("-  >"), dashGtTok.indexOfToken(doubleSpaced, "- >", 0, false));
            assertEquals(-1, dashGtTok.indexOfToken(doubleSpaced, "- >", 0, true));
            final String earlierComposite = "SELECT a -  > b, c - > d FROM t";
            assertEquals(earlierComposite.indexOf("-  >"), dashGtTok.indexOfToken(earlierComposite, "- >", 0, false));

            // Leading/trailing whitespace separators (" ->", "-> ", "\u3000->") require their exact separator form.
            final SqlParser.Tokenizer leadingSpaceArrow = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(" ->").build());
            final String arrowSql = "SELECT a -> b FROM t";
            assertEquals(arrowSql.indexOf(" ->"), leadingSpaceArrow.indexOfToken(arrowSql, " ->", 0, false));
            assertEquals(arrowSql.indexOf(" ->"), leadingSpaceArrow.indexOfToken(arrowSql, " ->", 0, true));
            assertEquals(-1, leadingSpaceArrow.indexOfToken("SELECT a-> b FROM t", " ->", 0, false));

            final SqlParser.Tokenizer trailingSpaceArrow = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("-> ").build());
            final String trailingArrowSql = "SELECT a-> b FROM t";
            assertEquals(trailingArrowSql.indexOf("-> "), trailingSpaceArrow.indexOfToken(trailingArrowSql, "-> ", 0, false));
            assertEquals(trailingArrowSql.indexOf("-> "), trailingSpaceArrow.indexOfToken(trailingArrowSql, "-> ", 0, true));
            assertEquals(-1, trailingSpaceArrow.indexOfToken("SELECT a->b FROM t", "-> ", 0, false));

            final SqlParser.Tokenizer ideographicArrow = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("\u3000->").build());
            final String ideographicArrowSql = "SELECT a\u3000-> b FROM t";
            assertEquals(ideographicArrowSql.indexOf("\u3000->"), ideographicArrow.indexOfToken(ideographicArrowSql, "\u3000->", 0, false));
            assertEquals(ideographicArrowSql.indexOf("\u3000->"), ideographicArrow.indexOfToken(ideographicArrowSql, "\u3000->", 0, true));
            assertEquals(-1, ideographicArrow.indexOfToken("SELECT a -> b FROM t", "\u3000->", 0, false));
        }

        @Test
        void testLongCompositeSearchPreservesConfiguredSeparatorFallback() {
            final String target = "a ".repeat(8) + "b";
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(target).build());
            final String prefix = "SELECT ";
            final String separate = "A ".repeat(12) + "B";
            final String sql = prefix + separate + " " + target;
            final int compositeStart = prefix.length() + 4 * "A ".length();
            final int wholeStart = sql.lastIndexOf(target);

            assertEquals(compositeStart, tokenizer.indexOfToken(sql, target, 0, false));
            assertEquals(compositeStart, tokenizer.indexOfToken(sql, target, compositeStart, false));
            assertEquals(wholeStart, tokenizer.indexOfToken(sql, target, compositeStart + 1, false));
            assertEquals(wholeStart, tokenizer.indexOfToken(sql, target, 0, true));
            assertEquals(-1, tokenizer.indexOfToken(sql, target, wholeStart + 1, false));

            final String context = "SELECT * FROM #a, [table b] b, ##c WHERE ";
            final String contextualSql = context + separate + " " + target;
            assertEquals(context.length() + 4 * "A ".length(), tokenizer.indexOfToken(contextualSql, target, 0, false));
            assertEquals(contextualSql.lastIndexOf(target), tokenizer.indexOfToken(contextualSql, target, context.length() + separate.length(), false));
        }

        @Test
        void testCompositeSearchRetriesAfterCompleteQuotedIdentifiers() {
            for (final String quoted : List.of("\"left\"", "`left`", "[left]", "\"le\"\"ft\"", "`le``ft`", "[le]]ft]")) {
                final String sql = quoted + " nope " + quoted + " " + quoted + " /* gap */ JOIN x";
                final String target = quoted + " JOIN";
                final int matchIndex = sql.lastIndexOf(quoted);

                // Each retry starts after the entire quoted token, including doubled closing delimiters.
                // A public offset inside the first token must still reconstruct the original quote state.
                for (final int fromIndex : new int[] { 0, 1, matchIndex }) {
                    assertEquals(matchIndex, SqlParser.indexOfToken(sql, target, fromIndex, true), quoted);
                }
                assertEquals(-1, SqlParser.indexOfToken(sql, target, matchIndex + 1, true), quoted);
            }
        }

        @Test
        void testIndexOfCompositeToken() {
            String sql = "SELECT * FROM users ORDER BY name";
            int index = SqlParser.indexOfToken(sql, "ORDER BY", 0, false);
            assertTrue(index >= 0);
        }

        // ----------------------------------------------------------------------------------------------
        // indexOfToken -- case sensitivity on composite keywords
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIndexOfToken_caseSensitiveComposite() {
            String sql = "SELECT * FROM a LEFT JOIN b ON a.id = b.id";

            assertEquals(sql.indexOf("LEFT"), SqlParser.indexOfToken(sql, "LEFT JOIN", 0, true));
            // Wrong case must not match when caseSensitive=true.
            assertEquals(-1, SqlParser.indexOfToken(sql, "left join", 0, true));
            // ...but matches when caseSensitive=false.
            assertEquals(sql.indexOf("LEFT"), SqlParser.indexOfToken(sql, "left join", 0, false));
        }

        @Test
        void testIndexOfToken_compositeKeyword_isNotNullWithBlockCommentBetweenComponentTokens() {
            String sql = "SELECT col FROM t WHERE col IS /* remark */ NOT /* remark2 */ NULL";
            int idx = SqlParser.indexOfToken(sql, "IS NOT NULL", 0, false);
            assertTrue(idx >= 0, "indexOfToken should find IS NOT NULL even when block comments appear between component tokens");
            assertEquals(sql.indexOf("IS"), idx);
        }

        @Test
        void testIndexOfToken_compositeKeyword_orderByWithBlockComment() {
            String sql = "SELECT * FROM t ORDER /* comment */ BY id";
            int idx = SqlParser.indexOfToken(sql, "ORDER BY", 0, false);
            assertTrue(idx >= 0, "indexOfToken should find ORDER BY even with a block comment between the keywords");
        }

        @Test
        void testIndexOfToken_CompositeTokenAfterFalseStarts() {
            String sql = "SELECT * FROM users ORDER name ORDER age";

            assertEquals(-1, SqlParser.indexOfToken(sql, "ORDER BY", 0, false));
        }

        @Test
        void testIndexOfToken_compositeTokenWithDoubledInternalSpace() {
            String sql = "A ORDER BY B";
            int singleSpaced = SqlParser.indexOfToken(sql, "ORDER BY", 0, false);

            assertEquals(2, singleSpaced);
            // A doubled internal space in the token argument must split to the same sub-tokens
            // (previously the empty middle sub-token could never match and was even cached).
            assertEquals(singleSpaced, SqlParser.indexOfToken(sql, "ORDER  BY", 0, false));
        }

        @Test
        void testIndexOfToken_nonSeparatorWhitespaceInQuotedCompositeAndCrlfAndPaddedComposite() {
            // Non-separator Java whitespace (U+3000) inside a quoted/bracketed span must stay intact in composite search.
            assertEquals(0, SqlParser.indexOfToken("SELECT 'a\u3000b' FROM t", "SELECT 'a\u3000b'"));
            assertEquals(0, SqlParser.indexOfToken("SELECT [a\u3000b] FROM t", "SELECT [a\u3000b]"));
            assertEquals(0, SqlParser.indexOfToken("SELECT N'a\u3000b' FROM t", "SELECT N'a\u3000b'"));
            // Outside a quoted/bracketed span, U+3000 still falls back to whitespace splitting.
            assertEquals(0, SqlParser.indexOfToken("SELECT a b FROM t", "SELECT a\u3000b"));

            // CRLF after a line comment is consumed completely, matching single-char '\n' and '\r'.
            assertEquals(-1, SqlParser.indexOfToken("-- comment\r\nSELECT 1", "\n"));
            assertEquals(-1, SqlParser.indexOfToken("-- comment\r\nSELECT 1", "\r"));
            assertEquals(-1, SqlParser.indexOfToken("-- comment\nSELECT 1", "\n"));
            assertEquals(12, SqlParser.indexOfToken("-- comment\r\nSELECT 1", "SELECT"));

            // Padded composite tokens hit the normalized composite lookup cleanly.
            assertEquals(16, SqlParser.indexOfToken("SELECT * FROM t ORDER BY id", " ORDER BY "));
            assertEquals(16, SqlParser.indexOfToken("SELECT * FROM t ORDER BY id", " order by "));
            assertEquals(16, SqlParser.indexOfToken("SELECT * FROM t ORDER BY id", " ORDER BY ", 0, true));
            assertEquals(-1, SqlParser.indexOfToken("SELECT * FROM t ORDER BY id", " order by ", 0, true));
            assertEquals(16, SqlParser.indexOfToken("SELECT * FROM t ORDER BY id", "\u3000ORDER BY\u3000"));

            // Non-whitespace ASCII control characters (e.g. NUL) are word characters, not padding stripped by composite lookup.
            assertEquals(-1, SqlParser.indexOfToken("SELECT * FROM t ORDER BY id", "\0ORDER BY"));
            assertEquals(-1, SqlParser.indexOfToken("SELECT * FROM t ORDER BY id", "ORDER BY\0"));
            assertEquals(16, SqlParser.indexOfToken("SELECT * FROM t \0ORDER BY id", "\0ORDER BY"));
            assertEquals(16, SqlParser.indexOfToken("SELECT * FROM t ORDER BY\0 id", "ORDER BY\0"));
            assertEquals(-1, SqlParser.indexOfToken("SELECT 1", "\0SELECT"));
            assertEquals(7, SqlParser.indexOfToken("SELECT \0SELECT", "\0SELECT"));
        }

        // Regression: a composite search component kept its inner whitespace only when it STARTED with a quote or bracket,
        // so prefixed components (N'a b', E'a b', ARRAY[1, 2], x.[a b]) were split and never matched.
        @Test
        void testIndexOfTokenCompositeWithPrefixedQuotedComponentContainingWhitespace() {
            assertEquals(2, SqlParser.indexOfToken("x = N'a b' AND y", "= N'a b'"));
            assertEquals(2, SqlParser.indexOfToken("x = E'a b' AND y", "= E'a b'"));
            assertEquals(0, SqlParser.indexOfToken("SELECT ARRAY[1, 2] FROM t", "SELECT ARRAY[1, 2]"));
            assertEquals(0, SqlParser.indexOfToken("SELECT x.[a b] FROM t", "SELECT x.[a b]"));

            // Each component still has to match a whole token.
            assertEquals(-1, SqlParser.indexOfToken("x = N'a  b' AND y", "= N'a b'"));
            assertEquals(4, SqlParser.indexOfToken("x = N'a b' AND y", "N'a b'"));
        }

        // Regression: a composite search token was split at every whitespace, including whitespace inside a quoted or
        // bracketed component, so "BY [first name]" or "= 'a  b'" could never be found.
        @Test
        void testIndexOfTokenCompositeWithQuotedComponentContainingWhitespace() {
            assertEquals(22, SqlParser.indexOfToken("SELECT * FROM t ORDER BY [first name] DESC", "BY [first name]"));
            assertEquals(22, SqlParser.indexOfToken("SELECT * FROM t ORDER BY 'a b' DESC", "BY 'a b'"));
            assertEquals(16, SqlParser.indexOfToken("SELECT * FROM t ORDER BY \"a b\" DESC", "ORDER BY \"a b\""));
            assertEquals(24, SqlParser.indexOfToken("SELECT * FROM t WHERE x = 'a  b'", "= 'a  b'"));
            final String commented = "SELECT * FROM t ORDER /* c */ BY  [first name] DESC";
            assertEquals(commented.indexOf("BY"), SqlParser.tokenizer().indexOfToken(commented, "BY\t[first name]  DESC"));
            assertEquals(-1, SqlParser.indexOfToken("SELECT * FROM t ORDER BY [first  name] DESC", "BY [first name]"));
            final String escaped = "SELECT * FROM t WHERE [O'Brien] = 'it\\'s x'";
            assertEquals(escaped.indexOf('['), SqlParser.indexOfToken(escaped, "[O'Brien] = 'it\\'s x'"));

            // Components without inner whitespace, and a token whose standalone scan drops text, keep the whitespace split.
            assertEquals(25, SqlParser.indexOfToken("SELECT * FROM t ORDER BY [first name] DESC", "[first name]"));
            assertEquals(14, SqlParser.indexOfToken("SELECT * FROM #tmp t", "#tmp t"));
        }

        @Test
        void testIndexOfTokenIgnoresSurroundingWhitespaceInSearchToken() {
            final String sql = "SELECT * FROM t WHERE id = 1";
            final int expected = sql.indexOf("WHERE");

            assertEquals(expected, SqlParser.indexOfToken(sql, "  WHERE\t", 0, false));
            assertEquals(expected, SqlParser.tokenizer().indexOfToken(sql, "  WHERE\t"));

            final String orderedSql = sql + " ORDER BY id";
            final int orderByIndex = orderedSql.indexOf("ORDER");
            assertEquals(orderByIndex, SqlParser.indexOfToken(orderedSql, "ORDER\tBY", 0, false));
            assertEquals(orderByIndex, SqlParser.tokenizer().indexOfToken(orderedSql, "\nORDER\r\nBY\t"));
        }

        @Test
        void testLongCompositeSearchPreservesUnicodeCaseAndOverlappingStarts() {
            final String sql = "SELECT " + "ς ".repeat(16) + "END";
            final String target = "Σ ".repeat(8) + "end";
            final int start = "SELECT ".length() + 8 * "ς ".length();
            assertEquals(start, SqlParser.indexOfToken(sql, target));
            assertEquals(start, SqlParser.indexOfToken(sql, target, start));
            assertEquals(-1, SqlParser.indexOfToken(sql, target, start + 1));
            assertEquals(-1, SqlParser.indexOfToken(sql, target, 0, true));

            final String mixed = "a b a b a b a b a c a b a b a b a b a b d";
            final String overlapping = "a b a b a b a b a b d";
            assertEquals(mixed.lastIndexOf(overlapping), SqlParser.indexOfToken(mixed, overlapping));
        }

        @Test
        void testLongCompositeSearchStreamsRepeatedPrefixes() {
            final int repetitions = 16_384;
            final String prefix = "SELECT ";
            final String sql = prefix + "a + ".repeat(2 * repetitions) + "c FROM t";
            final String missing = "a + ".repeat(repetitions) + "b";
            final String present = "a + ".repeat(repetitions) + "c";

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertEquals(-1, SqlParser.indexOfToken(sql, missing));
                assertEquals(prefix.length() + repetitions * "a + ".length(), SqlParser.indexOfToken(sql, present));
            });
        }
    }

    @Nested
    class TokenSearchInContext {
        @Test
        void testGlobalHashTempTableIsOneIdentifierWhileDoubleHashOperatorRemainsAnOperator() {
            final String sql = "SELECT * FROM ##global_temp, #local_temp";
            final List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("##global_temp"), tokens.toString());
            assertTrue(tokens.contains("#local_temp"), tokens.toString());
            assertFalse(tokens.contains("##"), tokens.toString());
            assertEquals(sql.indexOf("##global_temp"), SqlParser.indexOfToken(sql, "##global_temp"));
            assertEquals("##global_temp", SqlParser.nextToken(sql, sql.indexOf("##global_temp")));

            final List<String> operatorTokens = SqlParser.tokenize("SELECT 1 ## 2");
            assertTrue(operatorTokens.contains("##"), operatorTokens.toString());
            assertFalse(operatorTokens.contains("## 2"), operatorTokens.toString());
        }

        @Test
        void testHashContextFastComparisonPreservesRootUppercaseSemantics() {
            // ROOT uppercasing and equalsIgnoreCase differ for dotted capital I. Optimizing ASCII
            // hash-context checks must retain the old non-ASCII rule, including dotless lowercase I.
            assertEquals(List.of("SELECT", " ", "*", " ", "JOİN", " "), SqlParser.tokenize("SELECT * JOİN #t"));
            assertEquals(List.of("SELECT", " ", "*", " ", "JOıN", " ", "#t"), SqlParser.tokenize("SELECT * JOıN #t"));
            assertEquals(List.of("ınsert", " ", "#t"), SqlParser.tokenize("ınsert #t"));
            assertEquals("", SqlParser.nextToken("JOİN #t", 4));
            assertEquals("#t", SqlParser.nextToken("JOıN #t", 4));
            assertEquals(-1, SqlParser.indexOfToken("JOİN #t", "#t"));
            assertEquals(5, SqlParser.indexOfToken("JOıN #t", "#t"));
        }

        @Test
        void testHashScannerShortcutsPreserveMarkersOperatorsAndTableContext() {
            for (final String token : List.of("#{id}", "#>", "##")) {
                assertEquals(List.of(token), SqlParser.tokenize(token));
                assertEquals(token, SqlParser.nextToken(token, 0));
                assertEquals(token.length(), SqlParser.nextTokenEndIndex(token, 0));
                assertEquals(0, SqlParser.indexOfToken(token, token));
            }
            assertEquals(List.of(), SqlParser.tokenize("#t"));
            assertEquals("x", SqlParser.nextToken(" # comment\nx", 0));
            // Comment-boundary lookahead can be the first consumer of hash-identifier context.
            assertEquals(List.of("FROM", " ", "#t"), SqlParser.tokenize("FROM/* gap */#t"));
            assertEquals("#t", SqlParser.nextToken("FROM/* gap */#t", 4));
            assertEquals(List.of("#{id}"), SqlParser.tokenize("\t#{id}"));
        }

        // The backward hash-identifier walk consumed a dot-qualifier without re-checking the lower bound, so a
        // leading '.' drove the index to -1 and threw StringIndexOutOfBoundsException out of parse()/nextToken()
        // and everything layered on them (ParsedSql.parse, Filters.expr).
        @Test
        void testLeadingDotBeforeHashIdentifierDoesNotThrow() {
            for (final String sql : new String[] { ".a, #t", ".a,#a", ".dbo.t1, #tmp", ".t1.a, #t2", ".'a', #t", ".a, ##t" }) {
                assertNotNull(SqlParser.tokenize(sql), sql);
                assertNotNull(SqlParser.nextToken(sql, 3), sql);
                assertNotNull(ParsedSql.parse(sql), sql);
            }

            // The anchored form is unaffected.
            assertTrue(SqlParser.tokenize("SELECT * FROM .a, #t").contains("SELECT"));
        }

        @Test
        void testLongTemporaryTableListsRetainEveryIdentifier() {
            final int count = 6000;
            final String sql = "SELECT * FROM " + "#t,##u,".repeat(count) + "#last WHERE id = :id";
            final List<String> tokens = SqlParser.tokenize(sql);

            assertEquals(count, tokens.stream().filter("#t"::equals).count());
            assertEquals(count, tokens.stream().filter("##u"::equals).count());
            assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE"));
            assertEquals("SELECT * FROM " + "#t,##u,".repeat(count) + "#last WHERE id = ?", ParsedSql.parse(sql).parameterizedSql());
        }

        @Test
        void testSubscriptsAfterUnicodeIdentifiersAndMybatisBindings() {
            for (final String root : List.of("cafe\u0301", "col" + Character.toString(0x10400), "#{items}")) {
                final String first = root + "['x]y', 1]";
                final String chained = "['z]w', 2]";
                final String sql = "SELECT " + first + " /* gap */ " + chained + " FROM t";
                assertEquals(List.of("SELECT", " ", first, " ", chained, " ", "FROM", " ", "t"), SqlParser.tokenize(sql), sql);
                assertEquals(first, SqlParser.nextToken(sql, 7), sql);
                assertEquals(sql.indexOf(chained), SqlParser.indexOfToken(sql, chained), sql);
                final SqlParser.TokenCursor cursor = SqlParser.cursor(sql);
                for (final String token : List.of("SELECT", first, chained, "FROM", "t")) {
                    assertTrue(cursor.next(), sql);
                    assertEquals(token, cursor.token(), sql);
                }
                assertFalse(cursor.next(), sql);
            }
        }

        @Test
        void testSubscriptTokenBoundsIgnoreCommentDelimiters() {
            for (final String expression : List.of("ARRAY[1 /* ] :ghost */ , :id]", "ARRAY[1 /* [ ' */ , :id]", "ARRAY[1 -- ] ' :ghost\n, :id]",
                    "ARRAY[1 -- [ :ghost\r\n, :id]")) {
                final String sql = "SELECT " + expression + " FROM t";
                assertEquals(List.of("SELECT", " ", expression, " ", "FROM", " ", "t"), SqlParser.tokenize(sql), sql);
                assertEquals(expression, SqlParser.nextToken(sql, 7), sql);
                assertEquals(7 + expression.length(), SqlParser.nextTokenEndIndex(sql, 7), sql);
                assertEquals(sql.indexOf("FROM"), SqlParser.indexOfToken(sql, "FROM"), sql);
                assertEquals(-1, SqlParser.indexOfToken(sql, ":ghost"), sql);
            }
        }

        @Test
        void testSubscriptTokenBoundsIgnoreDollarQuotedBrackets() {
            final String next = "['x]y', :id]";
            for (final String expression : List.of("ARRAY[[$$a]  b$$, firstName], [$$c]d$$, lastName]]",
                    "ARRAY[[$test$a]  b$test$, firstName], [$test$c]d$test$, lastName]]", "ARRAY[[$$a[b$$, firstName], [$$c[d$$, lastName]]", "arr[$$a [b$$]",
                    "arr[$tag$] -- ' /* [ FROM $tag$]", "arr[unquoted$$]", "arr[$missing$]")) {
                final String sql = "SELECT " + expression + next + " FROM t";
                assertEquals(List.of("SELECT", " ", expression, next, " ", "FROM", " ", "t"), SqlParser.tokenize(sql), sql);
                assertEquals(expression, SqlParser.nextToken(sql, 7), sql);
                assertEquals(7 + expression.length(), SqlParser.nextTokenEndIndex(sql, 7), sql);
                assertEquals(sql.lastIndexOf("FROM"), SqlParser.indexOfToken(sql, "FROM"), sql);
                assertEquals(sql.indexOf(next), SqlParser.indexOfToken(sql, next), sql);
                assertNextTokenConsistency(sql);
            }
        }

        @Test
        void testTokenByTokenScanMatchesTokenizeForStandaloneBrackets() {
            for (final String sql : List.of("SELECT [a] [b]]c], x[1] [2 /* ] */], [q] [:id /* ] */] FROM [t]",
                    "SELECT x[1] -- c\n[1 /* ] :ghost */], [a]]b] [c]\n, x[1]\n[2] FROM t", "SELECT [a x[1] [b /* ] */] FROM t",
                    "SELECT x[1] /* gap */ [2 -- ]\n], a / [b] FROM t", "SELECT [c1] [a1],\n[c2] [a2] # c\n[c3] FROM t")) {
                final List<String> expected = SqlParser.tokenize(sql).stream().filter(token -> !token.isBlank()).toList();
                final List<String> actual = new java.util.ArrayList<>();

                for (int index = 0; index < sql.length();) {
                    final int end = SqlParser.nextTokenEndIndex(sql, index);
                    final String token = SqlParser.nextToken(sql, index);

                    if (token.isEmpty()) {
                        break;
                    }

                    actual.add(token);
                    index = end;
                }

                assertEquals(expected, actual, sql);
            }
        }

        @Test
        void testHashContextAnchorBoundaryAfterHashTempTableAndUnicodeSpaceBeforeBracket() {
            final String tempNamedFrom = "FROM #from #note\nWHERE 1=1";
            assertEquals(tempNamedFrom.indexOf("#from"), SqlParser.indexOfToken(tempNamedFrom, "#from"));
            assertEquals(-1, SqlParser.indexOfToken(tempNamedFrom, "#note"));
            assertEquals(tempNamedFrom.indexOf("WHERE"), SqlParser.indexOfToken(tempNamedFrom, "WHERE"));

            final String selectFromTemp = "SELECT * FROM #from #note\nWHERE 1=1";
            assertEquals(selectFromTemp.indexOf("#from"), SqlParser.indexOfToken(selectFromTemp, "#from"));
            assertEquals(-1, SqlParser.indexOfToken(selectFromTemp, "#note"));

            // previousNonWhitespaceIndex skips U+3000 so the preceding comment/dot keeps [:a/*] a bracket-quoted identifier.
            final String unicodeSpaceBracket = "SELECT t. /* c */\u3000[:a/*] FROM t";
            assertEquals(unicodeSpaceBracket.indexOf("FROM"), SqlParser.indexOfToken(unicodeSpaceBracket, "FROM"));
            assertTrue(SqlParser.tokenize(unicodeSpaceBracket).contains("FROM"));
            final String unicodeSpaceNoComment = "SELECT t.\u3000[:a/*] FROM t";
            assertEquals(unicodeSpaceNoComment.indexOf("FROM"), SqlParser.indexOfToken(unicodeSpaceNoComment, "FROM"));
        }

        @Test
        void testIndexOfTempTableAfterApplyWithColumnAliases() {
            // CROSS APPLY / OUTER APPLY with alias column lists still recognize a trailing #temp table.
            final String crossApplyTemp = "SELECT * FROM t CROSS APPLY (SELECT 1) AS x(a), #t2";
            assertEquals(crossApplyTemp.indexOf("#t2"), SqlParser.indexOfToken(crossApplyTemp, "#t2"));
            final String outerApplyTemp = "SELECT * FROM t OUTER APPLY fn(t.id) AS x(a), #t2";
            assertEquals(outerApplyTemp.indexOf("#t2"), SqlParser.indexOfToken(outerApplyTemp, "#t2"));
        }

        @Test
        void testIndexOfTempTableAfterHashInSubscript() {
            // Subscripts containing '#' operators must not corrupt subsequent #temp tokenization in HashScanMemo.
            final String subscriptHash = "SELECT arr[a # b] FROM #temp";
            assertEquals(subscriptHash.indexOf("#temp"), SqlParser.indexOfToken(subscriptHash, "#temp"));
        }

        @Test
        void testIndexOfToken_HashCommentAfterMismatchedToken() {
            String sql = "value# hidden\nWHERE id = 1";

            assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE", 0, false));
        }

        @Test
        void testIndexOfToken_HashPrefixedIdentifier() {
            String sql = "SELECT * FROM #temp_users WHERE id = 1";

            assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE", 0, false));
        }

        @Test
        void testIndexOfTokenAfterQualifiedAndParameterKeywords() {
            // Dot-qualified columns and colon-prefixed parameters/casts do not promote trailing '#comment' to an identifier.
            assertEquals(-1, SqlParser.indexOfToken("SELECT t.from #note\nFROM t", "#note"));
            assertEquals(-1, SqlParser.indexOfToken("SELECT :update #filter\nFROM t", "#filter"));
            assertEquals(-1, SqlParser.indexOfToken("SELECT x::table #note\nFROM t", "#note"));
        }

        @Test
        void testIndexOfTokenKeepsHashCommentAfterACompleteOperator() {
            // multi-char operators like "@?" before "#" must not suppress "#" line comment via overlapping "?#".
            final String atQuestionHash = "SELECT a @?# )\n FROM (SELECT 1) t, #t2";
            assertEquals(atQuestionHash.indexOf("#t2"), SqlParser.indexOfToken(atQuestionHash, "#t2"));
        }

        @Test
        void testIndexOfTokenLongCompositeWithHashOrBracketComponentsIsLinear() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertEquals(-1, SqlParser.indexOfToken("SELECT * FROM t WHERE a = 1 AND [x] = #y", "FROM #t ".repeat(16000) + "x"));
                assertEquals(-1, SqlParser.indexOfToken("SELECT * FROM t WHERE a = 1 AND [x] = #y", "[a] ".repeat(16000) + "x"));
            });
        }

        @Test
        void testInsertRowSourcesDoNotTurnHashCommentsIntoIdentifiers() {
            for (final String rowSource : List.of("SELECT", "SELECT DISTINCT", "VALUES", "VALUE")) {
                final String sql = "INSERT INTO t(a) " + rowSource + " (1), #row\n(:id)";
                final ParsedSql parsed = ParsedSql.parse(sql);

                assertEquals(List.of("id"), parsed.namedParameters(), sql);
                // A '#' line after SQL is kept as written with its line break, so MySQL still reads a comment there.
                assertTrue(parsed.parameterizedSql().endsWith("(1), #row\n(?)"), sql);
                assertEquals(-1, SqlParser.indexOfToken(sql, "#row"), sql);
            }

            final String aliased = "INSERT INTO t(a) SELECT (1) value, #row\n:id";
            assertEquals(List.of("id"), ParsedSql.parse(aliased).namedParameters());
            assertTrue(ParsedSql.parse(aliased).parameterizedSql().endsWith("value, #row\n?"));
            assertFalse(SqlParser.tokenize(aliased).contains("#row"));
        }

        @Test
        void testLongCompositeSearchPreservesQuotedComponentsAndHashContext() {
            final String target = "[first name] + ".repeat(5) + "[last name]";
            final String prefix = "SELECT '" + target + "' /* " + target + " */ ";
            final String sql = prefix + "[first name] /* gap */ + ".repeat(5) + "[last name] FROM t";
            assertEquals(prefix.length(), SqlParser.indexOfToken(sql, target, 0, true));
            assertEquals(prefix.length(), SqlParser.indexOfToken(sql, target, prefix.indexOf("/*") + 1, false));
            assertEquals(-1, SqlParser.indexOfToken(sql, target, prefix.length() + 1, false));

            final String tables = "SELECT * FROM ignored WHERE x = 1; SELECT * FROM #a, #b, [table c] c, ##d WHERE x = 1";
            final String tableTarget = "FROM #a , #b , [table c] c , ##d WHERE x = 1";
            assertEquals(tables.indexOf("FROM #a"), SqlParser.indexOfToken(tables, tableTarget));
            assertEquals(-1, SqlParser.indexOfToken(tables, tableTarget, tables.indexOf("#a")));
        }

        @Test
        void testChainedAndMarkerLedSubscriptCommentBounds() {
            for (final String prefix : List.of("x[1]", "x[1] /* between */ ", "")) {
                final String group = "[:id /* ] :ghost */]";
                final String sql = "SELECT " + prefix + group + " FROM t";
                final int start = sql.indexOf(group);
                assertEquals(group, SqlParser.nextToken(sql, start), sql);
                assertEquals(start + group.length(), SqlParser.nextTokenEndIndex(sql, start), sql);
                assertEquals(sql.indexOf("FROM"), SqlParser.indexOfToken(sql, "FROM"), sql);
            }
            assertEquals(List.of("[q]", "[?]", "['a', ?]"), SqlParser.tokenize("[q][?]['a', ?]"));
            assertEquals("[text /* ]", SqlParser.nextToken("[text /* ] rest", 0));
        }

        @Test
        void testTokenByTokenScanOfBracketQuotedIdentifierListsIsLinear() {
            // Each public nextToken call starts with a fresh lexical memo. Classifying a standalone bracket
            // must not rescan the SQL prefix, or iterating the tokens of a bracket-heavy list is quadratic.
            final StringBuilder sb = new StringBuilder("SELECT ");

            for (int i = 0; i < 20000; i++) {
                sb.append(i == 0 ? "" : ",\n").append("[c").append(i).append("] [a").append(i).append(']');
            }

            final String sql = sb.append(" FROM [t]").toString();

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                int count = 0;

                for (int index = 0; index < sql.length();) {
                    final int end = SqlParser.nextTokenEndIndex(sql, index);

                    if (end <= index) {
                        break;
                    }

                    count++;
                    index = end;
                }

                assertEquals(60002, count);
            });
        }

        @Test
        void testHashTempTable_afterMultiLineLiteralContainingCommentLikeLine() {
            // Regression (2026-09-19): the backward line-comment scan started at the current line with
            // a fresh quote state, so a '#' or '--' that merely began a later line of a multi-line
            // string literal, bracket identifier or block comment was taken as a comment opener and
            // the following "FROM #tmp" lost its temp table.
            assertTrue(SqlParser.tokenize("SELECT 'multi\n# line' FROM\n#tmp").contains("#tmp"));
            assertTrue(SqlParser.tokenize("SELECT 'multi\n-- line' FROM\n#tmp").contains("#tmp"));
            assertTrue(SqlParser.tokenize("SELECT 'a\n# b' FROM #tmp").contains("#tmp"));
            assertTrue(SqlParser.tokenize("SELECT \"q\n--r\" FROM #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT `a\n#b` FROM #t").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT [a\n# b] FROM #tmp").contains("#tmp"));
            assertTrue(SqlParser.tokenize("SELECT 1 /* x\n# y */ FROM #tmp").contains("#tmp"));
            assertTrue(SqlParser.tokenize("FROM [x\n]] #q] , #t2").contains("#t2"));
            assertEquals("#tmp", SqlParser.nextToken("SELECT 'multi\n# line' FROM\n#tmp", 26));
            assertEquals(27, SqlParser.indexOfToken("SELECT 'multi\n# line' FROM\n#tmp", "#tmp"));

            // Controls: a real comment before the hash still wins, and a comment-looking literal on the
            // same line never mattered.
            assertTrue(SqlParser.tokenize("SELECT '# line' FROM\n#tmp").contains("#tmp"));
            assertFalse(SqlParser.tokenize("SELECT a FROM t -- c\n#x").contains("#x"));
            assertTrue(SqlParser.tokenize("SELECT 'multi\nline' FROM\n#tmp").contains("#tmp"));
        }

        @Test
        void testQualifiedTableBeforeTempTablePreservesRestOfStatement() {
            for (final String table : List.of("db..t", "dbo . t", "[db] . /* schema */ . [t] AS a", "dbo. -- schema\n t a", "db..t WITH (NOLOCK)")) {
                final String sql = "SELECT * FROM " + table + ", #tmp WHERE id = :id";
                assertTrue(SqlParser.tokenize(sql).contains("#tmp"), sql);
                assertEquals(sql.indexOf("#tmp"), SqlParser.indexOfToken(sql, "#tmp"), sql);
                assertEquals("#tmp", SqlParser.nextToken(sql, sql.indexOf("#tmp")), sql);
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
                assertTrue(parsed.parameterizedSql().endsWith(", #tmp WHERE id = ?"), sql);
            }

            final String comment = "SELECT dbo . t, #note\n:id FROM items";
            assertFalse(SqlParser.tokenize(comment).contains("#note"));
            assertEquals(List.of("id"), ParsedSql.parse(comment).namedParameters());
        }
    }

    @Nested
    class NextToken {
        @Test
        void testParseAndNextToken_bracketIdentifierEndingInBackslashCloses() {
            // SQL Server [bracket] identifiers do not honor backslash escaping (only ]] doubles a bracket), so a
            // bracket ending in a lone backslash must still close and not swallow the rest of the statement.
            // Regression across all four tokenizer scanners (parse / nextToken / nextTokenEndIndex / indexOfToken).
            final String sql = "SELECT [a\\] FROM t"; // the identifier is [a\]
            final List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("[a\\]"));
            assertTrue(tokens.contains("FROM"));
            assertTrue(tokens.contains("t"));
            assertEquals("[a\\]", SqlParser.nextToken(sql, "SELECT".length()));
            assertEquals(sql.indexOf("[a\\]") + "[a\\]".length(), SqlParser.nextTokenEndIndex(sql, "SELECT".length()));
            assertEquals(sql.indexOf("FROM"), SqlParser.indexOfToken(sql, "FROM", 0, false));

            // A Windows-path-like identifier that ends in a backslash likewise closes cleanly.
            final String pathSql = "SELECT [C:\\path\\] FROM t"; // the identifier is [C:\path\]
            assertTrue(SqlParser.tokenize(pathSql).contains("[C:\\path\\]"));
            assertEquals(pathSql.indexOf("FROM"), SqlParser.indexOfToken(pathSql, "FROM", 0, false));
        }

        @Test
        void testParseAndNextToken_bracketQuotedIdentifierIsSingleToken() {
            final String sql = "SELECT [a]]b], [--] FROM [table]";
            final List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("[a]]b]"));
            assertTrue(tokens.contains("[--]"));
            assertEquals("[a]]b]", SqlParser.nextToken(sql, "SELECT".length()));
            assertEquals(sql.indexOf("[a]]b]") + "[a]]b]".length(), SqlParser.nextTokenEndIndex(sql, "SELECT".length()));
            assertEquals(sql.indexOf("FROM"), SqlParser.indexOfToken(sql, "FROM", 0, false));
        }

        @Test
        void testNextToken() {
            String sql = "SELECT * FROM users";
            String token = SqlParser.nextToken(sql, 7);
            assertNotNull(token);
            assertEquals("*", token);
        }

        @Test
        void testNextToken_BlockCommentAfterToken() {
            String sql = "value/* hidden */other";

            assertEquals("value", SqlParser.nextToken(sql, 0));
        }

        @Test
        void testNextToken_DashCommentAfterToken() {
            String sql = "value-- hidden\nother";

            assertEquals("value", SqlParser.nextToken(sql, 0));
        }

        @Test
        void testNextToken_HashCommentAfterToken() {
            String sql = "value# hidden\nother";

            assertEquals("value", SqlParser.nextToken(sql, 0));
        }

        @Test
        void testNextToken_HashPrefixedIdentifier() {
            String sql = "FROM #temp_users";

            assertEquals("#temp_users", SqlParser.nextToken(sql, 4));
        }

        @Test
        void testNextToken_hashPrefixedIdentifierAfterComments() {
            assertEquals("#tmp", SqlParser.nextToken("FROM /* temp */ #tmp", "FROM".length()));
            assertEquals("#tmp", SqlParser.nextToken("FROM/* temp */#tmp", "FROM".length()));
            assertEquals("#tmp", SqlParser.nextToken("FROM -- temp\n#tmp", "FROM".length()));
        }

        @Test
        void testNextToken_LeadingNewlineWhitespace() {
            String sql = " \n\tvalue";

            assertEquals("value", SqlParser.nextToken(sql, 0));
        }

        // ----------------------------------------------------------------------------------------------
        // nextToken / nextTokenEndIndex -- MyBatis #{...} stays one token
        // ----------------------------------------------------------------------------------------------

        @Test
        void testNextToken_myBatisMarkerIsOneToken() {
            assertEquals("#{userId}", SqlParser.nextToken("WHERE id = #{userId}", 10));
            assertNextTokenConsistency("a #{x} b");
            assertNextTokenConsistency("SELECT #{p} FROM #tmp WHERE c #>> d");
        }

        @Test
        void testNextToken_QuotedTokenWithBackslashEscape() {
            String sql = "SELECT 'John\\'s' FROM users";

            assertEquals("'John\\'s'", SqlParser.nextToken(sql, 6));
        }

        @Test
        void testNextToken_SkipsBlockComment() {
            String sql = "SELECT /* hidden */ name FROM users";

            assertEquals("name", SqlParser.nextToken(sql, 6));
        }

        @Test
        void testNextToken_skipsBlockCommentWithSlashBody() {
            assertEquals("name", SqlParser.nextToken("/*/x*/ name", 0));
        }

        @Test
        void testNextToken_SkipsDashCommentAtStart() {
            String sql = "-- hidden\nvalue";

            assertEquals("value", SqlParser.nextToken(sql, 0));
        }

        @Test
        void testNextToken_SkipsHashCommentAtStart() {
            String sql = "# hidden\nvalue";

            assertEquals("value", SqlParser.nextToken(sql, 0));
        }

        @Test
        void testNextTokenAtEnd() {
            String sql = "SELECT * FROM users";
            String token = SqlParser.nextToken(sql, sql.length() - 1);
            assertNotNull(token);
        }

        @Test
        void testNextTokenBackslashEscapedQuoteThenClosingQuote() {
            // nextToken must return the whole terminated literal '...\'' and stop at it.
            String sql = "'a\\'' rest";
            assertEquals("'a\\''", SqlParser.nextToken(sql, 0));
        }

        @Test
        void testNextTokenEmptyString() {
            String sql = "SELECT *";
            String token = SqlParser.nextToken(sql, sql.length());
            assertEquals("", token);
        }

        @Test
        void testNextTokenExample() {
            String sql = "SELECT   name,   age FROM users";
            String token1 = SqlParser.nextToken(sql, 6);
            assertEquals("name", token1);
            String token2 = SqlParser.nextToken(sql, 13);
            assertEquals(",", token2);
            String token3 = SqlParser.nextToken(sql, 14);
            assertEquals("age", token3);
        }

        @Test
        void testNextTokenOperators() {
            String sql = "WHERE a >= b AND c != d";

            assertEquals("a", SqlParser.nextToken(sql, 5));
            assertEquals(">=", SqlParser.nextToken(sql, 7));
            assertEquals("b", SqlParser.nextToken(sql, 10));
            assertEquals("AND", SqlParser.nextToken(sql, 12));
            assertEquals("!=", SqlParser.nextToken(sql, 19));
        }

        @Test
        void testNextTokenQuoted() {
            String sql = "SELECT 'quoted string' FROM table";

            // Test getting quoted string
            assertEquals("'quoted string'", SqlParser.nextToken(sql, 6));

            // Test with double quotes
            sql = "SELECT \"quoted string\" FROM table";
            assertEquals("\"quoted string\"", SqlParser.nextToken(sql, 6));

            // Test SQL-standard escaped quote by doubling delimiter
            sql = "SELECT 'it''s done' FROM table";
            assertEquals("'it''s done'", SqlParser.nextToken(sql, 6));
        }

        @Test
        void testNextTokenSkipsWhitespace() {
            String sql = "SELECT    *    FROM users";
            String token = SqlParser.nextToken(sql, 6);
            assertNotNull(token);
            assertEquals("*", token);
        }

        @Test
        void testNextTokenWithNegativeFromIndex() {
            String sql = "SELECT * FROM users";
            String token = SqlParser.nextToken(sql, -3);
            assertEquals("SELECT", token);
        }

        @Test
        void testNextTokenWithOperator() {
            String sql = "WHERE age >= 18";
            String token = SqlParser.nextToken(sql, 10);
            assertNotNull(token);
            assertTrue(token.equals(">=") || token.equals("18"));
        }
    }

    @Nested
    class NextTokenEndIndex {
        // ----------------------------------------------------------------------------------------------
        // nextTokenEndIndex(String, int)
        // ----------------------------------------------------------------------------------------------

        @Test
        void testNextTokenEndIndex_javadocExample() {
            String sql = "SELECT   name,   age FROM users";

            assertEquals(13, SqlParser.nextTokenEndIndex(sql, 6)); // just past "name"
            assertEquals(14, SqlParser.nextTokenEndIndex(sql, 13)); // just past ","
            assertEquals(20, SqlParser.nextTokenEndIndex(sql, 14)); // just past "age"
        }

        @Test
        void testNextTokenEndIndex_multiCharOperator() {
            String sql = "a >= b";
            int end = SqlParser.nextTokenEndIndex(sql, 1); // scanning from the space before ">="

            assertEquals(sql.indexOf(">=") + 2, end);
        }

        @Test
        void testNextTokenEndIndex_negativeFromIndexTreatedAsZero() {
            String sql = "SELECT * FROM users";

            assertEquals("SELECT".length(), SqlParser.nextTokenEndIndex(sql, -5));
        }

        @Test
        void testNextTokenEndIndex_noFurtherTokenReturnsLength() {
            String sql = "SELECT   ";

            assertEquals(sql.length(), SqlParser.nextTokenEndIndex(sql, 6));
        }

        @Test
        void testNextTokenEndIndex_onlyCommentRemainsReturnsLength() {
            String sql = "x -- trailing comment";

            // After "x" only whitespace + a line comment remain.
            assertEquals(sql.length(), SqlParser.nextTokenEndIndex(sql, 1));
        }

        @Test
        void testNextTokenEndIndex_quotedToken() {
            String sql = "SELECT 'a b' FROM t";
            int end = SqlParser.nextTokenEndIndex(sql, 6);

            assertEquals(sql.indexOf("'a b'") + "'a b'".length(), end);
            assertEquals("'a b'", sql.substring(end - "'a b'".length(), end));
        }

        @Test
        void testNextTokenEndIndex_skipsBlockCommentWithSlashBody() {
            final String sql = "/*/x*/ name";

            assertEquals(sql.indexOf("name") + "name".length(), SqlParser.nextTokenEndIndex(sql, 0));
        }

        @Test
        void testNextTokenEndIndex_skipsLeadingBlockComment() {
            String sql = "SELECT /* hidden */ name FROM users";
            int end = SqlParser.nextTokenEndIndex(sql, 6);

            assertEquals(sql.indexOf("name") + "name".length(), end);
        }

        @Test
        void testNextTokenEndIndex_consistentWithNextToken() {
            assertNextTokenConsistency("SELECT   name,   age FROM users");
            assertNextTokenConsistency("WHERE a >= b AND c != d");
            assertNextTokenConsistency("SELECT 'a b', \"q\" FROM t -- tail\n");
            assertNextTokenConsistency("SELECT [a]]b], [--] FROM [t]");
            assertNextTokenConsistency("SELECT /* c */ x FROM #tmp");
            assertNextTokenConsistency("a||b->>c");
            assertNextTokenConsistency("");
            assertNextTokenConsistency("   ");
        }
    }

    @Nested
    class TokenNavigationConsistency {
        @Test
        void testOperatorFamiliesPreserveCommentBoundaries() {
            final SqlParser.Tokenizer tokenizer = SqlParser
                    .tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("x-").withSeparator("x/").withSeparator("π/").withSeparator("||/").build());

            // ASCII letters can begin configured operators too; Unicode families use the same boundary rule.
            for (final String sql : new String[] { "x--ignored\nz", "x/*ignored*/z", "π/*ignored*/z" }) {
                final String first = sql.substring(0, 1);
                assertEquals(first, tokenizer.nextToken(sql, 0), sql);
                assertEquals(1, tokenizer.nextTokenEndIndex(sql, 0), sql);
                assertEquals(java.util.List.of(first, " ", "z"), tokenizer.tokenize(sql), sql);
                assertEquals(sql.lastIndexOf('z'), tokenizer.indexOfToken(sql, "z"), sql);
            }

            // A rejected longest candidate must still fall back to a shorter valid operator.
            assertEquals("||", tokenizer.nextToken("||/*ignored*/z", 0));
            assertEquals(2, tokenizer.nextTokenEndIndex("||/*ignored*/z", 0));
            assertEquals(java.util.List.of("x-", "z"), tokenizer.tokenize("x-z"));
            assertEquals(java.util.List.of("x/", "z"), tokenizer.tokenize("x/z"));
            assertEquals(java.util.List.of("π/", "z"), tokenizer.tokenize("π/z"));
        }

        @Test
        void testCommaContextMemoPreservesAliasesQuotesCommentsAndSeparateClauses() {
            final String sql = "SELECT * FROM #first a, dbo.[second] AS b, fn(1, 2) c, /* gap */ ##last d WHERE value IN (1, # comment\n2)";

            assertEquals(List.of("SELECT", " ", "*", " ", "FROM", " ", "#first", " ", "a", ",", " ", "dbo.[second]", " ", "AS", " ", "b", ",", " ", "fn", "(",
                    "1", ",", " ", "2", ")", " ", "c", ",", " ", "##last", " ", "d", " ", "WHERE", " ", "value", " ", "IN", " ", "(", "1", ",", " ", "2", ")"),
                    SqlParser.tokenize(sql));
            assertEquals(-1, SqlParser.indexOfToken(sql, "comment"));

            final String independentLists = "SELECT a, # ignored\nb FROM #first, ##second WHERE c IN (1, # ignored too\n2)";
            final IntPredicate matcher = SqlParser.hashPrefixedIdentifierMatcher(independentLists, SqlParser.defaultTokenizerConfig());

            // Visit the later entries first as well: cached comma anchors must not depend on tokenization order.
            assertTrue(matcher.test(independentLists.indexOf("##second")));
            assertFalse(matcher.test(independentLists.indexOf("# ignored too")));
            assertTrue(matcher.test(independentLists.indexOf("#first")));
            assertFalse(matcher.test(independentLists.indexOf("# ignored")));
        }

        @Test
        void testDenseOperatorTokenStreamsKeepEverySourceToken() {
            for (final int bindings : new int[] { 256, 1024, 4096, 8192 }) {
                final String sql = "SELECT " + "?||".repeat(bindings - 1) + "? FROM t";
                final List<String> tokens = SqlParser.tokenize(sql);
                // A compact ?|| token carries a binding followed by concatenation. Growing the
                // token list must preserve both its source text and every eventual binding.
                assertEquals(bindings + 6, tokens.size());
                assertEquals(sql, String.join("", tokens));
                assertEquals(bindings, ParsedSql.parse(sql).parameterCount());
                assertEquals(sql.indexOf("FROM"), SqlParser.indexOfToken(sql, "FROM"));
            }
        }

        @Test
        void testRangeTokenizationKeepsLargeQuotedValuesAndUnclosedComments() {
            final String quoted = "'" + "汉字 and text ".repeat(2048) + "''end'";
            final String sql = "SELECT " + quoted + ", x";
            assertEquals(List.of("SELECT", " ", quoted, ",", " ", "x"), SqlParser.tokenize(sql));
            assertEquals(quoted, SqlParser.nextToken(sql, 6));
            assertEquals(7 + quoted.length(), SqlParser.nextTokenEndIndex(sql, 6));
            assertEquals(7, SqlParser.indexOfToken(sql, quoted));
            assertEquals(List.of("SELECT", " ", "x", " ", "/* unfinished"), SqlParser.tokenize("-- Keep comments\nSELECT x /* unfinished"));
            assertEquals(List.of("SELECT", " ", "x", " "), SqlParser.tokenize("SELECT x /* unfinished"));
        }

        @Test
        void testTokenize_placeholderGluedToLineComment_isPlaceholderThenComment() {
            // "?--" is the placeholder followed by a "--" line comment, not the operator "?-" and a stray "-":
            // an operator name never contains "--" or "/*", so the comment must still be recognized (and dropped).
            final String sql = "SELECT * FROM t WHERE id = ?-- the id\nAND name = ?";
            final List<String> tokens = SqlParser.tokenize(sql);

            assertEquals(2, java.util.Collections.frequency(tokens, "?"), tokens.toString());
            assertFalse(tokens.contains("?-"), tokens.toString());
            assertFalse(tokens.contains("the"), tokens.toString());
            assertTrue(tokens.contains("AND"), tokens.toString());

            // the same rule for a block comment glued to an operator ending in '/'
            final List<String> block = SqlParser.tokenize("SELECT a ||/* c */ b FROM t");
            assertTrue(block.contains("||"), block.toString());
            assertFalse(block.contains("||/"), block.toString());
            assertFalse(block.contains("c"), block.toString());

            // a genuine "?-" operator followed by something other than '-' is untouched
            assertTrue(SqlParser.tokenize("SELECT ?- ?:: line FROM t").contains("?-"));

            // the skip must not apply at end of input, where no comment can follow
            assertTrue(SqlParser.tokenize("SELECT ?-").contains("?-"));
            assertTrue(SqlParser.tokenize("SELECT a||/").contains("||/"));

            // the public token APIs move with the tokenizer
            final String glued = "SELECT ?-- x\nAND 1";
            assertEquals(7, SqlParser.indexOfToken(glued, "?", 0, true));
            assertEquals(-1, SqlParser.indexOfToken(glued, "?-", 0, true));
            assertEquals("?", SqlParser.nextToken(glued, 7));
            assertEquals(8, SqlParser.nextTokenEndIndex(glued, 7));

            // "#--c" is a MySQL hash comment, not the "#-" operator followed by "-c"
            final List<String> hash = SqlParser.tokenize("SELECT a#--c\nFROM t");
            assertFalse(hash.contains("#-"), hash.toString());
            assertFalse(hash.contains("c"), hash.toString());
            assertTrue(hash.contains("FROM"), hash.toString());
        }

        @Test
        void testTokenMethods_nullInputsThrow() {
            assertThrows(IllegalArgumentException.class, () -> SqlParser.tokenize(null));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.indexOfToken(null, "SELECT"));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.indexOfToken("SELECT 1", null));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.indexOfToken(null, "SELECT", 0));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.indexOfToken("SELECT 1", null, 0));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.indexOfToken(null, "SELECT", 0, true));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.indexOfToken("SELECT 1", null, 0, true));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.nextToken(null, 0));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.nextTokenEndIndex(null, 0));
        }

        @Test
        void testEarlyTokenSearchKeepsLazyContextAndOutOfRangeSemantics() {
            final String sql = "SELECT '" + "x".repeat(1_048_576) + "' FROM #first, ##second WHERE value = 1";
            assertEquals(0, SqlParser.indexOfToken(sql, "SELECT"));
            assertEquals(0, SqlParser.indexOfToken(sql, "SELECT", -1));
            assertEquals(sql.indexOf("##second"), SqlParser.indexOfToken(sql, "##second"));
            assertEquals(-1, SqlParser.indexOfToken(sql, "SELECT", sql.length()));
            assertEquals(-1, SqlParser.indexOfToken(sql, "SELECT", Integer.MAX_VALUE));
            assertEquals(-1, SqlParser.indexOfToken("", "SELECT", -1));

            final String bracketed = "SELECT [not FROM] x FROM #first, [another] a, ##second";
            assertEquals(bracketed.indexOf("FROM #first"), SqlParser.indexOfToken(bracketed, "FROM", bracketed.indexOf("not FROM")));
            assertEquals(bracketed.indexOf("##second"), SqlParser.indexOfToken(bracketed, "##second"));

            // Suspension before a contextual bracket preserves both no-token-yet and an existing
            // token prefix, at source index zero and after earlier tokens. A long prefix is resumed.
            for (final String word : List.of("[first name]", "x[1]", "x".repeat(65_536) + "[1]")) {
                assertEquals(0, SqlParser.indexOfToken(word + " FROM t", word));
                assertEquals(7, SqlParser.indexOfToken("SELECT " + word + " FROM t", word));
            }
            assertEquals(7, SqlParser.indexOfToken("SELECT a#ignored\nFROM #first", "a"));
            assertEquals(22, SqlParser.indexOfToken("SELECT a#ignored\nFROM #first", "#first"));
        }

        @Test
        void testRangeScannersConsumeLineTerminatorsAndHandleEmptyTails() {
            for (final String newline : List.of("\n", "\r", "\r\n")) {
                final String sql = "/*/ body */ -- ignored" + newline + "word/* tail */ -- done";
                assertEquals("word", SqlParser.nextToken(sql, -4), sql);
                final int end = sql.indexOf("word") + 4;
                assertEquals(end, SqlParser.nextTokenEndIndex(sql, -4), sql);
                assertEquals("", SqlParser.nextToken(sql, end), sql);
                assertEquals(sql.length(), SqlParser.nextTokenEndIndex(sql, end), sql);
                assertEquals("", SqlParser.nextToken(sql, sql.length() + 10), sql);
                assertEquals(sql.length(), SqlParser.nextTokenEndIndex(sql, sql.length() + 10), sql);
            }
            final SqlParser.Tokenizer tokenizer = SqlParser
                    .tokenizer(SqlParser.TokenizerConfig.builder().withoutSeparator('\r').withoutSeparator('\n').build());
            final String sql = "--ignored\r\nword";
            // Extraction consumes the comment's line terminator (including CRLF); tokenize reprocesses it. A custom
            // configuration that removes newlines makes this existing distinction observable.
            assertEquals(List.of("\r\nword"), tokenizer.tokenize(sql));
            assertEquals("word", tokenizer.nextToken(sql, 0));
            assertEquals(sql.length(), tokenizer.nextTokenEndIndex(sql, 0));
            assertEquals(sql.indexOf("word"), tokenizer.indexOfToken(sql, "word", 0, true));
            assertEquals(sql.indexOf("word"), tokenizer.indexOfToken(sql, "\nword", 0, true));
        }

        @Test
        void testRangeScannersPreservePrefixedQuotesAndArbitrarySearchOffsets() {
            for (final String quoted : List.of("N'it''s'", "E'it\\'s'", "\"a.b\"", "[a]]b]",
                    "prefix" + (char) 96 + "a" + (char) 96 + (char) 96 + "b" + (char) 96, "'unterminated")) {
                final boolean unterminated = quoted.equals("'unterminated");
                final String sql = "/* lead */ " + quoted + (unterminated ? "" : "tail /* gap */ WHERE x = 1");
                final int start = sql.indexOf(quoted);
                assertEquals(quoted, SqlParser.nextToken(sql, 0), sql);
                assertEquals(start + quoted.length(), SqlParser.nextTokenEndIndex(sql, 0), sql);
                assertEquals(start, SqlParser.indexOfToken(sql, quoted, 0, true), sql);
                // A public search offset inside a quote is a lower bound, never a new lexical origin.
                assertEquals(-1, SqlParser.indexOfToken(sql, quoted, start + 1, true), sql);
                if (!unterminated) {
                    assertEquals("tail", SqlParser.nextToken(sql, start + quoted.length()), sql);
                    assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE", start + 1, false), sql);
                }
            }
        }
    }

    @Nested
    class ScannerBoundaries {
        @Test
        void testQuotedListElementsPreserveHashTableNamesAfterEscapedQuotes() {
            for (final char quote : new char[] { '\'', '"', '`' }) {
                final String name = quote + "a\\" + quote + "b" + quote;
                final String sql = "SELECT 1 FROM " + name + " q, #temp";
                assertEquals("#temp", SqlParser.nextToken(sql, sql.indexOf("#temp")), sql);
                assertEquals(sql.indexOf("#temp"), SqlParser.indexOfToken(sql, "#temp"), sql);
            }
        }

        @Test
        void testQualifiedNamedParametersAndBracketedInsertNamesRemainReadOnly() {
            for (final String sql : List.of("SELECT :account.name", "SELECT [INSERT] FROM t", "SELECT U&'name' AS label", "SELECT .5 AS n")) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
            }
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT OR ROLLBACK INTO t(id) VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT OR ROLLBACK INTO t(id) VALUES (1)"));
        }

        @Test
        void testBackwardListScannerLeavesUnbalancedElementsUnconsumed() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var constructor = memoClass.getDeclaredConstructor(String.class);
            constructor.setAccessible(true);
            final var scan = SqlParser.class.getDeclaredMethod("skipBackwardListElement", String.class, int.class, SqlParser.TokenizerConfig.class, memoClass);
            scan.setAccessible(true);
            for (final String text : List.of(")", "name'", "name\"", "name`", "name]")) {
                assertEquals(text.length() - 1, scan.invoke(null, text, text.length() - 1, SqlParser.defaultTokenizerConfig(), constructor.newInstance(text)),
                        text);
            }
        }

        @Test
        void testBackwardTriviaWalkStopsBeforeCommentsAndWhitespace() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var scan = SqlParser.class.getDeclaredMethod("skipBackwardWhitespaceAndBlockComments", String.class, int.class, memoClass,
                    SqlParser.TokenizerConfig.class);
            final var constructor = memoClass.getDeclaredConstructor(String.class);
            scan.setAccessible(true);
            constructor.setAccessible(true);
            final String sql = "SELECT 1 /* first */ /* second */ \t";
            assertEquals(sql.indexOf('1'), scan.invoke(null, sql, sql.length() - 1, constructor.newInstance(sql), SqlParser.defaultTokenizerConfig()));
            assertEquals(-1, scan.invoke(null, "text */", 6, constructor.newInstance("text */"), SqlParser.defaultTokenizerConfig()));
            // Text without a comment delimiter needs no memo.
            assertEquals(3, scan.invoke(null, "text \t", 5, null, SqlParser.defaultTokenizerConfig()));
        }

        @Test
        void testBlockCommentMemoDistinguishesRealClosersFromQuotedText() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var constructor = memoClass.getDeclaredConstructor(String.class);
            final var opener = memoClass.getDeclaredMethod("blockCommentOpenerEndOfCloser", int.class, SqlParser.TokenizerConfig.class);
            constructor.setAccessible(true);
            opener.setAccessible(true);
            final SqlParser.TokenizerConfig config = SqlParser.defaultTokenizerConfig();
            final String sql = "SELECT '/* */' /* first */ '*/' /* second */ '*/' /* third */";
            final Object memo = constructor.newInstance(sql);

            assertEquals(-1, opener.invoke(memo, 0, config));
            assertEquals(-1, opener.invoke(memo, sql.length(), config));
            assertEquals(sql.lastIndexOf("/*") + 1, opener.invoke(memo, sql.lastIndexOf("*/") + 1, config));
            final int first = sql.indexOf("/* first");
            final int second = sql.indexOf("/* second");
            assertEquals(first + 1, opener.invoke(memo, sql.indexOf("*/", first) + 1, config));
            assertEquals(second + 1, opener.invoke(memo, sql.indexOf("*/", second) + 1, config));
            assertEquals(-1, opener.invoke(memo, sql.indexOf("'*/'") + 2, config));
            assertEquals(-1, opener.invoke(constructor.newInstance("'/* */'"), 5, config));
        }

        @Test
        void testBracketMatchingAcrossQuotesAndComments() throws Exception {
            final String prefix = "SELECT 'a\\'b', 'c''d', \"e\", `f`, [earlier] -- ignored ]\r\n# ignored ]\n/* ignored ] */ ";
            final String sql = prefix + "[a[b]]c]";
            assertGroupOpening(sql, sql.length() - 1, prefix.length());
            assertGroupOpening("SELECT ']'", 8, -1);
            assertGroupOpening("SELECT ]", 7, -1);
            assertGroupOpening("/* unclosed ]", 12, -1);
            final String evenEscapes = "SELECT 'a" + "\\".repeat(2) + "' + [name]";
            assertGroupOpening(evenEscapes, evenEscapes.length() - 1, evenEscapes.indexOf('['));
        }

        @Test
        void testDialectMaskingRejectsUnterminatedAlternativeQuotes() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var mask = SqlParser.class.getDeclaredMethod("maskQuotedRegionsForClassification", String.class, SqlParser.TokenizerConfig.class, int.class,
                    boolean.class, memoClass, int.class);
            final var oracle = SqlParser.class.getDeclaredField("READING_ORACLE");
            final var h2 = SqlParser.class.getDeclaredField("READING_H2");
            mask.setAccessible(true);
            oracle.setAccessible(true);
            h2.setAccessible(true);
            assertEquals("SELECT  name ", mask.invoke(null, "SELECT `name`", SqlParser.defaultTokenizerConfig(), 0, false, null, oracle.getInt(null)));
            assertNull(mask.invoke(null, "SELECT q'[unfinished", SqlParser.defaultTokenizerConfig(), 0, false, null, oracle.getInt(null)));
            assertNull(mask.invoke(null, "SELECT $$unfinished", SqlParser.defaultTokenizerConfig(), 0, false, null, h2.getInt(null)));
        }

        // "x[1] ] [a]": the stray ']' ends the subscript chain, so "[a]" is a quoted name.
        @Test
        void testGroupOpenersAfterStrayBracketAndHashName() throws Exception {
            assertGroupOpening("x[1] ] [a]", 9, 7);
            final String hash = "SELECT * FROM #t WHERE f(1)";
            assertGroupOpening(hash, hash.length() - 1, hash.indexOf('('));
            final String hashBracket = "SELECT * FROM #t, [x]";
            assertGroupOpening(hashBracket, hashBracket.length() - 1, hashBracket.indexOf('['));
        }

        @Test
        void testHashMemoKeepsStatesPerPosition() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var constructor = memoClass.getDeclaredConstructor(String.class);
            final var rememberHash = memoClass.getDeclaredMethod("rememberHashIdentifierState", int.class, boolean.class);
            final var readHash = memoClass.getDeclaredMethod("hashIdentifierState", int.class);
            final var rememberList = memoClass.getDeclaredMethod("rememberHashListContextState", int.class, boolean.class);
            final var readList = memoClass.getDeclaredMethod("hashListContextState", int.class);
            constructor.setAccessible(true);
            for (final var method : List.of(rememberHash, readHash, rememberList, readList)) {
                method.setAccessible(true);
            }
            final String sql = "SELECT 1 FROM t, #temp";
            final Object memo = constructor.newInstance(sql);
            assertEquals(-1, readHash.invoke(memo, sql.indexOf('#')));
            rememberHash.invoke(memo, sql.indexOf('#'), true);
            assertEquals(1, readHash.invoke(memo, sql.indexOf('#')));
            rememberHash.invoke(memo, sql.indexOf('1'), false);
            assertEquals(0, readHash.invoke(memo, sql.indexOf('1')));
            assertEquals(1, readHash.invoke(memo, sql.indexOf('#')));
            rememberList.invoke(memo, sql.indexOf(','), true);
            assertEquals(1, readList.invoke(memo, sql.indexOf(',')));
            assertEquals(-1, readHash.invoke(memo, sql.indexOf(',')));
            assertEquals(-1, readList.invoke(memo, 0));
        }

        @Test
        void testParenthesisMatchingAcrossQuotesAndComments() throws Exception {
            final String sql = "SELECT (f('a\\')b', 'c'')d', \"e)\", `f)`, [g]]h]) -- ignored )\r\n# ignored )\n/* ignored ) */ + (1))";
            assertGroupOpening(sql, sql.length() - 1, sql.indexOf('('));
            assertGroupOpening(sql, sql.lastIndexOf(')') - 1, sql.lastIndexOf('('));
            assertGroupOpening(") SELECT (1)", 11, -1);
            assertGroupOpening("SELECT ')'", 8, -1);
            assertGroupOpening("(/* unclosed )", 13, -1);
            final String evenEscapes = "SELECT 'a" + "\\".repeat(2) + "' + (1)";
            assertGroupOpening(evenEscapes, evenEscapes.length() - 1, evenEscapes.indexOf('('));
        }

        @Test
        void testSubscriptMemoStopsAtUnterminatedQuotedOrCommentedText() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var constructor = memoClass.getDeclaredConstructor(String.class);
            final var subscript = memoClass.getDeclaredMethod("isSubscriptBracket", int.class, SqlParser.TokenizerConfig.class);
            constructor.setAccessible(true);
            subscript.setAccessible(true);
            final String array = "items[1";
            final Object memo = constructor.newInstance(array);
            assertEquals(true, subscript.invoke(memo, array.indexOf('['), SqlParser.defaultTokenizerConfig()));
            assertEquals(true, subscript.invoke(memo, array.indexOf('['), SqlParser.defaultTokenizerConfig()));
            for (final String sql : List.of("'unfinished [", "/* unfinished [", "[unfinished")) {
                final Object quotedMemo = constructor.newInstance(sql);
                assertEquals(false, subscript.invoke(quotedMemo, sql.indexOf('['), SqlParser.defaultTokenizerConfig()), sql);
            }
        }

        @Test
        void testTopLevelStatementScannerRejectsUnterminatedQuotedRegions() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var scan = SqlParser.class.getDeclaredMethod("hasOnlyAllowedTopLevelStatements", String.class, SqlParser.TokenizerConfig.class, boolean.class,
                    memoClass);
            scan.setAccessible(true);
            for (final String sql : List.of("SELECT 'unfinished", "SELECT \"unfinished", "SELECT `unfinished", "SELECT [unfinished")) {
                assertEquals(false, scan.invoke(null, sql, SqlParser.defaultTokenizerConfig(), false, null), sql);
            }
        }
    }

    @Nested
    class ScanMemoization {
        @Test
        void testMemoStorageDependsOnVisitedPrefixInsteadOfUnusedTail() throws Exception {
            final var context = SqlParser.TokenCursor.class.getDeclaredField("memo");
            context.setAccessible(true);
            final String tail = "x".repeat(1_048_576);
            for (final String prefix : List.of("FROM /*x*/ #temp ", "DELETE TOP " + " ".repeat(96) + "(1) PERCENT #temp ", "SELECT x[1] [2] ")) {
                final SqlParser.TokenCursor cursor = SqlParser.cursor(prefix + tail);
                while (cursor.next() && cursor.endIndex() < prefix.length()) {
                    // Only bounds are needed. Once the inert tail is reached, it also needs no memo table growth.
                }
                final Object memo = context.get(cursor);
                assertNotNull(memo);
                int allocatedTables = 0;
                for (final String name : List.of("hashIdentifierStates", "lexicalMarks", "subscriptBrackets", "backwardSkipResults")) {
                    final var field = memo.getClass().getDeclaredField(name);
                    field.setAccessible(true);
                    final Object values = field.get(memo);
                    if (values != null) {
                        allocatedTables++;
                        assertTrue(java.lang.reflect.Array.getLength(values) <= 256, name + " allocated storage for the unvisited tail");
                    }
                }
                assertTrue(allocatedTables > 0);
            }
        }

        @Test
        void testCommentBoundaryRangesPreserveCustomAndOverlappingOperators() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(
                    SqlParser.TokenizerConfig.builder().withSeparator("@!^~&|+%").withSeparator("+~-").withSeparator("π+~").withSeparator("A+B").build());

            // The candidate's left side spans four separately emitted separator tokens.
            assertEquals(List.of("1", "@", "!", "^", "~", " ", "&", "|", "+", "%", "2"), tokenizer.tokenize("1@!^~/**/&|+%2"));
            assertEquals(List.of("1π", " ", "+", "~", "2"), tokenizer.tokenize("1π/**/+~2"));
            assertEquals(List.of("xA", " ", "+", "By"), tokenizer.tokenize("xA/**/+By"));
            assertEquals("1+ ~-x", String.join("", tokenizer.tokenize("1+/**/~-x")));
            // A candidate ending at the first '-' of '--' must not hide the comment opener.
            assertEquals("1+~ 2", String.join("", tokenizer.tokenize("1+/**/~--x\n2")));
            assertEquals("1- -2", String.join("", tokenizer.tokenize("1-/**/-2")));
            assertEquals("1/ *2", String.join("", tokenizer.tokenize("1//**/*2")));
            assertEquals("doc ? ?", String.join("", tokenizer.tokenize("doc ?/**/?")));
        }

        @Test
        void testMemoFullScanLargeSparsePrefixPromotesWithoutLosingAnswers() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var constructor = memoClass.getDeclaredConstructor(String.class, boolean.class);
            final var rememberHash = memoClass.getDeclaredMethod("rememberHashIdentifierState", int.class, boolean.class);
            final var hash = memoClass.getDeclaredMethod("hashIdentifierState", int.class);
            final var subscript = memoClass.getDeclaredMethod("isSubscriptBracket", int.class, SqlParser.TokenizerConfig.class);
            final var group = memoClass.getDeclaredMethod("groupOpenerAt", int.class, SqlParser.TokenizerConfig.class);
            final var backward = memoClass.getDeclaredMethod("rememberBackwardSkipResult", int.class, int.class);
            final var backwardResult = memoClass.getDeclaredMethod("backwardSkipResult", int.class);
            final var block = memoClass.getDeclaredMethod("blockCommentOpenerEndOfCloser", int.class, SqlParser.TokenizerConfig.class);
            final var line = memoClass.getDeclaredMethod("lineCommentOpenerAt", int.class, SqlParser.TokenizerConfig.class);
            constructor.setAccessible(true);
            for (final var method : List.of(rememberHash, hash, subscript, group, backward, backwardResult, block, line)) {
                method.setAccessible(true);
            }

            final String prefix = "SELECT x[0] [1] FROM /*early*/ #temp WHERE f(1) -- first\n";
            final String sql = prefix + " ".repeat(512) + "/*late*/ FROM #later WHERE x[2] = g(2) -- last\n" + "x".repeat(65_536);
            final Object memo = constructor.newInstance(sql, true);
            final List<String> tables = List.of("hashIdentifierStates", "lexicalMarks", "subscriptBrackets", "backwardSkipResults");
            rememberHash.invoke(memo, sql.indexOf("#temp"), true);
            assertEquals(true, subscript.invoke(memo, sql.indexOf("[1]"), SqlParser.defaultTokenizerConfig()));
            assertEquals(sql.indexOf('('), group.invoke(memo, sql.indexOf(')'), SqlParser.defaultTokenizerConfig()));
            backward.invoke(memo, 4, -1);
            assertEquals(sql.indexOf("/*early") + 1, block.invoke(memo, sql.indexOf("*/") + 1, SqlParser.defaultTokenizerConfig()));
            assertEquals(sql.indexOf("-- first"), line.invoke(memo, sql.indexOf("first"), SqlParser.defaultTokenizerConfig()));
            for (final String name : tables) {
                final var field = memoClass.getDeclaredField(name);
                field.setAccessible(true);
                assertTrue(java.lang.reflect.Array.getLength(field.get(memo)) <= 256, name + " must not reserve the unused tail");
            }

            final int later = sql.indexOf("#later");
            rememberHash.invoke(memo, later, true);
            assertEquals(true, subscript.invoke(memo, sql.indexOf("[2]"), SqlParser.defaultTokenizerConfig()));
            assertEquals(sql.lastIndexOf('('), group.invoke(memo, sql.lastIndexOf(')'), SqlParser.defaultTokenizerConfig()));
            backward.invoke(memo, later, 4);
            assertEquals(sql.indexOf("/*late") + 1, block.invoke(memo, sql.indexOf("*/", sql.indexOf("/*late")) + 1, SqlParser.defaultTokenizerConfig()));
            assertEquals(sql.indexOf("-- last"), line.invoke(memo, sql.indexOf("last"), SqlParser.defaultTokenizerConfig()));
            assertEquals(1, hash.invoke(memo, sql.indexOf("#temp")));
            assertEquals(1, hash.invoke(memo, later));
            assertEquals(-1, backwardResult.invoke(memo, 4));
            assertEquals(4, backwardResult.invoke(memo, later));
            assertEquals(Integer.MIN_VALUE, backwardResult.invoke(memo, later + 1));
            assertEquals(sql.indexOf("-- first"), line.invoke(memo, sql.indexOf("first"), SqlParser.defaultTokenizerConfig()));
            for (final String name : tables) {
                final var field = memoClass.getDeclaredField(name);
                field.setAccessible(true);
                assertEquals(sql.length(), java.lang.reflect.Array.getLength(field.get(memo)), name + " must promote directly to final size");
            }

            final String sparse = "SELECT * FROM #temp WHERE x = '" + "x".repeat(65_536) + "'";
            final List<String> expected = SqlParser.tokenize(sparse);
            assertTrue(expected.contains("#temp"));
            assertCursorTokens(SqlParser.tokenizer(), sparse, expected.stream().filter(word -> !word.equals(" ")).toList());
        }

        @Test
        void testNonAsciiWordCharactersWithAndWithoutNonAsciiSeparators() {
            assertEquals(List.of("SELECT", " ", "名　前", " ", "FROM", " ", "t"), SqlParser.tokenize("SELECT 名　前 FROM t"));
            assertEquals(List.of("SELECT", " ", "aééb", ",", " ", "café", " ", "FROM", " ", "t"), SqlParser.tokenize("SELECT aééb, café FROM t"));

            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator('　').withSeparator("éé").build());
            assertEquals(List.of("SELECT", " ", "名", "　", "前", " ", "FROM", " ", "t"), tokenizer.tokenize("SELECT 名　前 FROM t"));
            assertEquals(List.of("SELECT", " ", "a", "éé", "b", ",", " ", "café", " ", "FROM", " ", "t"), tokenizer.tokenize("SELECT aééb, café FROM t"));
        }

        @Test
        void testExtendGroupPassSubscriptUnbalancedParensStandaloneSlashStarSlashAndSpacedServiceBrokerLabels() {
            // Unbalanced '(' or ')' inside a subscript must not corrupt outer parenthesis matching in HashScanMemo.extendGroupPass.
            final String unbalancedClose = "SELECT * FROM (SELECT arr[a ) b] FROM t) AS sub, #temp";
            assertEquals(unbalancedClose.indexOf("#temp"), SqlParser.indexOfToken(unbalancedClose, "#temp"));
            final String unbalancedOpen = "SELECT * FROM (SELECT arr[a ( b] FROM t) AS sub, #temp";
            assertEquals(unbalancedOpen.indexOf("#temp"), SqlParser.indexOfToken(unbalancedOpen, "#temp"));
            final String unbalancedNoAlias = "SELECT * FROM (SELECT arr[a ) b] FROM t), #temp";
            assertEquals(unbalancedNoAlias.indexOf("#temp"), SqlParser.indexOfToken(unbalancedNoAlias, "#temp"));

            // Standalone "/*/" is an unterminated block comment (the second '/' does not close the opener).
            assertTrue(SqlParser.tokenize("/*/").isEmpty());
            assertEquals(List.of("SELECT"), SqlParser.tokenize("SELECT/*/1"));
            assertEquals(List.of("/*/"), SqlParser.tokenize("-- Keep comments\n/*/"));
            assertEquals(-1, SqlParser.indexOfToken("/*/ SELECT 1", "SELECT"));
            assertFalse(SqlParser.isSelectQuery("/*/"));
            assertFalse(SqlParser.isSelectQuery("/*/ SELECT 1"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT /*/ 1"));

            // Spaced and comment-separated T-SQL labels before SEND, MOVE, and RECEIVE in semicolonless-batch mode.
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT 1 lbl : SEND ON CONVERSATION @h ('msg')"));
            assertFalse(BATCHES.isReadOrInsertQuery("SELECT 1 lbl : SEND ON CONVERSATION @h ('msg')"));
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT 1 lbl : MOVE CONVERSATION @h TO @g"));
            assertFalse(BATCHES.isReadOrInsertQuery("SELECT 1 lbl : MOVE CONVERSATION @h TO @g"));
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT 1 lbl /* c */ : RECEIVE * FROM q"));
            assertFalse(BATCHES.isReadOrInsertQuery("SELECT 1 lbl /* c */ : RECEIVE * FROM q"));
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT 1 lbl /* c */ : /* c2 */ SEND ON CONVERSATION @h ('msg')"));
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT 1 lbl /* c */ : /* c2 */ MOVE CONVERSATION @h TO @g"));

            // Glued named parameters ":receive", ":send", ":move" are not T-SQL labels.
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT * FROM t WHERE a = :receive AND b = :send AND c = :move"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT :receive, :send, :move FROM t"));
        }

        @Test
        void testGateKeywordPrefiltersStillSeeCaseFoldedKeywords() {
            // The reject-only scanners skip text without their keyword; U+0130, U+0131, U+017F and U+212A fold onto
            // ASCII letters under case-insensitive matching, so a keyword spelled with one must still be rejected.
            for (final String sql : List.of("SELECT * FROM t İNTO OUTFILE '/tmp/x'", "SELECT * FROM t INTO OUTFİLE '/tmp/x'",
                    "SELECT * FROM t INTO DUMPFıLE '/tmp/x'", "SELECT a ınto @v FROM t", "SELECT 1; EXECK p", "SELECT 1; CAKLL p",
                    "INSERT INTO t VALUES (1) ON DUPLICATE KEY UPDATE a = 1", "INSERT INTO t VALUES (1) ON CONFLİCT DO UPDATE SET a = 1",
                    "INSERT OVERWRİTE t SELECT 1", "SELECT /*! 1 */", "SELECT 1; {call p}", "SELECT 1; {? = CALL p}")) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOnlyQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // Accepted leading SQL verbs must be genuine ASCII keywords: Unicode case-folding lookalikes
            // (U+017F long s, U+0130 dotted I, U+0131 dotless i) are distinct identifiers in SQL engines.
            for (final String nonAsciiVerbSql : List.of("ſELECT 1", "\u017Felect 1", "/* c */ \u017Felect 1", "(\u017Felect 1)",
                    "WITH cte AS (SELECT 1) \u017Felect * FROM cte", "W\u0130TH cte AS (SELECT 1) SELECT * FROM cte",
                    "W\u0131TH cte AS (SELECT 1) SELECT * FROM cte")) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(nonAsciiVerbSql), nonAsciiVerbSql);
                assertFalse(SqlParser.isReadOnlyQuery(nonAsciiVerbSql), nonAsciiVerbSql);
                assertFalse(SqlParser.isReadOrInsertQuery(nonAsciiVerbSql), nonAsciiVerbSql);
                assertFalse(SqlParser.isSelectQuery(nonAsciiVerbSql), nonAsciiVerbSql);
            }
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1; \u017Felect 2"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; \u017Felect 2"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; \u017Felect 2"));
            for (final String nonAsciiInsertSql : List.of("\u0130nsert 1", "\u0130NSERT INTO t VALUES (1)", "\u0131NSERT INTO t VALUES (1)",
                    "in\u017Fert INTO t VALUES (1)", "/* c */ \u0130nsert INTO t VALUES (1)", "WITH cte AS (SELECT 1) \u0130nsert INTO t VALUES (1)",
                    "SELECT 1; \u0130nsert INTO t VALUES (1)")) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(nonAsciiInsertSql), nonAsciiInsertSql);
                assertFalse(SqlParser.isReadOrInsertQuery(nonAsciiInsertSql), nonAsciiInsertSql);
                assertFalse(SqlParser.isInsertQuery(nonAsciiInsertSql), nonAsciiInsertSql);
            }
            assertFalse(SqlParser.isUpdateQuery("W\u0130TH cte AS (SELECT 1) UPDATE t SET a = 1"));
            assertFalse(SqlParser.isDeleteQuery("W\u0131TH cte AS (SELECT 1) DELETE FROM t"));

            // Genuine ASCII leading verbs remain accepted even when a CTE name uses non-ASCII letters.
            assertTrue(SqlParser.isSyntacticallyReadQuery("WITH \u017Felect AS (SELECT 1) SELECT * FROM \u017Felect"));
            assertTrue(SqlParser.isSelectQuery("WITH \u017Felect AS (SELECT 1) SELECT * FROM \u017Felect"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT 1 FROM t WHERE a = 'exec'"));
        }

        @Test
        void testInsertOrReplaceLeadingWordFastPath() {
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT IGNORE INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT ORX INTO t"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT OR REPLACE INTO t VALUES (1)"));
            assertTrue(SqlParser.isInsertOrReplaceQuery("  insert\tor replace into t values (1)"));
            assertTrue(SqlParser.isInsertOrReplaceQuery("INSERT OR\tREPLACE INTO t VALUES (1)"));
            assertTrue(SqlParser.isInsertOrReplaceQuery("INSERT\nOR REPLACE INTO t VALUES (1)"));
            assertTrue(SqlParser.isInsertOrReplaceQuery("INSERT /*c*/ OR REPLACE INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("ıNSERT OR REPLACE INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("\u0130NSERT OR REPLACE INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("/* c */ \u0131NSERT OR REPLACE INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("WITH c AS (SELECT 1) \u0131NSERT OR REPLACE INTO t VALUES (1)"));
        }

        @Test
        void testMemoFullScanTablesStayLazyAndAvoidGrowthCopies() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var constructor = memoClass.getDeclaredConstructor(String.class, boolean.class);
            final var rememberHash = memoClass.getDeclaredMethod("rememberHashIdentifierState", int.class, boolean.class);
            final var subscript = memoClass.getDeclaredMethod("isSubscriptBracket", int.class, SqlParser.TokenizerConfig.class);
            final var group = memoClass.getDeclaredMethod("groupOpenerAt", int.class, SqlParser.TokenizerConfig.class);
            final var backward = memoClass.getDeclaredMethod("rememberBackwardSkipResult", int.class, int.class);
            final var block = memoClass.getDeclaredMethod("blockCommentOpenerEndOfCloser", int.class, SqlParser.TokenizerConfig.class);
            final var line = memoClass.getDeclaredMethod("lineCommentOpenerAt", int.class, SqlParser.TokenizerConfig.class);
            constructor.setAccessible(true);
            for (final var method : List.of(rememberHash, subscript, group, backward, block, line)) {
                method.setAccessible(true);
            }

            final String sql = "SELECT x[0] [1] FROM /*x*/ #temp WHERE f(1) " + "x".repeat(4096);
            final Object memo = constructor.newInstance(sql, true);
            final List<String> tables = List.of("hashIdentifierStates", "lexicalMarks", "subscriptBrackets", "backwardSkipResults");
            for (final String name : tables) {
                final var field = memoClass.getDeclaredField(name);
                field.setAccessible(true);
                assertNull(field.get(memo), name + " must remain lazy even for a complete scan");
            }

            assertEquals(-1, line.invoke(memo, 5, SqlParser.defaultTokenizerConfig()));
            // No '#' or "--" precedes position 5, so it is answered without the lexical pass or its table.
            final var lexicalTable = memoClass.getDeclaredField("lexicalMarks");
            lexicalTable.setAccessible(true);
            assertNull(lexicalTable.get(memo), "a position before the first comment-opener candidate needs no lexical table");
            rememberHash.invoke(memo, sql.indexOf('#'), true);
            assertEquals(true, subscript.invoke(memo, sql.indexOf("[1]"), SqlParser.defaultTokenizerConfig()));
            assertEquals(sql.indexOf('('), group.invoke(memo, sql.indexOf(')'), SqlParser.defaultTokenizerConfig()));
            backward.invoke(memo, 4, -1);
            assertEquals(sql.indexOf("/*") + 1, block.invoke(memo, sql.indexOf("*/") + 1, SqlParser.defaultTokenizerConfig()));
            assertEquals(-1, line.invoke(memo, sql.indexOf("WHERE"), SqlParser.defaultTokenizerConfig()));
            for (final String name : tables) {
                final var field = memoClass.getDeclaredField(name);
                field.setAccessible(true);
                final Object values = field.get(memo);
                assertNotNull(values, name);
                assertEquals(sql.length(), java.lang.reflect.Array.getLength(values), name + " should allocate its final size once");
            }
            final var passFrontier = memoClass.getDeclaredField("passEnd");
            passFrontier.setAccessible(true);
            assertTrue(passFrontier.getInt(memo) < 128, "Full-size storage must not force scanning an unused tail");
        }

        @Test
        void testMemoGrowthKeepsEarlierRawBlockAndLineCommentAnswers() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var constructor = memoClass.getDeclaredConstructor(String.class);
            final var block = memoClass.getDeclaredMethod("blockCommentOpenerEndOfCloser", int.class, SqlParser.TokenizerConfig.class);
            final var line = memoClass.getDeclaredMethod("lineCommentOpenerAt", int.class, SqlParser.TokenizerConfig.class);
            constructor.setAccessible(true);
            block.setAccessible(true);
            line.setAccessible(true);

            final String raw = "*/ '/*' " + "x".repeat(61) + " /* outer /* inner */ " + "x".repeat(129) + "/*tail*/";
            final Object blockMemo = constructor.newInstance(raw);
            final int firstCloserSlash = raw.indexOf("*/", raw.indexOf("/* outer")) + 1;
            final int tailCloserSlash = raw.lastIndexOf("*/") + 1;
            assertEquals(-1, block.invoke(blockMemo, 1, SqlParser.defaultTokenizerConfig()), "stray closer has no opener");
            assertEquals(raw.indexOf("/* outer") + 1, block.invoke(blockMemo, firstCloserSlash, SqlParser.defaultTokenizerConfig()));
            assertEquals(raw.indexOf("/*tail") + 1, block.invoke(blockMemo, tailCloserSlash, SqlParser.defaultTokenizerConfig()));
            assertEquals(raw.indexOf("/* outer") + 1, block.invoke(blockMemo, firstCloserSlash, SqlParser.defaultTokenizerConfig()));

            final String sql = " ".repeat(63) + "-- first\n SELECT '#quoted' /* -- ignored */ " + " ".repeat(75) + "# tail\n";
            final Object lineMemo = constructor.newInstance(sql);
            final int first = sql.indexOf("-- first");
            final int firstEnd = sql.indexOf('\n');
            final int tail = sql.indexOf("# tail");
            for (int i = 0; i < sql.length(); i++) {
                final int expected = i >= first && i < firstEnd ? first : i >= tail && i < sql.length() - 1 ? tail : -1;
                assertEquals(expected, line.invoke(lineMemo, i, SqlParser.defaultTokenizerConfig()), "line opener at " + i);
            }
            assertEquals(first, line.invoke(lineMemo, first + 1, SqlParser.defaultTokenizerConfig()));
        }

        @Test
        void testMemoGrowthPreservesGroupAndUnknownStates() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var constructor = memoClass.getDeclaredConstructor(String.class);
            final var group = memoClass.getDeclaredMethod("groupOpenerAt", int.class, SqlParser.TokenizerConfig.class);
            final var remember = memoClass.getDeclaredMethod("rememberBackwardSkipResult", int.class, int.class);
            final var lookup = memoClass.getDeclaredMethod("backwardSkipResult", int.class);
            constructor.setAccessible(true);
            group.setAccessible(true);
            remember.setAccessible(true);
            lookup.setAccessible(true);
            final String sql = " ".repeat(61) + "[a]]b]" + " ".repeat(129) + "(1)";
            final Object memo = constructor.newInstance(sql);

            // The first doubled closer consumes its partner beyond the requested frontier and the
            // initial storage boundary; growing the table later must retain both distinct answers.
            assertEquals(61, group.invoke(memo, 63, SqlParser.defaultTokenizerConfig()));
            assertEquals(-1, group.invoke(memo, 64, SqlParser.defaultTokenizerConfig()));
            assertEquals(61, group.invoke(memo, 66, SqlParser.defaultTokenizerConfig()));
            assertEquals(sql.lastIndexOf('('), group.invoke(memo, sql.length() - 1, SqlParser.defaultTokenizerConfig()));
            assertEquals(61, group.invoke(memo, 63, SqlParser.defaultTokenizerConfig()));

            remember.invoke(memo, 4, -1);
            remember.invoke(memo, 128, 12);
            assertEquals(-1, lookup.invoke(memo, 4));
            assertEquals(12, lookup.invoke(memo, 128));
            assertEquals(Integer.MIN_VALUE, lookup.invoke(memo, 127));
            assertEquals(Integer.MIN_VALUE, lookup.invoke(memo, sql.length() - 1));
        }

        @Test
        void testMemoGrowthPromotesDensePrefixesAndPreservesCachedAnswers() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var constructor = memoClass.getDeclaredConstructor(String.class);
            final var rememberHash = memoClass.getDeclaredMethod("rememberHashIdentifierState", int.class, boolean.class);
            final var hashState = memoClass.getDeclaredMethod("hashIdentifierState", int.class);
            final var subscript = memoClass.getDeclaredMethod("isSubscriptBracket", int.class, SqlParser.TokenizerConfig.class);
            final var rememberBackward = memoClass.getDeclaredMethod("rememberBackwardSkipResult", int.class, int.class);
            final var backwardResult = memoClass.getDeclaredMethod("backwardSkipResult", int.class);
            final var tables = List.of(memoClass.getDeclaredField("hashIdentifierStates"), memoClass.getDeclaredField("subscriptBrackets"),
                    memoClass.getDeclaredField("backwardSkipResults"));
            constructor.setAccessible(true);
            for (final var method : List.of(rememberHash, hashState, subscript, rememberBackward, backwardResult)) {
                method.setAccessible(true);
            }
            for (final var field : tables) {
                field.setAccessible(true);
            }

            for (final int extraTail : new int[] { 0, 1 }) {
                final String sql = "FROM #t, x[0] ;\n".repeat(64) + " ".repeat(extraTail);
                final Object memo = constructor.newInstance(sql);
                final Object[] finalTables = new Object[tables.size()];
                // For 1024 chars, planning the next 512-char table promotes it to the final size.
                // At 1025 chars, 512 is still below half; that intermediate table remains useful.
                final int[][] steps = { { 0, 64 }, { 64, 128 }, { 128, 256 }, { 256, extraTail == 0 ? sql.length() : 512 }, { 1008, sql.length() } };
                for (final int[] step : steps) {
                    final int hash = step[0] + 5;
                    final int bracket = step[0] + 10;
                    rememberHash.invoke(memo, hash, true);
                    assertEquals(true, subscript.invoke(memo, bracket, SqlParser.defaultTokenizerConfig()));
                    rememberBackward.invoke(memo, hash, -1);
                    for (int i = 0; i < tables.size(); i++) {
                        final Object values = tables.get(i).get(memo);
                        assertEquals(step[1], java.lang.reflect.Array.getLength(values), tables.get(i).getName());
                        if (finalTables[i] != null) {
                            assertSame(finalTables[i], values, "Later positions must reuse a promoted table");
                        } else if (step[1] == sql.length()) {
                            finalTables[i] = values;
                        }
                    }
                }
                assertEquals(1, hashState.invoke(memo, 5));
                assertEquals(true, subscript.invoke(memo, 10, SqlParser.defaultTokenizerConfig()));
                assertEquals(-1, backwardResult.invoke(memo, 5));
                assertEquals(Integer.MIN_VALUE, backwardResult.invoke(memo, sql.length() - 1));
            }
        }

        @Test
        void testQuoteMemoAllocationForLocalAndLongSubscripts() {
            assertNull(SqlParser.quoteMemoAt("items[1]", 5, null));
            assertNull(SqlParser.quoteMemoAt("[name]", 0, null));
            final String sql = "[id]" + " ".repeat(1024) + "[name]";
            final var memo = SqlParser.quoteMemoAt(sql, 0, null);
            assertNotNull(memo);
            assertSame(memo, SqlParser.quoteMemoAt(sql, sql.lastIndexOf('['), memo));
        }

        @Test
        void testHashClassificationIgnoresUnknownAndOutOfRangePositions() throws Exception {
            final Class<?> memoType = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var constructor = memoType.getDeclaredConstructor(String.class);
            final var remember = memoType.getDeclaredMethod("rememberHashIdentifierState", int.class, boolean.class);
            final var read = memoType.getDeclaredMethod("hashIdentifierState", int.class);
            final var comment = SqlParser.class.getDeclaredMethod("isHashCommentStart", String.class, int.class, int.class, SqlParser.TokenizerConfig.class,
                    memoType);
            constructor.setAccessible(true);
            remember.setAccessible(true);
            read.setAccessible(true);
            comment.setAccessible(true);
            final String source = "SELECT * FROM #work";
            final Object memo = constructor.newInstance(source);
            final int table = source.indexOf('#');
            assertEquals(false, comment.invoke(null, source, source.length(), table, SqlParser.defaultTokenizerConfig(), memo));
            assertEquals(false, comment.invoke(null, source, source.length(), table + 1, SqlParser.defaultTokenizerConfig(), memo));
            for (final int offset : List.of(-1, source.length())) {
                remember.invoke(memo, offset, true);
                assertEquals(-1, read.invoke(memo, offset));
            }
            assertEquals(1, read.invoke(memo, table));
        }
    }

    @Nested
    class ScanComplexity {
        @Test
        void testRepeatedNonKeywordBracketWordsAreRemembered() {
            final String sql = "SELECT * FROM [ /* [ */ alpha ] JOIN [ /* [ */ beta ]";
            assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
        }

        @Test
        void testBracketQuotedListElementBeforeHashIdentifierIsLinear() {
            final String sql = "SELECT 1 FROM " + "[t], #c\n".repeat(8000) + "u";
            final List<String> expected = new ArrayList<>(SqlParser.tokenize("SELECT 1 FROM " + "[t], zc\n".repeat(8000) + "u"));
            expected.replaceAll(token -> "zc".equals(token) ? "#c" : token);

            // Every '#' after "[t]," re-lexed the prefix to find the '[' before the memo's group pass: >1 s per call at this size.
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                assertEquals(expected, SqlParser.tokenize(sql));
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
            });
        }

        @Test
        void testConsecutiveHashCommentLinesAreLinear() {
            final String sql = "SELECT 1 FROM t\n" + "#c\n".repeat(32000);
            final List<String> expected = SqlParser.tokenize("SELECT 1 FROM t\n" + "-- c\n".repeat(32000));

            // The k-th '#' re-walked the k-1 comment lines above it before the backward-skip memo: ~3 s per call at this size.
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                assertEquals(expected, SqlParser.tokenize(sql));
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
            });
        }

        @Test
        void testDmlTopSubWalksBeforeHashCommentLinesAreLinear() {
            // Every '#' line below a TOP clause walks back to its ')' (or word) and then over the long whitespace gap inside
            // the clause. Those sub-walks cross no line comment; they must still be memoized (~8-10 s per call at this size
            // when only walks that crossed a line comment were stored).
            final String pad = " ".repeat(64000);

            for (final String head : new String[] { "SELECT 1 FROM t WHERE x TOP" + pad + "(1)", "SELECT 1 FROM t WHERE x" + pad + "TOP (1)",
                    "SELECT 1 FROM t WHERE x TOP" + pad + "5", "SELECT 1 FROM t WHERE x TOP (1)" + pad + "PERCENT" }) {
                final String sql = head + "\n#c".repeat(64000);
                final List<String> expected = SqlParser.tokenize(head + "\n-- c".repeat(64000));

                assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                    assertEquals(expected, SqlParser.tokenize(sql));
                    assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
                });
            }
        }

        @Test
        void testFunctionCallGluedToHashCommentPerRowIsLinear() {
            final StringBuilder hash = new StringBuilder("SELECT ");
            final StringBuilder control = new StringBuilder("SELECT ");

            for (int i = 0; i < 8000; i++) {
                if (i > 0) {
                    hash.append(",\n");
                    control.append(",\n");
                }

                hash.append("f(").append(i).append(")#c").append(i).append('\n');
                control.append("f(").append(i).append(")-- c").append(i).append('\n');
            }

            final String sql = hash.append(" FROM t").toString();
            final List<String> expected = SqlParser.tokenize(control.append(" FROM t").toString());

            // Every '#' preceded by ')' re-lexed the prefix from index 0 before the memo's group pass: ~3 s per call at this size.
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                assertEquals(expected, SqlParser.tokenize(sql));
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
            });
        }

        @Test
        void testMemoizedGroupPassMirrorsTheMemolessScans() {
            // TOP ( expression ) before a DML target: the ')' is resolved through the group pass.
            assertEquals(Arrays.asList("DELETE", " ", "TOP", " ", "(", "1", ")", " ", "PERCENT", " ", "#t"), SqlParser.tokenize("DELETE TOP (1) PERCENT #t"));
            // A ')' without an opener makes every later parenthesis query answer "no match", so #t stays a comment.
            assertEquals(Arrays.asList("x", ")", " ", "DELETE", " ", "TOP", " ", "(", "1", ")", " "), SqlParser.tokenize("x) DELETE TOP (1) #t"));
            // Doubled "]]" is content of the bracket-quoted identifier that the list walk steps over.
            assertEquals(Arrays.asList("SELECT", " ", "1", " ", "FROM", " ", "[a]]b]", " ", "x", ",", " ", "#t"),
                    SqlParser.tokenize("SELECT 1 FROM [a]]b] x, #t"));
            // A derived table before the comma is consumed through the group pass as well.
            assertEquals(Arrays.asList("SELECT", " ", "1", " ", "FROM", " ", "(", "SELECT", " ", "1", ")", " ", "a", ",", " ", "#t", " ", ",", " ", "v"),
                    SqlParser.tokenize("SELECT 1 FROM (SELECT 1) a, #t\n, v"));
            // Mixed '#' and '--' comment lines: every '#' is a comment, found through the memoized backward skip.
            assertEquals(Arrays.asList("SELECT", " ", "1", " ", "FROM", " ", "t", " "), SqlParser.tokenize("SELECT 1 FROM t\n#a\n#b\n#c\n-- d\n#e"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t\n#a\n#b\n#c\n-- d\n#e"));
            // Backslash escapes in all three quote styles: the ')' after each escaped quote is literal content, so the
            // group pass pairs the TOP expression's last ')' with its '(' and #t stays the DML target.
            assertEquals(Arrays.asList("DELETE", " ", "TOP", " ", "(", "'a\\')'", ")", " ", "#t"), SqlParser.tokenize("DELETE TOP ('a\\')') #t"));
            assertEquals(Arrays.asList("DELETE", " ", "TOP", " ", "(", "\"a\\\")\"", ")", " ", "#t"), SqlParser.tokenize("DELETE TOP (\"a\\\")\") #t"));
            assertEquals(Arrays.asList("DELETE", " ", "TOP", " ", "(", "`a\\`)`", ")", " ", "#t"), SqlParser.tokenize("DELETE TOP (`a\\`)`) #t"));
            assertEquals(20, SqlParser.indexOfToken("DELETE TOP ('a\\')') #t", "#t"));
            final List<String> afterFunctionCall = SqlParser.tokenize("SELECT 1 FROM f('a\\')') x, #t");
            assertEquals("#t", afterFunctionCall.get(afterFunctionCall.size() - 1));
            // A lone CR ends a "--" comment inside the parentheses for the group pass as well.
            assertEquals(Arrays.asList("DELETE", " ", "TOP", " ", "(", "1", " ", ")", " ", "#t"), SqlParser.tokenize("DELETE TOP (1 -- )\r) #t"));
        }

        @Test
        void testMultiRowInsertWithHashTagPerRowIsLinear() {
            final String sql = "INSERT INTO t VALUES " + "(1,2), #tag\n".repeat(8000) + "(0,0)";
            final List<String> expected = SqlParser.tokenize("INSERT INTO t VALUES " + "(1,2), -- tag\n".repeat(8000) + "(0,0)");

            // ~1.5 s per call at this size before the memo's group pass (quadratic in the row count).
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                assertEquals(expected, SqlParser.tokenize(sql));
                assertTrue(SqlParser.isReadOrInsertQuery(sql));
            });
        }

        @Test
        void testDeepSelectIntoTrackingResetsBetweenStatements() {
            final String nested = "SELECT " + "(".repeat(64) + "SELECT 1 AS into_value FROM t" + ")".repeat(64);
            assertTrue(BATCHES.isSyntacticallyReadQuery(nested + "; SELECT 2"));
            assertFalse(BATCHES.isSyntacticallyReadQuery(nested + "; SELECT 2 INTO results"));
        }

        @Test
        void testReadClassificationKeepsOrdinaryCommentsAndBracketNamesInert() {
            final String sql = "SELECT [outFile], [a!] FROM t /* ! ordinary */ # ! also ordinary\nWHERE n <> 0";
            assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
            assertTrue(SqlParser.isReadOnlyQuery(sql));
            assertTrue(SqlParser.isReadOrInsertQuery(sql));

            assertTrue(SqlParser.isReadOrInsertQuery("INSERT OR ROLLBACK INTO outfile VALUES (1)"));
        }

        @Test
        void testSemicolonlessBatchHashNameLinesAreLinear() {
            // With batches on, an identifier-shaped "#c" line is SQL to the classification scanners but a comment to their
            // backward walk, so every word on such a line walked back over all the lines above it (~3-8 s per call at
            // this size before those walks used the backward-skip memo too).
            // The last shape is one such line after a long indentation: its words store their own walks, since the '#'
            // classification does not store the walk over the gap right before the '#'.
            for (final String sql : new String[] { "SELECT 1" + "\n#c".repeat(32000), "SELECT 1" + "\n#c receive".repeat(32000),
                    "SELECT 1" + "\n#c.x".repeat(32000), "SELECT 1\n" + " ".repeat(64000) + "#c" + " x".repeat(64000) }) {
                assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                    assertTrue(BATCHES.isSyntacticallyReadQuery(sql));
                    assertTrue(BATCHES.isReadOrInsertQuery(sql));
                });
            }
        }

        @Test
        void testStatementLeadingHashLabelChainAvoidsRepeatedSuffixScans() {
            final String sql = "SELECT 1;" + "#x:\n".repeat(16_000);

            // The T-SQL reading rescanned every remaining line after each label: several seconds for this 64 KB input.
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
                assertTrue(SqlParser.isReadOrInsertQuery(sql));
                // A statement after the long chain must remain visible to every read gate.
                assertAllReadGatesReject(sql + "DELETE FROM t");
            });
        }

        @Test
        void testInsertConflictDetectionDistinguishesJoinsAndStatementBoundaries() {
            final String insert = "INSERT INTO updates SELECT s.id FROM source s JOIN t ON ";
            for (final String on : List.of("1 = s.id", "+1 = s.id", "s.id = t.id")) {
                assertTrue(BATCHES.isReadOrInsertQuery(insert + on + " ON CONFLICT DO NOTHING"), on);
                assertFalse(BATCHES.isReadOrInsertQuery(insert + on + " ON CONFLICT DO UPDATE SET id = 2"), on);
            }
            assertTrue(BATCHES.isReadOrInsertQuery("INSERT INTO updates VALUES (1) ON CONFLICT (id) DO NOTHING; SELECT [conflict] FROM updates -- note"));
            assertTrue(BATCHES.isReadOrInsertQuery("INSERT INTO outfile SELECT [id] FROM updates"));
        }

        @Test
        void testInsertOverwriteClassificationSkipsBracketNamesAndEndsAtStatementBoundaries() {
            assertTrue(BATCHES.isReadOrInsertQuery("INSERT INTO [replace] VALUES (1); SELECT replace FROM t -- trailing"));
            assertFalse(BATCHES.isReadOrInsertQuery("SELECT [replace] FROM t; INSERT INTO t REPLACE WHERE id = 1 SELECT 1"));
            assertTrue(BATCHES.isReadOrInsertQuery("INSERT INTO [conflict] VALUES (1) ON CONFLICT DO NOTHING; SELECT [do update] FROM t"));
            assertFalse(BATCHES.isReadOrInsertQuery("SELECT [conflict] FROM t; INSERT INTO t VALUES (1) ON CONFLICT DO UPDATE SET id = 2"));
        }

        // A quote stops the backward walk from proving that an earlier "/*" opens the comment ("/* don't /x/* */"); the
        // memo's forward pass then decides, so "#t" after the comment is a temporary table rather than a MySQL comment, and
        // the read gates still see the statements after it under every reading.
        @Test
        void testHashAfterCommentWithQuoteAndInnerOpenerIsTemporaryTable() {
            assertTrue(SqlParser.tokenize("SELECT a FROM /* don't /x/* */ #t WHERE id = 1").contains("#t"));
            assertTrue(SqlParser.tokenize("SELECT a FROM /* don't\n/x/* */ #t WHERE id = 1").contains("#t"));

            for (final String sql : List.of("SELECT a FROM /* don't expand\n/tmp/* */ #t\nDELETE FROM t", "SELECT a FROM /* don't /x/* */ #t; DELETE FROM t",
                    "SELECT a FROM /* don't /x/* */ #t '\nDELETE FROM t --'", "SELECT a FROM /* it's /x/* */ #t # c\nUPDATE t SET a = 1")) {
                assertFalse(SqlParser.isReadOnlyQuery(sql), sql);
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testTemporaryTableClassificationAfterCommentsAndComplexDeleteTargets() {
            assertFalse(SqlParser.tokenize("SELECT t.* FROM , , #tmp").contains("#tmp"));
            assertFalse(SqlParser.tokenize("SELECT x] #comment\nFROM t, #tmp").contains("#comment"));
            assertTrue(SqlParser.tokenize("SELECT x] #comment\nFROM t, #tmp").contains("#tmp"));

            for (final String sql : List.of("SELECT 'it''s /* text */' FROM /* first */ /* second */ /* third */ #tmp",
                    "DELETE TOP (2) FROM dbo.t WITH (ROWLOCK), #tmp", "DELETE FROM [dbo].[t] WITH (ROWLOCK), #tmp",
                    "MERGE INTO dbo.t WITH (HOLDLOCK) USING #tmp ON t.id = 1")) {
                assertTrue(SqlParser.tokenize(sql).contains("#tmp"), sql);
                assertEquals(sql.indexOf("#tmp"), SqlParser.indexOfToken(sql, "#tmp"), sql);
            }
        }

        @Test
        void testMemoizedBackwardSkipMatchesTheUnmemoizedWalk() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final java.lang.reflect.Method plainWalk = SqlParser.class.getDeclaredMethod("skipBackwardWhitespaceAndComments", String.class, int.class,
                    SqlParser.TokenizerConfig.class, memoClass);
            final java.lang.reflect.Method memoizedWalk = SqlParser.class.getDeclaredMethod("skipBackwardWhitespaceAndComments", String.class, int.class,
                    SqlParser.TokenizerConfig.class, memoClass, boolean.class);
            final java.lang.reflect.Constructor<?> newMemo = memoClass.getDeclaredConstructor(String.class);
            plainWalk.setAccessible(true);
            memoizedWalk.setAccessible(true);
            newMemo.setAccessible(true);
            final SqlParser.TokenizerConfig config = SqlParser.defaultTokenizerConfig();

            for (final String sql : Arrays.asList("SELECT 1 FROM t\n-- a\n# b\n#c\n#d\n", "SELECT 1 FROM t\n#d", "SELECT 1 FROM t\n#d\n#d\n")) {
                // Top-down on ONE memo: every walk below a comment line first meets the results (start and restart
                // positions) that the walks from further down recorded.
                final Object shared = newMemo.newInstance(sql);

                for (int p = sql.length() - 1; p >= 0; p--) {
                    assertEquals(plainWalk.invoke(null, sql, p, config, newMemo.newInstance(sql)), memoizedWalk.invoke(null, sql, p, config, shared, true),
                            sql + " @" + p);
                }
            }
        }
    }

    @Nested
    class FunctionNames {
        @Test
        void testFunctionNameAcrossCustomWhitespaceSeparators() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("\r\n").withSeparator("  ").build());
            final List<String> tokens = tokenizer.tokenize("SELECT COUNT\r\n  (*) FROM t");
            assertTrue(SqlParser.isFunctionName(tokens, tokens.indexOf("COUNT")));
            assertFalse(SqlParser.isFunctionName(tokens, tokens.indexOf("\r\n")));
            assertFalse(SqlParser.isFunctionName(tokens, tokens.indexOf("  ")));
            assertFalse(SqlParser.isFunctionName(List.of("COUNT", "  +", "("), 0));
        }

        @Test
        void testIsFunctionName() {
            List<String> tokens = SqlParser.tokenize("SELECT COUNT(*) FROM users");

            assertEquals("COUNT", tokens.get(2));
            assertTrue(SqlParser.isFunctionName(tokens, 2));
            assertFalse(SqlParser.isFunctionName(tokens, 0)); // "SELECT"
            assertFalse(SqlParser.isFunctionName(tokens, -1));
            assertFalse(SqlParser.isFunctionName(tokens, tokens.size()));
            assertThrows(IllegalArgumentException.class, () -> SqlParser.isFunctionName(null, 0));
        }

        @Test
        void testIsFunctionName_oracleOuterJoinMarkerIsNotFunctionCall() {
            List<String> tokens = SqlParser.tokenize("SELECT a.id(+) FROM a");

            assertTrue(tokens.contains("(+)"));
            int columnIndex = tokens.indexOf("a.id");
            assertTrue(columnIndex >= 0);
            assertFalse(SqlParser.isFunctionName(tokens, columnIndex));
        }

        @Test
        void testIsFunctionNameNotFunction() {
            List<String> tokens = SqlParser.tokenize("SELECT name FROM users");
            int nameIndex = -1;
            for (int i = 0; i < tokens.size(); i++) {
                if ("name".equals(tokens.get(i))) {
                    nameIndex = i;
                    break;
                }
            }
            assertTrue(nameIndex >= 0);
            assertFalse(SqlParser.isFunctionName(tokens, nameIndex));
        }

        @Test
        void testCallFunctionNameInsideSelectDoesNotTriggerProcedureGuard() {
            final List<String> statements = Arrays.asList(
                    "SELECT CALL(value), EXEC(value), EXECUTE(value) FROM source; "
                            + "SELECT 'CALL', '{call hidden()}', '{? = call hidden()}', [EXEC], \"EXECUTE\" /* ; EXEC hidden */",
                    "SELECT 1; -- EXEC hidden\n SELECT 2", "SELECT 1; /* {call hidden()} */ SELECT execution_time FROM audit_log");

            for (final String sql : statements) {
                assertTrue(SqlParser.isReadOnlyQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testIsFunctionNameAcrossRetainedLineComments() {
            for (final String newline : List.of("\n", "\r", "\r\n")) {
                final List<String> tokens = SqlParser.tokenizeForParameters("SELECT COUNT--note" + newline + "(*) FROM t");
                assertTrue(SqlParser.isFunctionName(tokens, tokens.indexOf("COUNT")));
                assertFalse(SqlParser.isFunctionName(tokens, tokens.indexOf("--note" + newline)));
                assertTrue(SqlParser.isFunctionName(List.of("COUNT", "/* gap */", "# note" + newline, "--more" + newline, "("), 0));
            }
            assertFalse(SqlParser.isFunctionName(List.of("COUNT", "--note", "("), 0));
        }

        @Test
        void testSingleQuotedLiteralsDoNotSupplyAliasedFunctionNames() {
            // These malformed literal(argument) inputs pin lexical hash-comment classification without asserting SQL grammar validity.
            for (final String literal : List.of("'fn'", "'f''n'", "N'fn'", "dbo.'fn'")) {
                for (final String gap : List.of("", " ", "/* name gap */")) {
                    for (final String alias : List.of(" f", " AS f", " AS [f]")) {
                        final String sql = "SELECT * FROM " + literal + gap + "(1, 2)" + alias + ", #ignored :notBound\nWHERE id = :id";
                        final IntPredicate matcher = SqlParser.hashPrefixedIdentifierMatcher(sql, SqlParser.defaultTokenizerConfig());

                        assertFalse(matcher.test(sql.indexOf("#ignored")), sql);
                        assertFalse(SqlParser.tokenize(sql).contains("#ignored"), sql);
                        assertEquals(-1, SqlParser.indexOfToken(sql, "#ignored"), sql);
                        // The '#' line is kept as written (PostgreSQL reads '#' as XOR), so its marker is ambiguous.
                        ParsedSqlTest.assertAmbiguousHashLine(sql);
                        final String markerFree = sql.replace(":notBound", "notBound");
                        assertEquals(List.of("id"), ParsedSql.parse(markerFree).namedParameters(), sql);
                        assertTrue(ParsedSql.parse(markerFree).parameterizedSql().contains("#ignored notBound\n"), sql);
                    }
                }
            }
        }

        @Test
        void testFunctionNamesIgnoreTriviaBeforeArguments() {
            // isFunctionName ignores kept block comments before '(' and rejects comment/punctuation tokens as names.
            assertTrue(SqlParser.isFunctionName(List.of("COUNT", " ", "/* c */", " ", "("), 0));
            assertFalse(SqlParser.isFunctionName(List.of("/* c */", "("), 0));
            assertFalse(SqlParser.isFunctionName(List.of("(", "("), 0));
            assertFalse(SqlParser.isFunctionName(List.of("", "("), 0));
            assertFalse(SqlParser.isFunctionName(List.of("-- c", "("), 0));
            assertFalse(SqlParser.isFunctionName(Arrays.asList("fn", null, "("), 0));
            assertTrue(SqlParser.isFunctionName(List.of("fn", "# c\n", "("), 0));
        }
    }

    @Nested
    class SelectQueries {
        @Test
        void testIsSelectQuery_selectIntoBracketTargetIsNotReadOnly() {
            // SQL Server SELECT ... INTO with a bracket-quoted target table.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT a, b INTO [new table] FROM t"));
        }

        // ----------------------------------------------------------------------------------------------
        // isSelectQuery(String)
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsSelectQuery_basic() {
            assertTrue(SqlParser.isSelectQuery("SELECT * FROM users"));
            assertTrue(SqlParser.isSelectQuery("select id, name from products"));
            assertTrue(SqlParser.isSelectQuery("   SELECT count(*) FROM orders"));
            assertFalse(SqlParser.isSelectQuery("UPDATE users SET name = 'John'"));
            assertFalse(SqlParser.isSelectQuery("INSERT INTO users VALUES (1, 'John')"));
            assertFalse(SqlParser.isSelectQuery("DELETE FROM users"));
        }

        @Test
        void testIsSelectQuery_keywordPrefixIsNotAKeyword() {
            assertFalse(SqlParser.isSelectQuery("SELECT1 * FROM t"));
            assertFalse(SqlParser.isSelectQuery("select_value FROM t"));
            assertFalse(SqlParser.isSelectQuery("WITH t AS (SELECT 1) SELECT1 FROM t"));
        }

        @Test
        void testIsSelectQuery_leadingComments() {
            assertTrue(SqlParser.isSelectQuery("-- a leading comment\nSELECT 1"));
            assertTrue(SqlParser.isSelectQuery("/* block */ SELECT 1"));
            assertTrue(SqlParser.isSelectQuery("# hash comment\nSELECT 1"));
        }

        @Test
        void testIsSelectQuery_leadingParentheses() {
            assertTrue(SqlParser.isSelectQuery("(SELECT 1)"));
            assertTrue(SqlParser.isSelectQuery("((SELECT 1))"));
            assertTrue(SqlParser.isSelectQuery("(SELECT a FROM t1) UNION ALL (SELECT a FROM t2)"));
        }

        // ----------------------------------------------------------------------------------------------
        // isSelectQuery -- mixed leading comments and parentheses
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsSelectQuery_mixedLeadingCommentsAndParens() {
            assertTrue(SqlParser.isSelectQuery("/* a */ -- b\n ( /* c */ SELECT 1 )"));
            assertTrue(SqlParser.isSelectQuery("  (  ( select 1 )  )  "));
        }

        @Test
        void testIsSelectQuery_nullAndEmpty() {
            assertFalse(SqlParser.isSelectQuery(null));
            assertFalse(SqlParser.isSelectQuery(""));
            assertFalse(SqlParser.isSelectQuery("    "));
        }

        @Test
        void testIsSelectQuery_withCte() {
            assertTrue(SqlParser.isSelectQuery("WITH t AS (SELECT 1) SELECT * FROM t"));
            assertTrue(SqlParser.isSelectQuery("WITH RECURSIVE t AS (SELECT 1) SELECT * FROM t"));
            assertTrue(SqlParser.isSelectQuery("WITH a AS (SELECT 1), b AS (SELECT 2) SELECT * FROM a, b"));
            // Data-modifying CTE body, but the top-level statement is still SELECT.
            assertTrue(SqlParser.isSelectQuery("WITH t AS (DELETE FROM x RETURNING *) SELECT * FROM t"));
            // CTE followed by DELETE is NOT a select.
            assertFalse(SqlParser.isSelectQuery("WITH t AS (SELECT 1) DELETE FROM t"));
        }

        @Test
        void testIsSelectQuery_withCteAndParenthesizedMainStatement() {
            // PostgreSQL and MySQL 8 accept a parenthesized main statement after the CTE list,
            // e.g. to combine set operations: "WITH ... (SELECT ...) UNION (SELECT ...)".
            assertTrue(SqlParser.isSelectQuery("WITH t AS (SELECT 1) (SELECT * FROM t)"));
            assertTrue(SqlParser.isSelectQuery("WITH a AS (SELECT 1), b AS (SELECT 2) (SELECT * FROM a)"));
            assertTrue(SqlParser.isSelectQuery("WITH t AS (SELECT 1) ((SELECT * FROM t))"));
            assertTrue(SqlParser.isSelectQuery("WITH t AS MATERIALIZED (SELECT 1) (SELECT * FROM t)"));
            assertTrue(SqlParser.isSelectQuery("WITH t AS (SELECT 1) (SELECT a FROM t) UNION ALL (SELECT a FROM t)"));
            assertTrue(SqlParser.isReadOnlyQuery("WITH t AS (SELECT 1) (SELECT a FROM t) UNION ALL (SELECT a FROM t)"));

            // A CTE column list is not a CTE body; only the paren after "AS (...)" starts the main statement.
            assertTrue(SqlParser.isSelectQuery("WITH t (a, b) AS (SELECT 1, 2) (SELECT a FROM t)"));

            // A parenthesized non-SELECT main statement classifies by its real verb, exactly like the
            // unparenthesized form -- never as SELECT.
            assertFalse(SqlParser.isSelectQuery("WITH t AS (SELECT 1) (DELETE FROM t)"));
            assertTrue(SqlParser.isDeleteQuery("WITH t AS (SELECT 1) (DELETE FROM t)"));
            assertFalse(SqlParser.isReadOnlyQuery("WITH t AS (SELECT 1) (DELETE FROM t)"));

            // Multi-statement: the parenthesized post-CTE verb of a later statement is still honored.
            assertTrue(SqlParser.isReadOnlyQuery("SELECT 1; WITH t AS (SELECT 1) (SELECT 2)"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; WITH t AS (SELECT 1) (DELETE FROM t)"));

            // Controls: the pre-existing accepted forms keep working.
            assertTrue(SqlParser.isSelectQuery("(SELECT * FROM t)"));
            assertTrue(SqlParser.isSelectQuery("WITH t AS (SELECT 1) SELECT * FROM t"));
        }

        @Test
        void testSelectRejectsDivergentNestedCommentReadings() {
            // Nested block comments that hide SELECT on PostgreSQL/SQL Server/H2 make leading-verb classification ambiguous.
            assertFalse(SqlParser.isSelectQuery("/* outer /* inner */ SELECT 1 */ DELETE FROM users"));
        }
    }

    @Nested
    class SyntacticReadChecks {
        // Masks that alternate between lexical modes (a backslash-escaped quote plus unrelated quoted identifiers, "$"
        // and "--") are classified once per distinct text; the answers stay the same.
        @Test
        void testAlternatingModeMasksKeepTheirClassification() {
            final String read = "SELECT \"a\", `b` FROM t WHERE x = 'a\\'b\\'c' AND y = $1 AND z = \"w\" -- k\n AND q = 1";
            assertTrue(SqlParser.isSyntacticallyReadQuery(read));
            assertTrue(SqlParser.isReadOrInsertQuery(read));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT \"a\", `b` FROM t WHERE x = 'a\\'; DELETE FROM t; -- ' AND z = \"w\" -- k\n AND q = 1"));
        }

        // an invisible format character fails closed: it keeps the statement-start state, and after a CTE list it
        // leaves the statement verb unresolved.
        @Test
        void testFormatCharacterFailsClosed() {
            for (final String format : List.of(String.valueOf((char) 0x200B), String.valueOf((char) 0xFEFF))) {
                assertAllReadGatesReject("WITH a AS (SELECT 1)" + format + "REPLACE INTO t SELECT 1");
                assertAllReadGatesReject("SELECT * FROM t WHERE x IN (" + format + "DELETE FROM t)");
                assertAllReadGatesReject("WITH a AS (SELECT 1)" + format + "SELECT 1");
                assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE x IN (" + format + "SELECT 1)"));
                assertTrue(SqlParser.isSyntacticallyReadQuery("WITH a" + format + " AS (SELECT 1) SELECT 1"));
            }
        }

        @Test
        void testIbatisMarkerSpanningLineBreakDoesNotHideStatement() {
            // Sent to MySQL as-is, "#{" is a line comment that ends at the line break.
            assertReadGatesReject("SELECT 1 #{\n; DELETE FROM t; -- }");

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE a = #{a} AND b = #{b}"));
        }

        // ----------------------------------------------------------------------------------------------
        // isSyntacticallyReadQuery(String) and its legacy alias
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsSyntacticallyReadQuery_plainSelectsHaveAcceptedShape() {
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT id FROM t WHERE x IN (SELECT max(id) FROM u)"));

            // Lexical classification deliberately cannot infer database semantics. These SELECT-shaped
            // statements may have side effects or acquire locks and still have the accepted syntax shape.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT side_effecting_function()"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t FOR UPDATE"));
        }

        @Test
        void testQualifiedAsColumnDoesNotHideFromBeforeIntoVariable() {
            // A qualified column named AS is not an alias introducer: FROM still ends the select list before INTO @v.
            for (final String sql : List.of("SELECT t.as FROM t INTO @v", "SELECT t.AS FROM t INTO @v", "SELECT db.t.as FROM db.t INTO @v",
                    "SELECT t.as /* column */ FROM t INTO @v", "SELECT t.as, t.id FROM t INTO @v, @id")) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertTrue(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            // The same column must not exempt file-writing INTO clauses from either classification mode.
            assertAllReadGatesReject("SELECT t.as FROM t INTO OUTFILE '/tmp/x'");
            assertAllReadGatesReject("SELECT t.as FROM t INTO DUMPFILE '/tmp/x'");
        }

        @Test
        void testReadChecksTreatVariableAndUnderscorePrefixesAsNames() {
            // Identifiers starting with '_' or '@' are consumed whole by clause scanners (no false positives).
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT _into outfile FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT @into outfile FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) VALUES (1)"));
        }

        // Documents the class-level note: a syntactically read statement need not be read-or-insert (PostgreSQL's non-reserved
        // INSERT used as a column name trips the read-or-insert gate's INSERT OVERWRITE / INSERT OR REPLACE scans).
        @Test
        void testSyntacticallyReadDoesNotImplyReadOrInsert() {
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT insert overwrite FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT insert overwrite FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT insert or replace FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT insert or replace FROM t"));
        }

        @Test
        void testUnbalancedParenthesisCannotHideLaterStatementFromAllowlist() {
            // Regression (2026-09-19): the top-level allowlist only split statements on ';' at
            // parenthesis depth 0, so an unbalanced '(' (e.g. from unmodelled PostgreSQL dollar-quoting)
            // hid every later statement whose verb is outside the finite mutation keyword list.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT (1; GRANT ALL ON t TO public"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT $$($$; GRANT ALL ON t TO public"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT $$($$; DO $b$ BEGIN DELETE FROM t; END $b$"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT (1; COPY t FROM '/etc/passwd'"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES ((1); UPSERT INTO t VALUES (2)"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT (1; GRANT ALL ON t TO public"));

            // No new false rejects: a non-MySQL "--(" comment is broken into " -(" under the MySQL
            // comment mode, and both statements still lead with SELECT.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a --( x\nFROM t; SELECT 2"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a --( x\nFROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT (1); SELECT (2)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT ';' ; SELECT 2"));
        }

        @Test
        void testMultiStatementGate_replaceAndTruncateFunctionsStillReadOnly() {
            // The REPLACE(...)/TRUNCATE(...) SQL functions appear mid-statement, never at a
            // statement-start position, so they must not affect classification.
            assertTrue(SqlParser.isReadOnlyQuery("SELECT REPLACE(name, 'a', 'b') FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT TRUNCATE(1.234, 2) FROM dual"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT a, REPLACE(b, 'x', 'y') FROM t WHERE c IN (SELECT d FROM e)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT REPLACE(name, 'a', 'b') FROM s"));
        }

        @Test
        void testMultiStatementGate_replaceTruncateAndDdlRejected() {
            // Regression (2026-07-03): the multi-statement sweeps only covered INSERT/UPDATE/DELETE/MERGE,
            // so a later REPLACE INTO / TRUNCATE / DDL statement slipped through both gates.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; REPLACE INTO t VALUES (1)"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; TRUNCATE TABLE t"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; DROP TABLE t"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; ALTER TABLE t ADD COLUMN c INT"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; CREATE TABLE t (c INT)"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1); REPLACE INTO t VALUES (2)"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; INSERT OR REPLACE INTO t VALUES (2)"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; TRUNCATE TABLE t"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; DROP TABLE t"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; ALTER TABLE t ADD COLUMN c INT"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; CREATE TABLE t (c INT)"));
        }

        @Test
        void testSelectListFromGluedToNonAsciiDoesNotHideInto() {
            for (final String sql : new String[] { "SELECT 1 a€from INTO t", "SELECT 1 a from INTO t", "SELECT 1 a　from INTO t", "SELECT 1 from€ INTO t" }) {
                assertReadGatesReject(sql);
                assertFalse(SqlParser.isReadOnlyQuery(sql), sql);
            }

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 AS €x FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT 1 AS €x FROM t"));
        }

        // every parenthesized OUTPUT item precedes the INSERT's source, not only the first one.
        @Test
        void testOutputListSubqueriesDoNotSettleInsertSource() {
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t OUTPUT (SELECT 1), (SELECT 2) EXEC p"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT TOP (1) INTO t OUTPUT (SELECT 1), (SELECT 2) EXEC p"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t OUTPUT inserted.a, (SELECT 2) EXEC p"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t OUTPUT (SELECT 1), (SELECT 2) SELECT execute FROM s"));
        }

        @Test
        void testClassifierOptimizationsPreserveIndependentLexicalModes() {
            for (final String sql : List.of("SELECT 1", "SELECT 'C:\\'", "SELECT :into, #{call}", "SELECT 1 -- comment\n",
                    "WITH c AS (SELECT 'x') SELECT * FROM c")) {
                assertTrue(SqlParser.isSelectQuery(sql), sql);
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
            for (final String sql : List.of("SELECT 'a\\'; DELETE FROM t; -- '", "SELECT 1--x; DELETE FROM t", "SELECT 1 /*! DELETE FROM t */",
                    "WITH c AS (DELETE FROM t RETURNING id) SELECT * FROM c", "SELECT 1 /* unfinished", "SELECT 'unfinished")) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }
            assertFalse(SqlParser.isSyntacticallyReadQuery(" INSERT INTO t VALUES ('unclosed"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1)"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT (id) DO UPDATE SET id = 2"));
        }

        @Test
        void testReadChecksStopMaskingParametersAtIgnorableCharacters() {
            // Named-parameter masking stops at identifier-ignorable control/format chars, catching SELECT :a\u0001INTO.
            assertReadGatesReject("SELECT :a\u0001INTO new_table FROM t");
            assertReadGatesReject("SELECT :a\u200BINTO new_table FROM t");
        }

        @Test
        void testNestedCommentAndArrayExpressionsAreReadQueries() {
            for (final String query : List.of("SELECT 'x\\'abc' /* nested /* hi */ */ -- '", "SELECT a--b /* outer /* inner */ /* tail */ */ FROM t",
                    "SELECT ARRAY [( SELECT 1)]", "SELECT arr[1] [( SELECT 2)]", "SELECT [subtotal (   SELECT count(*) FROM t)]")) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(query), query);
            }
        }
    }

    @Nested
    class ReadOnlyQueries {
        @SuppressWarnings("deprecation")
        @Test
        void testIsReadOnlyQueryIsCompatibilityAliasOnly() {
            final String[] sqlStatements = { null, "", "SELECT * FROM t", "SELECT side_effecting_function()", "SELECT 1; DELETE FROM t" };

            for (final String sql : sqlStatements) {
                assertEquals(SqlParser.isSyntacticallyReadQuery(sql), SqlParser.isReadOnlyQuery(sql));
            }
        }

        @Test
        void testIsReadOnlyQuery_forUpdateIsTreatedAsReadOnly() {
            // Documents current behavior: the UPDATE in "FOR UPDATE" is not a top-level statement verb
            // (it is not preceded by ';' or a CTE boundary), so a locking read is reported as read-only.
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM t WHERE id = 1 FOR UPDATE"));
        }

        @Test
        void testIsReadOnlyQuery_hashIdentifierAfterCommentsDoesNotHideMutation() {
            assertFalse(SqlParser.isReadOnlyQuery("SELECT * FROM /* temp */ #tmp; DELETE FROM users"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT * FROM -- temp\n#tmp; DELETE FROM users"));
        }

        @Test
        void testIsReadOnlyQuery_hashTokensDoNotHideFollowingMutation() {
            assertFalse(SqlParser.isReadOnlyQuery("SELECT * FROM #tmp; DELETE FROM users"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT payload #>> '{meta,status}' FROM docs; DELETE FROM docs"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM #tmp WHERE note = 'DELETE'"));
        }

        @Test
        void testIsReadOnlyQuery_identifierContainingKeywordIsReadOnly() {
            // readKeyword reads whole identifiers, so these column/table names are NOT mutation keywords.
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM update_log"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT delete_flag, merge_count FROM t"));
        }

        @Test
        void testIsReadOnlyQuery_identifierKeywordPrefixesIgnored() {
            assertTrue(SqlParser.isReadOnlyQuery("SELECT update_time FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT merge_value FROM t"));
        }

        @Test
        void testIsReadOnlyQuery_keywordHiddenByBackslashEscape() {
            // Java string -> SQL: SELECT * FROM t WHERE x = 'a\' DELETE'
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM t WHERE x = 'a\\' DELETE'"));
        }

        // ----------------------------------------------------------------------------------------------
        // isReadOnlyQuery -- keyword hidden by quote escapes / locking reads
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsReadOnlyQuery_keywordHiddenByDoubledQuoteEscape() {
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM t WHERE x = 'can''t DELETE this'"));
        }

        @Test
        void testIsReadOnlyQuery_keywordsInLiteralsAndCommentsIgnored() {
            assertTrue(SqlParser.isReadOnlyQuery("SELECT 'DELETE' FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM t -- DELETE\nWHERE x = 1"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM t /* UPDATE */ WHERE x = 1"));
        }

        @Test
        void testIsReadOnlyQuery_mutationAfterSemicolonWithCteRejected() {
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; WITH doomed AS (SELECT 1) DELETE FROM t"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; WITH changed AS (UPDATE t SET x = 1 RETURNING *) SELECT * FROM changed"));
        }

        // ----------------------------------------------------------------------------------------------
        // keyword detection ignores bracket-quoted identifiers, quoted literals, and finds post-CTE
        // mutations after a statement separator (exercises the skip-bracket / token-sequence / WITH
        // look-ahead branches of collectQueryStartKeywords / containsTokenSequence)
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsReadOnlyQuery_mutationKeywordInBracketIdentifierIsIgnored() {
            // SQL Server bracket-quoted identifiers named like keywords must not count as mutations.
            assertTrue(SqlParser.isReadOnlyQuery("SELECT [delete], [update] FROM [merge]"));
        }

        @Test
        void testIsReadOnlyQuery_mutationsAreNotReadOnly() {
            assertFalse(SqlParser.isReadOnlyQuery("UPDATE t SET x = 1"));
            assertFalse(SqlParser.isReadOnlyQuery("INSERT INTO t VALUES (1)"));
            assertFalse(SqlParser.isReadOnlyQuery("DELETE FROM t"));
            // SELECT ... INTO creates a new table.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT * INTO newt FROM t"));
            // Top-level mutation after a statement separator.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; DELETE FROM t"));
            // Data-modifying CTE.
            assertFalse(SqlParser.isReadOnlyQuery("WITH t AS (DELETE FROM x RETURNING *) SELECT * FROM t"));
        }

        @Test
        void testIsReadOnlyQuery_nullAndEmpty() {
            assertFalse(SqlParser.isReadOnlyQuery(null));
            assertFalse(SqlParser.isReadOnlyQuery(""));
        }

        @Test
        void testIsReadOnlyQuery_parenthesizedMutationAfterSemicolonRejected() {
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; (DELETE FROM t)"));
        }

        @Test
        void testIsReadOnlyQuery_postCteInsertAfterSemicolonRejected() {
            // The WITH look-ahead must detect a post-CTE INSERT that follows a leading SELECT + ';'.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; WITH x AS (SELECT 1) INSERT INTO t VALUES (1)"));
        }

        @Test
        void testIsReadOnlyQuery_selectIntoSubstringInIdentifierIsReadOnly() {
            assertTrue(SqlParser.isReadOnlyQuery("SELECT into$ FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT $into FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT [into] FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT t.into FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM $into"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT a INTO new_table FROM t"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT t.from, a INTO new_table FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT t. /* c */ into FROM t"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; SELECT a INTO new_table FROM t"));
        }

        @Test
        void testIsReadOnlyQuery_topLevelMergeAfterSemicolonRejected() {
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; MERGE INTO t USING s ON (t.id = s.id) WHEN MATCHED THEN UPDATE SET t.x = s.x"));
        }
    }

    @Nested
    class InsertQueries {
        // ----------------------------------------------------------------------------------------------
        // isInsertQuery(String)
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsInsertQuery_basic() {
            assertTrue(SqlParser.isInsertQuery("INSERT INTO users VALUES (1, 'John')"));
            assertTrue(SqlParser.isInsertQuery("insert into products (name, price) values ('Widget', 9.99)"));
            assertTrue(SqlParser.isInsertQuery("   INSERT INTO orders (order_id) VALUES (100)"));
            assertFalse(SqlParser.isInsertQuery("SELECT * FROM users"));
            assertFalse(SqlParser.isInsertQuery("UPDATE users SET name = 'John'"));
        }

        @Test
        void testIsInsertQuery_keywordPrefixIsNotAKeyword() {
            assertFalse(SqlParser.isInsertQuery("INSERT1 INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertQuery("insert_value INTO t VALUES (1)"));
        }

        @Test
        void testIsInsertQuery_nullAndEmpty() {
            assertFalse(SqlParser.isInsertQuery(null));
            assertFalse(SqlParser.isInsertQuery(""));
        }

        @Test
        void testIsInsertQuery_withCte() {
            assertTrue(SqlParser.isInsertQuery("WITH t AS (SELECT 1) INSERT INTO x SELECT * FROM t"));
        }
    }

    @Nested
    class UpdateQueries {
        // ----------------------------------------------------------------------------------------------
        // isUpdateQuery(String)
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsUpdateQuery_basic() {
            assertTrue(SqlParser.isUpdateQuery("UPDATE users SET name = 'John'"));
            assertTrue(SqlParser.isUpdateQuery("update products set price = 9.99 where id = 1"));
            assertTrue(SqlParser.isUpdateQuery("   UPDATE orders SET status = 'shipped'"));
            assertFalse(SqlParser.isUpdateQuery("SELECT * FROM users"));
            assertFalse(SqlParser.isUpdateQuery("INSERT INTO users VALUES (1, 'John')"));
            assertFalse(SqlParser.isUpdateQuery("DELETE FROM users"));
        }

        @Test
        void testIsUpdateQuery_keywordPrefixIsNotAKeyword() {
            assertFalse(SqlParser.isUpdateQuery("UPDATE1 t SET a = 1"));
            assertFalse(SqlParser.isUpdateQuery("update_log t SET a = 1"));
        }

        @Test
        void testIsUpdateQuery_leadingCommentsAndParens() {
            assertTrue(SqlParser.isUpdateQuery("-- a leading comment\nUPDATE t SET a = 1"));
            assertTrue(SqlParser.isUpdateQuery("/* block */ UPDATE t SET a = 1"));
            assertTrue(SqlParser.isUpdateQuery("# hash comment\nUPDATE t SET a = 1"));
        }

        @Test
        void testIsUpdateQuery_nullAndEmpty() {
            assertFalse(SqlParser.isUpdateQuery(null));
            assertFalse(SqlParser.isUpdateQuery(""));
            assertFalse(SqlParser.isUpdateQuery("    "));
        }

        @Test
        void testIsUpdateQuery_withCte() {
            assertTrue(SqlParser.isUpdateQuery("WITH t AS (SELECT 1) UPDATE x SET a = (SELECT 1 FROM t)"));
            assertFalse(SqlParser.isUpdateQuery("WITH t AS (SELECT 1) SELECT * FROM t"));
        }
    }

    @Nested
    class DeleteQueries {
        // ----------------------------------------------------------------------------------------------
        // isDeleteQuery(String)
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsDeleteQuery_basic() {
            assertTrue(SqlParser.isDeleteQuery("DELETE FROM users WHERE id = 1"));
            assertTrue(SqlParser.isDeleteQuery("delete from products where price < 1"));
            assertTrue(SqlParser.isDeleteQuery("   DELETE FROM orders"));
            assertFalse(SqlParser.isDeleteQuery("SELECT * FROM users"));
            assertFalse(SqlParser.isDeleteQuery("INSERT INTO users VALUES (1, 'John')"));
            assertFalse(SqlParser.isDeleteQuery("UPDATE users SET name = 'John'"));
        }

        @Test
        void testIsDeleteQuery_keywordPrefixIsNotAKeyword() {
            assertFalse(SqlParser.isDeleteQuery("DELETE1 FROM t"));
            assertFalse(SqlParser.isDeleteQuery("delete_log FROM t"));
        }

        @Test
        void testIsDeleteQuery_leadingCommentsAndParens() {
            assertTrue(SqlParser.isDeleteQuery("-- a leading comment\nDELETE FROM t"));
            assertTrue(SqlParser.isDeleteQuery("/* block */ DELETE FROM t"));
            assertTrue(SqlParser.isDeleteQuery("# hash comment\nDELETE FROM t"));
        }

        @Test
        void testIsDeleteQuery_nullAndEmpty() {
            assertFalse(SqlParser.isDeleteQuery(null));
            assertFalse(SqlParser.isDeleteQuery(""));
            assertFalse(SqlParser.isDeleteQuery("    "));
        }

        @Test
        void testIsDeleteQuery_withCte() {
            assertTrue(SqlParser.isDeleteQuery("WITH t AS (SELECT 1) DELETE FROM x WHERE id IN (SELECT 1 FROM t)"));
            assertFalse(SqlParser.isDeleteQuery("WITH t AS (SELECT 1) SELECT * FROM t"));
        }
    }

    @Nested
    class InsertOrReplace {
        @Test
        void testInsertOrReplaceSkipsARedundantLexicalMode() {
            assertTrue(SqlParser.isInsertOrReplaceQuery("INSERT OR REPLACE INTO t VALUES ('a\\\\b', `c`)"));
        }

        @Test
        void testInsertOrReplaceUsesTheSameCommentModesAsInsert() {
            final String comment = "/* outer /* inner */ text */";
            for (final String prefix : List.of(comment + " INSERT OR REPLACE", "INSERT " + comment + " OR REPLACE", "INSERT OR " + comment + " REPLACE",
                    "WITH x AS (SELECT 1) " + comment + " INSERT OR REPLACE")) {
                final String sql = prefix + " INTO t VALUES (1)";
                assertTrue(SqlParser.isInsertQuery(sql), sql);
                assertTrue(SqlParser.isInsertOrReplaceQuery(sql), sql);
            }
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT " + comment + " OR IGNORE INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT /* x /* y */ OR REPLACE */ INTO t VALUES (1)"));
        }

        @Test
        void testInsertOrReplaceQueryResolvesLeadingKeywordsAcrossLexicalModes() {
            // Only the doubled-quote reading is lexically valid here, and it sees INSERT OR REPLACE.
            assertTrue(SqlParser.isInsertOrReplaceQuery("WITH a AS (SELECT '\\'), b AS (SELECT 1) INSERT OR REPLACE INTO t VALUES (1)"));

            // The readings disagree on the statement (SELECT 1 vs INSERT OR REPLACE), as they do for isInsertQuery.
            final String ambiguous = "WITH a AS (SELECT '\\') SELECT 1 --') INSERT OR REPLACE INTO t VALUES (1)";
            assertFalse(SqlParser.isInsertQuery(ambiguous));
            assertFalse(SqlParser.isInsertOrReplaceQuery(ambiguous));

            assertTrue(SqlParser.isInsertOrReplaceQuery("insert /* c */ or -- x\nreplace into t values (1)"));
            assertTrue(SqlParser.isInsertOrReplaceQuery("INSERT OR REPLACE INTO t VALUES ('it''s')"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("REPLACE INTO t VALUES (1)"));
        }

        @Test
        void testInsertOrReplaceRejectsDisagreementOnNestedComments() {
            // multi-keyword nested-comment disagreement (INSERT vs INSERT OR REPLACE).
            assertFalse(SqlParser.isInsertOrReplaceQuery("/* outer /* inner */ INSERT INTO t VALUES (1); -- */\nINSERT OR REPLACE INTO t VALUES (1)"));
        }

        // ----------------------------------------------------------------------------------------------
        // isInsertOrReplaceQuery(String)
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsInsertOrReplaceQuery_basic() {
            assertTrue(SqlParser.isInsertOrReplaceQuery("INSERT OR REPLACE INTO t (id) VALUES (1)"));
            assertTrue(SqlParser.isInsertOrReplaceQuery("insert or replace into t (id) values (1)"));
            assertTrue(SqlParser.isInsertOrReplaceQuery("  /* c */ INSERT OR REPLACE INTO t VALUES (1)"));
            assertTrue(SqlParser.isInsertOrReplaceQuery("WITH seed AS (SELECT 1) INSERT OR REPLACE INTO t SELECT * FROM seed"));
        }

        // ----------------------------------------------------------------------------------------------
        // isInsertOrReplaceQuery -- leading line/hash comments
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsInsertOrReplaceQuery_leadingLineAndHashComments() {
            assertTrue(SqlParser.isInsertOrReplaceQuery("-- c\nINSERT OR REPLACE INTO t VALUES (1)"));
            assertTrue(SqlParser.isInsertOrReplaceQuery("# c\nINSERT OR REPLACE INTO t VALUES (1)"));
        }

        @Test
        void testIsInsertOrReplaceQuery_negativeCases() {
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT INTO t (id) VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("REPLACE INTO t (id) VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT OR ROLLBACK INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT OR REPLACE1 INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("SELECT * FROM t"));
        }

        @Test
        void testIsInsertOrReplaceQuery_nullAndEmpty() {
            assertFalse(SqlParser.isInsertOrReplaceQuery(null));
            assertFalse(SqlParser.isInsertOrReplaceQuery(""));
        }

        @Test
        void testInsertOrReplaceRequiresAgreementAcrossNestedAndFlatComments() {
            for (final String comment : List.of("-- text", "# text")) {
                final String prefix = "/* outer /* inner */ INSERT " + comment + " */\n";
                assertFalse(SqlParser.isInsertOrReplaceQuery(prefix + "INSERT OR REPLACE INTO t VALUES (1)"), comment);
                assertTrue(SqlParser.isInsertOrReplaceQuery("INSERT /* outer /* inner */ " + comment + "\n */ OR REPLACE INTO t VALUES (1)"), comment);
            }
        }

        @Test
        void testNestedCommentsBeforeInsertOrReplace() {
            final String insert = "INSERT OR REPLACE INTO t VALUES (1)";
            assertTrue(SqlParser.isInsertOrReplaceQuery("/* outer /* inner */ tail */ " + insert));
            assertTrue(SqlParser.isInsertOrReplaceQuery("/* note */ " + insert + " -- tail"));
            // A flat comment ends after "inner". With nesting, the second opener needs a second closer.
            assertTrue(SqlParser.isInsertOrReplaceQuery("/* outer /* inner */ " + insert));
            assertFalse(SqlParser.isInsertOrReplaceQuery("/* outer /* inner */ " + insert + " */ SELECT 1"));
        }
    }

    @Nested
    class ReadOrInsertQueries {
        @Test
        void testIsReadOrInsertQuery_execIdentifiersInInsertTarget() {
            // EXEC/EXECUTE only invoke a procedure in the INSERT's source position. Target tables, AS aliases
            // and target columns can use those names without changing an ordinary INSERT's classification.
            for (String sql : new String[] { "INSERT INTO t (execute) VALUES (1)", "INSERT INTO execute VALUES (1)",
                    "INSERT INTO exec (execute, exec) VALUES (1, 2)", "INSERT INTO execute (execute) SELECT execute FROM s",
                    "insert into execute (exec, execute) values (1, 2)", "INSERT execute (exec) VALUES (1)",
                    "INSERT /* target */ INTO /* name */ execute /* columns */ (exec) VALUES (1)", "INSERT INTO public.execute (exec) VALUES (1)",
                    "INSERT INTO execute . t (execute) VALUES (1)", "INSERT INTO public /* qualifier */ . execute (exec) VALUES (1)",
                    "INSERT INTO \"execute\" (execute) VALUES (1)", "INSERT INTO [execute] ([exec]) VALUES (1)", "INSERT INTO `execute` (`exec`) VALUES (1)",
                    "INSERT INTO t AS execute (exec) VALUES (1)", "INSERT INTO t AS /* alias */ exec (execute) SELECT execute FROM s",
                    "INSERT INTO execute DEFAULT VALUES", "INSERT INTO t (execute[1]) VALUES (1)", "INSERT INTO t (SELECT execute FROM s) RETURNING execute",
                    "SELECT 1; INSERT INTO execute (exec) VALUES (1); INSERT INTO t (execute) VALUES (2)" }) {
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
                assertTrue(SqlParser.tokenizer().isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testIsReadOrInsertQuery_hashIdentifierAfterCommentsDoesNotHideMutation() {
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT * FROM /* temp */ #tmp; DELETE FROM users"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT * FROM -- temp\n#tmp; DELETE FROM users"));
        }

        @Test
        void testIsReadOrInsertQuery_insertExecIsProcedureInvocation() {
            // T-SQL "INSERT ... EXEC procedure" invokes a procedure mid-statement; it must be rejected like a
            // leading EXEC, while a dot-qualified column called exec is still just an identifier.
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t EXEC dbo.proc"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t EXECUTE proc"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (a, b) EXEC('DELETE FROM x')"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO #t EXEC sp_who"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT s.exec FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT 1; SELECT 2"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t DEFAULT VALUES"));

            // The scan stops once SELECT/VALUES/DEFAULT settles the INSERT's source, so those words stay usable as
            // ordinary column and table names afterwards (PostgreSQL allows "exec"/"execute" unquoted).
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT exec FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT execute FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT a FROM exec"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) VALUES (1), (2) /* exec */"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT execute FROM s WHERE execute > 1"));

            // identifiers, variables, temp tables and markers that merely CONTAIN the keyword are not procedure calls
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO _exec VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (@exec)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO #exec VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (:exec)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO exec_log VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t1exec VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES ('exec')"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES ($exec)"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (a)EXEC p"));
        }

        // Regression: the Databricks/Delta Lake selective overwrite "INSERT INTO t REPLACE WHERE pred query" (and REPLACE USING /
        // REPLACE ON) deletes the matching rows before inserting, but was accepted as a plain insert.
        @Test
        void testIsReadOrInsertQuery_insertReplaceWhereSelectiveOverwriteRejected() {
            for (final String sql : new String[] { "INSERT INTO t REPLACE WHERE d = 1 SELECT * FROM s",
                    "INSERT INTO TABLE t REPLACE WHERE d >= '2024-01-01' SELECT * FROM s", "INSERT INTO t REPLACE USING (d) SELECT * FROM s",
                    "INSERT INTO t REPLACE ON t.d = s.d (SELECT * FROM s)", "insert into t replace /* c */ where d = 1 select * from s",
                    "WITH s AS (SELECT 1 AS d) INSERT INTO t REPLACE WHERE d = 1 SELECT * FROM s" }) {
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            // REPLACE as a function, in a literal, or followed by another word is not the clause; without an INSERT it is not either.
            for (final String sql : new String[] { "INSERT INTO t SELECT replace(a, 'x', 'y') FROM s WHERE d = 1", "INSERT INTO t VALUES ('replace where')",
                    "INSERT INTO t SELECT * FROM s replace_t WHERE d = 1", "SELECT * FROM t replace WHERE d = 1" }) {
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testIsReadOrInsertQuery_insertTargetDoesNotHideProcedureSource() {
            // Consuming an identifier slot or a column list must leave the real procedure-source slot visible,
            // including after quoted/qualified targets, table variables, comments, hints and statement boundaries.
            for (String sql : new String[] { "INSERT INTO t EXEC p", "INSERT INTO t (execute) EXEC p", "INSERT INTO t (exec, execute) EXECUTE p",
                    "INSERT INTO execute EXEC p", "INSERT execute EXECUTE p", "INSERT INTO execute (exec) EXECUTE p",
                    "INSERT INTO public.execute (exec) EXEC p", "INSERT INTO execute.t (execute) EXECUTE p", "INSERT INTO \"t\" EXEC p",
                    "INSERT INTO [t] EXEC p", "INSERT INTO `t` EXEC p", "INSERT INTO @t EXEC p", "INSERT INTO #t EXEC p", "INSERT INTO _t EXEC p",
                    "INSERT INTO t (a) /* source */ EXEC('SELECT 1')", "INSERT INTO t WITH (TABLOCK) (a) EXECUTE p", "INSERT INTO t AS execute (a) EXEC p",
                    "INSERT INTO t VALUES (1); INSERT INTO execute (exec) EXEC p", "INSERT INTO execute VALUES (1); EXEC p" }) {
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(SqlParser.tokenizer().isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testIsReadOrInsertQuery_mergeAfterSemicolonRejected() {
            // Mirror of the isReadOnlyQuery MERGE-after-';' case for the read-or-insert gate.
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; MERGE INTO t USING s ON (t.id = s.id) WHEN MATCHED THEN UPDATE SET t.x = s.x"));
        }

        @Test
        void testIsReadOrInsertQuery_mutationAfterSemicolonWithCteRejected() {
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; WITH doomed AS (SELECT 1) UPDATE t SET x = 1"));
        }

        @Test
        void testIsReadOrInsertQuery_nullAndEmpty() {
            // Empty/null does not lead with SELECT or INSERT, so it is not a read-or-insert query
            // (consistent with isReadOnlyQuery/isSelectQuery/isInsertQuery).
            assertFalse(SqlParser.isReadOrInsertQuery(null));
            assertFalse(SqlParser.isReadOrInsertQuery(""));
        }

        @Test
        void testIsReadOrInsertQuery_onConflictNamedConstraintDoNothingAllowed() {
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT ON CONSTRAINT uq DO NOTHING"));
        }

        // ----------------------------------------------------------------------------------------------
        // isReadOrInsertQuery -- ON CONFLICT shapes and plain-insert variants
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsReadOrInsertQuery_onConflictNamedConstraintDoUpdateRejected() {
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT ON CONSTRAINT uq DO UPDATE SET x = 1"));
        }

        @Test
        void testIsReadOrInsertQuery_onConflictNoTargetDoUpdateRejected() {
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT DO UPDATE SET x = 1"));
        }

        // Regression: SQLite reads DO as a column name, and a "do" column in the conflict target's index predicate left the
        // conflict clause, hiding the real DO UPDATE ("ON CONFLICT (a) WHERE do = 1 DO UPDATE ..." was accepted).
        @Test
        void testIsReadOrInsertQuery_onConflictPredicateDoColumnBeforeDoUpdateRejected() {
            for (final String sql : new String[] { "INSERT INTO t (a, do) VALUES (1, 2) ON CONFLICT (a) WHERE do = 1 DO UPDATE SET a = 3",
                    "INSERT INTO t (a, do) VALUES (1, 2) ON CONFLICT (a) WHERE do DO UPDATE SET a = 3",
                    "INSERT INTO t (a, do) VALUES (1, 2) ON CONFLICT (a) WHERE do IS NOT NULL DO UPDATE SET a = 3",
                    "INSERT INTO t (a, do) VALUES (1, 2) ON CONFLICT (a) WHERE (do) DO UPDATE SET a = 3" }) {
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            // A later, nested ON CONFLICT ... DO UPDATE after an earlier DO NOTHING is still found at its own depth.
            assertFalse(SqlParser.isReadOrInsertQuery("WITH x AS (INSERT INTO t VALUES (1) ON CONFLICT (a) DO NOTHING RETURNING a), "
                    + "y AS (INSERT INTO u VALUES (1) ON CONFLICT (b) DO UPDATE SET c = 1 RETURNING c) SELECT * FROM x"));

            // DO NOTHING stays accepted, including with RETURNING, a later statement and inside a CTE.
            for (final String sql : new String[] { "INSERT INTO t VALUES (1) ON CONFLICT (a) DO NOTHING",
                    "INSERT INTO t VALUES (1) ON CONFLICT (a) DO NOTHING RETURNING a",
                    "INSERT INTO t VALUES (1) ON CONFLICT (a) DO NOTHING; INSERT INTO u VALUES (2)",
                    "WITH x AS (INSERT INTO t VALUES (1) ON CONFLICT (a) DO NOTHING RETURNING a) SELECT * FROM x",
                    "INSERT INTO t (a, do) VALUES (1, 2) ON CONFLICT (a) WHERE do = 1 DO NOTHING" }) {
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testIsReadOrInsertQuery_onConflictPredicateDoTokenWithPunctuationAllowed() {
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT (id) WHERE do = update DO NOTHING"));
        }

        @Test
        void testIsReadOrInsertQuery_overwriteInsideStringLiteralIsAllowed() {
            // "OVERWRITE" appears only inside a string literal, so it is not an INSERT OVERWRITE clause.
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES ('OVERWRITE')"));
        }

        @Test
        void testIsReadOrInsertQuery_plainInsertWithReturningAllowed() {
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) VALUES (1) RETURNING id"));
        }

        // ----------------------------------------------------------------------------------------------
        // isReadOrInsertQuery(String)
        // ----------------------------------------------------------------------------------------------

        @Test
        void testIsReadOrInsertQuery_readsAndPlainInsertsAllowed() {
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT * FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) SELECT a FROM u"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (do, update) VALUES (1, 2)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (duplicate, key, update) VALUES (1, 2, 3)"));
            // ON CONFLICT ... DO NOTHING never overwrites existing rows.
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT (id) DO NOTHING"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT (do, update) DO NOTHING"));
        }

        @Test
        void testIsReadOrInsertQuery_selectIntoSubstringInIdentifierIsAllowed() {
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT into$ FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT $into FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT t.into FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT * FROM $into"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT a INTO new_table FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT t.from, a INTO new_table FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT t. /* c */ into FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; SELECT a INTO new_table FROM t"));
        }

        @Test
        void testIsReadOrInsertQuery_upsertsAndMutationsRejected() {
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT OR REPLACE INTO t VALUES (1)"));
            assertFalse(SqlParser.isReadOrInsertQuery("WITH seed AS (SELECT 1) INSERT OR REPLACE INTO t SELECT * FROM seed"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON DUPLICATE KEY UPDATE x = 1"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON /* c */ DUPLICATE KEY UPDATE x = 1"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT (id) DO UPDATE SET x = 1"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT (id) WHERE active DO UPDATE SET x = 1"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT OVERWRITE TABLE t SELECT * FROM s"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT * INTO newt FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("UPDATE t SET x = 1"));
            assertFalse(SqlParser.isReadOrInsertQuery("DELETE FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("MERGE INTO t USING s ON (t.id = s.id) WHEN MATCHED THEN UPDATE SET t.x = s.x"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; DELETE FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT * FROM #tmp; DELETE FROM t"));
        }

        @Test
        void testConflictUpdateRequiresAdjacentKeywords() {
            final String insert = "INSERT INTO t VALUES (1) ";
            for (final String token : List.of("42", "'literal'", "\"quoted\"", "[column]", "`key`")) {
                final String interrupted = insert + "ON " + token + " CONFLICT DO UPDATE SET x = 2";
                final String interruptedAction = insert + "ON CONFLICT DO " + token + " UPDATE SET x = 2";
                assertTrue(SqlParser.isReadOrInsertQuery(interrupted), interrupted);
                assertTrue(SqlParser.isReadOrInsertQuery(interruptedAction), interruptedAction);
                assertFalse(SqlParser.isReadOrInsertQuery(interruptedAction + " ON CONFLICT DO UPDATE SET y = 3"), token);
            }
        }
    }

    @Nested
    class BracketAndQuoteReadings {
        @Test
        void testBackslashRunsOnlyVaryTheAffectedQuoteConvention() throws Exception {
            final var axes = SqlParser.class.getDeclaredMethod("backslashQuoteAxes", String.class);
            axes.setAccessible(true);
            final String prefix = "SELECT e'C:\\dir\\file', b'bytes', \"name\", `col`";
            assertEquals(0, axes.invoke(null, prefix));
            assertEquals(0, axes.invoke(null, prefix + "\\\\'\\\\\"\\"));
            assertEquals(1, axes.invoke(null, prefix + "\\'"));
            assertEquals(2, axes.invoke(null, prefix + "\\\\\\\""));
            assertEquals(4, axes.invoke(null, prefix + "\\`"));
            assertEquals(7, axes.invoke(null, prefix + "\\\"\\'\\`"));
            assertTrue(SqlParser.isSyntacticallyReadQuery(prefix));
            assertFalse(SqlParser.hasBackslashEscapedQuote(prefix));
            assertFalse(SqlParser.hasBackslashEscapedQuote(prefix + "\\\\'\\\\\""));
            assertFalse(SqlParser.hasBackslashEscapedQuote(prefix + "\\`"));
            assertTrue(SqlParser.hasBackslashEscapedQuote(prefix + "\\'"));
            assertTrue(SqlParser.hasBackslashEscapedQuote(prefix + "\\\\\\\""));
        }

        @Test
        void testBracketPrefixesConvergingOnParenthesesStayLinear() {
            // Every raw '[' reaches the same parenthesis prefix after its comment. The complete prefix must be reused.
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final String body : List.of("[/*".repeat(16384) + "*/" + "(".repeat(16384) + "x", "[--".repeat(16384) + "\n" + "(".repeat(16384) + "x",
                        "[--".repeat(16384) + "\n" + "( /* c */ ".repeat(16384) + "x")) {
                    final String sql = "SELECT '" + body + "'";
                    assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
                    assertTrue(SqlParser.isReadOrInsertQuery(sql));
                }
            });
        }

        @Test
        void testBracketRegionBoundariesKeepExtendedAndBoundedAnswersSeparate() throws Exception {
            // The flat reading reaches UPDATE before the raw '['; the nesting reading reaches WITH after it.
            // UPDATE extends to EOF but needs RETURNING. WITH ends at ']' and must not see the later UPDATE.
            final String separate = "[/*[/* */ UPDATE x [ */ WITH x ] UPDATE ]";
            for (final boolean allowInsert : List.of(false, true)) {
                assertFalse(hasBracketedStatement(separate, allowInsert));
                assertTrue(hasBracketedStatement("[/*[/* */ UPDATE x [ */ WITH UPDATE x RETURNING y ]", allowInsert));
                assertFalse(hasBracketedStatement("[UPDATE x ] RETURNING", allowInsert));

                for (final String opener : List.of("/*", "--", "[", "'", "\"", "`", "$tag$", "$$")) {
                    assertTrue(hasBracketedStatement("[UPDATE x " + opener + " ] RETURNING", allowInsert), opener);
                }
            }
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT '" + separate + "'"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT '" + separate + "'"));
        }

        @Test
        void testBracketRegionsConvergingAfterCommentsStayLinear() {
            // Comment ends were already cached; the expensive region after their shared end must be cached too.
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final String body : List.of("[/*".repeat(32768) + "*/ UPDATE " + "x".repeat(32768),
                        "[/*[ordinary".repeat(16384) + "*/ UPDATE " + "x".repeat(16384), "[/*".repeat(16384) + "*/ " + "ordinary".repeat(16384),
                        "[/*[ordinary".repeat(16384) + "*/ " + "ordinary".repeat(16384))) {
                    final String sql = "SELECT '" + body + "]'";
                    assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
                    assertTrue(SqlParser.isReadOrInsertQuery(sql));
                }
            });
        }

        @Test
        void testBracketRegionsWithDistinctStartsShareTheirSuffix() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final String body : List.of("[/*".repeat(32768) + "*/ UPDATE x ".repeat(32768) + "]",
                        "[/*".repeat(16384) + ("*/ UPDATE x ".repeat(4096) + "] ").repeat(4), "[/*".repeat(4096) + "*/ UPDATE x ] ".repeat(4096))) {
                    final String sql = "SELECT '" + body + "'";
                    assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
                    assertTrue(SqlParser.isReadOrInsertQuery(sql));
                }
            });
        }

        @Test
        void testEquivalentMasksStillCheckDistinctModesAndVetoes() {
            final String sql = "SELECT " + "a,".repeat(256) + "1 FROM t /* \\ ' \" ` E' $ [ -- */";
            assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
            assertTrue(SqlParser.isReadOrInsertQuery(sql));
            assertTrue(BATCHES.isSyntacticallyReadQuery(sql));

            // Later quote modes and extra dialect readings must still reject, even after accepting an earlier mask.
            assertReadGatesReject("SELECT $$'$$; DELETE FROM t; -- '");
            assertReadGatesReject("SELECT * FROM #x it's\na; DELETE FROM t WHERE c = 'q' -- '");
            assertReadGatesReject("SELECT 1 -- x\r'\n; DELETE FROM t; -- '");
        }

        @Test
        void testMarkerBoundaryFailuresStayLinear() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final String markers : List.of("#{\n".repeat(32768), "#{\r".repeat(32768), "#{".repeat(32768))) {
                    for (final String closer : List.of("", "}")) {
                        final String sql = "SELECT 1\n" + markers + closer;
                        assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
                        assertTrue(SqlParser.isReadOrInsertQuery(sql));
                    }
                }
            });
        }

        @Test
        void testMarkerBoundaryRulesPreserveLineBreaksAndMetadata() throws Exception {
            assertEquals("SELECT #{      }, #{ }", mask("SELECT #{p, x=1}, #{q}", 0, 0));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT #{ user.id, jdbcType=VARCHAR }"));

            for (final String lineBreak : List.of("\n", "\r", "\r\n")) {
                final String sql = "SELECT #{p" + lineBreak + "}";
                assertSame(sql, mask(sql, 0, 0));
                assertReadGatesReject("SELECT 1\n#{" + lineBreak + "; DELETE FROM t");
            }
        }

        @Test
        void testNestedStatementChecksKeepCompanionState() {
            final String expressions = "SELECT " + "COALESCE(a,b), (c = ?),".repeat(128) + "1";
            assertTrue(SqlParser.isSyntacticallyReadQuery(expressions + " FROM t OPTION (MERGE JOIN)"));
            assertTrue(SqlParser.isReadOrInsertQuery(expressions + " FROM t WHERE (update required)"));
            assertReadGatesReject(expressions + " FROM OLD TABLE (DELETE FROM t)");
            assertReadGatesReject(expressions + " FROM NEW TABLE (WITH c AS (SELECT 1) UPDATE t SET a = 1)");
        }

        @Test
        void testBracketRegionAnswersKeepBothCommentReadings() {
            final String prefix = "SELECT '" + "[/*[ordinary".repeat(32);

            assertReadGatesReject(prefix + "*/ UPDATE t SET a = 1 RETURNING a]'");
            assertReadGatesReject(prefix + "*/ WITH c AS (SELECT 1) DELETE FROM t RETURNING *]'");
            assertFalse(SqlParser.isReadOrInsertQuery(prefix + "*/ INSERT INTO t VALUES (1) ON CONFLICT(id) DO UPDATE SET a = 1 RETURNING a]'"));
            assertReadGatesReject("SELECT * FROM [/* /* */ x */ DELETE FROM t RETURNING *]");
        }

        @Test
        void testAsciiKeywordMatchChecksBoundsBeforeReading() {
            assertTrue(SqlParser.matchesAsciiKeyword(" SeLeCt ", 1, 7, "SELECT"));
            assertFalse(SqlParser.matchesAsciiKeyword(" \u017Felect ", 1, 7, "SELECT"));
            assertFalse(SqlParser.matchesAsciiKeyword("SELECT", -1, 5, "SELECT"));
            assertFalse(SqlParser.matchesAsciiKeyword("SELECT", 1, 7, "SELECT"));
        }

        @Test
        void testBracketPrefixesKeepCommentReadingsAndDifferentDestinations() throws Exception {
            final String ordinary = "[/* a */ ((ordinary] ".repeat(1024);
            for (final boolean allowInsert : List.of(false, true)) {
                assertFalse(hasBracketedStatement(ordinary, allowInsert));
                assertTrue(hasBracketedStatement(ordinary + "[/* b */ ((DELETE FROM t RETURNING x]", allowInsert));
                assertTrue(hasBracketedStatement("[/* /* */ ((ordinary */ ((DELETE FROM t RETURNING x]", allowInsert));
                assertTrue(hasBracketedStatement("[/* /* */ ((DELETE FROM t RETURNING x */ ((ordinary]", allowInsert));
                assertFalse(hasBracketedStatement("[/* [--\n */ ((ordinary] [--\n ( /* next */ ordinary]", allowInsert));
            }
            final String insert = ordinary + "[/* b */ ((INSERT INTO t VALUES (1) RETURNING x]";
            assertTrue(hasBracketedStatement(insert, false));
            assertFalse(hasBracketedStatement(insert, true));
            assertReadGatesReject("SELECT '" + ordinary + "[/* b */ ((DELETE FROM t RETURNING x]'");
        }

        @Test
        void testBracketRegionIndexesKeepInterleavedAndDisjointAnswers() throws Exception {
            final String prefix = "[/*".repeat(16);
            final String firstRegion = "*/ UPDATE x ".repeat(8) + "] ";
            final String overlapping = prefix + firstRegion + "*/ UPDATE x ".repeat(8) + "]";
            final String withInside = prefix + firstRegion + "*/ UPDATE x ".repeat(3) + "*/ WITH x " + "*/ UPDATE x ".repeat(4) + "RETURNING y]";

            for (final boolean allowInsert : List.of(false, true)) {
                // Flat starts revisit the first region while distinct nesting starts walk backward through the second.
                assertFalse(hasBracketedStatement(overlapping, allowInsert));
                assertTrue(hasBracketedStatement(withInside, allowInsert));
                assertFalse(hasBracketedStatement(prefix + "*/ UPDATE x ] ".repeat(16), allowInsert));
                assertFalse(hasBracketedStatement(overlapping + " [update date]".repeat(256), allowInsert));
                assertTrue(hasBracketedStatement(overlapping + " [update date]".repeat(256) + " [WITH UPDATE RETURNING]", allowInsert));
            }
            assertReadGatesReject("SELECT '" + withInside + "'");

            // The last nesting start is initially checked before earlier UPDATE words enter its cached interval.
            assertFalse(hasBracketedStatement(prefix + firstRegion + "*/ UPDATE x ".repeat(7) + "*/ WITH x ] UPDATE", false));
        }

        @Test
        void testBracketRegionKeywordBoundariesAndVetoesRemainExact() throws Exception {
            for (final boolean allowInsert : List.of(false, true)) {
                for (final String word : List.of("RETURNINGly", "_RETURNING", "x1RETURNING", "_1RETURNING", "RETURNING$", "éRETURNING")) {
                    assertFalse(hasBracketedStatement("[UPDATE x " + word + "]", allowInsert), word);
                }
                // A number ends at its first letter, so a word glued to it is a word of its own.
                for (final String word : List.of("1RETURNING", "1.5RETURNING", "1e1RETURNING", "$1RETURNING")) {
                    assertTrue(hasBracketedStatement("[UPDATE x " + word + "]", allowInsert), word);
                }
                assertTrue(hasBracketedStatement("[UPDATE x returning]", allowInsert));
                assertTrue(hasBracketedStatement("[WITH DELETE RETURNING]", allowInsert));
                assertFalse(hasBracketedStatement("[WITH DELETE]", allowInsert));
                assertFalse(hasBracketedStatement("[WITH RETURNING]", allowInsert));
                // EXPLAIN executes the statement only with ANALYZE, and then needs no RETURNING.
                assertTrue(hasBracketedStatement("[EXPLAIN ANALYZE MERGE]", allowInsert));
                assertTrue(hasBracketedStatement("[EXPLAIN (analyse) DELETE]", allowInsert));
                assertFalse(hasBracketedStatement("[EXPLAIN DELETE RETURNING]", allowInsert));
                assertFalse(hasBracketedStatement("[EXPLAIN ANALYZE SELECT]", allowInsert));
                // A dollar opener inside a letter-led identifier is skipped with that identifier. Underscore- and
                // digit-led text follows the existing character scan and can expose the same raw opener.
                assertFalse(hasBracketedStatement("[UPDATE a$tag$ ] RETURNING", allowInsert));
                assertTrue(hasBracketedStatement("[UPDATE _a$tag$ ] RETURNING", allowInsert));
                assertTrue(hasBracketedStatement("[UPDATE 1$tag$ ] RETURNING", allowInsert));
            }
            assertTrue(hasBracketedStatement("[WITH INSERT RETURNING]", false));
            assertFalse(hasBracketedStatement("[WITH INSERT RETURNING]", true));
            assertFalse(hasBracketedStatement("[INSERT UPDATE]", false));
            assertFalse(hasBracketedStatement("[INSERT UPDATE]", true));
            assertTrue(hasBracketedStatement("[INSERT UPDATE RETURNING]", true));
            assertTrue(hasBracketedStatement("[INSERT RETURNING]", false));
            assertFalse(hasBracketedStatement("[INSERT RETURNING]", true));

            final String prefix = "[/*".repeat(12) + "*/ UPDATE x ".repeat(11);
            assertFalse(hasBracketedStatement(prefix + "*/ WITH INSERT]", false));
            assertTrue(hasBracketedStatement(prefix + "*/ WITH INSERT RETURNING]", false));
            assertFalse(hasBracketedStatement(prefix + "*/ INSERT UPDATE]", true));
            assertTrue(hasBracketedStatement(prefix + "*/ INSERT UPDATE RETURNING]", true));
        }

        @Test
        void testMaskingKeepsBlankRegionsAndAllocatesForDelimiters() throws Exception {
            final String blank = "SELECT ' \n\r ', [  ], #{ }";
            assertSame(blank, mask(blank, 0, 0));
            assertEquals("SELECT (,x )", mask("SELECT ([x])", 8, 0));
            assertEquals("SELECT a _ x", mask("SELECT a # x", 0, 8));
            assertEquals("SELECT _{?}", mask("SELECT #{?}", 0, 8));

            // Lexing-error exits construct a String immediately; their delimiter must force a non-null mask.
            assertEquals(" ".repeat(8), mask("SELECT '", 0, 1));
            assertEquals(" ".repeat(8), mask("SELECT [", 0, 4));
            assertEquals(" ".repeat(8), mask("SELECT :", 0, 4));
            assertEquals("SELECT 1   ", mask("SELECT 1 /*", 0, 4));
            assertEquals(" ".repeat(11), mask("SELECT 1 /*", 0, 1));
        }

        @Test
        void testRemaskingPreservesParameterBoundaryChanges() throws Exception {
            // Removing a parameter name exposes a dollar-quote opener even though the SQL contains no '#'.
            final String sql = "SELECT :x$tag$ abc x$tag$";
            final String first = mask(sql, 16, 0);
            assertEquals("SELECT : $tag$ abc x$tag$", first);
            assertNotEquals(first, mask(first, 16, 0));
            assertReadGatesReject(sql);
        }

        private boolean hasBracketedStatement(final String sql, final boolean allowInsert) throws Exception {
            final var method = SqlParser.class.getDeclaredMethod("containsBracketedDataChangeStatement", String.class, boolean.class, boolean.class);
            method.setAccessible(true);
            return (Boolean) method.invoke(null, sql, allowInsert, sql.contains("--") && QueryUtil.hasLoneCarriageReturn(sql, sql.length()));
        }

        @Test
        void testBracketRepeatedStartsSemicolonPayloadsAndHashLabelBranches() throws Exception {
            // Hits BracketStatementMemo.repeatedStarts.contains(candidateStart) and second repeatedStarts population.
            assertFalse(hasBracketedStatement("SELECT [-- [\r X\n Y]", false));
            assertFalse(hasBracketedStatement("SELECT [-- [\r X\n Y] [-- [\r Z\n W]", false));

            // Hits hasExecutableStatementAfterSemicolonInBracket: '(', '{', non-letter, and every keyword branch.
            assertAllReadGatesReject("SELECT [a; (DELETE FROM t)] FROM t");
            assertAllReadGatesReject("SELECT [a; {call p()}] FROM t");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [a; 123] FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [a; foo] FROM t"));
            for (final String tail : List.of("TABLE t", "VALUES (1)", "UPSERT INTO t VALUES (1)", "TRUNCATE t", "CALL p()", "EXEC p", "EXECUTE p", "GRANT ALL",
                    "REVOKE ALL", "COPY t", "DO $$ $$", "SET a = 1", "BEGIN", "EXPLAIN SELECT 1")) {
                assertAllReadGatesReject("SELECT [a; " + tail + "] FROM t");
            }

            // Bracket word kinds, RawCommentSkipper non-comment '/' and '-', unclosed nested comments, and ambiguous brackets.
            assertAllReadGatesReject("SELECT [WITH c AS (UPSERT INTO t VALUES (1) RETURNING *) SELECT 1]");
            assertFalse(hasBracketedStatement("SELECT [/* a */ /] FROM t", false));
            assertFalse(hasBracketedStatement("SELECT [/* a */ -] FROM t", false));
            assertAllReadGatesReject("SELECT [/*");
            assertAllReadGatesReject("SELECT [/* /* */");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [UPSERT foo] FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a[1] [b] FROM t"));
            assertAllReadGatesReject("SELECT [(WITH c AS (DELETE FROM t RETURNING *) SELECT 1)] FROM t");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [DELETE r] FROM t"));

            // Empty/bare leading verbs, containsNonMarkerHash at EOF, and tsqlHashLabelColon branches.
            assertFalse(SqlParser.isSyntacticallyReadQuery("   "));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 #"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("#"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("#x / y\nSELECT 1"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("#x - y\nSELECT 1"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("#x:"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("#x::int\nSELECT 1"));

            // Wave 2: tsqlHashLabelColon reached in READING_TSQL_HASH after a valid first statement, multiple BracketRegions,
            // and followsOpeningParenthesis with '/' and block comments.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1; #abc"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1; #x   "));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1; #x:"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1; #x::int\nSELECT 2"));
            assertFalse(hasBracketedStatement("SELECT [UPDATE a] [DELETE b] [INSERT c]", false));
            assertAllReadGatesReject("SELECT (a / [b; DELETE FROM t])");
            assertAllReadGatesReject("SELECT (/* a * b */ [c; DELETE FROM t])");
            assertAllReadGatesReject("SELECT (*/ [b; DELETE FROM t])");
        }

        private String mask(final String sql, final int quoteMode, final int reading) throws Exception {
            final Class<?> memoType = Class.forName("com.landawn.abacus.query.SqlParser$HashScanMemo");
            final var method = SqlParser.class.getDeclaredMethod("maskQuotedRegionsForClassification", String.class, SqlParser.TokenizerConfig.class, int.class,
                    boolean.class, memoType, int.class);
            method.setAccessible(true);
            return (String) method.invoke(null, sql, SqlParser.defaultTokenizerConfig(), quoteMode, false, null, reading);
        }
    }

    @Nested
    class NestedStatements {
        @Test
        void testHashTempTableAfterDoubledQuoteIdentifierDoesNotHideMutation() {
            final String sql = "SELECT * FROM \"strange\"\"table\", #tmp; DELETE FROM users";
            final List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("#tmp"), tokens.toString());
            assertFalse(SqlParser.isReadOnlyQuery(sql));
            assertFalse(SqlParser.isReadOrInsertQuery(sql));
        }

        // Regression: the CockroachDB bracket check rescanned the rest of a run of comment lines for every '[' inside one
        // ("-- [\n" x 16000, 80 KB: about 4 s per gate); the skip result after each comment end is now cached.
        @Test
        void testBracketCheckOverCommentRunIsLinear() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final String unit : new String[] { "-- [\n", "--[\n", "\n--[\n", "/* [ */\n-- [\n" }) {
                    final String sql = "SELECT 1 " + unit.repeat(16000);
                    assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
                    assertTrue(SqlParser.isReadOrInsertQuery(sql));
                }
            });

            // A statement source after such a run, or after a comment shared with an earlier bracket, is still found.
            assertAllReadGatesReject("SELECT * FROM [" + "-- [\n".repeat(100) + "DELETE FROM t RETURNING *]");
            assertAllReadGatesReject("SELECT 1 -- [\n" + "-- [\n".repeat(100) + "/* [ */ DELETE FROM t RETURNING *]");
        }

        // Regression: CockroachDB runs a statement used as a data source in square brackets, which the other readings take as
        // a quoted name or an array subscript.
        @Test
        void testBracketedDataChangeStatementSourceIsRejected() {
            for (final String sql : new String[] { "SELECT * FROM [DELETE FROM t RETURNING *]", "SELECT * FROM [UPDATE t SET a = 1 RETURNING a]",
                    "SELECT * FROM [ /* c */ upsert INTO t VALUES (1) RETURNING id ]", "SELECT * FROM [DELETE FROM t WHERE a = ']' RETURNING *]",
                    "SELECT * FROM [DELETE FROM t WHERE a = ARRAY[1] RETURNING *]" }) {
                assertAllReadGatesReject(sql);
            }

            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM [INSERT INTO t VALUES (1) RETURNING *]"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT * FROM [INSERT INTO t VALUES (1) RETURNING *]"));

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [Update Date], [Delete Flag] FROM [dbo].[t]"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t ([Update Date]) VALUES (1) RETURNING id"));
        }

        // Regression: CockroachDB nests block comments and accepts a parenthesized query or EXPLAIN ANALYZE (which runs the
        // statement) as a bracketed statement source; "[/* /* */ x */ DELETE ...]", "[(WITH d AS (DELETE ...) ...)]" and
        // "[EXPLAIN ANALYZE DELETE ...]" were accepted.
        @Test
        void testBracketedStatementSourceAfterNestedCommentParenthesisOrExplainIsRejected() {
            for (final String sql : new String[] { "SELECT * FROM [/* /* */ x */ DELETE FROM t RETURNING *]",
                    "SELECT * FROM [/* /* */ x */ WITH c AS (SELECT 1) DELETE FROM t RETURNING *]",
                    "SELECT * FROM [(WITH d AS (DELETE FROM t RETURNING *) SELECT * FROM d)]",
                    "SELECT * FROM [ ( (WITH d AS (UPDATE t SET a = 1 RETURNING a) SELECT 1))]", "SELECT * FROM [EXPLAIN ANALYZE DELETE FROM t]" }) {
                assertAllReadGatesReject(sql);
            }

            for (final String sql : new String[] { "SELECT * FROM [((WITH x AS (SELECT 1) SELECT * FROM x))]",
                    "SELECT * FROM [WITH d AS (SELECT 1) SELECT * FROM d]", "SELECT * FROM [EXPLAIN SELECT 1]", "SELECT a[(1)], [(Update Date)] FROM t" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // Regression: the bracketed statement-source check rescanned to the end of the text for every '[' ("[DELETE x" x 32000 in a
        // literal: 21.8 s; "[/*" x 32000: 5 s; 8000 "[update-N]" names: 1 s).
        @Test
        void testBracketedStatementSourceScanIsLinear() {
            final StringBuilder names = new StringBuilder("SELECT ");

            for (int i = 0; i < 8000; i++) {
                names.append(i == 0 ? "" : ", ").append("[update-").append(i).append(']');
            }

            final String manyNames = names.append(" FROM [dbo].[T]").toString();

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t WHERE a = '" + "[DELETE x".repeat(32000) + "'"));
                assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t WHERE a = '" + "[/*".repeat(32000) + "*/'"));
                assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t WHERE a = '" + "[--".repeat(32000) + "'"));
                SqlParser.isReadOrInsertQuery("SELECT 1 FROM t WHERE a = " + "[DELETE ' ".repeat(16000));
                assertTrue(SqlParser.isSyntacticallyReadQuery(manyNames));
                assertTrue(SqlParser.isReadOrInsertQuery(manyNames));
                assertTrue(BATCHES.isReadOrInsertQuery(manyNames.replace("SELECT", "INSERT INTO t (").replace(" FROM [dbo].[T]", ") VALUES (1) RETURNING id")));
            });
        }

        // Regression: the CockroachDB bracket check skipped a RETURNING glued to a number ("1RETURNING"), which a number ends
        // at its first letter, so "[DELETE FROM t WHERE id = 1RETURNING *]" was accepted as a read.
        @Test
        void testBracketedStatementSourceWithReturningGluedToNumberIsRejected() {
            for (final String sql : new String[] { "SELECT * FROM [DELETE FROM t WHERE id = 1RETURNING *]",
                    "SELECT * FROM [DELETE FROM t WHERE id = 1.5RETURNING *]", "SELECT * FROM [DELETE FROM t WHERE id = 1e1RETURNING *]",
                    "SELECT * FROM [UPDATE t SET a = 1 WHERE id = 1RETURNING a]", "SELECT * FROM [DELETE FROM t WHERE id = 0x1fRETURNING *]" }) {
                assertAllReadGatesReject(sql);
            }

            // A word glued to an identifier is still one identifier.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM [DELETE FROM t WHERE id = t1returning]"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT * FROM [DELETE FROM t WHERE id = t1returning]"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM [DELETE FROM t WHERE id = _1RETURNING]"));
        }

        // Regression: the bracket-as-punctuation reading blanked '[', so "([Update Date])" read as an UPDATE nested in parentheses and
        // everyday T-SQL with a temp table or a LIKE pattern (which enable that reading) was rejected.
        @Test
        void testBracketNameAfterOpeningParenthesisIsNotANestedStatement() {
            for (final String sql : new String[] { "SELECT MAX([Update Date]) FROM #tmp", "SELECT COUNT([Update Date]) FROM t WHERE name LIKE '[a-c]%'",
                    "SELECT ISNULL([Delete Flag], 0) FROM [dbo].[Sales-Data]", "SELECT * FROM #t WHERE ([Merge Key] = 1)",
                    "SELECT ([Update Date]) FROM t -- it's\r\n", "SELECT [Name] FROM t WHERE [Name] IN (SELECT [Name] FROM #names) AND ([Update Date] IS NULL)",
                    "SELECT * FROM t WHERE ( [Delete Flag] IS NULL) AND name LIKE '[a-c]%'", "SELECT a FROM t WHERE ([delete] IS NULL) AND b LIKE '[0-9]'" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO #log ([Update Date], [Name]) VALUES ('2020-01-01', 'x')"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO [dbo].[Audit-Log] ([Delete Flag]) VALUES (1)"));
            // CockroachDB still runs a parenthesized bracket statement source.
            assertAllReadGatesReject("SELECT * FROM ([DELETE FROM t RETURNING *])");
        }

        @Test
        void testClassificationDoesNotLetPostgresArraysDollarQuotesOrNestedCommentsHideStatements() {
            // PostgreSQL ARRAY[...] / subscripts: '[' is not a quoted identifier there.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT ARRAY[']'] ; DELETE FROM t; -- '"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT j[']'] FROM t; DELETE FROM t; -- '"));
            // Nested arrays: "]]" is not an escaped ']' there.
            assertReadGatesReject("SELECT ARRAY[ARRAY[1]]; DELETE FROM t; SELECT ARRAY[1]");
            assertReadGatesReject("SELECT ARRAY[ARRAY[1]]; DELETE FROM t -- ]");
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (ARRAY[ARRAY[1]]); DELETE FROM t; SELECT ARRAY[1]"));
            // PostgreSQL dollar quoting.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT $$'$$; DELETE FROM t; -- '"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT $a$'$a$; DELETE FROM t; -- '"));
            // PostgreSQL / SQL Server nested block comments.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1 /* /* */ ' */ ; DELETE FROM t; -- '"));

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [it's] FROM t WHERE x = 'y'"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [a] FROM [dbo].[t]"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT ARRAY['a', 'b'], a[1:2] FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT ARRAY[[1,2],[3,4]] AS m"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $$it's$$ FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a FROM v$session WHERE x = $1"));
        }

        // Regression: DB2/H2 data-change delta tables and SQL Server composable DML run a data-change statement nested in
        // parentheses inside a query (H2-verified to delete, update, insert and merge rows).
        @Test
        void testDataChangeStatementNestedInParenthesesIsRejected() {
            for (final String sql : new String[] { "SELECT * FROM OLD TABLE (DELETE FROM t)", "SELECT * FROM NEW TABLE (UPDATE t SET a = 0)",
                    "SELECT * FROM FINAL TABLE (MERGE INTO t KEY(id) VALUES (1, 99))",
                    "SELECT * FROM t WHERE id IN (SELECT id FROM OLD TABLE (DELETE FROM t WHERE id = 2))",
                    "WITH d AS (SELECT * FROM OLD TABLE (DELETE FROM t)) SELECT * FROM d", "(SELECT * FROM OLD TABLE (DELETE FROM t))",
                    "select * from old table /* x */ (delete from t)", "SELECT 1 FROM t UNION ALL SELECT * FROM OLD TABLE(DELETE FROM t)",
                    "SELECT * FROM OLD TABLE (DELETE FROM t WHERE id = 1)", "SELECT * FROM FINAL TABLE (UPDATE t SET a = 1)",
                    "SELECT * FROM FINAL TABLE (MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN DELETE)",
                    "SELECT * FROM (WITH x AS (SELECT 1) DELETE FROM t RETURNING *) s", "WITH x AS (UPSERT INTO t VALUES (1) RETURNING *) SELECT * FROM x" }) {
                assertAllReadGatesReject(sql);
            }

            // A nested INSERT is an insert: the read gate rejects it, the read-or-insert gate accepts it like a top-level one.
            for (final String sql : new String[] { "SELECT * FROM FINAL TABLE (INSERT INTO t VALUES (4, 40))",
                    "SELECT * FROM NEW TABLE (INSERT INTO t VALUES (1))" }) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
                assertTrue(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            for (final String sql : new String[] { "INSERT INTO t SELECT id + 10, a FROM OLD TABLE (UPDATE t SET a = 0)",
                    "INSERT INTO log SELECT * FROM OLD TABLE (DELETE FROM t)", "INSERT INTO x SELECT a FROM (DELETE FROM t OUTPUT deleted.a) AS d",
                    "INSERT INTO x SELECT * FROM (UPDATE t SET a=1 OUTPUT inserted.*) u",
                    "INSERT INTO x (a) SELECT a FROM (MERGE t USING s ON 1=1 WHEN MATCHED THEN DELETE OUTPUT deleted.a) AS c(a)" }) {
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            // Functions and columns that merely share a verb's name stay accepted.
            for (final String sql : new String[] { "SELECT INSERT('abc', 1, 1, 'x')", "SELECT (INSERT('abc', 1, 1, 'x')) FROM t",
                    "SELECT (update + 1), f(delete), (merge) FROM t WHERE (insert = 1)", "SELECT * FROM t WHERE (update.x = 1)",
                    "SELECT REPLACE(a, 'x', 'y'), (TRUNCATE(a, 2)) FROM t", "SELECT * FROM TABLE(x INT = (1, 2))", "SELECT * FROM t FOR UPDATE" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (update, delete) VALUES (1, 2)"));
        }

        @Test
        void testGluedBracketKeepsSqlServerIdentifierReadingInReadGates() {
            // SQL Server reads a['] as column a aliased by the bracket identifier ['], so the DELETE runs; the
            // tokenizer's subscript reading of a '[' glued to an identifier must not replace that reading in the gates.
            assertReadGatesReject("SELECT a[']; DELETE FROM t; --']");
            assertReadGatesReject("SELECT a[']; DELETE FROM t; SELECT ']'");

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT col[x]]y] FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a[1], b[2:3] FROM t WHERE c = 'd'"));
        }

        @Test
        void testMutationChecksKeepTheWholeSelectListAndLookInsideLaterArrayElements() {
            for (final String sql : List.of("SELECT 1 AS from INTO new_t", "SELECT a IS DISTINCT\u00A0FROM b INTO new_t FROM t",
                    "SELECT a IS NOT DISTINCT /* gap */\u00A0FROM b INTO new_t FROM t", "SELECT ARRAY[1, (SELECT MAX(a) FROM OLD TABLE (DELETE FROM t))]",
                    "SELECT ARRAY[1, (SELECT MAX(a) FROM FINAL TABLE (UPDATE t SET a = 1))]")) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
            }
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT ARRAY[1, (SELECT MAX(a) FROM t)]"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT [Update Date (UTC)] FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a IS DISTINCT FROM b AS flag FROM t"));
        }

        // Regression: H2, SQL Server and PostgreSQL nest block comments. A quote mode that hides the nested comment in a literal
        // stayed valid, and the non-nesting MySQL/SQLite readings ended it at its first "*/", so the ')' inside it closed the
        // delta-table group early and hid the DELETE or the companion word (H2-verified to update, delete, merge and insert rows).
        @Test
        void testNestedBlockCommentCannotHideNestedStatement() {
            for (final String sql : new String[] { "SELECT '\\' AS c, x.* FROM NEW TABLE (UPDATE t /* /* */ ) */ SET a = 0) x -- '",
                    "SELECT '\\' AS c, x.* FROM OLD TABLE (DELETE /* /* */ ) */ FROM t) x -- '",
                    "SELECT '\\' AS c, x.* FROM FINAL TABLE (MERGE /* /* */ ) */ INTO t KEY(id) VALUES (1, 99)) x -- '",
                    "SELECT $$ ' $$ AS c, x.* FROM NEW TABLE (UPDATE t /* /* */ ) */ SET a = 0) x -- '",
                    "SELECT $a$ ' $a$ /* /* */ */ ; DELETE FROM t ; --'" }) {
                assertAllReadGatesReject(sql);
            }

            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT '\\' AS c, x.* FROM FINAL TABLE (INSERT /* /* */ ) */ INTO t VALUES (4, 40)) x -- '"));
            // SQL Server composable DML has the same shape.
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO x SELECT '\\' AS c, d.a FROM (DELETE /* /* */ ) */ FROM t OUTPUT deleted.a) AS d -- '"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 /* one */ FROM t /* two */"));
        }

        // Regression: H2's MySQL mode runs REPLACE INTO in a delta table ("SELECT * FROM FINAL TABLE (REPLACE INTO t VALUES (1, 99))"
        // replaced the row, H2-verified), but REPLACE was not checked as a nested verb.
        @Test
        void testNestedReplaceIsRejected() {
            assertAllReadGatesReject("SELECT * FROM FINAL TABLE (REPLACE INTO t VALUES (1, 99))");
            assertAllReadGatesReject("SELECT * FROM NEW TABLE (\u000CREPLACE INTO t VALUES (1, 99) )");

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT REPLACE(a, 'x', 'y'), (REPLACE(a, 'b', 'c')), (replace IS NULL) FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT REPLACE(a, 'x', 'y'), (REPLACE(a, 'b', 'c')), (replace IS NULL) FROM t"));
        }

        // Regression: each "(WITH" resolved its CTE list by scanning to the end of the text, so nested or unbalanced "(WITH" lists took
        // quadratic time ("(WITH " x 16000: 22.8 s); the lists are now resolved in the single scan, one parenthesis group at a time.
        @Test
        void testNestedWithListsResolveInLinearTime() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final String sql : new String[] { "SELECT 1 FROM t WHERE a IN " + "(WITH ".repeat(16000),
                        "SELECT 1 FROM t WHERE a IN " + "(WITH c AS (SELECT a FROM t WHERE b IN ".repeat(2000),
                        "SELECT 1 FROM t WHERE a IN " + "x AS (WITH ".repeat(16000),
                        "SELECT 1 FROM t WHERE a IN " + "x AS (WITH a AS (SELECT 1) ".repeat(8000) }) {
                    SqlParser.isSyntacticallyReadQuery(sql);
                    SqlParser.isReadOrInsertQuery(sql);
                }
            });

            for (final String sql : new String[] { "SELECT * FROM OLD TABLE (WITH x AS (SELECT 1) DELETE FROM t)",
                    "SELECT * FROM NEW TABLE (WITH x AS (SELECT 1) (UPDATE t SET a = 1))",
                    "WITH a AS (WITH b AS (SELECT 1) DELETE FROM t RETURNING *) SELECT * FROM a",
                    "WITH a AS (WITH b AS (SELECT 1) (DELETE FROM t RETURNING *)) SELECT * FROM a",
                    "WITH a AS (WITH b AS (SELECT 1) UPSERT INTO t VALUES (1) RETURNING *) SELECT * FROM a",
                    "SELECT * FROM t WHERE x IN (WITH RECURSIVE r (n) AS (SELECT 1) DELETE FROM t RETURNING *)" }) {
                assertAllReadGatesReject(sql);
            }

            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM (WITH x AS (SELECT 1) INSERT INTO t SELECT * FROM x RETURNING *) s"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT * FROM (WITH x AS (SELECT 1) INSERT INTO t SELECT * FROM x RETURNING *) s"));

            for (final String sql : new String[] { "WITH a AS (WITH b AS (SELECT 1) SELECT * FROM b) SELECT * FROM a",
                    "SELECT * FROM t WHERE a IN (WITH x AS (SELECT 1) SELECT * FROM x)",
                    "SELECT * FROM t WHERE a IN (WITH delete AS (SELECT 1) SELECT * FROM delete)" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // Controls: ordinary SEARCH/CYCLE clauses keep SELECT and INSERT accepted and UPDATE rejected.
        @Test
        void testOrdinarySuffixesPreserveQueryAndMutationControls() {
            for (final String suffix : List.of("SEARCH BREADTH FIRST BY id SET ord ", "CYCLE id SET seen USING path ")) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(RECURSIVE_CTE + suffix + "SELECT * FROM c"));
                assertTrue(SqlParser.isReadOrInsertQuery(RECURSIVE_CTE + suffix + "INSERT INTO target SELECT id FROM c"));
                assertFalse(SqlParser.isReadOrInsertQuery(RECURSIVE_CTE + suffix + "UPDATE target SET x = 1"));
            }
        }

        @Test
        void testPostgresSubscriptCannotPoseAsBracketIdentifierToHideStatement() {
            // "[b[1]]" reads as ONE bracket identifier (with "]]" as an escaped ']') that swallows "; DELETE ...",
            // while PostgreSQL reads nested / jsonb subscripts and runs the DELETE.
            for (final String sql : new String[] { "SELECT a[b[1]] FROM t; DELETE FROM t; SELECT c[1] FROM t",
                    "SELECT j[' ]'] FROM t; DELETE FROM t; SELECT ' -- '", "SELECT a[1 /* ] ' */ ] FROM t; DELETE FROM t; SELECT ' -- '" }) {
                assertReadGatesReject(sql);
            }

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [a;b], [it's], [x]]y] FROM [dbo].[t] WHERE [c] = 'd'; SELECT 1"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT ';', [a;b] FROM t /* ; DELETE */"));
        }

        @Test
        void testReadChecksAcceptBracketedNamesInMixedDialectText() {
            // Unambiguous T-SQL bracket identifiers stay accepted alongside #temp, CRLF comments, and dollar quotes.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [into] FROM #temp"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [into]\r\n-- note\r\nFROM users"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [into], $$x$$ FROM users"));
        }

        @Test
        void testReadChecksDistinguishDeltaTableUpdatesFromJsonValues() {
            // DB2 delta-table UPDATE on a table named "value" is rejected, while JSON_OBJECT(update VALUE 1) remains accepted.
            assertReadGatesReject("SELECT * FROM FINAL TABLE (UPDATE value v SET a = 1)");
            assertReadGatesReject("SELECT * FROM NEW TABLE (UPDATE value AS v SET a = 1)");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT JSON_OBJECT(update VALUE 1) FROM t"));
        }

        @Test
        void testReadChecksRejectNestedWritesToTableNamedValue() {
            // DML targeting a table named "value" with VALUES/SELECT/DEFAULT/TABLE/EXEC is rejected.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM (REPLACE value VALUES (1))"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT * FROM (REPLACE value VALUES (1))"));
            for (final String sql : List.of("SELECT * FROM FINAL TABLE (INSERT value VALUES (1))", "SELECT * FROM FINAL TABLE (INSERT value SELECT 1)",
                    "SELECT * FROM FINAL TABLE (INSERT value DEFAULT VALUES)")) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
            }
        }

        @Test
        void testUnclosedBracketsNestedArraysAndHashBracketInto() {
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT [unfinished"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT [unfinished"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("INSERT INTO [unfinished"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO [unfinished"));

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT ARRAY[[1, 2], [3, 4]] FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT ARRAY[[1, 2], [3, 4]] FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [a]] FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT [a]] FROM t"));

            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1 # [ INTO new_table FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1 # [ INTO new_table FROM t"));
        }

        @Test
        void testCockroachLoneCrDoesNotEndLineCommentInBracketedStatementSource() {
            // CockroachDB ends a "--" comment only at '\n' and nests block comments, so each bracketed source below
            // starts at its data-change statement there, not at the text after the lone '\r'.
            for (final String sql : new String[] { "SELECT * FROM [--\rSELECT 1\nDELETE FROM t RETURNING *]",
                    "SELECT * FROM [--\rx\nUPDATE t SET a = 1 RETURNING *]", "SELECT * FROM [--\rx\nEXPLAIN ANALYZE DELETE FROM t]",
                    "SELECT * FROM [--\rx\nUPSERT INTO t VALUES (1) RETURNING *]", "SELECT * FROM [/* /* */ */--\rx\nDELETE FROM t RETURNING *]" }) {
                assertReadGatesReject(sql);
                assertFalse(SqlParser.isReadOnlyQuery(sql), sql);
            }

            // An INSERT source is still a read-or-insert statement, but not a read.
            final String insert = "SELECT * FROM [--\rx\nINSERT INTO t VALUES (1) RETURNING *]";
            assertFalse(SqlParser.isSyntacticallyReadQuery(insert));
            assertTrue(SqlParser.isReadOrInsertQuery(insert));
        }

        @Test
        void testStandardStringEndingInBackslashDoesNotHideMutationClauses() {
            final char backslash = (char) 92;
            final String pathLiteral = "'C:" + backslash + "'";

            // Backslash does not escape the quote in standard-conforming PostgreSQL strings, SQL
            // Server, Oracle, or MySQL's NO_BACKSLASH_ESCAPES mode. The safety scanners used to apply
            // only the MySQL interpretation and swallowed everything following this literal.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT " + pathLiteral + " INTO backup_table"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (p) VALUES (" + pathLiteral + ") ON DUPLICATE KEY UPDATE p = 1"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (p) VALUES (" + pathLiteral + ") ON CONFLICT (p) DO UPDATE SET p = 1"));

            // A later quote inside a comment must not make the backslash interpretation win for an
            // earlier literal and hide executable text under standard quote rules.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT " + pathLiteral + " INTO backup_table -- '"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (p) VALUES (" + pathLiteral + ") ON CONFLICT (p) DO UPDATE SET p = 1 -- '"));

            assertTrue(SqlParser.isReadOnlyQuery("SELECT " + pathLiteral + ", 'x'"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT 'can" + backslash + "'t'"));
        }

        // The quoted-literal guard above has an exact analogue for bracket-quoted identifiers: an unterminated
        // "[" swallows everything after it, so a hash-operator comment containing one could still hide a
        // trailing "; DELETE ..." from the read-only gate.
        @Test
        void testUnterminatedBracketIdentifierCannotHideATrailingStatementFromTheReadOnlyGate() {
            for (final String lead : new String[] { "#", "##", "###", "#>", "#-", "#>>" }) {
                final String sql = "SELECT * FROM t " + lead + " see [JIRA-1 for why\n; DELETE FROM t";
                assertFalse(SqlParser.isReadOnlyQuery(sql), "read-only gate must not accept: " + sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), "read-or-insert gate must not accept: " + sql);
            }

            // A balanced bracket is unaffected, in the comment and as a real quoted identifier.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT * FROM t ## see [JIRA-1] for why\n; DELETE FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT [id], [name] FROM [dbo].[users]"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT [a]]b] FROM t"));
        }

        @Test
        void testBracketAfterNestedDeleteOrUpdateTarget() {
            // Only a statement keyword immediately after the bracket distinguishes these
            // ambiguous targets from a subscript on a qualified column.
            for (final String target : List.of(".t[x]", ".t [x]", ".dbo.t /*c*/ [x] /*c*/")) {
                for (final String statement : List.of("DELETE " + target + " OUTPUT deleted.a", "UPDATE " + target + " SET a = 1 OUTPUT inserted.a")) {
                    final String sql = "INSERT INTO log SELECT * FROM (" + statement + ") x";
                    assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                    assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
                    assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM (" + statement + ") x"), statement);
                }
            }
            for (final String column : List.of("delete.x[i]", "update.x [1]", "delete.x[i][j]", "update.x[i][j]")) {
                final String sql = "SELECT * FROM t WHERE (" + column + " = 2)";
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
            // The read-or-insert contract allows a nested INSERT.
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO log SELECT * FROM (INSERT .t[x] (a) OUTPUT inserted.a VALUES (1)) x"));
        }

        @Test
        void testH2DoubleSlashReadingAlsoReadsBracketsAsQuotedNames() {
            // H2's MSSQLServer mode reads [...] as a quoted name while "//" is still a line comment: the quote or "/*"
            // after "//" is commented out there, so the DELETE the other readings hide inside it runs.
            for (final String sql : new String[] { "SELECT 1 AS [/*] // '\n; DELETE FROM t; -- ' */", "SELECT 1 AS [a'] ; DELETE FROM t// '*-- ",
                    "SELECT 1[-- ] ; DELETE FROM t// '*/}$a$", "SELECT 1 AS [a'] // \"\n; DELETE FROM t // ' \"",
                    "SELECT 1 AS [a\"] // '\n; DELETE FROM t // \" '" }) {
                assertAllReadGatesReject(sql);
            }

            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT 1 AS ['] ; DELETE FROM t;//'"));
            assertFalse(BATCHES.isReadOrInsertQuery("INSERT INTO t SELECT 1 AS ['] ; DELETE FROM t;//'"));

            for (final String sql : new String[] { "SELECT [a] FROM t // note", "SELECT a[1] FROM t // x", "SELECT 1 AS [a'] // \"\n; SELECT 2 // ' \"" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testMySqlHashCommentReadingCannotHideMutation() {
            // SQL Server reads an anchored "#name" (or the "?#" operator) as SQL; MySQL/MariaDB read the rest of that
            // line as a comment, hiding the quote/comment opener that the SQL Server reading uses to swallow the DELETE.
            for (final String sql : new String[] { "SELECT * FROM #x it's\na; DELETE FROM t WHERE c = 'q' -- '",
                    "SELECT * FROM a, #x it's\nb; DELETE FROM t WHERE c = 'q' -- '", "SELECT * FROM a JOIN #x it's\nb ON 1=1; DELETE FROM t WHERE c = 'q' -- '",
                    "SELECT * FROM #x /*\na; DELETE FROM t WHERE c = 1 -- */", "SELECT * FROM #x `\na; DELETE FROM t WHERE c = `q` -- `",
                    "SELECT * FROM #x /*\na; UPDATE t SET c = 1 -- */", "SELECT a = ?# 'x\n; DELETE FROM t WHERE c = ' -- '",
                    // MySQL's "--x" (no space) is not a comment; masking and the clause scanners disagreed on the '#'
                    "SELECT 1 --@from #t2 it's\n; DELETE FROM t WHERE b = 'q' -- '\nAND c = 1 --CONCAT('\n')",
                    // the same disagreement under NO_BACKSLASH_ESCAPES
                    "SELECT 'a\\'' --x' FROM #t2 it's\ndual; DELETE FROM t WHERE b = 'q' -- '\nAND c = '\\'",
                    // a data-changing CTE body hidden from the SQL Server reading
                    "WITH c AS (SELECT 1 AS a FROM #x it's\n t) DELETE FROM t -- ') SELECT * FROM c" }) {
                assertReadGatesReject(sql);
            }

            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT * FROM #x it's\na; DELETE FROM t WHERE c = 'q' -- '"));

            // legitimate temp-table queries are unaffected
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM #t WHERE a = 'x\ny'"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM #t1 a JOIN ##t2 b ON a.id = b.id WHERE a.x = 'y'; SELECT 2"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a, b FROM #t1, #t2 WHERE x = 'it''s' -- note\nAND y = 1"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO #t (a) SELECT a FROM #s WHERE b = 'c'"));
        }

        @Test
        void testNestedMutationsMayTargetATableNamedValue() {
            for (final String sql : List.of("INSERT INTO x SELECT a FROM (UPDATE value SET a = 1 OUTPUT inserted.a) AS d",
                    "INSERT INTO x SELECT a FROM (MERGE value USING s ON value.id = s.id WHEN MATCHED THEN DELETE OUTPUT deleted.a) AS d")) {
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
            }
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT JSON_OBJECT(update VALUE 1, merge VALUE 'x') FROM t"));
        }

        // Regression: Unicode case folding ("ı"/"İ" -> I, "ſ" -> S) turned non-ASCII identifiers into exempting keywords,
        // while MySQL and PostgreSQL fold keywords by ASCII case only.
        @Test
        void testNonAsciiCaseFoldedWordsDoNotExemptMutations() {
            assertReadGatesReject("SELECT 1 AS ınsert FROM t ORDER BY ınsert INTO OUTFILE '/tmp/x'");
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO x SELECT a FROM (DELETE ıs OUTPUT deleted.a) AS d"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO x SELECT a FROM (DELETE İS OUTPUT deleted.a) AS d"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t EXEC ıs"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT ınto EXEC p"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (ſelect) EXEC('DELETE FROM u')"));
            // Plain non-ASCII identifiers remain fine.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT ıd FROM t WHERE ıd = 1"));
        }

        @Test
        void testHashTempTableAfterBracketIdentifierContainingOpeningBracketDoesNotHideMutation() {
            final String sql = "SELECT * FROM [strange[table], #tmp; DELETE FROM users";

            assertTrue(SqlParser.tokenize(sql).contains("#tmp"));
            assertFalse(SqlParser.isReadOnlyQuery(sql));
            assertFalse(SqlParser.isReadOrInsertQuery(sql));
        }

        // Regression: the subscript-bracket pass read the '#' after a consumed "@?" as part of "?#" (code, not a comment),
        // so the apostrophe in that comment opened a phantom string; the later chained subscript then ended at a ']'
        // inside a block comment and ParsedSql rewrote the commented-out ":p".
        @Test
        void testSubscriptChainAfterConsumedOperatorHashCommentKeepsCommentInsideGroup() {
            final String sql = "SELECT j @?#c '\n, x[1] [2 /* ] = :p */ ] FROM t";
            assertTrue(SqlParser.tokenize(sql).contains("[2 /* ] = :p */ ]"), SqlParser.tokenize(sql).toString());
            assertEquals(0, ParsedSql.parse(sql).parameterCount());

            // Control: the same text without the consumed operator.
            assertTrue(SqlParser.tokenize("SELECT j #c '\n, x[1] [2 /* ] = :p */ ] FROM t").contains("[2 /* ] = :p */ ]"));
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @ValueSource(strings = { "SELECT * FROM OLD TABLE (-- x\rDELETE FROM t)", "SELECT * FROM OLD TABLE (// x\nDELETE FROM t)",
                "SELECT * FROM OLD TABLE (-- c\nDELETE FROM t)", "SELECT * FROM OLD TABLE (# c\nDELETE FROM t)" })
        void testReadChecksFindMutationsInsideDeltaTableAfterComments(final String sql) {
            assertAllReadGatesReject(sql);
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @ValueSource(strings = { "SELECT '(DELETE FROM t)' FROM t", "SELECT 1 /* (DELETE FROM t) */ FROM t", "SELECT [(DELETE FROM t)] FROM t",
                "SELECT \"(DELETE FROM t)\" FROM t" })
        void testReadChecksIgnoreQuotedAndCommentedMutationText(final String sql) {
            assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
            assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
        }

        @Test
        void testReadChecksRetainMutationAfterFormatCharacterAndOracleQuote() {
            // Oracle alt-quote preceded by BOM/format char U+FEFF does not hide "; DELETE FROM t".
            assertReadGatesReject("SELECT \uFEFFq'[']' ; DELETE FROM t ; -- '");
        }

        @Test
        void testClassifierRecognizesStatementFormsAcrossTokenBoundaries() {
            for (final String prefix : List.of("SELECT ARRAY [1, ", "SELECT (arr)[1 + ", "SELECT arr[1] [1 + ")) {
                for (final String statement : List.of("DELETE FROM t", "UPDATE t SET a = 1", "INSERT INTO t VALUES (1)",
                        "MERGE t USING s ON t.id = s.id WHEN MATCHED THEN DELETE", "UPSERT INTO t VALUES (1)", "REPLACE INTO t VALUES (1)")) {
                    final String sql = prefix + "(" + statement + ")]";
                    assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                    // The read-or-insert classifier allows a plain INSERT even when it is nested.
                    assertEquals(statement.startsWith("INSERT"), SqlParser.isReadOrInsertQuery(sql), sql);
                }
            }
            for (final String query : List.of("SELECT $INTO ..t FROM x", "SELECT $INTO .dbo.t FROM x", "SELECT 2 #.5INTO t",
                    "SELECT a IS DISTINCT\u00a0 FROM b INTO new_t FROM t", "SELECT 1;\n#x /* /* */ */ : DELETE FROM t",
                    "SELECT ARRAY [1, (SELECT MAX(a) FROM OLD TABLE (DELETE FROM t))]", "SELECT (arr)[1 + (SELECT MAX(a) FROM OLD TABLE (DELETE FROM t))]",
                    "SELECT arr[1] [1 + (SELECT MAX(a) FROM OLD TABLE (DELETE FROM t))]",
                    "SELECT a FROM (MERGE value AS v USING s ON v.id = s.id WHEN MATCHED THEN DELETE OUTPUT deleted.a) AS d",
                    "SELECT a FROM (MERGE .dbo.t AS v USING s ON v.id = s.id WHEN MATCHED THEN DELETE OUTPUT deleted.a) AS d")) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(query), query);
                assertFalse(SqlParser.isReadOrInsertQuery(query), query);
            }
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT t.into, [Update Date (UTC)] FROM t"));
        }
    }

    @Nested
    class DialectComments {
        @Test
        void testSqlParserKeepsHashIdentifiersAndSkipsAmbiguousLexicalModes() {
            final List<String> tokens = SqlParser.tokenize("MERGE INTO t USING #s AS s ON 1=1 WHEN MATCHED THEN UPDATE SET a = 1");
            assertTrue(tokens.stream().anyMatch(token -> token.contains("#s")), tokens.toString());

            assertTrue(SqlParser.isInsertOrReplaceQuery("WITH a AS (SELECT '\\'), b AS (SELECT 1) INSERT OR REPLACE INTO t VALUES (1)"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t EXEC .@mutate"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("WITH a AS (SELECT 1), b AS (SELECT 2); DELETE FROM t"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("-- [\n".repeat(8) + "SELECT * FROM [DELETE FROM t RETURNING *]"));
        }

        @Test
        void testDoubleHashOperatorDoesNotHideFollowingHashTempTablesOrStatements() {
            final String sql = "SELECT 1 ## 2 FROM #local_temp, ##global_temp; DELETE FROM users";
            final List<String> tokens = SqlParser.tokenize(sql);

            assertTrue(tokens.contains("##"), tokens.toString());
            assertTrue(tokens.contains("#local_temp"), tokens.toString());
            assertTrue(tokens.contains("##global_temp"), tokens.toString());
            assertTrue(tokens.contains("DELETE"), tokens.toString());
            assertEquals(sql.indexOf("#local_temp"), SqlParser.indexOfToken(sql, "#local_temp"));
            assertEquals(sql.indexOf("##global_temp"), SqlParser.indexOfToken(sql, "##global_temp"));
            assertFalse(SqlParser.isReadOnlyQuery(sql));
            assertFalse(SqlParser.isReadOrInsertQuery(sql));

            final String trailingHashOperator = "SELECT payload ?# path FROM #local_temp; DELETE FROM users";
            final List<String> trailingHashOperatorTokens = SqlParser.tokenize(trailingHashOperator);
            assertTrue(trailingHashOperatorTokens.contains("?#"), trailingHashOperatorTokens.toString());
            assertTrue(trailingHashOperatorTokens.contains("#local_temp"), trailingHashOperatorTokens.toString());
            assertTrue(trailingHashOperatorTokens.contains("DELETE"), trailingHashOperatorTokens.toString());
        }

        @Test
        void testHashAfterConsumedOperator_isCommentInAllScanners() {
            // Regression (2026-09-19): tokenize consumed "@?" as a unit and then dropped "#c" as a
            // MySQL comment, but nextToken/indexOfToken applied a covering-operator guard ("?#" starts
            // one char earlier) and emitted a bare "#" token followed by "c".
            assertEquals(Arrays.asList("a", " ", "@?"), SqlParser.tokenize("a @?#c"));
            assertEquals("", SqlParser.nextToken("a @?#c", 4));
            assertEquals("a @?#c".length(), SqlParser.nextTokenEndIndex("a @?#c", 4));
            assertEquals(-1, SqlParser.indexOfToken("a @?#c", "c"));

            // The guard still applies where it belongs: character-visiting scanners (the classification
            // gates) must not read the '#' of a configured "?#" operator as a comment that hides the
            // rest of the line.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT a FROM t WHERE j ?#c; DELETE FROM t"));
            assertEquals(Arrays.asList("x", "=", "?#", "c"), SqlParser.tokenize("x=?#c"));
            assertEquals("?#", SqlParser.nextToken("x=?#c", 2));
        }

        @Test
        void testHashCommentAfterClosingParenthesis_manyRowsDoesNotBlowUp() {
            // Regression (2026-09-19): classifying a '#' preceded by ')' matched the parenthesis with a
            // forward scan from index 0 that re-classified every earlier '#', without memoization, so a
            // MySQL multi-row INSERT with a "#tag" comment per row was O(2^rows): 24 rows took ~8 s to
            // tokenize, 40 rows would have run for hours (the classification gates were slower still).
            final String sql = multiRowInsertWithHashCommentPerRow(40);

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                final List<String> tokens = SqlParser.tokenize(sql);
                assertFalse(tokens.contains("#r0")); // '#r0' after ')' is a MySQL comment
                assertFalse(tokens.contains("#r39"));
                assertTrue(tokens.contains("40"));
                assertTrue(SqlParser.isReadOrInsertQuery(sql));
                assertTrue(SqlParser.isInsertQuery(sql));
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql));
            });

            // '), #rowN' variant (hash after a comma after a parenthesized row) walks the list backward
            // through every earlier row and had the same exponential shape.
            final StringBuilder commaFirst = new StringBuilder("INSERT INTO t (a) VALUES (1), #row1\n");

            for (int i = 2; i <= 40; i++) {
                commaFirst.append('(').append(i).append("), #row").append(i).append('\n');
            }

            commaFirst.append("(41)");

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                final List<String> tokens = SqlParser.tokenize(commaFirst.toString());
                assertFalse(tokens.contains("#row1"));
                assertTrue(tokens.contains("41"));
                assertTrue(SqlParser.isReadOrInsertQuery(commaFirst.toString()));
            });
        }

        @Test
        void testTemporaryTablesAfterFunctionsKeepTheirBindings() {
            for (final String function : List.of("fn(1, 2)", "dbo.fn (1, 2)", "dbo.[fn]/* name gap */(1, 2)", "\"fn\"(1, 2)",
                    "dbo.[fn]]x]/* name gap */(1, fn(2, 3))", "\"schema\".\"f\"\"n\"(1, 2)", "`schema`.`f``n`/* name gap */(1, 2)",
                    "fn((SELECT id FROM #inner))")) {
                for (final String alias : List.of("", " f", " AS f", " AS [f]", " /* alias gap */ AS \"f\"")) {
                    final String sql = "SELECT * FROM " + function + alias + ", #next WHERE id = :id";
                    final List<String> tokens = SqlParser.tokenize(sql);

                    assertTrue(tokens.contains("#next"), sql);
                    assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE"), sql);
                    assertEquals(List.of("id"), ParsedSql.parse(sql).namedParameters(), sql);
                    assertTrue(ParsedSql.parse(sql).parameterizedSql().endsWith(", #next WHERE id = ?"), sql);
                    assertFalse(SqlParser.isSyntacticallyReadQuery(sql + "; DELETE FROM t"), sql);
                    assertFalse(SqlParser.isReadOrInsertQuery(sql + "; DELETE FROM t"), sql);

                    for (final String prefix : List.of("SELECT ", "INSERT INTO t(a) SELECT ")) {
                        final String expression = prefix + function + alias + ", # comment\n:id";
                        assertFalse(SqlParser.tokenize(expression).contains("#"), expression);
                        assertEquals(List.of("id"), ParsedSql.parse(expression).namedParameters(), expression);
                        assertEquals(-1, SqlParser.indexOfToken(expression, "comment"), expression);
                    }
                }
            }
        }

        // Regression: skipping a block comment backward searched for its "/*" down to the start of the text, so many comment
        // closers without an opener made every gate quadratic ("*/[a-b] " x 10000, 80 KB: about 1.3 s); the nearest opener now
        // comes from a table built once per text.
        @Test
        void testBackwardBlockCommentSkipIsLinear() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final String sql : new String[] { "SELECT 1 FROM t WHERE a = 1 " + "*/[a-b] ".repeat(40000),
                        "SELECT a " + "*/ x ".repeat(40000) + "FROM t", "SELECT 1 FROM t WHERE " + "*/ a.b ".repeat(40000) }) {
                    SqlParser.isSyntacticallyReadQuery(sql);
                    SqlParser.isReadOrInsertQuery(sql);
                }
            });

            // A comment that does open before its closer is still skipped as before.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT a /* c */ INTO x FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM /* a */ #t /* b */ WHERE x = 1"));
        }

        // CockroachDB ends every "--" comment only at '\n', and honors dollar quotes, nesting comments and '#' as XOR.
        @Test
        void testCockroachLineFeedOnlyDashCommentReading() {
            assertAllReadGatesReject("SELECT $a$'$a$; DELETE FROM t; SELECT 1 --x\r'\n");
            assertAllReadGatesReject("SELECT $a$'$a$; DELETE FROM t; SELECT 1 --\r'\n");
            assertAllReadGatesReject("WITH x AS (SELECT 1 # 1 --\r'\n), d AS (DELETE FROM t RETURNING 1), e AS (SELECT $a$'$a$), y AS (SELECT 1\n) SELECT 1");

            for (final String sql : List.of("SELECT a FROM t --c\r\nWHERE b = 1", "SELECT a FROM t --c\rWHERE b = 1\n", "SELECT $a$--$a$ FROM t --c\r\n")) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testH2DoubleSlashLineCommentReading() {
            // H2 reads "//" as a line comment (ending at '\n' or '\r') and runs every ';'-separated statement.
            for (final String sql : new String[] { "SELECT 1 // '\n; DELETE FROM t; -- '", "SELECT 1 // /*\n; DELETE FROM t; -- */",
                    "SELECT ///*/\n; DELETE FROM t --*/*", "SELECT '\\'; DELETE FROM t //$a$'E", "SELECT $$-- $$; DELETE FROM t //*/",
                    "SELECT 1 // '\r; DELETE FROM t; -- '", "SELECT 1 // '\n /* /* */ */ ; DELETE FROM t; -- '" }) {
                assertReadGatesReject(sql);
            }

            // Legit: "//" inside literals, identifiers and comments, or as a comment itself, stays accepted.
            for (final String sql : new String[] { "SELECT 'http://x' FROM t", "SELECT \"a//b\" FROM t", "SELECT a FROM t -- see http://x\nWHERE b = 1",
                    "SELECT a /* http://x */ FROM t", "SELECT a // note\nFROM t WHERE b = 'x'", "SELECT $$http://x$$ FROM t" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testLoneHashIsANameToSqlServer() {
            // SQL Server and H2's MSSQLServer/Oracle modes read a lone '#' as a name, not a comment opener, so a ';' on
            // a would-be MySQL '#' comment line fails closed whatever follows the '#'.
            for (final String sql : new String[] { "SELECT 1 # FROM t; DELETE FROM t", "SELECT 1 #; DELETE FROM t", "SELECT 1 # ; DELETE FROM t",
                    "SELECT 1 #, 2; DELETE FROM t", "SELECT 1 FROM t #; DELETE FROM t", "SELECT 1 AS # FROM t; DELETE FROM t" }) {
                assertReadGatesReject(sql);
            }

            // The rest of a '#' line is SQL to SQL Server, so a SELECT ... INTO there creates a table.
            for (final String sql : new String[] { "SELECT #t.c INTO x FROM #t", "SELECT a # INTO x FROM t", "SELECT a #c INTO x\nFROM t" }) {
                assertAllReadGatesReject(sql);
            }

            // There "#{" is no MyBatis marker either: a body that is not a plain parameter expression is SQL (H2's
            // MSSQLServer and Oracle modes run this DELETE).
            assertReadGatesReject("INSERT INTO t SELECT 1#{; DELETE FROM t; FROM t AS x}--");
            // ... also with "[" as punctuation (H2 Oracle mode) and with H2's "//" comments
            assertReadGatesReject("SELECT 1#{; DELETE FROM t;## AS [} FROM t");
            assertReadGatesReject("SELECT 1#{; DELETE FROM t;}#t// '?--x");
            for (final String sql : new String[] { "SELECT #{into} FROM t", "SELECT #{ into, jdbcType=VARCHAR } FROM t",
                    "SELECT a FROM t WHERE b = #{list[0].b}" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
            }

            // Ordinary MySQL comments stay accepted, also one that opens a statement (no T-SQL statement starts with '#').
            for (final String sql : new String[] { "SELECT 1 # note\nFROM t", "SELECT a FROM t # trailing comment", "SELECT a FROM t; # comment only",
                    "# leading comment\nSELECT a FROM t", "SELECT a FROM t; #x\n# y\nSELECT 2", "SELECT * FROM t # it's a comment\nWHERE a = 'b'",
                    "SELECT * FROM #t WHERE a = 'x'" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testMySqlLineCommentsEndOnlyAtLineFeed() {
            // MySQL/MariaDB end '#' and "-- " comments only at '\n': the quote or "/*" after a lone '\r' is still
            // commented out there, so the "; DELETE" the other readings hide inside it runs.
            for (final String sql : new String[] { "SELECT 1 # x\r' \n; DELETE FROM t; -- '", "SELECT 1 -- x\r' \n; DELETE FROM t; -- '",
                    "SELECT 1 # x\r/* \n; DELETE FROM t; -- */", "SELECT 1 -- x\r/* \n; DELETE FROM t; -- */", "SELECT 1 -- \r'\n; DELETE FROM t; -- '",
                    "SELECT 1 #\r'\n; DELETE FROM t; -- '" }) {
                assertReadGatesReject(sql);
            }

            // Legit: the same text with '\n' is one string literal, and CRLF line endings with comments still pass.
            for (final String sql : new String[] { "SELECT 1 # x\n' \n; DELETE FROM t; -- '", "SELECT 1 -- x\n' \n; DELETE FROM t; -- '",
                    "SELECT a -- c\r\nFROM t # d\r\nWHERE b = 1", "SELECT a\r\nFROM t -- c\r\nWHERE b = 'x'" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testMySqlReadingRunsStatementsBeforeUnterminatedQuote() {
            // MySQL executes multi-statement SQL one statement at a time, so a quote left unterminated only under
            // its rules does not stop the statements before it: here the DELETE runs, then the last statement fails.
            assertReadGatesReject("SELECT '\\'; DELETE FROM t; '");
            assertReadGatesReject("SELECT 1 FROM dual, #x it's\n dual; DELETE FROM t; SELECT 'q");
            assertReadGatesReject("SELECT 1 FROM #x /*\n t; UPDATE t SET a = 1; SELECT '");

            assertTrue(SqlParser.isSyntacticallyReadQuery("WITH x AS (SELECT 'C:\\' AS p) SELECT * FROM x"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE p LIKE 'a\\%' ESCAPE '\\'"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [a;b], [it's] FROM t WHERE [c] = 'd'; SELECT 1"));
        }

        @Test
        void testNonCommentHashLineCannotHideFollowingLinesFromReadGates() {
            // A '#' read as SQL (temp table "#x", "##", "?#") is a line comment to MySQL; a quote, bracket or block
            // comment opened after it on the same line must not hide the following lines, which MySQL executes.
            for (final String sql : new String[] { "SELECT * FROM #x'\nt; DELETE FROM y; SELECT 1 #'", "SELECT * FROM t, #x'\nu; DELETE FROM y; SELECT 1 #'",
                    "SELECT * FROM t ## don't\n; DELETE FROM t; SELECT 1 #'", "SELECT 1 ## x'\nINTO OUTFILE '/tmp/f' -- '",
                    "SELECT 1 ## x /*\nINTO OUTFILE '/tmp/f' -- */", "SELECT * FROM #x /*\nt; DELETE FROM y; -- */",
                    "SELECT * FROM #x \"\nt; DELETE FROM y; -- \"", "SELECT * FROM #x [\nt; DELETE FROM y; -- ]", "SELECT * FROM #x `\nt; DELETE FROM y; -- `",
                    "SELECT a ?# b'\n; DELETE FROM y; -- '", "SELECT * FROM #x'\nt; DELETE FROM y; SELECT 1 -- '" }) {
                assertReadGatesReject(sql);
            }

            for (final String sql : new String[] { "SELECT * FROM #t WHERE a = 'x' AND b = 1", "WITH c AS (SELECT * FROM #t) SELECT * FROM c",
                    "SELECT * FROM #t1, #t2 WHERE a = 'x'\nAND b = 'y'", "SELECT a ## b, 'x' FROM t", "SELECT * FROM t # it's a comment\nWHERE a = 'b'",
                    "SELECT * FROM #t WHERE note = 'line1\nline2'", "SELECT * FROM #t /* multi\nline */ WHERE a = 1" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testReadChecksHonorSqliteParameterSuffixes() {
            // SQLite: a Tcl-style suffix swallows comment openers, brackets and "::"; it stops at SQLite whitespace (VT) but not NBSP.
            for (final String sql : new String[] { "SELECT :a(/*) ; DELETE FROM t ; --*/", "SELECT :a([) ; DELETE FROM t ; --]",
                    "SELECT :a::(') ; DELETE FROM t ; --'", "SELECT $$(') ; DELETE FROM t ; --'", "SELECT :::a(') ; DELETE FROM t ; --'",
                    "SELECT :a(\u00A0') ; DELETE FROM t ; --'", "SELECT @ ; DELETE FROM t", "SELECT x::int ; DELETE FROM t" }) {
                assertAllReadGatesReject(sql);
            }

            for (final String sql : new String[] { "SELECT :a(\u000B') ; DELETE FROM t ; --'", "SELECT :a( ') ; DELETE FROM t ; --'", "SELECT 'x@a(1)' FROM t",
                    "SELECT x::numeric(10,2), y::varchar(255) FROM t" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // "##"/"#>"/"#-" match configured multi-character operators, so the gate scanners read a MySQL hash
        // comment as code. An apostrophe in that comment then opened a phantom string literal that swallowed a
        // following ";  DELETE ...", making the read-only gate fail OPEN. An unterminated literal now fails closed.
        @Test
        void testHashOperatorCommentCannotHideATrailingStatementFromTheReadOnlyGate() {
            for (final String lead : new String[] { "#", "##", "###", "#>", "#-", "#>>" }) {
                final String sql = "SELECT * FROM t " + lead + " don't delete\n; DELETE FROM t";
                assertFalse(SqlParser.isReadOnlyQuery(sql), "read-only gate must not accept: " + sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), "read-or-insert gate must not accept: " + sql);
            }

            // Well-formed SQL is still accepted: doubled quotes, backslash escapes and quoted identifiers.
            final char quote = (char) 39;
            final char backslash = (char) 92;
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM t WHERE n = " + quote + "it" + quote + quote + "s" + quote));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM t WHERE n = " + quote + "a" + backslash + quote + "b" + quote));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM t WHERE n = " + quote + "a" + backslash + backslash + quote));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT 'x' FROM t; SELECT 'y' FROM u"));

            // Genuinely unterminated SQL cannot execute anyway, so the gate rejects it. "Genuinely" means
            // unterminated under BOTH the MySQL (backslash-escaping) and the SQL-standard reading.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT * FROM t WHERE n = " + quote + "abc"));

            // ...but a trailing backslash is NOT genuinely unterminated: "'a\'" is a complete literal under
            // the SQL-standard reading (Oracle, SQL Server, DB2, standard-conforming PostgreSQL), and
            // "ESCAPE '\'" is the ANSI escape clause. Rejecting these broke ordinary read-only queries.
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM t WHERE n = " + quote + "a" + backslash + quote));
            assertTrue(SqlParser
                    .isReadOnlyQuery("SELECT * FROM t WHERE n LIKE " + quote + "%" + backslash + "_%" + quote + " ESCAPE " + quote + backslash + quote));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT * FROM files WHERE dir = " + quote + "C:" + backslash + quote + " AND x = 1"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (p) VALUES (" + quote + "C:" + backslash + quote + ")"));

            // The fail-closed rule still holds when the standard reading also leaves the literal open.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT * FROM t " + "## don" + quote + "t delete\n; DELETE FROM t"));
        }

        @Test
        void testOverlappingBlockCommentCloserAndOpenerIsAnOpener() {
            // Read with quotes ignored, '/*\' ... */ is one comment and its "*/" shares the '/' of the next "/*".
            final String sql = "SELECT '/*\\' AS a, 2 */* /* */ \\' */ 3; DELETE FROM t -- '";

            assertReadGatesReject(sql);
            assertFalse(SqlParser.isReadOnlyQuery(sql));
        }

        @Test
        void testReadOnlyAndReadOrInsertGates_hashTempAfterDerivedTableDoesNotHideLaterDelete() {
            final String sql = "SELECT * FROM (SELECT 1) derived, #tmp; DELETE FROM users";
            final String quotedAndCommented = "SELECT * FROM (SELECT ')' AS value /* ) */) derived, #tmp; DELETE FROM users";
            final String hashCommentWithParenthesis = "SELECT * FROM (SELECT 1 # ) inside comment\n) derived, #tmp; DELETE FROM users";
            final String hashCommentWithOpeningParenthesis = "SELECT * FROM (SELECT 1 # ( inside comment\n) derived, #tmp; DELETE FROM users";

            assertFalse(SqlParser.isReadOnlyQuery(sql));
            assertFalse(SqlParser.isReadOrInsertQuery(sql));
            assertFalse(SqlParser.isReadOnlyQuery(quotedAndCommented));
            assertFalse(SqlParser.isReadOrInsertQuery(quotedAndCommented));
            assertFalse(SqlParser.isReadOnlyQuery(hashCommentWithParenthesis));
            assertFalse(SqlParser.isReadOrInsertQuery(hashCommentWithParenthesis));
            assertFalse(SqlParser.isReadOnlyQuery(hashCommentWithOpeningParenthesis));
            assertFalse(SqlParser.isReadOrInsertQuery(hashCommentWithOpeningParenthesis));
        }

        @Test
        void testReadOnlyAndReadOrInsertGates_hashTempTableListDoesNotHideLaterDelete() {
            // Pre-fix these returned true (fail-open): '#t2' was treated as a comment, hiding the
            // ';' and the DELETE statement from the mutation-keyword scan.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT * FROM #t1, #t2; DELETE FROM users"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT * FROM #t1, #t2; DELETE FROM users"));
        }

        @Test
        void testSqliteDashCommentsEndOnlyAtLineFeed() {
            // SQLite ends every "--" comment (no space needed after the dashes) only at '\n': the quote or "/*" after a
            // lone '\r' is commented out there, so the DELETE the other readings hide inside it runs.
            assertAllReadGatesReject("SELECT 1 --x\r'\n; DELETE FROM t; --'");
            assertAllReadGatesReject("SELECT 1 AS a --x\r/*\n; DELETE FROM t; --*/");
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) --x\r'\n; DELETE FROM t; --'"));

            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) --x\r'\n; SELECT 2; --'"));
            for (final String sql : new String[] { "SELECT 1 --x\rFROM t", "SELECT a --c\r\nFROM t WHERE b = 'x'" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // Regression: SQLite (sqlite3_exec, e.g. sqlite-jdbc executeUpdate) runs the statements before a lexing error, reads an
        // unterminated "/*" as a comment to the end, and lets a ":a(...)"-style parameter swallow quotes up to its ')'. Each of
        // these emptied the table on sqlite-jdbc 3.46.
        @Test
        void testSqliteReadingRunsStatementsBeforeLexError() {
            for (final String sql : new String[] { "SELECT 1 AS [a'] ; DELETE FROM t ; '", "SELECT 1 AS [x'] ; DELETE FROM t /* '",
                    "SELECT 'a\\' ; DELETE FROM t /* '", "SELECT 1 AS [a'] ; DELETE FROM t ; ']'", "SELECT :a(') ; DELETE FROM t ; --'",
                    "SELECT @a(') ; DELETE FROM t ; --'", "SELECT $a(') ; DELETE FROM t ; --'", "SELECT #a(') ; DELETE FROM t ; --'",
                    "SELECT $a::b(') ; DELETE FROM t ; --'" }) {
                assertAllReadGatesReject(sql);
            }

            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ; DELETE FROM t ; ' ["));

            for (final String sql : new String[] { "SELECT * FROM t1, #t2; SELECT 2", "SELECT * FROM t WHERE a = :a AND b = @b AND c = $1",
                    "SELECT * FROM #t1 JOIN #t2 ON #t1.id = #t2.id", "SELECT 1 # it's a note\nFROM t", "SELECT x::int FROM t WHERE y = :y",
                    "SELECT * FROM t WHERE a IN (:ids) AND b = 'it''s' AND c = f(:p)", "SELECT 'it\\'s' FROM t /* note */", "SELECT [a]] FROM t" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testHashTempTable_manyOnOneLineClassifiesQuickly() {
            // Regression (2026-09-19): every '#' classification re-lexed its whole line from the start,
            // so 800 "#tN" joins on ONE line took ~0.4 s to tokenize and ~10 s to classify. The
            // line-comment lexing pass is now computed once per scan.
            final StringBuilder sb = new StringBuilder("SELECT * FROM #t0");

            for (int i = 1; i <= 800; i++) {
                sb.append(" JOIN #t").append(i).append(" ON t").append(i - 1).append(".id = t").append(i).append(".id");
            }

            final String sql = sb.toString();

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (int i = 0; i < 3; i++) {
                    assertTrue(SqlParser.tokenize(sql).contains("#t800"));
                    assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
                    assertFalse(SqlParser.isSyntacticallyReadQuery(sql + "; DELETE FROM #t800"));
                }
            });
        }

        @Test
        void testDialectMaskingExecutableCommentsOracleAndSqliteBranches() {
            // containsExecutableBlockComment: double/backtick quotes, '/', '-', normal block comment, lowercase /*m!, /*M, /*.
            assertAllReadGatesReject("SELECT \"a\", `b`, a/b, a-b, /* ok */ /*m! DELETE FROM t */ 1 FROM t");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT /*Mx*/ 1 FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT /*M*/ 1 FROM t"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT /*M"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT /*"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 -- a\r\nFROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 -- a"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 # a\r"));

            // isOracleAlternativeQuoteStart, oracleAlternativeQuoteEnd, containsOracleAlternativeQuote.
            assertFalse(SqlParser.isOracleAlternativeQuoteStart("q' '", 1));
            assertFalse(SqlParser.isOracleAlternativeQuoteStart("q'\t'", 1));
            assertFalse(SqlParser.isOracleAlternativeQuoteStart("q'\n'", 1));
            assertFalse(SqlParser.isOracleAlternativeQuoteStart("q'\r'", 1));
            assertFalse(SqlParser.isOracleAlternativeQuoteStart("#q'[a]'", 2));
            assertFalse(SqlParser.isOracleAlternativeQuoteStart("$q'[a]'", 2));
            assertTrue(SqlParser.isOracleAlternativeQuoteStart("\uFEFFq'[a]'", 2));
            assertEquals(-1, SqlParser.oracleAlternativeQuoteEnd("q'[a]", 1));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT nq'[a]' FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT NQ'[a]' FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 'x'q'[a]' FROM t"));

            // SQLite parameters, dotted parameter names, H2 '//' & '$$', all-quote-axes backslash fast stop, and '#$1'.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT :a.b, :a., :a.1 FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a::int FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT :a::(x) FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT :a::b(x) FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT :a:b(x) FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1; SELECT :a(x\u000By) FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("-- c\n/* c */ SELECT :a(x) FROM t"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1; / :a(x)"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1; - :a(x)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 // comment\r\nFROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 / 2 // comment\nFROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $1, $$a$$ FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 'a\\' '' ', \"b\\\" \"\" \", `c\\` `` ` FROM t"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT a#$1 INTO t"));

            // Wave 2: containsExecutableBlockComment with '!' prefilter satisfied, SQLite skipSqliteWhitespaceAndComments after ':a('
            // trick, H2 trailing '/'/'$', nestedComments non-comment '/' & '*', and masking trailing ':'/'-'/'#$'.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t WHERE a != 1 /*Mx*/ /*m*/ /* a * b */"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t WHERE a != 1 - 0 -- c\r\n"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t WHERE a != 1 -- c"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t WHERE a != 1 --c"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t WHERE a != 1 # c\r\n"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t WHERE a != 1 # c"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t WHERE a != 1 -"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 FROM t WHERE a != 1 /"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1; SELECT :a('); - :b(x)')"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1; SELECT :a('); / :b(x)')"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1; SELECT :a('); -- c\n /* d */ :b(x)')"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT x$a, @a(1) FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a - b # c\r\nFROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a - b -- c\r\nFROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 // c\n /"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $$a$$ $"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT /* /* * */ */ 1 / 2"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT :a."));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 -"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 #$"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 #$a"));
        }
    }

    @Nested
    class QuotedRegions {
        @Test
        void testUnmodelledPostgresLexiconFailsClosed() {
            // PostgreSQL dollar quotes, nested block comments and array brackets can each hide or fake a quote.
            for (final String sql : new String[] { "SELECT $$'$$; DELETE FROM t; -- '", "SELECT $tag$ ' $tag$; DELETE FROM t; SELECT ' -- '",
                    "SELECT 1 /* /* */ ' */ ; DELETE FROM t; -- '", "SELECT 1 /* a /* b */ ; DELETE FROM t; -- */", "SELECT ARRAY[']'] ; DELETE FROM t; -- '",
                    "SELECT a['x'']'] FROM t; DELETE FROM t; SELECT ']'" }) {
                assertReadGatesReject(sql);
            }

            final SqlParser.Tokenizer batch = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSemicolonlessBatches(true).build());
            assertFalse(batch.isSyntacticallyReadQuery("SELECT $$'$$; DELETE FROM t; -- '"));
            assertFalse(batch.isReadOrInsertQuery("SELECT ARRAY[']'] ; DELETE FROM t; -- '"));

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $$it's$$, $q$a$q$ FROM t"));
            // With a "$$" the H2 reading runs too, and H2 has no "$tag$" quotes: there the ';' starts a second statement (as in the
            // reading with dollar quoting off, which this text's "$$it's$$" makes invalid).
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT $$it's$$, $q$a;b$q$ FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 /* one comment */ FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a[1], ARRAY['x'] FROM t WHERE b = $1"));
        }

        // Regression: "SELECT @1INTO x FROM t" is "SELECT @ 1 INTO x" (a SELECT INTO) to PostgreSQL <= 14, whose '@' is the
        // absolute-value operator; a digit after '@' now starts a literal, not a variable name.
        @Test
        void testAtSignFollowedByDigitStartsALiteral() {
            assertReadGatesReject("SELECT @1INTO x FROM t");
            assertReadGatesReject("SELECT @@1INTO x FROM t");

            // A variable named like a keyword is a T-SQL/MySQL name (decided in R23); in PostgreSQL "@ into x" is a syntax error.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT @into x FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT @x, @@rowcount, @1 FROM t"));
            assertReadGatesReject("SELECT @`from` INTO x FROM t");
            assertReadGatesReject("SELECT @@session.from INTO x FROM t");
        }

        // CockroachDB b'...' byte strings honor backslash escapes, as PostgreSQL E'...' strings do.
        @Test
        void testCockroachByteStringHonorsBackslashEscapes() {
            assertAllReadGatesReject("SELECT b'\\'' , '\\' ; DELETE FROM t; --'");
            assertAllReadGatesReject("SELECT B'\\'' , '\\' ; DELETE FROM t; --'");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT b'0101', B'1' FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT b'\\'' FROM t"));

            // V1-1: E'...' and b'...' escaping vary independently, so PostgreSQL's E'...' escaping while its B'...' bit string
            // stays plain is read too: there B'\' is a complete literal and the DELETE runs.
            assertAllReadGatesReject("SELECT E'\\'', B'\\'; DELETE FROM t; SELECT 1 -- '");
            assertAllReadGatesReject("SELECT E'\\'', b'\\'; DELETE FROM t; SELECT 1 -- '");
            assertAllReadGatesReject("SELECT E'\\'' FROM t WHERE a = B'\\'; DELETE FROM t; SELECT 1 -- '");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT E'\\'', B'0101' FROM t"));
        }

        // Regression: PostgreSQL/pgJDBC dollar-quote tags accept ANY non-ASCII character, not only letters ($€$ is a tag).
        @Test
        void testDollarQuoteTagAcceptsAnyNonAsciiCharacter() {
            for (final int tagChar : new int[] { 0x20AC, 0x00A7 }) {
                final String c = Character.toString(tagChar);
                assertAllReadGatesReject("SELECT $~$ ' $~$; DELETE FROM t; SELECT $~$ ' $~$".replace("~", c));
                assertAllReadGatesReject("SELECT $a~$ ' $a~$; DELETE FROM t; SELECT $a~$ ' $a~$".replace("~", c));
                assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $~$it's$~$ FROM t".replace("~", c)));
            }

            // A '$' glued to a non-ASCII character continues a PostgreSQL identifier ("x€$$it" is one name), so the quote
            // after it is not hidden inside a dollar quote: the literal is unterminated.
            assertReadGatesReject("SELECT x~$$it's$$ FROM t".replace("~", Character.toString(0x20AC)));

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $$a$$"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT $tag$it's$tag$ FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a FROM v$session WHERE x = $1"));
        }

        @Test
        void testEscapeStringPrefixIsAlsoReadWithoutBackslashEscapes() {
            // SQL Server and MySQL NO_BACKSLASH_ESCAPES read E'\' as the column E aliased by the complete string '\',
            // so the DELETE runs there although PostgreSQL's E'...' escape string would swallow it.
            assertReadGatesReject("SELECT E'\\'; DELETE FROM t; -- '");
            assertReadGatesReject("SELECT e'\\'; DELETE FROM t; -- '");
            assertReadGatesReject("SELECT E'\\' FROM (SELECT 1 AS E) q; DELETE FROM t; -- '");

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT E'it\\'s' FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("WITH x AS (SELECT E'C:\\\\' AS p) SELECT * FROM x"));
        }

        // Regression: H2 reads "$$" after a Unicode space as a dollar quote, but the PostgreSQL readings glue a non-ASCII
        // character to the "$" as a name and the H2 reading only ran with "//", so "x,<NBSP>$$ ' $$ ; DELETE ..." deleted every row
        // in H2 (REGULAR, MSSQLServer and PostgreSQL modes) while every gate accepted it.
        @Test
        void testH2DollarQuoteAfterUnicodeSpaceIsRead() {
            final int[] spaces = { 0x00A0, 0x1680, 0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006, 0x2007, 0x2008, 0x2009, 0x200A, 0x2028, 0x2029,
                    0x202F, 0x205F, 0x3000 };
            assertEquals(18, spaces.length);

            for (final int space : spaces) {
                assertAllReadGatesReject("SELECT 1 AS x," + Character.toString(space) + "$$ ' $$ ; DELETE FROM t ; SELECT $$ ' $$");
            }

            assertAllReadGatesReject("SELECT 1 AS y,\u00A0$$ ' $$ AS c, x.* FROM OLD TABLE (DELETE t) x -- '");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 AS x, $$ it's $$ FROM t"));
        }

        // Regression: H2 reads "$$" glued to a Java identifier part (a currency sign, a control character inside a name) as part
        // of that name, not as a dollar quote, so the "//" comment after it hides the quote and the DELETE runs (H2-verified).
        @Test
        void testH2DollarQuoteGluedToNameIsNotAQuote() {
            for (final int nameChar : new int[] { 0x20AC, 0x00A2 }) {
                assertAllReadGatesReject("SELECT 1 AS ~$$ // '\n; DELETE FROM t; SELECT $$ x $$ --'".replace("~", Character.toString(nameChar)));
            }

            assertAllReadGatesReject("SELECT 1 AS x~$$ // '\n; DELETE FROM t; SELECT $$ x $$ --'".replace("~", Character.toString(1)));

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $$http://x$$ FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT 'a' AS b, $$ // $$ FROM t"));
        }

        // Regression: Oracle reads q'[...]' / nq'{...}' as one literal that may contain quotes; with Oracle 12c "WITH FUNCTION"
        // the PL/SQL ';'s after such a literal were taken as string content.
        @Test
        void testOracleAlternativeQuotingReading() {
            assertAllReadGatesReject("WITH FUNCTION f RETURN NUMBER IS x VARCHAR2(9) := q'[']'; PRAGMA AUTONOMOUS_TRANSACTION; BEGIN DELETE FROM t; "
                    + "COMMIT; RETURN 1; END; --'\nSELECT f FROM dual");
            assertAllReadGatesReject("SELECT q'[ ' ]' ; DELETE FROM t --'");
            assertAllReadGatesReject("SELECT Nq'{ ' }' ; DELETE FROM t --'");

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT q'[it''s]', nq'<a>' FROM dual"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT 'q' AS q, x FROM t WHERE q = 'b'"));
        }

        @Test
        void testQuotedAliasOrCastBeforeParenthesizedFunctionOrColumnIsAccepted() {
            for (final String sql : List.of("SELECT a AS \"alias\", (REPLACE(b, 'x', 'y')) FROM t", "SELECT a AS [alias], (TRUNCATE(b, 2)) FROM t",
                    "SELECT a AS \"x\", (delete IS NULL) FROM t", "SELECT CAST(a AS \"int\") + (REPLACE(b, 'x', 'y')) FROM t")) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            final String insertWithQuotedAlias = "INSERT INTO dst SELECT a AS \"alias\", (REPLACE(b, 'x', 'y')) FROM t";
            assertFalse(SqlParser.isSyntacticallyReadQuery(insertWithQuotedAlias));
            assertTrue(SqlParser.isReadOrInsertQuery(insertWithQuotedAlias));

            // Double-parenthesized CTE body must still propagate statement-start state and reject mutations.
            for (final String mutation : List.of("WITH c AS ((DELETE FROM t)) SELECT * FROM c", "WITH c AS ((DELETE FROM t))",
                    "WITH c AS MATERIALIZED ((DELETE FROM t)) SELECT * FROM c")) {
                assertReadGatesReject(mutation);
            }

            // Regression: once punctuation cleared the CTE-body flag, an invisible zero-width character between AS and '('
            // let "AS <ZWSP>(TRUNCATE t)" pass the read gates. Format characters (Cf) now keep the CTE-body state.
            for (final String hidden : List.of("WITH c AS \u200B(TRUNCATE t) SELECT 1", "WITH c AS \uFEFF(DROP TABLE t) SELECT 1",
                    "WITH c AS \u180E(TRUNCATE t) SELECT 1", "WITH c MATERIALIZED \u200B(ALTER TABLE t ADD x INT) SELECT 1",
                    "WITH c AS \u200B(UPDATE t SET a = 1 RETURNING *) SELECT * FROM c")) {
                assertReadGatesReject(hidden);
            }

            // Visible punctuation still clears it, so the quoted-alias false-reject fix above is unaffected.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a AS \u200B\"alias\", (REPLACE(b, 'x', 'y')) FROM t"));
        }

        @Test
        void testReadChecksHonorH2DollarQuoteBoundaries() {
            // H2: "$$" glued to a name ('#' in MSSQLServer/Oracle mode, DEL, a supplementary identifier part) is not a quote opener; a
            // control character at a token start is whitespace, so "$$" after it is one.
            for (final String name : new String[] { "x#", "x\u007F", "\uD835\uDC65" }) {
                assertAllReadGatesReject("SELECT 1 AS " + name + "$$ // '\n; DELETE FROM t; SELECT $$ x $$ --'");
            }

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 AS x \u0001$$ // $$ FROM t"));
        }

        @Test
        void testReadChecksRecognizePairedOracleDelimiters() {
            // Oracle q-quotes: paired, same-character, letter and upper-case NQ delimiters, and a closer not followed by "'".
            for (final String sql : new String[] { "SELECT q'( ' )' ; DELETE FROM t --'", "SELECT q'< ' >' ; DELETE FROM t --'",
                    "SELECT q'! ' !' ; DELETE FROM t --'", "SELECT q'a ' a' ; DELETE FROM t --'", "SELECT NQ'[ ' ]' ; DELETE FROM t --'",
                    "SELECT q'[ ] ' ]' ; DELETE FROM t --'" }) {
                assertAllReadGatesReject(sql);
            }

            for (final String sql : new String[] { "SELECT x FROM t WHERE q = 'Iraq' AND seq='[x]'", "SELECT 'a', q'[b]', 'c' FROM dual",
                    "SELECT xq'[ ' ]' ; DELETE FROM t --'", "SELECT 'q' AS q, x FROM t WHERE q = 'b' OR q = 'q'" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
            }
        }

        @Test
        void testReadChecksRecognizeUnicodeDollarTags() {
            // Dollar quotes: a supplementary-character tag and a digit continuing a non-ASCII tag start.
            assertAllReadGatesReject("SELECT $\uD83D\uDE00$ ' $\uD83D\uDE00$; DELETE FROM t; SELECT $\uD83D\uDE00$ ' $\uD83D\uDE00$");
            assertAllReadGatesReject("SELECT $_\u20AC1$ ' $_\u20AC1$; DELETE FROM t; SELECT $_\u20AC1$ ' $_\u20AC1$");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $\u20AC1$it's$\u20AC1$ FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $_\u20AC1$it's$_\u20AC1$ FROM t"));
            assertReadGatesReject("SELECT a,\u00A0$$it's$$ FROM t");
        }

        @Test
        void testClassificationVariesBackslashEscapesPerQuoteCharacter() {
            // MySQL default mode: '...' honors backslash escapes, `...` never does, so DELETE runs.
            assertReadGatesReject("SELECT `\\`, '\\'' ; DELETE FROM t -- `");
            assertReadGatesReject("SELECT '\\'' , `\\` ; DELETE FROM t -- '");
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO `t\\` VALUES ('\\''); DELETE FROM t -- `"));
            // PostgreSQL: "..." never escapes, E'...' always does, standard '...' does not.
            assertReadGatesReject("SELECT \"\\\", E'\\'' ; DELETE FROM t -- \"");
            assertReadGatesReject("SELECT E'\\'', '\\' ; DELETE FROM t -- '");

            // Legitimate mixed-convention queries remain accepted.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT `a\\` FROM t WHERE x = 'y\\'z'"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT E'it\\'s', \"col\\\" FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 'it\\'s' FROM `t` WHERE a = \"b\\\"c\""));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT 'x' FROM `t` WHERE p = 'C:\\'"));
        }

        // PostgreSQL/CockroachDB/Redshift read '#' as XOR, never a comment, and still honor dollar quotes and E'...'.
        @Test
        void testPostgresHashOperatorReadingCannotHideQuotedText() {
            assertAllReadGatesReject("SELECT 1 # length($a$'$a$) AS a INTO t");
            assertAllReadGatesReject("SELECT 1 # length(E'\\'') AS a INTO t");
            assertAllReadGatesReject("WITH x AS (SELECT 1 # length($a$'$a$)), d AS (DELETE FROM t RETURNING 1), y AS (SELECT 1\n) SELECT 1");
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT 1 # length($a$'$a$) AS a INTO u"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1 # length($a$'$a$) AS a INTO t"));

            for (final String sql : List.of("SELECT * FROM #t WHERE price > $5", "SELECT a$b$ FROM #t", "SELECT * FROM t # it's $a$ note\nWHERE a = 1",
                    "SELECT * FROM #t WHERE a = E'\\''", "SELECT * FROM #t WHERE #t.c = 'a\\b'")) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertTrue(BATCHES.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testSelectWithMultilineMarkerDefersToOracleQuoteReading() {
            // SELECT#{a\n} q'[x]' defers to dialect/hash readings rather than taking the plain-verb shortcut.
            assertFalse(SqlParser.isSelectQuery("SELECT#{a\n} q'[x]'; DELETE FROM t -- '"));
        }

        // Regression: PostgreSQL joins string literals separated by a line break before it reads a UESCAPE character
        // (UESCAPE ''<newline>'!' escapes with '!'). The suffix scan consumed only the first literal, so the continuation sat
        // where SET was expected and valid recursive SELECTs lost their verb.
        @Test
        void testUnicodeEscapeClauseConsumesContinuedStringLiterals() {
            for (final String escape : List.of("UESCAPE ''\n'!'", "UESCAPE E''\n'!'", "UESCAPE ''\n-- continued\n'!'", "UESCAPE ''\n''\n'!'",
                    "UESCAPE '!'\r\n''")) {
                final String suffix = "SEARCH DEPTH FIRST BY U&\"i!0064\" " + escape + " SET ord ";
                final String select = RECURSIVE_CTE + suffix + "SELECT * FROM c";
                assertTrue(SqlParser.isSelectQuery(select), select);
                assertTrue(SqlParser.isSyntacticallyReadQuery(select), select);
                assertTrue(SqlParser.isReadOrInsertQuery(select), select);

                final String update = RECURSIVE_CTE + suffix + "UPDATE t SET x = 1";
                assertTrue(SqlParser.isUpdateQuery(update), update);
                assertFalse(SqlParser.isReadOrInsertQuery(update), update);
            }

            // Without a line break the second literal is no continuation (PostgreSQL rejects the text): the clause is incomplete.
            assertFalse(SqlParser.isSyntacticallyReadQuery(RECURSIVE_CTE + "SEARCH DEPTH FIRST BY U&\"i!0064\" UESCAPE '' '!' SET ord SELECT * FROM c"));
        }

        @Test
        void testParse_hashTempTableAfterQuotedCommentMarkers() {
            assertTrue(SqlParser.tokenize("SELECT '--' FROM #tmp WHERE id = 1").contains("#tmp"));
            assertTrue(SqlParser.tokenize("SELECT '# not comment' FROM #tmp WHERE id = 1").contains("#tmp"));
            assertTrue(SqlParser.tokenize("SELECT [--] FROM #tmp WHERE id = 1").contains("#tmp"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT '--' FROM #tmp; DELETE FROM users"));
        }

        // Covers the dollar-quote helpers the query builders' scanners share: PostgreSQL's tagged rule and H2's untagged one.
        @Test
        void testDollarQuoteEndUnderPostgreSqlAndH2Rules() {
            for (final boolean h2 : new boolean[] { false, true }) {
                assertEquals(5, SqlParser.dollarQuoteEnd("$$a$$ b", 0, h2));
                assertEquals(9, SqlParser.dollarQuoteEnd("x = $$a$$", 4, h2));
                assertEquals(-1, SqlParser.dollarQuoteEnd("$$a", 0, h2));
                // A "$$" that continues a name opens no string.
                assertEquals(0, SqlParser.dollarQuoteEnd("a$$b$$", 1, h2));
                assertEquals(0, SqlParser.dollarQuoteEnd("$1 + $2", 0, h2));
                assertEquals(0, SqlParser.dollarQuoteEnd("${x}", 0, h2));
            }

            // Tags are PostgreSQL's only.
            assertEquals(7, SqlParser.dollarQuoteEnd("$t$a$t$", 0, false));
            assertEquals(0, SqlParser.dollarQuoteEnd("$t$a$t$", 0, true));
            assertEquals(-1, SqlParser.dollarQuoteEnd("$t$a$$", 0, false));
            // A '#' continues an H2 name (MSSQLServer/Oracle modes), not a PostgreSQL one.
            assertEquals(6, SqlParser.dollarQuoteEnd("#$$a$$", 1, false));
            assertEquals(0, SqlParser.dollarQuoteEnd("#$$a$$", 1, true));
            // PostgreSQL glues a '$' to any non-ASCII character before it, but H2 reads a Unicode space as a separator, so the
            // builders' rule opens a quote there as well; after a non-ASCII letter the '$' continues a name on both servers.
            assertEquals(0, SqlParser.dollarQuoteEnd("　$$a$$", 1));
            assertEquals(6, SqlParser.dollarQuoteEnd("　$$a$$", 1, false));
            assertEquals(6, SqlParser.dollarQuoteEnd("　$$a$$", 1, true));
            assertEquals(6, SqlParser.dollarQuoteEnd(" $$a$$", 1, false));
            assertEquals(0, SqlParser.dollarQuoteEnd("é$$a$$", 1, false));
            assertEquals(0, SqlParser.dollarQuoteEnd("é$$a$$", 1, true));
            assertTrue(SqlParser.containsDollarQuoteOpener("x =　$$a", false));
            assertFalse(SqlParser.containsDollarQuoteOpener("xé$$a", false));

            assertTrue(SqlParser.containsDollarQuoteOpener("a = $$x", false));
            assertTrue(SqlParser.containsDollarQuoteOpener("a = $$x", true));
            assertTrue(SqlParser.containsDollarQuoteOpener("a = $t$x$t$", false));
            assertFalse(SqlParser.containsDollarQuoteOpener("a = $t$x$t$", true));
            for (final boolean h2 : new boolean[] { false, true }) {
                assertFalse(SqlParser.containsDollarQuoteOpener("", h2));
                assertFalse(SqlParser.containsDollarQuoteOpener("a = 'x'", h2));
                assertFalse(SqlParser.containsDollarQuoteOpener("v$session, a$$b, $1, ${x}, $col, $", h2));
            }
        }

        @Test
        void testReadChecksKeepDollarParameterBoundaryAfterHash() {
            // READING_TSQL_HASH preserves "$digit" boundaries so PostgreSQL "SELECT a#$1INTO t FROM s" is rejected.
            assertReadGatesReject("SELECT a#$1INTO t FROM s");
        }

        @Test
        void testClosingTagStartsANewTokenEvenInLongRuns() {
            final String literals = "$$text$$".repeat(1000);
            assertEquals(literals.length(), SqlParser.dollarQuoteRunEnd(literals + "$1", 0, false));
            assertEquals(-1, SqlParser.dollarQuoteRunEnd(literals + "$b$unfinished", 0, false));
            assertEquals(-1, SqlParser.dollarQuoteRunEnd(literals + "$$unfinished", 0, true));
            assertEquals(0, SqlParser.dollarQuoteRunEnd("name$a$x$a$", 4, false));
            assertEquals(0, SqlParser.dollarQuoteRunEnd("$a$x$a$", 0, true));
        }

        @Test
        void testDollarTagEndAndMemoDistinguishMissingTagsFromIncompleteLiterals() {
            final String tagged = "$part1$x$part1$";
            assertTrue(SqlParser.isDollarQuoteTagBody("$$", 1, 1));
            assertTrue(SqlParser.isDollarQuoteTagBody(tagged, 1, 6));
            assertFalse(SqlParser.isDollarQuoteTagBody("$2bad$", 1, 5));
            assertFalse(SqlParser.isDollarQuoteTagBody("$a-b$", 1, 4));
            assertEquals(-1, SqlParser.dollarQuoteTagEndAtBoundary(tagged, tagged.length()));
            assertEquals(-1, SqlParser.dollarQuoteTagEndAtBoundary(tagged, 1));
            assertEquals(0, SqlParser.dollarQuoteEndAtBoundary(tagged, 0, true));
            assertEquals(tagged.length(), SqlParser.dollarQuoteEndAtBoundary(tagged, 0, false));
            assertEquals(0, new SqlParser.QuoteScanMemo().postgresDollarEnd("$1", 0, false));
            assertEquals(-1, new SqlParser.QuoteScanMemo().postgresDollarEnd("$part1$x", 0, true));
            assertEquals(tagged.length(), new SqlParser.QuoteScanMemo().postgresDollarEnd(tagged, 0, true));
        }
    }

    @Nested
    class StatementScannerPreconditions {
        @Test
        void testSeparatorAndOperatorScannersRequireCompletePrefixes() throws Exception {
            assertEquals(List.of("#{value}"), SqlParser.tokenize("#{value}"));
            final var pair = SqlParser.class.getDeclaredMethod("isOperatorPair", String.class, int.class);
            final var hash = SqlParser.class.getDeclaredMethod("hashIdentifierPrefixStart", String.class, int.class, int.class);
            pair.setAccessible(true);
            hash.setAccessible(true);
            assertEquals(true, pair.invoke(null, "::", 0));
            assertEquals(true, pair.invoke(null, "@>", 0));
            assertEquals(false, pair.invoke(null, "@x", 0));
            assertEquals(false, pair.invoke(null, ":", 0));
            assertEquals(-1, hash.invoke(null, "FROM ###temp", 12, 7));
        }

        @Test
        void testFunctionDetectionNeverTreatsAWhitespaceTokenAsItsName() {
            assertFalse(SqlParser.isFunctionName(List.of(" ", "("), 0));
            assertTrue(SqlParser.isFunctionName(List.of("count", " ", " ", "("), 0));
        }

        @Test
        void testInsertOrReplaceScannerRetainsItsDocumentedMalformedTextFallback() {
            assertTrue(SqlParser.isInsertOrReplaceQuery("INSERT OR REPLACE INTO t VALUES ('unfinished)"));
            // Force a full prefix scan and raw-text fallback, including all three possible outcomes.
            assertFalse(SqlParser.isInsertOrReplaceQuery("-- no statement\n'"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("/* prefix */ SELECT 'unfinished"));
            assertTrue(SqlParser.isInsertOrReplaceQuery("/* prefix */ INSERT OR REPLACE INTO t VALUES ('unfinished)"));
        }

        @Test
        void testProcedureScannerRecognizesJdbcEscapesOnlyAtStatementStarts() throws Exception {
            assertFalse(containsProcedureInvocation(""));
            assertTrue(containsProcedureInvocation("{ /* comment */ call p(?) }"));
            assertTrue(containsProcedureInvocation("SELECT 1; { ? /* return */ = -- assignment\n CALL p() }"));
            assertFalse(containsProcedureInvocation("{ ? }"));
            assertFalse(containsProcedureInvocation("{ ?"));
            assertFalse(containsProcedureInvocation("{ fn abs(1) }"));
            assertTrue(containsProcedureInvocation("SELECT 1; ({call p()})"));
            assertFalse(containsProcedureInvocation("{ ? /* return value without assignment */ CALL p() }"));

            assertFalse(containsProcedureInvocation("SELECT '{ call p() }'"));
        }

        @Test
        void testEmptyRawScansReturnNoStatementOrSideEffect() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            for (final String name : List.of("containsOnConflictDoUpdateClause", "containsSelectListIntoToken", "containsIntoOutfileClause")) {
                final var scan = SqlParser.class.getDeclaredMethod(name, String.class, SqlParser.TokenizerConfig.class, memoClass);
                scan.setAccessible(true);
                assertEquals(false, scan.invoke(null, "", SqlParser.defaultTokenizerConfig(), null), name);
            }
            final var starts = SqlParser.class.getDeclaredMethod("containsStatementStartMutationVerb", String.class, SqlParser.TokenizerConfig.class, memoClass,
                    boolean.class);
            starts.setAccessible(true);
            assertEquals(false, starts.invoke(null, "", SqlParser.defaultTokenizerConfig(), null, false));
            assertEquals(false, starts.invoke(null, "", SqlParser.defaultTokenizerConfig(), null, true));
            final var leading = SqlParser.class.getDeclaredMethod("getLeadingQueryKeywordIndex", String.class, SqlParser.TokenizerConfig.class, memoClass);
            leading.setAccessible(true);
            assertEquals(-1, leading.invoke(null, "", SqlParser.defaultTokenizerConfig(), null));
        }

        @Test
        void testEmptySequenceAndSeparatorScansDoNotReadPastEnd() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var sequence = SqlParser.class.getDeclaredMethod("containsTokenSequence", String.class, SqlParser.TokenizerConfig.class, memoClass,
                    String[].class);
            final var separator = SqlParser.class.getDeclaredMethod("matchMultiCharSeparator", String.class, int.class, int.class,
                    SqlParser.TokenizerConfig.class);
            sequence.setAccessible(true);
            separator.setAccessible(true);
            assertEquals(false, sequence.invoke(null, "", SqlParser.defaultTokenizerConfig(), null, new String[] { "SELECT" }));
            assertEquals(false, sequence.invoke(null, "SELECT 1", SqlParser.defaultTokenizerConfig(), null, new String[0]));
            assertNull(separator.invoke(null, "", 0, 0, SqlParser.defaultTokenizerConfig()));
            assertNull(separator.invoke(null, "::", 2, 2, SqlParser.defaultTokenizerConfig()));
        }

        @Test
        void testJsonEntryValueScannerDistinguishesOperandsFromStatementContinuations() throws Exception {
            final var scan = SqlParser.class.getDeclaredMethod("isJsonEntryValue", String.class, int.class);
            scan.setAccessible(true);
            for (final String operand : List.of("NULL", "TRUE", "#{value}", "+.5", "-12", "!value", "@value")) {
                assertEquals(true, scan.invoke(null, operand, 0), operand);
            }
            for (final String operand : List.of("", "#", "#comment", ".name", "(", "[", ")", ",", ";", "\u0301", "WITH", "OUTPUT", "FROM", "WHERE", "OPTION")) {
                assertEquals(false, scan.invoke(null, operand, 0), operand);
            }
        }

        @Test
        void testLiteralStartsDistinguishUnicodeStringsAndParameterPrefixes() throws Exception {
            final var literal = SqlParser.class.getDeclaredMethod("isLiteralOrParameterStart", String.class, int.class);
            literal.setAccessible(true);
            for (final String text : List.of("U&'name'", "u&'name'", ":value", "#{value}", ".5", "$1")) {
                assertEquals(true, literal.invoke(null, text, 0), text);
            }
            for (final String text : List.of("", "U&name", "U'word'", "U&", "::type", "#table", ".name", "$tag$")) {
                assertEquals(false, literal.invoke(null, text, 0), text);
            }
        }

        @Test
        void testNestedCommentSkipperHandlesOverlappingDelimiters() throws Exception {
            final Class<?> skipperClass = Class.forName(SqlParser.class.getName() + "$RawCommentSkipper");
            final var constructor = skipperClass.getDeclaredConstructor(String.class, boolean.class);
            final var skip = skipperClass.getDeclaredMethod("skip", int.class);
            constructor.setAccessible(true);
            skip.setAccessible(true);

            // Starting at the second slash makes it an opener, though the initial scan read it as a closer.
            final String sql = "/* first */* outer /* nested */ tail */ -- end\r\n SELECT 1";
            final Object skipper = constructor.newInstance(sql, true);
            final int overlappingOpener = sql.indexOf("*/*") + 1;
            assertEquals(sql.indexOf("SELECT"), skip.invoke(skipper, overlappingOpener));
            assertEquals(sql.indexOf("SELECT"), skip.invoke(skipper, overlappingOpener));

            final String unclosed = "/* first */* outer /* nested */ tail";
            assertEquals(unclosed.length(), skip.invoke(constructor.newInstance(unclosed, true), unclosed.indexOf("*/*") + 1));

            for (final String comment : List.of("/* unfinished", "-- no line feed")) {
                final Object flatSkipper = constructor.newInstance(comment, false);
                assertEquals(comment.length(), skip.invoke(flatSkipper, 0), comment);
                assertEquals(comment.length(), skip.invoke(flatSkipper, 0), comment);
            }
        }

        @Test
        void testNumericScannerDistinguishesMoneyLiteralsFromQualifiedNames() throws Exception {
            final var start = SqlParser.class.getDeclaredMethod("isNumericLiteralStart", String.class, int.class);
            final var decimal = SqlParser.class.getDeclaredMethod("isNumericLiteralDecimalPoint", String.class, int.class);
            final var signed = SqlParser.class.getDeclaredMethod("isSignedNumberStart", String.class, int.class);
            start.setAccessible(true);
            decimal.setAccessible(true);
            signed.setAccessible(true);
            assertEquals(true, start.invoke(null, "12", 0));
            assertEquals(true, start.invoke(null, "$12", 0));
            assertEquals(false, start.invoke(null, "`t`.1x", 4));
            assertEquals(true, decimal.invoke(null, "$123.", 4));
            assertEquals(false, decimal.invoke(null, "t.123.", 5));
            assertEquals(true, signed.invoke(null, "-.5", 0));
            assertEquals(false, signed.invoke(null, "+.x", 0));
        }

        @Test
        void testSqliteLeadingTriviaIncludesDashCommentsAndUnterminatedComments() throws Exception {
            final var skip = SqlParser.class.getDeclaredMethod("skipSqliteWhitespaceAndComments", String.class, int.class);
            skip.setAccessible(true);
            final String sql = " \t-- first\r\n/* second */ SELECT 1";
            assertEquals(sql.indexOf("SELECT"), skip.invoke(null, sql, 0));
            for (final String comment : List.of("-- no line feed", "/* unfinished")) {
                assertEquals(comment.length(), skip.invoke(null, comment, 0), comment);
            }
        }
    }

    @Nested
    class StatementBatches {
        @Test
        void testBatchRejectsReceiveAfterSpacedLabel() {
            // Spaced T-SQL label before RECEIVE in semicolonless-batch mode is rejected.
            final SqlParser.Tokenizer batchTok = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSemicolonlessBatches(true).build());
            assertFalse(batchTok.isSyntacticallyReadQuery("SELECT 1 lbl : RECEIVE * FROM q"));
        }

        @Test
        void testSemicolonlessBatchDoesNotTreatDoOrKeyAliasAsUpsertClause() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSemicolonlessBatches(true).build());

            assertFalse(tokenizer.isSyntacticallyReadQuery("SELECT 1 do DELETE FROM t"));
            assertFalse(tokenizer.isReadOrInsertQuery("SELECT * FROM t AS do UPDATE t SET a = 1"));
            assertFalse(tokenizer.isSyntacticallyReadQuery("SELECT 1 AS key DELETE FROM t"));

            assertTrue(tokenizer.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT (a) DO NOTHING"));
            assertFalse(tokenizer.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT (a) DO UPDATE SET a = 1"));
            assertFalse(tokenizer.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON DUPLICATE KEY UPDATE a = 1"));
            assertTrue(tokenizer.isSyntacticallyReadQuery("SELECT a FROM t FOR UPDATE"));
        }

        @Test
        void testSemicolonlessBatches_cteGroupsDoNotStartTheMainStatement() {
            final SqlParser.Tokenizer custom = SqlParser
                    .tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("#!").withSemicolonlessBatches(true).build());
            for (final String cte : List.of("WITH _123(n) AS (SELECT 1)", "WITH [source](n) AS (SELECT 1)", "WITH \"source\" (n) AS (SELECT 1)",
                    "WITH \uD801\uDC00(n) AS (SELECT 1)", "WITH c AS (SELECT MAX(n) FROM t)", "WITH c AS ((SELECT 1))",
                    "WITH c AS (SELECT 1), _x(n) AS (SELECT 2)")) {
                final String insert = cte + " INSERT INTO archive VALUES (1)";
                assertTrue(BATCHES.isReadOrInsertQuery(insert), insert);
                assertFalse(BATCHES.isSyntacticallyReadQuery(insert), insert);
                assertTrue(custom.isReadOrInsertQuery("SELECT a #! b FROM t; " + insert), insert);
                assertFalse(BATCHES.isReadOrInsertQuery(insert + " DELETE FROM t"), insert);
                assertFalse(BATCHES.isReadOrInsertQuery(cte + " (SELECT 1) DELETE FROM t"), cte);
                assertFalse(BATCHES.isReadOrInsertQuery(cte + "\u00a0(SELECT 1) DELETE FROM t"), cte);
            }
        }

        @Test
        void testSemicolonlessBatches_functionCallCarveOutSkipsComments() {
            // "verb immediately followed by '(' is a function call" must look past comments as well as whitespace,
            // or a comment turns MySQL's TRUNCATE() into an apparent second statement.
            final SqlParser.Tokenizer batches = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSemicolonlessBatches(true).build());

            for (String sql : new String[] { "SELECT TRUNCATE(amount, 2) FROM t", "SELECT TRUNCATE /* round */ (amount, 2) FROM t",
                    "SELECT TRUNCATE\n(amount, 2) FROM t", "SELECT TRUNCATE-- round\n(amount, 2) FROM t", "SELECT a, TRUNCATE /* c */ (b, 1) FROM t" }) {
                assertTrue(batches.isSyntacticallyReadQuery(sql), sql);
            }

            // EXEC/EXECUTE are procedure calls even with a parenthesized argument
            assertFalse(batches.isSyntacticallyReadQuery("SELECT 1 EXEC('DROP TABLE t')"));

            // CALL names its procedure separately, so the function-call rule still applies to it
            assertFalse(batches.isSyntacticallyReadQuery("SELECT 1 CALL p"));
            assertTrue(batches.isSyntacticallyReadQuery("SELECT CALL(x) FROM t"));
        }

        @Test
        void testSemicolonlessBatches_parenthesizedLeadingStatementIsStillSplit() {
            // A statement that opens with a parenthesized query keeps its own verb out of the depth-0 scan, so the
            // verb that follows the group used to be mistaken for the statement's first verb.
            final SqlParser.Tokenizer batches = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSemicolonlessBatches(true).build());

            for (String sql : new String[] { "(SELECT 1) DELETE FROM t", "(SELECT 1 FROM t) DROP TABLE x", "((SELECT 1)) DELETE FROM t",
                    "( SELECT 1 ) UPDATE t SET a=1", "(SELECT 1) UNION (SELECT 2) DELETE FROM t", "(SELECT 1) EXEC p",
                    "WITH c AS (SELECT 1) (SELECT * FROM c) DELETE FROM t" }) {
                assertFalse(batches.isSyntacticallyReadQuery(sql), sql);
            }

            // a parenthesized query with no following verb is still accepted
            assertTrue(batches.isSyntacticallyReadQuery("(SELECT 1) UNION (SELECT 2)"));
            assertTrue(batches.isSyntacticallyReadQuery("(SELECT 1)"));
            assertTrue(batches.isReadOrInsertQuery("(SELECT 1) INSERT INTO t VALUES (1)"));
        }

        @Test
        void testSemicolonlessBatches_qualifiedVerbNameIsNotAStatement() {
            // A verb-like word used as a QUALIFIED column name is an identifier, not a statement verb.
            final SqlParser.Tokenizer batches = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSemicolonlessBatches(true).build());

            for (String sql : new String[] { "SELECT o.update FROM orders o", "SELECT t.merge FROM t", "SELECT a.drop FROM a",
                    "SELECT * FROM a JOIN b ON a.id = b.id AND b.delete = 0", "SELECT \"s\".update FROM s", "SELECT [s].update FROM s",
                    "SELECT update_time, delete_flag FROM t" }) {
                assertTrue(batches.isSyntacticallyReadQuery(sql), sql);
            }

            // an UNqualified verb word is still a split (that is the documented reason the option is opt-in)
            assertFalse(batches.isSyntacticallyReadQuery("SELECT 1 DELETE FROM t"));
        }

        @Test
        void testSemicolonlessBatches_unanchoredTempTableCannotHideAStatement() {
            // Without a ';' the '#t2' comment reading used to swallow the whole following statement. With batch
            // mode on, an identifier-shaped '#' is the SQL Server temp table it looks like, so the rest of the line
            // is scanned as SQL.
            final SqlParser.Tokenizer batches = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSemicolonlessBatches(true).build());

            for (String sql : new String[] { "SELECT * FROM t1 WITH (NOLOCK), #t2 DELETE FROM x", "SELECT * FROM t1 WITH (NOLOCK), #t2 UPDATE x SET a=1",
                    "SELECT * FROM t1, #t2 DELETE FROM x", "SELECT * FROM t1 WITH (NOLOCK), #t2; DELETE FROM x", "SELECT * FROM t1, ##g2 DELETE FROM x" }) {
                assertFalse(batches.isSyntacticallyReadQuery(sql), sql);
                assertFalse(batches.isReadOrInsertQuery(sql), sql);
            }

            // a read-only query that merely mentions a temp table is still accepted
            assertTrue(batches.isSyntacticallyReadQuery("SELECT * FROM t1 WITH (NOLOCK), #t2"));
            assertTrue(batches.isSyntacticallyReadQuery("SELECT * FROM #t2"));
            // a non-identifier-shaped '#' is still a MySQL comment under both configurations
            assertTrue(batches.isSyntacticallyReadQuery("SELECT 1 # note"));
        }

        @Test
        void testSemicolonlessBatches_verbAfterANonWordTokenIsStillASplit() {
            // Every clause carve-out (FOR/KEY/DO/THEN/ON) applies only to the word IMMEDIATELY before the verb.
            // A stale carve-out word used to survive intervening operators and numbers, hiding the next statement.
            final SqlParser.Tokenizer batches = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSemicolonlessBatches(true).build());

            for (String sql : new String[] { "SELECT * FROM a JOIN b ON 1=1 DELETE FROM u", "SELECT * FROM a JOIN b ON 1=1 UPDATE u SET x=1",
                    "SELECT * FROM a JOIN b ON 1=1 DROP TABLE u", "SELECT * FROM a JOIN b ON 1=1 EXEC sp_who",
                    "SELECT a, 1 FROM t GROUP BY key, 1 DELETE FROM z", "SELECT * FROM t WHERE do > 1 DELETE FROM u",
                    "SELECT * FROM a JOIN b ON (1=1) DELETE FROM u" }) {
                assertFalse(batches.isSyntacticallyReadQuery(sql), sql);
                assertFalse(batches.isReadOrInsertQuery(sql), sql);
            }

            // the carve-outs themselves still hold, because their keyword sits immediately before the verb
            for (String sql : new String[] { "SELECT * FROM t FOR UPDATE", "SELECT * FROM a JOIN b ON a.id = b.id" }) {
                assertTrue(batches.isSyntacticallyReadQuery(sql), sql);
            }

            assertFalse(batches.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON DUPLICATE KEY UPDATE a = 2"));
            assertFalse(batches.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT DO UPDATE SET a = 2"));
        }

        @Test
        void testSemicolonlessBatchesOption() {
            final SqlParser.Tokenizer batches = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSemicolonlessBatches(true).build());

            // a second statement verb without a preceding ';' starts a new statement
            for (String sql : new String[] { "SELECT 1 DELETE FROM t", "SELECT * FROM t\nDELETE FROM x", "SELECT * FROM t\nTRUNCATE TABLE x",
                    "SELECT * FROM t\nDROP TABLE x", "SELECT * FROM t\nEXEC p", "SELECT * FROM t\nEXEC('DELETE FROM x')", "SELECT 1 UPDATE t SET a = 2",
                    "SELECT 1 MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN DELETE", "SELECT 1 CREATE TABLE x (a int)",
                    "SELECT 1 ALTER TABLE t ADD b int", "select 1 delete from t", "INSERT INTO t VALUES (1) UPDATE t SET a = 2",
                    "INSERT INTO t SELECT 1 DELETE FROM t", "SELECT 1 CALL p", "SELECT 1 CALL p(1)", "select 1 call my_proc" }) {
                assertFalse(batches.isSyntacticallyReadQuery(sql), sql);
                assertFalse(batches.isReadOrInsertQuery(sql), sql);
            }

            assertFalse(batches.isReadOnlyQuery("SELECT 1 DELETE FROM t"));
            assertTrue(batches.isReadOrInsertQuery("INSERT INTO t VALUES (1)"));
            // a second INSERT chained without ';' is rejected by the insert gate under every configuration
            assertFalse(batches.isReadOrInsertQuery("INSERT INTO t (a) SELECT 1 INSERT INTO t (a) SELECT 2"));
            assertFalse(batches.isSyntacticallyReadQuery("INSERT INTO t (a) SELECT 1 INSERT INTO t (a) SELECT 2"));

            // verbs that are part of a clause, inside parentheses, function calls, or a statement's own verb are not splits
            for (String sql : new String[] { "SELECT * FROM t FOR UPDATE", "SELECT * FROM t ORDER BY id FOR UPDATE SKIP LOCKED",
                    "WITH t AS (SELECT 1) SELECT * FROM t", "WITH t AS (SELECT 1), u AS (SELECT 2) SELECT * FROM t, u", "SELECT * FROM t WITH (UPDLOCK)",
                    "SELECT delete_flag, update_time FROM t", "SELECT TRUNCATE(x, 2) FROM t", "SELECT * FROM t WHERE x = 1 UNION SELECT 1",
                    "SELECT * FROM t WHERE a = 'DELETE FROM x'", "SELECT [delete] FROM t", "SELECT * FROM #tmp", "SELECT @@ROWCOUNT",
                    "SELECT 1 -- DELETE FROM t", "SELECT 1 /* DELETE FROM t */" }) {
                assertTrue(batches.isSyntacticallyReadQuery(sql), sql);
            }

            assertTrue(batches.isReadOrInsertQuery("WITH t AS (SELECT 1) INSERT INTO x SELECT * FROM t"));
            assertTrue(batches.isReadOrInsertQuery("INSERT INTO t SELECT 1 FROM s WHERE a = 'UPDATE'"));
            assertFalse(batches.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON DUPLICATE KEY UPDATE a = 2"));
            assertFalse(batches.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT DO UPDATE SET a = 2"));
            assertFalse(batches.isReadOrInsertQuery("WITH t AS (SELECT 1) DELETE FROM t"));
            assertFalse(batches.isSyntacticallyReadQuery(
                    "MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN UPDATE SET a = 1 WHEN NOT MATCHED THEN INSERT (a) VALUES (1)"));

            // the built-in configuration is unchanged
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 DELETE FROM t"));
            assertTrue(SqlParser.tokenizer().isReadOrInsertQuery("INSERT INTO t VALUES (1) UPDATE t SET a = 2"));
        }

        @Test
        void testSemicolonlessBatchReservedTsqlStatementVerbs() {
            final SqlParser.Tokenizer batch = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSemicolonlessBatches(true).build());

            for (final String sql : new String[] { "SELECT 1 GRANT CONTROL ON DATABASE::db TO u", "SELECT 1 SHUTDOWN", "SELECT 1 REVOKE SELECT ON t FROM u",
                    "SELECT 1 DENY SELECT ON t TO u", "SELECT 1 KILL 53", "SELECT 1 DBCC CHECKDB", "SELECT 1 BACKUP DATABASE db TO DISK = 'x'",
                    "SELECT 1 RESTORE DATABASE db FROM DISK = 'x'", "SELECT 1 BULK INSERT t FROM 'f'", "SELECT 1 RECONFIGURE", "SELECT 1 CHECKPOINT",
                    "SELECT 1 SETUSER 'u'", "SELECT 1 WRITETEXT t.c @p 'x'", "SELECT 1 UPDATETEXT t.c @p 0 NULL 'x'" }) {
                assertFalse(batch.isSyntacticallyReadQuery(sql), sql);
                assertFalse(batch.isReadOrInsertQuery(sql), sql);
            }

            // Inside parentheses (OPENROWSET(BULK ...)) the word is not a statement verb.
            assertTrue(batch.isReadOrInsertQuery("INSERT INTO t SELECT * FROM OPENROWSET(BULK 'f', SINGLE_CLOB) AS x"));
            assertTrue(batch.isSyntacticallyReadQuery("SELECT granted, backup_id FROM t"));
        }

        @Test
        void testSemicolonlessBatchVerbAfterQuotedTokenOrNumericLiteral() {
            final SqlParser.Tokenizer batch = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSemicolonlessBatches(true).build());

            // A quoted token between a clause keyword and the verb ends the carve-out; a verb glued to a number is a word.
            for (final String sql : new String[] { "SELECT NEXT VALUE FOR [seq] DELETE FROM t", "SELECT NEXT VALUE FOR \"seq\" DELETE FROM t",
                    "INSERT INTO t SELECT NEXT VALUE FOR [seq] DELETE FROM t", "SELECT 1DELETE FROM t", "SELECT 1.DELETE FROM t",
                    "SELECT a FROM t WHERE b = 1.UPDATE t SET a = 2", "SELECT 1 FROM t WHERE a=1EXEC('DROP TABLE x')", "SELECT 1e1DELETE FROM t",
                    "SELECT 1eDELETE FROM t" }) {
                assertFalse(batch.isSyntacticallyReadQuery(sql), sql);
                assertFalse(batch.isReadOrInsertQuery(sql), sql);
            }

            for (final String sql : new String[] { "SELECT 'x' FOR UPDATE", "SELECT NEXT VALUE FOR [seq]", "SELECT 1.5 AS x, 1e5, 0x1F FROM t FOR UPDATE",
                    "SELECT a FROM t WHERE b = 1.5E+3", "SELECT t.a1 FROM t" }) {
                assertTrue(batch.isSyntacticallyReadQuery(sql), sql);
                assertTrue(batch.isReadOrInsertQuery(sql), sql);
            }
        }

        // Regression: a SQL Server bracket name that starts with a data-change verb and contains '(' turned on the
        // bracket-as-punctuation reading, where the semicolon-less batch splitter took the verb for a new statement.
        @Test
        void testBatchGatesAcceptBracketNameWithVerbAndParenthesis() {
            for (final String sql : new String[] { "SELECT [Update Date (UTC)] FROM t", "SELECT [Delete Date (UTC)] FROM t",
                    "SELECT [Insert Date (UTC)], [Update Date (UTC)] FROM [dbo].[Orders]", "SELECT [Insert Date (UTC)] FROM t",
                    "SELECT [Values (old)], [Table Name (full)], [With Tax (pct)], [Upsert Count (n)] FROM t" }) {
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertTrue(BATCHES.isReadOrInsertQuery(sql), sql);
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
            }
        }

        @Test
        void testCteSearchCycleInBatchModeOutputSelectUnmatchedParenAndUpdateIlikeTrue() {
            // CTE SEARCH / CYCLE suffixes in semicolonless batch mode before parenthesized main query.
            assertFalse(BATCHES.isSyntacticallyReadQuery(RECURSIVE_CTE + "SEARCH DEPTH FIRST BY id SET ord (SELECT * FROM c) DELETE FROM t"));
            assertFalse(BATCHES.isSyntacticallyReadQuery(RECURSIVE_CTE + "CYCLE id SET is_cycle USING path (SELECT * FROM c) DELETE FROM t"));
            assertFalse(BATCHES.isReadOrInsertQuery(RECURSIVE_CTE + "SEARCH BREADTH FIRST BY id SET ord (SELECT * FROM c) UPDATE t SET a = 1"));
            assertFalse(BATCHES.isReadOrInsertQuery(RECURSIVE_CTE + "CYCLE id SET is_cycle TO 'Y' DEFAULT 'N' (SELECT * FROM c) DELETE FROM t"));
            assertFalse(BATCHES.isSyntacticallyReadQuery(
                    RECURSIVE_CTE + "SEARCH DEPTH FIRST BY id SET ord CYCLE id SET is_cycle USING path (SELECT * FROM c) DELETE FROM t"));

            assertTrue(BATCHES.isSyntacticallyReadQuery(RECURSIVE_CTE + "SEARCH DEPTH FIRST BY id SET ord (SELECT * FROM c)"));
            assertTrue(BATCHES.isSyntacticallyReadQuery(RECURSIVE_CTE + "CYCLE id SET is_cycle USING path (SELECT * FROM c)"));

            // Unparenthesized OUTPUT list followed by SELECT settles the INSERT source, so column "execute" is not EXEC.
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) OUTPUT INSERTED.a SELECT execute FROM s"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) OUTPUT INSERTED.a EXEC mutate"));

            // Unmatched ')' at depth 0 must not clear SELECT-before-FROM state and hide SELECT ... INTO.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1 ) INTO new_table FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1 ) INTO new_table FROM t"));

            // Nested UPDATE/MERGE on table named "ilike" aliased as "true"/"false" stays rejected, while (delete ILIKE true) is an expression.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM FINAL TABLE (UPDATE ilike true SET a = 1)"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT * FROM FINAL TABLE (UPDATE ilike true SET a = 1)"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM NEW TABLE (UPDATE ilike false SET a = 1)"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM FINAL TABLE (MERGE ilike true USING s ON 1 = 1 WHEN MATCHED THEN UPDATE SET a = 1)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT (delete ILIKE true) FROM t"));
        }

        @Test
        void testHashCommentHidingSemicolonFailsClosed() {
            // An identifier-shaped '#name' the temp-table heuristic cannot anchor used to become a MySQL comment that
            // hid the ';' and the DELETE after it, although SQL Server executes that DELETE.
            for (String sql : new String[] { "SELECT * FROM t1 WITH (NOLOCK), #t2; DELETE FROM x", "SELECT * FROM t1 a WITH (NOLOCK), #t2; DELETE FROM x",
                    "SELECT * FROM dbo.fn_table(1) AS f, #t2; DELETE FROM x", "SELECT * FROM (SELECT 1) AS d (c1), #t2; DELETE FROM x",
                    "SELECT * FROM t1 TABLESAMPLE (10 PERCENT), #t2; DELETE FROM x", "SELECT 1 #foo ; UPDATE t SET x=1", "SELECT 1 ##g; DROP TABLE t" }) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // '##name' (a SQL Server global temp table) is identifier-shaped too
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1 ## note; more"));

            // SQL Server (and H2's MSSQLServer/Oracle modes) read even a lone '#' as a name, so a ';' on a '#' comment line
            // fails closed whatever follows the '#' (this used to be accepted as a conventional MySQL comment)
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1 # note; more note"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1 # note; more note\nFROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 # note, more note\nFROM t"));
            // an anchored temp table is a table, so the ';' is seen and the second statement classified as before
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t1, #t2; DELETE FROM x"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t1, #t2; SELECT 2"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t1 WITH (NOLOCK), #t2"));
        }

        @Test
        void testHashLabelLeadingContextAcrossCommentsAndLineBreaks() {
            for (final String lineBreak : List.of("\n", "\r\n", "\r")) {
                for (final String gap : List.of(" ", " /* gap */ ", lineBreak, " -- gap" + lineBreak, " # note" + lineBreak)) {
                    final String prefix = "SELECT 1; # note" + lineBreak + "#first:" + gap + "#:" + gap;
                    final String read = prefix + "SELECT 2";
                    assertTrue(SqlParser.isSyntacticallyReadQuery(read), read);
                    assertTrue(SqlParser.isReadOrInsertQuery(read), read);

                    // Stopping look-ahead at each '#' must still inspect the statement after a label, including its own hashes.
                    assertAllReadGatesReject(prefix + "DELETE FROM t");
                    assertAllReadGatesReject(prefix + "SELECT a # INTO new_t FROM t");
                    assertAllReadGatesReject(read + "; #last: UPDATE t SET a = 1");
                }
            }
        }

        @Test
        void testLoneHashLabelWithSpaceOrCommentBeforeColonExposesStatement() {
            // "# :" is the same T-SQL label shape as "#x :" and "#:": the statement after it must stay visible.
            for (final String sql : new String[] { "SELECT 1;\n# : DELETE FROM t", "SELECT 1;\n#\t: DELETE FROM t", "SELECT 1;\n#/*c*/: DELETE FROM t",
                    "# : DELETE FROM t\nSELECT 1", "SELECT 1;\n#x : DELETE FROM t", "SELECT 1;\n#: DELETE FROM t" }) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            // Ordinary MySQL comments are unaffected.
            for (final String sql : new String[] { "# TODO: delete later\nSELECT 1", "SELECT 1;\n# TODO: delete later", "SELECT 1\n# : note",
                    "# :\nSELECT 1" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
            }
        }

        @Test
        void testReadChecksRejectWritesAfterUnicodeHashLabels() {
            // T-SQL hash labels with vertical tab / horizontal Unicode whitespace / supplementary letters / combining marks.
            final String supplementary = new String(Character.toChars(0x1D465));
            for (final String sql : List.of("SELECT 1;\n#x\u000B: DELETE FROM t", "SELECT 1;\n#x\u00A0: DELETE FROM t",
                    "SELECT 1;\n#" + supplementary + ": DELETE FROM t", "SELECT 1;\n#a\u0301: DELETE FROM t")) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // Regression: with semicolon-less batches, the MERGE of a T-SQL join hint ("INNER MERGE JOIN") started a new
        // statement, so a valid SELECT was rejected (HASH/LOOP/REMOTE hints were already accepted).
        @Test
        void testSemicolonlessBatchAcceptsMergeJoinHint() {
            for (final String sql : new String[] { "SELECT * FROM a INNER MERGE JOIN b ON a.id = b.id",
                    "SELECT * FROM a LEFT OUTER MERGE JOIN b ON a.id = b.id", "SELECT * FROM a FULL MERGE JOIN b ON a.id = b.id",
                    "SELECT * FROM a RIGHT /* c */ MERGE JOIN b ON a.id = b.id" }) {
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
            }

            assertTrue(BATCHES.isReadOrInsertQuery("INSERT INTO t SELECT * FROM a INNER MERGE JOIN b ON a.id = b.id"));

            // A MERGE statement after a hint, or a MERGE not followed by JOIN, is still a new statement.
            assertBatchGatesReject("SELECT * FROM a INNER HASH JOIN b ON a.id = b.id MERGE t USING s ON 1 = 1 WHEN MATCHED THEN DELETE;");
            assertBatchGatesReject("SELECT * FROM a INNER MERGE JOIN b ON a.id = b.id MERGE t USING s ON 1 = 1 WHEN MATCHED THEN DELETE;");
            assertBatchGatesReject("SELECT * FROM a LEFT MERGE t USING s ON 1 = 1 WHEN MATCHED THEN DELETE;");
        }

        @Test
        void testSemicolonlessBatches_quotedCteNamesCannotStartAStatement() {
            for (final String name : List.of("[update]", "[delete]", "\"insert\"")) {
                final String cte = "WITH " + name + " AS (SELECT 1 AS n) ";
                final String select = "SELECT n FROM " + name;
                assertTrue(BATCHES.isSyntacticallyReadQuery(cte + select));
                assertTrue(BATCHES.isReadOrInsertQuery(cte + "INSERT INTO t " + select));
                assertFalse(BATCHES.isReadOrInsertQuery(cte + select + " DELETE FROM t"));
            }
        }

        @Test
        void testSemicolonlessBatchIsNotSplit() {
            // Documented model for the BUILT-IN configuration: only ';' separates statements. A T-SQL batch that
            // chains statements without a semicolon is scanned as ONE statement, so its second verb is not at a
            // statement-start position. Splitting is opt-in via TokenizerConfig.Builder.withSemicolonlessBatches(true).
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 DELETE FROM t"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1; DELETE FROM t"));
        }

        @Test
        void testSemicolonlessBatchReservedTsqlControlFlowVerbs() {
            // BEGIN, IF, WHILE, ADD and WAITFOR are reserved T-SQL statement openers; IF/WHILE/WAITFOR followed by '(' are
            // not function calls there.
            for (final String sql : new String[] { "SELECT 1 BEGIN DISABLE TRIGGER ALL ON t END", "SELECT 1 IF 1=1 DISABLE TRIGGER ALL ON t",
                    "SELECT 1 IF (1=1) DISABLE TRIGGER ALL ON t", "SELECT 1 WHILE 1=0 DISABLE TRIGGER ALL ON t",
                    "SELECT 1 BEGIN TRY DISABLE TRIGGER ALL ON t END TRY BEGIN CATCH END CATCH", "SELECT 1 ADD SIGNATURE TO p BY CERTIFICATE c",
                    "SELECT 1 BEGIN DIALOG @h FROM SERVICE s TO SERVICE 't'", "SELECT 1 WAITFOR (RECEIVE * FROM q), TIMEOUT 10",
                    "SELECT 1 AS a WAITFOR (RECEIVE TOP (1) * FROM q)", "SELECT 1 COMMIT", "SELECT 1 ROLLBACK" }) {
                assertBatchGatesReject(sql);
            }

            // DISABLE/ENABLE are not reserved, but before the reserved TRIGGER they can only open a statement
            assertBatchGatesReject("SELECT 1 x DISABLE TRIGGER ALL ON t");
            assertBatchGatesReject("SELECT 1 AS x ENABLE /* c */ TRIGGER tr ON t");
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT disable, enable FROM t"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT 1 disable FROM t"));

            // CASE ... ELSE ... END is not split; MySQL's IF() function is (documented trade-off of the T-SQL setting)
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT CASE WHEN a = 1 THEN 1 ELSE 2 END FROM t"));
            assertTrue(BATCHES.isReadOrInsertQuery("SELECT CASE WHEN a = 1 THEN 1 ELSE 2 END FROM t"));
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT IF(a, 1, 2) FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT IF(a, 1, 2) FROM t"));

            // Regression (2026-10-13): the Service Broker END CONVERSATION opens a statement, also with a comment between
            // the words. CONVERSATION is not reserved, so the contrived alias "CASE ... END conversation" is rejected too
            // (fail-closed).
            for (final String sql : new String[] { "SELECT 1 END CONVERSATION @h", "SELECT 1 END CONVERSATION @h WITH CLEANUP",
                    "SELECT CASE WHEN a = 1 THEN 1 END end conversation @h", "SELECT 1 END /* c */ CONVERSATION @h", "SELECT 1 END -- c\nCONVERSATION @h" }) {
                assertBatchGatesReject(sql);
            }
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT 1; END CONVERSATION @h"));
            // A bare END still closes a CASE, and a quoted or longer word after it is an alias.
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT CASE WHEN a = 1 THEN 1 END FROM t"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT CASE WHEN a = 1 THEN 1 END AS conversation FROM t"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT CASE WHEN a = 1 THEN 1 END [conversation] FROM t"));

            // RECEIVE is deliberately NOT a batch split: it is not reserved, and SQL Server requires the statement before a
            // RECEIVE to end with ';', so a semicolon-less "SELECT 1 RECEIVE * FROM q" is a syntax error there, never a
            // queue read. Splitting at it would only reject identifiers named receive. The forms that can run a queue read
            // (the ';'-delimited one, a leading RECEIVE and WAITFOR (RECEIVE ...)) are still rejected.
            for (final String sql : new String[] { "SELECT 1 RECEIVE TOP (1) * FROM q", "SELECT 1 RECEIVE * FROM q", "SELECT 1 receive * from q",
                    "SELECT 1 AS a RECEIVE /* c */ * FROM q", "SELECT 1 RECEIVE (message_body) FROM q", "SELECT receive FROM q", "SELECT q.receive FROM q",
                    "SELECT [receive] FROM q", "SELECT \"receive\" FROM q", "SELECT a AS receive FROM t WHERE receive = 1 ORDER BY receive" }) {
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertTrue(BATCHES.isReadOrInsertQuery(sql), sql);
            }
            assertAllReadGatesReject("SELECT 1; RECEIVE * FROM q");
            assertAllReadGatesReject("RECEIVE TOP (1) * FROM q");
            assertBatchGatesReject("SELECT 1 WAITFOR (RECEIVE * FROM q)");

            // A label starts a statement, and the ';' rule is not verifiable after one, so RECEIVE right after a label
            // (also across whitespace and comments) splits (fail-closed); "::" casts and ":receive" parameters are no labels.
            for (final String sql : new String[] { "SELECT 1 AS a lbl:RECEIVE * FROM q", "SELECT 1 lbl: RECEIVE * FROM q",
                    "SELECT 1 AS a lbl: /* c */ RECEIVE TOP (1) * FROM q", "SELECT 1 AS a lbl:\nRECEIVE * FROM q", "SELECT 1 AS a lbl: -- c\nreceive * FROM q",
                    "SELECT 1 x#:RECEIVE * FROM q", "SELECT 1 x@: RECEIVE * FROM q" }) {
                assertBatchGatesReject(sql);
            }
            // Regression (2026-10-13): the same holds for the Service Broker SEND and MOVE (CONVERSATION), also after a label chain.
            for (final String sql : new String[] { "SELECT 1 AS a lbl: SEND ON CONVERSATION @h", "SELECT 1 AS a x@:lbl:SEND ON CONVERSATION @h",
                    "SELECT 1 AS a ##:lbl:SEND ON CONVERSATION @h", "SELECT 1 AS a x#:SEND ON CONVERSATION @h",
                    "SELECT 1 AS a lbl: /* c */ send ON CONVERSATION @h", "SELECT 1 AS a lbl: MOVE CONVERSATION @h TO @g",
                    "SELECT 1 AS a x@:lbl:MOVE CONVERSATION @h TO @g", "SELECT 1 AS a lbl: -- c\nmove CONVERSATION @h TO @g" }) {
                assertBatchGatesReject(sql);
            }
            for (final String sql : new String[] { "SELECT x::receive FROM q", "SELECT x:: receive FROM q", "SELECT * FROM q WHERE a = :receive",
                    "SELECT * FROM q WHERE a=:receive", "SELECT * FROM q WHERE a IN (:receive, :b)", "SELECT 1 send", "SELECT 1 AS send FROM t",
                    "SELECT send, move FROM t WHERE move = 1", "SELECT 1 AS a SEND ON CONVERSATION @h", "SELECT * FROM t WHERE a = :send" }) {
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertTrue(BATCHES.isReadOrInsertQuery(sql), sql);
            }
            assertTrue(BATCHES.isReadOrInsertQuery("INSERT INTO t (a) VALUES (:receive)"));

            // the default (no batch split) behaviour is unchanged
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 RECEIVE * FROM q"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 END CONVERSATION @h"));
        }

        @Test
        void testSemicolonlessBatchSplitsAtCopyIntoAndRenameObject() {
            // Azure Synapse / Fabric Warehouse statements on non-reserved words.
            for (final String sql : new String[] { "SELECT a FROM s COPY INTO t FROM 'https://x/y.csv'",
                    "SELECT a FROM s\nCOPY INTO t FROM 'https://x/y.csv' WITH (FILE_TYPE = 'CSV')", "SELECT a FROM s RENAME OBJECT dbo.t TO u",
                    "SELECT a FROM s RENAME OBJECT::dbo.t TO u", "SELECT a FROM s\nRENAME DATABASE d TO e", "SELECT a FROM s copy /* c */ into t FROM 'x'" }) {
                assertFalse(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            // copy / rename as names stay accepted.
            for (final String sql : new String[] { "SELECT * FROM t copy", "SELECT 1 rename", "SELECT copy FROM t", "SELECT rename, copy FROM t",
                    "SELECT a FROM t copy WHERE copy.a = 1", "SELECT a FROM t rename WHERE rename.object = 1" }) {
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertTrue(BATCHES.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testSemicolonlessBatchStatementAfterLabel() {
            // "lbl:DELETE" is a T-SQL label followed by a statement, not the named parameter ":DELETE".
            assertBatchGatesReject("SELECT 1 AS a lbl:DELETE FROM t");
            // Regression (2026-10-13): a T-SQL identifier, and so a label, may contain '#' and '@' after its first character.
            for (final String sql : new String[] { "SELECT 1 x#:DELETE FROM t", "SELECT 1 x@:DELETE FROM t", "SELECT 1 x#:UPDATE t SET a = 1",
                    "SELECT 1 x##:DELETE FROM t", "SELECT 1 x@#:DELETE FROM t" }) {
                assertBatchGatesReject(sql);
            }
            // '#'/'@' inside a name, "::" casts and parameters after an operator are still no labels.
            for (final String sql : new String[] { "SELECT a#b FROM t", "SELECT a@b, #t.c FROM #t", "SELECT x::int FROM t", "SELECT x#::int FROM t",
                    "SELECT * FROM t WHERE a = :p", "SELECT * FROM t WHERE a = @p", "SELECT * FROM t WHERE a = ?" }) {
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertTrue(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT * FROM t WHERE a=:delete"));
            assertTrue(BATCHES.isReadOrInsertQuery("SELECT * FROM t WHERE a = :delete AND b IN (:update)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE a=:delete"));
        }

        @Test
        void testSemicolonlessBatchUnanchoredTempTableIsSqlToEveryScanner() {
            // With batches on, "#t.c" is a temp-table column to the statement splitter; masking and the other scanners
            // used to read it as a MySQL comment instead, skipping the '\' quote that hid the DELETE from the splitter.
            for (final String sql : new String[] { "SELECT * FROM #t WHERE #t.c = '\\' ; DELETE FROM y --'",
                    "SELECT * FROM #t WHERE #t.c = '\\' DELETE FROM y --'", "SELECT #t.c INTO x FROM #t", "SELECT #t.c FROM #t DELETE FROM y" }) {
                assertBatchGatesReject(sql);
            }

            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT * FROM #t WHERE #t.c = 'a\\b'"));
            assertTrue(BATCHES.isReadOrInsertQuery("SELECT * FROM #t WHERE #t.c = 'a\\b'"));
        }

        @Test
        void testStatementLeadingHashLabelIsNotAMySqlComment() {
            // Regression (2026-10-13): a T-SQL name, and so a label, may start with '#', so a statement-leading "#x:" or "#:"
            // is a label and the statement after it runs under SQL Server; reading the line as a MySQL comment hid it.
            for (final String sql : new String[] { "SELECT 1; #x: DELETE FROM t", "SELECT 1; #: DELETE FROM t", "SELECT 1;#:DELETE FROM t",
                    "SELECT 1; #x /* gap */: DELETE FROM t", "SELECT 1; /* c */ #: UPDATE t SET a = 1", "SELECT 1; #: EXEC p", "SELECT 1; #x@1: DELETE FROM t",
                    "#x: DELETE FROM t\nSELECT 1", "#: DELETE FROM t\nSELECT 1", "SELECT 1; #x: #y: DELETE FROM t", "SELECT 1; #x: SELECT a # INTO x FROM t",
                    // '@' (and '#') may continue the label name
                    "SELECT 1; #@: DELETE FROM t", "SELECT 1; #x@: DELETE FROM t", "SELECT 1;\n#x@y: DELETE FROM t", "SELECT 1;\n#x#y: DELETE FROM t" }) {
                assertAllReadGatesReject(sql);
            }

            // A label before a SELECT stays a read; ordinary MySQL comment lines and temp tables are unaffected.
            for (final String sql : new String[] { "SELECT 1; #x: SELECT 2", "SELECT 1; # note\nSELECT 2", "# note\nSELECT 1", "# TODO: delete later\nSELECT 1",
                    "SELECT 1; # TODO: delete later\nSELECT 2", "SELECT * FROM #t; SELECT * FROM ##g", "SELECT a FROM t # c\nWHERE b = 1", "SELECT 1\n#c\n#c\n",
                    "SELECT 1;\n#x::int\nSELECT 2", "SELECT 1;#x::\nSELECT 2", "SELECT 1; #x /* gap */ : SELECT 2", "SELECT 1; #x /* no end" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO #t VALUES (1)"));

            // Documented fail-closed trade-off: a MySQL comment line that looks like a statement-leading label is rejected.
            assertFalse(SqlParser.isSyntacticallyReadQuery("#TODO: delete later\nSELECT 1"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1;\n#TODO: delete later\nSELECT 2"));
        }

        @Test
        void testStatementLeadingHashNamesRespectLabelAndBatchBoundaries() {
            for (final String gap : List.of(" ", "\t", "/**/", " /* note */ ")) {
                assertAllReadGatesReject("SELECT 1;\n#x" + gap + ": DELETE FROM t");
                assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1; #x" + gap + ": SELECT 2"));
                assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1; #x" + gap + "::int\nSELECT 2"));
            }
            for (final String name : List.of("#@p", "#1p", "#$p", "#purge", "##global")) {
                assertBatchGatesReject(name + " 1\nSELECT 1");
            }
            assertTrue(SqlParser.isSyntacticallyReadQuery("# ordinary comment\nSELECT 1"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("#x /* comment\nSELECT 1"));
        }

        @Test
        void testSelectInto_secondStatementSelectIntoAfterSemicolonIsDetected() {
            // ';' resets the depth-0 select-list state; a SELECT ... INTO in the next statement counts.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; SELECT a INTO #t FROM b"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; SELECT a INTO #t FROM b"));
        }

        @Test
        void testSemicolonlessBatchOnlyForUpdateIsAClauseCarveOut() {
            // "ON <verb>" and "DO <verb>" used to be read as ON DELETE/ON UPDATE and ON CONFLICT DO UPDATE clauses, but T-SQL
            // also has "SET NOCOUNT ON" and accepts conflict/do as column names, so they hid a second statement.
            for (final String sql : new String[] { "SELECT 1 SET NOCOUNT ON DELETE FROM t", "SELECT 1 SET XACT_ABORT ON UPDATE t SET a = 1",
                    "SELECT 1 SET NOCOUNT ON DROP TABLE t", "SELECT 1 SET NOCOUNT ON EXEC p", "SELECT 1 SET NOCOUNT ON TRUNCATE TABLE t",
                    "SELECT 1 SET NOCOUNT ON\nDELETE FROM t", "SELECT 1 SET NOCOUNT ON /*x*/ DELETE FROM t",
                    "SELECT * FROM a JOIN b ON conflict = 1 WHERE x = do DELETE FROM t", "SELECT * FROM a JOIN b ON conflict = do EXEC p",
                    "SELECT * FROM a JOIN b ON conflict = 1 WHERE x = do UPDATE t SET a = 1", "SELECT * FROM t FOR DELETE FROM t",
                    "SELECT a FROM t THEN DROP TABLE t" }) {
                assertBatchGatesReject(sql);
            }

            assertFalse(BATCHES.isReadOrInsertQuery("INSERT INTO t2 SELECT 1 SET NOCOUNT ON DELETE FROM t"));
            assertFalse(BATCHES.isReadOrInsertQuery("INSERT INTO t2 SELECT * FROM a JOIN b ON conflict = 1 WHERE x = do DROP TABLE t"));

            // FOR UPDATE is still a clause; the upserts and MERGE the other carve-outs served are rejected either way
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT * FROM t FOR UPDATE"));
            assertTrue(BATCHES.isReadOrInsertQuery("SELECT * FROM t FOR UPDATE"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT 1 SET NOCOUNT ON"));
            assertTrue(BATCHES.isReadOrInsertQuery("INSERT INTO t (id) VALUES (1) ON CONFLICT (id) DO NOTHING"));
            assertFalse(BATCHES.isReadOrInsertQuery("INSERT INTO t (id, a) VALUES (1, 2) ON DUPLICATE KEY UPDATE a = 2"));
            assertFalse(BATCHES.isReadOrInsertQuery("INSERT INTO t (id) VALUES (1) ON CONFLICT (id) DO UPDATE SET a = 1"));
            assertFalse(BATCHES.isReadOrInsertQuery("MERGE INTO t USING s ON t.id = s.id WHEN MATCHED THEN UPDATE SET a = 1"));
        }

        @Test
        void testBatchModeVerbsNumericGlueLabelsAndJoinContextBranches() {
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT 1 DISABLE"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT CASE WHEN 1=1 THEN 1 END"));
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT 1 lbl : RECEIVE * FROM q"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT 1 ::RECEIVE FROM q"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT 1 + : RECEIVE FROM q"));
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT 1e1DELETE FROM t"));
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT 1eDELETE FROM t"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT 1eFOO FROM t"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT 1 FROM a LEFT OUTER JOIN b ON a.id = b.id"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT 1e FROM t"));
            assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT a$DELETE FROM t"));
            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT $DELETE FROM t"));
        }
    }

    @Nested
    class InsertClauses {
        // Regression: SQL Server's OPTION (MERGE JOIN) / (MERGE UNION) query hints and ClickHouse's merge(...) table function were
        // rejected as a nested MERGE statement, which needs INTO or USING.
        @Test
        void testMergeHintAndMergeFunctionAreNotNestedStatements() {
            for (final String sql : new String[] { "SELECT o.id FROM orders o JOIN customers c ON o.cid = c.id OPTION (MERGE JOIN)",
                    "SELECT id FROM a UNION SELECT id FROM b OPTION (MERGE UNION)", "SELECT id FROM a JOIN b ON a.x = b.x OPTION (MERGE JOIN, HASH JOIN)",
                    "SELECT id FROM a JOIN b ON a.x = b.x OPTION (HASH JOIN, MERGE JOIN)", "SELECT * FROM (merge(currentDatabase(), '^t'))" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertTrue(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO x SELECT a FROM y JOIN z ON y.i = z.i OPTION (MERGE JOIN)"));
        }

        @Test
        void testReadChecksRecognizeIdentifierBoundariesInInsertSources() {
            // Supplementary identifier code points and '@' suffixes keep words glued; OUTPUT subqueries do not settle INSERT source.
            final String supplementaryTail = new String(Character.toChars(0x1D465));
            assertTrue(!SqlParser.isSyntacticallyReadQuery("SELECT (delete is" + supplementaryTail + ") FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) OUTPUT (SELECT 1), inserted.a EXEC mutate"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO values@t EXEC mutate"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) VALUES (1e2ON CONFLICT (a) DO UPDATE SET a = 2)"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT from@x INTO new_t FROM old_t"));
        }

        @Test
        void testInsertIntoTableNamedTopKeepsKeywordOperatorExpressions() {
            for (final String expression : List.of("exec IS NULL", "exec IS NOT NULL", "exec BETWEEN 1 AND 2", "exec NOT BETWEEN 1 AND 2", "exec IN (1, 2)",
                    "exec NOT IN (1, 2)", "exec LIKE 'a%'", "exec NOT LIKE 'a%'", "exec AND TRUE", "exec OR FALSE", "exec COLLATE utf8mb4_bin",
                    "execute /* column */ is /* predicate */ null", "CASE exec WHEN 0 THEN 1 ELSE 2 END", "CASE WHEN exec THEN 1 ELSE 0 END",
                    "CASE WHEN TRUE THEN exec ELSE 0 END", "CASE WHEN TRUE THEN 0 ELSE exec END")) {
                final String sql = "INSERT top (SELECT id FROM s) RETURNING " + expression;
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            for (final String procedure : List.of("[IS]", "dbo.[IN]", "\"LIKE\"", "[WHEN]", "@procedure", "is_mutation", "collate_rows", "div", "xor")) {
                final String sql = "INSERT TOP ((SELECT 1)) INTO t EXEC " + procedure;
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // a table (or alias) named output in the INSERT target slot is not SQL Server's OUTPUT clause.
        @Test
        void testInsertTargetNamedOutputIsNotTheOutputClause() {
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO output SELECT execute FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT output SELECT execute FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t AS output SELECT execute FROM s"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO output EXEC p"));
        }

        @Test
        void testNestedMergeBracketedAliasAndQualifiedArraySubscript() {
            // A bracketed target alias need not have AS or a space. A subscript can instead
            // continue a column expression, even if another query in the group has a JOIN USING.
            for (final String target : List.of(".t [tg]", ".t[tg]", ".t\n[tg]", ".t /*c*/ [tg]", ".dbo.t [tg]", ".t [a]]b] /*c*/")) {
                final String sql = "INSERT INTO log SELECT * FROM (MERGE " + target + " USING s ON 1 = 1 WHEN MATCHED THEN DELETE OUTPUT deleted.a) x";
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            for (final String column : List.of("merge.x[1]", "merge.x [i]", "merge.x[1][2]")) {
                final String sql = "SELECT * FROM t AS merge WHERE (" + column + " = 2 AND y IN (SELECT a.id FROM a JOIN b USING (id)))";
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testReadOrInsertQueryHasClearPrimaryName() {
            final String read = "SELECT * FROM t";
            final String plainInsert = "INSERT INTO t VALUES (1)";
            final String upsert = "INSERT INTO t VALUES (1) ON CONFLICT (id) DO UPDATE SET value = 2";

            assertTrue(SqlParser.isReadOrInsertQuery(read));
            assertTrue(SqlParser.isReadOrInsertQuery(plainInsert));
            assertFalse(SqlParser.isReadOrInsertQuery(upsert));
        }

        @Test
        void testUnderscoreAndAtBoundariesInInsertUpsertClauseScanners() {
            // containsInsertReplaceClause
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT _replace WHERE id = 1"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT @replace WHERE id = 1"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT @@replace USING s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT a replace _where FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT a replace @where FROM s"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t REPLACE WHERE id = 1 VALUES (1)"));

            // containsOnConflictDoUpdateClause
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT _on conflict, do update FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT @on conflict, do update FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT on _conflict, do update FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT on @conflict, do update FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) VALUES (1) ON CONFLICT (a) DO _update"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) VALUES (1) ON CONFLICT (a) DO @update"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) VALUES (@1ON CONFLICT (a) DO UPDATE SET a = 2)"));

            // containsTokenSequence (ON DUPLICATE KEY UPDATE / INSERT OR REPLACE)
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT _on duplicate key update FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT @on duplicate key update FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT on _duplicate key update FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT on duplicate key @update FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT _insert or replace FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT @insert or replace FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT insert or _replace FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT insert or @replace FROM s"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) VALUES (1) ON DUPLICATE KEY UPDATE a = 2"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT OR REPLACE INTO t (a) VALUES (1)"));
        }

        // Regression: the upsert scanners reset on NBSP/NEL separators, unlike the INTO OUTFILE scan (fail closed on a separator that
        // some engine or connection character set reads as whitespace).
        @Test
        void testUpsertClauseAcrossNonJavaWhitespaceIsRejected() {
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON\u00A0DUPLICATE KEY UPDATE a = 1"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON DUPLICATE\u0085KEY UPDATE a = 1"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT\u00A0OR REPLACE INTO t VALUES (1)"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON\u00A0CONFLICT (id) DO\u00A0UPDATE SET a = 1"));

            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT (id) DO NOTHING"));
        }
    }

    @Nested
    class ProcedureCalls {
        @Test
        void testExecutableBlockCommentsAreRejectedBySafetyClassifiers() {
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; /*! DELETE FROM audit_log */"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1 /*! INTO backup_table */"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; /*M! DELETE FROM audit_log */"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (id) VALUES (1) /*! ON DUPLICATE KEY UPDATE id = 2 */"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 'x'/*! INTO backup_table */"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t SET p = 'x'/*! ON DUPLICATE KEY UPDATE p = 2 */"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1--/*! + side_effect_function() */"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT 1-- /*! + side_effect_function() */"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT 1--" + (char) 127 + "/*! + side_effect_function() */"));

            final char backslash = (char) 92;
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 'C:" + backslash + "'/*! INTO backup_table */ -- '"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 'C:" + backslash + "'--/*! + side_effect_function() */"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1--\u2003/*! + side_effect_function() */"));

            assertTrue(SqlParser.isReadOnlyQuery("SELECT '/*! DELETE FROM audit_log */'"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT 1 /* ordinary comment */"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT /*+ MAX_EXECUTION_TIME(1000) */ 1"));
        }

        @Test
        void testProcedureCallAfterSafeStatementIsRejected() {
            final List<String> statements = Arrays.asList("SELECT 1; CALL refresh_materialized_view()", "SELECT 1; {call refresh_materialized_view()}",
                    "SELECT 1; {? = call refresh_materialized_view()}", "SELECT 1; EXEC refresh_materialized_view",
                    "SELECT 1; EXECUTE refresh_materialized_view", "SELECT 1; /* invoke */ { ? /* return */ = /* verb */ CALL refresh_materialized_view() }",
                    "SELECT 1; -- invoke on next line\n EXEC refresh_materialized_view");

            for (final String sql : statements) {
                assertFalse(SqlParser.isReadOnlyQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // Regression: MariaDB may omit INTO, so "INSERT top (SELECT ...)" inserts into a table named top, but it reads like SQL
        // Server's INSERT TOP (...) clause; the scan then took "RETURNING exec" for an EXEC procedure source and rejected the
        // statement. An EXEC word that cannot be followed by a procedure reference (end, ',', an operator, AS) is a column.
        @Test
        void testInsertIntoTableNamedTopKeepsColumnsNamedExec() {
            for (final String sql : List.of("INSERT top (SELECT id FROM s) RETURNING exec", "INSERT top (SELECT id FROM s) RETURNING exec, id",
                    "INSERT top (SELECT id FROM s) RETURNING exec AS e", "INSERT top (SELECT id FROM s) RETURNING execute + 1",
                    "INSERT top (SELECT id FROM s) RETURNING exec /* last */", "INSERT top (SELECT id FROM s) RETURNING exec::text",
                    "INSERT top (SELECT id FROM s) RETURNING execute /* cast */ ::text", "INSERT INTO t SET exec = 1", "INSERT INTO t SET exec = :value",
                    "INSERT t SET a = 1, exec = 2")) {
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // Still procedure sources: a following name, variable, bracketed or quoted name, command string or comment-separated
            // name. "RETURNING exec alias" stays rejected: it also reads as INSERT TOP (SELECT ...) into a table named returning
            // fed by EXEC alias.
            for (final String sql : List.of("INSERT INTO t EXEC mutate", "INSERT INTO t EXEC @proc", "INSERT INTO t EXEC @rc = mutate",
                    "INSERT INTO t EXEC ('SELECT 1')", "INSERT INTO t EXEC [dbo].[mutate]", "INSERT INTO t EXEC \"mutate\"", "INSERT INTO t EXEC #mutate",
                    "INSERT INTO t EXEC -- c\n mutate", "INSERT INTO t EXECUTE/* c */mutate", "INSERT TOP ((SELECT 1)) INTO t EXEC mutate",
                    "INSERT TOP (SELECT 1) returning EXEC mutate", "INSERT top (SELECT id FROM s) RETURNING exec e")) {
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testInsertProcedureSourcesWithNamedBindingsAreRejected() {
            for (final String sql : List.of("INSERT INTO t EXEC :procedure", "INSERT INTO t EXEC :status = dbo.mutate",
                    "INSERT INTO t EXECUTE /* binding */ :status = dbo.mutate", "INSERT TOP (SELECT 1) INTO t EXEC :procedure",
                    "WITH c AS (SELECT 1) INSERT INTO t EXEC :status = dbo.mutate", "INSERT INTO t EXEC #{procedure}",
                    "INSERT INTO t EXEC #{status} = dbo.mutate")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(parsed.parameterizedSql()), parsed.parameterizedSql());
            }

            assertEquals("INSERT INTO t EXEC ? = dbo.mutate", ParsedSql.parse("INSERT INTO t EXEC :status = dbo.mutate").parameterizedSql());
        }

        // Regression: any '.' after an INSERT's EXEC made the word a qualifier (a column of a table named exec), so SQL Server's
        // module names with omitted leading parts ("EXEC ..p" = default database and schema, "EXEC .dbo.p") passed the gate as
        // an ordinary INSERT although they run a procedure.
        @Test
        void testInsertProcedureSourcesWithOmittedLeadingNamePartsAreRejected() {
            for (final String procedure : List.of("..mutate", " ..mutate", " .dbo.mutate", ".dbo.mutate", " . . mutate", " /* c */ ..mutate", " .mutate",
                    " .[dbo].[mutate]", " .\"dbo\".\"mutate\"", " .`dbo`.`mutate`", " .dbo.mutate;", " .dbo.mutate -1", " .dbo.mutate +1", " .dbo.mutate 'x'",
                    " .dbo.mutate @a = 1", " .dbo.mutate ?", " .dbo.mutate :value", " .dbo /* c */ . mutate WITH RECOMPILE")) {
                for (final String prefix : List.of("INSERT INTO t EXEC", "INSERT t (a) EXECUTE", "INSERT TOP ((SELECT 1)) INTO t EXEC",
                        "WITH c AS (SELECT 1) INSERT INTO t EXEC", "SELECT 1; INSERT INTO t EXEC")) {
                    final String sql = prefix + procedure;
                    assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                    assertFalse(SqlParser.isReadOnlyQuery(sql), sql);
                }
            }

            // A qualified name chain that ends the INSERT stays a call: MariaDB's "RETURNING exec.id" (table named top, INTO
            // omitted) reads equally as SQL Server's INSERT TOP (SELECT ...) into a table named returning fed by "EXEC .id".
            for (final String sql : List.of("INSERT top (SELECT id FROM s) RETURNING exec.id", "INSERT top (SELECT id FROM s) RETURNING exec.id e")) {
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testInsertProcedureSourcesWithPositionalBindingsAreRejected() {
            for (final String sql : List.of("INSERT INTO t EXEC ?", "INSERT INTO t EXEC ? = dbo.mutate", "INSERT INTO t EXECUTE ?",
                    "INSERT INTO t EXECUTE /* binding */ ? = dbo.mutate", "INSERT TOP (SELECT 1) INTO t EXEC ?",
                    "WITH c AS (SELECT 1) INSERT INTO t EXEC ? = dbo.mutate", "SELECT 1; INSERT INTO t EXEC ?")) {
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // Regression: the SELECT of a scalar subquery in SQL Server's INSERT TOP ((SELECT ...)) was taken as the INSERT's row
        // source, so a following EXEC procedure source was accepted as read-or-insert SQL.
        @Test
        void testInsertTopScalarQueryDoesNotHideProcedureSource() {
            for (final String sql : List.of("INSERT TOP ((SELECT 1)) INTO t EXEC mutate",
                    "INSERT TOP ((SELECT count(*) FROM limits)) INTO t (id) EXECUTE dbo.mutate",
                    "WITH c AS (SELECT 1 AS n) INSERT TOP ((SELECT n FROM c)) INTO t EXEC mutate")) {
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // Controls: after the TOP expression an ordinary source still settles the INSERT, a parenthesized query source does
        // too (a later RETURNING column may be named execute), and a table or alias named top is no TOP clause.
        @Test
        void testInsertTopScalarQueryKeepsOrdinarySourcesAndExecuteIdentifiers() {
            for (final String sql : List.of("INSERT TOP ((SELECT 1)) INTO t VALUES (1)", "INSERT TOP ((SELECT 1)) INTO t SELECT execute FROM s",
                    "INSERT TOP ((SELECT 1)) INTO execute (exec) SELECT id FROM s", "INSERT INTO t (id) (SELECT execute FROM s)",
                    "INSERT INTO t (SELECT execute FROM s) RETURNING execute", "INSERT INTO top (SELECT execute FROM s) RETURNING execute",
                    "INSERT INTO t AS top (SELECT execute FROM s) RETURNING execute")) {
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // Controls: a qualified column of a table named exec, followed by an operator, ',', a cast, AS or a reserved expression word,
        // or used as an operand, and exec as a qualified target name, are not procedure sources.
        @Test
        void testQualifiedExecColumnsAndTargetsRemainOrdinaryInserts() {
            for (final String sql : List.of("INSERT INTO exec SET exec.a = 1", "INSERT INTO exec SET exec . a = 1, exec.\"b\" = 2",
                    "INSERT INTO t SET a = exec.b", "INSERT INTO t SET a = 1, b = exec.c + 1", "INSERT INTO t SET a = (exec.b)",
                    "INSERT top (SELECT id FROM s) RETURNING exec.id AS e", "INSERT top (SELECT id FROM s) RETURNING exec.id, id",
                    "INSERT top (SELECT id FROM s) RETURNING exec.*", "INSERT top (SELECT id FROM s) RETURNING exec.id::text",
                    "INSERT top (SELECT id FROM s) RETURNING execute.id IS NULL", "INSERT top (SELECT id FROM s) RETURNING exec.id * 2",
                    "INSERT INTO exec.t SELECT 1", "INSERT INTO s.exec SELECT 1", "INSERT INTO \"s\".exec SELECT 1", "INSERT INTO t AS exec SELECT 1",
                    "INSERT INTO t SELECT exec.a FROM exec", "INSERT INTO t VALUES (1) RETURNING exec.a", "INSERT INTO t (exec.a) VALUES (1)")) {
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // A module name that omits only inner parts is unchanged: it starts with a name.
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t EXEC db..mutate"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t EXEC srv.db..mutate"));
        }

        @Test
        void testReadOrInsertAllowsExecInsideTargetNamesAndAliases() {
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO $exec VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO 1exec VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t AS $exec VALUES (1)"));
        }

        // Regression: the procedure scan continues at the verb after a statement's CTE list, but a list that resolved no verb
        // let that search run on into the following statements, so the jump passed over the "EXEC p" there. The public gates
        // reject such text anyway (every statement must start with an allowed verb), so the private scanner is checked directly.
        @Test
        void testProcedureScanJumpStaysWithinTheWithStatement() throws Exception {
            assertTrue(containsProcedureInvocation("WITH c AS (SELECT 1); EXEC p; SELECT 1"));
            assertTrue(containsProcedureInvocation("WITH c AS (SELECT 1) SELECT * FROM c; EXEC p"));
            assertTrue(containsProcedureInvocation("WITH c AS (SELECT 1) INSERT INTO c EXEC p"));
            assertFalse(containsProcedureInvocation("WITH c AS (SELECT 1) INSERT INTO c SELECT execute FROM s; SELECT 1"));
            assertFalse(SqlParser.isReadOrInsertQuery("WITH c AS (SELECT 1); EXEC p; SELECT 1"));
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @ValueSource(strings = { "INSERT INTO t OUTPUT 1EXEC('DELETE FROM users') VALUES (1)", "INSERT INTO t OUTPUT 1.5EXEC('DELETE FROM users') VALUES (1)",
                "INSERT INTO t OUTPUT 1.EXEC('DELETE FROM users') VALUES (1)", "INSERT INTO t OUTPUT 1eEXEC('DELETE FROM users') VALUES (1)",
                "INSERT INTO t OUTPUT $EXEC('DELETE FROM users') VALUES (1)", "INSERT INTO t OUTPUT $1EXEC('DELETE FROM users') VALUES (1)" })
        void testReadOrInsertRejectsOutputProcedureAfterNumericLiteral(final String sql) {
            assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
        }

        @Test
        void testProcedureInvocationLeadingDotAndInsertUpsertEdgeBranches() throws Exception {
            assertTrue(containsProcedureInvocation("CALL p()"));
            assertTrue(containsProcedureInvocation("EXEC p"));
            assertTrue(containsProcedureInvocation("EXECUTE p"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t 1eEXECUTE p"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t 1eFOO VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) VALUES (1e)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) VALUES (1e1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT TOP 10 INTO t VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT TOP (10) INTO t VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT TOP"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (TOP) VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (OUTPUT) VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t OUTPUT s.output SELECT 1"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t OUTPUT a$EXEC VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) VALUES ($1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t $1 VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t $"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) OUTPUT INSERTED.a SELECT 1"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT s.select FROM s"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO $exec VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1))"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t EXEC :"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT 1 + exec.a FROM s"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t EXEC ."));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t EXEC .p :"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE (update.x[1] = 1)"));
            assertAllReadGatesReject("SELECT (UPDATE .t [a] SET x = 1)");
            assertAllReadGatesReject("SELECT (MERGE .t [a] USING s ON 1=1 WHEN MATCHED THEN DELETE)");
            assertAllReadGatesReject("SELECT (DELETE .t [a] OUTPUT DELETED.x)");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT (UPDATE .t [a]"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE (delete.doc #> '{a}' IS NOT NULL)"));
            assertAllReadGatesReject("SELECT * FROM t WHERE (delete.x _ 'a')");
            assertAllReadGatesReject("SELECT * FROM t WHERE (delete.x _)");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT { ? } FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT { ?"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT { } FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT {"));

            // Unquoted Unicode 'İ'/'ı' prefilter hits, INSERT modifiers, INTO OUTFILE, and upsert clauses.
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT a\u0130 FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT a\u0131 FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT DELAYED INTO t VALUES (1) INTO OUTFILE 'f'"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT REPLACE INTO t VALUES (1) INTO OUTFILE 'f'"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT ABCDEFG INTO t VALUES (1) INTO OUTFILE 'f'"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t ('x', \"y\", `z`) VALUES (1) INTO OUTFILE 'f'"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1.INTO OUTFILE 'f'"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a.INTO OUTFILE 'f'"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT a.INSERT INTO t VALUES (1) INTO OUTFILE 'f'"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t ('replace', \"replace\", `replace`) VALUES (REPLACE + 1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON ON x CONFLICT DO NOTHING"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1) ON CONFLICT DO NOTHING"));

            // Nested statement verbs, SIMILAR TO, JSON_OBJECT VALUE, and companion row-source keywords.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE (delete SIMILAR TO 'a')"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE (delete SIMILAR foo 'a')"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE (delete SIMILAR TO\u200B 'a')"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE (delete LIKE TRUE\u200B)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE (delete IN (1) OR delete OR 1 = 1)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT JSON_OBJECT(update VALUE 1, insert VALUE 2)"));
            assertAllReadGatesReject("SELECT (REPLACE value EXEC p)");
            assertAllReadGatesReject("SELECT (REPLACE value EXECUTE p)");
            assertAllReadGatesReject("SELECT (REPLACE value DEFAULT VALUES)");
            assertAllReadGatesReject("SELECT (REPLACE value TABLE s)");
            assertAllReadGatesReject("SELECT (REPLACE value VALUE (1))");
            assertAllReadGatesReject("SELECT (REPLACE value SET a = 1)");
            assertAllReadGatesReject("SELECT (REPLACE value USING s)");
            assertAllReadGatesReject("SELECT (REPLACE value VALUES (1))");
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT (INSERT value EXEC p)"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT (INSERT value EXEC p)"));
            assertAllReadGatesReject("SELECT (UPDATE value OPTION (FAST 1) SET a = 1)");
            assertAllReadGatesReject("SELECT (UPSERT INTO t VALUES (1))");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT (UPSERT t VALUES (1))"));
            assertAllReadGatesReject("WITH c AS (ALTER TABLE t ADD a INT) SELECT 1");
            assertAllReadGatesReject("WITH c AS (CREATE TABLE t (a INT)) SELECT 1");
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT#"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT\u007F 1"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT [unclosed FROM t WHERE a != 1"));
        }
    }

    @Nested
    class SelectInto {
        @Test
        void testDeeplyNestedSelectIntoOverflowMask() {
            final String open = "(".repeat(70);
            final String close = ")".repeat(70);
            final String selectInto = "SELECT " + open + "SELECT 1 INTO new_table" + close + " FROM t";
            final String selectAfterFrom = "SELECT " + open + "SELECT 1 FROM u ORDER BY into" + close + " FROM t";

            assertReadGatesReject(selectInto);
            assertTrue(SqlParser.isSyntacticallyReadQuery(selectAfterFrom));
            assertTrue(SqlParser.isReadOrInsertQuery(selectAfterFrom));
        }

        @Test
        void testQualifiedInsertColumnDoesNotExemptIntoOutfile() {
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT a FROM t ORDER BY t.insert INTO OUTFILE '/tmp/x'"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT a FROM (SELECT 1 AS `insert`, 1 AS a) t ORDER BY t.insert INTO OUTFILE '/tmp/x'"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT a FROM t WHERE b = t.insert INTO DUMPFILE '/tmp/x'"));

            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO outfile VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT IGNORE INTO outfile VALUES (1)"));
        }

        // Regression: masking kept the closing tag's last '$', which the classifiers read as a name character, so "$$x$$INTO"
        // became the single name "$INTO" and PostgreSQL's SELECT ... INTO (which creates a table) passed the read gates.
        @Test
        void testReadGatesRejectSelectIntoGluedToDollarQuotedLiteral() {
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT $$x$$INTO b FROM t"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT $a$x$a$INTO b FROM t"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("WITH x AS (SELECT 1) SELECT $$x$$INTO b FROM x"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT $$x$$INTO b FROM t"));

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $$x$$ FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $$x$$AS y FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $$it's$$, $q$a$q$ FROM t"));
        }

        // Regression: a T-SQL/MySQL variable named like a keyword ("@from") ended the select list early and hid its INTO.
        @Test
        void testSelectIntoAfterVariableNamedFrom() {
            assertReadGatesReject("SELECT @from INTO x FROM t");
            assertReadGatesReject("SELECT @@from, @distinct INTO x FROM t");

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT @x FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a FROM t WHERE b = @into"));
        }

        @Test
        void testSelectIntoAndNestedDmlOnNameWithOneLeadingDot() {
            // SQL Server reads ".t" as a name with an omitted schema part, like "..t".
            for (final String sql : new String[] { "SELECT a INTO .t FROM s", "SELECT * INTO .t FROM s", "SELECT a INTO.t FROM s", "SELECT a INTO . t FROM s",
                    "SELECT a INTO .#t FROM s", "SELECT a INTO .[t] FROM s", "SELECT a INTO .\"t\" FROM s", "SELECT TOP 1 a INTO .t FROM s",
                    "SELECT a INTO /*c*/ .t FROM s", "SELECT a $INTO .t FROM s", "SELECT $INTO .t FROM s", "SELECT a INTO ..t FROM s",
                    "SELECT t.by INTO .x FROM s" }) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            for (final String sql : new String[] { "INSERT INTO x SELECT * FROM (DELETE .t OUTPUT deleted.*) AS d",
                    "INSERT INTO x SELECT * FROM (UPDATE .t SET a = 1 OUTPUT inserted.*) AS d",
                    "INSERT INTO x SELECT * FROM (MERGE .t USING s ON 1=1 WHEN MATCHED THEN DELETE OUTPUT deleted.*) AS d",
                    "INSERT INTO x SELECT * FROM (MERGE .t AS tgt USING s ON 1=1 WHEN MATCHED THEN DELETE OUTPUT deleted.*) AS d",
                    "SELECT * FROM (DELETE .t OUTPUT deleted.*) AS d" }) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // A nested INSERT is rejected only by the read gate; isReadOrInsertQuery permits INSERT.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM (INSERT .t OUTPUT inserted.* VALUES (1)) AS d"));

            // Semicolon-less batches: a verb after a value starts a statement on ".t" too ("..t" already did).
            for (final String sql : new String[] { "SELECT a FROM s DELETE .t WHERE x = 1", "SELECT a FROM s\nUPDATE .t SET a = 1",
                    "SELECT a FROM s EXEC .p" }) {
                assertFalse(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT a FROM s INSERT .t VALUES (1)"));

            // Qualified column references in operand positions stay accepted.
            for (final String sql : new String[] { "SELECT into.t FROM s", "SELECT a, into.t FROM s", "SELECT DISTINCT into.t FROM into",
                    "SELECT a + into.t FROM s", "SELECT (into.t) FROM s", "SELECT x.into.t FROM s", "SELECT [into].t FROM s",
                    "SELECT * FROM t WHERE (delete.x = 1)", "SELECT * FROM t WHERE (update.x IS NULL)", "SELECT * FROM t WHERE (merge.x IS NULL)",
                    "SELECT (delete.x) FROM t", "SELECT (delete.x + 1) FROM t", "SELECT * FROM t WHERE (delete.*)",
                    "SELECT * FROM t AS delete WHERE (delete.x ~ 'a')", "SELECT * FROM t AS delete WHERE (delete.x[1] = 2)",
                    "SELECT * FROM t AS delete WHERE (delete.data @> '{}')", "SELECT * FROM t AS delete WHERE (delete.data ? 'k')",
                    "SELECT * FROM t AS delete WHERE (delete.data #> '{a}' IS NULL)",
                    "SELECT * FROM t AS merge WHERE (merge.x ~ 'a' AND y IN (SELECT a.id FROM a JOIN b USING (id)))" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // An INTO after FROM is outside the select list, even if the preceding column ends in a keyword.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT t.by from ..x INTO t2 FROM s"));

            for (final String sql : new String[] { "SELECT delete.x FROM t", "SELECT a, update.x FROM t", "SELECT * FROM t WHERE x = delete.y" }) {
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
            }
        }

        @Test
        void testSelectIntoGluedToNumericLiteralIsRejected() {
            // SQL Server and PostgreSQL <= 14 read "1INTO" as "1 INTO".
            for (final String sql : new String[] { "SELECT 1INTO new_t FROM t", "SELECT 1.INTO new_t FROM t", "SELECT a, 2INTO new_t FROM t",
                    "SELECT 1e1INTO new_t", "SELECT 1;SELECT 1INTO new_t FROM t", "SELECT 1eINTO new_t", "SELECT $1INTO new_t FROM t" }) {
                assertReadGatesReject(sql);
            }

            for (final String sql : new String[] { "SELECT 1.5 FROM t", "SELECT x FROM t WHERE a = 1.5e3", "SELECT 2fa FROM t", "SELECT t.a1, 0x1F FROM t",
                    "SELECT 1 FROM t INTO @v" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // Regression: the trailing INTO OUTFILE scan dropped the INTO after any '.', including the decimal point of MySQL's
        // "1." literal, so "WHERE b = 1. INTO OUTFILE '/x'" (a server file write) passed both read gates.
        @Test
        void testTrailingIntoOutfileAfterDecimalPointIsRejected() {
            assertAllReadGatesReject("SELECT a FROM t WHERE b = 1. INTO OUTFILE '/tmp/x'");
            assertAllReadGatesReject("SELECT a FROM t WHERE b = 1.INTO DUMPFILE '/tmp/x'");
            assertAllReadGatesReject("SELECT a FROM t WHERE b = 1.5 INTO OUTFILE '/tmp/x'");

            // A qualified name is still a column, never the INSERT verb that would exempt the INTO.
            assertReadGatesReject("SELECT a FROM t ORDER BY t.insert INTO OUTFILE '/tmp/x'");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a FROM t WHERE b = t.into"));
        }

        @Test
        void testTrailingIntoOutfileIsNotReadOnly() {
            // Regression (2026-09-19): MySQL accepts (and since 8.0.20 prefers) "SELECT ... FROM t INTO
            // OUTFILE 'f'"; only the select-list position was rejected before.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t INTO OUTFILE '/tmp/x'"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t INTO DUMPFILE '/tmp/x'"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("select * from t into outfile '/tmp/x'"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * INTO OUTFILE '/tmp/x' FROM t"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1; SELECT * FROM t INTO OUTFILE '/tmp/x'"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT * FROM t INTO OUTFILE '/tmp/x'"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1); SELECT * FROM t INTO DUMPFILE '/tmp/x'"));

            // Session-variable and column/table names are unaffected.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a FROM t INTO @v"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT outfile, dumpfile FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 'INTO OUTFILE' FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a FROM t -- INTO OUTFILE 'x'"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO outfile VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO dumpfile SELECT 1"));
            // INSERT modifiers between INSERT and INTO must not turn a table named outfile into an INTO OUTFILE clause.
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT IGNORE INTO outfile VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT LOW_PRIORITY INTO dumpfile SELECT 1"));
            assertTrue(SqlParser.isReadOrInsertQuery("insert delayed into OUTFILE values (1)"));
            // ...but a real trailing INTO OUTFILE after such an INSERT is still rejected.
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT IGNORE INTO t SELECT * FROM s INTO OUTFILE '/tmp/x'"));
        }

        @Test
        void testInsertGluedToANameNeverExemptsIntoOutfile() {
            for (final String sql : new String[] { "SELECT a FROM t WHERE b = @insert INTO OUTFILE '/tmp/f'", "SELECT a FROM t _insert INTO OUTFILE '/tmp/f'",
                    "SELECT a FROM t $insert INTO OUTFILE '/tmp/f'", "SELECT a FROM t 1insert INTO DUMPFILE '/tmp/f'",
                    "SELECT a FROM t x insert INTO OUTFILE '/tmp/f'" }) {
                assertReadGatesReject(sql);
                assertFalse(SqlParser.isReadOnlyQuery(sql), sql);
            }

            // A real INSERT into a table named outfile stays an insert.
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT IGNORE INTO outfile VALUES (1)"));
        }

        @Test
        void testSelectInto_derivedTableSelectIntoIsDetected() {
            // SELECT ... INTO inside a derived table (depth 1) is still a table-creating statement.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT a FROM (SELECT b INTO #t FROM c) x"));
        }

        @Test
        void testSelectInto_dollarIdentifierDoesNotHang() {
            // Regression guard: '$' is an identifier char; the INTO scan must advance past it, not spin.
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertTrue(SqlParser.isReadOnlyQuery("SELECT a$ FROM t"));
                assertTrue(SqlParser.isReadOnlyQuery("SELECT $ FROM t"));
                assertTrue(SqlParser.isReadOnlyQuery("SELECT a$b, c$ FROM t$x WHERE y$ = 1"));
            });
        }

        @Test
        void testSelectInto_inSubquerySelectListIsDetected() {
            // SELECT ... INTO inside a subquery still creates a table -> not read-only / not no-update.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT a FROM t WHERE x IN (SELECT id INTO #tmp FROM s)"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT a FROM t WHERE x IN (SELECT id INTO #tmp FROM s)"));
        }

        @Test
        void testSelectInto_intoAfterFromIsReadOnly() {
            // A table named like the keyword, appearing after FROM, is not a SELECT ... INTO.
            assertTrue(SqlParser.isReadOnlyQuery("SELECT a FROM into_table"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT a FROM t JOIN into2 ON t.id = into2.id"));
        }

        @Test
        void testSelectInto_intoInWhereSubqueryAfterFromIsReadOnly() {
            // A correlated subquery with no INTO in its select list -> read-only.
            assertTrue(SqlParser.isReadOnlyQuery("SELECT a FROM t WHERE x IN (SELECT id FROM s WHERE s.into = 1)"));
        }

        @Test
        void testSelectInto_qualifiedAndContainingIdentifiersAreReadOnly() {
            assertTrue(SqlParser.isReadOnlyQuery("SELECT t.into FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT into_col FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT into$ FROM t"));
        }

        @Test
        void testSelectInto_qualifiedColumnNamedFromIsReadOnly() {
            // A qualified column named like the FROM keyword must not end the SELECT-list scan early.
            assertTrue(SqlParser.isReadOnlyQuery("SELECT a.from FROM t"));
        }

        @Test
        void testSelectInto_qualifierDotSeparatedByCommentsOrWhitespaceIsReadOnly() {
            // A qualifier dot may be separated from the identifier by whitespace or a comment; such a
            // qualified column (a.into / into.x) must not be read as the SELECT ... INTO keyword.
            assertTrue(SqlParser.isReadOnlyQuery("SELECT a . into FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT a./* x */into FROM t"));
            assertTrue(SqlParser.isReadOnlyQuery("SELECT into/* */.x FROM t"));
        }

        // ----------------------------------------------------------------------------------------------
        // SELECT ... INTO detection: only an INTO in the SELECT list (before that query's FROM) counts.
        // Table names after FROM, qualified names such as t.into, and identifiers merely containing
        // "into" do not. ('$' is an identifier char and must not spin the INTO scan.)
        // ----------------------------------------------------------------------------------------------

        @Test
        void testSelectInto_realSelectIntoIsNotReadOnly() {
            assertFalse(SqlParser.isReadOnlyQuery("SELECT * INTO newt FROM t"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT a, b INTO newt FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT * INTO newt FROM t"));
            // Outer SELECT ... INTO even when a derived table follows.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT a INTO #t1 FROM (SELECT b FROM s) x"));
        }

        @Test
        void testSelectInto_scalarSubqueryInSelectListThenIntoIsDetected() {
            // A scalar subquery in the select list closes its own depth; the outer INTO (before the
            // outer FROM) must still be detected at depth 0.
            assertFalse(SqlParser.isReadOnlyQuery("SELECT (SELECT max(x) FROM y) INTO #t FROM z"));
        }

        // Regression: "$1." also reads as a number, so "$1.insert" was taken for the INSERT verb and exempted the MySQL
        // INTO OUTFILE after it; "$1" is a plain identifier in MySQL, which writes the file.
        @Test
        void testDollarDigitQualifiedInsertColumnDoesNotExemptIntoOutfile() {
            assertReadGatesReject("SELECT a FROM t AS $1 WHERE $1.insert INTO OUTFILE '/tmp/x'");
            assertReadGatesReject("SELECT a FROM t AS $1 ORDER BY $1.insert INTO DUMPFILE '/tmp/x'");
            assertReadGatesReject("SELECT b = 1. INTO OUTFILE '/tmp/x' FROM t");
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO outfile VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT IGNORE INTO outfile VALUES (1)"));
        }

        // Regression: INTO OUTFILE separated by a character that Character.isWhitespace does not cover (NEL, NBSP).
        @Test
        void testIntoOutfileAcrossNonJavaWhitespaceIsRejected() {
            for (final int separator : new int[] { 0x0085, 0x00A0 }) {
                assertReadGatesReject("SELECT 1 FROM t INTO~OUTFILE '/x'".replace("~", Character.toString(separator)));
            }

            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO~outfile VALUES (1)".replace("~", Character.toString(0x00A0))));
        }

        @Test
        void testIsNonUpdateQueryRejectsSelectIntoAfterLeadingInsert() {
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO audit_log VALUES (1); SELECT value INTO snapshot FROM source"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO audit_log VALUES (1); SELECT value FROM source"));
        }

        @Test
        void testSelectInto_insertIntoSelectStaysReadOrInsert() {
            // "INSERT INTO ... SELECT ..." is a plain insert; the INTO belongs to INSERT, not a SELECT INTO.
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) SELECT a FROM s"));
        }

        @Test
        void testSelectIntoAfterIsDistinctFromIsRejected() {
            for (final String sql : new String[] { "SELECT a IS DISTINCT FROM b INTO new_t FROM t", "SELECT 1 IS DISTINCT FROM 2 INTO new_t",
                    "SELECT a IS NOT DISTINCT FROM b INTO new_t FROM t", "SELECT a IS DISTINCT FROM b AS c INTO new_t FROM t" }) {
                assertReadGatesReject(sql);
            }

            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO x VALUES (1); SELECT a IS DISTINCT FROM b INTO new_t FROM t"));

            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a IS DISTINCT FROM b FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT a IS NOT DISTINCT FROM b FROM t WHERE c IS DISTINCT FROM d"));
        }

        @Test
        void testFromQualifierAndSchemaWithOmittedDatabase() {
            for (final String schema : List.of("dbo", "[my schema]", "\"sales\"", "\u0060sales\u0060")) {
                final String path = "from. /* schema */ " + schema + " .items";
                assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT " + path + " INTO result FROM source"), path);
                assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT x FROM . " + schema + " .items"), path);
            }
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT x FROM ."));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT x FROM .dbo"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT from.name INTO result FROM src"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT x FROM into.items WHERE into.active = 1 ORDER BY into.id"));
            final var batches = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSemicolonlessBatches(true).build());
            assertTrue(batches.isSyntacticallyReadQuery("SELECT x FROM delete.items WHERE delete.active = 1 ORDER BY delete.id"));
            assertFalse(batches.isSyntacticallyReadQuery("SELECT x FROM items DELETE FROM items"));

            // Hits hasOmittedNamePart returning false at EOF (requires "INTO" in SQL to pass prefilter).
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT x, into_col FROM ."));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT x, into_col FROM .t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT x, into_col FROM .dbo.t"));

            // Overflow BitSet when closing parens >= 64 with null overflow, semicolon reset, $INTO targets, variables, numbers.
            final String open65 = "(".repeat(65);
            final String close65 = ")".repeat(65);
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT " + open65 + "into_col" + close65 + " FROM t; SELECT 1"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $INTO WHERE 1 = 1"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT $INTO ORDER BY 1"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT t.from INTO .t FROM s"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 + into.a FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT @@rowcount, @1, @, \"t\".1x, `t`.1x, [t].1x, .5 FROM t"));
            assertEquals(4, SqlParser.numericLiteralEnd("0X1F", 0, false));
            assertEquals(1, SqlParser.numericLiteralEnd("0", 0, false));
            assertEquals(4, SqlParser.numericLiteralEnd("1e-2", 0, false));
            assertEquals(1, SqlParser.numericLiteralEnd("1e+x", 0, false));
            assertEquals(1, SqlParser.numericLiteralEnd("1e", 0, false));
        }
    }

    @Nested
    class LeadingKeywords {
        // SQL Server ends a keyword at '@' ("SELECT@@VERSION"), so an '@' glued to the verb keeps the fast path; the answer
        // must not depend on a leading comment that disables it.
        @Test
        void testAtSignGluedToLeadingVerbIsTheSameUnderEveryReading() {
            for (final String sql : new String[] { "SELECT@@VERSION", "SELECT@x 1", "SELECT@x FROM t" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isSyntacticallyReadQuery("/**/" + sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery("/**/" + sql), sql);
            }

            assertTrue(SqlParser.isReadOrInsertQuery("INSERT@x INTO t VALUES (1)") == SqlParser.isReadOrInsertQuery("/**/INSERT@x INTO t VALUES (1)"));
        }

        // Regression: "([Delete Flag]" after a block comment, and a PostgreSQL column named like a verb followed by a JSON operator,
        // read as a nested statement.
        @Test
        void testBracketNameAfterCommentAndVerbColumnBeforeJsonOperatorAreAccepted() {
            for (final String sql : new String[] { "SELECT ISNULL(/*x*/[Delete Flag], 0) FROM #t", "SELECT ISNULL( /* a */ /* b */ [Delete Flag], 0) FROM #t",
                    "SELECT (delete ? 'k') FROM t", "SELECT (delete @> '{}') FROM t", "SELECT (update ? 'k'), (merge @> x), (insert ?| array['a']) FROM t" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // Plain T-SQL bracket identifiers after a line comment in a function call are also accepted now that
            // bracket-as-punctuation mode runs only when brackets are actually ambiguous.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT ISNULL( -- c\n[Delete Flag], 0) FROM #t"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT ISNULL( -- c\n[Delete Flag], 0) FROM #t"));
            // MySQL reads "#>" as a comment that leaves "(delete" open, so this stays rejected.
            assertReadGatesReject("SELECT (delete #> '{a}') FROM t");

            // The look-back over comments stays linear for many brackets that each follow '(' and a comment.
            assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT " + "(/* c */[a-b]), ".repeat(20000) + "1 FROM t")));
        }

        // Regression: a keyword that marks a verb-named word as a column ("(delete IS NULL)", "(delete GLOB NULL)") was matched without
        // checking where it ends, but H2 reads a name through characters Java treats as identifier parts. H2 ran "(DELETE is" + U+200B + ")"
        // and "(DELETE glob NULL" + U+0001 + ")" (the alias is NULL + U+0001), which the read gates accepted.
        @Test
        void testColumnMarkingKeywordMustEndAtAWordBoundary() {
            for (final String sql : new String[] { "SELECT * FROM OLD TABLE (DELETE is\u200B)", "SELECT * FROM OLD TABLE (DELETE and\u0085)",
                    "SELECT * FROM OLD TABLE (DELETE glob NULL\u0001)", "SELECT * FROM OLD TABLE (DELETE glob TRUE\u200B)",
                    "SELECT * FROM OLD TABLE (DELETE value\u200B x)", "SELECT * FROM OLD TABLE (DELETE glob SIMILAR TO\u200B 'x')",
                    "INSERT INTO x SELECT a FROM (DELETE is#x OUTPUT deleted.a) AS d",
                    "INSERT INTO x SELECT a FROM (DELETE value OUTPUT\u200B deleted.a) AS d" }) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // Ordinary separators after the keyword still end it.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT id FROM t WHERE (delete IS NULL) AND (delete" + (char) 9 + "IN (1)) AND (delete GLOB NULL)"));
        }

        // Regression: the leading-verb fast path took "SELECT#x" for SELECT under every reading, but the SQL Server reading
        // keeps "SELECT#x" as one name (an implicit procedure call), so the answer depended on a leading "/**/".
        @Test
        void testHashGluedToLeadingVerbIsCheckedUnderEveryReading() {
            assertFalse(SqlParser.isSyntacticallyReadQuery("/**/SELECT#x 1"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT#x 1"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT#x INTO t VALUES (1)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT 1 #x"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a FROM #tmp"));

            // A MySQL comment glued to the verb is rejected as documented; separated by a space it stays a comment.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT#note\n a FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT#note\n INTO t VALUES (1)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT #note\n a FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT #note\n INTO t VALUES (1)"));
        }

        @Test
        void testKeywordScannersMatchWordsInPlace() {
            // Characterisation (2026-10-13): the INTO OUTFILE, statement-start and CTE-list scanners compare words in
            // place instead of reading a substring per word; the match stays case-insensitive and whole-word.
            assertFalse(SqlParser.isSyntacticallyReadQuery("select * from t Into OutFile '/tmp/x'"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("select * from t into dumpFILE '/tmp/x'"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT intox, outfiles, into_outfile FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT a FROM t WHERE b = t.insert"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT OR ABORT INTO outfile VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT OR FAIL INTO dumpfile VALUES (1)"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT HIGH_PRIORITY INTO outfile VALUES (1)"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT high_priorit INTO outfile VALUES (1)"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT OR IGNORE INTO t SELECT * FROM s INTO OUTFILE '/tmp/x'"));
            // CTE list: AS / MATERIALIZED open a body, a verb-named CTE fills the name slot, SEARCH/CYCLE suffixes are skipped
            assertTrue(SqlParser.isSyntacticallyReadQuery("with Delete as materialized (select 1) select * from delete"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("WITH RECURSIVE update AS (SELECT 1) SEARCH DEPTH FIRST BY insert SET ord SELECT * FROM update"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("WITH c AS (SELECT 1) uPDATE t SET a = 1"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("with c as (delete from t returning 1) select * from c"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM FINAL TABLE (insert into t values (1))"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t WHERE (merge IS NULL) AND (update, delete) = (1, 2)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT x FROM (SELECT 1 AS x FROM (WITH d AS (SELECT 1) SELECT 1) y) z"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT x FROM (WITH d AS (SELECT 1) DELETE FROM t RETURNING 1) z"));
        }

        @Test
        void testLeadingVerbBoundariesInStatementLists() {
            assertTrue(SqlParser.isSyntacticallyReadQuery(" SeLeCt 1; \t; select(2); /* comment */ (SELECT 3); "));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT 1; InSeRt INTO t VALUES (2); WITH x AS (SELECT 3) SELECT * FROM x;"));
            for (final String tail : List.of("SELECTED 1", "select$more", "SELECT\u0301 1", "INSERTION x", "SELECT x INTO copied FROM t")) {
                assertReadGatesReject("SELECT 1; " + tail + ";");
            }
        }

        @Test
        void testMoneyAndHashOperatorsPreserveTheFollowingKeywordBoundary() {
            for (final String sql : List.of("SELECT $INTO t FROM x", "SELECT $.5INTO t FROM x", "SELECT a#1INTO t FROM x", "SELECT 2 #1INTO t",
                    "SELECT a#1.2INTO t FROM x", "SELECT a#1e2INTO t FROM x")) {
                assertAllReadGatesReject(sql);
            }
            for (final String sql : List.of("SELECT $DELETE FROM t", "SELECT $.5DELETE FROM t", "SELECT $UPDATE t SET k=1")) {
                assertBatchGatesReject(sql);
            }
            for (final String sql : List.of("SELECT $into FROM t", "SELECT $into AS x FROM t", "SELECT $into + 1 FROM t", "SELECT a$into t FROM x",
                    "SELECT price$delete FROM t", "SELECT price FROM #1temp")) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
            }
        }

        // Regression: text shaped like "(update required)" that one lexical reading exposes from a dollar quote, a MySQL '#' comment or a
        // backslash-escaped literal was rejected; a nested verb now also needs the word it cannot run without. DELETE needs none: H2
        // runs "(DELETE t)", so "(delete later)" in such text stays rejected (pinned trade-off).
        @Test
        void testNestedVerbNeedsItsCompanionWordBeforeTheParenthesisCloses() {
            for (final String sql : new String[] { "SELECT $$Note (update required)$$ AS msg FROM t", "SELECT a FROM t # todo (update index)\nWHERE b = 1",
                    "SELECT * FROM t WHERE a IN ('can\\'t', '(update failed)', 'won\\'t')", "SELECT $$ (merge pending) (upsert later) (insert x) $$ FROM t" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t (a) SELECT a FROM s # (delete later)\n"));
            assertAllReadGatesReject("SELECT * FROM OLD TABLE (DELETE t)");

            // Every verb with its companion word is still a nested statement, wherever the word sits before the ')'.
            for (final String sql : new String[] { "SELECT * FROM FINAL TABLE (UPDATE (SELECT * FROM t) SET a = 1)",
                    "SELECT * FROM NEW TABLE (UPDATE TOP (1) t SET a = 0)", "SELECT * FROM FINAL TABLE (MERGE INTO t KEY(id) VALUES (1, 99))",
                    "SELECT * FROM t WHERE x = (UPSERT INTO t VALUES (1) RETURNING *)", "SELECT * FROM NEW TABLE (UPDATE t /* SET */ SET a = 0)",
                    "SELECT * FROM NEW TABLE (UPDATE t SET a = 0" }) {
                assertAllReadGatesReject(sql);
            }

            assertFalse(SqlParser
                    .isReadOrInsertQuery("INSERT INTO x (a) SELECT a FROM (MERGE t USING s ON 1=1 WHEN MATCHED THEN DELETE OUTPUT deleted.a) AS c(a)"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO x SELECT a FROM (DELETE TOP (1) FROM t OUTPUT deleted.a) AS d"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO x SELECT a FROM (DELETE #t OUTPUT deleted.a\n) AS d"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM FINAL TABLE (INSERT t (a) OUTPUT inserted.a VALUES (1))"));
        }

        @Test
        void testOmittedTargetPartsDoNotTurnStatementVerbsIntoColumnQualifiers() {
            for (final String name : List.of("..t", ".dbo.t", ". /* gap */ .t", ".[dbo].[t]", ".\"dbo\" . \"t\"")) {
                assertAllReadGatesReject("SELECT a INTO " + name + " FROM source");
                assertAllReadGatesReject("SELECT * INTO " + name + " FROM source");
                assertAllReadGatesReject("SELECT source.* INTO " + name + " FROM source");
                assertAllReadGatesReject("SELECT * FROM (DELETE " + name + " OUTPUT deleted.a) AS d");
                assertAllReadGatesReject("SELECT * FROM (UPDATE " + name + " SET a = 2 OUTPUT inserted.a) AS d");
                assertBatchGatesReject("SELECT 1 DELETE " + name + " WHERE a = 1");
                assertBatchGatesReject("SELECT 1 EXEC " + name);
            }
            for (final String sql : List.of("SELECT into.x FROM t", "SELECT into.dbo.x FROM t", "SELECT t.into FROM t", "SELECT a, into.dbo.col FROM t",
                    "SELECT b+into.dbo.c FROM t", "SELECT a FROM t GROUP BY into.dbo.col", "SELECT x FROM t WHERE into.dbo.col=1",
                    "SELECT ALL into.dbo.col FROM t", "SELECT DISTINCT into.dbo.col FROM t", "SELECT (update.x = 1) FROM t",
                    "SELECT (delete.schema.x = 1) FROM t")) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(BATCHES.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testReadGatesAcceptBracketedNamesThatStartWithAStatementVerb() {
            // CockroachDB allows only DML, EXPLAIN, SELECT and SHOW in brackets, and DML there needs RETURNING, so every other
            // bracketed text that starts with a verb is a SQL Server/SQLite name, or a tag in a literal or comment.
            for (final String sql : new String[] {
                    "SELECT [Export Date], [Call Time], [Restore Point], [Create Date], [Alter Date], [Cancel Reason], [Pause Time], [Resume Text] FROM t",
                    "SELECT [Export Date] FROM t WHERE [Call Time] > ?", "SELECT * FROM t WHERE x IN (SELECT [Import Date] FROM u)",
                    "SELECT * FROM [SHOW JOBS]", "SELECT * FROM [SELECT 1]", "SELECT [Backup], [Restore], [call] FROM t", "SELECT [Exec Time (UTC)] FROM t",
                    "SELECT [Call Duration (sec)], [Agent] FROM Calls", "SELECT [Execute Date (UTC)] FROM t", "SELECT [Backup Size To Date] FROM t",
                    "SELECT [Pause Job Id] FROM t", "SELECT [Cancel Session Date] FROM t", "SELECT [Create Schedule Date] FROM t",
                    "SELECT * FROM t WHERE msg = '[pause job requested]'", "SELECT * FROM t WHERE msg = '[call center (east)] x'",
                    "SELECT [With Update], [With Last Update], [With Insert Count], [Explain Update Reason] FROM t",
                    "SELECT * FROM t WHERE a LIKE '[with update pending]%'", "SELECT * FROM t WHERE message = '[Export to CSV] failed'",
                    "SELECT * FROM t WHERE message LIKE '[Import from Excel]%'", "SELECT * FROM t WHERE note = '[Call (555) 123-4567]'",
                    "-- [Export to CSV] report\nSELECT * FROM t", "/* [Backup to S3] */ SELECT * FROM t",
                    "SELECT [Export To Excel], [Import From], [Restore From Backup], [Alter Table Name], [Call (Mobile)] FROM t",
                    "SELECT [Restore \"today\"], [Restore (\"fast\")] FROM t", "SELECT [Backup snapshot for \"today\"] FROM t WHERE note = 'TO'",
                    "SELECT [Call's Total], COUNT(*) FROM t", "SELECT [Create's Date] FROM [dbo].[Orders]", "SELECT * FROM [EXPLAIN DELETE FROM t]" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        // Regression: the SQLite reading took a MySQL "#word" comment that starts a statement as a parameter and exposed the rest of its
        // line, but SQLite reports a syntax error for a statement-leading parameter and runs nothing from there (sqlite-jdbc-verified).
        @Test
        void testSqliteStatementLeadingParameterIsALexError() {
            for (final String sql : new String[] { "#fetch users\nSELECT * FROM t", "#TODO fix\nSELECT * FROM t", "SELECT 1;\n#note delete later\nSELECT 2",
                    "SELECT 1;\n#n DELETE FROM t", "SELECT 1;\n/* c */ #n DELETE FROM t" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // A parameter after the statement's first token still swallows its Tcl-style suffix (SQLite runs the DELETE).
            assertAllReadGatesReject("SELECT :a(') ; DELETE FROM t ; --'");
        }

        // Regression: a verb-named column before ILIKE, REGEXP, RLIKE, GLOB or SIMILAR TO was read as a nested DELETE, so
        // "(delete ILIKE 'x%')", which H2 runs, was rejected and union(...) threw. These words are not reserved everywhere (H2 runs
        // "(DELETE glob)" on a table named glob), so only a literal or parameter operand counts: no DELETE target is followed by one.
        @Test
        void testVerbNamedColumnBeforePatternOperatorIsNotANestedStatement() {
            for (final String sql : new String[] { "SELECT id FROM t WHERE (delete ILIKE 'x%')", "SELECT id FROM t WHERE (delete REGEXP 'x')",
                    "SELECT id FROM t WHERE (delete RLIKE 'x')", "SELECT id FROM t WHERE (delete GLOB 'x*')", "SELECT id FROM t WHERE (delete SIMILAR TO 'x%')",
                    "SELECT id FROM t WHERE (delete ILIKE ?) AND (update REGEXP :p)", "SELECT id FROM t WHERE (delete ilike E'x') OR (delete GLOB $1)",
                    "SELECT id FROM t WHERE (delete RLIKE 5) OR (delete ILIKE #{p})", "SELECT id FROM t WHERE (delete /* c */ ILIKE /* d */ N'x')",
                    "SELECT id FROM t WHERE (delete ILIKE :p) AND (a = 1)" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
            }

            // The builders' set-operation and subquery gates accept them too.
            assertEquals("SELECT id FROM t UNION SELECT id FROM t WHERE (delete ILIKE 'x%')",
                    Dsl.PSC.select("id").from("t").union("SELECT id FROM t WHERE (delete ILIKE 'x%')").build().query());
            assertNotNull(Dsl.PSC.select("id").from("t").where(Filters.and(Filters.expr("delete REGEXP 'x'"), Filters.eq("a", 1))).toSubQuery());

            // Any other operand keeps the statement reading: a DELETE whose target is named like the operator still counts.
            for (final String sql : new String[] { "SELECT * FROM OLD TABLE (DELETE glob)", "SELECT * FROM OLD TABLE (DELETE ilike x)",
                    "SELECT * FROM FINAL TABLE (DELETE ilike WHERE a ILIKE 'x')", "SELECT * FROM OLD TABLE (DELETE similar)",
                    "SELECT * FROM OLD TABLE (DELETE similar WHERE a = 'x')" }) {
                assertAllReadGatesReject(sql);
            }

            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO x SELECT a FROM (DELETE ilike OUTPUT deleted.a) AS d"));
            // Pinned trade-offs: an expression operand, or SIMILAR without TO, is not a literal.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT id FROM t WHERE (delete ILIKE lower(x))"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT id FROM t WHERE (delete SIMILAR 'x')"));
        }

        // Regression: a column that shares a data-change verb's name (non-reserved in PostgreSQL, MySQL and H2) was read as a nested
        // statement when followed by a keyword operator, rejecting the builders' own junction output "(merge IS NULL) AND (a = ?)".
        @Test
        void testVerbNamedColumnInParenthesesIsNotANestedStatement() {
            final String junction = Dsl.PSC.select("id").from("t").where(Filters.and(Filters.isNull("merge"), Filters.eq("a", 1))).build().query();
            assertEquals("SELECT id FROM t WHERE (merge IS NULL) AND (a = ?)", junction);

            for (final String sql : new String[] { junction, "SELECT id FROM t WHERE (upsert IS NOT NULL) OR (insert IN (?, ?))",
                    "SELECT id FROM t WHERE (upsert LIKE ?) AND (replace NOT LIKE ?)", "SELECT CAST(merge AS INT), (upsert LIKE 'a') FROM t",
                    "SELECT (merge::int), (merge AND x), (update::int) FROM t", "SELECT * FROM t WHERE (update IS NULL) OR (delete BETWEEN 1 AND 2)",
                    "SELECT * FROM t WHERE (merge IS NULL OR merge = 0) AND (insert IN (1, 2))", "SELECT (merge IS NULL), CAST(delete AS int) FROM t",
                    "SELECT id FROM t UNION SELECT id FROM u WHERE (merge IS NULL)" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
            }

            // The builders' subquery and set-operation gates accept these again.
            assertNotNull(Dsl.PSC.select("id").from("t").where(Filters.and(Filters.isNull("merge"), Filters.eq("a", 1))).toSubQuery());
            assertNotNull(Dsl.PSC.select("id").from("t").where(Filters.or(Filters.isNotNull("upsert"), Filters.in("insert", List.of(1, 2)))).toSubQuery());
            assertNotNull(Dsl.PSC.select("id").from("t").where(Filters.and(Filters.like("upsert", "a%"), Filters.eq("a", 1))).toSubQuery());
            assertEquals("SELECT id FROM t UNION SELECT id FROM u WHERE (merge IS NULL)",
                    Dsl.PSC.select("id").from("t").union("SELECT id FROM u WHERE (merge IS NULL)").build().query());

            // A real nested statement after a column-like start is still rejected.
            assertAllReadGatesReject("SELECT * FROM t WHERE (merge IS NULL) AND x IN (SELECT a FROM OLD TABLE (DELETE FROM t))");
        }

        // Regression: a column named delete that opens a JSON object entry (JSON_OBJECT(delete:1), JSON_OBJECT(delete VALUE NULL), which
        // H2 runs) was read as a nested DELETE. No statement verb is followed by ':'. H2 reserves VALUE, and SQL Server, the only other
        // engine that runs a DELETE nested in a query, continues "DELETE value" only with WITH, OUTPUT, FROM, WHERE or OPTION.
        @Test
        void testVerbNamedJsonObjectKeyIsNotANestedStatement() {
            for (final String sql : new String[] { "SELECT JSON_OBJECT(delete:1) FROM (VALUES 'key') AS t(delete)",
                    "SELECT JSON_OBJECT(delete: 1, update : col) FROM t", "SELECT JSON_OBJECTAGG(delete:1) FROM t", "SELECT JSON_OBJECT(delete:delete) FROM t",
                    "SELECT JSON_OBJECT(delete VALUE 1) FROM t", "SELECT JSON_OBJECT(delete VALUE ?, merge VALUE 'x') FROM t",
                    "SELECT JSON_OBJECT(KEY delete VALUE 1) FROM t", "SELECT JSON_OBJECT(delete VALUE NULL) FROM (VALUES 'key') AS t(delete)",
                    "SELECT JSON_OBJECT(delete VALUE -1) FROM t", "SELECT JSON_OBJECT(delete VALUE .5) FROM (VALUES 'key') AS t(delete)",
                    "SELECT JSON_OBJECT(delete VALUE -.5, update VALUE +1) FROM t", "SELECT id FROM t WHERE (delete ILIKE .5)",
                    "SELECT JSON_OBJECT(delete VALUE TRUE) FROM t", "SELECT JSON_OBJECT(delete VALUE col) FROM t",
                    "SELECT JSON_OBJECT(delete VALUE t.col) FROM t", "SELECT JSON_OBJECT(delete VALUE lower(col)) FROM t",
                    "SELECT JSON_OBJECT(delete VALUE \"col\") FROM t",
                    "SELECT id FROM t WHERE (delete ILIKE NULL) OR (delete REGEXP -1) OR (delete GLOB FALSE)" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
                assertTrue(BATCHES.isSyntacticallyReadQuery(sql), sql);
            }

            for (final String sql : new String[] { "SELECT * FROM OLD TABLE (DELETE value)", "SELECT * FROM OLD TABLE (DELETE value WHERE a = 1)",
                    "SELECT * FROM OLD TABLE (DELETE glob NULLx)", "SELECT * FROM OLD TABLE (DELETE glob x)" }) {
                assertAllReadGatesReject(sql);
            }

            // SQL Server's continuations of DELETE value, its qualified name or a hint keep the statement reading.
            for (final String sql : new String[] { "INSERT INTO x SELECT a FROM (DELETE value OUTPUT deleted.a) AS d",
                    "INSERT INTO x SELECT a FROM (DELETE value WITH (TABLOCK) OUTPUT deleted.a) AS d",
                    "INSERT INTO x SELECT a FROM (DELETE value.dbo.t OUTPUT deleted.a) AS d",
                    "INSERT INTO x SELECT a FROM (DELETE value /* c */ OUTPUT deleted.a) AS d",
                    "INSERT INTO x SELECT a FROM (DELETE value FROM value OUTPUT deleted.a) AS d" }) {
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // Pinned trade-off: a parenthesized value could be a hint list, so the DELETE reading stays.
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT JSON_OBJECT(delete VALUE (SELECT 1)) FROM t"));
        }

        @Test
        void testReadSafetyGatesRejectUnknownTopLevelStatementVerbs() {
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; VACUUM"));
            assertFalse(SqlParser.isReadOnlyQuery("SELECT 1; GRANT SELECT ON users TO app_user"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; PRAGMA journal_mode = WAL"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO audit_log VALUES (1); ANALYZE users"));

            final String safeReads = "SELECT '; VACUUM' AS text /* ; ANALYZE */; -- ; DROP\n" + "WITH c AS (SELECT 2) SELECT * FROM c; ;";
            assertTrue(SqlParser.isReadOnlyQuery(safeReads));
            assertTrue(SqlParser.isReadOrInsertQuery(safeReads));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT 1; INSERT INTO audit_log VALUES (1);"));
        }

        // Regression: H2 reads every character up to ' ' and every Unicode space as whitespace, so "(<NBSP>DELETE FROM t)" still runs
        // the nested DELETE (H2-verified for exactly these 26 characters); they no longer end the "directly after '('" position.
        @Test
        void testNestedDataChangeVerbAfterH2OnlyWhitespaceIsRejected() {
            final StringBuilder separators = new StringBuilder();

            for (char c = 0; c <= 0x1B; c++) {
                if (c <= 8 || c >= 0x0E) {
                    separators.append(c);
                }
            }

            separators.append('\u00A0').append('\u2007').append('\u202F');
            assertEquals(26, separators.length());

            for (int i = 0; i < separators.length(); i++) {
                final String c = String.valueOf(separators.charAt(i));
                assertAllReadGatesReject("SELECT * FROM OLD TABLE (" + c + "DELETE FROM t)");
                assertAllReadGatesReject("SELECT * FROM NEW TABLE (" + c + "UPDATE t SET a = 0)");
            }

            assertAllReadGatesReject("SELECT * FROM FINAL TABLE (\u00A0MERGE INTO t KEY(id) VALUES (1, 99))");
            assertAllReadGatesReject("SELECT * FROM t WHERE id IN (SELECT id FROM OLD TABLE (\u00A0DELETE FROM t WHERE id = 2))");
            assertAllReadGatesReject("SELECT * FROM OLD TABLE (/*x*/\u00A0DELETE FROM t)");
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t SELECT * FROM OLD TABLE (\u00A0DELETE FROM t)"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT * FROM FINAL TABLE (\u0001INSERT INTO t VALUES (4, 40))"));
        }

        @Test
        void testLeadingDashCommentWithoutSpace_stillResolvesLeadingKeyword() {
            // Regression (2026-09-19): under MySQL's rule "--x" is not a comment, so that lexical mode
            // found no leading verb; the modes "disagreed" and isSelectQuery/isDeleteQuery returned
            // false. A mode that finds no verb at all now has no opinion.
            assertTrue(SqlParser.isSelectQuery("--x\nSELECT 1"));
            assertTrue(SqlParser.isSelectQuery("--TODO: review\nSELECT 1"));
            assertTrue(SqlParser.isDeleteQuery("--x\nDELETE FROM t"));
            assertTrue(SqlParser.isInsertQuery("--x\nINSERT INTO t VALUES (1)"));
            assertTrue(SqlParser.isUpdateQuery("--x\nUPDATE t SET a = 1"));
            assertFalse(SqlParser.isSelectQuery("--x\nDELETE FROM t"));

            // The verb that follows the comment still decides.
            assertFalse(SqlParser.isSelectQuery("--x\nDELETE FROM t; -- \nSELECT 1"));
            assertTrue(SqlParser.isSelectQuery("-- x\nSELECT 1"));
            assertTrue(SqlParser.isSelectQuery("#x\nSELECT 1"));
        }

        @Test
        void testLeadingVerbBoundaryRejectsNonAsciiGlueAcrossLeadingPositions() {
            assertFalse(SqlParser.isSelectQuery("SELECT\u20AC 1"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT OR REPLACE\u20AC INTO t VALUES (1)"));

            // Leading verb boundary after comments, parentheses, CTE WITH, and semicolons.
            assertFalse(SqlParser.isSelectQuery("/* c */ SELECT\u20AC 1"));
            assertFalse(SqlParser.isSelectQuery("(SELECT\u20AC 1)"));
            assertFalse(SqlParser.isSelectQuery("WITH\u20AC c AS (SELECT 1) SELECT 1"));
            assertFalse(SqlParser.isSelectQuery("/* c */ WITH\u20AC c AS (SELECT 1) SELECT 1"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("/* c */ INSERT OR REPLACE\u20AC INTO t VALUES (1)"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1; SELECT\u20AC 2"));
            assertFalse(SqlParser.isReadOrInsertQuery("SELECT 1; INSERT\u20AC INTO t VALUES (1)"));

            assertTrue(SqlParser.isSelectQuery("/* c */ SELECT@x"));
            assertTrue(SqlParser.isSelectQuery("SELECT#{x}"));
            assertTrue(SqlParser.isSelectQuery("(SELECT 1)"));
        }

        @Test
        void testLeadingVerbFastPathDoesNotBypassReadClassification() {
            // Leading-verb predicates deliberately work on malformed tails; read/write gates still
            // require complete lexical structure and inspect every statement and modifying clause.
            assertTrue(SqlParser.isSelectQuery(" \tSeLeCt 'unfinished"));
            assertTrue(SqlParser.isInsertQuery("insert 'unfinished"));
            assertTrue(SqlParser.isUpdateQuery("update [unfinished"));
            assertTrue(SqlParser.isDeleteQuery("delete \"unfinished"));
            assertFalse(SqlParser.isSelectQuery("SELECTED 'unfinished"));
            assertFalse(SqlParser.isSelectQuery("WITH c AS ('unfinished"));
            assertFalse(SqlParser.isSyntacticallyReadQuery(" \tSeLeCt 'unfinished"));
            assertFalse(SqlParser.isReadOrInsertQuery("insert 'unfinished"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT id INTO copied FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (1); DELETE FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT ';', [a;b] FROM t /* ; DELETE */"));
            assertTrue(SqlParser.isSelectQuery("--x\nSELECT 1"));
        }

        @Test
        void testLeadingVerbRequiresAgreementOnBlockCommentNesting() {
            // nested block comments hiding a different SQL verb under flat-comment dialects fail closed.
            assertFalse(SqlParser.isSelectQuery("/* outer /* inner */ DELETE FROM users; -- */\nSELECT 1"));
            assertFalse(SqlParser.isInsertQuery("/* outer /* inner */ DELETE FROM users; -- */\nINSERT INTO t VALUES (1)"));
        }

        @Test
        void testLeadingVerbRequiresAgreementOnLineCommentEnd() {
            // LF-only line-comment readings catch lone CR before SELECT hiding a following DELETE.
            assertFalse(SqlParser.isSelectQuery("-- note\rSELECT 1; --\nDELETE FROM t"));
            assertFalse(SqlParser.isSelectQuery("# note\rSELECT 1\nDELETE FROM t"));
            assertTrue(SqlParser.isSelectQuery("-- note\r\nSELECT 1"));
        }

        @Test
        void testQueryClassificationIgnoresNamedParameterKeywords() {
            for (final String sql : List.of("SELECT :into FROM t", "SELECT #{into} FROM t", "SELECT #{ into, jdbcType=VARCHAR } FROM t",
                    "SELECT * FROM t WHERE t.select = :into", "SELECT :insert OR REPLACE('a', 'b', 'c')", "SELECT #{insert} OR REPLACE('a', 'b', 'c')")) {
                assertTrue(SqlParser.isSelectQuery(sql), sql);
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT :value INTO archive FROM t"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT #{value} FROM t INTO OUTFILE 'result.txt'"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (:value) ON CONFLICT DO UPDATE SET v = :value"));
            assertFalse(SqlParser.isReadOrInsertQuery("INSERT INTO t VALUES (#{value}); DELETE FROM t"));
        }

        @Test
        void testLeadingKeywordsWithPlainCommentPrefixSkipWholeTextMasking() {
            final StringBuilder sb = new StringBuilder("INSERT INTO t VALUES ");

            for (int i = 0; i < 4000; i++) {
                sb.append(i == 0 ? "" : ",").append("(1, 'a\\'b', \"c\", `d`, E'x', b'1', [e], $$f$$, -- c\n 2)");
            }

            final String body = sb.toString();
            final String[] prefixed = { "/* c */ " + body, "-- c\n" + body, "( /* a */ -- b\n" + body };

            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                for (int k = 0; k < 100; k++) {
                    for (final String sql : prefixed) {
                        assertTrue(SqlParser.isInsertQuery(sql));
                        assertFalse(SqlParser.isSelectQuery(sql));
                        assertFalse(SqlParser.isInsertOrReplaceQuery(sql));
                    }
                }
            });

            // Prefixes whose reading depends on the lexical mode still take the full check.
            assertTrue(SqlParser.isInsertQuery("/* /* n */ */ INSERT INTO t VALUES (1)"));
            assertTrue(SqlParser.isInsertQuery("/* a /*/ INSERT INTO t VALUES (1)"));
            assertTrue(SqlParser.isInsertQuery("--x\nINSERT INTO t VALUES (1)"));
            assertTrue(SqlParser.isSelectQuery("-- c\n(SELECT 1) UNION (SELECT 2)"));
            assertTrue(SqlParser.isInsertQuery("/* c */ WITH c AS (SELECT 1) INSERT INTO t SELECT * FROM c"));
            assertFalse(SqlParser.isSelectQuery("/* c */ WITH c AS (SELECT 1) INSERT INTO t SELECT * FROM c"));
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @ValueSource(strings = { "SELECT\u20AC 1", "SELECT\u0301 1", "SELECT\u200B 1", "SELECT\u0001 1" })
        void testSelectRejectsGluedNonAsciiAndControlCharacters(final String badVerb) {
            assertFalse(SqlParser.isSyntacticallyReadQuery(badVerb), badVerb);
        }

        @Test
        void testLeadingKeywordsTsqlHashWithQuoteAxesAndPrefixCommentBranches() {
            // Hits hasLeadingKeywords READING_TSQL_HASH veto loop when non-bracket quote axes are active.
            assertFalse(SqlParser.isSelectQuery("WITH c AS (SELECT 'a\\'b' #) DELETE FROM t\n) SELECT 1"));
            assertTrue(SqlParser.isSelectQuery("WITH c AS (SELECT 'a\\'b' #) see docs\n) SELECT 1"));

            // plainLeadingPrefixEnd, hasUncommentedBlockCloseInFirstStatement, and lone-CR MySQL veto branches.
            assertFalse(SqlParser.isSelectQuery("/* a */ / SELECT 1"));
            assertTrue(SqlParser.isSelectQuery("/* a * b */ SELECT 1"));
            assertTrue(SqlParser.isSelectQuery("--\tcomment\nSELECT 1"));
            assertTrue(SqlParser.isSelectQuery("-- comment\r\nSELECT 1"));
            assertFalse(SqlParser.isSelectQuery("- SELECT 1"));
            assertTrue(SqlParser.isSelectQuery("/* a */ -- c\rSELECT 'x\\'' FROM t"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT /* outer /* inner */ */ /* c */ * / -- a\r\n# b\r\nOR REPLACE INTO t VALUES (1)"));

            // Wave 2: hasUncommentedBlockCloseInFirstStatement with comments/operators before stray '*/' and EOF,
            // lone-CR/hash with BRACKET_PUNCT_AXIS, Oracle masked==null / start<0, and plainLeadingPrefixEnd EOF cases.
            assertTrue(SqlParser
                    .isInsertOrReplaceQuery("INSERT /* outer /* inner */ /* c * d */ a / b * c -- x\r\n --y\n # z\r\n */ OR REPLACE INTO t VALUES (1)"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT /* outer /* inner */ INTO t VALUES (1) -- tail"));
            assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT /* outer /* inner */ INTO t VALUES (1) # tail"));
            assertFalse(SqlParser.isSelectQuery("-- c\rSELECT [a; DELETE FROM t]\nDELETE FROM t"));
            assertTrue(SqlParser.isSelectQuery("SELECT [a; DELETE FROM t] # note"));
            assertTrue(SqlParser.isSelectQuery("# c\nSELECT q'[unterminated"));
            assertFalse(SqlParser.isSelectQuery("# c\nq'[a]'"));
            assertFalse(SqlParser.isSelectQuery("/"));
            assertFalse(SqlParser.isSelectQuery("--"));
            assertFalse(SqlParser.isSelectQuery("-- a\r"));
        }
    }

    @Nested
    class CommonTableExpressions {
        @Test
        void testParenthesizedCteListTreatsASemicolonAsListPunctuation() {
            // A semicolon inside a parenthesized WITH list is list punctuation, not a new statement, so the query stays a read.
            final String sql = "SELECT * FROM (WITH a AS (SELECT 1); SELECT 2) s";
            assertTrue(SqlParser.isSyntacticallyReadQuery(sql));
        }

        // Regression: the procedure scan read only a statement's first word as its verb, so behind a CTE list
        // ("WITH c AS (...) INSERT INTO c EXEC p") the INSERT and its EXEC source were never seen and the statement passed
        // the read-or-insert gate.
        @Test
        void testCtePrefixedInsertCannotHideProcedureSource() {
            final SqlParser.Tokenizer batches = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSemicolonlessBatches(true).build());

            for (final String sql : List.of("WITH c AS (SELECT id FROM t) INSERT INTO c EXEC mutate",
                    "WITH c AS (SELECT id FROM t) INSERT INTO c (id) EXECUTE dbo.mutate",
                    "WITH c AS (SELECT id FROM t), d AS (SELECT id FROM c) INSERT INTO d EXEC('SELECT 1')",
                    "SELECT 1; WITH c AS (SELECT id FROM t) INSERT INTO c /* source */ EXEC mutate",
                    "WITH [c] AS (SELECT id FROM t) INSERT INTO [c] EXEC mutate")) {
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(batches.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testReadChecksResolveCteNamedRecursiveOnce() {
            // Double RECURSIVE consumption fix: CTE literally named "recursive" stays accepted.
            assertTrue(SqlParser.isSyntacticallyReadQuery("WITH RECURSIVE recursive(x) AS (SELECT 1) SELECT * FROM recursive"));
        }

        @Test
        void testReadChecksResolveCycleClausesBeforeMainStatement() {
            // PostgreSQL parenthesized CYCLE values, glued UESCAPE dollar quotes, and Oracle CYCLE followed by REPLACE.
            final String cte = "WITH RECURSIVE c(id) AS (SELECT 1 UNION ALL SELECT id + 1 FROM c WHERE id < 2) ";
            assertTrue(SqlParser.isSyntacticallyReadQuery(cte + "CYCLE id SET seen TO (true) DEFAULT (false) USING path SELECT * FROM c"));
            assertTrue(SqlParser.isSyntacticallyReadQuery(cte + "CYCLE id SET seen USING U&\"pa!0074h\" UESCAPE $$!$$SELECT * FROM c"));
            assertFalse(SqlParser.isReadOrInsertQuery(cte + "CYCLE id SET seen TO 'Y' DEFAULT 'N' REPLACE INTO t VALUES (1)"));
            assertFalse(SqlParser.isSelectQuery("WITH (SELECT 1) SELECT 1"));
            assertFalse(SqlParser.isSelectQuery("WITH c AS (SELECT 1); SELECT 1"));
        }

        @Test
        void testReadGatesRejectCockroachBulkIoStatementAsCteBody() {
            // CockroachDB runs any statement that returns rows as a CTE body.
            for (final String sql : new String[] { "WITH x AS (EXPORT INTO CSV 'a' FROM TABLE t) SELECT * FROM x",
                    "WITH x AS (EXPORT INTO PARQUET 'a' FROM SELECT * FROM t) SELECT * FROM x", "WITH x AS (BACKUP INTO 'a') SELECT * FROM x",
                    "WITH x AS (BACKUP TO ($1, $2)) SELECT * FROM x", "WITH x AS (BACKUP TABLE a, \"b)c\" INTO 'a') SELECT * FROM x",
                    "WITH x AS (BACKUP TENANT 5INTO 'a') SELECT * FROM x", "WITH x AS (BACKUP a INTO e'x') SELECT * FROM x",
                    "WITH x AS (RESTORE FROM LATEST IN 'a') SELECT * FROM x", "WITH x AS (RESTORE DATABASE d FROM 'a') SELECT * FROM x",
                    "WITH x AS (RESTORE SYSTEM USERS FROM LATEST IN 'a') SELECT * FROM x", "WITH x AS (IMPORT INTO t CSV DATA ('a')) SELECT * FROM x",
                    "WITH x AS (IMPORT TABLE t FROM PGDUMP 'a') SELECT * FROM x", "WITH x AS (IMPORT PGDUMP 'a') SELECT * FROM x",
                    "WITH x AS (IMPORT \"pgdump\" 'a') SELECT * FROM x", "WITH x AS (IMPORT \"pgdump\" e'a') SELECT * FROM x",
                    "WITH x AS (IMPORT \"pgdump\" $1) SELECT * FROM x", "WITH x AS (IMPORT \"pgdump\" ?) SELECT * FROM x",
                    "WITH x AS (IMPORT \"pgdump\" :p) SELECT * FROM x", "WITH x AS (WITH c AS (SELECT 1) BACKUP t INTO 'a') SELECT * FROM x",
                    "WITH x AS (RESTORE a, b FROM dir IN 'a') SELECT * FROM x",
                    "WITH x AS MATERIALIZED (/* c */ export -- c\n into CSV 'a' FROM TABLE t) SELECT * FROM x",
                    "WITH a AS (SELECT 1), x (f) AS (BACKUP _t INTO 'a') SELECT * FROM x",
                    "SELECT * FROM (WITH y AS (WITH x AS (RESTORE t FROM 'a') SELECT * FROM x) SELECT * FROM y) z",
                    "SELECT 1; WITH x AS (EXPORT INTO CSV 'a' FROM TABLE t) SELECT * FROM x", "INSERT INTO u WITH x AS (BACKUP INTO 'a') SELECT * FROM x" }) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOnlyQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                assertFalse(BATCHES.isSyntacticallyReadQuery(sql), sql);
                assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
            }

            // A target need not start with a letter.
            for (final String separator : new String[] { " ", "\t", "/* c */", "-- c\n", " /* c */\r\n" }) {
                for (final String target : new String[] { "sales", "_x", "\"q\"", "\"q\"\"x\"", "x.y", "_x.*", "a, b", "\u00c4tab" }) {
                    for (final String statement : new String[] { "BACKUP " + target + " INTO 'a'", "BACKUP " + target + " TO $1",
                            "RESTORE " + target + " FROM 'a'", "restore " + target + " from latest in 'a'" }) {
                        final String sql = "WITH x AS (" + statement.replace(" ", separator) + ") SELECT * FROM x";
                        assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                        assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
                    }
                }
            }

            // Columns, windows and column definitions with those names.
            for (final String sql : new String[] { "WITH x AS (SELECT export, backup, import, restore FROM t) SELECT * FROM x",
                    "SELECT * FROM f() AS (backup text, export int, import int, restore date)", "SELECT * FROM f() AS (export int)",
                    "SELECT * FROM f() AS (backup interval day to second, x int)", "SELECT * FROM f() AS t (restore, backup)",
                    "SELECT sum(a) OVER w FROM t WINDOW backup AS (ORDER BY a), w AS (backup RANGE BETWEEN 1 PRECEDING AND CURRENT ROW)",
                    "SELECT sum(a) OVER w FROM t WINDOW restore AS (PARTITION BY b), w AS (restore ORDER BY extract(day FROM c))",
                    "SELECT sum(a) OVER w FROM t WINDOW backup AS (PARTITION BY b), w AS (backup ORDER BY a IS DISTINCT FROM 1)",
                    "SELECT * FROM f() AS (import \"char\", x int)", "SELECT * FROM f() AS (import \"char\")",
                    "SELECT * FROM f() AS (import \"text\" COLLATE \"C\", b int)", "SELECT * FROM f() AS (import \"char\"[], b int)",
                    "WITH export AS (SELECT 1), backup (restore) AS (SELECT 2) SELECT * FROM export, backup",
                    "SELECT * FROM t WHERE (export IS NULL) AND (backup = 1) AND (restore) AND (import IN (1))", "SELECT export FROM backup" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // The search for the target of BACKUP stops at ';'.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM f() AS (backup text; SELECT a FROM 'b'"));
            // T-SQL reads '#' as part of a name and nests comments, so INTO is outside the comment there.
            assertFalse(SqlParser.isSyntacticallyReadQuery("WITH c SELECT #/*/**/*/INTO t)$$"));

            final String nested = "SELECT 1 FROM t WHERE x = " + "f(1) AS (backup a ".repeat(20_000);
            final String wide = "WITH x AS (SELECT 1) SELECT * FROM f() AS (backup " + "a, ".repeat(100_000) + "b)";
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                assertTrue(SqlParser.isSyntacticallyReadQuery(nested));
                assertTrue(SqlParser.isSyntacticallyReadQuery(wide));
            });
        }

        // Controls: suffix column lists, following CTEs, quoted and dollar-quoted mark values, MariaDB's CYCLE ... RESTRICT,
        // Oracle's SEARCH ordering options and its CYCLE form without USING all end the clause in the right place.
        @Test
        void testSuffixBoundariesPreserveColumnListsFollowingCtesAndDialectForms() {
            final String pairCte = "WITH RECURSIVE c(id, insert) AS (SELECT 1, 1 UNION ALL SELECT id + 1, insert FROM c WHERE id < 2) ";

            for (final String suffix : List.of("SEARCH DEPTH FIRST BY id, insert SET update ",
                    "CYCLE id, insert SET delete TO 'yes DEFAULT' DEFAULT 'no USING' USING update ",
                    "CYCLE id SET seen TO $$yes DEFAULT using$$ DEFAULT $$no USING default$$ USING update ",
                    "SEARCH /* order */ BREADTH FIRST BY id, insert SET \"delete\" CYCLE id SET update USING path ")) {
                final String sql = pairCte + suffix + ", d AS (SELECT id FROM c) SELECT * FROM d";
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
                assertTrue(SqlParser.isSyntacticallyReadQuery("WITH outer_cte AS (" + sql + ") SELECT * FROM outer_cte"), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(pairCte + suffix + "UPDATE target SET x = 1"), suffix);
                assertFalse(SqlParser.isReadOrInsertQuery(pairCte + suffix + "REPLACE INTO target SELECT id FROM c"), suffix);
                assertFalse(SqlParser.isReadOrInsertQuery(
                        "WITH outer_cte AS (" + pairCte + suffix + "UPDATE target SET x = 1 RETURNING x) SELECT * FROM outer_cte"), suffix);
            }

            for (final String sql : List.of(RECURSIVE_CTE + "CYCLE id RESTRICT SELECT * FROM c",
                    RECURSIVE_CTE + "SEARCH DEPTH FIRST BY id DESC NULLS LAST SET ord SELECT * FROM c",
                    "WITH c(id) AS (SELECT 1 FROM dual UNION ALL SELECT id + 1 FROM c WHERE id < 2) "
                            + "CYCLE id SET seen TO 'Y' DEFAULT 'N' SELECT * FROM c")) {
                assertTrue(SqlParser.isSelectQuery(sql), sql);
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isSyntacticallyReadQuery("WITH outer_cte AS (" + sql + ") SELECT * FROM outer_cte"), sql);
            }
        }

        @Test
        void testVerbAfterCompleteCteListAndH2WhitespaceIsTheStatementVerb() {
            // H2 reads NBSP, U+2007, U+202F and NEL as whitespace, so the verb glued to one right after the CTE list is the
            // statement verb there. Reading the character as punctuation left the list unresolved, and the glued verb then
            // counted as part of a name, so the SELECT inside the INSERT stood in for the verb.
            for (final String space : new String[] { " ", " ", " ", "\u0085" }) {
                final String insert = "WITH x AS (SELECT 1)" + space + "INSERT INTO t SELECT 1";
                assertFalse(SqlParser.isSyntacticallyReadQuery(insert), insert);
                assertTrue(SqlParser.isReadOrInsertQuery(insert), insert);
                assertTrue(SqlParser.isInsertQuery(insert), insert);
                assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1; " + insert), insert);
            }

            // Also after an H2 "//" comment, and in the nested CTE scan.
            assertReadGatesReject("WITH x AS (SELECT 1) // c\n DELETE FROM t WHERE a IN (SELECT 1)");
            assertReadGatesReject("WITH c AS (WITH x AS (SELECT 1) DELETE FROM t RETURNING 1) SELECT * FROM c");
            assertTrue(SqlParser.isDeleteQuery("WITH x AS (SELECT 1) DELETE FROM t WHERE a IN (SELECT 1)"));

            // A glued SELECT verb is still a read, and a verb glued into a CTE name (also after a non-ASCII letter) still is not
            // the verb.
            assertTrue(SqlParser.isSyntacticallyReadQuery("WITH x AS (SELECT 1) SELECT * FROM x"));
            assertReadGatesReject("WITH é select AS (SELECT 1) DELETE FROM t");
            assertReadGatesReject("WITH x select AS (SELECT 1) DELETE FROM t");
        }

        // Regression: a CYCLE mark value was scanned up to its DEFAULT/USING keyword across any parentheses, so every level of
        // nested "(WITH ... CYCLE ..." groups rescanned all deeper levels: quadratic (an 848 KB text took about 22 s). A constant
        // may have nested parentheses within a type modifier, but never a nested statement, so the scan stops before one.
        @Test
        void testNestedCycleMarkValueScansAreLinear() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final String level : new String[] { "(WITH c AS (SELECT 1) CYCLE id SET x TO 1 DEFAULT 0 ", "(WITH c AS (SELECT 1) CYCLE id SET x TO 1 ",
                        "(WITH c AS (SELECT 1) CYCLE id SET x TO 'Y' DEFAULT 'N'::t ", "(WITH c AS (SELECT 1) CYCLE id SET x TO 'Y'::t(1 ",
                        "(WITH c AS (SELECT 1) CYCLE id SET x TO numeric(( ", "(WITH c AS () CYCLE id SET x TO numeric(( " }) {
                    final String sql = "SELECT * FROM " + level.repeat(8000) + "SELECT 1" + ")".repeat(8000);
                    SqlParser.isReadOnlyQuery(sql);
                    SqlParser.isReadOrInsertQuery(sql);
                    SqlParser.isSelectQuery(sql);
                }
            });
        }

        @Test
        void testVerbGluedIntoCteNameIsNotTheStatementVerb() {
            for (final String sql : new String[] { "WITH x€select AS (SELECT 1) DELETE FROM t", "WITH x　select AS (SELECT 1) DELETE FROM t",
                    "WITH x@select AS (SELECT 1) DELETE FROM t", "WITH c AS (SELECT 1), d@select AS (SELECT 2) UPDATE t SET a = 1",
                    "WITH c AS (WITH x€select AS (SELECT 1) DELETE FROM t RETURNING 1) SELECT * FROM c", "SELECT 1; WITH x€select AS (SELECT 1) DELETE FROM t",
                    "WITH x€insert AS (SELECT 1) UPDATE t SET a = 1" }) {
                assertReadGatesReject(sql);
                assertFalse(SqlParser.isReadOnlyQuery(sql), sql);
            }

            // The verb after a complete CTE list is still found, also after an ideographic space.
            for (final String sql : new String[] { "WITH x AS (SELECT 1)　SELECT * FROM x", "WITH x AS (SELECT 1) SELECT * FROM x" }) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testWithClause_verbNamedCteInLaterStatementStaysReadOnly() {
            // Exercises the collectQueryStartKeywords WITH look-ahead: the CTE name "delete" must not be
            // reported as a top-level DELETE of the second statement.
            assertTrue(SqlParser.isReadOnlyQuery("SELECT 1; WITH delete AS (SELECT 1) SELECT * FROM delete"));
        }

        // Regression: CockroachDB statement sources in brackets that start with WITH, and bracketed upserts, were not checked:
        // "[WITH x AS (SELECT 1) DELETE FROM t RETURNING *]" and "[INSERT ... ON CONFLICT (id) DO UPDATE ...]" were accepted.
        @Test
        void testBracketedStatementSourceWithCteOrUpsertIsRejected() {
            for (final String sql : new String[] { "SELECT * FROM [WITH x AS (SELECT 1) DELETE FROM t RETURNING *]",
                    "SELECT * FROM [ WITH x AS (SELECT 1) UPDATE t SET a = 1 RETURNING a ]",
                    "SELECT * FROM [WITH d AS (DELETE FROM t RETURNING *) SELECT * FROM d]",
                    "SELECT * FROM [WITH d AS (UPDATE t SET a = 1 RETURNING *) SELECT * FROM d]",
                    "SELECT * FROM [WITH d AS (DELETE FROM t RETURNING *) SELECT 1]",
                    "SELECT * FROM [/**/WITH x AS (SELECT ']') DELETE FROM t RETURNING *]" }) {
                assertAllReadGatesReject(sql);
            }

            assertFalse(SqlParser.isReadOrInsertQuery("SELECT * FROM [INSERT INTO t VALUES (1) ON CONFLICT (id) DO UPDATE SET a = 2 RETURNING *]"));
            assertFalse(
                    SqlParser.isReadOrInsertQuery("INSERT INTO t2 SELECT * FROM [INSERT INTO t VALUES (1) ON CONFLICT (id) DO UPDATE SET a = 2 RETURNING *]"));
            assertTrue(SqlParser.isReadOrInsertQuery("SELECT * FROM [INSERT INTO t VALUES (1) ON CONFLICT (id) DO NOTHING RETURNING *]"));

            // A hidden statement end needs a real quote, bracket, dollar-quote or comment opener; "-" and "/" alone are not one.
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO t ([update-date]) VALUES (?) RETURNING id"));
            assertTrue(SqlParser.isReadOrInsertQuery("INSERT INTO audit_log (msg) VALUES ('[DELETE /users/1]') RETURNING id"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [Update-Date], [Returning Customer], [With] FROM [t]"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [Update Date] FROM t WHERE x = 'RETURNING'"));

            // The check runs on the raw text (no reading models CockroachDB's lexer exactly), so a literal with that shape is rejected.
            assertReadGatesReject("SELECT * FROM t WHERE note = '[delete this returning soon]'");
            // CockroachDB reads '#' as XOR, not as a comment, so a bracketed statement after it still runs there.
            assertAllReadGatesReject("SELECT 1 # 2, $$ ' $$ FROM [DELETE FROM t RETURNING *] --'");
        }

        // Controls for the CTE-prefixed INSERT procedure check: ordinary sources, and columns, tables or CTEs named exec or
        // execute, stay accepted.
        @Test
        void testCtePrefixedInsertStillAcceptsOrdinarySourcesAndExecuteIdentifiers() {
            for (final String sql : List.of("WITH c AS (SELECT id FROM t) INSERT INTO c VALUES (1)",
                    "WITH c AS (SELECT id FROM t) INSERT INTO c SELECT execute FROM s",
                    "WITH c AS (SELECT id FROM t) INSERT INTO execute (exec) SELECT id FROM c", "WITH c AS (SELECT execute FROM t) SELECT execute FROM c")) {
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
            }
        }

        @Test
        void testOracleAlternativeQuotesInsideCtesKeepTheMainVerb() {
            for (final String literal : List.of("q'[it's -- ]'", "Nq'{it's /* }'", "q'!it's ) UPDATE !'", "nq'<it's ) SELECT >'")) {
                final String cte = "WITH c AS (SELECT " + literal + " AS v FROM dual) ";
                final String select = cte + "SELECT * FROM c";
                final String update = cte + "UPDATE x SET v = (SELECT v FROM c)";
                assertTrue(SqlParser.isSelectQuery(select), select);
                assertFalse(SqlParser.isUpdateQuery(select), select);
                assertTrue(SqlParser.isUpdateQuery(update), update);
                assertFalse(SqlParser.isSelectQuery(update), update);
                assertTrue(SqlParser.isDeleteQuery(cte + "DELETE FROM t"), cte);
                assertTrue(SqlParser.isInsertQuery(cte + "INSERT INTO t SELECT * FROM c"), cte);
            }

            // Ordinary quotes can also balance here and point to a different verb. Neither wins.
            final String ambiguous = "WITH c AS (SELECT q'!it's ) UPDATE '!' AS v FROM dual) SELECT * FROM c";
            assertFalse(SqlParser.isSelectQuery(ambiguous));
            assertFalse(SqlParser.isUpdateQuery(ambiguous));

            // A type named q or nq followed by an empty string must not open a quote that spans the verb.
            for (final String value : List.of("q''", "nq''", "q'[x]', q''")) {
                final String typed = "WITH c AS (SELECT " + value + " AS v) SELECT * FROM c -- '' ) DELETE";
                assertTrue(SqlParser.isSelectQuery(typed), typed);
                assertFalse(SqlParser.isDeleteQuery(typed), typed);
            }
        }

        // Regression: the SEARCH/CYCLE suffix skipper recognized Oracle's CYCLE form without USING only when the default mark
        // was quoted, so the common "CYCLE id SET is_cycle TO 1 DEFAULT 0" (numeric marks, which Oracle converts) left the
        // statement verb unresolved and a plain recursive SELECT was no longer classified as a SELECT or as a read.
        @Test
        void testOracleCycleClauseWithNumericMarksKeepsTheMainVerb() {
            final String oracleCte = "WITH c(id) AS (SELECT 1 FROM dual UNION ALL SELECT id + 1 FROM c WHERE id < 2) ";

            for (final String cycle : List.of("CYCLE id SET is_cycle TO 1 DEFAULT 0 ", "CYCLE id SET is_cycle TO -1 DEFAULT +0 ",
                    "CYCLE id SET is_cycle TO 1.5e3 DEFAULT .5 ", "CYCLE id SET is_cycle TO 1f DEFAULT 0d ", "CYCLE id SET is_cycle TO 'Y' DEFAULT NULL ",
                    "SEARCH DEPTH FIRST BY id SET ord CYCLE id SET is_cycle TO 1 /* yes */ DEFAULT /* no */ 0 ")) {
                final String select = oracleCte + cycle + "SELECT * FROM c";
                assertTrue(SqlParser.isSelectQuery(select), select);
                assertTrue(SqlParser.isSyntacticallyReadQuery(select), select);
                assertTrue(SqlParser.isReadOnlyQuery(select), select);
                assertTrue(SqlParser.isReadOrInsertQuery(select), select);
                assertTrue(SqlParser.isSyntacticallyReadQuery(oracleCte + cycle + ", d AS (SELECT id FROM c) SELECT * FROM d"), cycle);
                assertTrue(SqlParser.isSyntacticallyReadQuery(oracleCte + cycle + "(SELECT * FROM c)"), cycle);
                assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM (" + select + ") x"), cycle);

                final String delete = oracleCte + cycle + "DELETE FROM t";
                assertTrue(SqlParser.isDeleteQuery(delete), delete);
                assertFalse(SqlParser.isReadOrInsertQuery(delete), delete);
            }

            // A number glued to a name is no mark value: the clause stays unresolved, so the text is not classified as a read.
            assertFalse(SqlParser.isSyntacticallyReadQuery(oracleCte + "CYCLE id SET is_cycle TO 1 DEFAULT 0x SELECT * FROM c"));
        }

        // Regression: an unquoted Oracle name may contain '#'. The SEARCH/CYCLE name scan stopped before it, so the '#' was then
        // skipped as a hash comment together with the rest of the line, and the clause (and the statement verb) was lost.
        @Test
        void testOracleHashNamesInCteSuffixKeepTheMainVerb() {
            final String oracleCte = "WITH c(\"ID#\") AS (SELECT 1 FROM dual UNION ALL SELECT \"ID#\" + 1 FROM c WHERE \"ID#\" < 2) ";

            for (final String suffix : List.of("SEARCH DEPTH FIRST BY ID# SET ord\n", "SEARCH DEPTH FIRST BY ID# SET ord ",
                    "SEARCH DEPTH FIRST BY ID# ASC SET ord# ", "CYCLE ID# SET cyc# TO 'Y' DEFAULT 'N'\n", "CYCLE ID#, x$# SET cyc TO 1 DEFAULT 0 ")) {
                final String select = oracleCte + suffix + "SELECT * FROM c";
                assertTrue(SqlParser.isSelectQuery(select), select);
                assertTrue(SqlParser.isSyntacticallyReadQuery(select), select);
                assertTrue(SqlParser.isReadOrInsertQuery(select), select);

                final String delete = oracleCte + suffix + "DELETE FROM t";
                assertTrue(SqlParser.isDeleteQuery(delete), delete);
                assertFalse(SqlParser.isReadOrInsertQuery(delete), delete);
            }

            // Under MySQL's reading the '#' starts a comment, and MariaDB's CYCLE ... RESTRICT on the next line still vetoes.
            assertFalse(SqlParser.isReadOrInsertQuery(RECURSIVE_CTE + "CYCLE id#\nRESTRICT DELETE FROM t"));
            assertFalse(SqlParser.isReadOrInsertQuery(RECURSIVE_CTE + "CYCLE id# RESTRICT SELECT 1\nRESTRICT DELETE FROM t"));
        }

        // Controls for the bounded CYCLE mark scan: PostgreSQL marks are constants, including typed literals with type modifiers
        // and quoted type names, and the clause still continues with USING path.
        @Test
        void testPostgresCycleMarkConstantsKeepTheMainVerb() {
            final String pgCte = "WITH RECURSIVE c(id) AS (SELECT 1 UNION ALL SELECT id + 1 FROM c WHERE id < 2) ";

            for (final String marks : List.of("TO 1 DEFAULT 0", "TO true DEFAULT false", "TO 'Y'::char(1) DEFAULT 'N'::char(1)",
                    "TO numeric(3, 0) '1' DEFAULT numeric(3, 0) '0'",
                    "TO timestamp(3) with time zone '2020-01-01' DEFAULT timestamp(3) with time zone '2020-01-02'", "TO \"char\" 'Y' DEFAULT \"char\" 'N'",
                    "TO $$Y$$ DEFAULT $t$N$t$", "TO 0 DEFAULT 1e10", "TO 0 DEFAULT 1E+10", "TO 0 DEFAULT -1.5e-10")) {
                final String clause = pgCte + "CYCLE id SET is_cycle " + marks + " USING path ";
                assertTrue(SqlParser.isSelectQuery(clause + "SELECT * FROM c"), marks);
                assertTrue(SqlParser.isSyntacticallyReadQuery(clause + "SELECT * FROM c"), marks);
                assertTrue(SqlParser.isUpdateQuery(clause + "UPDATE t SET x = 1"), marks);
                assertFalse(SqlParser.isReadOrInsertQuery(clause + "UPDATE t SET x = 1"), marks);
            }
        }

        @Test
        void testStandardStringEndingInBackslashDoesNotHideCteOrMainStatement() {
            final char backslash = (char) 92;
            final String pathLiteral = "'C:" + backslash + "'";

            assertTrue(SqlParser.isSelectQuery("WITH p AS (SELECT " + pathLiteral + ") SELECT * FROM p"));
            assertTrue(SqlParser.isReadOnlyQuery("WITH p AS (SELECT " + pathLiteral + ") SELECT * FROM p"));
            assertFalse(SqlParser.isReadOnlyQuery("WITH p AS (SELECT " + pathLiteral + "), d AS (DELETE FROM t RETURNING id) SELECT * FROM p"));
        }

        // Controls: verb-like, quoted and non-ASCII SEARCH/CYCLE names stay names in read queries, also in a nested CTE list.
        @Test
        void testSuffixNamesRemainIdentifiersInReadQueriesAndNestedCtes() {
            for (final String suffix : List.of("SEARCH DEPTH FIRST BY id SET update ", "CYCLE id SET delete USING merge ",
                    "SEARCH DEPTH FIRST BY id SET \ud83d\ude00 ", "CYCLE id SET seen USING i\u0301nsert ",
                    "CYCLE id SET seen TO 'YY' DEFAULT 'N'\n'N' USING update ", "CYCLE id SET seen TO 'Y'::text DEFAULT 'N'::text USING update ",
                    "SEARCH DEPTH FIRST BY id SET \"order\" CYCLE id SET insert TO 'yes' DEFAULT 'no' USING path ")) {
                final String sql = RECURSIVE_CTE + suffix + "SELECT * FROM c";
                assertTrue(SqlParser.isSelectQuery(sql), sql);
                assertTrue(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertTrue(SqlParser.isReadOrInsertQuery(sql), sql);
                assertTrue(SqlParser.isSyntacticallyReadQuery("WITH outer_cte AS (" + sql + ") SELECT * FROM outer_cte"), sql);
            }
        }

        // ----------------------------------------------------------------------------------------------
        // A CTE literally named after a statement verb (valid unquoted in e.g. PostgreSQL/SQL Server)
        // must not be mistaken for the statement verb that follows the WITH clause.
        // ----------------------------------------------------------------------------------------------

        @Test
        void testWithClause_cteColumnListFollowsTheWholeIdentifier() {
            for (final String name : List.of("_", "_123", "_recursive", "\uD801\uDC00", "recursive\u0301", "recur\u017Five", "materialized", "recursive")) {
                final String cte = "WITH " + name + "(n) AS (SELECT 1) ";
                final String select = cte + "SELECT n FROM " + name;
                assertTrue(SqlParser.isSelectQuery(select), select);
                assertTrue(SqlParser.isSyntacticallyReadQuery(select), select);
                assertTrue(SqlParser.isUpdateQuery(cte + "UPDATE t SET x = 1"), cte);
                assertTrue(SqlParser.isReadOrInsertQuery(cte + "INSERT INTO t SELECT n FROM " + name), cte);

                // The nested pass tracks its own WITH list and must resolve its main statement too.
                assertReadGatesReject("WITH x AS (" + cte + "DELETE FROM t RETURNING id) SELECT * FROM x");
            }

            assertTrue(SqlParser.isSelectQuery("WITH RECURSIVE _1(n) AS (SELECT 1), _2(n) AS (SELECT n FROM _1) SELECT n FROM _2"));
            assertTrue(SqlParser.isSelectQuery("WITH recursive /* name */ (n, [x]) AS (SELECT 1, 2) SELECT n FROM recursive"));
            assertFalse(SqlParser.isSelectQuery("WITH RECURSIVE (SELECT 1) SELECT 2"));

            final String replace = "WITH recursive AS (SELECT 1) REPLACE INTO t SELECT * FROM recursive";
            assertFalse(SqlParser.isSelectQuery(replace));
            assertReadGatesReject(replace);
        }

        @Test
        void testWithClause_cteNamedDeleteIsNotTheStatementVerb() {
            final String sql = "WITH delete AS (SELECT 1) SELECT * FROM delete";

            assertTrue(SqlParser.isSelectQuery(sql));
            assertFalse(SqlParser.isDeleteQuery(sql));
            assertTrue(SqlParser.isReadOnlyQuery(sql));
        }

        @Test
        void testWithClause_quotedCteNamesStaySafe() {
            assertTrue(SqlParser.isSelectQuery("WITH \"delete\" AS (SELECT 1) SELECT * FROM \"delete\""));
            assertFalse(SqlParser.isDeleteQuery("WITH \"delete\" AS (SELECT 1) SELECT * FROM \"delete\""));
            assertTrue(SqlParser.isSelectQuery("WITH [delete] AS (SELECT 1) SELECT * FROM [delete]"));
            assertFalse(SqlParser.isDeleteQuery("WITH [delete] AS (SELECT 1) SELECT * FROM [delete]"));
        }

        @Test
        void testWithClause_unrecognizedVerbAfterCteIsTheStatementVerb() {
            // After a complete CTE list the next word is the statement verb: a verb the classifier does not
            // know (SQLite REPLACE INTO, CockroachDB UPSERT INTO, CREATE/DROP) must not be skipped in favour
            // of a SELECT that appears later inside that same statement (fail-open).
            for (String sql : new String[] { "WITH t AS (SELECT 1) REPLACE INTO x SELECT * FROM t", "with t as (select 1) replace into x select * from t",
                    "WITH t AS (SELECT 1) UPSERT INTO x SELECT * FROM t", "WITH t AS (SELECT 1) CREATE TABLE x AS SELECT * FROM t",
                    "WITH t AS (SELECT 1) DROP TABLE x SELECT 1" }) {
                assertFalse(SqlParser.isSelectQuery(sql), sql);
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
                assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
            }

            // as a later statement the gates reject it too (isSelectQuery classifies the leading statement only)
            final String second = "SELECT 1; WITH t AS (SELECT 1) REPLACE INTO x SELECT * FROM t";
            assertFalse(SqlParser.isSyntacticallyReadQuery(second));
            assertFalse(SqlParser.isReadOrInsertQuery(second));

            // ordinary CTE statements and the SEARCH/CYCLE clauses that may follow a recursive CTE body still pass
            assertTrue(SqlParser.isSelectQuery("WITH t AS (SELECT 1) SELECT * FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("WITH t AS (SELECT 1), u AS (SELECT 2) SELECT * FROM t, u"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("WITH RECURSIVE t(id) AS (SELECT 1) SEARCH BREADTH FIRST BY id SET ord SELECT * FROM t"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("WITH RECURSIVE t(id) AS (SELECT 1) CYCLE id SET looped USING path SELECT * FROM t"));
            assertTrue(SqlParser.isReadOrInsertQuery("WITH t AS (SELECT 1) INSERT INTO x SELECT * FROM t"));
        }

        @Test
        void testWithClause_verbNamedCteVariants() {
            // RECURSIVE modifier before the verb-named CTE.
            assertTrue(SqlParser.isSelectQuery("WITH RECURSIVE delete AS (SELECT 1) SELECT * FROM delete"));
            assertFalse(SqlParser.isDeleteQuery("WITH RECURSIVE delete AS (SELECT 1) SELECT * FROM delete"));
            // Verb-named CTE with a column list.
            assertTrue(SqlParser.isSelectQuery("WITH delete (a) AS (SELECT 1) SELECT * FROM delete"));
            assertFalse(SqlParser.isDeleteQuery("WITH delete (a) AS (SELECT 1) SELECT * FROM delete"));
            // Verb-named CTE as a later element of the CTE list.
            assertTrue(SqlParser.isSelectQuery("WITH a AS (SELECT 1), update AS (SELECT 2) SELECT * FROM a"));
            assertFalse(SqlParser.isUpdateQuery("WITH a AS (SELECT 1), update AS (SELECT 2) SELECT * FROM a"));
        }

        @Test
        void testWithClause_cteNamedUpdateBeforeInsertStatement() {
            final String sql = "WITH update AS (SELECT 1) INSERT INTO t SELECT * FROM update";

            assertTrue(SqlParser.isInsertQuery(sql));
            assertFalse(SqlParser.isUpdateQuery(sql));
        }

        // Regression: a SEARCH/CYCLE column name such as insert after a recursive CTE body was read as the statement verb,
        // so the UPDATE or DELETE that followed passed the read-or-insert gate.
        @Test
        void testSuffixIdentifierCannotHideTheMainMutation() {
            for (final String suffix : List.of("SEARCH DEPTH FIRST BY id SET insert ", "CYCLE id SET insert USING path ", "CYCLE id SET seen USING insert ",
                    "SEARCH BREADTH FIRST BY id SET ord CYCLE id SET insert TO 1 DEFAULT 0 USING path ",
                    "CYCLE id SET seen TO 'YY' DEFAULT 'N'\n'N' USING insert ", "CYCLE id SET seen TO 'YY' DEFAULT E'N'\n'N' USING insert ",
                    "CYCLE id SET seen TO 'Y'::text DEFAULT 'N'::text USING insert ")) {
                final String update = RECURSIVE_CTE + suffix + "UPDATE target SET x = 1";
                assertTrue(SqlParser.isUpdateQuery(update), update);
                assertFalse(SqlParser.isReadOrInsertQuery(update), update);
                assertFalse(SqlParser.isSyntacticallyReadQuery(update), update);

                final String delete = RECURSIVE_CTE + suffix + "DELETE FROM target";
                assertTrue(SqlParser.isDeleteQuery(delete), delete);
                assertFalse(SqlParser.isReadOrInsertQuery(delete), delete);
            }
        }

        @Test
        void testWithClause_realVerbAfterCteStillClassified() {
            // Existing behavior pinned: the statement verb after the CTE definitions is still found.
            assertTrue(SqlParser.isDeleteQuery("WITH x AS (SELECT 1) DELETE FROM t"));
            assertFalse(SqlParser.isReadOnlyQuery("WITH x AS (SELECT 1) DELETE FROM t"));
            assertTrue(SqlParser.isDeleteQuery("WITH delete AS (SELECT 1) DELETE FROM t WHERE id IN (SELECT 1 FROM delete)"));
        }

        @Test
        void testMutationScannerResolvesTheStatementAfterWith() throws Exception {
            // The public read checks can reject the leading verb before the nested statement scanner is reached.
            final Class<?> memoType = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var scan = SqlParser.class.getDeclaredMethod("containsStatementStartMutationVerb", String.class, SqlParser.TokenizerConfig.class, memoType,
                    boolean.class);
            scan.setAccessible(true);
            final String prefix = "WITH c AS (SELECT 1) ";
            final var config = SqlParser.defaultTokenizerConfig();
            for (final boolean allowInsert : List.of(true, false)) {
                assertEquals(false, scan.invoke(null, prefix + "SELECT * FROM c", config, null, allowInsert));
                assertEquals(true, scan.invoke(null, prefix + "DELETE FROM t", config, null, allowInsert));
                assertEquals(!allowInsert, scan.invoke(null, prefix + "INSERT INTO t SELECT * FROM c", config, null, allowInsert));
            }
        }

        @Test
        void testCommentedCteAndStatementBoundaries() {
            assertFalse(SqlParser.isSelectQuery("-- only a comment"));
            assertTrue(SqlParser.isSelectQuery("/* outer /* nested */ -- '\r*/\n SELECT 1"));
            assertTrue(SqlParser.isSelectQuery("# heading\rSELECT 'a'\nSELECT 'b'"));
            assertTrue(SqlParser.isSelectQuery("-- note\rSELECT 1\nSELECT 2"));
            assertTrue(SqlParser.isSelectQuery("/* outer /* nested */ ' */ SELECT 1"));
            assertFalse(SqlParser.isSelectQuery("WITH RECURSIVE () AS (SELECT 1) DELETE FROM t"));
            assertFalse(SqlParser.isSyntacticallyReadQuery("SELECT 1; WITH c AS (SELECT id FROM t) DELETE FROM u"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("WITH c AS (WITH \"row\" AS (SELECT 1) SELECT * FROM \"row\") SELECT * FROM c"));

            // startsBulkIoStatement IMPORT non-quoted format, invalid UESCAPE formatEnd < 0, lowercase u&", $$ / E' values, and EXPORT at EOF.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM f() AS (import csv, b int)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM f() AS (import U&\"csv\" UESCAPE 123, b int)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM f() AS (import u&\"csv\"[], b int)"));
            assertAllReadGatesReject("WITH x AS (IMPORT \"csv\" $$a$$) SELECT * FROM x");
            assertAllReadGatesReject("WITH x AS (IMPORT \"csv\" E'a') SELECT * FROM x");
            assertAllReadGatesReject("WITH x AS (BACKUP t INTO u&'a') SELECT * FROM x");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM f() AS (export)"));

            // isRecursiveCteModifier, findKeywordIndexAfterWithClause parenthesized main queries, and CTE suffixes/literals.
            assertTrue(SqlParser.isSelectQuery("WITH recursive (a, b) AS (SELECT 1, 2) SELECT * FROM recursive"));
            assertFalse(SqlParser.isSelectQuery("WITH recursive (a, b SELECT 1"));
            assertTrue(SqlParser.isSelectQuery("WITH c AS (SELECT 1) ((SELECT * FROM c))"));
            assertFalse(SqlParser.isSelectQuery("WITH c AS (SELECT 1) (1)"));
            assertFalse(SqlParser.isSelectQuery("WITH c AS (SELECT 1) ("));
            assertTrue(SqlParser.isSelectQuery(RECURSIVE_CTE + "SEARCH DEPTH FIRST BY id NULLS LAST SET seq SELECT * FROM c"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "SEARCH DEPTH FIRST BY id NULLS BAD SET seq SELECT * FROM c"));
            assertTrue(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT 1e-2 SELECT * FROM c"));
            assertTrue(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT 1e+2 SELECT * FROM c"));
            assertTrue(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT e'n' SELECT * FROM c"));
            assertTrue(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT E'n' SELECT * FROM c"));
            assertTrue(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT n'n' SELECT * FROM c"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT 1e+x SELECT * FROM c"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT 1e"));
            assertTrue(SqlParser
                    .isSelectQuery("WITH c AS (SELECT 1) CYCLE id SET u&\"cyc\" UESCAPE E'\\\\' \n '!' TO 'Y' DEFAULT 'N' USING path SELECT * FROM c"));
            assertFalse(SqlParser.isSelectQuery("WITH c AS (SELECT 1) CYCLE id SET u&\"cyc\" UESCAPE2 TO 'Y' DEFAULT 'N' USING path SELECT * FROM c"));
            assertTrue(SqlParser.isSelectQuery("WITH c AS (SELECT 1) CYCLE id SET ID#\nTO 'Y' DEFAULT 'N' USING path SELECT * FROM c"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT '0' TABLE c"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT '0' VALUES (1)"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT '0' CALL p()"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT '0' EXEC p"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT '0' EXECUTE p"));

            // Wave 2: startsBulkIoStatement EOF/u/non-quote value, isRecursiveCteModifier EOF/truncated, skipCteSuffixName u&a / $a$ / UESCAPE EOF / non-newline,
            // skipCteCycleValue punctuation, and skipCteCycleLiteral EOF/unterminated.
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM f() AS (import u, b int)"));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM f() AS (import \"csv\""));
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM f() AS (import \"csv\" foo)"));
            assertAllReadGatesReject("SELECT * FROM f() AS (backup a INTO");
            assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM f() AS (backup a INTO u)"));
            assertFalse(SqlParser.isSelectQuery("WITH recursive"));
            assertFalse(SqlParser.isSelectQuery("WITH recursive (a,"));
            assertFalse(SqlParser.isSelectQuery("WITH c AS (SELECT 1) CYCLE id SET u&a TO 'Y' DEFAULT 'N' USING path SELECT * FROM c"));
            assertTrue(SqlParser.isSelectQuery("WITH c AS (SELECT 1) CYCLE id SET u&\"a\" UESCAPE $a$!$a$TO 'Y' DEFAULT 'N' USING path SELECT * FROM c"));
            assertFalse(SqlParser.isSelectQuery("WITH c AS (SELECT 1) CYCLE id SET u&\"a\" UESCAPE E"));
            assertFalse(SqlParser.isSelectQuery("WITH c AS (SELECT 1) CYCLE id SET u&\"a\" UESCAPE '!' 'x' TO 'Y' DEFAULT 'N' USING path SELECT * FROM c"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO (1;2) DEFAULT '0' USING path SELECT * FROM c"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1', DEFAULT '0' USING path SELECT * FROM c"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1') DEFAULT '0' USING path SELECT * FROM c"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT E"));
            assertFalse(SqlParser.isSelectQuery(RECURSIVE_CTE + "CYCLE id SET is_cyc TO '1' DEFAULT E'unterminated"));
        }
    }

    @Nested
    class CteSuffixes {
        @Test
        void testCteCycleConstantsStopAtTheFollowingValuesStatement() {
            for (final String sql : List.of("WITH c(n) AS (SELECT 1) CYCLE n SET seen TO 'Y' DEFAULT 'N' VALUES (1)",
                    "WITH c(n) AS (SELECT 1) CYCLE n SET seen TO VALUES (1) DEFAULT 'N' USING path SELECT 1")) {
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
            }
        }

        @Test
        void testIncompleteCteSuffixesCannotSupplyAReadStatement() {
            for (final String suffix : List.of("SEARCH SIDEWAYS FIRST BY id SET seq", "SEARCH DEPTH BY id SET seq", "SEARCH DEPTH FIRST BY",
                    "SEARCH DEPTH FIRST BY id NULLS MIDDLE SET seq", "CYCLE @invalid SET flag", "CYCLE id SET flag TO DEFAULT 0 USING path",
                    "CYCLE id SET flag TO (1 DEFAULT 0 USING path", "CYCLE id SET flag TO 1) DEFAULT 0 USING path", "CYCLE id SET flag TO 1 DEFAULT")) {
                final String sql = "WITH c AS (SELECT 1) " + suffix;
                assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
            }
        }

        // Regression: the CYCLE value scanners read the empty literal after a name "q"/"nq" (PostgreSQL's typed literal of
        // a type named q) as an Oracle q-quote delimited by "'", jumped to a later "''" (even in a comment) and resolved
        // the statement's verb past the real DELETE/UPDATE.
        @Test
        void testCteCycleTypedLiteralNamedQIsNotAnOracleAlternativeQuote() {
            final String delete = "WITH c AS (SELECT 1) CYCLE a SET b TO 'Y' DEFAULT q'' USING p DELETE FROM t -- '' SELECT";

            for (final String sql : List.of(delete, "WITH c AS (SELECT 1) CYCLE a SET b TO 'Y' DEFAULT nq'' USING p DELETE FROM t -- '' SELECT",
                    "WITH c AS (SELECT 1) CYCLE a SET b TO q'' DEFAULT 'N' USING p UPDATE t SET a = 1 /* '' DEFAULT 0 USING p SELECT */")) {
                assertReadGatesReject(sql);
                assertFalse(SqlParser.isSelectQuery(sql), sql);
            }

            assertTrue(SqlParser.isDeleteQuery(delete));
            assertTrue(SqlParser.isSyntacticallyReadQuery("WITH c AS (SELECT 1) CYCLE a SET b TO 'Y' DEFAULT q'' USING p SELECT 1"));
        }

        @Test
        void testCteCycleLiteralScannerSupportsAlternativeQuotesAndRejectsNonNumericSigns() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var scan = SqlParser.class.getDeclaredMethod("skipCteCycleLiteral", String.class, int.class, SqlParser.TokenizerConfig.class, memoClass);
            scan.setAccessible(true);
            for (final String value : List.of("q'[Y]'", "nq'{N}'", "-2", "+.5", "TRUE", "FALSE", "NULL")) {
                assertEquals(value.length(), scan.invoke(null, value, 0, SqlParser.defaultTokenizerConfig(), null), value);
            }
            for (final String value : List.of("+", "-'x'", "1e+wrong")) {
                assertEquals(-1, scan.invoke(null, value, 0, SqlParser.defaultTokenizerConfig(), null), value);
            }
        }

        @Test
        void testCteCycleValuesKeepQuotedTypesAndLiteralsOutOfKeywordScanning() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var scan = SqlParser.class.getDeclaredMethod("skipCteCycleValue", String.class, int.class, String.class, SqlParser.TokenizerConfig.class,
                    memoClass);
            scan.setAccessible(true);
            for (final String value : List.of("q'[DEFAULT]'", "NQ'{DEFAULT}'", "`char`(1) 'Y'", "[char](1) 'Y'")) {
                final String sql = value + " DEFAULT";
                assertEquals(sql.length(), scan.invoke(null, sql, 0, "DEFAULT", SqlParser.defaultTokenizerConfig(), null), sql);
            }
            assertEquals(-1, scan.invoke(null, "$tag$unfinished", 0, "DEFAULT", SqlParser.defaultTokenizerConfig(), null));
        }

        @Test
        void testCteSuffixNameScannerRejectsIncompleteNamesAndEscapeClauses() throws Exception {
            final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
            final var scan = SqlParser.class.getDeclaredMethod("skipCteSuffixName", String.class, int.class, SqlParser.TokenizerConfig.class, memoClass);
            scan.setAccessible(true);
            for (final String name : List.of("", " ", "@invalid", "U&\"unfinished", "U&\"name\" UESCAPE", "U&\"name\" UESCAPE 1", "U&\"name\" UESCAPE $",
                    "U&\"name\" UESCAPE 'unfinished")) {
                assertEquals(-1, scan.invoke(null, name, 0, SqlParser.defaultTokenizerConfig(), null), name);
            }
            final String name = "U&\"name\" UESCAPE '!'";
            assertEquals(name.length(), scan.invoke(null, name + " SELECT", 0, SqlParser.defaultTokenizerConfig(), null));
            for (final String quoted : List.of("\"name\"", "`name`", "[name]")) {
                assertEquals(quoted.length(), scan.invoke(null, quoted + " SELECT", 0, SqlParser.defaultTokenizerConfig(), null), quoted);
            }
        }

        @Test
        void testSubscriptLocalChecksDeferLongChainsAndRejectEmptyMarkers() throws Exception {
            final var reset = SqlParser.class.getDeclaredMethod("isSubscriptChainResetLocally", String.class, int.class);
            final var marker = SqlParser.class.getDeclaredMethod("isMarkerLedSubscript", String.class, int.class);
            reset.setAccessible(true);
            marker.setAccessible(true);
            final String chain = "[1] ".repeat(64) + "[?]";
            assertEquals(false, reset.invoke(null, chain, chain.lastIndexOf('[')));
            assertEquals(false, marker.invoke(null, "[ \t", 0));
        }
    }

    private void assertMergePreservesQualifiedHashTarget(final String target, final String source, final String marker) {
        final String prefix = "MERGE INTO " + target + " AS t USING " + source + " AS s ON t.id = s.id WHEN MATCHED THEN UPDATE SET a = ";
        final String sql = prefix + marker;
        final ParsedSql parsed = ParsedSql.parse(sql);

        assertAll(sql, () -> assertTrue(SqlParser.tokenize(sql).contains(source)), () -> assertEquals(sql.indexOf(source), SqlParser.indexOfToken(sql, source)),
                () -> assertEquals(source, SqlParser.nextToken(sql, sql.indexOf(source))), () -> assertEquals(prefix + "?", parsed.parameterizedSql()),
                () -> assertEquals(1, parsed.parameterCount()),
                () -> assertEquals("?".equals(marker) ? List.of() : List.of("value"), parsed.namedParameters()));
    }

    private void assertSelectPreservesQualifiedHashTable(final String table) {
        final String sql = "SELECT * FROM " + table + " WHERE x = ?";
        final ParsedSql parsed = ParsedSql.parse(sql);

        assertAll(sql, () -> assertTrue(SqlParser.tokenize(sql).contains("WHERE")),
                () -> assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE")), () -> assertEquals(sql, parsed.parameterizedSql()),
                () -> assertEquals(1, parsed.parameterCount()));
    }

    private void assertCursorTokens(final SqlParser.Tokenizer tokenizer, final String sql, final List<String> expected) {
        final List<String> actual = new ArrayList<>();
        final SqlParser.TokenCursor cursor = tokenizer.cursor(sql);
        while (cursor.next()) {
            actual.add(cursor.token());
            assertEquals(cursor.token(), sql.substring(cursor.startIndex(), cursor.endIndex()));
        }
        assertEquals(expected, actual, sql);
    }

    private void assertNoCurrentToken(final SqlParser.TokenCursor cursor) {
        assertThrows(IllegalStateException.class, cursor::startIndex);
        assertThrows(IllegalStateException.class, cursor::endIndex);
        assertThrows(IllegalStateException.class, cursor::token);
    }

    /** Checks the memo lookup behind both the parenthesis and the bracket matching. */
    private void assertGroupOpening(final String sql, final int closing, final int expected) throws Exception {
        final Class<?> memoClass = Class.forName(SqlParser.class.getName() + "$HashScanMemo");
        final var constructor = memoClass.getDeclaredConstructor(String.class);
        final var opener = memoClass.getDeclaredMethod("groupOpenerAt", int.class, SqlParser.TokenizerConfig.class);
        constructor.setAccessible(true);
        opener.setAccessible(true);
        final SqlParser.TokenizerConfig config = SqlParser.defaultTokenizerConfig();

        final Object memo = constructor.newInstance(sql);
        assertEquals(expected, opener.invoke(memo, closing, config), "cached: " + sql);
        assertEquals(expected, opener.invoke(memo, closing, config), "repeated: " + sql);
    }

    /**
     * Walks {@code sql} with {@link SqlParser#nextToken} and {@link SqlParser#nextTokenEndIndex} in lockstep
     * and asserts that the end index reported for each token bounds exactly the token text returned.
     */
    private static void assertNextTokenConsistency(final String sql) {
        int idx = 0;

        while (idx <= sql.length()) {
            final String token = SqlParser.nextToken(sql, idx);
            final int end = SqlParser.nextTokenEndIndex(sql, idx);

            if (token.isEmpty()) {
                assertEquals(sql.length(), end, "empty token => end at length for [" + sql + "] idx=" + idx);
                break;
            }

            final int start = end - token.length();
            assertTrue(start >= idx, "token start >= scan position for [" + sql + "] idx=" + idx);
            assertEquals(token, sql.substring(start, end), "token text bounded by nextTokenEndIndex for [" + sql + "] idx=" + idx);

            if (end <= idx) {
                break; // safety against an accidental infinite loop in a failing build
            }

            idx = end;
        }
    }

    // ----------------------------------------------------------------------------------------------
    // memoized '#' classification, quote-aware backward comment scan,
    // scanner symmetry for '#' after a consumed operator, allowlist splitting on every ';',
    // INTO OUTFILE / DUMPFILE, leading "--comment" without a space
    // ----------------------------------------------------------------------------------------------

    private static String multiRowInsertWithHashCommentPerRow(final int rows) {
        final StringBuilder sb = new StringBuilder("INSERT INTO t (a) VALUES (1) #r0\n");

        for (int i = 1; i < rows; i++) {
            sb.append(", (").append(i + 1).append(") #r").append(i).append('\n');
        }

        return sb.toString();
    }

    private static void assertReadGatesReject(final String sql) {
        assertFalse(SqlParser.isSyntacticallyReadQuery(sql), sql);
        assertFalse(SqlParser.isReadOrInsertQuery(sql), sql);
    }

    private static void assertAllReadGatesReject(final String sql) {
        assertReadGatesReject(sql);
        assertFalse(BATCHES.isSyntacticallyReadQuery(sql), sql);
        assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
    }

    private static void assertBatchGatesReject(final String sql) {
        assertFalse(BATCHES.isSyntacticallyReadQuery(sql), sql);
        assertFalse(BATCHES.isReadOrInsertQuery(sql), sql);
    }

    private static void assertSuffixReadAndMutationClassification(final String suffix) {
        final String select = RECURSIVE_CTE + suffix + "SELECT * FROM c";
        assertTrue(SqlParser.isSelectQuery(select), select);
        assertTrue(SqlParser.isSyntacticallyReadQuery(select), select);
        assertTrue(SqlParser.isReadOrInsertQuery(select), select);
        assertTrue(SqlParser.isSyntacticallyReadQuery("WITH outer_cte AS (" + select + ") SELECT * FROM outer_cte"), select);

        final String update = RECURSIVE_CTE + suffix + "UPDATE target SET x = 1";
        assertTrue(SqlParser.isUpdateQuery(update), update);
        assertFalse(SqlParser.isReadOrInsertQuery(update), update);
        assertFalse(SqlParser.isSyntacticallyReadQuery("WITH outer_cte AS (" + update + " RETURNING x) SELECT * FROM outer_cte"), update);
    }

    @Test
    public void testEscapeKeywordBoundaryAndCommentedEscapeModes() {
        // ESCAPEN'\' must not be misread as ESCAPE N'\'.
        assertEquals(List.of("SELECT", " ", "ESCAPEN'\\' + '", "a'"), SqlParser.tokenize("SELECT ESCAPEN'\\' + 'a'"));
        assertEquals("ESCAPEN'\\' + '", SqlParser.nextToken("SELECT ESCAPEN'\\' + 'a'", 7));
        assertEquals(List.of("SELECT", " ", "a", " ", "LIKE", " ", "b", " ", "ESCAPE", " ", "'\\'", " ", "AND", " ", "ESCAPEN'\\' + '", "a'"),
                SqlParser.tokenize("SELECT a LIKE b ESCAPE\n'\\' AND ESCAPEN'\\' + 'a'"));

        // TokenMode.GENERAL uses flat block comments and has no top-level $$ dollar quotes.
        assertEquals(List.of("SELECT", " ", "x", " ", "LIKE", " ", "y", " ", "ESCAPE", " ", "'\\'", " ", "AND", " ", "z", " ", "=", " ", "1"),
                SqlParser.tokenize("SELECT x LIKE y ESCAPE /* a /* b */ '\\' AND z = 1"));
        assertEquals(List.of("SELECT", " ", "x", " ", "LIKE", " ", "y", " ", "ESCAPE", " ", "'\\'", " ", "AND", " ", "z", " ", "=", " ", "1"),
                SqlParser.tokenize("SELECT /* a /* b */ x LIKE y ESCAPE\n'\\' AND z = 1"));
        assertEquals(List.of("SELECT", " ", "$$a", ",", " ", "b", " ", "LIKE", " ", "c", " ", "ESCAPE", " ", "'\\'", " ", "AND", " ", "d", " ", "=", " ", "$$",
                " ", "AND", " ", "z", " ", "=", " ", "1"), SqlParser.tokenize("SELECT $$a, b LIKE c ESCAPE\n'\\' AND d = $$ AND z = 1"));

        // TokenMode.COMMENTED_EXPRESSION skips H2 '//' line comments between ESCAPE and '\'.
        assertEquals(List.of("a", " ", "LIKE", " ", "b", " ", "ESCAPE", " ", "// comment\n", "'\\'", " ", "AND", " ", "c", " ", "=", " ", "1"),
                QueryUtil.tokenizeCommentedExpression("a LIKE b ESCAPE // comment\n'\\' AND c = 1"));
    }

    @Test
    public void testCommentedExpressionSlashLineCommentsAndSubscripts() {
        assertEquals(List.of("(", "ARRAY[1, 2]", " ", "// note\n", ")", "['a]']"), QueryUtil.tokenizeCommentedExpression("(ARRAY[1, 2] // note\n)['a]']"));
        assertEquals(List.of("CAST", " ", "// note\n", "(", "x", " ", "AS", " ", "text[]", ")", "['a]']"),
                QueryUtil.tokenizeCommentedExpression("CAST // note\n(x AS text[])['a]']"));
        assertEquals(List.of("x[1]", " ", "// note\n", "['a]']"), QueryUtil.tokenizeCommentedExpression("x[1] // note\n['a]']"));
        assertEquals(List.of("a[1]", " ", "// ' -- \n", " ", "['x] y']"), QueryUtil.tokenizeCommentedExpression("a[1] // ' -- \n ['x] y']"));
        assertEquals(List.of("t.", " ", "// note\n", "[:a/*]", "*", "/", "]"), QueryUtil.tokenizeCommentedExpression("t. // note\n[:a/*]*/]"));
        assertEquals(List.of("FROM", " ", "(", "SELECT", " ", "1", " ", "// ) \n", " ", ")", " ", "a", ",", " ", "#t2"),
                QueryUtil.tokenizeCommentedExpression("FROM (SELECT 1 // ) \n ) a, #t2"));
    }

    @Test
    public void testSkippedBlockCommentBoundariesAndPostgresHashMode() {
        final SqlParser.Tokenizer noSlash = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withoutSeparator('/').build());
        assertEquals(List.of("SELECT", " ", "a"), noSlash.tokenize("SELECT a/* c1 *//* c2 */"));
        assertEquals(List.of("SELECT", " ", "a", " ", "b"), noSlash.tokenize("SELECT a/* c1 *//* c2 */b"));

        final SqlParser.Tokenizer withBrace = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("{").build());
        assertEquals(List.of("SELECT", " ", "doc", " ", "?#", " ", "{", "a}"), withBrace.tokenize("SELECT doc ?#/* comment */{a}"));

        // PostgreSQL expression mode treats '#' strictly as an operator, never a SQL Server temp table.
        assertEquals(List.of("update", "#", "mask"), SqlParser.tokenizeExpression("update/* comment */#mask", SqlParser.tokenizer(), true));

        // Custom '$#' separator must be consumed atomically by HashScanMemo in PARAMETERS mode.
        final SqlParser.Tokenizer withDollarHash = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("$#").build());
        assertTrue(SqlParser.tokenizeForParameters("SELECT * FROM (SELECT 1 $# ) a, #t2", withDollarHash).contains("#t2"));
        assertTrue(SqlParser.tokenizeForParameters("SELECT 1 $# ' \n ' a[1] ['x] y']", withDollarHash).contains("['x] y']"));
    }

    @Test
    public void testForwardQuoteOpenerAndDollarQuoteNotSubscriptRoot() {
        // Oracle alternative quotes and preceding backslashes must not misclassify a trailing #comment as #temp.
        assertEquals(List.of("SELECT", " ", "q'[FROM 'a]'", ",", " "), SqlParser.tokenize("SELECT q'[FROM 'a]', #comment"));
        assertEquals(List.of("SELECT", " ", "\"FROM\"", " ", "\\\"b\"", ",", " "), SqlParser.tokenize("SELECT \"FROM\" \\\"b\", #comment"));
        assertEquals(List.of("SELECT", " ", "\"FROM\"", " ", "\\\"b\"", "."), SqlParser.tokenize("SELECT \"FROM\" \\\"b\".#comment"));
        // MyBatis map-key quotes inside an opaque subscript still anchor temp tables after JOIN predicates.
        assertTrue(SqlParser.tokenize("SELECT * FROM a JOIN b ON a.id = #{map['k']}, #temp").contains("#temp"));

        // A complete dollar-quoted literal ending in '$' does not start a subscript chain.
        assertEquals(List.of("SELECT", " ", "$$hello$$", "[a]]b]"), SqlParser.tokenizeForParameters("SELECT $$hello$$[a]]b]", SqlParser.tokenizer()));
    }

    @Test
    public void testTsqlHashLabelMultilineCommentsAndAmbiguousBracketRegions() {
        assertAllReadGatesReject("#x /*\nSELECT 1 -- */ : DELETE FROM t");
        assertAllReadGatesReject("SELECT 1; #x /*\nSELECT 1 -- */\n-- note\n: DELETE FROM t");
        assertAllReadGatesReject("# /*\nSELECT 1 -- */ : DELETE FROM t");
        assertTrue(SqlParser.isSyntacticallyReadQuery("#x /* unclosed\nSELECT 1"));
        assertTrue(SqlParser.isSyntacticallyReadQuery("#x /* ok */\nSELECT 1"));
        assertFalse(SqlParser.isSyntacticallyReadQuery("#x /*\n*/\nSELECT 1"));

        assertAllReadGatesReject("SELECT [a; DELETE FROM t]");
        assertAllReadGatesReject("WITH x AS (SELECT [a) DELETE FROM t]) SELECT 1");
        assertFalse(SqlParser.isSelectQuery("WITH x AS (SELECT [a) DELETE FROM t]) SELECT 1"));
        assertAllReadGatesReject("SELECT (SELECT [a) INTO b]) FROM t");
        assertAllReadGatesReject("SELECT [a (] DELETE FROM t FROM s");
        assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT [Update Date (UTC)] FROM t"));
    }

    @Test
    public void testBatchModeTempTableAndUnicodeAndBulkIoAndLeadingKeywords() {
        // Semicolon-less batch mode keeps identifier-shaped #temp references as SQL rather than comments.
        assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT #t.into FROM #t"));
        assertTrue(BATCHES.isSyntacticallyReadQuery("SELECT #t . delete FROM #t"));
        assertTrue(BATCHES.isReadOrInsertQuery("INSERT INTO t (a) OUTPUT #t.exec VALUES (1)"));
        assertFalse(BATCHES.isSyntacticallyReadQuery("SELECT #t.from INTO x FROM #t"));

        // Unicode case-folding ('ı' -> 'I') must not exempt MERGE from batch splitting.
        assertFalse(BATCHES.isReadOrInsertQuery(
                "SELECT 1 FROM t AS \u0131nner MERGE jo\u0131n USING s ON jo\u0131n.id = s.id WHEN NOT MATCHED THEN INSERT (a) VALUES (s.a);"));
        assertFalse(BATCHES.isReadOrInsertQuery(
                "SELECT 1 FROM t AS r\u0131ght MERGE jo\u0131n USING s ON jo\u0131n.id = s.id WHEN NOT MATCHED THEN INSERT (a) VALUES (s.a);"));

        // CockroachDB bulk I/O with MyBatis markers and U& string/identifier literals.
        assertAllReadGatesReject("WITH x AS (IMPORT \"pgdump\" #{uri}) SELECT * FROM x");
        assertAllReadGatesReject("WITH x AS (IMPORT U&\"pgdump\" 'a') SELECT * FROM x");
        assertAllReadGatesReject("WITH x AS (IMPORT \"pgdump\" U&'a') SELECT * FROM x");
        assertAllReadGatesReject("WITH x AS (BACKUP t INTO U&'a') SELECT * FROM x");
        assertAllReadGatesReject("WITH x AS (RESTORE t FROM U&'a') SELECT * FROM x");
        assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM f() AS (import U&\"char\"[], b int)"));

        // Flat vs nested block comments in hasLeadingKeywords / isInsertOrReplaceQuery.
        assertFalse(SqlParser.isInsertOrReplaceQuery("INSERT /* outer /* inner */ INTO t VALUES (1); -- */\nOR REPLACE INTO t VALUES (1)"));
        assertTrue(SqlParser.isInsertOrReplaceQuery("INSERT /* outer /* inner ; */ text */ OR REPLACE INTO t VALUES (1)"));
        assertTrue(SqlParser.isInsertOrReplaceQuery("INSERT /* outer /* inner */ text */ OR REPLACE INTO t VALUES (1)"));

        // READING_TSQL_HASH veto in hasLeadingKeywords.
        assertFalse(SqlParser.isSelectQuery("SELECT#{x\n} FROM t"));
        assertFalse(SqlParser.isSelectQuery("SELECT#{x; y} FROM t"));
        assertTrue(SqlParser.isSelectQuery("SELECT#{x} FROM t"));
        assertFalse(SqlParser.isSelectQuery("WITH c AS (SELECT 1 #) DELETE FROM t\n) SELECT 1"));
        assertFalse(SqlParser.isSelectQuery("#x: DELETE FROM t\nSELECT 1"));
        assertFalse(SqlParser.isInsertQuery("#x: DROP TABLE t\nINSERT INTO t VALUES (1)"));

        // The prose of a leading MySQL comment that looks like a T-SQL label holds no statement, so it does not veto.
        for (final String comment : List.of("#report: daily totals\n", "#note: see docs\n", "#1: first step\n", "#a: b: c\n#d: e\n",
                "/* x */ #TODO: 'later'\n")) {
            assertTrue(SqlParser.isSelectQuery(comment + "SELECT 1"), comment);
            assertTrue(SqlParser.isSelectQuery(comment + "WITH c AS (SELECT 1) SELECT * FROM c"), comment);
            assertTrue(SqlParser.isInsertQuery(comment + "INSERT INTO t VALUES (1)"), comment);
            assertTrue(SqlParser.isUpdateQuery(comment + "UPDATE t SET a = 1"), comment);
            assertTrue(SqlParser.isDeleteQuery(comment + "DELETE FROM t"), comment);
            assertFalse(SqlParser.isSelectQuery(comment + "DELETE FROM t"), comment);
        }
        assertTrue(SqlParser.isSelectQuery("WITH c AS (SELECT 1 #) see docs\n) SELECT 1"));
        assertTrue(SqlParser.isInsertOrReplaceQuery("#note: see docs\nINSERT OR REPLACE INTO t VALUES (1)"));
        // The read gates still fail closed on the exposed text.
        assertFalse(SqlParser.isSyntacticallyReadQuery("#note: see docs\nSELECT 1"));

        // PostgreSQL '#-' operator after a table aliased 'delete' (rewritten to '_-' under READING_TSQL_HASH).
        assertTrue(SqlParser.isSyntacticallyReadQuery("SELECT * FROM t AS delete WHERE (delete.data #- '{a}' IS NULL)"));
        assertTrue(SqlParser.isReadOrInsertQuery("SELECT * FROM t AS delete WHERE (delete.data #- '{a}' IS NULL)"));

        // Quoted first CTE name clears atFirstToken so a later RECURSIVE is not treated as WITH RECURSIVE.
        assertAllReadGatesReject("SELECT * FROM (WITH \"a\", RECURSIVE DELETE FROM t) x");
        assertTrue(SqlParser.isDeleteQuery("WITH \"a\", RECURSIVE DELETE FROM t"));
    }

    private static boolean containsProcedureInvocation(final String sql) throws Exception {
        java.lang.reflect.Method scan = null;
        java.lang.reflect.Method memo = null;

        for (final java.lang.reflect.Method method : SqlParser.class.getDeclaredMethods()) {
            if ("containsProcedureInvocation".equals(method.getName())) {
                scan = method;
            } else if ("hashScanMemo".equals(method.getName()) && method.getParameterCount() == 1) {
                memo = method;
            }
        }

        assertNotNull(scan);
        assertNotNull(memo);
        scan.setAccessible(true);
        memo.setAccessible(true);

        return (Boolean) scan.invoke(null, sql, SqlParser.defaultTokenizerConfig(), memo.invoke(null, sql));
    }
}
