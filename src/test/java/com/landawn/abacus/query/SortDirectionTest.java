package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

public class SortDirectionTest extends TestBase {

    @Test
    void testCompareTo() {
        // Enum compareTo is based on ordinal
        assertTrue(SortDirection.ASC.compareTo(SortDirection.DESC) < 0);
        assertTrue(SortDirection.DESC.compareTo(SortDirection.ASC) > 0);
        assertEquals(0, SortDirection.ASC.compareTo(SortDirection.ASC));
    }

    @Test
    void testEnumComparison() {
        // Test that enum instances are singletons
        SortDirection asc1 = SortDirection.ASC;
        SortDirection asc2 = SortDirection.ASC;
        assertSame(asc1, asc2);

        SortDirection desc1 = SortDirection.DESC;
        SortDirection desc2 = SortDirection.DESC;
        assertSame(desc1, desc2);

        // Test that ASC and DESC are different
        assertNotSame(SortDirection.ASC, SortDirection.DESC);
    }

    @Test
    void testEnumValues() {
        // Test that we have exactly 2 values
        SortDirection[] values = SortDirection.values();
        assertEquals(2, values.length);

        // Test that ASC and DESC are present
        boolean hasAsc = false;
        boolean hasDesc = false;
        for (SortDirection dir : values) {
            if (dir == SortDirection.ASC) {
                hasAsc = true;
            } else if (dir == SortDirection.DESC) {
                hasDesc = true;
            }
        }
        assertTrue(hasAsc);
        assertTrue(hasDesc);
    }

    @Test
    void testEquals() {
        assertEquals(SortDirection.ASC, SortDirection.ASC);
        assertEquals(SortDirection.DESC, SortDirection.DESC);
        assertFalse(SortDirection.ASC.equals(SortDirection.DESC));
    }

    @Test
    void testGetDeclaringClass() {
        assertEquals(SortDirection.class, SortDirection.ASC.getDeclaringClass());
        assertEquals(SortDirection.class, SortDirection.DESC.getDeclaringClass());
    }

    @Test
    void testHashCode() {
        assertNotNull(SortDirection.ASC.hashCode());
        assertNotNull(SortDirection.DESC.hashCode());
    }

    @Test
    void testIsAscending() {
        // Test ASC
        SortDirection ascDirection = SortDirection.ASC;
        assertTrue(ascDirection.isAscending());

        // Test DESC
        SortDirection descDirection = SortDirection.DESC;
        assertFalse(descDirection.isAscending());
    }

    @Test
    void testIsAscending_ASC() {
        assertTrue(SortDirection.ASC.isAscending());
    }

    @Test
    void testIsAscending_DESC() {
        assertFalse(SortDirection.DESC.isAscending());
    }

    @Test
    void testIsDescending() {
        assertTrue(SortDirection.DESC.isDescending());
    }

    @Test
    void testIsDescending_ASC() {
        assertFalse(SortDirection.ASC.isDescending());
    }

    @Test
    void testName() {
        // Test name() method
        assertEquals("ASC", SortDirection.ASC.name());
        assertEquals("DESC", SortDirection.DESC.name());
    }

    @Test
    void testNullLookupPreservesValueOfContract() {
        assertNull(SortDirection.of(null));
        assertThrows(NullPointerException.class, () -> SortDirection.valueOf(null));
    }

    @Test
    void testOf() {
        assertEquals(SortDirection.ASC, SortDirection.of("ASC"));
        assertEquals(SortDirection.ASC, SortDirection.of("asc"));
        assertEquals(SortDirection.ASC, SortDirection.of("Asc"));
        assertEquals(SortDirection.DESC, SortDirection.of("DESC"));
        assertEquals(SortDirection.DESC, SortDirection.of("desc"));
        assertEquals(SortDirection.DESC, SortDirection.of("Desc"));
    }

    @Test
    void testOf_Unrecognized() {
        assertNull(SortDirection.of("up"));
        assertNull(SortDirection.of(""));
        assertNull(SortDirection.of("ASC "));
        assertNull(SortDirection.of(null));
    }

    // R19-11: equalsIgnoreCase folds U+017F (LATIN SMALL LETTER LONG S) onto 'S', so "a" + U+017F + "c" used to resolve to
    // ASC; non-ASCII input is now never recognized, like SqlOperation.of.
    @Test
    void testOf_NonAsciiCaseFoldEquivalentsAreNotRecognized() {
        final char longS = (char) 0x017F;
        final char kelvin = (char) 0x212A;
        final char dotlessI = (char) 0x0131;

        assertNull(SortDirection.of("a" + longS + "c"));
        assertNull(SortDirection.of("A" + longS + "C"));
        assertNull(SortDirection.of("de" + longS + "c"));
        assertNull(SortDirection.of("DE" + longS + "C"));
        assertNull(SortDirection.of("des" + kelvin));
        assertNull(SortDirection.of("asc" + dotlessI));
        assertNull(SortDirection.of("as"));
        assertNull(SortDirection.of("DESCS"));

        assertEquals(SortDirection.ASC, SortDirection.of("aSc"));
        assertEquals(SortDirection.DESC, SortDirection.of("dEsC"));
    }

    @Test
    void testOpposite() {
        assertEquals(SortDirection.DESC, SortDirection.ASC.opposite());
        assertEquals(SortDirection.ASC, SortDirection.DESC.opposite());
        assertEquals(SortDirection.ASC, SortDirection.ASC.opposite().opposite());
    }

    @Test
    void testOrdinal() {
        // Test ordinal values
        assertEquals(0, SortDirection.ASC.ordinal());
        assertEquals(1, SortDirection.DESC.ordinal());
    }

    @Test
    void testSortDirection_classLevelExample() {
        SortDirection direction = SortDirection.ASC;
        assertTrue(direction.isAscending());

        String sql = "SELECT * FROM users ORDER BY name " + SortDirection.DESC;
        assertTrue(sql.contains("DESC"));
    }

    @Test
    void testSortDirection_isAscending() {
        SortDirection direction = SortDirection.ASC;
        boolean ascending = direction.isAscending();
        assertTrue(ascending);

        SortDirection descDirection = SortDirection.DESC;
        boolean descAscending = descDirection.isAscending();
        assertFalse(descAscending);
    }

    @Test
    void testToString() {
        // Test toString returns the enum name
        assertEquals("ASC", SortDirection.ASC.toString());
        assertEquals("DESC", SortDirection.DESC.toString());
    }

    @Test
    void testValueOf() {
        assertEquals(SortDirection.ASC, SortDirection.valueOf("ASC"));
        assertEquals(SortDirection.DESC, SortDirection.valueOf("DESC"));
    }

    @Test
    void testValues() {
        SortDirection[] values = SortDirection.values();
        assertNotNull(values);
        assertEquals(2, values.length);
        assertEquals(SortDirection.ASC, values[0]);
        assertEquals(SortDirection.DESC, values[1]);
    }
}
