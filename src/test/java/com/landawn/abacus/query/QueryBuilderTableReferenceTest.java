package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.condition.Exists;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.entity.Account;

class QueryBuilderTableReferenceTest {
    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    @Test
    void testBracketIdentifiersKeepAliasesOutsideQuotedNames() {
        final Dsl sqlServer = dialect(PSC, "SQL Server");
        for (final Dsl dsl : List.of(PSC, sqlServer)) {
            for (final String name : List.of("[a]]  as  b]", "[:$x]]  as  b]", "[?x]]  as  b]", "t.[?]]  as  b]", "t. [:\u2160]]  as  b]")) {
                assertEquals("SELECT " + name + " AS outputName FROM t", dsl.select(name + " AS outputName").from("t").build().query(), name);
            }
        }

        // With an explicit bracket-identifier dialect even a marker-like prefix belongs to the name.
        for (final Dsl dsl : List.of(sqlServer, dialect(PSC, "SQLite"))) {
            for (final String name : List.of("[:x'  as  b]", "[? '  as  b]")) {
                assertEquals("SELECT " + name + " AS outputName FROM t", dsl.select(name + " AS outputName").from("t").build().query(), name);
            }
        }
    }

    @Test
    void testCommentOnlyTablesAndAliasesAreRejectedBeforeConsumingTheQuery() {
        final SqlBuilder select = PSC.select("id");
        final SqlBuilder child = PSC.select("id").from("people").where(Filters.eq("active", 1));
        final SqlBuilder insert = NSC.insert("id");

        for (final String comment : List.of("-- old", " /* old */ ", "-- old\n/* table */")) {
            assertThrows(IllegalArgumentException.class, () -> select.from(comment));
            assertThrows(IllegalArgumentException.class, () -> select.from(List.of("users", comment)));
            assertThrows(IllegalArgumentException.class, () -> select.from(child, comment));
            assertThrows(IllegalArgumentException.class, () -> insert.into(comment));
            assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(comment));
            assertThrows(IllegalArgumentException.class, () -> PSC.update(comment, Account.class));
        }

        assertSql("SELECT id FROM (SELECT id FROM people WHERE active = ?) p", List.of(1), select.from(child, "p").build());
        assertSql("INSERT INTO archive (id) VALUES (:id)", List.of(), insert.into("archive").build());
    }

    @Test
    void testInsertSelectKeepsSubscriptCommasOutOfTheTargetColumnList() {
        for (final Dsl dsl : List.of(PSC, dialect(PSC, "PostgreSQL"))) {
            for (final String expression : List.of("arr['] ,  b']", "arr[1] ['] ,  b']", "arr[:\u2160, '] , b']")) {
                final String projection = expression + " AS outputAlias, firstName AS name";
                assertEquals("INSERT INTO archive (" + expression + ", first_name) SELECT " + expression + " AS outputAlias, first_name AS name FROM t",
                        dsl.select(projection).into("archive").from("t").build().query(), expression);
            }
            // The same marker-led group without a column is one expression. Its explicit alias supplies the destination.
            assertSql("INSERT INTO archive (output_alias, first_name) SELECT [:\u2160, '] , b'] AS outputAlias, first_name AS name FROM t", List.of(),
                    dsl.select("[:\u2160, '] , b'] AS outputAlias, firstName AS name").into("archive").from("t").build());
        }
    }

    @Test
    void testLeadingCommentsCanHideTheEntireTableReference() {
        final Dsl mysql = dialect(PSC, "MySQL");
        final Dsl h2 = dialect(PSC, "H2");
        final SqlBuilder select = mysql.select("*");
        assertThrows(IllegalArgumentException.class, () -> select.from("/* old */ #hidden\rt"));
        assertThrows(IllegalArgumentException.class, () -> h2.update("// old"));
        assertThrows(IllegalArgumentException.class, () -> mysql.deleteFrom("#old"));
        assertEquals("SELECT * FROM # old\nt", select.from("# old\nt").build().query());
        assertEquals("SELECT * FROM #temp", dialect(PSC, "SQL Server").select("*").from("#temp").build().query());
        assertEquals("SELECT * FROM /* source */ \"--\"", PSC.select("*").from("/* source */ \"--\"").build().query());
        assertEquals("SELECT * FROM /* old */ t -- note\n", PSC.select("*").from("/* old */ t -- note").build().query());

        final String nested = "/* outer /* inner */ still hidden */";
        for (final String product : List.of("PostgreSQL", "SQL Server", "H2", "DB2")) {
            final SqlBuilder query = dialect(PSC, product).select("id");
            assertThrows(IllegalArgumentException.class, () -> query.from(nested), product);
            assertSql("SELECT id FROM " + nested + " t", List.of(), query.from(nested + " t").build());
        }
    }

    @Test
    void testMysqlSubtractionDoesNotHideAChildParameter() {
        for (final Dsl base : List.of(NSC, Dsl.MSC)) {
            assertChildBinding(dialect(base, "MySQL"), "u JOIN v ON u.n--1 = v.n", "");
        }
    }

    @Test
    void testNestedCommentsCannotSupplyAJoinConnector() {
        final String table = "u /* outside /* inside */ ON ignored */";
        for (final String product : List.of("PostgreSQL", "SQL Server", "H2", "DB2")) {
            final SqlBuilder query = dialect(PSC, product).select("*").from("t").join(table);
            assertThrows(IllegalStateException.class, query::build);
            assertSql("SELECT * FROM t JOIN " + table + " ON t.id = u.id", List.of(), query.on("t.id = u.id").build());
        }
    }

    @Test
    void testRenamesFollowDialectLineEndings() {
        for (final Dsl base : List.of(NSC, Dsl.MSC)) {
            final String token = base == NSC ? ":id" : "#{id}";
            for (final String product : List.of("MySQL", "MariaDB", "SQLite")) {
                final Dsl dsl = dialect(base, product);
                assertChildBinding(dsl, "u -- note\r keep " + token, "\n");
            }
        }
    }

    @Test
    void testSubscriptAliasesRespectUnicodeAndChainedGroups() {
        for (final String expression : List.of("\uD835\uDC00[']  as  b']", "e\u0301q[']  as  b']", "[:\u2160, ']  as  b']", "[?, ']  as  b']",
                "matrix[1][']  as  b']", "matrix[1] [2] [']  as  b']")) {
            final String projection = expression + " AS outputName";
            final String select = "SELECT " + projection + " FROM t";
            assertEquals(select, PSC.select(projection).from("t").build().query(), expression);
            assertEquals(select, dialect(PSC, "PostgreSQL").select(projection).from("t").build().query(), expression);
            final SubQuery child = new SubQuery("t", projection, null);
            assertEquals("SELECT x FROM u WHERE EXISTS (" + select + ")", PSC.select("x").from("u").where(new Exists(child)).build().query(), expression);
        }
    }

    private static void assertChildBinding(final Dsl dsl, final String table, final String lineEnd) {
        final boolean named = dsl.sqlDialect().sqlPolicy() == SqlDialect.SqlPolicy.NAMED_SQL;
        final String first = named ? ":id" : "#{id}";
        final String second = named ? ":id_2" : "#{id_2}";
        final SqlBuilder child = dsl.select("id").from(table).where(Filters.eq("id", 2));
        assertSql("SELECT id FROM t WHERE id = " + first + " UNION SELECT id FROM " + table + lineEnd + " WHERE id = " + second, List.of(1, 2),
                dsl.select("id").from("t").where(Filters.eq("id", 1)).union(child).build());
    }
}
