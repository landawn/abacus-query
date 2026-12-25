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
import java.util.function.Supplier;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class UnionTest extends TestBase {

    @Test
    void testConstructor() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM table1");
        Union union = new Union(subQuery);
        assertNotNull(union);
        assertEquals(Operator.UNION, union.operator());
        assertEquals(subQuery, union.condition());
    }

    @Test
    void testFactoryWithSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT id, name FROM customers WHERE city='LA'");
        Union union = Filters.union(subQuery);

        assertNotNull(union);
        assertEquals(Operator.UNION, union.operator());
        assertEquals(subQuery, union.condition());
    }

    @Test
    void testNullSubQueryMessageNamesSubQuery() {
        for (final Supplier<Object> ctor : List.<Supplier<Object>> of(() -> new Union(null), () -> new UnionAll(null), () -> new Intersect(null),
                () -> new Except(null), () -> new Minus(null), () -> Criteria.builder().union(null))) {
            final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, ctor::get);
            assertTrue(e.getMessage().contains("subQuery"), e.getMessage());
        }
    }

    @Test
    void testGetCondition() {
        SubQuery subQuery = Filters.subQuery("SELECT * FROM orders");
        Union union = new Union(subQuery);
        SubQuery retrieved = (SubQuery) union.condition();
        assertNotNull(retrieved);
        assertEquals(subQuery, retrieved);
    }

    @Test
    void testSubQueryAccessor() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM table1");
        Union union = new Union(subQuery);
        assertSame(subQuery, union.subQuery());
    }

    @Test
    void testSubQueryAccessor_DefaultConstructor_ReturnsNull() {
        // Uninitialized (Kryo) instance: subQuery() must return null without a ClassCastException.
        Union union = new Union();
        assertNull(union.subQuery());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterCases")
    void testParameters(final String description, final Union union, final List<Object> expectedParameters) {
        List<Object> params = union.parameters();
        assertNotNull(params);
        assertEquals(expectedParameters, params);
        assertEquals(union.subQuery().parameters(), params);
    }

    @Test
    void testToString() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM customers");
        Union union = new Union(subQuery);

        assertTrue(union.toSql(NamingPolicy.NO_CHANGE).contains("UNION"));
        assertTrue(union.toString().contains("UNION"));
    }

    @Test
    void testHashCode() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM table1");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM table1");
        Union union1 = new Union(subQuery1);
        Union union2 = new Union(subQuery2);
        assertEquals(union1.hashCode(), union2.hashCode());
    }

    @Test
    void testEquals() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM users");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM users");
        SubQuery subQuery3 = Filters.subQuery("SELECT id FROM customers");

        Union union1 = Filters.union(subQuery1);
        Union union2 = Filters.union(subQuery2);
        Union union3 = Filters.union(subQuery3);

        assertEquals(union1, union1);
        assertEquals(union1, union2);
        assertNotEquals(union1, union3);
        assertNotEquals(union1, new UnionAll(subQuery1));
        assertNotEquals(union1, null);
        assertNotEquals(null, union1);
        assertNotEquals(union1, "not a union");
    }

    private static Stream<Arguments> parameterCases() {
        return Stream
                .of(Arguments.of("Single condition via constructor", new Union(Filters.subQuery("customers", List.of("*"), new Equal("status", "active"))),
                        List.of("active")),
                        Arguments.of("Single condition via factory", Filters
                                .union(Filters.subQuery("users", Arrays.asList("id", "name"), Filters.eq("active", true))), List.of(true)),
                        Arguments.of("Complex AND subquery via factory", Filters.union(Filters.subQuery("orders", Arrays.asList("customer_id", "total"),
                                Filters.and(Filters.gt("total", 1000), Filters.eq("status", "completed")))), List.of(1000, "completed")));
    }
}
