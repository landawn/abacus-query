package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

class TokenAndBindingConsistencyTest extends TestBase {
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
    void testQuotedAndSubscriptBoundariesKeepTheirOriginalMeaning() {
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
    void testSupplementaryContractionsDistantDollarTagsAndHashCommentFunctions() {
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

    @Test
    void testTokenModesKeepNestedCommentsAndSubscriptsConsistent() {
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
}
