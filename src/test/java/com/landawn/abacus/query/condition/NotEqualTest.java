package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class NotEqualTest extends TestBase {

    @Test
    void testConstructor() {
        NotEqual condition = new NotEqual("age", 25);
        assertEquals("age", condition.propName());
        assertEquals(25, (int) condition.propValue());
        assertEquals(Operator.NOT_EQUAL, condition.operator());
    }

    @ParameterizedTest(name = "[{index}] invalid property name {0}")
    @NullSource
    @ValueSource(strings = { "" })
    void testConstructorRejectsMissingPropertyName(final String property) {
        assertThrows(IllegalArgumentException.class, () -> new NotEqual(property, 25));
    }

    @ParameterizedTest(name = "[{index}] {0} != {1}")
    @MethodSource("typedValueCases")
    void testConstructorWithTypedValues(final String propName, final Object value) {
        NotEqual notEqual = Filters.ne(propName, value);

        assertEquals(propName, notEqual.propName());
        assertEquals(value, notEqual.propValue());
        assertEquals(Operator.NOT_EQUAL, notEqual.operator());
    }

    @Test
    void testConstructorWithNullValue() {
        NotEqual notEqual = Filters.ne("assignee", null);

        assertEquals("assignee", notEqual.propName());
        assertNull(notEqual.propValue());
    }

    @Test
    void testConstructorWithComplexObject() {
        Object complexObject = new Object() {
            @Override
            public String toString() {
                return "ComplexObject";
            }
        };

        NotEqual notEqual = Filters.ne("data", complexObject);
        assertEquals(complexObject, notEqual.propValue());
    }

    @Test
    void testOperator() {
        NotEqual condition = new NotEqual("field", "value");
        assertEquals(Operator.NOT_EQUAL, condition.operator());
    }

    @Test
    void testPropName() {
        NotEqual condition = new NotEqual("userName", "John");
        assertEquals("userName", condition.propName());
    }

    @Test
    void testPropValueNull() {
        NotEqual condition = new NotEqual("field", null);
        assertNull(condition.propValue());
    }

    @Test
    void testPropValueAsInteger() {
        NotEqual condition = new NotEqual("age", 30);
        Integer value = condition.propValueAs(Integer.class);
        assertEquals(Integer.valueOf(30), value);
    }

    @Test
    void testPropValueAsString() {
        NotEqual condition = new NotEqual("name", "Alice");
        String value = condition.propValueAs(String.class);
        assertEquals("Alice", value);
    }

    @Test
    void testParametersWithStringValue() {
        NotEqual condition = new NotEqual("status", "active");
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals("active", params.get(0));
    }

    @Test
    void testParametersWithIntegerValue() {
        NotEqual condition = new NotEqual("count", 42);
        List<Object> params = condition.parameters();
        assertEquals(1, params.size());
        assertEquals(42, (int) params.get(0));
    }

    @Test
    void testParametersWithNullValue() {
        NotEqual notEqual = Filters.ne("value", null);

        assertTrue(notEqual.parameters().isEmpty());
    }

    @ParameterizedTest(name = "[{index}] {0} != {1} ({2}) -> {3}")
    @MethodSource("toSqlCases")
    void testToSqlWithNamingPolicy(final String propName, final Object value, final NamingPolicy policy, final String expectedSql) {
        NotEqual condition = new NotEqual(propName, value);
        assertEquals(expectedSql, condition.toSql(policy));
    }

    @Test
    void testToString() {
        NotEqual notEqual = Filters.ne("status", "inactive");

        assertEquals("status != 'inactive'", notEqual.toString());
    }

    @Test
    void testToStringWithNull() {
        NotEqual notEqual = Filters.ne("status", null);

        assertEquals("status IS NOT NULL", notEqual.toString());
    }

    @Test
    void testHashCode() {
        NotEqual cond1 = new NotEqual("age", 25);
        NotEqual cond2 = new NotEqual("age", 25);
        assertEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testHashCodeDifferentValues() {
        NotEqual cond1 = new NotEqual("age", 25);
        NotEqual cond2 = new NotEqual("age", 30);
        assertNotEquals(cond1.hashCode(), cond2.hashCode());
    }

    @Test
    void testEquals() {
        NotEqual notEqual1 = Filters.ne("status", "deleted");
        NotEqual notEqual2 = Filters.ne("status", "deleted");
        NotEqual notEqual3 = Filters.ne("status", "active");
        NotEqual notEqual4 = Filters.ne("type", "deleted");

        assertTrue(notEqual1.equals(notEqual1));
        assertTrue(notEqual1.equals(notEqual2));
        assertFalse(notEqual1.equals(notEqual3));
        assertFalse(notEqual1.equals(notEqual4));
        assertFalse(notEqual1.equals(null));
        assertFalse(notEqual1.equals("not a NotEqual"));
    }

    @Test
    void testEqualsDifferentOperator() {
        NotEqual notEqual = new NotEqual("field", "value");
        Equal equal = new Equal("field", "value");
        assertNotEquals(notEqual, equal);
    }

    @Test
    void testNot() {
        NotEqual condition = new NotEqual("field", "value");
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        NotEqual cond1 = new NotEqual("a", 1);
        NotEqual cond2 = new NotEqual("b", 2);
        And result = cond1.and(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        NotEqual cond1 = new NotEqual("a", 1);
        NotEqual cond2 = new NotEqual("b", 2);
        Or result = cond1.or(cond2);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testChainedConditions() {
        NotEqual ne1 = Filters.ne("status", "deleted");
        NotEqual ne2 = Filters.ne("status", "archived");

        assertNotNull(ne1);
        assertNotNull(ne2);
        assertNotEquals(ne1, ne2);
    }

    private static Stream<Arguments> typedValueCases() {
        return Stream.of(Arguments.of("name", "test"), Arguments.of("created", "2024-01-01"), Arguments.of("username", "admin"),
                Arguments.of("configuration", "default"), Arguments.of("quantity", 0), Arguments.of("count", 42), Arguments.of("price", 99.99),
                Arguments.of("active", true), Arguments.of("created", new Date(1_700_000_000_000L)));
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("userName", "Alice", NamingPolicy.NO_CHANGE, "userName != 'Alice'"),
                Arguments.of("userName", "Bob", NamingPolicy.SNAKE_CASE, "user_name != 'Bob'"),
                Arguments.of("user_status", "banned", NamingPolicy.SCREAMING_SNAKE_CASE, "USER_STATUS != 'banned'"));
    }
}
