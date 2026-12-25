package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

/**
 * Unit tests for the Condition interface contract.
 * Tests the core behavior and contracts that all Condition implementations should follow.
 *
 * This test focuses on the interface contract rather than implementation-specific behavior,
 * which is covered in individual implementation test classes.
 */
public class ConditionTest extends TestBase {

    private ComposableCondition simpleCondition;

    private ComposableCondition complexCondition;

    @BeforeEach
    void setUp() {
        simpleCondition = Filters.eq("name", "John");
        complexCondition = Filters.and(Filters.gt("age", 18), Filters.eq("status", "active"));
    }

    @Test
    void testConditionDoesNotClaimDeepImmutabilityMarker() {
        assertFalse(com.landawn.abacus.util.Immutable.class.isAssignableFrom(Condition.class));
        assertFalse(Condition.class.isAnnotationPresent(com.landawn.abacus.annotation.Immutable.class));
    }

    @Test
    void testGetOperatorConsistency() {
        // Same condition type should always return same operator
        Condition eq1 = Filters.eq("field1", "value1");
        Condition eq2 = Filters.eq("field2", "value2");
        assertEquals(eq1.operator(), eq2.operator());

        Condition gt1 = Filters.gt("field1", 10);
        Condition gt2 = Filters.gt("field2", 20);
        assertEquals(gt1.operator(), gt2.operator());
    }

    @Test
    void testGetOperatorNeverReturnsNull() {
        assertNotNull(simpleCondition.operator());
        assertNotNull(complexCondition.operator());

        // Test with various condition types
        assertNotNull(Filters.gt("age", 25).operator());
        assertNotNull(Filters.like("name", "%john%").operator());
        assertNotNull(Filters.isNull("description").operator());
        assertNotNull(Filters.in("status", Arrays.asList("active", "pending")).operator());
    }

    @Test
    void testGetOperatorReturnsCorrectOperator() {
        assertEquals(Operator.EQUAL, simpleCondition.operator());
        assertEquals(Operator.AND, complexCondition.operator());
    }

    @Test
    void testConditionWithEmptyStringParameters() {
        Condition emptyCondition = Filters.eq("field", "");

        assertNotNull(emptyCondition);
        List<Object> params = emptyCondition.parameters();
        assertEquals(1, params.size());
        assertEquals("", params.get(0));
    }

    @Test
    void testConditionWithLargeParameterList() {
        // Create condition with many parameters
        List<Integer> largeList = Arrays.asList(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        Condition inCondition = Filters.in("id", largeList);

        List<Object> params = inCondition.parameters();
        assertEquals(largeList.size(), params.size());
    }

    @Test
    void testConditionWithNullParameters() {
        Condition nullCondition = Filters.eq("field", null);

        assertNotNull(nullCondition);
        assertEquals(Operator.EQUAL, nullCondition.operator());

        List<Object> params = nullCondition.parameters();
        assertEquals(0, params.size());
    }

    @Test
    void testParameterManagementWithComposableOperations() {
        ComposableCondition condition1 = Filters.eq("name", "John");
        ComposableCondition condition2 = Filters.gt("age", 25);
        Condition combined = condition1.and(condition2);

        List<Object> params = combined.parameters();
        assertEquals(2, params.size());
        assertTrue(params.contains("John"));
        assertTrue(params.contains(25));
    }

    @Test
    void testParametersNeverReturnsNull() {
        assertNotNull(simpleCondition.parameters());
        assertNotNull(complexCondition.parameters());

        // Test with condition that has no parameters
        Condition noParamCondition = Filters.isNull("field");
        assertNotNull(noParamCondition.parameters());
    }

    @Test
    void testParametersReturnsCorrectParameters() {
        List<Object> params = simpleCondition.parameters();
        assertTrue(params.contains("John"));

        // Test with multiple parameters
        Condition betweenCondition = Filters.between("age", 18, 65);
        List<Object> betweenParams = betweenCondition.parameters();
        assertEquals(2, betweenParams.size());
        assertTrue(betweenParams.contains(18));
        assertTrue(betweenParams.contains(65));
    }

    @Test
    void testParametersReturnsImmutableList() {
        List<Object> params = simpleCondition.parameters();

        // Should not be able to modify the returned list
        assertThrows(UnsupportedOperationException.class, () -> params.add("newValue"));
        assertThrows(UnsupportedOperationException.class, () -> params.remove(0));
        assertThrows(UnsupportedOperationException.class, () -> params.clear());
    }

    @Test
    void testParametersWithComplexCondition() {
        List<Object> params = complexCondition.parameters();

        // Complex condition should contain parameters from all sub-conditions
        assertTrue(params.contains(18));
        assertTrue(params.contains("active"));
    }

    @Test
    void testParametersWithInCondition() {
        List<String> values = Arrays.asList("active", "pending", "processing");
        Condition inCondition = Filters.in("status", values);
        List<Object> params = inCondition.parameters();

        assertEquals(values.size(), params.size());
        for (String value : values) {
            assertTrue(params.contains(value));
        }
    }

    @Test
    void testToSqlIsAHardRename() throws NoSuchMethodException {
        assertEquals(String.class, Condition.class.getMethod("toSql", NamingPolicy.class).getReturnType());
        assertThrows(NoSuchMethodException.class, () -> Condition.class.getMethod("toString", NamingPolicy.class));
    }

    @Test
    void testToSqlWithComplexCondition() {
        String result = complexCondition.toSql(NamingPolicy.SNAKE_CASE);

        assertNotNull(result);
        assertFalse(result.isEmpty());
        // Should contain elements from all sub-conditions
        assertTrue(result.contains("age"));
        assertTrue(result.contains("status"));
        assertTrue(result.contains("AND"));
    }

    @Test
    void testToSqlWithDifferentNamingPolicies() {
        Condition camelCaseCondition = Filters.eq("firstName", "John");

        String snakeCase = camelCaseCondition.toSql(NamingPolicy.SNAKE_CASE);
        String upperCase = camelCaseCondition.toSql(NamingPolicy.SCREAMING_SNAKE_CASE);
        String noChange = camelCaseCondition.toSql(NamingPolicy.NO_CHANGE);

        assertNotNull(snakeCase);
        assertNotNull(upperCase);
        assertNotNull(noChange);

        // Results should be different based on naming policy
        assertFalse(snakeCase.equals(upperCase));
        assertFalse(snakeCase.equals(noChange));
    }

    @Test
    void testToSqlWithNamingPolicy() {
        String result = simpleCondition.toSql(NamingPolicy.SNAKE_CASE);

        assertNotNull(result);
        assertFalse(result.isEmpty());
        assertTrue(result.contains("name"));
    }
}
