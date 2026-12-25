package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.pool.KeyedObjectPool;
import com.landawn.abacus.pool.PoolFactory;
import com.landawn.abacus.pool.Poolable;
import com.landawn.abacus.pool.PoolableAdapter;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.IntList;
import com.landawn.abacus.util.Strings;

public class ParsedSqlTest extends TestBase {

    @Nested
    class InputValidation {

        @Test
        void testInternalScannersRetainTheirNonnullSourcePrecondition() {
            // Public entry points validate SQL; these package helpers retain their direct-dereference contract.
            assertThrows(NullPointerException.class, () -> subscriptOpeningOffsets(null));
            assertThrows(NullPointerException.class, () -> ParsedSql.subscriptOpeningOffsets(null, null));
        }

        @ParameterizedTest
        @NullAndEmptySource
        @ValueSource(strings = "   \t")
        void testParseRejectsNullEmptyAndBlankSql(final String sql) {
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql));
        }

        @Test
        void testParse_controlCharactersOnly_throws() {
            // String.trim() strips control characters that Strings.isBlank does not treat as blank.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("\u0001"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("\u0000 \u0001"));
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

    @Nested
    class SqlNormalization {

        @Test
        void testParse_WithWhitespace() {
            ParsedSql parsed = ParsedSql.parse("  SELECT * FROM users  ");
            assertEquals("SELECT * FROM users", parsed.originalSql());
            assertEquals("SELECT * FROM users", parsed.parameterizedSql());
        }

        @Test
        void testParse_withWhitespace() {
            String sql = "  SELECT * FROM users WHERE id = :userId  ";
            ParsedSql parsed = ParsedSql.parse(sql);

            assertEquals("SELECT * FROM users WHERE id = :userId", parsed.originalSql());
            assertEquals("SELECT * FROM users WHERE id = ?", parsed.parameterizedSql());
        }

        @Test
        void testParse_NormalizedBuilderRangesKeepLiteralContentsAndLineBreaks() {
            final String[][] cases = { { " \tSELECT :id\u2003 ; \n;\u2003", "SELECT ?" }, { "SELECT ?\u2003;\u2003", "SELECT ?" },
                    { "SELECT '\u2003;'\u2003;", "SELECT '\u2003;'" }, { "SELECT 1 /* tail */", "SELECT 1" }, { "SELECT 'a'\n'b';\u2003", "SELECT 'a'\n'b'" },
                    { "SELECT 1 // c\nWHERE id = :id;\u2003", "SELECT 1 // c\nWHERE id = ?" } };
            for (final String[] c : cases) {
                assertEquals(c[1], ParsedSql.parse(c[0], null).parameterizedSql(), c[0]);
            }
        }

        @Test
        void testParse_UnchangedRenderedSqlSharesOriginalText() {
            for (final String sql : List.of("SELECT * FROM t WHERE id = ?", "SELECT ARRAY[?, ?]", "SELECT 'a'\n'b'", "SELECT " + "x".repeat(4000),
                    "\u0001SELECT ?\u0000")) {
                final ParsedSql parsed = ParsedSql.parse(sql, null);
                assertEquals(sql.trim(), parsed.parameterizedSql(), sql);
                assertSame(parsed.originalSql(), parsed.parameterizedSql(), sql);
            }
            final ParsedSql converted = ParsedSql.parse("SELECT :id", null);
            assertEquals("SELECT ?", converted.parameterizedSql());
            assertNotSame(converted.originalSql(), converted.parameterizedSql());
        }

        @Test
        void testNormalizationReusesUnchangedTextAfterTrimmingTheRebuiltForm() throws Exception {
            final var normalize = ParsedSql.class.getDeclaredMethod("normalizeSql", StringBuilder.class, String.class);
            normalize.setAccessible(true);
            final String original = "SELECT ?";

            assertSame(original, normalize.invoke(null, new StringBuilder(" \tSELECT ? \n"), original));
            assertEquals("SELECT 1", normalize.invoke(null, new StringBuilder(" \tSELECT 1 \n"), original));
        }

        @Test
        void testParse_UnrecognizedSqlKeepsTextAndMarkerSyntax() {
            final String[][] cases = { { "\u2003SET @v = :value\u2003 ;\t;\u2003", "SET @v = :value" },
                    { "\uFEFFGRANT SELECT ON t TO :role ; ;", "\uFEFFGRANT SELECT ON t TO :role" },
                    { "/* leading */ CREATE TABLE t (x VARCHAR DEFAULT '#{broken') ;", "/* leading */ CREATE TABLE t (x VARCHAR DEFAULT '#{broken')" },
                    { "SET @v = :\uD800;", "SET @v = :\uD800" }, { "; \u2003;", "" } };
            for (final String[] c : cases) {
                final ParsedSql parsed = ParsedSql.parse(c[0], null);
                assertFalse(parsed.isDataOperation(), c[0]);
                assertEquals(c[1], parsed.parameterizedSql(), c[0]);
                assertEquals(0, parsed.parameterCount(), c[0]);
                assertEquals(List.of(), parsed.namedParameters(), c[0]);
                assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), c[0]);
            }

            final String large = "CREATE TABLE t (x VARCHAR DEFAULT '" + "x".repeat(70_000) + "')";
            final ParsedSql parsed = ParsedSql.parse(large, null);
            assertSame(parsed.originalSql(), parsed.parameterizedSql());
            assertEquals(large, parsed.parameterizedSql());
            assertFalse(parsed.isDataOperation());
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @MethodSource("trailingSemicolonCases")
        void testParseStripsTrailingSemicolonsAndWhitespace(final String sql, final String expectedParameterizedSql, final int expectedParameterCount) {
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(sql.trim(), parsed.originalSql());
            assertEquals(expectedParameterizedSql, parsed.parameterizedSql());
            assertFalse(parsed.parameterizedSql().endsWith(";"), "parameterizedSql must not end with ';'");
            assertFalse(parsed.parameterizedSql().endsWith(" "), "parameterizedSql must not end with whitespace after ';' removal");
            assertEquals(expectedParameterCount, parsed.parameterCount());
        }

        // Oracle rejects a PL/SQL block without the ';' after its final END.
        @Test
        void testProceduralBlockKeepsItsFinalSemicolon() {
            for (final String sql : List.of("BEGIN p(?); END;", "begin null; end;", "DECLARE x INT; BEGIN p(:x); END \"My P\";", "-- c\nBEGIN NULL; END;",
                    "/* c */ BEGIN p('C:\\'); END;", "CREATE PROCEDURE p AS BEGIN NULL; END p;",
                    "CREATE OR REPLACE NONEDITIONABLE PROCEDURE p AS BEGIN NULL; END p;", "<<a>> <<b>> BEGIN NULL; END b;",
                    "CREATE OR REPLACE EDITIONABLE TRIGGER t BEFORE INSERT ON x BEGIN :new.id := 1; END t;", "CREATE PACKAGE p AS END p;",
                    "BEGIN NULL; END /* ; */;", "CREATE OR REPLACE PROCEDURE \"a;b\" IS BEGIN NULL; END \"a;b\";", "BEGIN p(q'[a;b]'); END /* text ; text */;",
                    "CREATE TYPE BODY t AS MEMBER FUNCTION f RETURN INT IS BEGIN RETURN CASE WHEN 1 = 1 THEN 1 END; END; END;")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
                assertFalse(parsed.isDataOperation(), sql);
                assertEquals(0, parsed.parameterCount(), sql);

                // Exactly one is kept, and none is added.
                assertEquals(sql, ParsedSql.parse("  " + sql + " ;\u2003;\n").parameterizedSql(), sql);
                final String unterminated = sql.substring(0, sql.length() - 1);
                assertEquals(unterminated, ParsedSql.parse(unterminated).parameterizedSql(), sql);
            }

            assertEquals("BEGIN NULL; END;", ParsedSql.parse("BEGIN NULL; END ; ;").parameterizedSql());
            assertEquals("<<main>> BEGIN NULL; END main;", ParsedSql.parse("<<main>> BEGIN NULL; END main;").parameterizedSql());

            // A line comment after END must not take in the kept ';'.
            for (final String lineBreak : List.of("\n", "\r\n")) {
                for (final String comment : List.of("-- done", "-- done ;", "-- ; text ; ;")) {
                    final String commented = "BEGIN NULL; END " + comment + lineBreak + ";";
                    assertEquals(commented, ParsedSql.parse(" " + commented + "\n;").parameterizedSql());
                    final String withoutTerminator = "BEGIN NULL; END " + comment;
                    assertEquals(withoutTerminator, ParsedSql.parse(withoutTerminator).parameterizedSql());
                }
            }

            // After anything else the trailing semicolons are separators.
            for (final String sql : List.of("BEGIN", "BEGIN; SELECT 1; COMMIT", "DROP TABLE x", "CREATE TYPE t AS OBJECT (a INT)",
                    "CREATE VIEW v AS SELECT CASE WHEN a = 1 THEN 1 END", "CREATE FUNCTION f(x INT) RETURNS INT RETURN CASE WHEN x > 0 THEN 1 END",
                    "CREATE VIEW function AS SELECT b AS end", "CREATE TRIGGER t BEFORE INSERT ON x FOR EACH ROW IF a THEN SET b = 1; END IF",
                    "SELECT CASE WHEN a = 1 THEN 1 END", "BEGIN LOOP EXIT; END LOOP", "MERGE INTO t USING s ON (t.id = s.id) WHEN MATCHED THEN DELETE")) {
                assertEquals(sql, ParsedSql.parse(sql + ";").parameterizedSql(), sql);
                assertEquals(sql, ParsedSql.parse(sql + "; ;").parameterizedSql(), sql);
            }
        }

        // Rebuilding from tokens collapsed the line break between adjacent string literals, which PostgreSQL then rejects.
        @Test
        void testParse_lineBreakBetweenAdjacentStringLiteralsIsKept() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE msg = 'hello '\n  'world' AND id = ?");
            assertEquals("SELECT * FROM t WHERE msg = 'hello '\n'world' AND id = ?", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());

            assertEquals("SELECT * FROM t WHERE msg = 'a'\n'b' AND id = ?",
                    ParsedSql.parse("SELECT * FROM t WHERE msg = 'a' -- c\n'b' AND id = ?").parameterizedSql());
            parsed = ParsedSql.parse("SELECT * FROM t WHERE msg = 'a'\r\n'b' AND id = :id");
            assertEquals("SELECT * FROM t WHERE msg = 'a'\n'b' AND id = ?", parsed.parameterizedSql());
            assertEquals(List.of("id"), parsed.namedParameters());

            // Without a line break between the literals, or between other tokens, whitespace still collapses to one space.
            assertEquals("SELECT * FROM t WHERE msg = 'a' 'b' AND id = ?",
                    ParsedSql.parse("SELECT * FROM t WHERE msg = 'a'   'b' AND id = ?").parameterizedSql());
            assertEquals("SELECT a, 'x' FROM t WHERE id = ?", ParsedSql.parse("SELECT a,\n  'x'\nFROM t\nWHERE id = ?").parameterizedSql());
        }

        // The line break between adjacent string literals (CR, chains, prefixed literals, comments in the gap).
        @Test
        void testParse_lineBreakBetweenAdjacentStringLiteralsVariants() {
            assertEquals("SELECT 'a'\n'b' FROM t WHERE id = ?", ParsedSql.parse("SELECT 'a'\r'b' FROM t WHERE id = ?").parameterizedSql());
            assertEquals("SELECT 'a'\n'b'\n'c' FROM t WHERE id = ?", ParsedSql.parse("SELECT 'a'\n'b'\n'c' FROM t WHERE id = ?").parameterizedSql());
            assertEquals("SELECT E'a\\n'\n'b' FROM t WHERE id = ?", ParsedSql.parse("SELECT E'a\\n'\n'b' FROM t WHERE id = ?").parameterizedSql());
            assertEquals("SELECT N'a'\n'b' FROM t WHERE id = ?", ParsedSql.parse("SELECT N'a'\n'b' FROM t WHERE id = ?").parameterizedSql());
            assertEquals("SELECT X'0F'\n'FF' FROM t WHERE id = ?", ParsedSql.parse("SELECT X'0F'\n'FF' FROM t WHERE id = ?").parameterizedSql());

            // A prefixed second literal is not a continuation, so the gap collapses.
            assertEquals("SELECT 'a' N'b' FROM t WHERE id = ?", ParsedSql.parse("SELECT 'a'\nN'b' FROM t WHERE id = ?").parameterizedSql());

            // Line breaks elsewhere do not affect a gap without one.
            assertEquals("SELECT 'a' 'b' FROM t WHERE id = ?", ParsedSql.parse("SELECT 'a' 'b'\nFROM t WHERE id = ?").parameterizedSql());
            assertEquals("SELECT 'a' 'b'\n'c' FROM t WHERE id = ?", ParsedSql.parse("SELECT 'a' 'b'\n'c' FROM t WHERE id = ?").parameterizedSql());

            // Comments in the gap.
            assertEquals("SELECT 'a'\n'b' FROM t WHERE id = ?", ParsedSql.parse("SELECT 'a' /* c */\n'b' FROM t WHERE id = ?").parameterizedSql());
            assertEquals("SELECT 'a' # c\n'b' FROM t WHERE id = ?", ParsedSql.parse("SELECT 'a' # c\n'b' FROM t WHERE id = ?").parameterizedSql());
            assertEquals("SELECT 'a' 'b' FROM t WHERE id = ?", ParsedSql.parse("SELECT 'a'/*c*/'b' FROM t WHERE id = ?").parameterizedSql());

            // A kept block comment between continued string literals must preserve the line break (SQL:2003).
            assertEquals("SELECT 'a' /* c */\n'b' FROM t WHERE id = ?",
                    ParsedSql.parse("-- Keep comments\nSELECT 'a' /* c */\n'b' FROM t WHERE id = ?").parameterizedSql());

            // Alignment across a split MyBatis binding and the "??#{" repair.
            assertEquals("SELECT x FROM t WHERE a = ? AND b = 'x' 'y' AND c = 'p'\n'q'",
                    ParsedSql.parse("SELECT x FROM t WHERE a = #{ a } AND b = 'x' 'y'\nAND c = 'p'\n'q'").parameterizedSql());
            final ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE y = 'c'\n'd' AND z = ??#{w}");
            assertEquals("SELECT * FROM t WHERE y = 'c'\n'd' AND z = ???", parsed.parameterizedSql());
            assertEquals(List.of("w"), parsed.namedParameters());
        }

        @Test
        void testParametersAfterEscapeOperandAndTempTableDropAreCounted() {
            assertEquals(2, ParsedSql.parse("SELECT a FROM t WHERE a LIKE ? ESCAPE '\\' AND b = ?").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT 1; DROP TABLE IF EXISTS #tmp; SELECT a FROM t WHERE x = ?").parameterCount());

            // The apostrophe in the comment is prose: the final literal is complete.
            assertEquals(1, ParsedSql.parse("SELECT a FROM t WHERE x = 1 # it's ok\n AND b LIKE ? ESCAPE '\\'").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT a FROM t WHERE x = 1 # it's ok\n AND b LIKE ? ESCAPE N'\\'").parameterCount());
        }

        @Test
        void testCommentedOutEscapeDoesNotEndAnEscapedString() {
            for (final String comment : List.of("-- ESCAPE", "-- ESCAPE /* note */", "# ESCAPE", "-- ESCAPE -- tail")) {
                for (final String newline : List.of("\n", "\r\n")) {
                    final String sql = "SELECT " + comment + newline + "'\\' :ghost' AS msg, :id AS id";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(List.of("id"), parsed.namedParameters(), sql);
                    assertTrue(parsed.parameterizedSql().endsWith("'\\' :ghost' AS msg, ? AS id"), sql);
                }
            }
            // A lone CR remains ambiguous across dialects.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT -- ESCAPE\r'\\' :ghost' AS msg, :id AS id"));
            // Earlier escaped literals and comments containing quotes must not interfere with a later real ESCAPE.
            final String mixed = "SELECT '-- ESCAPE', x LIKE :p ESCAPE\n'\\', -- it's ESCAPE\n'\\' :ghost', y LIKE :q ESCAPE /* c */ N'\\', :id";
            assertEquals(List.of("p", "q", "id"), ParsedSql.parse(mixed).namedParameters());
            for (final String quoted : List.of("[x--y]", "'-- ESCAPE'", "$tag$-- ESCAPE$tag$", "\"-- ESCAPE\"")) {
                final String sql = "SELECT " + quoted + ", x LIKE :p ESCAPE /* comment */ '\\', :id";
                assertEquals(List.of("p", "id"), ParsedSql.parse(sql).namedParameters(), sql);
            }
        }

        @Test
        void testCommentsBetweenEscapeAndBackslashDoNotHideBindings() {
            for (final String gap : List.of(" /* gap */ ", "/* first */ /* second */", " -- gap\n", " /* a */ -- gap\r\n /* b */ ")) {
                for (final String prefix : List.of("", "N")) {
                    final String sql = "SELECT id FROM foo WHERE name LIKE :p ESCAPE" + gap + prefix + "'\\' AND id=:id";
                    final ParsedSql named = ParsedSql.parse(sql);
                    assertEquals(List.of("p", "id"), named.namedParameters(), sql);
                    assertTrue(named.parameterizedSql().endsWith("AND id=?"), sql);
                    final String quoted = sql.replace("SELECT id", "SELECT 'ESCAPE /*', id");
                    assertEquals(List.of("p", "id"), ParsedSql.parse(quoted).namedParameters(), quoted);
                    assertEquals(2, ParsedSql.parse(sql.replace(":p", "?").replace(":id", "?")).parameterCount(), sql);
                    assertEquals(List.of("p", "id"), ParsedSql.parse(sql.replace(":p", "#{p}").replace(":id", "#{id}")).namedParameters(), sql);
                }
            }
        }

        @Test
        void testDollarQuotesKeepLiteralMarkersAndSubscriptDelimiters() {
            for (final String quote : List.of("$$", "$tag$", "$x1$", "$€$")) {
                final String literal = quote + " :x ? #{hidden} ] ' -- /*   [ " + quote;
                final String sql = "SELECT " + literal + ", ARRAY[" + literal + ", :id] FROM t WHERE k = :key";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("id", "key"), parsed.namedParameters(), sql);
                assertEquals(sql.replace(":id", "?").replace(":key", "?"), parsed.parameterizedSql(), sql);
                assertArrayEquals(new int[] { sql.indexOf("ARRAY[") + 5 }, subscriptOpeningOffsets(sql), sql);

                final String positional = "SELECT " + literal + ", ARRAY[" + literal + ", ?], ?";
                assertArrayEquals(new int[] { positional.lastIndexOf("?]"), positional.lastIndexOf('?') },
                        ParsedSql.parse(positional).positionalParameterOffsets(), positional);
            }
            assertEquals(List.of("id"), ParsedSql.parse("SELECT ARRAY[$$:x$$], :id").namedParameters());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT x$tag$, $1, :id").namedParameters());

            final ParsedSql json = ParsedSql.parse("SELECT JSON_OBJECT(:key:$$?$$) FROM t WHERE id=:id");
            assertEquals(List.of("key", "id"), json.namedParameters());
            assertEquals("SELECT JSON_OBJECT(?:$$?$$) FROM t WHERE id=?", json.parameterizedSql());
        }

        @Test
        void testLargeAlternativeLiteralKeepsFollowingBindings() {
            final String prefix = "SELECT q'[" + "it's :literal ? ".repeat(2048) + "]', ";
            final ParsedSql parsed = ParsedSql.parse(prefix + ":id FROM dual");
            assertEquals(prefix + "? FROM dual", parsed.parameterizedSql());
            assertEquals(List.of("id"), parsed.namedParameters());
            assertArrayEquals(new int[] { prefix.length() }, ParsedSql.parse(prefix + "? FROM dual").positionalParameterOffsets());
        }

        @Test
        void testOracleAlternativeQuotesIgnoreEmbeddedSubscriptDelimiters() {
            final String prefix = "SELECT ARRAY[q'[can't ] ? :literal #{text}]', ";
            final ParsedSql parsed = ParsedSql.parse(prefix + ":idx][1], :id");
            assertEquals(prefix + "?][1], ?", parsed.parameterizedSql());
            assertEquals(List.of("idx", "id"), parsed.namedParameters());

            final String sql = prefix + "?][1], ?";
            assertArrayEquals(new int[] { prefix.length(), sql.lastIndexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets());
            assertArrayEquals(new int[] { sql.indexOf('['), sql.lastIndexOf('[') }, subscriptOpeningOffsets(sql));

            assertEquals(List.of("id"), ParsedSql.parse("SELECT xq'plain', :id").namedParameters());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT q'', :id, ''").namedParameters());
            assertEquals(1, ParsedSql.parse("SELECT nq'', ? FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT q'[can't ? :text").parameterCount());
        }

        @Test
        void testOracleAlternativeQuotesKeepLiteralMarkersAndSourceOffsets() {
            for (final String literal : List.of("q'[it's :literal ? #{text}]'", "NQ'{it's } a } :literal ? #{text}}'", "nq'!can't ? -- :text !'",
                    "Q'<don't ? /* :text */>'", "q'(it's ? :text)'", "q'\uD83C\uDF15it's ? :text\uD83C\uDF15'")) {
                final String prefix = "SELECT " + literal + ", ";
                final ParsedSql named = ParsedSql.parse(prefix + ":id, :id FROM dual");
                assertEquals(List.of("id", "id"), named.namedParameters(), literal);
                assertEquals(prefix + "?, ? FROM dual", named.parameterizedSql(), literal);

                final ParsedSql positional = ParsedSql.parse(prefix + "? FROM dual");
                assertEquals(1, positional.parameterCount(), literal);
                assertArrayEquals(new int[] { prefix.length() }, positional.positionalParameterOffsets(), literal);
                assertEquals(prefix + "? FROM dual", ParsedSql.parse(prefix + "#{id} FROM dual").parameterizedSql(), literal);
            }
        }

        @Test
        void testTypedStringsAfterQKeepFollowingBindings() {
            for (final String literal : List.of("q'ordinary'", "nQ'alpha type'", "Q'123'", "Nq'_name'", "q'-42'", "q'can''t ? :text'")) {
                final String prefix = "SELECT " + literal + ", ";
                final String sql = prefix + ":id FROM t";
                assertEquals(prefix + "? FROM t", ParsedSql.parse(sql).parameterizedSql(), literal);
                assertEquals(List.of("id"), ParsedSql.parse(sql).namedParameters(), literal);
                assertTrue(SqlParser.tokenize(sql).contains(literal), literal);
                final var cursor = SqlParser.cursor(sql);
                for (final String token : List.of("SELECT", literal, ",", ":id", "FROM", "t")) {
                    assertTrue(cursor.next(), token);
                    assertEquals(token, sql.substring(cursor.startIndex(), cursor.endIndex()), literal);
                }
                assertFalse(cursor.next(), literal);

                final String subscript = "SELECT ARRAY[" + literal + ", ";
                final String positional = subscript + "?][1], ?";
                assertEquals(positional, ParsedSql.parse(subscript + ":idx][1], :id").parameterizedSql(), literal);
                assertEquals(positional, ParsedSql.parse(subscript + "#{idx}][1], #{id}").parameterizedSql(), literal);
                assertArrayEquals(new int[] { subscript.length(), positional.lastIndexOf('?') }, ParsedSql.parse(positional).positionalParameterOffsets(),
                        literal);
                assertArrayEquals(new int[] { positional.indexOf('['), positional.lastIndexOf('[') }, subscriptOpeningOffsets(positional), literal);
            }
        }

        @Test
        void testTypedStringsAfterQRespectCompleteAlternativeLiterals() {
            final String prefix = "SELECT q'aIt's :ignored a', " + "q'address', ".repeat(4096) + "q'[can't ? :text]', ";
            final ParsedSql parsed = ParsedSql.parse(prefix + ":id");
            assertEquals(prefix + "?", parsed.parameterizedSql());
            assertEquals(List.of("id"), parsed.namedParameters());

            // Missing 'a' closers in one query must not affect a different source using that delimiter.
            assertEquals(List.of("key"), ParsedSql.parse("SELECT Nq'aIt's :ignored a', :key").namedParameters());
            final String arrays = "SELECT " + "ARRAY[q'ordinary'], ".repeat(1024) + "ARRAY[q'ordinary', ";
            assertEquals(arrays + "?]", ParsedSql.parse(arrays + ":id]").parameterizedSql());
        }

        @Test
        void testUnicodeTypeNamesEndingInQKeepFollowingParametersVisible() {
            for (final String type : List.of("e\u0301q", "e\u0301NQ", "\uD801\uDC00q", "\uD801\uDC00nq")) {
                final String prefix = "SELECT " + type + "'plain', ";
                final ParsedSql named = ParsedSql.parse(prefix + ":id FROM t");
                assertEquals(List.of("id"), named.namedParameters(), type);
                assertEquals(prefix + "? FROM t", named.parameterizedSql(), type);
                assertArrayEquals(new int[] { prefix.length() }, ParsedSql.parse(prefix + "? FROM t").positionalParameterOffsets(), type);
                assertTrue(SqlParser.tokenize(prefix + "#{id} FROM t").contains("#{id}"), type);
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

        @ParameterizedTest(name = "Truncated PL/SQL header {0}")
        @ValueSource(strings = { "<<", "<<main", "<<main>>", "CREATE", "CREATE OR REPLACE", "BEGIN /* open" })
        void testPartialProceduralHeaderDoesNotInventATerminator(final String header) {
            final ParsedSql parsed = ParsedSql.parse(header + ";");
            assertFalse(parsed.isDataOperation());
            assertEquals(header, parsed.parameterizedSql());
            assertEquals(0, parsed.parameterCount());
        }

        @Test
        void testProceduralBlockWithArithmeticAndNumericEndLabel() {
            final ParsedSql withArithmetic = ParsedSql.parse("BEGIN x := 10 - 4 / 2; END;");
            assertFalse(withArithmetic.isDataOperation());
            assertEquals("BEGIN x := 10 - 4 / 2; END;", withArithmetic.parameterizedSql());
            assertEquals(0, withArithmetic.parameterCount());

            final ParsedSql numericLabel = ParsedSql.parse("BEGIN NULL; END 123;");
            assertFalse(numericLabel.isDataOperation());
            assertEquals("BEGIN NULL; END 123", numericLabel.parameterizedSql());
            assertEquals(0, numericLabel.parameterCount());
        }

        private static Stream<Arguments> trailingSemicolonCases() {
            return Stream.of(Arguments.of("SELECT * FROM users;", "SELECT * FROM users", 0),
                    Arguments.of("SELECT * FROM users WHERE id = :userId;", "SELECT * FROM users WHERE id = ?", 1),
                    Arguments.of("SELECT * FROM users   ;", "SELECT * FROM users", 0),
                    Arguments.of("SELECT * FROM users WHERE id = :userId   ;", "SELECT * FROM users WHERE id = ?", 1),
                    Arguments.of("SELECT ';' AS sep FROM dual;;", "SELECT ';' AS sep FROM dual", 0),
                    Arguments.of("SELECT * FROM users ;  ;  ", "SELECT * FROM users", 0), Arguments.of("SELECT * FROM users;;", "SELECT * FROM users", 0));
        }
    }

    @Nested
    class CommentPreservation {

        @Test
        void testParse_WithComments() {
            ParsedSql parsed = ParsedSql.parse("-- Comment\nSELECT * FROM users WHERE id = :id");
            assertNotNull(parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
        }

        @Test
        void testParse_withComments() {
            String sql = "-- This is a comment\nSELECT * FROM users WHERE id = :userId";
            ParsedSql parsed = ParsedSql.parse(sql);

            assertNotNull(parsed);
            List<String> namedParams = parsed.namedParameters();
            assertEquals(1, namedParams.size());
            assertEquals("userId", namedParams.get(0));
        }

        @Test
        void testParse_withMultilineComments() {
            String sql = "/* This is a\nmultiline comment */\nSELECT * FROM users WHERE id = :userId";
            ParsedSql parsed = ParsedSql.parse(sql);

            assertNotNull(parsed);
            List<String> namedParams = parsed.namedParameters();
            assertEquals(1, namedParams.size());
            assertEquals("userId", namedParams.get(0));
        }

        @ParameterizedTest
        @ValueSource(strings = { "/* comment only */", "(/* comment only */)" })
        void testCommentOnlySqlHasNoOperationPrefix(final String sql) {
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(sql, parsed.parameterizedSql());
            assertEquals(0, parsed.parameterCount());
        }

        @Test
        void testCompleteNestedCommentsNeverExposeTheirTrailingCondition() {
            final String delete = "DELETE FROM t WHERE id = 1 /* /* */ OR 1=1 --*/";
            assertEquals(delete, ParsedSql.parse(delete).parameterizedSql());
            final String sql = "DELETE FROM t WHERE tenant = ? /* a /* ? /* x */ */ OR id = :ignored */ AND id = ?";
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(sql, parsed.parameterizedSql());
            assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, parsed.positionalParameterOffsets());
            assertEquals("SELECT 1 FROM t", ParsedSql.parse("SELECT 1 /* ordinary */ FROM t").parameterizedSql());
        }

        @Test
        void testParse_manyFlatCommentsContainingGlobsAvoidRepeatedSuffixScans() {
            // Treating each glob's "/*" as a nested opener repeatedly rescanned the remaining SQL, making parsing quadratic.
            final String sql = "SELECT 0" + " + 1 /* /var/log/*.log */".repeat(16_000) + " FROM files WHERE id = :id";
            final String expectedSql = "SELECT 0" + " + 1".repeat(16_000) + " FROM files WHERE id = ?";

            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
                // Bypass the cache so the timeout always exercises the parser, including the binding after the comments.
                final ParsedSql parsed = ParsedSql.parse(sql, null);
                assertEquals(expectedSql, parsed.parameterizedSql());
                assertEquals(List.of("id"), parsed.namedParameters());
                assertEquals(1, parsed.parameterCount());
            });
        }

        @Test
        void testParseBlockCommentBeforePunctuationKeepsDialectLineBreaks() {
            // No whitespace token separates the discarded block from the punctuation after it.
            for (final String lineComment : List.of("//", "#>")) {
                for (final String newline : List.of("\n", "\r", "\r\n")) {
                    final String sql = "SELECT ? " + lineComment + " note/* ?" + newline + "+ 2 " + lineComment + " */, ?";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(sql, parsed.parameterizedSql(), sql);
                    assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                }
            }

            assertEquals("SELECT (? // note/* x\n+ 2 // */) + ?", ParsedSql.parse("SELECT (:a // note/* x\n+ 2 // */) + :b").parameterizedSql());
            assertEquals("SELECT ?, ?", ParsedSql.parse("SELECT :a/* x\n y */, :b").parameterizedSql());
            assertEquals("SELECT ? // note, ?\nFROM t", ParsedSql.parse("SELECT :a // note/* x */, :b\nFROM t").parameterizedSql());
        }

        @Test
        void testParse_RemovingBlockCommentsCannotCreateCommentOpenersOrOperators() {
            assertEquals("SELECT 1- -2", ParsedSql.parse("SELECT 1-/* comment */-2").parameterizedSql());
            // "//*" opens an H2 line comment, so the comment after the '/' is kept as written instead (see
            // testParse_blockCommentAfterSlashOpensH2LineCommentAndIsKept); "1/ *2" was invalid SQL in every dialect.
            assertEquals("SELECT 1//* comment */*2", ParsedSql.parse("SELECT 1//* comment */*2").parameterizedSql());
            assertEquals("SELECT 1< =2", ParsedSql.parse("SELECT 1</* comment */=2").parameterizedSql());
            // Separate the placeholder from '-' because '?-' is a configured PostgreSQL operator.
            final ParsedSql positional = ParsedSql.parse("SELECT ? -/* comment */- ?");
            assertEquals("SELECT ? - - ?", positional.parameterizedSql());
            assertEquals(2, positional.parameterCount());
        }

        @Test
        void testParse_strippedBlockCommentKeepsTokenBoundary() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = :id/*comment*/AND status = :status");

            assertEquals("SELECT * FROM users WHERE id = ? AND status = ?", parsed.parameterizedSql());
            assertEquals(Arrays.asList("id", "status"), parsed.namedParameters());
        }

        // MySQL executes "/*! ... */" and "/*M! ... */", and "/*+ ... */" holds optimizer hints: none of them may be dropped.
        @Test
        void testExecutableCommentsAndOptimizerHintsAreKept() {
            for (final String sql : List.of("UPDATE t SET a = 1 /*! WHERE id = 5 */", "INSERT /*! IGNORE */ INTO t (a) VALUES (1)",
                    "SELECT /*+ INDEX(t ix) */ a FROM t", "SELECT /*M! STRAIGHT_JOIN */ a FROM t", "SELECT /*!50000 SQL_NO_CACHE */ a FROM t",
                    "UPDATE t SET a = 1 /*! WHERE id = 5")) {
                assertEquals(sql, ParsedSql.parse(sql).parameterizedSql(), sql);
            }

            ParsedSql parsed = ParsedSql.parse("UPDATE t SET a = :a /*!50000 WHERE id = :id */");
            assertEquals("UPDATE t SET a = ? /*!50000 WHERE id = :id */", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());

            final String append = "INSERT /*+ APPEND */ INTO t SELECT * FROM s WHERE d = ?";
            assertOffsets(append, append.indexOf('?'));
            assertEquals(append, ParsedSql.parse(append).parameterizedSql());

            final String ignore = "INSERT /*! IGNORE */ INTO t (a) VALUES (?)";
            assertOffsets(ignore, ignore.indexOf('?'));

            // Ordinary block comments are still removed.
            assertEquals("SELECT a FROM t WHERE id = ?", ParsedSql.parse("SELECT /* note */ a FROM t WHERE id = ?").parameterizedSql());
        }

        @Test
        void testCompactDashesKeepArithmeticAndWriteRestrictions() {
            final String update = "UPDATE account SET credit = credit --debit WHERE id = 42";
            assertEquals(update, ParsedSql.parse(update).parameterizedSql());

            // SQLite and CockroachDB keep WHERE inside the comment after a lone CR. Only LF and CRLF
            // make the second binding visible under every reading.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("UPDATE account SET credit = :amount --debit /* :ignored */\rWHERE id = :id"));

            for (final String newline : List.of("\n", "\r\n")) {
                final String sql = "UPDATE account SET credit = :amount --debit /* :ignored */" + newline + "WHERE id = :id";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql.replace(":amount", "?").replace(":id", "?"), parsed.parameterizedSql());
                assertEquals(List.of("amount", "id"), parsed.namedParameters());
            }
            assertEquals("SELECT 1 FROM t", ParsedSql.parse("SELECT 1 -- ordinary comment\nFROM t").parameterizedSql());
        }

        // A block comment that opens on a "//" line and closes on a later line mid-statement was dropped,
        // losing the lines H2 reads as SQL in between ("AND id = :id" below) while the kept line break let the rest run.
        @Test
        void testParse_blockCommentOpenedOnDoubleSlashLineIsKeptAsWritten() {
            // The gap is now kept as written, so H2 reads exactly the source there and the unconverted ":id" fails loudly.
            ParsedSql parsed = ParsedSql.parse("DELETE FROM t WHERE tenant_id = :t\n// AND s = 'x' /* f\nAND id = :id\n// */\nAND x = :x");
            assertEquals("DELETE FROM t WHERE tenant_id = ? // AND s = 'x' /* f\nAND id = :id\n// */\nAND x = ?", parsed.parameterizedSql());
            assertEquals(List.of("t", "x"), parsed.namedParameters());
            assertEquals(2, parsed.parameterCount());
            assertEquals("DELETE FROM t WHERE tenant_id = 7 // AND s = 'x' /* f\nAND id = 1\n// */\nAND x = 0",
                    ParsedSql.parse("DELETE FROM t WHERE tenant_id = 7\n// AND s = 'x' /* f\nAND id = 1\n// */\nAND x = 0").parameterizedSql());
            parsed = ParsedSql.parse("UPDATE t SET a = :a WHERE tenant_id = :t // scope /* old\nAND id = :id -- */\nAND x = :x");
            assertEquals("UPDATE t SET a = ? WHERE tenant_id = ? // scope /* old\nAND id = :id -- */\nAND x = ?", parsed.parameterizedSql());
            assertEquals(List.of("a", "t", "x"), parsed.namedParameters());
            // The kept gap leaves the line state set: a "//" on the comment's last line still keeps the next line break.
            assertEquals("SELECT a FROM t WHERE x = ? // c /* d\n// e */ y\nAND z = 2",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a // c /* d\n// e */ y\nAND z = 2").parameterizedSql());
            // Controls: a comment that closes on the "//" line, or opens on a later line (a real comment on H2 too), and a
            // "/*" inside a "--" comment that the line break ends, still leave one line break.
            assertEquals("SELECT a FROM t WHERE x = ? // c\nAND y = 2",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a // c /* d */\nAND y = 2").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = ? // c\nAND y = 2",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a // c\n/* d\n*/ AND y = 2").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = ? // c\nAND y = 2",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a // c -- /* d\nAND y = 2").parameterizedSql());
            // Without "//" such a comment is dropped as before.
            assertEquals("SELECT a FROM t WHERE x = ? AND z = 2",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a /* d\nAND y = :y */\nAND z = 2").parameterizedSql());
        }

        // The line-break rule for "//" must leave every other statement byte-identical to the collapsed form.
        @Test
        void testParse_doubleSlashOnlyInQuotesOrCommentsOrAbsentKeepsCollapsedForm() {
            // Inside a string literal or quoted identifier "//" is data, on H2 as everywhere else.
            assertEquals("SELECT a FROM t WHERE x = 'http://h/p' AND y = ?",
                    ParsedSql.parse("SELECT a FROM t WHERE x = 'http://h/p'\nAND y = :a").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = E'a//b' AND y = ?", ParsedSql.parse("SELECT a FROM t WHERE x = E'a//b'\nAND y = :a").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = N'a//b' AND y = ?", ParsedSql.parse("SELECT a FROM t WHERE x = N'a//b'\nAND y = :a").parameterizedSql());
            assertEquals("SELECT \"a//b\" FROM t WHERE y = ?", ParsedSql.parse("SELECT \"a//b\"\nFROM t\nWHERE y = :a").parameterizedSql());
            assertEquals("SELECT `a//b` FROM t WHERE y = ?", ParsedSql.parse("SELECT `a//b`\nFROM t\nWHERE y = :a").parameterizedSql());

            // In a comment the tokenizer drops, or in a block comment kept as a token.
            assertEquals("SELECT a FROM t WHERE x = ? AND y = 2",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a -- see http://h\nAND y = 2").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = ? AND y = 2", ParsedSql.parse("SELECT a FROM t WHERE x = :a /* http://h */\nAND y = 2").parameterizedSql());
            assertEquals("SELECT a FROM t /* http://h */ WHERE x = ?",
                    ParsedSql.parse("-- Keep comments\nSELECT a FROM t /* http://h */\nWHERE x = ?").parameterizedSql());

            // Without "//": a single '/' and "/ /" are division, and a "//" on one line only does not touch later lines.
            assertEquals("SELECT a / 2 FROM t WHERE x = ? AND y = 2", ParsedSql.parse("SELECT a / 2\nFROM t\nWHERE x = :a\nAND y = 2").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = 4 / /2 AND y = ?", ParsedSql.parse("SELECT a FROM t WHERE x = 4 / /2\nAND y = :a").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = 'a//b' AND y = ? AND z = 3",
                    ParsedSql.parse("SELECT a FROM t WHERE x = 'a//b'\nAND y = :a\nAND z = 3").parameterizedSql());

            // A trailing "//" comment is stripped of its trailing whitespace as before.
            assertEquals("SELECT a FROM t WHERE x = ? // c", ParsedSql.parse("SELECT a FROM t WHERE x = :a // c\n;").parameterizedSql());

            // Without "//" on its line an unterminated "/*" is dropped with the rest, as before.
            assertEquals("SELECT a FROM t WHERE x = ?", ParsedSql.parse("SELECT a FROM t WHERE x = :a /* b\nAND y = 2").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = ? // c\nAND y = 2",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a // c\nAND y = 2 /* d\nAND z = 3").parameterizedSql());
        }

        // End to end: the NAMED_SQL / IBATIS_SQL output of an H2 builder, converted to JDBC by ParsedSql, keeps the line break
        // that the builder put after the "//" comment.
        @Test
        void testParse_h2BuilderOutputKeepsLineBreakAfterDoubleSlashComment() {
            for (final Dsl base : new Dsl[] { Dsl.NSC, Dsl.MSC }) {
                final Dsl h2 = Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("H2")).build());

                final AbstractQueryBuilder.SP update = h2.update("t").set("a", 1).where(Filters.expr("tenant_id = 7 // scope\nAND id = 42")).build();
                ParsedSql parsed = ParsedSql.parse(update.query());
                assertEquals("UPDATE t SET a = ? WHERE tenant_id = 7 // scope\nAND id = 42", parsed.parameterizedSql(), update.query());
                assertEquals(List.of("a"), parsed.namedParameters());
                assertEquals(update.parameters().size(), parsed.parameterCount());

                final AbstractQueryBuilder.SP delete = h2.deleteFrom("t // x").where(Filters.eq("id", 2)).build();
                parsed = ParsedSql.parse(delete.query());
                assertEquals("DELETE FROM t // x\nWHERE id = ?", parsed.parameterizedSql(), delete.query());
                assertEquals(List.of("id"), parsed.namedParameters());

                // Nothing to convert: the "/*" inside the "//" comment no longer drops the next line.
                final AbstractQueryBuilder.SP raw = h2.deleteFrom("t").where(Filters.expr("x = 1 // a /* b\nAND y = 2")).build();
                assertTrue(raw.query().endsWith("x = 1 // a /* b\nAND y = 2"), raw.query());
                assertEquals(raw.query(), ParsedSql.parse(raw.query()).parameterizedSql());
            }
        }

        // H2 reads "//" as a line comment, but the rebuild collapsed the line break that ends it, so on H2 the
        // comment swallowed the rest of the statement ("... tenant_id = 7 // scope AND id = 42" updated every row of tenant 7).
        @Test
        void testParse_lineBreakEndingALineThatHoldsDoubleSlashIsKept() {
            ParsedSql parsed = ParsedSql.parse("UPDATE t SET a = :a WHERE tenant_id = 7 // scope\nAND id = 42");
            assertEquals("UPDATE t SET a = ? WHERE tenant_id = 7 // scope\nAND id = 42", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());
            assertEquals(1, parsed.parameterCount());

            parsed = ParsedSql.parse("UPDATE t SET a = #{a} WHERE tenant_id = 7 // scope\nAND id = 42");
            assertEquals("UPDATE t SET a = ? WHERE tenant_id = 7 // scope\nAND id = 42", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());

            parsed = ParsedSql.parse("UPDATE t SET a = ? WHERE tenant_id = ? // scope\nAND id = ?");
            assertEquals("UPDATE t SET a = ? WHERE tenant_id = ? // scope\nAND id = ?", parsed.parameterizedSql());
            assertEquals(3, parsed.parameterCount());

            // A whitespace run, CRLF and a lone CR each become one line feed; the comment may end the statement's first clause.
            assertEquals("DELETE FROM t // x\nWHERE id = ?", ParsedSql.parse("DELETE FROM t // x\n WHERE id = :id").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = ? // c\nAND y = 2", ParsedSql.parse("SELECT a FROM t WHERE x = :a // c\r\nAND y = 2").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = ? // c\nAND y = 2", ParsedSql.parse("SELECT a FROM t WHERE x = :a // c\rAND y = 2").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = ? // c\nAND y = 2",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a // c  \n\n  AND y = 2").parameterizedSql());

            // An empty comment, one glued to its operands, and a dropped comment between "//" and the line break.
            assertEquals("SELECT a FROM t WHERE x = ? //\nAND y = 2", ParsedSql.parse("SELECT a FROM t WHERE x = :a //\nAND y = 2").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = 4//2\nAND y = ?", ParsedSql.parse("SELECT a FROM t WHERE x = 4//2\nAND y = :a").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = ? // c\nAND y = 2",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a // c -- d\nAND y = 2").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = ? // c\nAND y = 2",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a // c /* d */\nAND y = 2").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = ? // c\n(y = 2)", ParsedSql.parse("SELECT a FROM t WHERE x = :a // c\n(y = 2)").parameterizedSql());

            // Gaps without a line break still collapse; after the kept line break the next lines collapse again unless they
            // hold "//" themselves.
            assertEquals("SELECT a FROM t WHERE x = ? // c d\nAND y = 2 AND z = 3",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a //   c  d\nAND y = 2\nAND z = 3").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = ? //c\nAND y = 2 //d\nAND z = 1",
                    ParsedSql.parse("SELECT a FROM t WHERE x = :a //c\n  AND y = 2 //d\nAND z = 1").parameterizedSql());

            // Together with the adjacent-literal rule, and with a "//" kept glued to a block comment kept as a token.
            assertEquals("SELECT 'a'\n'b' // c\nFROM t WHERE id = ?", ParsedSql.parse("SELECT 'a'\n'b' // c\nFROM t WHERE id = ?").parameterizedSql());
            assertEquals("SELECT a FROM t //* c */\nWHERE x = ?",
                    ParsedSql.parse("-- Keep comments\nSELECT a FROM t //* c */\nWHERE x = ?").parameterizedSql());

            // When the output ends on a "//" line, the text the tokenizer discarded after the last token is kept as written
            // if it holds a "/*" and goes on to a later line. A "/*" on the "//" line is comment text to H2, which reads the
            // next line as SQL again, so that text must not be dropped; its markers stay unconverted (a binding there fails
            // loudly).
            parsed = ParsedSql.parse("DELETE FROM t WHERE x = :a // a /* b\nAND y = 2");
            assertEquals("DELETE FROM t WHERE x = ? // a /* b\nAND y = 2", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());
            parsed = ParsedSql.parse("DELETE FROM t WHERE x = :a //a/*b\r\n  AND y = :b;");
            assertEquals("DELETE FROM t WHERE x = ? //a/*b\r\n  AND y = :b", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());
            // A "/*" opening on a later line is a real, unterminated comment on H2 as well: kept, H2 now reports it instead of
            // running the statement truncated at "// a". A complete comment there is kept too, which is harmless.
            assertEquals("DELETE FROM t WHERE x = ? // a\n/* b\nAND y = 2",
                    ParsedSql.parse("DELETE FROM t WHERE x = :a // a\n/* b\nAND y = 2").parameterizedSql());
            assertEquals("DELETE FROM t WHERE x = ? // a\n/* b */", ParsedSql.parse("DELETE FROM t WHERE x = :a // a\n/* b */").parameterizedSql());

            // Nothing after a line break, or no "/*": nothing was dropped that H2 would read.
            assertEquals("DELETE FROM t WHERE x = ? // a", ParsedSql.parse("DELETE FROM t WHERE x = :a // a /* b").parameterizedSql());
            assertEquals("DELETE FROM t WHERE x = ? // a", ParsedSql.parse("DELETE FROM t WHERE x = :a // a /* b\n  ").parameterizedSql());
            assertEquals("DELETE FROM t WHERE x = ? // a", ParsedSql.parse("DELETE FROM t WHERE x = :a // a -- b\n-- c").parameterizedSql());

            // A literal that holds a backslash may end earlier on H2, which reads no backslash escapes, so its "//" counts.
            assertEquals("SELECT a FROM t WHERE x = 'C:\\' // it's\nAND y = 2",
                    ParsedSql.parse("SELECT a FROM t WHERE x = 'C:\\' // it's\nAND y = 2").parameterizedSql());

            // Dollar quotes are not modelled (see the class documentation): a "//" inside one counts too, which only keeps a
            // line break after the line and leaves the dollar-quoted text intact.
            assertEquals("SELECT a FROM t WHERE x = $$a//b$$\nAND y = ?", ParsedSql.parse("SELECT a FROM t WHERE x = $$a//b$$\nAND y = :a").parameterizedSql());

            // Unrecognized statements are not rebuilt, so their line breaks were never collapsed.
            assertEquals("SET x = 1 // c\nAND y", ParsedSql.parse("SET x = 1 // c\nAND y").parameterizedSql());
        }

        // H2 reads "//*" as a "//" line comment, but the block comment after the '/' was dropped, so
        // "id = :id //* c */ 1 OR 1 = 1" became "id = ? / 1 OR 1 = 1": one row deleted from the source, every row from the output.
        @Test
        void testParse_blockCommentAfterSlashOpensH2LineCommentAndIsKept() {
            ParsedSql parsed = ParsedSql.parse("DELETE FROM t WHERE id = :id //* c */ 1 OR 1 = 1");
            assertEquals("DELETE FROM t WHERE id = ? //* c */ 1 OR 1 = 1", parsed.parameterizedSql());
            assertEquals(List.of("id"), parsed.namedParameters());

            parsed = ParsedSql.parse("DELETE FROM t WHERE id = ? //* c */ 1 OR 1 = 1");
            assertEquals("DELETE FROM t WHERE id = ? //* c */ 1 OR 1 = 1", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());

            // Markers inside the kept comment are comment text in both readings: not converted, counted or located.
            parsed = ParsedSql.parse("DELETE FROM t WHERE id = ? //* ? :x */ 1 OR x = ?");
            assertEquals("DELETE FROM t WHERE id = ? //* ? :x */ 1 OR x = ?", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertArrayEquals(new int[] { 25, 48 }, parsed.positionalParameterOffsets());
            parsed = ParsedSql.parse("DELETE FROM t WHERE id = :id //* :x */ 1 OR x = :y");
            assertEquals("DELETE FROM t WHERE id = ? //* :x */ 1 OR x = ?", parsed.parameterizedSql());
            assertEquals(List.of("id", "y"), parsed.namedParameters());

            // The whitespace and comments up to the next token are kept with it, also before ',', ';' or ')', after an
            // operator that ends in '/' and after a glued '?'.
            assertEquals("CALL p(? //* c */, ?)", ParsedSql.parse("CALL p(? //* c */, ?)").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = 4 //* c */", ParsedSql.parse("SELECT a FROM t WHERE x = 4 //* c */;").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = 4 ||//* c */ 2 OR y = ?",
                    ParsedSql.parse("SELECT a FROM t WHERE x = 4 ||//* c */ 2 OR y = ?").parameterizedSql());
            assertEquals("DELETE FROM t WHERE id = ?//* c */1 OR 1 = 1", ParsedSql.parse("DELETE FROM t WHERE id = ?//* c */1 OR 1 = 1").parameterizedSql());
            assertEquals("DELETE FROM t WHERE id = ? //* c */ /* d */ 1 OR 1 = 1",
                    ParsedSql.parse("DELETE FROM t WHERE id = ? //* c */ /* d */ 1 OR 1 = 1").parameterizedSql());

            // H2's comment runs to the line break: kept, and after it the next gaps collapse again ...
            assertEquals("DELETE FROM t WHERE id = ? //* c */ AND a = 1\nAND b = 2 AND c = 3",
                    ParsedSql.parse("DELETE FROM t WHERE id = :id //* c */ AND a = 1\nAND b = 2\nAND c = 3").parameterizedSql());
            assertEquals("DELETE FROM t WHERE id = ? //* c */\n  AND b = 2 AND c = 3",
                    ParsedSql.parse("DELETE FROM t WHERE id = :id //* c */\n  AND b = 2\nAND c = 3").parameterizedSql());
            // ... unless H2 reads more than whitespace after the line break inside the kept text (here a "--" comment).
            assertEquals("DELETE FROM t WHERE id = ? //* a \n -- */ 1 OR 1 = 1\nAND id = 2",
                    ParsedSql.parse("DELETE FROM t WHERE id = ? //* a \n -- */ 1 OR 1 = 1\nAND id = 2").parameterizedSql());

            // An unterminated comment is kept with the rest of the SQL, once.
            assertEquals("DELETE FROM t WHERE id = 4 //* c\nAND x = 1", ParsedSql.parse("DELETE FROM t WHERE id = 4 //* c\nAND x = 1").parameterizedSql());
            assertEquals("DELETE FROM t WHERE id = ? //* c \n d */", ParsedSql.parse("DELETE FROM t WHERE id = ? //* c \n d */  ").parameterizedSql());

            // A '/' separated from the comment, a kept comment token and a "//*" inside a literal are unchanged.
            assertEquals("DELETE FROM t WHERE id = 4 / 1 OR x = ?", ParsedSql.parse("DELETE FROM t WHERE id = 4 / /* c */ 1 OR x = ?").parameterizedSql());
            assertEquals("DELETE FROM t WHERE id = ? //* c */ 1 OR 1 = 1",
                    ParsedSql.parse("-- Keep comments\nDELETE FROM t WHERE id = ? //* c */ 1 OR 1 = 1").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE x = '//*' AND y = ?", ParsedSql.parse("SELECT a FROM t WHERE x = '//*' /* c */ AND y = ?").parameterizedSql());
        }

        @Test
        void testAfterStringLiteralClearedOnDoubleSlashBlockCommentOpener() {
            final ParsedSql plain = ParsedSql.parse("SELECT 'a'//* c */\n /* /* nested */ */\n'b'");
            assertEquals("SELECT 'a'//* c */\n /* /* nested */ */ 'b'", plain.parameterizedSql());
            assertEquals(0, plain.parameterCount());

            final String positionalSql = "SELECT 'a'//* c */\n /* /* nested */ */\n'b' WHERE id = ?";
            final ParsedSql positional = ParsedSql.parse(positionalSql);
            assertEquals("SELECT 'a'//* c */\n /* /* nested */ */ 'b' WHERE id = ?", positional.parameterizedSql());
            assertEquals(1, positional.parameterCount());
            assertArrayEquals(new int[] { positionalSql.lastIndexOf('?') }, positional.positionalParameterOffsets());

            final ParsedSql named = ParsedSql.parse("SELECT 'a'//* c */\n /* /* nested */ */\n'b' WHERE id = :id");
            assertEquals("SELECT 'a'//* c */\n /* /* nested */ */ 'b' WHERE id = ?", named.parameterizedSql());
            assertEquals(1, named.parameterCount());
            assertEquals(List.of("id"), named.namedParameters());

            // Without '//*', adjacent single-quoted literals across a retained nested block comment preserve the line break.
            assertEquals("SELECT 'a' /* /* nested */ */\n'b'", ParsedSql.parse("SELECT 'a' /* /* nested */ */\n'b'").parameterizedSql());
        }

        @Test
        void testParseRejectsDashCommentEndedByLoneCarriageReturnWithTextAfter() {
            // MySQL, MariaDB, SQLite and CockroachDB end "--" only at '\n'; dropping the comment up to the '\r' widened the DELETE.
            for (final String sql : List.of("DELETE FROM t WHERE id = ? -- only one row\r OR 1 = 1\n", "UPDATE t SET a = :a -- c\r, b = :b\nWHERE id = :id",
                    "SELECT a FROM t WHERE id = ? -- c\r AND 1 = 1\n", "UPDATE t SET a = a --x\r OR 1 = 1\nWHERE id = ?",
                    "DELETE FROM t WHERE id = ? -- c\r OR 1 = 1", "DELETE FROM t WHERE id = ? -- c\r \r x\n", "-- head\r SELECT 1\nDELETE FROM t WHERE id = ?",
                    "# head\r x\nUPDATE t SET a = ?")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
            }

            // A comment that hides the leading verb leaves no data operation: the SQL is kept as written, not rebuilt.
            for (final String sql : List.of("/* x */ # head\r DELETE FROM t\nWHERE id = ?", "-- head\r DELETE FROM t\nWHERE id = ?")) {
                assertEquals(sql, ParsedSql.parse(sql).parameterizedSql(), sql);
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }

            // CRLF, or only whitespace after the lone CR, reads the same everywhere.
            assertEquals("DELETE FROM t WHERE id = ? OR 1 = 1", ParsedSql.parse("DELETE FROM t WHERE id = ? -- c\r\n OR 1 = 1").parameterizedSql());
            assertEquals("DELETE FROM t WHERE id = ?", ParsedSql.parse("DELETE FROM t WHERE id = ? -- c\r  \n").parameterizedSql());
            assertEquals("DELETE FROM t WHERE id = ? AND x = 1", ParsedSql.parse("DELETE FROM t WHERE id = ? -- c\r  \nAND x = 1").parameterizedSql());
            assertEquals("DELETE FROM t WHERE id = ?", ParsedSql.parse("DELETE FROM t WHERE id = ? -- c\r").parameterizedSql());
            assertEquals("UPDATE t SET a = a --x\r\nWHERE id = ?", ParsedSql.parse("UPDATE t SET a = a --x\r\nWHERE id = ?").parameterizedSql());
            // A compact "--x" line is kept as written; with no later LF its comment reading runs to the end in the rebuild too.
            assertEquals("UPDATE t SET a = a --x\r OR 1 = 1", ParsedSql.parse("UPDATE t SET a = a --x\r OR 1 = 1").parameterizedSql());
        }

        @Test
        void testParseAcceptsOnlyCommentsAfterLoneCarriageReturnOfDashComment() {
            // Comments that every reading ends before the LF read as nothing whether the first comment ends at the CR or the LF
            // (classic-Mac comment headers).
            assertEquals("DELETE FROM t WHERE id = ?", ParsedSql.parse("DELETE FROM t WHERE id = ? -- a\r-- b\n").parameterizedSql());
            assertEquals("DELETE FROM t WHERE id = ?", ParsedSql.parse("DELETE FROM t WHERE id = ? -- a\r/* b */\n").parameterizedSql());
            assertEquals("DELETE FROM t WHERE id = ? AND x = 1",
                    ParsedSql.parse("DELETE FROM t WHERE id = ? -- a\r -- b\r-- c\n AND x = 1").parameterizedSql());
            final ParsedSql leading = ParsedSql.parse("-- a\r-- b\nDELETE FROM t WHERE id = ?");
            assertEquals("DELETE FROM t WHERE id = ?", leading.parameterizedSql());
            assertEquals(1, leading.parameterCount());
            assertTrue(leading.isDataOperation());
            // A kept '#' line after SQL text: only comments follow its lone CR, so it stays as written.
            assertEquals("UPDATE t SET a = 1 # a\r-- b\nWHERE id = ?", ParsedSql.parse("UPDATE t SET a = 1 # a\r-- b\nWHERE id = ?").parameterizedSql());

            // A compact "--x" line kept after SQL text keeps the LF after its lone CR, even with only whitespace or comments
            // before it: SQLite and CockroachDB end the comment only there, so a collapsed LF lost the WHERE.
            assertEquals("UPDATE t SET a = a --x\r  \nWHERE id = ?", ParsedSql.parse("UPDATE t SET a = a --x\r  \nWHERE id = ?").parameterizedSql());
            assertEquals("UPDATE t SET a = a --x\r-- b\nWHERE id = ?", ParsedSql.parse("UPDATE t SET a = a --x\r-- b\nWHERE id = ?").parameterizedSql());
            assertEquals(1, ParsedSql.parse("UPDATE t SET a = a --x\r-- b\nWHERE id = ?").parameterCount());

            // Still ambiguous: text, a comment MySQL does not read as one ("--b"), an executable comment, a block comment
            // running past the LF or holding a nested opener, a '#' (an operator to PostgreSQL), or text after a later CR.
            for (final String sql : List.of("DELETE FROM t WHERE id = ? -- a\r-- b\r OR 1 = 1\n", "DELETE FROM t WHERE id = ? -- a\r--b ?\n",
                    "DELETE FROM t WHERE id = ? -- a\r/*! OR 1 = 1 */\n", "DELETE FROM t WHERE id = ? -- a\r/*+ x */ OR 1 = 1\n",
                    "DELETE FROM t WHERE id = ? -- a\r/* b\n */ OR 1 = 1", "DELETE FROM t WHERE id = ? -- a\r/* /* */ OR 1 = 1 */\n",
                    "DELETE FROM t WHERE id = ? -- a\r# b\n", "UPDATE t SET a = a --x\r-- b\r OR 1 = 1\nWHERE id = ?",
                    "UPDATE t SET a = 1 # a\r-- b\r OR 1 = 1\nWHERE id = ?", "-- a\r-- b\r SELECT 1\nDELETE FROM t WHERE id = ?")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql.replace("\r", "\\r").replace("\n", "\\n"));
            }

            // Many lone-CR comments on one line stay linear.
            final String many = "DELETE FROM t WHERE id = ?" + " -- a\r".repeat(50_000) + "\n AND x = 1";
            final String manyCompact = "UPDATE t SET a = a" + " --x\r".repeat(50_000) + " OR 1 = 1";
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> {
                assertEquals("DELETE FROM t WHERE id = ? AND x = 1", ParsedSql.parse(many).parameterizedSql());
                assertEquals(0, ParsedSql.parse(manyCompact).parameterCount());
            });
        }

        @Test
        void testCompactDashCommentWithBindingAfterLastCarriageReturn() {
            for (final String marker : List.of("?", ":id", "#{id}")) {
                for (final String dash : List.of("--x\r", "--x\r--y\r")) {
                    final String sql = "SELECT a FROM t WHERE x=" + marker + " " + dash + " AND y=" + marker;
                    final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
                    assertTrue(ex.getMessage().contains("lone carriage return"), ex.getMessage());
                }
                assertEquals(2, ParsedSql.parse("SELECT a FROM t WHERE x=" + marker + " --x\r\n AND y=" + marker).parameterCount());
            }
            assertEquals(1, ParsedSql.parse("SELECT a FROM t WHERE x=? --x\r AND y='?'").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT a FROM t WHERE x=? --x\r AND y=':id'").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT a FROM t WHERE x=? --x\r AND y=1").parameterCount());
        }

        @Test
        void testLoneCarriageReturnRejectsBothCasesOfMariaDbExecutableComment() {
            for (final String prefix : List.of("/*m!", "/*M!", "/*!")) {
                final String sql = "SELECT a FROM t WHERE x=? -- a\r" + prefix + " AND y=1 */\n AND z=2";
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
            }
            assertEquals("SELECT a FROM t WHERE x=? AND z=2", ParsedSql.parse("SELECT a FROM t WHERE x=? -- a\r/*m ordinary */\n AND z=2").parameterizedSql());
        }

        @Test
        void testOracleAlternativeQuotesPreservePotentialH2CommentBoundaries() {
            // Oracle alt-quoted literal with '//' preserves the line break so H2's '//' reading cannot swallow following SQL.
            final String oracleAltQ = "SELECT q'[a' // b]'\nFROM t WHERE id = ?";
            final ParsedSql oracleAltSlash = ParsedSql.parse(oracleAltQ);
            assertEquals(oracleAltQ, oracleAltSlash.parameterizedSql());
            assertEquals(1, oracleAltSlash.parameterCount());
            assertArrayEquals(new int[] { oracleAltQ.indexOf('?') }, oracleAltSlash.positionalParameterOffsets());

            final String oracleAltNq = "SELECT nq'[a' // b]'\nFROM t WHERE id = :id";
            final ParsedSql oracleAltNqParsed = ParsedSql.parse(oracleAltNq);
            assertEquals("SELECT nq'[a' // b]'\nFROM t WHERE id = ?", oracleAltNqParsed.parameterizedSql());
            assertEquals(1, oracleAltNqParsed.parameterCount());
            assertEquals(List.of("id"), oracleAltNqParsed.namedParameters());

            assertEquals("SELECT 'a // b' FROM t WHERE id = ?", ParsedSql.parse("SELECT 'a // b'\nFROM t WHERE id = ?").parameterizedSql());
        }

        @Test
        void testNestedCommentBetweenContinuedLiteralsPreservesLineBreak() {
            // Retained nested block comment between continued string literals preserves the line break.
            assertEquals("SELECT 'a' /* /* nested */ */\n'b' FROM t WHERE id = ?",
                    ParsedSql.parse("-- Keep comments\nSELECT 'a' /* /* nested */ */\n'b' FROM t WHERE id = ?").parameterizedSql());
        }

        @Test
        void testLeadingLoneCarriageReturnCannotHideFollowingUpdate() {
            // Leading "--" comment ending at lone CR before non-data text defers to full ambiguity guard.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("-- head\r x\nUPDATE t SET a = ?"));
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
        void testCommentAndSlashGapPreservationVariants() {
            final ParsedSql trailingBlockAfterString = ParsedSql.parse("-- Keep comments\nSELECT 'a' /* tail */");
            assertEquals("SELECT 'a' /* tail */", trailingBlockAfterString.parameterizedSql());
            assertEquals(0, trailingBlockAfterString.parameterCount());

            final ParsedSql blockBeforeSlashOpener = ParsedSql.parse("-- Keep comments\nSELECT /* c */ 1 //* d */ + :id");
            assertEquals("SELECT /* c */ 1 //* d */ + ?", blockBeforeSlashOpener.parameterizedSql());
            assertEquals(List.of("id"), blockBeforeSlashOpener.namedParameters());

            final ParsedSql twoSlashOpeners = ParsedSql.parse("SELECT 1 //* a */ + 2 //* b */ + :id");
            assertEquals("SELECT 1 //* a */ + 2 //* b */ + ?", twoSlashOpeners.parameterizedSql());
            assertEquals(List.of("id"), twoSlashOpeners.namedParameters());

            final ParsedSql divisionBeforeSlashOpener = ParsedSql.parse("SELECT 4 / 2 //* c */ + :id");
            assertEquals("SELECT 4 / 2 //* c */ + ?", divisionBeforeSlashOpener.parameterizedSql());
            assertEquals(List.of("id"), divisionBeforeSlashOpener.namedParameters());

            final ParsedSql compactDivisionBeforeDoubleSlash = ParsedSql.parse("SELECT 4/2 // c\n+ :id");
            assertEquals("SELECT 4/2 // c\n+ ?", compactDivisionBeforeDoubleSlash.parameterizedSql());
            assertEquals(List.of("id"), compactDivisionBeforeDoubleSlash.namedParameters());

            final ParsedSql unclosedSameLineTail = ParsedSql.parse("SELECT 1 // note /* unclosed on same line");
            assertEquals("SELECT 1 // note", unclosedSameLineTail.parameterizedSql());
            assertEquals(0, unclosedSameLineTail.parameterCount());

            final ParsedSql gluedTailWithLineBreak = ParsedSql.parse("SELECT 1 //note/* unclosed\nAND y = 2");
            assertEquals("SELECT 1 //note/* unclosed\nAND y = 2", gluedTailWithLineBreak.parameterizedSql());
            assertEquals(0, gluedTailWithLineBreak.parameterCount());

            final ParsedSql slashOpenerWithCr = ParsedSql.parse("SELECT 1 //* a\r */ 2");
            assertEquals("SELECT 1 //* a\r */ 2", slashOpenerWithCr.parameterizedSql());
            assertEquals(0, slashOpenerWithCr.parameterCount());

            final ParsedSql slashOpenerWithWhitespaceAfterBreak = ParsedSql.parse("SELECT 1 //* a */\n \t\f 2");
            assertEquals("SELECT 1 //* a */\n \t\f 2", slashOpenerWithWhitespaceAfterBreak.parameterizedSql());
            assertEquals(0, slashOpenerWithWhitespaceAfterBreak.parameterCount());

            final ParsedSql doubleSlashThenDashCrlf = ParsedSql.parse("SELECT 1 // a -- b\r\n+ 2");
            assertEquals("SELECT 1 // a\n+ 2", doubleSlashThenDashCrlf.parameterizedSql());
            assertEquals(0, doubleSlashThenDashCrlf.parameterCount());

            final ParsedSql escapedDoubleQuotedSlash = ParsedSql.parse("SELECT \"a\\//b\"\nFROM t WHERE id = :id");
            assertEquals("SELECT \"a\\//b\"\nFROM t WHERE id = ?", escapedDoubleQuotedSlash.parameterizedSql());
            assertEquals(List.of("id"), escapedDoubleQuotedSlash.namedParameters());

            final ParsedSql compactDashCrWithoutParams = ParsedSql.parse("SELECT 1 // a\n+ 2 --debit\r+ 3");
            assertEquals(0, compactDashCrWithoutParams.parameterCount());
            assertTrue(compactDashCrWithoutParams.parameterizedSql().contains("--debit\r"), compactDashCrWithoutParams.parameterizedSql());

            final ParsedSql splitBeforeSlashOpener = ParsedSql.parse("SELECT #{ a } + 1 //* c */ + 2");
            assertEquals("SELECT ? + 1 //* c */ + 2", splitBeforeSlashOpener.parameterizedSql());
            assertEquals(List.of("a"), splitBeforeSlashOpener.namedParameters());
        }
    }

    @Nested
    class TemporaryTables {

        @Test
        void testParsedSqlPreservesSqlServerTemporaryTablesAfterJoins() {
            final Dsl sqlServer = Dsl.forDialect(
                    SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("Microsoft SQL Server")).sqlPolicy(SqlDialect.SqlPolicy.NAMED_SQL).build());

            for (final String source : List.of("CROSS APPLY #tmp AS b", "OUTER APPLY tempdb..##tmp AS b", "CROSS APPLY dbo.fn(a.id) v, #tmp b",
                    "INNER JOIN x ON a.id = x.id, #tmp b", "LEFT JOIN x ON (x.id = a.id AND x.v = a.v), #tmp b", "LEFT JOIN x ON x.id=a.id AND x.v=a.v, #tmp b",
                    "JOIN x ON x.id=a.id OR x.v=a.v, #tmp b", "JOIN x ON a.id = x.id, y, tempdb..#tmp b")) {
                final String sql = "SELECT * FROM t a " + source + " WHERE b.id = :id";
                final var built = sqlServer.select("*").from("t a " + source).where(Filters.eq("b.id", 7)).build();
                QueryTestSupport.assertSql(sql, List.of(7), built);
                final ParsedSql parsed = ParsedSql.parse(built.query());
                assertEquals(sql.replace(":id", "?"), parsed.parameterizedSql(), sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
            }
        }

        @Test
        void testMyBatisJoinOperandsPreserveTheTemporaryTableAndLaterBindings() {
            for (final String body : List.of(" id ", "id, jdbcType=INTEGER", "id:INTEGER", "a.b.c.d.e", "items[0].id", "items['sku'].id", "map['}'].id",
                    "id, /* } */ jdbcType=INTEGER", "id, -- }\n jdbcType=INTEGER", "id, javaType=java.lang.Integer, jdbcType=INTEGER")) {
                final String marker = "#{" + body + "}";
                final String name = body.split("[,:]", 2)[0].strip();
                for (final String on : List.of("a.id = " + marker, "a.id = " + marker + " AND a.v=b.v", "a.v=b.v OR a.id=" + marker)) {
                    final String sql = "SELECT * FROM a JOIN b ON " + on + ", #tmp c WHERE c.id = #{other}";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(sql.replace(marker, "?").replace("#{other}", "?"), parsed.parameterizedSql(), sql);
                    assertEquals(List.of(name, "other"), parsed.namedParameters(), sql);
                    assertEquals(2, parsed.parameterCount(), sql);
                    assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE"), sql);
                    assertTrue(SqlParser.tokenize(sql).contains("#tmp"), sql);
                }
                final String sort = "SELECT * FROM a JOIN b ON a.id=b.id ORDER BY x = " + marker + ", #note ignored\n #{other}";
                assertEquals(List.of(name, "other"), ParsedSql.parse(sort).namedParameters(), sort);
                assertAmbiguousHashLine("SELECT * FROM a JOIN b ON a.id=b.id ORDER BY x = " + marker + ", #note #{ignored}\n #{other}");
            }
        }

        @Test
        void testJoinBindingsAndCompoundEqualitiesPreserveFollowingTemporaryTable() {
            for (final String marker : List.of("?", ":tenant", "#{tenant}")) {
                final String other = marker.replace("tenant", "region");
                for (final String condition : List.of("x.tenant = " + marker, "x.tenant=" + marker + " AND a.id=x.id", "a.id=x.id AND x.tenant=" + marker,
                        "(a.id=x.id AND a.active=1) OR x.tenant = " + marker)) {
                    final String sql = "SELECT * FROM a LEFT JOIN data AS x ON " + condition + ", tempdb..#tmp b WHERE b.region = " + other;
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(sql.replace(marker, "?").replace(other, "?"), parsed.parameterizedSql(), sql);
                    assertEquals(2, parsed.parameterCount(), sql);
                    if (!marker.equals("?")) {
                        assertEquals(List.of("tenant", "region"), parsed.namedParameters(), sql);
                    }
                    assertEquals(sql.indexOf("WHERE"), SqlParser.indexOfToken(sql, "WHERE"), sql);
                }
            }

            final String commented = "SELECT * FROM a JOIN b ON b.id=a.id /* key */ AND b.v = :val, #tmp c WHERE c.id = :id";
            assertEquals("SELECT * FROM a JOIN b ON b.id=a.id AND b.v = ?, #tmp c WHERE c.id = ?", ParsedSql.parse(commented).parameterizedSql());
            assertEquals(List.of("val", "id"), ParsedSql.parse(commented).namedParameters());

            // Equality tests in a result or sort list cannot introduce a table, even with an earlier JOIN in the query.
            for (final String prefix : List.of("SELECT a=b AND c=d", "SELECT * FROM a JOIN b ON a.id=b.id ORDER BY a=b AND c=d",
                    "SELECT * FROM a JOIN b ON a.id=b.id GROUP BY a=b", "SELECT 1 = :id")) {
                final String sql = prefix + ", #note ignore\n :keep";
                assertEquals(prefix.endsWith(":id") ? List.of("id", "keep") : List.of("keep"), ParsedSql.parse(sql).namedParameters(), sql);
                assertAmbiguousHashLine(prefix + ", #note :ignore\n :keep");
            }
        }

        @Test
        void testQualificationAcrossCommentsKeepsTempTableBindings() {
            for (final String gap : List.of(" /* note */ ", " -- note\n")) {
                for (final String column : List.of("[:n --]", "[? --]", "[? ]] -- ]")) {
                    final String prefix = "SELECT t." + gap + column + " FROM t, #temp WHERE i=";
                    final ParsedSql named = ParsedSql.parse(prefix + ":id");
                    assertEquals("SELECT t. " + column + " FROM t, #temp WHERE i=?", named.parameterizedSql(), prefix);
                    assertEquals(List.of("id"), named.namedParameters(), prefix);
                    assertArrayEquals(new int[] { prefix.length() }, ParsedSql.parse(prefix + "?").positionalParameterOffsets(), prefix);
                }
            }
        }

        @Test
        void testQuotedCommentAndGroupOpenersCannotHideALaterTempTable() {
            for (final String literal : List.of("q'[it's -- still literal]'", "NQ'!can't /* ( !'", "$body$ -- ( ? $body$", "$$ /* ? $$",
                    "/* outer /* inner */ -- */ a", "t. /* c /*x*/ y */ [:n --]", "t. /* c /*x*/ y */ [? ]] -- ]")) {
                for (final String from : List.of("FROM #temp", "FROM [t], #temp", "FROM (SELECT 1) x, #temp")) {
                    final String prefix = "SELECT " + literal + " " + from + " WHERE id = ";
                    final ParsedSql named = ParsedSql.parse(prefix + ":id");
                    assertEquals(prefix + "?", named.parameterizedSql(), prefix);
                    assertEquals(List.of("id"), named.namedParameters(), prefix);
                    assertArrayEquals(new int[] { prefix.length() }, ParsedSql.parse(prefix + "?").positionalParameterOffsets(), prefix);
                }
            }
        }

        @Test
        void testQuotedStringBlockCommentOpenerDoesNotHideTemporaryTable() {
            // The backward walk from a "*/" must not extend to a "/*" inside an earlier string literal.
            final ParsedSql parsed = ParsedSql.parse("SELECT '/*' FROM /* c */ #t WHERE id=:id");
            assertEquals("SELECT '/*' FROM #t WHERE id=?", parsed.parameterizedSql());
            assertEquals(List.of("id"), parsed.namedParameters());
            assertEquals("SELECT \"/*\" FROM #t WHERE id=?", ParsedSql.parse("SELECT \"/*\" FROM /* c */ #t WHERE id=:id").parameterizedSql());
            assertEquals("SELECT [/*] FROM #t WHERE id=?", ParsedSql.parse("SELECT [/*] FROM /* c */ #t WHERE id=:id").parameterizedSql());
            assertTrue(ParsedSql.parse("SELECT 1 -- /*\nFROM /* c */ #t WHERE id=:id").parameterizedSql().endsWith("FROM #t WHERE id=?"));
            // A comment with an inner "/*" still starts at its first opener, also when the comment spans lines.
            assertEquals("SELECT '/*' FROM #t WHERE id=?", ParsedSql.parse("SELECT '/*' FROM /* /tmp/* */ #t WHERE id=:id").parameterizedSql());
            final ParsedSql multiLine = ParsedSql.parse("SELECT 1 FROM /* wildcards\n/tmp/* */ #t WHERE id=:id");
            assertEquals("SELECT 1 FROM #t WHERE id=?", multiLine.parameterizedSql());
            assertEquals(List.of("id"), multiLine.namedParameters());
        }

        // A quote inside a block comment that also holds a second "/*" stopped the backward walk at the nearer opener, so
        // "/tmp" read as the word before "#t", which then read as a MySQL comment that swallowed the table and the binding.
        @Test
        void testApostropheInCommentWithInnerOpenerKeepsTemporaryTable() {
            final String[][] cases = { { "SELECT 1 FROM /* don't expand\n/tmp/* */ #t WHERE id=:id", "SELECT 1 FROM #t WHERE id=?", "id" },
                    { "SELECT 1 FROM /* don't expand /tmp/* */ #t WHERE id=:id", "SELECT 1 FROM #t WHERE id=?", "id" },
                    { "DELETE FROM t WHERE id IN (SELECT id FROM /* it's /x/* */ #ids) AND x = :x", "DELETE FROM t WHERE id IN (SELECT id FROM #ids) AND x = ?",
                            "x" },
                    // A quoted "/*" before the comment still does not open it.
                    { "SELECT '/*' FROM /* c */ #t WHERE id=:id", "SELECT '/*' FROM #t WHERE id=?", "id" } };

            for (final String[] c : cases) {
                final ParsedSql parsed = ParsedSql.parse(c[0]);
                assertEquals(c[1], parsed.parameterizedSql(), c[0]);
                assertEquals(List.of(c[2]), parsed.namedParameters(), c[0]);
            }
        }

        // The legacy SQL Server hint after an alias ("o (NOLOCK)") hid a following #temp table and the rest of its line.
        @Test
        void testLegacyTableHintAfterAliasKeepsFollowingTempTable() {
            ParsedSql parsed = ParsedSql.parse("UPDATE o SET flag = :f FROM Orders o (NOLOCK), #ids i WHERE o.id = i.id");
            assertEquals("UPDATE o SET flag = ? FROM Orders o (NOLOCK), #ids i WHERE o.id = i.id", parsed.parameterizedSql());

            final String sql = "SELECT * FROM t1 o (NOLOCK), #t WHERE id = ?";
            assertOffsets(sql, sql.indexOf('?'));
            assertEquals(sql, ParsedSql.parse(sql).parameterizedSql());
        }

        @Test
        void testTableHintsBeforeTempTablesRetainTheRestOfTheQuery() {
            for (final String table : List.of(".dbo.t WITH (NOLOCK)", "..t TABLESAMPLE (10 PERCENT)", "s, .dbo.t WITH (NOLOCK)")) {
                final String prefix = "SELECT * FROM " + table + ", #temp WHERE id = ";
                assertEquals(prefix + "?", ParsedSql.parse(prefix + ":id").parameterizedSql(), table);
                assertEquals(List.of("id"), ParsedSql.parse(prefix + ":id").namedParameters(), table);
            }
        }
    }

    @Nested
    class NamedParameterStorage {

        @Test
        void testRepeatedBindingsPreserveSpellingAndOrderBeyondTheCompactionThreshold() {
            for (final String marker : List.of(":userId", "#{userId}")) {
                for (final int count : new int[] { 31, 32, 33, 512 }) {
                    final String sql = "SELECT * FROM t WHERE id IN (" + marker + (", " + marker).repeat(count - 1) + ")";
                    final ParsedSql parsed = ParsedSql.parse(sql, null);
                    assertEquals("SELECT * FROM t WHERE id IN (" + QueryUtil.placeholders(count) + ")", parsed.parameterizedSql());
                    assertEquals(java.util.Collections.nCopies(count, "userId"), parsed.namedParameters());
                    assertEquals(count, parsed.parameterCount());

                    final ParsedSql withComment = ParsedSql.parse("/* leading */ " + sql, null);
                    assertEquals(parsed.namedParameters(), withComment.namedParameters());
                    assertEquals(parsed.parameterizedSql(), withComment.parameterizedSql());

                    final String other = marker.charAt(0) == ':' ? ":other" : "#{other}";
                    final ParsedSql mixed = ParsedSql.parse(sql + " AND other = " + other + " AND id = " + marker, null);
                    assertEquals(parsed.namedParameters(), mixed.namedParameters().subList(0, count));
                    assertEquals("other", mixed.namedParameters().get(count));
                    assertEquals("userId", mixed.namedParameters().getLast());
                }
            }
        }

        @Test
        void testParse_RepeatedNamedBindingsKeepEveryOccurrenceAndImmutableStorage() {
            final String sql = "SELECT " + ":id,:name,".repeat(24) + ":id";
            final ParsedSql parsed = ParsedSql.parse(sql, null);
            final List<String> expected = new ArrayList<>();
            for (int i = 0; i < 24; i++) {
                expected.add("id");
                expected.add("name");
            }
            expected.add("id");

            assertEquals("SELECT " + "?,".repeat(48) + "?", parsed.parameterizedSql());
            assertEquals(expected, parsed.namedParameters());
            assertEquals(49, parsed.parameterCount());
            for (int i = 2; i < expected.size(); i++) {
                assertSame(parsed.namedParameters().get(i % 2), parsed.namedParameters().get(i));
            }
            assertThrows(UnsupportedOperationException.class, () -> parsed.namedParameters().clear());

            // A repeated prefix followed by many distinct names must retain all names after the reuse cache fills.
            final StringBuilder varied = new StringBuilder("SELECT :id,:id");
            final List<String> variedNames = new ArrayList<>(List.of("id", "id"));
            for (int i = 0; i < 40; i++) {
                varied.append(",:p").append(i);
                variedNames.add("p" + i);
            }
            final ParsedSql distinct = ParsedSql.parse(varied.toString(), null);
            assertEquals("SELECT " + "?,".repeat(41) + "?", distinct.parameterizedSql());
            assertEquals(variedNames, distinct.namedParameters());
            assertEquals(42, distinct.parameterCount());
        }

        @Test
        void testParse_RepeatedNamesAfterUniqueHeaderShareStorage() {
            final String sql = "SELECT :tenantId," + ":id,".repeat(999) + ":id";
            assertTrue(sql.length() <= ParsedSql.MAX_CACHEABLE_SQL_LENGTH);
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertSame(parsed, ParsedSql.parse(sql));
            assertEquals(1_001, parsed.parameterCount());
            assertEquals("tenantId", parsed.namedParameters().get(0));
            assertEquals("SELECT " + "?,".repeat(1_000) + "?", parsed.parameterizedSql());
            for (int i = 1; i < parsed.namedParameters().size(); i++) {
                assertEquals("id", parsed.namedParameters().get(i));
                assertSame(parsed.namedParameters().get(1), parsed.namedParameters().get(i));
            }

            final ParsedSql mybatis = ParsedSql.parse("SELECT #{tenantId}," + "#{id,jdbcType=BIGINT},".repeat(63) + "#{id}", null);
            assertEquals(65, mybatis.parameterCount());
            assertEquals("tenantId", mybatis.namedParameters().get(0));
            for (int i = 2; i < mybatis.namedParameters().size(); i++) {
                assertSame(mybatis.namedParameters().get(1), mybatis.namedParameters().get(i));
            }

            // Equal lengths and final characters deliberately collide in the sample's cheap filter.
            // Distinct names remain distinct, while a later genuine repeat still enables sharing.
            final ParsedSql colliding = ParsedSql.parse("SELECT :a0,:b0,:c0,:b0," + ":c0,".repeat(29) + ":c0", null);
            assertEquals(34, colliding.parameterCount());
            assertEquals(List.of("a0", "b0", "c0", "b0"), colliding.namedParameters().subList(0, 4));
            assertSame(colliding.namedParameters().get(1), colliding.namedParameters().get(3));
            for (int i = 4; i < colliding.namedParameters().size(); i++) {
                assertEquals("c0", colliding.namedParameters().get(i));
                assertSame(colliding.namedParameters().get(2), colliding.namedParameters().get(i));
            }
        }

        @Test
        void testNameSharingLimitKeepsEveryBindingInOrder() {
            final StringBuilder sql = new StringBuilder("SELECT ");
            for (int i = 0; i < 300; i++) {
                sql.append(":p").append(i).append(", ");
            }
            final List<String> names = ParsedSql.parse(sql.append(":p0, :p255, :p256, :p299 FROM t").toString()).namedParameters();
            assertEquals(304, names.size());
            assertEquals(List.of("p0", "p255", "p256", "p299"), names.subList(300, 304));
            assertTrue(names.get(0) == names.get(300));
            assertTrue(names.get(255) == names.get(301));
        }

        // Repeated bindings share one String per distinct name, also when the repeat period exceeds a small sample.
        @Test
        void testRepeatedNamedParametersShareNameInstances() {
            for (final String separator : List.of(", ", ",")) {
                final StringBuilder sql = new StringBuilder("INSERT INTO t (");
                for (int c = 0; c < 20; c++) {
                    sql.append(c == 0 ? "" : separator).append('c').append(c);
                }
                sql.append(") VALUES ");
                for (int r = 0; r < 10; r++) {
                    sql.append(r == 0 ? "(" : ", (");
                    for (int c = 0; c < 20; c++) {
                        sql.append(c == 0 ? "" : separator).append(":col").append(c);
                    }
                    sql.append(')');
                }

                final List<String> names = ParsedSql.parse(sql.toString()).namedParameters();
                assertEquals(200, names.size());
                final java.util.Set<String> distinct = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                distinct.addAll(names);
                assertEquals(20, distinct.size(), separator);
            }
        }
    }

    @Nested
    class ParameterStyleValidation {

        @ParameterizedTest
        @ValueSource(strings = { "SELECT * FROM users WHERE id = #{userId} AND status = :status", "SELECT * FROM users WHERE id = :id AND name = #{name}",
                "SELECT * FROM users WHERE id = ? AND name = :name", "SELECT * FROM users WHERE id = ? AND name = :userName" })
        void testParseRejectsMixedPredicateBindings(final String sql) {
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql));
        }

        @Test
        void testParse_AdjacentMixedIBatisAndNamedThrows() {
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :id#{name} FROM users"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT #{name}:id FROM users"));
        }

        @Test
        void testParse_JdbcCallEscape_RejectsMixedParameterStyles() {
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("{? = call get_val(:id)}"));
        }

        @Test
        void testParse_MixedParameterStyleMessageNamesStylesAndSubscriptRule() {
            // A '?' that opens a subscript element is a placeholder, so a named binding in the same group is a
            // real mix. The rejection explains which '?' counted and why a JSON operator would not have.
            final String mixedSubscript = "SELECT ARRAY [?, :id]";
            final String subscriptMessage = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(mixedSubscript)).getMessage();

            assertTrue(subscriptMessage.contains("found positional '?' and named ':propName'"), subscriptMessage);
            assertTrue(subscriptMessage.contains("inside a bracket group"), subscriptMessage);
            assertTrue(subscriptMessage.contains("JSON existence operator"), subscriptMessage);
            assertTrue(subscriptMessage.contains("typed unary geometric operators"), subscriptMessage);
            assertTrue(subscriptMessage.contains("SQL/JSON constructor clauses"), subscriptMessage);
            assertTrue(subscriptMessage.contains("SQL: " + mixedSubscript), subscriptMessage);

            final String ibatisMessage = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY [?, #{id}]")).getMessage();
            assertTrue(ibatisMessage.contains("found positional '?' and iBatis/MyBatis '#{propName}'"), ibatisMessage);
            assertTrue(ibatisMessage.contains("inside a bracket group"), ibatisMessage);

            // Ordinary positional conflicts get the same general guidance, but no bracket-specific sentence.
            final String plainMessage = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = ? AND b = :b"))
                    .getMessage();
            assertTrue(plainMessage.contains("found positional '?' and named ':propName'"), plainMessage);
            assertFalse(plainMessage.contains("bracket group"), plainMessage);
            assertTrue(plainMessage.contains("JSON existence operator"), plainMessage);
            assertTrue(plainMessage.contains("typed unary geometric operators"), plainMessage);
            assertTrue(plainMessage.contains("SQL/JSON constructor clauses"), plainMessage);
            assertTrue(plainMessage.contains("SQL: SELECT * FROM t WHERE a = ? AND b = :b"), plainMessage);

            // Question marks in operators or quoted text do not justify positional-marker guidance.
            for (final String sql : List.of("SELECT * FROM t WHERE a = :a AND b = #{b}", "SELECT payload ? 'key', :a, #{b} FROM t",
                    "SELECT ARRAY[:a, #{b}, '?']")) {
                final String namedAndIbatis = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql)).getMessage();
                assertTrue(namedAndIbatis.contains("found named ':propName' and iBatis/MyBatis '#{propName}'"), namedAndIbatis);
                assertFalse(namedAndIbatis.contains("bracket group"), namedAndIbatis);
                assertFalse(namedAndIbatis.contains("JSON existence operators"), namedAndIbatis);
                assertFalse(namedAndIbatis.contains("typed unary geometric operators"), namedAndIbatis);
                assertFalse(namedAndIbatis.contains("SQL/JSON constructor clauses"), namedAndIbatis);
                assertFalse(namedAndIbatis.contains("In compact expressions"), namedAndIbatis);
                assertTrue(namedAndIbatis.contains("SQL: " + sql), namedAndIbatis);
            }
        }

        @Test
        void testParse_MixedStyleMessageExplainsCompactBindings() {
            // Compact arithmetic/concatenation retains its leading binding in both token streams.
            for (final String expression : List.of("?-1", "?||'x'")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    for (final String binding : List.of(":other", "#{other}")) {
                        final String sql = grouped ? "SELECT ARRAY[" + expression + ", " + binding + "]" : "SELECT " + expression + ", " + binding + " FROM t";
                        final String message = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql)).getMessage();

                        assertEquals(grouped, message.contains("inside a bracket group"), message);
                        assertTrue(message.contains("In compact expressions such as ?-1 and ?||'x', the leading '?' is a positional parameter."), message);
                        assertTrue(message.contains("SQL: " + sql), message);
                    }
                }
            }
        }

        @Test
        void testParse_MixedStyleMessageExplainsSqlJsonValuesAndUnaryOperators() {
            // Clause keywords do not turn a constructor's value placeholder into an operator. The diagnostic
            // must explain why that value still counts even though words surround its question mark.
            for (final boolean grouped : new boolean[] { false, true }) {
                final String prefix = grouped ? "SELECT ARRAY[" : "SELECT ";
                final String suffix = grouped ? "]" : " FROM t";

                for (final String binding : List.of(":other", "#{other}")) {
                    final String found = binding.startsWith(":") ? "found positional '?' and named ':propName'"
                            : "found positional '?' and iBatis/MyBatis '#{propName}'";

                    for (final String clause : List.of("NULL ON NULL", "ABSENT ON NULL", "FORMAT JSON")) {
                        final String sql = prefix + "JSON_OBJECT('k' VALUE ? " + clause + "), " + binding + suffix;
                        final String message = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql)).getMessage();

                        assertTrue(message.contains(found), message);
                        assertEquals(grouped, message.contains("inside a bracket group"), message);
                        assertTrue(message.contains("SQL/JSON constructor clauses"), message);
                        assertTrue(message.contains("are still parameters"), message);
                        assertTrue(message.contains("SQL: " + sql), message);
                    }

                    // The unary operator does not bind. Only the separate '?' creates the mixed-style error.
                    for (final String geometry : List.of("?- lseg '(0,0),(1,0)'", "?| line '{1,0,0}'")) {
                        final String sql = prefix + geometry + ", ?, " + binding + suffix;
                        final String message = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql)).getMessage();

                        assertTrue(message.contains(found), message);
                        assertEquals(grouped, message.contains("inside a bracket group"), message);
                        assertTrue(message.contains("typed unary geometric operators ('?-', '?|') are not parameters"), message);
                        assertTrue(message.contains("SQL: " + sql), message);

                        final ParsedSql namedOnly = ParsedSql.parse(prefix + geometry + ", " + binding + suffix);
                        assertEquals(1, namedOnly.parameterCount());
                        assertEquals(List.of("other"), namedOnly.namedParameters());
                        assertArrayEquals(new int[0], namedOnly.positionalParameterOffsets());
                    }
                }
            }
        }

        @Test
        void testParse_StandaloneSubscriptsRejectMixedParameterStyles() {
            for (final String sql : List.of("SELECT ARRAY [?, :id]", "SELECT ARRAY [ :id, ? ]", "SELECT ARRAY [?, #{id}]",
                    "SELECT ARRAY [ ? /* comment */ , :id ]", "SELECT ARRAY [ :id /* comment */ , ? ]")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
            }
        }

        // When a split "#{ b }" marker was joined with a closing token that carries a quote ("}'x'"), the joined
        // word looked quoted, so a ':name' in the same token was never scanned and the mixed-style check was skipped.
        @Test
        void testParse_MixedStylesAroundSplitMyBatisMarkerGluedToLiteralAreRejected() {
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = :a#{ b }'x'"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = #{ b }:a'x'"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = :a#{ b }"));
        }

        @Test
        void testParse_AmbiguousQuoteTokensPreserveLaterMixedStyleErrors() {
            for (final String name : List.of("\uD800", "\uDC00", "valid\uD800", "valid.\uDC00")) {
                for (final String laterStyles : List.of(" AND b = :id AND c = #{name}", " AND b = :id AND c = ?")) {
                    final String sql = "SELECT * FROM t WHERE a = :" + name + "['\\'':x]" + laterStyles;
                    final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql, null), sql);
                    final String foundStyles = laterStyles.endsWith("?") ? "found positional '?' and named ':propName'"
                            : "found named ':propName' and iBatis/MyBatis '#{propName}'";
                    assertTrue(error.getMessage().startsWith("Cannot mix parameter styles"), sql);
                    assertTrue(error.getMessage().contains(foundStyles), sql);
                }
            }
        }

        // The MyBatis pass turns "#{x}[:a]" into "?[:a]", whose bracket alone reads as a bracket-quoted identifier; the
        // named marker in the subscript must still trip the mixed-style guard.
        @Test
        void testIbatisSubscriptHoldingNamedMarkerIsMixedStyle() {
            for (final String sql : List.of("SELECT #{x}[:a] FROM t", "SELECT #{x}[ :a ] FROM t", "SELECT #{x}[1, :a] FROM t", "SELECT #{x}['k', :a] FROM t",
                    "SELECT #{x}[:a], #{y} FROM t")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
            }

            final ParsedSql nested = ParsedSql.parse("SELECT #{x}[#{y}] FROM t");
            assertEquals(List.of("x", "y"), nested.namedParameters());
            assertEquals("SELECT ?[?] FROM t", nested.parameterizedSql());
            assertEquals(List.of("x"), ParsedSql.parse("SELECT #{x:INT}[1] FROM t").namedParameters());
            assertEquals(List.of("x"), ParsedSql.parse("SELECT #{x}['a:b'] FROM t").namedParameters());
            assertEquals(List.of("key"), ParsedSql.parse("SELECT #{key}::[a :b] FROM t").namedParameters());
        }
    }

    @Nested
    class Caching {

        @Test
        void testParse_Caching() {
            String sql = "SELECT * FROM users WHERE id = :userId";
            ParsedSql parsed1 = ParsedSql.parse(sql);
            ParsedSql parsed2 = ParsedSql.parse(sql);
            assertSame(parsed1, parsed2);
        }

        // The cache is keyed by value: an equal but distinct String (padded or not) finds the cached instance.
        @Test
        void testParse_cacheLookupByEqualString() {
            final KeyedObjectPool<String, PoolableAdapter<ParsedSql>> cache = PoolFactory.createKeyedObjectPool(16, 60_000);

            try {
                final String sql = "SELECT * FROM key_t WHERE id = :id";
                final String inserted = new String(sql.toCharArray());
                final ParsedSql first = ParsedSql.parse(inserted, cache);
                assertSame(inserted, first.originalSql());
                assertSame(first, ParsedSql.parse(new String(sql.toCharArray()), cache));

                final String padded = "  " + sql + " ";
                final ParsedSql paddedParsed = ParsedSql.parse(padded, cache);
                assertSame(paddedParsed, ParsedSql.parse(new String(padded.toCharArray()), cache));
                assertEquals(2, cache.size());
            } finally {
                cache.close();
            }
        }

        @Test
        void testParse_WhitespaceVariantsUseSeparateCacheEntries() {
            ParsedSql canonical = ParsedSql.parse("SELECT * FROM canonical_cache_test");
            ParsedSql padded = ParsedSql.parse("  SELECT * FROM canonical_cache_test  ");

            assertNotSame(canonical, padded);
            assertEquals("SELECT * FROM canonical_cache_test", canonical.originalSql());
            assertEquals(canonical.originalSql(), padded.originalSql());
            assertEquals("SELECT * FROM canonical_cache_test", canonical.parameterizedSql());
            assertEquals(canonical.parameterizedSql(), padded.parameterizedSql());
            assertSame(canonical, ParsedSql.parse("SELECT * FROM canonical_cache_test"));
            assertSame(padded, ParsedSql.parse("  SELECT * FROM canonical_cache_test  "));
        }

        @Test
        void testParse_CachedInstance_ReturnsCorrectParameterCount() {
            // First parse populates the cache; second parse hits the unsynchronized fast path.
            // Both observations of parameterCount must agree (regression guard for unsafe publication).
            String sql = "SELECT * FROM users WHERE a = :a AND b = :b AND c = :c";
            ParsedSql first = ParsedSql.parse(sql);
            ParsedSql second = ParsedSql.parse(sql);
            assertSame(first, second, "ParsedSql.parse should return the cached instance");
            assertEquals(3, first.parameterCount());
            assertEquals(3, second.parameterCount());
        }

        @Test
        void testParameterizedSql_cacheReuse() {
            String sql = "SELECT * FROM users WHERE id = :userId";
            ParsedSql parsed = ParsedSql.parse(sql);

            String parameterizedSql1 = parsed.parameterizedSql();
            String parameterizedSql2 = parsed.parameterizedSql();

            assertEquals("SELECT * FROM users WHERE id = ?", parameterizedSql1);
            assertEquals("SELECT * FROM users WHERE id = ?", parameterizedSql2);
            assertEquals(List.of("userId"), parsed.namedParameters());
            assertEquals(1, parsed.parameterCount());
        }

        // Characterisation: concurrent cache hits must all see the one pooled instance.
        @Test
        void testParse_cachedInstanceIsSharedAcrossThreads() throws Exception {
            final String[] sqls = new String[8];
            final ParsedSql[] expected = new ParsedSql[sqls.length];
            final String positional = "SELECT id FROM shared_cache_t WHERE id IN (" + QueryUtil.placeholders(1024) + ")";
            final ParsedSql shared = ParsedSql.parse(positional);
            final int[] expectedOffsets = java.util.stream.IntStream.range(0, positional.length()).filter(i -> positional.charAt(i) == '?').toArray();

            for (int i = 0; i < sqls.length; i++) {
                sqls[i] = "SELECT * FROM shared_cache_t WHERE id = :id AND k = " + i + " AND x IN (:xs)";
                expected[i] = ParsedSql.parse(sqls[i]);
            }

            final int threads = 8;
            final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newFixedThreadPool(threads);
            final java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
            final List<java.util.concurrent.Future<Boolean>> results = new ArrayList<>();

            try {
                for (int t = 0; t < threads; t++) {
                    final int offset = t;
                    results.add(executor.submit(() -> {
                        start.await();

                        // First readers can race. A caller may adjust its own offsets without
                        // changing another reader's view of the shared statement.
                        final int[] positions = shared.positionalParameterOffsets();
                        assertArrayEquals(expectedOffsets, positions);
                        Arrays.fill(positions, -1);

                        for (int i = 0; i < 20_000; i++) {
                            final int k = (i + offset) % sqls.length;

                            if (ParsedSql.parse(sqls[k]) != expected[k]) {
                                return false;
                            }
                        }

                        return true;
                    }));
                }

                start.countDown();

                for (final java.util.concurrent.Future<Boolean> result : results) {
                    assertTrue(result.get(60, java.util.concurrent.TimeUnit.SECONDS), "every thread must get the cached instance");
                }
            } finally {
                executor.shutdownNow();
            }

            assertArrayEquals(expectedOffsets, shared.positionalParameterOffsets());
            assertEquals(List.of("id", "xs"), expected[0].namedParameters());
            assertEquals("SELECT * FROM shared_cache_t WHERE id = ? AND k = 0 AND x IN (?)", expected[0].parameterizedSql());
        }

        @Test
        void testParseReturnsTheValuePublishedBetweenItsCacheLookups() {
            final String sql = "SELECT id FROM t WHERE id = :id";
            final ParsedSql winner = ParsedSql.parse(sql, null);
            final PoolableAdapter<ParsedSql> entry = Poolable.wrap(winner, 60_000, 60_000);
            final AtomicInteger reads = new AtomicInteger();
            @SuppressWarnings("unchecked")
            final KeyedObjectPool<String, PoolableAdapter<ParsedSql>> cache = (KeyedObjectPool<String, PoolableAdapter<ParsedSql>>) Proxy
                    .newProxyInstance(KeyedObjectPool.class.getClassLoader(), new Class<?>[] { KeyedObjectPool.class }, (proxy, method, arguments) -> {
                        return switch (method.getName()) {
                            case "isClosed" -> false;
                            case "get" -> {
                                assertEquals(sql, arguments[0]);
                                yield reads.getAndIncrement() == 0 ? null : entry;
                            }
                            case "put" -> throw new AssertionError("The already published parse must be reused");
                            default -> throw new UnsupportedOperationException(method.getName());
                        };
                    });

            assertSame(winner, ParsedSql.parse(sql, cache));
            assertEquals(2, reads.get());
        }

        // The cache-length gate measures the SQL as given: surrounding whitespace counts, so no cached key exceeds the limit.
        @Test
        void testParse_cacheLengthGateCountsSurroundingWhitespace() {
            final KeyedObjectPool<String, PoolableAdapter<ParsedSql>> cache = PoolFactory.createKeyedObjectPool(16, 60_000);

            try {
                final String prefix = "SELECT * FROM t WHERE id = :id AND name = '";
                final String suffix = "'";
                final int fill = ParsedSql.MAX_CACHEABLE_SQL_LENGTH - prefix.length() - suffix.length();
                final String atLimit = prefix + Strings.repeat('x', fill) + suffix;
                assertEquals(ParsedSql.MAX_CACHEABLE_SQL_LENGTH, atLimit.length());

                // Exactly at the limit: cached.
                final ParsedSql first = ParsedSql.parse(atLimit, cache);
                assertSame(first, ParsedSql.parse(atLimit, cache));
                assertEquals(List.of("id"), first.namedParameters());
                assertEquals(1, cache.size());

                // One whitespace character over the limit: parsed fresh each time, never stored.
                for (final String padded : List.of(atLimit + " ", " " + atLimit, "\n" + atLimit)) {
                    assertEquals(ParsedSql.MAX_CACHEABLE_SQL_LENGTH + 1, padded.length());
                    final ParsedSql parsed = ParsedSql.parse(padded, cache);
                    assertNotSame(parsed, ParsedSql.parse(padded, cache));
                    assertEquals(atLimit, parsed.originalSql());
                    assertNull(cache.get(padded));
                }

                assertEquals(1, cache.size());

                // Below the limit, whitespace variants are separate (equal-valued) entries.
                final String shortSql = "SELECT 1 FROM t WHERE id = :id";
                final ParsedSql plain = ParsedSql.parse(shortSql, cache);
                final ParsedSql padded = ParsedSql.parse(shortSql + " ", cache);
                assertNotSame(plain, padded);
                assertEquals(plain, padded);
                assertSame(padded, ParsedSql.parse(shortSql + " ", cache));
                assertEquals(3, cache.size());
            } finally {
                cache.close();
            }
        }

        // SQL longer than MAX_CACHEABLE_SQL_LENGTH (as given, surrounding whitespace included) bypasses the cache entirely: neither looked up nor stored.
        @Test
        void testParse_sqlLongerThanMaxCacheableLengthBypassesCache() {
            assertEquals(4096, ParsedSql.MAX_CACHEABLE_SQL_LENGTH);

            final KeyedObjectPool<String, PoolableAdapter<ParsedSql>> cache = PoolFactory.createKeyedObjectPool(16, 60_000);

            try {
                final String prefix = "SELECT * FROM t WHERE id = :id AND name = '";
                final String suffix = "'";
                final int fill = ParsedSql.MAX_CACHEABLE_SQL_LENGTH - prefix.length() - suffix.length();
                final String atLimit = prefix + Strings.repeat('x', fill) + suffix;
                final String overLimit = prefix + Strings.repeat('x', fill + 1) + suffix;
                assertEquals(ParsedSql.MAX_CACHEABLE_SQL_LENGTH, atLimit.length());
                assertEquals(ParsedSql.MAX_CACHEABLE_SQL_LENGTH + 1, overLimit.length());

                // Exactly at the limit: still cached.
                final ParsedSql cachedAtLimit = ParsedSql.parse(atLimit, cache);
                assertSame(cachedAtLimit, ParsedSql.parse(atLimit, cache));
                assertEquals(1, cache.size());

                // One over the limit: parsed correctly every time, never stored, never looked up.
                final ParsedSql first = ParsedSql.parse(overLimit, cache);
                final ParsedSql second = ParsedSql.parse(overLimit, cache);
                assertNotSame(first, second);
                assertEquals(first, second);
                assertEquals(List.of("id"), first.namedParameters());
                assertEquals(prefix.replace(":id", "?") + Strings.repeat('x', fill + 1) + suffix, first.parameterizedSql());
                assertEquals(1, cache.size());
                assertNull(cache.get(overLimit));

                // Surrounding whitespace counts toward the limit, so the padded variant is over it and parsed fresh rather than the cached instance...
                assertNotSame(ParsedSql.parse(atLimit), ParsedSql.parse("   " + atLimit + "   "));
                // ...and oversized SQL through the public entry point is parsed fresh each call as well.
                assertNotSame(ParsedSql.parse(overLimit), ParsedSql.parse(overLimit));

                // Parse errors still propagate for oversized SQL.
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(overLimit + " AND x = ?", cache));
            } finally {
                cache.close();
            }
        }

        // A put the pool rejects (full, auto-balancing off, so put returns false) leaves the statement uncached.
        @Test
        void testParse_statementThePoolRejectsStaysUncached() {
            final KeyedObjectPool<String, PoolableAdapter<ParsedSql>> cache = PoolFactory.createKeyedObjectPool(1, 60_000, null, false, 0.2f);

            try {
                final String admittedSql = "SELECT * FROM reject_t WHERE id = :id";
                final ParsedSql admitted = ParsedSql.parse(admittedSql, cache);
                assertSame(admitted, ParsedSql.parse(admittedSql, cache));
                assertEquals(1, cache.size());

                final String rejectedSql = "SELECT * FROM reject_t WHERE name = :name";
                final ParsedSql rejected = ParsedSql.parse(rejectedSql, cache);
                assertEquals(List.of("name"), rejected.namedParameters());
                assertNull(cache.get(rejectedSql));
                assertNotSame(rejected, ParsedSql.parse(rejectedSql, cache));
                assertEquals(rejected, ParsedSql.parse(rejectedSql, cache));
                assertSame(admitted, ParsedSql.parse(admittedSql, cache));
            } finally {
                cache.close();
            }
        }

        // The parse cache pool closes itself in a JVM shutdown hook, after which every parse threw IllegalStateException.
        @Test
        void testParse_closedCacheIsTreatedAsMiss() {
            final KeyedObjectPool<String, PoolableAdapter<ParsedSql>> cache = PoolFactory.createKeyedObjectPool(16, 60_000);
            final String sql = "SELECT * FROM t WHERE id = :id";

            try {
                final ParsedSql cached = ParsedSql.parse(sql, cache);
                assertSame(cached, ParsedSql.parse(sql, cache));
            } finally {
                cache.close();
            }

            // Both previously cached and new SQL still parse, uncached.
            final ParsedSql afterClose = ParsedSql.parse(sql, cache);
            assertEquals("SELECT * FROM t WHERE id = ?", afterClose.parameterizedSql());
            assertEquals(List.of("id"), afterClose.namedParameters());
            assertNotSame(afterClose, ParsedSql.parse(sql, cache));
            assertEquals(afterClose, ParsedSql.parse(sql, cache));
            assertEquals("SELECT * FROM u WHERE a = ?", ParsedSql.parse("SELECT * FROM u WHERE a = #{a}", cache).parameterizedSql());

            // Parse errors still propagate.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = ? AND b = :b", cache));
        }

        // A cache closed concurrently (isClosed() still false while get/put throw IllegalStateException) must be a miss, not an error.
        @Test
        void testParse_cacheClosedConcurrentlyIsTreatedAsMiss() {
            @SuppressWarnings("unchecked")
            final KeyedObjectPool<String, PoolableAdapter<ParsedSql>> closing = (KeyedObjectPool<String, PoolableAdapter<ParsedSql>>) java.lang.reflect.Proxy
                    .newProxyInstance(KeyedObjectPool.class.getClassLoader(), new Class<?>[] { KeyedObjectPool.class }, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "isClosed":
                                return false;
                            case "get":
                            case "put":
                                throw new IllegalStateException("closed");
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                throw new UnsupportedOperationException(method.getName());
                        }
                    });

            final ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE id = :id", closing);
            assertEquals("SELECT * FROM t WHERE id = ?", parsed.parameterizedSql());
            assertEquals(List.of("id"), parsed.namedParameters());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = ? AND b = :b", closing));
        }

        // When the first use of ParsedSql happened inside a JVM shutdown hook, creating the cache threw and class init failed for good.
        @Test
        void testParse_cacheThatCouldNotBeCreatedIsPermanentMiss() {
            // What creating a pool throws once JVM shutdown has begun: the hook registration refused while the pool classes
            // initialize (wrapped by the JVM), their failed initialization later on, or the terminated shared evictor executor.
            for (final Throwable failure : List.of(new IllegalStateException("Shutdown in progress"),
                    new ExceptionInInitializerError(new IllegalStateException("Shutdown in progress")), new NoClassDefFoundError("Could not initialize class"),
                    new java.util.concurrent.RejectedExecutionException("rejected from Terminated executor"), new OutOfMemoryError("test"))) {
                assertNull(ParsedSql.createCache(() -> {
                    if (failure instanceof RuntimeException) {
                        throw (RuntimeException) failure;
                    }

                    throw (Error) failure;
                }), failure.toString());
            }

            final KeyedObjectPool<String, PoolableAdapter<ParsedSql>> created = PoolFactory.createKeyedObjectPool(16, 60_000);
            try {
                assertSame(created, ParsedSql.createCache(() -> created));
            } finally {
                created.close();
            }

            // Without a cache every parse is fresh and still correct.
            final String sql = "SELECT * FROM t WHERE id = :id";
            final ParsedSql first = ParsedSql.parse(sql, null);
            assertEquals("SELECT * FROM t WHERE id = ?", first.parameterizedSql());
            assertEquals(List.of("id"), first.namedParameters());
            assertNotSame(first, ParsedSql.parse(sql, null));
            assertEquals(first, ParsedSql.parse(sql, null));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = ? AND b = :b", null));
        }

        // Parse(String) used its pool unguarded, so a parse inside a JVM shutdown hook threw IllegalStateException
        // once the pool's own shutdown hook had closed it (and blank SQL threw that ISE instead of IllegalArgumentException).
        @Test
        void testParse_insideShutdownHookAfterCacheClosed() throws Exception {
            final String output = runShutdownParseProbe("afterCacheClosed");

            assertTrue(output.contains("CACHE_CLOSED true"), output);
            assertEquals(2, output.split("RESULT UPDATE t SET a = \\? WHERE id = \\? \\[a, id\\]", -1).length - 1, output);
            assertTrue(output.contains("BLANK IAE"), output);
            assertFalse(output.contains("FAILED"), output);
        }

        // When ParsedSql was first used inside a JVM shutdown hook, creating its pool failed its static initialization,
        // so that parse threw ExceptionInInitializerError and every later one NoClassDefFoundError.
        @Test
        void testParse_firstUseInsideShutdownHook() throws Exception {
            final String output = runShutdownParseProbe("firstUseInHook");

            assertEquals(2, output.split("RESULT UPDATE t SET a = \\? WHERE id = \\? \\[a, id\\]", -1).length - 1, output);
            assertTrue(output.contains("BLANK IAE"), output);
            assertFalse(output.contains("FAILED"), output);
        }
    }

    @Nested
    class Metadata {

        @Test
        void testParsedSql_classLevelExample() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = :userId AND status = :status");
            String parameterized = parsed.parameterizedSql();
            List<String> params = parsed.namedParameters();

            assertEquals("SELECT * FROM users WHERE id = ? AND status = ?", parameterized);
            assertEquals(Arrays.asList("userId", "status"), params);
        }

        @Test
        void testSql() {
            String originalSql = "SELECT * FROM users WHERE id = :userId";
            ParsedSql parsed = ParsedSql.parse(originalSql);
            assertEquals(originalSql, parsed.originalSql());
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @MethodSource("parameterizedSqlCases")
        void testParameterizedSqlReturnsExpectedQuery(final String sql, final String expectedSql) {
            final ParsedSql parsed = ParsedSql.parse(sql);
            final String parameterizedSql = parsed.parameterizedSql();
            assertNotNull(parameterizedSql);
            assertEquals(expectedSql, parameterizedSql);
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @MethodSource("namedParameterCases")
        void testNamedParametersReturnsExpectedNames(final String sql, final List<String> expectedNames) {
            final ParsedSql parsed = ParsedSql.parse(sql);
            final ImmutableList<String> params = parsed.namedParameters();
            assertNotNull(params);
            assertEquals(expectedNames, params);
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @MethodSource("parameterCountCases")
        void testParameterCountReturnsExpectedTotal(final String sql, final int expectedCount) {
            assertEquals(expectedCount, ParsedSql.parse(sql).parameterCount());
        }

        private static Stream<Arguments> parameterizedSqlCases() {
            return Stream.of(Arguments.of("SELECT * FROM users WHERE id = :userId AND status = :status", "SELECT * FROM users WHERE id = ? AND status = ?"),
                    Arguments.of("SELECT * FROM users WHERE id = :userId AND name = :name", "SELECT * FROM users WHERE id = ? AND name = ?"),
                    Arguments.of("SELECT * FROM users WHERE id = :userId AND name = :userName", "SELECT * FROM users WHERE id = ? AND name = ?"),
                    Arguments.of("SELECT * FROM users WHERE id = ?", "SELECT * FROM users WHERE id = ?"),
                    Arguments.of("SELECT * FROM users WHERE id = ? AND status = ?", "SELECT * FROM users WHERE id = ? AND status = ?"),
                    Arguments.of("SELECT * FROM users WHERE id = :userId", "SELECT * FROM users WHERE id = ?"));
        }

        private static Stream<Arguments> namedParameterCases() {
            return Stream.of(Arguments.of("SELECT * FROM users WHERE name = :name AND age > :minAge", List.of("name", "minAge")),
                    Arguments.of("SELECT * FROM users WHERE id = ?", List.of()),
                    Arguments.of("SELECT * FROM users WHERE age > :minAge AND age < :maxAge", List.of("minAge", "maxAge")),
                    Arguments.of("SELECT * FROM users WHERE id = :userId", List.of("userId")),
                    Arguments.of("SELECT * FROM users WHERE id = :userId AND status = :status", List.of("userId", "status")),
                    Arguments.of("SELECT * FROM users WHERE id = ? AND status = ?", List.of()));
        }

        private static Stream<Arguments> parameterCountCases() {
            return Stream.of(Arguments.of("INSERT INTO users (name, email, age) VALUES (:name, :email, :age)", 3), Arguments.of("SELECT * FROM users", 0),
                    Arguments.of("INSERT INTO users (name, email, age) VALUES (?, ?, ?)", 3),
                    Arguments.of("INSERT INTO users (name, email) VALUES (:name, :email)", 2),
                    Arguments.of("SELECT * FROM users WHERE id = :userId AND status = :status", 2),
                    Arguments.of("SELECT * FROM users WHERE id = ? AND name = ?", 2), Arguments.of("SELECT * FROM users WHERE id = :userId", 1));
        }
    }

    @Nested
    class PositionalParameters {

        @ParameterizedTest(name = "[{index}] {0}")
        @MethodSource("positionalParameterCases")
        void testParseWithPositionalQuestionMarkParameters(final String sql, final int expectedCount) {
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertNotNull(parsed);
            assertEquals(sql, parsed.originalSql());
            assertEquals(sql, parsed.parameterizedSql());
            assertTrue(parsed.namedParameters().isEmpty());
            assertEquals(expectedCount, parsed.parameterCount());
        }

        @Test
        void testParse_CommaBindingShortcutFallsBackForExpressionSyntax() {
            // Commas alone do not establish a simple binding list: quoted text, comments, operators
            // and nested expressions still require the complete classifier.
            for (final String expression : List.of("?, doc ?? 'k', ?", "?, doc ? 'k', ?", "?, '?', ?", "?, COALESCE(?, 0)", "? /* ? */ , ?", "? -- ?\n, ?",
                    "? + ?", "JSON_OBJECT('k' VALUE ? NULL ON NULL), ?")) {
                final String sql = "SELECT ARRAY[" + expression + "] FROM t";
                assertEquals(2, ParsedSql.parse(sql).parameterCount(), sql);
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql + " WHERE id = :id"), sql);
            }
            assertEquals(0, ParsedSql.parse("SELECT ARRAY[??]").parameterCount());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[?, :id]"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[?, #{id}]"));
        }

        @Test
        void testParse_CommaSeparatedBindingsRetainAllOffsetsAcrossGroups() {
            // A large first group donates its offset array; later markers must append without losing it.
            for (final String prefix : List.of("ARRAY", "arr", "ARRAY ")) {
                final String sql = "SELECT " + prefix + "[ ? ,\t? ,\n? ], arr[?][?], ARRAY[" + String.join(", ", java.util.Collections.nCopies(2048, "?"))
                        + "] FROM t WHERE id = ?";
                final ParsedSql parsed = ParsedSql.parse(sql);
                final int[] expected = java.util.stream.IntStream.range(0, sql.length()).filter(i -> sql.charAt(i) == '?').toArray();
                assertEquals(2054, parsed.parameterCount(), sql);
                assertArrayEquals(expected, parsed.positionalParameterOffsets(), sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
            }
        }

        @Test
        void testParse_ConvertedMarkerNeverFormsPgJdbcEscape() {
            // A converted marker adjacent to an unpaired '?' used to yield "??", which pgJDBC and ParsedSql
            // itself read as an escaped operator, silently dropping the counted binding.
            final String[][] cases = { { "SELECT * FROM t WHERE payload?:key", "SELECT * FROM t WHERE payload? ?" },
                    { "SELECT * FROM t WHERE payload?#{key}", "SELECT * FROM t WHERE payload? ?" },
                    { "SELECT * FROM t WHERE payload @?:path", "SELECT * FROM t WHERE payload @? ?" },
                    { "SELECT * FROM t WHERE x = :a:b", "SELECT * FROM t WHERE x = ? ?" },
                    { "SELECT * FROM t WHERE x = #{a}#{b}", "SELECT * FROM t WHERE x = ? ?" }, { "SELECT a[:lo:hi] FROM t", "SELECT a[? ?] FROM t" },
                    { "SELECT * FROM t WHERE #{a}?|array['x']", "SELECT * FROM t WHERE ? ?|array['x']" },
                    { "SELECT * FROM t WHERE :a?|array['x']", "SELECT * FROM t WHERE ? ?|array['x']" },
                    { "SELECT a[#{a}?|x] FROM t", "SELECT a[? ?|x] FROM t" },
                    // Complete escapes cannot pair with the converted marker, so the output stays compact.
                    { "SELECT * FROM t WHERE payload??:key", "SELECT * FROM t WHERE payload???" },
                    { "SELECT * FROM t WHERE payload ?? :key", "SELECT * FROM t WHERE payload ?? ?" } };

            for (final String[] c : cases) {
                final ParsedSql parsed = ParsedSql.parse(c[0]);
                assertEquals(c[1], parsed.parameterizedSql(), c[0]);
                assertEquals(parsed.parameterCount(), ParsedSql.parse(parsed.parameterizedSql()).parameterCount(), c[0]);
            }
        }

        @Test
        void testParameterizedSql_placeholderGluedToLineComment_dropsComment() {
            // "?--" used to lex as the operator "?-" plus "-", so the comment survived, the newline was
            // collapsed and the comment swallowed the second predicate (1 placeholder instead of 2).
            final String sql = "SELECT * FROM t WHERE id = ?-- the id\nAND name = ?";
            final ParsedSql parsed = ParsedSql.parse(sql);

            assertEquals(2, parsed.parameterCount());
            assertEquals("SELECT * FROM t WHERE id = ? AND name = ?", parsed.parameterizedSql());
            assertArrayEquals(new int[] { 27, 49 }, parsed.positionalParameterOffsets());

            // the same shape with a block comment glued to the placeholder
            final ParsedSql block = ParsedSql.parse("SELECT * FROM t WHERE id = ?/* the id */AND name = ?");
            assertEquals(2, block.parameterCount());
            assertEquals("SELECT * FROM t WHERE id = ? AND name = ?", block.parameterizedSql());
        }

        @Test
        void testParse_DeferredOperandChecksKeepQuestionMarkContexts() {
            for (final String expression : List.of("doc /* gap */ ? 'k'", "(doc) ? 'k'", "doc ? :key", "doc ? #{key}", "?- CAST(:key AS line)",
                    "JSON_OBJECT('k' VALUE :key NULL ON NULL)")) {
                final ParsedSql parsed = ParsedSql.parse("SELECT " + expression + " FROM t");
                final boolean named = expression.contains(":key") || expression.contains("#{key}");
                assertEquals(named ? 1 : 0, parsed.parameterCount(), expression);
                assertEquals(named ? List.of("key") : List.of(), parsed.namedParameters(), expression);
                assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), expression);
            }
            for (final String expression : List.of("? + ?", "? || ?", "? /* gap */ + ?", "COALESCE(?, ?)", "?- ?::line, ?")) {
                assertEquals(2, ParsedSql.parse("SELECT " + expression).parameterCount(), expression);
            }
        }

        @Test
        void testSimplePositionalStatementsKeepOffsetsInTheTrimmedSource() {
            for (final int size : new int[] { 1, 2, 16, 17, 1024, 4096 }) {
                final String sql = "SELECT id FROM t WHERE score >= ? AND id IN (" + QueryUtil.placeholders(size) + ") AND active=? ; ;";
                final ParsedSql parsed = ParsedSql.parse("  " + sql + "\n", null);
                assertEquals(sql, parsed.originalSql());
                assertEquals(sql.substring(0, sql.lastIndexOf('?') + 1), parsed.parameterizedSql());
                assertTrue(parsed.isDataOperation());
                assertEquals(size + 2, parsed.parameterCount());
                assertTrue(parsed.namedParameters().isEmpty());
                final int[] expected = java.util.stream.IntStream.range(0, sql.length()).filter(i -> sql.charAt(i) == '?').toArray();
                final int[] first = parsed.positionalParameterOffsets();
                assertArrayEquals(expected, first);
                first[0] = -1;
                assertArrayEquals(expected, parsed.positionalParameterOffsets());
                assertArrayEquals(Arrays.stream(expected).map(i -> i + 2).toArray(), QueryUtil.positionalParameterOffsets("  " + sql));
            }
        }

        @Test
        void testParse_PositionalMetadataKeepsFallbackOffsetsAndOwnership() {
            final String sql = "SELECT #{ }, '?', ?, ARRAY[? /* ? */, ?], doc ? 'key', ?";
            final ParsedSql parsed = ParsedSql.parse(sql, null);
            final int array = sql.indexOf("ARRAY[");
            final int[] expected = { sql.indexOf("?, ARRAY"), sql.indexOf('?', array), sql.indexOf(", ?]") + 2, sql.lastIndexOf('?') };
            assertEquals(sql, parsed.parameterizedSql());
            assertEquals(4, parsed.parameterCount());
            assertArrayEquals(expected, parsed.positionalParameterOffsets());
            assertArrayEquals(expected, QueryUtil.positionalParameterOffsets(sql));
            final int[] exposed = parsed.positionalParameterOffsets();
            exposed[0] = -1;
            assertArrayEquals(expected, parsed.positionalParameterOffsets());

            final String direct = "SELECT " + "?,".repeat(127) + "?";
            final int[] directExpected = java.util.stream.IntStream.range(0, 128).map(i -> 7 + 2 * i).toArray();
            assertArrayEquals(directExpected, ParsedSql.parse(direct, null).positionalParameterOffsets());
        }

        @Test
        void testParse_PositionalOffsetsExcludeExtraSourceQuestionMarks() {
            // Equal raw/classified counts are the shortcut's proof. An extra '?' must force alignment,
            // whether it is before or after the bindings and whether the binding list is sparse or dense.
            for (final int count : new int[] { 1, 64 }) {
                final String array = "ARRAY[" + String.join(",", java.util.Collections.nCopies(count, "?")) + "]";
                for (final String extra : List.of("'?'", "doc ? 'k'", "doc ?? 'k'", "?- line '{1,0,0}'", "[what?]")) {
                    for (final boolean before : new boolean[] { false, true }) {
                        final String sql = "SELECT " + (before ? extra + ", " + array : array + ", " + extra) + " FROM t /* ? */ WHERE id = ?";
                        final int start = sql.indexOf("ARRAY[");
                        final int[] expected = new int[count + 1];
                        for (int i = 0; i < count; i++) {
                            expected[i] = start + "ARRAY[".length() + 2 * i;
                        }
                        expected[count] = sql.lastIndexOf('?');
                        final ParsedSql parsed = ParsedSql.parse(sql);
                        assertEquals(count + 1, parsed.parameterCount(), sql);
                        assertArrayEquals(expected, parsed.positionalParameterOffsets(), sql);
                    }
                }
            }
        }

        @Test
        void testParse_PositionalOffsetsRetainSourceLocationsWithoutSpecialSyntax() {
            // The direct-offset shortcut must retain original spacing and the trimmed source's indexes.
            for (final String body : List.of("?", "? + ?", "?::int, ?", "ARRAY[? ,\t?], ?", "arr[?][?], ?")) {
                final String source = "SELECT " + body + " FROM t /* no binding here */ WHERE id = ?";
                final ParsedSql parsed = ParsedSql.parse("  " + source + "  ");
                final int[] expected = java.util.stream.IntStream.range(0, source.length()).filter(i -> source.charAt(i) == '?').toArray();
                assertEquals(expected.length, parsed.parameterCount(), source);
                assertArrayEquals(expected, parsed.positionalParameterOffsets(), source);
                final int[] returned = parsed.positionalParameterOffsets();
                returned[0] = -1;
                assertArrayEquals(expected, parsed.positionalParameterOffsets(), "Cached offsets must remain immutable");
            }
        }

        @Test
        void testParse_QuotePrefixesAndSparseOffsetFallbackAcrossSeveralGroups() {
            // Prefix-only quote checks must leave prefixed literals opaque. Extra literal markers force
            // the sparse ordinary/group positions to merge back into their original source order.
            final String sql = "SELECT ?, N'ARRAY[?]', ARRAY['?', ?], arr[?][?], '?' FROM t WHERE id = ?";
            final ParsedSql parsed = ParsedSql.parse(sql);
            final int arrayMarker = sql.indexOf(", ?]") + 2;
            final int chained = sql.indexOf("arr[");
            assertEquals(5, parsed.parameterCount());
            assertArrayEquals(new int[] { sql.indexOf('?'), arrayMarker, chained + 4, chained + 7, sql.lastIndexOf('?') }, parsed.positionalParameterOffsets());
            assertEquals(sql, parsed.parameterizedSql());
            for (final String marker : List.of(":id", "#{id}")) {
                final String namedSql = "SELECT N'ARRAY[" + marker + "]', ARRAY['" + marker + "', " + marker + "]";
                final ParsedSql named = ParsedSql.parse(namedSql);
                assertEquals(1, named.parameterCount(), namedSql);
                assertEquals(List.of("id"), named.namedParameters(), namedSql);
                assertEquals("SELECT N'ARRAY[" + marker + "]', ARRAY['" + marker + "', ?]", named.parameterizedSql(), namedSql);
            }
        }

        @Test
        void testPositionalParameterOffsets_verticalTabGluedToIdentifier_alignsInSlowPath() {
            // A vertical tab is Java whitespace but not tokenizer whitespace, so it stays inside the token
            // "\u000Bx"; the source walk must not skip it, or the token is never found (used to throw ISE).
            final String sql = "SELECT ?\u000Bx FROM t WHERE '?' = ?"; // the quoted '?' forces the source-alignment path
            final ParsedSql parsed = ParsedSql.parse(sql);

            assertEquals(2, parsed.parameterCount());
            assertArrayEquals(new int[] { 7, 30 }, parsed.positionalParameterOffsets());

            // and the raw-offset fast path agrees for the same shape without the quoted marker
            final ParsedSql fast = ParsedSql.parse("SELECT ?\u000Bx FROM t WHERE a = ?");
            assertArrayEquals(new int[] { 7, 28 }, fast.positionalParameterOffsets());
        }

        @Test
        void testPositionalParameterOffsetsMatchCountedPlaceholders() {
            // The offsets point at exactly the '?' characters parameterCount() counted, in the ORIGINAL text:
            // not the JSON operator, not the '?' in a literal, a comment or a bracket-quoted identifier, but the
            // one inside an array subscript.
            final String sql = "SELECT arr[?] FROM t WHERE doc ? 'key' AND k = 'a?' AND [w?] = ? /* ? */ -- ?\n AND z = ?";
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(3, parsed.parameterCount());

            final int[] offsets = parsed.positionalParameterOffsets();
            assertEquals(3, offsets.length);
            assertEquals(sql.indexOf("arr[?]") + 4, offsets[0]);
            assertEquals(sql.indexOf("[w?] = ?") + 7, offsets[1]);
            assertEquals(sql.lastIndexOf('?'), offsets[2]);

            for (final int offset : offsets) {
                assertEquals('?', sql.charAt(offset));
            }

            // Fresh array on every call; whitespace runs collapsed by the tokenizer do not shift the offsets.
            assertEquals(false, offsets == parsed.positionalParameterOffsets());
            final String spaced = "SELECT  *\tFROM t\n WHERE  a = ?  AND b = ?";
            final int[] spacedOffsets = ParsedSql.parse(spaced).positionalParameterOffsets();
            assertEquals(2, spacedOffsets.length);
            assertEquals(spaced.indexOf('?'), spacedOffsets[0]);
            assertEquals(spaced.lastIndexOf('?'), spacedOffsets[1]);

            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE name = :name").positionalParameterOffsets().length);
            assertEquals(0, ParsedSql.parse("SELECT [what?] FROM t").positionalParameterOffsets().length);
        }

        @Test
        void testPositionalParameterOffsetsSkipACommentSharingItsFirstCharacterWithTheNextToken() {
            // The comment openers "/*" and "--" start with the operator tokens "/" and "-", so a comment
            // immediately followed by such an operator must still be skipped while the token stream is walked back
            // onto the original text. Otherwise the operator matches the opener, the comment is never skipped, and
            // the offset of the real placeholder lands on the commented-out '?' instead.
            final String block = "SELECT 1 /* ? */ / ?";
            final ParsedSql blockParsed = ParsedSql.parse(block);
            assertEquals(1, blockParsed.parameterCount());
            assertArrayEquals(new int[] { block.lastIndexOf('?') }, blockParsed.positionalParameterOffsets());

            final String line = "SELECT 1 -- ?\n -?";
            final ParsedSql lineParsed = ParsedSql.parse(line);
            assertEquals(1, lineParsed.parameterCount());
            assertArrayEquals(new int[] { line.lastIndexOf('?') }, lineParsed.positionalParameterOffsets());

            final String hash = "SELECT 1 # x\n -?";
            assertArrayEquals(new int[] { hash.lastIndexOf('?') }, ParsedSql.parse(hash).positionalParameterOffsets());
            assertAmbiguousHashLine("SELECT 1 # ?\n -?");

            // Several comments in a row, and a comment that is itself followed by another comment opener.
            final String chained = "SELECT ? /* ? */ /* ? */ / ? FROM t";
            final ParsedSql chainedParsed = ParsedSql.parse(chained);
            assertEquals(2, chainedParsed.parameterCount());
            assertArrayEquals(new int[] { chained.indexOf('?'), chained.lastIndexOf('?') }, chainedParsed.positionalParameterOffsets());

            // A "-" or "/" token that merely follows a comment-free expression is unaffected.
            final String plain = "SELECT 1 / ? - ?";
            assertArrayEquals(new int[] { plain.indexOf('?'), plain.lastIndexOf('?') }, ParsedSql.parse(plain).positionalParameterOffsets());
        }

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

        private static Stream<Arguments> positionalParameterCases() {
            return Stream.of(Arguments.of("SELECT * FROM users WHERE id = ?", 1), Arguments.of("SELECT * FROM users WHERE age > ? AND status = ?", 2),
                    Arguments.of("SELECT * FROM users WHERE id = ? AND status = ?", 2), Arguments.of("UPDATE users SET status = ? WHERE id = ?", 2));
        }
    }

    @Nested
    class SourceOffsetFallbacks {

        @Test
        void testQuestionMarkOffsetFastPathsRejectMismatchedCounts() throws Exception {
            final var scan = ParsedSql.class.getDeclaredMethod("fillQuestionMarkOffsets", String.class, int[].class);
            scan.setAccessible(true);
            final int[] dense = new int[2];
            final int[] sparse = new int[1];
            assertTrue((boolean) scan.invoke(null, "??", dense));
            assertArrayEquals(new int[] { 0, 1 }, dense);
            assertTrue((boolean) scan.invoke(null, "SELECT ?", sparse));
            assertArrayEquals(new int[] { 7 }, sparse);
            assertFalse((boolean) scan.invoke(null, "??", sparse));
            assertFalse((boolean) scan.invoke(null, "?", dense));
            assertFalse((boolean) scan.invoke(null, "SELECT 1", sparse));
            assertFalse((boolean) scan.invoke(null, "SELECT ?, ?", sparse));
        }

        @Test
        void testQuestionMarkOffsetsOverwritePartialResultsDuringTokenAlignment() {
            for (final String separator : List.of(",", ", /* gap */ ")) {
                final String sql = "SELECT '?', " + ("?" + separator).repeat(512) + "?";
                final int[] expected = new int[513];
                int cursor = sql.indexOf('?');
                for (int i = 0; i < expected.length; i++) {
                    cursor = sql.indexOf('?', cursor + 1);
                    expected[i] = cursor;
                }
                assertArrayEquals(expected, ParsedSql.parse(sql).positionalParameterOffsets());
            }
        }

        @Test
        void testSourceAlignmentRejectsMissingTokensInsteadOfGuessingOffsets() throws Exception {
            final var align = ParsedSql.class.getDeclaredMethod("alignTokenSourceOffsets", String.class, List.class);
            final var end = ParsedSql.class.getDeclaredMethod("endOfLastAlignedToken", List.class, int[].class);
            final var resolve = ParsedSql.class.getDeclaredMethod("resolvePositionalParameterOffsets", String.class, List.class, IntList.class, IntList.class);
            align.setAccessible(true);
            end.setAccessible(true);
            resolve.setAccessible(true);
            final String sql = "SELECT /* ignored ? */ ?";
            assertArrayEquals(new int[] { 0, -1, sql.lastIndexOf('?') }, (int[]) align.invoke(null, sql, List.of("SELECT", " ", "?")));
            assertNull(align.invoke(null, sql, List.of("SELECT", "missing")));
            assertEquals(-1, end.invoke(null, List.of(" ", ""), new int[] { -1, -1 }));
            assertNull(resolve.invoke(null, sql, List.of("missing", "?"), IntList.of(1), IntList.of(0)));
            assertNull(resolve.invoke(null, "SELECT ?", List.of("SELECT", "?"), IntList.of(3), IntList.of(0)));
        }

        @Test
        void testDroppedCommentScannerHonorsTheRequestedGapBoundary() throws Exception {
            final var scan = ParsedSql.class.getDeclaredMethod("firstLineBreakInDroppedBlockComment", String.class, int.class, int.class);
            scan.setAccessible(true);
            for (final String gap : List.of(" \t", "/* no line break */", "-- no line break", "# no line break")) {
                assertEquals(false, scan.invoke(null, gap, 0, gap.length()), gap);
            }
            final String unclosed = "/* first\nsecond";
            assertEquals(true, scan.invoke(null, unclosed, 0, unclosed.length()));
            final String closed = "/* first\nsecond */";
            assertEquals(true, scan.invoke(null, closed, 0, closed.indexOf("second")));
            assertEquals(false, scan.invoke(null, "\n/* second\n */", 0, 14));
        }

        @Test
        void testLineBreakScannerRequiresFollowingNonWhitespace() throws Exception {
            final var scan = ParsedSql.class.getDeclaredMethod("hasTextAfterLineBreak", String.class, int.class);
            scan.setAccessible(true);
            for (final String text : List.of("", "same line", "first\n \t\r")) {
                assertEquals(false, scan.invoke(null, text, 0), text);
            }
            assertEquals(true, scan.invoke(null, "first\r\n SELECT", 0));
        }

        @Test
        void testCompactCastAndPostfixClausePreserveOnlyTheJdbcBinding() {
            final String sql = "SELECT lhs::point ? rhs::point, ? COLLATE \"C\" FROM t";
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(1, parsed.parameterCount());
            assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets());
            assertEquals(sql, parsed.parameterizedSql());
        }

        @Test
        void testDiscardedHashCommentsDoNotSupplyLaterMarkerOffsets() {
            // Lone "#" token must not align against an earlier discarded "#@comment" before "##{".
            final String afterDiscardedHashAtPositional = "#@comment ?\nSELECT 1 WHERE ##{} AND b = ?";
            assertArrayEquals(new int[] { afterDiscardedHashAtPositional.lastIndexOf('?') },
                    ParsedSql.parse(afterDiscardedHashAtPositional).positionalParameterOffsets());
            final String afterDiscardedHashAtSubscript = "#@comment arr[0]\nSELECT 1 WHERE ##{} AND arr[1]";
            assertArrayEquals(new int[] { afterDiscardedHashAtSubscript.lastIndexOf('[') }, subscriptOpeningOffsets(afterDiscardedHashAtSubscript));
        }
    }

    @Nested
    class HashComments {

        @Test
        void testParse_withHashCommentAtLineStartWithoutSpace() {
            String sql = "#ignore :fake ?\nSELECT * FROM users WHERE id = :userId";
            ParsedSql parsed = ParsedSql.parse(sql);

            assertNotNull(parsed);
            List<String> namedParams = parsed.namedParameters();
            assertEquals(1, namedParams.size());
            assertEquals("userId", namedParams.get(0));
        }

        @Test
        void testParse_withHashComments() {
            String sql = "SELECT * FROM users WHERE id = :userId # ignore fake";
            ParsedSql parsed = ParsedSql.parse(sql);

            assertNotNull(parsed);
            List<String> namedParams = parsed.namedParameters();
            assertEquals(1, namedParams.size());
            assertEquals("userId", namedParams.get(0));
            assertEquals("SELECT * FROM users WHERE id = ? # ignore fake", parsed.parameterizedSql());
            assertAmbiguousHashLine("SELECT * FROM users WHERE id = :userId # ignore :fake ?");
        }

        @Test
        void testParse_withHashCommentsWithoutSpace() {
            String sql = "SELECT * FROM users WHERE id = :userId#ignore fake";
            ParsedSql parsed = ParsedSql.parse(sql);

            assertNotNull(parsed);
            List<String> namedParams = parsed.namedParameters();
            assertEquals(1, namedParams.size());
            assertEquals("userId", namedParams.get(0));
            assertEquals("SELECT * FROM users WHERE id = ?#ignore fake", parsed.parameterizedSql());
            assertAmbiguousHashLine("SELECT * FROM users WHERE id = :userId#ignore :fake ?");
        }

        // A hash operator token ("?#", "##", "#>", "#-") is SQL to the tokenizer but opens a line comment on MySQL.
        // The rebuild collapsed the line break that ends that comment, so on MySQL "SET balance = ?# note\nWHERE id = 42" ran
        // as "SET balance = ?" and updated every row; an unterminated "/*" on such a line also dropped the lines after it.
        @Test
        void testParse_lineBreakEndingALineThatHoldsHashOperatorIsKept() {
            ParsedSql parsed = ParsedSql.parse("UPDATE account SET balance = ?# new balance\nWHERE id = 42");
            assertEquals("UPDATE account SET balance = ?# new balance\nWHERE id = 42", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());

            assertEquals("UPDATE account SET status = 1 ## reset\nWHERE id = 42",
                    ParsedSql.parse("UPDATE account SET status = 1 ## reset\nWHERE id = 42").parameterizedSql());

            parsed = ParsedSql.parse("UPDATE account SET balance = :b#> c\r\n  WHERE id = :id");
            assertEquals("UPDATE account SET balance = ?#> c\nWHERE id = ?", parsed.parameterizedSql());
            assertEquals(List.of("b", "id"), parsed.namedParameters());

            assertEquals("SELECT payload #- '{a}'\nFROM events WHERE id = ?",
                    ParsedSql.parse("SELECT payload #- '{a}'\nFROM events\nWHERE id = ?").parameterizedSql());

            // A "/*" opened on such a line is comment text to MySQL, which reads the next line as SQL again: keep it as written.
            assertEquals("UPDATE account SET a = ?# x /* y\nWHERE id = 1",
                    ParsedSql.parse("UPDATE account SET a = ?# x /* y\nWHERE id = 1").parameterizedSql());

            // A spaced '#' line is kept as written with its line break (PostgreSQL reads '#' as XOR), and a temp-table name
            // keeps collapsing.
            assertEquals("UPDATE account SET a = ? # x\nWHERE id = 1", ParsedSql.parse("UPDATE account SET a = ? # x\nWHERE id = 1").parameterizedSql());
            assertEquals("SELECT * FROM #t WHERE id = ?", ParsedSql.parse("SELECT * FROM #t\nWHERE id = ?").parameterizedSql());
            assertEquals("SELECT a FROM t WHERE b ?# c AND d = ?", ParsedSql.parse("SELECT a FROM t WHERE b ?# c AND d = ?").parameterizedSql());
        }

        // PostgreSQL reads '#' as XOR. Dropping the '#' line as a MySQL comment removed the WHERE restriction.
        @Test
        void testHashLineAfterSqlIsKeptAsWritten() {
            for (final String sql : List.of("UPDATE t SET flags = flags # 4 WHERE id = 5", "DELETE FROM t WHERE a = b # 1 AND id = 5",
                    "SELECT a # b, c FROM t WHERE id = 5", "UPDATE t SET a = 1 # note\nWHERE id = 5", "UPDATE t SET a = 1 # note\r\nWHERE id = 5",
                    "UPDATE t SET a = 1 #note\nWHERE id = 5", "UPDATE t SET a = 1 #\nWHERE id = 5",
                    // A '#' glued to text and ending the statement is kept too ("flags#4" is XOR to PostgreSQL).
                    "UPDATE t SET n = 1, flags = flags#4 WHERE id = 5", "SELECT a FROM t WHERE x = 1 #4", "SELECT a FROM t #c", "SELECT a FROM t #",
                    "UPDATE t SET a = 1 # c\r", "UPDATE t SET a = 1 # c\r \t")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql.strip(), parsed.parameterizedSql(), sql);
                assertEquals(0, parsed.parameterCount(), sql);
            }

            // Bindings outside the kept line are converted.
            ParsedSql parsed = ParsedSql.parse("UPDATE t SET a = :a # note\nWHERE id = :id");
            assertEquals("UPDATE t SET a = ? # note\nWHERE id = ?", parsed.parameterizedSql());
            assertEquals(List.of("a", "id"), parsed.namedParameters());

            parsed = ParsedSql.parse("UPDATE t SET a = #{a}#4\nWHERE id = #{id}");
            assertEquals("UPDATE t SET a = ?#4\nWHERE id = ?", parsed.parameterizedSql());
            assertEquals(List.of("a", "id"), parsed.namedParameters());

            final String positional = "UPDATE t SET a = ? # note\nWHERE id = ?";
            assertOffsets(positional, positional.indexOf('?'), positional.lastIndexOf('?'));
            assertEquals(positional, ParsedSql.parse(positional).parameterizedSql());
            // A glued '#' line ending the SQL is aligned with the source (a line break elsewhere forces token alignment).
            final String gluedTail = "SELECT a\nFROM t WHERE x = 'a\nb' AND id = ? #c";
            assertOffsets(gluedTail, gluedTail.indexOf('?'));
            assertEquals(gluedTail.replace("a\nFROM", "a FROM"), ParsedSql.parse(gluedTail).parameterizedSql());

            // A marker on the kept line is bound by PostgreSQL and commented out by MySQL: rejected in every style.
            for (final String sql : List.of("UPDATE t SET flags = flags # 4 WHERE id = :id", "UPDATE t SET flags = flags # 4 WHERE id = ?",
                    "UPDATE t SET flags = flags # 4 WHERE id = #{id}", "UPDATE t SET flags = flags#4 WHERE id = ?",
                    "UPDATE t SET a = :a # :x note\nWHERE id = :id", "UPDATE t SET a = #{a} # #{x}\nWHERE id = #{id}", "UPDATE t SET a = ? # ?\nWHERE id = ?",
                    "SELECT a\n# ?\nFROM t", "UPDATE t SET a = 1 # j ?| array['x']\nWHERE id = 5", "UPDATE t SET a = 1 #(:x)\nWHERE id = 5")) {
                assertAmbiguousHashLine(sql);
            }

            // Neither a '::' cast, a time of day, nor a URL is a marker; nor is anything on a '#' line before any SQL.
            for (final String sql : List.of("UPDATE t SET a = 1 # x::int\nWHERE id = 5", "UPDATE t SET a = 1 # at 10:30\nWHERE id = 5",
                    "UPDATE t SET a = 1 # see http://x\nWHERE id = 5")) {
                assertEquals(sql, ParsedSql.parse(sql).parameterizedSql(), sql);
            }
            assertEquals("SELECT a FROM t WHERE id = ?", ParsedSql.parse("# leading :x ?\nSELECT a FROM t WHERE id = ?").parameterizedSql());
            // Only the statements ParsedSql rebuilds are checked: other text is passed through as written.
            assertEquals("CREATE TABLE t (a INT) # note :x", ParsedSql.parse("CREATE TABLE t (a INT) # note :x").parameterizedSql());

            // Temp tables, MyBatis markers and hash operators are unchanged, and a '#' line before any SQL is still dropped.
            assertEquals("SELECT * FROM #tmp WHERE id = ?", ParsedSql.parse("SELECT * FROM #tmp WHERE id = #{id}").parameterizedSql());
            assertEquals("SELECT doc #> '{a}' FROM t WHERE id = ?", ParsedSql.parse("SELECT doc #> '{a}' FROM t WHERE id = :id").parameterizedSql());
            assertEquals("SELECT 1", ParsedSql.parse("# leading\nSELECT 1").parameterizedSql());
        }

        @Test
        void testHashCommentProseAndUnmatchedDelimiters() {
            for (final String comment : List.of("don't change", "it's ok", "why?", "backup /tmp/*.sql", "costs $$", "costs $price$")) {
                final String sql = "SELECT * FROM t WHERE x = :id # " + comment + "\n AND y = 'z' AND b = :b";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("id", "b"), parsed.namedParameters(), comment);
                assertTrue(parsed.parameterizedSql().contains("# " + comment + "\n"), comment);
            }
            assertEquals(List.of("id"), ParsedSql.parse("SELECT * FROM t WHERE id = :id # why?").namedParameters());
            assertEquals(0, ParsedSql.parse("SELECT a\n# what?\nFROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("UPDATE t SET a = 1 # it's").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT :id # it's\n FROM t WHERE x = 'z'").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT flags # 4 -- it's\nFROM t WHERE x = 'a'").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT flags # 4, E'it\\'s'\nFROM t WHERE x = ?").parameterCount());
            assertAmbiguousHashLine("SELECT flags # 4, E't\n:literal' FROM t WHERE x = ?");
            assertAmbiguousHashLine("SELECT flags # ?\nFROM t");
            assertAmbiguousHashLine("SELECT flags # NOT?\nFROM t");
            assertAmbiguousHashLine("SELECT flags # why? AND id = ?\nFROM t");
            assertAmbiguousHashLine("SELECT flags # 4, text's\n:literal' FROM t");
        }

        @Test
        void testHashCommentPunctuationInProse() {
            for (final String comment : List.of("is it ok?", "we're done", "I don't know", "we'll see", "are we ready?\t", "time's up", "date's wrong",
                    "text's fine", "TEXT's value", "I'm done", "I'd wait", "IT'LL work", "they'VE left", "we'd agree", "it ISN'T ready")) {
                final String sql = "SELECT :id # " + comment + "\n FROM t WHERE x = 'z' AND y = :y";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("id", "y"), parsed.namedParameters(), comment);
                assertEquals("SELECT ? # " + comment + "\n FROM t WHERE x = 'z' AND y = ?", parsed.parameterizedSql(), comment);
                final String positional = sql.replace(":id", "?").replace(":y", "?");
                assertOffsets(positional, positional.indexOf('?'), positional.lastIndexOf('?'));
            }

            // A positional operand or an open SQL literal still makes the two readings disagree.
            for (final String text : List.of("is it ok ?", "x AND?", "x WHERE?", "x AT TIME ZONE?", "x = ?", "x AND E'it", "x OR text's", "text'hello",
                    "text'ab", "x, we're done", "E's value", "N'd value", "B'll start", "x q're start", "text's :other", "it's ?")) {
                assertAmbiguousHashLine("SELECT flags # " + text + "\n FROM t WHERE x = 'z' AND y = :y");
            }
        }

        @Test
        void testHashLineTypedLiteralIsNotAContraction() {
            // A type name can be user-defined. Extra words must not turn arbitrary literal prefixes into contractions.
            for (final String text : List.of("text'ab", "text'ab cd", "x date'ab cd", "x DaTe't today", "timestamp'ab cd", "x box'ab cd", "point'ab cd",
                    "x inet'ab cd", "name'ab cd", "x citext'ab cd", "customtype'ab cd", "customtype'z value", "customtype'red value")) {
                assertAmbiguousHashLine("SELECT flags # " + text + "\n FROM t WHERE x = 'z' AND y = :y");
                assertAmbiguousHashLine("SELECT flags # " + text + "\n:literal' FROM t WHERE y = ?");
                // Without a later closing quote this cannot swallow a binding on the next line.
                assertEquals(List.of("y"), ParsedSql.parse("SELECT flags # " + text + "\n FROM t WHERE y = :y").namedParameters());
            }
            assertEquals(List.of("y"), ParsedSql.parse("SELECT flags # text'ab cd'\n FROM t WHERE x = 'z' AND y = :y").namedParameters());
        }

        @Test
        void testRepeatedHashContractionsScale() {
            // Exercise both the no-marker path and repeated PostgreSQL suffix checks ending at an open comment.
            final String sql = "SELECT 1" + " # don't\n + 1".repeat(80_000);
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
                assertEquals(0, ParsedSql.parse(sql, null).parameterCount());
                assertEquals(1, ParsedSql.parse(sql + " + ? # /*", null).parameterCount());
                assertEquals(1, ParsedSql.parse("SELECT 1" + " # don't /*\n + 1".repeat(30_000) + " + ?", null).parameterCount());
            });
        }

        @Test
        void testHashContractionSuffixDependsOnSqlBoundaries() {
            final String prefix = "SELECT 1 # don't\n + 1 # won't\n + ";
            // A later contraction can have a complete suffix even when the first one did not.
            assertAmbiguousHashLine(prefix + "1 # can't\n + :id");
            for (final String tail : List.of(":id::int", "#{value}", "? # $q$a$q$$f$b$f$", "? # /* outer /* inner */ end */")) {
                assertAmbiguousHashLine(prefix + tail);
            }
            for (final String tail : List.of("? # $miss$", "? # /*", "? # /* outer /* inner */")) {
                assertEquals(1, ParsedSql.parse(prefix + tail).parameterCount(), tail);
            }
        }

        @Test
        void testHashContractionCannotHideTheEndOfAMultilineLiteral() {
            // If treating the apostrophe as punctuation leaves an unmatched quote, it can
            // instead close a literal around the apparent binding on the next line.
            for (final String text : List.of("TEXT's value", "customtype're here", "we'll see")) {
                assertAmbiguousHashLine("SELECT flags # " + text + "\n:literal' FROM t WHERE y = ?");
                assertAmbiguousHashLine("SELECT flags # " + text + "\n?' FROM t WHERE y = :y");
                assertAmbiguousHashLine("SELECT flags # " + text + "\n:literal'");
                assertEquals(List.of("x", "y"), ParsedSql.parse("SELECT :x # " + text + "\r\n FROM t WHERE y = :y AND z = 'it''s ok'").namedParameters());
            }

            // Apostrophes inside an opaque final token do not leave a string open.
            for (final String tail : List.of("$$it's ok$$", "\"it's ok\"", "[it's ok]", "E'it\\'s ok'", "1 /* it's ok */", "1 # it's ok")) {
                final String sql = "-- Keep comments\nSELECT :id # time's up\n FROM t WHERE x = " + tail;
                assertEquals(List.of("id"), ParsedSql.parse(sql).namedParameters(), tail);
            }
        }

        @Test
        void testHashLineCannotChangeLexicalStateAcrossLines() {
            // Reading the second line as SQL would bind :literal inside the string and miss the real id marker.
            for (final String sql : List.of("UPDATE t SET flags=flags#4, note='first\n:literal' WHERE id=?",
                    "UPDATE t SET flags=flags#4, note='first\n/*keep*/' WHERE id=5", "SELECT flags # 4, \"a\nb\" FROM t WHERE id=:id",
                    "SELECT flags # 4, $q$first\n:literal$q$ FROM t", "SELECT flags # 4 /* open\n :literal */ FROM t")) {
                assertAmbiguousHashLine(sql);
            }
            for (final String sql : List.of("SELECT flags #\n ? result FROM t", "SELECT flags # \r\n ? result FROM t",
                    "SELECT flags # 4, 'it''s ok'\nFROM t WHERE id=?", "SELECT flags # 4 /* closed */\nFROM t WHERE id=?",
                    "SELECT 'abc' # don't change\nFROM t WHERE id=?")) {
                assertOffsets(sql, sql.indexOf('?'));
            }
        }

        // MySQL ends a '#' comment only at LF, every other reading at a lone CR too. Keeping "# c\r" would hide the rest of the
        // line from MySQL, and dropping it would drop a PostgreSQL XOR operand ("flags # 4\r WHERE id = 5" ran as
        // "flags WHERE id = 5"), so a '#' line after SQL text ended by a lone CR with more text after it is rejected.
        @Test
        void testHashLineEndedByLoneCarriageReturnIsRejected() {
            for (final String sql : List.of("DELETE FROM t WHERE x = 1 # c\r AND y = ?", "SELECT a FROM t WHERE x = ? # c\r AND y = ?",
                    "SELECT a FROM t WHERE x = :a # c\rAND y = :b", "UPDATE t SET flags = flags # 4\r WHERE id = 5",
                    "UPDATE t SET flags = flags#4\rWHERE id = 5", "UPDATE t SET a = 1 # c\r\r WHERE id = 5\nAND b = 2",
                    "UPDATE t SET a = 1 # c\r WHERE id = 5\r\n")) {
                assertAmbiguousHashLine(sql);
            }

            // Only whitespace between the CR and the next LF (or the end): both readings agree, and the line is kept.
            ParsedSql parsed = ParsedSql.parse("UPDATE t SET a = 1 # c\r \nWHERE id = ?");
            assertEquals("UPDATE t SET a = 1 # c\r \nWHERE id = ?", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            // A '#' line before any SQL text is dropped, so nothing of it reaches the database.
            assertEquals("SELECT a FROM t WHERE id = ?", ParsedSql.parse("# c\nSELECT a FROM t WHERE id = ?").parameterizedSql());
            // Ended by a lone CR with text after it, MySQL reads that text as comment up to the next LF (here: all of it), so
            // dropping the line only up to the CR would run SQL MySQL never runs. The line holds the leading verb: no data
            // operation is found and the SQL is kept as written.
            final String hashLed = "# c\rSELECT a FROM t WHERE id = ?";
            assertEquals(hashLed, ParsedSql.parse(hashLed).parameterizedSql());
            assertFalse(ParsedSql.parse(hashLed).isDataOperation());

            // CRLF and LF still end the kept line where MySQL ends the comment.
            for (final String sql : List.of("UPDATE t SET a = 1 # note\r\nWHERE id = ?", "UPDATE t SET a = 1 # note\nWHERE id = ?")) {
                assertEquals(sql, ParsedSql.parse(sql).parameterizedSql(), sql);
                assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }

        @Test
        void testRestoredQuoteParityDoesNotResolveAmbiguousHashContractions() {
            // '#' line contraction cannot hide/expose bindings when quote parity is restored by "-- '", "/* ' */", or a second contraction.
            for (final String sql : List.of("SELECT flags # TEXT's value\n:literal' FROM t WHERE y = ? -- '",
                    "SELECT flags # TEXT's value\n:literal' FROM t WHERE y = ? /* ' */", "SELECT flags # don't\nWHERE id = :id # won't\nAND x = 1")) {
                assertAmbiguousHashLine(sql);
            }
        }

        @Test
        void testHashContractionWithBlockCommentOpenerRemainsAmbiguous() {
            assertAmbiguousHashLine("SELECT a # don't /*\nFROM t WHERE x = :id -- '");
        }

        @Test
        void testSecondDollarQuoteCanContinueAcrossAHashLine() {
            // PostgreSQL reads '#' as XOR. MySQL ends its comment at the newline and sees the binding.
            final String query = "SELECT x # $a$x$a$$b$\n ?\n $b$\nFROM t WHERE a = :a";
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(query));
            assertEquals(List.of("a"), ParsedSql.parse("SELECT x # $a$x$a$$b$' $b$\nFROM t WHERE a = :a").namedParameters());
        }

        @Test
        void testHashCommentEdgeCasesAndPostgresCompleteness() {
            final ParsedSql twoUnclosedDollars = ParsedSql.parse("SELECT 1 # $$unclosed1\n+ 2 # $a$unclosed2\n+ :id");
            assertEquals(List.of("id"), twoUnclosedDollars.namedParameters());
            assertEquals(1, twoUnclosedDollars.parameterCount());

            for (final String safeSql : List.of("SELECT 1 # it's ok", "SELECT 1 # it's ok\n+ 2 # don't worry\n+ 3", "SELECT 1 # cost $5 - 2\n+ 2",
                    "SELECT 1 # we're ok\n+ 2", "SELECT 1 # we've ok\n+ 2", "SELECT 1 # we'll ok\n+ 2", "SELECT 1 # it's ok\n, a:b",
                    "SELECT 1 # ok\n+ a\"b'c\"", "SELECT 1 # plain\n+ 'unclosed", "SELECT 1 # a:", "SELECT 1 # ok\n+ 'a' -- tail")) {
                final ParsedSql parsed = ParsedSql.parse(safeSql);
                assertEquals(0, parsed.parameterCount(), safeSql);
            }

            for (final String ambiguous : List.of("SELECT 1 # I's here\n+ 'a'", "SELECT 1 # I're here\n+ 'a'", "SELECT 1 # we'xx here\n+ 'a'",
                    "SELECT 1 # we're, ok\n+ 'a'", "SELECT 1 # it's ok\n-- '\n, 'x', \"col\", E'a\\'b', $$a$$$$b$$, $5, 4 / 2, 3 - 1, /* c */ :id -- tail",
                    "SELECT 1 # it's ok\n-- '\n, :id -- c\r\n+ 1", "SELECT 1 # it's ok\n-- '\n, :id -- c\n+ 1", "SELECT 1 # it's ok\n-- '\n, :id + 1 /",
                    "SELECT 1 # it's ok\n-- '\n, :id + 1 -")) {
                assertAmbiguousHashLine(ambiguous);
            }

            final ParsedSql unterminatedHashTail = ParsedSql.parse("SELECT 1\n// c\n+ 2 # tail");
            assertEquals("SELECT 1 // c\n+ 2 # tail", unterminatedHashTail.parameterizedSql());
            assertEquals(0, unterminatedHashTail.parameterCount());

            final ParsedSql compactUnterminatedHashTail = ParsedSql.parse("SELECT 1\n// c\n+ 2 #tail");
            assertEquals("SELECT 1 // c\n+ 2 #tail", compactUnterminatedHashTail.parameterizedSql());
            assertEquals(0, compactUnterminatedHashTail.parameterCount());

            final ParsedSql hashInsideNonOperators = ParsedSql.parse("SELECT `#c`, \"#d\", '#e', [#f], $$#g$$ FROM #_tmp WHERE id = :id");
            assertEquals(List.of("id"), hashInsideNonOperators.namedParameters());

            for (final String sql : List.of("SELECT '?', a FROM #@temp WHERE id = ?", "#other ?\nSELECT '?', a FROM #@temp WHERE id = ?",
                    "SELECT '?', a FROM #@@temp WHERE id = ?", "#other ?\nSELECT '?', a FROM #@@temp WHERE id = ?",
                    "#@wrong ?\nSELECT '?', a FROM #@@temp WHERE id = ?", "-- c\r\nSELECT '?', ?")) {
                assertOffsets(sql, sql.lastIndexOf('?'));
            }
        }
    }

    @Nested
    class SimpleBindings {

        @Test
        void testSimpleBindingsAndFullSyntaxHaveTheSameResult() {
            for (final String marker : List.of(":id", "#{id}", "?")) {
                final String sql = "UPDATE t SET a=" + marker + ", b = " + marker + " WHERE c IN (" + marker + ", " + marker + ")";
                final ParsedSql parsed = ParsedSql.parse(sql, null);
                final ParsedSql withComment = ParsedSql.parse("/* leading */ " + sql, null);
                assertEquals("UPDATE t SET a=?, b = ? WHERE c IN (?, ?)", parsed.parameterizedSql());
                assertEquals(parsed.parameterizedSql(), withComment.parameterizedSql());
                assertEquals(parsed.namedParameters(), withComment.namedParameters());
                assertEquals(4, parsed.parameterCount());
                assertEquals(parsed.parameterCount(), withComment.parameterCount());
            }

            final ParsedSql named = ParsedSql.parse("SELECT :x, :x2, :x, :X, :_name FROM t;", null);
            assertEquals(List.of("x", "x2", "x", "X", "_name"), named.namedParameters());
            assertEquals("SELECT ?, ?, ?, ?, ? FROM t", named.parameterizedSql());
            assertArrayEquals(new int[0], named.positionalParameterOffsets());
        }

        @Test
        void testAmbiguousSuffixPreservesLexicalRulesAfterSimpleMarkers() {
            final String sql = "SELECT * FROM t WHERE id=? AND data ? 'key' AND k=? /* ? */";
            final ParsedSql parsed = ParsedSql.parse(sql, null);
            assertArrayEquals(new int[] { sql.indexOf('?'), sql.indexOf("k=?") + 2 }, parsed.positionalParameterOffsets());
            assertEquals(List.of("id", "obj.value"), ParsedSql.parse("SELECT :id, :obj.value::text", null).namedParameters());
            assertEquals(List.of("id", "next"), ParsedSql.parse("SELECT #{id}, #{next, jdbcType=INTEGER}", null).namedParameters());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("UPDATE t SET a=:id WHERE b=?", null));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT #{id}, #{broken", null));
        }
    }

    @Nested
    class StatementRecognition {

        @Test
        void testLeadingSemicolonBeforeDataOperation() {
            assertCall(";WITH x AS (SELECT 1 a) SELECT * FROM x WHERE a = :id", ";WITH x AS (SELECT 1 a) SELECT * FROM x WHERE a = ?", List.of("id"));
            assertCall(" ; ;/* c */ SELECT :a;", "; ; SELECT ?", List.of("a"));
            assertCall(";{call p(:a)}", ";{call p(?)}", List.of("a"));

            final ParsedSql positional = ParsedSql.parse(";WITH x AS (SELECT 1 a) SELECT * FROM x WHERE a = ?");
            assertEquals(1, positional.parameterCount());
            assertArrayEquals(new int[] { positional.originalSql().indexOf('?') }, positional.positionalParameterOffsets());

            for (final String sql : List.of(";COMMIT", "; SET x = :a", ";\"SELECT\" :a")) {
                assertFalse(ParsedSql.parse(sql).isDataOperation(), sql);
                assertEquals(sql, ParsedSql.parse(sql).parameterizedSql(), sql);
            }
        }

        // Leading comments and parentheses before the statement word are skipped exactly as the tokenizer skips them,
        // so the no-tokenization path for other statements classifies them as before, and data operations still reach the scan.
        @Test
        void testLeadingCommentsAndParenthesesBeforeStatementWord() {
            for (final String sql : List.of("-- c\nCREATE TABLE t (a int) -- :x", "/* c */ SET x = 1", "((SET x = 1))", "-- c\r\n/* x */ (( SET x = :x",
                    "/* unclosed SET x = :x", "-- only a comment", "-- c\n" + (char) 0x00AD + "SELECT :a")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertFalse(parsed.isDataOperation(), sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
                assertTrue(parsed.namedParameters().isEmpty(), sql);
                assertEquals(0, parsed.parameterCount(), sql);
            }

            assertCall("-- c\nSELECT :a", "SELECT ?", List.of("a"));
            assertCall("/* c */(SELECT :a)", "(SELECT ?)", List.of("a"));
            assertCall("-- c\r\n(/*x*/WITH q AS (SELECT 1) SELECT :a FROM q)", "( WITH q AS (SELECT 1) SELECT ? FROM q)", List.of("a"));
            // MySQL, SQLite and CockroachDB end "--" only at a LF, so after a lone CR the statement is comment text to them:
            // the comment is kept through the LF (here the end), hides the verb, and the SQL is kept as written.
            final String loneCr = "-- c\r(/*x*/WITH q AS (SELECT 1) SELECT :a FROM q)";
            assertFalse(ParsedSql.parse(loneCr).isDataOperation());
            assertEquals(loneCr, ParsedSql.parse(loneCr).parameterizedSql());
            // "/*/" opens a comment rather than closing one: the comment ends at the later "*/".
            assertCall("/*/ */ DELETE FROM t WHERE id = :id", "DELETE FROM t WHERE id = ?", List.of("id"));
            // A statement word glued to a quoted name, and a '#' comment, are left to the tokenizer.
            assertCall("/* c */SELECT\"a\" FROM t WHERE id = :id", "SELECT\"a\" FROM t WHERE id = ?", List.of("id"));
            assertCall("# c\nSELECT :a", "SELECT ?", List.of("a"));
        }

        // A large DDL statement behind a leading comment or parenthesis is no longer tokenized just to learn it is not a
        // data operation. Allocated bytes are deterministic where wall-clock time is not: tokenizing this ~83 KB statement
        // allocated ~1 MB; skipping the prefix and reading the first word allocates (almost) nothing.
        @Test
        void testLeadingCommentBeforeLargeDdlSkipsTokenization() {
            final java.lang.management.ThreadMXBean threadBean = java.lang.management.ManagementFactory.getThreadMXBean();
            assumeTrue(threadBean instanceof com.sun.management.ThreadMXBean, "per-thread allocation counter unavailable");
            final com.sun.management.ThreadMXBean allocationBean = (com.sun.management.ThreadMXBean) threadBean;
            assumeTrue(allocationBean.isThreadAllocatedMemorySupported() && allocationBean.isThreadAllocatedMemoryEnabled(),
                    "per-thread allocation counter unsupported or disabled");

            final StringBuilder columns = new StringBuilder();

            for (int i = 0; i < 6000; i++) {
                columns.append("col_").append(i).append(" int, ");
            }

            final String ddl = "CREATE TABLE t (" + columns + "z int)";

            for (final String prefix : List.of("-- c\n", "/* c */ ", "(", "-- c\r\n/* x */ (( ")) {
                final String sql = prefix + ddl;
                // Longer than the cache limit, so every call parses; the first one also warms up the classes involved.
                assertFalse(ParsedSql.parse(sql).isDataOperation());
                long fewestBytes = Long.MAX_VALUE;

                for (int i = 0; i < 5; i++) {
                    final long before = allocationBean.getCurrentThreadAllocatedBytes();
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    fewestBytes = Math.min(fewestBytes, allocationBean.getCurrentThreadAllocatedBytes() - before);
                    assertFalse(parsed.isDataOperation());
                }

                final long bytes = fewestBytes;
                assertTrue(bytes < 100_000, () -> "parsing a " + sql.length() + "-char DDL after " + prefix.trim() + " allocated " + bytes + " bytes");
            }
        }

        @Test
        void testIncompleteStatementPrefixesRemainUnclassified() {
            for (final String sql : List.of("(", "((", "{", "{#{result")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertFalse(parsed.isDataOperation(), sql);
                assertEquals(sql, parsed.parameterizedSql());
                assertEquals(0, parsed.parameterCount());
            }
        }

        @Test
        void testNestedLeadingCommentCannotSupplyTheStatementVerb() {
            final String comment = "/* outer /* inner :ignored ? */ data still inside */";
            final ParsedSql named = ParsedSql.parse(comment + " SELECT :id, :name");
            assertTrue(named.isDataOperation());
            assertEquals(comment + " SELECT ?, ?", named.parameterizedSql());
            assertEquals(List.of("id", "name"), named.namedParameters());

            final String sql = "/* first */ (" + comment + " SELECT ?)";
            final ParsedSql positional = ParsedSql.parse(sql);
            assertArrayEquals(new int[] { sql.lastIndexOf('?') }, positional.positionalParameterOffsets());

            final String ddl = comment + " CREATE VIEW v AS SELECT :id";
            final ParsedSql nonData = ParsedSql.parse(ddl);
            assertFalse(nonData.isDataOperation());
            assertTrue(nonData.namedParameters().isEmpty());
            assertEquals(ddl, nonData.parameterizedSql());
        }

        @Test
        void testFastRejectNonDataOperationLeadingAsciiKeywords() {
            final String[][] nonDataOps = { { "COMMIT", "COMMIT" }, { "BEGIN; ;", "BEGIN" }, { "CREATE(a :x)", "CREATE(a :x)" }, { "SET, :x", "SET, :x" },
                    { "ALTER TABLE users ADD COLUMN name VARCHAR(50) DEFAULT ':x';", "ALTER TABLE users ADD COLUMN name VARCHAR(50) DEFAULT ':x'" },
                    { "DROP\tTABLE\nusers;", "DROP\tTABLE\nusers" }, { "SELECT_EXTRA FROM t WHERE a = :a", "SELECT_EXTRA FROM t WHERE a = :a" },
                    { "GRANT SELECT ON t TO :role ;", "GRANT SELECT ON t TO :role" } };

            for (final String[] entry : nonDataOps) {
                final ParsedSql parsed = ParsedSql.parse(entry[0], null);
                assertFalse(parsed.isDataOperation(), entry[0]);
                assertEquals(entry[1], parsed.parameterizedSql(), entry[0]);
                assertEquals(0, parsed.parameterCount(), entry[0]);
                assertEquals(List.of(), parsed.namedParameters(), entry[0]);
                assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), entry[0]);
            }

            // Data-operation prefixes, including EXPLAIN without a following data-op verb, must not be fast-rejected.
            final ParsedSql explainOnly = ParsedSql.parse("EXPLAIN SHOW TABLES");
            assertTrue(explainOnly.isDataOperation());
            assertEquals("EXPLAIN SHOW TABLES", explainOnly.parameterizedSql());
            assertEquals(0, explainOnly.parameterCount());

            final ParsedSql valuesParen = ParsedSql.parse("VALUES(:a)");
            assertTrue(valuesParen.isDataOperation());
            assertEquals("VALUES(?)", valuesParen.parameterizedSql());
            assertEquals(List.of("a"), valuesParen.namedParameters());

            assertTrue(ParsedSql.parse("SELECT;").isDataOperation());
            assertFalse(ParsedSql.parse("N':a'").isDataOperation());
            assertEquals(0, ParsedSql.parse("N':a'").parameterCount());
        }

        @Test
        void testLeadingVerbRequiresAsciiLetters() {
            for (final String sql : List.of("\u017Felect :id", "/* before */ (\u0130NSERT INTO t VALUES (?))", "W\u0131TH c AS (SELECT :id) SELECT * FROM c",
                    "\uFEFFup\u017Fert INTO t VALUES (#{id})", "EXPLA\u0130N SELECT :id")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertFalse(parsed.isDataOperation(), sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
                assertEquals(0, parsed.parameterCount(), sql);
                assertEquals(List.of(), parsed.namedParameters(), sql);
            }
        }

        @Test
        void testLeadingUnicodeWhitespaceDoesNotHideTheStatementOrShiftBindings() {
            for (final String prefix : List.of("\u3000", "\u2028", "\u2000\u200A", "\uFEFF\u2003", "\u2003 /* header */ \u2009")) {
                final ParsedSql named = ParsedSql.parse(prefix + "SELECT id FROM t WHERE a = :a");
                assertTrue(named.isDataOperation());
                assertTrue(named.parameterizedSql().endsWith("SELECT id FROM t WHERE a = ?"));
                assertEquals(List.of("a"), named.namedParameters());

                final String sql = "(" + prefix + "SELECT id FROM t WHERE a = ?)";
                final ParsedSql positional = ParsedSql.parse(sql);
                assertTrue(positional.isDataOperation());
                assertArrayEquals(new int[] { sql.indexOf('?') }, positional.positionalParameterOffsets());
                assertFalse(ParsedSql.parse(prefix + "CREATE TABLE t (id INT)").isDataOperation());
            }
        }

        // A statement verb glued to a quoted name or bracket group (SELECT"a") was not recognized, so no marker was converted.
        @Test
        void testParse_statementVerbGluedToQuotedNameIsDataOperation() {
            ParsedSql parsed = ParsedSql.parse("SELECT\"a\" FROM t WHERE b = :b");
            assertTrue(parsed.isDataOperation());
            assertEquals("SELECT\"a\" FROM t WHERE b = ?", parsed.parameterizedSql());
            assertEquals(List.of("b"), parsed.namedParameters());

            parsed = ParsedSql.parse("UPDATE\"t\" SET a = :a");
            assertEquals("UPDATE\"t\" SET a = ?", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());

            for (final String sql : List.of("SELECT[a] FROM t WHERE b = ?", "SELECT`a` FROM t WHERE b = ?", "SELECT'x' FROM t WHERE b = ?",
                    "WITH\"x\" AS (SELECT 1) SELECT * FROM x WHERE b = ?", "EXPLAIN SELECT\"a\" FROM t WHERE b = ?", "(SELECT\"a\" FROM t WHERE b = ?)",
                    "﻿SELECT\"a\" FROM t WHERE b = ?", "{call\"f\"(?)}")) {
                parsed = ParsedSql.parse(sql);
                assertTrue(parsed.isDataOperation(), sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }

            // A token that starts quoted is a name, never a statement verb.
            assertFalse(ParsedSql.parse("\"SELECT\" a FROM t WHERE b = ?").isDataOperation());
            assertFalse(ParsedSql.parse("[SELECT] a FROM t WHERE b = ?").isDataOperation());
        }

        // TABLE statements and byte-order marks in EXPLAIN, doubled, after a comment and before a line comment.
        @Test
        void testParse_byteOrderMarkAndTableStatementVariants() {
            assertOffsets("﻿EXPLAIN SELECT ? FROM t", 16);
            assertOffsets("﻿﻿SELECT 1 WHERE a = ?", 21);
            assertOffsets("/* c */﻿SELECT ? FROM t", 15);
            assertOffsets("TABLE t -- c\nLIMIT ?", 19);
            assertOffsets("(TABLE t) UNION (TABLE u LIMIT ?)", 31);

            assertEquals("﻿ SELECT ? FROM t", ParsedSql.parse("﻿-- c\nSELECT ? FROM t").parameterizedSql());

            for (final String sql : List.of("﻿SET a = ?", "TABLESPACE x ?")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertFalse(parsed.isDataOperation(), sql);
                assertEquals(0, parsed.parameterCount(), sql);
            }
        }

        // TABLE statements and a leading byte-order mark were not recognized, so their placeholders were never counted.
        @Test
        void testParse_tableStatementAndLeadingByteOrderMarkAreDataOperations() {
            ParsedSql parsed = ParsedSql.parse("TABLE t ORDER BY c LIMIT ?");
            assertTrue(parsed.isDataOperation());
            assertEquals(1, parsed.parameterCount());
            assertArrayEquals(new int[] { 25 }, parsed.positionalParameterOffsets());

            parsed = ParsedSql.parse("table t /* c */ LIMIT :n;");
            assertEquals("table t LIMIT ?", parsed.parameterizedSql());
            assertEquals(List.of("n"), parsed.namedParameters());

            parsed = ParsedSql.parse("\uFEFFSELECT * FROM t WHERE a = ?");
            assertTrue(parsed.isDataOperation());
            assertEquals("\uFEFFSELECT * FROM t WHERE a = ?", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertArrayEquals(new int[] { 27 }, parsed.positionalParameterOffsets());

            parsed = ParsedSql.parse("\uFEFF (SELECT * FROM t WHERE a = :a)");
            assertEquals("\uFEFF (SELECT * FROM t WHERE a = ?)", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());

            assertFalse(ParsedSql.parse("SET search_path TO app").isDataOperation());
            assertFalse(ParsedSql.parse("\uFEFF").isDataOperation());
        }

        @Test
        void testParse_nonOperationSql() {
            String sql = "SET @variable = :value";
            ParsedSql parsed = ParsedSql.parse(sql);

            assertEquals("SET @variable = :value", parsed.originalSql());
            assertEquals("SET @variable = :value", parsed.parameterizedSql());
            assertTrue(parsed.namedParameters().isEmpty());
            assertEquals(0, parsed.parameterCount());
        }

        @Test
        void testParse_NonQueryStatement() {
            ParsedSql parsed = ParsedSql.parse("CREATE TABLE users (id INT)");
            assertEquals("CREATE TABLE users (id INT)", parsed.parameterizedSql());
            assertEquals(0, parsed.parameterCount());
            assertTrue(parsed.namedParameters().isEmpty());
        }

        @Test
        void testParse_SimpleSelect() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users");
            assertNotNull(parsed);
            assertEquals("SELECT * FROM users", parsed.originalSql());
            assertEquals("SELECT * FROM users", parsed.parameterizedSql());
            assertEquals(0, parsed.parameterCount());
            assertTrue(parsed.namedParameters().isEmpty());
        }

        @Test
        void testParse_ParenthesizedSelectPrefix() {
            ParsedSql parsed = ParsedSql.parse("(SELECT :id)");
            assertEquals("(SELECT ?)", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals("id", parsed.namedParameters().get(0));
        }

        @Test
        void testParse_ExplainAnalyzeSelectPrefix() {
            ParsedSql parsed = ParsedSql.parse("EXPLAIN ANALYZE SELECT * FROM users WHERE id = :id");
            assertEquals("EXPLAIN ANALYZE SELECT * FROM users WHERE id = ?", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals("id", parsed.namedParameters().get(0));
        }

        @Test
        void testParse_ExplainSelectPrefix() {
            ParsedSql parsed = ParsedSql.parse("EXPLAIN SELECT * FROM users WHERE id = :id");
            assertEquals("EXPLAIN SELECT * FROM users WHERE id = ?", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals("id", parsed.namedParameters().get(0));
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @MethodSource("dmlNamedParameterCases")
        void testParseDmlStatementWithNamedParameters(final String sql, final String expectedParameterizedSql, final List<String> expectedNames) {
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(expectedParameterizedSql, parsed.parameterizedSql());
            assertEquals(expectedNames.size(), parsed.parameterCount());
            assertEquals(expectedNames, parsed.namedParameters());
        }

        // UPSERT (CockroachDB, YugabyteDB, Apache Phoenix) was not a data operation, so its markers were neither
        // converted nor counted.
        @Test
        void testParse_UpsertStatementIsDataOperation() {
            ParsedSql parsed = ParsedSql.parse("UPSERT INTO t (a, b) VALUES (:a, :b)");
            assertTrue(parsed.isDataOperation());
            assertEquals("UPSERT INTO t (a, b) VALUES (?, ?)", parsed.parameterizedSql());
            assertEquals(List.of("a", "b"), parsed.namedParameters());
            assertEquals(2, parsed.parameterCount());

            parsed = ParsedSql.parse("upsert into t (a, b) values (?, ?)");
            assertTrue(parsed.isDataOperation());
            assertEquals(2, parsed.parameterCount());
            assertArrayEquals(new int[] { 29, 32 }, parsed.positionalParameterOffsets());

            parsed = ParsedSql.parse("UPSERT INTO t (a) VALUES (#{a})");
            assertEquals("UPSERT INTO t (a) VALUES (?)", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());

            assertEquals(1, ParsedSql.parse("EXPLAIN UPSERT INTO t (a) VALUES (?)").parameterCount());
        }

        @Test
        void testParse_ValuesPrefix() {
            ParsedSql parsed = ParsedSql.parse("VALUES(:id, :name)");
            assertEquals("VALUES(?, ?)", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals("id", parsed.namedParameters().get(0));
            assertEquals("name", parsed.namedParameters().get(1));
        }

        @Test
        void testParse_withClause() {
            String sql = "WITH cte AS (SELECT * FROM users WHERE status = :status) SELECT * FROM cte WHERE id = :id";
            ParsedSql parsed = ParsedSql.parse(sql);

            List<String> namedParams = parsed.namedParameters();
            assertEquals(2, namedParams.size());
            assertEquals("status", namedParams.get(0));
            assertEquals("id", namedParams.get(1));
            assertEquals(2, parsed.parameterCount());
        }

        private static Stream<Arguments> dmlNamedParameterCases() {
            return Stream.of(
                    Arguments.of("INSERT INTO users (id, name, email) VALUES (:id, :name, :email)", "INSERT INTO users (id, name, email) VALUES (?, ?, ?)",
                            List.of("id", "name", "email")),
                    Arguments.of("INSERT INTO users (name, age) VALUES (:name, :age)", "INSERT INTO users (name, age) VALUES (?, ?)", List.of("name", "age")),
                    Arguments.of("DELETE FROM users WHERE id = :id", "DELETE FROM users WHERE id = ?", List.of("id")),
                    Arguments.of("DELETE FROM users WHERE id = :id AND status = :status", "DELETE FROM users WHERE id = ? AND status = ?",
                            List.of("id", "status")),
                    Arguments.of("UPDATE users SET name = :name WHERE id = :id", "UPDATE users SET name = ? WHERE id = ?", List.of("name", "id")),
                    Arguments.of("UPDATE users SET name = :name, email = :email WHERE id = :id", "UPDATE users SET name = ?, email = ? WHERE id = ?",
                            List.of("name", "email", "id")),
                    Arguments.of("MERGE INTO users USING temp ON users.id = :id WHEN MATCHED THEN UPDATE SET name = :name",
                            "MERGE INTO users USING temp ON users.id = ? WHEN MATCHED THEN UPDATE SET name = ?", List.of("id", "name")),
                    Arguments.of("REPLACE INTO users (id, name) VALUES (:id, :name)", "REPLACE INTO users (id, name) VALUES (?, ?)", List.of("id", "name")));
        }

        @Test
        void testLeadingOperationEndSpecialPrefixes() {
            for (final String sql : List.of("-1", "/ 1", "-", "/", "OP_123 foo")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertFalse(parsed.isDataOperation(), sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
                assertEquals(0, parsed.parameterCount(), sql);
            }
        }
    }

    @Nested
    class JdbcCalls {

        @Test
        void testParseCallStatement() {
            final ParsedSql parsed = ParsedSql.parse("CALL refresh_user(:userId, :mode)");
            assertEquals("CALL refresh_user(?, ?)", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(List.of("userId", "mode"), parsed.namedParameters());
        }

        @Test
        void testParse_JdbcCallEscape_SpacedCall() {
            ParsedSql parsed = ParsedSql.parse("{ CALL proc(?) }");
            assertEquals("{ CALL proc(?) }", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertTrue(parsed.namedParameters().isEmpty());
        }

        @Test
        void testParse_JdbcCallEscape_IbatisNamedParameter() {
            ParsedSql parsed = ParsedSql.parse("{call proc(#{id})}");
            assertEquals("{call proc(?)}", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals("id", parsed.namedParameters().get(0));
        }

        @Test
        void testParse_JdbcCallEscape_NamedParameters() {
            ParsedSql parsed = ParsedSql.parse("{call refresh_user(:userId, :mode)}");
            assertEquals("{call refresh_user(?, ?)}", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(Arrays.asList("userId", "mode"), parsed.namedParameters());
        }

        @Test
        void testParse_JdbcCallEscape_ReturnParameterForm_PositionalOnly() {
            ParsedSql parsed = ParsedSql.parse("{? = call get_val(?)}");
            assertEquals("{? = call get_val(?)}", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertTrue(parsed.namedParameters().isEmpty());
        }

        // JDBC call escapes with named or MyBatis return slots in their compact, split, commented and BOM-prefixed forms.
        @Test
        void testParse_jdbcCallEscapeReturnSlotVariants() {
            assertCall("{#{ r } = call f(#{p})}", "{? = call f(?)}", List.of("r", "p"));
            assertCall("{:r=call f(:p)}", "{?=call f(?)}", List.of("r", "p"));
            assertCall("{ #{r}=call f(#{p})}", "{ ?=call f(?)}", List.of("r", "p"));
            assertCall("{ :r =\n call f(:p)}", "{ ? = call f(?)}", List.of("r", "p"));
            assertCall("{:r.x = call f(:p)}", "{? = call f(?)}", List.of("r.x", "p"));
            assertCall("{ #{r} /* c */ = call f(#{p})}", "{ ? = call f(?)}", List.of("r", "p"));
            assertCall("﻿{:r = call f(:p)}", "﻿{? = call f(?)}", List.of("r", "p"));
            assertCall("﻿{call f(:p)}", "﻿{call f(?)}", List.of("p"));
            assertCall("(  {:r = call f(:p)})", "( {? = call f(?)})", List.of("r", "p"));

            ParsedSql parsed = ParsedSql.parse("{/*c*/ ? = call f(?)}");
            assertEquals(2, parsed.parameterCount());
            assertArrayEquals(new int[] { 7, 18 }, parsed.positionalParameterOffsets());

            parsed = ParsedSql.parse("﻿{call f(?)}");
            assertEquals(1, parsed.parameterCount());
            assertArrayEquals(new int[] { 9 }, parsed.positionalParameterOffsets());

            // A slot that is not a single marker is not a JDBC call escape.
            for (final String sql : List.of("{#{r} x = call f(#{p})}", "{::r = call f(:p)}", "{:1 = call f(:p)}", "{#{r = call f(#{p})}", "{:r = call}",
                    "{#{map['x\\'y']} = other(#{p})}")) {
                parsed = ParsedSql.parse(sql);
                assertFalse(parsed.isDataOperation(), sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
                assertEquals(0, parsed.parameterCount(), sql);
            }

            // Mixed styles are rejected.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("{:r = call f(?)}"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("{#{result} = call f(:p)}"));
        }

        // A JDBC call escape whose return slot was a named or MyBatis marker was not recognized as CALL, so nothing was converted.
        @Test
        void testParse_jdbcCallEscapeWithNamedOrMyBatisReturnSlot() {
            ParsedSql parsed = ParsedSql.parse("{#{result, mode=OUT, jdbcType=INTEGER} = call my_func(#{param})}");
            assertEquals("{? = call my_func(?)}", parsed.parameterizedSql());
            assertEquals(List.of("result", "param"), parsed.namedParameters());
            assertEquals(2, parsed.parameterCount());
            assertTrue(parsed.isDataOperation());

            parsed = ParsedSql.parse("{ #{result, mode=OUT, jdbcType=INTEGER} = call my_func(#{param})}");
            assertEquals("{ ? = call my_func(?)}", parsed.parameterizedSql());
            assertEquals(List.of("result", "param"), parsed.namedParameters());

            parsed = ParsedSql.parse("{#{result} = CALL my_func(#{param})}");
            assertEquals("{? = CALL my_func(?)}", parsed.parameterizedSql());
            assertEquals(List.of("result", "param"), parsed.namedParameters());

            parsed = ParsedSql.parse("{:result = call my_func(:param)}");
            assertEquals("{? = call my_func(?)}", parsed.parameterizedSql());
            assertEquals(List.of("result", "param"), parsed.namedParameters());

            parsed = ParsedSql.parse("{ :result = call my_func(:param)}");
            assertEquals("{ ? = call my_func(?)}", parsed.parameterizedSql());
            assertEquals(List.of("result", "param"), parsed.namedParameters());

            // The positional forms are unchanged; a non-marker slot is not a JDBC call escape.
            assertEquals(2, ParsedSql.parse("{? = call my_func(?)}").parameterCount());
            assertEquals(2, ParsedSql.parse("{?=call my_func(?)}").parameterCount());
            assertEquals(1, ParsedSql.parse("{call my_func(?)}").parameterCount());
            assertFalse(ParsedSql.parse("{ x = call my_func(:p)}").isDataOperation());
            assertTrue(ParsedSql.parse("{ x = call my_func(:p)}").namedParameters().isEmpty());
        }

        // The return slot of a JDBC call escape ended at the first '}' of its MyBatis binding, even one inside a
        // quoted map key or label. "{#{map['}']} = call p(#{a})}" was then not read as a call and kept both bindings unparsed,
        // and a quoted '}' label passed the text through unparsed instead of being rejected like any other quoted label.
        @Test
        void testJdbcCallReturnSlotIgnoresQuotedClosingBrace() {
            for (final String key : List.of("map['}']", "map['x''y']", "map[\"x\"\"y\"]", "map[`x``y`]")) {
                final ParsedSql call = ParsedSql.parse("{#{" + key + "} = call p(#{a})}");
                assertTrue(call.isDataOperation(), key);
                assertEquals(List.of(key, "a"), call.namedParameters(), key);
                assertEquals("{? = call p(?)}", call.parameterizedSql(), key);
                assertEquals(2, call.parameterCount(), key);
            }

            assertEquals(List.of("r", "a"), ParsedSql.parse("{#{r /* } */} = call p(#{a})}").namedParameters());
            assertEquals(List.of("r", "a"), ParsedSql.parse("{#{r, mode=OUT}= call p(#{a})}").namedParameters());

            for (final String sql : List.of("{#{r, mode=OUT, label='}'} = call p(#{a})}", "{ #{r, label='}'} = call p(#{a})}",
                    "{#{r, mode=OUT, label='x'} = call p(#{a})}")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
            }
        }

        // An unpaired surrogate right after the ':' of a call's return slot was no slot, so the whole call passed through
        // unparsed (":p" kept), while the same marker elsewhere ("SELECT :<U+D800>") is rejected; it is rejected here too.
        @Test
        void testCallReturnSlotWithUnpairedSurrogateIsRejected() {
            for (final char surrogate : new char[] { (char) 0xD800, (char) 0xDC00 }) {
                for (final String sql : List.of("{:" + surrogate + " = call f(:p)}", "{ :" + surrogate + " = call f(:p)}")) {
                    final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql));
                    assertTrue(error.getMessage().contains("unpaired"), error.getMessage());
                }
            }

            // A paired code point that cannot start a name is still no return slot.
            final String emoji = "{:" + (char) 0xD83D + (char) 0xDE00 + " = call f(:p)}";
            assertFalse(ParsedSql.parse(emoji).isDataOperation());
            assertEquals(emoji, ParsedSql.parse(emoji).parameterizedSql());
        }

        @Test
        void testJdbcCallReturnSlotRejectsMalformedMybatisBindings() {
            for (final String prefix : List.of("{", "{ ", "{ /* return */ ")) {
                for (final String slot : List.of("#{map['x\\'y']}", "#{map[\"x\\\"y\"]}", "#{map[`x\\`y`]}", "#{ map['x\\'y']}", "#{ map['x\\'y'] }",
                        "#{r#{nested}}", "#{r #{nested}}")) {
                    final String sql = prefix + slot + " = call p(#{a})}";
                    final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
                    assertTrue(error.getMessage().contains("Malformed iBatis/MyBatis parameter"), sql);
                }
            }
        }

        @Test
        void testReturnSlotRejectsMalformedNestedAndDollarQuotedBindings() {
            // JDBC call return slot skips standalone dollar-quoted and nested '#{' continuation tokens so malformed
            // return-slot bindings still reach the constructor's validation instead of passing through unparsed.
            assertEquals(0, ParsedSql.parse("{call p($$}$$)} ").parameterCount());
            for (final String malformedCall : List.of("{#{r, x = $$}$$} = call p()", "{#{r, x = $$}$$} = call p()}", "{#{r, x = #{y}} = call p()}")) {
                final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(malformedCall), malformedCall);
                assertTrue(ex.getMessage().contains("Malformed iBatis/MyBatis parameter: missing closing '}'"), ex.getMessage());
            }
        }

        @Test
        void testJdbcCallReturnSlotEdgeCases() {
            for (final String nonCall : List.of("{ ? = NOTCALL() }", "{ ? = }", "{ ? =", "{ #{a, x=$$}$$} CALL p() }", "{ #{a, x=$$}$$}", "{ #{a#{b}}",
                    "{ #{a#{b}} CALL p() }", "{ #{r}x = call p() }")) {
                final ParsedSql parsed = ParsedSql.parse(nonCall);
                assertFalse(parsed.isDataOperation(), nonCall);
                assertEquals(0, parsed.parameterCount(), nonCall);
            }

            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("{ #{ r $$x$$ } = call p() }"));
            assertTrue(ex.getMessage().contains("Malformed iBatis/MyBatis parameter"), ex.getMessage());
        }
    }

    @Nested
    class NamedParameters {

        @Test
        void testParse_WithNamedParameter() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = :userId");
            assertEquals("SELECT * FROM users WHERE id = ?", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals(1, parsed.namedParameters().size());
            assertEquals("userId", parsed.namedParameters().get(0));
        }

        @Test
        void testParse_withNamedParameters() {
            String sql = "SELECT * FROM users WHERE id = :userId AND status = :userStatus";
            ParsedSql parsed = ParsedSql.parse(sql);

            assertNotNull(parsed);
            assertEquals("SELECT * FROM users WHERE id = :userId AND status = :userStatus", parsed.originalSql());
            assertEquals("SELECT * FROM users WHERE id = ? AND status = ?", parsed.parameterizedSql());

            List<String> namedParams = parsed.namedParameters();
            assertEquals(2, namedParams.size());
            assertEquals("userId", namedParams.get(0));
            assertEquals("userStatus", namedParams.get(1));
            assertEquals(2, parsed.parameterCount());
        }

        @Test
        void testParse_WithMultipleNamedParameters() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE age > :minAge AND age < :maxAge");
            assertEquals("SELECT * FROM users WHERE age > ? AND age < ?", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(2, parsed.namedParameters().size());
            assertEquals("minAge", parsed.namedParameters().get(0));
            assertEquals("maxAge", parsed.namedParameters().get(1));
        }

        @Test
        void testComplexNamedParameters() {
            String sql = "SELECT * FROM users WHERE user_id = :user_id AND user_name123 = :user_name123";
            ParsedSql parsed = ParsedSql.parse(sql);

            List<String> params = parsed.namedParameters();
            assertEquals(2, params.size());
            assertEquals("user_id", params.get(0));
            assertEquals("user_name123", params.get(1));
        }

        @Test
        void testParse_ComplexNamedParameter() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = :user_id_123");
            assertEquals("SELECT * FROM users WHERE id = ?", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals("user_id_123", parsed.namedParameters().get(0));
        }

        @Test
        void testMultipleSameNamedParameters() {
            String sql = "SELECT * FROM users WHERE id = :id OR parent_id = :id";
            ParsedSql parsed = ParsedSql.parse(sql);

            List<String> params = parsed.namedParameters();
            assertEquals(2, params.size());
            assertEquals("id", params.get(0));
            assertEquals("id", params.get(1));
            assertEquals(2, parsed.parameterCount());
        }

        @Test
        void testParse_ParameterOrderingWithRepeats() {
            // Repeated named parameters preserve order and duplicates.
            ParsedSql parsed = ParsedSql.parse("SELECT :b, :a, :b FROM x");
            assertEquals(3, parsed.parameterCount());
            assertEquals(3, parsed.namedParameters().size());
            assertEquals("b", parsed.namedParameters().get(0));
            assertEquals("a", parsed.namedParameters().get(1));
            assertEquals("b", parsed.namedParameters().get(2));
        }

        @Test
        void testParameterWithSpecialCharacters() {
            // Test that colons not followed by valid parameter characters are not treated as parameters
            String sql = "SELECT * FROM users WHERE time > '10:30:00' AND id = :userId";
            ParsedSql parsed = ParsedSql.parse(sql);

            List<String> params = parsed.namedParameters();
            assertEquals(1, params.size());
            assertEquals("userId", params.get(0));
            assertEquals(1, parsed.parameterCount());
        }

        // When SqlParser produces a single token containing multiple ":named"
        // markers (e.g. ":a:b" with no separator between, since ':' is not a token separator),
        // the previous code extracted only the leading marker and silently embedded later
        // ":named" markers into the parameterized SQL as literal text, losing those parameter
        // bindings entirely. This mirrors the analogous "#{a}#{b}" iBatis fix.
        @Test
        void testParse_AdjacentNamedParameters_extractsAllParameters() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE a=:a:b");
            assertEquals("SELECT * FROM t WHERE a=? ?", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(2, parsed.namedParameters().size());
            assertEquals("a", parsed.namedParameters().get(0));
            assertEquals("b", parsed.namedParameters().get(1));
        }

        @Test
        void testParse_ThreeAdjacentNamedParameters_extractsAllParameters() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE a=:a:b:c");
            assertEquals("SELECT * FROM t WHERE a=? ? ?", parsed.parameterizedSql());
            assertEquals(3, parsed.parameterCount());
            assertEquals(3, parsed.namedParameters().size());
            assertEquals("a", parsed.namedParameters().get(0));
            assertEquals("b", parsed.namedParameters().get(1));
            assertEquals("c", parsed.namedParameters().get(2));
        }

        @Test
        void testParse_AdjacentNamedParametersWithCast_extractsBothAndPreservesCast() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE a=:a:b::int");
            assertEquals("SELECT * FROM t WHERE a=? ?::int", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals("a", parsed.namedParameters().get(0));
            assertEquals("b", parsed.namedParameters().get(1));
        }

        @Test
        void testParse_NamedParameterFollowedByPostgresCast_preservesCast() {
            // Regression guard: the multi-marker loop must NOT mistake the "::" of a PostgreSQL
            // cast for a second ":named" marker. ":id::int" -> extract "id", keep "::int" verbatim.
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE id = :id::int");
            assertEquals("SELECT * FROM t WHERE id = ?::int", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals(1, parsed.namedParameters().size());
            assertEquals("id", parsed.namedParameters().get(0));
        }

        @Test
        void testParse_NamedParameterWithSuffix() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = :id::int");
            assertEquals("SELECT * FROM users WHERE id = ?::int", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals("id", parsed.namedParameters().get(0));
        }

        // HasQuotedCastSuffix rejected any token containing '[', dropping bindings cast to quoted array types
        // or quoted type names containing '['.
        @Test
        void testQuotedCastSuffixWithBracketsStillBindsPrecedingParameter() {
            for (final String sql : List.of("SELECT :val::\"int4\"[] FROM t", "SELECT #{val}::\"int4\"[] FROM t", "SELECT :val::\"my[type]\" FROM t",
                    "SELECT #{val}::\"my[type]\" FROM t", "SELECT :val::\"a:b\"[] FROM t")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertEquals(List.of("val"), parsed.namedParameters(), sql);
                assertEquals(sql.replace(":val", "?").replace("#{val}", "?"), parsed.parameterizedSql(), sql);
            }

            // A bracket-quoted identifier opening before "::" must still remain unparameterized.
            for (final String quoted : List.of("SELECT [col::\"text\"] FROM t", "SELECT t.[:val]::\"text\" FROM t", "SELECT [#{val}::\"text\"] FROM t")) {
                final ParsedSql parsed = ParsedSql.parse(quoted);
                assertEquals(0, parsed.parameterCount(), quoted);
                assertEquals(List.of(), parsed.namedParameters(), quoted);
            }
        }

        @Test
        void testMarkerLeftBoundaryPreservesJsonKeysCastsAndSliceBounds() {
            for (final int previous : new int[] { '\'', '"', '`', ')', ']', '$', ':', '.', '_', '5', 'a', 0x301, 0x10400 }) {
                assertFalse(ParsedSql.isNamedParameterStartAfter(previous));
            }
            assertTrue(ParsedSql.isNamedParameterStartAfter(' '));
            assertTrue(ParsedSql.isNamedParameterStartAfter('='));
            final String sql = "SELECT JSON_OBJECT('k':id), arr[f(x):id], c::id FROM t WHERE id = :id";
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(List.of("id"), parsed.namedParameters());
            assertEquals("SELECT JSON_OBJECT('k':id), arr[f(x):id], c::id FROM t WHERE id = ?", parsed.parameterizedSql());
        }

        // A ':' glued to a closed value (backtick, bracket, MyBatis-joined token) and the classifier's named-marker lookups.
        @Test
        void testParse_colonGluedToClosedValueVariants() {
            ParsedSql parsed = ParsedSql.parse("SELECT JSON_OBJECT('k':x#{ v }) FROM t");
            assertEquals("SELECT JSON_OBJECT('k':x?) FROM t", parsed.parameterizedSql());
            assertEquals(List.of("v"), parsed.namedParameters());

            for (final String sql : List.of("SELECT `col`:x FROM t", "SELECT arr[1]:x FROM t", "SELECT [col]:x FROM t")) {
                parsed = ParsedSql.parse(sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
                assertTrue(parsed.namedParameters().isEmpty(), sql);
            }

            // A comment breaks the adjacency.
            parsed = ParsedSql.parse("SELECT * FROM t WHERE a = 'x'/**/:y");
            assertEquals("SELECT * FROM t WHERE a = 'x' ?", parsed.parameterizedSql());
            assertEquals(List.of("y"), parsed.namedParameters());

            // The ambiguous "SELECT skip ?" asks whether the statement holds a named marker; a glued 'a':col is none.
            assertOffsets("SELECT skip ? x FROM t WHERE JSON_OBJECT('a':col) IS NOT NULL", 12);
            assertOffsets("SELECT x[(SELECT skip ? y FROM u WHERE JSON_OBJECT('a':c) IS NULL)] FROM t", 22);
            assertEquals(List.of("col"), ParsedSql.parse("SELECT skip ? x FROM t WHERE JSON_OBJECT('a' :col) IS NOT NULL").namedParameters());
        }

        // A ':' glued to a closing quote, ')' or ']' (compact JSON_OBJECT('k':v), slice bounds) was bound as a named parameter.
        @Test
        void testParse_colonGluedToClosingQuoteParenthesisOrBracketIsNotNamedMarker() {
            final String sqlServer = "SELECT s.session_id, JSON_OBJECT('security_id':s.security_id, 'login':s.login_name, 'status':s.status) AS info"
                    + " FROM sys.dm_exec_sessions AS s";
            ParsedSql parsed = ParsedSql.parse(sqlServer);
            assertEquals(sqlServer, parsed.parameterizedSql());
            assertTrue(parsed.namedParameters().isEmpty());
            assertEquals(0, parsed.parameterCount());

            for (final String sql : List.of("SELECT JSON_OBJECT('a':true, 'b':null) FROM t", "SELECT JSON_OBJECT(\"a\":col) FROM t",
                    "SELECT JSON_OBJECT(CONCAT('a','b'):col) FROM t", "SELECT ARRAY[(1):v] FROM t", "SELECT arr[f(x):n] FROM t",
                    "SELECT ARRAY['a':v] FROM t")) {
                parsed = ParsedSql.parse(sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
                assertTrue(parsed.namedParameters().isEmpty(), sql);
                assertEquals(0, parsed.parameterCount(), sql);
            }

            // Positional bindings next to such a separator are not a second parameter style.
            parsed = ParsedSql.parse("SELECT JSON_OBJECT('a':col) FROM t WHERE id = ?");
            assertEquals(1, parsed.parameterCount());
            assertArrayEquals(new int[] { 46 }, parsed.positionalParameterOffsets());

            // Markers after any other character are unaffected.
            assertEquals(List.of("key"), ParsedSql.parse("SELECT * FROM t WHERE payload?:key").namedParameters());
            assertEquals(List.of("a", "b"), ParsedSql.parse("SELECT * FROM t WHERE x = :a:b").namedParameters());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT * FROM t WHERE x IN (:id)").namedParameters());
            assertEquals(List.of("col"), ParsedSql.parse("SELECT JSON_OBJECT('a' :col) FROM t").namedParameters());
            assertEquals(List.of("i"), ParsedSql.parse("SELECT ARRAY['a', :i] FROM t").namedParameters());
        }

        @Test
        void testDollarNumericParameters_areNotNamedParameters() {
            String sql = "SELECT * FROM users WHERE id = $1 AND status = $2";
            ParsedSql parsed = ParsedSql.parse(sql);

            List<String> namedParams = parsed.namedParameters();
            assertTrue(namedParams.isEmpty());
        }

        @Test
        void testParse_NamedParameterInsidePreservedBlockCommentIsIgnored() {
            final ParsedSql parsed = ParsedSql.parse("-- Keep comments\nSELECT /* audit :ignored */ :actual FROM users");

            assertEquals(Arrays.asList("actual"), parsed.namedParameters());
            assertEquals(1, parsed.parameterCount());
            assertTrue(parsed.parameterizedSql().contains("/* audit :ignored */"));
            assertTrue(parsed.parameterizedSql().contains("SELECT"));
            assertTrue(parsed.parameterizedSql().contains("? FROM users"));
        }

        @Test
        void testParse_AmbiguousQuoteTokensKeepMalformedNamedTextVerbatim() {
            // The two quote readings disagree about ':x', so the entire token is opaque, including earlier malformed names.
            for (final String name : List.of("\uD800", "\uDC00", "valid\uD800", "valid\uDC00", "valid.\uD800", "valid.\uDC00", "first:\uD800",
                    "first:valid.\uDC00")) {
                final String sql = "SELECT * FROM t WHERE a = :" + name + "['\\'':x]";
                final ParsedSql parsed = ParsedSql.parse(sql, null);
                assertEquals(sql, parsed.parameterizedSql(), sql);
                assertEquals(List.of(), parsed.namedParameters(), sql);
                assertEquals(0, parsed.parameterCount(), sql);
                assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);

                final ParsedSql withBinding = ParsedSql.parse(sql + " AND id = :id", null);
                assertEquals(sql + " AND id = ?", withBinding.parameterizedSql(), sql);
                assertEquals(List.of("id"), withBinding.namedParameters(), sql);
                assertEquals(1, withBinding.parameterCount(), sql);
            }
        }

        @Test
        void testCastTokensSkipTheMarkerScanButKeepSurrogateValidation() {
            // Cast-only tokens take the precheck that skips the marker collection; output must be the untouched text.
            final ParsedSql casts = ParsedSql.parse("SELECT a::text, ?::jsonb FROM t WHERE b = ?");
            assertEquals("SELECT a::text, ?::jsonb FROM t WHERE b = ?", casts.parameterizedSql());
            assertEquals(2, casts.parameterCount());

            final ParsedSql named = ParsedSql.parse("SELECT a::text, 'a:b'::text FROM t WHERE b = :b AND c = a.:c");
            assertEquals("SELECT a::text, 'a:b'::text FROM t WHERE b = ? AND c = a.:c", named.parameterizedSql());
            assertEquals(List.of("b"), named.namedParameters());

            // A surrogate next to ':' must still reach the full check and its exception.
            assertTrue(assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT x:\uD83D FROM t")).getMessage()
                    .contains("unpaired high surrogate"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT a::\uD83D FROM t")).getMessage()
                    .contains("unpaired high surrogate"));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT \uDE00:x FROM t")).getMessage()
                    .contains("unpaired low surrogate"));
            assertEquals(0, ParsedSql.parse("SELECT a::text, :\uD83D\uDE00 FROM t").parameterCount());
        }

        @Test
        void testParse_InvalidIdentifierStartsAndUnicodePunctuationAreNotSwallowed() {
            final ParsedSql invalidStarts = ParsedSql.parse("SELECT :1name, :\u0301name, :\u2014name, :\u2003name FROM users");

            assertEquals(0, invalidStarts.parameterCount());
            assertTrue(invalidStarts.namedParameters().isEmpty());
            assertTrue(invalidStarts.parameterizedSql().contains(":1name"));
            assertTrue(invalidStarts.parameterizedSql().contains(":\u2014name"));

            final ParsedSql delimited = ParsedSql.parse("SELECT :name\u2014suffix, :user..address, :user.2address FROM users");
            assertEquals("SELECT ?\u2014suffix, ?..address, ?.2address FROM users", delimited.parameterizedSql());
            assertEquals(Arrays.asList("name", "user", "user"), delimited.namedParameters());
        }

        @Test
        void testParse_UnicodeIdentifierNamesAndDottedPaths() {
            final String supplementaryLetter = new String(Character.toChars(0x10400));
            final ParsedSql parsed = ParsedSql.parse("SELECT :用户.地址_2, :na\u0301me, :" + supplementaryLetter + "Value FROM users");

            assertEquals("SELECT ?, ?, ? FROM users", parsed.parameterizedSql());
            assertEquals(Arrays.asList("用户.地址_2", "na\u0301me", supplementaryLetter + "Value"), parsed.namedParameters());
            assertEquals(3, parsed.parameterCount());
        }

        @Test
        void testParse_WholeTokenNamedBindingsRetainUnicodeAndEscapeBoundaries() {
            final String supplementary = new String(Character.toChars(0x10400));
            final String sql = "SELECT :user.address.city, :" + supplementary + "name, :_a1, payload?:key, payload??:key";
            final ParsedSql parsed = ParsedSql.parse(sql, null);
            assertEquals("SELECT ?, ?, ?, payload? ?, payload???", parsed.parameterizedSql());
            assertEquals(List.of("user.address.city", supplementary + "name", "_a1", "key", "key"), parsed.namedParameters());
            assertEquals(5, parsed.parameterCount());
            assertEquals(5, ParsedSql.parse(parsed.parameterizedSql(), null).parameterCount());

            final ParsedSql boundaries = ParsedSql.parse("SELECT f():name, [q]:name, 'q':name, :id::\"int\", :a:b", null);
            assertEquals("SELECT f():name, [q]:name, 'q':name, ?::\"int\", ? ?", boundaries.parameterizedSql());
            assertEquals(List.of("id", "a", "b"), boundaries.namedParameters());
            assertEquals(3, boundaries.parameterCount());
            final ParsedSql invalidStarts = ParsedSql.parse("SELECT :, :1name, :., :\uD83D\uDE00, :_ok", null);
            assertEquals("SELECT :, :1name, :., :\uD83D\uDE00, ?", invalidStarts.parameterizedSql());
            assertEquals(List.of("_ok"), invalidStarts.namedParameters());
            assertEquals(1, invalidStarts.parameterCount());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :id\uD800", null));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :id, ?", null));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :id, #{name}", null));
        }

        @Test
        void testParse_UnambiguousQuoteTokensStillRejectMalformedNames() {
            for (final String name : List.of("\uD800", "\uDC00", "valid\uD800", "valid\uDC00", "valid.\uD800", "valid.\uDC00")) {
                // Backslashes alone do not suppress validation: both readings must disagree about marker positions.
                // E-prefixed literals always use backslash escapes, so they cannot produce that disagreement.
                for (final String suffix : List.of("", "[':x']", "['\\'']", "[E'\\'':x]", "[e'\\'':x]")) {
                    final String sql = "SELECT * FROM t WHERE a = :" + name + suffix + " AND b = :id AND c = #{name}";
                    final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql, null), sql);
                    assertTrue(error.getMessage().startsWith("Malformed parameter marker: unpaired "), sql);
                }
            }
        }

        @Test
        void testParse_UnpairedSurrogatesInProspectiveNamedParametersAreRejected() {
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :\uD800 FROM users"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :\uDC00 FROM users"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :valid\uD800 FROM users"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT arr[:\uD800] FROM users"));
        }

        // Character.isUnicodeIdentifierPart accepts invisible identifier-ignorable characters, so ":id<U+200B>" bound the
        // name "id<U+200B>", which no caller-supplied "id" matches; it is now rejected. U+200C/U+200D stay name characters.
        @Test
        void testInvisibleCharacterInNamedParameterIsRejected() {
            for (final char invisible : new char[] { (char) 0x200B, (char) 0xFEFF, (char) 0x00AD, (char) 0x0001, (char) 0x009F }) {
                for (final String sql : List.of("SELECT * FROM t WHERE id = :id" + invisible + " AND x = 1",
                        "SELECT * FROM t WHERE id IN (:id" + invisible + ")", "UPDATE t SET a = :a.b" + invisible + "c")) {
                    final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
                    assertTrue(error.getMessage().startsWith(String.format("Malformed named parameter: invisible character U+%04X after \"", (int) invisible)),
                            error.getMessage());
                    assertTrue(error.getMessage().endsWith(" in: " + sql), error.getMessage());
                }
            }

            final String midName = "SELECT :i" + (char) 0x200B + "d FROM t";
            assertEquals("Malformed named parameter: invisible character U+200B after \"i\" in: " + midName,
                    assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(midName)).getMessage());

            for (final char joiner : new char[] { (char) 0x200C, (char) 0x200D }) {
                final ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE id = :id" + joiner + "x");
                assertEquals(List.of("id" + joiner + "x"), parsed.namedParameters());
                assertEquals("SELECT * FROM t WHERE id = ?", parsed.parameterizedSql());
            }
        }

        // A malformed-marker message named an internal "token index" and not the SQL, and the positional "[?<surrogate>"
        // form was reported as a malformed named parameter. Every such message now names the SQL.
        @Test
        void testMalformedMarkerMessageNamesTheSql() {
            final String named = "SELECT x:" + (char) 0xD83D + " FROM t";
            assertEquals("Malformed parameter marker: unpaired high surrogate in: " + named,
                    assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(named)).getMessage());

            final String lowInName = "SELECT * FROM t WHERE a = :valid" + (char) 0xDC00;
            assertEquals("Malformed parameter marker: unpaired low surrogate in: " + lowInName,
                    assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("  " + lowInName + " ")).getMessage());

            final String boundary = "SELECT " + (char) 0xDE00 + ":x FROM t";
            assertEquals("Malformed parameter marker: unpaired low surrogate before the marker in: " + boundary,
                    assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(boundary)).getMessage());

            final String positional = "SELECT [?" + (char) 0xD83D + "] FROM t";
            assertEquals("Malformed parameter marker: unpaired high surrogate in: " + positional,
                    assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(positional)).getMessage());
            assertEquals("Malformed parameter marker: unpaired high surrogate in: " + positional,
                    assertThrows(IllegalArgumentException.class, () -> subscriptOpeningOffsets(positional)).getMessage());
        }

        @Test
        void testNamedParameterBoundariesRejectUnpairedSurrogates() {
            for (final String boundary : List.of("\uD800", "\uDC00", "a\uDC00")) {
                final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT " + boundary + ":name"));
                assertTrue(error.getMessage().contains("unpaired"));
            }
            final ParsedSql symbol = ParsedSql.parse("SELECT \uD83D\uDE00:name");
            assertEquals(List.of("name"), symbol.namedParameters());
            assertEquals("SELECT \uD83D\uDE00?", symbol.parameterizedSql());
        }

        @Test
        void testNamedParameterScannerStopsAtMissingOrInvalidSegments() throws Exception {
            final var scan = ParsedSql.class.getDeclaredMethod("findNamedParameterEndIndex", String.class, int.class);
            scan.setAccessible(true);
            assertEquals(1, scan.invoke(null, ":", 1));
            assertEquals(1, scan.invoke(null, ":1", 1));
            assertEquals(5, scan.invoke(null, ":name.", 1));
            assertEquals(10, scan.invoke(null, ":name.part", 1));
        }

        @Test
        void testNamedMarkerBeforeBracketOrQuotedAliasInSameToken() {
            // SQL Server 2022 JSON_OBJECT key:value with a bracket-quoted value column.
            final ParsedSql jsonObject = ParsedSql.parse("SELECT JSON_OBJECT(:key:[lastName])");
            assertEquals("SELECT JSON_OBJECT(?:[lastName])", jsonObject.parameterizedSql());
            assertEquals(List.of("key"), jsonObject.namedParameters());

            // A quoted alias that holds a bracket no longer hides the marker before it.
            assertEquals(List.of("id"), ParsedSql.parse("SELECT :id\"a[b\"").namedParameters());
            assertEquals("SELECT ?\"a[b\"", ParsedSql.parse("SELECT :id\"a[b\"").parameterizedSql());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT #{id}\"a[b\"").namedParameters());

            // A colon inside the bracket that cannot start a marker (a name character precedes it) does not hide the binding.
            final ParsedSql colonInBracket = ParsedSql.parse("SELECT JSON_OBJECT(:key:[a:b])");
            assertEquals("SELECT JSON_OBJECT(?:[a:b])", colonInBracket.parameterizedSql());
            assertEquals(List.of("key"), colonInBracket.namedParameters());

            // Bracket-quoted identifiers without a preceding marker, or whose content could be read as one, stay opaque.
            assertEquals(0, ParsedSql.parse("SELECT x:[a :b] FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT :[col] FROM t").parameterCount());
        }

        @Test
        void testRejectsUnpairedSurrogateBeforeQuotedSubscript() {
            // Unpaired high surrogate after ':' is rejected as a malformed parameter marker instead of silently swallowing following SQL.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :\uD800'a[b]' FROM t"));
        }

        @Test
        void testSingleNamedMarkerHasNoPositionalOffsets() {
            final ParsedSql singleNamed = ParsedSql.parse("SELECT * FROM t WHERE id = :id");
            assertEquals(List.of("id"), singleNamed.namedParameters());
            assertArrayEquals(new int[0], singleNamed.positionalParameterOffsets());
        }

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
    class SubscriptOffsets {

        @Test
        void testSubscriptScanningDoesNotRequireAnUnusedTokenizer() {
            assertArrayEquals(new int[0], ParsedSql.subscriptOpeningOffsets("", null));
            assertArrayEquals(new int[0], ParsedSql.subscriptOpeningOffsets("SELECT 1", null));
            assertThrows(NullPointerException.class, () -> ParsedSql.subscriptOpeningOffsets("SELECT arr[?]", null));
            assertThrows(NullPointerException.class, () -> ParsedSql.subscriptOpeningOffsets("SELECT '['", null));
        }

        @Test
        void testSubscriptOpeningOffsetsApplyParameterQuotingWithExplicitTokenizers() {
            for (final SqlParser.Tokenizer tokenizer : List.of(SqlParser.tokenizer(), SqlParser.tokenizer(SqlParser.defaultTokenizerConfig()),
                    SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator("::").build()))) {
                for (final String sql : List.of("SELECT $$ arr[?] $$, arr[?]", "SELECT $tag$ arr[?] $tag$, arr[?]::int",
                        "SELECT /* outer /* inner */ arr[?] */ arr[?]")) {
                    assertArrayEquals(new int[] { sql.lastIndexOf('[') }, ParsedSql.subscriptOpeningOffsets(sql, tokenizer), sql);
                }

                final String chained = "SELECT arr[$$]$$]['x] :literal', :idx]";
                assertArrayEquals(new int[] { chained.indexOf('['), chained.lastIndexOf('[') }, ParsedSql.subscriptOpeningOffsets(chained, tokenizer));
            }
        }

        @Test
        void testSubscriptOpeningOffsetsHandleSeparatedRootsAndQualifiedNames() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder()
                    .withSeparator("arr")
                    .withSeparator("e")
                    .withSeparator(" . ")
                    .withSeparator(":: ")
                    .withSeparator('[')
                    .build());
            final String sql = "SELECT arr[0][i], name[1], t . [?], x:: [:hidden], name [alias], name/* gap */[label]";
            final int[] expected = { sql.indexOf("[0]"), sql.indexOf("[i]"), sql.indexOf("[1]") };
            assertArrayEquals(expected, subscriptOpeningOffsets(sql));
            assertArrayEquals(expected, ParsedSql.subscriptOpeningOffsets(sql, tokenizer));
        }

        @Test
        void testSubscriptOpeningOffsetsKeepBracketContextAcrossCustomWhitespace() {
            for (final String separator : List.of("  ", "\r\n", "\t\t", "\t ")) {
                final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator(separator).build());
                for (final String gap : List.of(separator, "/* note */" + separator, separator + "/* note */" + separator)) {
                    final String sql = "SELECT a[0]" + gap + "['x]', ?], t." + gap + "[?], b[i] FROM t";
                    final int[] expected = { sql.indexOf('['), sql.indexOf("['x"), sql.indexOf("[i]") };
                    assertArrayEquals(expected, subscriptOpeningOffsets(sql), sql);
                    assertArrayEquals(expected, ParsedSql.subscriptOpeningOffsets(sql, tokenizer), sql);
                    assertArrayEquals(new int[] { sql.indexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets(), sql);
                }
            }
        }

        // A custom separator starting with whitespace (" AND") could not be realigned, so subscriptOpeningOffsets threw IllegalStateException.
        @Test
        void testSubscriptOpeningOffsets_customSeparatorStartingWithWhitespace() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator(" AND").build());
            final String sql = "SELECT a[1] FROM t WHERE b = 1 AND c[2] = 1";

            assertArrayEquals(new int[] { 8, 36 }, ParsedSql.subscriptOpeningOffsets(sql, tokenizer));
            assertArrayEquals(subscriptOpeningOffsets(sql), ParsedSql.subscriptOpeningOffsets(sql, tokenizer));
            // A longer whitespace run before the separator token.
            assertArrayEquals(new int[] { 8, 37 }, ParsedSql.subscriptOpeningOffsets("SELECT a[1] FROM t WHERE b = 1  AND c[2] = 1", tokenizer));
        }

        // A line break or tab before a whitespace-led custom separator (" AND") broke the token realignment.
        @Test
        void testSubscriptOpeningOffsets_lineBreakOrTabBeforeWhitespaceLedSeparator() {
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.tokenizerConfigBuilder().withSeparator(" AND").build());

            assertArrayEquals(new int[] { 8, 37 }, ParsedSql.subscriptOpeningOffsets("SELECT a[1] FROM t WHERE b = 1\n AND c[2] = 1", tokenizer));
            assertArrayEquals(new int[] { 8, 37 }, ParsedSql.subscriptOpeningOffsets("SELECT a[1] FROM t WHERE b = 1\t AND c[2] = 1", tokenizer));
            assertArrayEquals(new int[] { 8, 44 }, ParsedSql.subscriptOpeningOffsets("SELECT a[1] FROM t WHERE b = 1 /* c */ AND c[2] = 1", tokenizer));
        }

        @Test
        void testSubscriptOpeningOffsetsShareParameterParsingRules() {
            final String sql = "SELECT scores[:a] /* [ignored] */ ['literal [text]', :b] FROM t WHERE id = :id";
            assertArrayEquals(new int[] { sql.indexOf('['), sql.indexOf("['literal") }, subscriptOpeningOffsets(sql));

            final String nested = "SELECT ARRAY[ARRAY[:id]] FROM t";
            assertArrayEquals(new int[] { nested.indexOf('['), nested.lastIndexOf('[') }, subscriptOpeningOffsets(nested));

            final String comments = "SELECT arr[/* [ignored] ' */ :id, '-- [literal]'] FROM t";
            assertArrayEquals(new int[] { comments.indexOf('[') }, subscriptOpeningOffsets(comments));
            final String lineComment = "SELECT arr[1 -- [ignored] '\n, :id] FROM t";
            assertArrayEquals(new int[] { lineComment.indexOf('[') }, subscriptOpeningOffsets(lineComment));

            assertEquals(0, subscriptOpeningOffsets("SELECT [literal:param], t.[:param], 'arr[:param]', [#{param}] FROM t").length);
            assertEquals(0, subscriptOpeningOffsets("SELECT ARRAY['a\\'', :id] FROM t").length);
            assertEquals(0, subscriptOpeningOffsets("SELECT [a] [b:c] FROM t").length);

            final String standalone = "SELECT [:id], [?] FROM t";
            assertArrayEquals(new int[] { standalone.indexOf('['), standalone.lastIndexOf('[') }, subscriptOpeningOffsets(standalone));

            final String custom = "SELECT  arr[:id]::jsonb FROM t";
            final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("::").build());
            assertArrayEquals(new int[] { custom.indexOf('[') }, ParsedSql.subscriptOpeningOffsets(custom, tokenizer));
        }

        @Test
        void testSubscriptOpeningOffsetsLowSurrogateAndFirebirdSkipOperators() {
            assertArrayEquals(new int[0], subscriptOpeningOffsets("SELECT #{map[?]} FROM t"));
            final String gluedAfterTypedIbatis = "SELECT #{a:VARCHAR[1]}[?] FROM t";
            assertArrayEquals(new int[] { gluedAfterTypedIbatis.lastIndexOf('[') }, subscriptOpeningOffsets(gluedAfterTypedIbatis));
            final String gluedAfterSplitIbatis = "SELECT #{ a }[?] FROM t";
            assertArrayEquals(new int[] { gluedAfterSplitIbatis.indexOf('[') }, subscriptOpeningOffsets(gluedAfterSplitIbatis));
            assertArrayEquals(new int[0], subscriptOpeningOffsets("SELECT #{key}.[a #{b}] FROM t"));
            assertArrayEquals(new int[0], subscriptOpeningOffsets("SELECT #{key}::[a #{b}] FROM t"));
            final String subscriptThenQualified = "SELECT #{a}[1].[col] FROM t";
            assertArrayEquals(new int[] { subscriptThenQualified.indexOf("[1]") }, subscriptOpeningOffsets(subscriptThenQualified));

            // Unpaired low surrogate after ':' before opaque quote or bracket segments is also rejected.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :\uDC00'a[b]' FROM t"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :\uDC00[b] FROM t"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :\uDC00\"a[b]\" FROM t"));

            // Firebird SKIP with PostgreSQL geometric operators ('?#', '?-|') vs compact arithmetic ('?-1').
            assertEquals(0, ParsedSql.parse("SELECT skip ?# box '((0,0),(1,1))' FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT skip ?# b FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT FIRST 10 SKIP ?# b FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT skip ?-| line '((0,0),(1,1))' FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT skip ?-| b FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT FIRST 10 SKIP ?-| b FROM t").parameterCount());

            final String skipMinusOne = "SELECT SKIP ?-1 id FROM t";
            assertOffsets(skipMinusOne, skipMinusOne.indexOf('?'));
            final String firstSkipMinusOne = "SELECT FIRST 10 SKIP ?-1 id FROM t";
            assertOffsets(firstSkipMinusOne, firstSkipMinusOne.indexOf('?'));
        }

        @Test
        void testBracketContextIgnoresClosingBracketsInComments() throws Exception {
            final var scan = ParsedSql.class.getDeclaredMethod("isInsideOpenBracketGroup", String.class, int.class);
            scan.setAccessible(true);
            for (final String token : List.of("array[/* ] */ :name]", "array[-- ignored ]\n:name]", "array[/* unclosed :name")) {
                assertEquals(true, scan.invoke(null, token, token.indexOf(":name")), token);
            }
            final String closed = "array[0] :name";
            assertEquals(false, scan.invoke(null, closed, closed.indexOf(":name")));
        }

        @Test
        void testGluedSubscriptsPreserveQuotedBracketsAndBindingOffsets() {
            for (final String name : List.of("cafe\u0301", "col" + Character.toString(0x10400))) {
                final String named = "SELECT " + name + "['x] :literal', :i]['y] :literal', :j] FROM t";
                final ParsedSql parsed = ParsedSql.parse(named);
                assertEquals(List.of("i", "j"), parsed.namedParameters(), named);
                assertEquals("SELECT " + name + "['x] :literal', ?]['y] :literal', ?] FROM t", parsed.parameterizedSql(), named);

                final String positional = "SELECT " + name + "['x] ?', ?]['y] ?', ?] FROM t";
                assertArrayEquals(new int[] { positional.indexOf("?]"), positional.lastIndexOf("?]") },
                        ParsedSql.parse(positional).positionalParameterOffsets(), positional);
            }

            final ParsedSql mybatis = ParsedSql.parse("SELECT #{items}['x] #{literal}', #{i}]");
            assertEquals(List.of("items", "i"), mybatis.namedParameters());
            assertEquals("SELECT ?['x] #{literal}', ?]", mybatis.parameterizedSql());
        }

        @Test
        void testSubscriptAfterCombiningMarkKeepsBindings() {
            // "cafe" + U+0301 COMBINING ACUTE ACCENT is one identifier; the glued '[' opens a subscript.
            final String identifier = "cafe" + (char) 0x0301;
            assertEquals(1, ParsedSql.parse("SELECT " + identifier + "[?] FROM t").parameterCount());

            final ParsedSql named = ParsedSql.parse("SELECT " + identifier + "[:i] FROM t");
            assertEquals(List.of("i"), named.namedParameters());
            assertEquals("SELECT " + identifier + "[?] FROM t", named.parameterizedSql());
        }

        @Test
        void testChainedSqlSubscriptsExcludeSplitMyBatisPropertyBrackets() {
            // Brackets inside split MyBatis markers are OGNL property paths, not SQL subscripts,
            // while SQL subscripts glued after '}' remain recognized (including chained groups).
            assertArrayEquals(new int[0], subscriptOpeningOffsets("SELECT #{ a[0] } FROM t"));
            assertArrayEquals(new int[0], subscriptOpeningOffsets("SELECT #{a[0][1]} FROM t"));
            final String chainedAfterSplit = "SELECT #{ a[0] }[1][2] FROM t";
            assertArrayEquals(new int[] { chainedAfterSplit.indexOf("[1]"), chainedAfterSplit.indexOf("[2]") }, subscriptOpeningOffsets(chainedAfterSplit));
        }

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
        void testSubscriptOffsetsSplitMyBatisSuffixesAndEdgeCases() {
            assertArrayEquals(new int[0], subscriptOpeningOffsets("SELECT #{ a }.[col] FROM t"));
            assertArrayEquals(new int[0], subscriptOpeningOffsets("SELECT #{ a }\\[col] FROM t"));
            assertArrayEquals(new int[0], subscriptOpeningOffsets("SELECT [a], #{"));

            final String chained = "SELECT #{ a }#{ b }[1]";
            assertArrayEquals(new int[] { chained.lastIndexOf('[') }, subscriptOpeningOffsets(chained));

            final String quoted = "SELECT ARRAY[\"a\", E'b\\'c', [1]]";
            assertArrayEquals(new int[] { quoted.indexOf('['), quoted.lastIndexOf('[') }, subscriptOpeningOffsets(quoted));

            final String hashed = "SELECT ARRAY[a # b, 1]";
            assertArrayEquals(new int[] { hashed.indexOf('[') }, subscriptOpeningOffsets(hashed));

            final String extraClose = "SELECT #{ a }]x[1]";
            assertArrayEquals(new int[] { extraClose.lastIndexOf('[') }, subscriptOpeningOffsets(extraClose));

            final SqlParser.Tokenizer custom = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator(" AND").build());
            final String withCustomSep = "SELECT a AND arr[1]";
            assertArrayEquals(new int[] { withCustomSep.indexOf('[') }, ParsedSql.subscriptOpeningOffsets(withCustomSep, custom));

            final String trailingHash = "SELECT ARRAY[a#";
            assertArrayEquals(new int[] { trailingHash.indexOf('[') }, subscriptOpeningOffsets(trailingHash));
        }
    }

    @Nested
    class Subscripts {

        // The first word inside a bracket group was classified with no predecessor instead of after "[", so a
        // VALUES-named column there ("ARRAY[values ? 'k']") made its JSON operator a placeholder (mixed styles next to :id).
        @Test
        void testFirstWordInsideBracketGroupFollowsOpeningBracket() {
            assertEquals(0, ParsedSql.parse("SELECT ARRAY[values ? 'k'] FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT ARRAY[values ? 'k', ?] FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT ARRAY[? + 1] FROM t").parameterCount());

            final ParsedSql named = ParsedSql.parse("SELECT ARRAY[values ? 'k'] FROM t WHERE id = :id");
            assertEquals(List.of("id"), named.namedParameters());
            assertEquals("SELECT ARRAY[values ? 'k'] FROM t WHERE id = ?", named.parameterizedSql());
        }

        @Test
        void testParse_BracketQuotedIdentifiersDoNotCreateParameters() {
            ParsedSql plain = ParsedSql.parse("SELECT [column] FROM users");
            assertEquals("SELECT [column] FROM users", plain.parameterizedSql());
            assertEquals(0, plain.parameterCount());

            // ':' not at position 1 inside the brackets: bracket-quoted identifier, not a subscript binding.
            ParsedSql colonInside = ParsedSql.parse("SELECT [weird:name] FROM users");
            assertEquals("SELECT [weird:name] FROM users", colonInside.parameterizedSql());
            assertEquals(0, colonInside.parameterCount());

            ParsedSql ibatis = ParsedSql.parse("SELECT [#{identifier}] FROM users");
            assertEquals("SELECT [#{identifier}] FROM users", ibatis.parameterizedSql());
            assertEquals(0, ibatis.parameterCount());

            // '[' immediately after a qualification dot is always SQL Server qualified quoting; a
            // subscript can never directly follow '.', so ".[:identifier]" keeps its literal meaning.
            ParsedSql qualified = ParsedSql.parse("SELECT users.[:identifier] FROM users");
            assertEquals("SELECT users.[:identifier] FROM users", qualified.parameterizedSql());
            assertEquals(0, qualified.parameterCount());

            ParsedSql qualifiedPlain = ParsedSql.parse("SELECT db.[col] FROM db");
            assertEquals("SELECT db.[col] FROM db", qualifiedPlain.parameterizedSql());
            assertEquals(0, qualifiedPlain.parameterCount());

            // "[:]" has no valid parameter-name character after the ':' so it is not a named binding.
            ParsedSql emptySlice = ParsedSql.parse("SELECT arr [:] FROM t");
            assertEquals("SELECT arr [:] FROM t", emptySlice.parameterizedSql());
            assertEquals(0, emptySlice.parameterCount());

            ParsedSql arraySubscript = ParsedSql.parse("SELECT values_array[:index] FROM users");
            assertEquals("SELECT values_array[?] FROM users", arraySubscript.parameterizedSql());
            assertEquals(1, arraySubscript.parameterCount());
        }

        @Test
        void testQualificationDotsProtectAllMarkerStylesAcrossWhitespaceAndComments() {
            for (final String gap : List.of(" ", "\t", " /* note */ ", " -- note\n", "\n", "/* a /* b */ c */")) {
                for (final String name : List.of("[:id]", "[?]", "[:id, #{x}, ?]", "[?]]tail]", "[?--]", "[:x/*]", "[:x'quote]")) {
                    final String prefix = "SELECT t." + gap + name + ", ";
                    final ParsedSql named = ParsedSql.parse(prefix + ":real FROM t");
                    assertEquals(List.of("real"), named.namedParameters(), prefix);
                    assertTrue(named.parameterizedSql().contains(name + ", ? FROM t"), prefix);
                    final String positional = prefix + "array[?], ? FROM t";
                    final int opening = positional.lastIndexOf('[');
                    assertArrayEquals(new int[] { opening }, subscriptOpeningOffsets(positional), prefix);
                    assertArrayEquals(new int[] { opening + 1, positional.lastIndexOf('?') }, ParsedSql.parse(positional).positionalParameterOffsets(), prefix);
                }
            }
            assertEquals(List.of("idx"), ParsedSql.parse("SELECT [:idx]").namedParameters());
            assertEquals(2, ParsedSql.parse("SELECT a[?] /* note */ [?]").parameterCount());
        }

        @Test
        void testQuotedIdentifierSubscriptChain_documentedLimitation() {
            // Documented: a subscript chain is only followed from an unquoted identifier root. After a quoted
            // identifier the chain stops and a following group is classified by the standalone rules.
            assertEquals(2, ParsedSql.parse("SELECT t.q[?]['a', ?] FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT \"q\"[?]['a', ?] FROM t").parameterCount());
            assertArrayEquals(new int[] { 11 }, ParsedSql.parse("SELECT \"q\"[?]['a', ?] FROM t").positionalParameterOffsets());

            // ... which does NOT mean the following group is ignored: a standalone "[?]" is a positional subscript
            // and is still counted, only a bracket-quoted "['a', ?]" is left alone.
            assertEquals(2, ParsedSql.parse("SELECT \"q\"[?][?] FROM t").parameterCount());
            assertArrayEquals(new int[] { 11, 14 }, ParsedSql.parse("SELECT \"q\"[?][?] FROM t").positionalParameterOffsets());
            assertEquals(3, ParsedSql.parse("SELECT \"q\"[?][?][?] FROM t").parameterCount());
            assertEquals(2, ParsedSql.parse("SELECT t.\"q\"[?][?] FROM t").parameterCount());

            // a backtick-quoted or bracket-quoted root behaves exactly like the double-quoted one
            assertEquals(2, ParsedSql.parse("SELECT `q`[?][?] FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT `q`[?]['a', ?] FROM t").parameterCount());
            assertEquals(2, ParsedSql.parse("SELECT [q][?][?] FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT [q][?]['a', ?] FROM t").parameterCount());
        }

        @Test
        void testParse_qualifiedBracketIdentifierAfterCastDoesNotExposeMarkers() {
            for (final String sql : List.of("SELECT x::t.[a:b\"] FROM t", "SELECT :val::t.[a:b\"] FROM t", "SELECT x::t.[#{fake}\"] FROM t")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
                assertEquals(0, parsed.parameterCount(), sql);
            }

            final ParsedSql arrayCast = ParsedSql.parse("SELECT :x::\"int4\"[] FROM t");
            assertEquals("SELECT ?::\"int4\"[] FROM t", arrayCast.parameterizedSql());
            assertEquals(List.of("x"), arrayCast.namedParameters());

            final ParsedSql bracketInType = ParsedSql.parse("SELECT :x::schema.\"my[type]\" FROM t");
            assertEquals("SELECT ?::schema.\"my[type]\" FROM t", bracketInType.parameterizedSql());
            assertEquals(List.of("x"), bracketInType.namedParameters());
        }

        @Test
        void testChainedAndMarkerLedSubscriptCommentsPreserveBindingRoles() {
            for (final String sql : List.of("SELECT x[1][1 /* ] :ghost */ , :id]", "SELECT x[1] /* gap */ [1 -- ] :ghost\n, :id]",
                    "SELECT [:id /* ] :ghost */]", "SELECT x[1][1 /* [ ' :ghost */ , :id]")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertTrue(parsed.parameterizedSql().contains(":ghost"), sql);
            }
            final String sql = "SELECT x[1][1 /* ] ? */ , ?], ?";
            assertArrayEquals(new int[] { sql.indexOf(", ?") + 2, sql.lastIndexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets());
            assertEquals(1, ParsedSql.parse("SELECT [q][?]['a', ?]").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT \"q\"[?]['a', ?]").parameterCount());
        }

        // Bracket-group operands of JSON '?' operators (bracket-quoted identifier, spaced chain, subscript placeholder).
        @Test
        void testParse_bracketGroupOperandVariants() {
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE [payload] ? 'k'").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE payload['a'] ['b'] ? 'k'").parameterCount());
            assertOffsets("SELECT * FROM t WHERE x [?] ? 'k'", 25);
            assertEquals(3, ParsedSql.parse("UPDATE t SET [a] = ? WHERE [b] IN (?, ?)").parameterCount());
        }

        // A bracket-group token (chained or standalone subscript) before ?/?|/?& was not an operand, so the JSON operator counted as a placeholder.
        @Test
        void testParse_bracketGroupTokenIsJsonOperatorOperand() {
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE payload['a']['b'] ? 'k'").parameterCount());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT * FROM t WHERE payload['a']['b'] ? 'k' AND id = :id").namedParameters());
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE (payload)['a'] ? 'k'").parameterCount());

            String sql = "SELECT * FROM t WHERE payload[1][2] ?| array['a'] AND id = ?";
            ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(1, parsed.parameterCount());
            assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets());

            sql = "SELECT * FROM t WHERE payload[?][?] ? 'k'";
            parsed = ParsedSql.parse(sql);
            assertEquals(2, parsed.parameterCount());
            assertArrayEquals(new int[] { 30, 33 }, parsed.positionalParameterOffsets());

            // A '?' opening a bracket group is still a placeholder.
            assertEquals(1, ParsedSql.parse("SELECT ARRAY[?] FROM t").parameterCount());
            assertEquals(2, ParsedSql.parse("SELECT ARRAY [?, ?] FROM t").parameterCount());
        }

        @Test
        void testParse_ChainedSubscriptIsInspectedLikeTheFirstGroup() {
            // The tokenizer emits the second bracket group of "x['a', :b]['c', :d]" as a standalone
            // literal-first "[...]" token, which used to be treated as a bracket-quoted identifier, so :d was
            // left verbatim and "x[?]['c', ?]" emitted both '?' with parameterCount() == 1. The same holds when
            // the groups are separated by whitespace or a comment, which does not break the subscript chain.
            ParsedSql named = ParsedSql.parse("SELECT x['a', :b]['c', :d] FROM t");
            assertEquals("SELECT x['a', ?]['c', ?] FROM t", named.parameterizedSql());
            assertEquals(2, named.parameterCount());
            assertEquals(List.of("b", "d"), named.namedParameters());

            ParsedSql positional = ParsedSql.parse("SELECT x[?]['c', ?] FROM t");
            assertEquals("SELECT x[?]['c', ?] FROM t", positional.parameterizedSql());
            assertEquals(2, positional.parameterCount());

            ParsedSql ibatis = ParsedSql.parse("SELECT x[#{a}]['c', #{b}] FROM t");
            assertEquals("SELECT x[?]['c', ?] FROM t", ibatis.parameterizedSql());
            assertEquals(2, ibatis.parameterCount());
            assertEquals(List.of("a", "b"), ibatis.namedParameters());

            // a literal-only first group still chains
            ParsedSql literalFirst = ParsedSql.parse("SELECT x[1]['c', :d] FROM t");
            assertEquals("SELECT x[1]['c', ?] FROM t", literalFirst.parameterizedSql());
            assertEquals(List.of("d"), literalFirst.namedParameters());

            // already-working shapes are unchanged
            assertEquals(3, ParsedSql.parse("SELECT arr[?][?][?] FROM t").parameterCount());
            assertEquals(List.of("a", "b"), ParsedSql.parse("SELECT x[:a][:b] FROM t").namedParameters());

            // literal content inside a chained group is never a parameter
            ParsedSql literalOnly = ParsedSql.parse("SELECT x[1][':nope', '#{nope}', '?'] FROM t");
            assertEquals("SELECT x[1][':nope', '#{nope}', '?'] FROM t", literalOnly.parameterizedSql());
            assertEquals(0, literalOnly.parameterCount());

            // Whitespace and comments between the groups do NOT break the chain: "x[?] ['c', ?]" is the same
            // PostgreSQL expression as "x[?]['c', ?]", so both placeholders are counted and parameterCount()
            // matches the number of '?' actually emitted into parameterizedSql().
            ParsedSql spacedChain = ParsedSql.parse("SELECT x[?] ['c', ?] FROM t");
            assertEquals("SELECT x[?] ['c', ?] FROM t", spacedChain.parameterizedSql());
            assertEquals(2, spacedChain.parameterCount());
            assertEquals(2, spacedChain.parameterizedSql().chars().filter(c -> c == '?').count());

            ParsedSql spacedNamedChain = ParsedSql.parse("SELECT x[:a] ['c', :b] FROM t");
            assertEquals("SELECT x[?] ['c', ?] FROM t", spacedNamedChain.parameterizedSql());
            assertEquals(List.of("a", "b"), spacedNamedChain.namedParameters());

            // A comment between the groups behaves like whitespace.
            assertEquals(2, ParsedSql.parse("SELECT x[?] /* c */ ['c', ?] FROM t").parameterCount());

            // The chain root must be a real subscript: a bracket group after a bracket-QUOTED IDENTIFIER is a
            // SQL Server column with a bracketed alias, so it keeps the standalone reading and stays literal.
            ParsedSql bracketedAlias = ParsedSql.parse("SELECT [a] [b:c] FROM t WHERE id = :id");
            assertEquals("SELECT [a] [b:c] FROM t WHERE id = ?", bracketedAlias.parameterizedSql());
            assertEquals(List.of("id"), bracketedAlias.namedParameters());

            ParsedSql qualifiedBracketedAlias = ParsedSql.parse("SELECT t.[a] [b:c] FROM t WHERE id = :id");
            assertEquals("SELECT t.[a] [b:c] FROM t WHERE id = ?", qualifiedBracketedAlias.parameterizedSql());
            assertEquals(List.of("id"), qualifiedBracketedAlias.namedParameters());

            assertEquals("SELECT [a],[b:c] FROM t", ParsedSql.parse("SELECT [a],[b:c] FROM t").parameterizedSql());
            assertEquals("SELECT [db].[schema].[t:col] FROM x", ParsedSql.parse("SELECT [db].[schema].[t:col] FROM x").parameterizedSql());
            assertEquals("INSERT INTO [t]([a],[b]) VALUES (?, ?)", ParsedSql.parse("INSERT INTO [t]([a],[b]) VALUES (?, ?)").parameterizedSql());
            assertEquals(2, ParsedSql.parse("INSERT INTO [t]([a],[b]) VALUES (?, ?)").parameterCount());

            // the mixed-style guard sees the chained marker
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT x[?]['c', :d] FROM t"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT x[:a]['c', #{b}] FROM t"));

            // the documented bracket-identifier exceptions are untouched
            assertEquals("SELECT t.[:name] FROM t", ParsedSql.parse("SELECT t.[:name] FROM t").parameterizedSql());
            assertEquals(0, ParsedSql.parse("SELECT t.[:name] FROM t").parameterCount());
            assertEquals("SELECT [#{ids}] FROM t", ParsedSql.parse("SELECT [#{ids}] FROM t").parameterizedSql());
            assertEquals(0, ParsedSql.parse("SELECT [#{ids}] FROM t").parameterCount());
        }

        @Test
        void testParse_CommentsInsideSubscriptsDoNotCreateParameters() {
            final ParsedSql named = ParsedSql.parse("SELECT ARRAY[:first /* :ignored ? #{ignored} */, :last]");
            assertEquals("SELECT ARRAY[? /* :ignored ? #{ignored} */, ?]", named.parameterizedSql());
            assertEquals(List.of("first", "last"), named.namedParameters());
            assertEquals(2, named.parameterCount());

            final ParsedSql ibatis = ParsedSql.parse("SELECT ARRAY[#{first} /* #{ignored} :ignored ? */, #{last}]");
            assertEquals("SELECT ARRAY[? /* #{ignored} :ignored ? */, ?]", ibatis.parameterizedSql());
            assertEquals(List.of("first", "last"), ibatis.namedParameters());
            assertEquals(2, ibatis.parameterCount());

            final String positionalSql = "SELECT ARRAY[? /* ? :ignored #{ignored} */, ?]";
            final ParsedSql positional = ParsedSql.parse(positionalSql);
            assertEquals(positionalSql, positional.parameterizedSql());
            assertEquals(2, positional.parameterCount());
            assertArrayEquals(new int[] { positionalSql.indexOf('?'), positionalSql.lastIndexOf('?') }, positional.positionalParameterOffsets());

            final ParsedSql lineComment = ParsedSql.parse("SELECT ARRAY[:first -- :ignored ? #{ignored}\n, :last]");
            assertEquals("SELECT ARRAY[? -- :ignored ? #{ignored}\n, ?]", lineComment.parameterizedSql());
            assertEquals(List.of("first", "last"), lineComment.namedParameters());
            assertEquals(2, lineComment.parameterCount());

            assertEquals(List.of("id"), ParsedSql.parse("SELECT arr[1][/* :ignored ? #{ignored} */ :id]").namedParameters());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT ARRAY['/* :literal */', :id]").namedParameters());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT ARRAY['-- :literal', :id]").namedParameters());
        }

        @Test
        void testParse_CompactMarkerChainsRetainEveryOffsetInsideAndOutsideBrackets() {
            for (final String expression : List.of("?||?||?", "?-?-?", "?|?|?", "?&?&?", "?#?#?", "? || ? || ?", "?/* left */||?/* right */||?",
                    "?-- left\n||?-- right\n||?")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = grouped ? "SELECT ARRAY[" + expression + "] FROM t" : "SELECT " + expression + " FROM t";
                    final int first = sql.indexOf('?');
                    final int second = sql.indexOf('?', first + 1);
                    final int third = sql.indexOf('?', second + 1);
                    final ParsedSql parsed = ParsedSql.parse(sql);

                    assertEquals(3, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { first, second, third }, parsed.positionalParameterOffsets(), sql);
                }
            }

            for (final String binding : List.of(":tail", "#{tail}")) {
                for (final String expression : List.of("?||?||" + binding, binding + "||?||?", "?/* gap */||?||" + binding)) {
                    assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT " + expression + " FROM t"), expression);
                    assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[" + expression + "] FROM t"), expression);
                }
            }
        }

        @Test
        void testParseEscapePrefixCannotContinueADollarIdentifier() {
            // These are typed literals. Their type names end in E, which is not the E'...' prefix.
            for (final String prefix : List.of("type$E", "type\u0301e", "type\uD801\uDC00E")) {
                for (final String marker : List.of(":inner", "#{inner}", "?")) {
                    final String sql = "SELECT ARRAY[" + prefix + "'it\\'s " + marker + "', " + marker + "], ?";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(sql, parsed.parameterizedSql(), sql);
                    assertEquals(List.of(), parsed.namedParameters(), sql);
                    assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                    assertArrayEquals(new int[0], subscriptOpeningOffsets(sql), sql);
                }
            }
        }

        @Test
        void testParseIdentifierEndingInBackslashDoesNotExtendItsSubscript() {
            for (final String quote : List.of("\"", "`")) {
                final String first = "SELECT ARRAY[" + quote + "a\\" + quote + ", ";
                final String positional = first + "?], t.[?], b[?] FROM t WHERE z = ?";
                final ParsedSql parsed = ParsedSql.parse(positional);
                final int[] expected = { first.length(), positional.indexOf("b[?]") + 2, positional.lastIndexOf('?') };
                assertArrayEquals(expected, parsed.positionalParameterOffsets());
                assertArrayEquals(new int[] { positional.indexOf('['), positional.indexOf("b[?]") + 1 }, subscriptOpeningOffsets(positional));

                final String named = first + ":id], t.[:hidden], b[:x] FROM t WHERE z = :outer";
                final ParsedSql bindings = ParsedSql.parse(named);
                assertEquals(first + "?], t.[:hidden], b[?] FROM t WHERE z = ?", bindings.parameterizedSql());
                assertEquals(List.of("id", "x", "outer"), bindings.namedParameters());
            }
        }

        @Test
        void testParseSubscriptQuoteRulesKeepPropertyAndLiteralDelimiters() {
            final String sql = "SELECT \"it\\\"s :literal\", $tag$ \"x\\\", :ignored] $tag$, arr[$$]$$, :index], :id";
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals("SELECT \"it\\\"s :literal\", $tag$ \"x\\\", :ignored] $tag$, arr[$$]$$, ?], ?", parsed.parameterizedSql());
            assertEquals(List.of("index", "id"), parsed.namedParameters());
            assertArrayEquals(new int[] { sql.indexOf('[') }, subscriptOpeningOffsets(sql));

            for (final String property : List.of("#{map[\"x\\\"y\"]}", "#{ map[\"x\\\"y\"] }", "#{map[0][\"x\\\"y\"]}")) {
                final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("{" + property + " = call p(#{a})}"));
                assertTrue(error.getMessage().contains("Malformed iBatis/MyBatis parameter"));
            }
        }

        @Test
        void testParse_EscapedQuoteInsideSubscriptLiteralDoesNotEndTheLiteral() {
            // Where a literal inside a subscript ends depends on the dialect once it contains a backslash: under
            // MySQL "\'" is an escaped quote, under standard-conforming strings "'a\'" is a complete literal.
            // Committing to either reading corrupts the other dialect, so the scanners evaluate a subscript token
            // under BOTH readings and bind only when they agree; a token on which they disagree is left verbatim
            // (nothing bound, nothing counted) so the leftover marker fails loudly at the driver.
            ParsedSql ambiguous = ParsedSql.parse("SELECT ARRAY['it\\'s :literal', :id] FROM t");
            assertEquals("SELECT ARRAY['it\\'s :literal', :id] FROM t", ambiguous.parameterizedSql());
            assertEquals(List.of(), ambiguous.namedParameters());
            assertEquals(0, ambiguous.parameterCount());

            // A PostgreSQL escape string is the exception: that syntax exists only in PostgreSQL and always
            // processes backslash escapes, so both readings see the same literal and the marker next to it is
            // bound with the literal left intact.
            ParsedSql escaped = ParsedSql.parse("SELECT ARRAY[E'it\\'s :literal', :id] FROM t");
            assertEquals("SELECT ARRAY[E'it\\'s :literal', ?] FROM t", escaped.parameterizedSql());
            assertEquals(List.of("id"), escaped.namedParameters());
            assertEquals(1, escaped.parameterCount());

            // The prefix must be a standalone E: a name that merely ends with it is not an escape string, so
            // "code_E'it\'s ...'" stays ambiguous and verbatim.
            assertEquals(0, ParsedSql.parse("SELECT ARRAY[code_E'it\\'s :literal', :id] FROM t").parameterCount());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT ARRAY[e'it\\'s :literal', :id] FROM t").namedParameters());

            // Agree cases: no backslash, doubled quotes, or an escaped backslash right before the closing quote
            // (both readings: the pair is consumed / is two ordinary characters, then the quote closes).
            ParsedSql doubled = ParsedSql.parse("SELECT ARRAY['it''s :x', :id] FROM t");
            assertEquals("SELECT ARRAY['it''s :x', ?] FROM t", doubled.parameterizedSql());
            assertEquals(List.of("id"), doubled.namedParameters());
            assertEquals(1, doubled.parameterCount());

            ParsedSql trailingBackslash = ParsedSql.parse("SELECT ARRAY['a\\\\', :id] FROM t");
            assertEquals("SELECT ARRAY['a\\\\', ?] FROM t", trailingBackslash.parameterizedSql());
            assertEquals(List.of("id"), trailingBackslash.namedParameters());
            assertEquals(1, ParsedSql.parse("SELECT ARRAY['a\\\\', ?] FROM t").parameterCount());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT ARRAY['a\\\\', #{id}] FROM t").namedParameters());

            ParsedSql escapedBackslash = ParsedSql.parse("SELECT ARRAY[E'a\\\\b', ?] FROM t");
            assertEquals("SELECT ARRAY[E'a\\\\b', ?] FROM t", escapedBackslash.parameterizedSql());
            assertEquals(1, escapedBackslash.parameterCount());
            assertEquals(1, escapedBackslash.positionalParameterOffsets().length);
            assertEquals("SELECT ARRAY[E'a\\\\b', ?] FROM t".lastIndexOf('?'), escapedBackslash.positionalParameterOffsets()[0]);

            // Double-quoted and backtick-quoted identifiers escape by doubling only (never ambiguous).
            assertEquals(List.of("id"), ParsedSql.parse("SELECT ARRAY[\"a\"\"b :x\", :id] FROM t").namedParameters());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT ARRAY[`a``b :x`, :id] FROM t").namedParameters());

            // Disagree cases, one per marker kind: verbatim, count 0, no names, no positional offsets.
            ParsedSql namedDisagree = ParsedSql.parse("SELECT ARRAY['\\'' , :id] FROM t");
            assertEquals("SELECT ARRAY['\\'' , :id] FROM t", namedDisagree.parameterizedSql());
            assertEquals(List.of(), namedDisagree.namedParameters());
            assertEquals(0, namedDisagree.parameterCount());

            ParsedSql ibatisDisagree = ParsedSql.parse("SELECT ARRAY['a\\'', #{id}] FROM t");
            assertEquals("SELECT ARRAY['a\\'', #{id}] FROM t", ibatisDisagree.parameterizedSql());
            assertEquals(List.of(), ibatisDisagree.namedParameters());
            assertEquals(0, ibatisDisagree.parameterCount());

            ParsedSql positionalDisagree = ParsedSql.parse("SELECT ARRAY['a\\'', ?] FROM t");
            assertEquals("SELECT ARRAY['a\\'', ?] FROM t", positionalDisagree.parameterizedSql());
            assertEquals(0, positionalDisagree.parameterCount());
            assertEquals(0, positionalDisagree.positionalParameterOffsets().length);
            assertEquals(0, ParsedSql.parse("SELECT ARRAY['a\\'?', ?] FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT ARRAY['it\\'s ?', ?, ?] FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT ARRAY['a\\'#{x}', #{id}] FROM t").parameterCount());

            // The same shapes with an escape-string prefix: the markers inside the literal stay literal and only
            // the ones next to it are counted.
            assertEquals(1, ParsedSql.parse("SELECT ARRAY[E'a\\'?', ?] FROM t").parameterCount());
            assertEquals(2, ParsedSql.parse("SELECT ARRAY[E'it\\'s ?', ?, ?] FROM t").parameterCount());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT ARRAY[E'a\\'#{x}', #{id}] FROM t").namedParameters());

            // A disagreeing subscript next to an ordinary top-level binding: the tokenizer closes the bracket
            // group under the backslash reading, so ":id" outside it is its own token and is bound alone while
            // the ambiguous group stays verbatim.
            ParsedSql mixed = ParsedSql.parse("SELECT ARRAY['a\\'', :x] FROM t WHERE id = :id");
            assertEquals("SELECT ARRAY['a\\'', :x] FROM t WHERE id = ?", mixed.parameterizedSql());
            assertEquals(List.of("id"), mixed.namedParameters());
            assertEquals(1, mixed.parameterCount());

            // Each group of a chained subscript is judged on its own.
            ParsedSql chained = ParsedSql.parse("SELECT arr['a\\'', :x]['b', :y] FROM t");
            assertEquals("SELECT arr['a\\'', :x]['b', ?] FROM t", chained.parameterizedSql());
            assertEquals(List.of("y"), chained.namedParameters());

            // The mixed-style guard is unchanged for unambiguous tokens; an ambiguous token contributes no
            // marker to it, so the "?" it holds verbatim cannot clash with a named binding elsewhere.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY['it''s :literal', ?] FROM t WHERE id = :id"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[E'it''s :literal', ?] FROM t WHERE id = :id"));
            // An escape string is unambiguous, so the "?" next to it IS a placeholder and does clash.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[E'it\\'s :literal', ?] FROM t WHERE id = :id"));
            ParsedSql verbatimQuestionMark = ParsedSql.parse("SELECT ARRAY['it\\'s :literal', ?] FROM t WHERE id = :id");
            assertEquals("SELECT ARRAY['it\\'s :literal', ?] FROM t WHERE id = ?", verbatimQuestionMark.parameterizedSql());
            assertEquals(List.of("id"), verbatimQuestionMark.namedParameters());
            assertEquals(1, verbatimQuestionMark.parameterCount());
        }

        // Inside one bracket token the closing '}' of #{...} was searched without regard to quotes.
        @Test
        void testParse_ibatisBindingInBracketTokenCannotCloseInsideLiteral() {
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[#{a, '}'] FROM t"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[#{a, 'x'] FROM t WHERE b = #{c}"));

            // A quote after the closing brace is an ordinary literal element.
            final ParsedSql parsed = ParsedSql.parse("SELECT ARRAY[#{a}, '}'] FROM t");
            assertEquals("SELECT ARRAY[?, '}'] FROM t", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());
        }

        @Test
        void testParse_JsonExistenceOperatorIsClassifiedAlikeInsideAndOutsideBracketGroups() {
            // The tokenizer glues a bracket region into one token, which used to make the same operator read as
            // a placeholder there and collide with a named binding in the group. Both paths now apply the same
            // operand test: a '?' between two operands is the operator and is preserved, anywhere it appears.
            for (final String operator : List.of("?", "?|", "?&")) {
                final ParsedSql grouped = ParsedSql.parse("SELECT ARRAY [:payload " + operator + " 'key']");
                assertEquals("SELECT ARRAY [? " + operator + " 'key']", grouped.parameterizedSql());
                assertEquals(1, grouped.parameterCount());
                assertEquals(List.of("payload"), grouped.namedParameters());

                final ParsedSql ungrouped = ParsedSql.parse("SELECT * FROM t WHERE payload " + operator + " :key");
                assertEquals(1, ungrouped.parameterCount());
                assertEquals(List.of("key"), ungrouped.namedParameters());
            }

            // Glued and chained subscripts follow the same rule as a standalone group.
            assertEquals(1, ParsedSql.parse("SELECT payload[:key ? 'a'] FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT p[:a]['b' ? 'c'] FROM t").parameterCount());

            // A marker that opens or closes an element has no operand on one side and stays a placeholder,
            // so a named binding in the same group is still a genuine mix of styles.
            for (final String mixed : List.of("SELECT ARRAY [:id, ?]", "SELECT ARRAY [?, :id]", "SELECT ARRAY [:id ?]", "SELECT ARRAY [? :id]")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(mixed), mixed);
            }

            // Positional subscripts keep counting every placeholder they hold.
            assertEquals(2, ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY[?, ?]").parameterCount());
            assertEquals(2, ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY[?::text, ?::text]").parameterCount());

            // One group holding both: only the placeholder is counted, and its recorded offset still points at
            // that marker rather than at the operator.
            final String both = "SELECT ARRAY [?, 'a' ? 'b']";
            final ParsedSql mixedGroup = ParsedSql.parse(both);
            assertEquals(1, mixedGroup.parameterCount());
            assertEquals(both, mixedGroup.parameterizedSql());
            assertArrayEquals(new int[] { both.indexOf('?') }, mixedGroup.positionalParameterOffsets());
        }

        @Test
        void testParse_LargeCompactConcatenationRetainsEveryOffsetInsideAndOutsideBrackets() {
            // Both scans must retain all markers in a long chain; a timing assertion would depend on the machine.
            final int markerCount = 16000;
            final String expression = "?||".repeat(markerCount - 1) + "?";

            for (final boolean grouped : new boolean[] { false, true }) {
                final String prefix = grouped ? "SELECT ARRAY[" : "SELECT ";
                final String sql = prefix + expression + (grouped ? "] FROM t" : " FROM t");
                final int[] expectedOffsets = new int[markerCount];

                for (int i = 0; i < markerCount; i++) {
                    expectedOffsets[i] = prefix.length() + 3 * i;
                }

                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql, parsed.parameterizedSql());
                assertEquals(markerCount, parsed.parameterCount());
                assertArrayEquals(expectedOffsets, parsed.positionalParameterOffsets());
            }
        }

        @Test
        void testParse_LargeCompactSubscriptRetainsEveryPositionalOffset() {
            // With no spaces or commas, rescanning both sides of each '?' makes this expression quadratic.
            // Verify all offsets without a machine-dependent timing assertion.
            final int markerCount = 16000;
            final String prefix = "SELECT ARRAY[";
            final String sql = prefix + "?+".repeat(markerCount - 1) + "?]";
            final int[] expectedOffsets = new int[markerCount];

            for (int i = 0; i < markerCount; i++) {
                expectedOffsets[i] = prefix.length() + 2 * i;
            }

            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(sql, parsed.parameterizedSql());
            assertEquals(markerCount, parsed.parameterCount());
            assertArrayEquals(expectedOffsets, parsed.positionalParameterOffsets());
        }

        @Test
        void testParse_ManyMarkersInOneSubscriptToken() {
            // A subscript is emitted as a single token, so all of its markers are extracted from that one token.
            // The marker positions are therefore collected once per token instead of once per marker (which was
            // quadratic in the number of markers); this asserts the result of that scan for a token holding many.
            final int markerCount = 2000;
            final StringBuilder named = new StringBuilder("SELECT ARRAY[");
            final StringBuilder ibatis = new StringBuilder("SELECT ARRAY[");
            final List<String> expectedNames = new ArrayList<>(markerCount);

            for (int i = 0; i < markerCount; i++) {
                if (i > 0) {
                    named.append(", ");
                    ibatis.append(", ");
                }

                named.append(':').append("id").append(i);
                ibatis.append("#{id").append(i).append('}');
                expectedNames.add("id" + i);
            }

            final ParsedSql namedParsed = ParsedSql.parse(named.append("] FROM t").toString());
            assertEquals(markerCount, namedParsed.parameterCount());
            assertEquals(expectedNames, namedParsed.namedParameters());
            assertEquals(markerCount, Strings.countMatches(namedParsed.parameterizedSql(), '?'));

            final ParsedSql ibatisParsed = ParsedSql.parse(ibatis.append("] FROM t").toString());
            assertEquals(markerCount, ibatisParsed.parameterCount());
            assertEquals(expectedNames, ibatisParsed.namedParameters());
            assertEquals(markerCount, Strings.countMatches(ibatisParsed.parameterizedSql(), '?'));
        }

        @Test
        void testParse_MultiDimensionalArrayConstructorDoesNotHideLaterBindings() {
            final ParsedSql named = ParsedSql.parse("SELECT * FROM t WHERE m = ARRAY[[1,2],[3,4]] AND id = :id");
            assertEquals("SELECT * FROM t WHERE m = ARRAY[[1,2],[3,4]] AND id = ?", named.parameterizedSql());
            assertEquals(Arrays.asList("id"), named.namedParameters());

            assertEquals(Arrays.asList("id"), ParsedSql.parse("SELECT * FROM t WHERE m = ARRAY[[1,2],[3,4]] AND id = #{id}").namedParameters());

            final String positionalSql = "SELECT * FROM t WHERE m = ARRAY[[1,2],[3,4]] AND id = ?";
            final ParsedSql positional = ParsedSql.parse(positionalSql);
            assertEquals(1, positional.parameterCount());
            assertArrayEquals(new int[] { positionalSql.lastIndexOf('?') }, positional.positionalParameterOffsets());

            assertEquals(Arrays.asList("a"), ParsedSql.parse("SELECT ARRAY[[1,2],[3,:a]]").namedParameters());
            assertEquals(1, ParsedSql.parse("SELECT ARRAY[[1,2],[3,?]]").parameterCount());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE m = ARRAY[[1,2],[3,?]] AND id = :id"));
        }

        @Test
        void testParse_NamedAndIbatisMarkersInsideSubscriptWithLiteralAreBound() {
            // The tokenizer keeps "ARRAY['a', :id]" as ONE token; a quoted literal inside the subscript must not
            // make the named/iBatis scanners skip the whole token (the positional scanner already handled it).
            ParsedSql named = ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY['a', :id]");
            assertEquals("SELECT * FROM t WHERE tags @> ARRAY['a', ?]", named.parameterizedSql());
            assertEquals(1, named.parameterCount());
            assertEquals(List.of("id"), named.namedParameters());

            ParsedSql namedFirst = ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY[:id, 'a'] AND id = :id2");
            assertEquals("SELECT * FROM t WHERE tags @> ARRAY[?, 'a'] AND id = ?", namedFirst.parameterizedSql());
            assertEquals(List.of("id", "id2"), namedFirst.namedParameters());

            ParsedSql ibatis = ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY['a', #{id}]");
            assertEquals("SELECT * FROM t WHERE tags @> ARRAY['a', ?]", ibatis.parameterizedSql());
            assertEquals(List.of("id"), ibatis.namedParameters());

            // literal content inside the subscript is still not a marker
            ParsedSql literalOnly = ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY[':notparam', '#{nope}']");
            assertEquals("SELECT * FROM t WHERE tags @> ARRAY[':notparam', '#{nope}']", literalOnly.parameterizedSql());
            assertEquals(0, literalOnly.parameterCount());

            // the mixed-style guard must see the marker
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ? FROM t WHERE tags @> ARRAY['a', :id]"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE arr = ARRAY[:a, 'x'] AND id = ?"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE arr = ARRAY['x', #{a}] AND id = :b"));
        }

        @Test
        void testParse_PositionalPlaceholderInsideArraySubscriptIsCounted() {
            // The tokenizer glues "[...]" to the preceding identifier, so the "?" inside
            // "ARRAY[?]" never surfaced as its own token and was silently dropped from parameterCount(),
            // although the named forms "ARRAY[:ids]" / "ARRAY[#{ids}]" in the same position were bound.
            ParsedSql unspaced = ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY[?] AND id = ?");
            assertEquals("SELECT * FROM t WHERE tags @> ARRAY[?] AND id = ?", unspaced.parameterizedSql());
            assertEquals(2, unspaced.parameterCount());
            assertTrue(unspaced.namedParameters().isEmpty());

            ParsedSql spaced = ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY [?, ?]");
            assertEquals(2, spaced.parameterCount());

            assertEquals(2, ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY[?::text, ?::text]").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT arr[?] FROM t").parameterCount());

            // A '?' inside a quoted literal within the subscript is not a placeholder.
            assertEquals(1, ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY['a?', ?]").parameterCount());

            // Bracket-quoted identifiers that merely contain '?' are preserved.
            assertEquals(1, ParsedSql.parse("SELECT [what?] FROM t WHERE id = ?").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT [?foo] FROM t WHERE id = ?").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT t.[what?] FROM t WHERE id = ?").parameterCount());

            // A positional marker in a subscript still participates in the mixed-style guard.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY[?] AND name = :n"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE tags @> ARRAY[#{a}, ?]"));
        }

        // A split MyBatis marker after one whose property path holds a closed bracket group was rejected as unclosed.
        @Test
        void testParse_splitIbatisMarkerAfterClosedBracketGroupBinds() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE a IN (#{a[0]}#{b })");
            assertEquals("SELECT * FROM t WHERE a IN (? ?)", parsed.parameterizedSql());
            assertEquals(List.of("a[0]", "b"), parsed.namedParameters());

            parsed = ParsedSql.parse("SELECT * FROM t WHERE a IN (#{ a[0] }#{ b })");
            assertEquals("SELECT * FROM t WHERE a IN (? ?)", parsed.parameterizedSql());
            assertEquals(List.of("a[0]", "b"), parsed.namedParameters());

            assertEquals(List.of("list[0]", "list[0]"), ParsedSql.parse("SELECT #{list[0]}#{list[0]} 1 FROM t").namedParameters());

            // An opener inside a group that is still open cannot continue past it.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[x[1], #{a] FROM t WHERE b = #{c}"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[']', #{a] FROM t WHERE b = #{c}"));
        }

        @Test
        void testParse_StandaloneBracketSubscriptWithNamedParameterBinds() {
            // Whitespace before '[' makes the tokenizer emit "[:ids]" as a standalone token; the leading
            // "[:name" shape is recognized as a PostgreSQL-style subscript binding, not a bracket-quoted
            // identifier, so the named parameter is extracted instead of passing through as literal SQL.
            ParsedSql spaced = ParsedSql.parse("SELECT * FROM t WHERE arr = array [:ids]");
            assertEquals("SELECT * FROM t WHERE arr = array [?]", spaced.parameterizedSql());
            assertEquals(1, spaced.parameterCount());
            assertEquals(List.of("ids"), spaced.namedParameters());

            ParsedSql standalone = ParsedSql.parse("SELECT [:identifier] FROM users");
            assertEquals("SELECT [?] FROM users", standalone.parameterizedSql());
            assertEquals(1, standalone.parameterCount());
            assertEquals(List.of("identifier"), standalone.namedParameters());

            // Colon-style names follow identifier grammar. A digit cannot start a segment, so Oracle-style
            // ordinal markers are preserved rather than being misreported as named property bindings.
            ParsedSql ordinalSpaced = ParsedSql.parse("SELECT * FROM t WHERE a = arr [:2]");
            assertEquals("SELECT * FROM t WHERE a = arr [:2]", ordinalSpaced.parameterizedSql());
            assertEquals(0, ordinalSpaced.parameterCount());

            ParsedSql ordinalUnspaced = ParsedSql.parse("SELECT * FROM t WHERE a = arr[:2]");
            assertEquals("SELECT * FROM t WHERE a = arr[:2]", ordinalUnspaced.parameterizedSql());
            assertEquals(0, ordinalUnspaced.parameterCount());
        }

        @Test
        void testParse_StandaloneSubscriptsKeepQuotedAndCommentedMarkersLiteral() {
            final String sql = "SELECT ARRAY [?, ':literal', '#{literal}', /* :ignored #{ignored} */ ?]";
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(sql, parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, parsed.positionalParameterOffsets());

            final ParsedSql named = ParsedSql.parse("SELECT ARRAY [:id, '?', /* ? */ :other]");
            assertEquals(List.of("id", "other"), named.namedParameters());
            assertEquals(2, named.parameterCount());
            assertEquals("SELECT ARRAY [?, '?', /* ? */ ?]", named.parameterizedSql());

            final ParsedSql quoted = ParsedSql.parse("SELECT t.[?, :literal], [#{literal}], [?identifier:literal] FROM t");
            assertEquals(0, quoted.parameterCount());
            assertEquals(quoted.originalSql(), quoted.parameterizedSql());
        }

        @Test
        void testParse_StandaloneSubscriptWithInnerWhitespaceBindsNamedParameter() {
            // "[ :ids ]" binds exactly like "[ ? ]" does; the whitespace after '[' is skipped for both styles.
            ParsedSql spacedInner = ParsedSql.parse("SELECT * FROM t WHERE arr = array [ :ids ]");
            assertEquals("SELECT * FROM t WHERE arr = array [ ? ]", spacedInner.parameterizedSql());
            assertEquals(1, spacedInner.parameterCount());
            assertEquals(List.of("ids"), spacedInner.namedParameters());

            // a standalone "[#{...}]" stays a bracket-quoted identifier (pinned by
            // testParse_BracketQuotedIdentifiersDoNotCreateParameters), with or without inner whitespace
            ParsedSql ibatisSpaced = ParsedSql.parse("SELECT * FROM t WHERE arr = array [ #{ids} ]");
            assertEquals("SELECT * FROM t WHERE arr = array [ #{ids} ]", ibatisSpaced.parameterizedSql());
            assertEquals(0, ibatisSpaced.parameterCount());
        }

        @Test
        void testParse_SubscriptJsonOperandsKeepCommentsQuotesAndBindingsIntact() {
            for (final String sql : List.of("SELECT ARRAY[:payload /* ? :ignored */ ? /* right */ 'key']", "SELECT ARRAY[:payload -- ? :ignored\n ? 'key']",
                    "SELECT ARRAY[:payload ? -- ? :ignored\n 'key']", "SELECT ARRAY[:payload?'key']", "SELECT ARRAY[(:payload)::jsonb ? 'key']",
                    "SELECT ARRAY[:payload ? ('key')]")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                // A converted marker is kept apart from an adjacent operator '?' so the pair is not a pgJDBC "??" escape.
                assertEquals(sql.replace(":payload?", "? ?").replace(":payload", "?"), parsed.parameterizedSql());
                assertEquals(List.of("payload"), parsed.namedParameters(), sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);
            }

            final ParsedSql function = ParsedSql.parse("SELECT ARRAY[:payload ? lower(:key)]");
            assertEquals("SELECT ARRAY[? ? lower(?)]", function.parameterizedSql());
            assertEquals(List.of("payload", "key"), function.namedParameters());
            assertEquals(2, function.parameterCount());

            final ParsedSql ibatis = ParsedSql.parse("SELECT ARRAY[#{payload, jdbcType=OTHER} ? 'key']");
            assertEquals("SELECT ARRAY[? ? 'key']", ibatis.parameterizedSql());
            assertEquals(List.of("payload"), ibatis.namedParameters());
            assertEquals(1, ibatis.parameterCount());

            for (final String sql : List.of("SELECT ARRAY['{ \"a\": 1 }'::jsonb ? 'a']", "SELECT ARRAY[\"has spaces\" ? 'key']",
                    "SELECT ARRAY[docs[1] ? 'key']", "SELECT ARRAY[E'it\\'s a key' ? 'key']")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql, parsed.parameterizedSql());
                assertEquals(0, parsed.parameterCount(), sql);
                assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);
            }
        }

        @Test
        void testParse_SubscriptJsonOperatorsPreservePositionalOperandOffsets() {
            for (final String sql : List.of("SELECT ARRAY[doc ? ?]", "SELECT ARRAY[doc ? ?::text]", "SELECT ARRAY[payload ? ? AND(flag)]",
                    "SELECT ARRAY[(doc) ? (?)]", "SELECT ARRAY[doc ?| ARRAY[?]]", "SELECT ARRAY[doc ?& ARRAY[?]]")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql, parsed.parameterizedSql());
                assertEquals(1, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }

            for (final String sql : List.of("SELECT ARRAY[? ? ?]", "SELECT ARRAY[docs[?] ? ?]")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql, parsed.parameterizedSql());
                assertEquals(2, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }

            final String chain = "SELECT ARRAY[? ? ? ? ?]";
            final ParsedSql chained = ParsedSql.parse(chain);
            assertEquals(3, chained.parameterCount());
            assertArrayEquals(new int[] { chain.indexOf('?'), chain.indexOf('?') + 4, chain.lastIndexOf('?') }, chained.positionalParameterOffsets());

            for (final String operator : List.of("@?", "?|", "?&", "?#", "?-", "?-|", "?||")) {
                assertEquals(0, ParsedSql.parse("SELECT ARRAY[doc " + operator + " 'key']").parameterCount(), operator);
            }
        }

        @Test
        void testParse_SubscriptPlaceholdersRespectOperatorAndKeywordBoundaries() {
            for (final String sql : List.of("SELECT ARRAY[x=? AND(y=?)] FROM t", "SELECT ARRAY[x=? OR(y=?)] FROM t", "SELECT ARRAY[(x=?)+(y=?)] FROM t")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql, parsed.parameterizedSql());
                assertEquals(2, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }

            for (final String sql : List.of("SELECT ARRAY[x=? AND(y=:y)] FROM t", "SELECT ARRAY[x=? OR(y=#{y})] FROM t")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
            }
        }

        // An unclosed #{ inside a bracket group was joined with the tokens after the group, swallowing the rest of the SQL into its name.
        @Test
        void testParse_unclosedIbatisMarkerInsideBracketGroupIsRejected() {
            for (final String sql : List.of("SELECT ARRAY[#{a] FROM t WHERE b = #{c}", "SELECT ARRAY[#{a ] , #{b}", "SELECT x[#{a] FROM t WHERE b = #{c}",
                    "SELECT ARRAY[#{a] FROM t WHERE b = #{c} AND d = #{d}", "SELECT ARRAY[1, #{a] FROM t WHERE b = #{c}", "SELECT ARRAY[#{a]")) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
                assertTrue(e.getMessage().contains("missing closing '}'"), sql);
            }

            // A property path whose '}' follows its own bracket group is still one binding.
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE a = #{list[0]} AND b = #{map[k]} AND c = #{ list[1] }");
            assertEquals("SELECT * FROM t WHERE a = ? AND b = ? AND c = ?", parsed.parameterizedSql());
            assertEquals(List.of("list[0]", "map[k]", "list[1]"), parsed.namedParameters());

            parsed = ParsedSql.parse("SELECT x[1] FROM t WHERE a = #{ b }");
            assertEquals("SELECT x[1] FROM t WHERE a = ?", parsed.parameterizedSql());
            assertEquals(List.of("b"), parsed.namedParameters());
        }

        @Test
        void testSubscriptCommentsCannotExposeNamedMarkers() {
            for (final String comment : List.of("/* ] :ghost */", "/* [ ' :ghost */", "-- ] ' :ghost\n", "-- [ :ghost\r\n")) {
                final String sql = "SELECT ARRAY[1 " + comment + ", :id]";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
                assertEquals(sql.replace(":id", "?"), parsed.parameterizedSql(), sql);
                assertEquals(1, parsed.parameterCount(), sql);
            }
        }

        @Test
        void testSubscriptCommentsCannotExposePositionalOrMyBatisMarkers() {
            for (final String comment : List.of("/* ] ? #{ghost} */", "/* [ ' ? #{ghost} */", "-- ] ' ? #{ghost}\n")) {
                final String positionalSql = "SELECT ARRAY[1 " + comment + ", ?], ?";
                final ParsedSql positional = ParsedSql.parse(positionalSql);
                final int firstBinding = positionalSql.indexOf(", ?") + 2;
                assertEquals(2, positional.parameterCount(), positionalSql);
                assertArrayEquals(new int[] { firstBinding, positionalSql.lastIndexOf('?') }, positional.positionalParameterOffsets(), positionalSql);
                assertEquals(positionalSql, positional.parameterizedSql(), positionalSql);

                final String namedSql = "SELECT ARRAY[1 " + comment + ", #{id}]";
                final ParsedSql named = ParsedSql.parse(namedSql);
                assertEquals(List.of("id"), named.namedParameters(), namedSql);
                assertEquals(namedSql.replace("#{id}", "?"), named.parameterizedSql(), namedSql);
            }
        }

        @Test
        void testSubscriptOperatorsDoNotConsumeCommentOpeners() {
            for (final String sql : List.of("SELECT ARRAY[?-- ?\n, ?]", "SELECT ARRAY[?||/* ? */?]")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(2, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
            }
        }

        // CollectSubscriptPositionalParameterIndexes split "?#{" but consumed "##{" as the "##" operator,
        // leaking question marks from MyBatis metadata into positional parameter classification.
        @Test
        void testSubscriptDoubleHashBeforeMybatisMarkerKeepsMetadataOutOfPositionalClassification() {
            final ParsedSql parsed = ParsedSql.parse("SELECT ARRAY[a ##{b, x = ?}] FROM t");
            assertEquals("SELECT ARRAY[a #?] FROM t", parsed.parameterizedSql());
            assertEquals(List.of("b"), parsed.namedParameters());
            assertEquals(1, parsed.parameterCount());
            assertArrayEquals(new int[0], parsed.positionalParameterOffsets());

            final ParsedSql withOptions = ParsedSql.parse("SELECT ARRAY[a ##{b, jdbcType=VARCHAR, x=?}] FROM t");
            assertEquals("SELECT ARRAY[a #?] FROM t", withOptions.parameterizedSql());
            assertEquals(List.of("b"), withOptions.namedParameters());
            assertEquals(1, withOptions.parameterCount());

            // A genuine "##" operator before a positional '?' inside a subscript still counts the positional parameter.
            final String positionalSql = "SELECT ARRAY[a ## ?] FROM t";
            final ParsedSql positional = ParsedSql.parse(positionalSql);
            assertEquals(1, positional.parameterCount());
            assertArrayEquals(new int[] { positionalSql.indexOf('?') }, positional.positionalParameterOffsets());
        }

        @Test
        void testCommentedEscapeInsideSubscript() {
            for (final String gap : List.of(" /* gap */ ", " -- comment\n ", " /* a /* b */ c */ ")) {
                final String sql = "SELECT ARRAY[(SELECT 1 WHERE a LIKE :p ESCAPE" + gap + "'\\' AND b=:id)], :end";
                assertEquals(List.of("p", "id", "end"), ParsedSql.parse(sql).namedParameters(), sql);
                assertEquals(3, ParsedSql.parse(sql.replace(":p", "?").replace(":id", "?").replace(":end", "?")).parameterCount(), sql);
            }
        }

        @Test
        void testChainedSubscriptsKeepTheSameQuoteAndCommentBoundariesAsTheFirstGroup() {
            for (final String prefix : List.of("SELECT arr[$$]$$]", "SELECT $tag$'$tag$, arr[1]", "SELECT arr[1] /* a /* b */ ' */ ",
                    "SELECT arr[1] --keep '\n", "SELECT arr[$x$' ]$x$][1]")) {
                for (final String marker : List.of(":idx", "#{idx}")) {
                    final String sql = prefix + "[coalesce('x] :literal #{literal}', " + marker + ")]";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(List.of("idx"), parsed.namedParameters(), sql);
                    assertEquals(sql.replace(marker, "?"), parsed.parameterizedSql(), sql);
                }

                final String positional = prefix + "[coalesce('x] ?', ?)], ?";
                assertArrayEquals(new int[] { positional.indexOf("?)]"), positional.lastIndexOf('?') },
                        ParsedSql.parse(positional).positionalParameterOffsets(), positional);
            }

            // A real token between the groups ends the chain. The bracketed alias is opaque.
            assertEquals(List.of("id"), ParsedSql.parse("SELECT arr[$$]$$] AS [a :ignored], :id").namedParameters());
        }

        @Test
        void testNestedSubscriptCommentsPreserveOnlyLiveBindings() {
            final String comment = "/* outer /* inner */ ] [ ? :fake #{fake} */";
            final String sql = "SELECT arr[1 " + comment + " + :idx][2] FROM t";
            final ParsedSql named = ParsedSql.parse(sql);
            assertEquals(List.of("idx"), named.namedParameters());
            assertEquals(sql.replace(":idx", "?"), named.parameterizedSql());
            assertArrayEquals(new int[] { sql.indexOf('['), sql.indexOf("[2]") }, subscriptOpeningOffsets(sql));
            final String positional = sql.replace(":idx", "?");
            assertArrayEquals(new int[] { positional.lastIndexOf('?') }, ParsedSql.parse(positional).positionalParameterOffsets());
        }

        @Test
        void testSubscriptGlueQuotedTokensAndJsonQuestionClassifierEdgeCases() {
            // Colon-separated JSON entries, array slices and ':=' assignments precede placeholders rather than JSON '?' operators,
            // while cast suffixes ('::jsonb') still precede JSON '?' operators.
            assertEquals(1, ParsedSql.parse("SELECT JSON_OBJECT('k': ?-1)").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT JSON_OBJECT('k' : ?-1)").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT arr[1: ?-1] FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT x := ?-1").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT '{\"a\":1}'::jsonb ? 'a'").parameterCount());

            // Non-identifier punctuation before '[' (":[col]", "::[fn]") stays a bracket-quoted identifier, while glued markers
            // before a trailing quote (":id\"alias\"", "#{id}\"alias\"") still extract the parameter.
            final ParsedSql colonBracket = ParsedSql.parse("SELECT ::[what?] FROM t");
            assertEquals(0, colonBracket.parameterCount());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT :id\"alias\", #{name}\"label\" FROM t"));
            assertEquals(List.of("id"), ParsedSql.parse("SELECT :id\"alias\" FROM t").namedParameters());
            assertEquals("SELECT ?\"alias\" FROM t", ParsedSql.parse("SELECT :id\"alias\" FROM t").parameterizedSql());
            assertEquals(List.of("name"), ParsedSql.parse("SELECT #{name}\"label\" FROM t").namedParameters());
            assertEquals("SELECT ?\"label\" FROM t", ParsedSql.parse("SELECT #{name}\"label\" FROM t").parameterizedSql());

            // Subscript classifier consults outer named markers and rejoins prefixed string literals inside '[...]'.
            final ParsedSql outerNamed = ParsedSql.parse("SELECT arr[(SELECT skip ? x)] FROM t WHERE id = :id");
            assertEquals(List.of("id"), outerNamed.namedParameters());
            assertEquals(1, outerNamed.parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT arr[(SELECT skip ? E'key')] FROM t").parameterCount());

            // MySQL XOR acts as a boolean operator boundary for '?' classification.
            assertEquals(1, ParsedSql.parse("SELECT 1 FROM t WHERE a = 1 XOR ? IS NOT NULL").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT 1 FROM t WHERE ? XOR a = 1").parameterCount());
            assertEquals(2, ParsedSql.parse("SELECT 1 FROM t WHERE ? XOR ?").parameterCount());
        }

        @Test
        void testAmbiguousSubscriptsUseTheSameOuterMarkerContext() {
            final String sql = "SELECT arr[(SELECT skip ? x FROM u)], b[(SELECT skip ? id FROM v)] FROM t";
            assertOffsets(sql, sql.indexOf('?'), sql.lastIndexOf('?'));

            // A later named marker disambiguates both earlier question marks as JSON operators.
            for (final String marker : List.of(":idx", "#{idx}", "#{ idx }")) {
                final ParsedSql parsed = ParsedSql.parse(sql + " WHERE id = " + marker);
                assertEquals(List.of("idx"), parsed.namedParameters());
                assertEquals(1, parsed.parameterCount());
                assertEquals(sql + " WHERE id = ?", parsed.parameterizedSql());
            }
        }

        @Test
        void testPositionalSubscriptAfterMyBatisMarkerDependsOnWhetherMarkerBinds() {
            // Split/closed MyBatis markers with trailing glued positional subscript reject mixed parameter styles (not silently dropped).
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT #{ a }[?] FROM t"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT #{a:VARCHAR[1]}[?] FROM t"));
            // Blank MyBatis marker "#{ }" is literal text, so trailing glued "[?]" is a real positional placeholder.
            final ParsedSql blankMarkerSubscript = ParsedSql.parse("SELECT #{ }[?] FROM t");
            assertEquals(1, blankMarkerSubscript.parameterCount());
        }

        @Test
        void testQualifiedAndCastBracketIdentifiersAfterBindingsRemainOpaque() {
            // Qualified/cast bracket-quoted identifiers glued after MyBatis markers remain opaque literals.
            final ParsedSql qualifiedBracket = ParsedSql.parse("SELECT #{key}.[a #{b}] FROM t");
            assertEquals("SELECT ?.[a #{b}] FROM t", qualifiedBracket.parameterizedSql());
            assertEquals(List.of("key"), qualifiedBracket.namedParameters());

            final ParsedSql castBracket = ParsedSql.parse("SELECT #{key}::[a #{b}] FROM t");
            assertEquals("SELECT ?::[a #{b}] FROM t", castBracket.parameterizedSql());
            assertEquals(List.of("key"), castBracket.namedParameters());

            final ParsedSql splitQualifiedBracket = ParsedSql.parse("SELECT #{ key }.[a :b] FROM t");
            assertEquals("SELECT ?.[a :b] FROM t", splitQualifiedBracket.parameterizedSql());
            assertEquals(List.of("key"), splitQualifiedBracket.namedParameters());
        }

        @Test
        void testIncompleteSubscriptPreservesMarkerText() {
            // An incomplete comma-separated subscript falls through to the general classifier.
            final ParsedSql openSubscript = ParsedSql.parse("SELECT ARRAY[?, FROM t");
            assertTrue(openSubscript.parameterizedSql().contains("ARRAY[?,"), openSubscript.parameterizedSql());
        }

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
        void testSubscriptExplicitOperatorLeavesRightHandBinding() {
            for (final String sql : List.of("SELECT ARRAY[doc OPERATOR(pg_catalog.?) ?]", "SELECT ARRAY[doc OPERATOR(??) ?]")) {
                assertBindings(sql, sql.lastIndexOf('?'));
            }
        }

        @Test
        void testSubscriptParsingCoverageEdgeCases() {
            final ParsedSql unmatchedClose = ParsedSql.parse("SELECT a], arr[1] FROM t");
            assertEquals(0, unmatchedClose.parameterCount());
            assertEquals("SELECT a], arr[1] FROM t", unmatchedClose.parameterizedSql());

            final String earlyClose = "SELECT ARRAY[?) ? 'k'] FROM t";
            assertBindings(earlyClose, earlyClose.indexOf('?'));

            final String multiSub = "SELECT arr[?], #{ }[?] FROM t";
            assertBindings(multiSub, multiSub.indexOf('?'), multiSub.lastIndexOf('?'));

            final ParsedSql afterBlank = ParsedSql.parse("SELECT ARRAY[#{ }?x] FROM t");
            assertEquals(0, afterBlank.parameterCount());
            assertEquals("SELECT ARRAY[#{ }?x] FROM t", afterBlank.parameterizedSql());

            assertEquals(0, ParsedSql.parse("SELECT arr[1] [").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT arr[1] [unclosed").parameterCount());

            final ParsedSql namedBeforeBracket = ParsedSql.parse("SELECT :a\\[b] FROM t");
            assertEquals("SELECT ?\\[b] FROM t", namedBeforeBracket.parameterizedSql());
            assertEquals(List.of("a"), namedBeforeBracket.namedParameters());

            final ParsedSql ibatisBeforeBracket = ParsedSql.parse("SELECT #{a}\\[b] FROM t");
            assertEquals("SELECT ?\\[b] FROM t", ibatisBeforeBracket.parameterizedSql());
            assertEquals(List.of("a"), ibatisBeforeBracket.namedParameters());

            assertEquals(0, ParsedSql.parse("SELECT :a\\[#{b}] FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT :a\\[:b] FROM t").parameterCount());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT #{a.[b] FROM t"));

            assertEquals(List.of("x"), ParsedSql.parse("SELECT ARRAY[a # b, #{x}] FROM t").namedParameters());
            assertEquals(List.of("x"), ParsedSql.parse("SELECT ARRAY['#{lit}', a # b], #{x} FROM t").namedParameters());
            assertEquals(List.of("x"), ParsedSql.parse("SELECT ARRAY[a # b, :x] FROM t").namedParameters());
            assertEquals(List.of("b"), ParsedSql.parse("SELECT ARRAY[#{ }, :b] FROM t").namedParameters());

            for (final String sql : List.of("SELECT ARRAY[4 / 2, ?] FROM t", "SELECT ARRAY[1 -- c\r, ?] FROM t", "SELECT [?", "SELECT ARRAY[[?]] FROM t",
                    "SELECT ARRAY[a # b, ?] FROM t", "SELECT ARRAY[a$b, ?] FROM t", "SELECT ARRAY[?, a#", "SELECT ARRAY[?, 1 -- eof")) {
                assertBindings(sql, sql.indexOf('?'));
            }
            assertEquals(0, ParsedSql.parse("SELECT [:").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT [\u2003").parameterCount());
            assertEquals(List.of("a"), ParsedSql.parse("SELECT ARRAY[#{a}#").namedParameters());
            assertEquals(List.of("a"), ParsedSql.parse("SELECT ARRAY[:a, b#").namedParameters());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[?, #{a] FROM t"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[#{a#"));

            // Both escape readings agree on the '?' position, but disagree on whether it is a JSON operator or placeholder.
            assertEquals(0, ParsedSql.parse("SELECT ARRAY['a\\' /* ' OR */ ? 'k'] FROM t").parameterCount());

            for (final String sql : List.of("SELECT ARRAY[(SELECT skip ? u & x FROM t)]", "SELECT ARRAY[(SELECT skip ? u)]",
                    "SELECT ARRAY[(SELECT skip ? u& 'k' FROM t)]", "SELECT skip ? U &", "SELECT ARRAY[(SELECT skip ? 1'k' FROM t)]",
                    "SELECT ARRAY[(SELECT skip ? E 'k' FROM t)]", "SELECT skip ? x, t.[:id] FROM t", "SELECT skip ? x, t. [:id] FROM t")) {
                assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }
    }

    @Nested
    class MyBatisParameters {

        @Test
        void testParse_SimpleIbatisInsertProducesPlaceholders() {
            ParsedSql parsed = ParsedSql.parse("INSERT INTO t (id) VALUES (#{id})");
            assertEquals("INSERT INTO t (id) VALUES (?)", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals("id", parsed.namedParameters().get(0));
        }

        @Test
        void testParse_validIbatisParameter_stillWorks() {
            // Ensure the fix doesn't break valid iBatis parameters
            ParsedSql parsed = ParsedSql.parse("INSERT INTO t (a, b) VALUES (#{id}, #{name})");
            assertEquals("INSERT INTO t (a, b) VALUES (?, ?)", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals("id", parsed.namedParameters().get(0));
            assertEquals("name", parsed.namedParameters().get(1));
        }

        @Test
        void testParse_validIbatisParameterWithOptions_stillWorks() {
            // Ensure the fix doesn't break valid iBatis parameters with options like jdbcType
            ParsedSql parsed = ParsedSql.parse("INSERT INTO t (a) VALUES (#{id,jdbcType=INTEGER})");
            assertEquals("INSERT INTO t (a) VALUES (?)", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals("id", parsed.namedParameters().get(0));
        }

        @Test
        void testParse_WithIBatisParameter() {
            ParsedSql parsed = ParsedSql.parse("INSERT INTO users (name, email) VALUES (#{name}, #{email})");
            assertEquals("INSERT INTO users (name, email) VALUES (?, ?)", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(2, parsed.namedParameters().size());
            assertEquals("name", parsed.namedParameters().get(0));
            assertEquals("email", parsed.namedParameters().get(1));
        }

        @Test
        void testParse_WithIBatisParameterOptions() {
            ParsedSql parsed = ParsedSql.parse("INSERT INTO users (id) VALUES (#{id,jdbcType=INTEGER})");
            assertEquals("INSERT INTO users (id) VALUES (?)", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals(1, parsed.namedParameters().size());
            assertEquals("id", parsed.namedParameters().get(0));
        }

        @Test
        void testParse_withIBatisStyleParameters() {
            String sql = "INSERT INTO users (name, email) VALUES (#{userName}, #{userEmail})";
            ParsedSql parsed = ParsedSql.parse(sql);

            assertNotNull(parsed);
            assertEquals("INSERT INTO users (name, email) VALUES (#{userName}, #{userEmail})", parsed.originalSql());
            assertEquals("INSERT INTO users (name, email) VALUES (?, ?)", parsed.parameterizedSql());

            List<String> namedParams = parsed.namedParameters();
            assertEquals(2, namedParams.size());
            assertEquals("userName", namedParams.get(0));
            assertEquals("userEmail", namedParams.get(1));
            assertEquals(2, parsed.parameterCount());
        }

        @Test
        void testParse_IbatisNamedParameterWithSuffix() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = #{id}::int");
            assertEquals("SELECT * FROM users WHERE id = ?::int", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals("id", parsed.namedParameters().get(0));
        }

        // MyBatis ends the property name at ':' (the oldJdbcType shorthand) as well as ',', so #{id:BIGINT} binds "id".
        @Test
        void testParse_ibatisJdbcTypeShorthandEndsParameterName() {
            final ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE id = #{id:BIGINT} AND name = #{name:VARCHAR,javaType=String}");
            assertEquals("SELECT * FROM t WHERE id = ? AND name = ?", parsed.parameterizedSql());
            assertEquals(List.of("id", "name"), parsed.namedParameters());
            assertEquals(2, parsed.parameterCount());

            assertEquals(List.of("id"), ParsedSql.parse("SELECT * FROM t WHERE id = #{ id : BIGINT }").namedParameters());
            assertEquals(List.of("user.id"), ParsedSql.parse("SELECT * FROM t WHERE id = #{user.id:NUMERIC, mode=IN}").namedParameters());
        }

        @Test
        void testParse_IbatisParameterWithLeadingWhitespaceOnly_binds() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = #{ id}");
            assertEquals("SELECT * FROM users WHERE id = ?", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals(Arrays.asList("id"), parsed.namedParameters());
        }

        // Whitespace after the opener makes the tokenizer emit "#{" as a separate token.
        @Test
        void testParse_IbatisParameterWithWhitespaceAfterOpener_binds() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = #{ id }");
            assertEquals("SELECT * FROM users WHERE id = ?", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals(Arrays.asList("id"), parsed.namedParameters());
        }

        @Test
        void testParse_LimitOffsetPaddedIbatisMarkers_bindBoth() {
            // Limit.toString() renders "LIMIT #{ maxRows } OFFSET #{ startRow }" — both padded
            // markers must bind instead of surviving as literal SQL text.
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM t LIMIT #{ maxRows } OFFSET #{ startRow }");
            assertEquals("SELECT * FROM t LIMIT ? OFFSET ?", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(Arrays.asList("maxRows", "startRow"), parsed.namedParameters());
        }

        @Test
        void testParse_RepeatedMybatisBindingsKeepNamesAndAttributesSeparate() {
            final String sql = "SELECT " + "#{ id, jdbcType=BIGINT },#{ name:VARCHAR },".repeat(20) + "#{id}";
            final ParsedSql parsed = ParsedSql.parse(sql, null);
            final List<String> expected = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                expected.add("id");
                expected.add("name");
            }
            expected.add("id");

            assertEquals("SELECT " + "?,".repeat(40) + "?", parsed.parameterizedSql());
            assertEquals(expected, parsed.namedParameters());
            assertEquals(41, parsed.parameterCount());
            assertSame(parsed.namedParameters().get(0), parsed.namedParameters().get(40));
            assertSame(parsed.namedParameters().get(1), parsed.namedParameters().get(39));
            assertThrows(UnsupportedOperationException.class, () -> parsed.namedParameters().set(0, "changed"));
        }

        @Test
        void testParse_IbatisMarkersSeparatedByLiteralText_extractsAllParameters() {
            ParsedSql parsed = ParsedSql.parse("SELECT pre#{a}mid#{b}post FROM dual");
            assertEquals("SELECT pre?mid?post FROM dual", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(Arrays.asList("a", "b"), parsed.namedParameters());
        }

        // A balanced quote inside a MyBatis marker (map-key access, a literal attribute) was rejected as an unclosed marker.
        @Test
        void testParse_ibatisMarkerWithBalancedQuotesBinds() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE x = #{map['k']}");
            assertEquals("SELECT * FROM t WHERE x = ?", parsed.parameterizedSql());
            assertEquals(List.of("map['k']"), parsed.namedParameters());

            assertEquals(List.of("map[\"k\"]"), ParsedSql.parse("SELECT * FROM t WHERE x = #{map[\"k\"]}").namedParameters());
            assertEquals(List.of("map['k']"), ParsedSql.parse("SELECT * FROM t WHERE x = #{map['k'], jdbcType=VARCHAR}").namedParameters());
            assertEquals(List.of("p['a']", "p['id']"), ParsedSql.parse("UPDATE t SET a = #{p['a']} WHERE id = #{p['id']}").namedParameters());
            assertEquals(List.of("row['col']"), ParsedSql.parse("INSERT INTO t (a) VALUES (#{row['col']})").namedParameters());
            assertEquals(List.of("ids[0]", "ids['1']"), ParsedSql.parse("SELECT * FROM t WHERE x IN (#{ids[0]}, #{ids['1']})").namedParameters());
            assertEquals(List.of("\"a\""), ParsedSql.parse("SELECT ARRAY[#{\"a\"}] FROM t").namedParameters());

            parsed = ParsedSql.parse("SELECT * FROM t WHERE x = ARRAY[#{a, 'x'}]");
            assertEquals("SELECT * FROM t WHERE x = ARRAY[?]", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());

            // A '}' inside a literal still cannot close the marker, and a quote left open is rejected.
            for (final String sql : List.of("SELECT ARRAY[#{a, '}'] FROM t", "SELECT ARRAY[#{a, 'x'] FROM t WHERE b = #{c}", "SELECT ARRAY[#{a, '}' FROM t",
                    "SELECT * FROM t WHERE c = #{ x AND d = '}'")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
            }

            // Comments inside a marker in a bracket group are skipped, quotes and braces in them included.
            parsed = ParsedSql.parse("SELECT ARRAY[#{a, jdbcType=VARCHAR /* it's } */}] FROM t");
            assertEquals("SELECT ARRAY[?] FROM t", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());
            parsed = ParsedSql.parse("SELECT ARRAY[#{a, jdbcType=VARCHAR -- it's\n}] FROM t");
            assertEquals("SELECT ARRAY[?] FROM t", parsed.parameterizedSql());
            assertEquals(List.of("a"), parsed.namedParameters());
        }

        // A balanced quote in a split MyBatis marker (#{ map['k'] }) was rejected although the glued #{map['k']} binds.
        @Test
        void testParse_splitIbatisMarkerWithBalancedQuotesBinds() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE a = #{ map['k'] }");
            assertEquals("SELECT * FROM t WHERE a = ?", parsed.parameterizedSql());
            assertEquals(List.of("map['k']"), parsed.namedParameters());

            parsed = ParsedSql.parse("SELECT * FROM t WHERE a = #{ map['k'], jdbcType=VARCHAR } AND b = #{ b }");
            assertEquals("SELECT * FROM t WHERE a = ? AND b = ?", parsed.parameterizedSql());
            assertEquals(List.of("map['k']", "b"), parsed.namedParameters());

            // A '}' inside a literal still cannot close the marker, and a new "#{" before the '}' means it was never closed.
            for (final String sql : List.of("SELECT * FROM t WHERE c = #{ x AND d = '}'", "SELECT * FROM t WHERE c = #{ x AND d = 'a}b' AND e = #{y}",
                    "SELECT * FROM t WHERE c = #{x AND d = 'a}b' AND e = #{ y }", "SELECT * FROM t WHERE c = #{ x AND d = 1 AND e = #{y}",
                    "SELECT * FROM t WHERE c = #{a#{b}", "SELECT * FROM t WHERE c = #{ 'x' }", "SELECT * FROM t WHERE c = #{ \"x\" }",
                    "UPDATE t SET a = #{ '\n' x #{ map['k'] }#{a, '}'}")) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
                assertTrue(e.getMessage().contains("missing closing '}'"), sql);
            }
        }

        // When SqlParser produces a single token containing multiple "#{...}" iBatis
        // markers (e.g. "#{a}#{b}" with no separator between), the previous code extracted only
        // the first marker and silently embedded later "#{...}" markers into the parameterized
        // SQL as literal text, losing those parameter bindings entirely.
        @Test
        void testParse_AdjacentIbatisTokens_extractsAllParameters() {
            ParsedSql parsed = ParsedSql.parse("SELECT #{a}#{b} FROM dual");
            assertEquals("SELECT ? ? FROM dual", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals("a", parsed.namedParameters().get(0));
            assertEquals("b", parsed.namedParameters().get(1));
        }

        @Test
        void testParse_ThreeAdjacentIbatisTokens_extractsAllParameters() {
            ParsedSql parsed = ParsedSql.parse("SELECT #{a}#{b}#{c} FROM dual");
            assertEquals("SELECT ? ? ? FROM dual", parsed.parameterizedSql());
            assertEquals(3, parsed.parameterCount());
            assertEquals("a", parsed.namedParameters().get(0));
            assertEquals("b", parsed.namedParameters().get(1));
            assertEquals("c", parsed.namedParameters().get(2));
        }

        @Test
        void testParse_AdjacentIbatisTokenAfterValid_doesNotInfiniteLoop() {
            // Make sure the empty / literal "#{}" doesn't cause an infinite loop after a valid one.
            ParsedSql parsed = ParsedSql.parse("SELECT #{a}#{} FROM dual");
            assertEquals("SELECT ?#{} FROM dual", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals("a", parsed.namedParameters().get(0));
        }

        @Test
        void testParse_BlankIbatisTokenBetweenValid_extractsAllParameters() {
            // "#{a}#{ }#{b}" : the blank/empty marker in the middle must not abort extraction
            // of the trailing "#{b}" parameter.
            ParsedSql parsed = ParsedSql.parse("SELECT #{a}#{ }#{b} FROM dual");
            assertEquals("SELECT ?#{ }? FROM dual", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(2, parsed.namedParameters().size());
            assertEquals("a", parsed.namedParameters().get(0));
            assertEquals("b", parsed.namedParameters().get(1));
        }

        @Test
        void testParse_BlankIbatisTokenRemainsLiteral() {
            ParsedSql parsed = ParsedSql.parse("SELECT #{   } FROM dual");

            assertEquals("SELECT #{ } FROM dual", parsed.parameterizedSql());
            assertEquals(0, parsed.parameterCount());
            assertTrue(parsed.namedParameters().isEmpty());
        }

        @Test
        void testParse_EmptyIbatisTokenBeforeValid_extractsTrailingParameter() {
            // A literal "#{}" followed by a real "#{a}" marker inside the SAME token
            // (e.g. "#{}#{a}") previously broke out of the marker loop and silently embedded
            // "#{a}" as literal text, losing the parameter binding entirely.
            ParsedSql parsed = ParsedSql.parse("SELECT #{}#{a} FROM dual");
            assertEquals("SELECT #{}? FROM dual", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals(1, parsed.namedParameters().size());
            assertEquals("a", parsed.namedParameters().get(0));
        }

        @Test
        void testParse_EmptyIbatisTokenRemainsLiteral() {
            ParsedSql parsed = ParsedSql.parse("SELECT #{} FROM dual");

            assertEquals("SELECT #{} FROM dual", parsed.parameterizedSql());
            assertEquals(0, parsed.parameterCount());
            assertTrue(parsed.namedParameters().isEmpty());
        }

        @Test
        void testParse_IbatisMetadataRangesPreserveWhitespaceAndBlankBodyRules() {
            final String[][] bindings = { { "#{\u2003id\u2003}", "id" }, { "#{\u2003id\u2003,jdbcType=VARCHAR}", "id" } };
            for (final String[] binding : bindings) {
                final ParsedSql whole = ParsedSql.parse("SELECT " + binding[0], null);
                assertEquals("SELECT ?", whole.parameterizedSql());
                assertEquals(List.of(binding[1]), whole.namedParameters());

                final ParsedSql embedded = ParsedSql.parse("SELECT ARRAY[" + binding[0] + "]", null);
                assertEquals("SELECT ARRAY[?]", embedded.parameterizedSql());
                assertEquals(List.of(binding[1]), embedded.namedParameters());
            }

            for (final String blank : List.of("#{}", "#{ }", "#{\u2003}")) {
                final ParsedSql parsed = ParsedSql.parse("SELECT " + blank + "#{id}", null);
                assertEquals("SELECT " + blank + "?", parsed.parameterizedSql());
                assertEquals(List.of("id"), parsed.namedParameters());
            }
            // A NUL in either an undelimited or delimited MyBatis parameter name is rejected consistently.
            for (final String malformed : List.of("#{\u2003:VARCHAR}", "#{\u0000,jdbcType=VARCHAR}", "#{\u0000id\u0000}",
                    "#{\u0000id\u0000,jdbcType=VARCHAR}")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT " + malformed, null));
            }
        }

        @Test
        void testParse_IbatisParameterTokenAssemblyStopsAtFirstClosingBrace() {
            // Verifies the loop stops at the FIRST '}', not the last character being '}'
            ParsedSql parsed = ParsedSql.parse("INSERT INTO t VALUES (#{a},#{b})");
            assertEquals(2, parsed.parameterCount(), "Two iBatis parameters should be detected");
            assertEquals("a", parsed.namedParameters().get(0));
            assertEquals("b", parsed.namedParameters().get(1));
        }

        @Test
        void testParse_LiteralBearingAndWholeMybatisTokensDiscardLargeMetadata() {
            final String metadata = "x".repeat(65_536);
            final ParsedSql whole = ParsedSql.parse("SELECT #{id,typeHandler=" + metadata + "}", null);
            assertEquals("SELECT ?", whole.parameterizedSql());
            assertEquals(List.of("id"), whole.namedParameters());

            final String literal = "y".repeat(32_768);
            final ParsedSql embedded = ParsedSql.parse("SELECT ARRAY['" + literal + "',#{ id,typeHandler=" + metadata + "}]", null);
            assertEquals("SELECT ARRAY['" + literal + "',?]", embedded.parameterizedSql());
            assertEquals(List.of("id"), embedded.namedParameters());

            final ParsedSql joined = ParsedSql.parse("SELECT prefix#{ id,typeHandler=" + metadata + " }suffix#{next}", null);
            assertEquals("SELECT prefix?suffix?", joined.parameterizedSql());
            assertEquals(List.of("id", "next"), joined.namedParameters());

            final ParsedSql adjacent = ParsedSql.parse("SELECT #{}#{ id,typeHandler=" + metadata + " }#{next}", null);
            assertEquals("SELECT #{}? ?", adjacent.parameterizedSql());
            assertEquals(List.of("id", "next"), adjacent.namedParameters());
        }

        @Test
        void testParse_IbatisMarkerInsideQuotedToken_remainsLiteral() {
            ParsedSql parsed = ParsedSql.parse("SELECT '#{ignored}', pre#{actual}post FROM dual");
            assertEquals("SELECT '#{ignored}', pre?post FROM dual", parsed.parameterizedSql());
            assertEquals(1, parsed.parameterCount());
            assertEquals(Arrays.asList("actual"), parsed.namedParameters());
        }

        @Test
        void testParse_EscapedMyBatisProbeInQuotedTextKeepsOperatorGapsAndSourceOffsets() {
            // The cheap SQL-text probe can fire on a literal or comment. It must not then reinterpret
            // separated operators as escapes, or move a real placeholder's offset after comments disappear.
            for (final String gap : List.of(" ", "/* gap */", "/* first *//* second */", " -- gap\n")) {
                final String sql = "SELECT doc ?" + gap + "?, '??#{literal}' FROM t /* ??#{comment} */";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertTrue(parsed.namedParameters().isEmpty(), sql);
                assertArrayEquals(new int[] { sql.indexOf("?, '") }, parsed.positionalParameterOffsets(), sql);
            }
        }

        @Test
        void testParse_JdbcEscapedMyBatisBoundaryDoesNotHideOtherTokens() {
            // Odd-length runs retain a real JDBC marker after the escaped pairs.
            for (final String expression : List.of("doc ???#{key}", "doc @???#{path}", "doc ?????#{key}", "doc @?????#{path}")) {
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT " + expression));
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[" + expression + "]"));
            }

            final String sql = "SELECT left_line ??# right_line, '??#{literal}', ? /* ??#{comment} */";
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(1, parsed.parameterCount());
            assertTrue(parsed.namedParameters().isEmpty());
            assertEquals(sql.substring(0, sql.indexOf(" /*")), parsed.parameterizedSql());
            assertArrayEquals(new int[] { sql.indexOf(", ?") + 2 }, parsed.positionalParameterOffsets());
        }

        @Test
        void testParse_JdbcEscapesPreserveAdjacentMyBatisBindings() {
            for (final String operator : List.of("??", "@??", "??|", "??&")) {
                for (final String binding : List.of("#{key}", "#{ key, jdbcType=OTHER }")) {
                    for (final boolean grouped : new boolean[] { false, true }) {
                        final String expression = "doc " + operator + binding;
                        final String sql = "SELECT " + (grouped ? "ARRAY[" + expression + "]" : expression) + " FROM t";
                        final ParsedSql parsed = ParsedSql.parse(sql);

                        assertEquals(1, parsed.parameterCount(), sql);
                        assertEquals(List.of("key"), parsed.namedParameters(), sql);
                        assertEquals(sql.replace(binding, "?"), parsed.parameterizedSql(), sql);
                        assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);
                        assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql + " WHERE id = ?"), sql);
                        assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql + " WHERE id = :id"), sql);
                    }
                }
            }

            for (final int questionMarks : new int[] { 4, 6 }) {
                final String sql = "SELECT doc " + "?".repeat(questionMarks) + "#{key}";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertEquals(List.of("key"), parsed.namedParameters(), sql);
                assertEquals(sql.replace("#{key}", "?"), parsed.parameterizedSql(), sql);
                assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);
            }

            final ParsedSql repeated = ParsedSql.parse("SELECT doc ??#{key} OR other @??#{path}");
            assertEquals(2, repeated.parameterCount());
            assertEquals(List.of("key", "path"), repeated.namedParameters());
            assertEquals("SELECT doc ??? OR other @???", repeated.parameterizedSql());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT doc ??#{key"));
        }

        @Test
        void testParse_JdbcEscapesPreserveSplitMyBatisMetadataAndQuotedCasts() {
            // Restoring the opener must happen before operand classification: option text is opaque,
            // even when it contains question marks or unbalanced parentheses. A quoted cast suffix
            // must not make the restored binding look like a quoted SQL token.
            for (final String binding : List.of("#{ key, typeHandler=handler(?) }", "#{ key, typeHandler=handler( }", "#{ key, typeHandler=handler) }")) {
                for (final String operator : List.of("??", "@??")) {
                    final String type = operator.equals("??") ? "text" : "jsonpath";
                    for (final String cast : List.of("", "::\"" + type + "\"", " :: \"" + type + "\"")) {
                        for (final boolean grouped : new boolean[] { false, true }) {
                            final String expression = "doc " + operator + binding + cast;
                            final String sql = "SELECT " + (grouped ? "ARRAY[" + expression + "]" : expression) + " FROM t WHERE id = #{id}";
                            final ParsedSql parsed = ParsedSql.parse(sql);

                            assertEquals(2, parsed.parameterCount(), sql);
                            assertEquals(List.of("key", "id"), parsed.namedParameters(), sql);
                            assertEquals(sql.replace(binding, "?").replace("#{id}", "?"), parsed.parameterizedSql(), sql);
                            assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);
                        }
                    }
                }
            }
        }

        // The "##" operator token swallowed the '#' of a following MyBatis opener ("##{mask}" -> "##" + "{mask}"),
        // so the marker was neither bound nor counted outside brackets (inside ARRAY[...] it was) and mixed styles went unnoticed.
        @Test
        void testParse_MyBatisOpenerAfterHashSeparatorIsRestored() {
            final ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE flags ##{mask} = 0");
            assertEquals("SELECT * FROM t WHERE flags #? = 0", parsed.parameterizedSql());
            assertEquals(List.of("mask"), parsed.namedParameters());
            assertEquals(1, parsed.parameterCount());
            assertEquals("SELECT ARRAY[flags #?] FROM t", ParsedSql.parse("SELECT ARRAY[flags ##{mask}] FROM t").parameterizedSql());

            final ParsedSql two = ParsedSql.parse("SELECT #{a}##{b}");
            assertEquals("SELECT ?#?", two.parameterizedSql());
            assertEquals(List.of("a", "b"), two.namedParameters());

            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = ? AND flags ##{mask} = 0"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = :a##{ b }"));
        }

        // A split "#" token from "##{" matched an earlier "#" line comment in locateToken, misaligning offsets.
        @Test
        void testSplitHashFromDoubleHashMybatisDoesNotMatchEarlierHashComment() {
            final String positionalSql = "SELECT a # x AND b = 1\n##{} AND b = ?";
            final ParsedSql positional = ParsedSql.parse(positionalSql);
            assertEquals(1, positional.parameterCount());
            assertArrayEquals(new int[] { positionalSql.lastIndexOf('?') }, positional.positionalParameterOffsets());

            final String namedSql = "SELECT a # x AND b = 1\n##{id}\nAND b = 1";
            final ParsedSql named = ParsedSql.parse(namedSql);
            assertEquals(1, named.parameterCount());
            assertEquals(List.of("id"), named.namedParameters());
            // The '#' line after SQL is kept as written (PostgreSQL reads '#' as XOR).
            assertEquals("SELECT a # x AND b = 1\n#?\nAND b = 1", named.parameterizedSql());
            // A marker on that line would be bound under one reading only.
            assertAmbiguousHashLine("SELECT a # #{} AND b = ?\n##{} AND b = ?");
            assertAmbiguousHashLine("SELECT a # #{id} AND b = 1\n##{id}\nAND b = 1");
        }

        // SplitIbatisBindingEnd stopped at the first '}' in a chained "}#{" token, leaking metadata '?' or ')'
        // from the following split MyBatis binding into QuestionMarkClassifier and parenthesis matching.
        @Test
        void testChainedSplitMybatisBindingsKeepMetadataOutOfQuestionMarkClassification() {
            final ParsedSql chainedQuestion = ParsedSql.parse("SELECT #{ a }#{ b, x = ? } FROM t");
            assertEquals("SELECT ? ? FROM t", chainedQuestion.parameterizedSql());
            assertEquals(List.of("a", "b"), chainedQuestion.namedParameters());
            assertEquals(2, chainedQuestion.parameterCount());

            final ParsedSql tripleChained = ParsedSql.parse("SELECT #{ a }#{ b }#{ c, x = ? } FROM t");
            assertEquals("SELECT ? ? ? FROM t", tripleChained.parameterizedSql());
            assertEquals(List.of("a", "b", "c"), tripleChained.namedParameters());
            assertEquals(3, tripleChained.parameterCount());

            final ParsedSql chainedParenInGeometricCast = ParsedSql.parse("SELECT ?- (#{ a }#{ b, x = ) })::line FROM t");
            assertEquals("SELECT ?- (? ?)::line FROM t", chainedParenInGeometricCast.parameterizedSql());
            assertEquals(List.of("a", "b"), chainedParenInGeometricCast.namedParameters());
            assertEquals(2, chainedParenInGeometricCast.parameterCount());
            assertArrayEquals(new int[0], chainedParenInGeometricCast.positionalParameterOffsets());
        }

        @Test
        void testCommentInsideBracketGroupMarkerIsNotPartOfTheName() {
            for (final String marker : List.of("#{/* : */id:VARCHAR}", "#{id /* c */, jdbcType=INT}", "#{-- c\nid}", "#{/* a /* b */ , */ id}")) {
                final ParsedSql parsed = ParsedSql.parse("SELECT ARRAY[" + marker + "]");
                assertEquals("SELECT ARRAY[?]", parsed.parameterizedSql(), marker);
                assertEquals(List.of("id"), parsed.namedParameters(), marker);
            }

            for (final String marker : List.of("#{id /* a /* b */ */}", "#{id /*+ x */}", "#{id --x\n}")) {
                assertEquals(List.of("id"), ParsedSql.parse("SELECT " + marker).namedParameters(), marker);
            }
            assertEquals(List.of("id"), ParsedSql.parse("-- Keep comments\nSELECT #{id /* c */}").namedParameters());

            // A comment inside the brackets but outside the markers.
            assertEquals(List.of("id"), ParsedSql.parse("SELECT ARRAY[1 -- c\r, :id]").namedParameters());
            assertEquals(0, ParsedSql.parse("SELECT ARRAY[1 /* :a").parameterCount());

            // Comment openers inside a quoted map key are text.
            assertEquals(List.of("map['a/*b--c']"), ParsedSql.parse("SELECT ARRAY[#{map['a/*b--c'] /* c */}]").namedParameters());

            // As outside brackets, only a comment makes a blank marker, and a comment does not replace a missing name.
            final ParsedSql blank = ParsedSql.parse("SELECT ARRAY[#{ /* c */ }]");
            assertEquals("SELECT ARRAY[#{ /* c */ }]", blank.parameterizedSql());
            assertEquals(0, blank.parameterCount());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[#{/* c */:VARCHAR}]"));
        }

        // Inside a bracket group a MyBatis binding ended at its first '}', even one in quoted metadata or a
        // comment; the quote left behind then hid a following positional '?', so mixed parameter styles were not rejected.
        @Test
        void testQuotedMybatisClosingBraceCannotHideFollowingPositionalBinding() {
            for (final String metadata : List.of("label='}'", "label=\"}\"", "label=`}`", "/* } */ jdbcType=INTEGER", "-- }\n jdbcType=INTEGER")) {
                final String sql = "SELECT ARRAY[#{id, " + metadata + "}, ?]";
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
            }
        }

        // Controls: a quoted or commented '?', '}' or '(' in bracketed MyBatis metadata stays part of the binding.
        @Test
        void testQuotedMybatisMetadataKeepsQuestionMarksAndBracesOutOfSqlClassification() {
            for (final String metadata : List.of("label='}?('", "label=\"}?\"", "label=`}?`", "/* }? */ jdbcType=INTEGER")) {
                final ParsedSql parsed = ParsedSql.parse("SELECT ARRAY[#{id, " + metadata + "}, doc ? 'key']");
                assertEquals("SELECT ARRAY[?, doc ? 'key']", parsed.parameterizedSql());
                assertEquals(List.of("id"), parsed.namedParameters());
                assertEquals(1, parsed.parameterCount());
            }
        }

        @ParameterizedTest
        @ValueSource(strings = { "SELECT #{", "INSERT INTO users (id) VALUES (#{userId)", "SELECT * FROM users WHERE id = #{userId",
                "INSERT INTO t VALUES (#{id}, #{name)" })
        void testParseRejectsMissingMyBatisClosingBrace(final String sql) {
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql));
        }

        // #{:id} (a MyBatis marker with an empty property name) was kept verbatim and the ':id' inside it converted, giving "#{?}".
        @Test
        void testParse_ibatisMarkerWithEmptyPropertyNameIsRejected() {
            for (final String marker : List.of("#{:id}", "#{:id:INT}", "#{ :id, mode=IN }", "#{:INTEGER, mode=IN}", "#{,x}", "#{,:x}", "#{ , mode=IN}")) {
                final String sql = "SELECT * FROM t WHERE a = " + marker;
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
                assertTrue(e.getMessage().contains("empty property name"), sql);
            }

            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = #{a} AND b = #{:b}"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = #{:x} AND b = :b"));

            // Blank markers are still kept verbatim without a binding.
            final ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE a = #{} AND b = #{ } AND c = #{c}");
            assertEquals("SELECT * FROM t WHERE a = #{} AND b = #{ } AND c = ?", parsed.parameterizedSql());
            assertEquals(List.of("c"), parsed.namedParameters());

            // MySQL reads the '#' of a kept blank marker as a line comment, so collapsing the line break after it
            // turned "a = 1 #{}\nLIMIT 1" into "a = 1 #{} LIMIT 1", which deletes every matching row on MySQL. The line
            // break is now kept, as after a hash operator; a binding marker still collapses its gaps.
            assertEquals("DELETE FROM t WHERE a = 1 #{}\nLIMIT 1", ParsedSql.parse("DELETE FROM t WHERE a = 1 #{}\nLIMIT 1").parameterizedSql());
            assertEquals("DELETE FROM t WHERE a = ? #{ }\nLIMIT 1", ParsedSql.parse("DELETE FROM t WHERE a = ? #{ }\n  LIMIT 1").parameterizedSql());
            assertEquals("DELETE FROM t WHERE a = ?#{}\nAND b = 2 LIMIT 1",
                    ParsedSql.parse("DELETE FROM t WHERE a = #{a}#{}\nAND b = 2\nLIMIT 1").parameterizedSql());
            assertEquals("DELETE FROM t WHERE a = ? LIMIT 1", ParsedSql.parse("DELETE FROM t WHERE a = #{a}\nLIMIT 1").parameterizedSql());
            assertEquals("DELETE FROM t WHERE a = 1 #{} LIMIT 1", ParsedSql.parse("DELETE FROM t WHERE a = 1 #{} LIMIT 1").parameterizedSql());

            // A blank marker spanning a line break was joined onto one line ("a = 1 #{\n} LIMIT 1" became
            // "a = 1 #{ } LIMIT 1"), so its comment swallowed the LIMIT that MySQL had read on the next line. It is now kept
            // as written, line break (CRLF too), whitespace and dropped comments included.
            assertEquals("DELETE FROM t WHERE a = 1 #{\n} LIMIT 1", ParsedSql.parse("DELETE FROM t WHERE a = 1 #{\n} LIMIT 1").parameterizedSql());
            assertEquals("DELETE FROM t WHERE a = 1 #{ \r\n } LIMIT 1", ParsedSql.parse("DELETE FROM t WHERE a = 1 #{ \r\n } LIMIT 1").parameterizedSql());
            assertEquals("DELETE FROM t WHERE a = 1 #{ /* c */\n} LIMIT 1",
                    ParsedSql.parse("DELETE FROM t WHERE a = 1 #{ /* c */\n} LIMIT 1").parameterizedSql());
            assertEquals("SELECT ARRAY[#{\n}] FROM t", ParsedSql.parse("SELECT ARRAY[#{\n}] FROM t").parameterizedSql());
            // ... also after a converted marker glued to it, with text glued after its '}'.
            final ParsedSql glued = ParsedSql.parse("DELETE FROM t WHERE a = #{b}#{\n}x LIMIT 1");
            assertEquals("DELETE FROM t WHERE a = ?#{\n}x LIMIT 1", glued.parameterizedSql());
            assertEquals(List.of("b"), glued.namedParameters());
            // The markers around it are still counted, and the next line break after it is kept as well.
            final ParsedSql around = ParsedSql.parse("DELETE FROM t WHERE a = ? #{\n} AND b = ?\nLIMIT 1");
            assertEquals("DELETE FROM t WHERE a = ? #{\n} AND b = ?\nLIMIT 1", around.parameterizedSql());
            assertEquals(2, around.parameterCount());
            // A named marker spanning a line break is still converted, and a single-line blank one is unchanged.
            assertEquals("DELETE FROM t WHERE a = ? LIMIT 1", ParsedSql.parse("DELETE FROM t WHERE a = #{x\n} LIMIT 1").parameterizedSql());
            assertEquals("DELETE FROM t WHERE a = 1 #{ } LIMIT 1", ParsedSql.parse("DELETE FROM t WHERE a = 1 #{ } LIMIT 1").parameterizedSql());

            // The ':jdbcType' shorthand after a name.
            assertEquals(List.of("list[0]"), ParsedSql.parse("SELECT * FROM t WHERE a = #{list[0]:INTEGER}").namedParameters());
            assertEquals(List.of("a"), ParsedSql.parse("SELECT * FROM t WHERE a = #{a::int}").namedParameters());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT * FROM t WHERE a = #{ id :BIGINT, mode=IN }").namedParameters());
            assertEquals("SELECT * FROM t WHERE a = ?::int", ParsedSql.parse("SELECT * FROM t WHERE a = #{id:BIGINT}::int").parameterizedSql());
            assertEquals(List.of("a", "b"), ParsedSql.parse("SELECT * FROM t WHERE id = ARRAY[#{a:INT}, #{b:VARCHAR}]").namedParameters());
        }

        @Test
        void testParse_unclosedIbatisMarker_notClosedByBraceInsideLaterQuotedLiteral() {
            // A '}' inside a later quoted literal/identifier must not close an unterminated "#{".
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE c = #{ x AND d = '}'"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE c = #{x AND d = 'a}b' AND e = #{y}"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE c = #{ x AND d = \"}\""));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE c = #{ x AND d = `}`"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE c = (#{ x) AND d = '}'"));

            // Legit forms are unaffected.
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE c = #{ name } AND d = '}'");
            assertEquals("SELECT * FROM t WHERE c = ? AND d = '}'", parsed.parameterizedSql());
            assertEquals(List.of("name"), parsed.namedParameters());

            parsed = ParsedSql.parse("SELECT * FROM t WHERE c = #{ name , jdbcType=VARCHAR } AND d = 'x'");
            assertEquals("SELECT * FROM t WHERE c = ? AND d = 'x'", parsed.parameterizedSql());
            assertEquals(List.of("name"), parsed.namedParameters());

            parsed = ParsedSql.parse("SELECT * FROM t WHERE c = #{name,jdbcType=VARCHAR} AND e = #{ other }");
            assertEquals("SELECT * FROM t WHERE c = ? AND e = ?", parsed.parameterizedSql());
            assertEquals(List.of("name", "other"), parsed.namedParameters());

            parsed = ParsedSql.parse("SELECT * FROM t WHERE c = #{ x /* it's */ }");
            assertEquals("SELECT * FROM t WHERE c = ?", parsed.parameterizedSql());
            assertEquals(List.of("x"), parsed.namedParameters());
        }

        @Test
        void testChainedSplitMyBatisBindingReportsMalformedContinuation() {
            final String sql = "SELECT #{ a, flag = '}' }#{ b, x = ? }";
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql));
            assertTrue(failure.getMessage().contains("Malformed iBatis/MyBatis parameter"), failure.getMessage());
        }

        @Test
        void testMybatisContinuationRejectsUnclosedCommentsAndNestedMarkers() throws Exception {
            final var scan = ParsedSql.class.getDeclaredMethod("endsInUnclosedIbatisMarker", String.class);
            scan.setAccessible(true);
            assertEquals(true, scan.invoke(null, "#{name /* unfinished"));
            assertEquals(false, scan.invoke(null, "#{name, #{nested}}"));
            assertEquals(false, scan.invoke(null, "#{name, metadata='#{quoted}'}"));
            assertEquals(true, scan.invoke(null, "#{first}#{ second"));
        }

        // Quoted metadata splits a MyBatis marker outside a bracket group; the message says why it is rejected.
        @Test
        void testQuotedMybatisAttributeOutsideBracketGroupHasAccurateMessage() {
            for (final String sql : List.of("SELECT #{a, 'x'} FROM t", "SELECT #{r,label='x'} FROM t", "SELECT #{ r ,label=\"x\"} FROM t")) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
                assertTrue(e.getMessage().contains("before quoted text"), e.getMessage());
            }

            assertEquals(List.of("a"), ParsedSql.parse("SELECT ARRAY[#{a, 'x'}]").namedParameters());
            final IllegalArgumentException nested = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE c = #{a#{b}"));
            assertFalse(nested.getMessage().contains("before quoted text"), nested.getMessage());
        }

        @Test
        void testIbatisNameRequiresWellFormedUtf16() {
            for (final char surrogate : new char[] { (char) 0xD800, (char) 0xDC00 }) {
                for (final String sql : List.of("SELECT #{" + surrogate + "id}", "SELECT ARRAY[#{i" + surrogate + "d}]",
                        "SELECT #{id" + surrogate + ", jdbcType=INTEGER}", "{#{out" + surrogate + "} = call f(#{in})}")) {
                    final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
                    assertTrue(error.getMessage().contains("unpaired"));
                    assertTrue(error.getMessage().endsWith(sql));
                }
            }

            final String name = "name" + Character.toString(0x10400);
            assertEquals(List.of(name), ParsedSql.parse("SELECT #{" + name + ", jdbcType=VARCHAR}").namedParameters());
        }

        // An invisible identifier-ignorable character in a MyBatis property name made it bind "id<U+200B>", which no
        // caller-supplied "id" matches; it is now rejected. The zero-width (non-)joiners U+200C/U+200D are allowed.
        @Test
        void testInvisibleCharacterInIbatisNameIsRejected() {
            for (final char invisible : new char[] { (char) 0x200B, (char) 0xFEFF, (char) 0x00AD, (char) 0x0001, (char) 0x009F }) {
                for (final String sql : List.of("SELECT * FROM t WHERE id = #{id" + invisible + "} AND x = 1",
                        "SELECT * FROM t WHERE id = #{ id" + invisible + " }", "SELECT * FROM t WHERE id = #{i" + invisible + "d, jdbcType=INTEGER}")) {
                    final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
                    assertTrue(error.getMessage().startsWith(String.format("Malformed named parameter: invisible character U+%04X after \"", (int) invisible)),
                            error.getMessage());
                    assertTrue(error.getMessage().endsWith(" in: " + sql), error.getMessage());
                }
            }

            for (final char joiner : new char[] { (char) 0x200C, (char) 0x200D }) {
                assertEquals(List.of("a" + joiner + "b"), ParsedSql.parse("SELECT * FROM t WHERE id = #{a" + joiner + "b}").namedParameters());
            }
        }

        @Test
        void testParse_UnescapedJsonOperatorGluedToIbatisBinding() {
            final ParsedSql parsed = ParsedSql.parse("SELECT * FROM t WHERE doc ?#{key}");
            assertEquals(Arrays.asList("key"), parsed.namedParameters());
            assertEquals(1, parsed.parameterCount());
            assertFalse(parsed.parameterizedSql().contains("#{"), parsed.parameterizedSql());
            assertEquals(parsed.namedParameters(), ParsedSql.parse("SELECT ARRAY[doc ?#{key}]").namedParameters());

            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT * FROM t WHERE a = ?#{key}"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[?#{key}]"));
        }

        @Test
        void testBracketsInsideMyBatisMarkersDoNotBindSqlSubscripts() {
            // Brackets inside MyBatis markers ("#{map[?]}", "#{a:t[?], mode=IN}") are not scanned as SQL positional subscripts.
            final ParsedSql ibatisMapKey = ParsedSql.parse("SELECT #{map[?]} FROM t");
            assertEquals("SELECT ? FROM t", ibatisMapKey.parameterizedSql());
            assertEquals(List.of("map[?]"), ibatisMapKey.namedParameters());

            final ParsedSql ibatisTypeBracket = ParsedSql.parse("SELECT #{a:t[?], mode=IN} FROM t");
            assertEquals("SELECT ? FROM t", ibatisTypeBracket.parameterizedSql());
            assertEquals(List.of("a"), ibatisTypeBracket.namedParameters());
        }

        @Test
        void testBlankMarkerBetweenPositionalBindings() {
            final ParsedSql joined = ParsedSql.parse("SELECT ? , #{ } FROM t WHERE b = ?");
            assertEquals(2, joined.parameterCount());
            assertEquals("SELECT ? , #{ } FROM t WHERE b = ?", joined.parameterizedSql());
        }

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

        @Test
        void testSplitMyBatisSkipsClassifiedPositionalTokenAndSpecialBodies() {
            final ParsedSql skippedQ = ParsedSql.parse("SELECT #{a'x[y', v = ? } FROM t");
            assertEquals("SELECT ? FROM t", skippedQ.parameterizedSql());
            assertEquals(List.of("a'x[y'"), skippedQ.namedParameters());
            assertEquals(1, skippedQ.parameterCount());
            assertArrayEquals(new int[0], skippedQ.positionalParameterOffsets());

            final String blankColon = "SELECT JSON_OBJECT(#{ }: 'v'), ? FROM t";
            assertBindings(blankColon, blankColon.indexOf('?'));
            final String blankDot = "SELECT #{ }.x, ? FROM t";
            assertBindings(blankDot, blankDot.indexOf('?'));
            final String blankDotSpace = "SELECT #{ }. x, ? FROM t";
            assertBindings(blankDotSpace, blankDotSpace.indexOf('?'));
            final String firstCastQ = "SELECT FIRST #{ }::int ? FROM t";
            assertBindings(firstCastQ, firstCastQ.indexOf('?'));

            final ParsedSql skipWithSplitMyBatis = ParsedSql.parse("SELECT skip ? x, #{a } FROM t");
            assertEquals("SELECT skip ? x, ? FROM t", skipWithSplitMyBatis.parameterizedSql());
            assertEquals(List.of("a"), skipWithSplitMyBatis.namedParameters());
            assertEquals(1, skipWithSplitMyBatis.parameterCount());

            assertEquals(List.of("a/b"), ParsedSql.parse("SELECT skip ? x, #{a/b} FROM t").namedParameters());
            assertEquals(List.of("a-b"), ParsedSql.parse("SELECT skip ? x, #{a-b} FROM t").namedParameters());
            assertEquals(List.of("/a"), ParsedSql.parse("SELECT skip ? x, #{/a} FROM t").namedParameters());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT skip ? x, #{a' } FROM t"));

            assertEquals(List.of("$id"), ParsedSql.parse("SELECT #{$id} FROM t").namedParameters());
            final ParsedSql hashInSubscriptIbatis = ParsedSql.parse("SELECT ARRAY[#{a#b}, #{a#}] FROM t");
            assertEquals("SELECT ARRAY[?, ?] FROM t", hashInSubscriptIbatis.parameterizedSql());
            assertEquals(List.of("a#b", "a#"), hashInSubscriptIbatis.namedParameters());
            assertEquals(List.of("a-b"), ParsedSql.parse("SELECT #{a-b} FROM t").namedParameters());

            final ParsedSql twoComments = ParsedSql.parse("SELECT #{/* c1 */ id /* c2 */:VARCHAR} FROM t");
            assertEquals("SELECT ? FROM t", twoComments.parameterizedSql());
            assertEquals(List.of("id"), twoComments.namedParameters());

            final ParsedSql twoSubscriptComments = ParsedSql.parse("SELECT ARRAY[#{/* c1 */ id /* c2 */:VARCHAR}] FROM t");
            assertEquals("SELECT ARRAY[?] FROM t", twoSubscriptComments.parameterizedSql());
            assertEquals(List.of("id"), twoSubscriptComments.namedParameters());

            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[$1, #{a] FROM t"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[$$x$$, #{a] FROM t"));
        }
    }

    @Nested
    class QuestionMarkOperators {

        @Test
        void testParse_JdbcEscapedQuestionOperatorsDoNotBind() {
            for (final String expression : List.of("doc ?? 'k'", "doc??'k'", "doc ??| keys", "doc ??& keys", "doc @?? path", "??- line '{1,0,0}'")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = "SELECT " + (grouped ? "ARRAY[" + expression + "]" : expression) + " FROM t";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(0, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);
                    assertEquals(sql, parsed.parameterizedSql(), sql);

                    final String positional = sql + " WHERE id = ?";
                    final ParsedSql withBinding = ParsedSql.parse(positional);
                    assertEquals(1, withBinding.parameterCount(), positional);
                    assertArrayEquals(new int[] { positional.lastIndexOf('?') }, withBinding.positionalParameterOffsets(), positional);
                    assertEquals(positional, withBinding.parameterizedSql(), positional);

                    for (final String binding : List.of(":id", "#{id}")) {
                        final ParsedSql named = ParsedSql.parse(sql + " WHERE id = " + binding);
                        assertEquals(1, named.parameterCount(), sql);
                        assertEquals(List.of("id"), named.namedParameters(), sql);
                        assertEquals(positional, named.parameterizedSql(), sql);
                        assertArrayEquals(new int[0], named.positionalParameterOffsets(), sql);
                        assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql + " WHERE id = ? AND other_id = " + binding), sql);
                    }
                }
            }
        }

        @Test
        void testParse_JdbcEscapesPreserveRealQuestionMarkOperands() {
            // The final question mark binds after an escaped operator; offsets must never identify its escape.
            for (final String expression : List.of("doc ???", "doc ?? ?", "doc ??|?", "doc ??&?", "doc @???", "doc ???? ?")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = "SELECT " + (grouped ? "ARRAY[" + expression + "]" : expression) + " FROM t";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                }
            }

            for (final String expression : List.of("? ?? ?", "? ??| ?", "? ??& ?")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = "SELECT " + (grouped ? "ARRAY[" + expression + "]" : expression);
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(2, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                }
            }
        }

        @Test
        void testParse_JdbcQuestionEscapesRequireAdjacency() {
            // The bracket lexer discards gaps, so source offsets must distinguish ? ? from the ?? escape.
            for (final String gap : List.of(" ", "\t", "\n", "/* gap */", "/* first *//* second */", " -- gap\n")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String expression = "doc ?" + gap + "?";
                    final String sql = "SELECT " + (grouped ? "ARRAY[" + expression + "]" : expression) + " FROM t";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                }
            }

            final String quoted = "SELECT '??', \"??\", [??], t.[??], ? /* ?? */";
            final ParsedSql parsed = ParsedSql.parse(quoted);
            assertEquals(1, parsed.parameterCount());
            assertArrayEquals(new int[] { quoted.indexOf(", ?") + 2 }, parsed.positionalParameterOffsets());
        }

        @Test
        void testParse_CompactOperatorsDoNotSwallowPositionalPlaceholders() {
            // Longest-match tokenization claims "?-", "?|", "?&", "?#", "?||" and "?-|" as single operator
            // tokens, so a placeholder written against one of them used to disappear from parameterCount()
            // while a JDBC driver still saw it and demanded a binding.
            for (final String compact : List.of("-1", "|1", "&1", "#1", "||'x'")) {
                final String bare = "SELECT ?" + compact + " FROM t";
                final ParsedSql parsedBare = ParsedSql.parse(bare);
                assertEquals(1, parsedBare.parameterCount(), bare);
                assertEquals(bare, parsedBare.parameterizedSql(), bare);
                assertArrayEquals(new int[] { bare.indexOf('?') }, parsedBare.positionalParameterOffsets(), bare);

                // A bracket group reaches the same verdict for the same text.
                final String grouped = "SELECT ARRAY[?" + compact + "]";
                final ParsedSql parsedGrouped = ParsedSql.parse(grouped);
                assertEquals(1, parsedGrouped.parameterCount(), grouped);
                assertArrayEquals(new int[] { grouped.indexOf('?') }, parsedGrouped.positionalParameterOffsets(), grouped);
            }

            // Every marker of a compact concatenation is counted, in both positions.
            for (final String sql : List.of("SELECT ?||? FROM t", "SELECT ARRAY[?||?]")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(2, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }

            // The swallowed marker also hid a genuine mix of styles from the guard.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ?-:n FROM t"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[?-:n]"));

            // In operator position the same spellings remain PostgreSQL operators and bind nothing.
            for (final String sql : List.of("SELECT * FROM t WHERE box1 ?- box2", "SELECT * FROM t WHERE line1 ?|| line2", "SELECT * FROM t WHERE p1 ?| p2",
                    "SELECT * FROM t WHERE tags ?& ARRAY['a']", "SELECT ARRAY[a ?- b]", "SELECT ARRAY[a ?|| b]")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }

            assertEquals(1, ParsedSql.parse("SELECT * FROM t WHERE tags ?| ARRAY['a'] AND id = ?").parameterCount());
        }

        // A '$'-leading operand (dollar-quoted literal, PostgreSQL $n parameter) was accepted on the left of a JSON
        // existence operator but not on its right, so "doc ? $$k$$" counted the operator as a placeholder.
        @Test
        void testParse_DollarLeadingRightOperandOfJsonExistenceOperatorIsNotAPlaceholder() {
            assertEquals(0, ParsedSql.parse("SELECT doc ? $$k$$ FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT doc ?| $tag$k$tag$ FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT ARRAY[doc ? $$k$$] FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT doc ? $1 FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT $$k$$ ? 'a' FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT ? FROM t").parameterCount());
        }

        @Test
        void testParse_PostgresJsonQuestionAndOperatorWithNamedParameters() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM events WHERE payload ?& array[:keys] AND id = :id");
            assertEquals("SELECT * FROM events WHERE payload ?& array[?] AND id = ?", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(Arrays.asList("keys", "id"), parsed.namedParameters());
        }

        @Test
        void testParse_PostgresJsonQuestionOperatorDoesNotCountAsJdbcParameter() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM events WHERE payload ? 'active'");
            assertEquals("SELECT * FROM events WHERE payload ? 'active'", parsed.parameterizedSql());
            assertEquals(0, parsed.parameterCount());
            assertTrue(parsed.namedParameters().isEmpty());
        }

        @Test
        void testParse_PostgresJsonQuestionOperatorWithFunctionRhs() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM events WHERE payload ? lower(:key) AND id = :id");
            assertEquals("SELECT * FROM events WHERE payload ? lower(?) AND id = ?", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(Arrays.asList("key", "id"), parsed.namedParameters());

            parsed = ParsedSql.parse("SELECT * FROM events WHERE payload ? CAST(:key AS text) AND id = :id");
            assertEquals("SELECT * FROM events WHERE payload ? CAST(? AS text) AND id = ?", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(Arrays.asList("key", "id"), parsed.namedParameters());
        }

        @Test
        void testParse_PostgresJsonQuestionOperatorWithJdbcParameterRhs() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM events WHERE payload ? ? AND tenant_id = ?");
            assertEquals("SELECT * FROM events WHERE payload ? ? AND tenant_id = ?", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertTrue(parsed.namedParameters().isEmpty());
        }

        @Test
        void testParse_PostgresJsonQuestionOperatorWithNamedParameterRhs() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM events WHERE payload ? :key AND id = :id");
            assertEquals("SELECT * FROM events WHERE payload ? ? AND id = ?", parsed.parameterizedSql());
            assertEquals(2, parsed.parameterCount());
            assertEquals(Arrays.asList("key", "id"), parsed.namedParameters());
        }

        @Test
        void testParse_JsonOperatorRetainsCompactRightHandPlaceholderOffset() {
            for (final String sql : List.of("SELECT payload ? ?||'suffix'", "SELECT ARRAY[payload ? ?||'suffix']")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql, parsed.parameterizedSql());
                assertEquals(1, parsed.parameterCount());
                assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets());
            }

            // The same words form an operand and implicit alias outside a SQL/JSON constructor.
            final String ordinarySelect = "SELECT payload ? format JSON FROM t";
            final ParsedSql parsed = ParsedSql.parse(ordinarySelect);
            assertEquals(ordinarySelect, parsed.parameterizedSql());
            assertEquals(0, parsed.parameterCount());
            assertArrayEquals(new int[0], parsed.positionalParameterOffsets());
        }

        @Test
        void testParse_JsonQuestionOperatorAfterSupplementaryIdentifier() {
            final String column = "\uD801\uDC00payload";
            final ParsedSql named = ParsedSql.parse("SELECT " + column + " ? :key FROM events");
            assertEquals("SELECT " + column + " ? ? FROM events", named.parameterizedSql());
            assertEquals(List.of("key"), named.namedParameters());
            assertEquals(1, named.parameterCount());

            final String sql = "SELECT " + column + " ? ? FROM events";
            final ParsedSql positional = ParsedSql.parse(sql);
            assertEquals(1, positional.parameterCount());
            assertArrayEquals(new int[] { sql.lastIndexOf('?') }, positional.positionalParameterOffsets());
            assertEquals(0, ParsedSql.parse("SELECT " + column + " ? 'key' FROM events").parameterCount());
        }

        @Test
        void testParse_QuestionOperatorLookaheadRespectsQuotedMarkersAndSplitBindings() {
            final String quotedMarker = "SELECT ARRAY['#{'], ? FROM t";
            final ParsedSql quoted = ParsedSql.parse(quotedMarker);
            assertEquals(quotedMarker, quoted.parameterizedSql());
            assertEquals(1, quoted.parameterCount());
            assertArrayEquals(new int[] { quotedMarker.indexOf('?') }, quoted.positionalParameterOffsets());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY['#{'], ?, :id FROM t"));

            for (final String binding : List.of("#{ segment }", "#{ segment, typeHandler=handler(foo) }", "#{ segment, typeHandler=handler( }",
                    "#{ segment, typeHandler=handler) }")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String prefix = grouped ? "SELECT ARRAY[" : "SELECT ";
                    final String suffix = grouped ? "]" : "";
                    final ParsedSql geometry = ParsedSql.parse(prefix + "?- " + binding + "::lseg" + suffix);
                    assertEquals(prefix + "?- ?::lseg" + suffix, geometry.parameterizedSql());
                    assertEquals(1, geometry.parameterCount());
                    assertEquals(List.of("segment"), geometry.namedParameters());
                    assertArrayEquals(new int[0], geometry.positionalParameterOffsets());

                    // MyBatis option text is opaque metadata: even parentheses in it are not SQL grouping.
                    final ParsedSql json = ParsedSql.parse(prefix + "JSON_ARRAY(" + binding + " ? NULL)" + suffix);
                    assertEquals(prefix + "JSON_ARRAY(? ? NULL)" + suffix, json.parameterizedSql());
                    assertEquals(1, json.parameterCount());
                    assertEquals(List.of("segment"), json.namedParameters());
                    assertArrayEquals(new int[0], json.positionalParameterOffsets());
                }
            }

            for (final String sql : List.of("SELECT ?- lseg E'[(0,0),(1,0)]'", "SELECT ARRAY[?- lseg E'[(0,0),(1,0)]']")) {
                final ParsedSql typedLiteral = ParsedSql.parse(sql);
                assertEquals(sql, typedLiteral.parameterizedSql());
                assertEquals(0, typedLiteral.parameterCount());
                assertArrayEquals(new int[0], typedLiteral.positionalParameterOffsets());
            }
        }

        @Test
        void testParse_JsonOperatorAcceptsNullAndClauseNamedOperands() {
            for (final String rightOperand : List.of("NULL", "null", "format", "absent", "t.format", "t.absent", "t.\"NULL\"", "format('%s', 'key')",
                    "pg_catalog.format('%s', 'key')")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String expression = "payload ? " + rightOperand;
                    final String sql = grouped ? "SELECT ARRAY[" + expression + "] FROM t" : "SELECT " + expression + " FROM t";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(sql, parsed.parameterizedSql());
                    assertEquals(0, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);

                    // A named binding elsewhere must not turn the genuine operator into a mixed-style error.
                    for (final String binding : List.of(":id", "#{id}")) {
                        final ParsedSql withBinding = ParsedSql.parse(sql + " WHERE id = " + binding);
                        assertEquals(sql + " WHERE id = ?", withBinding.parameterizedSql());
                        assertEquals(List.of("id"), withBinding.namedParameters());
                        assertEquals(1, withBinding.parameterCount());
                        assertArrayEquals(new int[0], withBinding.positionalParameterOffsets());
                    }
                }
            }
        }

        @Test
        void testParse_JsonOperatorOnColumnsNamedOfOrSkipIsNotAPlaceholder() {
            // OF leads a placeholder only in AS OF; SKIP right after SELECT reads a following string literal as a JSON key.
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE of ? 'key'").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT skip ? 'key' FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT of ? 'key' FROM t").parameterCount());

            // So a named parameter elsewhere no longer trips the mixed-parameter-style check.
            final ParsedSql named = ParsedSql.parse("SELECT skip ? 'key' FROM t WHERE of ? 'k' AND id = :id");
            assertEquals(List.of("id"), named.namedParameters());
            assertEquals(1, named.parameterCount());

            // A prefixed string literal is a JSON key too, and so is any operand in a statement with named/MyBatis markers,
            // which cannot also carry positional bindings.
            assertEquals(0, ParsedSql.parse("SELECT skip ? E'key' FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT skip ? N'key' FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT skip ? U&'key' FROM t").parameterCount());
            for (final String sql : new String[] { "SELECT skip ? :key FROM t", "SELECT skip ? lower(:key) FROM t", "SELECT skip ? #{key} FROM t" }) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("key"), parsed.namedParameters(), sql);
                assertEquals(1, parsed.parameterCount(), sql);
            }
            assertEquals(List.of("id"), ParsedSql.parse("SELECT skip ? name FROM t WHERE id = :id").namedParameters());

            // Markers inside a subscript count too, whether in the JSON operand or elsewhere in the statement.
            for (final String sql : new String[] { "SELECT skip ? keys[:idx] FROM t", "SELECT skip ? keys[#{idx}] FROM t",
                    "SELECT skip ? name FROM t WHERE a = arr[:idx]", "SELECT skip ? name FROM t WHERE a = arr[1][#{idx}]" }) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("idx"), parsed.namedParameters(), sql);
                assertEquals(1, parsed.parameterCount(), sql);
            }

            // A cast or quoted text is not a marker, so the Firebird reading stays.
            assertEquals(1, ParsedSql.parse("SELECT SKIP ? id::int FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT SKIP ? id FROM t WHERE a = ':x'").parameterCount());

            // The keyword readings are kept.
            assertEquals(1, ParsedSql.parse("SELECT SKIP ? id FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT SKIP ? lower(name) FROM t").parameterCount());
            assertEquals(2, ParsedSql.parse("SELECT FIRST ? SKIP ? 'a' FROM t").parameterCount());
            assertEquals(2, ParsedSql.parse("SELECT * FROM emp FOR SYSTEM_TIME AS OF ? e WHERE e.id = ?").parameterCount());
        }

        @Test
        void testParse_KeywordLengthDispatchKeepsIdentifierOperands() {
            // An identifier sharing a keyword's length or prefix is still a JSON-operator operand.
            for (final String column : List.of("id", "key", "name", "order_id", "oncall", "intervals", "selection", "returning_value")) {
                final String sql = "SELECT doc ? " + column + " FROM t WHERE id = ?";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }
            for (final String sql : List.of("SELECT INTERVAL ? DAY", "SELECT * FROM t WHERE name ILIKE ? ESCAPE '!'", "SELECT * FROM t WHERE name SIMILAR TO ?",
                    "SELECT CURRENT_TIMESTAMP AT TIME ZONE ?")) {
                assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }

        // GROUPS/RANGE/ZONE/VALUES columns, and CASE ... END, before a JSON '?' operator made it count as a placeholder.
        @Test
        void testParse_keywordNamedColumnsAndCaseEndAreJsonOperatorOperands() {
            for (final String sql : List.of("SELECT * FROM users WHERE groups ? 'admin'", "SELECT * FROM users WHERE range ? 'k'",
                    "SELECT * FROM users WHERE zone ? 'k'", "SELECT * FROM users WHERE values ? 'k'", "SELECT CASE WHEN a THEN j1 ELSE j2 END ? 'k' FROM t")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }

            assertEquals(List.of("id"), ParsedSql.parse("SELECT * FROM users WHERE groups ? 'admin' AND id = :id").namedParameters());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT * FROM users WHERE zone ? 'k' AND id = :id").namedParameters());

            // In their keyword positions they still lead a placeholder.
            assertEquals(1, ParsedSql.parse("SELECT sum(x) OVER (ORDER BY d RANGE ? PRECEDING) FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT sum(x) OVER (ORDER BY d GROUPS ? FOLLOWING) FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT ts AT TIME ZONE ? local_ts FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT CASE WHEN a THEN ? END FROM t").parameterCount());
            assertEquals(2, ParsedSql.parse("SELECT * FROM t WHERE a IN (VALUES ?, ?)").parameterCount());
        }

        // The CASE ... END operand and AT TIME ZONE forms around a JSON '?' operator.
        @Test
        void testParse_caseEndAndTimeZoneQuestionMarkForms() {
            assertEquals(1, ParsedSql.parse("SELECT CASE WHEN a THEN j1 ELSE j2 END ?").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT CASE WHEN a THEN j1 ELSE j2 END ? FROM t").parameterCount());

            final String sql = "SELECT CASE WHEN a THEN ? END ?| array['a'] FROM t";
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(1, parsed.parameterCount());
            assertArrayEquals(new int[] { 24 }, parsed.positionalParameterOffsets());

            assertEquals(1, ParsedSql.parse("SELECT ts AT TIME /* c */ ZONE ? local_ts FROM t").parameterCount());
        }

        @Test
        void testParseNonAsciiIdentifiersRemainJsonOperands() {
            for (final String expression : List.of("\u017Felect ? 'key'", "l\u0131ke ? 'key'", "doc ? \u017Fome", "\u017Fkip ? 'key'")) {
                final String sql = "SELECT " + expression + " FROM t WHERE id = :id";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql.replace(":id", "?"), parsed.parameterizedSql(), sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
            }
            assertEquals(0, ParsedSql.parse("SELECT \u017Fkip ? lookup FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT skip ? lookup FROM t").parameterCount());
        }

        @Test
        void testTrimDirectionLeadsAnExpression() {
            for (final String direction : List.of("BOTH", "leading", "TRAILING")) {
                final String sql = "SELECT TRIM(/* dir */ " + direction + " ?||'x' FROM ?) FROM t";
                assertEquals(2, ParsedSql.parse(sql).parameterCount(), sql);
                final String kept = "-- Keep comments\nSELECT TRIM(/* before */ " + direction + " /* after */ ?||'x' FROM ?)";
                assertArrayEquals(new int[] { kept.indexOf('?'), kept.lastIndexOf('?') }, ParsedSql.parse(kept).positionalParameterOffsets(), kept);
                assertEquals(0, ParsedSql.parse("SELECT coalesce(" + direction + " ? 'x', false) FROM t").parameterCount());
            }
        }

        @Test
        void testPlaceholderImmediatelyAfterDistinctOn() {
            for (final String expression : List.of("? label", "?-1", "?||'x'", "? ? 'key'")) {
                final String sql = "SELECT DISTINCT ON (id) /* comment */ " + expression + " FROM t";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.indexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }

            final String nested = "SELECT DISTINCT ON ((SELECT DISTINCT ON (a) ? label FROM t LIMIT 1)) ?-1 FROM u";
            assertEquals(2, ParsedSql.parse(nested).parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT DISTINCT ON (id) (payload) ? 'key' FROM t").parameterCount());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT DISTINCT ON (id) ? label FROM t WHERE id = :id"));
        }

        // A VALUES-named column right after DISTINCT ON (...) starts the select list, so "values ? 'k'" is a JSON
        // existence test there, as after SELECT; it was counted as a placeholder (and rejected next to a named marker).
        @Test
        void testValuesColumnRightAfterDistinctOnIsJsonOperand() {
            assertEquals(0, ParsedSql.parse("SELECT DISTINCT ON (id) values ? 'k' FROM t").parameterCount());

            final ParsedSql named = ParsedSql.parse("SELECT DISTINCT ON (id) values ? 'k' FROM t WHERE x = :x");
            assertEquals(List.of("x"), named.namedParameters());
            assertEquals("SELECT DISTINCT ON (id) values ? 'k' FROM t WHERE x = ?", named.parameterizedSql());
        }

        // Reserved words and a LIKE escape clause cannot start the right operand of a '?' operator.
        @Test
        void testPlaceholderBeforeReservedClauseWordIsCounted() {
            for (final String sql : List.of("SELECT * FROM t WHERE name = _utf8mb4 ? COLLATE utf8mb4_bin", "SELECT _utf8mb4 ? COLLATE utf8mb4_bin AS n",
                    "SELECT * FROM t WHERE name LIKE _utf8mb4 ? ESCAPE '|'", "SELECT * FROM t WHERE name LIKE _utf8mb4 ? ESCAPE ?", "SELECT _utf8mb4 ? INTO @v",
                    "SELECT * FROM a WHERE x = _utf8mb4 ? CROSS JOIN b", "SELECT * FROM a WHERE x = _utf8mb4 ? NATURAL JOIN b",
                    "SELECT * FROM a WHERE x = _utf8mb4 ? FULL OUTER JOIN b ON 1 = 1")) {
                assertEquals(sql.chars().filter(ch -> ch == '?').count(), ParsedSql.parse(sql).parameterCount(), sql);
            }

            // Genuine JSON tests keep their reading, LEFT/RIGHT included (they also name functions).
            for (final String sql : List.of("SELECT * FROM t WHERE doc ? 'k' COLLATE \"C\"", "SELECT * FROM t WHERE doc ? left(name, 2)",
                    "SELECT * FROM t WHERE doc ? escape || 'x'", "SELECT * FROM t WHERE doc ? right(name, 2)")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }

        // LEFT and RIGHT are reserved: outside a function call ("doc ? left(name, 2)") they start a join, never a '?' operand.
        @Test
        void testPlaceholderBeforeLeftOrRightJoinIsCounted() {
            for (final String sql : List.of("SELECT * FROM t JOIN u ON u.k = _utf8mb4 ? LEFT JOIN w ON w.k = t.k",
                    "SELECT * FROM t JOIN u ON u.k = _utf8mb4 ? RIGHT JOIN w ON w.k = t.k",
                    "SELECT * FROM t JOIN u ON u.k = _utf8mb4 ? left outer join w ON w.k = t.k",
                    "SELECT * FROM t JOIN u ON u.k = _utf8mb4 ? LEFT /* c */ JOIN w ON w.k = t.k",
                    "SELECT * FROM t JOIN u ON u.k = _utf8mb4 ?\nRIGHT\nOUTER JOIN w ON 1 = 1",
                    "SELECT * FROM t JOIN u ON u.k = _utf8mb4 ? LEFT SEMI JOIN w ON w.k = t.k")) {
                assertOffsets(sql, sql.indexOf('?'));
            }

            for (final String sql : List.of("SELECT * FROM t WHERE doc ? left(name, 2)", "SELECT * FROM t WHERE doc ? right (name, 2)",
                    "SELECT * FROM t WHERE doc ? LEFT /* c */ (name, 2)")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }

        @Test
        void testProjectionBindingsBeforeWindowAndJoinClauses() {
            for (final String sql : List.of("SELECT * FROM t WHERE x = _utf8mb4 ? WINDOW w AS ()",
                    "SELECT * FROM t JOIN s ON s.x = _utf8mb4 ? INNER JOIN u ON t.id=u.id",
                    "SELECT * FROM t JOIN s ON s.x = _utf8mb4 ? OUTER APPLY f(t.id) u")) {
                assertOffsets(sql, sql.indexOf('?'));
            }
        }

        @Test
        void testParse_PlaceholderAfterOperatorOrValueTakingKeywordIsNotJsonOperator() {
            // A "?" preceded by a value-taking keyword (INTERVAL, ILIKE, SIMILAR TO, ...) or by a
            // multi-character operator ("||", "->>") and followed by an identifier-like word (DAY, ESCAPE, an
            // alias) was misclassified as the PostgreSQL JSON "?" operator and dropped from parameterCount().
            ParsedSql mysql = ParsedSql.parse("SELECT * FROM t WHERE d > DATE_SUB(NOW(), INTERVAL ? DAY) AND id = ?");
            assertEquals("SELECT * FROM t WHERE d > DATE_SUB(NOW(), INTERVAL ? DAY) AND id = ?", mysql.parameterizedSql());
            assertEquals(2, mysql.parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT * FROM t WHERE d > NOW() - INTERVAL ? DAY").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT * FROM t WHERE name ILIKE ? ESCAPE '!'").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT * FROM t WHERE name ILIKE ? COLLATE \"C\"").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT * FROM t WHERE name SIMILAR TO ? ESCAPE '!'").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT a || ? b FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT payload ->> ? val FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT ts AT TIME ZONE ? local_ts FROM t").parameterCount());

            // A genuine JSON existence operator is still not a parameter.
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE payload ? 'active'").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE p1 ? day").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE x::jsonb ? 'k'").parameterCount());
        }

        @Test
        void testParse_PositionalPaginationAndOrderingParametersAreNotJsonOperators() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM events ORDER BY ? ASC OFFSET ? ROWS FETCH NEXT ? ROWS ONLY");

            assertEquals(3, parsed.parameterCount());
            assertTrue(parsed.namedParameters().isEmpty());
        }

        @Test
        void testParse_PlaceholderAfterSkipAndAsOfKeywordsIsCounted() {
            final String[] sqls = { "SELECT FIRST ? SKIP ? id, name FROM t", "SELECT SKIP ? id FROM t", "SELECT FIRST 10 SKIP ? id FROM t",
                    "SELECT e.name FROM employees AS OF TIMESTAMP ? e WHERE e.id = ?", "SELECT e.name FROM employees AS OF SCN ? e WHERE e.id = ?",
                    "SELECT * FROM emp FOR SYSTEM_TIME AS OF ? e WHERE e.id = ?" };

            for (final String sql : sqls) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                final int expected = (int) sql.chars().filter(ch -> ch == '?').count();
                assertEquals(expected, parsed.parameterCount(), sql);
            }

            // Outside their keyword position, columns named timestamp/scn/skip keep the JSON existence operator.
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE timestamp ? 'key'").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE scn ? key").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE skip ? 'key'").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT * FROM t WHERE doc ? 'key' AND x = ?").parameterCount());
        }

        @Test
        void testQualifiedXorColumnAndDecimalXorHaveDistinctBindingRoles() {
            // Qualified 'xor' column with spaces around dot keeps PostgreSQL JSON '?' as operator, while '1. XOR ?' stays placeholder.
            assertEquals(0, ParsedSql.parse("SELECT t . xor ? 'k' FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT t. xor ? 'k' FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT 1. XOR ? FROM t").parameterCount());
        }

        @Test
        void testUnicodeLookalikesOfKeywordsRemainJsonOperands() {
            // Non-ASCII Unicode case-folding equivalents (dotless 'ı', long 'ſ') are identifiers, not SQL keywords.
            assertEquals(0, ParsedSql.parse("SELECT doc ? row\u017F FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT f\u0131rst ? 'k' FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT t\u0131me ? 'k' FROM t").parameterCount());
        }

        @Test
        void testMalformedJsonOperandReportsPlainIllegalArgumentException() {
            // Public canFollowJsonQuestionOperator throws plain IllegalArgumentException (not private MalformedMarkerException).
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> ParsedSql.canFollowJsonQuestionOperator(":\uD800"));
            assertEquals(IllegalArgumentException.class, ex.getClass());
            assertNull(ex.getCause());
        }

        @Test
        void testMalformedJsonOperandNamesTheFullSql() {
            final IllegalArgumentException jsonFollowErr = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT doc ? :\uD800"));
            assertTrue(jsonFollowErr.getMessage().contains(" in: SELECT doc ? :\uD800"), jsonFollowErr.getMessage());
        }

        @Test
        void testJsonOperatorBeforeQuotedKey() {
            // "doc ? 'key'" is a JSON operator, not a positional binding.
            final ParsedSql json = ParsedSql.parse("SELECT doc ? 'key' FROM t");
            assertEquals(0, json.parameterCount());
            assertTrue(json.parameterizedSql().contains("doc ?"), json.parameterizedSql());
        }

        @ParameterizedTest(name = "[{index}] {0}")
        @MethodSource("postfixAndSubscriptBindings")
        void testPostfixClausesAndSubscripts(final String sql, final int count) {
            assertEquals(count, ParsedSql.parse(sql).parameterCount());
        }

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

        @ParameterizedTest(name = "Clause-like column in {0}")
        @ValueSource(strings = { "SELECT CASE WHEN offset ? 'x' THEN limit ? 'y' ELSE minus ? 'z' END", "SELECT * FROM t WHERE a IS DISTINCT FROM offset ? 'k'",
                "SELECT * FROM t WHERE a IS NOT DISTINCT FROM limit ? 'k'", "SELECT * FROM t WHERE NOT limit ? 'k'",
                "SELECT * FROM t GROUP BY id HAVING offset ? 'k'", "SELECT CASE LIMIT ? 'key' WHEN true THEN 1 END",
                "SELECT * FROM t WHERE name LIKE offset ? 'x'", "SELECT * FROM t WHERE name ILIKE limit ? 'x'", "SELECT range ? 'key', groups ? 'value'" })
        void testClauseKeywordsCanNameJsonOperands(final String sql) {
            assertBindings(sql);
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

        private static Stream<Arguments> postfixAndSubscriptBindings() {
            return Stream.of(Arguments.of("SELECT ARRAY[?, ] FROM t", 1), Arguments.of("SELECT * FROM t WHERE name ILIKE ? COLLATE \"C\"", 1),
                    Arguments.of("SELECT sum(x) OVER (ORDER BY d RANGE BETWEEN ? PRECEDING AND ? FOLLOWING) FROM t", 2),
                    Arguments.of("SELECT ?::line FROM t", 1), Arguments.of("SELECT sum(x) OVER (ORDER BY d RANGE ?) FROM t", 1));
        }

        @Test
        void testQuestionMarkOperatorAndKeywordEdgeCases() {
            final String nestedDistinct = "SELECT DISTINCT ON ((SELECT DISTINCT ON ((SELECT DISTINCT ON (id) ? FROM t)) a FROM u)) b FROM v";
            assertBindings(nestedDistinct, nestedDistinct.indexOf('?'));
            assertEquals(1, ParsedSql.parse("SELECT DISTINCT ON (a ]) ? FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT DISTINCT ON (id) offset ? 'k' FROM t").parameterCount());

            for (final String sql : List.of("SELECT doc ? LEFT", "SELECT first GLOB ? FORMAT JSON FROM t", "SELECT a OPERATOR(@?) ? FROM t",
                    "SELECT doc OPERATOR(pg_catalog . ?) ? FROM t", "SELECT sum(x) OVER (ORDER BY d RANGE ? [1] FOLLOWING) FROM t",
                    "SELECT RANGE ? ; 1 PRECEDING", "SELECT RANGE ? , 1 PRECEDING", "SELECT FIRST 10 SKIP ? id FROM t", "SELECT a FROM t AS OF SCN ? x")) {
                assertBindings(sql, sql.lastIndexOf('?'));
            }

            for (final String sql : List.of("SELECT t. OPERATOR(?) ? 'k' FROM t", "SELECT OPERATOR(?) ? 'k' FROM t")) {
                assertBindings(sql, sql.indexOf('?'));
            }

            final String spacedOp = "SELECT ARRAY[OPERATOR(? ?) ? 'k'] FROM t";
            assertBindings(spacedOp, spacedOp.indexOf('?'), spacedOp.indexOf('?', spacedOp.indexOf('?') + 1));
            final String spacedOuterOp = "SELECT doc OPERATOR(? ?) ? 'k' FROM t";
            assertBindings(spacedOuterOp, spacedOuterOp.indexOf('?'), spacedOuterOp.indexOf('?', spacedOuterOp.indexOf('?') + 1));

            final String rangeSubscriptBracket = "SELECT ARRAY[(SELECT sum(x) OVER (ORDER BY d RANGE ? [1] FOLLOWING) FROM t)]";
            assertBindings(rangeSubscriptBracket, rangeSubscriptBracket.indexOf('?'));

            final String setKeyword = "SELECT /* c */ a SET ? b FROM t";
            assertOffsets(setKeyword, setKeyword.indexOf('?'));

            for (final String sql : List.of("SELECT t. glob ? 'k' FROM t", "SELECT fn(LEADING ? 'k') FROM t", "SELECT OPERATOR(x) ? 'k' FROM t",
                    "SELECT ( + ) ? 'k' FROM t", "SELECT RANGE ? GROUPS 1 PRECEDING FROM t", "SELECT /* c */ + GLOB ?|| 'a' FROM t",
                    "SELECT a FROM t AS OF other ? 'k'")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }

            assertFalse(ParsedSql.canFollowJsonQuestionOperator(null));
            assertFalse(ParsedSql.canFollowJsonQuestionOperator(""));
            assertFalse(ParsedSql.canFollowJsonQuestionOperator("?foo"));
            for (final String word : List.of("OR", "ON", "END", "WHERE", "GROUP", "INTO", "FULL", "INNER", "CROSS", "OUTER", "WINDOW", "COLLATE", "NATURAL")) {
                assertFalse(ParsedSql.canFollowJsonQuestionOperator(word), word);
            }
            for (final String word : List.of(".5", "123")) {
                assertTrue(ParsedSql.canFollowJsonQuestionOperator(word), word);
            }

            for (final String lhs : List.of("#{ }", "_col", "`col`", ".5", "1.")) {
                assertEquals(0, ParsedSql.parse("SELECT " + lhs + " ? 'k' FROM t").parameterCount(), lhs);
            }
            for (final String lhs : List.of(":", ":1")) {
                final String sql = "SELECT " + lhs + " ? 'k' FROM t";
                assertBindings(sql, sql.indexOf('?'));
            }
            for (final String lhs : List.of("a.", "$.")) {
                assertEquals(0, ParsedSql.parse("SELECT " + lhs + " xor ? 'k' FROM t").parameterCount(), lhs);
            }
            final String numericDotXor = "SELECT 1. xor ? 'k' FROM t";
            assertBindings(numericDotXor, numericDotXor.indexOf('?'));
            for (final String kw : List.of("DIV", "MOD", "ILIKE", "RLIKE", "REGEXP", "ESCAPE")) {
                final String sql = "SELECT a " + kw + " ? b FROM t";
                assertBindings(sql, sql.indexOf('?'));
            }
        }
    }

    @Nested
    class RowLimitBindings {

        @Test
        void testUnparenthesizedParameterizedTopEndsTheRowLimit() {
            for (final String sql : List.of("SELECT TOP ? PERCENT ? x FROM t", "SELECT TOP ? WITH TIES ? x FROM t", "SELECT TOP ? PERCENT ?-1 x FROM t",
                    "SELECT DISTINCT TOP ? PERCENT ? x FROM t", "SELECT TOP (?) PERCENT ? x FROM t")) {
                assertEquals(2, ParsedSql.parse(sql).parameterCount(), sql);
            }

            // A column after the row limit is still the left operand of a JSON operator.
            assertEquals(1, ParsedSql.parse("SELECT TOP ? doc ? 'k' FROM t").parameterCount());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT TOP #{ n } PERCENT ? x FROM t"));
        }

        @Test
        void testParseJsonKeysNamedLikePaginationKeywords() {
            for (final String key : List.of("first", "last", "next", "row", "rows", "lower(tag_key)", "'key'")) {
                final String sql = "SELECT minus ? " + key + " FROM docs WHERE has_tag = (minus ? " + key + ") AND id = ?";
                assertArrayEquals(new int[] { sql.lastIndexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets(), sql);
                assertEquals(List.of(3), new SubQuery(sql, List.of(3)).parameters(), sql);
            }
            assertEquals(2, ParsedSql.parse("SELECT id FROM t OFFSET ? ROWS FETCH NEXT ? ROWS ONLY").parameterCount());
        }

        // In the ambiguous "SELECT skip ? x", a dollar-quoted key reads the '?' as a JSON operator, as 'k', E'k', N'k' and
        // U&'k' do; it was counted as the Firebird row-skip binding. A positional $1 is no dollar quote.
        @Test
        void testSelectSkipBeforeDollarQuotedKeyIsJsonOperator() {
            assertEquals(0, ParsedSql.parse("SELECT skip ? $$k$$ FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT skip ? $tag$k$tag$ FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT skip ? $_t1$k$_t1$ FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT skip ? $1 FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT SKIP ? id FROM t").parameterCount());
        }

        // An empty or blank "#{}" (kept as text, never bound) counted as a MyBatis marker, which settled the
        // ambiguous "SELECT skip ? id" as a JSON operator instead of a positional placeholder.
        @Test
        void testParse_EmptyIbatisBracesDoNotSettleSelectSkipAsJsonOperator() {
            assertEquals(1, ParsedSql.parse("SELECT skip ? id FROM t WHERE c = #{}").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT skip ? id FROM t WHERE c = #{ }").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT skip ? id FROM t WHERE c = ARRAY[#{}]").parameterCount());

            final ParsedSql named = ParsedSql.parse("SELECT skip ? id FROM t WHERE c = #{k}");
            assertEquals(List.of("k"), named.namedParameters());
            assertEquals(1, named.parameterCount());
        }

        // A row-limit prefix ends like DISTINCT ON (...): the '?' after it is the first select item.
        @Test
        void testPlaceholderAfterRowLimitPrefixIsCounted() {
            for (final String sql : List.of("SELECT TOP 10 ? x FROM t", "SELECT TOP (10) ? x FROM t", "SELECT FIRST 10 ? x FROM t",
                    "SELECT DISTINCT TOP 5 ? x FROM t",
                    // PERCENT and WITH TIES end the row limit too.
                    "SELECT TOP (10) PERCENT ? x FROM t", "SELECT TOP 10 PERCENT ? x FROM t", "SELECT TOP (10) WITH TIES ? x FROM t ORDER BY id",
                    "SELECT TOP 10 PERCENT WITH TIES ? x FROM t ORDER BY id", "SELECT TOP (@n) WITH TIES ? x FROM t ORDER BY id",
                    "SELECT TOP (10) /* c */ PERCENT /* c */ ? x FROM t")) {
                assertOffsets(sql, sql.indexOf('?'));
            }

            // A marker as the count: "TOP (?)" is a row limit as well.
            for (final String sql : List.of("SELECT TOP (?) ? x FROM t", "SELECT TOP (?) PERCENT ? x FROM t",
                    "SELECT TOP ( ? ) WITH TIES ? x FROM t ORDER BY id")) {
                assertOffsets(sql, sql.indexOf('?'), sql.lastIndexOf('?'));
            }
            final ParsedSql named = ParsedSql.parse("SELECT TOP (:n) PERCENT :v x FROM t");
            assertEquals("SELECT TOP (?) PERCENT ? x FROM t", named.parameterizedSql());
            assertEquals(List.of("n", "v"), named.namedParameters());
            assertEquals(List.of("n", "v"), ParsedSql.parse("SELECT TOP (#{n}) WITH TIES #{v} x FROM t ORDER BY id").namedParameters());

            // PERCENT and TIES elsewhere are ordinary words: "doc ? 'k'" after them is still a JSON operator.
            for (final String sql : List.of("SELECT percent ? 'k' FROM t", "SELECT a, ties ? 'k' FROM t", "SELECT TOP (10) a, percent ? 'k' FROM t",
                    "SELECT TOP (10) PERCENT doc ? 'k' FROM t")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }

        @Test
        void testTopExpressionsAndCompactFirstSelectItem() {
            for (final String sql : List.of("SELECT TOP (10.5) PERCENT ? x FROM t", "SELECT TOP (1 + 2 * (3 - 1)) ? x FROM t", "SELECT TOP 10 ?-1 FROM t",
                    "SELECT FIRST 10 ?-1 FROM t", "SELECT TOP (10) ?&1 FROM t", "SELECT TOP (10) ?|1 FROM t",
                    "SELECT TOP 10 PERCENT WITH TIES ?-1 FROM t ORDER BY id", "SELECT TOP ((SELECT count(*) FROM s)) ? x FROM t",
                    "SELECT TOP (SELECT count(*) FROM s) ? x FROM t", "SELECT FIRST (10) ? x FROM t", "SELECT TOP 10.5 PERCENT ? x FROM t",
                    "SELECT FIRST 10 SKIP 5 ? x FROM t", "SELECT SKIP 5 FIRST 10 ? x FROM t", "SELECT FIRST (2+1) SKIP (2) ? x FROM t",
                    "SELECT TOP (1) ? \"a.b\" FROM t", "SELECT TOP (1) ? [a.b] FROM t")) {
                assertOffsets(sql, sql.indexOf('?'));
            }
            for (final String sql : List.of("SELECT TOP ((?)) ? x FROM t", "SELECT TOP (1 + ?) ? x FROM t", "SELECT TOP (?) ?-1 FROM t",
                    "SELECT TOP (1) ?-1 FROM t WHERE id=?", "SELECT TOP 1 ?-? FROM t", "SELECT TOP (CAST(? AS int)) ? x FROM t",
                    "SELECT TOP (CEILING(? * 0.1)) PERCENT ? x FROM t", "SELECT FIRST ? ? x FROM t", "SELECT FIRST (10) SKIP ? ? id FROM t")) {
                assertOffsets(sql, sql.indexOf('?'), sql.lastIndexOf('?'));
            }
            final String skip = "SELECT FIRST ? SKIP ? ? id FROM t";
            assertOffsets(skip, skip.indexOf('?'), skip.indexOf('?', skip.indexOf('?') + 1), skip.lastIndexOf('?'));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT TOP (1) ?-1 FROM t WHERE id=:id"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT TOP (:n) ? x FROM t"));
        }

        @Test
        void testTopFunctionWithParameterizedJsonOperands() {
            final ParsedSql named = ParsedSql.parse("SELECT top(:n) ? :key FROM t");
            assertEquals(List.of("n", "key"), named.namedParameters());
            assertEquals("SELECT top(?) ? ? FROM t", named.parameterizedSql());
            assertEquals(List.of("n"), ParsedSql.parse("SELECT top(:n) ? doc.key FROM t").namedParameters());
            assertEquals(List.of("n", "key"), ParsedSql.parse("SELECT top(#{n}) ? lower(#{key}) FROM t").namedParameters());
            for (final String sql : List.of("SELECT top(?) ? 'key' FROM t", "SELECT top(?) ?| ARRAY['a'] FROM t", "SELECT top(?) ?& ARRAY['a'] FROM t")) {
                assertOffsets(sql, sql.indexOf('?'));
            }
            final String positional = "SELECT top(?) ? ? FROM t";
            assertOffsets(positional, positional.indexOf('?'), positional.lastIndexOf('?'));
        }

        // "top(1)" can also be a PostgreSQL function, whose jsonb
        // result a compact '?|' or '?&' tests.
        @Test
        void testCompactJsonOperatorAfterTopGroupIsNotAPlaceholder() {
            for (final String sql : List.of("SELECT top(1) ?| ARRAY['a'] FROM t", "SELECT top(1) ?& ARRAY['a'] FROM t",
                    "SELECT TOP (1) ?| ARRAY['a'] FROM t")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
                final ParsedSql named = ParsedSql.parse(sql + " WHERE id = :id");
                assertEquals(List.of("id"), named.namedParameters(), sql);
                assertTrue(named.parameterizedSql().contains("?| ARRAY") || named.parameterizedSql().contains("?& ARRAY"), sql);
            }
        }

        // TOP and FIRST end a select prefix only right after SELECT, SELECT DISTINCT or SELECT ALL; elsewhere they can name
        // a PostgreSQL function whose jsonb result is tested with '?'.
        @Test
        void testFunctionNamedTopOrFirstKeepsJsonQuestionOperator() {
            assertEquals(List.of("id"), ParsedSql.parse("SELECT * FROM t WHERE top(doc) ? 'k' AND id = :id").namedParameters());
            assertEquals(List.of("id"), ParsedSql.parse("SELECT * FROM t WHERE first(doc) ? 'k' AND id = :id").namedParameters());
            // SQL Server's TOP (n) holds only a count, so a group with a column is a function call even right after SELECT.
            assertEquals(List.of("id"), ParsedSql.parse("SELECT top(doc) ? 'k', a FROM t WHERE id = :id").namedParameters());
            for (final String sql : List.of("SELECT top(doc) ? 'k' FROM t", "SELECT DISTINCT top (t.doc) ? 'k' FROM t", "SELECT * FROM t WHERE top(doc) ? 'k'",
                    "SELECT * FROM t WHERE top (doc) ?| ARRAY['a']", "SELECT count(DISTINCT top(doc) ? 'k') FROM t", "SELECT * FROM t WHERE x = first 10 ? 'k'",
                    "SELECT a, top (2) ? 'k' FROM t")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }

            for (final String sql : List.of("SELECT ALL TOP 5 ? x FROM t", "SELECT DISTINCT TOP (5) ? x FROM t", "SELECT /* c */ TOP (5) ? x FROM t",
                    "SELECT TOP (@n) ? x FROM t", "SELECT TOP( 5 /* c */ ) ? x FROM t", "SELECT a FROM t WHERE x IN (SELECT TOP (1) ? FROM u)")) {
                assertOffsets(sql, sql.indexOf('?'));
            }
        }

        @Test
        void testSkipColumnBeforeJsonOperatorsDoesNotIntroduceRowLimit() {
            // PostgreSQL JSONB '?|' and '?&' after 'skip' are operators, not Firebird SKIP placeholders.
            assertEquals(0, ParsedSql.parse("SELECT skip ?| ARRAY['a'] FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT skip ?& ARRAY['a'] FROM t").parameterCount());
        }

        @Test
        void testTopAndFirstKeepProjectionBindingsSeparateFromRowLimits() {
            // Split MyBatis row-limit markers, TOP (@@ROWCOUNT), and backtick-quoted dotted alias after TOP.
            final ParsedSql topSplitMyBatis = ParsedSql.parse("SELECT top(10) ? #{ key } FROM t");
            assertEquals(List.of("key"), topSplitMyBatis.namedParameters());
            assertEquals(1, topSplitMyBatis.parameterCount());

            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT FIRST #{ n } ? 'k' FROM t"));
            assertEquals(1, ParsedSql.parse("SELECT TOP (@@ROWCOUNT) ? x FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT TOP (1) ? `a.b` FROM t").parameterCount());
        }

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

        @Test
        void testBareHashBeforeNonPlaceholderLimitAndNestedGroups() {
            for (final String sql : List.of("SELECT a FROM t WHERE id = ?\n#\nLIMIT 5", "SELECT a FROM t WHERE id = ?\n#\nLIMIT",
                    "SELECT a FROM t WHERE id = ?\n#", "SELECT /* c */ TOP (? + (", "SELECT /* c */ TOP (? + @", "SELECT /* c */ TOP (? + x")) {
                assertOffsets(sql, sql.indexOf('?'));
            }

            for (final String sql : List.of("SELECT TOP ((SELECT TOP ((SELECT TOP (5) ? x FROM t)) a FROM u)) b FROM v", "SELECT TOP (@ n) ? FROM t",
                    "SELECT TOP (#{ }) ? FROM t", "SELECT TOP (CEILING(1.5)) ? FROM t", "SELECT top(1) ?", "SELECT top(1) ? alias")) {
                assertBindings(sql, sql.indexOf('?'));
            }

            for (final String sql : List.of("SELECT TOP (( ? + 1 )) ? FROM t", "SELECT TOP (?-1) ? FROM t")) {
                assertBindings(sql, sql.indexOf('?'), sql.lastIndexOf('?'));
            }

            assertEquals(1, ParsedSql.parse("SELECT TOP (1 ]) ? FROM t").parameterCount());

            for (final String sql : List.of("SELECT TOP (10) WITH x ? 'k' FROM t", "SELECT TOP (()) ? 'k' FROM t", "SELECT TOP (col) ? 'k' FROM t",
                    "SELECT TOP (1x) ? 'k' FROM t", "SELECT TOP (.) ? 'k' FROM t", "SELECT TOP (::int) ? 'k' FROM t", "SELECT skip ? a_1'x' FROM t")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }

            for (final String rhs : List.of("#{ }", "$$k$$", "(k)", "t.k", "fn(x)", "t .k")) {
                assertEquals(0, ParsedSql.parse("SELECT top(1) ? " + rhs + " FROM t").parameterCount(), rhs);
            }
            for (final String rhs : List.of("\"t.k\"", "[t.k]", "`t.k`")) {
                final String sql = "SELECT top(1) ? " + rhs + " FROM t";
                assertBindings(sql, sql.indexOf('?'));
            }
            for (final String rhs : List.of("$'a'", "&'a'", "1'a'", "a-b'x'")) {
                final String sql = "SELECT skip ? " + rhs + " FROM t";
                assertBindings(sql, sql.indexOf('?'));
            }
        }
    }

    @Nested
    class PatternAndCharsetOperands {

        @Test
        void testParseGlobAndMatchOperandsKeepTheirBindings() {
            for (final String operator : List.of("GLOB", "NOT GLOB", "match", "NOT MATCH")) {
                for (final String expression : List.of("name " + operator + " ?||'*'", "lower(name) " + operator + " ? COLLATE NOCASE")) {
                    final String sql = "SELECT ? FROM files WHERE " + expression;
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(sql, parsed.parameterizedSql(), sql);
                    assertEquals(2, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                }
            }

            // The same words may be column names before a PostgreSQL JSON existence operator.
            for (final String column : List.of("glob", "match", "NOT glob", "t. match", "DISTINCT ON (id) glob", "DISTINCT ON (id) NOT glob")) {
                final String sql = "SELECT " + column + " ? 'key' FROM files WHERE id = :id";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(sql.replace(":id", "?"), parsed.parameterizedSql(), sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
            }
        }

        @Test
        void testParseGlobAndMatchOperandsWithOperatorPrefixes() {
            for (final String column : List.of("match", "glob", "NOT match", "NOT glob")) {
                for (final String prefix : List.of("?||", "? || ", "?|| /* key */ ", "?-", "? - ")) {
                    final String sql = "SELECT " + prefix + column + " ? 'key' FROM docs";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.indexOf('?') }, parsed.positionalParameterOffsets(), sql);
                    assertEquals(List.of("{}"), new SubQuery(sql, List.of("{}")).parameters(), sql);
                }
                for (final String prefix : List.of("doc || ", "doc OPERATOR(pg_catalog.||) ", "doc OPERATOR(pg_catalog . =) ")) {
                    final String sql = "SELECT " + prefix + column + " ? 'key' FROM docs WHERE id = :id";
                    assertEquals(List.of("id"), ParsedSql.parse(sql).namedParameters(), sql);
                }
                final String pattern = "SELECT ? " + column + " ?||'*' FROM docs";
                assertEquals(2, ParsedSql.parse(pattern).parameterCount(), pattern);
                assertEquals(1, ParsedSql.parse("SELECT lower(name) " + column + " ?||'*' FROM docs").parameterCount(), column);
            }
        }

        @Test
        void testParsePatternOperandsBeforeImplicitResultAliases() {
            for (final String expression : List.of("first GLOB ? hit", "last MATCH ? found", "row NOT MATCH ? /* alias */ \"is hit\"",
                    "first NOT GLOB ? [pattern]", "last GLOB ? AS hit")) {
                final String sql = "SELECT " + expression + " FROM docs";
                assertArrayEquals(new int[] { sql.indexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets(), sql);
                assertEquals(List.of("A*"), new SubQuery(sql, List.of("A*")).parameters(), sql);
            }
            for (final String prefix : List.of("SELECT", "SELECT NOT", "SELECT DISTINCT", "SELECT DISTINCT ON (id)", "SELECT ?||")) {
                final String sql = prefix + " match ? tag_key FROM docs";
                assertEquals(prefix.contains("?") ? 1 : 0, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }

        @Test
        void testParsePatternOperandsNamedLikeClauseWords() {
            // SQLite's two-argument JSON_OBJECT can contain a column named key. It is
            // distinct from the KEY prefix in a standard SQL/JSON key-value entry.
            for (final String sql : List.of("SELECT json_object('hit', key GLOB ?||'*') FROM t", "SELECT first NOT GLOB ? COLLATE NOCASE FROM t",
                    "SELECT last MATCH ?||'*' FROM t", "SELECT row NOT MATCH ? COLLATE NOCASE FROM t", "SELECT xor GLOB ?||'*' FROM t")) {
                assertArrayEquals(new int[] { sql.indexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets(), sql);
                final ParsedSql named = ParsedSql.parse(sql.replace("?", ":pattern"));
                assertEquals(List.of("pattern"), named.namedParameters(), sql);
                assertEquals(sql, named.parameterizedSql(), sql);
            }
        }

        // MySQL's BINARY takes a value on its right, so the '?' after it is a placeholder, whatever word follows.
        @Test
        void testPlaceholderAfterMySqlBinaryIsCounted() {
            for (final String sql : List.of("SELECT * FROM a JOIN b ON a.k = b.k AND b.name = BINARY ? LEFT JOIN c ON c.id = a.id",
                    "SELECT * FROM a JOIN b ON b.name = BINARY ? INNER JOIN c ON c.id = a.id", "SELECT * FROM t WHERE name LIKE BINARY ? ESCAPE '|'",
                    "SELECT * FROM t WHERE name = BINARY ? COLLATE utf8mb4_bin", "SELECT BINARY ? INTO @v")) {
                assertOffsets(sql, sql.indexOf('?'));
            }
        }

        // The statement tokenizer keeps a keyword glued to a quote in one token ("ESCAPE'|'", "THEN'a'"); after a MySQL
        // charset introducer the '?' before it is still a placeholder, as with a space.
        @Test
        void testCharsetIntroducedPlaceholderBeforeKeywordGluedToQuote() {
            for (final String sql : List.of("SELECT a FROM t WHERE name LIKE _utf8mb4 ? ESCAPE'|'",
                    "SELECT a FROM t WHERE name = _utf8mb4 ? COLLATE'utf8mb4_bin'", "SELECT CASE WHEN name = _utf8mb4 ? THEN'a' ELSE'b' END FROM t",
                    "SELECT _utf8mb4 ? AS'x' FROM t", "SELECT _utf8mb4 ? AS`x` FROM t", "SELECT a FROM t WHERE name = _utf8mb4 ? AND'x' = b",
                    "SELECT a FROM t WHERE name LIKE _utf8mb4 ? ESCAPE CHAR(124)", "SELECT a FROM t WHERE name LIKE _utf8mb4 ? ESCAPE _utf8mb4 '|'",
                    "SELECT ARRAY[_x ? ESCAPE E'k'] FROM t")) {
                assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
            }

            // Prefixed and typed literals, and a column or function named escape, still follow a JSON operator.
            for (final String sql : List.of("SELECT a FROM t WHERE doc ? E'k'", "SELECT a FROM t WHERE doc ? text'k'", "SELECT a FROM t WHERE doc ? U&'k'",
                    "SELECT a FROM t WHERE doc ? escape || 'x'", "SELECT a FROM t WHERE doc ? escape(x)", "SELECT a FROM t WHERE doc ? escape AND (a = b)",
                    "SELECT a FROM t WHERE doc ? escape IN (1, 2)", "SELECT ARRAY[doc ? E'k'] FROM t")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }

        @Test
        void testCharsetOperatorGluedToItsQuotedOperand() {
            for (final String operator : List.of("MOD", "mod", "SOUNDS LIKE", "sounds like", "SOUNDS /* ok */ LIKE")) {
                for (final String gap : List.of("", " ")) {
                    final String sql = "SELECT _utf8mb4 ? " + operator + gap + "'2'";
                    assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
                    assertEquals(List.of("x"), new SubQuery(sql, List.of("x")).parameters(), sql);
                }
            }
            assertEquals(0, ParsedSql.parse("SELECT doc ? mod FROM t").parameterCount());
        }

        // DIV, MOD, REGEXP and RLIKE are reserved in MySQL; SOUNDS LIKE and MEMBER OF are MySQL-only operators.
        @Test
        void testCharsetIntroducedPlaceholderBeforeMySqlKeywordOperator() {
            for (final String sql : List.of("SELECT a FROM t WHERE name = _utf8mb4 ? REGEXP 'x'", "SELECT a FROM t WHERE _utf8mb4 ? RLIKE name",
                    "SELECT a FROM t WHERE name = _utf8mb4 ? DIV 2", "SELECT a FROM t WHERE name = _utf8mb4 ? MOD 2",
                    "SELECT a FROM t WHERE _utf8mb4 ? SOUNDS LIKE name", "SELECT a FROM t WHERE _utf8mb4 ? MEMBER OF (j)",
                    "SELECT a FROM t WHERE _utf8mb4 ? REGEXP'x'", "SELECT a FROM t WHERE _utf8mb4 ? NOT REGEXP name")) {
                assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
            }

            // A call, a column without a right operand, or an operand other than a charset introducer keeps the JSON operator.
            for (final String sql : List.of("SELECT a FROM t WHERE doc ? mod(a, 2)", "SELECT a FROM t WHERE _c ? mod(a, 2)", "SELECT _c ? regexp FROM t",
                    "SELECT doc ? div x FROM t", "SELECT doc ? regexp FROM t", "SELECT a FROM t WHERE doc ? sounds")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }

        // Only MySQL's own charset names are introducers: "_doc" is an ordinary PostgreSQL column, so "_doc ? div hits" is the
        // JSON operator with a column operand ("div") aliased "hits", not a placeholder mixed with ":id".
        @Test
        void testUnderscoreColumnBeforeMySqlKeywordWordIsNotCharsetIntroducer() {
            for (final String sql : List.of("SELECT _doc ? div hits FROM t WHERE id = :id", "SELECT _doc ? regexp hits FROM t WHERE id = :id",
                    "SELECT _x ? mod m FROM t WHERE id = :id", "SELECT _utf8mb4x ? div hits FROM t WHERE id = :id",
                    "SELECT _utf ? rlike hits FROM t WHERE id = :id")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
                assertEquals(1, parsed.parameterCount(), sql);
            }

            assertEquals(1, ParsedSql.parse("SELECT _doc ? div hits FROM t WHERE id = ?").parameterCount());

            // Every MySQL charset name, in any case, still introduces the placeholder.
            for (final String charset : List.of("_utf8mb4", "_UTF8MB4", "_utf8", "_utf8mb3", "_latin1", "_binary", "_ascii", "_gbk", "_hp8", "_macroman",
                    "_armscii8", "_utf16le", "_gb18030", "_Big5", "_sjis", "_ucs2", "_utf32", "_koi8r")) {
                assertEquals(1, ParsedSql.parse("SELECT a FROM t WHERE name = " + charset + " ? DIV 2").parameterCount(), charset);
                assertEquals(1, ParsedSql.parse("SELECT a FROM t WHERE name = " + charset + " ? REGEXP 'x'").parameterCount(), charset);
            }
        }

        // After a charset introducer, DIV/MOD/REGEXP/RLIKE take any MySQL right operand: signed, negated, parenthesized or a
        // user variable. Without an introducer, "doc ? mod(a, 2)" stays a JSON operator before a call.
        @Test
        void testCharsetIntroducedPlaceholderBeforeKeywordOperatorWithUnaryOrParenthesizedOperand() {
            for (final String sql : List.of("SELECT _utf8mb4 ? DIV -2", "SELECT _utf8mb4 ? DIV +2", "SELECT _utf8mb4 ? MOD (n + 1)", "SELECT _utf8mb4 ? DIV ~n",
                    "SELECT _utf8mb4 ? MOD @v", "SELECT _utf8mb4 ? DIV !b", "SELECT a FROM t WHERE _latin1 ? REGEXP (b)",
                    "SELECT a FROM t WHERE _binary ? RLIKE -1", "SELECT _utf8mb4 ? mod /* c */ -2", "SELECT _utf8mb4 ? DIV 2", "SELECT _utf8mb4 ? MOD 3",
                    "SELECT _utf8mb4 ? DIV n")) {
                assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
            }

            for (final String sql : List.of("SELECT a FROM t WHERE doc ? mod(a, 2)", "SELECT a FROM t WHERE _c ? mod(a, 2)", "SELECT doc ? div -2 FROM t",
                    "SELECT _utf8mb4 ? regexp FROM t", "SELECT _utf8mb4 ? div")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }

        @Test
        void testCompactAndSpacedQualifiedCharsetNamesKeepJsonOperator() {
            for (final String qualifier : List.of("t.", "t. ", "t . ", "t . /* gap */ ")) {
                for (final String operand : List.of("div hits", "regexp hits", "mod(a, 2)")) {
                    final String sql = "SELECT " + qualifier + "_utf8mb4 ? " + operand + " FROM t WHERE id = :id";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(List.of("id"), parsed.namedParameters(), sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                }
            }
            assertEquals(1, ParsedSql.parse("SELECT _utf8mb4 ? DIV 2").parameterCount());
        }

        @Test
        void testLikeCharsetMarkerBeforeParenthesizedEscape() {
            final String prefix = "SELECT name FROM t WHERE name LIKE _utf8mb4 ? ESCAPE ";
            for (final String escape : List.of("('|')", "(CHAR(124))", "((CHAR(124)))", "/* gap */ ('!')")) {
                assertEquals(1, ParsedSql.parse(prefix + escape).parameterCount(), escape);
            }
            assertEquals(2, ParsedSql.parse(prefix + "(?)").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT doc ? escape(x) FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT _utf8mb4 ? escape(x) FROM t").parameterCount());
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

        @Test
        void testMySqlKeywordOperatorAndEscapeClauseEdgeCases() {
            for (final String sql : List.of("SELECT _utf8mb4 ? SOUNDS LIKE'abc' FROM t", "SELECT doc ? escape _utf8mb4 'x' FROM t")) {
                assertBindings(sql, sql.indexOf('?'));
            }

            for (final String sql : List.of("SELECT _utf8mb4 ? SOUNDS LIKE1 FROM t", "SELECT _utf8mb4 ? MEMBER OF'abc' FROM t",
                    "SELECT _utf8mb4 ? SOUNDS OTHER FROM t", "SELECT _utf8mb4 ? SOUNDS TEST FROM t", "SELECT _utf8mb4 ? SOUNDS NO FROM t",
                    "SELECT a LIKE _utf8mb4 ? ESCAPE ::text FROM t", "SELECT doc ? escape _utf8mb4 x FROM t", "SELECT doc ? escape + (1) FROM t")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }

            for (final String keyword : List.of("SIMILAR", "OVERLAPS", "OPERATOR", "INTO", "INTERVAL")) {
                assertEquals(0, ParsedSql.parse("SELECT doc ? escape " + keyword + " (1) FROM t").parameterCount(), keyword);
            }
        }
    }

    @Nested
    class SqlJsonExpressions {

        @Test
        void testParse_JsonFormatFunctionPreservesOperandBindings() {
            for (final boolean grouped : new boolean[] { false, true }) {
                final String prefix = grouped ? "SELECT ARRAY[" : "SELECT ";
                final String suffix = grouped ? "] FROM t" : " FROM t";

                for (final String expression : List.of(":payload ? format('%s', :key)", "#{payload} ? format('%s', #{key})")) {
                    final ParsedSql parsed = ParsedSql.parse(prefix + expression + suffix);
                    assertEquals(prefix + "? ? format('%s', ?)" + suffix, parsed.parameterizedSql());
                    assertEquals(List.of("payload", "key"), parsed.namedParameters());
                    assertEquals(2, parsed.parameterCount());
                    assertArrayEquals(new int[0], parsed.positionalParameterOffsets());
                }

                final String positionalSql = prefix + "payload ? format('%s', ?)" + suffix;
                final ParsedSql positional = ParsedSql.parse(positionalSql);
                assertEquals(1, positional.parameterCount());
                assertArrayEquals(new int[] { positionalSql.lastIndexOf('?') }, positional.positionalParameterOffsets());
            }
        }

        @Test
        void testParse_ParenthesizedJsonArrayQueryKeepsQueryScope() {
            for (final String query : List.of("(SELECT 1) UNION SELECT 1 FROM t JOIN u JOIN v ON v.payload ? NULL ON NULL",
                    "((SELECT 1)) UNION SELECT 1 FROM t JOIN u JOIN v ON v.payload ? NULL ON NULL")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String expression = "JSON_ARRAY(" + query + ")";
                    final String sql = grouped ? "SELECT ARRAY[" + expression + "]" : "SELECT " + expression;
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(0, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);
                    assertEquals(List.of("other"), ParsedSql.parse(sql + ", :other").namedParameters(), sql);
                }
            }

            // A scalar subquery can instead be the first value in a constructor's value list.
            final String values = "SELECT JSON_ARRAY((SELECT 1), ? NULL ON NULL)";
            assertEquals(1, ParsedSql.parse(values).parameterCount());
            assertArrayEquals(new int[] { values.indexOf('?') }, ParsedSql.parse(values).positionalParameterOffsets());
        }

        @Test
        void testParse_SqlJsonClauseKeywordsKeepPlaceholdersCountable() {
            // Inside a SQL/JSON constructor, NULL ON NULL, ABSENT ON NULL and FORMAT JSON begin clauses
            // after the value. Their word-shaped tokens must not turn that value's marker into an operator.
            for (final String clause : List.of("NULL ON NULL", "ABSENT ON NULL", "FORMAT JSON")) {
                final String bare = "SELECT JSON_OBJECT('k' VALUE ? " + clause + ") FROM t";
                assertEquals(1, ParsedSql.parse(bare).parameterCount(), bare);

                final String grouped = "SELECT ARRAY[JSON_OBJECT('k' VALUE ? " + clause + ")]";
                assertEquals(1, ParsedSql.parse(grouped).parameterCount(), grouped);
            }

            assertEquals(1, ParsedSql.parse("SELECT JSON_OBJECT(KEY 'k' VALUE ? ABSENT ON NULL) FROM t").parameterCount());
            assertEquals(List.of("v"), ParsedSql.parse("SELECT JSON_OBJECT('k' VALUE :v NULL ON NULL) FROM t").namedParameters());

            // The marker is a real parameter, so a named binding beside it is a genuine mix of styles.
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT JSON_OBJECT('k' VALUE ? NULL ON NULL), :other FROM t"));
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT ARRAY[JSON_OBJECT('k' VALUE ? NULL ON NULL), :other]"));

            // Outside the clause position, a column named like a clause keyword still carries the genuine operator.
            for (final String column : List.of("payload", "value", "format")) {
                assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE " + column + " ? 'key'").parameterCount(), column);
            }
        }

        @Test
        void testParse_SqlJsonClausePlaceholdersSurviveCommentsCaseAndNesting() {
            for (final String clause : List.of("null on null", "absent on null", "format json", "NULL /* gap */ ON NULL", "ABSENT -- gap\n ON NULL",
                    "FORMAT /* gap */ JSON")) {
                for (final String expression : List.of("json_object('k' value ? " + clause + ")",
                        "json_array(json_object('outer' value json_object('inner' value ? " + clause + ")))")) {
                    for (final boolean grouped : new boolean[] { false, true }) {
                        final String sql = grouped ? "SELECT ARRAY[" + expression + "] FROM t" : "SELECT " + expression + " FROM t";
                        final ParsedSql parsed = ParsedSql.parse(sql);
                        assertEquals(1, parsed.parameterCount(), sql);
                        assertArrayEquals(new int[] { sql.indexOf('?') }, parsed.positionalParameterOffsets(), sql);
                        assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql + " WHERE id = :id"), sql);
                        assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql + " WHERE id = #{id}"), sql);
                    }
                }
            }
        }

        @Test
        void testParse_SqlJsonQueryBodiesDoNotUseConstructorValueClauses() {
            // FORMAT is the right operand and JSON its output alias in these SELECT bodies, not an option.
            for (final String query : List.of("SELECT payload ? format JSON FROM t", "select payload ? FORMAT json from t",
                    "/* query */ SELECT payload ? format JSON FROM t",
                    "WITH source AS (SELECT payload, format FROM t) SELECT payload ? format JSON FROM source", "(SELECT payload ? format JSON FROM t)",
                    "SELECT payload ? /* operand */ format JSON FROM t")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String expression = "JSON_ARRAY(" + query + ")";
                    final String sql = grouped ? "SELECT ARRAY[" + expression + "]" : "SELECT " + expression;
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(0, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);

                    for (final String binding : List.of(":id", "#{id}")) {
                        final ParsedSql named = ParsedSql.parse(sql + " WHERE id = " + binding);
                        assertEquals(1, named.parameterCount(), sql);
                        assertEquals(List.of("id"), named.namedParameters(), sql);
                        assertArrayEquals(new int[0], named.positionalParameterOffsets(), sql);
                    }
                }
            }

            for (final String binding : List.of(":id", "#{id}")) {
                final String sql = "SELECT JSON_ARRAY(SELECT payload ? format JSON FROM t WHERE id = " + binding + ")";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
                assertEquals(sql.replace(binding, "?"), parsed.parameterizedSql(), sql);
                assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);
            }

            for (final String sql : List.of("SELECT JSON_ARRAY(SELECT payload ? format JSON FROM t WHERE id = ?)",
                    "SELECT JSON_ARRAY(SELECT JSON_OBJECT('k' VALUE ? FORMAT JSON) FROM t)", "SELECT JSON_ARRAY(SELECT JSON_ARRAY(? NULL ON NULL) FROM t)",
                    "SELECT JSON_OBJECT('query' VALUE JSON_ARRAY(SELECT payload ? format JSON FROM t), 'binding' VALUE ? FORMAT JSON)",
                    "SELECT JSON_ARRAY(JSON_ARRAY(SELECT payload ? format JSON FROM t), ? FORMAT JSON)")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql + " WHERE other = :other"), sql);
            }
        }

        @Test
        void testParse_SqlJsonUniquenessClausesKeepRealBindings() {
            for (final String clause : List.of("WITH UNIQUE KEYS", "WITHOUT UNIQUE KEYS", "WITH UNIQUE", "without /* gap */ unique keys")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String expression = "JSON_OBJECT('k' VALUE ? " + clause + ")";
                    final String sql = grouped ? "SELECT ARRAY[" + expression + "]" : "SELECT " + expression;
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.indexOf('?') }, parsed.positionalParameterOffsets(), sql);
                    assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql + ", :other"), sql);
                    assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql + ", #{other}"), sql);
                }
            }
        }

        @Test
        void testNestedJsonConstructorsRetainPlaceholderAndOperatorScopes() {
            final String sql = "SELECT " + "JSON_OBJECT(KEY ? VALUE JSON_ARRAY(".repeat(9) + "doc ? 'key', ?" + "))".repeat(9) + " FROM records";
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(10, parsed.parameterCount());
            assertEquals(List.of(), parsed.namedParameters());
            assertEquals(sql, parsed.parameterizedSql());
            final int[] expected = new int[10];
            int from = 0;
            for (int i = 0; i < 9; i++) {
                expected[i] = sql.indexOf("KEY ?", from) + 4;
                from = expected[i] + 1;
            }
            expected[9] = sql.indexOf(", ?", from) + 2;
            assertArrayEquals(expected, parsed.positionalParameterOffsets());
        }

        // In JSON_OBJECT(KEY ? VALUE ...) the key placeholder was read as a JSON '?' operator.
        @Test
        void testParse_jsonObjectKeyValuePlaceholders() {
            final ParsedSql parsed = ParsedSql.parse("SELECT JSON_OBJECT(KEY ? VALUE ?) FROM t");
            assertEquals(2, parsed.parameterCount());
            assertArrayEquals(new int[] { 23, 31 }, parsed.positionalParameterOffsets());
            assertEquals(1, ParsedSql.parse("SELECT JSON_OBJECTAGG(KEY ? VALUE col) FROM t").parameterCount());

            // Outside a constructor, a column named value keeps the JSON-operator reading.
            assertEquals(0, ParsedSql.parse("SELECT * FROM t WHERE payload ? value").parameterCount());
        }

        // A compact operator after a JSON_OBJECT KEY placeholder hid the key binding, and a column named value after '?' became a placeholder.
        @Test
        void testParse_jsonObjectKeyLeadsPlaceholderAndValueColumnStaysOperand() {
            for (final String sql : List.of("SELECT JSON_OBJECT(KEY ?||'_x' VALUE ?) FROM t", "SELECT JSON_OBJECT(KEY ?-1 VALUE ?) FROM t",
                    "SELECT JSON_OBJECT('a' VALUE 1, KEY ? VALUE ?) FROM t", "SELECT JSON_OBJECT(KEY ? VALUE ? ABSENT ON NULL) FROM t",
                    "SELECT ARRAY[JSON_OBJECT(KEY ?||'_x' VALUE ?)] FROM t")) {
                assertEquals(2, ParsedSql.parse(sql).parameterCount(), sql);
            }

            final ParsedSql parsed = ParsedSql.parse("SELECT ARRAY[JSON_OBJECT(KEY ? VALUE ?)] FROM t");
            assertEquals(2, parsed.parameterCount());
            assertArrayEquals(new int[] { 29, 37 }, parsed.positionalParameterOffsets());
            assertEquals(1, ParsedSql.parse("SELECT JSON_OBJECTAGG(KEY ? VALUE col) FROM t").parameterCount());

            // A column named value or key keeps the JSON-operator reading.
            for (final String sql : List.of("SELECT JSON_OBJECT('k' VALUE doc ? value) FROM t", "SELECT JSON_ARRAY(doc ? value) FROM t",
                    "SELECT JSON_ARRAYAGG(doc ? value) FROM t", "SELECT JSON_ARRAY(key ? 'x') FROM t", "SELECT JSON_OBJECT(KEY 'k' VALUE key ? 'x') FROM t",
                    "SELECT * FROM t WHERE key ? 'x'")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }

        // VALUE in JSON_OBJECT/JSON_OBJECTAGG was not recognized by leadsMarkerAsKeyword, so compact operators
        // or postfix clauses after "VALUE ?" (e.g. "VALUE ?||'_x'", "VALUE ?-1") were misclassified as JSON '?' operators.
        @Test
        void testParse_jsonObjectValueKeywordLeadsPlaceholderUnlessColumnOperand() {
            for (final String sql : List.of("SELECT JSON_OBJECT('k' VALUE ?||'_x') FROM t", "SELECT JSON_OBJECT('k' VALUE ?-1) FROM t",
                    "SELECT JSON_OBJECT('k' VALUE ? COLLATE \"C\") FROM t", "SELECT JSON_OBJECTAGG(k VALUE ?||'_x') FROM t",
                    "SELECT ARRAY[JSON_OBJECT('k' VALUE ?||'_x')] FROM t")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.indexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }

            for (final String sql : List.of("SELECT JSON_OBJECT(KEY ? VALUE ?||'_x') FROM t", "SELECT JSON_OBJECT(KEY ?||'_k' VALUE ?||'_v') FROM t",
                    "SELECT JSON_OBJECT('k' VALUE ?-1, 'm' VALUE ?||'_x') FROM t")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(2, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }

            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT JSON_OBJECT('k' VALUE ?||'_x'), :other FROM t"));
            // Explicit unary geometric operator after VALUE stays an operator, not a placeholder.
            assertEquals(0, ParsedSql.parse("SELECT JSON_OBJECT('k' VALUE ?- lseg '(0,0),(1,0)') FROM t").parameterCount());

            // A column named value in column-operand position inside JSON_OBJECT keeps its JSON-operator reading.
            for (final String sql : List.of("SELECT JSON_OBJECT(value ? 'k' VALUE 1) FROM t", "SELECT JSON_OBJECT('a' VALUE 1, value ? 'k' VALUE 2) FROM t",
                    "SELECT JSON_OBJECT('k' VALUE value ? 'x') FROM t", "SELECT JSON_OBJECT(KEY value ? 'x' VALUE 1) FROM t",
                    "SELECT JSON_OBJECT('k': value ? 'x') FROM t", "SELECT JSON_OBJECT(k: value ? 'x') FROM t", "SELECT JSON_OBJECT(t.k: value ? 'x') FROM t",
                    "SELECT JSON_OBJECT(k: values ? 'x') FROM t", "SELECT ARRAY[JSON_OBJECT(k: value ? 'x')] FROM t",
                    "SELECT JSON_OBJECT('k' VALUE 1 + value ? 'x') FROM t", "SELECT JSON_OBJECT('k' VALUE t. value ? 'x') FROM t")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }

            assertEquals(List.of("key", "id"), ParsedSql.parse("SELECT JSON_OBJECT('k' VALUE value ? :key) FROM t WHERE id = :id").namedParameters());
            assertEquals(List.of("key", "id"), ParsedSql.parse("SELECT JSON_OBJECT(k: value ? :key) FROM t WHERE id = :id").namedParameters());
            assertEquals(List.of("key", "id"), ParsedSql.parse("SELECT JSON_OBJECT(t.k: value ? :key) FROM t WHERE id = :id").namedParameters());
        }

        @Test
        void testParse_jsonObjectValueColumnAfterHashOperatorsAndValueNamedKeys() {
            // '#' was not an operator character, so in "doc #> value ? 'x'" the column value after PostgreSQL's
            // #> path operator was read as the entry's VALUE keyword and the jsonb '?' counted as a placeholder.
            for (final String sql : List.of("SELECT JSON_OBJECT('k' VALUE doc #> value ? 'x') FROM t",
                    "SELECT JSON_OBJECT('k' VALUE doc #>> value ? 'x') FROM t", "SELECT JSON_OBJECT('k' VALUE doc #- value ? 'x') FROM t",
                    "SELECT JSON_OBJECT('k' VALUE value ? 'x') FROM t", "SELECT JSON_OBJECT(KEY 'k' VALUE value ? 'x') FROM t",
                    "SELECT JSON_OBJECT('k' VALUE key ? 'x') FROM t", "SELECT JSON_OBJECT(KEY 'k' VALUE key ?| array['x']) FROM t",
                    // The KEY keyword opening the entry, whose VALUE keyword still follows the marker in the same entry
                    "SELECT JSON_OBJECT(KEY value ? 'x' VALUE 1) FROM t", "SELECT JSON_OBJECT(KEY value ?| array['x'] VALUE 1, 'b' VALUE 2) FROM t")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }
            // A lone '#' (PostgreSQL XOR) opens a MySQL comment line, which here holds a '?'.
            assertAmbiguousHashLine("SELECT JSON_OBJECT('k' VALUE flags # value ? 'x') FROM t");

            // A key column named value ("KEY value", or value opening the entry) is followed by the VALUE keyword, so the
            // marker after it is a placeholder; this was previously counted as zero.
            for (final String sql : List.of("SELECT JSON_OBJECT(KEY value VALUE ?-1) FROM t", "SELECT JSON_OBJECT(KEY value VALUE ?) FROM t",
                    "SELECT JSON_OBJECT(value VALUE ?) FROM t", "SELECT JSON_OBJECT('a' VALUE 1, value VALUE ?||'_x') FROM t",
                    "SELECT JSON_OBJECTAGG(KEY value VALUE ?) FROM t",
                    // key-named key columns and key expressions ending in a value column (after an operator or a dot)
                    "SELECT JSON_OBJECT(KEY key VALUE ?-1) FROM t", "SELECT JSON_OBJECT(KEY prefix || value VALUE ?-1) FROM t",
                    "SELECT JSON_OBJECT(KEY t.value VALUE ?-1) FROM t", "SELECT JSON_OBJECT(KEY t. key VALUE ?||'_x') FROM t",
                    // A column named key opening the entry: no VALUE keyword follows in the entry, so this VALUE is it
                    "SELECT JSON_OBJECT(key VALUE ?-1) FROM t", "SELECT JSON_OBJECT(key VALUE ?-1 + value) FROM t",
                    "SELECT JSON_OBJECT('a' VALUE 1, key VALUE ?||'_x') FROM t", "SELECT JSON_OBJECT(key VALUE ?-f(value, 1)) FROM t")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }
        }

        @Test
        void testJsonEntrySeparatorAfterQuestionOperator() {
            for (final String entry : List.of("KEY value ? 'x' : ?", "KEY value ? rightKey:?", "KEY value ? 'x':?", "KEY value ?| array['x'] /* comment */ : ?",
                    "KEY value ? 'x'::text:?", "KEY value ? value VALUE ?")) {
                final String sql = "SELECT JSON_OBJECT(" + entry + ") FROM t";
                assertArrayEquals(new int[] { sql.lastIndexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets(), sql);
            }

            // The expression already follows the separator. CASE operands, casts, slices and later entries
            // can contain the spelling VALUE or a colon without changing what the first marker binds.
            for (final String expression : List.of("?-1 + CASE WHEN flag THEN value ELSE 0 END", "?-1 + CASE WHEN value > 0 THEN 1 ELSE value END",
                    "?-1 BETWEEN value AND 10", "?-1 + amount::int", "?-1 + nums[1:3]", "?||'a:b'", "?-1, 'other':2")) {
                final String sql = "SELECT JSON_OBJECT(key VALUE " + expression + ") FROM t";
                assertArrayEquals(new int[] { sql.indexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets(), sql);
            }
            final String aggregate = "SELECT JSON_OBJECTAGG(KEY value ? 'x' : ?) FROM t";
            assertArrayEquals(new int[] { aggregate.lastIndexOf('?') }, ParsedSql.parse(aggregate).positionalParameterOffsets());
            // A comma within the binding metadata does not end the entry.
            final ParsedSql myBatis = ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? #{ rhs, jdbcType=VARCHAR } VALUE 1) FROM t");
            assertEquals(List.of("rhs"), myBatis.namedParameters());
            assertEquals("SELECT JSON_OBJECT(KEY value ? ? VALUE 1) FROM t", myBatis.parameterizedSql());
        }

        @Test
        void testJsonObjectValueIgnoresColonsInDollarQuotedOperands() {
            for (final String literal : List.of("$$a:b$$", "$tag$?:x$tag$")) {
                for (final String expression : List.of("JSON_OBJECT(key VALUE ?||" + literal + ")", "ARRAY[JSON_OBJECTAGG(key VALUE ?||" + literal + ")]")) {
                    final String sql = "SELECT " + expression + " FROM t";
                    assertOffsets(sql, sql.indexOf('?'));
                    assertEquals(sql, ParsedSql.parse(sql).parameterizedSql());
                }

                // A colon after the closing tag still separates key and value.
                final String separated = "SELECT JSON_OBJECT(KEY value ? " + literal + ":?) FROM t";
                assertOffsets(separated, separated.lastIndexOf('?'));
            }
        }

        @Test
        void testJsonEntryXorColumnBeforePatternOperators() {
            for (final String pattern : List.of("xor GLOB ?||'*'", "xor NOT GLOB ?||'*'", "xor GLOB ? COLLATE NOCASE", "xor MATCH ?", "xor NOT MATCH ?")) {
                for (final String sql : List.of("SELECT JSON_OBJECT(KEY " + pattern + " VALUE 1) FROM t",
                        "SELECT JSON_OBJECTAGG('hit' VALUE " + pattern + ") FROM t")) {
                    assertArrayEquals(new int[] { sql.indexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets(), sql);
                    assertEquals(List.of("A*"), new SubQuery(sql, List.of("A*")).parameters(), sql);
                }
            }
            // Here XOR operates on two values, and match is the right-hand JSON column.
            assertEquals(0, ParsedSql.parse("SELECT JSON_OBJECT('hit' VALUE enabled XOR match ? 'key') FROM t").parameterCount());
        }

        @Test
        void testKeyColumnBeforeXorAndJsonExistenceOperator() {
            for (final String pattern : List.of("glob", "match", "NOT glob", "NOT match")) {
                for (final String left : List.of("key", "t.key", "enabled")) {
                    final String sql = "SELECT JSON_OBJECT('k', " + left + " XOR " + pattern + " ? 'x') FROM t";
                    assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
                    final String mixed = sql + " WHERE id = ?";
                    assertArrayEquals(new int[] { mixed.lastIndexOf('?') }, ParsedSql.parse(mixed).positionalParameterOffsets(), mixed);
                    assertEquals(List.of(1), new SubQuery(mixed, List.of(1)).parameters(), mixed);
                }
                // A separator in the same entry makes KEY a keyword, with xor as the column.
                final String keyed = "SELECT JSON_OBJECT(KEY xor " + pattern + " ? : 1) FROM t";
                assertArrayEquals(new int[] { keyed.indexOf('?') }, ParsedSql.parse(keyed).positionalParameterOffsets(), keyed);
            }
        }

        @Test
        void testJsonEntryKeywordsBeforeGlobAndMatchColumns() {
            for (final String entry : List.of("KEY glob ? :arg VALUE 1", "KEY NOT match ? :arg VALUE 1", "'hit' VALUE glob ? :arg",
                    "'hit' VALUE NOT match ? :arg", "KEY key VALUE glob ? :arg", "KEY value VALUE NOT match ? :arg", "value VALUE xor ? :arg",
                    "key VALUE match ? :arg", "KEY xor VALUE match ? :arg", "t. key VALUE glob ? :arg", "prefix || value VALUE match ? :arg")) {
                for (final String template : List.of("SELECT JSON_OBJECT(%s) FROM t", "SELECT ARRAY[JSON_OBJECTAGG(%s)] FROM t")) {
                    final String sql = template.formatted(entry);
                    final String positional = sql.replace(":arg", "?");
                    // The first '?' tests a JSON column. Only the right operand is bound.
                    assertArrayEquals(new int[] { sql.indexOf(":arg") }, ParsedSql.parse(positional).positionalParameterOffsets(), sql);
                    for (final String marker : List.of(":arg", "#{arg}")) {
                        final ParsedSql parsed = ParsedSql.parse(sql.replace(":arg", marker));
                        assertEquals(List.of("arg"), parsed.namedParameters(), sql);
                        assertEquals(positional, parsed.parameterizedSql(), sql);
                    }
                }
            }
        }

        @Test
        void testJsonEntryKeywordsDoNotFoldNonAsciiIdentifiers() {
            for (final String sql : List.of("SELECT JSON_OBJECT(\u212Aey ? :arg VALUE 1) FROM t", "SELECT JSON_OBJECT(\u017Felect VALUE glob ? :arg) FROM t",
                    "SELECT JSON_OBJECT(l\u0131ke VALUE NOT match ? :arg) FROM t", "SELECT j\u017Fon_object(key ? :arg) FROM t")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("arg"), parsed.namedParameters(), sql);
                assertEquals(sql.replace(":arg", "?"), parsed.parameterizedSql(), sql);
                assertArrayEquals(new int[] { sql.indexOf(":arg") }, ParsedSql.parse(parsed.parameterizedSql()).positionalParameterOffsets(), sql);
            }
        }

        // The search for a later VALUE/':' separator in a JSON_OBJECT entry jumps over nested groups instead of walking
        // them, so each nested entry's search no longer rescans the entries inside it (quadratic in the nesting depth).
        @Test
        void testJsonObjectEntrySeparatorSearchSkipsNestedGroups() {
            assertEquals(0, ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? f(a, b) VALUE 1) FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? (a) VALUE 1) FROM t").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? JSON_OBJECT(KEY value ? 'x' VALUE 1) VALUE 1) FROM t").parameterCount());
            // A separator inside a nested group is not this entry's: without one of its own, the marker stays a placeholder.
            assertEquals(1, ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? f(a VALUE b)) FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? f(a, b)) FROM t").parameterCount());

            // Depth 6400 took ~4 s when every entry rescanned the rest of the statement; linear, it takes well under 100 ms.
            final int depth = 6400;
            final String nested = "SELECT " + "JSON_OBJECT(KEY value ? ".repeat(depth) + "'x'" + " VALUE 1)".repeat(depth);
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(2), () -> assertEquals(0, ParsedSql.parse(nested, null).parameterCount()));
        }

        @Test
        void testCompactJsonEntriesKeepBracketedValueColumnsOpaque() {
            for (final String column : List.of("[a :b]", "[O'Brien]", "[a#{b}]", "[?]", "[a]] :b]", "[a /* :b */]", "[a \"quote]")) {
                for (final String key : List.of(":key", "#{key}", "#{ key, jdbcType=VARCHAR }")) {
                    final String sql = "SELECT JSON_OBJECT(" + key + ":" + column + ") FROM t";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(List.of("key"), parsed.namedParameters(), sql);
                    assertEquals(sql.replace(key, "?"), parsed.parameterizedSql(), sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                }
            }
            final String mixed = "SELECT JSON_OBJECT(:key:[a :b]), ARRAY[:c, :d] FROM t";
            assertEquals(List.of("key", "c", "d"), ParsedSql.parse(mixed).namedParameters());
        }

        @Test
        void testJsonBracketedColumnsCannotConsumeFollowingBindings() {
            for (final String column : List.of("[:x'quote]", "[?--]", "[:x/*]", "[:x]] :hidden]", "[?]]tail #{hidden}]", "[?]", "[:x]")) {
                for (final String separator : List.of(":", " : ", ":/* gap */", ": -- gap\n")) {
                    for (final String key : List.of(":key", "#{key}", "#{ key, jdbcType=VARCHAR }")) {
                        final String marker = key.startsWith("#") ? "#{id}" : ":id";
                        final String sql = "SELECT JSON_OBJECT(" + key + separator + column + ") FROM t WHERE id = " + marker;
                        final ParsedSql parsed = ParsedSql.parse(sql);
                        assertEquals(List.of("key", "id"), parsed.namedParameters(), sql);
                        assertTrue(parsed.parameterizedSql().endsWith(column + ") FROM t WHERE id = ?"), sql);
                        assertArrayEquals(new int[0], subscriptOpeningOffsets(sql), sql);
                    }

                    final String sql = "SELECT JSON_OBJECT(?" + separator + column + ") FROM #temp WHERE id = ?";
                    assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, ParsedSql.parse(sql).positionalParameterOffsets(), sql);
                }
            }
            // A colon inside an actual subscript can still introduce a slice.
            assertEquals(List.of("idx", "id"), ParsedSql.parse("SELECT arr[lo:[:idx]], :id").namedParameters());
        }

        @Test
        void testXorColumnBeforeJsonExistenceOperator() {
            // XOR is not reserved in PostgreSQL: where an operand is expected, "xor" names a column and "?" tests it.
            final ParsedSql selected = ParsedSql.parse("SELECT xor ? 'key' FROM t WHERE id = :id");
            assertEquals("SELECT xor ? 'key' FROM t WHERE id = ?", selected.parameterizedSql());
            assertEquals(List.of("id"), selected.namedParameters());
            assertEquals(1, ParsedSql.parse("SELECT 1 FROM t WHERE xor ? 'key' AND id = :id").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT 1 FROM t WHERE (xor ? 'key') AND id = :id").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT t.xor ? 'key' FROM t WHERE id = :id").parameterCount());

            // The ')' closing DISTINCT ON (...) ends a clause group, not a left operand of MySQL's XOR.
            final ParsedSql distinctOn = ParsedSql.parse("SELECT DISTINCT ON (id) xor ? 'key' FROM t WHERE id=:id ORDER BY id");
            assertEquals("SELECT DISTINCT ON (id) xor ? 'key' FROM t WHERE id=? ORDER BY id", distinctOn.parameterizedSql());
            assertEquals(List.of("id"), distinctOn.namedParameters());
            assertEquals(2, ParsedSql.parse("SELECT 1 FROM t WHERE f(a) XOR ? AND b = ?").parameterCount());
        }

        // XOR leads a placeholder only after a left operand; a JSON entry's VALUE or KEY keyword is none, so "xor" there
        // names a column tested with PostgreSQL's '?' operator.
        @Test
        void testXorAfterJsonEntryKeywordNamesColumn() {
            for (final String sql : List.of("SELECT JSON_OBJECT('exists' VALUE xor ? 'key') FROM t WHERE id=:id",
                    "SELECT JSON_OBJECT(KEY 'k' VALUE xor ? 'key') FROM t WHERE id=:id", "SELECT JSON_OBJECT(KEY xor ? 'k' VALUE 1) FROM t WHERE id=:id")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(List.of("id"), parsed.namedParameters(), sql);
                assertEquals(1, parsed.parameterCount(), sql);
            }

            // After a value column, XOR is MySQL's operator and the '?' a placeholder.
            assertEquals(1, ParsedSql.parse("SELECT JSON_OBJECT('k' VALUE value XOR ?) FROM t").parameterCount());
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT JSON_OBJECT('k' VALUE value XOR ?) FROM t WHERE id=:id"));
        }

        @Test
        void testGluedPrefixSplitMyBatisInJsonObjectEntrySeparator() {
            final ParsedSql trailingColon = ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? x#{ k, jdbcType=VARCHAR }:1) FROM t");
            assertEquals("SELECT JSON_OBJECT(KEY value ? x?:1) FROM t", trailingColon.parameterizedSql());
            assertEquals(1, trailingColon.parameterCount());
            assertEquals(List.of("k"), trailingColon.namedParameters());

            final ParsedSql leadingColon = ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? k:#{ v }) FROM t");
            assertEquals("SELECT JSON_OBJECT(KEY value ? k:?) FROM t", leadingColon.parameterizedSql());
            assertEquals(1, leadingColon.parameterCount());
            assertEquals(List.of("v"), leadingColon.namedParameters());

            // The ':VARCHAR' shorthand inside a glued-prefix split MyBatis marker is not a JSON entry separator,
            // so '?' stays a positional placeholder and mixing it with the MyBatis marker is rejected.
            final IllegalArgumentException mixed = assertThrows(IllegalArgumentException.class,
                    () -> ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? x#{ k:VARCHAR }) FROM t"));
            assertTrue(mixed.getMessage().contains("Cannot mix parameter styles"), mixed.getMessage());

            // A real VALUE separator after the glued-prefix split MyBatis marker still disambiguates '?' as a JSON operator.
            final ParsedSql withLaterValue = ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? x#{ k:VARCHAR } VALUE 1) FROM t");
            assertEquals("SELECT JSON_OBJECT(KEY value ? x? VALUE 1) FROM t", withLaterValue.parameterizedSql());
            assertEquals(1, withLaterValue.parameterCount());
            assertEquals(List.of("k"), withLaterValue.namedParameters());
        }

        @Test
        void testQuestionMarkClassifierTrailingDecimalVsQualificationDotInJsonObject() {
            final String decimalValuePlaceholder = "SELECT JSON_OBJECT(1. VALUE ?-1)";
            assertOffsets(decimalValuePlaceholder, decimalValuePlaceholder.indexOf('?'));

            assertOffsets("SELECT JSON_OBJECT(1. VALUE value ? 'k')");
            final ParsedSql decimalValueColumnNamed = ParsedSql.parse("SELECT JSON_OBJECT(1. VALUE value ? 'k') FROM t WHERE id = :id");
            assertEquals(1, decimalValueColumnNamed.parameterCount());
            assertEquals(List.of("id"), decimalValueColumnNamed.namedParameters());

            assertOffsets("SELECT JSON_OBJECT(KEY value ? 1. VALUE 2)");
            final ParsedSql keyValueDecimalNamed = ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? 1. VALUE :v)");
            assertEquals(1, keyValueDecimalNamed.parameterCount());
            assertEquals(List.of("v"), keyValueDecimalNamed.namedParameters());

            // Contrast with a real qualification dot ("t."), which introduces a column operand rather than a numeric literal.
            assertOffsets("SELECT JSON_OBJECT(t. value ? 'k')");
            final String qualifiedKeyValue = "SELECT JSON_OBJECT(t. value VALUE ?-1)";
            assertOffsets(qualifiedKeyValue, qualifiedKeyValue.indexOf('?'));
            final String qualifiedNoLaterSeparator = "SELECT JSON_OBJECT(KEY value ? t. value)";
            assertOffsets(qualifiedNoLaterSeparator, qualifiedNoLaterSeparator.indexOf('?'));
        }

        @Test
        void testValuesColumnAfterOperatorsAndReturningKeepsJsonOperatorsUnbound() {
            for (final String sql : List.of("SELECT 1 = values ? 'key'", "SELECT 1 + values ? 'key'", "UPDATE t SET id = 1 RETURNING values ? 'key'",
                    "SELECT * FROM t JOIN u ON values ? 'key'", "SELECT * FROM t WHERE id = 1 OR values ? 'key'")) {
                assertOffsets(sql);
            }
            final String parenthesized = "SELECT * FROM (VALUES ? COLLATE \"C\") AS v";
            assertOffsets(parenthesized, parenthesized.indexOf('?'));
            assertOffsets("SELECT (values ? 'key') FROM t");

            assertOffsets("SELECT * FROM VALUES ? COLLATE \"C\"", 21);
            assertOffsets("SELECT * FROM VALUES ? AT TIME ZONE 'UTC'", 21);
        }

        // The VALUES row-constructor fallback counted JSON operators as bindings after VALUE, ':', a
        // qualification dot or IS [NOT] DISTINCT FROM, rejecting valid named bindings in the same query as mixed styles.
        @Test
        void testValuesColumnInJsonAndQualifiedExpressions() {
            for (final String sql : new String[] { "SELECT JSON_OBJECT('present' VALUE values ? 'k') FROM t",
                    "SELECT JSON_OBJECT('present': values ? 'k') FROM t", "SELECT JSON_OBJECTAGG('present' VALUE values ? 'k') FROM t",
                    "SELECT JSON_OBJECT(KEY values ? 'k' VALUE 1) FROM t", "SELECT JSON_OBJECT('present' VALUE /* operand */ values ? 'k') FROM t",
                    "SELECT JSON_OBJECT('present' VALUE values ?| array['k']) FROM t", "SELECT JSON_OBJECT('present': values ?& array['k']) FROM t",
                    "SELECT JSON_OBJECT('nested' VALUE JSON_OBJECT('present' VALUE values ? 'k')) FROM t", "SELECT t . values ? 'k' FROM t",
                    "SELECT t. values ? 'k' FROM t", "SELECT \"t\". values ? 'k' FROM t", "SELECT t /* qualifier */ . /* column */ values ? 'k' FROM t",
                    "SELECT t . values ?| array['k'] FROM t", "SELECT t. values ?& array['k'] FROM t", "SELECT true IS DISTINCT FROM values ? 'k' FROM t",
                    "SELECT true IS NOT DISTINCT FROM values ? 'k' FROM t",
                    "SELECT true IS /* predicate */ DISTINCT /* operand */ FROM values ? 'k' FROM t" }) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
                assertEquals(1, ParsedSql.parse(sql + " WHERE id = ?").parameterCount(), sql);
                assertEquals(List.of("id"), ParsedSql.parse(sql + " WHERE id = :id").namedParameters(), sql);
                assertEquals(List.of("id"), ParsedSql.parse(sql + " WHERE id = #{id}").namedParameters(), sql);
            }

            assertEquals(List.of("key", "id"), ParsedSql.parse("SELECT JSON_OBJECT('present' VALUE values ? :key) FROM t WHERE id = :id").namedParameters());
            assertEquals(List.of("keys"), ParsedSql.parse("SELECT t. values ?| #{keys} FROM t").namedParameters());
        }

        // VALUES stopped leading a bare '?' (so "values ? 'k'" tests a jsonb column), which also read the binding in
        // H2's "VALUES ? FORMAT JSON" as a JSON operator: parameterCount() returned 0 and SubQuery rejected the binding.
        @Test
        void testValuesMarkerBeforePostfixClauseIsAPlaceholder() {
            for (final String sql : new String[] { "VALUES ? FORMAT JSON", "SELECT * FROM (VALUES ? FORMAT JSON) AS t(j)", "INSERT INTO t VALUES ? FORMAT JSON",
                    "SELECT 1 UNION VALUES ? FORMAT JSON", "VALUES ? FORMAT /* c */ JSON", "VALUES ? COLLATE \"C\"", "VALUES ? AT TIME ZONE 'UTC'" }) {
                assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
            }

            assertEquals(2, ParsedSql.parse("VALUES ? FORMAT JSON, ? FORMAT JSON").parameterCount());

            // VALUES after a ')', INSERT or the table of INSERT INTO is the row constructor too.
            for (final String sql : new String[] { "INSERT INTO t (a) VALUES ? FORMAT JSON", "INSERT INTO s.t VALUES ? FORMAT JSON",
                    "INSERT INTO \"s\".\"t\" VALUES ? FORMAT JSON", "INSERT INTO s . t VALUES ? FORMAT JSON",
                    "WITH x AS (VALUES ? FORMAT JSON) SELECT * FROM x",
                    "MERGE INTO t USING s ON t.id = s.id WHEN NOT MATCHED THEN INSERT VALUES ? FORMAT JSON" }) {
                assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
            }

            // A set operation's ALL/DISTINCT, EXPLAIN (ANALYZE) and an identity override also introduce a row constructor.
            for (final String sql : new String[] { "SELECT CAST('[1]' AS JSON) UNION ALL VALUES ? FORMAT JSON",
                    "SELECT CAST('[1]' AS JSON) UNION DISTINCT VALUES ? FORMAT JSON", "SELECT 1 EXCEPT ALL VALUES ? FORMAT JSON",
                    "EXPLAIN VALUES ? FORMAT JSON", "EXPLAIN ANALYZE VALUES ? FORMAT JSON", "INSERT INTO t OVERRIDING SYSTEM VALUE VALUES ? FORMAT JSON",
                    "INSERT INTO t (j) OVERRIDING USER VALUE VALUES ? FORMAT JSON", "SELECT * FROM t WHERE x = ALL (VALUES ? FORMAT JSON)" }) {
                assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
            }

            // A column named values still takes the JSON existence operator, also before words that read like a postfix clause
            // (PostgreSQL: values ? format tests the key in column format, and JSON is a bare alias).
            for (final String sql : new String[] { "SELECT * FROM t WHERE values ? 'k'", "SELECT * FROM t WHERE (values ? 'k')",
                    "SELECT DISTINCT values ? 'k' FROM t", "SELECT * FROM t WHERE values ? format", "SELECT values ? format JSON FROM t",
                    "SELECT a, values ? format JSON FROM t", "SELECT ALL values ? 'k' FROM t", "SELECT count(DISTINCT values ? 'k') FROM t",
                    "SELECT * FROM t WHERE a = 1 AND values ? 'k'", "SELECT CASE WHEN values ? 'k' THEN 1 END FROM t",
                    "SELECT * FROM t ORDER BY values ? 'k'" }) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }

            assertEquals(List.of("id"), ParsedSql.parse("SELECT values ? format JSON FROM t WHERE id = :id").namedParameters());
        }

        // A compact '?-'/'?||' token after a RANGE/GROUPS frame unit or a bare VALUES lost its placeholder.
        @Test
        void testParse_compactPlaceholderAfterFrameUnitOrValuesIsCounted() {
            String sql = "SELECT sum(x) OVER (ORDER BY d RANGE ?-1 PRECEDING) FROM t";
            ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(1, parsed.parameterCount());
            assertArrayEquals(new int[] { 37 }, parsed.positionalParameterOffsets());

            for (final String frame : List.of("ORDER BY d DESC RANGE ?-1 PRECEDING", "PARTITION BY g ORDER BY d RANGE ?-1 PRECEDING",
                    "ORDER BY d GROUPS ?- 1 FOLLOWING", "ORDER BY d GROUPS ?-1 PRECEDING", "ORDER BY d ROWS ?-1 PRECEDING",
                    "ORDER BY d RANGE ?||'1 day' PRECEDING", "ORDER BY d RANGE BETWEEN ?-1 PRECEDING AND CURRENT ROW", "ORDER BY d RANGE ? * 2 PRECEDING",
                    "ORDER BY d RANGE ?::interval PRECEDING", "ORDER BY d RANGE (?-1) PRECEDING")) {
                sql = "SELECT sum(x) OVER (" + frame + ") FROM t";
                assertEquals(1, ParsedSql.parse(sql).parameterCount(), sql);
            }

            assertEquals(2, ParsedSql.parse("SELECT sum(x) OVER (ORDER BY d RANGE BETWEEN ? PRECEDING AND ? FOLLOWING) FROM t").parameterCount());

            for (final String values : List.of("VALUES ?-1", "VALUES ?||'x'", "VALUES ?")) {
                sql = "INSERT INTO t (a) " + values;
                parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.indexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }

            assertEquals(2, ParsedSql.parse("INSERT INTO t (a) VALUES ?, ?").parameterCount());

            // Columns named groups, range and values keep the JSON-operator reading, also inside a window definition.
            for (final String json : List.of("SELECT * FROM t WHERE values ?| array['a']", "SELECT * FROM t WHERE values ?& array['a']",
                    "SELECT * FROM t WHERE groups ? 'admin' ORDER BY d", "SELECT sum(x) OVER (PARTITION BY groups ? 'k' ORDER BY d ROWS 1 PRECEDING) FROM t",
                    "SELECT sum(x) OVER (ORDER BY range ? 'k' RANGE 1 PRECEDING) FROM t")) {
                assertEquals(0, ParsedSql.parse(json).parameterCount(), json);
            }

            sql = "SELECT * FROM t WHERE groups ?& array['a','b'] AND id = ?";
            parsed = ParsedSql.parse(sql);
            assertEquals(1, parsed.parameterCount());
            assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets());
            assertEquals(1, ParsedSql.parse("SELECT * FROM t WHERE range ?| array['a'] AND id = ?").parameterCount());
        }

        @Test
        void testParse_WindowFrameOffsetPlaceholderIsCounted() {
            for (final String unit : new String[] { "ROWS", "RANGE", "GROUPS" }) {
                final String sql = "SELECT sum(x) OVER (ORDER BY d " + unit + " ? PRECEDING) FROM t";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.indexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }

            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT sum(x) OVER (ORDER BY d RANGE ? PRECEDING) FROM t WHERE id = :id"));
        }

        @Test
        void testWindowFrameOffsetsRetainBindingsThroughNestedArithmetic() {
            for (final String expression : List.of("? * (2 + 1) PRECEDING", "? + values[1] FOLLOWING", "? * (2 + (3 - 1)) PRECEDING")) {
                final String sql = "SELECT sum(n) OVER (ORDER BY id RANGE " + expression + ") FROM t";
                assertOffsets(sql, sql.indexOf('?'));
            }
        }

        @Test
        void testMyBatisEntryColonPreservesJsonQuestionMarkRoles() {
            // Split MyBatis closing token before JSON entry colon recognizes '?-1' as a positional '?' parameter (not PostgreSQL '?-').
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT JSON_OBJECT(#{ key }:?-1) FROM t"));
            final ParsedSql jsonObjSplit = ParsedSql.parse("SELECT JSON_OBJECT(${ key }:?-1) FROM t");
            assertEquals(1, jsonObjSplit.parameterCount());
            final ParsedSql jsonEntryAfterMyBatis = ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? #{k}:1) FROM t");
            assertEquals(1, jsonEntryAfterMyBatis.parameterCount());
            assertEquals(List.of("k"), jsonEntryAfterMyBatis.namedParameters());
        }

        @Test
        void testJsonObjectValueMarkerBeforeNullOnNullRemainsBound() {
            assertEquals(1, ParsedSql.parse("SELECT JSON_OBJECT('k' VALUE ? NULL ON NULL) FROM t").parameterCount());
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
        void testSqlJsonQueryAndObjectEdgeCases() {
            assertEquals(1, ParsedSql.parse("SELECT JSON_OBJECT('k' VALUE a ], ?)").parameterCount());

            for (final String q : List.of("SELECT /* c */ JSON_ARRAY((SELECT ? FORMAT JSON) UNION (SELECT 2))",
                    "SELECT /* c */ JSON_ARRAY((SELECT ? FORMAT JSON) INTERSECT (SELECT 2))",
                    "SELECT /* c */ JSON_ARRAY((SELECT ? FORMAT JSON) EXCEPT (SELECT 2))", "SELECT /* c */ JSON_ARRAY((SELECT ? FORMAT JSON) ORDER BY 1)",
                    "SELECT /* c */ JSON_ARRAY((SELECT ? FORMAT JSON) LIMIT 1)", "SELECT /* c */ JSON_ARRAY((SELECT ? FORMAT JSON) OFFSET 1)",
                    "SELECT /* c */ JSON_ARRAY((SELECT ? FORMAT JSON) FETCH FIRST 1 ROW ONLY)",
                    "SELECT /* c */ JSON_ARRAY((SELECT ? FORMAT JSON) RETURNING text)", "SELECT /* c */ JSON_ARRAY(((SELECT ? FORMAT JSON)))",
                    "SELECT /* c */ JSON_ARRAY(VALUES (? FORMAT JSON))", "SELECT /* c */ JSON_ARRAY(TABLE t WHERE id = ?)",
                    "SELECT /* c */ JSON_SCALAR(? FORMAT JSON)", "SELECT /* c */ ?, JSON_ARRAY(", "SELECT /* c */ ?, JSON_ARRAY((",
                    "SELECT JSON_ARRAY((SELECT 1, ?)")) {
                assertEquals(1, ParsedSql.parse(q).parameterCount(), q);
            }
            assertEquals(0, ParsedSql.parse("SELECT /* c */ (VALUES ? FORMAT").parameterCount());

            for (final String sql : List.of("SELECT JSON_OBJECT('k' VALUE a ? NULL ON x)", "SELECT JSON_OBJECT('k' VALUE a ? NULL x)",
                    "SELECT JSON_OBJECT('k' VALUE a ? NULL", "SELECT JSON_OBJECT(KEY value ? t. :#{ } VALUE 1)",
                    "SELECT JSON_OBJECT(KEY value ? x:: :#{ } VALUE 1)", "SELECT JSON_OBJECT(KEY value ? a :#{ })",
                    "SELECT JSON_OBJECT('a' VALUE 1, KEY glob ? 'x' VALUE 2)", "SELECT JSON_OBJECT('k' VALUE xor x ? 'a')",
                    "SELECT JSON_OBJECT(VALUE xor GLOB ? 'a')", "SELECT a IS DISTINCT FROM values ? 'k'", "SELECT a IS NOT DISTINCT FROM values ? 'k'",
                    "SELECT DISTINCT values ? 'k' FROM t", "SELECT count(ALL values ? 'k') FROM t", "SELECT (VALUES ? FORMAT x)", "SELECT (VALUES ? AT x)")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? #{ k"));

            final ParsedSql splitColonBefore = ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? k:#{ v })");
            assertEquals(List.of("v"), splitColonBefore.namedParameters());
            assertEquals(1, splitColonBefore.parameterCount());

            final ParsedSql splitColonAfter = ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? #{ k }: 1)");
            assertEquals(List.of("k"), splitColonAfter.namedParameters());
            assertEquals(1, splitColonAfter.parameterCount());

            final ParsedSql splitCastAfter = ParsedSql.parse("SELECT JSON_OBJECT(KEY value ? #{ k }::int VALUE 1)");
            assertEquals(List.of("k"), splitCastAfter.namedParameters());
            assertEquals(1, splitCastAfter.parameterCount());

            for (final String sql : List.of("SELECT JSON_OBJECT(KEY value ? x:: VALUE 1)", "SELECT JSON_OBJECT('k' VALUE x:: values ? 'a')",
                    "SELECT \u00FC values ? 'a' FROM t", "SELECT longcolumn values ? 'a' FROM t", "SELECT JSON_OBJECT('k' VALUE xor MATCH ? 'a')",
                    "SELECT JSON_OBJECT('k' VALUE xor NOT GLOB ? 'a')", "SELECT a FROM values ? 'k'", "SELECT a NOT DISTINCT FROM values ? 'k'",
                    "SELECT a ALL values ? 'k' FROM t", "SELECT JSON_SCALAR(? FORMAT JSON)")) {
                assertBindings(sql, sql.indexOf('?'));
            }
        }
    }

    @Nested
    class GeometricOperators {

        @Test
        void testParse_TypedUnaryGeometricOperatorsDoNotRequireBindings() {
            // Explicit geometry types disambiguate unary ?-/ ?| from a JDBC marker followed by arithmetic.
            // The equivalent bracket-free lseg spelling keeps cast fixtures independent of the tokenizer's
            // preexisting ambiguity when a bracket-group token contains a quoted closing bracket.
            for (final String expression : List.of("?- lseg '[(0,0),(1,0)]'", "?| line '{1,0,0}'", "?-lseg(point(0,0), point(1,0))",
                    "?|line(point(0,0), point(0,1))", "?- '(0,0),(1,0)'::lseg", "?| '{1,0,0}'::line", "?- CAST('(0,0),(1,0)' AS lseg)",
                    "?| CAST('{1,0,0}' AS line)", "?- /* geometry */ lseg '[(0,0),(1,0)]'", "?| -- geometry\n line '{1,0,0}'")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = grouped ? "SELECT ARRAY[" + expression + "] FROM t" : "SELECT " + expression + " FROM t";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(0, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[0], parsed.positionalParameterOffsets(), sql);
                    assertTrue(parsed.namedParameters().isEmpty(), sql);
                }
            }

            for (final String expression : List.of("?-1", "?|1", "?-2.5", "?-column_value", "?-line", "?|line")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = grouped ? "SELECT ARRAY[" + expression + "] FROM t" : "SELECT " + expression + " FROM t";
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.indexOf('?') }, parsed.positionalParameterOffsets(), sql);
                }
            }
        }

        @Test
        void testIncompleteGeometricOperandsKeepQuestionMarksAsBindings() {
            for (final String operand : List.of("CAST(? AS)", "CAST(? AS text)", "(?", "?::", "?::pg_catalog", "?::pg_catalog.", "?::pg_catalog other",
                    "?::\"unfinished", "?::1bad", "?::text.", "?::timestamp WITH wrong", "?::timestamp WITH TIME wrong", "?::text [x]", "?::text [3]tail",
                    "line", "line + ?", "U & ?", "N ?", "foo(?)", "foo(?", "() + ?")) {
                final String sql = "SELECT ?- " + operand;
                final int[] expected = java.util.stream.IntStream.range(0, sql.length()).filter(index -> sql.charAt(index) == '?').toArray();
                assertOffsets(sql, expected);
            }
        }

        @Test
        void testParse_DeeplyParenthesizedGeometricOperandsPreserveOnlyRealBindings() {
            // Explicit type recognition unwraps parentheses iteratively. Deep but finite input must not
            // overflow the Java stack or count the unary operator as an extra parameter in either lexer.
            final String opening = "(".repeat(4_096);
            final String closing = ")".repeat(4_096);
            for (final String binding : List.of("?", ":geometry", "#{ geometry, jdbcType=OTHER }")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = "SELECT " + (grouped ? "ARRAY[" : "") + "?- " + opening + "CAST(" + binding + " AS line)" + closing
                            + (grouped ? "]" : "");
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    final boolean positional = binding.equals("?");

                    assertEquals(1, parsed.parameterCount());
                    assertEquals(positional ? List.of() : List.of("geometry"), parsed.namedParameters());
                    assertEquals(positional ? sql : sql.replace(binding, "?"), parsed.parameterizedSql());
                    assertArrayEquals(positional ? new int[] { sql.indexOf("CAST(") + 5 } : new int[0], parsed.positionalParameterOffsets());
                }
            }
        }

        @Test
        void testParse_GeometricCastsAndConstructorsRequireAsciiTypeNames() {
            // Java case folding equates these identifiers with line and lseg, but they name distinct SQL types.
            for (final String operand : List.of("x::l\u0131ne", "CAST(x AS l\u017Feg)", "l\u0131ne(a, b)", "pg_catalog.l\u017Feg(a, b)")) {
                final String sql = "SELECT ?- " + operand + ", ARRAY[?| " + operand + "]";
                assertOffsets(sql, sql.indexOf('?'), sql.lastIndexOf('?'));
            }
        }

        @Test
        void testParse_GeometricCastsIgnoreCommentsAndKeepTypeNamesExact() {
            for (final String cast : List.of("?:: /* type */ \"line\"", "? :: -- type\n lseg", "CAST(? AS /* schema */ pg_catalog /* dot */ . \"line\")",
                    "CAST(? AS \"pg_catalog\". /* type */ lseg)", "(? + 0):: /* type */ line", "COALESCE(?, NULL):: \"lseg\"")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = grouped ? "SELECT ARRAY[?- " + cast + "]" : "SELECT ?- " + cast;
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.indexOf('?', sql.indexOf('?') + 1) }, parsed.positionalParameterOffsets(), sql);
                }
            }

            // Quoted identifiers are case-sensitive, and an unrelated schema/type is not evidence of geometry.
            for (final String type : List.of("\"LINE\"", "\"LSEG\"", "\"PG_CATALOG\".line", "other.line", "line_extra", "\"pg_catalog.line\"", "integer")) {
                for (final String cast : List.of("?:: " + type, "CAST(? AS " + type + ")")) {
                    final String sql = "SELECT ?- " + cast;
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(2, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.indexOf('?'), sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                }
            }

            // A quoted type suffix must not hide the binding before it, or expose markers inside the name.
            for (final String binding : List.of(":geometry", "#{geometry}")) {
                final String sql = "SELECT " + binding + "::\"type:literal#{literal}\"";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertEquals(List.of("geometry"), parsed.namedParameters(), sql);
                assertEquals("SELECT ?::\"type:literal#{literal}\"", parsed.parameterizedSql(), sql);
            }

            for (final String sql : List.of("SELECT ':geometry::\"line\"'", "SELECT '#{geometry}::\"line\"'", "SELECT \"column::line:geometry\"",
                    "SELECT [column::line:geometry]")) {
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(0, parsed.parameterCount(), sql);
                assertEquals(sql, parsed.parameterizedSql(), sql);
            }
        }

        @Test
        void testParse_GeometricCastsRespectTokenBoundariesAndQuotedTypes() {
            // A cast may span tokens in either lexer. Only the operand binds; the leading ?-/ ?| is unary.
            for (final String type : List.of("line", "lseg")) {
                final String literal = type.equals("line") ? "'{1,0,0}'" : "'(0,0),(1,0)'";
                for (final String typeName : List.of(type, type.toUpperCase(java.util.Locale.ROOT), "\"" + type + "\"", "pg_catalog." + type,
                        "\"pg_catalog\".\"" + type + "\"", "\"pg_catalog\" . \"" + type + "\"", "pg_catalog . " + type, "pg_catalog.\"" + type + "\"",
                        "\"pg_catalog\"." + type)) {
                    for (final String operand : List.of("?", ":geometry", "#{geometry}", "#{ geometry, jdbcType=OTHER }", literal)) {
                        for (final String cast : List.of(operand + "::" + typeName, operand + ":: " + typeName, operand + " :: " + typeName,
                                "CAST(" + operand + " AS " + typeName + ")")) {
                            for (final String operator : List.of("?-", "?|")) {
                                for (final boolean grouped : new boolean[] { false, true }) {
                                    final String sql = grouped ? "SELECT ARRAY[" + operator + " " + cast + "]" : "SELECT " + operator + " " + cast;
                                    final ParsedSql parsed = ParsedSql.parse(sql);
                                    final boolean named = operand.startsWith(":") || operand.startsWith("#{");

                                    assertEquals(operand.equals(literal) ? 0 : 1, parsed.parameterCount(), sql);
                                    assertEquals(named ? List.of("geometry") : List.of(), parsed.namedParameters(), sql);
                                    assertEquals(named ? sql.replace(operand, "?") : sql, parsed.parameterizedSql(), sql);
                                    assertArrayEquals(operand.equals("?") ? new int[] { sql.indexOf('?', sql.indexOf('?') + 1) } : new int[0],
                                            parsed.positionalParameterOffsets(), sql);
                                }
                            }
                        }
                    }
                }
            }
        }

        @Test
        void testParse_GeometricLiteralsAndConstructorsHonorFinalCasts() {
            for (final String operand : List.of("line '(0,0),(1,0)'::text", "pg_catalog.line'(0,0),(1,0)' ::text", "line E'(0,0),(1,0)'::text",
                    "line N'(0,0),(1,0)'::text", "line U&'(0,0),(1,0)'::text", "line(point(0,0), point(1,0))::text",
                    "pg_catalog.lseg(point(0,0), point(1,0)) /* gap */ ::text")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = grouped ? "SELECT ARRAY[?- " + operand + "]" : "SELECT ?- " + operand;
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.indexOf('?') }, parsed.positionalParameterOffsets(), sql);
                    assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql + ", :other"), sql);
                }
            }
        }

        // Unary geometric operators on prefixed, cast and parenthesized literals inside brackets.
        @Test
        void testParse_geometricOperandVariantsInsideBrackets() {
            assertEquals(0, ParsedSql.parse("SELECT ARRAY[?| E'(0,0),(1,0)'::lseg]").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT ARRAY[?- E'(0,0),(1,0)'::line::text]").parameterCount());
            assertEquals(0, ParsedSql.parse("SELECT ARRAY[?- (E'(0,0),(1,0)'::line)]").parameterCount());
        }

        // Inside brackets a unary ?-/?| on a prefixed literal with a cast (E'...'::line) was counted, unlike outside brackets.
        @Test
        void testParse_prefixedLiteralCastIsGeometricOperandInsideBrackets() {
            for (final String prefix : List.of("E", "N", "U&")) {
                final String literal = prefix + "'(0,0),(1,0)'::line";
                assertEquals(0, ParsedSql.parse("SELECT ARRAY[?- " + literal + "]").parameterCount(), literal);
                assertEquals(0, ParsedSql.parse("SELECT ?- " + literal).parameterCount(), literal);
            }

            // Without the cast the operand is untyped, and the '?' stays a placeholder.
            assertEquals(1, ParsedSql.parse("SELECT ARRAY[?- E'(0,0),(1,0)']").parameterCount());
        }

        @Test
        void testParse_QualifiedAdjacentGeometricLiteralsMatchSpacedLiterals() {
            for (final String type : List.of("pg_catalog.line", "pg_catalog.lseg", "PG_CATALOG.LINE", "\"pg_catalog\".\"line\"")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String expression = "?-" + type + "'(0,0),(1,0)'";
                    final String sql = grouped ? "SELECT ARRAY[" + expression + "]" : "SELECT " + expression;
                    assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
                    assertArrayEquals(new int[0], ParsedSql.parse(sql).positionalParameterOffsets(), sql);
                    assertEquals(List.of("other"), ParsedSql.parse(sql + ", :other").namedParameters(), sql);
                }
            }

            for (final String type : List.of("other.line", "\"PG_CATALOG\".line", "pg_catalog.line_extra")) {
                assertEquals(1, ParsedSql.parse("SELECT ?-" + type + "'(0,0),(1,0)'").parameterCount(), type);
            }
        }

        @Test
        void testParse_QuotedColonsInEscapeLiteralsAreNotCasts() {
            for (final boolean grouped : new boolean[] { false, true }) {
                final String expression = "?- line E'escaped\\'::text'";
                final String sql = grouped ? "SELECT ARRAY[" + expression + "]" : "SELECT " + expression;
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
                assertEquals(List.of("other"), ParsedSql.parse(sql + ", :other").namedParameters(), sql);
            }
        }

        @Test
        void testParse_RepeatedGeometricCastsKeepEveryOperandBindingOffset() {
            // Repeated casts must share the parenthesis index. A suffix scan for every operator turns
            // a long OR expression quadratic; verify offsets too so skipping operands cannot pass the bound.
            final int operands = 4_000;
            for (final boolean grouped : new boolean[] { false, true }) {
                final StringBuilder sql = new StringBuilder(grouped ? "SELECT ARRAY[" : "SELECT ");
                final int[] expectedOffsets = new int[operands];
                for (int i = 0; i < operands; i++) {
                    if (i > 0) {
                        sql.append(" OR ");
                    }
                    sql.append("?- CAST(");
                    expectedOffsets[i] = sql.length();
                    sql.append("? AS line)");
                }
                if (grouped) {
                    sql.append(']');
                }
                final String statement = sql.toString();
                assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
                    final ParsedSql parsed = ParsedSql.parse(statement);
                    assertEquals(operands, parsed.parameterCount());
                    assertArrayEquals(expectedOffsets, parsed.positionalParameterOffsets());
                    assertTrue(parsed.namedParameters().isEmpty());
                });
            }
        }

        @Test
        void testGluedTypedGeometricLiteralHonorsARepeatedCast() {
            for (final String operand : List.of("line'{1,0,0}'::line", "pg_catalog.line'{1,0,0}'::line")) {
                final String sql = "SELECT ?| " + operand + ", ? AS bound";
                final ParsedSql parsed = ParsedSql.parse(sql);
                assertEquals(1, parsed.parameterCount(), sql);
                assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
            }
        }

        @Test
        void testParse_CastChainsSkipQuotedColonsAndArraySuffixes() {
            for (final String operand : List.of("?::\"odd::type\" ::line", "?::\"odd\"\"::type\" ::line", "?::text[]::text ::line", "?::text [] ::text ::line",
                    "?::text[ ][]::text ::line", "?::varchar(30)[] ::line", "?::line [] ::line", "?::text[3] ::line", "?::text [ 30 ][] ::line",
                    "?::text ARRAY::text ::line", "?::text ARRAY[3]::text ::line", "?::text array [3] ::text ::line")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = grouped ? "SELECT ARRAY[?- " + operand + "]" : "SELECT ?- " + operand;
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                }
            }

            for (final String operand : List.of("?::\"odd::line\"", "?::line[]", "?::line []", "?::line[ ][]", "?::line [3]", "?::line ARRAY",
                    "?::line ARRAY[3]", "?::line ARRAY [3]", "?::text[3] + other::line", "?::text[x] ::line", "?::text ARRAY[3] + other::line",
                    "?::text ARRAY[x] ::line")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = grouped ? "SELECT ARRAY[?- " + operand + "]" : "SELECT ?- " + operand;
                    assertEquals(2, ParsedSql.parse(sql).parameterCount(), sql);
                }
            }
        }

        @Test
        void testParse_ChainedGeometricCastsUseTheFinalType() {
            for (final String operand : List.of("CAST(? AS text)::line", "?::text ::line", "? :: text :: line", "CAST(? AS text) :: pg_catalog . \"line\"",
                    "?::text /* cast */ ::lseg", "?::varchar(30)::line", "?::character varying::line", "?::character varying(30) ::line",
                    "?::double precision::text ::line", "?::timestamp(3) without time zone::text ::line")) {
                for (final boolean grouped : new boolean[] { false, true }) {
                    final String sql = grouped ? "SELECT ARRAY[?- " + operand + "]" : "SELECT ?- " + operand;
                    final ParsedSql parsed = ParsedSql.parse(sql);
                    assertEquals(1, parsed.parameterCount(), sql);
                    assertArrayEquals(new int[] { sql.lastIndexOf('?') }, parsed.positionalParameterOffsets(), sql);
                }
            }

            for (final String operand : List.of("?::line ::text", "CAST(? AS line)::text", "?::text + other::line", "?::line ::varchar(30)",
                    "?::line ::character varying", "?::varchar(30) + other::line")) {
                final String sql = "SELECT ?- " + operand;
                assertEquals(2, ParsedSql.parse(sql).parameterCount(), sql);
            }
        }

        @Test
        void testParse_DollarQuotedGeometricLiteralsHonorTheFinalCast() {
            for (final String operand : List.of("line $$(0,0),(1,0)$$", "PG_CATALOG.LSEG $seg$(0,0),(1,0)$seg$", "\"line\" $data$(0,0),(1,0)$data$")) {
                for (final String expression : List.of("?- " + operand, "ARRAY[?| " + operand + "]")) {
                    final String sql = "SELECT " + expression + ", ? AS id";
                    assertOffsets(sql, sql.lastIndexOf('?'));
                }
                final String cast = "SELECT ?- " + operand + "::text";
                assertOffsets(cast, cast.indexOf('?'));
            }
        }

        @Test
        void testSpacedTypeSuffixesStillResolveTheFinalGeometricCast() {
            for (final String operand : List.of("?::timestamp WITH TIME ZONE ::line", "?::time WITHOUT TIME ZONE ::lseg", "?::text [3]::line",
                    "line '(0,0),(1,0)'::text::line")) {
                final String sql = "SELECT ?- " + operand;
                assertOffsets(sql, operand.indexOf('?') >= 0 ? new int[] { sql.lastIndexOf('?') } : new int[0]);
            }
            assertOffsets("SELECT ?- line '(0,0),(1,0)'::text", 7);
        }

        @Test
        void testFinalLineCastAfterMultiwordArrayTypesKeepsUnaryOperator() {
            // Multi-word SQL cast types with glued array dimensions before ::line keep unary geometric operator.
            assertEquals(1, ParsedSql.parse("SELECT ?- (?::character varying[]::line) FROM t").parameterCount());
            assertEquals(1, ParsedSql.parse("SELECT ?- (?::timestamp with time zone[]::line) FROM t").parameterCount());
        }

        @Test
        void testSubscriptGeometricCastRecognizesOnlyScalarLineValues() {
            assertBindings("SELECT arr[?| item::line ARRAY [ 3 ]::line]");
            for (final String sql : List.of("SELECT arr[?| item::line ARRAY [ 3 ]::text]", "SELECT arr[?| item::line ARRAY [n]]",
                    "SELECT arr[?| CAST(x AS line[])]")) {
                assertBindings(sql, sql.indexOf('?'));
            }
        }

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

        @Test
        void testGeometricSubscriptsUnclosedBracketsAndCastChainEdgeCases() {
            for (final String sql : List.of("SELECT ?- line '(0,0),(1,0)'", "SELECT ?- (line '(0,0),(1,0)') FROM t",
                    "SELECT ?- CAST(x AS pg_catalog . line) FROM t", "SELECT ?- line ::line FROM t", "SELECT ?- x::double precision::line FROM t",
                    "SELECT ?- x:: double precision::line FROM t", "SELECT ?- x::timestamp without time zone::line FROM t",
                    "SELECT ?- x::int ARRAY::line FROM t", "SELECT ?- x::int ARRAY[3]::line FROM t", "SELECT ?- x::int[ 3 ]::line FROM t",
                    "SELECT ?- x::pg_catalog.time with time zone::line FROM t", "SELECT ?- x::\"pg_catalog\".text ::line FROM t",
                    "SELECT ?- x::pg_catalog . text ::line FROM t", "SELECT ?- \"pg_catalog\".\"line\" '(0,0),(1,0)' FROM t", "SELECT ) , ?- (x)::line FROM t",
                    "SELECT ARRAY[?- x::int[3]::line] FROM t", "SELECT ARRAY[?- x::int[]::line] FROM t")) {
                assertEquals(0, ParsedSql.parse(sql).parameterCount(), sql);
            }

            final ParsedSql splitDirectCast = ParsedSql.parse("SELECT ?- #{ a }::line FROM t");
            assertEquals("SELECT ?- ?::line FROM t", splitDirectCast.parameterizedSql());
            assertEquals(List.of("a"), splitDirectCast.namedParameters());
            assertEquals(1, splitDirectCast.parameterCount());

            final ParsedSql splitSubscriptCast = ParsedSql.parse("SELECT ?- #{ a } [1]::line FROM t");
            assertEquals("SELECT ?- ? [1]::line FROM t", splitSubscriptCast.parameterizedSql());
            assertEquals(List.of("a"), splitSubscriptCast.namedParameters());
            assertEquals(1, splitSubscriptCast.parameterCount());

            final String unicodeSpaceDim = "SELECT ?- x::int[\u2003";
            assertOffsets(unicodeSpaceDim, unicodeSpaceDim.indexOf('?'));

            for (final String sql : List.of("SELECT ?- (line '(0,0),(1,0)')[1] FROM shapes", "SELECT ?- CAST(x AS line[])[1] FROM shapes",
                    "SELECT ?- line'a\\' ::text' FROM shapes", "SELECT ?- line 'a\\' ::text' FROM shapes", "SELECT ?- x::int []]::line] FROM shapes",
                    "SELECT #{ }, ], ?- (coords)[", "SELECT ARRAY[?- coords[1::line", "SELECT ARRAY[?- (coords[1)]::line", "SELECT ?- () FROM t",
                    "SELECT ?- (#{ }) FROM t", "SELECT ?- (x FROM t", "SELECT ?- (CAST) FROM t", "SELECT ?- CAST FROM t", "SELECT ?- CAST",
                    "SELECT ?- CAST(x AS line", "SELECT ?- CAST(x) FROM t", "SELECT ?- CAST(a + b + c + d) FROM t", "SELECT ?- (line) FROM t", "SELECT ?- line",
                    "SELECT ?- (line[1]) FROM t", "SELECT ARRAY[?- (line[1::line)] FROM t", "SELECT ARRAY[?- line[1]] FROM t", "SELECT ?- line(x",
                    "SELECT ?- x", "SELECT ?- fn(x", "SELECT ?- (fn(x)) FROM t", "SELECT ?- fn(x)::text FROM t", "SELECT ?- fn(x) FROM t",
                    "SELECT ?- (coords[1]) FROM t", "SELECT ?- coords[1] FROM t", "SELECT ?- (U) FROM t", "SELECT ?- U", "SELECT ?- U FROM t",
                    "SELECT ?- (U&) FROM t", "SELECT ?- U&x FROM t", "SELECT ?- U&", "SELECT ?- x::double x ::line FROM t", "SELECT ?- x::double prec FROM t",
                    "SELECT ?- x::varchar(10::line FROM t", "SELECT ?- x::time other ::line FROM t", "SELECT ?- x::time with x::line FROM t",
                    "SELECT ?- (x::time with) FROM t", "SELECT ?- x::time with time", "SELECT ?- (x::time with time) FROM t",
                    "SELECT ARRAY[?- (x::int[)] FROM t", "SELECT ARRAY[?- (x::int[3)] FROM t", "SELECT ARRAY[?- x::int[3 ::line] FROM t",
                    "SELECT ARRAY[?- x::int[3", "SELECT ARRAY[?- x::int[-]::text] FROM t", "SELECT ARRAY[?- x::int[a]::text] FROM t",
                    "SELECT ?- x::int ARRAYx ::line FROM t", "SELECT ?- x::int[3x]::text FROM t", "SELECT ?- x::int[3",
                    "SELECT ?- x::double prec ::line FROM t", "SELECT ?- x::double precisionx ::line FROM t", "SELECT ?- x::mytime with time zone::line FROM t",
                    "SELECT ?- x::pg_catalog.", "SELECT ?- (x::pg_catalog.) FROM t", "SELECT ?- x::text", "SELECT ?- (x::text) FROM t", "SELECT ?- x::",
                    "SELECT ?- (x::) FROM t", "SELECT ?- x::pg_catalog", "SELECT ?- (x::pg_catalog) FROM t", "SELECT ?- \"line",
                    "SELECT ?- \"line '(0,0),(1,0)' FROM t", "SELECT ?- \"linex\" '(0,0),(1,0)' FROM t", "SELECT ?- l\u0131ne '(0,0),(1,0)' FROM t",
                    "SELECT ?- (coords)[1", "SELECT ?- line.foo FROM t", "SELECT ?- line E FROM t", "SELECT ?- line N FROM t", "SELECT ?- line end_val FROM t",
                    "SELECT ?- line name_val FROM t")) {
                assertBindings(sql, sql.indexOf('?'));
            }
        }
    }

    @Nested
    class SqlExpressionWords {

        @Test
        void testSqlExpressionWordsRequireValidUnicodeCodePoints() throws Exception {
            final var scan = ParsedSql.class.getDeclaredMethod("startsWithSqlExpressionWord", String.class);
            scan.setAccessible(true);
            for (final String word : List.of("\uD800", "\uDC00", "\uD800x", new String(Character.toChars(0x1F600)))) {
                assertEquals(false, scan.invoke(null, word), word);
            }
            for (final String word : List.of(new String(Character.toChars(0x10400)), new String(Character.toChars(0x1D7CE)))) {
                assertEquals(true, scan.invoke(null, word), word);
            }
        }
    }

    @Nested
    class EqualityAndStringRepresentation {

        @Test
        void testHashCode() {
            ParsedSql parsed1 = ParsedSql.parse("SELECT * FROM users");
            ParsedSql parsed2 = ParsedSql.parse("SELECT * FROM users");
            assertEquals(parsed1.hashCode(), parsed2.hashCode());
        }

        @Test
        void testEquals() {
            String sql1 = "SELECT * FROM users WHERE id = :userId";
            String sql2 = "SELECT * FROM users WHERE id = :userId";
            String sql3 = "SELECT * FROM users WHERE id = :id";

            ParsedSql parsed1 = ParsedSql.parse(sql1);
            ParsedSql parsed2 = ParsedSql.parse(sql2);
            ParsedSql parsed3 = ParsedSql.parse(sql3);

            // Test equals with same object
            assertEquals(parsed1, parsed1);

            // Test equals with equivalent object
            assertEquals(parsed1, parsed2);

            // Test not equals with different SQL
            assertNotEquals(parsed1, parsed3);

            // Test not equals with null
            assertNotEquals(parsed1, null);

            // Test not equals with different type
            assertNotEquals(parsed1, "SELECT * FROM users WHERE id = :userId");
        }

        @Test
        void testEquals_EqualObjects() {
            ParsedSql parsed1 = ParsedSql.parse("SELECT * FROM users");
            ParsedSql parsed2 = ParsedSql.parse("SELECT * FROM users");
            assertTrue(parsed1.equals(parsed2));
        }

        @Test
        void testEquals_SameObject() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users");
            assertTrue(parsed.equals(parsed));
        }

        @Test
        void testEquals_DifferentObjects() {
            ParsedSql parsed1 = ParsedSql.parse("SELECT * FROM users");
            ParsedSql parsed2 = ParsedSql.parse("SELECT * FROM orders");
            assertFalse(parsed1.equals(parsed2));
        }

        @Test
        void testEquals_DifferentClass() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users");
            assertFalse(parsed.equals("SELECT * FROM users"));
        }

        @Test
        void testEquals_Null() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users");
            assertFalse(parsed.equals(null));
        }

        @Test
        void testToString() {
            ParsedSql parsed = ParsedSql.parse("SELECT * FROM users WHERE id = :userId");
            String str = parsed.toString();
            assertNotNull(str);
            assertTrue(str.contains("SELECT * FROM users WHERE id = :userId"));
            assertTrue(str.contains("SELECT * FROM users WHERE id = ?"));
        }
    }

    private static int[] subscriptOpeningOffsets(final String sql) {
        return ParsedSql.subscriptOpeningOffsets(sql, SqlParser.tokenizer());
    }

    /**
     * Child-JVM entry point for the shutdown tests in {@link Caching}. It parses SQL inside a JVM shutdown hook, either
     * after the parse cache has been initialized and then closed by its own shutdown hook ({@code afterCacheClosed}), or
     * with {@code ParsedSql} first used (and so initialized) inside the hook ({@code firstUseInHook}), and prints one
     * {@code RESULT} line per parse.
     */
    public static final class ShutdownParseProbe {
        public static void main(final String[] args) {
            final boolean firstUseInHook = "firstUseInHook".equals(args[0]);

            if (!firstUseInHook) {
                ParsedSql.parse("SELECT * FROM t WHERE id = :id"); // initializes the cache, which registers its closing shutdown hook
            }

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    if (!firstUseInHook) {
                        // Shutdown hooks run concurrently: wait until the cache's own hook has closed it.
                        final java.lang.reflect.Field field = ParsedSql.class.getDeclaredField("pool");
                        field.setAccessible(true);
                        final KeyedObjectPool<?, ?> cache = (KeyedObjectPool<?, ?>) field.get(null);
                        final long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);

                        while (!cache.isClosed() && System.nanoTime() < deadline) {
                            Thread.sleep(10);
                        }

                        System.out.println("CACHE_CLOSED " + cache.isClosed());
                    }

                    for (int i = 0; i < 2; i++) {
                        final ParsedSql parsed = ParsedSql.parse("UPDATE t SET a = :a WHERE id = :id");
                        System.out.println("RESULT " + parsed.parameterizedSql() + " " + parsed.namedParameters());
                    }

                    try {
                        ParsedSql.parse(" ");
                        System.out.println("BLANK accepted");
                    } catch (final IllegalArgumentException e) {
                        System.out.println("BLANK IAE");
                    }
                } catch (final Throwable e) { // NOSONAR - report every failure to the parent test
                    System.out.println("FAILED " + e);
                }

                System.out.flush();
            }));
        }
    }

    /** Runs {@link ShutdownParseProbe} in a child JVM on this test's class path and returns its combined output. */
    private static String runShutdownParseProbe(final String mode) throws Exception {
        final java.util.Set<String> classPath = new java.util.LinkedHashSet<>();

        for (ClassLoader loader = Thread.currentThread().getContextClassLoader(); loader != null; loader = loader.getParent()) {
            if (loader instanceof java.net.URLClassLoader) {
                for (final java.net.URL url : ((java.net.URLClassLoader) loader).getURLs()) {
                    classPath.add(java.nio.file.Paths.get(url.toURI()).toString());
                }
            }
        }

        for (final Class<?> cls : List.of(ShutdownParseProbe.class, ParsedSql.class, Strings.class, KeyedObjectPool.class)) {
            final java.security.CodeSource source = cls.getProtectionDomain().getCodeSource();

            if (source != null && source.getLocation() != null) {
                classPath.add(java.nio.file.Paths.get(source.getLocation().toURI()).toString());
            }
        }

        for (final String entry : System.getProperty("java.class.path", "").split(java.io.File.pathSeparator)) {
            if (!entry.isEmpty()) {
                classPath.add(entry);
            }
        }

        final Process process = new ProcessBuilder(java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx128m", "-cp",
                String.join(java.io.File.pathSeparator, classPath), ShutdownParseProbe.class.getName(), mode).redirectErrorStream(true).start();
        final java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        final Thread reader = new Thread(() -> {
            try (java.io.InputStream in = process.getInputStream()) {
                in.transferTo(output);
            } catch (final java.io.IOException e) {
                // The process output ends with the process.
            }
        });
        reader.start();

        try {
            assertTrue(process.waitFor(120, java.util.concurrent.TimeUnit.SECONDS), "child JVM did not exit");
            reader.join(10_000);
        } finally {
            process.destroyForcibly();
        }

        return output.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static void assertCall(final String sql, final String expectedSql, final List<String> expectedNames) {
        final ParsedSql parsed = ParsedSql.parse(sql);
        assertTrue(parsed.isDataOperation(), sql);
        assertEquals(expectedSql, parsed.parameterizedSql(), sql);
        assertEquals(expectedNames, parsed.namedParameters(), sql);
    }

    private static void assertOffsets(final String sql, final int... offsets) {
        final ParsedSql parsed = ParsedSql.parse(sql);
        assertTrue(parsed.isDataOperation(), sql);
        assertEquals(offsets.length, parsed.parameterCount(), sql);
        assertArrayEquals(offsets, parsed.positionalParameterOffsets(), sql);
    }

    private static void assertBindings(final String sql, final int... offsets) {
        final ParsedSql parsed = ParsedSql.parse(sql);
        assertTrue(parsed.isDataOperation(), sql);
        assertEquals(sql, parsed.parameterizedSql(), sql);
        assertEquals(offsets.length, parsed.parameterCount(), sql);
        assertArrayEquals(offsets, parsed.positionalParameterOffsets(), sql);
        assertTrue(parsed.namedParameters().isEmpty(), sql);
    }

    @Test
    public void testDollarQuotedLiteralDoesNotStartSubscriptChain() {
        for (final String literal : List.of("$$hello$$", "$tag$hello$tag$")) {
            final String namedSql = "SELECT " + literal + "[a :b] FROM t";
            final ParsedSql named = ParsedSql.parse(namedSql);
            assertEquals(namedSql, named.parameterizedSql());
            assertEquals(0, named.parameterCount());
            assertTrue(named.namedParameters().isEmpty());

            final String bracketIdSql = "SELECT " + literal + "[what?] FROM t";
            final ParsedSql bracketId = ParsedSql.parse(bracketIdSql);
            assertEquals(0, bracketId.parameterCount());
            assertArrayEquals(new int[0], bracketId.positionalParameterOffsets());
            assertArrayEquals(new int[0], ParsedSql.subscriptOpeningOffsets(bracketIdSql, SqlParser.tokenizer()));

            final String chainedSql = "SELECT " + literal + "[?]['a', ?] FROM t";
            final ParsedSql chained = ParsedSql.parse(chainedSql);
            assertEquals(1, chained.parameterCount());
            assertArrayEquals(new int[] { chainedSql.indexOf('?') }, chained.positionalParameterOffsets());
        }

        // Control: an unquoted identifier ending in '$' still starts a subscript chain.
        assertEquals(2, ParsedSql.parse("SELECT col$[?]['a', ?] FROM t").parameterCount());
    }

    @Test
    public void testFirebirdFirstNamedMarkerSkipMixedStyleRejected() {
        assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT FIRST :n SKIP ? id FROM t"));
        assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT FIRST #{n} SKIP ? id FROM t"));
        assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT FIRST #{ n } SKIP ? id FROM t"));
        assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse("SELECT FIRST :n SKIP ?-1 id FROM t"));
    }

    @Test
    public void testCommentOnlyIbatisMarkerTreatedAsBlankForAmbiguousSkip() {
        assertEquals(1, ParsedSql.parse("SELECT skip ? x, ARRAY[#{/* c */}] FROM t").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT skip ? x, #{/* /* nested */ */} FROM t").parameterCount());
        assertEquals(1, ParsedSql.parse("-- Keep comments\nSELECT skip ? x, #{/* c */} FROM t").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT skip ? x, #{/*+ hint */} FROM t").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT skip ? x, ARRAY[#{-- c\n}] FROM t").parameterCount());
    }

    @Test
    public void testSubscriptUnicodeStringAdjacencyAndBareHashLineAndNestedRowLimit() {
        // Spaced "u & 'k'" inside a subscript is not a PostgreSQL U&'k' string literal.
        assertEquals(1, ParsedSql.parse("SELECT ARRAY[(SELECT skip ? u & 'k' FROM t)]").parameterCount());
        assertEquals(0, ParsedSql.parse("SELECT ARRAY[(SELECT skip ? U&'k' FROM t)]").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT ARRAY[(SELECT TOP (1) ? u & 'k' FROM t)]").parameterCount());
        assertEquals(0, ParsedSql.parse("SELECT ARRAY[doc ? escape u & 'k'] FROM t").parameterCount());

        // Bare "#\n" resets previousWord to "#" so contextual columns on the next line remain JSON operands.
        assertEquals(0, ParsedSql.parse("SELECT 1 #\n values ? 'k' FROM t").parameterCount());
        assertEquals(0, ParsedSql.parse("SELECT a #\n xor ? 'k' FROM t").parameterCount());
        assertEquals(0, ParsedSql.parse("SELECT a #\n glob ? 'k' FROM t").parameterCount());
        assertEquals(0, ParsedSql.parse("SELECT a #\n offset ? 'k' FROM t").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT flags #\n ? result FROM t").parameterCount());

        // Before a row limit the bare "#" is an empty MySQL comment line, so LIMIT and OFFSET keep their bindings whatever follows.
        assertEquals(1, ParsedSql.parse("SELECT a FROM t\n#\nLIMIT ? LOCK IN SHARE MODE").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT a FROM t\n#\n#\n-- c\n#\nLIMIT ? LOCK IN SHARE MODE").parameterCount());
        assertEquals(2, ParsedSql.parse("SELECT a FROM t WHERE b = ?\n#  \r\nLIMIT /* n */ ? LOCK IN SHARE MODE").parameterCount());
        assertEquals(2, ParsedSql.parse("SELECT a FROM t\n#\nLIMIT ? ROWS EXAMINED ?").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT a FROM t LIMIT 5\n#\nOFFSET ? LOCK IN SHARE MODE").parameterCount());
        assertEquals(2, ParsedSql.parse("(SELECT a FROM t\n#\nLIMIT ?) UNION ALL (SELECT b FROM u\n#\nLIMIT ? FOR UPDATE)").parameterCount());
        // A string, dollar-quoted string or binding after the '?' is a JSON key, which no row limit takes.
        assertEquals(0, ParsedSql.parse("SELECT a #\n limit ? E'k' FROM t").parameterCount());
        assertEquals(0, ParsedSql.parse("SELECT a #\n offset ? $$k$$ FROM t").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT a #\n offset ? ? FROM t").parameterCount());
        // A run of bare "#" lines shares one look-ahead.
        final String hashLines = "SELECT a FROM t\n" + "#\n".repeat(100_000) + "LIMIT ? LOCK IN SHARE MODE";
        assertEquals(1, assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> ParsedSql.parse(hashLines)).parameterCount());

        // Nested parenthesized row-limit groups keep outer and inner depths on a stack.
        assertEquals(1, ParsedSql.parse("SELECT TOP ((SELECT TOP (5) ? x FROM t)) a FROM u").parameterCount());
        assertEquals(2, ParsedSql.parse("SELECT TOP ((SELECT TOP (5) ? x FROM t)) ? y FROM u").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT FIRST (SELECT FIRST (5) ? x FROM t) a FROM u").parameterCount());
    }

    @Test
    public void testExplicitGeometricOperandSkipsSubscriptsBeforeCast() {
        for (final String operand : List.of("?- line[1]::line", "?| lseg[1]::lseg", "?- line[1][2]::line")) {
            final String sql = "SELECT ARRAY[" + operand + "] FROM shapes WHERE id = :id";
            final ParsedSql parsed = ParsedSql.parse(sql);
            assertEquals(1, parsed.parameterCount(), sql);
            assertEquals(sql.replace(":id", "?"), parsed.parameterizedSql());
        }
        assertEquals(1, ParsedSql.parse("SELECT ARRAY[?- line[?]::line] FROM shapes").parameterCount());
        assertEquals(2, ParsedSql.parse("SELECT ARRAY[?- line[?]::text] FROM shapes").parameterCount());
        assertEquals(0, ParsedSql.parse("SELECT ARRAY[?- coords[1]::line] FROM shapes").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT ARRAY[?- coords[?]::line] FROM shapes").parameterCount());
        assertEquals(0, ParsedSql.parse("SELECT ?- matrix[1][2]::line FROM shapes").parameterCount());
        assertEquals(0, ParsedSql.parse("SELECT ?- get_lines(id)[1]::line FROM shapes").parameterCount());
        assertEquals(0, ParsedSql.parse("SELECT ?- (coords)[1]::line FROM shapes").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT ?- CAST(? AS line[])[1]::line FROM shapes").parameterCount());
        assertEquals(1, ParsedSql.parse("SELECT ARRAY[?- coords[1]::text] FROM shapes").parameterCount());
    }

    // A '#' line after SQL text is a MySQL comment and a PostgreSQL XOR, so one holding a marker (or ended by a lone CR
    // with text after it) is rejected rather than bound under one reading only.
    static void assertAmbiguousHashLine(final String sql) {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
        assertTrue(e.getMessage().startsWith("Ambiguous '#' line"), e.getMessage());
    }
}
