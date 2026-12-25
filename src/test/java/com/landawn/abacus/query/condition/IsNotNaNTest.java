package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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
import com.landawn.abacus.util.NamingPolicy;

public class IsNotNaNTest extends TestBase {

    @ParameterizedTest(name = "[{index}] propName = {0}")
    @ValueSource(strings = { "temperature", "calculation_result", "calculationResult" })
    void testConstructor(final String propName) {
        IsNotNaN condition = new IsNotNaN(propName);

        assertNotNull(condition);
        assertEquals(propName, condition.propName());
        assertEquals(Operator.IS_NOT, condition.operator());
        assertEquals(IsNaN.NAN, condition.propValue());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new IsNotNaN(property));
    }

    @Test
    void testInheritance() {
        IsNotNaN condition = new IsNotNaN("field");
        assertTrue(condition instanceof IsNot);
        assertTrue(condition instanceof Binary);
        assertTrue(condition instanceof AbstractCondition);
        assertTrue(condition instanceof Condition);
    }

    @Test
    void testOperator() {
        IsNotNaN condition = new IsNotNaN("field");
        assertEquals(Operator.IS_NOT, condition.operator());
    }

    @Test
    void testPropName() {
        IsNotNaN condition = new IsNotNaN("sensorValue");
        assertEquals("sensorValue", condition.propName());
    }

    @Test
    void testPropNameDifferentNames() {
        IsNotNaN cond1 = new IsNotNaN("value1");
        IsNotNaN cond2 = new IsNotNaN("value2");
        assertNotEquals(cond1.propName(), cond2.propName());
    }

    @Test
    void testPropValueAs() {
        IsNotNaN condition = new IsNotNaN("calculatedValue");
        SqlExpression value = condition.propValueAs(SqlExpression.class);
        assertNotNull(value);
    }

    @Test
    void testSharedNanConstant() {
        IsNotNaN condition1 = new IsNotNaN("calc1");
        IsNotNaN condition2 = new IsNotNaN("calc2");

        // Both should use the same NAN constant from IsNaN
        assertSame(condition1.propValue(), condition2.propValue());
        assertEquals(IsNaN.NAN, condition1.propValue());
        assertEquals(IsNaN.NAN, condition2.propValue());
    }

    @Test
    void testInheritedMethods() {
        IsNotNaN condition = new IsNotNaN("value");

        // Test methods inherited from IsNot
        assertEquals("value", condition.propName());
        assertEquals(Operator.IS_NOT, condition.operator());
        assertNotNull(condition.propValue());
    }

    @Test
    void testParameters() {
        IsNotNaN condition = new IsNotNaN("temperature");
        List<Object> params = condition.parameters();
        assertNotNull(params);
        assertTrue(params.isEmpty());
    }

    @ParameterizedTest(name = "[{index}] {0} ({1}) -> {2}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final NamingPolicy policy, final String expectedSql) {
        IsNotNaN condition = new IsNotNaN(propName);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToSqlComplexPropertyName() {
        IsNotNaN condition = new IsNotNaN("user.profile.score");
        assertEquals("user.profile.score", condition.propName());
        assertEquals("user.profile.score IS NOT NAN", condition.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testToString() {
        IsNotNaN condition = new IsNotNaN("calculation_result");
        assertEquals("calculation_result IS NOT NAN", condition.toString());
    }

    @Test
    void testToStringWithVariousPropNames() {
        String[] propNames = { "temperature", "ratio", "calculated_value", "sensor_reading", "percentage" };

        for (String propName : propNames) {
            IsNotNaN condition = new IsNotNaN(propName);

            assertEquals(propName, condition.propName());
            assertEquals(Operator.IS_NOT, condition.operator());
            assertEquals(IsNaN.NAN, condition.propValue());
            assertEquals(propName + " IS NOT NAN", condition.toString());
        }
    }

    @Test
    void testHashCode() {
        IsNotNaN cond1 = new IsNotNaN("value");
        IsNotNaN cond2 = new IsNotNaN("value");
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentValues() {
        IsNotNaN cond1 = new IsNotNaN("value1");
        IsNotNaN cond2 = new IsNotNaN("value2");
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        IsNotNaN condition1 = new IsNotNaN("field1");
        IsNotNaN condition2 = new IsNotNaN("field1");
        IsNotNaN condition3 = new IsNotNaN("field2");

        assertEquals(condition1, condition1);
        assertEquals(condition1, condition2);
        assertNotEquals(condition1, condition3);
        assertNotEquals(condition1, null);
        assertNotEquals(condition1, "string");
    }

    @Test
    void testEqualsMultipleDistinctInstances() {
        IsNotNaN cond1 = new IsNotNaN("field1");
        IsNotNaN cond2 = new IsNotNaN("field2");
        IsNotNaN cond3 = new IsNotNaN("field3");

        assertNotEquals(cond1, cond2);
        assertNotEquals(cond2, cond3);
        assertNotEquals(cond1, cond3);
    }

    @Test
    void testNot() {
        IsNotNaN condition = new IsNotNaN("field");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        IsNotNaN cond1 = new IsNotNaN("temp1");
        IsNotNaN cond2 = new IsNotNaN("temp2");
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        IsNotNaN cond1 = new IsNotNaN("value1");
        IsNotNaN cond2 = new IsNotNaN("value2");
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("temperature", NamingPolicy.NO_CHANGE, "temperature IS NOT NAN"),
                Arguments.of("sensorValue", NamingPolicy.SNAKE_CASE, "sensor_value IS NOT NAN"),
                Arguments.of("fieldName", NamingPolicy.SCREAMING_SNAKE_CASE, "FIELD_NAME IS NOT NAN"),
                Arguments.of("computedValue", NamingPolicy.SCREAMING_SNAKE_CASE, "COMPUTED_VALUE IS NOT NAN"));
    }
}
