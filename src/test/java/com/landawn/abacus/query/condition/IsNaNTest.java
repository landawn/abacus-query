package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.NamingPolicy;

public class IsNaNTest extends TestBase {

    @Test
    void testNanConstant() {
        assertNotNull(IsNaN.NAN);
        assertTrue(IsNaN.NAN.toString().contains("NAN"));
    }

    @ParameterizedTest(name = "[{index}] propName = {0}")
    @ValueSource(strings = { "value", "temperature", "calculation_result" })
    void testConstructor(final String propName) {
        IsNaN condition = new IsNaN(propName);

        assertNotNull(condition);
        assertEquals(propName, condition.propName());
        assertEquals(Operator.IS, condition.operator());
        assertEquals(IsNaN.NAN, condition.propValue());
    }

    @Test
    void testOperator() {
        IsNaN condition = new IsNaN("value");
        assertEquals(Operator.IS, condition.operator());
    }

    @Test
    void testPropName() {
        IsNaN condition = new IsNaN("score");
        assertEquals("score", condition.propName());
    }

    @Test
    void testSharedNanConstantAcrossInstances() {
        IsNaN condition1 = new IsNaN("calc1");
        IsNaN condition2 = new IsNaN("calc2");

        // Both should share the same NAN constant
        assertSame(condition1.propValue(), condition2.propValue());
        assertEquals(IsNaN.NAN, condition1.propValue());
        assertEquals(IsNaN.NAN, condition2.propValue());
    }

    @Test
    void testInheritedMethods() {
        IsNaN condition = new IsNaN("value");

        // Test methods inherited from Is
        assertEquals("value", condition.propName());
        assertEquals(Operator.IS, condition.operator());
        assertNotNull(condition.propValue());
    }

    @Test
    void testParameters() {
        IsNaN condition = new IsNaN("value");
        assertTrue(condition.parameters().isEmpty());
    }

    @ParameterizedTest(name = "[{index}] {0} ({1}) -> {2}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final NamingPolicy policy, final String expectedSql) {
        IsNaN condition = new IsNaN(propName);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToString() {
        IsNaN condition = new IsNaN("calculation_result");
        assertEquals("calculation_result IS NAN", condition.toString());
    }

    @Test
    void testUsageExampleCheckTemperature() {
        IsNaN tempCheck = new IsNaN("temperature");
        assertEquals("temperature", tempCheck.propName());
        assertEquals("temperature IS NAN", tempCheck.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testUsageExampleFindCalculationErrors() {
        IsNaN calcError = new IsNaN("computed_value");
        assertNotNull(calcError);
        assertEquals("computed_value", calcError.propName());
    }

    @Test
    void testUsageExampleValidateSensorReadings() {
        IsNaN sensorError = new IsNaN("pressure_reading");
        assertNotNull(sensorError);
        assertTrue(sensorError.parameters().isEmpty());
    }

    @Test
    void testHashCode() {
        IsNaN cond1 = new IsNaN("value");
        IsNaN cond2 = new IsNaN("value");
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentProperties() {
        IsNaN cond1 = new IsNaN("value1");
        IsNaN cond2 = new IsNaN("value2");
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        IsNaN condition1 = new IsNaN("field1");
        IsNaN condition2 = new IsNaN("field1");
        IsNaN condition3 = new IsNaN("field2");

        assertEquals(condition1, condition1);
        assertEquals(condition1, condition2);
        assertNotEquals(condition1, condition3);
        assertNotEquals(condition1, null);
        assertNotEquals(condition1, "string");
    }

    @Test
    void testNot() {
        IsNaN condition = new IsNaN("value");
        Condition result = condition.not();
        assertNotNull(result);
        assertTrue(result instanceof Not);
    }

    @Test
    void testAnd() {
        IsNaN condition = new IsNaN("value");
        Condition otherCondition = new Equal("name", "test");
        Condition result = condition.and(otherCondition);
        assertNotNull(result);
        assertTrue(result instanceof Junction);
    }

    @Test
    void testOr() {
        IsNaN condition = new IsNaN("value");
        Condition otherCondition = new Equal("name", "test");
        Condition result = condition.or(otherCondition);
        assertNotNull(result);
        assertTrue(result instanceof Junction);
    }

    @Test
    void testUsageExampleCombinedValidation() {
        IsNaN nanCheck = new IsNaN("score");
        IsNull nullCheck = new IsNull("score");
        Condition combined = nanCheck.or(nullCheck);
        assertNotNull(combined);
        assertTrue(combined instanceof Junction);
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("value", NamingPolicy.NO_CHANGE, "value IS NAN"), Arguments.of("myValue", NamingPolicy.SNAKE_CASE, "my_value IS NAN"),
                Arguments.of("myValue", NamingPolicy.SCREAMING_SNAKE_CASE, "MY_VALUE IS NAN"),
                Arguments.of("computedValue", NamingPolicy.SCREAMING_SNAKE_CASE, "COMPUTED_VALUE IS NAN"));
    }
}
