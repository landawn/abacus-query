package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

public class EqualTest extends TestBase {

    @Test
    void testConstructor() {
        Equal condition = new Equal("age", 25);
        assertEquals("age", condition.propName());
        assertEquals(25, (int) condition.propValue());
        assertEquals(Operator.EQUAL, condition.operator());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new Equal(property, 25));
    }

    @Test
    void testConstructorWithDifferentTypes() {
        // Test with Integer
        Equal eqInt = Filters.eq("count", 100);
        assertEquals(100, (Integer) eqInt.propValue());

        // Test with Boolean
        Equal eqBool = Filters.eq("active", true);
        assertEquals(true, eqBool.propValue());

        // Test with Double
        Equal eqDouble = Filters.eq("price", 99.99);
        assertEquals(99.99, eqDouble.propValue());

        // Test with Date
        Date createdAt = new Date(1_700_000_000_000L);
        Equal eqDate = Filters.eq("createdDate", createdAt);
        assertEquals(createdAt, eqDate.propValue());

        // Test with null
        Equal eqNull = Filters.eq("deletedDate", null);
        assertNull(eqNull.propValue());
    }

    @Test
    void testEqualWithQuestionMark() {
        Equal eq = Filters.equal("name");

        assertEquals(Filters.QME, eq.propValue());
        assertEquals("name = ?", eq.toString());
    }

    @Test
    void testEqWithQuestionMark() {
        Equal eq = Filters.eq("id");

        assertEquals(Filters.QME, eq.propValue());
        assertEquals("id = ?", eq.toString());
    }

    @Test
    void testOperator() {
        Equal condition = new Equal("field", "value");
        assertEquals(Operator.EQUAL, condition.operator());
    }

    @Test
    void testPropName() {
        Equal condition = new Equal("userName", "John");
        assertEquals("userName", condition.propName());
    }

    @Test
    void testPropValueBoolean() {
        Equal condition = new Equal("active", true);
        assertEquals(true, condition.propValue());
    }

    @Test
    void testPropValueNull() {
        Equal condition = new Equal("field", null);
        assertNull(condition.propValue());
    }

    @Test
    void testPropValueAsInteger() {
        Equal condition = new Equal("age", 30);
        Integer value = condition.propValueAs(Integer.class);
        assertEquals(Integer.valueOf(30), value);
    }

    @Test
    void testPropValueAsString() {
        Equal condition = new Equal("name", "Alice");
        String value = condition.propValueAs(String.class);
        assertEquals("Alice", value);
    }

    @Test
    void testParametersWithStringValue() {
        Equal condition = new Equal("status", "active");
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals("active", params.get(0));
    }

    @Test
    void testParametersWithIntegerValue() {
        Equal condition = new Equal("count", 42);
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals(42, (int) params.get(0));
    }

    @ParameterizedTest(name = "[{index}] {0} = {1} ({2}) -> {3}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final Object value, final NamingPolicy policy, final String expectedSql) {
        Equal condition = new Equal(propName, value);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @ParameterizedTest(name = "[{index}] {0} = {1} -> {2}")
    @MethodSource("toStringLiteralCases")
    void testToStringWithLiteralValues(final String propName, final Object value, final String expectedSql) {
        Equal condition = Filters.eq(propName, value);
        assertEquals(expectedSql, condition.toString());
    }

    @Test
    void testToStringWithExpression() {
        SqlExpression expr = SqlExpression.of("CURRENT_TIMESTAMP");
        Equal eq = new Equal("lastModified", expr);

        assertEquals(expr, eq.propValue());
        assertEquals("lastModified = CURRENT_TIMESTAMP", eq.toString());
    }

    @Test
    void testToStringWithSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT MAX(salary) FROM employees");
        Equal eq = new Equal("salary", subQuery);

        assertEquals(subQuery, eq.propValue());

        String result = eq.toString();
        assertTrue(result.contains("salary ="));
        assertTrue(result.contains("SELECT MAX(salary) FROM employees"));
    }

    @Test
    void testHashCode() {
        Equal cond1 = new Equal("age", 25);
        Equal cond2 = new Equal("age", 25);
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentValues() {
        Equal cond1 = new Equal("age", 25);
        Equal cond2 = new Equal("age", 30);
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        Equal eq1 = Filters.eq("status", "active");
        Equal eq2 = Filters.eq("status", "active");
        Equal eq3 = Filters.eq("status", "inactive");
        Equal eq4 = Filters.eq("type", "active");

        assertEquals(eq1, eq1);
        assertEquals(eq1, eq2);
        assertNotEquals(eq1, eq3); // Different value
        assertNotEquals(eq1, eq4); // Different property
        assertNotEquals(eq1, null);
        assertNotEquals(eq1, "string");
    }

    @Test
    void testEqualsDifferentOperator() {
        Equal equal = new Equal("field", "value");
        NotEqual notEqual = new NotEqual("field", "value");
        assertNotEquals(equal, notEqual);
    }

    @Test
    void testEqualsDateTypedValuesRequireSameDateClass() {
        final long millis = 1_577_894_400_000L;

        // java.util.Date vs java.sql.Date / Time / Timestamp at the same instant render different SQL.
        assertNotEquals(Filters.eq("d", new Date(millis)), Filters.eq("d", new java.sql.Date(millis)));
        assertNotEquals(Filters.eq("d", new java.sql.Date(millis)), Filters.eq("d", new Date(millis)));
        assertNotEquals(Filters.eq("d", new Date(millis)), Filters.eq("d", new java.sql.Time(millis)));
        assertNotEquals(new In("d", List.of(new Date(millis))), new In("d", List.of(new java.sql.Date(millis))));
        assertEquals(Filters.eq("d", new java.sql.Date(millis)), Filters.eq("d", new java.sql.Date(millis)));
        assertEquals(Filters.eq("d", new java.sql.Date(millis)).hashCode(), Filters.eq("d", new java.sql.Date(millis)).hashCode());

        // A list in a scalar position compares symmetrically (Date.equals(Timestamp) alone is asymmetric).
        final Equal date = Filters.eq("x", List.of(new Date(5)));
        final Equal timestamp = Filters.eq("x", List.of(new java.sql.Timestamp(5)));
        assertFalse(date.equals(timestamp));
        assertFalse(timestamp.equals(date));
        assertEquals(Filters.eq("x", List.of(new Date(5), "a")), Filters.eq("x", List.of(new Date(5), "a")));
        assertEquals(Filters.eq("x", List.of(new Date(5), "a")).hashCode(), Filters.eq("x", List.of(new Date(5), "a")).hashCode());
    }

    @Test
    void testEqualsDateValuesInNestedListsSetsAndMapsCompareSymmetrically() {
        // Nested lists apply the exact-class rule at every level.
        final Equal nestedDate = Filters.eq("x", List.of(List.of(new Date(5))));
        final Equal nestedTimestamp = Filters.eq("x", List.of(List.of(new java.sql.Timestamp(5))));
        assertFalse(nestedDate.equals(nestedTimestamp));
        assertFalse(nestedTimestamp.equals(nestedDate));
        assertFalse(Filters.eq("x", List.of(List.of(new Date(5)))).equals(Filters.eq("x", List.of(List.of(new java.sql.Date(5))))));
        assertEquals(nestedDate, Filters.eq("x", List.of(List.of(new Date(5)))));
        assertEquals(nestedDate.hashCode(), Filters.eq("x", List.of(List.of(new Date(5)))).hashCode());

        // Sets and Maps keep their own equals but must match in both directions.
        final Equal setDate = Filters.eq("x", Set.of(new Date(5)));
        final Equal setTimestamp = Filters.eq("x", Set.of(new java.sql.Timestamp(5)));
        assertFalse(setDate.equals(setTimestamp));
        assertFalse(setTimestamp.equals(setDate));
        final Equal mapDate = Filters.eq("x", Map.of("k", new Date(5)));
        final Equal mapTimestamp = Filters.eq("x", Map.of("k", new java.sql.Timestamp(5)));
        assertFalse(mapDate.equals(mapTimestamp));
        assertFalse(mapTimestamp.equals(mapDate));
        final Equal listOfSet = Filters.eq("x", List.of(Set.of(new Date(5))));
        final Equal listOfSetTimestamp = Filters.eq("x", List.of(Set.of(new java.sql.Timestamp(5))));
        assertFalse(listOfSet.equals(listOfSetTimestamp));
        assertFalse(listOfSetTimestamp.equals(listOfSet));
        assertEquals(setDate, Filters.eq("x", Set.of(new Date(5))));
        assertEquals(setDate.hashCode(), Filters.eq("x", Set.of(new Date(5))).hashCode());
        assertEquals(mapDate, Filters.eq("x", Map.of("k", new Date(5))));
        assertEquals(mapDate.hashCode(), Filters.eq("x", Map.of("k", new Date(5))).hashCode());
    }

    @Test
    void testNot() {
        Equal condition = new Equal("field", "value");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        Equal cond1 = new Equal("a", 1);
        Equal cond2 = new Equal("b", 2);
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        Equal cond1 = new Equal("a", 1);
        Equal cond2 = new Equal("b", 2);
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testComplexEqualityChain() {
        Equal status = Filters.eq("status", "active");
        GreaterThan age = Filters.gt("age", 18);
        LessThanOrEqual salary = Filters.le("salary", 100000);
        NotEqual type = Filters.ne("type", "temporary");

        And complex = status.and(age).and(salary).and(type);

        assertNotNull(complex);
        assertEquals(4, complex.conditions().size());
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("age", 25, NamingPolicy.NO_CHANGE, "age = 25"), Arguments.of("name", "John", NamingPolicy.NO_CHANGE, "name = 'John'"),
                Arguments.of("userName", "Alice", NamingPolicy.NO_CHANGE, "userName = 'Alice'"),
                Arguments.of("userName", "Bob", NamingPolicy.SNAKE_CASE, "user_name = 'Bob'"),
                Arguments.of("firstName", "Jane", NamingPolicy.SNAKE_CASE, "first_name = 'Jane'"));
    }

    private static Stream<Arguments> toStringLiteralCases() {
        return Stream.of(Arguments.of("name", "John", "name = 'John'"), Arguments.of("age", 25, "age = 25"), Arguments.of("isActive", true, "isActive = true"),
                Arguments.of("middleName", null, "middleName IS NULL"));
    }
}
