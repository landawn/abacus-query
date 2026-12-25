package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.query.condition.GroupBy;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.OrderBy;
import com.landawn.abacus.query.entity.Account;

class QueryBuilderClauseConsistencyTest {

    @Test
    void testLargeSortMapChecksPaddedDuplicatesAndKeepsOrderOnRetry() {
        final Map<String, SortDirection> order = new LinkedHashMap<>();
        for (int i = 0; i < 9; i++) {
            order.put("c" + i, SortDirection.ASC);
        }
        final SqlBuilder builder = PSC.select("*").from("t");
        for (final String padded : List.of("c0\u00a0", "\u2007c0")) {
            order.put(padded, SortDirection.DESC);
            assertThrows(IllegalArgumentException.class, () -> builder.orderBy(order));
            order.remove(padded);
        }
        assertEquals("SELECT * FROM t ORDER BY c0 ASC, c1 ASC, c2 ASC, c3 ASC, c4 ASC, c5 ASC, c6 ASC, c7 ASC, c8 ASC", builder.orderBy(order).build().query());
    }

    @Test
    void testPostgresHashOperatorPreservesAliasesAndJoinConnectors() {
        final Dsl pg = dialect("PostgreSQL");
        assertSql("SELECT flag_bits # mask_bits AS maskValue FROM t GROUP BY flag_bits # mask_bits ORDER BY flag_bits # 2 DESC", List.of(),
                pg.select("flagBits # maskBits AS maskValue").from("t").groupBy("flagBits # maskBits").orderByDesc("flagBits # 2").build());
        assertSql(
                "SELECT flag_bits # mask_bits AS \"flagBits # maskBits\" FROM (SELECT a # b AS id FROM t) sub\n JOIN u ON a.flags # b.flags = 0 WHERE a # b = 1 GROUP BY flag_bits # mask_bits HAVING a # b > 0",
                List.of(),
                pg.select("flagBits # maskBits")
                        .from("(SELECT a # b AS id FROM t) sub")
                        .join("u")
                        .on("a.flags # b.flags = 0")
                        .where("a # b = 1")
                        .groupBy("flagBits # maskBits")
                        .having("a # b > 0")
                        .build());
        assertSql("SELECT * FROM t JOIN LATERAL (SELECT t.flags # 2 AS bits) b ON true\n WHERE id = :id", List.of(7),
                pg.select("*").from("t").join("LATERAL (SELECT t.flags # 2 AS bits) b ON true").where(Filters.eq("id", 7)).build());

        final SqlBuilder query = pg.select("*").from("t");
        assertThrows(IllegalArgumentException.class, () -> query.crossJoin("LATERAL (SELECT t.flags # 2 AS bits) b ON true"));
        assertThrows(IllegalArgumentException.class, () -> query.orderBy("flagBits # 2 -- trailing comment"));
        assertEquals("SELECT * FROM t", query.build().query());

        for (final Dsl dsl : List.of(PSC, dialect("MySQL"))) {
            final SqlBuilder other = dsl.select("*").from("t");
            assertThrows(IllegalArgumentException.class, () -> other.orderBy("flagBits # 2"));
            assertEquals("SELECT * FROM t", other.build().query());
        }
    }

    @Test
    void testMapSelectionQualifiesOnlyOrdinaryColumns() {
        final Selection selection = Selection.builder(Map.class)
                .tableAlias("acct")
                .classAlias("record")
                .includedPropNames(List.of(" firstName ", "lastName AS label", "uid", "u\u0131d", "current_timestamp", "COUNT(*) AS amount"))
                .build();
        assertEquals("SELECT acct.first_name AS \"record.firstName\", acct.last_name AS \"record.label\", uid AS \"record.uid\", "
                + "acct.u\u0131d AS \"record.u\u0131d\", current_timestamp AS \"record.current_timestamp\", COUNT(*) AS \"record.amount\" FROM accounts acct",
                PSC.select(selection).from("accounts acct").build().query());
    }

    @Test
    void testFullSelectRechecksQuotedMappingsAcrossDialects() {
        final Dsl server = dialect("SQL Server");
        final Dsl postgres = dialect("PostgreSQL");
        final String sql = "SELECT [customer's name] AS \"name\" FROM quoted_column";
        // Both dialects reuse the projection with double-quoted result labels. Only SQL Server
        // treats the apostrophe inside the bracketed mapping as part of the identifier.
        assertSql(sql, List.of(), server.selectFrom(QuotedColumn.class).build());
        assertThrows(IllegalArgumentException.class, () -> postgres.selectFrom(QuotedColumn.class));
        assertSql(sql, List.of(), server.selectFrom(QuotedColumn.class).build());
    }

    @Test
    void testInlineAliasesCannotLeaveTheProjectionQuoted() {
        final int active = AbstractQueryBuilder.activeStringBuilderCounter.get();
        for (final Dsl dsl : List.of(dialect("SQL Server"), dialect("SQLite"))) {
            for (final String item : List.of("id AS [bad", "id AS label, other AS [bad")) {
                QueryTestSupport.assertRejectedProjection(dsl.select(item), query -> query.from("t"));
            }
            // selectFrom owns its builder until it returns. A failed projection must release it on the caller's behalf.
            final Selection invalid = Selection.builder(Account.class).includedPropNames(List.of("id AS [bad")).build();
            assertThrows(IllegalArgumentException.class, () -> dsl.selectFrom(invalid));
            assertEquals(active, AbstractQueryBuilder.activeStringBuilderCounter.get());

            assertSql("SELECT id AS [myLabel] FROM t WHERE id = :id", List.of(1), dsl.select("id AS [myLabel]").from("t").where(Filters.eq("id", 1)).build());
        }
        for (final Dsl dsl : List.of(dialect("PostgreSQL"), dialect("H2"))) {
            QueryTestSupport.assertRejectedProjection(dsl.select("id AS $$bad"), query -> query.from("t"));
        }
        QueryTestSupport.assertRejectedProjection(dialect("PostgreSQL").select("id AS $tag$bad"), query -> query.into("backup"));
        // The builder quotes a map alias itself. Its contents are label text, never SQL delimiters.
        assertEquals("SELECT id AS \"[myLabel\" FROM t", dialect("SQL Server").select(Map.of("id", "[myLabel")).from("t").build().query());
        QueryTestSupport.assertRejectedProjection(PSC.select(Map.of("'bad", "label")), query -> query.from("t"));
        assertEquals(active, AbstractQueryBuilder.activeStringBuilderCounter.get());
    }

    @Test
    void testUnfinishedColumnQuotesCannotConsumeLaterClausesOrBindings() {
        final SqlBuilder statement = NSC.update("t");
        assertThrows(IllegalArgumentException.class, () -> statement.set("price = price + '2"));
        assertThrows(IllegalArgumentException.class, () -> statement.set("price", 2, "\"amount", 3));
        assertSql("UPDATE t SET price = :price WHERE id = :id", List.of(4, 1), statement.set("price", 4).where(Filters.eq("id", 1)).build());

        final SqlBuilder query = PSC.select("id").from("t");
        assertThrows(IllegalArgumentException.class, () -> query.where(Filters.eq("coalesce(a, 'oops)", 1)));
        assertThrows(IllegalArgumentException.class, () -> query.groupBy("id", "'unfinished"));
        assertThrows(IllegalArgumentException.class, () -> query.orderBy("lower(\"name)"));
        assertSql("SELECT id FROM t WHERE id = ? ORDER BY coalesce(a, 'it''s ok')", List.of(5),
                query.where(Filters.eq("id", 5)).orderBy("coalesce(a, 'it''s ok')").build());

        final SqlBuilder server = dialect("SQL Server").select("id").from("#temp");
        assertThrows(IllegalArgumentException.class, () -> server.orderBy("#temp.[bad"));
        assertEquals("SELECT id FROM #temp ORDER BY #temp.[good]", server.orderBy("#temp.[good]").build().query());

        QueryTestSupport.assertRejectedProjection(PSC.insert("id", "'bad"), builder -> builder.into("t"));
    }

    @Test
    void testCompoundOrderByUsesTheBracketedOutputLabel() {
        for (final Dsl dsl : List.of(PSC, dialect("SQL Server"), dialect("SQLite"))) {
            assertEquals("SELECT id AS [myLabel] FROM a UNION SELECT id FROM b ORDER BY [myLabel] DESC",
                    dsl.select("id AS [myLabel]").from("a").union("SELECT id FROM b").orderByDesc("myLabel").build().query());
        }
        assertEquals("SELECT id AS [my]]Label] FROM a UNION ALL SELECT id FROM b ORDER BY [my]]Label]",
                dialect("SQL Server").select("id AS [my]]Label]").from("a").unionAllSelect(List.of("id")).from("b").orderBy("my]Label").build().query());

        // SQLite closes [...] at the first ']' (no ']]' escape), so [my]]Label] is not a valid single bracket label.
        assertEquals("SELECT id AS [my]]Label] FROM a UNION ALL SELECT id FROM b ORDER BY my]]Label",
                dialect("SQLite").select("id AS [my]]Label]").from("a").unionAllSelect(List.of("id")).from("b").orderBy("my]]Label").build().query());
        assertEquals("SELECT id AS [my]]Label] FROM a UNION ALL SELECT id FROM b ORDER BY my]Label",
                dialect("SQLite").select("id AS [my]]Label]").from("a").unionAllSelect(List.of("id")).from("b").orderBy("my]Label").build().query());
    }

    @Test
    void testDirectSortOverloadsRejectEmptyItemsBeforeAppendingTheDirection() {
        final SqlBuilder query = PSC.select("*").from("t");
        assertThrows(IllegalArgumentException.class, () -> query.groupBy("a, , b"));
        assertThrows(IllegalArgumentException.class, () -> query.groupBy("a,"));
        assertThrows(IllegalArgumentException.class, () -> query.groupByDesc(List.of("a", ",b")));
        assertThrows(IllegalArgumentException.class, () -> query.orderByAsc("a,"));
        assertThrows(IllegalArgumentException.class, () -> query.orderByDesc("a,"));
        assertThrows(IllegalArgumentException.class, () -> query.orderBy(Map.of("a,,b", SortDirection.ASC)));
        assertThrows(IllegalArgumentException.class, () -> query.append(new OrderBy("a,", SortDirection.DESC)));
        assertThrows(IllegalArgumentException.class, () -> query.append(new GroupBy("a,", SortDirection.DESC)));
        assertSql("SELECT * FROM t GROUP BY a, b ORDER BY coalesce(a, ',,'), b DESC", List.of(),
                query.groupBy("a, b").orderByDesc("coalesce(a, ',,'), b").build());

        final Dsl pg = dialect("PostgreSQL");
        assertEquals("SELECT * FROM t ORDER BY a # 1, b # 2 DESC", pg.select("*").from("t").orderByDesc("a # 1, b # 2").build().query());
        final SqlBuilder retry = pg.select("*").from("t");
        assertThrows(IllegalArgumentException.class, () -> retry.orderByDesc("a # 1,"));
        assertEquals("SELECT * FROM t ORDER BY a # 1 DESC", retry.orderByDesc("a # 1").build().query());

        // Subclass overrides of appendColumnName(String) that emit commas are also checked for empty items.
        final SqlBuilder custom = new SqlBuilder(PSC.sqlDialect()) {
            @Override
            protected void appendColumnName(final String propName) {
                if ("trailingComma".equals(propName)) {
                    _sb.append("a, ");
                } else {
                    super.appendColumnName(propName);
                }
            }
        };
        custom._op = com.landawn.abacus.util.OperationType.QUERY;
        custom._propOrColumnNames = List.of("*");
        custom.from("t");
        assertThrows(IllegalArgumentException.class, () -> custom.orderByDesc("trailingComma"));
        assertEquals("SELECT * FROM t ORDER BY id DESC", custom.orderByDesc("id").build().query());
    }

    @Test
    void testBlankMyBatisMarkersAreCommentsOnMySql() {
        final SqlBuilder query = dialect("MySQL").select("*").from("t");
        for (final String space : List.of("\u00a0", "\u2007", "\u202f")) {
            assertThrows(IllegalArgumentException.class, () -> query.orderBy("id #{" + space + "}"));
        }
        assertEquals("SELECT * FROM t ORDER BY id", query.orderBy("id").build().query());
    }

    @Test
    void testMappedColumnRejectionRollsBackAssignments() {
        final SqlBuilder update = NSC.update("t");
        assertThrows(IllegalArgumentException.class, () -> update.set(BrokenMapping.class));
        assertSql("UPDATE t SET name = :name WHERE id = :id", List.of("Bob", 1), update.set("name", "Bob").where(Filters.eq("id", 1)).build());

        final SqlBuilder mapped = NSC.update(BrokenMapping.class);
        assertThrows(IllegalArgumentException.class, () -> mapped.set("name", "Bob", "invalidName", "Alice"));
        assertSql("UPDATE broken_mapping SET name = :name", List.of("Carol"), mapped.set("name", "Carol").build());
        QueryTestSupport.assertRejectedProjection(PSC.insert("invalidName"), builder -> builder.into(BrokenMapping.class));
    }

    @Test
    void testNamedTuplesKeepCollidingColumnNamesDistinct() {
        final In pairs = new In(List.of("a.id", "b.id"),
                List.of(List.of(0, 100), List.of(1, 101), List.of(2, 102), List.of(3, 103), List.of(4, 104), List.of(5, 105)));
        assertSql(
                "SELECT 1 FROM events a, events b WHERE (a.id, b.id) IN ((:id1, :id1_2), (:id2, :id2_2), (:id3, :id3_2), "
                        + "(:id4, :id4_2), (:id5, :id5_2), (:id6, :id6_2))",
                List.of(0, 100, 1, 101, 2, 102, 3, 103, 4, 104, 5, 105), NSC.select("1").from("events a, events b").where(pairs).build());
    }

    @Test
    void testMappedColumnChecksApplyOnlyToRenderedProperties() {
        assertThrows(IllegalArgumentException.class, () -> NSC.selectFrom(BrokenMapping.class));
        assertSql("SELECT name AS \"name\" FROM broken_mapping", List.of(), NSC.selectFrom(BrokenMapping.class, Set.of("invalidName")).build());

        final SqlBuilder query = NSC.select("name").from(BrokenMapping.class, "r");
        assertThrows(IllegalArgumentException.class, () -> query.where(Filters.eq("invalidName", 1)));
        assertThrows(IllegalArgumentException.class, () -> query.where(Filters.eq("r.invalidName", 1)));
        assertThrows(IllegalArgumentException.class, () -> query.where("invalidName"));
        assertThrows(IllegalArgumentException.class, () -> query.where("UPPER(r.invalidName) IS NOT NULL"));
        assertThrows(IllegalArgumentException.class, () -> query.groupBy("invalidName"));
        assertThrows(IllegalArgumentException.class, () -> query.orderBy("r.invalidName"));
        assertSql("SELECT r.name AS \"name\" FROM broken_mapping r WHERE r.name = :name", List.of("Bob"), query.where(Filters.eq("name", "Bob")).build());

        QueryTestSupport.assertRejectedProjection(PSC.select("child"), builder -> builder.from(Parent.class));
        QueryTestSupport.assertRejectedProjection(PSC.select("child.invalidName"), builder -> builder.from(Parent.class));
    }

    private static Dsl dialect(final String name) {
        return Dsl.forDialect(NSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(name)).build());
    }

    public static class BrokenMapping {
        public String name;
        @Column("\"oops")
        public String invalidName;
    }

    public static class Parent {
        public BrokenMapping child;
    }

    public static class QuotedColumn {
        @Column("[customer's name]")
        public String name;
    }
}
