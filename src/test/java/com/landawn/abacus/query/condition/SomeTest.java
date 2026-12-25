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

public class SomeTest extends TestBase {

    @Test
    void testConstructor_WithRawSQLSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT salary FROM employees WHERE role = 'manager'");
        Some condition = new Some(subQuery);
        assertNotNull(condition);
        assertEquals(Operator.SOME, condition.operator());
    }

    @Test
    void testConstructor_WithStructuredSubQuery() {
        Condition whereCondition = new Equal("category", "Budget");
        SubQuery subQuery = Filters.subQuery("products", Arrays.asList("price"), whereCondition);
        Some condition = new Some(subQuery);
        assertNotNull(condition);
    }

    @Test
    void testFactoryWithSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT salary FROM employees WHERE role = 'manager'");
        Some some = Filters.some(subQuery);

        assertNotNull(some);
        assertEquals(Operator.SOME, some.operator());
        assertEquals(subQuery, some.condition());
    }

    @Test
    void testStructuredSubQueryMustProjectOneColumn() {
        SubQuery scalar = Filters.subQuery("employees", Arrays.asList("salary"), (Condition) null);
        assertEquals(scalar, new Some(scalar).subQuery());

        SubQuery rowValue = Filters.subQuery("employees", Arrays.asList("salary", "bonus"), (Condition) null);
        assertThrows(IllegalArgumentException.class, () -> new Some(rowValue));

        // Raw SQL projection arity is intentionally unknown and remains accepted.
        assertNotNull(new Some(Filters.subQuery("SELECT salary, bonus FROM employees")));
    }

    @Test
    void testNullSubQueryMessageNamesSubQuery() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Some(null));
        assertTrue(e.getMessage().contains("subQuery"), e.getMessage());
    }

    @Test
    void testRejectsStandalonePredicateUse() {
        Some condition = new Some(Filters.subQuery("SELECT score FROM tests"));

        assertThrows(IllegalArgumentException.class, () -> new Where(condition));
        assertThrows(IllegalArgumentException.class, () -> Filters.eq("active", true).and(condition));
        assertFalse(ComposableCondition.class.isInstance(condition));
    }

    @Test
    void testGetOperator() {
        SubQuery subQuery = Filters.subQuery("SELECT score FROM tests");
        Some condition = new Some(subQuery);
        assertEquals(Operator.SOME, condition.operator());
    }

    @Test
    void testInheritance() {
        SubQuery subQuery = Filters.subQuery("SELECT value FROM table1");
        Some condition = new Some(subQuery);
        assertTrue(condition instanceof AbstractQuantifiedSubQuery);
        assertTrue(condition instanceof Cell);
        assertFalse(ComposableCondition.class.isInstance(condition));
        assertTrue(condition instanceof AbstractCondition);
        assertTrue(condition instanceof Condition);
    }

    @Test
    void testGetCondition() {
        SubQuery subQuery = Filters.subQuery("SELECT budget FROM departments");
        Some condition = new Some(subQuery);
        SubQuery retrieved = (SubQuery) condition.condition();
        assertNotNull(retrieved);
        assertEquals(subQuery, retrieved);
        assertSame(subQuery, condition.subQuery());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterCases")
    void testParameters(final String description, final Some condition, final List<Object> expectedParameters) {
        List<Object> params = condition.parameters();
        assertNotNull(params);
        assertEquals(expectedParameters, params);
    }

    @Test
    void testSomeVsAnyEquivalence() {
        SubQuery subQuery = Filters.subQuery("SELECT value FROM table1");
        Some someCondition = new Some(subQuery);
        Any anyCondition = new Any(subQuery);

        assertEquals(Operator.SOME, someCondition.operator());
        assertEquals(Operator.ANY, anyCondition.operator());
        assertNotEquals(someCondition, anyCondition);
    }

    @Test
    void testToString() {
        SubQuery subQuery = Filters.subQuery("SELECT level FROM requirements");
        Some some = Filters.some(subQuery);

        assertEquals("SOME (SELECT level FROM requirements)", some.toString());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toSqlCases")
    void testToSql(final String description, final Some condition, final NamingPolicy namingPolicy, final String expectedSql) {
        assertEquals(expectedSql, condition.toSql(namingPolicy));
    }

    @Test
    void testHashCode() {
        SubQuery subQuery1 = Filters.subQuery("SELECT value FROM table1");
        SubQuery subQuery2 = Filters.subQuery("SELECT value FROM table1");
        SubQuery subQuery3 = Filters.subQuery("SELECT value FROM table2");
        Some cond1 = new Some(subQuery1);
        Some cond2 = new Some(subQuery2);
        Some cond3 = new Some(subQuery3);

        assertEquals(cond1.hashCode(), cond2.hashCode());
        assertNotEquals(cond1.hashCode(), cond3.hashCode());
    }

    @Test
    void testEquals() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM test");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM test");
        SubQuery subQuery3 = Filters.subQuery("SELECT id FROM other");

        Some some1 = Filters.some(subQuery1);
        Some some2 = Filters.some(subQuery2);
        Some some3 = Filters.some(subQuery3);

        assertEquals(some1, some1);
        assertEquals(some1, some2);
        assertNotEquals(some1, some3);
        assertNotEquals(some1, null);
        assertNotEquals(null, some1);
        assertNotEquals(some1, "not a Some");
    }

    private static Stream<Arguments> parameterCases() {
        return Stream.of(Arguments.of("Raw SQL via constructor has empty parameters", new Some(Filters.subQuery("SELECT price FROM items")), List.of()),
                Arguments.of("Raw SQL via factory has empty parameters", Filters.some(Filters.subQuery("SELECT value FROM config")), List.of()),
                Arguments.of("Single WHERE condition via factory",
                        Filters.some(Filters.subQuery("products", Arrays.asList("price"), Filters.eq("category", "electronics"))), List.of("electronics")),
                Arguments.of("Single WHERE condition via constructor",
                        new Some(Filters.subQuery("requests", Arrays.asList("amount"), new Equal("approved", true))), List.of(true)),
                Arguments.of("Multiple AND conditions via factory",
                        Filters.some(Filters.subQuery("departments", Arrays.asList("budget"),
                                Filters.and(Filters.eq("active", true), Filters.gt("fiscal_year", 2023)))),
                        List.of(true, 2023)),
                Arguments.of("Multiple AND conditions via constructor", new Some(Filters.subQuery("products", Arrays.asList("price"),
                        new And(Arrays.asList(new Equal("available", true), new GreaterThan("stock", 10))))), List.of(true, 10)));
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(
                Arguments.of("Manager salaries NO_CHANGE", new Some(Filters.subQuery("SELECT salary FROM employees WHERE role = 'manager'")),
                        NamingPolicy.NO_CHANGE, "SOME (SELECT salary FROM employees WHERE role = 'manager')"),
                Arguments.of("Department budgets NO_CHANGE", new Some(Filters.subQuery("SELECT budget FROM departments")), NamingPolicy.NO_CHANGE,
                        "SOME (SELECT budget FROM departments)"),
                Arguments.of("Structured SubQuery NO_CHANGE",
                        new Some(Filters.subQuery("employees", Arrays.asList("salary"), new GreaterThan("experience", 5))), NamingPolicy.NO_CHANGE,
                        "SOME (SELECT salary FROM employees WHERE experience > 5)"));
    }
}
