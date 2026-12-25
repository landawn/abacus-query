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

public class ExceptTest extends TestBase {

    @Test
    void testConstructor() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM table1");
        Except except = new Except(subQuery);
        assertNotNull(except);
        assertEquals(Operator.EXCEPT, except.operator());
        assertEquals(subQuery, except.condition());
    }

    @Test
    void testGetCondition() {
        SubQuery subQuery = Filters.subQuery("SELECT DISTINCT customer_id FROM orders");
        Except except = new Except(subQuery);
        SubQuery retrieved = (SubQuery) except.condition();
        assertNotNull(retrieved);
        assertEquals(subQuery, retrieved);
    }

    @Test
    void testSubQueryAccessor() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM table1");
        Except except = new Except(subQuery);
        assertSame(subQuery, except.subQuery());
    }

    @Test
    void testSubQueryAccessor_DefaultConstructor_ReturnsNull() {
        // Uninitialized (Kryo) instance: subQuery() must return null without a ClassCastException.
        Except except = new Except();
        assertNull(except.subQuery());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterCases")
    void testParameters(final String description, final Except except, final List<Object> expectedParameters) {
        List<Object> params = except.parameters();
        assertNotNull(params);
        assertEquals(expectedParameters, params);
    }

    @Test
    void testExcludesRowsForOrdersRecentSalesAndManagement() {
        SubQuery customersWithOrders = Filters.subQuery("orders", Arrays.asList("DISTINCT customer_id"), Filters.ge("order_date", "2023-01-01"));
        Except activeWithoutOrders = Filters.except(customersWithOrders);
        assertEquals(List.of("2023-01-01"), activeWithoutOrders.parameters());

        SubQuery recentlySold = Filters.subQuery("order_items oi JOIN orders o ON oi.order_id = o.id", Arrays.asList("oi.product_id"),
                Filters.gt("o.order_date", "2023-06-01"));
        Except notRecentlySold = Filters.except(recentlySold);
        assertEquals(List.of("2023-06-01"), notRecentlySold.parameters());

        SubQuery managers = Filters.subQuery("employees", Arrays.asList("employee_id"),
                Filters.or(Filters.eq("is_manager", true), Filters.like("title", "%Manager%"), Filters.like("title", "%Director%")));
        Except nonManagement = Filters.except(managers);
        assertEquals(List.of(true, "%Manager%", "%Director%"), nonManagement.parameters());
    }

    @Test
    void testExceptVsMinus() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM temp");

        Except except = Filters.except(subQuery);
        Minus minus = Filters.minus(subQuery);

        assertEquals(Operator.EXCEPT, except.operator());
        assertEquals(Operator.MINUS, minus.operator());
        assertEquals(except.condition(), minus.condition());
    }

    @Test
    void testExceptWithCriteria() {
        SubQuery excludedUsers = Filters.subQuery("SELECT user_id FROM banned_users");

        Criteria criteria = Criteria.builder().where(Filters.eq("status", "active")).except(excludedUsers).build();

        List<Clause> aggregations = criteria.setOperations();
        assertEquals(1, aggregations.size());
        assertEquals(Operator.EXCEPT, aggregations.get(0).operator());
    }

    @Test
    void testToString() {
        SubQuery subQuery = Filters.subQuery("SELECT product_id FROM sales");
        Except except = new Except(subQuery);

        assertTrue(except.toSql(NamingPolicy.NO_CHANGE).contains("EXCEPT"));
        assertTrue(except.toString().contains("EXCEPT"));
    }

    @Test
    void testToStringWithNamingPolicy() {
        SubQuery subQuery = Filters.subQuery("SELECT userId FROM bannedUsers");
        Except except = Filters.except(subQuery);

        assertTrue(except.toSql(NamingPolicy.SNAKE_CASE).contains("EXCEPT"));
    }

    @Test
    void testHashCode() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM table1");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM table1");
        Except except1 = new Except(subQuery1);
        Except except2 = new Except(subQuery2);
        assertEquals(except1.hashCode(), except2.hashCode());
    }

    @Test
    void testEquals() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM excluded");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM excluded");
        SubQuery subQuery3 = Filters.subQuery("SELECT id FROM included");

        Except except1 = Filters.except(subQuery1);
        Except except2 = Filters.except(subQuery2);
        Except except3 = Filters.except(subQuery3);

        assertEquals(except1, except1);
        assertEquals(except1, except2);
        assertNotEquals(except1, except3);
        assertNotEquals(except1, new Union(subQuery1));
        assertNotEquals(except1, null);
        assertNotEquals(null, except1);
        assertNotEquals(except1, "string");
    }

    private static Stream<Arguments> parameterCases() {
        return Stream.of(
                Arguments.of("Raw SQL has empty parameters", new Except(Filters.subQuery("SELECT skill_id FROM job_requirements WHERE job_id = 123")),
                        List.of()),
                Arguments.of("Single WHERE condition via constructor",
                        new Except(Filters.subQuery("order_items", List.of("product_id"), new GreaterThan("order_date", "2024-01-01"))), List.of("2024-01-01")),
                Arguments.of("Complex subquery with joins and nested AND/OR", Filters.except(Filters.subQuery("users u JOIN departments d ON u.dept_id = d.id",
                        Arrays.asList("u.id"), Filters.and(Filters.eq("d.location", "Remote"),
                                Filters.or(Filters.eq("u.type", "contractor"), Filters.lt("u.hire_date", "2020-01-01")), Filters.ne("u.status", "active")))),
                        List.of("Remote", "contractor", "2020-01-01", "active")));
    }
}
