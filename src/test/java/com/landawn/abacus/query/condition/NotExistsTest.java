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

public class NotExistsTest extends TestBase {

    @Test
    void testConstructor_WithRawSQLSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT 1 FROM orders WHERE customer_id = users.id");
        NotExists condition = new NotExists(subQuery);
        assertNotNull(condition);
        assertEquals(Operator.NOT_EXISTS, condition.operator());
        assertEquals(subQuery, condition.condition());
    }

    @Test
    void testConstructor_WithStructuredSubQuery() {
        Condition whereCondition = new Equal("status", "inactive");
        SubQuery subQuery = Filters.subQuery("orders", Arrays.asList("id"), whereCondition);
        NotExists condition = new NotExists(subQuery);
        assertNotNull(condition);
        assertEquals(Operator.NOT_EXISTS, condition.operator());
    }

    @Test
    void testNullSubQueryMessageNamesSubQuery() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new NotExists(null));
        assertTrue(e.getMessage().contains("subQuery"), e.getMessage());
    }

    @Test
    void testGetOperator() {
        SubQuery subQuery = Filters.subQuery("SELECT 1 FROM products");
        NotExists condition = new NotExists(subQuery);
        assertEquals(Operator.NOT_EXISTS, condition.operator());
    }

    @Test
    void testGetConditionAndSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users WHERE active = false");
        NotExists condition = new NotExists(subQuery);
        SubQuery retrieved = (SubQuery) condition.condition();
        assertNotNull(retrieved);
        assertEquals(subQuery, retrieved);
        assertSame(subQuery, condition.subQuery());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterCases")
    void testParameters(final String description, final NotExists condition, final List<Object> expectedParameters) {
        List<Object> params = condition.parameters();
        assertNotNull(params);
        assertEquals(expectedParameters, params);
    }

    @Test
    void testToString() {
        SubQuery subQuery = Filters.subQuery("SELECT 1 FROM orders WHERE orders.customer_id = customers.id");
        NotExists condition = new NotExists(subQuery);

        assertEquals("NOT EXISTS (SELECT 1 FROM orders WHERE orders.customer_id = customers.id)", condition.toString());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toSqlCases")
    void testToSql(final String description, final NotExists condition, final NamingPolicy namingPolicy, final String expectedSql) {
        assertEquals(expectedSql, condition.toSql(namingPolicy));
    }

    @Test
    void testHashCode() {
        SubQuery subQuery1 = Filters.subQuery("SELECT 1 FROM orders");
        SubQuery subQuery2 = Filters.subQuery("SELECT 1 FROM orders");
        SubQuery subQuery3 = Filters.subQuery("SELECT 1 FROM products");
        NotExists cond1 = new NotExists(subQuery1);
        NotExists cond2 = new NotExists(subQuery2);
        NotExists cond3 = new NotExists(subQuery3);

        assertEquals(cond1.hashCode(), cond2.hashCode());
        assertNotEquals(cond1.hashCode(), cond3.hashCode());
    }

    @Test
    void testEquals() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM users WHERE deleted = true");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM users WHERE deleted = true");
        SubQuery subQuery3 = Filters.subQuery("SELECT 1 FROM invoices");

        NotExists cond1 = new NotExists(subQuery1);
        NotExists cond2 = new NotExists(subQuery2);
        NotExists cond3 = new NotExists(subQuery3);

        assertEquals(cond1, cond1);
        assertEquals(cond1, cond2);
        assertNotEquals(cond1, cond3);
        assertNotEquals(cond1, null);
        assertNotEquals(null, cond1);
        assertNotEquals(cond1, "string");
    }

    private static Stream<Arguments> parameterCases() {
        return Stream.of(Arguments.of("Raw SQL has empty parameters", new NotExists(Filters.subQuery("SELECT 1 FROM orders")), List.of()),
                Arguments.of("Single WHERE condition parameter",
                        new NotExists(Filters.subQuery("orders", Arrays.asList("id"), new Equal("status", "cancelled"))), List.of("cancelled")),
                Arguments.of("Multiple AND conditions", new NotExists(
                        Filters.subQuery("orders", Arrays.asList("id"), new And(Arrays.asList(new Equal("cancelled", true), new LessThan("amount", 10))))),
                        List.of(true, 10)));
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(
                Arguments.of("Cancelled orders NO_CHANGE", new NotExists(Filters.subQuery("SELECT 1 FROM orders WHERE status = 'cancelled'")),
                        NamingPolicy.NO_CHANGE, "NOT EXISTS (SELECT 1 FROM orders WHERE status = 'cancelled')"),
                Arguments.of("Orphaned records check NO_CHANGE",
                        new NotExists(Filters.subQuery("SELECT 1 FROM parent_table WHERE parent_table.id = child_table.parent_id")), NamingPolicy.NO_CHANGE,
                        "NOT EXISTS (SELECT 1 FROM parent_table WHERE parent_table.id = child_table.parent_id)"),
                Arguments.of("Customers without orders NO_CHANGE",
                        new NotExists(Filters.subQuery("SELECT 1 FROM orders WHERE orders.customer_id = customers.id")), NamingPolicy.NO_CHANGE,
                        "NOT EXISTS (SELECT 1 FROM orders WHERE orders.customer_id = customers.id)"),
                Arguments.of("Products without reviews NO_CHANGE",
                        new NotExists(Filters.subQuery("SELECT 1 FROM reviews WHERE reviews.product_id = products.id")), NamingPolicy.NO_CHANGE,
                        "NOT EXISTS (SELECT 1 FROM reviews WHERE reviews.product_id = products.id)"),
                Arguments.of("Employees without projects NO_CHANGE",
                        new NotExists(Filters.subQuery("SELECT 1 FROM project_assignments WHERE project_assignments.employee_id = employees.id")),
                        NamingPolicy.NO_CHANGE, "NOT EXISTS (SELECT 1 FROM project_assignments WHERE project_assignments.employee_id = employees.id)"),
                Arguments.of("Structured SubQuery NO_CHANGE", new NotExists(Filters.subQuery("users", Arrays.asList("id"), new Equal("deleted", true))),
                        NamingPolicy.NO_CHANGE, "NOT EXISTS (SELECT id FROM users WHERE deleted = true)"));
    }
}
