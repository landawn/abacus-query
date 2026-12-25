package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.lang.reflect.Field;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/** Equality when a condition has a missing operand or inconsistent binding metadata. */
public class ConditionEqualityStateTest extends TestBase {
    @Test
    void testBinaryInExpressionEqualityAndHash() throws Exception {
        final SqlExpression shared = new SqlExpression("(SELECT 1)");
        final Binary left = new Binary("id", Operator.IN, shared);
        final Binary sameReference = new Binary("id", Operator.IN, shared);
        final Binary different = new Binary("id", Operator.IN, new SqlExpression("(SELECT 2)"));

        assertEquals(left, sameReference);
        assertEquals(left.hashCode(), sameReference.hashCode());
        assertNotEquals(left, different);
        assertNotEquals(left.hashCode(), different.hashCode());

        final Binary cleared = new Binary("id", Operator.IN, new SqlExpression("(SELECT 3)"));
        final Field propValue = Binary.class.getDeclaredField("propValue");
        propValue.setAccessible(true);
        propValue.set(cleared, null);

        assertFalse(left.equals(cleared));
        assertFalse(cleared.equals(left));
        // A null membership value contributes 0 to the collection hash, distinct from an expression hash.
        assertNotEquals(different.hashCode(), cleared.hashCode());
    }

    @Test
    void testUninitializedInDiffersWhenMembershipIsNull() throws Exception {
        final In valued = new In("status", List.of("open"));
        final In cleared = new In("status", List.of("open"));
        final Field values = com.landawn.abacus.query.condition.AbstractIn.class.getDeclaredField("values");
        values.setAccessible(true);
        values.set(cleared, null);

        assertFalse(valued.equals(cleared));
        assertFalse(cleared.equals(valued));
    }

    @Test
    void testSubQueryInequalityWhenRawParameterCountsDiffer() throws Exception {
        final SubQuery one = new SubQuery("SELECT id FROM account WHERE id = ?", List.of(1));
        final SubQuery same = new SubQuery("SELECT id FROM account WHERE id = ?", List.of(1));
        final SubQuery longer = new SubQuery("SELECT id FROM account WHERE id = ?", List.of(1));
        final Field rawParameters = SubQuery.class.getDeclaredField("rawParameters");
        rawParameters.setAccessible(true);
        rawParameters.set(longer, com.landawn.abacus.util.ImmutableList.of(1, 2));

        assertEquals(one, same);
        assertNotEquals(one, longer);
        assertNotEquals(longer, one);
    }
}
