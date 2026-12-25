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

public class IsNullTest extends TestBase {

    @Test
    void testNullConstant() {
        assertNotNull(IsNull.NULL);
        assertTrue(IsNull.NULL.toString().contains("NULL"));
    }

    @Test
    void testConstructor() {
        IsNull condition = new IsNull("email");

        assertNotNull(condition);
        assertEquals("email", condition.propName());
        assertEquals(Operator.IS, condition.operator());
        assertEquals(IsNull.NULL, condition.propValue());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new IsNull(property));
    }

    @Test
    void testConstructorWithDifferentPropNames() {
        String[] propNames = { "phone_number", "birth_date", "description", "assigned_to" };

        for (String propName : propNames) {
            IsNull condition = new IsNull(propName);

            assertEquals(propName, condition.propName());
            assertEquals(Operator.IS, condition.operator());
            assertEquals(IsNull.NULL, condition.propValue());
        }
    }

    @Test
    void testSentinelFastPathStillValidatesNameAndMatchesGenericIs() {
        assertThrows(IllegalArgumentException.class, () -> new IsNull(null));
        assertThrows(IllegalArgumentException.class, () -> new IsNull(" "));
        assertThrows(IllegalArgumentException.class, () -> new IsNull("a /*"));
        assertThrows(IllegalArgumentException.class, () -> new IsNaN("/* c */"));
        assertThrows(IllegalArgumentException.class, () -> new IsInfinite(""));

        final IsNull isNull = new IsNull("x");
        final Is generic = new Is("x", IsNull.NULL);
        assertEquals(generic.toSql(NamingPolicy.NO_CHANGE), isNull.toSql(NamingPolicy.NO_CHANGE));
        assertEquals(generic.hashCode(), isNull.hashCode());
        assertSame(IsNull.NULL, isNull.propValue());
        assertTrue(isNull.parameters().isEmpty());
        assertEquals(new IsNull("x"), isNull);
        assertEquals("x IS NAN", new IsNaN("x").toString());
        assertEquals("x IS INFINITE", new IsInfinite("x").toString());
    }

    @Test
    void testOperator() {
        IsNull condition = new IsNull("field");
        assertEquals(Operator.IS, condition.operator());
    }

    @Test
    void testPropName() {
        IsNull condition = new IsNull("phone_number");
        assertEquals("phone_number", condition.propName());
    }

    @Test
    void testPropValueAs() {
        IsNull condition = new IsNull("field");
        SqlExpression value = condition.propValueAs(SqlExpression.class);
        assertNotNull(value);
        assertEquals(IsNull.NULL, value);
    }

    @Test
    void testSharedNullConstantAcrossInstances() {
        IsNull condition1 = new IsNull("field1");
        IsNull condition2 = new IsNull("field2");

        // Both should share the same NULL constant
        assertSame(condition1.propValue(), condition2.propValue());
        assertEquals(IsNull.NULL, condition1.propValue());
        assertEquals(IsNull.NULL, condition2.propValue());
    }

    @Test
    void testInheritedMethods() {
        IsNull condition = new IsNull("value");

        // Test methods inherited from Is
        assertEquals("value", condition.propName());
        assertEquals(Operator.IS, condition.operator());
        assertNotNull(condition.propValue());
    }

    @Test
    void testParameters() {
        IsNull condition = new IsNull("field");
        assertTrue(condition.parameters().isEmpty());
    }

    @ParameterizedTest(name = "[{index}] {0} ({1}) -> {2}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final NamingPolicy policy, final String expectedSql) {
        IsNull condition = new IsNull(propName);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToString() {
        IsNull condition = new IsNull("email");
        assertEquals("email IS NULL", condition.toString());
    }

    @Test
    void testToStringCommonUseCases() {
        IsNull missingEmail = new IsNull("email");
        IsNull unassignedTask = new IsNull("assigned_to");
        IsNull unprocessedRecord = new IsNull("processed_date");
        IsNull noDescription = new IsNull("description");

        assertEquals("email IS NULL", missingEmail.toString());
        assertEquals("assigned_to IS NULL", unassignedTask.toString());
        assertEquals("processed_date IS NULL", unprocessedRecord.toString());
        assertEquals("description IS NULL", noDescription.toString());
    }

    @Test
    void testToStringOptionalFieldScenarios() {
        String[] optionalFields = { "middle_name", "secondary_email", "alternate_phone", "notes", "comments", "reference_number" };

        for (String field : optionalFields) {
            IsNull condition = new IsNull(field);

            assertEquals(field, condition.propName());
            assertEquals(IsNull.NULL, condition.propValue());
            assertEquals(field + " IS NULL", condition.toString());
        }
    }

    @Test
    void testToStringOuterJoinScenario() {
        // Common scenario after LEFT JOIN
        IsNull noMatchingRecord = new IsNull("right_table.id");

        assertEquals("right_table.id", noMatchingRecord.propName());
        assertEquals("right_table.id IS NULL", noMatchingRecord.toString());
    }

    @Test
    void testHashCode() {
        IsNull c1 = new IsNull("email");
        IsNull c2 = new IsNull("email");
        assertEquals(c1.hashCode(), c2.hashCode());
    }

    @Test
    void testHashCodeDifferentPropName() {
        IsNull c1 = new IsNull("field1");
        IsNull c2 = new IsNull("field2");
        assertNotEquals(c1.hashCode(), c2.hashCode());
    }

    @Test
    void testEqualsSameObject() {
        IsNull condition = new IsNull("field");
        assertEquals(condition, condition);
    }

    @Test
    void testEquals() {
        IsNull c1 = new IsNull("email");
        IsNull c2 = new IsNull("email");
        assertEquals(c1, c2);
    }

    @Test
    void testEqualsDifferentPropName() {
        IsNull c1 = new IsNull("email");
        IsNull c2 = new IsNull("phone");
        assertNotEquals(c1, c2);
    }

    @Test
    void testEqualsDifferentClass() {
        IsNull condition = new IsNull("field");
        assertNotEquals(condition, "string");
    }

    @Test
    void testEqualsNull() {
        IsNull condition = new IsNull("field");
        assertNotEquals(condition, null);
    }

    @Test
    void testNot() {
        IsNull condition = new IsNull("email");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        IsNull cond1 = new IsNull("email");
        IsNull cond2 = new IsNull("phone");
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        IsNull cond1 = new IsNull("email");
        IsNull cond2 = new IsNull("phone");
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("email", NamingPolicy.NO_CHANGE, "email IS NULL"),
                Arguments.of("assignedTo", NamingPolicy.SNAKE_CASE, "assigned_to IS NULL"),
                Arguments.of("birthDate", NamingPolicy.SCREAMING_SNAKE_CASE, "BIRTH_DATE IS NULL"));
    }
}
