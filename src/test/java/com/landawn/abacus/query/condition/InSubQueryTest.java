package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class InSubQueryTest extends TestBase {

    @Test
    void testConstructor_NullSubQuery() {
        assertThrows(IllegalArgumentException.class, () -> new InSubQuery("id", null));
    }

    @Test
    void testConstructor_RejectsArityMismatch() {
        SubQuery twoColumns = Filters.subQuery("users", Arrays.asList("id", "name"), (Condition) null);
        assertThrows(IllegalArgumentException.class, () -> new InSubQuery("user_id", twoColumns));

        SubQuery oneColumn = Filters.subQuery("users", Arrays.asList("id"), (Condition) null);
        assertThrows(IllegalArgumentException.class, () -> new InSubQuery(Arrays.asList("user_id", "user_name"), oneColumn));
    }

    @Test
    void testConstructor_SingleProperty() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM employees WHERE role = 'manager'");
        InSubQuery condition = new InSubQuery("manager_id", subQuery);

        assertNotNull(condition);
        assertEquals("manager_id", condition.propNames().iterator().next());
        assertEquals(1, condition.propNames().size());
        assertEquals(Operator.IN, condition.operator());
        assertEquals(subQuery, condition.subQuery());
    }

    @Test
    void testConstructor_EmptyPropNames() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users");
        assertThrows(IllegalArgumentException.class, () -> new InSubQuery(Arrays.asList(), subQuery));
    }

    @Test
    void testConstructor_NullPropNames() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users");
        assertThrows(IllegalArgumentException.class, () -> new InSubQuery((Collection<String>) null, subQuery));
    }

    @Test
    void testConstructor_MultipleProperties() {
        List<String> propNames = Arrays.asList("department_id", "location_id");
        SubQuery subQuery = Filters.subQuery("SELECT dept_id, loc_id FROM valid_assignments");
        InSubQuery condition = new InSubQuery(propNames, subQuery);

        assertNotNull(condition);
        assertEquals(propNames, condition.propNames());
        assertEquals(Operator.IN, condition.operator());
        assertEquals(subQuery, condition.subQuery());
    }

    @Test
    void testConstructor_MultiplePropertiesRejectsInvalidElements() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users");
        assertThrows(IllegalArgumentException.class, () -> new InSubQuery("   ", subQuery));
        assertThrows(IllegalArgumentException.class, () -> new InSubQuery(Arrays.asList("dept_id", null), subQuery));
        assertThrows(IllegalArgumentException.class, () -> new InSubQuery(Arrays.asList("dept_id", ""), subQuery));
        assertThrows(IllegalArgumentException.class, () -> new InSubQuery(Arrays.asList("dept_id", "   "), subQuery));
    }

    @Test
    void testMultiplePropNamesAreDefensivelyCopiedAndUnmodifiable() {
        List<String> propNames = new ArrayList<>(Arrays.asList("city", "state"));
        SubQuery subQuery = Filters.subQuery("SELECT city, state FROM locations");
        InSubQuery condition = new InSubQuery(propNames, subQuery);

        propNames.add("country");

        assertEquals(Arrays.asList("city", "state"), condition.propNames().stream().toList());
        assertThrows(UnsupportedOperationException.class, () -> condition.propNames().add("zip"));
    }

    @Test
    void testGetPropNames() {
        List<String> propNames = Arrays.asList("city", "state");
        SubQuery subQuery = Filters.subQuery("SELECT city, state FROM locations");
        InSubQuery condition = new InSubQuery(propNames, subQuery);

        assertEquals(propNames, condition.propNames());
    }

    @Test
    void testGetPropNames_SingleProperty() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users WHERE active = true");
        InSubQuery condition = new InSubQuery("user_id", subQuery);

        assertEquals(1, condition.propNames().size());
        assertEquals("user_id", condition.propNames().iterator().next());
    }

    @Test
    void testGetSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users WHERE status = 'active'");
        InSubQuery condition = new InSubQuery("user_id", subQuery);

        SubQuery result = condition.subQuery();
        assertNotNull(result);
        assertEquals(subQuery, result);
    }

    @Test
    void testParameters() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users");
        InSubQuery condition = new InSubQuery("user_id", subQuery);

        List<Object> params = condition.parameters();
        assertNotNull(params);
        assertTrue(params.isEmpty());
    }

    @Test
    void testParameters_WithSubQueryParams() {
        Equal statusCondition = new Equal("status", "active");
        SubQuery subQuery = Filters.subQuery("users", Arrays.asList("id"), statusCondition);
        InSubQuery condition = new InSubQuery("user_id", subQuery);

        assertEquals(List.of("active"), condition.parameters());
    }

    @Test
    void testParametersWithMultipleValues() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM products WHERE price BETWEEN ? AND ?", Arrays.asList(10, 20));
        InSubQuery condition = new InSubQuery("product_id", subQuery);

        assertEquals(Arrays.asList(10, 20), condition.parameters());
    }

    @Test
    void testHashCode() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM table");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM table");
        SubQuery subQuery3 = Filters.subQuery("SELECT id FROM other");

        InSubQuery condition1 = new InSubQuery("field", subQuery1);
        InSubQuery condition2 = new InSubQuery("field", subQuery2);
        InSubQuery condition3 = new InSubQuery("other", subQuery1);
        InSubQuery condition4 = new InSubQuery("field", subQuery3);

        assertEquals(condition1.hashCode(), condition2.hashCode());
        assertNotEquals(condition1.hashCode(), condition3.hashCode());
        assertNotEquals(condition1.hashCode(), condition4.hashCode());
    }

    @Test
    void testEquals() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM table");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM table");
        SubQuery subQuery3 = Filters.subQuery("SELECT id FROM other");

        InSubQuery condition1 = new InSubQuery("field", subQuery1);
        InSubQuery condition2 = new InSubQuery("field", subQuery2);
        InSubQuery condition3 = new InSubQuery("other", subQuery1);
        InSubQuery condition4 = new InSubQuery("field", subQuery3);

        assertEquals(condition1, condition1);
        assertEquals(condition1, condition2);
        assertNotEquals(condition1, condition3);
        assertNotEquals(condition1, condition4);
        assertNotEquals(condition1, null);
        assertNotEquals(null, condition1);
        assertNotEquals(condition1, "string");
    }

    @Test
    void testToString() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users WHERE active = true");
        InSubQuery condition = new InSubQuery("user_id", subQuery);

        assertEquals("user_id IN (SELECT id FROM users WHERE active = true)", condition.toString());
    }

    @Test
    void testToStringWithMultiplePropNames() {
        List<String> propNames = Arrays.asList("city", "state");
        SubQuery subQuery = Filters.subQuery("SELECT city, state FROM allowed_locations");
        InSubQuery condition = new InSubQuery(propNames, subQuery);

        assertEquals("(city, state) IN (SELECT city, state FROM allowed_locations)", condition.toString());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toSqlCases")
    void testToSql(final String description, final InSubQuery condition, final NamingPolicy namingPolicy, final String expectedSql) {
        assertEquals(expectedSql, condition.toSql(namingPolicy));
    }

    // An expression property name was converted as one identifier ("lower(first_name)"); only its identifiers are
    // converted now, in the single- and the multi-column form, while identifier names render as before.
    @Test
    void testExpressionPropNameConvertsOnlyItsIdentifiers() {
        final SubQuery subQuery = Filters.subQuery("SELECT x FROM t");

        assertEquals("LOWER(first_name) IN (SELECT x FROM t)", Filters.in("LOWER(firstName)", subQuery).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("#temp.first_name IN (SELECT x FROM t)", Filters.in("#temp.firstName", subQuery).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("(LOWER(first_name), last_name) IN (SELECT x, y FROM t)",
                Filters.in(List.of("LOWER(firstName)", "lastName"), Filters.subQuery("SELECT x, y FROM t")).toSql(NamingPolicy.SNAKE_CASE));
    }

    @Test
    void testNot() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM premium_users");
        InSubQuery condition = new InSubQuery("userId", subQuery);
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM active_users");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM premium_users");
        InSubQuery cond1 = new InSubQuery("userId", subQuery1);
        InSubQuery cond2 = new InSubQuery("userId", subQuery2);
        And result = cond1.and(cond2);
        assertNotNull(result);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM active_users");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM pending_users");
        InSubQuery cond1 = new InSubQuery("userId", subQuery1);
        InSubQuery cond2 = new InSubQuery("userId", subQuery2);
        Or result = cond1.or(cond2);
        assertNotNull(result);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(
                Arguments.of("Single property NO_CHANGE", new InSubQuery("user_id", Filters.subQuery("SELECT id FROM users WHERE active = true")),
                        NamingPolicy.NO_CHANGE, "user_id IN (SELECT id FROM users WHERE active = true)"),
                Arguments.of("Multiple properties NO_CHANGE",
                        new InSubQuery(Arrays.asList("dept_id", "loc_id"), Filters.subQuery("SELECT department_id, location_id FROM assignments")),
                        NamingPolicy.NO_CHANGE, "(dept_id, loc_id) IN (SELECT department_id, location_id FROM assignments)"),
                Arguments.of("CamelCase SNAKE_CASE", new InSubQuery("userId", Filters.subQuery("SELECT id FROM users")), NamingPolicy.SNAKE_CASE,
                        "user_id IN (SELECT id FROM users)"),
                Arguments.of("CamelCase SCREAMING_SNAKE_CASE", new InSubQuery("userId", Filters.subQuery("SELECT id FROM table")),
                        NamingPolicy.SCREAMING_SNAKE_CASE, "USER_ID IN (SELECT id FROM table)"));
    }
}
