package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

class SqlTokenBoundaryTest {
    @Test
    void testCommentScanningAcrossQuoteAndLineEndingModes() {
        assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT '\\' , `\\` -- /*"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("b'x\\'y' AND c = 'C:\\' -- end\r /* open '"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("a[1 /* unfinished"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("[a -- /*"));
    }

    @Test
    void testCommentTokensDistinguishEmptyTextFromPaddedWords() {
        assertTrue(SqlParser.isCommentOrSpaceToken("/* note */"));
        assertTrue(SqlParser.isCommentOrSpaceToken("-- note"));
        assertTrue(SqlParser.isCommentOrSpaceToken(""));
        assertTrue(SqlParser.isCommentOrSpaceToken(null));
        assertFalse(SqlParser.isCommentOrSpaceToken(" x"));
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
    void testHashAfterUsingNeedsAMergeTarget() {
        // The hash starts a comment after a derived table or a broken target, even when USING precedes it.
        for (final String prefix : List.of("SELECT * FROM f(x) USING", "MERGE INTO ) USING", "MERGE INTO ] USING", "MERGE INTO + USING",
                "MERGE INTO a.b.c.d.e USING")) {
            // A temporary table would make ":ignored" a binding; the kept '#' comment line makes it ambiguous instead.
            ParsedSqlTest.assertAmbiguousHashLine(prefix + " #note :ignored\n WHERE id = :id");
            assertEquals(List.of("id"), ParsedSql.parse(prefix + " #note ignored\n WHERE id = :id").namedParameters(), prefix);
        }
        // PERCENT without a preceding TOP expression cannot introduce a temporary table either.
        assertEquals(-1, SqlParser.indexOfToken("PERCENT #note WHERE", "WHERE", 0, false));
        final ParsedSql merge = ParsedSql.parse("MERGE INTO dbo.t WITH (HOLDLOCK) USING #src s ON t.id = :id AND s.id = :other");
        assertEquals("MERGE INTO dbo.t WITH (HOLDLOCK) USING #src s ON t.id = ? AND s.id = ?", merge.parameterizedSql());
        assertEquals(List.of("id", "other"), merge.namedParameters());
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

    @Test
    void sortModifiersNeedAKeyButKeywordNamesCanStillBeKeys() {
        for (final String spec : List.of("DESC", "a, ASC", "NULLS LAST", "x, DESC NULLS FIRST")) {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(spec));
        }
        QueryUtil.checkRenderedSortItems("first, last DESC, coalesce(a, b) NULLS FIRST");
        for (final String gap : List.of("/* a /* b */ c */", "\u00a0", "--x\n")) {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems("NULLS " + gap + " LAST"));
        }
    }

    @Test
    void composedFromCommentsAndBlankMapKeys() {
        final var builder = DynamicQuery.builder();
        final var aliases = new java.util.LinkedHashMap<String, String>();
        aliases.put("a /*", "x");
        aliases.put(" ", "y");
        final var error = assertThrows(IllegalArgumentException.class, () -> builder.select().append(aliases));
        assertTrue(error.getMessage().contains("blank"));
        builder.from().append("t").join("u /* a /* b */ c */", "1=1");
        assertEquals("FROM t JOIN u /* a /* b */ c */ ON 1=1", builder.build());
    }

    @Test
    void placeholderCapacityIncludesTheLineEndWithoutAllocatingTheBuffer() throws ReflectiveOperationException {
        final var length = DynamicQuery.ClauseBuilder.class.getDeclaredMethod("framedLength", String.class);
        length.setAccessible(true);
        final int maximum = Integer.MAX_VALUE - 8;
        final long surrounding = maximum - 4L - 3L;
        assertEquals(maximum, QueryUtil.checkPlaceholderLength(2, surrounding + (long) length.invoke(null, "abc")));
        assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkPlaceholderLength(2, surrounding + (long) length.invoke(null, "--x")));
    }

    @Test
    void commentValidationChecksTheCompleteReading() {
        for (final String text : List.of("arr['a]'] = '[' -- c", "arr['a]'] -- [ --", "(arr)['a]'] -- [ --", "fn()['a]'] = '[' -- c",
                "\"arr\"['a]'] = '[' -- c", "ARRAY ['a]'] = '[' -- c", "a # 'b\n' -- c")) {
            assertEquals(text + "\n", QueryUtil.terminateLineComment(text));
        }
        assertEquals("[first] [-- quoted]", QueryUtil.terminateLineComment("[first] [-- quoted]"));
        assertFalse(QueryUtil.hasSqlTokenOutsideComments("/* outer /* inner */ id"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("a # \"\n'a\\'' \"b\\\" /* \" '"));
        for (final String prefix : List.of("b", "B")) {
            final String mixed = "a = " + prefix + "'x\\'y' AND c = 'C:\\' ";
            // The final apostrophe closes an ordinary misreading after the block opener.
            assertTrue(QueryUtil.hasUnterminatedBlockComment(mixed + "/* open '"));
            assertEquals(mixed + "-- c\n", QueryUtil.terminateLineComment(mixed + "-- c"));
            assertFalse(QueryUtil.hasUnterminatedBlockComment("a = " + prefix + "'x\\'y' /* closed */"));
        }
    }

    @Test
    void fragmentsCanCompleteDollarStringsAcrossDialectComments() {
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

    @Test
    void placeholderPrefixIsCheckedTogetherWithThePreviousFragment() {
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
    void placeholderBoundariesAreCheckedBeforeTheClosingPostfix() {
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
    void quotedAndSubscriptBoundariesKeepTheirOriginalMeaning() {
        for (final String key : List.of("[a's] [b's]", "[a\"b] [c\"d]", "[a/*] [*/b]")) {
            assertEquals(7, SqlParser.indexOfToken("SELECT " + key + " FROM t", key));
        }
        assertEquals(List.of("id"), ParsedSql.parse("SELECT * FROM (SELECT arr[(1)]['])']) t, #t2 WHERE id = :id").namedParameters());
        assertEquals(1, ParsedSql.parse("SELECT ?- $$::line$$").parameterCount());
        assertEquals(0, ParsedSql.parse("SELECT ?- $$a$$::line").parameterCount());
        for (final String value : List.of("q'-42'AS x", "q'-42'FROM t", "q'-a\\'b'", "q'-abc'AS x", "q'\uD801\uDC00'AS x")) {
            assertEquals(List.of("id"), ParsedSql.parse("SELECT " + value + " WHERE id = :id").namedParameters(), value);
        }
        final StringBuilder tags = new StringBuilder();
        for (int i = 0; i < 2048; i++) {
            tags.append("$a").append(i).append("$x, ");
        }
        for (final String prefix : List.of(tags.toString(), "q'\u03b1x', ".repeat(2048))) {
            assertEquals(List.of("id"), ParsedSql.parse("SELECT " + prefix + "$q$body:ignored$q$, q'\u03b2:ignored\u03b2', :id").namedParameters());
        }
        assertTrue(SqlParser.isSyntacticallyReadQuery("#a /*\n".repeat(2048) + "SELECT 1"));
    }

    @Test
    void unmatchedTagsAndTypedStringsKeepFollowingBindings() {
        for (final String value : List.of("$$total", "$tag$total", "q'-42'", "nQ'!no closer'", "q'.5'")) {
            final String prefix = "SELECT " + value + " FROM t WHERE id=";
            assertEquals(List.of("id"), ParsedSql.parse(prefix + ":id").namedParameters(), value);
            assertEquals(List.of("id"), ParsedSql.parse(prefix + "#{id}").namedParameters(), value);
            assertArrayEquals(new int[] { prefix.length() }, ParsedSql.parse(prefix + "?").positionalParameterOffsets(), value);
        }
        assertEquals(List.of("id"), ParsedSql.parse("SELECT $$?$$, $q$:x$q$, q'!it's ?!', :id").namedParameters());
    }

    @Test
    void tokenModesKeepNestedCommentsAndSubscriptsConsistent() {
        final String afterHash = "SELECT arr[1] # x\n['a] b'";
        assertTrue(SqlParser.tokenizeExpression(afterHash, SqlParser.tokenizer(), false).contains("['a] b'"));
        assertFalse(SqlParser.tokenizeExpression(afterHash, SqlParser.tokenizer(), true).contains("['a] b'"));
        assertTrue(QueryUtil.tokenizeExpression("SELECT * FROM #t1 JOIN /* a /* b */ c */ #t2").contains("#t2"));
        assertTrue(QueryUtil.tokenizeExpression("SELECT /* /* a */ */ $$ ' $$ ' FROM -- x\n#t1").contains("#t1"));
        final String item = "['a] b']";
        assertTrue(QueryUtil.tokenizeExpression("SELECT arr[1] /* /* x */ y */ " + item).contains(item));
        assertTrue(SqlParser.tokenizeExpression("SELECT 1 # arr[1] " + item, SqlParser.tokenizer(), true).contains(item));
        assertFalse(SqlParser.tokenizeExpression("SELECT 1 # arr[1] " + item, SqlParser.tokenizer(), false).contains(item));
        assertEquals(14, SqlParser.indexOfToken("SELECT arr[0] " + item + " FROM t", item));
        assertTrue(SqlParser.isInsertOrReplaceQuery("WITH c AS (SELECT q'[it's ok]' AS x) INSERT OR REPLACE INTO t SELECT * FROM c"));
    }

    @Test
    void tableHintsBeforeTempTablesRetainTheRestOfTheQuery() {
        for (final String table : List.of(".dbo.t WITH (NOLOCK)", "..t TABLESAMPLE (10 PERCENT)", "s, .dbo.t WITH (NOLOCK)")) {
            final String prefix = "SELECT * FROM " + table + ", #temp WHERE id = ";
            assertEquals(prefix + "?", ParsedSql.parse(prefix + ":id").parameterizedSql(), table);
            assertEquals(List.of("id"), ParsedSql.parse(prefix + ":id").namedParameters(), table);
        }
    }

    @Test
    void classifierRecognizesStatementFormsAcrossTokenBoundaries() {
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
    void jsonKeysAndQuotedValuesDoNotAddBindings() {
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
    void invalidMarkersCannotConsumeBracesFromDollarQuotedText() {
        for (final String sql : List.of("SELECT #{a AND d = $$}$$", "SELECT ARRAY[#{a, d = $$}$$]", "SELECT ARRAY[$$]$$, #{a] + x}")) {
            assertThrows(IllegalArgumentException.class, () -> ParsedSql.parse(sql), sql);
        }
        assertEquals(List.of("x"), ParsedSql.parse("SELECT ARRAY[$$]$$, #{x}]").namedParameters());
    }

    @Test
    void retainedCommentsDoNotSetTheFollowingLinesCommentState() {
        for (final String prefix : List.of("SELECT credit --debit // note\n", "SELECT credit --#\n", "SELECT 1 /* /* # */ */ ", "SELECT a // c --debit\n")) {
            final ParsedSql parsed = ParsedSql.parse(prefix + "WHERE id = :id /* a\nb */ AND x = 1");
            assertEquals(List.of("id"), parsed.namedParameters());
            assertTrue(parsed.parameterizedSql().endsWith("WHERE id = ? AND x = 1"), parsed.parameterizedSql());
        }
    }

    @Test
    void overlappingDelimitersCanStartANestedComment() {
        final String unit = "'/*'+2*/* /* */ ";
        assertFalse(QueryUtil.tokenizeExpression(unit.repeat(2048) + "lastColumn").isEmpty());
        assertTrue(QueryUtil.tokenizeExpression(unit + " */ id").contains("id"));
    }

    @Test
    void supplementaryContractionsDistantDollarTagsAndHashCommentFunctions() {
        // Multi-letter words starting with or continuing into supplementary letters or combining marks
        // are not single-letter contractions, so both named and positional bindings survive.
        for (final String literal : List.of("q'-a'\uD835\uDC00b", "q'-a'\uD835\uDC00\uD835\uDC01", "q'-a'x\uD835\uDC00", "q'-a'x\u0301yz",
                "q'-a'\uD835\uDC00\u0301b")) {
            final String prefix = "SELECT " + literal + " WHERE id = ";
            assertEquals(List.of("id"), ParsedSql.parse(prefix + ":id").namedParameters(), literal);
            assertArrayEquals(new int[] { prefix.length() }, ParsedSql.parse(prefix + "?").positionalParameterOffsets(), literal);
        }
        // A single supplementary or combining-mark accented letter right after the apostrophe stays an ambiguous contraction.
        for (final String literal : List.of("q'-a'\uD835\uDC00", "q'-a'x\u0301", "q'-a'\u00E1")) {
            assertEquals(List.of(), ParsedSql.parse("SELECT " + literal + " WHERE id = :id").namedParameters(), literal);
        }

        // Arbitrary SQL spans between distant '$' must not be indexed as dollar tags, while real tags still match.
        final String longGap = "x + 1 ".repeat(1024);
        assertEquals(List.of("id"), ParsedSql.parse("SELECT $a$ " + longGap + "$b$body:ignored$b$, :id").namedParameters());

        // Retained MySQL hash comment tokens do not hide the '(' of a function call, are never themselves function names,
        // and #tmp identifiers are not skipped as comment trivia.
        final List<String> withLfHash = List.of("myFunc", " ", "# note\n", "(");
        final List<String> withCrHash = List.of("myFunc", "# note\r", "(");
        assertTrue(SqlParser.isFunctionName(withLfHash, 0));
        assertFalse(SqlParser.isFunctionName(withLfHash, 2));
        assertTrue(SqlParser.isFunctionName(withCrHash, 0));
        assertFalse(SqlParser.isFunctionName(withCrHash, 1));
        assertFalse(SqlParser.isFunctionName(List.of("# note\n", "("), 0));
        assertFalse(SqlParser.isFunctionName(List.of("myFunc", "#tmp", "("), 0));
    }
}
