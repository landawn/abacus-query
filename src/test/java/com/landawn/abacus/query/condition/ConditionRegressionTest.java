package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.SortDirection;

class ConditionRegressionTest {
    @Test
    void testActualPaginationAndSetClausesKeepTheirOriginalRole() {
        for (final String text : List.of("LIMIT ?", "LIMIT ? OFFSET ?", "LIMIT @@ROWCOUNT", "OFFSET @@ROWCOUNT", "OFFSET ? ROW", "OFFSET ? ROWS",
                "OFFSET ? FETCH FIRST 1 ROW ONLY", "OFFSET @@count ROWS", "MINUS SELECT id FROM archive", "WHERE minus ISNULL")) {
            final SqlExpression clause = SqlExpression.of(text);
            assertTrue(AbstractCondition.isClause(clause), text);
            assertThrows(IllegalArgumentException.class, () -> new Where(clause), text);
            assertEquals("SELECT id FROM t " + text, new SubQuery("t", "id", clause).toString());
        }
    }

    @Test
    void testClauseLikeIdentifiersStillIntroducePredicates() {
        for (final String text : List.of("minus ISNULL", "minus NOTNULL", "minus MATCH 'abc'", "minus NOT MATCH 'abc'", "minus AND enabled", "minus OR enabled",
                "minus && tags", "minus @> tags", "minus <@ tags", "minus @@ query", "minus @? '$.id'", "minus ? 'key'", "minus ?| keys", "minus ?& keys",
                "offset ISNULL", "offset MATCH 'abc'", "offset NOT MATCH 'abc'", "offset @@to_tsquery('a')", "offset @@query AND enabled",
                "offset @@query OR flag", "offset @@query = true", "offset @@query IS NOT NULL", "offset @@query ISNULL", "limit @@query ISNULL",
                "limit @@query AND active = 1", "limit ? lock", "limit ? with", "limit ? lock in (1, 2)", "LIMIT ? LOCK IN SHARE", "limit ? format",
                "limit ? format AND x = 1", "limit ? format ISNULL", "limit ? format NOTNULL", "limit ? format ILIKE 'a'", "limit ? format REGEXP 'a'",
                "limit ? format RLIKE 'a'", "limit ? format GLOB 'a'", "limit ? format MATCH 'a'", "limit ? format SIMILAR TO 'a'", "limit ? format XOR flag",
                "limit ? rows", "offset ? 'rows'")) {
            final SqlExpression predicate = SqlExpression.of(text);
            assertFalse(AbstractCondition.isClause(predicate), text);
            assertEquals("WHERE " + text, new Where(predicate).toString());
            assertEquals("id = " + text, new Equal("id", predicate).toString());
            assertEquals("ORDER BY " + text, new OrderBy(predicate).toString());
            assertEquals("SELECT id FROM t WHERE " + text, new SubQuery("t", "id", predicate).toString());
            assertEquals(" WHERE " + text, Criteria.builder().add(predicate).build().toString());
        }
        assertEquals("SELECT id FROM t WHERE minus ? 'key'", Dsl.PSC.select("id").from("t").where(SqlExpression.of("minus ? 'key'")).build().query());
    }

    @Test
    void testMixedPrimitiveRowsPreserveTypesAndEncounterOrder() {
        final int[] ints = { 3, 4 };
        final List<Object> rows = List.of(new boolean[] { true, false }, new char[] { 'a', 'b' }, new byte[] { 1, 2 }, ints, new short[] { 5, 6 },
                new long[] { 7, 8 }, new float[] { 9, 10 }, new double[] { 11, 12 });
        final List<String> keys = List.of("a", "b");
        final In in = new In(keys, rows);
        final NotIn notIn = new NotIn(keys, rows);
        ints[0] = 99;

        assertEquals(List.of(true, false, 'a', 'b', (byte) 1, (byte) 2, 3, 4, (short) 5, (short) 6, 7L, 8L, 9F, 10F, 11D, 12D), in.parameters());
        assertEquals(in.parameters(), notIn.parameters());
        assertEquals(List.of(3, 4), in.values().get(3));
        assertThrows(IllegalArgumentException.class, () -> new In(keys, List.of(new int[] { 1, 2 }, new short[] { 3 })));
    }

    @Test
    void testPaginationCountsRemainClausesInEveryExpressionPosition() {
        for (final String text : List.of("LIMIT ? LOCK IN SHARE MODE", "limit ? lock /* gap */ in share mode", "LIMIT ? WITH TIES", "LIMIT ? FORMAT JSON",
                "LIMIT ? SETTINGS max_threads=2", "LIMIT @@ROWCOUNT LOCK IN SHARE MODE", "LIMIT @@ROWCOUNT WITH TIES", "LIMIT @@ROWCOUNT FORMAT JSON",
                "LIMIT @@ROWCOUNT SETTINGS max_threads=2", "OFFSET @@ROWCOUNT ROWS", "OFFSET ISNULL(@skip, 0) ROWS FETCH NEXT 5 ROWS ONLY",
                "OFFSET ISNULL /* gap */ (@n, 0) ROWS", "OFFSET match ROWS", "OFFSET match ROW", "LIMIT match OFFSET 10", "LIMIT match FOR UPDATE",
                "LIMIT match, 10", "LIMIT match WITH TIES", "LIMIT match LOCK IN SHARE MODE", "LIMIT match FORMAT JSON",
                "LIMIT match SETTINGS max_threads=2")) {
            final SqlExpression clause = SqlExpression.of(text);
            assertTrue(AbstractCondition.isClause(clause), text);
            assertThrows(IllegalArgumentException.class, () -> new Where(clause), text);
            assertThrows(IllegalArgumentException.class, () -> new Equal("id", clause), text);
            assertThrows(IllegalArgumentException.class, () -> new OrderBy(clause), text);
            assertEquals("SELECT id FROM t " + text.replace("/* gap */ ", ""), new SubQuery("t", "id", clause).toString());
        }
    }

    @Test
    void testIsClauseDoesNotThrowOnUnpairedSurrogateAfterQuestionMarkColon() {
        for (final String text : List.of("minus ? :\uD800", "minus ? :\uDC00", "offset ? :\uD800")) {
            final SqlExpression expr = SqlExpression.of(text);
            assertTrue(AbstractCondition.isClause(expr), text);
        }
    }

    @Test
    void testSortConditionConstructorsRejectEmptyCommaItemsBeforeAppendingDirection() {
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

    @Test
    void testScalarCollectionReportedAsMembershipIsReadForEveryExpansion() {
        final List<Object> values = new ArrayList<>(List.of(1, 2));
        final Binary condition = new Binary("id", Operator.EQUAL, values) {
            @Override
            public Operator operator() {
                return Operator.IN;
            }
        };

        final List<?> original = condition.parameters();
        values.set(0, SqlExpression.of("other_id"));
        values.add(3);
        assertEquals("id IN (other_id, 2, 3)", condition.toString());
        assertEquals(List.of(2, 3), condition.parameters());
        assertEquals(condition.parameters(), new And(condition).parameters());
        assertEquals(List.of(1, 2), original);
    }

    @Test
    void testSnapshotDistinguishesCompletedBranchesFromActiveAncestors() {
        final byte[] bytes = { 1 };
        final Object[] shared = { bytes };
        final Object[] nested = { shared, bytes };
        final Object[] source = { bytes, shared, nested };
        final Equal condition = new Equal("payload", source);
        final Object[] snapshot = (Object[]) condition.propValue();
        assertNotSame(bytes, snapshot[0]);
        assertSame(snapshot[0], ((Object[]) snapshot[1])[0]);
        assertSame(snapshot[1], ((Object[]) snapshot[2])[0]);
        assertSame(snapshot[0], ((Object[]) snapshot[2])[1]);
        assertNotSame(snapshot[0], ((Object[]) condition.propValue())[0]);

        // The first two branches have completed before the cycle in the third is encountered.
        nested[1] = source;
        assertThrows(IllegalArgumentException.class, () -> new Equal("payload", source));
    }
}
