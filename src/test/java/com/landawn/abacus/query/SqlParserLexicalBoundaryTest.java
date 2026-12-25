package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class SqlParserLexicalBoundaryTest {
    @Nested
    class TokenSearch {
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
    }

    @Nested
    class CommentBoundaries {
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
    class Subscripts {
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
        void testQuoteMemoAllocationForLocalAndLongSubscripts() {
            assertNull(SqlParser.quoteMemoAt("items[1]", 5, null));
            assertNull(SqlParser.quoteMemoAt("[name]", 0, null));
            final String sql = "[id]" + " ".repeat(1024) + "[name]";
            final var memo = SqlParser.quoteMemoAt(sql, 0, null);
            assertNotNull(memo);
            assertSame(memo, SqlParser.quoteMemoAt(sql, sql.lastIndexOf('['), memo));
        }
    }

    @Nested
    class HashIdentifiers {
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
    }

    @Nested
    class StatementClassification {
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
        void testNestedCommentAndArrayExpressionsAreReadQueries() {
            for (final String query : List.of("SELECT 'x\\'abc' /* nested /* hi */ */ -- '", "SELECT a--b /* outer /* inner */ /* tail */ */ FROM t",
                    "SELECT ARRAY [( SELECT 1)]", "SELECT arr[1] [( SELECT 2)]", "SELECT [subtotal (   SELECT count(*) FROM t)]")) {
                assertTrue(SqlParser.isSyntacticallyReadQuery(query), query);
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
    class DollarQuotes {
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
    class CommonTableExpressions {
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
        }
    }
}
