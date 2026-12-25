package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class IntersectTest extends TestBase {

    @Test
    void testConstructor() {
        SubQuery subQuery = Filters.subQuery("SELECT customer_id FROM customers WHERE status = 'active'");
        Intersect intersect = new Intersect(subQuery);

        assertNotNull(intersect);
        assertEquals(Operator.INTERSECT, intersect.operator());
        assertEquals(subQuery, intersect.condition());
    }

    @Test
    void testConstructorWithNullSubQuery() {
        assertThrows(IllegalArgumentException.class, () -> new Intersect(null));
    }

    @Test
    void testGetCondition() {
        SubQuery subQuery = Filters.subQuery("SELECT customer_id FROM orders");
        Intersect intersect = new Intersect(subQuery);
        SubQuery retrieved = (SubQuery) intersect.condition();
        assertNotNull(retrieved);
        assertEquals(subQuery, retrieved);
    }

    @Test
    void testSubQueryAccessor() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM table1");
        Intersect intersect = new Intersect(subQuery);
        assertSame(subQuery, intersect.subQuery());
    }

    @Test
    void testSubQueryAccessor_DefaultConstructor_ReturnsNull() {
        // Uninitialized (Kryo) instance: subQuery() must return null without a ClassCastException.
        Intersect intersect = new Intersect();
        assertNull(intersect.subQuery());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterCases")
    void testParameters(final String description, final Intersect intersect, final List<Object> expectedParameters) {
        List<Object> params = intersect.parameters();
        assertNotNull(params);
        assertEquals(expectedParameters, params);
    }

    @Test
    void testToString() {
        SubQuery subQuery = Filters.subQuery("SELECT employee_id FROM assignments");
        Intersect intersect = new Intersect(subQuery);

        assertTrue(intersect.toSql(NamingPolicy.NO_CHANGE).contains("INTERSECT"));
        assertTrue(intersect.toString().contains("INTERSECT"));
    }

    @Test
    void testToStringWithNamingPolicy() {
        SubQuery subQuery = Filters.subQuery("SELECT userId FROM userTable");
        Intersect intersect = new Intersect(subQuery);

        assertTrue(intersect.toSql(NamingPolicy.SCREAMING_SNAKE_CASE).contains("INTERSECT"));
    }

    @Test
    void testHashCode() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM table1");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM table1");
        Intersect intersect1 = new Intersect(subQuery1);
        Intersect intersect2 = new Intersect(subQuery2);
        assertEquals(intersect1.hashCode(), intersect2.hashCode());
    }

    @Test
    void testEquals() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM table1");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM table1");
        SubQuery subQuery3 = Filters.subQuery("SELECT id FROM table2");

        Intersect intersect1 = new Intersect(subQuery1);
        Intersect intersect2 = new Intersect(subQuery2);
        Intersect intersect3 = new Intersect(subQuery3);

        assertEquals(intersect1, intersect1);
        assertEquals(intersect1, intersect2);
        assertNotEquals(intersect1, intersect3);
        assertNotEquals(intersect1, new Union(subQuery1));
        assertNotEquals(intersect1, null);
        assertNotEquals(null, intersect1);
        assertNotEquals(intersect1, "string");
    }

    private static Stream<Arguments> parameterCases() {
        return Stream.of(
                Arguments.of("Raw SQL without placeholders has empty parameters",
                        new Intersect(Filters.subQuery("SELECT product_id FROM promotions WHERE discount > 0")), List.of()),
                Arguments.of("Raw SQL with single placeholder",
                        new Intersect(Filters.subQuery("SELECT user_id FROM activity WHERE last_login > ?", Arrays.asList("2023-01-01"))),
                        List.of("2023-01-01")),
                Arguments.of("Raw SQL with multiple placeholders",
                        new Intersect(Filters.subQuery("SELECT id FROM table WHERE value BETWEEN ? AND ?", Arrays.asList(1, 2))), List.of(1, 2)));
    }
}
