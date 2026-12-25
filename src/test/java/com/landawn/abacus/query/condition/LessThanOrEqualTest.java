package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.LocalDate;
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
import com.landawn.abacus.util.NamingPolicy;

public class LessThanOrEqualTest extends TestBase {

    @Test
    void testConstructor() {
        LessThanOrEqual condition = new LessThanOrEqual("age", 25);
        assertEquals("age", condition.propName());
        assertEquals(25, (int) condition.propValue());
        assertEquals(Operator.LESS_THAN_OR_EQUAL, condition.operator());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new LessThanOrEqual(property, 25));
    }

    @Test
    void testConstructorRejectsNullValue() {
        // `field <= null` is no longer renderable: the constructor rejects the null RHS with a pointed message.
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new LessThanOrEqual("field", null));
        assertEquals("propValue must not be null for <=; use an IS NULL/IS NOT NULL condition instead", ex.getMessage());
    }

    @ParameterizedTest(name = "[{index}] {0} <= {1}")
    @MethodSource("typedValueCases")
    void testConstructorWithTypedValues(final String propName, final Object value) {
        LessThanOrEqual condition = new LessThanOrEqual(propName, value);

        assertNotNull(condition);
        assertEquals(propName, condition.propName());
        assertEquals(Operator.LESS_THAN_OR_EQUAL, condition.operator());
        assertEquals(value, condition.propValue());
    }

    @Test
    void testOperator() {
        LessThanOrEqual condition = new LessThanOrEqual("field", "value");
        assertEquals(Operator.LESS_THAN_OR_EQUAL, condition.operator());
    }

    @Test
    void testPropName() {
        LessThanOrEqual condition = new LessThanOrEqual("userName", "John");
        assertEquals("userName", condition.propName());
    }

    @Test
    void testPropValueAsInteger() {
        LessThanOrEqual condition = new LessThanOrEqual("age", 30);
        Integer value = condition.propValueAs(Integer.class);
        assertEquals(Integer.valueOf(30), value);
    }

    @Test
    void testPropValueAsString() {
        LessThanOrEqual condition = new LessThanOrEqual("name", "Alice");
        String value = condition.propValueAs(String.class);
        assertEquals("Alice", value);
    }

    @Test
    void testParametersWithStringValue() {
        LessThanOrEqual condition = new LessThanOrEqual("status", "active");
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals("active", params.get(0));
    }

    @Test
    void testParametersWithIntegerValue() {
        LessThanOrEqual condition = new LessThanOrEqual("count", 42);
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals(42, (int) params.get(0));
    }

    @ParameterizedTest(name = "[{index}] {0} <= {1} ({2}) -> {3}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final Object value, final NamingPolicy policy, final String expectedSql) {
        LessThanOrEqual condition = new LessThanOrEqual(propName, value);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToString() {
        LessThanOrEqual condition = new LessThanOrEqual("amount", 1000);
        assertEquals("amount <= 1000", condition.toString());
    }

    @Test
    void testToStringRangeQueryScenario() {
        // Common scenario: using LessThanOrEqual as part of a range query
        LessThanOrEqual upperBound = new LessThanOrEqual("salary", 100000);

        assertEquals("salary", upperBound.propName());
        assertEquals(100000, (Integer) upperBound.propValue());
        assertEquals(Operator.LESS_THAN_OR_EQUAL, upperBound.operator());
        assertEquals("salary <= 100000", upperBound.toString());
    }

    @Test
    void testUpperBoundScenarios() {
        // Test common upper bound scenarios
        LessThanOrEqual maxStock = new LessThanOrEqual("quantity", 100);
        LessThanOrEqual maxPrice = new LessThanOrEqual("price", 999.99);
        LessThanOrEqual deadline = new LessThanOrEqual("submit_date", "2023-12-31");

        assertEquals(100, (Integer) maxStock.propValue());
        assertEquals(999.99, maxPrice.propValue());
        assertEquals("2023-12-31", deadline.propValue());
    }

    @Test
    void testHashCode() {
        LessThanOrEqual cond1 = new LessThanOrEqual("age", 25);
        LessThanOrEqual cond2 = new LessThanOrEqual("age", 25);
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentValues() {
        LessThanOrEqual cond1 = new LessThanOrEqual("age", 25);
        LessThanOrEqual cond2 = new LessThanOrEqual("age", 30);
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        LessThanOrEqual condition1 = new LessThanOrEqual("age", 30);
        LessThanOrEqual condition2 = new LessThanOrEqual("age", 30);
        LessThanOrEqual condition3 = new LessThanOrEqual("age", 40);
        LessThanOrEqual condition4 = new LessThanOrEqual("weight", 30);

        assertEquals(condition1, condition1);
        assertEquals(condition1, condition2);
        assertNotEquals(condition1, condition3);
        assertNotEquals(condition1, condition4);
        assertNotEquals(condition1, null);
        assertNotEquals(condition1, "string");
    }

    @Test
    void testEqualsDifferentOperator() {
        LessThanOrEqual lessThanOrEqual = new LessThanOrEqual("field", 40);
        GreaterThanOrEqual greaterThanOrEqual = new GreaterThanOrEqual("field", 40);
        assertNotEquals(lessThanOrEqual, greaterThanOrEqual);
    }

    @Test
    void testNot() {
        LessThanOrEqual condition = new LessThanOrEqual("field", "value");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        LessThanOrEqual cond1 = new LessThanOrEqual("a", 1);
        LessThanOrEqual cond2 = new LessThanOrEqual("b", 2);
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        LessThanOrEqual cond1 = new LessThanOrEqual("a", 1);
        LessThanOrEqual cond2 = new LessThanOrEqual("b", 2);
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> typedValueCases() {
        return Stream.of(Arguments.of("age", 18), Arguments.of("price", 99.99), Arguments.of("name", "Z"),
                Arguments.of("submit_date", new Date(1_700_000_000_000L)), Arguments.of("order_date", LocalDate.now()));
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("userName", "Alice", NamingPolicy.NO_CHANGE, "userName <= 'Alice'"),
                Arguments.of("userName", "Bob", NamingPolicy.SNAKE_CASE, "user_name <= 'Bob'"),
                Arguments.of("totalAmount", 5000, NamingPolicy.SCREAMING_SNAKE_CASE, "TOTAL_AMOUNT <= 5000"));
    }
}
