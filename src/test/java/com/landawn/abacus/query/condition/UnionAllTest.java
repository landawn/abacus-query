package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

public class UnionAllTest extends TestBase {

    @Test
    void testConstructor() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM table1");
        UnionAll unionAll = new UnionAll(subQuery);
        assertNotNull(unionAll);
        assertEquals(Operator.UNION_ALL, unionAll.operator());
        assertEquals(subQuery, unionAll.condition());
    }

    @Test
    void testFactoryWithSubQuery() {
        SubQuery subQuery = Filters.subQuery("SELECT * FROM archived_transactions WHERE year = 2024");
        UnionAll unionAll = Filters.unionAll(subQuery);

        assertNotNull(unionAll);
        assertEquals(Operator.UNION_ALL, unionAll.operator());
        assertNotEquals(Operator.UNION, unionAll.operator());
        assertEquals(subQuery, unionAll.condition());
    }

    @Test
    void testGetCondition() {
        SubQuery subQuery = Filters.subQuery("SELECT * FROM orders");
        UnionAll unionAll = new UnionAll(subQuery);
        SubQuery retrieved = (SubQuery) unionAll.condition();
        assertNotNull(retrieved);
        assertEquals(subQuery, retrieved);
    }

    @Test
    void testSubQueryAccessor() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM table1");
        UnionAll unionAll = new UnionAll(subQuery);
        assertSame(subQuery, unionAll.subQuery());
    }

    @Test
    void testSubQueryAccessor_DefaultConstructor_ReturnsNull() {
        // Uninitialized (Kryo) instance: subQuery() must return null without a ClassCastException.
        UnionAll unionAll = new UnionAll();
        assertNull(unionAll.subQuery());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterCases")
    void testParameters(final String description, final UnionAll unionAll, final List<Object> expectedParameters) {
        List<Object> params = unionAll.parameters();
        assertNotNull(params);
        assertEquals(expectedParameters, params);
    }

    @Test
    void testToString() {
        SubQuery subQuery = Filters.subQuery("SELECT id FROM transactions");
        UnionAll unionAll = new UnionAll(subQuery);

        assertTrue(unionAll.toSql(NamingPolicy.NO_CHANGE).contains("UNION"));
        assertTrue(unionAll.toString().contains("UNION"));
    }

    @Test
    void testHashCode() {
        SubQuery subQuery1 = Filters.subQuery("SELECT id FROM table1");
        SubQuery subQuery2 = Filters.subQuery("SELECT id FROM table1");
        UnionAll unionAll1 = new UnionAll(subQuery1);
        UnionAll unionAll2 = new UnionAll(subQuery2);
        assertEquals(unionAll1.hashCode(), unionAll2.hashCode());
    }

    @Test
    void testEquals() {
        SubQuery subQuery1 = Filters.subQuery("SELECT * FROM table1");
        SubQuery subQuery2 = Filters.subQuery("SELECT * FROM table1");
        SubQuery subQuery3 = Filters.subQuery("SELECT * FROM table2");

        UnionAll unionAll1 = Filters.unionAll(subQuery1);
        UnionAll unionAll2 = Filters.unionAll(subQuery2);
        UnionAll unionAll3 = Filters.unionAll(subQuery3);

        assertEquals(unionAll1, unionAll1);
        assertEquals(unionAll1, unionAll2);
        assertNotEquals(unionAll1, unionAll3);
        assertNotEquals(unionAll1, new Union(subQuery1));
        assertNotEquals(unionAll1, null);
        assertNotEquals(null, unionAll1);
        assertNotEquals(unionAll1, "not a UnionAll");
    }

    private static Stream<Arguments> parameterCases() {
        return Stream
                .of(Arguments.of("Raw SQL via factory has empty parameters", Filters.unionAll(Filters.subQuery("SELECT * FROM backup_data")), List.of()),
                        Arguments.of("Single condition via constructor", new UnionAll(Filters.subQuery("customers", List.of("*"), new Equal("region", "EAST"))),
                                List.of("EAST")),
                        Arguments.of("Single condition via factory", Filters
                                .unionAll(Filters.subQuery("orders", Arrays.asList("*"), Filters.eq("region", "WEST"))), List.of("WEST")),
                        Arguments.of("Complex AND subquery via factory", Filters.unionAll(Filters.subQuery("orders",
                                Arrays.asList("id", "customer_id", "total"), Filters.and(Filters.eq("region", "WEST"), Filters.gt("date", "2024-01-01")))),
                                List.of("WEST", "2024-01-01")));
    }
}
