package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.NamingPolicy;

public class IsNotNullTest extends TestBase {

    @Test
    void testConstructor() {
        IsNotNull condition = new IsNotNull("email");

        assertNotNull(condition);
        assertEquals("email", condition.propName());
        assertEquals(Operator.IS_NOT, condition.operator());
        assertEquals(IsNull.NULL, condition.propValue());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new IsNotNull(property));
    }

    @Test
    void testConstructorWithDifferentPropNames() {
        String[] propNames = { "customer_name", "phone_number", "address", "description" };

        for (String propName : propNames) {
            IsNotNull condition = new IsNotNull(propName);

            assertEquals(propName, condition.propName());
            assertEquals(Operator.IS_NOT, condition.operator());
            assertEquals(IsNull.NULL, condition.propValue());
        }
    }

    @Test
    void testSentinelFastPathStillValidatesNameAndMatchesGenericIsNot() {
        assertThrows(IllegalArgumentException.class, () -> new IsNotNull(null));
        assertThrows(IllegalArgumentException.class, () -> new IsNotNull(" "));
        assertThrows(IllegalArgumentException.class, () -> new IsNotNaN("a /*"));
        assertThrows(IllegalArgumentException.class, () -> new IsNotInfinite("-- c"));

        final IsNotNull isNotNull = new IsNotNull("x");
        final IsNot generic = new IsNot("x", IsNull.NULL);
        assertEquals(generic.toSql(NamingPolicy.NO_CHANGE), isNotNull.toSql(NamingPolicy.NO_CHANGE));
        assertEquals(generic.hashCode(), isNotNull.hashCode());
        assertSame(IsNull.NULL, isNotNull.propValue());
        assertTrue(isNotNull.parameters().isEmpty());
        assertEquals("x IS NOT NAN", new IsNotNaN("x").toString());
        assertEquals("x IS NOT INFINITE", new IsNotInfinite("x").toString());
    }

    @Test
    void testOperator() {
        IsNotNull condition = new IsNotNull("field");
        assertEquals(Operator.IS_NOT, condition.operator());
    }

    @Test
    void testPropName() {
        IsNotNull condition = new IsNotNull("customer_name");
        assertEquals("customer_name", condition.propName());
    }

    @Test
    void testPropValueAs() {
        IsNotNull condition = new IsNotNull("field");
        SqlExpression value = condition.propValueAs(SqlExpression.class);
        assertNotNull(value);
        assertEquals(IsNull.NULL, value);
    }

    @Test
    void testSharedNullConstant() {
        IsNotNull condition1 = new IsNotNull("field1");
        IsNotNull condition2 = new IsNotNull("field2");

        // Both should use the same NULL constant from IsNull
        assertSame(condition1.propValue(), condition2.propValue());
        assertEquals(IsNull.NULL, condition1.propValue());
        assertEquals(IsNull.NULL, condition2.propValue());
    }

    @Test
    void testInheritedMethods() {
        IsNotNull condition = new IsNotNull("value");

        // Test methods inherited from IsNot
        assertEquals("value", condition.propName());
        assertEquals(Operator.IS_NOT, condition.operator());
        assertNotNull(condition.propValue());
    }

    @Test
    void testParameters() {
        IsNotNull condition = new IsNotNull("field");
        assertTrue(condition.parameters().isEmpty());
    }

    @ParameterizedTest(name = "[{index}] {0} ({1}) -> {2}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final NamingPolicy policy, final String expectedSql) {
        IsNotNull condition = new IsNotNull(propName);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToString() {
        IsNotNull condition = new IsNotNull("email");
        assertEquals("email IS NOT NULL", condition.toString());
    }

    @Test
    void testToStringCommonUseCases() {
        String[] commonFields = { "email", "customer_name", "phone_number", "user_id", "created_date", "status", "password", "address" };

        for (String field : commonFields) {
            IsNotNull condition = new IsNotNull(field);
            assertEquals(field + " IS NOT NULL", condition.toString());
        }
    }

    @Test
    void testHashCode() {
        IsNotNull c1 = new IsNotNull("email");
        IsNotNull c2 = new IsNotNull("email");
        assertEquals(c1.hashCode(), c2.hashCode());
    }

    @Test
    void testHashCodeDifferentPropName() {
        IsNotNull c1 = new IsNotNull("field1");
        IsNotNull c2 = new IsNotNull("field2");
        assertNotEquals(c1.hashCode(), c2.hashCode());
    }

    @Test
    void testEqualsSameObject() {
        IsNotNull condition = new IsNotNull("field");
        assertEquals(condition, condition);
    }

    @Test
    void testEquals() {
        IsNotNull c1 = new IsNotNull("email");
        IsNotNull c2 = new IsNotNull("email");
        assertEquals(c1, c2);
    }

    @Test
    void testEqualsDifferentPropName() {
        IsNotNull c1 = new IsNotNull("email");
        IsNotNull c2 = new IsNotNull("phone");
        assertNotEquals(c1, c2);
    }

    @Test
    void testEqualsDifferentOperatorIsNull() {
        IsNotNull isNotNull = new IsNotNull("field");
        IsNull isNull = new IsNull("field");
        assertNotEquals(isNotNull, isNull);
    }

    @Test
    void testEqualsDifferentClass() {
        IsNotNull condition = new IsNotNull("field");
        assertNotEquals(condition, "string");
    }

    @Test
    void testEqualsNull() {
        IsNotNull condition = new IsNotNull("field");
        assertNotEquals(condition, null);
    }

    @Test
    void testNot() {
        IsNotNull condition = new IsNotNull("email");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        IsNotNull cond1 = new IsNotNull("email");
        IsNotNull cond2 = new IsNotNull("phone");
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        IsNotNull cond1 = new IsNotNull("email");
        IsNotNull cond2 = new IsNotNull("phone");
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("email", NamingPolicy.NO_CHANGE, "email IS NOT NULL"),
                Arguments.of("phoneNumber", NamingPolicy.SNAKE_CASE, "phone_number IS NOT NULL"),
                Arguments.of("phoneNumber", NamingPolicy.CAMEL_CASE, "phoneNumber IS NOT NULL"),
                Arguments.of("firstName", NamingPolicy.SCREAMING_SNAKE_CASE, "FIRST_NAME IS NOT NULL"));
    }
}
