package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.Iterator;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/** Ownership, copying and allocation bounds for values and name collections accepted by conditions. */
class ConditionSnapshotTest extends TestBase {

    @Test
    void testEqualsAnyRejectsEmptyPrimitiveArraysAndKeepsByteArrayAsOneValue() {
        final NamedProperty property = NamedProperty.of("data");
        assertThrows(IllegalArgumentException.class, () -> property.equalsAny(new int[0]));
        assertThrows(IllegalArgumentException.class, () -> property.equalsAny((long[]) null));
        final byte[] data = { 1, 2 };
        final Or alternatives = property.equalsAny((Object) data);
        data[0] = 3;
        assertEquals(List.of(new Equal("data", new byte[] { 1, 2 })), alternatives.conditions());
        assertEquals(List.of(new Equal("data", null)), property.equalsAny((Object) null).conditions());
    }

    @Test
    void testMixedPrimitiveRowsPreserveTypesAndEncounterOrder() {
        final int[] ints = { 3, 4 };
        final List<Object> rows = List.of(new boolean[] { true, false }, new char[] { 'a', 'b' }, new byte[] { 1, 2 }, ints, new short[] { 5, 6 },
                new long[] { 7, 8 }, new float[] { 9, 10 }, new double[] { 11, 12 });
        final List<String> keys = List.of("a", "b");
        final In in = new In(keys, rows);
        final NotIn notIn = new NotIn(keys, rows);
        ints[0] = 99;

        assertEquals(List.of(true, false, 'a', 'b', (byte) 1, (byte) 2, 3, 4, (short) 5, (short) 6, 7L, 8L, 9F, 10F, 11D, 12D), in.parameters());
        assertEquals(in.parameters(), notIn.parameters());
        assertEquals(List.of(3, 4), in.values().get(3));
        assertThrows(IllegalArgumentException.class, () -> new In(keys, List.of(new int[] { 1, 2 }, new short[] { 3 })));
    }

    @Test
    void testTypedArraySnapshotsAccommodateClonesOfTheBaseClass() {
        final class EventDate extends Date {
            private static final long serialVersionUID = 1L;

            @Override
            public Date clone() {
                return new Date(getTime());
            }
        }
        final class EventCalendar extends GregorianCalendar {
            private static final long serialVersionUID = 1L;

            @Override
            public GregorianCalendar clone() {
                final GregorianCalendar copy = new GregorianCalendar();
                copy.setTimeInMillis(getTimeInMillis());
                return copy;
            }
        }

        final EventDate[] shared = { new EventDate() };
        shared[0].setTime(1234);
        final Equal equal = new Equal("dates", new EventDate[][] { shared, shared });
        shared[0].setTime(4321);
        final Object[] exposed = (Object[]) equal.propValue();
        assertSame(exposed[0], exposed[1]);
        final Date copy = (Date) ((Object[]) exposed[0])[0];
        assertEquals(new Date(1234), copy);
        copy.setTime(0);
        final Object[] binding = (Object[]) equal.parameters().get(0);
        assertEquals(new Date(1234), ((Object[]) binding[0])[0]);

        final EventCalendar[] calendars = { new EventCalendar() };
        calendars[0].setTimeInMillis(1234);
        final In in = new In("dates", List.of((Object) calendars));
        calendars[0].setTimeInMillis(4321);
        assertEquals(1234, ((GregorianCalendar) ((Object[]) in.parameters().get(0))[0]).getTimeInMillis());
        assertEquals(Date[][].class, new Equal("dates", new Date[][] { { new Date(1234) } }).propValue().getClass());
    }

    @Test
    void testSnapshotDistinguishesCompletedBranchesFromActiveAncestors() {
        final byte[] bytes = { 1 };
        final Object[] shared = { bytes };
        final Object[] nested = { shared, bytes };
        final Object[] source = { bytes, shared, nested };
        final Equal condition = new Equal("payload", source);
        final Object[] snapshot = (Object[]) condition.propValue();
        assertNotSame(bytes, snapshot[0]);
        assertSame(snapshot[0], ((Object[]) snapshot[1])[0]);
        assertSame(snapshot[1], ((Object[]) snapshot[2])[0]);
        assertSame(snapshot[0], ((Object[]) snapshot[2])[1]);
        assertNotSame(snapshot[0], ((Object[]) condition.propValue())[0]);

        // The first two branches have completed before the cycle in the third is encountered.
        nested[1] = source;
        assertThrows(IllegalArgumentException.class, () -> new Equal("payload", source));
    }

    @Test
    void testNameCollectionsUseEncounteredElementsWhenSizeWouldOverflow() {
        final List<String> expected = List.of("a", "b");
        final Collection<String> names = new AbstractCollection<>() {
            @Override
            public Iterator<String> iterator() {
                return expected.iterator();
            }

            @Override
            public int size() {
                return Integer.MAX_VALUE;
            }
        };
        final SubQuery query = new SubQuery("t", names, null);
        assertEquals(expected, query.selectPropNames());
        assertEquals(expected, new InSubQuery(names, query).propNames());
        assertEquals(expected, new In(names, List.of(List.of(1, 2))).propNames());
        assertEquals(expected, new Using(names).columnNames());
        assertEquals(expected, new CrossJoin(names).joinEntities());
        assertEquals("ORDER BY a, b", new OrderBy(names).toString());
        assertEquals("GROUP BY a, b", new GroupBy(names).toString());
    }

    @Test
    void testScalarCollectionReportedAsMembershipIsReadForEveryExpansion() {
        final List<Object> values = new ArrayList<>(List.of(1, 2));
        final Binary condition = new Binary("id", Operator.EQUAL, values) {
            @Override
            public Operator operator() {
                return Operator.IN;
            }
        };

        final List<?> original = condition.parameters();
        values.set(0, SqlExpression.of("other_id"));
        values.add(3);
        assertEquals("id IN (other_id, 2, 3)", condition.toString());
        assertEquals(List.of(2, 3), condition.parameters());
        assertEquals(condition.parameters(), new And(condition).parameters());
        assertEquals(List.of(1, 2), original);
    }
}
