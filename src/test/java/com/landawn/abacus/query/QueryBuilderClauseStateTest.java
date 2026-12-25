package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Limit;
import com.landawn.abacus.query.entity.Account;

/** Clause sequencing and restoration of staged query state. */
public class QueryBuilderClauseStateTest extends TestBase {
    @Test
    void testAppendRejectsUnterminatedBlockCommentAndKeepsTheBuilder() {
        final SqlBuilder builder = PSC.select("id").from("account");
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> builder.append("frag /* open"));
        assertTrue(failure.getMessage().contains("unterminated block comment"), failure.getMessage());

        final String sql = builder.where(Filters.eq("id", 1)).build().query();
        assertEquals("SELECT id FROM account WHERE id = ?", sql);
    }

    @Test
    void testCriteriaClauseOrderAndLimitAfterOffset() {
        final var ordered = PSC.select("id").from("account").orderBy("id");
        final IllegalStateException whereAfterOrder = assertThrows(IllegalStateException.class,
                () -> ordered.append(Criteria.builder().where(Filters.eq("status", 1)).build()));
        assertEquals("'WHERE' must be added before 'ORDER BY'", whereAfterOrder.getMessage());

        final var offset = PSC.select("id").from("account").offset(2);
        final IllegalStateException criteriaLimit = assertThrows(IllegalStateException.class,
                () -> offset.append(Criteria.builder().limit("9999999999999999999").build()));
        assertTrue(criteriaLimit.getMessage().contains("'" + "LIMIT" + "' must be added before '" + "OFFSET" + "'"), criteriaLimit.getMessage());
    }

    @Test
    void testLimitExpressionAfterOffsetRequiresLimitFirst() {
        final var builder = PSC.select("id").from("account").offset(3);
        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> builder.append(new Limit("9999999999999999999")));
        assertTrue(failure.getMessage().contains("LIMIT") && failure.getMessage().contains("OFFSET"), failure.getMessage());
    }

    @Test
    void testJournalGrowsWhenNestedCheckpointsExceedTheInitialCapacity() throws Exception {
        // Under a positional policy bindings alone roll back by length without a journal; a registered join alias is
        // journaled state, so every nested checkpoint opens a journal level.
        final SqlBuilder builder = PSC.select("a.id").from("account a").join(Account.class, "b").on("b.id = a.id").where(Filters.eq("a.id", 1));
        final String expected = PSC.select("a.id").from("account a").join(Account.class, "b").on("b.id = a.id").where(Filters.eq("a.id", 1)).build().query();
        nestLibraryCheckpoints(builder, 5);

        final Field journalField = AbstractQueryBuilder.class.getDeclaredField("_mutationJournal");
        journalField.setAccessible(true);
        final Object journal = journalField.get(builder);
        final Field offsets = journal.getClass().getDeclaredField("offsets");
        offsets.setAccessible(true);
        assertTrue(((int[]) offsets.get(journal)).length >= 8, "the fifth nested checkpoint grows the journal arrays");

        assertEquals(expected, builder.build().query());
    }

    private static void nestLibraryCheckpoints(final SqlBuilder builder, final int remaining) {
        if (remaining == 0) {
            return;
        }

        try {
            final Method mutateAtomically = AbstractQueryBuilder.class.getDeclaredMethod("mutateAtomically", boolean.class, Runnable.class);
            mutateAtomically.setAccessible(true);
            mutateAtomically.invoke(builder, false, (Runnable) () -> nestLibraryCheckpoints(builder, remaining - 1));
        } catch (final InvocationTargetException e) {
            if (e.getCause() instanceof final RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(e.getCause());
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
