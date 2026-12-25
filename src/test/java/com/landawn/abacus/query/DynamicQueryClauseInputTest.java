package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;

import org.junit.jupiter.api.Test;

class DynamicQueryClauseInputTest {
    @Test
    void testComposedFromCommentsAndBlankMapKeys() {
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
}
