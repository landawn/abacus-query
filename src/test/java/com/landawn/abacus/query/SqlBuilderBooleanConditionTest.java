package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Junction;
import com.landawn.abacus.query.condition.Operator;

class SqlBuilderBooleanConditionTest {

    @Test
    void testNegationsAndJunctionsShareTheSameDepthSafeTraversal() {
        final int depth = 10_000;
        Condition tree = Filters.eq("id", 0);
        Condition chain = tree;
        for (int i = 1; i <= depth; i++) {
            tree = Filters.not(Filters.and(tree, Filters.eq("id", i)));
            chain = Filters.not(chain);
        }
        final String expected = "SELECT * FROM t WHERE " + "NOT ((".repeat(depth) + "id = ?" + ") AND (id = ?))".repeat(depth);
        assertSql(expected, IntStream.rangeClosed(0, depth).boxed().toList(), PSC.select("*").from("t").where(tree).build());
        assertSql("SELECT * FROM t WHERE " + "NOT (".repeat(depth) + "id = :id" + ")".repeat(depth), List.of(0),
                NSC.select("*").from("t").where(chain).build());

        final Condition singleton = new Junction(Operator.AND, Filters.not(Filters.not(new Junction(Operator.OR))));
        assertSql("SELECT * FROM t WHERE (NOT (NOT (1 = 0))) OR (NOT ((id = :id) AND (NOT (id = :id_2))))", List.of(1, 2),
                NSC.select("*")
                        .from("t")
                        .where(Filters.or(singleton, Filters.not(Filters.and(Filters.eq("id", 1), Filters.not(Filters.eq("id", 2))))))
                        .build());
    }

    @Test
    void testNestedJunctionsPreserveGroupingAndBindingOrderWithoutRecursion() {
        final int size = 10_000;
        Condition tree = Filters.eq("id", 0);
        final StringBuilder sql = new StringBuilder("SELECT * FROM t WHERE ").append("(".repeat(size - 1)).append("id = ?");
        for (int i = 1; i < size; i++) {
            final Condition next = Filters.eq("id", i);
            tree = i % 2 == 0 ? Filters.and(tree, next) : Filters.or(tree, next);
            sql.append(i % 2 == 0 ? ") AND (id = ?)" : ") OR (id = ?)");
        }
        assertSql(sql.toString(), IntStream.range(0, size).boxed().toList(), PSC.select("*").from("t").where(tree).build());

        final Junction nested = new Junction(Operator.AND, new Junction(Operator.OR), new Junction(Operator.AND, Filters.eq("k", 7)));
        assertSql("SELECT * FROM t WHERE (1 = 0) AND (k = :k)", List.of(7), NSC.select("*").from("t").where(nested).build());
    }
}
