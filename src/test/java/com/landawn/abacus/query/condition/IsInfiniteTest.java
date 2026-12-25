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

public class IsInfiniteTest extends TestBase {

    @Test
    void testInfiniteConstant() {
        assertNotNull(IsInfinite.INFINITE);
        assertTrue(IsInfinite.INFINITE.toString().contains("INFINITE"));
    }

    @Test
    void testConstructor() {
        IsInfinite condition = new IsInfinite("growthRate");
        assertEquals("growthRate", condition.propName());
        assertEquals(Operator.IS, condition.operator());
    }

    @Test
    void testConstructorWithPropName() {
        IsInfinite condition = new IsInfinite("growth_rate");

        assertNotNull(condition);
        assertEquals("growth_rate", condition.propName());
        assertEquals(Operator.IS, condition.operator());
        assertEquals(IsInfinite.INFINITE, condition.propValue());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new IsInfinite(property));
    }

    @Test
    void testConstructorWithDifferentPropNames() {
        String[] propNames = { "calculated_ratio", "interest_rate", "computed_value", "division_result" };

        for (String propName : propNames) {
            IsInfinite condition = new IsInfinite(propName);

            assertEquals(propName, condition.propName());
            assertEquals(Operator.IS, condition.operator());
            assertEquals(IsInfinite.INFINITE, condition.propValue());
        }
    }

    @Test
    void testInheritance() {
        IsInfinite condition = new IsInfinite("field");
        assertTrue(condition instanceof Is);
        assertTrue(condition instanceof Binary);
        assertTrue(condition instanceof AbstractCondition);
        assertTrue(condition instanceof Condition);
    }

    @Test
    void testOperator() {
        IsInfinite condition = new IsInfinite("field");
        assertEquals(Operator.IS, condition.operator());
    }

    @Test
    void testPropName() {
        IsInfinite condition = new IsInfinite("calculatedRatio");
        assertEquals("calculatedRatio", condition.propName());
    }

    @Test
    void testPropValueAs() {
        IsInfinite condition = new IsInfinite("value");
        SqlExpression value = condition.propValueAs(SqlExpression.class);
        assertNotNull(value);
        assertTrue(value.toString().contains("INFINITE"));
    }

    @Test
    void testSharedInfiniteConstantAcrossInstances() {
        IsInfinite condition1 = new IsInfinite("calc1");
        IsInfinite condition2 = new IsInfinite("calc2");

        // Both should share the same INFINITE constant
        assertSame(condition1.propValue(), condition2.propValue());
        assertEquals(IsInfinite.INFINITE, condition1.propValue());
        assertEquals(IsInfinite.INFINITE, condition2.propValue());
    }

    @Test
    void testInheritedMethods() {
        IsInfinite condition = new IsInfinite("value");

        // Test methods inherited from Is
        assertEquals("value", condition.propName());
        assertEquals(Operator.IS, condition.operator());
        assertNotNull(condition.propValue());
    }

    @Test
    void testOverflowCheckScenario() {
        IsInfinite condition = new IsInfinite("exponentialGrowth");
        assertNotNull(condition.propName());
        assertNotNull(condition.propValue());
    }

    @Test
    void testParameters() {
        IsInfinite condition = new IsInfinite("divisionResult");
        List<Object> params = condition.parameters();
        assertNotNull(params);
        assertTrue(params.isEmpty());
    }

    @ParameterizedTest(name = "[{index}] {0} ({1}) -> {2}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final NamingPolicy policy, final String expectedSql) {
        IsInfinite condition = new IsInfinite(propName);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToSqlDivisionByZeroScenario() {
        IsInfinite condition = new IsInfinite("averagePerUnit");
        assertEquals("averagePerUnit IS INFINITE", condition.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testToSqlComplexPropertyName() {
        IsInfinite condition = new IsInfinite("calculation.result.value");
        assertEquals("calculation.result.value", condition.propName());
        assertEquals("calculation.result.value IS INFINITE", condition.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testToString() {
        IsInfinite condition = new IsInfinite("calculated_ratio");
        assertEquals("calculated_ratio IS INFINITE", condition.toString());
    }

    @Test
    void testToStringCommonInfinityScenarios() {
        IsInfinite divisionByZero = new IsInfinite("division_result");
        IsInfinite overflow = new IsInfinite("overflow_value");
        IsInfinite logarithm = new IsInfinite("log_result");

        assertEquals("division_result IS INFINITE", divisionByZero.toString());
        assertEquals("overflow_value IS INFINITE", overflow.toString());
        assertEquals("log_result IS INFINITE", logarithm.toString());
    }

    @Test
    void testToStringNumericFieldNames() {
        String[] numericFields = { "price_ratio", "growth_rate", "interest_rate", "profit_margin", "conversion_rate", "performance_metric" };

        for (String field : numericFields) {
            IsInfinite condition = new IsInfinite(field);

            assertEquals(field, condition.propName());
            assertEquals(IsInfinite.INFINITE, condition.propValue());
            assertEquals(field + " IS INFINITE", condition.toString());
        }
    }

    @Test
    void testHashCode() {
        IsInfinite cond1 = new IsInfinite("value");
        IsInfinite cond2 = new IsInfinite("value");
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentValues() {
        IsInfinite cond1 = new IsInfinite("value1");
        IsInfinite cond2 = new IsInfinite("value2");
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        IsInfinite condition1 = new IsInfinite("field1");
        IsInfinite condition2 = new IsInfinite("field1");
        IsInfinite condition3 = new IsInfinite("field2");

        assertEquals(condition1, condition1);
        assertEquals(condition1, condition2);
        assertNotEquals(condition1, condition3);
        assertNotEquals(condition1, null);
        assertNotEquals(condition1, "string");
    }

    @Test
    void testNot() {
        IsInfinite condition = new IsInfinite("field");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        IsInfinite cond1 = new IsInfinite("val1");
        IsInfinite cond2 = new IsInfinite("val2");
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        IsInfinite cond1 = new IsInfinite("value1");
        IsInfinite cond2 = new IsInfinite("value2");
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("growthRate", NamingPolicy.NO_CHANGE, "growthRate IS INFINITE"),
                Arguments.of("growthRate", NamingPolicy.SNAKE_CASE, "growth_rate IS INFINITE"),
                Arguments.of("fieldName", NamingPolicy.SCREAMING_SNAKE_CASE, "FIELD_NAME IS INFINITE"),
                Arguments.of("interestRate", NamingPolicy.SCREAMING_SNAKE_CASE, "INTEREST_RATE IS INFINITE"));
    }
}
