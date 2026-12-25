package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

/**
 * Comprehensive test class for {@link Having}.
 * Tests all public methods including construction, toString, equals, hashCode, and inherited methods.
 */
public class HavingTest extends TestBase {

    @Test
    void testConstructorWithCondition() {
        Equal condition = Filters.eq("COUNT(*)", 5);
        Having having = new Having(condition);

        assertNotNull(having);
        assertEquals(Operator.HAVING, having.operator());
        assertEquals(condition, having.condition());
    }

    @Test
    void testConstructorWithComplexCondition() {
        Condition innerCondition = Filters.and(Filters.gt("AVG(salary)", 50000), Filters.lt("COUNT(*)", 100));
        Having having = new Having(innerCondition);

        assertNotNull(having);
        assertEquals(Operator.HAVING, having.operator());
        assertEquals(innerCondition, having.condition());
    }

    @Test
    void testConstructorWithNullCondition() {
        assertThrows(IllegalArgumentException.class, () -> new Having(null));
    }

    @Test
    void testOperatorType() {
        Having having = new Having(Filters.gt("COUNT(*)", 0));

        assertEquals(Operator.HAVING, having.operator());
        assertNotEquals(Operator.WHERE, having.operator());
        assertNotEquals(Operator.GROUP_BY, having.operator());
    }

    @Test
    void testInheritedGetConditionMethod() {
        Equal condition = Filters.eq("COUNT(*)", 5);
        Having having = new Having(condition);

        assertEquals(condition, having.condition());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parameterCases")
    void testParameters(final String description, final Condition innerCondition, final List<Object> expectedParameters) {
        Having having = new Having(innerCondition);

        assertNotNull(having.parameters());
        assertEquals(expectedParameters, having.parameters());
    }

    @Test
    void testEmptyJunctionRendersBooleanIdentity() {
        // An initialized empty junction is a complete predicate, so HAVING accepts it and renders its identity.
        assertEquals("HAVING 1 = 0", new Having(Filters.or()).toString());
        assertEquals("HAVING 1 = 1", Filters.having(Filters.and()).toString());
        assertTrue(new Having(Filters.and()).parameters().isEmpty());

        assertThrows(IllegalArgumentException.class, () -> new Having(Filters.expr("  ")));
        assertThrows(IllegalArgumentException.class, () -> new Having(new Or()));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("toSqlCases")
    void testToSql(final String description, final Having having, final NamingPolicy namingPolicy, final String expectedSql) {
        assertEquals(expectedSql, having.toSql(namingPolicy));
    }

    @Test
    void testToString() {
        Having having = new Having(Filters.gt("COUNT(*)", 10));

        assertEquals("HAVING COUNT(*) > 10", having.toString());
    }

    @Test
    void testHashCode() {
        Having having1 = new Having(Filters.gt("COUNT(*)", 5));
        Having having2 = new Having(Filters.gt("COUNT(*)", 5));

        assertEquals(having1.hashCode(), having2.hashCode());
    }

    @Test
    void testHashCodeConsistency() {
        Having having = new Having(Filters.gt("SUM(total)", 1000));
        int hash1 = having.hashCode();
        int hash2 = having.hashCode();

        assertEquals(hash1, hash2);
    }

    @Test
    void testEquals() {
        Having having1 = new Having(Filters.gt("COUNT(*)", 5));
        Having having2 = new Having(Filters.gt("COUNT(*)", 5));
        Having having3 = new Having(Filters.gt("COUNT(*)", 10));

        assertEquals(having1, having1);
        assertEquals(having1, having2);
        assertNotEquals(having1, having3);
        assertNotEquals(having1, new Where(Filters.gt("COUNT(*)", 5)));
        assertNotEquals(having1, null);
        assertNotEquals(null, having1);
    }

    private static Stream<Arguments> parameterCases() {
        return Stream.of(Arguments.of("IS NOT NULL has no parameters", Filters.isNotNull("COUNT(*)"), List.of()),
                Arguments.of("IS NULL has no parameters", Filters.isNull("MAX(deletedAt)"), List.of()),
                Arguments.of("SUM greater than", Filters.gt("SUM(amount)", 1000), List.of(1000)),
                Arguments.of("MIN less than", Filters.lt("MIN(age)", 18), List.of(18)),
                Arguments.of("AND with two conditions", Filters.and(Filters.gt("COUNT(*)", 5), Filters.lt("AVG(price)", 100)), List.of(5, 100)),
                Arguments.of("BETWEEN aggregate bounds", Filters.between("AVG(price)", 100, 500), List.of(100, 500)),
                Arguments.of("AND with COUNT and BETWEEN", Filters.and(Filters.gt("COUNT(*)", 10), Filters.between("AVG(salary)", 50000, 100000)),
                        List.of(10, 50000, 100000)),
                Arguments.of("Three aggregates with AND",
                        Filters.and(Filters.gt("COUNT(*)", 5), Filters.gt("SUM(amount)", 10000), Filters.lt("AVG(price)", 500)), List.of(5, 10000, 500)));
    }

    private static Stream<Arguments> toSqlCases() {
        return Stream.of(Arguments.of("COUNT >= NO_CHANGE", new Having(Filters.ge("COUNT(*)", 1)), NamingPolicy.NO_CHANGE, "HAVING COUNT(*) >= 1"),
                Arguments.of("SUM > NO_CHANGE", new Having(Filters.gt("SUM(sales)", 50000)), NamingPolicy.NO_CHANGE, "HAVING SUM(sales) > 50000"),
                Arguments.of("COUNT > SNAKE_CASE", new Having(Filters.gt("COUNT(*)", 5)), NamingPolicy.SNAKE_CASE, "HAVING COUNT(*) > 5"),
                Arguments.of("MAX > SNAKE_CASE", new Having(Filters.gt("MAX(salary)", 100000)), NamingPolicy.SNAKE_CASE, "HAVING MAX(salary) > 100000"),
                Arguments.of("Raw SqlExpression NO_CHANGE", new Having(Filters.expr("COUNT(DISTINCT customer_id) > 100")), NamingPolicy.NO_CHANGE,
                        "HAVING COUNT(DISTINCT customer_id) > 100"),
                Arguments.of("OR aggregate condition NO_CHANGE", new Having(Filters.or(Filters.gt("SUM(revenue)", 1000000), Filters.eq("COUNT(*)", 0))),
                        NamingPolicy.NO_CHANGE, "HAVING ((SUM(revenue) > 1000000) OR (COUNT(*) = 0))"),
                Arguments.of("AND three aggregates NO_CHANGE",
                        new Having(Filters.and(Filters.gt("COUNT(*)", 5), Filters.gt("SUM(amount)", 10000), Filters.lt("AVG(price)", 500))),
                        NamingPolicy.NO_CHANGE, "HAVING ((COUNT(*) > 5) AND (SUM(amount) > 10000) AND (AVG(price) < 500))"));
    }
}
