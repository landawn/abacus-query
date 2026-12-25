package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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

public class WhereTest extends TestBase {

    @Test
    void testConstructorSimpleCondition() {
        Equal condition = new Equal("status", "active");
        Where where = new Where(condition);
        assertNotNull(where);
        assertEquals(Operator.WHERE, where.operator());
    }

    @Test
    void testConstructorComplexCondition() {
        And and = new And(new Equal("age", 25), new GreaterThan("salary", 50000));
        Where where = new Where(and);
        assertNotNull(where);
        assertEquals(Operator.WHERE, where.operator());
    }

    @Test
    void testConstructorNullConditionMessageNamesCondition() {
        // every clause wrapper funnels through Clause's null check; the message must name a public parameter
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new Where((Condition) null));
        assertTrue(e.getMessage().contains("condition"), e.getMessage());
        assertFalse(e.getMessage().contains("'cond'"), e.getMessage());

        IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class, () -> new Having((Condition) null));
        assertTrue(e2.getMessage().contains("condition"), e2.getMessage());
    }

    @Test
    void testConstructorRejectsQuantifiedSubQueryOperand() {
        assertThrows(IllegalArgumentException.class, () -> new Where(Filters.any(Filters.subQuery("SELECT id FROM t"))));
    }

    @Test
    void testConstructorWithCondition() {
        // Test with simple Equal condition
        Condition equalCondition = Filters.eq("status", "active");
        Where where1 = Filters.where(equalCondition);
        assertNotNull(where1);
        assertEquals(Operator.WHERE, where1.operator());
        assertEquals(equalCondition, where1.condition());

        // Test with Like condition
        Condition likeCondition = Filters.like("name", "%John%");
        Where where2 = Filters.where(likeCondition);
        assertNotNull(where2);
        assertEquals(Operator.WHERE, where2.operator());
        assertEquals(likeCondition, where2.condition());

        // Test with complex AND condition
        And andCondition = Filters.eq("age", 25).and(Filters.gt("salary", 50000));
        Where where3 = Filters.where(andCondition);
        assertNotNull(where3);
        assertEquals(Operator.WHERE, where3.operator());
        assertEquals(andCondition, where3.condition());

        // Test with OR condition
        Or orCondition = Filters.eq("department", "IT").or(Filters.eq("department", "HR"));
        Where where4 = Filters.where(orCondition);
        assertNotNull(where4);
        assertEquals(Operator.WHERE, where4.operator());
        assertEquals(orCondition, where4.condition());
    }

    @Test
    void testConstructorWithString() {
        String condition = "age > 18";
        Where where = Filters.where(condition);
        assertNotNull(where);
        assertEquals(Operator.WHERE, where.operator());
        assertNotNull(where.condition());
    }

    // A comment-only or unterminated-comment operand is rejected with a message naming that defect;
    // only clause-led text is reported as "cannot be nested inside a clause".
    @Test
    void testConstructorRejectionMessageNamesCommentOnlyAndUnterminatedComment() {
        final IllegalArgumentException commentOnly = assertThrows(IllegalArgumentException.class, () -> Filters.where("/* x */"));
        assertTrue(commentOnly.getMessage().contains("no SQL tokens"), commentOnly.getMessage());
        final IllegalArgumentException unterminated = assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("a = 1 /* x")));
        assertTrue(unterminated.getMessage().contains("unterminated block comment"), unterminated.getMessage());
        final IllegalArgumentException clause = assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("ORDER BY a")));
        assertTrue(clause.getMessage().contains("cannot be nested inside a clause"), clause.getMessage());
    }

    // Text that is entirely inside an unterminated block comment has no SQL tokens, but the reported defect is the missing "*/".
    @Test
    void testConstructorReportsUnterminatedCommentForTextInsideOpenComment() {
        for (final String text : List.of("/* x", "/* a */ /* b", "/*/ x")) {
            final String expected = "Condition SqlExpression \"" + text + "\" contains an unterminated block comment and cannot be wrapped in a clause";
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.where(SqlExpression.of(text)), text).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> new Having(Filters.expr(text)), text).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(Filters.expr(text)), text).getMessage());
        }

        assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.where(SqlExpression.of("/* x */"))).getMessage().contains("no SQL tokens"));
        assertEquals("Condition SqlExpression \"/* x */\" has no SQL tokens (blank or comment-only) and cannot be wrapped in a clause",
                assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(Filters.expr("/* x */"))).getMessage());
    }

    // The unterminated-comment check also rejects a MyBatis marker whose body could open or close a quote or comment. Text
    // without "/*" has no block comment, so the message names the marker instead of a comment that is not there.
    @Test
    void testConstructorReportsAmbiguousMyBatisMarkerInsteadOfUnterminatedComment() {
        for (final String text : List.of("a = #{b,jdbcTypeName='} AND c = 1 -- '", "a = \\#{b} AND c = 1", "-- #{b,jdbcTypeName='}")) {
            final String expected = "Condition SqlExpression \"" + text + "\" contains a MyBatis #{...} marker whose body holds a quote, comment"
                    + " or escape character (MyBatis replaces the marker with '?', which changes where quotes and comments end),"
                    + " or an escaped \\#{, and cannot be wrapped in a clause";
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr(text)), text).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Filters.where(text), text).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> new Having(Filters.expr(text)), text).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Criteria.builder().where(Filters.expr(text)), text).getMessage());
            assertEquals(expected, assertThrows(IllegalArgumentException.class, () -> Criteria.builder().having(text), text).getMessage());
        }

        // With both a "/*" and an ambiguous marker, the marker check (which runs first) failed: the message names the marker only.
        final String both = "a = #{b,jdbcTypeName='} /* x */ AND c = 1 -- '";
        final String message = assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr(both))).getMessage();
        assertTrue(message.contains("\" contains a MyBatis #{...} marker whose body holds"), message);

        // A harmless marker beside an open comment is not the defect: the message names the comment only.
        assertEquals("Condition SqlExpression \"a = #{b} AND c = 1 /* x\" contains an unterminated block comment and cannot be wrapped in a clause",
                assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("a = #{b} AND c = 1 /* x"))).getMessage());
        assertEquals("Condition SqlExpression \"a = 1 /* x\" contains an unterminated block comment and cannot be wrapped in a clause",
                assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("a = 1 /* x"))).getMessage());

        // A harmless marker is still accepted.
        assertEquals("WHERE a = #{b}", new Where(Filters.expr("a = #{b}")).toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testOperator() {
        Where where = new Where(new Equal("id", 1));
        assertEquals(Operator.WHERE, where.operator());
    }

    @Test
    void testCondition() {
        Equal condition = new Equal("name", "John");
        Where where = new Where(condition);
        Condition retrieved = where.condition();
        assertNotNull(retrieved);
        assertEquals(condition, retrieved);
    }

    @ParameterizedTest(name = "[{index}] Filters.where({0})")
    @MethodSource("factoryConditionCases")
    void testConditionWithFiltersWhereFactory(final Condition wrapped) {
        Where where = Filters.where(wrapped);

        assertNotNull(where);
        assertEquals(Operator.WHERE, where.operator());
        assertEquals(wrapped, where.condition());
    }

    @Test
    void testParameters() {
        Equal condition = new Equal("status", "active");
        Where where = new Where(condition);
        List<Object> params = where.parameters();
        assertEquals(1, params.size());
        assertEquals("active", params.get(0));
    }

    @Test
    void testParametersMultipleValues() {
        And complexCondition = new And(Arrays.asList(new Equal("status", "active"), new GreaterThan("balance", 1000)));
        Where where = new Where(complexCondition);
        List<Object> params = where.parameters();
        assertEquals(2, params.size());
    }

    @ParameterizedTest(name = "[{index}] {0} -> {1} parameter(s)")
    @MethodSource("wrappedParameterCountCases")
    void testParametersWithWrappedConditions(final Condition wrapped, final int expectedParamCount) {
        Where where = new Where(wrapped);
        assertNotNull(where);
        assertEquals(expectedParamCount, where.parameters().size());
    }

    @Test
    void testToSqlSimple() {
        Equal condition = new Equal("status", "active");
        Where where = new Where(condition);
        assertEquals("WHERE status = 'active'", where.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testToSqlComplex() {
        Or complexCondition = new Or(new And(new Equal("status", "active"), new GreaterThan("balance", 1000)), new Equal("vip", true));
        Where where = new Where(complexCondition);
        String result = where.toSql(NamingPolicy.NO_CHANGE);
        assertTrue(result.contains("WHERE"));
    }

    @Test
    void testToString() {
        Condition condition = Filters.eq("name", "John");
        Where where = Filters.where(condition);
        assertEquals("WHERE name = 'John'", where.toString());
    }

    @Test
    void testToStringEmptyJunctionRendersBooleanIdentity() {
        // An initialized empty junction is a complete predicate, so WHERE accepts it and renders its identity.
        assertEquals("WHERE 1 = 1", new Where(Filters.and()).toString());
        assertEquals("WHERE 1 = 0", Filters.where(Filters.or()).toString());
        assertEquals("WHERE ((1 = 1) OR (id = 1))", new Where(Filters.or(Filters.and(), Filters.eq("id", 1))).toString());
        assertTrue(new Where(Filters.and()).parameters().isEmpty());

        // A blank SqlExpression and an uninitialized junction stay rejected.
        assertThrows(IllegalArgumentException.class, () -> new Where(Filters.expr("  ")));
        assertThrows(IllegalArgumentException.class, () -> new Where(new And()));
    }

    @Test
    void testHashCode() {
        Equal condition1 = new Equal("status", "active");
        Equal condition2 = new Equal("status", "active");
        Where where1 = new Where(condition1);
        Where where2 = new Where(condition2);
        assertEquals(where1.hashCode(), where2.hashCode());
    }

    @Test
    void testEquals() {
        Condition condition1 = Filters.eq("status", "active");
        Condition condition2 = Filters.eq("status", "active");
        Condition condition3 = Filters.eq("status", "inactive");

        Where where1 = Filters.where(condition1);
        Where where2 = Filters.where(condition2);
        Where where3 = Filters.where(condition3);

        assertEquals(where1, where2);
        assertNotEquals(where1, where3);
        assertNotEquals(where1, null);
        assertNotEquals(where1, "string");
    }

    @Test
    void testEqualsSameObject() {
        Equal condition = new Equal("status", "active");
        Where where = new Where(condition);
        assertEquals(where, where);
    }

    @Test
    void testEqualsDifferentClauseClass() {
        Where where = new Where(new Equal("status", "active"));
        Having having = new Having(new Equal("status", "active"));
        assertNotEquals(where, having);
    }

    private static Stream<Condition> factoryConditionCases() {
        Or complex = Filters.eq("a", 1).and(Filters.gt("b", 2)).or(Filters.lt("c", 3).and(Filters.like("d", "%test%")));
        return Stream.of(Filters.between("age", 18, 65), Filters.in("status", "active", "pending", "approved"), Filters.isNull("deletedAt"), complex);
    }

    private static Stream<Arguments> wrappedParameterCountCases() {
        return Stream.of(Arguments.of(new Between("age", 18, 65), 2), Arguments.of(new In("status", Arrays.asList("active", "pending", "approved")), 3),
                Arguments.of(new IsNull("deletedAt"), 0), Arguments.of(new Like("name", "%John%"), 1),
                Arguments.of(new Or(new Equal("type", "A"), new Equal("type", "B")), 2));
    }
}
