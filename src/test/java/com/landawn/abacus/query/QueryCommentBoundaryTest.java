package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

class QueryCommentBoundaryTest {
    @Test
    void testAlternativeQuotesDoNotHideAnOpenComment() {
        for (final String literal : List.of("q'[it's]'", "nQ'(it's)'", "'''it's'''", "\"\"\"a\"b\"\"\"")) {
            final String line = literal + " -- tail";
            final String block = literal + " /* tail " + literal.charAt(literal.length() - 1);
            assertEquals(line + "\n", QueryUtil.terminateLineComment(line));
            assertEquals(line + "\n", QueryUtil.terminateLineComment(line + "\n"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment(block), block);
            assertFalse(QueryUtil.hasUnterminatedBlockComment(block + " */"), block);
        }
    }

    @Test
    void testCommentReadingsIgnoreAnIrrelevantTailAfterTheLastOpener() {
        final String tail = "x".repeat(65_536);
        final String prefix = "/* \\ \r # [ --x $$x$$ */ /* done */ ";
        assertFalse(QueryUtil.hasUnterminatedBlockComment(prefix + tail));
        assertTrue(QueryUtil.hasUnterminatedBlockComment(prefix + tail + " /* unfinished"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("/* complete */ " + tail + " ' [ # -- $$"));
    }

    @Test
    void testCommentScanningAcrossQuoteAndLineEndingModes() {
        assertFalse(QueryUtil.hasUnterminatedBlockComment("SELECT '\\' , `\\` -- /*"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("b'x\\'y' AND c = 'C:\\' -- end\r /* open '"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("a[1 /* unfinished"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("[a -- /*"));
    }

    @Test
    void testCommentValidationChecksTheCompleteReading() {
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
    void testLastOpenerInsideQuotedRegionsUsesDialectCommentRules() {
        assertTrue(QueryUtil.hasUnterminatedBlockComment("'a\\'/*'"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("$$'$$ /* x '"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("$$'a /* x '"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("/* a */ \"/*\""));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("[a/*b]"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("a # it's\n/* x 'y'"));
        // The apostrophe belongs to an H2 line comment or an Oracle literal. It cannot hide the next opener.
        assertTrue(QueryUtil.hasUnterminatedBlockComment("a // it's\n/* x 'y'"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("n = q'[it's]' /* x '"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("a // it's\n/* x 'y' */"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("n = q'[it's]' /* x ' */"));
    }

    @Test
    void testOverlappingDelimitersCanStartANestedComment() {
        final String unit = "'/*'+2*/* /* */ ";
        assertFalse(QueryUtil.tokenizeExpression(unit.repeat(2048) + "lastColumn").isEmpty());
        assertTrue(QueryUtil.tokenizeExpression(unit + " */ id").contains("id"));
    }

    @Test
    void testSkipsStillReadPastTheLastOpenerToFindClosers() {
        final String tail = "x".repeat(4096);
        assertFalse(QueryUtil.hasUnterminatedBlockComment("'/*" + tail + "'"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("'/*" + tail));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("\"/*" + tail + "\""));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("/* outer /* inner " + tail + " */ */"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("/* outer /* inner " + tail + " */"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("-- /*" + tail));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("--x /*" + tail));
    }
}
