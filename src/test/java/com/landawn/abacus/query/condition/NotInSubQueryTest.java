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

public class NotInSubQueryTest extends TestBase {

    @Test
    void testConstructor_NullSubQuery() {
        assertThrows(IllegalArgumentException.class, () -> new NotInSubQuery("id", null));
    }

    @Test
    void testConstructor_RejectsArityMismatch() {
        SubQuery twoColumns = Filters.subQuery("users", Arrays.asList("id", "name"), (Condition) null);
        assertThrows(IllegalArgumentException.class, () -> new NotInSubQuery("userId", twoColumns));

        SubQuery oneColumn = Filters.subQuery("users", Arrays.asList("id"), (Condition) null);
        assertThrows(IllegalArgumentException.class, () -> new NotInSubQuery(Arrays.asList("firstName", "lastName"), oneColumn));
    }

    @Test
    void testConstructor_SingleProperty() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM inactive_users");
        NotInSubQuery condition = new NotInSubQuery("userId", subQuery);

        assertEquals("userId", condition.propNames().iterator().next());
        assertEquals(1, condition.propNames().size());
        assertEquals(subQuery, condition.subQuery());
        assertEquals(Operator.NOT_IN, condition.operator());
    }

    @Test
    void testFactoryWithSingleProperty() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users");
        NotInSubQuery condition = Filters.notIn("userId", subQuery);

        assertEquals("userId", condition.propNames().iterator().next());
        assertEquals(1, condition.propNames().size());
        assertEquals(subQuery, condition.subQuery());
        assertEquals(Operator.NOT_IN, condition.operator());
    }

    @Test
    void testFactoryWithSinglePropertyNullSubQuery() {
        assertThrows(IllegalArgumentException.class, () -> Filters.notIn("userId", (SubQuery) null));
    }

    @Test
    void testConstructor_EmptyPropNames() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users");
        assertThrows(IllegalArgumentException.class, () -> new NotInSubQuery(Arrays.asList(), subQuery));
    }

    @Test
    void testConstructor_NullPropNames() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users");
        assertThrows(IllegalArgumentException.class, () -> new NotInSubQuery((Collection<String>) null, subQuery));
    }

    @Test
    void testConstructor_MultipleProperties() {
        List<String> props = Arrays.asList("firstName", "lastName");
        SubQuery subQuery = Filters.subQuery("SELECT fname, lname FROM blacklist");
        NotInSubQuery condition = new NotInSubQuery(props, subQuery);

        assertEquals(props, condition.propNames());
        assertEquals(subQuery, condition.subQuery());
        assertEquals(Operator.NOT_IN, condition.operator());
    }

    @Test
    void testConstructor_MultiplePropertiesRejectsInvalidElements() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users");
        assertThrows(IllegalArgumentException.class, () -> new NotInSubQuery("   ", subQuery));
        assertThrows(IllegalArgumentException.class, () -> new NotInSubQuery(Arrays.asList("firstName", null), subQuery));
        assertThrows(IllegalArgumentException.class, () -> new NotInSubQuery(Arrays.asList("firstName", ""), subQuery));
        assertThrows(IllegalArgumentException.class, () -> new NotInSubQuery(Arrays.asList("firstName", "   "), subQuery));
    }

    @Test
    void testFactoryWithEmptyPropNames() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users");

        assertThrows(IllegalArgumentException.class, () -> Filters.notIn(Arrays.asList(), subQuery));
    }

    @Test
    void testFactoryWithMultipleProperties() {
        List<String> propNames = Arrays.asList("firstName", "lastName");
        SubQuery subQuery = Filters.subQuery("SELECT fname, lname FROM blacklist");
        NotInSubQuery condition = Filters.notIn(propNames, subQuery);

        assertEquals(propNames, condition.propNames());
        assertEquals(subQuery, condition.subQuery());
    }

    @Test
    void testFactoryWithMultiplePropertiesDefensiveCopy() {
        List<String> propNames = new ArrayList<>(Arrays.asList("firstName", "lastName"));
        SubQuery subQuery = Filters.subQuery("SELECT fname, lname FROM blacklist");
        NotInSubQuery condition = Filters.notIn(propNames, subQuery);

        propNames.add("middleName");

        assertEquals(Arrays.asList("firstName", "lastName"), condition.propNames().stream().toList());
    }

    @Test
    void testFactoryWithMultiplePropertiesNullSubQuery() {
        List<String> propNames = Arrays.asList("firstName", "lastName");

        assertThrows(IllegalArgumentException.class, () -> Filters.notIn(propNames, (SubQuery) null));
    }

    @Test
    void testFactoryWithMultiplePropertiesRejectsInvalidElements() {
        SubQuery subQuery = Filters.subQuery("SELECT fname, lname FROM blacklist");

        assertThrows(IllegalArgumentException.class, () -> Filters.notIn("   ", subQuery));
        assertThrows(IllegalArgumentException.class, () -> Filters.notIn(Arrays.asList("firstName", null), subQuery));
        assertThrows(IllegalArgumentException.class, () -> Filters.notIn(Arrays.asList("firstName", ""), subQuery));
        assertThrows(IllegalArgumentException.class, () -> Filters.notIn(Arrays.asList("firstName", "   "), subQuery));
    }

    @Test
    void testGetPropNames_MultipleProperties() {
        List<String> props = Arrays.asList("country", "city");
        SubQuery subQuery = Filters.subQuery("SELECT country, city FROM restricted_locations");
        NotInSubQuery condition = new NotInSubQuery(props, subQuery);

        assertEquals(props, condition.propNames());
    }

    @Test
    void testGetPropNames_SingleProperty() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM deleted_items");
        NotInSubQuery condition = new NotInSubQuery("itemId", subQuery);

        assertEquals(1, condition.propNames().size());
        assertEquals("itemId", condition.propNames().iterator().next());
    }

    @Test
    void testGetPropNames_Unmodifiable() {
        List<String> props = Arrays.asList("country", "city");
        SubQuery subQuery = Filters.subQuery("SELECT country, city FROM restricted_locations");
        NotInSubQuery condition = new NotInSubQuery(props, subQuery);

        assertThrows(UnsupportedOperationException.class, () -> condition.propNames().add("zip"));
    }

    @Test
    void testGetSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM inactive_users");
        NotInSubQuery condition = new NotInSubQuery("userId", subQuery);

        SubQuery result = condition.subQuery();
        assertNotNull(result);
        assertEquals(subQuery, result);
    }

    @Test
    void testParameters() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM users");
        NotInSubQuery condition = new NotInSubQuery("userId", subQuery);

        List<Object> params = condition.parameters();
        assertNotNull(params);
        assertTrue(params.isEmpty());
    }

    @Test
    void testHashCode_SingleProperty() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM users");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM orders");
        NotInSubQuery condition1 = Filters.notIn("userId", subQuery1);
        NotInSubQuery condition2 = new NotInSubQuery("userId", subQuery1);
        NotInSubQuery condition3 = new NotInSubQuery("customerId", subQuery1);
        NotInSubQuery condition4 = new NotInSubQuery("userId", subQuery2);

        assertEquals(condition1.hashCode(), condition2.hashCode());
        assertNotEquals(condition1.hashCode(), condition3.hashCode());
        assertNotEquals(condition1.hashCode(), condition4.hashCode());
    }

    @Test
    void testHashCode_MultipleProperties() {
        List<String> propNames = Arrays.asList("firstName", "lastName");
        SubQuery subQuery = Filters.subQuery("SELECT fname, lname FROM blacklist");
        NotInSubQuery condition1 = Filters.notIn(propNames, subQuery);
        NotInSubQuery condition2 = Filters.notIn(propNames, subQuery);

        assertEquals(condition1.hashCode(), condition2.hashCode());
    }

    @Test
    void testEquals_SingleProperty() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM users");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM users");
        SubQuery subQuery3 = Filters.subQuery("SELECT id FROM orders");

        NotInSubQuery condition1 = Filters.notIn("userId", subQuery1);
        NotInSubQuery condition2 = new NotInSubQuery("userId", subQuery2);
        NotInSubQuery condition3 = Filters.notIn("customerId", subQuery1);
        NotInSubQuery condition4 = Filters.notIn("userId", subQuery3);

        assertEquals(condition1, condition1);
        assertEquals(condition1, condition2);
        assertNotEquals(condition1, condition3);
        assertNotEquals(condition1, condition4);
        assertNotEquals(condition1, null);
        assertNotEquals(null, condition1);
        assertNotEquals(condition1, "not a NotInSubQuery");
    }

    @Test
    void testEquals_MultipleProperties() {
        List<String> propNames1 = Arrays.asList("firstName", "lastName");
        List<String> propNames2 = Arrays.asList("firstName", "lastName");
        List<String> propNames3 = Arrays.asList("firstName", "middleName");
        SubQuery subQuery = Filters.subQuery("SELECT fname, lname FROM blacklist");

        NotInSubQuery condition1 = Filters.notIn(propNames1, subQuery);
        NotInSubQuery condition2 = Filters.notIn(propNames2, subQuery);
        NotInSubQuery condition3 = Filters.notIn(propNames3, subQuery);

        assertEquals(condition1, condition2);
        assertNotEquals(condition1, condition3);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toSqlCases")
    void testToSql(final String description, final NotInSubQuery condition, final NamingPolicy namingPolicy, final String expectedSql) {
        assertEquals(expectedSql, condition.toSql(namingPolicy));
    }

    @Test
    void testNot() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM deleted_users");
        NotInSubQuery condition = new NotInSubQuery("userId", subQuery);
        Not result = condition.not();
        assertNotNull(result);
        assertEquals(Operator.NOT, result.operator());
    }

    @Test
    void testAnd() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM deleted_users");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM suspended_users");
        NotInSubQuery cond1 = new NotInSubQuery("userId", subQuery1);
        NotInSubQuery cond2 = new NotInSubQuery("userId", subQuery2);
        And result = cond1.and(cond2);
        assertNotNull(result);
        assertEquals(2, result.conditions().size());
    }

    @Test
    void testOr() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM deleted_users");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM archived_users");
        NotInSubQuery cond1 = new NotInSubQuery("userId", subQuery1);
        NotInSubQuery cond2 = new NotInSubQuery("userId", subQuery2);
        Or result = cond1.or(cond2);
        assertNotNull(result);
        assertEquals(2, result.conditions().size());
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(
                Arguments.of("Single property NO_CHANGE", new NotInSubQuery("userId", Filters.subQuery("SELECT id FROM inactive_users")),
                        NamingPolicy.NO_CHANGE, "userId NOT IN (SELECT id FROM inactive_users)"),
                Arguments.of("Multiple properties NO_CHANGE",
                        new NotInSubQuery(Arrays.asList("firstName", "lastName"), Filters.subQuery("SELECT fname, lname FROM blacklist")),
                        NamingPolicy.NO_CHANGE, "(firstName, lastName) NOT IN (SELECT fname, lname FROM blacklist)"),
                Arguments.of("Single property CAMEL_CASE via factory", Filters.notIn("userId", Filters.subQuery("SELECT id FROM inactive_users")),
                        NamingPolicy.CAMEL_CASE, "userId NOT IN (SELECT id FROM inactive_users)"),
                Arguments.of("Multiple properties CAMEL_CASE via factory",
                        Filters.notIn(Arrays.asList("firstName", "lastName"), Filters.subQuery("SELECT fname, lname FROM blacklist")), NamingPolicy.CAMEL_CASE,
                        "(firstName, lastName) NOT IN (SELECT fname, lname FROM blacklist)"),
                Arguments.of("SCREAMING_SNAKE_CASE via factory", Filters.notIn("user_id", Filters.subQuery("SELECT id FROM users")),
                        NamingPolicy.SCREAMING_SNAKE_CASE, "USER_ID NOT IN (SELECT id FROM users)"));
    }
}
