package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Timestamp;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Dsl;

/** Primitive boxing, snapshot identity and deep value semantics across binding predicates. */
class ConditionValuesTest extends TestBase {

    @Test
    void testBoxPrimitiveArrayRejectsEmptyNumericAndBooleanInputs() {
        assertThrows(IllegalArgumentException.class, () -> ConditionValues.boxPrimitiveArray(new int[0], "values"));
        assertThrows(IllegalArgumentException.class, () -> ConditionValues.boxPrimitiveArray(new boolean[0], "values"));
        assertThrows(IllegalArgumentException.class, () -> ConditionValues.boxPrimitiveArray(null, "values"));
        assertThrows(AssertionError.class, () -> ConditionValues.boxPrimitiveArrayInto(new Object[1], new Object[1]));
    }

    @Test
    void testStoreSnapshotHandlesNullAndWidenedDateClones() {
        class WideningDate extends Date {
            private static final long serialVersionUID = 1L;
            private final boolean returnNull;

            WideningDate(final long time, final boolean returnNull) {
                super(time);
                this.returnNull = returnNull;
            }

            @Override
            public Object clone() {
                return returnNull ? null : new Date(getTime());
            }
        }

        // A Date subclass returning base Date from clone() widens the narrow subclass array to Object[].
        final WideningDate[] widenedInput = { new WideningDate(1_000L, false) };
        final Object[] widenedSnapshot = ConditionValues.copyArray(widenedInput).values();
        assertSame(Object[].class, widenedSnapshot.getClass());
        assertEquals(new Date(1_000L), widenedSnapshot[0]);

        // A Date subclass returning null from clone() stores null without widening the array.
        final WideningDate[] nullCloneInput = { new WideningDate(2_000L, true) };
        final Object[] nullCloneSnapshot = ConditionValues.copyArray(nullCloneInput).values();
        assertSame(WideningDate[].class, nullCloneSnapshot.getClass());
        assertNull(nullCloneSnapshot[0]);
    }

    @Test
    void testSharedSubArraysAreSnapshotInLinearSize() {
        // A depth-26 "diamond" DAG has 27 distinct arrays but 2^26 tree paths; expanding it into a tree
        // used to take seconds per level and run out of memory.
        Object[] current = { new Date(1), new Date(2) };
        for (int i = 0; i < 26; i++) {
            current = new Object[] { current, current };
        }

        final long start = System.nanoTime();
        final Equal equal = new Equal("x", current);
        final Object[] exposed = (Object[]) equal.propValue();
        assertTrue(System.nanoTime() - start < 2_000_000_000L);

        // The snapshot keeps the input's sharing but never shares an array with the caller.
        assertSame(exposed[0], exposed[1]);
        assertNotSame(current, exposed);
        assertNotSame(current[0], exposed[0]);

        // Mutating the caller's leaf afterwards must not change the condition.
        Object[] leaf = current;
        while (leaf[0] instanceof Object[]) {
            leaf = (Object[]) leaf[0];
        }
        ((Date) leaf[0]).setTime(99);
        Object[] exposedLeaf = (Object[]) equal.propValue();
        while (exposedLeaf[0] instanceof Object[]) {
            exposedLeaf = (Object[]) exposedLeaf[0];
        }
        assertEquals(new Date(1), exposedLeaf[0]);

        // A real cycle is still rejected even when shared sub-arrays are reused.
        final Object[] shared = { new Date(3) };
        final Object[] cyclic = { shared, shared, null };
        final Object[] inner = { cyclic };
        cyclic[2] = inner;
        assertThrows(IllegalArgumentException.class, () -> new Equal("x", cyclic));
    }

    @Test
    void testRepeatedPrimitiveArrayIsSnapshotOnce() {
        // One primitive array repeated in every slot is copied once, not once per slot.
        final int[] big = new int[10_000];
        final Object[] slots = new Object[1_000];
        Arrays.fill(slots, big);

        final long start = System.nanoTime();
        final Equal equal = new Equal("x", slots);
        final Object[] exposed = (Object[]) equal.propValue();
        assertSame(exposed[0], exposed[slots.length - 1]);
        assertNotSame(big, exposed[0]);
        assertEquals(equal, new Equal("x", slots));
        assertEquals(equal.hashCode(), new Equal("x", slots).hashCode());
        assertTrue(System.nanoTime() - start < 2_000_000_000L);

        big[0] = 42;
        assertEquals(0, ((int[]) ((Object[]) equal.propValue())[0])[0]);
    }

    @Test
    void testSnapshotCopiesNestedStringArraysBesideMutableDates() {
        final String[] nested = { "a", "b" };
        final Equal arrayEq = new Equal("arr", new Object[] { nested, new Date(1000L) });
        nested[0] = "mutated";
        assertEquals("a", ((String[]) ((Object[]) arrayEq.propValue())[0])[0]);
    }

    @Test
    void testArrayEqualityChecksLengthAndElementType() {
        assertNotEquals(new Equal("arr", new Object[] { 1, 2 }), new Equal("arr", new Object[] { 1 }));
        assertNotEquals(new Equal("arr", new Object[] { 1 }), new Equal("arr", new String[] { "1" }));
    }

    @Test
    void testSharedSubArraysHashAndCompareInLinearTime() {
        // Two independently built, equal depth-26 DAGs: a tree walk would visit 2^26 leaves per hashCode/equals.
        final Equal left = new Equal("x", diamond(26, 1, new int[] { 1, 2, 3 }));
        final Equal right = new Equal("x", diamond(26, 1, new int[] { 1, 2, 3 }));
        final Equal different = new Equal("x", diamond(26, 7, new int[] { 1, 2, 3 }));
        final Equal differentLeaf = new Equal("x", diamond(26, 1, new int[] { 1, 2, 4 }));

        final long start = System.nanoTime();
        assertEquals(left.hashCode(), right.hashCode());
        assertEquals(left, right);
        assertEquals(right, left);
        assertNotEquals(left, different);
        assertNotEquals(left, differentLeaf);
        assertNotEquals(differentLeaf, left);
        assertTrue(System.nanoTime() - start < 2_000_000_000L);

        // The memoized hash is still Arrays.deepHashCode (checked on a depth small enough to expand).
        final Object[] small = diamond(4, 1, new int[] { 5, 6 });
        assertEquals(Arrays.deepHashCode(small), ConditionValues.hash(small, 0, false));
        assertEquals(Arrays.deepHashCode(small), ConditionValues.hash(new Equal("x", small).propValue(), 0, false));
        assertTrue(ConditionValues.same(small, diamond(4, 1, new int[] { 5, 6 }), 0, false));
    }

    @Test
    void testSmallPrimitiveLeavesCompareByContents() {
        final Object[] original = { new byte[] { 1, 2 }, new int[] { 3 }, new boolean[0] };
        final Object[] copy = { new byte[] { 1, 2 }, new int[] { 3 }, new boolean[0] };
        final Equal a = new Equal("x", original);
        final Equal b = new Equal("x", copy);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        ((byte[]) copy[0])[1]++;
        assertNotEquals(a, new Equal("x", copy));
        copy[0] = new int[] { 1, 2 };
        assertNotEquals(a, new Equal("x", copy));
    }

    @Test
    void testPrimitiveLeavesWithAndWithoutSharing() {
        // Sharing must not change the hash or make equality skip a different right-hand leaf.
        for (final int size : List.of(64, 65, 100, 1_000)) {
            final byte[] bytes = new byte[size];
            bytes[size - 1] = 1;
            final Object[] shared = { bytes, null, bytes };
            final Object[] distinct = { bytes.clone(), null, bytes.clone() };
            assertEquals(Arrays.deepHashCode(shared), ConditionValues.hash(shared, 0, false));
            assertEquals(ConditionValues.hash(shared, 0, false), ConditionValues.hash(distinct, 0, false));
            assertTrue(ConditionValues.same(shared, distinct, 0, false));
            assertTrue(ConditionValues.same(distinct, shared, 0, false));
            final Object[] nested = { bytes, shared, distinct };
            assertEquals(Arrays.deepHashCode(nested), ConditionValues.hash(nested, 0, false));
            assertTrue(ConditionValues.same(nested, new Object[] { bytes.clone(), distinct, shared }, 0, false));
            ((byte[]) distinct[2])[size - 1]++;
            assertFalse(ConditionValues.same(shared, distinct, 0, false));
            assertFalse(ConditionValues.same(distinct, shared, 0, false));
            assertFalse(ConditionValues.same(nested, new Object[] { bytes.clone(), distinct, shared }, 0, false));
        }
    }

    @Test
    void testWidePrimitiveArraysCompareByContentAcrossSharingPatterns() {
        for (final int width : List.of(17, 18, 32, 128)) {
            final byte[] leaf = new byte[100];
            final Object[] shared = new Object[width];
            final Object[] distinct = new Object[width];
            for (int i = 0; i < width; i++) {
                shared[i] = i % 2 == 0 ? leaf : new int[100];
                distinct[i] = i % 2 == 0 ? leaf.clone() : new int[100];
            }

            final Equal left = new Equal("a", shared);
            final Equal right = new Equal("a", distinct);
            assertTrue(ConditionValues.copyArray(shared).shared());
            assertFalse(ConditionValues.copyArray(distinct).shared());
            assertEquals(Arrays.deepHashCode(distinct), ConditionValues.hash(distinct, 0, false));
            assertEquals(left.hashCode(), right.hashCode());
            assertEquals(left, right);
            assertEquals(right, left);

            // A later occurrence of the same left leaf may have a different right partner.
            ((byte[]) distinct[width % 2 == 0 ? width - 2 : width - 1])[99]++;
            final Equal changed = new Equal("a", distinct);
            assertNotEquals(left, changed);
            assertNotEquals(changed, left);
            assertNotEquals(right, changed);
            assertEquals(left, right);
        }
    }

    @Test
    void testArrayBindingsUseJavaDeepContentSemanticsAcrossComponentTypes() {
        final Object[] a = { new String[] { "x" }, new Object[0], new int[][] { { 1 }, { 2 } }, null, new double[] { Double.NaN } };
        final Object[] b = { new Object[] { "x" }, new Integer[0], new Object[] { new int[] { 1 }, new int[] { 2 } }, null, new double[] { Double.NaN } };
        assertEquals(Arrays.deepHashCode(a), ConditionValues.hash(a, 0, false));
        assertEquals(new Equal("x", a), new Equal("x", b));
        assertEquals(new Equal("x", a).hashCode(), new Equal("x", b).hashCode());
        b[1] = new Integer[] { 1 };
        assertFalse(new Equal("x", a).equals(new Equal("x", b)));
    }

    @Test
    void testDateAndTimestampBindingsCompareSymmetrically() {
        final Date date = new Date(1_000L);
        final Timestamp timestamp = new Timestamp(date.getTime());

        for (final boolean array : new boolean[] { false, true }) {
            final List<Condition> dates = bindingPredicates(array ? new Date[] { date } : date);
            final List<Condition> timestamps = bindingPredicates(array ? new Timestamp[] { timestamp } : timestamp);

            for (int i = 0; i < dates.size(); i++) {
                assertNotEquals(dates.get(i), timestamps.get(i));
                assertNotEquals(timestamps.get(i), dates.get(i));
            }
        }

        final Equal first = new Equal("data", timestamp);
        final Equal copy = new Equal("data", new Timestamp(date.getTime()));
        assertEquals(first, copy);
        assertEquals(first.hashCode(), copy.hashCode());
        timestamp.setNanos(1);
        assertNotEquals(first, new Equal("data", timestamp));
    }

    @Test
    void testDeepArrayBindingsStayIsolatedAndComparableAcrossPredicates() {
        final int depth = 10_000;
        final byte[] leaf = { 1, 2 };
        Object[] first = { leaf, null };
        Object[] copy = { new byte[] { 1, 2 }, null };
        for (int i = 0; i < depth; i++) {
            first = new Object[] { first, i };
            copy = new Object[] { copy, i };
        }

        final List<Condition> predicates = bindingPredicates(first);
        final List<Condition> equivalent = bindingPredicates(copy);
        leaf[0] = 9;
        final List<Condition> different = bindingPredicates(first);

        for (int i = 0; i < predicates.size(); i++) {
            final Condition predicate = predicates.get(i);
            final int hash = predicate.hashCode();
            Object[] binding = (Object[]) predicate.parameters().get(0);
            for (int level = depth; level > 0; level--) {
                binding = (Object[]) binding[0];
            }
            assertArrayEquals(new byte[] { 1, 2 }, (byte[]) binding[0]);
            ((byte[]) binding[0])[0] = 3;
            assertEquals(equivalent.get(i), predicate);
            assertEquals(hash, equivalent.get(i).hashCode());
            assertEquals(hash, predicate.hashCode());
            assertFalse(predicate.equals(different.get(i)));
        }
    }

    @Test
    void testSharedAndDistinctArrayOperandsHaveTheSameValueSemantics() {
        final int[] leaf = new int[100];
        final Object[] shared = { leaf, new Object[] { leaf } };
        final Object[] distinct = { leaf.clone(), new Object[] { leaf.clone() } };
        assertTrue(ConditionValues.copyArray(shared).shared());
        assertFalse(ConditionValues.copyArray(distinct).shared());
        final List<Condition> a = bindingPredicates(shared);
        final List<Condition> b = bindingPredicates(distinct);
        assertEquals(a, b);
        assertEquals(b, a);
        assertEquals(a.hashCode(), b.hashCode());

        // Either bound or row can contain sharing. Copying the next operand must
        // preserve the result of the earlier one in both orders.
        final List<Condition> mixed = List.of(new Between("x", shared, distinct), new In("x", List.of(distinct, shared)),
                new In(List.of("x", "y"), List.of(List.of(shared, distinct))), new SubQuery("SELECT ?, ?", List.of(distinct, shared)));
        final List<Condition> separate = List.of(new Between("x", distinct, distinct), new In("x", List.of(distinct, distinct)),
                new In(List.of("x", "y"), List.of(List.of(distinct, distinct))), new SubQuery("SELECT ?, ?", List.of(distinct, distinct)));
        assertEquals(mixed, separate);
        assertEquals(separate, mixed);
        assertEquals(mixed.hashCode(), separate.hashCode());
    }

    private static Object[] diamond(final int depth, final long firstMillis, final int[] sharedLeaf) {
        Object[] current = { new Date(firstMillis), new Date(2), sharedLeaf, sharedLeaf };
        for (int i = 0; i < depth; i++) {
            current = new Object[] { current, current, sharedLeaf };
        }
        return current;
    }

    private static List<Condition> bindingPredicates(final Object value) {
        final List<?> values = List.of(value);
        return List.of(new Equal("data", value), new Between("data", value, 7), new In("data", values), new Binary("data", Operator.NOT_IN, values),
                new In(List.of("data", "id"), List.of(List.of(value, 7))), new SubQuery("SELECT ?", values),
                Dsl.PSC.select("id").from("items").where(new Equal("data", value)).toSubQuery());
    }
}
