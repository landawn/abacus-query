package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertRejectedProjection;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Limit;

class QueryBuilderClauseBoundaryTest {

    @Nested
    class Projection {
        @Test
        void testStagedInsertModifierRechecksBindingsAgainstTarget() {
            final SqlBuilder query = PSC.select("id").selectModifier("TOP #{a$tag$b}").into("archive /* $tag$ */");
            assertRejectedProjection(query, q -> q.from("items"));
        }

        @Test
        void testInsertSelectRejectsIncompleteItemsAndNestedComments() {
            final Dsl postgres = dialect("PostgreSQL");
            assertRejectedProjection(postgres.select("id, 'unclosed AS name"), q -> q.into("archive"));
            assertRejectedProjection(postgres.select("t.tags['unclosed]"), q -> q.into("archive"));
            assertRejectedProjection(postgres.select("id, /* a /* b */ , */ name"), q -> q.into("archive"));
        }

        @Test
        void testFromRejectsEscapedMarkerAndAllowsRetry() {
            final SqlBuilder query = PSC.select("id");
            for (final String table : List.of("t JOIN v ON v.id = \\#{id}", "t JOIN v ON v.id = \\#{id")) {
                assertThrows(IllegalArgumentException.class, () -> query.from(table), table);
            }
            assertSql("SELECT id FROM t", List.of(), query.from("t").build());
        }

        @Test
        void testArrayElementsAndDollarQuotedCommasStayTogether() {
            assertSql("SELECT ARRAY[u.a, u.b] AS \"ARRAY[u.a, u.b]\" FROM u", List.of(), dialect("PostgreSQL").select("ARRAY[u.a, u.b]").from("u").build());
            assertSql("SELECT id FROM u ORDER BY COALESCE(name, $$a,,b$$) DESC", List.of(),
                    PSC.select("id").from("u").orderByDesc("COALESCE(name, $$a,,b$$)").build());
        }

        @Test
        void testMySqlMappedStringWithTrailingBackslash() {
            assertSql("SELECT 'C:\\' AS path FROM files", List.of(), dialect("MySQL").select("'C:\\' AS path").from("files").build());
            assertSql("SELECT 'C:\\' AS `drive` FROM flags", List.of(), dialect("MySQL").select("drive").from(Flags.class).build());
        }

        @Test
        void testArrayAccessAfterWhitespaceIsNotAQuotedAlias() {
            assertSql("SELECT array [  'key' ] AS value FROM events", List.of(), PSC.select("array [  'key' ] AS value").from("events").build());
        }

        @Test
        void testDerivedAliasRechecksBindingAfterSeeingChildDollarQuotes() {
            final SqlBuilder parent = PSC.select("id");
            final SqlBuilder child = PSC.select("id").from("u").where("a = $tag$hi$tag$");
            assertThrows(IllegalArgumentException.class, () -> parent.from(child, "v JOIN t ON t.id = #{a$tag$b}"));
            assertSql("SELECT id FROM u", List.of(), parent.from("u").build());
        }

        @Test
        void testDerivedAliasRejectsAnAmbiguousBindingBeforeConsumingChild() {
            final SqlBuilder parent = PSC.select("id").selectModifier("/* $tag$ */ DISTINCT");
            final SqlBuilder child = PSC.select("id").from("u");
            assertThrows(IllegalArgumentException.class, () -> parent.from(child, "v JOIN t ON t.id = #{a$tag$b}"));
            assertSql("SELECT /* $tag$ */ DISTINCT id FROM (SELECT id FROM u) v", List.of(), parent.from(child, "v").build());
        }

        @Test
        void testFromRechecksBindingInPresenceOfProjectionDollarQuotes() {
            final SqlBuilder query = PSC.select("$tag$hi$tag$ AS label");
            assertThrows(IllegalArgumentException.class, () -> query.from("v JOIN t ON t.id = #{a$tag$b}"));
            assertSql("SELECT $tag$hi$tag$ AS label FROM v", List.of(), query.from("v").build());
        }

        @Test
        void testUnionSelectModifierCannotReuseAnEarlierDollarQuoteTagInABinding() {
            final SqlBuilder query = PSC.select("id").from("t").where("a = $tag$hi$tag$").unionSelect(List.of("id"));
            assertThrows(IllegalArgumentException.class, () -> query.selectModifier("TOP #{a$tag$b}"));
            assertSql("SELECT id FROM t WHERE a = $tag$hi$tag$ UNION SELECT DISTINCT id FROM u", List.of(), query.selectModifier("DISTINCT").from("u").build());
        }
    }

    @Nested
    class PaginationAndOrdering {
        @Test
        void testPaddedDistinctSortKeysRetainDirectionsAndOrder() {
            final Map<String, SortDirection> keys = new LinkedHashMap<>();
            keys.put("\u00a0id", SortDirection.ASC);
            keys.put("name\u2007", SortDirection.DESC);
            assertSql("SELECT id FROM items ORDER BY id ASC, name DESC", List.of(), PSC.select("id").from("items").orderBy(keys).build());
        }

        @Test
        void testMappedWhereNeedsAnOperatorAfterNot() {
            final SqlBuilder query = PSC.select("id").from(Flags.class);
            assertThrows(IllegalArgumentException.class, () -> query.where("where NOT enabled"));
            assertSql("SELECT id AS \"id\" FROM flags WHERE location NOT IN (1, 2)", List.of(), query.where("where NOT IN (1, 2)").build());
        }

        @Test
        void testFetchNextAndFetchFirstShareAClauseSlot() {
            final SqlBuilder query = dialect("SQL Server").select("id").from("items").orderBy("id");
            assertFalse(query.isClauseAppended("FETCH NEXT"));
            query.limit(10, 3);
            assertTrue(query.isClauseAppended("FETCH NEXT"));
            assertTrue(query.isClauseAppended("FETCH FIRST"));
            assertSql("SELECT id FROM items ORDER BY id OFFSET 3 ROWS FETCH NEXT 10 ROWS ONLY", List.of(), query.build());
        }

        @Test
        void testCompoundLabelAfterHashPairAndDollarQuotedLiteral() {
            // The default dialect also reads ## as a line comment. Preserve the line break protecting the label.
            assertSql("SELECT point ## line || $$x$$\n AS distance FROM t UNION SELECT 1 FROM archive ORDER BY distance", List.of(),
                    PSC.select("point ## line || $$x$$ AS distance").from("t").union("SELECT 1 FROM archive").orderBy("distance").build());
        }

        @Test
        void testCriteriaRechecksDynamicLimitBeforeApplyingPredicates() {
            final DynamicLimit limit = new DynamicLimit();
            final Criteria criteria = Criteria.builder().where(Filters.eq("id", 4)).limit(limit).build();
            final SqlBuilder query = PSC.select("id").from("items");
            limit.available = false;
            assertThrows(IllegalArgumentException.class, () -> query.append(criteria));
            limit.available = true;
            assertSql("SELECT id FROM items WHERE id = ? LIMIT 7", List.of(4), query.append(criteria).build());
        }

        @Test
        void testMySqlCommentContainingNestedOpenerDoesNotMaskAClause() {
            final SqlBuilder query = dialect("MySQL").select("id").from("t");
            assertThrows(IllegalArgumentException.class, () -> query.where("/* /* */ WHERE active = 1"));
            assertSql("SELECT id FROM t WHERE active = ?", List.of(1), query.where(Filters.eq("active", 1)).build());
        }
    }

    @Nested
    class Subqueries {
        @Test
        void testRawClauseHandlesAlternativeQuoteAndIdentifierReadings() {
            final SqlBuilder query = PSC.select("id").from("t");
            query.checkRawClauseSubQuery("SELECT q'[?]' FROM data WHERE value#id = 2");
            assertThrows(IllegalArgumentException.class, () -> query.checkRawClauseSubQuery("SELECT $$unfinished FROM t WHERE (id = 2)"));
            assertEquals("SELECT id FROM t", query.build().query());
        }

        @Test
        void testRawClauseRequiresBalancedParenthesesAcrossQuoteReadings() {
            final SqlBuilder query = PSC.select("id").from("t");
            for (final String value : List.of("q'[first' ) 'last]'", "q'[first' ( 'last]'")) {
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                        () -> query.checkRawClauseSubQuery("SELECT " + value + " FROM t"));
                assertTrue(failure.getMessage().contains("Unbalanced parentheses"), failure::getMessage);
            }
            assertSql("SELECT id FROM t", List.of(), query.build());
        }

        @Test
        void testCompoundOperandAcceptsMinusAsAFunction() {
            final String operand = "SELECT 1 + minus(a, b) FROM data";
            assertSql("SELECT id FROM t UNION " + operand, List.of(), PSC.select("id").from("t").union(operand).build());
        }

        @Test
        void testDialectSpecificCommentBoundaries() {
            assertFalse(AbstractQueryBuilder.endsInsideLineComment("SELECT value FROM t", false));
            final SqlBuilder query = dialect("H2").select("id").from("t");
            query.checkEntityTableNameDoesNotEndInLineComment("fn($$word$$, E'a\\', x # y) -- tail\n");
            assertThrows(IllegalArgumentException.class, () -> query.checkEntityTableNameDoesNotEndInLineComment("fn($$'$$, E'a\\') -- tail"));
            assertSql("SELECT id FROM t", List.of(), query.build());
        }
    }

    private static Dsl dialect(final String name) {
        return Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(name)).build());
    }

    private static final class DynamicLimit extends Limit {
        private boolean available = true;

        DynamicLimit() {
            super(7);
        }

        @Override
        public String countLiteral() {
            return available ? super.countLiteral() : null;
        }
    }

    public static class Flags {
        public int id;
        @Column("location")
        public int where;
        @Column("'C:\\'")
        public String drive;
    }
}
