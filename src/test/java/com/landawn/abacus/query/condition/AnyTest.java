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

public class AnyTest extends TestBase {

    @Test
    void testConstructor() {
        SubQuery subQuery = Filters.subQuery("SELECT price FROM products WHERE category = 'Electronics'");
        Any any = Filters.any(subQuery);

        assertNotNull(any);
        assertEquals(Operator.ANY, any.operator());
        assertEquals(subQuery, any.condition());
    }

    @Test
    void testConstructor_WithRawSQLSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT price FROM products WHERE category = 'Electronics'");
        Any condition = new Any(subQuery);
        assertNotNull(condition);
        assertEquals(Operator.ANY, condition.operator());
    }

    @Test
    void testConstructor_RejectsKnownMultiColumnProjection() {
        final SubQuery subQuery = Filters.subQuery("products", Arrays.asList("price", "tax"), (Condition) null);

        assertThrows(IllegalArgumentException.class, () -> new Any(subQuery));
    }

    @Test
    void testNullSubQueryMessageNamesSubQuery() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Any(null));
        assertTrue(e.getMessage().contains("subQuery"), e.getMessage());
    }

    @Test
    void testRejectsStandalonePredicateUse() {
        Any condition = new Any(Filters.subQuery("SELECT score FROM exams"));

        assertThrows(IllegalArgumentException.class, () -> new Where(condition));
        assertThrows(IllegalArgumentException.class, () -> Filters.eq("active", true).and(condition));
        assertFalse(ComposableCondition.class.isInstance(condition));
    }

    @Test
    void testGetOperator() {
        SubQuery subQuery = Filters.subQuery("SELECT score FROM exams");
        Any condition = new Any(subQuery);
        assertEquals(Operator.ANY, condition.operator());
    }

    @Test
    void testInheritance() {
        SubQuery subQuery = Filters.subQuery("SELECT value FROM table1");
        Any condition = new Any(subQuery);
        assertTrue(condition instanceof AbstractQuantifiedSubQuery);
        assertTrue(condition instanceof Cell);
        assertFalse(ComposableCondition.class.isInstance(condition));
        assertTrue(condition instanceof AbstractCondition);
        assertTrue(condition instanceof Condition);
    }

    @Test
    void testGetCondition() {
        SubQuery subQuery = Filters.subQuery("SELECT salary FROM employees WHERE is_manager = true");
        Any condition = new Any(subQuery);
        SubQuery retrieved = (SubQuery) condition.condition();
        assertNotNull(retrieved);
        assertEquals(subQuery, retrieved);
        assertSame(subQuery, condition.subQuery());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterCases")
    void testParameters(final String description, final Any condition, final List<Object> expectedParameters) {
        List<Object> params = condition.parameters();
        assertNotNull(params);
        assertEquals(expectedParameters, params);
    }

    @Test
    void testToString() {
        SubQuery subQuery = Filters.subQuery("SELECT budget FROM departments");
        Any any = Filters.any(subQuery);

        assertEquals("ANY (SELECT budget FROM departments)", any.toString());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toSqlCases")
    void testToSql(final String description, final Any condition, final NamingPolicy namingPolicy, final String expectedSql) {
        assertEquals(expectedSql, condition.toSql(namingPolicy));
    }

    @Test
    void testToStringWithNamingPolicy() {
        SubQuery subQuery = Filters.subQuery("SELECT departmentId FROM employees");
        Any any = Filters.any(subQuery);

        String result = any.toSql(NamingPolicy.SNAKE_CASE);
        assertTrue(result.contains("ANY"));
    }

    @Test
    void testHashCode() {
        SubQuery subQuery1 = Filters.subQuery("SELECT value FROM table1");
        SubQuery subQuery2 = Filters.subQuery("SELECT value FROM table1");
        SubQuery subQuery3 = Filters.subQuery("SELECT value FROM table2");
        Any cond1 = new Any(subQuery1);
        Any cond2 = new Any(subQuery2);
        Any cond3 = new Any(subQuery3);

        assertEquals(cond1.hashCode(), cond2.hashCode());
        assertNotEquals(cond1.hashCode(), cond3.hashCode());
    }

    @Test
    void testEquals() {
        SubQuery subQuery1 = Filters.subQuery("SELECT price FROM products");
        SubQuery subQuery2 = Filters.subQuery("SELECT price FROM products");
        SubQuery subQuery3 = Filters.subQuery("SELECT cost FROM products");

        Any any1 = Filters.any(subQuery1);
        Any any2 = Filters.any(subQuery2);
        Any any3 = Filters.any(subQuery3);

        assertEquals(any1, any1);
        assertEquals(any1, any2);
        assertNotEquals(any1, any3);
        assertNotEquals(any1, null);
        assertNotEquals(null, any1);
        assertNotEquals(any1, "string");
    }

    private static Stream<Arguments> parameterCases() {
        return Stream.of(Arguments.of("Raw SQL has empty parameters", new Any(Filters.subQuery("SELECT price FROM items")), List.of()),
                Arguments.of("Single WHERE condition via factory",
                        Filters.any(Filters.subQuery("products", Arrays.asList("price"), Filters.eq("category", "Electronics"))), List.of("Electronics")),
                Arguments.of("Single WHERE condition via constructor",
                        new Any(Filters.subQuery("articles", Arrays.asList("views"), new Equal("status", "published"))), List.of("published")),
                Arguments.of("Multiple AND conditions via constructor",
                        new Any(Filters.subQuery("products", Arrays.asList("price"),
                                new And(Arrays.asList(new Equal("active", true), new GreaterThan("stock", 0))))),
                        List.of(true, 0)),
                Arguments.of("Complex three-predicate subquery via factory",
                        Filters.any(Filters.subQuery("departments", Arrays.asList("budget"),
                                Filters.and(Filters.eq("region", "West"), Filters.gt("employee_count", 50), Filters.ne("status", "inactive")))),
                        List.of("West", 50, "inactive")));
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(
                Arguments.of("Raw SQL NO_CHANGE", new Any(Filters.subQuery("SELECT price FROM products WHERE category = 'Electronics'")),
                        NamingPolicy.NO_CHANGE, "ANY (SELECT price FROM products WHERE category = 'Electronics')"),
                Arguments.of("Sales salaries NO_CHANGE", new Any(Filters.subQuery("SELECT salary FROM employees WHERE department = 'Sales'")),
                        NamingPolicy.NO_CHANGE, "ANY (SELECT salary FROM employees WHERE department = 'Sales')"),
                Arguments.of("Competitor products NO_CHANGE", new Any(Filters.subQuery("SELECT price FROM competitor_products WHERE available = true")),
                        NamingPolicy.NO_CHANGE, "ANY (SELECT price FROM competitor_products WHERE available = true)"),
                Arguments.of("Structured SubQuery passing score NO_CHANGE",
                        new Any(Filters.subQuery("exams", Arrays.asList("passing_score"), new Equal("subject", "Math"))), NamingPolicy.NO_CHANGE,
                        "ANY (SELECT passing_score FROM exams WHERE subject = 'Math')"),
                Arguments.of("Structured SubQuery employee salary NO_CHANGE",
                        new Any(Filters.subQuery("employees", Arrays.asList("salary"), new LessThan("age", 30))), NamingPolicy.NO_CHANGE,
                        "ANY (SELECT salary FROM employees WHERE age < 30)"));
    }
}
