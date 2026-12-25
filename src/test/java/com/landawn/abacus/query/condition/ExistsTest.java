package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

public class ExistsTest extends TestBase {

    @Test
    void testConstructor() {
        SubQuery subQuery = Filters.subQuery("SELECT 1 FROM orders WHERE orders.customer_id = customers.id");
        Exists exists = Filters.exists(subQuery);

        assertNotNull(exists);
        assertEquals(Operator.EXISTS, exists.operator());
        assertEquals(subQuery, exists.condition());
    }

    @Test
    void testConstructor_WithRawSQLSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT 1 FROM orders WHERE customer_id = users.id");
        Exists condition = new Exists(subQuery);
        assertNotNull(condition);
        assertEquals(Operator.EXISTS, condition.operator());
    }

    @Test
    void testConstructor_WithStructuredSubQuery() {
        Condition whereCondition = new Equal("status", "active");
        SubQuery subQuery = Filters.subQuery("orders", Arrays.asList("id"), whereCondition);
        Exists condition = new Exists(subQuery);
        assertNotNull(condition);
    }

    @Test
    void testNullSubQueryMessageNamesSubQuery() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Exists(null));
        assertTrue(e.getMessage().contains("subQuery"), e.getMessage());
    }

    @Test
    void testGetOperator() {
        SubQuery subQuery = Filters.subQuery("SELECT 1 FROM products");
        Exists condition = new Exists(subQuery);
        assertEquals(Operator.EXISTS, condition.operator());
    }

    @Test
    void testInheritance() {
        SubQuery subQuery = Filters.subQuery("SELECT 1 FROM orders");
        Exists condition = new Exists(subQuery);
        assertTrue(condition instanceof ComposableCell);
        assertTrue(condition instanceof AbstractCondition);
        assertTrue(condition instanceof Condition);
    }

    @Test
    void testGetConditionAndSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users WHERE active = true");
        Exists condition = new Exists(subQuery);
        SubQuery retrieved = (SubQuery) condition.condition();
        assertNotNull(retrieved);
        assertEquals(subQuery, retrieved);
        assertSame(subQuery, condition.subQuery());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterCases")
    void testParameters(final String description, final Exists condition, final List<Object> expectedParameters) {
        List<Object> params = condition.parameters();
        assertNotNull(params);
        assertEquals(expectedParameters, params);
    }

    @Test
    void testCustomerOrderAndProductStockExistence() {
        SubQuery hasOrders = Filters.subQuery("orders", Arrays.asList("1"),
                Filters.and(Filters.eq("orders.customer_id", "customers.id"), Filters.ge("order_date", "2023-01-01")));
        Exists customersWithRecentOrders = Filters.exists(hasOrders);

        assertNotNull(customersWithRecentOrders);
        assertTrue(customersWithRecentOrders.parameters().contains("2023-01-01"));

        SubQuery hasStock = Filters.subQuery("inventory", Arrays.asList("1"),
                Filters.and(Filters.eq("inventory.product_id", "products.id"), Filters.gt("quantity", 0)));
        Exists productsInStock = Filters.exists(hasStock);

        assertNotNull(productsInStock);
        assertTrue(productsInStock.parameters().contains(0));
    }

    @Test
    void testNotExists() {
        SubQuery subQuery = Filters.subQuery("SELECT 1 FROM blocked_users WHERE id = users.id");
        NotExists notExists = Filters.notExists(subQuery);

        assertNotNull(notExists);
        assertEquals(Operator.NOT_EXISTS, notExists.operator());
    }

    @Test
    void testPerformanceConsideration() {
        SubQuery optimal = Filters.subQuery("SELECT 1 FROM large_table WHERE condition = true");
        Exists exists1 = Filters.exists(optimal);

        SubQuery lessOptimal = Filters.subQuery("SELECT * FROM large_table WHERE condition = true");
        Exists exists2 = Filters.exists(lessOptimal);

        assertTrue(exists1.toString().contains("SELECT 1"));
        assertTrue(exists2.toString().contains("SELECT *"));
    }

    @Test
    void testToString() {
        SubQuery subQuery = Filters.subQuery("SELECT 1 FROM subordinates WHERE manager_id = emp.id");
        Exists exists = Filters.exists(subQuery);

        assertEquals("EXISTS (SELECT 1 FROM subordinates WHERE manager_id = emp.id)", exists.toString());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toSqlCases")
    void testToSql(final String description, final Exists condition, final NamingPolicy namingPolicy, final String expectedSql) {
        assertEquals(expectedSql, condition.toSql(namingPolicy));
    }

    @Test
    void testToStringWithNamingPolicy() {
        SubQuery subQuery = Filters.subQuery("SELECT 1 FROM orderItems WHERE orderId = orders.id");
        Exists exists = Filters.exists(subQuery);

        String result = exists.toSql(NamingPolicy.SNAKE_CASE);
        assertTrue(result.contains("EXISTS"));
    }

    @Test
    void testHashCode() {
        SubQuery subQuery1 = Filters.subQuery("SELECT 1 FROM orders");
        SubQuery subQuery2 = Filters.subQuery("SELECT 1 FROM orders");
        SubQuery subQuery3 = Filters.subQuery("SELECT 1 FROM products");
        Exists cond1 = new Exists(subQuery1);
        Exists cond2 = new Exists(subQuery2);
        Exists cond3 = new Exists(subQuery3);

        assertEquals(cond1.hashCode(), cond2.hashCode());
        assertNotEquals(cond1.hashCode(), cond3.hashCode());
    }

    @Test
    void testEquals() {
        SubQuery subQuery1 = Filters.subQuery("SELECT 1 FROM orders WHERE customer_id = 100");
        SubQuery subQuery2 = Filters.subQuery("SELECT 1 FROM orders WHERE customer_id = 100");
        SubQuery subQuery3 = Filters.subQuery("SELECT 1 FROM orders WHERE customer_id = 200");

        Exists exists1 = Filters.exists(subQuery1);
        Exists exists2 = Filters.exists(subQuery2);
        Exists exists3 = Filters.exists(subQuery3);

        assertEquals(exists1, exists1);
        assertEquals(exists1, exists2);
        assertNotEquals(exists1, exists3);
        assertNotEquals(exists1, null);
        assertNotEquals(null, exists1);
        assertNotEquals(exists1, "string");
    }

    private static Stream<Arguments> parameterCases() {
        return Stream.of(Arguments.of("Raw SQL has empty parameters", new Exists(Filters.subQuery("SELECT 1 FROM orders")), List.of()),
                Arguments.of("Single WHERE condition parameter", new Exists(Filters.subQuery("orders", Arrays.asList("id"), new Equal("status", "active"))),
                        List.of("active")),
                Arguments.of("Multiple AND parameters via factory",
                        Filters.exists(
                                Filters.subQuery("orders", Arrays.asList("id"), Filters.and(Filters.eq("customer_id", 123), Filters.eq("status", "pending")))),
                        List.of(123, "pending")),
                Arguments.of("Multiple AND parameters via constructor", new Exists(
                        Filters.subQuery("orders", Arrays.asList("id"), new And(Arrays.asList(new Equal("status", "active"), new GreaterThan("total", 100))))),
                        List.of("active", 100)));
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(
                Arguments.of("Raw SQL NO_CHANGE", new Exists(Filters.subQuery("SELECT 1 FROM orders WHERE status = 'active'")), NamingPolicy.NO_CHANGE,
                        "EXISTS (SELECT 1 FROM orders WHERE status = 'active')"),
                Arguments.of("Correlated SubQuery NO_CHANGE", new Exists(Filters.subQuery("SELECT 1 FROM orders o WHERE o.customer_id = customers.id")),
                        NamingPolicy.NO_CHANGE, "EXISTS (SELECT 1 FROM orders o WHERE o.customer_id = customers.id)"),
                Arguments.of("JOIN SubQuery NO_CHANGE",
                        new Exists(Filters.subQuery("SELECT 1 FROM order_items oi JOIN orders o ON oi.order_id = o.id WHERE o.status = 'active'")),
                        NamingPolicy.NO_CHANGE, "EXISTS (SELECT 1 FROM order_items oi JOIN orders o ON oi.order_id = o.id WHERE o.status = 'active')"),
                Arguments.of("Structured SubQuery NO_CHANGE", new Exists(Filters.subQuery("users", Arrays.asList("id", "name"), new Equal("active", true))),
                        NamingPolicy.NO_CHANGE, "EXISTS (SELECT id, name FROM users WHERE active = true)"));
    }
}
