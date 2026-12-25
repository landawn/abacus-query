package com.landawn.abacus.query.condition;

import static com.landawn.abacus.util.NamingPolicy.SNAKE_CASE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SortDirection;

/** Validation and rendering of sort keys shared by GROUP BY, ORDER BY and Criteria. */
class SortKeyContractTest extends TestBase {

    @Test
    void testSortKeyAllowsBareKeywordsButRejectsGluedQuotedOperands() {
        for (final String key : List.of("where, id", "join COLLATE utf8", "having\u00a0DESC", "using \u2003ASC", "union\tDESC", "on\r\nASC")) {
            final SqlExpression expression = SqlExpression.of(key);
            assertSame(expression, new OrderBy(expression).condition());
        }
        for (final String text : List.of("WHERE\"id\"", "USING[id]", "JOIN`table`")) {
            assertThrows(IllegalArgumentException.class, () -> new GroupBy(SqlExpression.of(text)), text);
        }
    }

    @Test
    void testSortConstructorsRejectEmptyItemsBeforeAppendingDirection() {
        assertThrows(IllegalArgumentException.class, () -> new OrderBy("a,", SortDirection.DESC));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy("a,", SortDirection.DESC));
        assertThrows(IllegalArgumentException.class, () -> new OrderBy("a, , b"));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy(List.of("a", ",b"), SortDirection.DESC));
        assertThrows(IllegalArgumentException.class, () -> new OrderBy(Map.of("a,,b", SortDirection.ASC)));
        assertThrows(IllegalArgumentException.class, () -> OrderBy.of("a,", SortDirection.DESC, "b", SortDirection.ASC));
        assertThrows(IllegalArgumentException.class, () -> GroupBy.of("a", SortDirection.ASC, "b, /* comment */", SortDirection.DESC));
        assertThrows(IllegalArgumentException.class, () -> new OrderBy("'C:\\',", SortDirection.DESC));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy("'C:\\',", SortDirection.DESC));
        assertThrows(IllegalArgumentException.class, () -> new OrderBy("'C:\\', , a"));
        assertThrows(IllegalArgumentException.class, () -> new OrderBy("${map['a}, ,b']}, ", SortDirection.DESC));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy("${map[\"a}, ,b\"]},", SortDirection.DESC));
    }

    @Test
    void testSortSnapshotRechecksAChangedOperator() {
        final SqlExpression changed = new SqlExpression("status") {
            @Override
            public Operator operator() {
                return Operator.WHERE;
            }
        };
        final OrderBy sort = new OrderBy("status") {
            @Override
            public Condition condition() {
                return changed;
            }
        };
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotSortOperand(sort, Operator.ORDER_BY, null));
    }

    @Test
    void testCollectionSortKeysValidatePairsAndLongerLists() {
        assertEquals("lastName ASC, firstName ASC", AbstractCondition.createSortSpec(List.of("lastName", "firstName"), SortDirection.ASC));
        assertEquals("a, b, c", AbstractCondition.createSortSpec(List.of("a", "b", "c")));
        assertThrows(IllegalArgumentException.class, () -> new GroupBy(List.of("a", " a")));
        assertThrows(IllegalArgumentException.class, () -> new OrderBy(List.of("a", "b", " b")));
    }

    @Test
    void testRawSortExpressionsRejectEmptyItemsWithoutReplacingPreviousClauses() {
        final Criteria.Builder criteria = Criteria.builder().groupBy("region").orderBy("id");
        for (final String text : List.of(",id", "id,", "id,,name", "id, /* missing */ ,name", "id, -- missing")) {
            final SqlExpression expression = SqlExpression.of(text);
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(expression), text);
            assertThrows(IllegalArgumentException.class, () -> new GroupBy(expression), text);
            assertThrows(IllegalArgumentException.class, () -> criteria.orderBy(expression), text);
            assertThrows(IllegalArgumentException.class, () -> criteria.groupBy(expression), text);
        }
        assertEquals(" GROUP BY region ORDER BY id", criteria.build().toString());
        assertThrows(IllegalArgumentException.class, () -> AbstractCondition.snapshotSortOperand(new OrderBy("id"), Operator.ORDER_BY, text -> text + ","));

        final String keys = "COALESCE(a, b), 'x,,y', [a,,b]";
        assertEquals("ORDER BY " + keys, new OrderBy(SqlExpression.of(keys)).toString());
        assertEquals("GROUP BY " + keys, new GroupBy(SqlExpression.of(keys)).toString());
    }

    @Test
    void testErasedSortKeysCannotLeaveDirectionsBehind() {
        assertEquals("ORDER BY COALESCE(col_name, '#none'), desc", new OrderBy("COALESCE(colName, '#none')", "desc").toSql(SNAKE_CASE));
        assertThrows(IllegalArgumentException.class, () -> new OrderBy(Filters.expr("#tmp ## x\n NULLS /* a /* b */ c */ LAST")).toString());
        for (final String key : List.of("#tmp ## x", "#temp.id")) {
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(key, SortDirection.DESC).toString());
            assertThrows(IllegalArgumentException.class, () -> new GroupBy(List.of("a", key), SortDirection.ASC).toString());
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy("a", SortDirection.ASC, key, SortDirection.DESC).build().toString());
        }
    }

    @Test
    void testSortConstructorsKeepCommasInsideFunctionsQuotesAndMarkers() {
        assertEquals("ORDER BY COALESCE(a, b) DESC", new OrderBy("COALESCE(a, b)", SortDirection.DESC).toString());
        assertEquals("ORDER BY a, b DESC", new OrderBy("a, b", SortDirection.DESC).toString());
        assertEquals("ORDER BY $$one$$$$, ,$$", new OrderBy("$$one$$$$, ,$$").toString());
        assertEquals("ORDER BY $$one$$$$, ,$$ DESC", new OrderBy("$$one$$$$, ,$$", SortDirection.DESC).toString());
        assertEquals("ORDER BY ${map['a}, ,b']}", new OrderBy("${map['a}, ,b']}").toString());
        assertEquals("ORDER BY ${map['a}, ,b']} DESC", new OrderBy("${map['a}, ,b']}", SortDirection.DESC).toString());
        assertEquals("GROUP BY ${map[\"a}, ,b\"]}", new GroupBy("${map[\"a}, ,b\"]}").toString());
        assertEquals("ORDER BY ${map['a''}, ,b']}", new OrderBy("${map['a''}, ,b']}").toString());
        assertEquals("ORDER BY 'a\\', , b'", new OrderBy("'a\\', , b'").toString());
        assertEquals("ORDER BY 'a\\', , b' DESC", new OrderBy("'a\\', , b'", SortDirection.DESC).toString());
        // Dialect-specific '#' operators (e.g. PostgreSQL "# route") stay accepted at construction time.
        assertEquals("a, # route\n", ((SqlExpression) new OrderBy("a, # route").condition()).literal());
    }
}
