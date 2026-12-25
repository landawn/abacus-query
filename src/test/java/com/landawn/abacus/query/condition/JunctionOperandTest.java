package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.LinkedList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.util.ImmutableList;

/** Boolean identities and structural sharing in conjunctions and disjunctions. */
class JunctionOperandTest {

    @Test
    void testEmptyJunctionInputsPreserveBooleanIdentities() {
        for (final Junction conjunction : List.of(new And(Collections.<Condition> emptyList()), new And(Collections.<Condition> emptySet()),
                new And(ImmutableList.<Condition> empty()), And.ofValidated(new LinkedList<>()))) {
            assertEquals("1 = 1", conjunction.toString());
            assertTrue(conjunction.parameters().isEmpty());
        }
        assertEquals("1 = 0", Or.ofValidated(new LinkedList<>()).toString());
    }

    @Test
    void testPersistentJunctionCannotMutateASharedPrefix() {
        final And start = new And(new Equal("id", 1));
        final And pair = start.and(new Equal("id", 2));
        final And three = pair.and(new Equal("id", 3));
        // The internal list permits insertions only when a serializer reconstructs an empty instance.
        assertThrows(UnsupportedOperationException.class, () -> pair.conditions.add(1, new Equal("id", 4)));
        assertEquals(List.of(1), start.parameters());
        assertEquals(List.of(1, 2), pair.parameters());
        assertEquals(List.of(1, 2, 3), three.parameters());
        assertNotEquals(new And(pair), new And(new Or(pair.conditions())));
    }
}
