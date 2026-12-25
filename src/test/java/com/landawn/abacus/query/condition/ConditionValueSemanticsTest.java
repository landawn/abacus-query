package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/** Equality, literal rendering and binding order for composite condition values. */
class ConditionValueSemanticsTest extends TestBase {

    @Test
    void testArrayElementsDistinguishNullFromDatesAndContainers() {
        final Equal missing = new Equal("payload", new Object[] { null });
        for (final Object value : List.of(new Date(1234), Set.of(1), new byte[] { 1 })) {
            final Equal populated = new Equal("payload", new Object[] { value });
            assertNotEquals(missing, populated);
            assertNotEquals(populated, missing);
        }
        final Equal scalar = new Equal("payload", new Object[] { 1 });
        final Equal nested = new Equal("payload", new Object[] { new int[] { 1 } });
        assertNotEquals(scalar, nested);
        assertNotEquals(nested, scalar);
    }

    @Test
    void testMembershipLiteralRenderingMatchesScalarRendering() {
        final List<Object> values = List.of("", "''", "'O'Brien'", "水'瓶", (byte) -1, (short) 200, Integer.MIN_VALUE, Long.MIN_VALUE, true, 1.5,
                SqlExpression.of("a -- comment"));
        final String contents = String.join(", ", values.stream().map(v -> AbstractCondition.formatParameter(v, null)).toList());
        assertEquals("x IN (" + contents + ")", new In("x", values).toString());
        assertEquals("x NOT IN (" + contents + ")", new Binary("x", Operator.NOT_IN, values).toString());
        assertEquals("(a, b) IN ((1, 'O''Brien'), (2, ''''))", new In(List.of("a", "b"), List.of(List.of(1, "O'Brien"), List.of(2, "'"))).toString());
        assertThrows(IllegalArgumentException.class, () -> new In("x", List.of(1, Double.NaN)).toString());
    }

    @Test
    void testNestedOperandsWithDifferentLengthsAreUnequal() {
        final Equal id = new Equal("id", 1);
        assertNotEquals(new And(new Or(id)), new And(new Or(id, new Equal("id", 2))));
        final Equal data = new Equal("data", new Object[] { 1 });
        assertNotEquals(data, new Equal("data", new Object[] { 1, 2 }));
        assertNotEquals(data, new Equal("data", 1));
        assertNotEquals(new Equal("data", new Object[] { new Object[] { 1 } }), data);
    }

    @Test
    void testBetweenExpressionsAndMembershipSubqueriesPreserveParameterOrder() {
        final SubQuery lookup = new SubQuery("SELECT id FROM users WHERE region = ?", List.of("east"));
        final Between lower = new Between("created", SqlExpression.of("startDate"), 10);
        final Between upper = new Between("closed", 20, SqlExpression.of("endDate"));
        final Binary binary = new Binary("userId", Operator.IN, lookup);
        final And filter = new And(lower, new Or(List.of()), binary, upper);
        assertEquals(List.of(10, "east", 20), filter.parameters());
        assertFalse(AbstractCondition.hasPlainMembershipValues(binary));
        assertFalse(AbstractCondition.hasPlainMembershipValues(lower));
        assertTrue(AbstractCondition.hasPlainMembershipValues(new Binary("id", Operator.IN, List.of(1, 2))));
    }

    @Test
    void testListEqualityConsidersLengthAndNestedContainerKinds() {
        final Equal shorter = new Equal("data", List.of(List.of(1)));
        final Equal longer = new Equal("data", List.of(List.of(1, 2)));
        assertNotEquals(shorter, longer);
        assertNotEquals(longer, shorter);
        final Equal nestedSet = new Equal("data", List.of(Set.of(1)));
        assertNotEquals(shorter, nestedSet);
        assertNotEquals(nestedSet, shorter);
        final Equal first = new Equal("data", List.of(Map.of("a", 1, "b", 2)));
        final Equal second = new Equal("data", List.of(Map.of("b", 2, "a", 1)));
        assertEquals(first, second);
        assertEquals(first.hashCode(), second.hashCode());
    }
}
