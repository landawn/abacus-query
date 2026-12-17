package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SortDirection;
import com.landawn.abacus.util.NamingPolicy;

/**
 * Comprehensive test class for {@link GroupBy}.
 */
public class GroupByTest extends TestBase {

    @Test
    void testAmbiguousHashCommentCannotEraseAGroupingKey() {
        assertThrows(IllegalArgumentException.class, () -> Filters.groupBy("#tmp ## x", "b").toString());
        assertThrows(IllegalArgumentException.class, () -> Filters.groupBy("a", "#tmp ## x", "b").toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("GROUP BY coalesce(a, '#,,'), b", Filters.groupBy("coalesce(a, '#,,')", "b").toString());
    }

    @Test
    void testCommentOnlyPropertyNameRejected() {
        // A comment-only name would be stripped at render time, leaving "GROUP BY ASC" / "GROUP BY , name".
        assertThrows(IllegalArgumentException.class, () -> new GroupBy("/* x */", SortDirection.ASC));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy("/* x */", "name"));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy("name", "-- x"));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy(Arrays.asList("/* x */", "name")));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy(Arrays.asList("name", "/* x */"), SortDirection.DESC));

        final Map<String, SortDirection> groupings = new LinkedHashMap<>();
        groupings.put("name", SortDirection.ASC);
        groupings.put("-- x", SortDirection.DESC);
        assertThrows(IllegalArgumentException.class, () -> new GroupBy(groupings));

        assertThrows(IllegalArgumentException.class, () -> Filters.groupBy("/* x */", SortDirection.ASC));
        assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy("name", SortDirection.ASC, "/* x */", SortDirection.DESC));
    }

    @Test
    void testConstructorRejectsBlankPropertyNames() {
        Map<String, SortDirection> orders = new LinkedHashMap<>();
        orders.put("   ", SortDirection.ASC);

        assertThrows(IllegalArgumentException.class, () -> new GroupBy("   "));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy("   ", SortDirection.ASC));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy(Arrays.asList("department", "   "), SortDirection.ASC));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy(orders));
    }

    @Test
    void testConstructorWithCollectionAndDirection() {
        List<String> props = Arrays.asList("region", "category");
        GroupBy groupBy = new GroupBy(props, SortDirection.DESC);
        String result = groupBy.toString();

        assertEquals("GROUP BY region DESC, category DESC", result);
        assertEquals(List.of(), groupBy.parameters());
    }

    @Test
    void testConstructorWithCollectionOfOne() {
        List<String> props = Arrays.asList("singleCol");
        GroupBy groupBy = new GroupBy(props, SortDirection.DESC);

        assertTrue(groupBy.toString().contains("singleCol"));
    }

    @Test
    void testConstructorWithCondition() {
        GroupBy groupBy = new GroupBy(Filters.expr("department"));

        assertNotNull(groupBy);
        assertEquals(Operator.GROUP_BY, groupBy.operator());
    }

    @Test
    void testConstructorWithEmptyMap() {
        Map<String, SortDirection> orders = new LinkedHashMap<>();
        assertThrows(IllegalArgumentException.class, () -> {
            new GroupBy(orders);
        });
    }

    @Test
    void testConstructorWithMap() {
        Map<String, SortDirection> orders = new LinkedHashMap<>();
        orders.put("department", SortDirection.ASC);
        orders.put("salary", SortDirection.DESC);

        GroupBy groupBy = new GroupBy(orders);
        String result = groupBy.toString();

        assertTrue(result.contains("department"));
        assertTrue(result.contains("salary"));
        assertTrue(result.contains("ASC"));
        assertTrue(result.contains("DESC"));
    }

    @Test
    void testConstructorWithMultipleProperties() {
        GroupBy groupBy = new GroupBy("department", "location", "year");
        String result = groupBy.toString();

        assertTrue(result.contains("department"));
        assertTrue(result.contains("location"));
        assertTrue(result.contains("year"));
    }

    @Test
    void testConstructorWithPropertyAndAscDirection() {
        GroupBy groupBy = new GroupBy("name", SortDirection.ASC);
        String result = groupBy.toString();

        assertEquals("GROUP BY name ASC", result);
        assertEquals(List.of(), groupBy.parameters());
    }

    @Test
    void testConstructorWithPropertyAndDirection() {
        GroupBy groupBy = new GroupBy("salary", SortDirection.DESC);
        String result = groupBy.toString();

        assertEquals("GROUP BY salary DESC", result);
        assertEquals(List.of(), groupBy.parameters());
    }

    @Test
    void testConstructorWithPropNameAndDirection() {
        GroupBy groupBy = new GroupBy("sales_amount", SortDirection.DESC);

        String result = groupBy.toString();

        assertEquals("GROUP BY sales_amount DESC", result);
        assertEquals(List.of(), groupBy.parameters());
    }

    @Test
    void testConstructorWithSingleProperty() {
        GroupBy groupBy = new GroupBy("department");

        assertEquals("GROUP BY department", groupBy.toString());
        assertEquals(List.of(), groupBy.parameters());
    }

    @Test
    void testConstructorWithSinglePropName() {
        GroupBy groupBy = new GroupBy("category");

        String result = groupBy.toString();

        assertEquals("GROUP BY category", result);
        assertEquals(List.of(), groupBy.parameters());
    }

    @Test
    void testConstructorWithVarArgs() {
        GroupBy groupBy = new GroupBy("department", "location");

        assertNotNull(groupBy);
        assertEquals(Operator.GROUP_BY, groupBy.operator());
        String result = groupBy.toString();
        assertTrue(result.contains("department"));
        assertTrue(result.contains("location"));
    }

    @Test
    void testEmptyParameterList() {
        List<String> props = Arrays.asList("col1", "col2", "col3");
        GroupBy groupBy = new GroupBy(props, SortDirection.ASC);

        // GroupBy should not have parameters
        assertEquals(0, groupBy.parameters().size());
    }

    @Test
    void testEmptyPropNames() {
        assertThrows(IllegalArgumentException.class, () -> new GroupBy(new String[0]));
    }

    @Test
    void testEquals() {
        GroupBy groupBy1 = new GroupBy("department");
        GroupBy groupBy2 = new GroupBy("department");
        GroupBy groupBy3 = new GroupBy("location");

        assertEquals(groupBy1, groupBy2);
        assertNotEquals(groupBy1, groupBy3);
    }

    @Test
    void testEquals_DifferentClass() {
        GroupBy groupBy = new GroupBy("column");
        OrderBy orderBy = new OrderBy("column");
        assertNotEquals(groupBy, orderBy);
    }

    @Test
    void testEqualsWithDirection() {
        GroupBy groupBy1 = new GroupBy("salary", SortDirection.DESC);
        GroupBy groupBy2 = new GroupBy("salary", SortDirection.DESC);
        GroupBy groupBy3 = new GroupBy("salary", SortDirection.ASC);

        assertEquals(groupBy1, groupBy2);
        assertNotEquals(groupBy1, groupBy3);
    }

    @Test
    void testGetCondition() {
        SqlExpression condition = Filters.expr("department, location");
        GroupBy groupBy = new GroupBy(condition);

        Condition retrieved = groupBy.condition();
        assertEquals(condition, retrieved);
    }

    @Test
    void testGroupingKeyBlockCommentLeftOpenUnderAnyLexicalReadingIsRejected() {
        // Regression: a "/*" after a "--" comment ended by a lone '\r', or past a quote inside a "#" comment or a [..]
        // identifier, was not seen as an unclosed comment, so the renderer silently dropped the later grouping keys.
        assertThrows(IllegalArgumentException.class, () -> new GroupBy(Arrays.asList("a -- c\r/* x", "b"), SortDirection.DESC));
        assertThrows(IllegalArgumentException.class, () -> Filters.groupBy(Arrays.asList("a -- c\r/* x", "b"), SortDirection.DESC));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy("dept # it's\n/* x", "team"));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy("[it's] /* x", SortDirection.ASC));

        final Map<String, SortDirection> groupings = new LinkedHashMap<>();
        groupings.put("a -- c\r/* x", SortDirection.DESC);
        groupings.put("b", SortDirection.ASC);
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new GroupBy(groupings));
        assertTrue(e.getMessage().contains("unterminated block comment"), e.getMessage());

        // A closed comment or a quoted "/*" keeps every key and direction.
        assertEquals("GROUP BY a DESC, b DESC", new GroupBy(Arrays.asList("a -- c\r/* x */", "b"), SortDirection.DESC).toString());
        assertEquals("GROUP BY \"a/*b\", c", new GroupBy("\"a/*b\"", "c").toString());
    }

    // Regression: PostgreSQL, SQL Server and H2 nest block comments, so "a /* x /* y */" is still open there.
    @Test
    void testGroupingKeyNestedBlockCommentLeftOpenIsRejected() {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new GroupBy("a /* x /* y */", "b"));
        assertTrue(e.getMessage().contains("unterminated block comment"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> new GroupBy(Arrays.asList("a", "b /* x /* y */"), SortDirection.DESC));
        assertThrows(IllegalArgumentException.class, () -> Filters.groupBy(Arrays.asList("a /* x /* y */"), SortDirection.ASC));
    }

    @Test
    void testHashCode() {
        GroupBy groupBy1 = new GroupBy("department");
        GroupBy groupBy2 = new GroupBy("department");

        assertEquals(groupBy1.hashCode(), groupBy2.hashCode());
    }

    @Test
    void testHashCodeConsistency() {
        GroupBy groupBy = new GroupBy("category", SortDirection.ASC);
        int hash1 = groupBy.hashCode();
        int hash2 = groupBy.hashCode();

        assertEquals(hash1, hash2);
    }

    @Test
    void testMapConstructor_nullOrEmptyMap_messageNamesGroupings() {
        // the message must name this constructor's parameter, not the OrderBy path's 'orders'
        IllegalArgumentException e1 = assertThrows(IllegalArgumentException.class, () -> new GroupBy((Map<String, SortDirection>) null));
        assertTrue(e1.getMessage().contains("groupings"), e1.getMessage());

        IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class, () -> new GroupBy(new LinkedHashMap<>()));
        assertTrue(e2.getMessage().contains("groupings"), e2.getMessage());

        Map<String, SortDirection> nullDirection = new LinkedHashMap<>();
        nullDirection.put("department", null);
        IllegalArgumentException e3 = assertThrows(IllegalArgumentException.class, () -> new GroupBy(nullDirection));
        assertTrue(e3.getMessage().contains("department"), e3.getMessage());

        Map<String, SortDirection> groupings = new LinkedHashMap<>();
        groupings.put("department", SortDirection.ASC);
        groupings.put("salary", SortDirection.DESC);
        assertEquals("GROUP BY department ASC, salary DESC", new GroupBy(groupings).toString());
    }

    @Test
    void testMultipleColumnsFormatting() {
        GroupBy groupBy = new GroupBy("col1", "col2", "col3", "col4");
        String result = groupBy.toString();

        // Should contain all columns
        assertTrue(result.contains("col1"));
        assertTrue(result.contains("col2"));
        assertTrue(result.contains("col3"));
        assertTrue(result.contains("col4"));
    }

    @Test
    void testMultiplePropNamesWithSortDirection() {
        GroupBy groupBy = new GroupBy(Arrays.asList("col1", "col2", "col3"), SortDirection.ASC);
        String result = groupBy.toString();

        assertEquals("GROUP BY col1 ASC, col2 ASC, col3 ASC", result);
        assertEquals(List.of(), groupBy.parameters());
    }

    @Test
    void testOperatorType() {
        GroupBy groupBy = new GroupBy("column");

        assertEquals(Operator.GROUP_BY, groupBy.operator());
        assertNotEquals(Operator.ORDER_BY, groupBy.operator());
    }

    @Test
    void testParameters() {
        GroupBy groupBy = new GroupBy("department");

        assertNotNull(groupBy.parameters());
        assertTrue(groupBy.parameters().isEmpty());
    }

    @Test
    void testPropertyNameWithCommentAndRealTokenAccepted() {
        // Comments are stripped at render time, but the real token keeps the entry well-formed.
        assertEquals("GROUP BY dept ASC", new GroupBy("dept /* d */", SortDirection.ASC).toString());
        // A #name (possible SQL Server temporary identifier) is not treated as comment-only by the constructor.
        assertNotNull(new GroupBy("#tmp", "dept"));
    }

    @Test
    void testSortDirectionPreservation() {
        Map<String, SortDirection> orders = new LinkedHashMap<>();
        orders.put("first", SortDirection.DESC);
        orders.put("second", SortDirection.ASC);
        orders.put("third", SortDirection.DESC);

        GroupBy groupBy = new GroupBy(orders);
        String result = groupBy.toString();

        assertEquals("GROUP BY first DESC, second ASC, third DESC", result);
        assertEquals(List.of(), groupBy.parameters());
    }

    @Test
    void testToString() {
        GroupBy groupBy = new GroupBy("status");
        String result = groupBy.toString();

        assertEquals("GROUP BY status", result);
        assertEquals(List.of(), groupBy.parameters());
    }

    @Test
    void testToString_NoArgs() {
        GroupBy groupBy = new GroupBy("category", "region");
        String result = groupBy.toString();

        assertEquals("GROUP BY category, region", result);
        assertEquals(List.of(), groupBy.parameters());
    }

    @Test
    void testToStringWithNamingPolicy() {
        GroupBy groupBy = new GroupBy("productCategory");
        String result = groupBy.toSql(NamingPolicy.SNAKE_CASE);

        assertEquals("GROUP BY product_category", result);
        assertEquals(List.of(), groupBy.parameters());
    }

    @Test
    void testWithExpression() {
        GroupBy groupBy = new GroupBy(Filters.expr("YEAR(order_date)"));
        String result = groupBy.toString();

        assertNotNull(result);
        assertTrue(result.contains("YEAR") || result.length() > 0);
    }

    @Test
    void testWithSingleElementCollection() {
        List<String> props = Arrays.asList("singleColumn");
        GroupBy groupBy = new GroupBy(props, SortDirection.ASC);

        String result = groupBy.toString();
        assertTrue(result.contains("singleColumn"));
        assertTrue(result.contains("ASC"));
    }

    @Test
    void testWithThreeProperties() {
        Map<String, SortDirection> orders = new LinkedHashMap<>();
        orders.put("year", SortDirection.DESC);
        orders.put("month", SortDirection.DESC);
        orders.put("day", SortDirection.ASC);

        GroupBy groupBy = new GroupBy(orders);
        String result = groupBy.toString();

        assertTrue(result.contains("year"));
        assertTrue(result.contains("month"));
        assertTrue(result.contains("day"));

        final Map<String, SortDirection> emptyOnIterate = new java.util.AbstractMap<>() {
            @Override
            public int size() {
                return 1;
            }

            @Override
            public boolean isEmpty() {
                return false;
            }

            @Override
            public java.util.Set<Entry<String, SortDirection>> entrySet() {
                return java.util.Collections.emptySet();
            }
        };
        assertEquals("groupings must not be empty", assertThrows(IllegalArgumentException.class, () -> new GroupBy(emptyOnIterate)).getMessage());
    }

    // R22-1: a keyword-named grouping column is accepted in every position, like the query builders accept it.
    @Test
    public void testKeywordNamedGroupingColumnAcceptedInAnyPosition() {
        assertEquals("GROUP BY minus, b", new GroupBy("minus", "b").toString());
        assertEquals("GROUP BY limit DESC", new GroupBy("limit", SortDirection.DESC).toString());
        final Map<String, SortDirection> groupings = new LinkedHashMap<>();
        groupings.put("offset", SortDirection.ASC);
        assertEquals("GROUP BY offset ASC", new GroupBy(groupings).toString());
        assertEquals("GROUP BY where", Filters.groupBy("where").toString());
    }

    @Test
    void testOfTwoAndThreePairOverloads() {
        // 2-pair overload: normal rendering, naming policy, equality with Map constructor.
        final GroupBy twoPairs = GroupBy.of("firstName", SortDirection.ASC, "lastName", SortDirection.DESC);
        assertEquals(Operator.GROUP_BY, twoPairs.operator());
        assertTrue(twoPairs.parameters().isEmpty());
        assertEquals("GROUP BY firstName ASC, lastName DESC", twoPairs.toSql(NamingPolicy.NO_CHANGE));
        assertEquals("GROUP BY first_name ASC, last_name DESC", twoPairs.toSql(NamingPolicy.SNAKE_CASE));

        final Map<String, SortDirection> twoMap = new LinkedHashMap<>();
        twoMap.put("firstName", SortDirection.ASC);
        twoMap.put("lastName", SortDirection.DESC);
        final GroupBy fromTwoMap = new GroupBy(twoMap);
        assertEquals(fromTwoMap, twoPairs);
        assertEquals(fromTwoMap.hashCode(), twoPairs.hashCode());

        // 2-pair trailing "--" comments terminate before the direction so later tokens are preserved.
        final GroupBy twoCommented = GroupBy.of("firstName -- primary", SortDirection.ASC, "lastName -- secondary", SortDirection.DESC);
        assertEquals("firstName -- primary\n ASC, lastName -- secondary\n DESC", ((SqlExpression) twoCommented.condition()).literal());
        assertEquals("GROUP BY firstName ASC, lastName DESC", twoCommented.toSql(NamingPolicy.NO_CHANGE));
        assertEquals("GROUP BY first_name ASC, last_name DESC", twoCommented.toSql(NamingPolicy.SNAKE_CASE));

        // 2-pair duplicate property names and invalid inputs.
        final IllegalArgumentException dup2 = assertThrows(IllegalArgumentException.class,
                () -> GroupBy.of("dept", SortDirection.ASC, "dept", SortDirection.DESC));
        assertEquals("Duplicate property name: dept", dup2.getMessage());
        final IllegalArgumentException nullDir2First = assertThrows(IllegalArgumentException.class, () -> GroupBy.of("dept", null, "", SortDirection.ASC));
        assertEquals("SortDirection for 'dept' must not be null", nullDir2First.getMessage());
        final IllegalArgumentException nullDir2Second = assertThrows(IllegalArgumentException.class, () -> GroupBy.of("dept", SortDirection.ASC, "team", null));
        assertEquals("SortDirection for 'team' must not be null", nullDir2Second.getMessage());
        assertThrows(IllegalArgumentException.class, () -> GroupBy.of(" ", SortDirection.ASC, "team", SortDirection.DESC));
        assertThrows(IllegalArgumentException.class, () -> GroupBy.of("dept", SortDirection.ASC, "team /* open", SortDirection.DESC));

        // 3-pair overload: normal rendering, naming policy, equality with Map constructor.
        final GroupBy threePairs = GroupBy.of("countryCode", SortDirection.ASC, "stateName", SortDirection.DESC, "cityName", SortDirection.ASC);
        assertEquals(Operator.GROUP_BY, threePairs.operator());
        assertTrue(threePairs.parameters().isEmpty());
        assertEquals("GROUP BY countryCode ASC, stateName DESC, cityName ASC", threePairs.toSql(NamingPolicy.NO_CHANGE));
        assertEquals("GROUP BY country_code ASC, state_name DESC, city_name ASC", threePairs.toSql(NamingPolicy.SNAKE_CASE));

        final Map<String, SortDirection> threeMap = new LinkedHashMap<>();
        threeMap.put("countryCode", SortDirection.ASC);
        threeMap.put("stateName", SortDirection.DESC);
        threeMap.put("cityName", SortDirection.ASC);
        final GroupBy fromThreeMap = new GroupBy(threeMap);
        assertEquals(fromThreeMap, threePairs);
        assertEquals(fromThreeMap.hashCode(), threePairs.hashCode());

        // 3-pair trailing "--" comments terminate before each direction.
        final GroupBy threeCommented = GroupBy.of("firstName -- c1", SortDirection.ASC, "middleName -- c2", SortDirection.DESC, "lastName -- c3",
                SortDirection.ASC);
        assertEquals("firstName -- c1\n ASC, middleName -- c2\n DESC, lastName -- c3\n ASC", ((SqlExpression) threeCommented.condition()).literal());
        assertEquals("GROUP BY firstName ASC, middleName DESC, lastName ASC", threeCommented.toSql(NamingPolicy.NO_CHANGE));
        assertEquals("GROUP BY first_name ASC, middle_name DESC, last_name ASC", threeCommented.toSql(NamingPolicy.SNAKE_CASE));

        // 3-pair duplicate property names (all three pair combinations) and invalid inputs.
        assertEquals("Duplicate property name: a",
                assertThrows(IllegalArgumentException.class, () -> GroupBy.of("a", SortDirection.ASC, "a", SortDirection.DESC, "c", SortDirection.ASC))
                        .getMessage());
        assertEquals("Duplicate property name: a",
                assertThrows(IllegalArgumentException.class, () -> GroupBy.of("a", SortDirection.ASC, "b", SortDirection.DESC, "a", SortDirection.ASC))
                        .getMessage());
        assertEquals("Duplicate property name: b",
                assertThrows(IllegalArgumentException.class, () -> GroupBy.of("a", SortDirection.ASC, "b", SortDirection.DESC, "b", SortDirection.ASC))
                        .getMessage());
        assertEquals("SortDirection for 'c' must not be null",
                assertThrows(IllegalArgumentException.class, () -> GroupBy.of("a", SortDirection.ASC, "b", SortDirection.DESC, "c", null)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> GroupBy.of("a", SortDirection.ASC, "b", SortDirection.DESC, "c /* open", SortDirection.ASC));
    }

    @Test
    void testEveryOverloadRejectsDuplicatePropertyNames() {
        assertEquals("Duplicate property name: a", assertThrows(IllegalArgumentException.class, () -> new GroupBy("a", "b", "a")).getMessage());
        assertEquals("Duplicate property name: a", assertThrows(IllegalArgumentException.class, () -> new GroupBy(List.of("a", "a"))).getMessage());
        assertEquals("Duplicate property name: a",
                assertThrows(IllegalArgumentException.class, () -> new GroupBy(List.of("a", "a"), SortDirection.ASC)).getMessage());
        assertEquals("Duplicate property name: a",
                assertThrows(IllegalArgumentException.class, () -> GroupBy.of("a", SortDirection.ASC, "a", SortDirection.DESC)).getMessage());

        assertEquals("GROUP BY a, b", new GroupBy("a", "b").toSql(NamingPolicy.NO_CHANGE));
    }
}
