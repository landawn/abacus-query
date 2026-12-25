package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

public class GreaterThanOrEqualTest extends TestBase {

    @Test
    void testConstructor() {
        GreaterThanOrEqual condition = new GreaterThanOrEqual("age", 25);
        assertEquals("age", condition.propName());
        assertEquals(25, (int) condition.propValue());
        assertEquals(Operator.GREATER_THAN_OR_EQUAL, condition.operator());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new GreaterThanOrEqual(property, 25));
    }

    @Test
    void testConstructorRejectsNullValue() {
        // A null RHS is rejected at construction: `x >= NULL` can never be true under three-valued logic.
        IllegalArgumentException directEx = assertThrows(IllegalArgumentException.class, () -> new GreaterThanOrEqual("field", null));
        assertEquals("propValue must not be null for >=; use an IS NULL/IS NOT NULL condition instead", directEx.getMessage());

        IllegalArgumentException factoryEx = assertThrows(IllegalArgumentException.class, () -> Filters.ge("name", null));
        assertEquals("propValue must not be null for >=; use an IS NULL/IS NOT NULL condition instead", factoryEx.getMessage());
    }

    @Test
    void testOperator() {
        GreaterThanOrEqual condition = new GreaterThanOrEqual("field", "value");
        assertEquals(Operator.GREATER_THAN_OR_EQUAL, condition.operator());
    }

    @Test
    void testPropName() {
        GreaterThanOrEqual condition = new GreaterThanOrEqual("userName", "John");
        assertEquals("userName", condition.propName());
    }

    @Test
    void testPropValueAsInteger() {
        GreaterThanOrEqual condition = new GreaterThanOrEqual("age", 30);
        Integer value = condition.propValueAs(Integer.class);
        assertEquals(Integer.valueOf(30), value);
    }

    @Test
    void testPropValueAsString() {
        GreaterThanOrEqual condition = new GreaterThanOrEqual("name", "Alice");
        String value = condition.propValueAs(String.class);
        assertEquals("Alice", value);
    }

    @Test
    void testParametersWithStringValue() {
        GreaterThanOrEqual condition = new GreaterThanOrEqual("status", "active");
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals("active", params.get(0));
    }

    @Test
    void testParametersWithIntegerValue() {
        GreaterThanOrEqual condition = new GreaterThanOrEqual("count", 42);
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals(42, (int) params.get(0));
    }

    @ParameterizedTest(name = "[{index}] {0} >= {1} ({2}) -> {3}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final Object value, final NamingPolicy policy, final String expectedSql) {
        GreaterThanOrEqual condition = new GreaterThanOrEqual(propName, value);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToString() {
        GreaterThanOrEqual ge = Filters.ge("salary", 50000);
        assertEquals("salary >= 50000", ge.toString());
    }

    @Test
    void testHashCode() {
        GreaterThanOrEqual cond1 = new GreaterThanOrEqual("age", 25);
        GreaterThanOrEqual cond2 = new GreaterThanOrEqual("age", 25);
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentValues() {
        GreaterThanOrEqual cond1 = new GreaterThanOrEqual("age", 25);
        GreaterThanOrEqual cond2 = new GreaterThanOrEqual("age", 30);
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        GreaterThanOrEqual ge1 = Filters.ge("age", 25);
        GreaterThanOrEqual ge2 = Filters.ge("age", 25);
        GreaterThanOrEqual ge3 = Filters.ge("age", 30);
        GreaterThanOrEqual ge4 = Filters.ge("name", 25);

        assertEquals(ge1, ge1);
        assertEquals(ge1, ge2);
        assertNotEquals(ge1, ge3);
        assertNotEquals(ge1, ge4);
        assertNotEquals(ge1, null);
        assertNotEquals(ge1, "string");
    }

    @Test
    void testEqualsDifferentOperator() {
        GreaterThanOrEqual greaterThanOrEqual = new GreaterThanOrEqual("field", 20);
        LessThanOrEqual lessThanOrEqual = new LessThanOrEqual("field", 20);
        assertNotEquals(greaterThanOrEqual, lessThanOrEqual);
    }

    @Test
    void testNot() {
        GreaterThanOrEqual condition = new GreaterThanOrEqual("field", "value");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        GreaterThanOrEqual cond1 = new GreaterThanOrEqual("a", 1);
        GreaterThanOrEqual cond2 = new GreaterThanOrEqual("b", 2);
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        GreaterThanOrEqual cond1 = new GreaterThanOrEqual("a", 1);
        GreaterThanOrEqual cond2 = new GreaterThanOrEqual("b", 2);
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("userName", "Alice", NamingPolicy.NO_CHANGE, "userName >= 'Alice'"),
                Arguments.of("userName", "Bob", NamingPolicy.SNAKE_CASE, "user_name >= 'Bob'"),
                Arguments.of("firstName", "John", NamingPolicy.SNAKE_CASE, "first_name >= 'John'"));
    }
}
