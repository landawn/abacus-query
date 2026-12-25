package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

public class AllTest extends TestBase {

    @Test
    void testConstructor() {
        SubQuery subQuery = Filters.subQuery("SELECT price FROM products WHERE category = 'Electronics'");
        All all = Filters.all(subQuery);

        assertNotNull(all);
        assertEquals(Operator.ALL, all.operator());
        assertEquals(subQuery, all.condition());
    }

    @Test
    void testConstructor_WithRawSQLSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT price FROM products WHERE category = 'Electronics'");
        All condition = new All(subQuery);
        assertNotNull(condition);
        assertEquals(Operator.ALL, condition.operator());
    }

    @Test
    void testConstructor_WithStructuredSubQuery() {
        Condition whereCondition = new Equal("department", "Sales");
        SubQuery subQuery = Filters.subQuery("employees", Arrays.asList("salary"), whereCondition);
        All condition = new All(subQuery);
        assertNotNull(condition);
    }

    @Test
    void testConstructor_RejectsKnownMultiColumnProjection() {
        final SubQuery subQuery = Filters.subQuery("employees", Arrays.asList("salary", "bonus"), (Condition) null);

        assertThrows(IllegalArgumentException.class, () -> new All(subQuery));
    }

    @Test
    void testQuantifiedOperandsAcceptUnknownProjectionArity() {
        for (final SubQuery unknownArity : List.of(new SubQuery("SELECT id, tenant_id FROM accounts"), new SubQuery("accounts", "*", null))) {
            assertSame(unknownArity, new All(unknownArity).subQuery());
            assertSame(unknownArity, new Any(unknownArity).subQuery());
            assertSame(unknownArity, new Some(unknownArity).subQuery());
        }

        final SubQuery knownTwoColumns = new SubQuery("accounts", List.of("id", "tenantId"), null);
        assertThrows(IllegalArgumentException.class, () -> new All(knownTwoColumns));
        assertThrows(IllegalArgumentException.class, () -> new Any(knownTwoColumns));
        assertThrows(IllegalArgumentException.class, () -> new Some(knownTwoColumns));
    }

    @Test
    void testNullSubQueryMessageNamesSubQuery() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new All(null));
        assertTrue(e.getMessage().contains("subQuery"), e.getMessage());
    }

    @Test
    void testRejectsStandalonePredicateUse() {
        All condition = new All(Filters.subQuery("SELECT score FROM tests"));

        assertThrows(IllegalArgumentException.class, () -> new Where(condition));
        assertThrows(IllegalArgumentException.class, () -> Filters.eq("active", true).and(condition));
        assertFalse(ComposableCondition.class.isInstance(condition));
    }

    @Test
    void testGetOperator() {
        SubQuery subQuery = Filters.subQuery("SELECT score FROM tests");
        All condition = new All(subQuery);
        assertEquals(Operator.ALL, condition.operator());
    }

    @Test
    void testInheritance() {
        SubQuery subQuery = Filters.subQuery("SELECT value FROM table1");
        All condition = new All(subQuery);
        assertTrue(condition instanceof AbstractQuantifiedSubQuery);
        assertTrue(condition instanceof Cell);
        assertFalse(ComposableCondition.class.isInstance(condition));
        assertTrue(condition instanceof AbstractCondition);
        assertTrue(condition instanceof Condition);
    }

    @Test
    void testGetCondition() {
        SubQuery subQuery = Filters.subQuery("SELECT price FROM products WHERE in_stock = true");
        All condition = new All(subQuery);
        SubQuery retrieved = (SubQuery) condition.condition();
        assertNotNull(retrieved);
        assertEquals(subQuery, retrieved);
        assertSame(subQuery, condition.subQuery());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterCases")
    void testParameters(final String description, final All condition, final List<Object> expectedParameters) {
        List<Object> params = condition.parameters();
        assertNotNull(params);
        assertEquals(expectedParameters, params);
    }

    @Test
    void testAllOperatorBehaviors() {
        SubQuery maxQuery = Filters.subQuery("SELECT MAX(price) FROM products WHERE category = 'Budget'");
        assertNotNull(Filters.all(maxQuery));

        SubQuery minQuery = Filters.subQuery("SELECT MIN(price) FROM products WHERE category = 'Premium'");
        assertNotNull(Filters.all(minQuery));

        SubQuery sameQuery = Filters.subQuery("SELECT DISTINCT status FROM orders WHERE date = '2023-01-01'");
        assertNotNull(Filters.all(sameQuery));

        SubQuery excludeQuery = Filters.subQuery("SELECT id FROM excluded_items");
        assertNotNull(Filters.all(excludeQuery));
    }

    @Test
    void testToString() {
        SubQuery subQuery = Filters.subQuery("SELECT price FROM competitor_products");
        All all = Filters.all(subQuery);

        assertEquals("ALL (SELECT price FROM competitor_products)", all.toString());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toSqlCases")
    void testToSql(final String description, final All condition, final NamingPolicy namingPolicy, final String expectedSql) {
        assertEquals(expectedSql, condition.toSql(namingPolicy));
    }

    @Test
    void testToStringWithNamingPolicy() {
        SubQuery subQuery = Filters.subQuery("SELECT minPrice FROM priceRanges");
        All all = Filters.all(subQuery);

        String result = all.toSql(NamingPolicy.SNAKE_CASE);
        assertTrue(result.contains("ALL"));
    }

    @Test
    void testHashCode() {
        SubQuery subQuery1 = Filters.subQuery("SELECT value FROM table1");
        SubQuery subQuery2 = Filters.subQuery("SELECT value FROM table1");
        SubQuery subQuery3 = Filters.subQuery("SELECT value FROM table2");
        All cond1 = new All(subQuery1);
        All cond2 = new All(subQuery2);
        All cond3 = new All(subQuery3);

        assertEquals(cond1.hashCode(), cond2.hashCode());
        assertNotEquals(cond1.hashCode(), cond3.hashCode());
    }

    @Test
    void testEquals() {
        SubQuery subQuery1 = Filters.subQuery("SELECT value FROM table1");
        SubQuery subQuery2 = Filters.subQuery("SELECT value FROM table1");
        SubQuery subQuery3 = Filters.subQuery("SELECT value FROM table2");

        All all1 = Filters.all(subQuery1);
        All all2 = Filters.all(subQuery2);
        All all3 = Filters.all(subQuery3);

        assertEquals(all1, all1);
        assertEquals(all1, all2);
        assertNotEquals(all1, all3);
        assertNotEquals(all1, null);
        assertNotEquals(null, all1);
        assertNotEquals(all1, "string");
    }

    private static Stream<Arguments> parameterCases() {
        return Stream.of(Arguments.of("Raw SQL has empty parameters", new All(Filters.subQuery("SELECT price FROM products")), List.of()),
                Arguments.of("Single WHERE condition parameter",
                        new All(Filters.subQuery("products", Arrays.asList("price"), new Equal("category", "Premium"))), List.of("Premium")),
                Arguments.of("Multiple AND parameters via factory",
                        Filters.all(Filters.subQuery("products", Arrays.asList("price"),
                                Filters.and(Filters.eq("category", "Premium"), Filters.eq("active", true)))),
                        List.of("Premium", true)),
                Arguments.of("Multiple AND parameters via constructor",
                        new All(Filters.subQuery("products", Arrays.asList("price"),
                                new And(Arrays.asList(new Equal("active", true), new Equal("category", "Electronics"))))),
                        List.of(true, "Electronics")),
                Arguments.of("Competitor prices three-predicate subquery",
                        Filters.all(Filters.subQuery("competitors", Arrays.asList("price"),
                                Filters.and(Filters.eq("region", "Europe"), Filters.eq("product_type", "Premium"), Filters.eq("active", true)))),
                        List.of("Europe", "Premium", true)),
                Arguments.of("Correlated SqlExpression skips expression from parameters",
                        Filters.all(Filters.subQuery("employees", Arrays.asList("salary"),
                                Filters.and(Filters.eq("is_manager", true), Filters.eq("department_id", SqlExpression.of("e.department_id"))))),
                        List.of(true)));
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(
                Arguments.of("Raw SQL NO_CHANGE", new All(Filters.subQuery("SELECT price FROM products WHERE category = 'Electronics'")),
                        NamingPolicy.NO_CHANGE, "ALL (SELECT price FROM products WHERE category = 'Electronics')"),
                Arguments.of("Competitor products NO_CHANGE", new All(Filters.subQuery("SELECT price FROM competitor_products WHERE product_type = 'Premium'")),
                        NamingPolicy.NO_CHANGE, "ALL (SELECT price FROM competitor_products WHERE product_type = 'Premium')"),
                Arguments.of("Manager salaries NO_CHANGE", new All(Filters.subQuery("SELECT salary FROM employees WHERE is_manager = true")),
                        NamingPolicy.NO_CHANGE, "ALL (SELECT salary FROM employees WHERE is_manager = true)"),
                Arguments.of("Structured SubQuery NO_CHANGE", new All(Filters.subQuery("reviews", Arrays.asList("score"), new GreaterThan("rating", 4))),
                        NamingPolicy.NO_CHANGE, "ALL (SELECT score FROM reviews WHERE rating > 4)"));
    }
}
