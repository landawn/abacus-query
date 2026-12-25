package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Date;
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

public class GreaterThanTest extends TestBase {

    @Test
    void testConstructor() {
        GreaterThan condition = new GreaterThan("age", 25);
        assertEquals("age", condition.propName());
        assertEquals(25, (int) condition.propValue());
        assertEquals(Operator.GREATER_THAN, condition.operator());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new GreaterThan(property, 25));
    }

    @Test
    void testConstructorRejectsNullValue() {
        // A null RHS is rejected at construction: `x > NULL` can never be true under three-valued logic.
        IllegalArgumentException directEx = assertThrows(IllegalArgumentException.class, () -> new GreaterThan("field", null));
        assertEquals("propValue must not be null for >; use an IS NULL/IS NOT NULL condition instead", directEx.getMessage());

        IllegalArgumentException factoryEx = assertThrows(IllegalArgumentException.class, () -> Filters.gt("value", null));
        assertEquals("propValue must not be null for >; use an IS NULL/IS NOT NULL condition instead", factoryEx.getMessage());
    }

    @Test
    void testConstructorWithDifferentTypes() {
        // Test with Double
        GreaterThan gtDouble = Filters.gt("price", 99.99);
        assertEquals(99.99, gtDouble.propValue());

        // Test with Long
        GreaterThan gtLong = Filters.gt("count", 1000000L);
        assertEquals(1000000L, (Long) gtLong.propValue());

        // Test with Date
        Date createdAt = new Date(1_700_000_000_000L);
        GreaterThan gtDate = Filters.gt("createdDate", createdAt);
        assertEquals(createdAt, gtDate.propValue());

        // Test with String (for alphabetical comparison)
        GreaterThan gtString = Filters.gt("name", "M");
        assertEquals("M", gtString.propValue());
    }

    @Test
    void testOperator() {
        GreaterThan condition = new GreaterThan("field", "value");
        assertEquals(Operator.GREATER_THAN, condition.operator());
    }

    @Test
    void testPropName() {
        GreaterThan condition = new GreaterThan("userName", "John");
        assertEquals("userName", condition.propName());
    }

    @Test
    void testPropValueAsInteger() {
        GreaterThan condition = new GreaterThan("age", 30);
        Integer value = condition.propValueAs(Integer.class);
        assertEquals(Integer.valueOf(30), value);
    }

    @Test
    void testPropValueAsString() {
        GreaterThan condition = new GreaterThan("name", "Alice");
        String value = condition.propValueAs(String.class);
        assertEquals("Alice", value);
    }

    @Test
    void testParametersWithStringValue() {
        GreaterThan condition = new GreaterThan("status", "active");
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals("active", params.get(0));
    }

    @Test
    void testParametersWithIntegerValue() {
        GreaterThan condition = new GreaterThan("count", 42);
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals(42, (int) params.get(0));
    }

    @ParameterizedTest(name = "[{index}] {0} > {1} ({2}) -> {3}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final Object value, final NamingPolicy policy, final String expectedSql) {
        GreaterThan condition = new GreaterThan(propName, value);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToString() {
        GreaterThan gt = Filters.gt("salary", 50000);
        assertEquals("salary > 50000", gt.toString());
    }

    @Test
    void testToStringWithString() {
        GreaterThan gt = Filters.gt("grade", "B");
        assertEquals("grade > 'B'", gt.toString());
    }

    @Test
    void testToStringWithSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT AVG(salary) FROM employees");
        GreaterThan gt = new GreaterThan("salary", subQuery);

        assertEquals(subQuery, gt.propValue());

        String result = gt.toString();
        assertTrue(result.contains("salary >"));
        assertTrue(result.contains("SELECT AVG(salary) FROM employees"));
    }

    @Test
    void testHashCode() {
        GreaterThan cond1 = new GreaterThan("age", 25);
        GreaterThan cond2 = new GreaterThan("age", 25);
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentValues() {
        GreaterThan cond1 = new GreaterThan("age", 25);
        GreaterThan cond2 = new GreaterThan("age", 30);
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        GreaterThan gt1 = Filters.gt("age", 21);
        GreaterThan gt2 = Filters.gt("age", 21);
        GreaterThan gt3 = Filters.gt("age", 18);
        GreaterThan gt4 = Filters.gt("height", 21);

        assertEquals(gt1, gt1);
        assertEquals(gt1, gt2);
        assertNotEquals(gt1, gt3); // Different value
        assertNotEquals(gt1, gt4); // Different property
        assertNotEquals(gt1, null);
        assertNotEquals(gt1, "string");
    }

    @Test
    void testEqualsDifferentOperator() {
        GreaterThan greaterThan = new GreaterThan("field", 10);
        LessThan lessThan = new LessThan("field", 10);
        assertNotEquals(greaterThan, lessThan);
    }

    @Test
    void testNot() {
        GreaterThan condition = new GreaterThan("field", "value");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        GreaterThan cond1 = new GreaterThan("a", 1);
        GreaterThan cond2 = new GreaterThan("b", 2);
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        GreaterThan cond1 = new GreaterThan("a", 1);
        GreaterThan cond2 = new GreaterThan("b", 2);
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testComplexComparison() {
        // Test chaining multiple conditions
        GreaterThan salary = Filters.gt("salary", 50000);
        GreaterThanOrEqual experience = Filters.ge("yearsExperience", 5);
        LessThan age = Filters.lt("age", 50);

        And qualified = salary.and(experience).and(age);

        assertNotNull(qualified);
        assertEquals(3, qualified.conditions().size());
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("userName", "Alice", NamingPolicy.NO_CHANGE, "userName > 'Alice'"),
                Arguments.of("userName", "Bob", NamingPolicy.SNAKE_CASE, "user_name > 'Bob'"),
                Arguments.of("yearOfBirth", 1990, NamingPolicy.SNAKE_CASE, "year_of_birth > 1990"));
    }
}
