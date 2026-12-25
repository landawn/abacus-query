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

public class IsNotInfiniteTest extends TestBase {

    @Test
    void testConstructor() {
        IsNotInfinite condition = new IsNotInfinite("priceRatio");
        assertEquals("priceRatio", condition.propName());
        assertEquals(Operator.IS_NOT, condition.operator());
    }

    @Test
    void testConstructorWithPropName() {
        IsNotInfinite condition = new IsNotInfinite("price_ratio");

        assertNotNull(condition);
        assertEquals("price_ratio", condition.propName());
        assertEquals(Operator.IS_NOT, condition.operator());
        assertEquals(IsInfinite.INFINITE, condition.propValue());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new IsNotInfinite(property));
    }

    @Test
    void testConstructorWithDifferentPropNames() {
        String[] propNames = { "sensor_reading", "growth_rate", "calculation_result", "measurement" };

        for (String propName : propNames) {
            IsNotInfinite condition = new IsNotInfinite(propName);

            assertEquals(propName, condition.propName());
            assertEquals(Operator.IS_NOT, condition.operator());
            assertEquals(IsInfinite.INFINITE, condition.propValue());
        }
    }

    @Test
    void testInheritance() {
        IsNotInfinite condition = new IsNotInfinite("field");
        assertTrue(condition instanceof IsNot);
        assertTrue(condition instanceof Binary);
        assertTrue(condition instanceof AbstractCondition);
        assertTrue(condition instanceof Condition);
    }

    @Test
    void testOperator() {
        IsNotInfinite condition = new IsNotInfinite("field");
        assertEquals(Operator.IS_NOT, condition.operator());
    }

    @Test
    void testPropName() {
        IsNotInfinite condition = new IsNotInfinite("sensorReading");
        assertEquals("sensorReading", condition.propName());
    }

    @Test
    void testPropValueAs() {
        IsNotInfinite condition = new IsNotInfinite("value");
        SqlExpression value = condition.propValueAs(SqlExpression.class);
        assertNotNull(value);
        assertTrue(value.toString().contains("INFINITE"));
    }

    @Test
    void testSharedInfiniteConstant() {
        IsNotInfinite condition1 = new IsNotInfinite("calc1");
        IsNotInfinite condition2 = new IsNotInfinite("calc2");

        // Both should use the same INFINITE constant from IsInfinite
        assertSame(condition1.propValue(), condition2.propValue());
        assertEquals(IsInfinite.INFINITE, condition1.propValue());
        assertEquals(IsInfinite.INFINITE, condition2.propValue());
    }

    @Test
    void testInheritedMethods() {
        IsNotInfinite condition = new IsNotInfinite("value");

        // Test methods inherited from IsNot
        assertEquals("value", condition.propName());
        assertEquals(Operator.IS_NOT, condition.operator());
        assertNotNull(condition.propValue());
    }

    @Test
    void testParameters() {
        IsNotInfinite condition = new IsNotInfinite("growthRate");
        List<Object> params = condition.parameters();
        assertNotNull(params);
        assertTrue(params.isEmpty());
    }

    @ParameterizedTest(name = "[{index}] {0} ({1}) -> {2}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final NamingPolicy policy, final String expectedSql) {
        IsNotInfinite condition = new IsNotInfinite(propName);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToSqlValidationScenario() {
        IsNotInfinite condition = new IsNotInfinite("averageScore");
        assertEquals("averageScore IS NOT INFINITE", condition.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testToSqlComplexPropertyName() {
        IsNotInfinite condition = new IsNotInfinite("stats.calculation.result");
        assertEquals("stats.calculation.result", condition.propName());
        assertEquals("stats.calculation.result IS NOT INFINITE", condition.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testToString() {
        IsNotInfinite condition = new IsNotInfinite("calculation_result");
        assertEquals("calculation_result IS NOT INFINITE", condition.toString());
    }

    @Test
    void testToStringCommonUseCases() {
        String[] numericFields = { "price_ratio", "growth_rate", "division_result", "interest_rate", "profit_margin", "sensor_value" };

        for (String field : numericFields) {
            IsNotInfinite condition = new IsNotInfinite(field);
            assertEquals(field + " IS NOT INFINITE", condition.toString());
        }
    }

    @Test
    void testHashCode() {
        IsNotInfinite cond1 = new IsNotInfinite("value");
        IsNotInfinite cond2 = new IsNotInfinite("value");
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentValues() {
        IsNotInfinite cond1 = new IsNotInfinite("value1");
        IsNotInfinite cond2 = new IsNotInfinite("value2");
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        IsNotInfinite condition1 = new IsNotInfinite("field1");
        IsNotInfinite condition2 = new IsNotInfinite("field1");
        IsNotInfinite condition3 = new IsNotInfinite("field2");

        assertEquals(condition1, condition1);
        assertEquals(condition1, condition2);
        assertNotEquals(condition1, condition3);
        assertNotEquals(condition1, null);
        assertNotEquals(condition1, "string");
    }

    @Test
    void testNot() {
        IsNotInfinite condition = new IsNotInfinite("field");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        IsNotInfinite cond1 = new IsNotInfinite("val1");
        IsNotInfinite cond2 = new IsNotInfinite("val2");
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        IsNotInfinite cond1 = new IsNotInfinite("value1");
        IsNotInfinite cond2 = new IsNotInfinite("value2");
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testCombinedWithNotNaN() {
        IsNotInfinite infinite = new IsNotInfinite("value");
        IsNotNaN nan = new IsNotNaN("value");

        And combined = infinite.and(nan);
        assertEquals(2, combined.conditions().size());
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("validValue", NamingPolicy.NO_CHANGE, "validValue IS NOT INFINITE"),
                Arguments.of("growthRate", NamingPolicy.SNAKE_CASE, "growth_rate IS NOT INFINITE"),
                Arguments.of("fieldName", NamingPolicy.SCREAMING_SNAKE_CASE, "FIELD_NAME IS NOT INFINITE"),
                Arguments.of("growthRate", NamingPolicy.SCREAMING_SNAKE_CASE, "GROWTH_RATE IS NOT INFINITE"));
    }
}
