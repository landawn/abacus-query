package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;

/** Initialization and checked subquery access for quantified predicates, existence tests and set operations. */
class SubQueryOperandContractTest extends TestBase {

    @Test
    void testQuantifiedConstructorsReadTheSubQueryOperatorOnce() {
        final SubQuery query = new SubQuery("SELECT id FROM users") {
            private int reads;

            @Override
            public Operator operator() {
                return ++reads <= 3 ? super.operator() : null;
            }
        };
        assertEquals(query, new All(query).subQuery());
        assertEquals(query, new Any(query).subQuery());
        assertEquals(query, new Some(query).subQuery());
    }

    @Test
    void testWrappersAndSetOperationsRejectUninitializedSubQuery() {
        final SubQuery uninitialized = new SubQuery();
        assertThrows(IllegalArgumentException.class, () -> new All(uninitialized));
        assertThrows(IllegalArgumentException.class, () -> new Any(uninitialized));
        assertThrows(IllegalArgumentException.class, () -> new Some(uninitialized));
        assertThrows(IllegalArgumentException.class, () -> new Exists(uninitialized));
        assertThrows(IllegalArgumentException.class, () -> new NotExists(uninitialized));
        assertThrows(IllegalArgumentException.class, () -> new Union(uninitialized));
        assertThrows(IllegalArgumentException.class, () -> new UnionAll(uninitialized));
        assertThrows(IllegalArgumentException.class, () -> new Intersect(uninitialized));
        assertThrows(IllegalArgumentException.class, () -> new Except(uninitialized));
        assertThrows(IllegalArgumentException.class, () -> new Minus(uninitialized));
    }

    @Test
    void testSubQueryAccessorsPreserveUninitializedState() {
        assertNull(new All().subQuery());
        assertNull(new Any().subQuery());
        assertNull(new Some().subQuery());
        assertNull(new Exists().subQuery());
        assertNull(new NotExists().subQuery());
    }

    @Test
    void testSubQueryAccessorsRejectNonSubQueryReplacements() {
        final SubQuery query = new SubQuery("SELECT id FROM t");
        final Any any = new Any(query) {
            @Override
            public Condition condition() {
                return Filters.eq("id", 1);
            }
        };
        final Exists exists = new Exists(query) {
            @Override
            public Condition condition() {
                return Filters.eq("id", 2);
            }
        };
        assertThrows(IllegalArgumentException.class, any::subQuery);
        assertThrows(IllegalArgumentException.class, exists::subQuery);
    }

    @Test
    void testQuantifiersExposeTheOriginalSubQueryAndRejectInvalidReplacements() {
        final SubQuery sq = Filters.subQuery("SELECT id FROM orders");
        for (final Cell q : List.of(new All(sq), new Any(sq), new Some(sq))) {
            assertTrue(q instanceof AbstractQuantifiedSubQuery, q.getClass().getName());
            assertTrue(!ComposableCondition.class.isInstance(q));
            assertSame(sq, ((AbstractQuantifiedSubQuery) q).subQuery());
        }

        final Any badQuantified = new Any(sq) {
            @Override
            public Operator operator() {
                return Operator.SOME;
            }

            @Override
            public Condition condition() {
                return Filters.eq("a", 1);
            }
        };
        final IllegalArgumentException quantEx = assertThrows(IllegalArgumentException.class, badQuantified::subQuery);
        assertTrue(quantEx.getMessage().contains("SOME"), quantEx.getMessage());
    }

    @Test
    void testSetOperationsExposeTheOriginalSubQueryAndRejectInvalidReplacements() {
        final SubQuery sq = Filters.subQuery("SELECT id FROM orders");
        for (final Clause op : List.of(new Union(sq), new UnionAll(sq), new Intersect(sq), new Except(sq), new Minus(sq))) {
            assertTrue(op instanceof AbstractSetOperation, op.getClass().getName());
            assertSame(sq, ((AbstractSetOperation) op).subQuery());
        }

        final Union badSetOp = new Union(sq) {
            @Override
            public Operator operator() {
                return Operator.INTERSECT;
            }

            @Override
            public Condition condition() {
                return Filters.eq("a", 1);
            }
        };
        final IllegalArgumentException setOpEx = assertThrows(IllegalArgumentException.class, badSetOp::subQuery);
        assertTrue(setOpEx.getMessage().contains("INTERSECT"), setOpEx.getMessage());
    }
}
