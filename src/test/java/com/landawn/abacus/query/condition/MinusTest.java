package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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

public class MinusTest extends TestBase {

    @Test
    void testConstructor() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM table1");
        Minus minus = new Minus(subQuery);
        assertNotNull(minus);
        assertEquals(Operator.MINUS, minus.operator());
        assertEquals(subQuery, minus.condition());
    }

    @Test
    void testFactoryWithSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT product_id FROM sales");
        Minus minus = Filters.minus(subQuery);

        assertNotNull(minus);
        assertEquals(Operator.MINUS, minus.operator());
        assertEquals(subQuery, minus.condition());
    }

    @Test
    void testGetCondition() {
        SubQuery subQuery = Filters.subQuery("SELECT DISTINCT customer_id FROM orders");
        Minus minus = new Minus(subQuery);
        SubQuery retrieved = (SubQuery) minus.condition();
        assertNotNull(retrieved);
        assertEquals(subQuery, retrieved);
    }

    @Test
    void testSubQueryAccessor() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM table1");
        Minus minus = new Minus(subQuery);
        assertSame(subQuery, minus.subQuery());
    }

    @Test
    void testSubQueryAccessor_DefaultConstructor_ReturnsNull() {
        // Uninitialized (Kryo) instance: subQuery() must return null without a ClassCastException.
        Minus minus = new Minus();
        assertNull(minus.subQuery());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterCases")
    void testParameters(final String description, final Minus minus, final List<Object> expectedParameters) {
        List<Object> params = minus.parameters();
        assertNotNull(params);
        assertEquals(expectedParameters, params);
    }

    @Test
    void testToString() {
        SubQuery subQuery = Filters.subQuery("SELECT product_id FROM inventory");
        Minus minus = new Minus(subQuery);

        assertTrue(minus.toSql(NamingPolicy.NO_CHANGE).contains("MINUS"));
        assertTrue(minus.toString().contains("MINUS"));
    }

    @Test
    void testHashCode() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM table1");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM table1");
        Minus minus1 = new Minus(subQuery1);
        Minus minus2 = new Minus(subQuery2);
        assertEquals(minus1.hashCode(), minus2.hashCode());
    }

    @Test
    void testEquals() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM test");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM test");
        SubQuery subQuery3 = Filters.subQuery("SELECT id FROM other");

        Minus minus1 = Filters.minus(subQuery1);
        Minus minus2 = Filters.minus(subQuery2);
        Minus minus3 = Filters.minus(subQuery3);

        assertEquals(minus1, minus1);
        assertEquals(minus1, minus2);
        assertNotEquals(minus1, minus3);
        assertNotEquals(minus1, new Union(subQuery1));
        assertNotEquals(minus1, null);
        assertNotEquals(null, minus1);
        assertNotEquals(minus1, "not a Minus");
    }

    private static Stream<Arguments> parameterCases() {
        return Stream.of(
                Arguments.of("Raw SQL via factory has empty parameters", Filters.minus(Filters.subQuery("SELECT id FROM archived_records")), List.of()),
                Arguments.of("Single condition via constructor", new Minus(Filters.subQuery("sales", List.of("product_id"), new Equal("region", "WEST"))),
                        List.of("WEST")),
                Arguments.of("Unassigned employees via constructor",
                        new Minus(Filters.subQuery("project_assignments", List.of("employee_id"), new Equal("status", "ACTIVE"))), List.of("ACTIVE")),
                Arguments.of("Single condition via factory",
                        Filters.minus(Filters.subQuery("orders", Arrays.asList("customer_id"), Filters.gt("order_date", "2023-01-01"))), List.of("2023-01-01")),
                Arguments
                        .of("Complex AND subquery via factory",
                                Filters.minus(Filters.subQuery("orders", Arrays.asList("customer_id"),
                                        Filters.and(Filters.eq("status", "cancelled"), Filters.gt("date", "2023-01-01")))),
                                List.of("cancelled", "2023-01-01")));
    }
}
