package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.MSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.InvocationTargetException;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.condition.And;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.util.ImmutableList;

class SqlBuilderBindingBoundaryTest {

    @Test
    void testBooleanRenderingPreservesSubclassDispatchAndSingleOperandJunctions() {
        class RecordingBuilder extends SqlBuilder {
            final List<Condition> visited = new java.util.ArrayList<>();

            RecordingBuilder() {
                super(PSC.sqlDialect());
            }

            @Override
            protected void appendCondition(final Condition condition) {
                visited.add(condition);
                super.appendCondition(condition);
            }
        }
        final var leaf = Filters.eq("id", 1);
        final var nested = Filters.not(leaf);
        final var junction = new And(nested);
        final var outer = Filters.not(junction);
        final var builder = new RecordingBuilder();
        try {
            builder.appendCondition(outer);
            assertEquals(List.of(outer, junction, nested, leaf), builder.visited);
            assertEquals("NOT (NOT (id = ?))", builder._sb.toString());
        } finally {
            builder.releaseResources();
        }
        assertEquals("SELECT * FROM t WHERE id = ?", PSC.select("*").from("t").where(new And(new And(leaf))).build().query());
    }

    @Test
    void testMyBatisTupleNamesAndBindingsStayInRowOrder() {
        final List<Integer> values = List.of(1, 2);
        final In pairs = new In(List.of("x", "y"), Collections.nCopies(6, values));
        assertSql("SELECT x FROM t WHERE (x, y) IN ((#{x1}, #{y1}), (#{x2}, #{y2}), (#{x3}, #{y3}), (#{x4}, #{y4}), " + "(#{x5}, #{y5}), (#{x6}, #{y6}))",
                List.of(1, 2, 1, 2, 1, 2, 1, 2, 1, 2, 1, 2), MSC.select("x").from("t").where(pairs).build());
    }

    @Test
    void testPositionalTupleCountOverflowFailsBeforeAppending() throws Exception {
        // Exercise the size check directly so constructing the condition need not materialize a billion rows.
        final var append = SqlBuilder.class.getDeclaredMethod("appendPositionalTuples", List.class, int.class);
        append.setAccessible(true);
        final SqlBuilder builder = PSC.select("x").from("t");
        final var rows = Collections.nCopies(1 << 30, List.of(1, 2));
        final var failure = assertThrows(InvocationTargetException.class, () -> append.invoke(builder, rows, 2));
        assertInstanceOf(IllegalArgumentException.class, failure.getCause());
        assertEquals("Too many placeholders for a row-value IN clause: 2147483648", failure.getCause().getMessage());
        assertSql("SELECT x FROM t WHERE x = ?", List.of(1), builder.where(Filters.eq("x", 1)).build());
    }

    @Test
    void testMultiColumnInBindsOrdinaryTuplesInOrderAcrossPolicies() {
        final List<List<Integer>> rows = new ArrayList<>();
        final List<Integer> expected = new ArrayList<>();
        expected.add(7);
        for (int i = 0; i < 40; i++) {
            final List<Integer> row = List.of(i, 100 - i);
            rows.add(row);
            expected.addAll(row);
        }
        final List<String> keys = List.of("userId", "itemId");
        final String tuples = "(?, ?), ".repeat(rows.size() - 1) + "(?, ?)";
        for (final boolean negate : List.of(false, true)) {
            final Condition membership = negate ? Filters.notIn(keys, rows) : Filters.in(keys, rows);
            final String operator = negate ? "NOT IN" : "IN";
            final SqlBuilder query = PSC.select("id").from("orders").where(Filters.and(Filters.eq("region", 7), membership));
            QueryTestSupport.assertSql("SELECT id FROM orders WHERE (region = ?) AND ((user_id, item_id) " + operator + " (" + tuples + "))", expected,
                    query.build());
            final SqlBuilder child = PSC.select("id").from("orders").where(membership);
            final SqlBuilder parent = Dsl.NSC.select("id");
            assertThrows(IllegalArgumentException.class, () -> parent.from(child, "c"));
            QueryTestSupport.assertSql("SELECT id FROM orders WHERE (user_id, item_id) " + operator + " (" + tuples + ")", expected.subList(1, expected.size()),
                    child.build());
            QueryTestSupport.assertSql("SELECT id FROM people", List.of(), parent.from("people").build());
        }
    }

    @Test
    void testMultiColumnInPreservesExpressionsAndCustomRowAccess() {
        final Condition mixed = Filters.in(List.of("userId", "itemId"), List.of(List.of(1, Filters.expr("otherId")), List.of(Filters.QME, 4)));
        QueryTestSupport.assertSql("SELECT id FROM orders WHERE (user_id, item_id) IN ((?, other_id), (?, ?))", List.of(1, 4),
                PSC.select("id").from("orders").where(mixed).build());

        final Collection<Integer> row = new AbstractCollection<>() {
            private int sizeReads;

            @Override
            public int size() {
                assertEquals(1, ++sizeReads, "A custom row's size must be captured once");
                return 2;
            }

            @Override
            public Iterator<Integer> iterator() {
                return List.of(10, 11).iterator();
            }
        };
        final In custom = new In(List.of("a", "b"), List.of(List.of(1, 2))) {
            @Override
            public ImmutableList<?> values() {
                return ImmutableList.wrap(List.of(row));
            }
        };
        QueryTestSupport.assertSql("SELECT id FROM t WHERE (a, b) IN ((?, ?))", List.of(10, 11), PSC.select("id").from("t").where(custom).build());
    }

    @Test
    void testMultiColumnInRejectsMismatchedCustomRowWithoutRetainingEarlierParameters() {
        final In invalid = new In(List.of("a", "b"), List.of(List.of(1, 2))) {
            @Override
            public ImmutableList<?> values() {
                return ImmutableList.wrap(List.of(List.of(1, 2), List.of(3)));
            }
        };
        final SqlBuilder builder = PSC.select("id").from("t");
        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> builder.where(invalid));
        assertEquals("Each IN value row must have 2 elements, but found 1", error.getMessage());
        QueryTestSupport.assertSql("SELECT id FROM t WHERE a = ?", List.of(4), builder.where(Filters.eq("a", 4)).build());
    }

    @Test
    void testMultiColumnMyBatisBindingsFollowRowOrder() {
        final Condition rows = Filters.in(List.of("userId", "itemId"), List.of(List.of(1, 2), List.of(3, 4)));
        QueryTestSupport.assertSql("SELECT id FROM t WHERE (user_id, item_id) IN ((#{userId1}, #{itemId1}), (#{userId2}, #{itemId2}))", List.of(1, 2, 3, 4),
                Dsl.MSC.select("id").from("t").where(rows).build());
    }

    @Test
    void testAppendBoundSubqueryCannotCloseOuterMyBatisMarker() {
        final SqlBuilder parent = MSC.select("'#{open' AS label").from("t");
        try {
            // There is no closing brace in the source. Rewriting '?' as a named binding would introduce one.
            final SubQuery child = new SubQuery("SELECT id FROM u WHERE active = ?", List.of(true));
            final var failure = assertThrows(IllegalArgumentException.class, () -> parent.where(Filters.exists(child)));
            assertEquals("A raw subquery must not contain '}' while the preceding SQL leaves a MyBatis #{...} marker open", failure.getMessage());
        } finally {
            parent.releaseResources();
        }
    }

    @Test
    void testNullComparisonsDoNotConsumeBindings() {
        for (final Operator operator : List.of(Operator.NOT_EQUAL, Operator.NOT_EQUAL_ANSI, Operator.IS_NOT)) {
            QueryTestSupport.assertSql("SELECT id FROM orders WHERE user_id IS NOT NULL", List.of(),
                    PSC.select("id").from("orders").where(new Binary("userId", operator, null)).build());
        }
    }

    @Test
    void testPositionalRunsPreserveOrderAcrossChunkAndExpressionBoundaries() {
        final List<Object> values = new ArrayList<>(Collections.nCopies(1000, 1));
        values.add(Filters.expr("NULL"));
        values.addAll(Collections.nCopies(1001, 2));
        final AbstractQueryBuilder.SP result = PSC.select("id").from("orders").where(Filters.in("id", values)).build();
        assertEquals("SELECT id FROM orders WHERE id IN (" + "?, ".repeat(1000) + "NULL" + ", ?".repeat(1001) + ")", result.query());
        values.remove(1000);
        assertEquals(values, result.parameters());
    }
}
