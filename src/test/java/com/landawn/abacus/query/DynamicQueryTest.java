package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.AbstractCollection;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntFunction;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.DynamicQuery.Builder;

public class DynamicQueryTest extends TestBase {

    private static final String[] SINGLE_ARG_JOINS = { "JOIN", "INNER JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL JOIN", "CROSS JOIN", "NATURAL JOIN" };

    // Openers that some reading never closes again: the standard reading keeps a quote open after each of them.
    private static final String[] NEVER_CLOSING_OPENERS = { "[Customer's Name] = ?", "name LIKE 'a\\_%' ESCAPE '\\'", "name = 'O\\'Brien'" };

    @Nested
    class BuilderCreation {

        @Test
        void testCreate() {
            Builder builder = DynamicQuery.builder();
            assertNotNull(builder);
        }

        @Test
        void testBuilderAndClauseTypesAreFinal() {
            assertTrue(Modifier.isFinal(DynamicQuery.Builder.class.getModifiers()));
            assertTrue(Modifier.isFinal(DynamicQuery.SelectClause.class.getModifiers()));
            assertTrue(Modifier.isFinal(DynamicQuery.FromClause.class.getModifiers()));
            assertTrue(Modifier.isFinal(DynamicQuery.WhereClause.class.getModifiers()));
            assertTrue(Modifier.isFinal(DynamicQuery.GroupByClause.class.getModifiers()));
            assertTrue(Modifier.isFinal(DynamicQuery.HavingClause.class.getModifiers()));
            assertTrue(Modifier.isFinal(DynamicQuery.OrderByClause.class.getModifiers()));
        }
    }

    @Nested
    class FragmentValidation {

        @Test
        void testControlOrSpaceOnlyFragmentsLeaveBuilderUnchanged() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("id");
            for (final String blank : List.of("\u0000", "\u007f", "\u00a0", " \u2007\u202f\u0001")) {
                assertThrows(IllegalArgumentException.class, () -> builder.select().append(List.of("name", blank)));
                assertThrows(IllegalArgumentException.class, () -> builder.select().append(Map.of(blank, "name")));
                assertThrows(IllegalArgumentException.class, () -> builder.select().append(Map.of("label", blank)));
                assertThrows(IllegalArgumentException.class, () -> builder.from().append(blank));
                assertThrows(IllegalArgumentException.class, () -> builder.where().and(blank));
                assertThrows(IllegalArgumentException.class, () -> builder.append(blank));
            }
            builder.from().append("users");
            assertEquals("SELECT id FROM users", builder.build());
        }

        @Test
        void testStringInputsRejectNullInsteadOfRenderingLiteralNull() {
            Builder builder = DynamicQuery.builder();

            assertThrows(IllegalArgumentException.class, () -> builder.select().append((String) null));
            assertThrows(IllegalArgumentException.class, () -> builder.select().append("id", null));
            assertThrows(IllegalArgumentException.class, () -> builder.from().append((String) null));
            assertThrows(IllegalArgumentException.class, () -> builder.from().append("users", null));

            builder.select().append("*");
            builder.from().append("users");

            assertThrows(IllegalArgumentException.class, () -> builder.from().join(null, "users.id = orders.user_id"));
            assertThrows(IllegalArgumentException.class, () -> builder.from().join("orders", null));
            assertThrows(IllegalArgumentException.class, () -> builder.where().append(null));
            assertThrows(IllegalArgumentException.class, () -> builder.where().appendIf(true, null));
            assertThrows(IllegalArgumentException.class, () -> builder.where().appendIfOrElse(true, null, "status = 'inactive'"));
            assertThrows(IllegalArgumentException.class, () -> builder.groupBy().append((String) null));
            assertThrows(IllegalArgumentException.class, () -> builder.having().append(null));
            assertThrows(IllegalArgumentException.class, () -> builder.orderBy().append((String) null));
        }

        @Test
        @SuppressWarnings({ "rawtypes", "unchecked" })
        void testRawFragmentsAreRejectedBeforeAppendingAnyText() {
            final Builder builder = DynamicQuery.builder();
            final DynamicQuery.SelectClause select = builder.select().append("id");
            final Collection columns = List.of("a", 1);
            final Map invalidKey = Map.of(1, "x");
            final Map invalidAlias = Map.of("a", 1);
            assertThrows(IllegalArgumentException.class, () -> select.append(columns));
            assertThrows(IllegalArgumentException.class, () -> select.append(invalidKey));
            assertThrows(IllegalArgumentException.class, () -> select.append(invalidAlias));
            assertEquals("SELECT id", builder.build());
        }

        @Test
        void testUnclosedBlockCommentsAreRejectedBeforeAppendingAnyPart() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("id");
            builder.from().append("users");
            builder.where().append("active = 1");
            final String bad = "name /* unfinished";

            assertThrows(IllegalArgumentException.class, () -> builder.select().append(bad, "alias"));
            assertThrows(IllegalArgumentException.class, () -> builder.select().append("col", bad));
            assertThrows(IllegalArgumentException.class, () -> builder.select().append(List.of("email", bad)));
            assertThrows(IllegalArgumentException.class, () -> builder.select().append(Map.of("email", bad)));
            assertThrows(IllegalArgumentException.class, () -> builder.where().and(bad));
            assertThrows(IllegalArgumentException.class, () -> builder.where().or(bad));
            assertThrows(IllegalArgumentException.class, () -> builder.groupBy().append(List.of("a", bad)));
            assertThrows(IllegalArgumentException.class, () -> builder.having().appendIf(true, bad));
            assertThrows(IllegalArgumentException.class, () -> builder.orderBy().appendIfOrElse(true, "id", bad));
            assertThrows(IllegalArgumentException.class, () -> builder.unionAll("SELECT " + bad));
            assertThrows(IllegalArgumentException.class, () -> builder.except("SELECT " + bad));
            assertThrows(IllegalArgumentException.class, () -> builder.append(bad));
            assertThrows(IllegalArgumentException.class, () -> builder.appendIfOrElse(false, bad, "FOR UPDATE"));

            builder.appendIf(false, bad).limit(1);
            builder.orderBy().append("id /* ok */");
            builder.where().and("marker = '/*'");
            assertEquals("SELECT id FROM users WHERE active = 1 AND marker = '/*' ORDER BY id /* ok */ LIMIT 1", builder.build());
        }

        // The dialect is unknown, so a literal some dialect reads as code is rejected, as the class documentation states.
        @Test
        void testBlockCommentOpenerInsideLiteralAfterAmbiguousQuoteIsRejected() {
            assertEquals("expr must not contain an unterminated block comment: [Customer's Name] = 'image/*'",
                    assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().where().append("[Customer's Name] = 'image/*'")).getMessage());

            final Builder builder = DynamicQuery.builder();
            builder.where().append("[Name] = 'image/*'").and("p = 'C:\\'");
            assertEquals("WHERE [Name] = 'image/*' AND p = 'C:\\'", builder.build());

            final Builder composed = DynamicQuery.builder();
            composed.where().append("p = 'C:\\'").and("m = 'text/*'");
            assertThrows(IllegalArgumentException.class, composed::build);
        }

        @Test
        void testControlOnlyFragmentIsReportedAsInTheSqlBuilder() {
            final String control = String.valueOf((char) 1);
            assertEquals("expr must not consist only of control or space characters",
                    assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().where().append(control)).getMessage());
            assertEquals("Element in columns must not consist only of control or space characters",
                    assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().select().append(Arrays.asList("a", control))).getMessage());
        }

        @Test
        void testComposedFromCommentsAndBlankMapKeys() {
            final var builder = DynamicQuery.builder();
            final var aliases = new LinkedHashMap<String, String>();
            aliases.put("a /*", "x");
            aliases.put(" ", "y");
            final var error = assertThrows(IllegalArgumentException.class, () -> builder.select().append(aliases));
            assertTrue(error.getMessage().contains("blank"));
            builder.from().append("t").join("u /* a /* b */ c */", "1=1");
            assertEquals("FROM t JOIN u /* a /* b */ c */ ON 1=1", builder.build());
        }

        @Test
        void testRejectsBlankRawAndSetOperationFragments() {
            final Builder builder = DynamicQuery.builder();

            assertThrows(IllegalArgumentException.class, () -> builder.append("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.union("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.unionAll("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.intersect("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.except("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.minus("   "));
        }
    }

    @Nested
    class FragmentBoundaries {

        @Test
        void testPlainFragmentsBetweenOpenAndClosingQuoteStillTerminateComments() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("id");
            builder.from().append("t");
            builder.where().append("v = 'start").append("plain").append("end' -- note").and("n IN ").appendPlaceholders(2, "(", ")");
            assertEquals("SELECT id FROM t WHERE v = 'start plain end' -- note\n AND n IN (?, ?)", builder.build());
        }

        @Test
        void testAlternativeLiteralsKeepFollowingPredicatesVisible() {
            for (final String literal : List.of("q'[it's]'", "NQ'<can't>'", "q'!it's!'", "'''it's'''", "\"\"\"a\"b\"\"\"")) {
                final Builder builder = DynamicQuery.builder();
                builder.select().append("id");
                builder.from().append("t");
                builder.where().append("note = " + literal + " -- tail").and("active = ?");
                assertEquals("SELECT id FROM t WHERE note = " + literal + " -- tail\n AND active = ?", builder.build());
            }
        }

        @Test
        void testCommentExposedByEarlierClauseEndsBeforeTheNextFragment() {
            for (final String marker : List.of("--", "#", "//")) {
                // Build out of order. When WHERE is appended, the unmatched quote in SELECT is not yet known.
                final Builder builder = DynamicQuery.builder();
                builder.where().append("' " + marker + " tail").and("id = ?");
                builder.select().append("'a");
                builder.from().append("data");
                builder.orderBy().append("id");
                assertEquals("SELECT 'a FROM data WHERE ' " + marker + " tail\n AND id = ? ORDER BY id", builder.build());
            }

            final Builder orderBy = DynamicQuery.builder();
            orderBy.where().append("x = 'a");
            orderBy.orderBy().append("xE' #").append("zz_id");
            orderBy.limit(1);
            assertEquals("WHERE x = 'a ORDER BY xE' #\n, zz_id LIMIT 1", orderBy.build());
        }

        @Test
        void testEscapeStringBeforeAlternativeQuotedFragmentKeepsFollowingPredicateVisible() {
            // A later q'...' activates a reading where the earlier E prefix did not enable escapes.
            final Builder builder = DynamicQuery.builder();
            builder.where().append("x = E'\\''").and("y = q'[a -- note]'").and("id = ?");
            assertEquals("WHERE x = E'\\'' AND y = q'[a -- note]'\n AND id = ?", builder.build());

            final Builder merged = DynamicQuery.builder();
            merged.select().append("E'\\''");
            merged.from().append("t");
            merged.where().append("y = q'[a -- note]'").and("id = ?");
            assertEquals("SELECT E'\\'' FROM t WHERE y = q'[a -- note]'\n AND id = ?", merged.build());
        }

        @Test
        void testEscapedBracketDoesNotDisturbRepeatedQuotedPredicates() {
            final Builder builder = DynamicQuery.builder();
            final DynamicQuery.WhereClause where = builder.where().append("[a]]b] IS NULL");
            for (int i = 0; i < 1500; i++) {
                where.or("col = 'a -- b'");
            }
            assertEquals("WHERE [a]]b] IS NULL" + " OR col = 'a -- b'".repeat(1500), builder.build());
        }

        @Test
        void testEscapedBracketRescanKeepsTheConservativeClauseBoundary() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("[a]]b]").append("z=' a -- b'");
            builder.from().append("t");
            // Under one reading the backslash escapes the quote. Under the other, the hash and
            // dashes can start comments. Closing the bracket locally must preserve both readings.
            builder.where().append("'a \\''").and("x = '# comment'").and("' -- note'").and("id = ?");
            assertEquals("SELECT [a]]b], z=' a -- b' FROM t WHERE 'a \\'' AND x = '# comment'\n AND ' -- note'\n AND id = ?", builder.build());

            // An escaped bracket can keep a quote inside the identifier or expose it before the URL.
            final Builder ambiguous = DynamicQuery.builder();
            ambiguous.where().append("[a]]'c]").and("url = 'http://x'").and("id = ?");
            assertEquals("WHERE [a]]'c] AND url = 'http://x'\n AND id = ?", ambiguous.build());
            for (final String prefix : List.of("matrix[[x]]", "[a]]b]", "[a]]b")) {
                final Builder balanced = DynamicQuery.builder();
                balanced.where().append(prefix).and("url = 'http://x'").and("id = ?");
                assertEquals("WHERE " + prefix + " AND url = 'http://x' AND id = ?", balanced.build());
            }
        }

        @Test
        void testMixedDollarQuotesExposeH2LineCommentWithoutSlashes() {
            final String fragment = "x = $name$ || $$'$$ -- note '$name$";
            final Builder builder = DynamicQuery.builder();
            builder.where().append(fragment).and("id = ?");
            assertEquals("WHERE " + fragment + "\n AND id = ?", builder.build());

            final Builder quoted = DynamicQuery.builder();
            quoted.where().append("x = $$'--'$$").and("id = ?");
            assertEquals("WHERE x = $$'--'$$ AND id = ?", quoted.build());
        }

        @Test
        void testOrdinaryQuoteScanHandlesDoubledAndMixedDelimiters() {
            for (final String text : List.of("name = 'O''Brien'", "\"a\"\"b\" = '\"'", "\"can't\" = 'ok'", "name = '' AND \"key\" = ?")) {
                assertFalse(DynamicQuery.mayEndInsideOpenRegion(text), text);
            }
            for (final String text : List.of("name = 'O''Brien", "\"a\"\"b", "\"a'", "x = '\"' AND \"key")) {
                assertTrue(DynamicQuery.mayEndInsideOpenRegion(text), text);
            }
        }

        @Test
        void testRepeatedQuotedDashesAndHashesAfterMixedDollarQuotes() {
            // PostgreSQL closes the tagged literal. H2 still sees an open $$ string, so the
            // clause remains ambiguous even across thousands of otherwise ordinary predicates.
            final String initial = "x = $a$ $$ $a$";
            final String predicates = "v='--X'" + " OR v='--X'".repeat(2_999) + " OR v='# X'".repeat(3_000);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final boolean merge : List.of(false, true)) {
                    final Builder builder = withAmbiguousPrefix(initial, merge);
                    final DynamicQuery.WhereClause where = builder.where();
                    for (final String predicate : List.of("v='--X'", "v='# X'")) {
                        for (int i = 0; i < 3_000; i++) {
                            where.or(predicate);
                        }
                    }
                    where.and("$$ // tail").and("id = ?");
                    final String prefix = merge ? "SELECT " + initial + " FROM t WHERE " : "WHERE " + initial + " OR ";
                    assertEquals(prefix + predicates + " AND $$ // tail\n AND id = ?", builder.build());
                }
            });
        }

        @Test
        void testChangingQuotedMarkerOrOracleDelimiterChecksThePrefixAgain() {
            for (final boolean merge : List.of(false, true)) {
                // Compact dashes leave MySQL's quote open. A subsequent spaced pair or hash
                // exposes a second comment even though other readings consumed the first one.
                for (final String marker : List.of("--", "#")) {
                    final String initial = "name LIKE 'x' ESCAPE '\\'";
                    final Builder builder = withAmbiguousPrefix(initial, merge);
                    builder.where().and("v='--X'").and("v='--Y'").and("v='" + marker + " X'").and("v='" + marker + " Y'").and("id = ?");
                    final String prefix = merge ? "SELECT " + initial + " FROM t WHERE " : "WHERE " + initial + " AND ";
                    assertEquals(prefix + "v='--X'\n AND v='--Y' AND v='" + marker + " X'\n AND v='" + marker + " Y' AND id = ?", builder.build());
                }

                // Only the apostrophe directly after '=' can close the alternative literal.
                final Builder oracle = withAmbiguousPrefix("x = q'=abc", merge);
                oracle.where().and("v = '--X'").and("v = '--X'").and("v='--X'").and("v='--X'").and("id = ?");
                final String prefix = merge ? "SELECT x = q'=abc FROM t WHERE " : "WHERE x = q'=abc AND ";
                assertEquals(prefix + "v = '--X'\n AND v = '--X' AND v='--X'\n AND v='--X' AND id = ?", oracle.build());
            }
        }

        @Test
        void testRepeatedQuotedSlashesKeepOtherCommentReadingsActive() {
            final String predicate = "url = 'https://example-site.org/route?id=1&key=hello+there%20ok'";
            final String suffix = predicate + "\n" + (" OR " + predicate).repeat(3_999) + " OR col = 'a -- b'\n AND id = ?";
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final boolean merge : List.of(false, true)) {
                    final Builder builder = DynamicQuery.builder();
                    final DynamicQuery.WhereClause where = builder.where();
                    if (merge) {
                        builder.select().append("[Customer's Name]");
                        builder.from().append("t");
                    } else {
                        where.append("path LIKE 'x' ESCAPE '\\'");
                    }
                    for (int i = 0; i < 4_000; i++) {
                        where.or(predicate);
                    }
                    // H2 can see the first // as a comment. A different reading can still expose
                    // the later -- even after all the following URLs stayed inside their quotes.
                    where.or("col = 'a -- b'").and("id = ?");
                    final String prefix = merge ? "SELECT [Customer's Name] FROM t WHERE " : "WHERE path LIKE 'x' ESCAPE '\\' OR ";
                    assertEquals(prefix + suffix, builder.build());
                }
            });

            // Two adjacent dashes can introduce a second line comment even when the URL's slashes stay quoted.
            final Builder builder = DynamicQuery.builder();
            builder.where().append("path LIKE 'x' ESCAPE '\\'").or(predicate).or("url = 'https://x--y'").and("id = ?");
            assertEquals("WHERE path LIKE 'x' ESCAPE '\\' OR " + predicate + "\n OR url = 'https://x--y'\n AND id = ?", builder.build());

            // Multiple literals and an unquoted division require a fresh scan of the prefix.
            for (final String text : List.of("url = 'https://a' AND name = 'last'", "score = 'https://a' / 2")) {
                final Builder mixed = DynamicQuery.builder();
                mixed.where().append("path LIKE 'x' ESCAPE '\\'").or(text).and("id = ?");
                assertEquals("WHERE path LIKE 'x' ESCAPE '\\' OR " + text + "\n AND id = ?", mixed.build());
            }
        }

        @Test
        void testUnclosedAlternativeAndTripleQuotesRemainOpenAcrossFragments() {
            for (final String text : List.of("q'[don't", "nQ'<don't", "'''a'b", "'''a\\'''", "\"\"\"a\"b")) {
                assertTrue(DynamicQuery.mayEndInsideOpenRegion(text), text);
            }
        }

        @Test
        void testAdjacentDollarQuotesCanSpanFragmentsAndExposeATrailingComment() {
            for (final String tag : List.of("$$", "$body$")) {
                final String first = "value = $a$x$a$" + tag + "text";
                final String second = "' " + tag + " -- note '";
                assertTrue(DynamicQuery.mayEndInsideOpenRegion(first));
                assertFalse(DynamicQuery.mayEndInsideOpenRegion(first + tag));

                final var builder = DynamicQuery.builder();
                builder.where().append(first).append(second).and("active = 1");
                assertEquals("WHERE " + first + " " + second + "\n AND active = 1", builder.build());
            }
        }

        // A dollar-quote tag inside a quoted string ('$a$') pairs with no other tag, so "$a$ x" leaves a dollar-quoted
        // string open that the last fragment closes, exposing its "--" comment (PostgreSQL would drop ORDER BY and LIMIT).
        @Test
        void testDollarTagInsideQuotedStringDoesNotCloseDollarQuote() {
            final Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.where().append("note = '$a$'").and("body = $a$ x").and("' $a$ -- c '");
            b.orderBy().append("id");
            b.limit(10);
            final String sql = b.build();
            assertTrue(sql.contains("-- c '\n ORDER BY"), sql);
            assertEquals("SELECT * FROM t WHERE note = '$a$' AND body = $a$ x AND ' $a$ -- c '\n ORDER BY id LIMIT 10", sql);
        }

        // MySQL starts a "--" comment only before whitespace, so "--don't" and "--'" open a string there even without a '#'.
        @Test
        void testMySqlDashWithoutWhitespaceOpensStringForLineCommentCheck() {
            final Builder twoFragments = DynamicQuery.builder();
            twoFragments.select().append("*");
            twoFragments.from().append("t");
            twoFragments.where().append("price = 10 --don't use").and("note = '#1'").and("tenant = 1");
            final String sql = twoFragments.build();
            assertTrue(sql.contains("'#1'\n AND tenant = 1"), sql);
            assertEquals("SELECT * FROM t WHERE price = 10 --don't use\n AND note = '#1'\n AND tenant = 1", sql);

            final Builder oneFragment = DynamicQuery.builder();
            oneFragment.select().append("*");
            oneFragment.from().append("t");
            oneFragment.where().append("x = 1 --'\n' -- c").and("tenant = 1");
            assertEquals("SELECT * FROM t WHERE x = 1 --'\n' -- c\n AND tenant = 1", oneFragment.build());

            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = 1 --'\n' -- c"));
            assertFalse(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = 1 -- '\n' -- c'"));
        }

        // A closed dollar quote leaves the clause closed again, so later fragments are checked on their own instead of
        // rescanning the whole clause each (8,000 of them took about 19 s).
        @Test
        void testClosedDollarQuoteDoesNotKeepClauseOpen() {
            for (final String fragmentPrefix : List.of("tag = '#v", "note = 'a -- b")) {
                assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                    final Builder b = DynamicQuery.builder();
                    b.select().append("*");
                    b.from().append("t");
                    final DynamicQuery.WhereClause where = b.where().append("body = $$x$$");

                    for (int i = 0; i < 50_000; i++) {
                        where.or(fragmentPrefix + i + "'");
                    }

                    final String sql = b.build();
                    assertTrue(sql.startsWith("SELECT * FROM t WHERE body = $$x$$ OR " + fragmentPrefix + "0' OR "), sql.substring(0, 80));
                    assertTrue(sql.endsWith(" OR " + fragmentPrefix + "49999'"));
                    assertFalse(sql.contains("\n"));
                });
            }

            assertFalse(DynamicQuery.mayEndInsideOpenRegion("body = $$x$$"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("body = $a$ x # y $a$ AND note = '$b$'"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("body = $$x$$ -- $y$\n AND z = 1"));
            // An unpaired opener, a tag that only a quoted string closes, an opener that a '#' line or a [...] region may hide
            // (where the readings disagree), or one after a quote whose extent depends on backslash escapes still counts as
            // possibly open.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("body = $$x"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("body = $a$ x AND note = '$a$'"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("note # $a$\n AND body = $a$ x"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("[$a$] AND body = $a$ x"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("note = 'a\\' $a$ '"));
        }

        @Test
        void testDollarQuoteAfterOtherLexicalRegions() {
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("'it''s fine' || $$closed$$"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("/* note */ $$closed$$"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("[id] || $$closed$$"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("[open || $$closed$$"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("# note\n$$closed$$"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("-- note\r$$closed$$"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("/* nested /* comment */ $$closed$$"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("-- [ comment"));
        }

        @Test
        void testGluedBoundariesCanStartBracketHashAndDollarRegions() {
            assertTrue(DynamicQuery.mayContinuePrecedingToken(new StringBuilder("a[1]"), 1, "[1]"));
            assertTrue(DynamicQuery.mayContinuePrecedingToken(new StringBuilder("x#tag"), 1, "#tag"));
            assertTrue(DynamicQuery.mayContinuePrecedingToken(new StringBuilder("$tag$"), 3, "g$"));
            assertFalse(DynamicQuery.mayContinuePrecedingToken(new StringBuilder("$tag"), 3, "g"));
        }

        @Test
        void testGluedOracleQuotePrefixesRequireRecheckingTheBoundary() {
            final String text = "x = nq'[it's -- a literal]'";
            assertTrue(DynamicQuery.mayContinuePrecedingToken(new StringBuilder(text), 6, text.substring(6)));
            assertTrue(DynamicQuery.mayContinuePrecedingToken(new StringBuilder(text), 5, text.substring(5)));
            assertTrue(DynamicQuery.mayContinuePrecedingToken(new StringBuilder("xNQ'[x]'"), 1, "NQ'[x]'"));
            assertFalse(DynamicQuery.mayContinuePrecedingToken(new StringBuilder(text), 4, text.substring(4)));
        }

        // A b prefix glued on starts (or a name glued before it stops) a CockroachDB b'...' byte string, as E does.
        @Test
        void testGluedByteStringPrefixMayContinuePrecedingToken() {
            assertTrue(DynamicQuery.mayContinuePrecedingToken(new StringBuilder("x = b'\\''"), 5, "'\\''"));
            assertTrue(DynamicQuery.mayContinuePrecedingToken(new StringBuilder("x = B'\\''"), 5, "'\\''"));
            assertTrue(DynamicQuery.mayContinuePrecedingToken(new StringBuilder("a = xb'\\' -- c"), 5, "b'\\' -- c"));
            assertFalse(DynamicQuery.mayContinuePrecedingToken(new StringBuilder("x = ab'\\''"), 6, "'\\''"));
        }

        // A '[' inside a string opens nothing. Counting it kept a clause "possibly open" after one '[item' literal, and every
        // later fragment with a "--" then copied and rescanned the whole clause (quadratic in the number of fragments).
        @Test
        void testBracketInsideStringDoesNotKeepClauseOpen() {
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("'[item'"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("'it''s [x'"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("\"[\" x"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("-- [\n"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("'[item', COALESCE(#{x}, '--')"));

            // A bracket outside quotes, or text the readings disagree on, still counts as possibly open.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("[a b"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("'x' [a"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("[O'Brien"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("'--' [a"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("[a -- c"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("`[a`")); // a backtick is no quote where '[' opens an identifier
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("-- c\r[a")); // CockroachDB ends "--" only at a line feed
            final String backslash = String.valueOf((char) 92);
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("'a" + backslash + "' [b'")); // the standard reading leaves [b' open

            // A wide clause builds in linear time: 6,000 such fields took about 20 s before, and take milliseconds now.
            final long start = System.nanoTime();
            final Builder wide = DynamicQuery.builder();
            final DynamicQuery.SelectClause select = wide.select().append("'[item'");

            for (int i = 0; i < 6000; i++) {
                select.append("COALESCE(#{x" + i + "}, '--')", "c" + i);
            }

            wide.from().append("t");
            final String sql = wide.build();
            final long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            assertTrue(sql.startsWith("SELECT '[item', COALESCE(#{x0}, '--') AS c0, "), sql.substring(0, 60));
            assertFalse(sql.contains("\n"));
            assertTrue(elapsedMillis < 3000, "6,000 fields took " + elapsedMillis + " ms");
        }

        @Test
        void testMayEndInsideBracketHandlesCompactDashDelAndMyBatisHashEndToEnd() {
            // Compact "--y" is arithmetic on MySQL so a bracket on that line may open a region;
            // ordinary "-- " and DEL (0x7F) after "--" always open a line comment even on MySQL.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("x = 1 --y [a\n1 = 1"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("x = 1 -- [a\n1 = 1"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("x = 1 --\u007F[a\n1 = 1"));

            // MyBatis "#{a}" is treated as a MySQL '#' comment by QueryUtil.hasUnterminatedBlockComment,
            // which can hide the opening quote and leave a subsequent '[' open.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("#{a} '\n[x'"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a} 'x'"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("'[x' #{a}"));

            // End-to-end DynamicQuery: compact "--y [a\n1 = 1" keeps open-region tracking active so a later fragment
            // closing the bracket and exposing "/*" is rejected in both WHERE placeholders and FROM composition.
            final Builder dashWhere = DynamicQuery.builder();
            dashWhere.where().append("x = 1 --y [a\n1 = 1");
            final IllegalArgumentException dashWhereErr = assertThrows(IllegalArgumentException.class,
                    () -> dashWhere.where().appendPlaceholders(1, "' ] /* '", " */"));
            assertEquals("The placeholder prefix opens an unterminated block comment", dashWhereErr.getMessage());

            final Builder dashFrom = DynamicQuery.builder();
            dashFrom.from().append("t --y [a\n1 = 1");
            final IllegalArgumentException dashFromErr = assertThrows(IllegalArgumentException.class, () -> dashFrom.from().append("u ' ] /* '"));
            assertEquals("FROM clause must not contain an unterminated block comment", dashFromErr.getMessage());

            // End-to-end DynamicQuery: "#{a} '\n[x'" keeps open-region tracking active so a later "' ] /* '" is caught.
            final Builder hashWhere = DynamicQuery.builder();
            hashWhere.where().append("#{a} '\n[x'");
            final IllegalArgumentException hashWhereErr = assertThrows(IllegalArgumentException.class,
                    () -> hashWhere.where().appendPlaceholders(1, "' ] /* '", " */"));
            assertEquals("The placeholder prefix opens an unterminated block comment", hashWhereErr.getMessage());

            final Builder hashFrom = DynamicQuery.builder();
            hashFrom.from().append("t #{a} '\n[x'");
            final IllegalArgumentException hashFromErr = assertThrows(IllegalArgumentException.class, () -> hashFrom.from().append("u ' ] /* '"));
            assertEquals("FROM clause must not contain an unterminated block comment", hashFromErr.getMessage());
        }

        @Test
        void testMayEndInsideDollarQuoteHandlesMyBatisHashDelAndLoneCarriageReturnEndToEnd() {
            // "#{a} $$\n$$": '#' may hide the first "$$" on line 1, leaving the second "$$" open.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("#{a} $$\n$$"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n$$ok$$"));

            // Compact "--x $$\n$$ok$$": MySQL treats "--x" as arithmetic so the first "$$" pairs with the second,
            // leaving the third "$$" open; "-- " and "--\u007F" (DEL 0x7F) always start a comment so "$$ok$$" stays closed.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("x = 1 --x $$\n$$ok$$"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("x = 1 -- $$\n$$ok$$"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("x = 1 --\u007F$$\n$$ok$$"));

            // "#a\r$$\n$$": lone CR does not terminate MySQL '#' comments, hiding the first "$$" until '\n'.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("#a\r$$\n$$"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#a\r\n$$ok$$"));

            // End-to-end DynamicQuery: each case keeps open-region tracking active so a later composed "/*" is rejected.
            for (final String fragment : List.of("#{a} $$\n$$", "#a\r$$\n$$")) {
                final Builder whereBuilder = DynamicQuery.builder();
                whereBuilder.where().append(fragment);
                final IllegalArgumentException whereErr = assertThrows(IllegalArgumentException.class,
                        () -> whereBuilder.where().appendPlaceholders(1, "' $$ /* '", " */"), fragment);
                assertEquals("The placeholder prefix opens an unterminated block comment", whereErr.getMessage(), fragment);

                final Builder fromBuilder = DynamicQuery.builder();
                fromBuilder.from().append("t " + fragment);
                final IllegalArgumentException fromErr = assertThrows(IllegalArgumentException.class, () -> fromBuilder.from().append("u ' $$ /* '"), fragment);
                assertEquals("FROM clause must not contain an unterminated block comment", fromErr.getMessage(), fragment);
            }

            // Compact "--x" with a quote opener alongside "$$": MySQL treats "--x" as arithmetic, leaving the single
            // quote open across "$$ok$$" so a later "' /* '" closes the string and opens an unterminated block comment.
            final Builder dashWhere = DynamicQuery.builder();
            dashWhere.where().append("x = 1 --x ' $$\n$$ok$$");
            final IllegalArgumentException dashWhereErr = assertThrows(IllegalArgumentException.class,
                    () -> dashWhere.where().appendPlaceholders(1, "' /* '", " */"));
            assertEquals("The placeholder prefix opens an unterminated block comment", dashWhereErr.getMessage());

            final Builder dashFrom = DynamicQuery.builder();
            dashFrom.from().append("t --x ' $$\n$$ok$$");
            final IllegalArgumentException dashFromErr = assertThrows(IllegalArgumentException.class, () -> dashFrom.from().append("u ' /* '"));
            assertEquals("FROM clause must not contain an unterminated block comment", dashFromErr.getMessage());
        }

        @Test
        void testBracketsDoNotNestInsideOpenRegions() {
            // Non-nesting SQL Server/SQLite brackets: "[['a] ' ] ' [open '" ends inside an open bracket.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("[['a] ' ] ' [open '"));
        }

        @Test
        void testOverlappingBlockCommentsCanLeaveADollarQuoteOpen() {
            // Overlapping "/*/" nested block comment before dollar quote must mark region as possibly open.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("/* /*/ $a$ */ */ $a$"));
        }

        @Test
        void testFragmentsCanCompleteDollarStringsAcrossDialectComments() {
            for (final String first : List.of("x = 1 // $$a\n $$", "x = $a$ $$ $a$")) {
                final var builder = DynamicQuery.builder();
                builder.where().append(first).and("y = '$$ // secret'").and("tenant_id = 1");
                assertTrue(builder.build().endsWith("// secret'\n AND tenant_id = 1"));
            }
            for (final String first : List.of("t // $$a\n $$", "t \"a\\\" $$b\" \"c\\\"\" $$", "t --$$")) {
                final var builder = DynamicQuery.builder();
                builder.from().append(first);
                assertThrows(IllegalArgumentException.class, () -> builder.from().join("u '$$ /*'", "1 = 1"), first);
                assertFalse(builder.build().contains("JOIN"));
            }
            // A dollar pair glued to an identifier does not open a new literal.
            final var identifier = DynamicQuery.builder();
            identifier.from().append("t --a$$").join("u '$$ /*'", "1 = 1");
            assertTrue(identifier.build().endsWith("JOIN u '$$ /*' ON 1 = 1"));
        }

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

        @Test
        void testGluedPrefixAndPostfixFragmentFlagAndContinuationBranches() {
            // Joined '-', '/' and '*' boundaries in appendFragment / mayOpenLineComment / mayEndInsideLineComment.
            final Builder dashNonDash = DynamicQuery.builder();
            dashNonDash.where().append("a -").appendPlaceholders(1, "'x'", "");
            assertEquals("WHERE a -'x'?", dashNonDash.build());

            final Builder slashNonComment = DynamicQuery.builder();
            slashNonComment.where().append("a /").appendPlaceholders(1, "'x'", "");
            assertEquals("WHERE a /'x'?", slashNonComment.build());

            final Builder slashBlock = DynamicQuery.builder();
            slashBlock.where().append("a /").appendPlaceholders(1, "* ok */", "");
            assertEquals("WHERE a /* ok */?", slashBlock.build());

            final Builder dashCommentClosed = DynamicQuery.builder();
            dashCommentClosed.where().append("a -").appendPlaceholders(1, "- note\n", "");
            assertEquals("WHERE a -- note\n?", dashCommentClosed.build());

            final Builder dashCommentOpen = DynamicQuery.builder();
            dashCommentOpen.where().append("a -").appendPlaceholders(1, "- note", "");
            assertEquals("WHERE a -- note\n?", dashCommentOpen.build());

            // mayContinuePrecedingToken with and without region terminators after '?' and escaping prefixes.
            final Builder hashNoTerminator = DynamicQuery.builder();
            hashNoTerminator.where().append("a = ").appendPlaceholders(1, "", "#x");
            assertEquals("WHERE a = ?#x\n", hashNoTerminator.build());

            final Builder hashOpenQuote = DynamicQuery.builder();
            hashOpenQuote.where().append("a = ").appendPlaceholders(1, "", "#'open");
            assertEquals("WHERE a = ?#'open\n", hashOpenQuote.build());

            final Builder hashClosedQuote = DynamicQuery.builder();
            hashClosedQuote.where().append("a = ").appendPlaceholders(1, "", "#'closed'");
            assertEquals("WHERE a = ?#'closed'\n", hashClosedQuote.build());

            assertFalse(continues("x", "'a'"));
            assertTrue(continues("E", "'a'"));
            assertTrue(continues(" E", "'a'"));
            assertFalse(continues("xE", "'a'"));
            assertFalse(continues("$E", "'a'"));

            // scanFragmentFlags with before == '#' (not '{') and before == '\\' (not "#{"):
            final Builder hashNonBrace = DynamicQuery.builder();
            hashNonBrace.where().append("a = '#").appendPlaceholders(1, "'x'", "");
            assertEquals("WHERE a = '#'x'?", hashNonBrace.build());

            final Builder backslashNonHash = DynamicQuery.builder();
            backslashNonHash.where().append("a = '\\").appendPlaceholders(1, "'x'", "");
            assertEquals("WHERE a = '\\'x'?", backslashNonHash.build());

            final Builder backslashSingleHash = DynamicQuery.builder();
            backslashSingleHash.where().append("a = '\\").appendPlaceholders(1, "#", "");
            assertEquals("WHERE a = '\\#\n?", backslashSingleHash.build());

            final Builder backslashHashOther = DynamicQuery.builder();
            backslashHashOther.where().append("a = '\\").appendPlaceholders(1, "#x", "");
            assertEquals("WHERE a = '\\#x\n?", backslashHashOther.build());
        }

        private static Builder withAmbiguousPrefix(final String initial, final boolean merge) {
            final Builder builder = DynamicQuery.builder();
            if (merge) {
                builder.select().append(initial);
                builder.from().append("t");
            } else {
                builder.where().append(initial);
            }
            return builder;
        }
    }

    @Nested
    class CommentBoundaries {

        // The trailing-comment prefilter now looks for "--" instead of any '-': subtraction and negative literals still
        // render unchanged, and a real "--" comment is still ended.
        @Test
        void testSingleDashFragmentsSkipTheCommentScanButDashCommentsAreStillEnded() {
            final Builder b = DynamicQuery.builder();
            b.select().append("a - b");
            b.from().append("t");
            b.where().append("o.status <> -1").and("x = 'us-east-1'").and("y = 1 -- note").and("z = ?");
            assertEquals("SELECT a - b FROM t WHERE o.status <> -1 AND x = 'us-east-1' AND y = 1 -- note\n AND z = ?", b.build());
        }

        @Test
        void testFragmentTrailingCommentCheckFailsClosedAcrossDialectReadings() {
            // A fragment carries no dialect, but its trailing-comment check used one fixed reading: a PostgreSQL
            // array literal "['a]b']" read as a bracket identifier hid the trailing "--" comment, and a fragment starting with
            // "#word" was read as a SQL Server temp table although MySQL reads it as a comment, so the next clause was swallowed.
            Builder b1 = DynamicQuery.builder();
            b1.select().append("*");
            b1.from().append("t");
            b1.where().append("tags = ARRAY['a]b'] -- c").and("tenant_id = ?");
            assertEquals("SELECT * FROM t WHERE tags = ARRAY['a]b'] -- c\n AND tenant_id = ?", b1.build());

            Builder b2 = DynamicQuery.builder();
            b2.select().append("*");
            b2.from().append("t");
            b2.where().append("x = 1").append("#tenant filter").and("y = 2");
            assertEquals("SELECT * FROM t WHERE x = 1 #tenant filter\n AND y = 2", b2.build());

            Builder b3 = DynamicQuery.builder();
            b3.select().append("*");
            b3.from().append("t");
            b3.orderBy().append("#sort");
            b3.limit(3);
            assertEquals("SELECT * FROM t ORDER BY #sort\n LIMIT 3", b3.build());

            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("doc['a]'] = 1 -- c"));
            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("#tenant filter"));
            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = 1 -- c"));

            // No comment under any reading: MyBatis markers, bracket identifiers, and hash operators inside quotes stay unchanged.
            assertFalse(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = #{x}"));
            assertFalse(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("[a] = 1"));
            assertFalse(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("a = '#b'"));
            assertFalse(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = 1 -- c\n"));

            Builder b4 = DynamicQuery.builder();
            b4.select().append("[a]");
            b4.from().append("[t]");
            b4.where().append("x = #{x}").and("y = 2");
            assertEquals("SELECT [a] FROM [t] WHERE x = #{x} AND y = 2", b4.build());

            // A "#{" left unclosed on its line is no MyBatis marker but a MySQL comment, so the next condition goes on a new line.
            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = #{"));
            Builder b5 = DynamicQuery.builder();
            b5.select().append("a");
            b5.from().append("t");
            b5.where().append("x = #{").and("y = 2");
            assertEquals("SELECT a FROM t WHERE x = #{\n AND y = 2", b5.build());

            // Likewise a blank "#{}" / "#{ }" (kept as text, never bound). Two nested openers are rejected: MyBatis would bind
            // "#{a #{b}" as one marker, which no reading of the text as written stands in for (see QueryUtil.hasAmbiguousMyBatisMarker).
            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = #{a #{b}"));
            assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().where().append("x = #{a #{b}"));
            for (final String marker : new String[] { "#{}", "#{ }" }) {
                assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = " + marker), marker);
                final Builder b6 = DynamicQuery.builder();
                b6.select().append("a");
                b6.from().append("t");
                b6.where().append("x = " + marker).and("y = 2");
                assertEquals("SELECT a FROM t WHERE x = " + marker + "\n AND y = 2", b6.build(), marker);
            }

            // A binding marker with surrounding whitespace is still a marker.
            final Builder b7 = DynamicQuery.builder();
            b7.select().append("a");
            b7.from().append("t");
            b7.where().append("x = #{ x }").and("y = 2");
            assertEquals("SELECT a FROM t WHERE x = #{ x } AND y = 2", b7.build());
        }

        @Test
        void testFragmentTrailingCommentCheckIncludesSqlServerTempTableReading() {
            // The fail-closed check had no SQL Server reading. There "#tmp.note" is a temporary-table reference and
            // the "--" after the multi-line literal is a real comment, while the other readings take "#tmp.note ..." for a hash
            // comment, mis-pair the quotes, and missed it: SQL Server then commented out the ORDER BY.
            final String fragment = "x = #tmp.note AND y = 'a\nb' -- c";
            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading(fragment));

            Builder b = DynamicQuery.builder();
            b.select().append("x");
            b.from().append("t");
            b.where().append(fragment);
            b.orderBy().append("x");
            assertEquals("SELECT x FROM t WHERE x = #tmp.note AND y = 'a\nb' -- c\n ORDER BY x", b.build());
        }

        @Test
        void testFragmentTrailingCommentCheckReadsDollarQuotedStrings() {
            // PostgreSQL and H2 read "$$'$$" as a string holding a quote, so the "--" after it is a real comment; every
            // reading of the check took the quote for an unterminated string, and the comment swallowed the next condition.
            Builder b1 = DynamicQuery.builder();
            b1.select().append("*");
            b1.from().append("t");
            b1.where().append("note = $$'$$ -- c").and("tenant_id = ?");
            assertEquals("SELECT * FROM t WHERE note = $$'$$ -- c\n AND tenant_id = ?", b1.build());

            assertTrue(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("note = $tag$it's$tag$ -- c"));
            assertFalse(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("note = $$it's$$"));
            // "a$$" is a name: the quote after it opens a string that holds the "--".
            assertFalse(AbstractQueryBuilder.endsInsideLineCommentUnderAnyReading("x = a$$'$$ -- c"));
        }

        @Test
        void testTrailingLineCommentInFragmentDoesNotHideFollowingClauses() {
            // A fragment ending in a "--" line comment swallowed every clause rendered after it
            // (the WHERE filter, AND predicates, ORDER BY, LIMIT), silently changing the query.
            Builder b1 = DynamicQuery.builder();
            b1.select().append("*");
            b1.from().append("users u -- main table");
            b1.where().append("u.deleted = 0");
            assertEquals("SELECT * FROM users u -- main table\n WHERE u.deleted = 0", b1.build());

            Builder b2 = DynamicQuery.builder();
            b2.select().append("*");
            b2.from().append("users u").leftJoin("orders o", "u.id = o.user_id -- fk");
            b2.where().append("tenant_id = ? -- tenant filter").and("owner_id = ?");
            b2.orderBy().append("name -- primary sort");
            b2.limit(10);
            assertEquals("SELECT * FROM users u LEFT JOIN orders o ON u.id = o.user_id -- fk\n WHERE tenant_id = ? -- tenant filter\n AND owner_id = ?"
                    + " ORDER BY name -- primary sort\n LIMIT 10", b2.build());

            Builder b3 = DynamicQuery.builder();
            b3.select().append(Arrays.asList("id -- pk", "name")).append("email # mysql comment", "mail");
            b3.from().append("users");
            b3.union("SELECT id, name, email FROM archived -- archived");
            b3.orderBy().append("id");
            assertEquals(
                    "SELECT id -- pk\n, name, email # mysql comment\n AS mail FROM users UNION SELECT id, name, email FROM archived -- archived\n ORDER BY id",
                    b3.build());

            // Fragments without a trailing line comment (including "--" inside a literal or block comment) are unchanged.
            Builder b4 = DynamicQuery.builder();
            b4.select().append("*");
            b4.from().append("t");
            b4.where().append("a = '--x'").and("b = 1 /* -- */");
            b4.append("FOR UPDATE");
            assertEquals("SELECT * FROM t WHERE a = '--x' AND b = 1 /* -- */ FOR UPDATE", b4.build());
        }

        @Test
        void testTrailingLineCommentInFromAndSelectAliasFragmentsIsTerminated() {
            // Covers the table/alias, table-list, column-alias map and alias-side paths of the trailing line-comment fix.
            Builder b1 = DynamicQuery.builder();
            b1.select().append("*");
            b1.from().append("users -- t", "u -- alias");
            b1.where().append("x = 1");
            assertEquals("SELECT * FROM users -- t\n u -- alias\n WHERE x = 1", b1.build());

            Builder b2 = DynamicQuery.builder();
            b2.select().append("*");
            b2.from().append(Arrays.asList("a -- x", "b"));
            b2.where().append("x = 1");
            assertEquals("SELECT * FROM a -- x\n, b WHERE x = 1", b2.build());

            Builder b3 = DynamicQuery.builder();
            b3.select().append(Collections.singletonMap("a -- k", "x -- v"));
            b3.from().append("t");
            assertEquals("SELECT a -- k\n AS x -- v\n FROM t", b3.build());

            Builder b4 = DynamicQuery.builder();
            b4.select().append("a", "b -- alias");
            b4.from().append("t");
            assertEquals("SELECT a AS b -- alias\n FROM t", b4.build());
        }

        @Test
        void testTrailingLineCommentInJoinFragmentsIsTerminated() {
            // Covers the single-argument join methods (including CROSS and NATURAL JOIN) and both sides of the two-argument joins.
            final String[] expectedJoins = { "JOIN", "INNER JOIN", "LEFT JOIN", "RIGHT JOIN", "FULL JOIN", "CROSS JOIN", "NATURAL JOIN" };

            for (int i = 0; i < expectedJoins.length; i++) {
                Builder b = DynamicQuery.builder();
                b.select().append("*");
                DynamicQuery.FromClause from = b.from().append("t");

                switch (i) {
                    case 0 -> from.join("u -- j");
                    case 1 -> from.innerJoin("u -- j");
                    case 2 -> from.leftJoin("u -- j");
                    case 3 -> from.rightJoin("u -- j");
                    case 4 -> from.fullJoin("u -- j");
                    case 5 -> from.crossJoin("u -- j");
                    default -> from.naturalJoin("u -- j");
                }

                b.where().append("x = 1");
                assertEquals("SELECT * FROM t " + expectedJoins[i] + " u -- j\n WHERE x = 1", b.build());
            }

            Builder b1 = DynamicQuery.builder();
            b1.select().append("*");
            b1.from().append("t").join("u -- j", "t.id = u.id");
            b1.where().append("x = 1");
            assertEquals("SELECT * FROM t JOIN u -- j\n ON t.id = u.id WHERE x = 1", b1.build());

            Builder b2 = DynamicQuery.builder();
            b2.select().append("*");
            b2.from().append("t").innerJoin("u", "t.id = u.id -- on").rightJoin("v", "u.id = v.id -- on").fullJoin("w", "v.id = w.id -- on");
            b2.where().append("x = 1");
            assertEquals(
                    "SELECT * FROM t INNER JOIN u ON t.id = u.id -- on\n RIGHT JOIN v ON u.id = v.id -- on\n FULL JOIN w ON v.id = w.id -- on\n WHERE x = 1",
                    b2.build());
        }

        @Test
        void testTrailingLineCommentInGroupByHavingAndSetOperationFragmentsIsTerminated() {
            // Covers GROUP BY items, HAVING/WHERE and()/or() fragments and every set operation of the trailing line-comment fix.
            Builder b1 = DynamicQuery.builder();
            b1.select().append("g");
            b1.from().append("t");
            b1.groupBy().append("g -- grp").append("h");
            b1.having().append("COUNT(*) > 1");
            assertEquals("SELECT g FROM t GROUP BY g -- grp\n, h HAVING COUNT(*) > 1", b1.build());

            Builder b2 = DynamicQuery.builder();
            b2.select().append("g");
            b2.from().append("t");
            b2.groupBy().append(Arrays.asList("g -- grp", "h"));
            b2.orderBy().append("g");
            assertEquals("SELECT g FROM t GROUP BY g -- grp\n, h ORDER BY g", b2.build());

            Builder b3 = DynamicQuery.builder();
            b3.select().append("g");
            b3.from().append("t");
            b3.groupBy().append("g");
            b3.having().append("COUNT(*) > 1 -- c1").and("SUM(x) > 2 -- c2").or("MAX(x) > 3");
            b3.orderBy().append("g");
            assertEquals("SELECT g FROM t GROUP BY g HAVING COUNT(*) > 1 -- c1\n AND SUM(x) > 2 -- c2\n OR MAX(x) > 3 ORDER BY g", b3.build());

            Builder b4 = DynamicQuery.builder();
            b4.select().append("*");
            b4.from().append("t");
            b4.where().append("a = 1").and("b = 2 -- c2").or("c = 3 -- c3");
            b4.orderBy().append("a");
            assertEquals("SELECT * FROM t WHERE a = 1 AND b = 2 -- c2\n OR c = 3 -- c3\n ORDER BY a", b4.build());

            final String[] setOps = { "INTERSECT", "EXCEPT", "MINUS" };

            for (int i = 0; i < setOps.length; i++) {
                Builder b = DynamicQuery.builder();
                b.select().append("id");
                b.from().append("t1");

                switch (i) {
                    case 0 -> b.intersect("SELECT id FROM t2 -- s");
                    case 1 -> b.except("SELECT id FROM t2 -- s");
                    default -> b.minus("SELECT id FROM t2 -- s");
                }

                b.orderBy().append("id");
                assertEquals("SELECT id FROM t1 " + setOps[i] + " SELECT id FROM t2 -- s\n ORDER BY id", b.build());
            }

            Builder b5 = DynamicQuery.builder();
            b5.select().append("id");
            b5.from().append("t1");
            b5.unionAll("SELECT id FROM t2 -- s");
            b5.limit(3);
            assertEquals("SELECT id FROM t1 UNION ALL SELECT id FROM t2 -- s\n LIMIT 3", b5.build());
        }

        @Test
        void testTrailingLineCommentInAppendIfVariantsIsTerminated() {
            // Covers every appendIf/appendIfOrElse variant (both branches) of the trailing line-comment fix.
            Builder b1 = DynamicQuery.builder();
            b1.select().appendIf(true, "a -- c").appendIfOrElse(true, "b -- c", "z").appendIfOrElse(false, "z", "c -- c").append("d");
            b1.from().append("t");
            assertEquals("SELECT a -- c\n, b -- c\n, c -- c\n, d FROM t", b1.build());

            Builder b2 = DynamicQuery.builder();
            b2.select().append("*");
            b2.from().appendIf(true, "t -- c").appendIfOrElse(false, "z", "u -- c");
            b2.where().append("x = 1");
            assertEquals("SELECT * FROM t -- c\n, u -- c\n WHERE x = 1", b2.build());

            Builder b3 = DynamicQuery.builder();
            b3.select().append("*");
            b3.from().append("t");
            b3.where().appendIfOrElse(true, "a = 1 -- c", "z").appendIf(true, "AND b = 2 -- c").and("c = 3");
            assertEquals("SELECT * FROM t WHERE a = 1 -- c\n AND b = 2 -- c\n AND c = 3", b3.build());

            Builder b4 = DynamicQuery.builder();
            b4.select().append("g");
            b4.from().append("t");
            b4.groupBy().appendIf(true, "g -- c").appendIfOrElse(false, "z", "h -- c");
            b4.having().appendIfOrElse(false, "z", "COUNT(*) > 1 -- c").appendIf(true, "AND SUM(x) > 2 -- c");
            b4.orderBy().appendIf(true, "g -- c").appendIfOrElse(false, "z", "h -- c");
            b4.limit(2);
            assertEquals("SELECT g FROM t GROUP BY g -- c\n, h -- c\n HAVING COUNT(*) > 1 -- c\n AND SUM(x) > 2 -- c\n ORDER BY g -- c\n, h -- c\n LIMIT 2",
                    b4.build());

            Builder b5 = DynamicQuery.builder();
            b5.select().append("*");
            b5.from().append("t");
            b5.appendIf(true, "FOR UPDATE -- lock").appendIfOrElse(false, "z", "NOWAIT -- now").append("SKIP LOCKED");
            assertEquals("SELECT * FROM t FOR UPDATE -- lock\n NOWAIT -- now\n SKIP LOCKED", b5.build());
        }

        @Test
        void testTrailingLineCommentInPlaceholderPrefixAndPostfixIsTerminated() {
            // Covers the appendPlaceholders prefix/postfix path of the trailing line-comment fix (WHERE and HAVING).
            Builder b1 = DynamicQuery.builder();
            b1.select().append("*");
            b1.from().append("t");
            b1.where().append("id IN").appendPlaceholders(2, "( -- ids", ") -- end");
            b1.orderBy().append("id");
            assertEquals("SELECT * FROM t WHERE id IN( -- ids\n?, ?) -- end\n ORDER BY id", b1.build());

            Builder b2 = DynamicQuery.builder();
            b2.select().append("g");
            b2.from().append("t");
            b2.groupBy().append("g");
            b2.having().append("COUNT(*) IN").appendPlaceholders(2, "( -- n", ") -- end");
            b2.orderBy().append("g");
            assertEquals("SELECT g FROM t GROUP BY g HAVING COUNT(*) IN( -- n\n?, ?) -- end\n ORDER BY g", b2.build());
        }

        @Test
        void testTrailingLineCommentInRawTailsAndLineEndings() {
            // Covers raw tails, raw tail plus typed pagination, lone CR / LF / CRLF endings, and a query whose last fragment is a comment.
            Builder b1 = DynamicQuery.builder();
            b1.select().append("*");
            b1.from().append("t");
            b1.append("FOR UPDATE -- lock").append("NOWAIT");
            assertEquals("SELECT * FROM t FOR UPDATE -- lock\n NOWAIT", b1.build());

            // Typed pagination renders before the raw tail regardless of call order; the trailing comment still ends with a newline.
            Builder b2 = DynamicQuery.builder();
            b2.select().append("*");
            b2.from().append("t");
            b2.append("-- only");
            b2.limit(5);
            assertEquals("SELECT * FROM t LIMIT 5 -- only\n", b2.build());

            Builder b3 = DynamicQuery.builder();
            b3.select().append("*");
            b3.from().append("t");
            b3.orderBy().append("a -- c");
            b3.offsetRows(5).fetchNextRows(3);
            assertEquals("SELECT * FROM t ORDER BY a -- c\n OFFSET 5 ROWS FETCH NEXT 3 ROWS ONLY", b3.build());

            // A lone '\r' gets a '\n' (some lexers end a line comment only at '\n'); already-terminated comments are unchanged.
            Builder b4 = DynamicQuery.builder();
            b4.select().append("a -- c\r").append("b");
            b4.from().append("t -- c\r");
            b4.where().append("x = 1");
            assertEquals("SELECT a -- c\r\n, b FROM t -- c\r\n WHERE x = 1", b4.build());

            Builder b5 = DynamicQuery.builder();
            b5.select().append("*");
            b5.from().append("t -- c\n");
            b5.where().append("x = 1");
            assertEquals("SELECT * FROM t -- c\n WHERE x = 1", b5.build());

            Builder b6 = DynamicQuery.builder();
            b6.select().append("*");
            b6.from().append("t -- c\r\n");
            b6.where().append("x = 1");
            assertEquals("SELECT * FROM t -- c\r\n WHERE x = 1", b6.build());

            // A query whose last fragment ends in a line comment ends with the terminating newline; a block comment does not.
            Builder b7 = DynamicQuery.builder();
            b7.select().append("*");
            b7.from().append("t");
            b7.where().append("x = 1 -- c");
            assertEquals("SELECT * FROM t WHERE x = 1 -- c\n", b7.build());

            Builder b8 = DynamicQuery.builder();
            b8.select().append("*");
            b8.from().append("t");
            b8.where().append("x = 1 /* c */");
            assertEquals("SELECT * FROM t WHERE x = 1 /* c */", b8.build());
        }

        @Test
        void testUnterminatedBlockCommentInFromTableFragmentsIsRejected() {
            // From().append("t /* x") rendered "SELECT * FROM t /* x WHERE x = 1", the WHERE inside an open block
            // comment (the query builder's from(...) already rejected it); the same held for an alias, a collection element and
            // the appendIf / appendIfOrElse text.
            assertFromFragmentRejected("table must not contain an unterminated block comment: u /* x", from -> from.append("u /* x"));
            assertFromFragmentRejected("table must not contain an unterminated block comment: u --/*", from -> from.append("u --/*"));
            assertFromFragmentRejected("table must not contain an unterminated block comment: u /* a /* b */", from -> from.append("u /* a /* b */"));

            assertFromFragmentRejected("table must not contain an unterminated block comment: u /* x", from -> from.append("u /* x", "a"));
            assertFromFragmentRejected("alias must not contain an unterminated block comment: a /* x", from -> from.append("u", "a /* x"));
            // table is checked before alias, and both blank checks still run before either comment check.
            assertFromFragmentRejected("table must not contain an unterminated block comment: u /* x", from -> from.append("u /* x", "a /* y"));
            assertFromFragmentRejected("alias must not be null, empty, or blank", from -> from.append("u /* x", " "));

            assertFromFragmentRejected("Element in tables must not contain an unterminated block comment: v /* x",
                    from -> from.append(Arrays.asList("u", "v /* x")));
            assertFromFragmentRejected("Element in tables must not be null, empty, or blank", from -> from.append(Arrays.asList("u /* x", " ")));

            assertFromFragmentRejected("textToAppend must not contain an unterminated block comment: u /* x", from -> from.appendIf(true, "u /* x"));
            assertFromFragmentRejected("textToAppend must not be null, empty, or blank", from -> from.appendIf(true, " "));

            // Both alternatives are validated whichever one is appended, as the blank checks already are.
            assertFromFragmentRejected("textToAppendWhenTrue must not contain an unterminated block comment: u /* x",
                    from -> from.appendIfOrElse(false, "u /* x", "v"));
            assertFromFragmentRejected("textToAppendWhenFalse must not contain an unterminated block comment: v /* x",
                    from -> from.appendIfOrElse(true, "u", "v /* x"));
            assertFromFragmentRejected("textToAppendWhenFalse must not be null, empty, or blank", from -> from.appendIfOrElse(true, "u /* x", " "));

            // A false appendIf neither validates nor appends.
            assertEquals("SELECT * FROM t WHERE x = 1", fromWithWhere(from -> from.appendIf(false, "u /* x").append("t")));

            // Terminated comments, and a "/*" inside a line comment, are kept verbatim.
            assertEquals("SELECT * FROM t /* c */ WHERE x = 1", fromWithWhere(from -> from.append("t /* c */")));
            assertEquals("SELECT * FROM t -- /* x\n WHERE x = 1", fromWithWhere(from -> from.append("t -- /* x")));
            assertEquals("SELECT * FROM t /* c */ a /* d */ WHERE x = 1", fromWithWhere(from -> from.append("t /* c */", "a /* d */")));
            assertEquals("SELECT * FROM t, u /* c */ WHERE x = 1", fromWithWhere(from -> from.append(Arrays.asList("t", "u /* c */"))));
            assertEquals("SELECT * FROM t /* c */ WHERE x = 1", fromWithWhere(from -> from.appendIf(true, "t /* c */")));
            assertEquals("SELECT * FROM u /* d */ WHERE x = 1", fromWithWhere(from -> from.appendIfOrElse(false, "t /* c */", "u /* d */")));
        }

        @Test
        void testUnterminatedBlockCommentInSingleArgumentJoinFragmentsIsRejected() {
            // "u /* x" rendered "FROM t NATURAL JOIN u /* x WHERE x = 1", the WHERE inside an open block comment.
            for (int i = 0; i < SINGLE_ARG_JOINS.length; i++) {
                final int method = i;
                final Builder b = DynamicQuery.builder();
                b.select().append("*");
                final DynamicQuery.FromClause from = b.from().append("t");

                assertEquals("joinExpr must not contain an unterminated block comment: u /* x",
                        assertThrows(IllegalArgumentException.class, () -> singleArgJoin(from, method, "u /* x")).getMessage(), SINGLE_ARG_JOINS[i]);
                // MySQL reads "--/*" as two minus signs and an open comment; a nested opener stays open in PostgreSQL/SQL Server.
                assertThrows(IllegalArgumentException.class, () -> singleArgJoin(from, method, "u --/*"), SINGLE_ARG_JOINS[i]);
                assertThrows(IllegalArgumentException.class, () -> singleArgJoin(from, method, "u /* a /* b */"), SINGLE_ARG_JOINS[i]);
                // Blank text keeps its own message.
                assertEquals("joinExpr must not be null, empty, or blank",
                        assertThrows(IllegalArgumentException.class, () -> singleArgJoin(from, method, " ")).getMessage(), SINGLE_ARG_JOINS[i]);

                // The rejections left the buffer untouched; a terminated comment is kept verbatim.
                singleArgJoin(from, method, "u /* x */");
                b.where().append("x = 1");
                assertEquals("SELECT * FROM t " + SINGLE_ARG_JOINS[i] + " u /* x */ WHERE x = 1", b.build(), SINGLE_ARG_JOINS[i]);
            }

            final Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t").join("u -- /* x");
            b.where().append("x = 1");
            assertEquals("SELECT * FROM t JOIN u -- /* x\n WHERE x = 1", b.build());
        }

        @Test
        void testUnterminatedBlockCommentInTwoArgumentJoinFragmentsIsRejected() {
            // "u /* x" rendered "FROM t LEFT JOIN u /* x ON t.id = u.id WHERE x = 1", and an open comment in the ON
            // expression swallowed the WHERE in the same way.
            for (int i = 0; i < 5; i++) {
                final int method = i;
                final Builder b = DynamicQuery.builder();
                b.select().append("*");
                final DynamicQuery.FromClause from = b.from().append("t");

                assertEquals("joinExpr must not contain an unterminated block comment: u /* x",
                        assertThrows(IllegalArgumentException.class, () -> twoArgJoin(from, method, "u /* x", "t.id = u.id")).getMessage(),
                        SINGLE_ARG_JOINS[i]);
                assertEquals("expr must not contain an unterminated block comment: t.id = u.id /* x",
                        assertThrows(IllegalArgumentException.class, () -> twoArgJoin(from, method, "u", "t.id = u.id /* x")).getMessage(),
                        SINGLE_ARG_JOINS[i]);
                assertThrows(IllegalArgumentException.class, () -> twoArgJoin(from, method, "u --/*", "t.id = u.id"), SINGLE_ARG_JOINS[i]);
                assertThrows(IllegalArgumentException.class, () -> twoArgJoin(from, method, "u", "t.id = u.id --/*"), SINGLE_ARG_JOINS[i]);
                // joinExpr is checked before expr, and both blank checks still run before either comment check.
                assertEquals("joinExpr must not contain an unterminated block comment: u /* x",
                        assertThrows(IllegalArgumentException.class, () -> twoArgJoin(from, method, "u /* x", "t.id /* y")).getMessage(), SINGLE_ARG_JOINS[i]);
                assertEquals("expr must not be null, empty, or blank",
                        assertThrows(IllegalArgumentException.class, () -> twoArgJoin(from, method, "u /* x", " ")).getMessage(), SINGLE_ARG_JOINS[i]);
                assertEquals("joinExpr must not be null, empty, or blank",
                        assertThrows(IllegalArgumentException.class, () -> twoArgJoin(from, method, null, "t.id /* y")).getMessage(), SINGLE_ARG_JOINS[i]);

                // The rejections left the buffer untouched; terminated comments are kept verbatim.
                twoArgJoin(from, method, "u /* h */", "t.id = u.id /* c */");
                b.where().append("x = 1");
                assertEquals("SELECT * FROM t " + SINGLE_ARG_JOINS[i] + " u /* h */ ON t.id = u.id /* c */ WHERE x = 1", b.build(), SINGLE_ARG_JOINS[i]);
            }
        }

        @Test
        void testFragmentEndingInLineCommentUnderAnyReadingGetsLineFeed() {
            // "--" comment: the following clause lands on a new line.
            final Builder b1 = DynamicQuery.builder();
            b1.select().append("a -- c");
            b1.from().append("t");
            b1.where().append("x = 1");
            assertEquals("SELECT a -- c\n FROM t WHERE x = 1", b1.build());

            // "#" comments (MySQL reading) still count, so the guard can never be tightened to indexOf("--").
            final Builder b2 = DynamicQuery.builder();
            b2.select().append("a");
            b2.from().append("#tmp");
            b2.where().append("a ## b").and("c = 1");
            assertEquals("SELECT a FROM #tmp\n WHERE a ## b\n AND c = 1", b2.build());
        }

        @Test
        void testFragmentsWithoutExposedLineCommentsStayVerbatim() {
            // Fragments that cannot contain a line comment are appended verbatim with no trailing '\n'.
            final Builder b1 = DynamicQuery.builder();
            b1.select().append("a");
            b1.from().append("t");
            b1.where().append("x = 'y'").and("z IN (?, ?)");
            b1.orderBy().append("a");
            assertEquals("SELECT a FROM t WHERE x = 'y' AND z IN (?, ?) ORDER BY a", b1.build());

            // A '-' or '#' inside a string literal still runs the scanner, which (correctly) does not terminate.
            final Builder b2 = DynamicQuery.builder();
            b2.select().append("a");
            b2.from().append("t");
            b2.where().append("x = '--'").and("y = '#'").and("z = 1 - 2");
            b2.orderBy().append("a");
            assertEquals("SELECT a FROM t WHERE x = '--' AND y = '#' AND z = 1 - 2 ORDER BY a", b2.build());

            final Builder b3 = DynamicQuery.builder();
            b3.select().append("'https://example.org'").append("a / b /* // note */");
            b3.from().append("t");
            assertEquals("SELECT 'https://example.org', a / b /* // note */ FROM t", b3.build());
        }

        @Test
        void testH2LineCommentsCannotHidePredicatesOrPlaceholders() {
            final Builder query = DynamicQuery.builder();
            query.select().append("a // column");
            query.from().append("t // source");
            query.where().append("a = 1 // predicate").and("tenant IN (").appendPlaceholders(2, "// ids", ") // end");
            query.limit(1);
            assertEquals("SELECT a // column\n FROM t // source\n WHERE a = 1 // predicate\n AND tenant IN (// ids\n?, ?) // end\n LIMIT 1", query.build());

            final Builder split = DynamicQuery.builder();
            split.where().append("x = 1 /").appendPlaceholders(1, "/ note", "").and("y = 2");
            assertEquals("WHERE x = 1 // note\n? AND y = 2", split.build());

            final Builder nested = DynamicQuery.builder();
            nested.where().append("x = 1 /* /* */ '-- */ -- c'").and("tenant = 1");
            assertEquals("WHERE x = 1 /* /* */ '-- */ -- c'\n AND tenant = 1", nested.build());
        }

        // After a closed dollar quote, a fragment that closes a quote an earlier one opened still gets its line feed.
        @Test
        void testLineCommentGuardAfterClosedDollarQuote() {
            final Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.where().append("body = $$x$$").and("x = 'a").and("' -- c").and("tenant = 1");
            assertEquals("SELECT * FROM t WHERE body = $$x$$ AND x = 'a AND ' -- c\n AND tenant = 1", b.build());

            // The quoted '$a$' does not close the real opener.
            final Builder tagged = DynamicQuery.builder();
            tagged.select().append("*");
            tagged.from().append("t");
            tagged.where().append("body = $$x$$").and("note = '$a$'").and("body = $a$ x").and("' $a$ -- c '");
            tagged.limit(10);
            assertEquals("SELECT * FROM t WHERE body = $$x$$ AND note = '$a$' AND body = $a$ x AND ' $a$ -- c '\n LIMIT 10", tagged.build());
        }

        @Test
        void testTrailingLineCommentDoesNotDependOnLaterOracleQuote() {
            // Oracle reads e'\' as the name e and the closed string '\', so "-- c" is a comment there. The q'...' that
            // activates that reading arrives only in a later fragment or clause; the line feed must not depend on it.
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.where().append("x = e'\\' -- c").and("y = q'[a]'");
            b.limit(5);
            assertEquals("SELECT * FROM t WHERE x = e'\\' -- c\n AND y = q'[a]' LIMIT 5", b.build());

            b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.where().append("x = e'\\' -- c");
            b.orderBy().append("q'[a]'");
            b.limit(5);
            assertEquals("SELECT * FROM t WHERE x = e'\\' -- c\n ORDER BY q'[a]' LIMIT 5", b.build());
        }

        @Test
        void testTrailingLineCommentDoesNotDependOnLaterTripleQuoteOrByteString() {
            // BigQuery: a backslash escapes a backtick, so "`--" closes the backtick name and starts a comment.
            Builder b = DynamicQuery.builder();
            b.select().append("`", "\\`");
            b.where().and("`--");
            b.where().and("'''");
            b.append("c");
            assertEquals("SELECT ` AS \\` WHERE `--\n AND ''' c", b.build());

            // BigQuery: "#" opens a comment and so does a compact "--+" (MySQL reads that one as arithmetic).
            b = DynamicQuery.builder();
            b.select().append("c");
            b.orderBy().append("'''");
            b.having().and("''e'");
            b.having().appendPlaceholders(1, "", "#'");
            b.having().and("'");
            b.union("'--+");
            b.where().and("'");
            assertEquals("SELECT c WHERE ' HAVING ''e'?#'\n AND ' UNION '--+\n ORDER BY '''", b.build());

            // CockroachDB (activated by a later b'...' with a backslash) ends "--" only at '\n' and reads '#' as text.
            b = DynamicQuery.builder();
            b.select().append("c");
            b.where().and("#'");
            b.where().and("'--\r");
            b.where().and("\\'B'");
            b.groupBy().append("'");
            assertEquals("SELECT c WHERE #'\n AND '--\r\n AND \\'B' GROUP BY '", b.build());
        }

        @Test
        void testLeadingHashFragmentIsAlsoReadAsComment() {
            // A leading '#' is a comment after WHERE or AND. Checked on its own, the fragment lacks that keyword.
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.where().append("a = 1").and("#x'\n//");
            b.limit(5);
            final String split = b.build();

            b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.where().append("a = 1 AND #x'\n//");
            b.limit(5);
            assertEquals(b.build(), split);
            assertEquals("SELECT * FROM t WHERE a = 1 AND #x'\n//\n LIMIT 5", split);

            b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.union("#e'\n//");
            b.limit(5);
            assertEquals("SELECT * FROM t UNION #e'\n//\n LIMIT 5", b.build());

            // "?#" is PostgreSQL's operator, so a postfix starting with '#' continues the placeholder: the quote after it opens a
            // string there (with backslash escapes), and the later "'#" closes it and opens a MySQL hash comment.
            b = DynamicQuery.builder();
            b.select().append("c");
            b.where().or("|");
            b.where().appendPlaceholders(1, "", "#'\\'");
            b.groupBy().append("'#");
            b.append("=");
            assertEquals("SELECT c WHERE |?#'\\'\n GROUP BY '#\n =", b.build());
        }

        @Test
        void testMayEndInsideOpenRegionWithMyBatisHashCommentReadings() {
            // Backslash escape inside single/double quotes vs backtick under hash-comment MyBatis reading.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("#{a}\n'\\'"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("#{a}\n\"\\\""));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("#{a}\n`\\`"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n`x`"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n\"x\""));

            // CR-only line endings (no LF) exercise the crEndsLine=true passes and the 4th (true, true) check.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("#{a} '\r'"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("#{a}\r'\\'"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\r'ok'"));

            // Dash comments (space, CR, DEL, compact, EOF) and closed block comments under hash-comment reading.
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n-- note\n'ok'"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\r-- note\r'ok'"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n--\u007Fnote\n'ok'"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n--x\n'ok'"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n'ok' - 1"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n'ok'-"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n'ok' --"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n/* ok */ 'x'"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n'x' / 2"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("#{a}\n'x'/"));
        }

        @Test
        void testMayEndInsideBracketAndDollarQuoteCommentBranches() {
            // mayEndInsideBracket: "//" without region openers (with and without LF) and single '/'.
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("[a] = 1 // comment"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("a // comment\n[b] = 1"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("a // comment\n[b"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("[a] / 2"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("[a] /"));

            // mayEndInsideDollarQuote: '-', "//", '/' and '#' line endings.
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("$$ok$$ -"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("$$ok$$ - 1"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("$$ok$$ // note\n"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("$$ok$$ / 2"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("$$ok$$ # 'open\n"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("$$ok$$ # plain\r"));
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("$$ok$$ # plain\rx"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("$$ok$$ # plain\r\n"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("$$ok$$ # plain\n"));
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("$$ok$$ # plain"));
        }

        @Test
        void testQuotedCommentMarkerEdgeCasesAndPunctuation() {
            final List<String> fragments = List.of("c = '-- '", "c='-- '", "c:'-- '", "c IN ('#aa', '#bb')", "c IN ('-- ', '-- ')", "c = '#aa' AND d='#bb'",
                    "c IN ('#aa', ''", "c IN ('#aa', 'bb')", "c IN ('#aa', '# ')", "c = 'a--x-", "c = 'a--", "c = 'a-b--c'", "\"col\" = '-- '", "`col` = '-- '",
                    "c = '-- \"x\"'", "c = '-- `x`'", "\"\" = '-- '", "c = '-- ' AND \"col", "\"col \" = '-- '", "a\"col\" = '-- '", "\"col\"a = '-- '",
                    "c = '-- ' AND \"col\"", "(\"col\") = '-- '", "'-- '\"col\"", "\"col\"\" = '-- '", "\"col\"` = '-- '", "a@!~^|<>;:.?,() = '-- &%+'",
                    "a & b = '-- '", "a % b = '-- '", "a + b = '-- '", "a * b = '-- '", "b = 'c # d'");

            for (final String frag : fragments) {
                final Builder b = DynamicQuery.builder();
                b.where().append("a = 'open").and(frag);
                assertEquals("WHERE a = 'open AND " + frag + "\n", b.build(), frag);
            }

            // Glued fragment after open quote (before != ' ') bypasses quotedCommentMarker.
            final Builder glued = DynamicQuery.builder();
            glued.where().append("a = 'open").appendPlaceholders(1, "'--'", "");
            assertEquals("WHERE a = 'open'--'\n?", glued.build());
        }
    }

    @Nested
    class FragmentScanComplexity {

        @Test
        void testMyBatisMarkerPrefilterStaysLinear() {
            // Each "#{" used to scan forward to the same final '}': "#{".repeat(16_000) + "}" took about a second to build.
            // With that '}' MyBatis would bind the whole run as one marker, so the fragment is now rejected (as fast).
            final String unclosed = "#{".repeat(100_000);
            final String openers = unclosed + "}";
            final String markers = "#{a}".repeat(100_000);

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().where().append("x = " + openers));

                final Builder open = DynamicQuery.builder();
                open.select().append("a");
                open.from().append("t");
                open.where().append("x = " + unclosed).and("y = 2");
                assertTrue(open.build().endsWith("#{\n AND y = 2"));

                final Builder closed = DynamicQuery.builder();
                closed.select().append("a");
                closed.from().append("t");
                closed.where().append("x = " + markers).and("y = 2");
                assertTrue(closed.build().endsWith("#{a} AND y = 2"));
            });
        }

        @Test
        void testWideProjectionDoesNotRescanEarlierFragments() {
            // The cross-fragment line-comment check used to rescan the whole clause for every fragment: 20,000 plain columns took
            // about 1.3 s and 50,000 about 8 s, and quoted MyBatis expressions grew the same way. The clause is now rescanned only
            // while an earlier fragment may have left a quote or block comment open.
            final List<String> columns = new ArrayList<>(50_000);

            for (int i = 0; i < 50_000; i++) {
                columns.add(i % 3 == 0 ? "col" + i : i % 3 == 1 ? "COALESCE(#{x" + i + "}, 'unknown') AS c" + i : "t.col_" + i + " AS c" + i);
            }

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                final Builder wide = DynamicQuery.builder();
                wide.select().append(columns);
                wide.from().append("t");
                final String sql = wide.build();
                assertTrue(sql.startsWith("SELECT col0, COALESCE(#{x1}, 'unknown') AS c1, t.col_2 AS c2, col3, "), sql.substring(0, 80));
                assertTrue(sql.endsWith("COALESCE(#{x49999}, 'unknown') AS c49999 FROM t"));
            });

            // A '-' that completes "--" with the previous fragment's trailing '-' still gets its line feed.
            final Builder straddle = DynamicQuery.builder();
            straddle.select().append("*");
            straddle.from().append("t");
            straddle.where().append("x = 1 -").appendPlaceholders(1, "- ", "").and("tenant = 1");
            assertEquals("SELECT * FROM t WHERE x = 1 -- \n? AND tenant = 1", straddle.build());

            // A quote left open stays open across a fragment without one, and the fragment that closes it exposes the comment.
            final Builder spanning = DynamicQuery.builder();
            spanning.select().append("*");
            spanning.from().append("t");
            spanning.where().append("x = 'a").and("b").and("c' -- note").and("y = 1");
            assertEquals("SELECT * FROM t WHERE x = 'a AND b AND c' -- note\n AND y = 1", spanning.build());
        }

        // A reading that never closes again (MySQL reads '\', '/' as one string, leaving the last quote open) used to
        // rescan the whole clause for every later quoted fragment; the rescans now wait until the clause has doubled.
        @Test
        void testWideProjectionAfterBackslashLiteralDoesNotRescanEarlierFragments() {
            final List<String> columns = new ArrayList<>(50_001);
            columns.add("REPLACE(path, '\\', '/') AS p");

            for (int i = 0; i < 50_000; i++) {
                columns.add(i % 3 == 0 ? "col" + i : i % 3 == 1 ? "COALESCE(#{x" + i + "}, 'unknown') AS c" + i : "t.col_" + i + " AS c" + i);
            }

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                final Builder wide = DynamicQuery.builder();
                wide.select().append(columns);
                wide.from().append("t");
                final String sql = wide.build();
                assertTrue(sql.startsWith("SELECT REPLACE(path, '\\', '/') AS p, col0, COALESCE(#{x1}, 'unknown') AS c1, "), sql.substring(0, 80));
                assertTrue(sql.endsWith("COALESCE(#{x49999}, 'unknown') AS c49999 FROM t"));
            });

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                final Builder escaped = DynamicQuery.builder();
                escaped.select().append("*");
                escaped.from().append("t");
                final DynamicQuery.WhereClause where = escaped.where().append("name LIKE 'a!%' ESCAPE '\\'");

                for (int i = 0; i < 50_000; i++) {
                    where.or("name = 'v" + i + "'");
                }

                final String sql = escaped.build();
                assertTrue(sql.startsWith("SELECT * FROM t WHERE name LIKE 'a!%' ESCAPE '\\' OR name = 'v0' OR "), sql.substring(0, 80));
                assertTrue(sql.endsWith(" OR name = 'v49999'"));
            });

            // The state stays open while rescans wait, so a fragment that exposes a comment still gets its line feed.
            final Builder exposed = DynamicQuery.builder();
            exposed.select().append("*");
            exposed.from().append("t");
            exposed.where().append("name LIKE 'a!%' ESCAPE '\\'").or("note = 'x'").or("x = 'a").and("' -- c").and("tenant = 1");
            assertEquals("SELECT * FROM t WHERE name LIKE 'a!%' ESCAPE '\\' OR note = 'x' OR x = 'a AND ' -- c\n AND tenant = 1", exposed.build());
        }

        // Once the FROM clause held a "/*" comment, every join rescanned the whole clause for an unterminated one.
        @Test
        void testFromWithBlockCommentDoesNotRescanOnEveryJoin() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                final Builder b = DynamicQuery.builder();
                b.select().append("*");
                final DynamicQuery.FromClause from = b.from().append("t /* main table */");

                for (int i = 0; i < 20_000; i++) {
                    from.join("u" + i, "u" + i + ".id = t.id");
                }

                final String sql = b.build();
                assertTrue(sql.startsWith("SELECT * FROM t /* main table */ JOIN u0 ON u0.id = t.id JOIN u1 ON "), sql.substring(0, 80));
                assertTrue(sql.endsWith(" JOIN u19999 ON u19999.id = t.id"));
            });
        }

        @Test
        void testRepeatedHashLiteralsAfterOpenQuoteBuildInLinearTime() {
            // After ESCAPE '\' the MySQL reading keeps a quote open. Each '#FF0000' literal used to copy and rescan the whole buffer.
            final int count = 20_000;
            final String sql = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                final Builder b = DynamicQuery.builder();
                b.select().append("*");
                b.from().append("t");
                b.where().append("name LIKE 'a\\_%' ESCAPE '\\'");

                for (int i = 0; i < count; i++) {
                    b.where().and(i % 2 == 0 ? "color = '#FF0000'" : "color <> '#FF0000;a@b!'");
                }

                b.limit(5);
                return b.build();
            });

            // Only the first repetition needs a line feed: in the MySQL reading its "#FF0000'" is a comment.
            assertEquals(1, sql.chars().filter(ch -> ch == '\n').count());
            assertTrue(sql.endsWith(" AND color <> '#FF0000;a@b!' LIMIT 5"), sql.substring(sql.length() - 80));

            // A different marker inside the literal still gets its full check and line feed.
            final Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.where().append("name LIKE 'a\\_%' ESCAPE '\\'");
            b.where().and("color = '#FF0000'");
            b.where().and("color = '#FF0000'");
            b.where().and("c = '#AB -- c'");
            b.where().and("color = '#FF0000'");
            b.limit(5);
            assertEquals("SELECT * FROM t WHERE name LIKE 'a\\_%' ESCAPE '\\' AND color = '#FF0000'\n AND color = '#FF0000' AND c = '#AB -- c'\n"
                    + " AND color = '#FF0000' LIMIT 5", b.build());
        }

        @Test
        void testMultipleHashLiteralsPerFragmentAfterOpenQuote() {
            final int count = 10_000;
            for (final boolean merge : new boolean[] { false, true }) {
                final String sql = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                    final Builder b = DynamicQuery.builder();
                    b.select().append("*");
                    b.from().append(merge ? "t2 AS [Owner's]" : "t");
                    if (!merge) {
                        b.where().append("name LIKE 'a\\_%' ESCAPE '\\'");
                    }
                    for (int i = 0; i < count; i++) {
                        b.where().and("c = '#1' AND d = '#2'");
                    }
                    b.where().and("active = 1");
                    return b.build();
                });
                assertEquals(count * 2, sql.chars().filter(ch -> ch == '#').count());
                assertTrue(sql.endsWith(" AND c = '#1' AND d = '#2' AND active = 1"));
                assertEquals(1, sql.chars().filter(ch -> ch == '\n').count());
            }
        }

        @Test
        void testRepeatedHashLiteralsAfterOpenBracketMergeInLinearTime() {
            // [Owner's] leaves a quote open under the readings without bracket identifiers; every WHERE boundary used to rescan.
            final int count = 20_000;
            final String sql = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
                final Builder b = DynamicQuery.builder();
                b.select().append("*");
                b.from().append("t2 AS [Owner's]");

                for (int i = 0; i < count; i++) {
                    b.where().and("color = '#FF0000'");
                }

                return b.build();
            });

            assertTrue(sql.endsWith(" AND color = '#FF0000'"), sql.substring(sql.length() - 40));
        }

        @Test
        void testQuotedIdentifierAndListLiteralsAfterNeverClosingQuoteBuildExactlyInLinearTime() {
            // After a quote that some reading never closes, repeated predicates such as "color" = '#FF0000' and
            // color IN ('#FF0000', '#00FF00') are checked without re-reading the whole clause for each one, like
            // t.color = '#FF0000': N = 4000 builds within the timeout and renders exactly as the full checks decide.
            final int count = 4000;
            for (final String fragment : List.of("color IN ('#FF0000', '#00FF00')", "\"color\" = '#FF0000'", "`color` = '#FF0000'", "t.\"color\" = '#a'")) {
                for (final String first : NEVER_CLOSING_OPENERS) {
                    buildWhereWithOrFragments(first, fragment, 20); // warm up outside the timed section

                    final String sql = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> buildWhereWithOrFragments(first, fragment, count),
                            first + " / " + fragment);

                    assertEquals(expectedOrFragments("SELECT * FROM t WHERE " + first, fragment, count), sql, first + " / " + fragment);
                }
            }
        }

        @Test
        void testOtherQuotedFragmentsAfterNeverClosingQuoteBuildInLinearTime() {
            // Shapes no repetition rule covers: beyond EXACT_COMMENT_SCAN_LENGTH the whole-clause checks are spaced
            // geometrically and a fragment in between gets a fail-closed line feed, so only line feeds are added.
            final int count = 4000;
            for (final String fragment : List.of("c = 'a#b'", "c LIKE '%#%'", "c = 'x--y' AND d = 1")) {
                for (final String first : NEVER_CLOSING_OPENERS) {
                    buildWhereWithOrFragments(first, fragment, 20);

                    final String sql = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> buildWhereWithOrFragments(first, fragment, count),
                            first + " / " + fragment);

                    final String exact = expectedOrFragments("SELECT * FROM t WHERE " + first, fragment, count);
                    assertEquals(exact.replace("\n", ""), sql.replace("\n", ""), first + " / " + fragment);
                    // The exact head is kept below the threshold.
                    final int exactPrefix = DynamicQuery.EXACT_COMMENT_SCAN_LENGTH - 100;
                    assertEquals(exact.substring(0, exactPrefix), sql.substring(0, exactPrefix), first + " / " + fragment);
                }
            }
        }

        @Test
        void testShortClausesAfterNeverClosingQuoteRenderExactly() {
            // Below EXACT_COMMENT_SCAN_LENGTH every boundary still gets the exact whole-buffer check: no extra line feed.
            for (final String fragment : List.of("c = 'a#b'", "c LIKE '%#%'", "color IN ('#FF0000', '#00FF00')", "\"color\" = '#FF0000'")) {
                for (final String first : NEVER_CLOSING_OPENERS) {
                    final String head = "SELECT * FROM t WHERE " + first;
                    final int count = (DynamicQuery.EXACT_COMMENT_SCAN_LENGTH - head.length()) / (fragment.length() + 4) - 1;
                    final String sql = buildWhereWithOrFragments(first, fragment, count);

                    assertTrue(sql.length() < DynamicQuery.EXACT_COMMENT_SCAN_LENGTH, sql.length() + "");
                    assertEquals(expectedOrFragments(head, fragment, count), sql, first + " / " + fragment);
                }
            }

            // A quote a fragment closes still exposes its comment, which gets the line feed.
            final Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.where().append("x = 'a").and("' -- trailing").and("y = 1");
            assertTrue(b.build().contains("-- trailing\n AND y = 1"));
        }

        @Test
        void testMergeAfterNeverClosingSelectQuoteBuildsInLinearTime() {
            // build() replays the WHERE boundaries after a SELECT that a reading never closes; the replays must not re-read
            // the merged statement each time, so N = 4000 builds within the timeout.
            final int count = 4000;
            for (final String fragment : List.of("color IN ('#FF0000', '#00FF00')", "\"color\" = '#FF0000'", "c = 'a#b'")) {
                final IntFunction<Builder> builder = n -> {
                    final Builder b = DynamicQuery.builder();
                    final DynamicQuery.WhereClause where = b.where();
                    where.append("x = 1");
                    for (int i = 0; i < n; i++) {
                        where.or(fragment);
                    }
                    b.select().append("'O\\'Brien' AS n");
                    return b;
                };
                builder.apply(20).build();

                final Builder b = builder.apply(count);
                final String sql = assertTimeoutPreemptively(Duration.ofSeconds(5), b::build, fragment);

                final String exact = expectedOrFragments("SELECT 'O\\'Brien' AS n WHERE x = 1", fragment, count);
                if (fragment.startsWith("c = ")) {
                    assertEquals(exact.replace("\n", ""), sql.replace("\n", ""), fragment);
                } else {
                    assertEquals(exact, sql, fragment);
                }

                final Builder small = builder.apply(100);
                assertEquals(expectedOrFragments("SELECT 'O\\'Brien' AS n WHERE x = 1", fragment, 100), small.build(), fragment);
            }
        }
    }

    @Nested
    class MyBatisMarkers {

        // After MyBatis replaces #{b} with '?', MySQL reads "# '" as a comment and "/* '" as an open block comment that would
        // swallow the tenant filter up to the "*/" in ORDER BY.
        @Test
        void testWhereRejectsBlockCommentOpenedAfterMyBatisSubstitution() {
            for (final String fragment : List.of("a = 1 # '\n AND b = #{b} /* '", "a = 1 /* x #{b,jdbcTypeName=*/} ")) {
                final Builder b = DynamicQuery.builder();
                b.select().append("a");
                b.from().append("t");
                assertThrows(IllegalArgumentException.class, () -> b.where().append(fragment), fragment);
            }
        }

        // MyBatis sends "a = #{b,jdbcTypeName='} AND c = 1 -- '" as "a = ? AND c = 1 -- '": the comment would swallow the tenant
        // filter, while every reading of the fragment as written took "'} AND c = 1 -- '" for a closed string (no line feed).
        @Test
        void testWhereRejectsMyBatisMarkerHidingLineCommentOrQuote() {
            for (final String fragment : List.of("a = #{b,jdbcTypeName='} AND c = 1 -- '", "a = #{b,jdbcTypeName='} AND c = 1 # '",
                    "a = #{b,jdbcTypeName='} AND c = '", "a = #{b,jdbcTypeName=\"} AND c = 1 -- \"", "a = #{a-- b} '\n' -- c", "a = 1 -- n #{a,\n b}",
                    "a = 1 \\#{a}")) {
                final Builder b = DynamicQuery.builder();
                b.select().append("a");
                b.from().append("t");
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> b.where().append(fragment), fragment);
                assertTrue(e.getMessage().contains("MyBatis #{...} marker"), e.getMessage());

                final Builder or = DynamicQuery.builder();
                assertThrows(IllegalArgumentException.class, () -> or.where().or(fragment), fragment);
            }

            // A marker formed across two fragments is caught when the statement is assembled.
            final Builder split = DynamicQuery.builder();
            split.select().append("a");
            split.from().append("t");
            split.where().append("a = #{b,jdbcTypeName=").append("'} AND c = 1 -- '");
            split.where().and("tenant_id = 7");
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, split::build);
            assertTrue(e.getMessage().startsWith("The assembled SQL must not contain a MyBatis #{...} marker"), e.getMessage());

            // Real markers and OGNL index keys are accepted, and a real trailing comment still gets its line feed.
            final Builder ok = DynamicQuery.builder();
            ok.select().append("a");
            ok.from().append("t");
            ok.where().append("a = #{b,jdbcTypeName=FOO} AND m = #{map['k']} -- x");
            ok.where().and("tenant_id = 7");
            assertEquals("SELECT a FROM t WHERE a = #{b,jdbcTypeName=FOO} AND m = #{map['k']} -- x\n AND tenant_id = 7", ok.build());

            // Backtick names and $1 before the marker leave no quote open.
            final Builder quoted = DynamicQuery.builder();
            quoted.select().append("`id`");
            quoted.from().append("t");
            quoted.where().append("tag = $1 AND m = #{map['k']}");
            assertEquals("SELECT `id` FROM t WHERE tag = $1 AND m = #{map['k']}", quoted.build());
        }

        // A lone '\r' ends no MySQL/SQLite line comment, so "-- c\r AND b = #{x,\n ...}" is one comment once MyBatis drops
        // the marker and its '\n'. PostgreSQL array markers and nested-class type handlers stay accepted.
        @Test
        void testWhereReadsMyBatisMarkerLineCommentBackToLineFeed() {
            for (final String fragment : List.of("a = 1 -- c\r AND b = #{x,\n jdbcType=VARCHAR}", "a = 1 # c\r AND b = #{x,\n jdbcType=VARCHAR}",
                    "a = #{x,\r jdbcType=VARCHAR}")) {
                final Builder b = DynamicQuery.builder();
                b.select().append("a");
                b.from().append("t");
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> b.where().append(fragment), fragment);
                assertTrue(e.getMessage().contains("MyBatis #{...} marker"), e.getMessage());
            }

            final Builder ok = DynamicQuery.builder();
            ok.select().append("a");
            ok.from().append("t");
            ok.where().append("a = ANY(ARRAY[#{ids[0]}, #{ids[1]}]) AND b = #{x,typeHandler=com.foo.Outer$Inner$Deep}");
            ok.where().and("arr[#{p.list[1]}] = 1");
            // EXT-7: a '[' or '//' inside a string literal on the marker's line opens nothing.
            ok.where().and("name LIKE '%[%' AND id = #{ids[0]}");
            ok.where().and("url LIKE 'https://%' AND id = #{id,\n jdbcType=INTEGER}");
            assertEquals(
                    "SELECT a FROM t WHERE a = ANY(ARRAY[#{ids[0]}, #{ids[1]}]) AND b = #{x,typeHandler=com.foo.Outer$Inner$Deep} AND arr[#{p.list[1]}] = 1"
                            + " AND name LIKE '%[%' AND id = #{ids[0]} AND url LIKE 'https://%' AND id = #{id,\n jdbcType=INTEGER}",
                    ok.build());
        }

        // Oracle reads q'[it's]' and BigQuery '''it's''' as one literal, so the "-- '" after them is a real comment that
        // swallows the marker's line once MyBatis removes the marker's line break, and with it the tenant filter appended next.
        @Test
        void testWhereRejectsMyBatisMarkerAfterOracleQQuoteOrTripleQuote() {
            for (final String fragment : List.of("x = q'[it's]' -- ' AND d = #{x,\n jdbcType=INTEGER}", "x = nq'!it's!' -- ' AND d = #{x,\n jdbcType=INTEGER}",
                    "x = Q'{it's}' # ' AND d = #{x,\n jdbcType=INTEGER}", "x = '''it's''' -- ' AND d = #{x,\n jdbcType=INTEGER}")) {
                final Builder b = DynamicQuery.builder();
                b.select().append("a");
                b.from().append("t");
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> b.where().append(fragment), fragment);
                assertTrue(e.getMessage().contains("MyBatis #{...} marker"), e.getMessage());
            }

            final Builder ok = DynamicQuery.builder();
            ok.select().append("a");
            ok.from().append("t");
            ok.where().append("a = 'it''s' AND url LIKE 'https://%' AND id = #{id,\n jdbcType=INTEGER}");
            ok.where().and("tenant_id = 7");
            assertEquals("SELECT a FROM t WHERE a = 'it''s' AND url LIKE 'https://%' AND id = #{id,\n jdbcType=INTEGER} AND tenant_id = 7", ok.build());
        }

        @Test
        void testRejectsMyBatisMarkerAcrossClausesAtBuildTime() {
            // A MyBatis marker opened in one clause and closed in a later clause (including via comma-separated
            // builder/clause fragments or appendPlaceholders prefix/postfix) must be caught when assembled.
            final Builder crossClause = DynamicQuery.builder();
            crossClause.select().append("a = #{x");
            crossClause.from().append("t");
            crossClause.where().append("'} AND c = 1 -- '");
            assertThrows(IllegalArgumentException.class, crossClause::build);
        }

        @Test
        void testPlaceholderPrefixCanLeaveAMyBatisMarkerOpenAcrossClauses() {
            // AppendFramedPlaceholders propagates mayHaveOpenMyBatisMarker from prefix/postfix.
            final Builder openInPlaceholderPrefix = DynamicQuery.builder();
            openInPlaceholderPrefix.select().append("id");
            openInPlaceholderPrefix.from().append("t");
            openInPlaceholderPrefix.where().append("a = 1").appendPlaceholders(1, " AND b = #{p,type=", ",x=");
            openInPlaceholderPrefix.orderBy().append("'} -- evil");
            assertThrows(IllegalArgumentException.class, openInPlaceholderPrefix::build);
        }

        @Test
        void testMyBatisMarkerAsHashCommentExposesUnterminatedBlockBeforePlaceholdersAndInFrom() {
            // QueryUtil.hasUnterminatedBlockComment reads "#{...}" as a MySQL '#' comment when "/*" appears later,
            // so a quote hidden before a line break flips quote parity and exposes a later quoted "/*".
            final Builder fromCase = DynamicQuery.builder();
            fromCase.select().append("id");
            fromCase.from().append("t #{id} '\n'");
            assertThrows(IllegalArgumentException.class, () -> fromCase.from().join("u '/*'", "1 = 1"));
            assertEquals("SELECT id FROM t #{id} '\n'", fromCase.build());

            final Builder wherePlaceholder = DynamicQuery.builder();
            wherePlaceholder.where().append("a = #{id}").and("'x\n' AND b = '/*'");
            assertThrows(IllegalArgumentException.class, () -> wherePlaceholder.where().appendPlaceholders(1, "", "*/"));
            assertThrows(IllegalArgumentException.class, wherePlaceholder::build);

            // Cross-clause: "*/" postfix would close "/*" in the final SQL, so mergeClause must reject at the placeholder boundary.
            final Builder crossClause = DynamicQuery.builder();
            crossClause.from().append("t #{id}");
            crossClause.where().append("'x\n' AND b = '/*'").appendPlaceholders(1, "", "*/");
            assertThrows(IllegalArgumentException.class, crossClause::build);

            // Balanced multiline MyBatis marker followed by a plain literal does not leave a quote open.
            assertFalse(DynamicQuery.mayEndInsideOpenRegion("a = #{id}\nAND b = 'x'"));
            final Builder clean = DynamicQuery.builder();
            clean.where().append("a = #{id}\nAND b = 'x'").and("c = 1");
            assertEquals("WHERE a = #{id}\nAND b = 'x' AND c = 1", clean.build());
        }

        @Test
        void testContextSensitiveMyBatisMarkersCaughtAcrossClosedPriorContextAndGluedPrefixes() {
            // Closed dollar-quote context in FROM interacts with a later #{Outer$Inner$Deep} marker and rolls back cleanly.
            final Builder fromDollar = DynamicQuery.builder();
            fromDollar.select().append("id");
            fromDollar.from().append("t = $tag$hi$tag$");
            assertThrows(IllegalArgumentException.class, () -> fromDollar.from().join("u", "u.id = #{Outer$Inner$Deep}"));
            assertEquals("SELECT id FROM t = $tag$hi$tag$", fromDollar.build());

            // Closed dollar-quote context in WHERE caught before placeholders are appended.
            final Builder whereDollar = DynamicQuery.builder();
            whereDollar.where().append("a = $tag$hi$tag$").and("b = #{Outer$Inner$Deep}");
            assertThrows(IllegalArgumentException.class, () -> whereDollar.where().appendPlaceholders(1, "", ""));
            assertThrows(IllegalArgumentException.class, whereDollar::build);

            // Glued prefixes forming "]]", "$tag$", "--", or "//" before a context-sensitive MyBatis marker are caught.
            final Builder gluedBracket = DynamicQuery.builder();
            gluedBracket.where().append("a = [col]");
            assertThrows(IllegalArgumentException.class, () -> gluedBracket.where().appendPlaceholders(1, "] #{m[0]} ' ]", ""));
            gluedBracket.build();

            final Builder gluedDollar = DynamicQuery.builder();
            gluedDollar.where().append("a = $tag");
            assertThrows(IllegalArgumentException.class, () -> gluedDollar.where().appendPlaceholders(1, "$ #{a$tag$b}", ""));
            gluedDollar.build();

            final Builder gluedDash = DynamicQuery.builder();
            gluedDash.where().append("a = -");
            assertThrows(IllegalArgumentException.class, () -> gluedDash.where().appendPlaceholders(1, "- #{x,\n y}", ""));
            gluedDash.build();

            final Builder gluedSlash = DynamicQuery.builder();
            gluedSlash.where().append("a = /");
            assertThrows(IllegalArgumentException.class, () -> gluedSlash.where().appendPlaceholders(1, "/ #{x,\n y}", ""));
            gluedSlash.build();
        }

        @Test
        void testMergeClauseChecksCrossClauseBracketAndMyBatisMarkerBeforePlaceholderPostfix() {
            // Cross-clause "[x" + "#{m[0]}" + "?]": without checking at the placeholder boundary, the "]" postfix
            // closes the bracket identifier and hides the ambiguous marker from the final SQL check.
            final Builder crossBracket = DynamicQuery.builder();
            crossBracket.from().append("t [x");
            crossBracket.where().append("a = #{m[0]}").appendPlaceholders(1, "", "]");
            assertThrows(IllegalArgumentException.class, crossBracket::build);

            final Builder crossDollar = DynamicQuery.builder();
            crossDollar.from().append("t = $tag$hi$tag$");
            crossDollar.where().append("id = #{Outer$Inner$Deep}").appendPlaceholders(1, "", "");
            assertThrows(IllegalArgumentException.class, crossDollar::build);
        }

        @Test
        void testMayEndInsideOpenRegionDoesNotSkipQuotesAcrossDoubleSlashBeforeBracket() {
            // H2 reads "// '" as a comment, leaving '[' outside quotes; mayEndInsideBracket must not skip past it.
            assertTrue(DynamicQuery.mayEndInsideOpenRegion("a = 1 // '\n[x\n// '\n"));
        }
    }

    @Nested
    class Selection {

        @Test
        void testSelectAppendSingleColumn() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("id");
            builder.from().append("users");
            String sql = builder.build();
            assertEquals("SELECT id FROM users", sql);
        }

        @Test
        void testDynamicQueryBuilder_selectAppend() {
            Builder b = DynamicQuery.builder();
            b.select().append("id").append("name", "user_name");
            b.from().append("users");
            String sql = b.build();
            assertEquals("SELECT id, name AS user_name FROM users", sql);
        }

        @Test
        void testSelectAppendMultipleColumns() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("id").append("name").append("email");
            builder.from().append("users");
            String sql = builder.build();
            assertEquals("SELECT id, name, email FROM users", sql);
        }

        @Test
        void testSelectAppendWithAlias() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("first_name", "fname").append("last_name", "lname");
            builder.from().append("users");
            String sql = builder.build();
            assertEquals("SELECT first_name AS fname, last_name AS lname FROM users", sql);
        }

        @Test
        void testSelectClause_rejectsEmptyAlias() {
            final Builder builder = DynamicQuery.builder();

            assertThrows(IllegalArgumentException.class, () -> builder.select().append("id", ""));
            assertThrows(IllegalArgumentException.class, () -> builder.select().append("id", "   "));
        }

        @Test
        void testAliasPairsKeepFragmentBoundariesAndClauseOrder() {
            final Map<String, String> aliases = new LinkedHashMap<>();
            aliases.put("id -- source", "uid");
            aliases.put("name", "label -- result");
            final Builder builder = DynamicQuery.builder();
            builder.orderBy().append(List.of("uid", "label"));
            builder.where().append("id IN ").appendPlaceholders(2, "(", ")");
            builder.select().append("kind").append(aliases).append("status");
            aliases.clear();
            builder.from().append(List.of("items", "prices"));
            assertEquals("SELECT kind, id -- source\n AS uid, name AS label -- result\n, status FROM items, prices WHERE id IN (?, ?) ORDER BY uid, label",
                    builder.build());
        }

        @Test
        void testSelectAppendCollection() {
            Builder builder = DynamicQuery.builder();
            builder.select().append(Arrays.asList("id", "name", "email"));
            builder.from().append("users");
            String sql = builder.build();
            assertEquals("SELECT id, name, email FROM users", sql);
        }

        @Test
        void testSelectAppendEmptyCollectionDoesNotCreateSkeleton() {
            Builder builder = DynamicQuery.builder();
            builder.select().append(Arrays.asList());
            builder.from().append("users");
            String sql = builder.build();
            assertFalse(sql.contains("SELECT  FROM"));
        }

        @Test
        void testSelectAppendRejectsBlankColumnInCollection() {
            assertEquals("Element in columns must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().select().append(List.of("id", " "))).getMessage());
        }

        @Test
        void testSelectAppendCollectionUsesEmptySnapshotDespiteReportedSize() {
            Collection<String> disappearingCollection = new AbstractCollection<>() {
                @Override
                public Iterator<String> iterator() {
                    return Collections.emptyIterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            Builder builder = DynamicQuery.builder();
            builder.select().append(disappearingCollection);
            assertEquals("", builder.build());
        }

        @Test
        void testSelectAppendCollectionReportsOriginalLabelWithoutAppendingValidPrefix() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("id");
            assertEquals("Element in columns must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> builder.select().append(Arrays.asList("name", "  "))).getMessage());
            assertEquals("SELECT id", builder.build());
        }

        @Test
        void testDynamicCollectionValidationKeepsTheWholeClauseUnchangedOnFailure() {
            final var builder = DynamicQuery.builder();
            builder.select().append("id");
            for (final String bad : List.of("name /*", "name = #{x, option='}")) {
                final var failure = assertThrows(IllegalArgumentException.class, () -> builder.select().append(List.of("other", bad)));
                assertTrue(failure.getMessage().startsWith("Element in columns must not contain"), failure.getMessage());
            }
            builder.where().append("user_id = #{userId}");
            assertEquals("SELECT id WHERE user_id = #{userId}", builder.build());
        }

        @Test
        void testSelectAppendCollectionUsesEmptySnapshotWhenInputGrows() {
            // Model a concurrent addition deterministically, just after an empty snapshot.
            class GrowingQueue extends ConcurrentLinkedQueue<String> {
                @Override
                public <T> T[] toArray(final T[] target) {
                    final T[] snapshot = super.toArray(target);
                    add("id");
                    return snapshot;
                }
            }
            final Builder builder = DynamicQuery.builder();
            final GrowingQueue columns = new GrowingQueue();
            builder.select().append(columns);
            builder.from().append(new GrowingQueue());
            builder.groupBy().append(new GrowingQueue());
            builder.orderBy().append(new GrowingQueue());
            builder.select().append(columns);
            assertEquals("SELECT id", builder.build());
        }

        @Test
        void testSelectAppendCollectionUsesActualSnapshotWhenSizeUnderestimatesIt() {
            final Collection<String> columns = new AbstractCollection<>() {
                @Override
                public Iterator<String> iterator() {
                    return List.of("id").iterator();
                }

                @Override
                public int size() {
                    return 0;
                }
            };

            final Builder builder = DynamicQuery.builder();
            builder.select().append(columns);
            builder.from().append(columns);
            builder.groupBy().append(columns);
            builder.orderBy().append(columns);
            assertEquals("SELECT id FROM id GROUP BY id ORDER BY id", builder.build());
        }

        @Test
        void testSelectAppendCollectionValidatesAndRendersOneSnapshot() {
            Collection<String> changingCollection = new AbstractCollection<>() {
                private int iteratorCalls;

                @Override
                public Iterator<String> iterator() {
                    return Collections.singleton(iteratorCalls++ == 0 ? "id" : "   ").iterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            Builder builder = DynamicQuery.builder();
            builder.select().append(changingCollection);

            assertEquals("SELECT id", builder.build());
        }

        @Test
        void testSelectAppendMap() {
            Map<String, String> columns = new HashMap<>();
            columns.put("user_id", "uid");
            columns.put("user_name", "uname");

            Builder builder = DynamicQuery.builder();
            builder.select().append(columns);
            builder.from().append("users");
            String sql = builder.build();

            assertTrue(sql.contains("SELECT"));
            assertTrue(sql.contains("user_id AS uid"));
            assertTrue(sql.contains("user_name AS uname"));
        }

        @Test
        void testSelectAppendRejectsBlankColumnAliasKey() {
            final Map<String, String> columnAliases = new LinkedHashMap<>();
            columnAliases.put(" ", "alias");

            assertEquals("Key in columnAliases must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().select().append(columnAliases)).getMessage());
        }

        @Test
        void testSelectAppendRejectsBlankColumnAliasValue() {
            final Map<String, String> columnAliases = new LinkedHashMap<>();
            columnAliases.put("id", " ");

            assertEquals("Value in columnAliases must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().select().append(columnAliases)).getMessage());
        }

        @Test
        void testNegativeMapSizeHintDoesNotOverrideObservedEntries() {
            final Map<String, String> map = new AbstractMap<>() {
                @Override
                public Set<Entry<String, String>> entrySet() {
                    return new AbstractSet<>() {
                        @Override
                        public Iterator<Entry<String, String>> iterator() {
                            return List.of(Map.entry("id", "uid"), Map.entry("name", "label")).iterator();
                        }

                        @Override
                        public int size() {
                            return -1;
                        }
                    };
                }
            };

            final Builder builder = DynamicQuery.builder();
            builder.select().append(map);
            assertEquals("SELECT id AS uid, name AS label", builder.build());
            assertEquals(List.of("uid", "label"), Filters.allEqual(map).parameters());
            assertEquals("SELECT id AS \"uid\", name AS \"label\" FROM t", Dsl.PSC.select(map).from("t").build().query());
        }

        @Test
        void testSelectAppendMapUsesEmptySnapshotDespiteReportedSize() {
            Map<String, String> disappearingMap = new AbstractMap<>() {
                @Override
                public Set<Entry<String, String>> entrySet() {
                    return Collections.emptySet();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            Builder builder = DynamicQuery.builder();
            // Unified with SelectClause.append(Collection): an empty entry snapshot is a no-op even if size() was stale.
            builder.select().append(disappearingMap);
            assertEquals("", builder.build());
        }

        @Test
        void testSelectAppendMapReportsKeyBeforeValueWithoutAppendingValidPrefix() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("id");
            final Map<String, String> aliases = new LinkedHashMap<>();
            aliases.put("name", "display_name");
            aliases.put("  ", null);
            assertEquals("Key in columnAliases must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> builder.select().append(aliases)).getMessage());
            aliases.remove("  ");
            aliases.put("title", null);
            assertEquals("Value in columnAliases must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> builder.select().append(aliases)).getMessage());
            assertEquals("SELECT id", builder.build());
        }

        @Test
        void testSelectAppendMapUsesAllEntriesWhenReportedSizeIsStale() {
            final Map<String, String> growingMap = new AbstractMap<>() {
                @Override
                public Set<Entry<String, String>> entrySet() {
                    return new LinkedHashSet<>(List.of(Map.entry("id", "user_id"), Map.entry("name", "user_name")));
                }

                @Override
                public int size() {
                    return 1;
                }
            };
            final Builder growing = DynamicQuery.builder();
            growing.select().append(growingMap);
            assertEquals("SELECT id AS user_id, name AS user_name", growing.build());
        }

        @Test
        void testSelectAppendMapUsesFirstEntryViewWithInheritedSize() {
            final Map<String, String> columns = new AbstractMap<>() {
                private int calls;

                @Override
                public Set<Entry<String, String>> entrySet() {
                    return Map.of("id", calls++ == 0 ? "user_id" : "changed").entrySet();
                }
            };
            final Builder builder = DynamicQuery.builder();
            builder.select().append(columns);
            assertEquals("SELECT id AS user_id", builder.build());
        }

        @Test
        void testSelectAppendMapValidatesAndRendersOneSnapshot() {
            Map<String, String> changingMap = new AbstractMap<>() {
                private int entrySetCalls;

                @Override
                public Set<Entry<String, String>> entrySet() {
                    String alias = entrySetCalls++ == 0 ? "user_id" : "   ";
                    return Collections.singleton(new SimpleImmutableEntry<>("id", alias));
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            Builder builder = DynamicQuery.builder();
            builder.select().append(changingMap);

            assertEquals("SELECT id AS user_id", builder.build());
        }

        @Test
        void testGrowingOrShrinkingEntryViewAndEmptyMapLeaveNoPartialAliases() {
            // A pair array allocated from the largest stale size would exceed the VM array limit.
            for (final int reportedSize : List.of(0, 1, Integer.MAX_VALUE / 2)) {
                final Map<String, String> live = new AbstractMap<>() {
                    @Override
                    public Set<Entry<String, String>> entrySet() {
                        return new AbstractSet<>() {
                            @Override
                            public Iterator<Entry<String, String>> iterator() {
                                return List.of(Map.entry("a", "x"), Map.entry("b", "y")).iterator();
                            }

                            @Override
                            public int size() {
                                return reportedSize;
                            }
                        };
                    }
                };
                final Builder builder = DynamicQuery.builder();
                builder.select().append(Map.of()).append(live);
                assertEquals("SELECT a AS x, b AS y", builder.build());
            }
        }

        @Test
        void testSelectAppendEmptyMapSnapshotDoesNotCreateAClause() {
            // SelectClause.append(Map) matches append(Collection) when empty or emptied concurrently.
            final Builder b = DynamicQuery.builder();
            b.select().append(Collections.emptyMap()).append("id");
            b.from().append("users");
            assertEquals("SELECT id FROM users", b.build());

            final Map<String, String> racingMap = new AbstractMap<>() {
                @Override
                public int size() {
                    return 1;
                }

                @Override
                public boolean isEmpty() {
                    return false;
                }

                @Override
                public Set<Entry<String, String>> entrySet() {
                    return Collections.emptySet();
                }
            };
            final Builder b2 = DynamicQuery.builder();
            b2.select().append(racingMap).append("name");
            b2.from().append("users");
            assertEquals("SELECT name FROM users", b2.build());
        }

        @Test
        void testSelectClause_appendMapAndCollectionAfterExistingContent() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("id").append(Map.of("first_name", "firstName", "last_name", "lastName")).append(Arrays.asList("email", "status"));
            builder.from().append("users");

            String sql = builder.build();

            assertTrue(sql.contains("SELECT id, "));
            assertTrue(sql.contains("first_name AS firstName"));
            assertTrue(sql.contains("last_name AS lastName"));
            assertTrue(sql.contains("email, status"));
        }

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

        @Test
        void testSelectAppendIf() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("id").appendIf(true, "name").appendIf(false, "email");
            builder.from().append("users");
            String sql = builder.build();
            assertEquals("SELECT id, name FROM users", sql);
        }

        @Test
        void testDynamicQueryBuilder_selectAppendIfOrElse() {
            Builder b1 = DynamicQuery.builder();
            b1.select().appendIfOrElse(true, "first_name || ' ' || last_name AS full_name", "first_name");
            b1.from().append("users");
            String sql1 = b1.build();
            assertTrue(sql1.contains("first_name || ' ' || last_name AS full_name"));

            Builder b2 = DynamicQuery.builder();
            b2.select().appendIfOrElse(false, "first_name || ' ' || last_name AS full_name", "first_name");
            b2.from().append("users");
            String sql2 = b2.build();
            assertTrue(sql2.contains("SELECT first_name FROM"));
            assertFalse(sql2.contains("full_name"));
        }

        @Test
        void testSelectAppendIfOrElse() {
            Builder builder1 = DynamicQuery.builder();
            builder1.select().appendIfOrElse(true, "full_name", "first_name");
            builder1.from().append("users");
            String sql1 = builder1.build();
            assertEquals("SELECT full_name FROM users", sql1);

            Builder builder2 = DynamicQuery.builder();
            builder2.select().appendIfOrElse(false, "full_name", "first_name");
            builder2.from().append("users");
            String sql2 = builder2.build();
            assertEquals("SELECT first_name FROM users", sql2);
        }

        @Test
        void testSelectClause_rejectsBlankConditionalAndCollectionFragments() {
            final Builder builder = DynamicQuery.builder();
            final Map<String, String> columnsAndAliasMap = new LinkedHashMap<>();
            columnsAndAliasMap.put("id", "   ");

            assertThrows(IllegalArgumentException.class, () -> builder.select().append(Arrays.asList("id", "   ")));
            assertThrows(IllegalArgumentException.class, () -> builder.select().append(columnsAndAliasMap));
            assertThrows(IllegalArgumentException.class, () -> builder.select().appendIf(true, "   "));
            assertThrows(IllegalArgumentException.class, () -> builder.select().appendIfOrElse(true, "   ", "name"));
            assertThrows(IllegalArgumentException.class, () -> builder.select().appendIfOrElse(false, "name", "   "));
        }
    }

    @Nested
    class FromAndJoins {

        @Test
        void testFromAppendTable() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            String sql = builder.build();
            assertEquals("SELECT * FROM users", sql);
        }

        @Test
        void testFromAppendMultipleTables() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users", "u").append("orders", "o");
            String sql = builder.build();
            assertEquals("SELECT * FROM users u, orders o", sql);
        }

        @Test
        void testDynamicQueryBuilder_fromAppendWithAlias() {
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("users", "u");
            String sql = b.build();
            assertEquals("SELECT * FROM users u", sql);
        }

        @Test
        void testFromAppendTableWithAlias() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("u.id");
            builder.from().append("users", "u");
            String sql = builder.build();
            assertEquals("SELECT u.id FROM users u", sql);
        }

        @Test
        void testAliasAfterHashCommentRequiresACompleteTableName() {
            final Builder builder = DynamicQuery.builder();
            final DynamicQuery.FromClause from = builder.from();
            assertThrows(IllegalArgumentException.class, () -> from.append("# note\nmain.", "a"));
            from.append("# note\nmain.accounts", "a");
            assertEquals("FROM # note\nmain.accounts a", builder.build());
        }

        @Test
        void testAliasCannotSupplyMissingTableInsideNestedOrCrTerminatedComments() {
            final Builder builder = DynamicQuery.builder();
            final DynamicQuery.FromClause from = builder.from();
            // H2 reads the entire nested comment. SQLite keeps a -- comment open through a lone CR.
            for (final String part : List.of("/* outer /* inner */ hidden */", "main. /* a /* b */ c */", "-- note\rhidden", "main.-- note\rhidden")) {
                assertThrows(IllegalArgumentException.class, () -> from.append(part, "t"), part);
                assertThrows(IllegalArgumentException.class, () -> from.append("other", part), part);
            }
            for (final String alias : List.of("AS", " aS /* alias */", "/* alias */ AS -- missing", "AS AS p", "AS /* gap */ AS", "a AS",
                    "a /* gap */ AS -- missing", "AS (id)", "(id)", "AS .p", "AS#comment", "AS \"open", "[a]]", "AS []")) {
                assertThrows(IllegalArgumentException.class, () -> from.append("other", alias), alias);
            }
            assertThrows(IllegalArgumentException.class, () -> from.append("orders AS /* missing */", "o"));
            from.append("/* a /* b */ c */ orders", "AS o").append("-- note\r\npeople", "asset").append("(SELECT CAST(1 AS INT) AS id)", "AS [AS] (id)");
            assertEquals("FROM /* a /* b */ c */ orders AS o, -- note\r\npeople asset, (SELECT CAST(1 AS INT) AS id) AS [AS] (id)", builder.build());

            final Builder hash = DynamicQuery.builder();
            hash.from().append("people", "p#old AS").append("orders", "o");
            assertEquals("FROM people p#old AS\n, orders o", hash.build());
        }

        @Test
        void testTableAliasCannotBecomeTheTableAfterAComment() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            final DynamicQuery.FromClause from = builder.from();
            for (final String table : List.of("/* only */", "-- tail", "#tmp", "// tail", "main.-- tail", "main /* c */ . /* d */", "main. ")) {
                assertThrows(IllegalArgumentException.class, () -> from.append(table, "t"), table);
            }
            assertThrows(IllegalArgumentException.class, () -> from.append("t", "-- no alias"));
            from.append("\"schema.--\" -- table", "t").append("/* comment */ other", "u");
            assertEquals("SELECT * FROM \"schema.--\" -- table\n t, /* comment */ other u", builder.build());

            final Builder temporary = DynamicQuery.builder();
            temporary.from().append("#tmp h");
            assertEquals("FROM #tmp h\n", temporary.build());
        }

        @Test
        void testDigitLedTableAliases() {
            for (final String alias : List.of("1st_team", "AS 1st_team", "AS /* note */ 2fa", "0X1F", "0b101team")) {
                final Builder builder = DynamicQuery.builder();
                builder.from().append("teams", alias);
                assertEquals("FROM teams " + alias, builder.build());
            }
            final Builder builder = DynamicQuery.builder();
            for (final String literal : List.of("123", "0x1F", "0b101", "1.5", "1e5", "1E-5")) {
                assertThrows(IllegalArgumentException.class, () -> builder.from().append("teams", literal));
                assertThrows(IllegalArgumentException.class, () -> builder.from().append("teams", "AS " + literal));
                assertThrows(IllegalArgumentException.class, () -> builder.from().append("teams", literal + "# note"));
            }
            builder.from().append("teams", "t");
            assertEquals("FROM teams t", builder.build());
        }

        @Test
        void testFromAppendCollection() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append(Arrays.asList("users", "departments"));
            String sql = builder.build();
            assertEquals("SELECT * FROM users, departments", sql);
        }

        @Test
        void testFromAppendCollectionBlankElementThrows() {
            Builder builder = DynamicQuery.builder();
            assertThrows(IllegalArgumentException.class, () -> builder.from().append(Arrays.asList("users", "   ")));
        }

        @Test
        void testFromAppendEmptyCollectionDoesNotCreateSkeleton() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("id");
            builder.from().append(Arrays.asList()).append("users");
            String sql = builder.build();
            assertEquals("SELECT id FROM users", sql);
        }

        @Test
        void testFailedFromAppendRollsBackPendingBoundaries() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("'a");
            final DynamicQuery.FromClause from = builder.from().append("t");
            // The first item records a possible comment boundary. The next two expose a block
            // comment only in combination, so rejecting the group must also discard that boundary.
            assertThrows(IllegalArgumentException.class, () -> from.append(List.of("v = 'x -- y'", "'b", "z = 'q /*'")));
            builder.where().append("' || ?");
            assertEquals("SELECT 'a FROM t WHERE ' || ?", builder.build());

            // The escaped bracket requests a merge check. A rejected group must also restore
            // that flag and the last kind of quoted marker, which was a compact dash pair.
            final Builder escaped = DynamicQuery.builder();
            final DynamicQuery.FromClause tables = escaped.from().append("users [a]]'b]").append("v='--X'");
            final long before = tables.snapshot();
            assertThrows(IllegalArgumentException.class, () -> tables.append(List.of("v='-- X'", "'b", "z = 'q /*'")));
            assertEquals(before, tables.snapshot());
            tables.append("v='--Y'").append("v='-- X'");
            assertEquals("FROM users [a]]'b], v='--X'\n, v='--Y', v='-- X'\n", escaped.build());
        }

        @Test
        void testFromClause_rejectsEmptyAliasAndBlankJoinFragments() {
            final Builder builder = DynamicQuery.builder();

            assertThrows(IllegalArgumentException.class, () -> builder.from().append("users", ""));
            assertThrows(IllegalArgumentException.class, () -> builder.from().append("users", "   "));

            builder.from().append("users");

            assertThrows(IllegalArgumentException.class, () -> builder.from().join("   ", "users.id = orders.user_id"));
            assertThrows(IllegalArgumentException.class, () -> builder.from().join("orders", "   "));
        }

        @Test
        void testFromJoin() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users", "u").join("orders o", "u.id = o.user_id");
            String sql = builder.build();
            assertEquals("SELECT * FROM users u JOIN orders o ON u.id = o.user_id", sql);
        }

        @Test
        void testFromJoin_ThrowsWhenFromNotInitialized() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            assertThrows(IllegalStateException.class, () -> builder.from().join("orders o", "u.id = o.user_id"));
        }

        @Test
        void testFromJoinWithoutOn() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users", "u").join("orders o USING (user_id)");
            String sql = builder.build();
            assertEquals("SELECT * FROM users u JOIN orders o USING (user_id)", sql);
        }

        @Test
        void testFromJoinWithoutOn_Validation() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            assertThrows(IllegalStateException.class, () -> builder.from().join("orders o"));
            builder.from().append("users");
            assertThrows(IllegalArgumentException.class, () -> builder.from().join("   "));
        }

        @Test
        void testDynamicQueryBuilder_fromInnerJoin() {
            Builder b = DynamicQuery.builder();
            b.select().append("u.id").append("p.name");
            b.from().append("users", "u").innerJoin("products p", "u.id = p.user_id");
            String sql = b.build();
            assertTrue(sql.contains("INNER JOIN products p ON u.id = p.user_id"));
        }

        @Test
        void testFromInnerJoin() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users", "u").innerJoin("orders o", "u.id = o.user_id");
            String sql = builder.build();
            assertEquals("SELECT * FROM users u INNER JOIN orders o ON u.id = o.user_id", sql);
        }

        @Test
        void testFromLeftJoin() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users", "u").leftJoin("orders o", "u.id = o.user_id");
            String sql = builder.build();
            assertEquals("SELECT * FROM users u LEFT JOIN orders o ON u.id = o.user_id", sql);
        }

        @Test
        void testFromRightJoin() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users", "u").rightJoin("orders o", "u.id = o.user_id");
            String sql = builder.build();
            assertEquals("SELECT * FROM users u RIGHT JOIN orders o ON u.id = o.user_id", sql);
        }

        @Test
        void testDynamicQueryBuilder_fromFullJoin() {
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("users", "u").fullJoin("orders o", "u.id = o.user_id");
            String sql = b.build();
            assertTrue(sql.contains("FULL JOIN orders o ON u.id = o.user_id"));
        }

        @Test
        void testFromFullJoin() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users", "u").fullJoin("departments d", "u.dept_id = d.id");
            String sql = builder.build();
            assertEquals("SELECT * FROM users u FULL JOIN departments d ON u.dept_id = d.id", sql);
        }

        @Test
        void testFromCrossJoin() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users", "u").crossJoin("colors c");
            String sql = builder.build();
            assertEquals("SELECT * FROM users u CROSS JOIN colors c", sql);
        }

        @Test
        void testFromCrossJoin_Validation() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            assertThrows(IllegalStateException.class, () -> builder.from().crossJoin("colors c"));
            builder.from().append("users");
            assertThrows(IllegalArgumentException.class, () -> builder.from().crossJoin("   "));
        }

        @Test
        void testFromNaturalJoin() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users", "u").naturalJoin("user_profiles");
            String sql = builder.build();
            assertEquals("SELECT * FROM users u NATURAL JOIN user_profiles", sql);
        }

        @Test
        void testFromNaturalJoin_Validation() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            assertThrows(IllegalStateException.class, () -> builder.from().naturalJoin("user_profiles"));
            builder.from().append("users");
            assertThrows(IllegalArgumentException.class, () -> builder.from().naturalJoin("   "));
        }

        @Test
        void testFromTypedJoinsWithoutOn() {
            Builder inner = DynamicQuery.builder();
            inner.select().append("*");
            inner.from().append("users", "u").innerJoin("orders o USING (user_id)");
            assertEquals("SELECT * FROM users u INNER JOIN orders o USING (user_id)", inner.build());

            Builder left = DynamicQuery.builder();
            left.select().append("*");
            left.from().append("users", "u").leftJoin("orders o USING (user_id)");
            assertEquals("SELECT * FROM users u LEFT JOIN orders o USING (user_id)", left.build());

            Builder right = DynamicQuery.builder();
            right.select().append("*");
            right.from().append("orders", "o").rightJoin("users u USING (user_id)");
            assertEquals("SELECT * FROM orders o RIGHT JOIN users u USING (user_id)", right.build());

            Builder full = DynamicQuery.builder();
            full.select().append("*");
            full.from().append("employees", "e").fullJoin("departments d USING (dept_id)");
            assertEquals("SELECT * FROM employees e FULL JOIN departments d USING (dept_id)", full.build());
        }

        @Test
        void testFromTypedJoinsWithoutOn_Validation() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            assertThrows(IllegalStateException.class, () -> builder.from().innerJoin("orders o"));
            assertThrows(IllegalStateException.class, () -> builder.from().leftJoin("orders o"));
            assertThrows(IllegalStateException.class, () -> builder.from().rightJoin("orders o"));
            assertThrows(IllegalStateException.class, () -> builder.from().fullJoin("orders o"));
            builder.from().append("users");
            assertThrows(IllegalArgumentException.class, () -> builder.from().innerJoin("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.from().leftJoin("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.from().rightJoin("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.from().fullJoin("   "));
        }

        @Test
        void testJoinBeforeFromAppend_throwsIllegalState() {
            // requireFromInitialized: join methods must be preceded by from().append(...)
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            var f = b.from();
            assertThrows(IllegalStateException.class, () -> f.leftJoin("orders o", "u.id = o.uid"));
            assertThrows(IllegalStateException.class, () -> f.innerJoin("orders o", "u.id = o.uid"));
            assertThrows(IllegalStateException.class, () -> f.rightJoin("orders o", "u.id = o.uid"));
            assertThrows(IllegalStateException.class, () -> f.fullJoin("orders o", "u.id = o.uid"));
            assertThrows(IllegalStateException.class, () -> f.join("orders o", "u.id = o.uid"));
        }

        @Test
        void testMultipleJoins() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from()
                    .append("users", "u")
                    .innerJoin("orders o", "u.id = o.user_id")
                    .leftJoin("products p", "o.product_id = p.id")
                    .rightJoin("categories c", "p.category_id = c.id");
            String sql = builder.build();

            assertTrue(sql.contains("INNER JOIN"));
            assertTrue(sql.contains("LEFT JOIN"));
            assertTrue(sql.contains("RIGHT JOIN"));
        }

        @Test
        void testFromJoinsAfterBracketedNamesDoNotRescanClosedComments() {
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                for (final String table : List.of("[Customer's Name] t /* main */", "[a]]b] t /**/ /* main */")) {
                    final Builder builder = DynamicQuery.builder();
                    final DynamicQuery.FromClause from = builder.from().append(table);
                    for (int i = 0; i < 12_000; i++) {
                        from.join("u" + i, "u" + i + ".id = t.id");
                    }
                    final String sql = builder.build();
                    assertTrue(sql.startsWith("FROM " + table + " JOIN u0 ON u0.id = t.id "));
                    assertTrue(sql.endsWith(" JOIN u11999 ON u11999.id = t.id"));
                }
            });
        }

        @Test
        void testEveryJoinChecksClauseStateBeforeNullArguments() {
            final Builder builder = DynamicQuery.builder();
            final DynamicQuery.FromClause from = builder.from();
            assertThrows(IllegalStateException.class, () -> from.join(null, null));
            assertThrows(IllegalStateException.class, () -> from.innerJoin(null, null));
            assertThrows(IllegalStateException.class, () -> from.leftJoin(null, null));
            assertThrows(IllegalStateException.class, () -> from.rightJoin(null, null));
            assertThrows(IllegalStateException.class, () -> from.fullJoin(null, null));
            assertThrows(IllegalStateException.class, () -> from.join(null));
            assertThrows(IllegalStateException.class, () -> from.innerJoin(null));
            assertThrows(IllegalStateException.class, () -> from.leftJoin(null));
            assertThrows(IllegalStateException.class, () -> from.rightJoin(null));
            assertThrows(IllegalStateException.class, () -> from.fullJoin(null));
            assertThrows(IllegalStateException.class, () -> from.crossJoin(null));
            assertThrows(IllegalStateException.class, () -> from.naturalJoin(null));

            // Rejections leave the same clause usable once its prerequisite has been supplied.
            from.append("users u");
            assertThrows(IllegalArgumentException.class, () -> from.join("orders o", null));
            from.join("orders o", "u.id = o.user_id");
            assertEquals("FROM users u JOIN orders o ON u.id = o.user_id", builder.build());
            assertThrows(IllegalStateException.class, () -> from.join(null, null));
        }

        @Test
        void testFromAppendIf() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users").appendIf(true, "active_users").appendIf(false, "deleted_users");
            String sql = builder.build();
            assertEquals("SELECT * FROM users, active_users", sql);
        }

        @Test
        void testFromAppendIfOrElse() {
            Builder builder1 = DynamicQuery.builder();
            builder1.select().append("*");
            builder1.from().appendIfOrElse(true, "active_users", "all_users");
            String sql1 = builder1.build();
            assertEquals("SELECT * FROM active_users", sql1);

            Builder builder2 = DynamicQuery.builder();
            builder2.select().append("*");
            builder2.from().appendIfOrElse(false, "active_users", "all_users");
            String sql2 = builder2.build();
            assertEquals("SELECT * FROM all_users", sql2);
        }

        @Test
        void testRejectedAppendAndJoinRestoreBothBufferAndFragmentState() {
            // FromClause composed "/*" rollback: each fragment is valid on its own, so sb and FragmentState are mutated
            // before checkComposedNoUnterminatedBlockComment catches the exposed "/*" and rolls BOTH back cleanly.
            final Builder rollback = DynamicQuery.builder();
            rollback.select().append("*");
            final DynamicQuery.FromClause from = rollback.from();
            from.append("users 'a");
            final String fromBefore = from.sb.toString();
            final long stateBefore = from.snapshot();

            final IllegalArgumentException appendRollbackErr = assertThrows(IllegalArgumentException.class, () -> from.append("orders 'a//b' ' /* '"));
            assertEquals("FROM clause must not contain an unterminated block comment", appendRollbackErr.getMessage());
            assertEquals(fromBefore, from.sb.toString());
            assertEquals(stateBefore, from.snapshot());

            final IllegalArgumentException joinRollbackErr = assertThrows(IllegalArgumentException.class, () -> from.join("orders ' /* '", "1 = 1"));
            assertEquals("FROM clause must not contain an unterminated block comment", joinRollbackErr.getMessage());
            assertEquals(fromBefore, from.sb.toString());
            assertEquals(stateBefore, from.snapshot());

            final IllegalArgumentException singleArgJoinRollbackErr = assertThrows(IllegalArgumentException.class, () -> from.innerJoin("orders ' /* '"));
            assertEquals("FROM clause must not contain an unterminated block comment", singleArgJoinRollbackErr.getMessage());
            assertEquals(fromBefore, from.sb.toString());
            assertEquals(stateBefore, from.snapshot());

            final IllegalArgumentException collectionRollbackErr = assertThrows(IllegalArgumentException.class, () -> from.append(List.of("orders ' /* '")));
            assertEquals("FROM clause must not contain an unterminated block comment", collectionRollbackErr.getMessage());
            assertEquals(fromBefore, from.sb.toString());
            assertEquals(stateBefore, from.snapshot());

            from.append("orders '");
            assertEquals("SELECT * FROM users 'a, orders '", rollback.build());
        }

        @Test
        void testRejectedJoinRollsBackOpenMyBatisMarkerState() {
            // Failed FROM block-comment rollback restores previous mayHaveOpenMyBatisMarker cleanly.
            final Builder fromRollback = DynamicQuery.builder();
            fromRollback.select().append("id");
            final DynamicQuery.FromClause from = fromRollback.from().append("t");
            assertThrows(IllegalArgumentException.class, () -> from.join("u #{open /* unclosed", "1 = 1"));
            from.join("v", "v.id = t.id");
            assertEquals("SELECT id FROM t JOIN v ON v.id = t.id", fromRollback.build());
        }

        @Test
        void testRejectsMyBatisMarkerInsideSplitBracketsWithoutAppending() {
            final Builder fromContextMarker = DynamicQuery.builder();
            fromContextMarker.from().append("[a");
            assertThrows(IllegalArgumentException.class, () -> fromContextMarker.from().append("b #{m[0]} ' c]"));
            assertEquals("FROM [a", fromContextMarker.build());
        }

        @Test
        void testFromRejectsClosingAnAmbiguousMarkerAndRestoresTheFragment() {
            final var builder = DynamicQuery.builder();
            final var from = builder.from().append("items #{key");
            final long mark = from.snapshot();
            assertThrows(IllegalArgumentException.class, () -> from.append("value = '1'}"));
            assertEquals(mark, from.snapshot());
            assertEquals("FROM items #{key\n", builder.build());
        }

        @Test
        void testFromClauseSnapshotAndRollbackPreservesBlockAndMyBatisFlags() {
            // Preserve mayHaveOpenBlock, mayHaveContextSensitiveMyBatisMarker, pendingMarkerCheck,
            // and mayHaveOpenMyBatisMarker across a rejected FROM append rollback.
            final Builder rollback = DynamicQuery.builder();
            final DynamicQuery.FromClause from = rollback.from();
            from.append("t '/*'");
            from.append("u #{a[0]}");
            from.append("v #{open");
            final String before = from.sb.toString();
            final long snapshotBefore = from.snapshot();

            assertThrows(IllegalArgumentException.class, () -> from.append("w 'x'}"));
            assertEquals(before, from.sb.toString());
            assertEquals(snapshotBefore, from.snapshot());
            assertEquals("FROM t '/*', u #{a[0]}, v #{open\n", rollback.build());

            // Non-throwing composed checks: open block without MyBatis, open block + MyBatis without open region,
            // backslash/hash endings, and context + marker.
            final Builder openBlockOnly = DynamicQuery.builder();
            openBlockOnly.from().append("t '/*'").append("u");
            assertEquals("FROM t '/*', u", openBlockOnly.build());

            final Builder openBlockWithMyBatis = DynamicQuery.builder();
            openBlockWithMyBatis.from().append("t '/*'").append("u #{x}");
            assertEquals("FROM t '/*', u #{x}", openBlockWithMyBatis.build());

            final Builder trailingBackslash = DynamicQuery.builder();
            trailingBackslash.from().append("t\\").append("u");
            assertEquals("FROM t\\, u", trailingBackslash.build());

            final Builder trailingHashInQuote = DynamicQuery.builder();
            trailingHashInQuote.from().append("t '#").append("u'");
            assertEquals("FROM t '#, u'", trailingHashInQuote.build());

            final Builder contextWithMarker = DynamicQuery.builder();
            contextWithMarker.from().append("t 'ok'").append("u #{x}");
            assertEquals("FROM t 'ok', u #{x}", contextWithMarker.build());
        }
    }

    @Nested
    class WherePredicates {

        @Test
        void testDynamicQueryBuilder_where() {
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("users");
            b.where().append("status = ?").and("created_date > ?");
            String sql = b.build();
            assertTrue(sql.contains("WHERE status = ? AND created_date > ?"));
        }

        @Test
        void testWhereAppend() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.where().append("age > 18");
            String sql = builder.build();
            assertEquals("SELECT * FROM users WHERE age > 18", sql);
        }

        @Test
        void testWhereCalledTwice_returnsSameInstance_andAppends() {
            // Repeated .where() should return the same WhereClause, and successive .append() calls accumulate.
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");

            var w1 = b.where();
            var w2 = b.where();
            assertSame(w1, w2, "where() must return same instance on repeated calls");

            b.where().append("a = 1");
            b.where().append("AND b = 2"); // .append uses space, not AND/OR
            String sql = b.build();
            assertTrue(sql.contains("WHERE a = 1 AND b = 2"), "Successive appends should accumulate: " + sql);
        }

        @Test
        void testWhereAnd() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.where().append("age > 18").and("status = 'active'");
            String sql = builder.build();
            assertEquals("SELECT * FROM users WHERE age > 18 AND status = 'active'", sql);
        }

        @Test
        void testDynamicQueryBuilder_whereOr() {
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("users");
            b.where().append("status = 'active'").or("role = 'admin'");
            String sql = b.build();
            assertTrue(sql.contains("WHERE status = 'active' OR role = 'admin'"));
        }

        @Test
        void testWhereOr() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.where().append("role = 'admin'").or("role = 'moderator'");
            String sql = builder.build();
            assertEquals("SELECT * FROM users WHERE role = 'admin' OR role = 'moderator'", sql);
        }

        @Test
        void testWhereClause_andOrFromEmpty() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.where().and("status = 'active'").or("role = 'admin'");

            String sql = builder.build();

            assertEquals("SELECT * FROM users WHERE status = 'active' OR role = 'admin'", sql);
        }

        @Test
        void testWhereClause_rejectsBlankConditions() {
            final Builder builder = DynamicQuery.builder();

            assertThrows(IllegalArgumentException.class, () -> builder.where().append(""));
            assertThrows(IllegalArgumentException.class, () -> builder.where().append("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.where().and(""));
            assertThrows(IllegalArgumentException.class, () -> builder.where().or("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.where().appendIf(true, "   "));
            assertThrows(IllegalArgumentException.class, () -> builder.where().appendIfOrElse(true, "   ", "id = 1"));
            assertThrows(IllegalArgumentException.class, () -> builder.where().appendIfOrElse(false, "id = 1", "   "));
        }

        @Test
        void testDynamicQueryBuilder_whereAppendIf() {
            boolean filterByStatus = true;
            boolean filterByRole = false;
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("users");
            b.where().append("1 = 1").appendIf(filterByStatus, "AND status = 'active'").appendIf(filterByRole, "AND role = 'admin'");
            String sql = b.build();
            assertTrue(sql.contains("status = 'active'"));
            assertFalse(sql.contains("role = 'admin'"));
        }

        @Test
        void testWhereAppendIf() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.where().append("age > 18").appendIf(true, "AND status = 'active'");
            String sql = builder.build();
            assertEquals("SELECT * FROM users WHERE age > 18 AND status = 'active'", sql);
        }

        @Test
        void testWhereClause_appendIf_FalseOnEmpty() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.where().appendIf(false, "status = 'active'");

            assertEquals("SELECT * FROM users", builder.build());
        }

        @Test
        void testWhereAppendIfOrElse() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.where().appendIfOrElse(true, "status = 'active'", "status = 'inactive'");
            String sql = builder.build();
            assertEquals("SELECT * FROM users WHERE status = 'active'", sql);
        }
    }

    @Nested
    class Grouping {

        @Test
        void testDynamicQueryBuilder_groupBy() {
            Builder b = DynamicQuery.builder();
            b.select().append("department").append("COUNT(*)");
            b.from().append("employees");
            b.groupBy().append("department");
            String sql = b.build();
            assertTrue(sql.contains("GROUP BY department"));
        }

        @Test
        void testGroupByAppend() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("department, COUNT(*)");
            builder.from().append("employees");
            builder.groupBy().append("department");
            String sql = builder.build();
            assertEquals("SELECT department, COUNT(*) FROM employees GROUP BY department", sql);
        }

        @Test
        void testGroupByAppendMultiple() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("year, month, COUNT(*)");
            builder.from().append("sales");
            builder.groupBy().append("year").append("month");
            String sql = builder.build();
            assertEquals("SELECT year, month, COUNT(*) FROM sales GROUP BY year, month", sql);
        }

        @Test
        void testGroupByAppendCollection() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("sales");
            builder.groupBy().append(Arrays.asList("year", "quarter", "region"));
            String sql = builder.build();
            assertEquals("SELECT * FROM sales GROUP BY year, quarter, region", sql);
        }

        @Test
        void testGroupByAppendEmptyCollectionNoOp() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("sales");
            builder.groupBy().append(Collections.emptyList());
            String sql = builder.build();
            assertEquals("SELECT * FROM sales", sql);
        }

        @Test
        void testGroupByClause_rejectsBlankColumns() {
            final Builder builder = DynamicQuery.builder();

            assertThrows(IllegalArgumentException.class, () -> builder.groupBy().append("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.groupBy().append(Arrays.asList("year", "   ")));
            assertThrows(IllegalArgumentException.class, () -> builder.groupBy().appendIf(true, "   "));
            assertThrows(IllegalArgumentException.class, () -> builder.groupBy().appendIfOrElse(true, "   ", "year"));
            assertThrows(IllegalArgumentException.class, () -> builder.groupBy().appendIfOrElse(false, "year", "   "));
        }

        @Test
        void testGroupByAppendIf() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("sales");
            builder.groupBy().append("product").appendIf(true, "region");
            String sql = builder.build();
            assertEquals("SELECT * FROM sales GROUP BY product, region", sql);
        }

        @Test
        void testGroupByAppendIfOrElse() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("sales");
            builder.groupBy().appendIfOrElse(true, "year, month", "year");
            String sql = builder.build();
            assertEquals("SELECT * FROM sales GROUP BY year, month", sql);
        }

        @Test
        void testGroupByClause_appendCollectionThenAppendIf() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("sales");
            builder.groupBy().append(Arrays.asList("year", "quarter")).appendIf(true, "region");

            String sql = builder.build();

            assertTrue(sql.contains("GROUP BY year, quarter, region"));
        }

        @Test
        void testBlankGroupByAndOrderByColumnsNameTheArgument() {
            final IllegalArgumentException gbErr = assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().groupBy().append("   "));
            assertTrue(gbErr.getMessage().contains("column"), gbErr.getMessage());
            final IllegalArgumentException obErr = assertThrows(IllegalArgumentException.class, () -> DynamicQuery.builder().orderBy().append("   "));
            assertTrue(obErr.getMessage().contains("column"), obErr.getMessage());
        }
    }

    @Nested
    class HavingPredicates {

        @Test
        void testDynamicQueryBuilder_having() {
            Builder b = DynamicQuery.builder();
            b.select().append("department").append("COUNT(*)");
            b.from().append("employees");
            b.groupBy().append("department");
            b.having().append("COUNT(*) > ?");
            String sql = b.build();
            assertTrue(sql.contains("HAVING COUNT(*) > ?"));
        }

        @Test
        void testHavingAppend() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("department, COUNT(*)");
            builder.from().append("employees");
            builder.groupBy().append("department");
            builder.having().append("COUNT(*) > 5");
            String sql = builder.build();
            assertEquals("SELECT department, COUNT(*) FROM employees GROUP BY department HAVING COUNT(*) > 5", sql);
        }

        @Test
        void testHavingAnd() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("sales");
            builder.groupBy().append("region");
            builder.having().append("COUNT(*) > 10").and("SUM(amount) > 1000");
            String sql = builder.build();
            assertEquals("SELECT * FROM sales GROUP BY region HAVING COUNT(*) > 10 AND SUM(amount) > 1000", sql);
        }

        @Test
        void testHavingOr() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("sales");
            builder.groupBy().append("product");
            builder.having().append("COUNT(*) > 100").or("AVG(price) > 50");
            String sql = builder.build();
            assertEquals("SELECT * FROM sales GROUP BY product HAVING COUNT(*) > 100 OR AVG(price) > 50", sql);
        }

        @Test
        void testHavingAppendIf() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("sales");
            builder.groupBy().append("region");
            builder.having().append("COUNT(*) > 0").appendIf(true, "AND SUM(revenue) > 5000");
            String sql = builder.build();
            assertTrue(sql.contains("HAVING COUNT(*) > 0 AND SUM(revenue) > 5000"));
        }

        @Test
        void testHavingAppendIfOrElse() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("sales");
            builder.groupBy().append("region");
            builder.having().appendIfOrElse(true, "COUNT(*) > 100", "COUNT(*) > 10");
            String sql = builder.build();
            assertTrue(sql.contains("HAVING COUNT(*) > 100"));
        }

        @Test
        void testHavingClause_andOrFromEmpty() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("sales");
            builder.groupBy().append("region");
            builder.having().and("COUNT(*) > 1").or("SUM(amount) > 0");

            String sql = builder.build();

            assertTrue(sql.contains("HAVING COUNT(*) > 1 OR SUM(amount) > 0"));
        }

        @Test
        void testHavingClause_rejectsBlankConditions() {
            final Builder builder = DynamicQuery.builder();

            assertThrows(IllegalArgumentException.class, () -> builder.having().append("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.having().and("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.having().or("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.having().appendIf(true, "   "));
            assertThrows(IllegalArgumentException.class, () -> builder.having().appendIfOrElse(true, "   ", "COUNT(*) > 0"));
            assertThrows(IllegalArgumentException.class, () -> builder.having().appendIfOrElse(false, "COUNT(*) > 0", "   "));
        }

        @Test
        void testOrStartsWhereAndHavingWithoutLeadingConnector() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("department");
            builder.from().append("people");
            builder.where().or("active = 1").or("admin = 1");
            builder.groupBy().append("department");
            builder.having().or("COUNT(*) > 2").or("SUM(score) > 10");
            assertEquals("SELECT department FROM people WHERE active = 1 OR admin = 1 GROUP BY department HAVING COUNT(*) > 2 OR SUM(score) > 10",
                    builder.build());
        }

        @Test
        void testWhereAndHavingConditionalConnectorsValidateOnlyActiveBranches() {
            // WhereClause and HavingClause conditional AND/OR connectors.
            final Builder b = DynamicQuery.builder();
            b.select().append("dept, COUNT(*)");
            b.from().append("emp");
            b.where()
                    .andIf(false, "skipped = 1")
                    .andIf(true, "active = 1")
                    .orIf(false, "skipped = 2")
                    .orIf(true, "role = 'ADMIN'")
                    .andIfOrElse(false, "a = 1", "b = 2")
                    .orIfOrElse(true, "c = 3", "d = 4");
            b.groupBy().append("dept");
            b.having()
                    .orIf(false, "COUNT(*) > 100")
                    .orIf(true, "COUNT(*) > 5")
                    .andIf(true, "SUM(salary) > 1000")
                    .andIfOrElse(true, "MIN(age) > 18", "MAX(age) < 65")
                    .orIfOrElse(false, "AVG(age) > 30", "AVG(age) < 50");

            assertEquals("SELECT dept, COUNT(*) FROM emp WHERE active = 1 OR role = 'ADMIN' AND b = 2 OR c = 3"
                    + " GROUP BY dept HAVING COUNT(*) > 5 AND SUM(salary) > 1000 AND MIN(age) > 18 OR AVG(age) < 50", b.build());

            // Active blank branch is rejected; inactive blank branch is ignored.
            final Builder check = DynamicQuery.builder();
            check.where().andIf(false, "   ").orIf(false, null);
            assertThrows(IllegalArgumentException.class, () -> check.where().andIf(true, "   "));
            assertThrows(IllegalArgumentException.class, () -> check.where().orIfOrElse(false, "a = 1", "  "));
            assertThrows(IllegalArgumentException.class, () -> check.having().andIfOrElse(true, "", "COUNT(*) > 1"));
        }
    }

    @Nested
    class Ordering {

        @Test
        void testDynamicQueryBuilder_orderBy() {
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("users");
            b.orderBy().append("created_date DESC").append("name ASC");
            String sql = b.build();
            assertTrue(sql.contains("ORDER BY created_date DESC, name ASC"));
        }

        @Test
        void testOrderByAppend() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.orderBy().append("created_date DESC");
            String sql = builder.build();
            assertEquals("SELECT * FROM users ORDER BY created_date DESC", sql);
        }

        @Test
        void testOrderByAppendMultiple() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.orderBy().append("last_name ASC").append("first_name ASC");
            String sql = builder.build();
            assertEquals("SELECT * FROM users ORDER BY last_name ASC, first_name ASC", sql);
        }

        @Test
        void testOrderByAppendCollection() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("products");
            builder.orderBy().append(Arrays.asList("category", "price DESC", "name"));
            String sql = builder.build();
            assertEquals("SELECT * FROM products ORDER BY category, price DESC, name", sql);
        }

        @Test
        void testOrderByAppendEmptyCollectionNoOp() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("products");
            builder.orderBy().append(Collections.emptyList());
            String sql = builder.build();
            assertEquals("SELECT * FROM products", sql);
        }

        @Test
        void testOrderByCalledTwice_returnsSameInstance() {
            Builder b = DynamicQuery.builder();
            var o1 = b.orderBy();
            var o2 = b.orderBy();
            assertSame(o1, o2);
        }

        @Test
        void testOrderByClause_rejectsBlankColumns() {
            final Builder builder = DynamicQuery.builder();

            assertThrows(IllegalArgumentException.class, () -> builder.orderBy().append("   "));
            assertThrows(IllegalArgumentException.class, () -> builder.orderBy().append(Arrays.asList("id ASC", "   ")));
            assertThrows(IllegalArgumentException.class, () -> builder.orderBy().appendIf(true, "   "));
            assertThrows(IllegalArgumentException.class, () -> builder.orderBy().appendIfOrElse(true, "   ", "id ASC"));
            assertThrows(IllegalArgumentException.class, () -> builder.orderBy().appendIfOrElse(false, "id ASC", "   "));
        }

        @Test
        void testOrderByAppendIf() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.orderBy().append("name").appendIf(true, "age DESC");
            String sql = builder.build();
            assertEquals("SELECT * FROM users ORDER BY name, age DESC", sql);
        }

        @Test
        void testOrderByAppendIfOrElse() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.orderBy().appendIfOrElse(true, "created_date DESC", "created_date ASC");
            String sql = builder.build();
            assertEquals("SELECT * FROM users ORDER BY created_date DESC", sql);
        }

        @Test
        void testOrderByClause_appendCollectionThenAppendIf() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.orderBy().append(Arrays.asList("created_at DESC", "id ASC")).appendIf(true, "name ASC");

            String sql = builder.build();

            assertTrue(sql.contains("ORDER BY created_at DESC, id ASC, name ASC"));
        }

        @Test
        void testOrderByClause_StandaloneBuilderBranches() {
            StringBuilder sb = new StringBuilder();
            DynamicQuery.OrderByClause clause = new DynamicQuery.OrderByClause(sb);

            clause.append(Collections.emptyList());
            clause.append("name ASC").appendIf(false, "ignored DESC").appendIf(true, "created_at DESC").appendIfOrElse(false, "priority DESC", "id ASC");

            assertEquals("ORDER BY name ASC, created_at DESC, id ASC", sb.toString());
        }
    }

    @Nested
    class Pagination {

        @Test
        void testLimitInt() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.limit(10);
            String sql = builder.build();
            assertEquals("SELECT * FROM users LIMIT 10", sql);
        }

        @Test
        void testLimitWithOffset() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.limit(10, 20);
            String sql = builder.build();
            assertEquals("SELECT * FROM users LIMIT 10 OFFSET 20", sql);
        }

        @Test
        void testLimitWithZeroOffsetOmitsOffset() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.limit(10, 0);
            String sql = builder.build();
            assertEquals("SELECT * FROM users LIMIT 10", sql);
            assertFalse(sql.contains("OFFSET"));
        }

        @Test
        void testLimitWithZeroOffsetReservesPlainOffsetSlot() {
            // limit(count, 0) renders like limit(count) but still occupies the plain-offset slot,
            // exactly like offset(0) does, so a later offset(...) is a duplicate.
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.limit(10, 0);
            assertThrows(IllegalStateException.class, () -> builder.offset(20));
            assertEquals("SELECT * FROM users LIMIT 10", builder.build());

            // limit(count) alone leaves the offset slot open.
            Builder open = DynamicQuery.builder();
            open.select().append("*");
            open.from().append("users");
            open.limit(10).offset(20);
            assertEquals("SELECT * FROM users LIMIT 10 OFFSET 20", open.build());
        }

        @Test
        void testOffset() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.limit(10).offset(20);
            String sql = builder.build();
            assertEquals("SELECT * FROM users LIMIT 10 OFFSET 20", sql);
        }

        @Test
        void testOffsetNegativeThrows() {
            Builder builder = DynamicQuery.builder();
            assertThrows(IllegalArgumentException.class, () -> builder.offset(-1));
        }

        @Test
        void testOffsetNoRowsKeyword() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.offset(20);
            String sql = builder.build();
            assertEquals("SELECT * FROM users OFFSET 20", sql);
        }

        @Test
        void testPlainOffsetZeroIsOmitted() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.offset(0);
            String sql = builder.build();
            assertEquals("SELECT * FROM users", sql);
        }

        @Test
        void testOffsetRows() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.offsetRows(20);
            String sql = builder.build();
            assertEquals("SELECT * FROM users OFFSET 20 ROWS", sql);
        }

        @Test
        void testOffsetRowsZeroIsRendered() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.offsetRows(0).fetchNextRows(10);

            assertEquals("SELECT * FROM users OFFSET 0 ROWS FETCH NEXT 10 ROWS ONLY", builder.build());
        }

        @Test
        void testFetchNextNRowsOnly() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.offsetRows(20);
            builder.fetchNextRows(10);
            String sql = builder.build();
            assertEquals("SELECT * FROM users OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY", sql);
        }

        @Test
        void testDynamicQueryBuilder_fetchFirst() {
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("users");
            b.fetchFirstRows(10);
            String sql = b.build();
            assertTrue(sql.contains("FETCH FIRST 10 ROWS ONLY"));
        }

        @Test
        void testFetchFirstNRowsOnly() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.fetchFirstRows(50);
            String sql = builder.build();
            assertEquals("SELECT * FROM users FETCH FIRST 50 ROWS ONLY", sql);
        }

        @Test
        void testPaginationStatePrecedesInvalidArgumentsWithoutChangingValues() {
            // Invalid arguments must not mask a duplicate/incompatible clause, or consume an unset slot.
            final Builder limit = DynamicQuery.builder().limit(5, 2);
            assertThrows(IllegalStateException.class, () -> limit.limit(-1));
            assertThrows(IllegalStateException.class, () -> limit.limit(-1, -1));
            assertThrows(IllegalStateException.class, () -> limit.offset(-1));
            assertThrows(IllegalStateException.class, () -> limit.offsetRows(-1));
            assertThrows(IllegalStateException.class, () -> limit.fetchNextRows(-1));
            assertThrows(IllegalStateException.class, () -> limit.fetchFirstRows(-1));
            assertEquals("LIMIT 5 OFFSET 2", limit.build());

            final Builder fetch = DynamicQuery.builder().offsetRows(2).fetchFirstRows(5);
            assertThrows(IllegalStateException.class, () -> fetch.limit(-1));
            assertThrows(IllegalStateException.class, () -> fetch.limit(-1, -1));
            assertThrows(IllegalStateException.class, () -> fetch.offset(-1));
            assertThrows(IllegalStateException.class, () -> fetch.offsetRows(-1));
            assertThrows(IllegalStateException.class, () -> fetch.fetchNextRows(-1));
            assertThrows(IllegalStateException.class, () -> fetch.fetchFirstRows(-1));
            assertEquals("OFFSET 2 ROWS FETCH FIRST 5 ROWS ONLY", fetch.build());

            final Builder untouched = DynamicQuery.builder();
            assertThrows(IllegalArgumentException.class, () -> untouched.limit(5, -1));
            assertThrows(IllegalArgumentException.class, () -> untouched.fetchNextRows(-1));
            assertEquals("LIMIT 3", untouched.limit(3).build());
        }

        @Test
        void testTypedPaginationRejectsDuplicateAndMixedClauses() {
            Builder duplicateLimit = DynamicQuery.builder();
            duplicateLimit.limit(10);
            assertThrows(IllegalStateException.class, () -> duplicateLimit.limit(20));

            Builder duplicateOffset = DynamicQuery.builder();
            duplicateOffset.offset(10);
            assertThrows(IllegalStateException.class, () -> duplicateOffset.offset(20));

            Builder duplicateFetch = DynamicQuery.builder();
            duplicateFetch.fetchFirstRows(10);
            assertThrows(IllegalStateException.class, () -> duplicateFetch.fetchNextRows(20));

            Builder limitThenFetch = DynamicQuery.builder();
            limitThenFetch.limit(10);
            assertThrows(IllegalStateException.class, () -> limitThenFetch.offsetRows(20));

            Builder fetchThenLimit = DynamicQuery.builder();
            fetchThenLimit.offsetRows(20);
            assertThrows(IllegalStateException.class, () -> fetchThenLimit.offset(10));
        }

        @Test
        void testTypedPaginationUsesGrammarOrderRegardlessOfCallOrder() {
            Builder limitBuilder = DynamicQuery.builder();
            limitBuilder.select().append("*");
            limitBuilder.from().append("users");
            limitBuilder.offset(20).limit(10);
            assertEquals("SELECT * FROM users LIMIT 10 OFFSET 20", limitBuilder.build());

            Builder fetchBuilder = DynamicQuery.builder();
            fetchBuilder.select().append("*");
            fetchBuilder.from().append("users");
            fetchBuilder.fetchNextRows(10).offsetRows(20);
            assertEquals("SELECT * FROM users OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY", fetchBuilder.build());
        }

        @Test
        void testTypedPaginationPrecedesRawTailRegardlessOfCallOrder() {
            Builder builder = DynamicQuery.builder();
            builder.append("FOR UPDATE");
            builder.limit(10);
            builder.select().append("*");
            builder.from().append("users");

            assertEquals("SELECT * FROM users LIMIT 10 FOR UPDATE", builder.build());
        }

        @Test
        void testAppendRawFetchClause() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.append("FETCH FIRST 10 ROWS ONLY");
            String sql = builder.build();
            assertEquals("SELECT * FROM users FETCH FIRST 10 ROWS ONLY", sql);
        }

        @Test
        void testPaginationAndTrailingClausesRespectExistingSeparators() {
            final var builder = DynamicQuery.builder();
            builder.orderBy().append("id ");
            assertEquals("ORDER BY id LIMIT 3 FOR UPDATE NOWAIT", builder.limit(3).append("FOR UPDATE ").append("NOWAIT").build());
        }

        @Test
        void testDynamicQueryChecksPaginationStateBeforeArguments() {
            final DynamicQuery.Builder builder = DynamicQuery.builder().limit(5);
            assertThrows(IllegalStateException.class, () -> builder.limit(-1));
            assertThrows(IllegalStateException.class, () -> builder.fetchFirstRows(-1));
            assertEquals("LIMIT 5", builder.build());
        }
    }

    @Nested
    class SetOperations {

        @ParameterizedTest(name = "{0}")
        @CsvSource({ "UNION, 'id, name', active_users, 'SELECT id, name FROM archived_users'",
                "UNION ALL, 'id, name', users, 'SELECT id, name FROM temp_users'", "INTERSECT, user_id, all_users, 'SELECT user_id FROM premium_users'",
                "EXCEPT, user_id, all_users, 'SELECT user_id FROM blocked_users'", "MINUS, user_id, all_users, 'SELECT user_id FROM inactive_users'" })
        void testSetOperationAppendsSubquery(final String keyword, final String columns, final String fromTable, final String rightQuery) {
            final Builder builder = DynamicQuery.builder();
            builder.select().append(columns);
            builder.from().append(fromTable);
            switch (keyword) {
                case "UNION" -> builder.union(rightQuery);
                case "UNION ALL" -> builder.unionAll(rightQuery);
                case "INTERSECT" -> builder.intersect(rightQuery);
                case "EXCEPT" -> builder.except(rightQuery);
                case "MINUS" -> builder.minus(rightQuery);
                default -> throw new IllegalArgumentException("Unexpected set operation: " + keyword);
            }
            assertEquals("SELECT " + columns + " FROM " + fromTable + " " + keyword + " " + rightQuery, builder.build());
        }

        @Test
        void testSetOperationsOnlyBuild() {
            assertEquals("UNION SELECT 1", DynamicQuery.builder().union("SELECT 1").build());
        }

        @Test
        void testSetOperationRendersBeforeFinalOrderByAndPaginationRegardlessOfCallOrder() {
            // Set operations used to share the trailing-fragment buffer, so orderBy()
            // rendered first and produced invalid "ORDER BY ... UNION ..." SQL.
            Builder b1 = DynamicQuery.builder();
            b1.select().append("id");
            b1.from().append("t1");
            b1.union("SELECT id FROM t2");
            b1.orderBy().append("id");
            assertEquals("SELECT id FROM t1 UNION SELECT id FROM t2 ORDER BY id", b1.build());

            // Raw trailing clauses still follow the combined query.
            Builder b2 = DynamicQuery.builder();
            b2.select().append("id");
            b2.from().append("t1");
            b2.union("SELECT id FROM t2");
            b2.append("ORDER BY id");
            assertEquals("SELECT id FROM t1 UNION SELECT id FROM t2 ORDER BY id", b2.build());

            // Typed pagination is also rendered after the set operation even when invoked first.
            Builder b3 = DynamicQuery.builder();
            b3.select().append("id");
            b3.from().append("t1");
            b3.limit(10);
            b3.unionAll("SELECT id FROM t2");
            assertEquals("SELECT id FROM t1 UNION ALL SELECT id FROM t2 LIMIT 10", b3.build());
        }
    }

    @Nested
    class RawAndConditionalAppend {

        @Test
        void testAppendRawClause() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.append("LIMIT 10 OFFSET 20");
            String sql = builder.build();
            assertEquals("SELECT * FROM users LIMIT 10 OFFSET 20", sql);
        }

        @Test
        void testAppendRawClauseSpacingIsIdempotent() {
            // A leading space in the argument does not produce a doubled separating space.
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.append(" LIMIT 10");
            assertEquals("SELECT * FROM users LIMIT 10", builder.build());

            // Consecutive appends are each separated by exactly one space, whether or not they carry one.
            builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.append("FOR UPDATE").append(" OF users");
            assertEquals("SELECT * FROM users FOR UPDATE OF users", builder.build());
        }

        @Test
        void testAppendIfTrueAppends() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.appendIf(true, "LIMIT 10 OFFSET 20");
            String sql = builder.build();
            assertEquals("SELECT * FROM users LIMIT 10 OFFSET 20", sql);
        }

        @Test
        void testAppendIfFalseSkips() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.appendIf(false, "LIMIT 10 OFFSET 20");
            String sql = builder.build();
            assertEquals("SELECT * FROM users", sql);
        }

        @Test
        void testAppendIfReturnsSameBuilderForChaining() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.appendIf(true, "FOR UPDATE").appendIf(false, "LIMIT 5");
            String sql = builder.build();
            assertEquals("SELECT * FROM users FOR UPDATE", sql);
        }

        @Test
        void testAppendIfFalseBlankDoesNotThrow() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            // When the condition is false the fragment is never inspected (consistent with the clause-level appendIf).
            builder.appendIf(false, "   ");
            builder.appendIf(false, null);
            String sql = builder.build();
            assertEquals("SELECT * FROM users", sql);
        }

        @Test
        void testAppendIfTrueBlankThrows() {
            Builder builder = DynamicQuery.builder();
            assertThrows(IllegalArgumentException.class, () -> builder.appendIf(true, "   "));
            assertThrows(IllegalArgumentException.class, () -> builder.appendIf(true, null));
        }

        @Test
        void testAppendIfOrElseTrueAppendsFirst() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.appendIfOrElse(true, "LIMIT 10", "LIMIT 100");
            String sql = builder.build();
            assertEquals("SELECT * FROM users LIMIT 10", sql);
        }

        @Test
        void testAppendIfOrElseFalseAppendsSecond() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.appendIfOrElse(false, "LIMIT 10", "LIMIT 100");
            String sql = builder.build();
            assertEquals("SELECT * FROM users LIMIT 100", sql);
        }

        @Test
        void testAppendIfOrElseReturnsSameBuilderForChaining() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.appendIfOrElse(false, "LIMIT 10", "LIMIT 100").appendIf(true, "FOR UPDATE");
            String sql = builder.build();
            assertEquals("SELECT * FROM users LIMIT 100 FOR UPDATE", sql);
        }

        @Test
        void testAppendIfOrElseBlankThrowsRegardlessOfCondition() {
            Builder builder = DynamicQuery.builder();
            // Both fragments are validated up front, matching the clause-level appendIfOrElse contract.
            assertThrows(IllegalArgumentException.class, () -> builder.appendIfOrElse(true, "LIMIT 10", "   "));
            assertThrows(IllegalArgumentException.class, () -> builder.appendIfOrElse(false, null, "LIMIT 100"));
        }

        // A raw trailing fragment that closes a quote an earlier clause left open gets its line feed before the next one.
        @Test
        void testRawPartClosingQuoteOfEarlierClauseGetsLineFeedBeforeNextPart() {
            final Builder raw = DynamicQuery.builder();
            raw.select().append("*");
            raw.from().append("t");
            raw.where().append("x = 'a");
            raw.append("' -- c");
            raw.append("FOR UPDATE");
            raw.orderBy().append("id");
            assertEquals("SELECT * FROM t WHERE x = 'a ORDER BY id ' -- c\n FOR UPDATE", raw.build());

            // So does a set-operation query before the next set operation.
            final Builder union = DynamicQuery.builder();
            union.select().append("*");
            union.from().append("t");
            union.where().append("x = 'a");
            union.union("' -- c");
            union.union("SELECT 2");
            union.limit(5);
            assertEquals("SELECT * FROM t WHERE x = 'a UNION ' -- c\n UNION SELECT 2 LIMIT 5", union.build());

            // The spacing of raw fragments and of set operations in an otherwise empty statement is unchanged.
            final Builder spaced = DynamicQuery.builder();
            spaced.select().append("*");
            spaced.from().append("t ");
            spaced.append("LIMIT 1").append(" OFFSET 2").append("-- x").append("FOR UPDATE");
            assertEquals("SELECT * FROM t  LIMIT 1 OFFSET 2 -- x\n FOR UPDATE", spaced.build());
            assertEquals("FOR UPDATE x", DynamicQuery.builder().append(" FOR UPDATE").append("x").build());
            assertEquals("UNION SELECT 1 UNION ALL SELECT 2", DynamicQuery.builder().union("SELECT 1").unionAll("SELECT 2").build());
        }
    }

    @Nested
    class ClauseMerging {

        @Test
        void testBlockCommentExposedOnlyWhenMergingClauses() {
            final Builder builder = DynamicQuery.builder();
            final var select = builder.select().append("'a");
            final var where = builder.where().append("x = 'b /*'");
            builder.limit(1);
            assertThrows(IllegalArgumentException.class, builder::build);
            assertThrows(IllegalStateException.class, builder::build);
            assertNull(select.sb);
            assertNull(where.sb);

            final Builder retry = DynamicQuery.builder();
            retry.select().append("id");
            retry.where().append("ok");
            assertThrows(IllegalStateException.class, () -> select.append("old"));
            assertThrows(IllegalStateException.class, () -> where.append("old"));
            assertEquals("SELECT id WHERE ok", retry.build());
        }

        // A clause that closes a quote an earlier clause left open exposes its comment in the merged statement.
        @Test
        void testClauseClosingQuoteOfEarlierClauseGetsLineFeed() {
            final Builder orderBy = DynamicQuery.builder();
            orderBy.select().append("*");
            orderBy.from().append("t");
            orderBy.where().append("x = 'a");
            orderBy.orderBy().append("' -- c");
            orderBy.limit(10);
            final String sql = orderBy.build();
            assertTrue(sql.contains("' -- c\n LIMIT 10"), sql);
            assertEquals("SELECT * FROM t WHERE x = 'a ORDER BY ' -- c\n LIMIT 10", sql);

            final Builder union = DynamicQuery.builder();
            union.select().append("*");
            union.from().append("t");
            union.where().append("x = 'a");
            union.union("' -- c");
            union.limit(10);
            assertEquals("SELECT * FROM t WHERE x = 'a UNION ' -- c\n LIMIT 10", union.build());

            // A clause whose quote state is balanced on its own carries an earlier open quote through to the next clause.
            final Builder carried = DynamicQuery.builder();
            carried.select().append("*");
            carried.from().append("t");
            carried.where().append("x = 'a");
            carried.groupBy().append("g");
            carried.having().append("' -- c");
            carried.orderBy().append("id");
            assertEquals("SELECT * FROM t WHERE x = 'a GROUP BY g HAVING ' -- c\n ORDER BY id", carried.build());

            // Clauses that leave nothing open are merged unchanged.
            final Builder closed = DynamicQuery.builder();
            closed.select().append("*");
            closed.from().append("t");
            closed.where().append("x = 'a'");
            closed.orderBy().append("'b' -- c");
            closed.limit(10);
            assertEquals("SELECT * FROM t WHERE x = 'a' ORDER BY 'b' -- c\n LIMIT 10", closed.build());
        }

        @Test
        void testClauseMergeKeepsCheckingWhenLaterFragmentsChangeQuoteRules() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("'a \\''");
            builder.from().append("t");
            builder.where().append("y=' # note'").and("z=b'a -- b'").and("id = ?");
            assertEquals("SELECT 'a \\'' FROM t WHERE y=' # note'\n AND z=b'a -- b'\n AND id = ?", builder.build());
        }

        @Test
        void testClauseMergeReusesClosedSuffixWithoutLosingCommentBoundaries() {
            for (final String first : List.of("REPLACE(path, '\\', '/')", "[a]]b]")) {
                final Builder builder = DynamicQuery.builder();
                builder.select().append(first);
                builder.from().append("t");
                final DynamicQuery.WhereClause where = builder.where();
                for (int i = 0; i < 10_000; i++) {
                    where.or("col = 'a -- b'");
                }

                final String expected = "SELECT " + first + " FROM t WHERE col = 'a -- b'" + (first.startsWith("[") ? "" : "\n")
                        + " OR col = 'a -- b'".repeat(9_999);
                assertTimeout(Duration.ofSeconds(5), () -> assertEquals(expected, builder.build()));
            }
        }

        @Test
        void testGroupByCanLeadAQuerySuffix() {
            final var builder = DynamicQuery.builder();
            builder.having().append("count(*) > ?");
            builder.groupBy().append(List.of("account", "category"));
            builder.orderBy().append("category");
            assertEquals("GROUP BY account, category HAVING count(*) > ? ORDER BY category", builder.build());
        }

        @Test
        void testBuildClauseOrder_isSelectFromWhereGroupByHavingOrderByLimit() {
            // Order must be: SELECT -> FROM -> WHERE -> GROUP BY -> HAVING -> ORDER BY -> LIMIT
            // Even if the builder methods are called in a different order.
            Builder b = DynamicQuery.builder();
            b.limit(5); // LIMIT first (in user code order)
            b.orderBy().append("name"); // ORDER BY second
            b.having().append("COUNT(*) > 0");
            b.groupBy().append("dept");
            b.where().append("active = true");
            b.from().append("users");
            b.select().append("*");

            String sql = b.build();

            int selectIdx = sql.indexOf("SELECT");
            int fromIdx = sql.indexOf("FROM");
            int whereIdx = sql.indexOf("WHERE");
            int groupIdx = sql.indexOf("GROUP BY");
            int havingIdx = sql.indexOf("HAVING");
            int orderIdx = sql.indexOf("ORDER BY");
            int limitIdx = sql.indexOf("LIMIT");

            assertTrue(selectIdx >= 0 && selectIdx < fromIdx, "SELECT must come before FROM");
            assertTrue(fromIdx < whereIdx, "FROM must come before WHERE");
            assertTrue(whereIdx < groupIdx, "WHERE must come before GROUP BY");
            assertTrue(groupIdx < havingIdx, "GROUP BY must come before HAVING");
            assertTrue(havingIdx < orderIdx, "HAVING must come before ORDER BY");
            assertTrue(orderIdx < limitIdx, "ORDER BY must come before LIMIT");
        }

        @Test
        void testMergeClauseReplaysRemainingPlaceholdersAfterClosingPriorQuote() {
            // Closing an open quote on boundary 0 (with "-- " so all dialects including MySQL read the comment)
            // satisfies closedUnderAllReadings and replays later negative placeholder boundaries while skipping positive ones.
            final Builder replayed = DynamicQuery.builder();
            replayed.select().append("a = 'open");
            replayed.where().append("b = '-- '").appendPlaceholders(2, " AND c IN (", ")").and("d = '-- '").appendPlaceholders(1, " AND e = ", "");
            assertEquals("SELECT a = 'open WHERE b = '-- '\n AND c IN (?, ?) AND d = '-- ' AND e = ?", replayed.build());

            // Escaped bracket rescan on a fragment ending in a line comment: mayEndInsideOpenRegion is false,
            // while QueryUtil.isClosedUnderDialectReadings returns false (closedUnderAllReadings second operand).
            final Builder bracketWithLineComment = DynamicQuery.builder();
            bracketWithLineComment.where().append("[a]]b]").and("c = 'x' -- note");
            assertEquals("WHERE [a]]b] AND c = 'x' -- note\n", bracketWithLineComment.build());

            // Comma-separated clause (GROUP BY) with multiple boundaries after an open quote that stays open.
            final Builder commaGroup = DynamicQuery.builder();
            commaGroup.select().append("a = \"open");
            commaGroup.groupBy().append("x = '-- '").append("y = '-- '");
            assertEquals("SELECT a = \"open GROUP BY x = '-- ', y = '-- '", commaGroup.build());

            // Non-space/non-comma boundary start (after placeholder '?') and comma not followed by space.
            final Builder gluedAfterPlaceholder = DynamicQuery.builder();
            gluedAfterPlaceholder.select().append("a = \"open");
            gluedAfterPlaceholder.where().append("b = ").appendPlaceholders(1, "", "x = '-- '");
            assertEquals("SELECT a = \"open WHERE b = ?x = '-- '", gluedAfterPlaceholder.build());

            final Builder commaNoSpace = DynamicQuery.builder();
            commaNoSpace.select().append("a = \"open");
            commaNoSpace.where().append("b = '-- '").appendPlaceholders(1, ",'-- '", "");
            assertEquals("SELECT a = \"open WHERE b = '-- ','-- '?", commaNoSpace.build());

            // checkMergedPlaceholderPrefix: skipped re-check, "#{", "}", and "/*" paths after checkedThrough > 0.
            final Builder contextPlaceholders = DynamicQuery.builder();
            contextPlaceholders.select().append("a = 'ok'");
            contextPlaceholders.where()
                    .append("b = #{m[0]} AND c = ")
                    .appendPlaceholders(1)
                    .and("d = ")
                    .appendPlaceholders(1)
                    .and("e = #{y} AND f = ")
                    .appendPlaceholders(1)
                    .and("g = } AND h = ")
                    .appendPlaceholders(1)
                    .and("/* ok */ i = ")
                    .appendPlaceholders(1);
            assertEquals("SELECT a = 'ok' WHERE b = #{m[0]} AND c = ? AND d = ? AND e = #{y} AND f = ? AND g = } AND h = ? AND /* ok */ i = ?",
                    contextPlaceholders.build());

            // Prior MyBatis state combinations when MERGE_OPEN == 0.
            final Builder priorMyBatisNoBlock = DynamicQuery.builder();
            priorMyBatisNoBlock.select().append("a #{x}");
            priorMyBatisNoBlock.where().append("b = ").appendPlaceholders(1);
            assertEquals("SELECT a #{x} WHERE b = ?", priorMyBatisNoBlock.build());

            final Builder priorMyBatisWithBlock = DynamicQuery.builder();
            priorMyBatisWithBlock.select().append("a #{x}");
            priorMyBatisWithBlock.where().append("b = '/*' AND c = ").appendPlaceholders(1);
            assertEquals("SELECT a #{x} WHERE b = '/*' AND c = ?", priorMyBatisWithBlock.build());

            final Builder priorContextNoSensitive = DynamicQuery.builder();
            priorContextNoSensitive.select().append("a = 'ok'");
            priorContextNoSensitive.where().append("b = ").appendPlaceholders(1);
            assertEquals("SELECT a = 'ok' WHERE b = ?", priorContextNoSensitive.build());

            // MERGE_OPEN != 0 with open and closed MyBatis markers in the merged WHERE clause.
            final Builder openQuoteWithOpenMyBatis = DynamicQuery.builder();
            openQuoteWithOpenMyBatis.select().append("a = 'open");
            openQuoteWithOpenMyBatis.where().append("b = #{x AND c = ").appendPlaceholders(1);
            assertEquals("SELECT a = 'open WHERE b = #{x AND c = \n?", openQuoteWithOpenMyBatis.build());

            final Builder openQuoteWithClosedMyBatis = DynamicQuery.builder();
            openQuoteWithClosedMyBatis.select().append("a = 'open");
            openQuoteWithClosedMyBatis.where().append("b = #{x} AND c = ").appendPlaceholders(1);
            assertEquals("SELECT a = 'open WHERE b = #{x} AND c = ?", openQuoteWithClosedMyBatis.build());
        }
    }

    @Nested
    class Building {

        @Test
        void testBasicBuilding() {
            Builder builder = DynamicQuery.builder();

            // Test basic build - should not throw exception
            String sql = builder.build();
            assertNotNull(sql);
        }

        @Test
        void testDynamicQueryBuilder_build() {
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("users");
            b.where().append("active = true");
            String sql = b.build();
            assertEquals("SELECT * FROM users WHERE active = true", sql);
        }

        @Test
        void testDynamicQueryBuilder_classLevelExample() {
            Builder b = DynamicQuery.builder();
            b.select().append("id", "user_id").append("name");
            b.from().append("users", "u");
            b.where().append("u.active = ?").and("u.age > ?");
            b.orderBy().append("u.name ASC");
            b.limit(10);
            String sql = b.build();
            assertEquals("SELECT id AS user_id, name FROM users u WHERE u.active = ? AND u.age > ? ORDER BY u.name ASC LIMIT 10", sql);
        }

        @Test
        void testBuild_RawOnlyQueryHasNoSyntheticLeadingSpace() {
            Builder builder = DynamicQuery.builder();
            builder.append("FOR UPDATE");

            assertEquals("FOR UPDATE", builder.build());
        }

        @Test
        void testClauseBuilders() {
            Builder builder = DynamicQuery.builder();

            assertNotNull(builder.select());
            assertNotNull(builder.from());
            assertNotNull(builder.where());
            assertNotNull(builder.groupBy());
            assertNotNull(builder.having());
            assertNotNull(builder.orderBy());
        }

        @Test
        void testComplexQuery() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("u.id").append("u.name").append("COUNT(o.id)", "order_count");
            builder.from().append("users", "u").leftJoin("orders o", "u.id = o.user_id");
            builder.where().append("u.status = ?").and("u.created_date > ?");
            builder.groupBy().append("u.id").append("u.name");
            builder.having().append("COUNT(o.id) > 0");
            builder.orderBy().append("order_count DESC");
            builder.limit(10);
            String sql = builder.build();

            assertTrue(sql.contains("SELECT u.id, u.name, COUNT(o.id) AS order_count"));
            assertTrue(sql.contains("FROM users u"));
            assertTrue(sql.contains("LEFT JOIN orders o ON u.id = o.user_id"));
            assertTrue(sql.contains("WHERE u.status = ? AND u.created_date > ?"));
            assertTrue(sql.contains("GROUP BY u.id, u.name"));
            assertTrue(sql.contains("HAVING COUNT(o.id) > 0"));
            assertTrue(sql.contains("ORDER BY order_count DESC"));
            assertTrue(sql.contains("LIMIT 10"));
        }

        @Test
        void testConditionalBuilding() {
            boolean includeEmail = true;
            boolean filterByAge = false;
            boolean orderByName = true;

            Builder builder = DynamicQuery.builder();
            builder.select().append("id").append("name").appendIf(includeEmail, "email");
            builder.from().append("users");
            builder.where().append("status = 'active'").appendIf(filterByAge, "AND age > 18");
            builder.orderBy().appendIf(orderByName, "name ASC");
            String sql = builder.build();

            assertTrue(sql.contains("email"));
            assertTrue(!sql.contains("age > 18"));
            assertTrue(sql.contains("ORDER BY name ASC"));
        }

        // Covers clause builders when the conditional branch is the first text appended.
        @Test
        void testConditionalClauseBuilders_EmptyInitialState() {
            Builder builder = DynamicQuery.builder();
            builder.select().appendIfOrElse(false, "id", "user_id");
            builder.from().appendIfOrElse(false, "archived_users", "active_users");
            builder.where().appendIfOrElse(false, "status = 'archived'", "status = 'active'");
            builder.groupBy().appendIfOrElse(false, "archived_region", "active_region");
            builder.having().appendIfOrElse(false, "COUNT(*) > 100", "COUNT(*) > 0");
            builder.orderBy().appendIfOrElse(false, "created_at DESC", "user_id ASC");

            String sql = builder.build();

            assertTrue(sql.contains("SELECT user_id"));
            assertTrue(sql.contains("FROM active_users"));
            assertTrue(sql.contains("WHERE status = 'active'"));
            assertTrue(sql.contains("GROUP BY active_region"));
            assertTrue(sql.contains("HAVING COUNT(*) > 0"));
            assertTrue(sql.contains("ORDER BY user_id ASC"));
        }
    }

    @Nested
    class Lifecycle {

        @Test
        void testBuilderMethodsRejectUseAfterBuild() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.build();

            // Clause accessors must not return null or resurrect fresh clause buffers.
            assertThrows(IllegalStateException.class, builder::select);
            assertThrows(IllegalStateException.class, builder::from);
            assertThrows(IllegalStateException.class, builder::where);
            assertThrows(IllegalStateException.class, builder::groupBy);
            assertThrows(IllegalStateException.class, builder::having);
            assertThrows(IllegalStateException.class, builder::orderBy);

            // Pagination methods must not silently write into a fresh, leaked moreParts buffer.
            assertThrows(IllegalStateException.class, () -> builder.limit(10));
            assertThrows(IllegalStateException.class, () -> builder.limit(10, 20));
            assertThrows(IllegalStateException.class, () -> builder.offset(20));
            assertThrows(IllegalStateException.class, () -> builder.offsetRows(20));
            assertThrows(IllegalStateException.class, () -> builder.fetchNextRows(10));
            assertThrows(IllegalStateException.class, () -> builder.fetchFirstRows(10));

            // Set operations.
            assertThrows(IllegalStateException.class, () -> builder.union("SELECT id FROM archived_users"));
            assertThrows(IllegalStateException.class, () -> builder.unionAll("SELECT id FROM temp_users"));
            assertThrows(IllegalStateException.class, () -> builder.intersect("SELECT id FROM premium_users"));
            assertThrows(IllegalStateException.class, () -> builder.except("SELECT id FROM blocked_users"));
            assertThrows(IllegalStateException.class, () -> builder.minus("SELECT id FROM inactive_users"));

            // Raw appends (appendIf throws even when the condition is false: reuse itself is the misuse).
            assertThrows(IllegalStateException.class, () -> builder.append("FOR UPDATE"));
            assertThrows(IllegalStateException.class, () -> builder.appendIf(true, "FOR UPDATE"));
            assertThrows(IllegalStateException.class, () -> builder.appendIf(false, "FOR UPDATE"));
            assertThrows(IllegalStateException.class, () -> builder.appendIfOrElse(true, "LIMIT 10", "LIMIT 100"));

            // And build() itself still rejects a second call.
            assertThrows(IllegalStateException.class, builder::build);
        }

        @Test
        void testBuildTwice_secondCallThrowsISE() {
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.build();
            assertThrows(IllegalStateException.class, b::build);
        }

        @Test
        void testClauseAppendsRejectBuildDuringInputSnapshot() {
            for (final String clause : List.of("SELECT", "FROM", "GROUP BY", "ORDER BY")) {
                final Builder builder = DynamicQuery.builder();
                builder.select().append("id");
                final Collection<String> columns = new AbstractCollection<>() {
                    @Override
                    public Iterator<String> iterator() {
                        assertEquals("SELECT id", builder.build());
                        return List.of("name").iterator();
                    }

                    @Override
                    public int size() {
                        return 1;
                    }
                };

                assertThrows(IllegalStateException.class, () -> {
                    switch (clause) {
                        case "SELECT" -> builder.select().append(columns);
                        case "FROM" -> builder.from().append(columns);
                        case "GROUP BY" -> builder.groupBy().append(columns);
                        case "ORDER BY" -> builder.orderBy().append(columns);
                    }
                }, clause);
            }

            final Builder builder = DynamicQuery.builder();
            final Map<String, String> aliases = new AbstractMap<>() {
                @Override
                public Set<Entry<String, String>> entrySet() {
                    assertEquals("", builder.build());
                    return Map.of("name", "label").entrySet();
                }
            };
            assertThrows(IllegalStateException.class, () -> builder.select().append(aliases));
        }

        @Test
        void testClauseBuildersRejectMutationAfterBuild() {
            Builder builder = DynamicQuery.builder();
            DynamicQuery.SelectClause select = builder.select();
            DynamicQuery.FromClause from = builder.from();
            DynamicQuery.WhereClause where = builder.where();
            DynamicQuery.GroupByClause groupBy = builder.groupBy();
            DynamicQuery.HavingClause having = builder.having();
            DynamicQuery.OrderByClause orderBy = builder.orderBy();

            select.append("*");
            from.append("users");
            where.append("active = true");
            groupBy.append("region");
            having.append("COUNT(*) > 0");
            orderBy.append("id ASC");

            builder.build();

            assertThrows(IllegalStateException.class, () -> select.append("name"));
            assertThrows(IllegalStateException.class, () -> from.append("orders"));
            assertThrows(IllegalStateException.class, () -> where.and("id = 1"));
            assertThrows(IllegalStateException.class, () -> groupBy.append("department"));
            assertThrows(IllegalStateException.class, () -> having.or("COUNT(*) > 10"));
            assertThrows(IllegalStateException.class, () -> orderBy.append("name ASC"));
        }

        @Test
        void testRetainedClauseNoOpMethodsRejectUseAfterBuild() {
            Builder builder = DynamicQuery.builder();
            DynamicQuery.SelectClause select = builder.select().append("region");
            DynamicQuery.FromClause from = builder.from().append("sales");
            DynamicQuery.WhereClause where = builder.where().append("active = true");
            DynamicQuery.GroupByClause groupBy = builder.groupBy().append("region");
            DynamicQuery.HavingClause having = builder.having().append("COUNT(*) > 0");
            DynamicQuery.OrderByClause orderBy = builder.orderBy().append("region");

            builder.build();

            assertThrows(IllegalStateException.class, () -> select.append(Collections.emptyList()));
            assertThrows(IllegalStateException.class, () -> select.append(Collections.emptyMap()));
            assertThrows(IllegalStateException.class, () -> select.appendIf(false, null));
            assertThrows(IllegalStateException.class, () -> from.append(Collections.emptyList()));
            assertThrows(IllegalStateException.class, () -> from.appendIf(false, null));
            assertThrows(IllegalStateException.class, () -> where.appendIf(false, null));
            assertThrows(IllegalStateException.class, () -> groupBy.append(Collections.emptyList()));
            assertThrows(IllegalStateException.class, () -> groupBy.appendIf(false, null));
            assertThrows(IllegalStateException.class, () -> having.appendIf(false, null));
            assertThrows(IllegalStateException.class, () -> orderBy.append(Collections.emptyList()));
            assertThrows(IllegalStateException.class, () -> orderBy.appendIf(false, null));

            // Lifecycle errors take precedence over argument validation after the owning builder is closed.
            assertThrows(IllegalStateException.class, () -> select.append((String) null));
            assertThrows(IllegalStateException.class, () -> from.append((String) null));
            assertThrows(IllegalStateException.class, () -> where.append(null));
            assertThrows(IllegalStateException.class, () -> groupBy.append((String) null));
            assertThrows(IllegalStateException.class, () -> having.append(null));
            assertThrows(IllegalStateException.class, () -> orderBy.append((String) null));
        }

        @Test
        void testDynamicQueryChecksClauseStateBeforeArguments() {
            final DynamicQuery.Builder builder = DynamicQuery.builder();
            assertThrows(IllegalStateException.class, () -> builder.from().join(null, null));
            assertThrows(IllegalStateException.class, () -> builder.where().appendPlaceholders(-1, null, null));
            assertThrows(IllegalStateException.class, () -> builder.having().appendPlaceholders(-1, null, null));

            builder.select().append("id");
            builder.from().append("users");
            builder.where().append("id IN ");
            assertThrows(IllegalArgumentException.class, () -> builder.where().appendPlaceholders(0, null, null));
            builder.where().appendPlaceholders(1, "(", ")");
            assertEquals("SELECT id FROM users WHERE id IN (?)", builder.build());
            assertThrows(IllegalStateException.class, () -> builder.limit(-1));
        }

        @Test
        void testDynamicQueryPreservesOptionalNullsAndChecksClosedStateFirst() {
            final DynamicQuery.Builder builder = DynamicQuery.builder();
            builder.select().append((Collection<String>) null).append((Map<String, String>) null).appendIf(false, null).append("id");
            builder.from().append((Collection<String>) null).append("people");
            builder.appendIf(false, null);
            assertEquals("SELECT id FROM people", builder.build());
            assertThrows(IllegalStateException.class, () -> builder.select().append((Collection<String>) null));
        }

        @Test
        void testClauseBuilderCloseIsIdempotent() {
            DynamicQuery.OrderByClause clause = new DynamicQuery.OrderByClause(new StringBuilder());
            clause.append("id ASC");

            clause.close();
            clause.close(); // second close must be a no-op

            assertThrows(IllegalStateException.class, () -> clause.append("name ASC"));
        }

        @Test
        void testEmptyDynamicClauseHandlesReleaseTheirBuffers() {
            final DynamicQuery.Builder builder = DynamicQuery.builder();
            final List<DynamicQuery.ClauseBuilder> clauses = List.of(builder.select(), builder.from(), builder.where(), builder.groupBy(), builder.having(),
                    builder.orderBy());

            assertEquals("", builder.build());

            for (final DynamicQuery.ClauseBuilder clause : clauses) {
                assertNull(clause.sb);
            }
        }

        @Test
        void testRetainedDynamicClauseHandlesReleaseTheirBuffersAfterBuild() {
            final DynamicQuery.Builder builder = DynamicQuery.builder();
            final DynamicQuery.SelectClause select = builder.select().append("category");
            final DynamicQuery.FromClause from = builder.from().append("events");
            final DynamicQuery.WhereClause where = builder.where().append("active = ?");
            final DynamicQuery.GroupByClause groupBy = builder.groupBy().append("category");
            final DynamicQuery.HavingClause having = builder.having().append("COUNT(*) > ?");
            final DynamicQuery.OrderByClause orderBy = builder.orderBy().append("category");

            assertEquals("SELECT category FROM events WHERE active = ? GROUP BY category HAVING COUNT(*) > ? ORDER BY category", builder.build());

            for (final DynamicQuery.ClauseBuilder clause : List.of(select, from, where, groupBy, having, orderBy)) {
                assertNull(clause.sb, "A retained closed clause must not keep a recycled SQL buffer alive");
                clause.close();
                assertThrows(IllegalStateException.class, clause::assertNotClosed);
            }

            assertThrows(IllegalStateException.class, () -> select.append("id"));
            assertThrows(IllegalStateException.class, () -> from.append("other_events"));
            assertThrows(IllegalStateException.class, () -> where.and("id = ?"));
            assertThrows(IllegalStateException.class, () -> groupBy.append("id"));
            assertThrows(IllegalStateException.class, () -> having.or("COUNT(*) = ?"));
            assertThrows(IllegalStateException.class, () -> orderBy.append("id"));
            assertThrows(IllegalStateException.class, builder::build);
        }

        @Test
        void testStandaloneClausesReleaseBuffersAndKeepTheirBoundaries() {
            final Builder single = DynamicQuery.builder();
            final String large = "memo = '" + "x".repeat(100_000) + "'";
            final var where = single.where().append(large);
            assertEquals("WHERE " + large, single.build());
            assertThrows(IllegalStateException.class, () -> where.append("x"));
            assertThrows(IllegalStateException.class, single::build);
            final Builder partial = DynamicQuery.builder();
            partial.from();
            partial.where().append("active = 1 -- note");
            partial.groupBy().append("id");
            partial.orderBy().append("id");
            assertEquals("WHERE active = 1 -- note\n GROUP BY id ORDER BY id", partial.build());
            final Builder empty = DynamicQuery.builder();
            final var unused = empty.where();
            assertEquals("", empty.build());
            assertThrows(IllegalStateException.class, () -> unused.append("x"));
        }

        @Test
        void testWhereOnlyBuildClosesTheBuilder() {
            // Single-clause build without touching select() works and closes builder cleanly.
            final Builder whereOnly = DynamicQuery.builder();
            whereOnly.where().append("id = ?");
            assertEquals("WHERE id = ?", whereOnly.build());
            assertThrows(IllegalStateException.class, whereOnly::build);
        }
    }

    @Nested
    class ClauseBuffers {

        private static final String EXPECTED_SQL = "SELECT u.id, u.name AS user_name, COUNT(o.id) AS order_count FROM users u"
                + " LEFT JOIN orders o ON o.user_id = u.id WHERE u.active = ? AND u.age > ? GROUP BY u.id, u.name HAVING COUNT(o.id) > ?"
                + " ORDER BY u.name ASC LIMIT 10 OFFSET 20";

        @Test
        void testBuildLargeMixedWidthClausesPreservesOrderAndClosesHandles() {
            final String projection = "x + ".repeat(1024) + "1";
            final String predicate = "note = '" + "\u4e2d".repeat(2048) + "' -- trailing";
            final String groups = "x, ".repeat(1024) + "id";
            final String havingText = "SUM(x) > " + "1 + ".repeat(1024) + "0";
            final String ordering = "x, ".repeat(1024) + "id DESC";
            final Builder builder = DynamicQuery.builder();

            // Invoke the APIs out of SQL order and force widening after an ASCII SELECT prefix.
            builder.append("FOR UPDATE").offset(Integer.MAX_VALUE).limit(1000);
            final DynamicQuery.OrderByClause orderBy = builder.orderBy().append(ordering);
            builder.unionAll("SELECT 1");
            final DynamicQuery.HavingClause having = builder.having().append(havingText);
            final DynamicQuery.GroupByClause groupBy = builder.groupBy().append(groups);
            final DynamicQuery.WhereClause where = builder.where().append(predicate);
            final DynamicQuery.FromClause from = builder.from().append("records");
            final DynamicQuery.SelectClause select = builder.select().append(projection);

            assertEquals("SELECT " + projection + " FROM records WHERE " + predicate + "\n GROUP BY " + groups + " HAVING " + havingText
                    + " UNION ALL SELECT 1 ORDER BY " + ordering + " LIMIT 1000 OFFSET 2147483647 FOR UPDATE", builder.build());
            for (final DynamicQuery.ClauseBuilder clause : List.of(select, from, where, groupBy, having, orderBy)) {
                assertNull(clause.sb);
                assertThrows(IllegalStateException.class, clause::assertNotClosed);
            }
            assertThrows(IllegalStateException.class, builder::from);
        }

        @Test
        void testConcurrentBuildsRenderIdenticalSqlOnEveryThread() throws Exception {
            assertEquals(EXPECTED_SQL, buildSampleQuery());

            final int threadCount = 8;
            final int buildsPerThread = 3000;
            final ExecutorService pool = Executors.newFixedThreadPool(threadCount);

            try {
                final List<Future<Integer>> results = new ArrayList<>();

                for (int t = 0; t < threadCount; t++) {
                    results.add(pool.submit(() -> {
                        int mismatches = 0;

                        for (int i = 0; i < buildsPerThread; i++) {
                            if (!EXPECTED_SQL.equals(buildSampleQuery())) {
                                mismatches++;
                            }
                        }

                        return mismatches;
                    }));
                }

                for (final Future<Integer> result : results) {
                    assertEquals(0, result.get(2, TimeUnit.MINUTES));
                }
            } finally {
                pool.shutdownNow();
            }
        }

        @Test
        void testDebugLoggingReportsCompletedSqlLength() {
            final var records = QueryTestSupport.captureLogs(DynamicQuery.class, () -> assertEquals(EXPECTED_SQL, buildSampleQuery()));
            assertTrue(records.stream().anyMatch(record -> record.getMessage().contains("Built dynamic SQL metadata")));
        }

        private static String buildSampleQuery() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("u.id").append("u.name", "user_name").append("COUNT(o.id)", "order_count");
            builder.from().append("users", "u").leftJoin("orders o", "o.user_id = u.id");
            builder.where().append("u.active = ?").and("u.age > ?");
            builder.groupBy().append("u.id").append("u.name");
            builder.having().append("COUNT(o.id) > ?");
            builder.orderBy().append("u.name ASC");
            builder.limit(10, 20);
            return builder.build();
        }
    }

    @Nested
    class Placeholders {

        @Test
        void testAppendPlaceholdersIsAHardRename() throws NoSuchMethodException {
            assertEquals(DynamicQuery.WhereClause.class, DynamicQuery.WhereClause.class.getMethod("appendPlaceholders", int.class).getReturnType());
            assertEquals(DynamicQuery.HavingClause.class, DynamicQuery.HavingClause.class.getMethod("appendPlaceholders", int.class).getReturnType());

            assertThrows(NoSuchMethodException.class, () -> DynamicQuery.WhereClause.class.getMethod("placeholders", int.class));
            assertThrows(NoSuchMethodException.class, () -> DynamicQuery.HavingClause.class.getMethod("placeholders", int.class));
        }

        @Test
        void testWhereAppendPlaceholdersRequireInitializedClause() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            DynamicQuery.WhereClause where = builder.where();

            // Without a prior append/and/or, placeholders would emit "... FROM users ?, ?, ?".
            assertThrows(IllegalStateException.class, () -> where.appendPlaceholders(3));
            assertThrows(IllegalStateException.class, () -> where.appendPlaceholders(3, "(", ")"));

            // Clause state is checked before argument validation.
            assertThrows(IllegalStateException.class, () -> where.appendPlaceholders(-1));
            assertThrows(IllegalStateException.class, () -> where.appendPlaceholders(3, null, ")"));

            // Once initialized, placeholders work as before.
            where.append("id IN ").appendPlaceholders(2, "(", ")");
            assertEquals("SELECT * FROM users WHERE id IN (?, ?)", builder.build());
        }

        @Test
        void testWhereRepeatQuestionMark() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.where().append("id IN (").appendPlaceholders(3).append(")");
            String sql = builder.build();
            assertEquals("SELECT * FROM users WHERE id IN (?, ?, ? )", sql);
        }

        @Test
        void testAppendPlaceholders_nZero_emitsNothing() {
            // appendPlaceholders(0) should write nothing to the buffer.
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.where().append("id IN (").appendPlaceholders(0); // adds nothing after "("
            // Then we'd usually close with ")" via raw append
            b.where().append(")");
            String sql = b.build();
            assertEquals("SELECT * FROM t WHERE id IN ( )", sql);
        }

        @Test
        void testAppendPlaceholders_cachedAndLargeNonCachedSequences() {
            for (final int count : new int[] { 30, 31, 50, 100, 150, 1000, 1200 }) {
                final String expectedPlaceholders = QueryUtil.placeholders(count);

                final Builder whereBuilder = DynamicQuery.builder();
                whereBuilder.select().append("*");
                whereBuilder.from().append("t");
                whereBuilder.where().append("id IN ").appendPlaceholders(count, "(", ")");
                assertEquals("SELECT * FROM t WHERE id IN (" + expectedPlaceholders + ")", whereBuilder.build(), "where count=" + count);

                final Builder havingBuilder = DynamicQuery.builder();
                havingBuilder.select().append("dept");
                havingBuilder.from().append("t");
                havingBuilder.groupBy().append("dept");
                havingBuilder.having().append("COUNT(*) IN ").appendPlaceholders(count, "(", ")");
                assertEquals("SELECT dept FROM t GROUP BY dept HAVING COUNT(*) IN (" + expectedPlaceholders + ")", havingBuilder.build(),
                        "having count=" + count);
            }
        }

        @Test
        void testAppendPlaceholdersNonCachedAndCachedBoundaries() {
            for (final int count : new int[] { 31, 38, 39, 40, 64, 65, 200, 300, 500, 2000 }) {
                final String expectedList = String.join(", ", Collections.nCopies(count, "?"));

                final Builder oneArg = DynamicQuery.builder();
                oneArg.select().append("*");
                oneArg.from().append("t");
                oneArg.where().append("id IN (").appendPlaceholders(count);
                assertEquals("SELECT * FROM t WHERE id IN (" + expectedList, oneArg.build());

                final Builder threeArg = DynamicQuery.builder();
                threeArg.select().append("*");
                threeArg.from().append("t");
                threeArg.groupBy().append("g");
                threeArg.where().append("id IN").appendPlaceholders(count, " (", ")");
                threeArg.having().append("COUNT(*) IN").appendPlaceholders(count, " (", ") -- end");
                assertEquals("SELECT * FROM t WHERE id IN (" + expectedList + ") GROUP BY g HAVING COUNT(*) IN (" + expectedList + ") -- end\n",
                        threeArg.build());
            }
        }

        @Test
        void testAppendPlaceholdersNegative_throwsIAE() {
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            var w = b.where().append("x");
            assertThrows(IllegalArgumentException.class, () -> w.appendPlaceholders(-1));
            assertThrows(IllegalArgumentException.class, () -> w.appendPlaceholders(-1, "(", ")"));
        }

        @Test
        void testWhereRepeatQuestionMarkWithPrefixPostfix() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("users");
            builder.where().append("status IN ").appendPlaceholders(2, "(", ")");
            String sql = builder.build();
            assertEquals("SELECT * FROM users WHERE status IN (?, ?)", sql);
        }

        @ParameterizedTest
        @CsvSource({ "1, 'SELECT * FROM t WHERE id IN (?)'", "3, 'SELECT * FROM t WHERE id IN (?, ?, ?)'" })
        void testAppendPlaceholdersUsesSeparatorsOnlyBetweenMarkers(final int count, final String expectedSql) {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("*");
            builder.from().append("t");
            builder.where().append("id IN ").appendPlaceholders(count, "(", ")");
            assertEquals(expectedSql, builder.build());
        }

        @Test
        void testAppendPlaceholdersWithPrefixPostfix_nZero_emitsNeitherPrefixNorPostfix() {
            // Documented: "If placeholderCount is 0, neither prefix nor postfix is appended."
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.where().append("x").appendPlaceholders(0, "(", ")");
            String sql = b.build();
            assertEquals("SELECT * FROM t WHERE x", sql);
        }

        @Test
        void testAppendPlaceholdersNullPrefixOrPostfix_throws() {
            Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            var w = b.where().append("x");
            assertThrows(IllegalArgumentException.class, () -> w.appendPlaceholders(3, null, ")"));
            assertThrows(IllegalArgumentException.class, () -> w.appendPlaceholders(3, "(", null));
        }

        @Test
        void testPlaceholderFramesAfterBalancedCommentsKeepAllMarkers() {
            // A dialect may see an unmatched quote in a bracketed name, either within WHERE or
            // carried in from SELECT. A balanced block still cannot hide any of these markers.
            for (final boolean inWhere : List.of(false, true)) {
                final Builder builder = DynamicQuery.builder();
                final String name = "[Customer's Name] /* first */ /* second */";
                builder.select().append(inWhere ? "*" : name);
                builder.from().append("users");
                final DynamicQuery.WhereClause where = builder.where().append(inWhere ? name : "id");
                where.appendPlaceholders(1, " = ", "");
                for (int i = 0; i < 5000; i++) {
                    where.appendPlaceholders(1, " OR id = ", "");
                }
                final String expected = "SELECT " + (inWhere ? "*" : name) + " FROM users WHERE " + (inWhere ? name : "id") + " = ?";
                assertEquals(expected + " OR id = ?".repeat(5000), builder.build());
            }
        }

        @Test
        void testPlaceholderFramesCannotHideMarkersInsideBlockComments() {
            final Builder builder = DynamicQuery.builder();
            final DynamicQuery.WhereClause where = builder.where().append("score /");
            assertThrows(IllegalArgumentException.class, () -> where.appendPlaceholders(1, "* ", " */"));
            assertThrows(IllegalArgumentException.class, () -> where.appendPlaceholders(1, " /* ", " */"));
            assertThrows(IllegalArgumentException.class, () -> where.appendPlaceholders(1, " ", " /*"));
            where.appendPlaceholders(0, " /* ", " /*").appendPlaceholders(1, " ", " > 0");

            final DynamicQuery.HavingClause having = builder.having().append("COUNT(*) > ");
            assertThrows(IllegalArgumentException.class, () -> having.appendPlaceholders(1, "", " /*"));
            having.appendPlaceholders(1);
            assertEquals("WHERE score / ? > 0 HAVING COUNT(*) > ?", builder.build());
        }

        @Test
        void testCrossFragmentBlockAndLineCommentAndLargePlaceholderBoundaries() {
            // Cross-fragment quote pairing exposing an unclosed /* in FROM rolls back the buffer cleanly.
            final Builder fromBlock = DynamicQuery.builder();
            fromBlock.select().append("*");
            fromBlock.from().append("t 'a");
            assertThrows(IllegalArgumentException.class, () -> fromBlock.from().join("u 'b /*'", "1 = 1"));
            assertEquals("SELECT * FROM t 'a", fromBlock.build());

            // Cross-fragment quote pairing exposing "--" in WHERE terminates the line comment with '\n'.
            final Builder whereLine = DynamicQuery.builder();
            whereLine.select().append("*");
            whereLine.from().append("t");
            whereLine.where().append("x = 'a").and("' -- trailing");
            whereLine.orderBy().append("id");
            assertEquals("SELECT * FROM t WHERE x = 'a AND ' -- trailing\n ORDER BY id", whereLine.build());

            // Chunked > 1000 placeholder sequence matches exact count.
            final Builder large = DynamicQuery.builder();
            large.select().append("id");
            large.from().append("t");
            large.where().append("id IN").appendPlaceholders(2005, " (", ")");
            final String built = large.build();
            assertEquals(2005, built.chars().filter(ch -> ch == '?').count());
            assertTrue(built.endsWith("?)"));
        }

        // A '*' after the '/' that closed an earlier "*/" opens no block comment, so its "--" comment gets a line feed.
        @Test
        void testPlaceholderPrefixStarAfterClosedBlockCommentGetsLineFeed() {
            final Builder b = DynamicQuery.builder();
            b.select().append("*");
            b.from().append("t");
            b.where().append("x = 1 /* note */").appendPlaceholders(1, "* -- c ", "").and("tenant = 1");
            b.orderBy().append("id");
            final String sql = b.build();
            assertTrue(sql.contains("-- c \n?"), sql);
            assertEquals("SELECT * FROM t WHERE x = 1 /* note */* -- c \n? AND tenant = 1 ORDER BY id", sql);
        }

        // A placeholder prefix glued to the previous fragment can continue its last bracket identifier or dollar tag.
        @Test
        void testPlaceholderPrefixContinuingPreviousTokenGetsLineFeed() {
            // SQL Server: "[a]]'] -- c'" is the identifier [a]]'] followed by a comment.
            final Builder bracket = DynamicQuery.builder();
            bracket.select().append("*");
            bracket.from().append("t");
            bracket.where().append("[a]").appendPlaceholders(1, "]'] -- c'", "");
            bracket.orderBy().append("id");
            assertEquals("SELECT * FROM t WHERE [a]]'] -- c'\n? ORDER BY id", bracket.build());

            // PostgreSQL: "$a$ ' $a$" is a dollar-quoted string followed by a comment.
            final Builder dollar = DynamicQuery.builder();
            dollar.select().append("*");
            dollar.from().append("t");
            dollar.where().append("x = $a").appendPlaceholders(1, "$ ' $a$ -- c '", "");
            dollar.orderBy().append("id");
            assertEquals("SELECT * FROM t WHERE x = $a$ ' $a$ -- c '\n? ORDER BY id", dollar.build());

            // A name glued before "E'" keeps the E from starting an E-string, so its backslash escapes nothing and "--" is a comment.
            final Builder unprefixed = DynamicQuery.builder();
            unprefixed.select().append("*");
            unprefixed.from().append("t");
            unprefixed.where().append("a = x").appendPlaceholders(1, "E'\\' -- c", "");
            unprefixed.orderBy().append("id");
            assertEquals("SELECT * FROM t WHERE a = xE'\\' -- c\n? ORDER BY id", unprefixed.build());

            // A prefix after a space, and a postfix after the '?' it follows, are read on their own.
            final Builder spaced = DynamicQuery.builder();
            spaced.select().append("*");
            spaced.from().append("t");
            spaced.where().append("id IN").appendPlaceholders(2, " ('a', ", ") AND n = '--'");
            spaced.orderBy().append("id");
            assertEquals("SELECT * FROM t WHERE id IN ('a', ?, ?) AND n = '--' ORDER BY id", spaced.build());

            // A glued prefix that continues no token ("LIKE'%'" holds no E-string) is read on its own too: rescanning the whole
            // clause for each of these took about 85 s for 20,000 of them.
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                final Builder like = DynamicQuery.builder();
                like.select().append("*");
                like.from().append("t");
                final DynamicQuery.WhereClause where = like.where().append("1 = 0");

                for (int i = 0; i < 20_000; i++) {
                    where.or("name LIKE").appendPlaceholders(1, "'%' || ", " || '%'");
                }

                final String sql = like.build();
                assertTrue(sql.startsWith("SELECT * FROM t WHERE 1 = 0 OR name LIKE'%' || ? || '%' OR name LIKE'%' || ? || '%' OR "), sql.substring(0, 80));
                assertTrue(sql.endsWith(" OR name LIKE'%' || ? || '%'"));
            });
        }

        @Test
        void testHavingAppendPlaceholdersRequireInitializedClause() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("region");
            builder.from().append("sales");
            builder.groupBy().append("region");
            DynamicQuery.HavingClause having = builder.having();

            // Without a prior append/and/or, placeholders would emit "... GROUP BY region ?, ?".
            assertThrows(IllegalStateException.class, () -> having.appendPlaceholders(2));
            assertThrows(IllegalStateException.class, () -> having.appendPlaceholders(2, "(", ")"));

            // Clause state is checked before argument validation.
            assertThrows(IllegalStateException.class, () -> having.appendPlaceholders(-1));
            assertThrows(IllegalStateException.class, () -> having.appendPlaceholders(2, "(", null));

            // Once initialized, placeholders work as before.
            having.append("COUNT(*) IN ").appendPlaceholders(2, "(", ")");
            assertEquals("SELECT region FROM sales GROUP BY region HAVING COUNT(*) IN (?, ?)", builder.build());
        }

        @Test
        void testHavingAppendPlaceholders() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("region");
            builder.from().append("sales");
            builder.groupBy().append("region");
            builder.having().append("COUNT(*) IN (").appendPlaceholders(3).append(")");
            String sql = builder.build();
            assertEquals("SELECT region FROM sales GROUP BY region HAVING COUNT(*) IN (?, ?, ? )", sql);
        }

        @Test
        void testHavingAppendPlaceholdersZeroEmitsNothing() {
            Builder builder = DynamicQuery.builder();
            builder.having().append("x").appendPlaceholders(0, "(", ")");
            String sql = builder.build();
            assertEquals("HAVING x", sql);
        }

        @Test
        void testHavingAppendPlaceholdersNegativeThrows() {
            Builder builder = DynamicQuery.builder();
            DynamicQuery.HavingClause having = builder.having().append("COUNT(*) IN ");
            assertThrows(IllegalArgumentException.class, () -> having.appendPlaceholders(-1));
            assertThrows(IllegalArgumentException.class, () -> having.appendPlaceholders(-1, "(", ")"));
        }

        @Test
        void testHavingAppendPlaceholdersWithPrefixPostfix() {
            Builder builder = DynamicQuery.builder();
            builder.select().append("region");
            builder.from().append("sales");
            builder.groupBy().append("region");
            builder.having().append("COUNT(*) IN ").appendPlaceholders(2, "(", ")");
            String sql = builder.build();
            assertEquals("SELECT region FROM sales GROUP BY region HAVING COUNT(*) IN (?, ?)", sql);
        }

        @Test
        void testHavingAppendPlaceholdersNullPrefixOrPostfixThrows() {
            Builder builder = DynamicQuery.builder();
            DynamicQuery.HavingClause having = builder.having().append("COUNT(*) IN ");
            assertThrows(IllegalArgumentException.class, () -> having.appendPlaceholders(3, null, ")"));
            assertThrows(IllegalArgumentException.class, () -> having.appendPlaceholders(3, "(", null));
        }

        @Test
        void testImpossiblePlaceholderCountLeavesBothClausesUsable() {
            final Builder builder = DynamicQuery.builder();
            builder.select().append("id");
            builder.from().append("users");
            builder.where().append("id IN ");
            builder.having().append("COUNT(*) = ");

            // This many markers alone fit exactly in Integer.MAX_VALUE characters. The clause cannot fit as well.
            assertThrows(IllegalArgumentException.class, () -> builder.where().appendPlaceholders(715_827_883, "(", ")"));
            assertThrows(IllegalArgumentException.class, () -> builder.having().appendPlaceholders(Integer.MAX_VALUE));
            builder.where().appendPlaceholders(2, "(", ")");
            builder.having().appendPlaceholders(1);
            assertEquals("SELECT id FROM users WHERE id IN (?, ?) HAVING COUNT(*) = ?", builder.build());
        }

        @Test
        void testJoinedDashAndSlashCommentsExposeInvalidPlaceholderPrefixes() {
            // Joined "--" and "//" line-comment boundaries in appendFramedPlaceholders must detect exposed "/*".
            final Builder dashBoundary = DynamicQuery.builder();
            dashBoundary.where().append("x = 1 -");
            final IllegalArgumentException dashErr = assertThrows(IllegalArgumentException.class,
                    () -> dashBoundary.where().appendPlaceholders(1, "-'\n /* '", ")"));
            assertEquals("The placeholder prefix opens an unterminated block comment", dashErr.getMessage());

            final Builder slashBoundary = DynamicQuery.builder();
            slashBoundary.where().append("x = 1 /");
            final IllegalArgumentException slashErr = assertThrows(IllegalArgumentException.class,
                    () -> slashBoundary.where().appendPlaceholders(1, "/'\n /* '", ")"));
            assertEquals("The placeholder prefix opens an unterminated block comment", slashErr.getMessage());
        }

        @Test
        void testRejectedPrefixesLeaveTheOriginalPredicateUnchanged() {
            // Empty-prefix composed "/*" check: prefix and postfix are individually valid, while the earlier fragments
            // in sb already compose into an unterminated block comment ("WHERE x = 'a AND ' /* '").
            final Builder emptyPrefix = DynamicQuery.builder();
            emptyPrefix.where().append("x = 'a").and("' /* '");
            final String emptyPrefixBefore = emptyPrefix.where().sb.toString();
            final IllegalArgumentException emptyPrefixErr = assertThrows(IllegalArgumentException.class,
                    () -> emptyPrefix.where().appendPlaceholders(1, "", " */"));
            assertEquals("SQL before placeholders must not contain an unterminated block comment", emptyPrefixErr.getMessage());
            assertEquals(emptyPrefixBefore, emptyPrefix.where().sb.toString());

            final IllegalArgumentException nonEmptyPrefixErr = assertThrows(IllegalArgumentException.class,
                    () -> emptyPrefix.where().appendPlaceholders(1, " (", " */"));
            assertEquals("The placeholder prefix opens an unterminated block comment", nonEmptyPrefixErr.getMessage());
            assertEquals(emptyPrefixBefore, emptyPrefix.where().sb.toString());
        }

        @Test
        void testRepeatedPlaceholderChecksAfterIndexedMyBatisMarker() {
            for (final boolean framed : List.of(false, true)) {
                final Builder builder = DynamicQuery.builder();
                // A quoted FROM clause also causes replay of these boundaries at merge time.
                builder.from().append("\"t\"");
                builder.where().append("id = #{ids[0]}");
                for (int i = 0; i < 800; i++) {
                    if (framed) {
                        builder.where().and("x IN ").appendPlaceholders(1, "(", ")");
                    } else {
                        builder.where().and("x = ").appendPlaceholders(1);
                    }
                }
                assertEquals("FROM \"t\" WHERE id = #{ids[0]}" + (framed ? " AND x IN (?)" : " AND x = ?").repeat(800), builder.build());
            }

            // A successful prefix check cannot exempt a later context-sensitive marker.
            final Builder later = DynamicQuery.builder();
            later.where().append("id = #{ids[0]} AND x = ").appendPlaceholders(1);
            later.where().and("[a").and("b #{m[0]} ' c]");
            assertThrows(IllegalArgumentException.class, () -> later.where().appendPlaceholders(1));
        }

        @Test
        void testMyBatisMarkersCannotSpanPredicateAndPlaceholderBoundaries() {
            final Builder crossFragmentBeforePlaceholders = DynamicQuery.builder();
            crossFragmentBeforePlaceholders.where().append("a = #{x").and("b = '1'}");
            assertThrows(IllegalArgumentException.class, () -> crossFragmentBeforePlaceholders.where().appendPlaceholders(2));

            final Builder contextBeforePlaceholders = DynamicQuery.builder();
            contextBeforePlaceholders.where().append("[a").and("b #{m[0]} ' c]");
            assertThrows(IllegalArgumentException.class, () -> contextBeforePlaceholders.where().appendPlaceholders(2));

            final Builder bracketAndMarkerInFramed = DynamicQuery.builder();
            bracketAndMarkerInFramed.where().append("[a");
            assertThrows(IllegalArgumentException.class, () -> bracketAndMarkerInFramed.where().appendPlaceholders(2, " #{m[0]} ' b] AND id IN (", ")"));
        }

        @Test
        void testDynamicPlaceholdersFollowingQuotedCommentText() {
            final var local = DynamicQuery.builder();
            local.where().append("note = '/*' AND [customer's id] IN (").appendPlaceholders(2).append(")");
            assertEquals("WHERE note = '/*' AND [customer's id] IN (?, ? )", local.build());

            final var merged = DynamicQuery.builder();
            merged.select().append("[a]]b] /* ok */");
            merged.where().append("x='/*' AND y IN (").appendPlaceholders(2).append(")");
            assertEquals("SELECT [a]]b] /* ok */ WHERE x='/*' AND y IN (?, ? )", merged.build());
        }

        @Test
        void testPlaceholderPrefixIsCheckedTogetherWithThePreviousFragment() {
            for (final String head : List.of("x = 'a", "x = [a]")) {
                final var builder = DynamicQuery.builder();
                builder.where().append(head);
                final String prefix = head.endsWith("]") ? "]'] /* '" : "b' /* '";
                assertThrows(IllegalArgumentException.class, () -> builder.where().appendPlaceholders(2, prefix, " */ AND y = 1"));
                assertThrows(IllegalArgumentException.class, () -> builder.where().appendPlaceholders(2, prefix, ""));
                assertEquals("WHERE " + head, builder.build());
            }
        }

        @Test
        void testPlaceholderBoundariesAreCheckedBeforeTheClosingPostfix() {
            for (final boolean framed : List.of(true, false)) {
                final var builder = DynamicQuery.builder();
                final var where = builder.where().append("x = 'a").and("y = '/* '");
                if (framed) {
                    assertThrows(IllegalArgumentException.class, () -> where.appendPlaceholders(2, "(", ") */ AND z = 1"));
                } else {
                    assertThrows(IllegalArgumentException.class, () -> where.appendPlaceholders(2));
                }
                where.and("*/ z = 1");
                assertFalse(builder.build().contains("?"));
                final var cross = DynamicQuery.builder();
                cross.select().append("'a");
                final var clause = cross.where().append("y = '/* '");
                if (framed) {
                    clause.appendPlaceholders(2, "(", ") */ AND z = 1");
                } else {
                    clause.appendPlaceholders(2).and("*/ z = 1");
                }
                assertThrows(IllegalArgumentException.class, cross::build);
            }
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

        @Test
        void testPlaceholderChecksCoverJoinedOpenerAndMyBatisContextBranches() {
            // pendingMarkerCheck == true without prior MyBatis context (multiline marker).
            final Builder multilineMarker = DynamicQuery.builder();
            multilineMarker.where().append("a = #{x,\n y} AND b = ").appendPlaceholders(1);
            assertEquals("WHERE a = #{x,\n y} AND b = ?", multilineMarker.build());

            // hasAnyBlockOpener joined with '-', non-'-', '/', non-'/'.
            final Builder blockDash = DynamicQuery.builder();
            blockDash.where().append("a = '/*' -").appendPlaceholders(1, "- ok\n AND b = ", "");
            assertEquals("WHERE a = '/*' -- ok\n AND b = ?", blockDash.build());

            final Builder blockDashNonDash = DynamicQuery.builder();
            blockDashNonDash.where().append("a = '/*' -").appendPlaceholders(1, " 1 AND b = ", "");
            assertEquals("WHERE a = '/*' - 1 AND b = ?", blockDashNonDash.build());

            final Builder blockSlash = DynamicQuery.builder();
            blockSlash.where().append("a = '/*' /").appendPlaceholders(1, "/ ok\n AND b = ", "");
            assertEquals("WHERE a = '/*' // ok\n AND b = ?", blockSlash.build());

            final Builder blockSlashNonSlash = DynamicQuery.builder();
            blockSlashNonSlash.where().append("a = '/*' /").appendPlaceholders(1, " 2 AND b = ", "");
            assertEquals("WHERE a = '/*' / 2 AND b = ?", blockSlashNonSlash.build());

            // Split "\#{" rejected; trailing '\' or '#' with non-MyBatis prefix accepted.
            final Builder escapedMyBatis = DynamicQuery.builder();
            escapedMyBatis.where().append("a = '\\");
            assertThrows(IllegalArgumentException.class, () -> escapedMyBatis.where().appendPlaceholders(1, "#{x}", ""));
            assertEquals("WHERE a = '\\", escapedMyBatis.build());

            final Builder backslashNonMyBatis = DynamicQuery.builder();
            backslashNonMyBatis.where().append("a = '\\").appendPlaceholders(1, "' AND b = ", "");
            assertEquals("WHERE a = '\\' AND b = ?", backslashNonMyBatis.build());

            final Builder hashNonBrace = DynamicQuery.builder();
            hashNonBrace.where().append("a = '#").appendPlaceholders(1, "' AND b = ", "");
            assertEquals("WHERE a = '#' AND b = ?", hashNonBrace.build());

            // spansFragments == true with prefixHasMyBatis == true.
            final Builder spansWithMyBatis = DynamicQuery.builder();
            spansWithMyBatis.where().append("a = 'open").and("b = 'close").appendPlaceholders(1, " AND c = #{x} AND d = ", "");
            assertEquals("WHERE a = 'open AND b = 'close AND c = #{x} AND d = ?", spansWithMyBatis.build());

            // prefixHasMyBatis == true without prior context: mayContinuePrecedingToken true (E + '...) and false.
            final Builder gluedEPrefix = DynamicQuery.builder();
            gluedEPrefix.where().append("a = E").appendPlaceholders(1, "'#{x}' AND b = ", "");
            assertEquals("WHERE a = E'#{x}' AND b = ?", gluedEPrefix.build());

            final Builder plainPrefixMyBatis = DynamicQuery.builder();
            plainPrefixMyBatis.where().append("a = 1").appendPlaceholders(1, " AND b = #{x} AND c = ", "");
            assertEquals("WHERE a = 1 AND b = #{x} AND c = ?", plainPrefixMyBatis.build());
        }
    }

    private static DynamicQuery.FromClause singleArgJoin(final DynamicQuery.FromClause from, final int method, final String joinExpr) {
        return switch (method) {
            case 0 -> from.join(joinExpr);
            case 1 -> from.innerJoin(joinExpr);
            case 2 -> from.leftJoin(joinExpr);
            case 3 -> from.rightJoin(joinExpr);
            case 4 -> from.fullJoin(joinExpr);
            case 5 -> from.crossJoin(joinExpr);
            default -> from.naturalJoin(joinExpr);
        };
    }

    private static DynamicQuery.FromClause twoArgJoin(final DynamicQuery.FromClause from, final int method, final String joinExpr, final String expr) {
        return switch (method) {
            case 0 -> from.join(joinExpr, expr);
            case 1 -> from.innerJoin(joinExpr, expr);
            case 2 -> from.leftJoin(joinExpr, expr);
            case 3 -> from.rightJoin(joinExpr, expr);
            default -> from.fullJoin(joinExpr, expr);
        };
    }

    /**
     * Asserts that {@code call} is rejected with {@code expectedMessage} both as the first FROM fragment and after a table,
     * and that the rejection leaves the clause untouched (no "FROM " prefix, no ", " separator).
     */
    private static void assertFromFragmentRejected(final String expectedMessage, final Consumer<DynamicQuery.FromClause> call) {
        final Builder first = DynamicQuery.builder();
        first.select().append("*");
        assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> call.accept(first.from())).getMessage());
        first.from().append("t");
        first.where().append("x = 1");
        assertEquals("SELECT * FROM t WHERE x = 1", first.build(), expectedMessage);

        final Builder next = DynamicQuery.builder();
        next.select().append("*");
        final DynamicQuery.FromClause from = next.from().append("t");
        assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> call.accept(from)).getMessage());
        next.where().append("x = 1");
        assertEquals("SELECT * FROM t WHERE x = 1", next.build(), expectedMessage);
    }

    private static String fromWithWhere(final Consumer<DynamicQuery.FromClause> call) {
        final Builder b = DynamicQuery.builder();
        b.select().append("*");
        call.accept(b.from());
        b.where().append("x = 1");
        return b.build();
    }

    private static String buildWhereWithOrFragments(final String first, final String fragment, final int count) {
        final Builder b = DynamicQuery.builder();
        b.select().append("*");
        b.from().append("t");
        final DynamicQuery.WhereClause where = b.where();
        where.append(first);

        for (int i = 0; i < count; i++) {
            where.or(fragment);
        }

        return b.build();
    }

    // The exact rendering of these shapes: the first OR predicate exposes the '#'/"--" a reading may take for a comment, so it
    // gets the one line feed; every repetition starts from the same state and needs none.
    private static String expectedOrFragments(final String head, final String fragment, final int count) {
        final StringBuilder sb = new StringBuilder(head).append(" OR ").append(fragment).append('\n');

        for (int i = 1; i < count; i++) {
            sb.append(" OR ").append(fragment);
        }

        return sb.toString();
    }

    private static boolean continues(final String left, final String right) {
        return DynamicQuery.mayContinuePrecedingToken(new StringBuilder(left).append(right), left.length(), right);
    }
}
