package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.condition.GroupBy;
import com.landawn.abacus.query.condition.OrderBy;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.OperationType;

class QueryBuilderOrderingTest {

    @Test
    void testRendersEmptyListItemLoneCrOnMysqlSqliteAndDollarQuotesOnPostgresH2() {
        final Dsl mysql = dialect(PSC, "MySQL");
        final Dsl sqlite = dialect(PSC, "SQLite");
        final Dsl pg = dialect(PSC, "PostgreSQL");
        final Dsl h2 = dialect(PSC, "H2");

        // MySQL lone '\r' does not end '#' / '##' comments, leaving an empty sort item between the commas.
        assertThrows(IllegalArgumentException.class, () -> mysql.select("a").from("t").append(Filters.orderBy(Filters.expr("a, # note\r b\n, c"))));
        assertThrows(IllegalArgumentException.class, () -> mysql.select("a").from("t").append(Filters.orderBy(Filters.expr("a, ## note\r b\n, c"))));
        assertEquals("SELECT a FROM t ORDER BY a, # note\n b, c",
                mysql.select("a").from("t").append(Filters.orderBy(Filters.expr("a, # note\n b, c"))).build().query());

        // SQLite lone '\r' does not end '--' comments, leaving an empty sort item when the expression is emitted verbatim.
        assertThrows(IllegalArgumentException.class,
                () -> sqlite.select("a").from("t").append(Filters.orderBy(Filters.expr("'a\\'' || 'b\\'', -- note\r b\n, c"))));
        assertEquals("SELECT a FROM t ORDER BY 'a\\'' || 'b\\'', -- note\n b, c",
                sqlite.select("a").from("t").append(Filters.orderBy(Filters.expr("'a\\'' || 'b\\'', -- note\n b, c"))).build().query());

        // PostgreSQL and H2 dollar-quoted commas belong to the literal, while unquoted empty slots stay rejected.
        assertEquals("SELECT a FROM t ORDER BY $$a, , b$$", pg.select("a").from("t").append(Filters.orderBy(Filters.expr("$$a, , b$$"))).build().query());
        assertEquals("SELECT a FROM t ORDER BY $tag$a, , b$tag$",
                pg.select("a").from("t").append(Filters.orderBy(Filters.expr("$tag$a, , b$tag$"))).build().query());
        assertThrows(IllegalArgumentException.class, () -> pg.select("a").from("t").append(Filters.orderBy(Filters.expr("$$a,b$$, , c"))));

        assertEquals("SELECT a FROM t ORDER BY $$a, , b$$", h2.select("a").from("t").append(Filters.orderBy(Filters.expr("$$a, , b$$"))).build().query());
        assertThrows(IllegalArgumentException.class, () -> h2.select("a").from("t").append(Filters.orderBy(Filters.expr("$$a,b$$, , c"))));
    }

    @Test
    void testOperatorsAndDirectedKeysSurviveOnlyInTheIntendedDialect() {
        final Dsl pg = dialect("PostgreSQL");
        for (final String literal : List.of("'a'\n'b'", "$$a  b$$", "'C:\\'")) {
            assertEquals("SELECT * FROM t WHERE first_name # other_col = " + literal,
                    pg.select("*").from("t").where("firstName # otherCol = " + literal).build().query());
        }
        assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").append(new OrderBy("#tmp ## x", SortDirection.DESC)));
        assertEquals("SELECT * FROM t ORDER BY #temp.id DESC",
                dialect("SQL Server").select("*").from("t").append(new OrderBy("#temp.id", SortDirection.DESC)).build().query());
    }

    @Test
    void testRenderedSortKeysSurviveAsKeysOrFailBeforeBuild() {
        for (final String product : List.of("MySQL", "Oracle", "H2", "SQLite", "DB2")) {
            final Dsl dsl = dialect(product);
            final SqlBuilder builder = dsl.select("*").from("t");
            assertThrows(IllegalArgumentException.class, () -> builder.append(new OrderBy("#tmp ## x", SortDirection.DESC)), product);
            assertThrows(IllegalArgumentException.class, () -> builder.append(new GroupBy("#tmp ## x", SortDirection.DESC)), product);
            assertEquals("SELECT * FROM t ORDER BY id", builder.orderBy("id").build().query());
        }
        assertThrows(IllegalArgumentException.class, () -> dialect("MySQL").select("*").from("t").append(new OrderBy("##tmp ## x", SortDirection.DESC)));
        assertTrue(PSC.select("*").from("t").append(new OrderBy("COALESCE(col, '#none')", "desc")).build().query().endsWith(", desc"));
        final Map<String, SortDirection> keys = new java.util.LinkedHashMap<>();
        keys.put("COALESCE(col, '#none')", SortDirection.ASC);
        keys.put("desc", SortDirection.ASC);
        assertTrue(PSC.select("*").from("t").append(new OrderBy(keys)).build().query().endsWith(", desc ASC"));
    }

    @Test
    void testMysqlSortValidationAlignsItemsAcrossHashCommentCommas() {
        final Dsl my = dialect("MySQL");
        assertThrows(IllegalArgumentException.class, () -> my.select("*").from("t").append(new OrderBy(Filters.expr("a ## c1, b\n, ## c2\n DESC"))));
        assertThrows(IllegalArgumentException.class, () -> my.select("*").from("t").append(new OrderBy(Filters.expr("a # c1, b\n, # c2\n NULLS LAST"))));
        assertThrows(IllegalArgumentException.class, () -> my.select("*").from("t").append(new OrderBy(Filters.expr("#{x, jdbcType=VARCHAR}, #gone\n DESC"))));
        assertThrows(IllegalArgumentException.class, () -> my.select("*").from("t").append(new GroupBy(Filters.expr("#{x, jdbcType=VARCHAR}, #gone\n DESC"))));
        assertThrows(IllegalArgumentException.class,
                () -> my.select("*").from("t").append(new OrderBy(Filters.expr("#{a, jdbcType=VARCHAR}#{b, jdbcType=INTEGER}, ## gone\n NULLS LAST"))));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").append(new OrderBy(Filters.expr("#{x, jdbcType=VARCHAR}, #gone\n DESC"))));
        assertTrue(my.select("*").from("t").append(new OrderBy(Filters.expr("a ## c1, b\n, desc"))).build().query().endsWith(", desc"));
        assertTrue(my.select("*").from("t").append(new OrderBy(Filters.expr("#{x, jdbcType=VARCHAR}, desc"))).build().query().endsWith(", desc"));
        assertTrue(
                my.select("*").from("t").append(new OrderBy(Filters.expr("a = #{x, jdbcType=VARCHAR} ## c1, b\n, desc"))).build().query().endsWith(", desc"));

        // MySQL and MariaDB treat '$' as an identifier character (not dollar-quoting), and brackets/q'...' are not quotes.
        for (final String product : List.of("MySQL", "MariaDB")) {
            final Dsl dsl = dialect(product);
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").append(new OrderBy(Filters.expr("$$first, $$second, #gone\n DESC"))),
                    product);
            assertThrows(IllegalArgumentException.class,
                    () -> dsl.select("*").from("t").append(new GroupBy(Filters.expr("$tag$first, $tag$second, #gone\n ASC"))), product);
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").append(new OrderBy(Filters.expr("[a, b], #gone\n DESC"))), product);
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").append(new OrderBy(Filters.expr("q'[a, b]', #gone\n DESC"))), product);
            assertTrue(dsl.select("*").from("t").append(new OrderBy(Filters.expr("$$first, $$second, desc, b #note"))).build().query().contains(", desc,"));
        }

        // Mixed ${...}#{...} markers stay aligned across both MySQL/MariaDB and generic dialects.
        for (final Dsl dsl : List.of(my, dialect("MariaDB"), PSC)) {
            assertThrows(IllegalArgumentException.class,
                    () -> dsl.select("*").from("t").append(new OrderBy(Filters.expr("${prefix}#{x, jdbcType=INTEGER}, #gone\n DESC"))));
            assertThrows(IllegalArgumentException.class,
                    () -> dsl.select("*").from("t").append(new GroupBy(Filters.expr("${prefix}#{x, jdbcType=INTEGER}, #gone\n DESC"))));
            assertTrue(dsl.select("*")
                    .from("t")
                    .append(new OrderBy(Filters.expr("${prefix}#{x, jdbcType=INTEGER}, desc, b #note")))
                    .build()
                    .query()
                    .contains(", desc,"));
        }
    }

    @Test
    void testCompoundOrderByPrefersAResultLabelOverAnEntityExpansion() {
        // The subclass path decides whether to expand a sub-entity before calling the single-column sort hook.
        final SqlBuilder builder = new SqlBuilder(PSC.sqlDialect()) {
        };
        builder._op = OperationType.QUERY;
        builder._propOrColumnNames = List.of("id AS devices");
        QueryTestSupport.assertSql("SELECT acc.id AS devices FROM account acc UNION SELECT 1 ORDER BY devices DESC", List.of(),
                builder.from(Account.class).union("SELECT 1").orderBy("devices", SortDirection.DESC).build());
    }

    @Test
    void testCompoundOrderingUsesTheExactEmittedLabel() {
        final Dsl pg = dialect("PostgreSQL");
        for (final String name : List.of("a\\", "a\\\\", "a\\\\\\")) {
            final String order = pg.select(Map.of("1", name)).from("t").union("SELECT 1 FROM u").orderBy(name).build().query();
            assertTrue(order.endsWith("ORDER BY \"" + name + "\""), order);
        }
        for (final String column : List.of("\"a\\\\\" AS x", "\"a\\\"\"b\" AS x")) {
            final String order = pg.select(column, "firstName").from("t").union("SELECT 1, first_name FROM u").orderBy("firstName").build().query();
            assertTrue(order.endsWith("ORDER BY \"firstName\""), order);
        }
    }

    @Test
    void testProjectionForLabelScanAcrossDialectBranches() {
        final Dsl mysql = dialect(PSC, "MySQL");
        final Dsl h2 = dialect(PSC, "H2");
        final Dsl sqlServer = dialect(PSC, "SQL Server");
        final Dsl pg = dialect(PSC, "PostgreSQL");
        final Dsl sqlite = dialect(PSC, "SQLite");

        // MySQL backtick identifier containing trailing backslash does not swallow "AS myLabel".
        assertEquals("SELECT `a\\` AS myLabel FROM t UNION SELECT 1 FROM t ORDER BY myLabel",
                mysql.select("`a\\` AS myLabel").from("t").union(mysql.select("1").from("t")).orderBy("myLabel").build().query());

        // H2 '//' comment containing "FROM" does not terminate projection label scanning early.
        assertEquals("SELECT DISTINCT // FROM fake\n a AS myLabel FROM t UNION SELECT 1 FROM t ORDER BY myLabel",
                h2.select("a AS myLabel")
                        .selectModifier("DISTINCT // FROM fake\n")
                        .from("t")
                        .union(h2.select("1").from("t"))
                        .orderBy("myLabel")
                        .build()
                        .query());

        // SQL Server '#tmp' and '##tmp' identifiers in projection are not misread as MySQL hash comments.
        assertEquals("SELECT #tmp.col AS myLabel FROM #tmp UNION SELECT 1 FROM #tmp ORDER BY myLabel",
                sqlServer.select("#tmp.col AS myLabel").from("#tmp").union(sqlServer.select("1").from("#tmp")).orderBy("myLabel").build().query());
        assertEquals("SELECT ##tmp.col AS myLabel FROM ##tmp UNION SELECT 1 FROM ##tmp ORDER BY myLabel",
                sqlServer.select("##tmp.col AS myLabel").from("##tmp").union(sqlServer.select("1").from("##tmp")).orderBy("myLabel").build().query());

        // PostgreSQL '#' operator in projection (DISTINCT ON and selectModifier): without masking '#' -> '+',
        // the generic tokenizer would swallow '# b)' as a hash comment and leave '(' unclosed, hiding 'myLabel'.
        assertEquals("SELECT DISTINCT ON (a # b\n) a AS myLabel FROM t UNION SELECT 1 FROM t ORDER BY myLabel",
                pg.select("a AS myLabel").distinctOn("a # b").from("t").union(pg.select("1").from("t")).orderBy("myLabel").build().query());
        assertEquals("SELECT DISTINCT ON (a # b)\n a AS myLabel FROM t UNION SELECT 1 FROM t ORDER BY myLabel",
                pg.select("a AS myLabel").selectModifier("DISTINCT ON (a # b)").from("t").union(pg.select("1").from("t")).orderBy("myLabel").build().query());

        // MySQL/SQLite lone '\r' inside '--' / '#' line comments keeps "FROM fake" inside the comment.
        assertEquals("SELECT DISTINCT -- c\rFROM fake\n a AS myLabel FROM t UNION SELECT 1 FROM t ORDER BY myLabel",
                mysql.select("a AS myLabel")
                        .selectModifier("DISTINCT -- c\rFROM fake\n")
                        .from("t")
                        .union(mysql.select("1").from("t"))
                        .orderBy("myLabel")
                        .build()
                        .query());
        assertEquals("SELECT DISTINCT # c\rFROM fake\n a AS myLabel FROM t UNION SELECT 1 FROM t ORDER BY myLabel",
                mysql.select("a AS myLabel")
                        .selectModifier("DISTINCT # c\rFROM fake\n")
                        .from("t")
                        .union(mysql.select("1").from("t"))
                        .orderBy("myLabel")
                        .build()
                        .query());
        assertEquals("SELECT DISTINCT -- c\rFROM fake\n a AS myLabel FROM t UNION SELECT 1 FROM t ORDER BY myLabel",
                sqlite.select("a AS myLabel")
                        .selectModifier("DISTINCT -- c\rFROM fake\n")
                        .from("t")
                        .union(sqlite.select("1").from("t"))
                        .orderBy("myLabel")
                        .build()
                        .query());
    }

    @Test
    void testCompoundOrderingUnescapesBackslashesAcrossNonMysqlQuoteStyles() {
        final Dsl pg = dialect("PostgreSQL");
        final Dsl ms = dialect("SQL Server");
        final Dsl pgBacktick = Dsl.forDialect(pg.sqlDialect().toBuilder().identifierQuote(SqlDialect.IdentifierQuote.BACKTICK).build());

        for (final String name : List.of("a\\", "a\\\\")) {
            final String msOrder = ms.select(Map.of("1", name)).from("t").union("SELECT 1 FROM u").orderBy(name).build().query();
            assertTrue(msOrder.endsWith("ORDER BY \"" + name + "\""), msOrder);
            final String btOrder = pgBacktick.select(Map.of("1", name)).from("t").union("SELECT 1 FROM u").orderBy(name).build().query();
            assertTrue(btOrder.endsWith("ORDER BY `" + name + "`"), btOrder);
        }

        // Even when an emitted label uses the other quote character (e.g., `a\` on a double-quote dialect or "a\" on a
        // backtick dialect), firstOperandResultColumns must undo the backslash doubling introduced by projectionForLabelScan.
        final SqlBuilder pgWithBacktickAlias = pg.select(Map.of("1", "a\\")).from("t");
        final SqlBuilder pgBacktickWithDoubleAlias = pgBacktick.select(Map.of("1", "a\\")).from("t");
        try {
            final int qStart = pgWithBacktickAlias._sb.indexOf("\"a\\\"");
            pgWithBacktickAlias._sb.replace(qStart, qStart + 4, "`a\\`");
            pgWithBacktickAlias.union("SELECT 1 FROM u").orderBy("`a\\`");
            assertTrue(pgWithBacktickAlias._propColumnNameMap.containsKey("`a\\`"));
            assertFalse(pgWithBacktickAlias._propColumnNameMap.containsKey("`a\\\\`"));
            assertEquals("`a\\`", pgWithBacktickAlias._propColumnNameMap.get("`a\\`").columnName());
            assertTrue(pgWithBacktickAlias.build().query().endsWith("ORDER BY `a\\`"));

            final int btStart = pgBacktickWithDoubleAlias._sb.indexOf("`a\\`");
            pgBacktickWithDoubleAlias._sb.replace(btStart, btStart + 4, "\"a\\\"");
            pgBacktickWithDoubleAlias.union("SELECT 1 FROM u").orderBy("a\\");
            // PostgreSQL recognizes "..." as an identifier quote even when configured with BACKTICK for generated aliases,
            // so "a\" unquotes to key "a\" while keeping its un-doubled emitted label "\"a\\\"".
            assertTrue(pgBacktickWithDoubleAlias._propColumnNameMap.containsKey("a\\"));
            assertFalse(pgBacktickWithDoubleAlias._propColumnNameMap.containsKey("a\\\\"));
            assertEquals("\"a\\\"", pgBacktickWithDoubleAlias._propColumnNameMap.get("a\\").columnName());
            assertTrue(pgBacktickWithDoubleAlias.build().query().endsWith("ORDER BY \"a\\\""));
        } finally {
            pgWithBacktickAlias.releaseResources();
            pgBacktickWithDoubleAlias.releaseResources();
        }
    }

    private static Dsl dialect(final String product) {
        return Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }
}
