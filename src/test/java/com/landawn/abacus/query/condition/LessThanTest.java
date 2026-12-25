package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

public class LessThanTest extends TestBase {

    @Test
    void testConstructor() {
        LessThan condition = new LessThan("age", 25);
        assertEquals("age", condition.propName());
        assertEquals(25, (int) condition.propValue());
        assertEquals(Operator.LESS_THAN, condition.operator());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new LessThan(property, 25));
    }

    @Test
    void testConstructorRejectsNullValue() {
        // `field < null` is no longer renderable: the constructor rejects the null RHS with a pointed message.
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new LessThan("field", null));
        assertEquals("propValue must not be null for <; use an IS NULL/IS NOT NULL condition instead", ex.getMessage());
    }

    @ParameterizedTest(name = "[{index}] {0} < {1}")
    @MethodSource("typedValueCases")
    void testConstructorWithTypedValues(final String propName, final Object value) {
        LessThan condition = new LessThan(propName, value);

        assertNotNull(condition);
        assertEquals(propName, condition.propName());
        assertEquals(Operator.LESS_THAN, condition.operator());
        assertEquals(value, condition.propValue());
    }

    @Test
    void testOperator() {
        LessThan condition = new LessThan("field", "value");
        assertEquals(Operator.LESS_THAN, condition.operator());
    }

    @Test
    void testPropName() {
        LessThan condition = new LessThan("userName", "John");
        assertEquals("userName", condition.propName());
    }

    @Test
    void testPropValueAsInteger() {
        LessThan condition = new LessThan("age", 30);
        Integer value = condition.propValueAs(Integer.class);
        assertEquals(Integer.valueOf(30), value);
    }

    @Test
    void testPropValueAsString() {
        LessThan condition = new LessThan("name", "Alice");
        String value = condition.propValueAs(String.class);
        assertEquals("Alice", value);
    }

    @Test
    void testParametersWithStringValue() {
        LessThan condition = new LessThan("status", "active");
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals("active", params.get(0));
    }

    @Test
    void testParametersWithIntegerValue() {
        LessThan condition = new LessThan("count", 42);
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals(42, (int) params.get(0));
    }

    @ParameterizedTest(name = "[{index}] {0} < {1} ({2}) -> {3}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final Object value, final NamingPolicy policy, final String expectedSql) {
        LessThan condition = new LessThan(propName, value);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToString() {
        LessThan condition = new LessThan("amount", 1000);
        assertEquals("amount < 1000", condition.toString());
    }

    @Test
    void testHashCode() {
        LessThan cond1 = new LessThan("age", 25);
        LessThan cond2 = new LessThan("age", 25);
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentValues() {
        LessThan cond1 = new LessThan("age", 25);
        LessThan cond2 = new LessThan("age", 30);
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        LessThan condition1 = new LessThan("age", 30);
        LessThan condition2 = new LessThan("age", 30);
        LessThan condition3 = new LessThan("age", 40);
        LessThan condition4 = new LessThan("weight", 30);

        assertEquals(condition1, condition1);
        assertEquals(condition1, condition2);
        assertNotEquals(condition1, condition3);
        assertNotEquals(condition1, condition4);
        assertNotEquals(condition1, null);
        assertNotEquals(condition1, "string");
    }

    @Test
    void testEqualsDifferentOperator() {
        LessThan lessThan = new LessThan("field", 30);
        GreaterThan greaterThan = new GreaterThan("field", 30);
        assertNotEquals(lessThan, greaterThan);
    }

    @Test
    void testNot() {
        LessThan condition = new LessThan("field", "value");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        LessThan cond1 = new LessThan("a", 1);
        LessThan cond2 = new LessThan("b", 2);
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        LessThan cond1 = new LessThan("a", 1);
        LessThan cond2 = new LessThan("b", 2);
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> typedValueCases() {
        return Stream.of(Arguments.of("age", 18), Arguments.of("price", 99.99), Arguments.of("name", "Z"),
                Arguments.of("created_date", new Date(1_700_000_000_000L)));
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("userName", "Alice", NamingPolicy.NO_CHANGE, "userName < 'Alice'"),
                Arguments.of("userName", "Bob", NamingPolicy.SNAKE_CASE, "user_name < 'Bob'"),
                Arguments.of("totalAmount", 5000, NamingPolicy.SCREAMING_SNAKE_CASE, "TOTAL_AMOUNT < 5000"));
    }
}
