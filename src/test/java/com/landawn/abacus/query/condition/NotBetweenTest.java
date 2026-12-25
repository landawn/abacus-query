package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class NotBetweenTest extends TestBase {

    @Test
    void testConstructor_ValidRange() {
        NotBetween condition = new NotBetween("age", 18, 65);

        assertEquals("age", condition.propName());
        assertEquals(Integer.valueOf(18), condition.minValue());
        assertEquals(Integer.valueOf(65), condition.maxValue());
        assertEquals(Operator.NOT_BETWEEN, condition.operator());
    }

    @Test
    void testFactoryConstructor() {
        NotBetween notBetween = Filters.notBetween("age", 18, 65);

        assertNotNull(notBetween);
        assertEquals("age", notBetween.propName());
        assertEquals(Integer.valueOf(18), notBetween.minValue());
        assertEquals(Integer.valueOf(65), notBetween.maxValue());
        assertEquals(Operator.NOT_BETWEEN, notBetween.operator());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "   ", "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new NotBetween(property, 1, 10));
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = "")
    void testFiltersRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> Filters.notBetween(property, 1, 10));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("typedRangeBounds")
    void testConstructorWithTypedBounds(final String description, final NotBetween condition, final String expectedProp, final Object expectedMin,
            final Object expectedMax) {
        assertEquals(expectedProp, condition.propName());
        assertEquals(expectedMin, condition.minValue());
        assertEquals(expectedMax, condition.maxValue());
    }

    @Test
    void testConstructorRejectsNullValues() {
        assertThrows(IllegalArgumentException.class, () -> new NotBetween("score", null, 100));
        assertThrows(IllegalArgumentException.class, () -> new NotBetween("score", 0, null));
    }

    @Test
    void testFactoryRejectsNullValues() {
        assertThrows(IllegalArgumentException.class, () -> Filters.notBetween("value", null, 100));
        assertThrows(IllegalArgumentException.class, () -> Filters.notBetween("value", 0, null));
    }

    @Test
    void testConstructor_RejectsQuantifiedBounds() {
        final SubQuery subQuery = Filters.subQuery("SELECT score FROM results");

        assertThrows(IllegalArgumentException.class, () -> new NotBetween("score", new All(subQuery), 100));
        assertThrows(IllegalArgumentException.class, () -> new NotBetween("score", 0, new Any(subQuery)));
        assertThrows(IllegalArgumentException.class, () -> new NotBetween("score", new Some(subQuery), 100));
    }

    @Test
    void testConstructor_RejectsStructuralConditionBounds() {
        assertThrows(IllegalArgumentException.class, () -> new NotBetween("score", new Where(Filters.eq("active", true)), 100));
        assertThrows(IllegalArgumentException.class, () -> new NotBetween("score", 0, new On("a.id", "b.id")));
    }

    @Test
    void testPredicateBoundsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new NotBetween("score", Filters.eq("x", 1), 100));
        assertThrows(IllegalArgumentException.class, () -> new NotBetween("score", 0, Filters.exists(Filters.subQuery("SELECT 1"))));
    }

    @Test
    void testGetPropName() {
        NotBetween condition = new NotBetween("temperature", 36.0, 37.5);
        assertEquals("temperature", condition.propName());
    }

    @Test
    void testGetMinValue() {
        NotBetween condition = new NotBetween("age", 18, 65);
        assertEquals(Integer.valueOf(18), condition.minValue());
    }

    @Test
    void testGetMaxValue() {
        NotBetween condition = new NotBetween("age", 18, 65);
        assertEquals(Integer.valueOf(65), condition.maxValue());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("literalParameterCases")
    void testParameters(final String description, final NotBetween condition, final List<Object> expectedParameters) {
        assertEquals(expectedParameters, condition.parameters());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("expressionBoundCases")
    void testParametersWithExpressionBounds(final String description, final NotBetween condition, final String expectedSql) {
        assertEquals(List.of(), condition.parameters());
        assertEquals(expectedSql, condition.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testToString() {
        NotBetween notBetween = Filters.notBetween("age", 18, 65);

        String result = notBetween.toString();
        assertTrue(result.contains("age"));
        assertTrue(result.contains("NOT BETWEEN"));
        assertTrue(result.contains("18 AND 65"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toSqlCases")
    void testToSql(final String description, final NotBetween condition, final NamingPolicy namingPolicy, final String expectedSql) {
        assertEquals(expectedSql, condition.toSql(namingPolicy));
    }

    @Test
    void testHashCode() {
        NotBetween notBetween1 = Filters.notBetween("age", 18, 65);
        NotBetween notBetween2 = Filters.notBetween("age", 18, 65);
        NotBetween notBetween3 = Filters.notBetween("age", 20, 65);
        NotBetween notBetween4 = Filters.notBetween("age", 18, 70);
        NotBetween notBetween5 = Filters.notBetween("height", 18, 65);

        assertEquals(notBetween1.hashCode(), notBetween2.hashCode());
        assertNotEquals(notBetween1.hashCode(), notBetween3.hashCode());
        assertNotEquals(notBetween1.hashCode(), notBetween4.hashCode());
        assertNotEquals(notBetween1.hashCode(), notBetween5.hashCode());
    }

    @Test
    void testEquals() {
        NotBetween notBetween1 = Filters.notBetween("age", 18, 65);
        NotBetween notBetween2 = Filters.notBetween("age", 18, 65);
        NotBetween notBetween3 = Filters.notBetween("age", 18, 70);
        NotBetween notBetween4 = Filters.notBetween("age", 20, 65);
        NotBetween notBetween5 = Filters.notBetween("height", 18, 65);

        assertEquals(notBetween1, notBetween1);
        assertEquals(notBetween1, notBetween2);
        assertNotEquals(notBetween1, notBetween3);
        assertNotEquals(notBetween1, notBetween4);
        assertNotEquals(notBetween1, notBetween5);
        assertNotEquals(notBetween1, null);
        assertNotEquals(null, notBetween1);
        assertNotEquals(notBetween1, "not a NotBetween");
    }

    @Test
    void testNot() {
        NotBetween condition = new NotBetween("age", 18, 65);
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        NotBetween cond1 = new NotBetween("age", 18, 65);
        NotBetween cond2 = new NotBetween("salary", 30000, 100000);
        And result = cond1.and(cond2);
        assertNotNull(result);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        NotBetween cond1 = new NotBetween("age", 18, 30);
        NotBetween cond2 = new NotBetween("age", 50, 65);
        Or result = cond1.or(cond2);
        assertNotNull(result);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> typedRangeBounds() {
        return Stream.of(
                Arguments.of("Date-string range via constructor", new NotBetween("order_date", "2024-01-01", "2024-12-31"), "order_date", "2024-01-01",
                        "2024-12-31"),
                Arguments.of("Date-string range via factory", Filters.notBetween("orderDate", "2023-01-01", "2023-12-31"), "orderDate", "2023-01-01",
                        "2023-12-31"),
                Arguments.of("Double range via constructor", new NotBetween("price", 10.0, 100.0), "price", 10.0, 100.0),
                Arguments.of("Double range via factory", Filters.notBetween("price", 100.0, 1000.0), "price", 100.0, 1000.0),
                Arguments.of("String range via constructor", new NotBetween("grade", "A", "C"), "grade", "A", "C"),
                Arguments.of("Integer hours via factory", Filters.notBetween("hour", 9, 17), "hour", 9, 17));
    }

    private static Stream<Arguments> literalParameterCases() {
        return Stream.of(Arguments.of("Integer bounds via factory", Filters.notBetween("salary", 30000, 80000), List.of(30000, 80000)),
                Arguments.of("Integer bounds via constructor", new NotBetween("age", 18, 65), List.of(18, 65)),
                Arguments.of("Double bounds via constructor", new NotBetween("temperature", 36.0, 37.5), List.of(36.0, 37.5)),
                Arguments.of("Extreme price range", new NotBetween("price", 10.0, 1000.0), List.of(10.0, 1000.0)));
    }

    private static Stream<Arguments> expressionBoundCases() {
        return Stream.of(
                Arguments.of("Aggregate expression bounds", new NotBetween("score", new SqlExpression("MIN(age)"), new SqlExpression("MAX(age)")),
                        "score NOT BETWEEN MIN(age) AND MAX(age)"),
                Arguments.of("Subquery expression bounds via factory",
                        Filters.notBetween("salary", Filters.expr("(SELECT MIN(salary) FROM employees)"), Filters.expr("(SELECT AVG(salary) FROM employees)")),
                        "salary NOT BETWEEN (SELECT MIN(salary) FROM employees) AND (SELECT AVG(salary) FROM employees)"));
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("Integer NO_CHANGE", new NotBetween("age", 18, 65), NamingPolicy.NO_CHANGE, "age NOT BETWEEN 18 AND 65"),
                Arguments.of("CamelCase SNAKE_CASE", new NotBetween("maxAge", 18, 65), NamingPolicy.SNAKE_CASE, "max_age NOT BETWEEN 18 AND 65"),
                Arguments.of("String bounds NO_CHANGE", new NotBetween("grade", "A", "C"), NamingPolicy.NO_CHANGE, "grade NOT BETWEEN 'A' AND 'C'"),
                Arguments.of("SCREAMING_SNAKE_CASE via factory", Filters.notBetween("user_age", 18, 65), NamingPolicy.SCREAMING_SNAKE_CASE,
                        "USER_AGE NOT BETWEEN 18 AND 65"),
                Arguments.of("Extreme prices NO_CHANGE", new NotBetween("price", 10.0, 1000.0), NamingPolicy.NO_CHANGE, "price NOT BETWEEN 10.0 AND 1000.0"),
                Arguments.of("Outside business hours NO_CHANGE", new NotBetween("order_hour", 9, 17), NamingPolicy.NO_CHANGE,
                        "order_hour NOT BETWEEN 9 AND 17"));
    }
}
