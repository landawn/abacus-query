package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.entity.Account;

class QueryBuilderDialectExpressionTest {

    @Test
    void testDefaultInsertSelectDetectsWildcardAfterAStandardString() {
        assertThrows(IllegalArgumentException.class, () -> PSC.select("'C:\\', t.*").into("target"));
    }

    @Test
    void testAliasedMapColumnsCannotSelectTwoAddressesFromTheSameRow() {
        final SqlBuilder query = PSC.select(Map.of("homeAddress.city", "home", "MAX(p.workAddress.city)", "office"));
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> query.from(AbstractQueryBuilderTest.SubEntityPerson.class, "p"));
        assertTrue(failure.getMessage().contains("homeAddress") && failure.getMessage().contains("workAddress"));
        assertEquals(0, query._sb.length());
        assertNull(query._entityClass);
        query.releaseResources();

        assertEquals("SELECT ad.city AS \"home\" FROM person p",
                PSC.select(Map.of("homeAddress.city", "home")).from(AbstractQueryBuilderTest.SubEntityPerson.class, "p").build().query());
    }

    @Test
    void testOracleAlternativeQuotesKeepAliasesCommasAndCommentsInsideLiterals() {
        for (final Dsl dsl : List.of(PSC, dialect(PSC, "Oracle"))) {
            for (final String literal : List.of("q'[it's   as   if firstName]'", "nQ'!don't -- as foo!'", "Q'{it's /* hi */ as foo}'", "q'!can't, firstName!'",
                    "q'[isn't #foo]'", "nq'<don't, AS lastName>'", "q''")) {
                final String item = literal + " AS label";
                assertSql("SELECT " + item + ", first_name AS fn FROM people", List.of(), dsl.select(item, "firstName AS fn").from("people").build());
                final SubQuery subQuery = Filters.subQuery("people", item, Filters.eq("isActive", 1));
                // The fallback ordinary-string reading can see a line comment after the apostrophe.
                // It protects the closing parenthesis with a newline outside the completed subquery.
                final String lineEnd = literal.contains("--") || literal.contains("#") ? "\n" : "";
                assertSql("SELECT id FROM t WHERE EXISTS (SELECT " + item + " FROM people WHERE is_active = ?" + lineEnd + ")", List.of(1),
                        dsl.select("id").from("t").where(Filters.exists(subQuery)).build());
            }
        }
    }

    @Test
    void testTypedStringsPreserveAliasesAndExposeFollowingComments() {
        for (final Dsl dsl : List.of(PSC, dialect(PSC, "PostgreSQL"))) {
            for (final String literal : List.of("q'ordinary'", "Nq'address'", "q'123'")) {
                assertSql("SELECT arr[" + literal + ", first_name] AS label FROM t", List.of(),
                        dsl.select("arr[" + literal + ", firstName] AS label").from("t").build());
                for (final String suffix : List.of(" -- tail", " /* note */")) {
                    final SqlBuilder builder = dsl.select(literal + suffix);
                    assertThrows(IllegalArgumentException.class, () -> builder.from("t"), literal + suffix);
                    builder.releaseResources();
                }
            }
        }

        final String prefix = "coalesce(" + "q'ordinary', ".repeat(2048);
        assertSql("SELECT " + prefix + "first_name) AS label FROM t", List.of(), PSC.select(prefix + "firstName) AS label").from("t").build());
    }

    @Test
    void testSkipAliasTriviaMysqlDoubleHashLoneCrAndPostgresHashOperator() {
        final Dsl mysql = dialect(PSC, "MySQL");
        final Dsl sqlite = dialect(PSC, "SQLite");
        final Dsl pg = dialect(PSC, "PostgreSQL");

        // MySQL "## comment\n" is skipped as trivia before JOIN, so primary alias 'a' is inferred.
        assertEquals("SELECT a.first_name AS `firstName` FROM account a ANY ## comment\n JOIN orders o ON a.id = o.account_id",
                mysql.select("firstName").from("account a ANY ## comment\n JOIN orders o ON a.id = o.account_id", Account.class).build().query());

        // Lone '\r' does not terminate MySQL '#' comments or SQLite '--' comments, so JOIN after '\r' stays inside the comment.
        assertEquals("SELECT first_name AS `firstName` FROM account AS a ANY # note\rJOIN\n, orders o",
                mysql.select("firstName").from("account AS a ANY # note\rJOIN\n, orders o", Account.class).build().query());
        assertEquals("SELECT a.first_name AS `firstName` FROM account AS a ANY # note\nJOIN orders o ON a.id = o.account_id",
                mysql.select("firstName").from("account AS a ANY # note\nJOIN orders o ON a.id = o.account_id", Account.class).build().query());

        assertEquals("SELECT first_name AS \"firstName\" FROM account AS a ANY -- note\rJOIN\n, orders o",
                sqlite.select("firstName").from("account AS a ANY -- note\rJOIN\n, orders o", Account.class).build().query());
        assertEquals("SELECT a.first_name AS \"firstName\" FROM account AS a ANY -- note\nJOIN orders o ON a.id = o.account_id",
                sqlite.select("firstName").from("account AS a ANY -- note\nJOIN orders o ON a.id = o.account_id", Account.class).build().query());

        // PostgreSQL treats '#' as an operator (never a comment), stopping JOIN lookahead before '#'.
        assertEquals("SELECT first_name AS \"firstName\" FROM account AS a ANY # note\nJOIN orders o ON a.id = o.account_id",
                pg.select("firstName").from("account AS a ANY # note\nJOIN orders o ON a.id = o.account_id", Account.class).build().query());
        // Contrast: PostgreSQL terminates '--' at lone '\r', so JOIN is visible and alias 'a' is inferred
        // (appendSqlFragment still appends '\n' fail-safely because LIMIT_STYLE checks endsInDialectLineComment).
        assertEquals("SELECT a.first_name AS \"firstName\" FROM account AS a ANY -- note\rJOIN orders o ON a.id = o.account_id\n",
                pg.select("firstName").from("account AS a ANY -- note\rJOIN orders o ON a.id = o.account_id", Account.class).build().query());
    }

    @Test
    void testCheckDialectPredicateRejectsSqlExpressionSubclassWithClauseOperator() {
        final Dsl h2 = dialect(PSC, "H2");
        final Dsl mysql = dialect(PSC, "MySQL");

        final SqlExpression h2WhereExpr = new SqlExpression("a = 1 // comment") {
            @Override
            public Operator operator() {
                return Operator.WHERE;
            }
        };
        final SqlExpression mysqlWhereExpr = new SqlExpression("--1 = 1") {
            @Override
            public Operator operator() {
                return Operator.WHERE;
            }
        };

        assertThrows(IllegalArgumentException.class, () -> h2.select("*").from("t").where(h2WhereExpr));
        assertThrows(IllegalArgumentException.class, () -> h2.select("*").from("t").join("u").on(h2WhereExpr));
        assertThrows(IllegalArgumentException.class, () -> mysql.select("*").from("t").where(mysqlWhereExpr));
        assertThrows(IllegalArgumentException.class, () -> mysql.select("*").from("t").join("u").on(mysqlWhereExpr));

        // Plain SqlExpression (Operator.EMPTY) with the same literals remains accepted on each dialect.
        assertEquals("SELECT * FROM t WHERE a = 1 // comment\n", h2.select("*").from("t").where(Filters.expr("a = 1 // comment")).build().query());
        assertEquals("SELECT * FROM t WHERE - -1 = 1", mysql.select("*").from("t").where(Filters.expr("--1 = 1")).build().query());
    }

    @Test
    void testSkipQuotedTextOrCommentHandlesTripleHashRunAndSqliteLoneCr() throws Exception {
        final Method skip = AbstractQueryBuilder.class.getDeclaredMethod("skipQuotedTextOrComment", String.class, int.class, SqlParser.QuoteScanMemo.class);
        skip.setAccessible(true);

        for (final Dsl dsl : List.of(PSC, dialect(PSC, "Oracle"), dialect(PSC, "H2"))) {
            final SqlBuilder b = dsl.select("1");
            try {
                assertEquals(13, (Integer) skip.invoke(b, "a ### comment\nb", 2, null));
                assertEquals(13, (Integer) skip.invoke(b, "a ### comment\rb\nc", 2, null));
                // Exact "##" pair is consumed as a two-char unit rather than a hash line comment.
                assertEquals(4, (Integer) skip.invoke(b, "a ## b", 2, null));
            } finally {
                b.releaseResources();
            }
        }

        final SqlBuilder sqlite = dialect(PSC, "SQLite").select("1");
        try {
            assertEquals(15, (Integer) skip.invoke(sqlite, "a ### comment\rb\nc", 2, null));
            assertEquals(15, (Integer) skip.invoke(sqlite, "a ### comment\rb", 2, null));
        } finally {
            sqlite.releaseResources();
        }

        final SqlBuilder pg = dialect(PSC, "PostgreSQL").select("1");
        try {
            assertEquals(2, (Integer) skip.invoke(pg, "a ### comment\nb", 2, null));
        } finally {
            pg.releaseResources();
        }
    }

    @Test
    void testSqlServerTempIdentifierInVisitExpressionColumnsAndDetector() throws Exception {
        final Dsl sqlServer = dialect(PSC, "SQL Server");

        // SQL Server expressions containing #tmp / ##global are emitted verbatim and must not pull sub-entity tables into FROM.
        assertEquals("SELECT a.id AS \"id\", COALESCE(#tmp.name, devices.name) AS label FROM account a",
                sqlServer.selectFrom(
                        Selection.builder(Account.class).tableAlias("a").includedPropNames(List.of("id", "COALESCE(#tmp.name, devices.name) AS label")).build())
                        .build()
                        .query());
        assertEquals("SELECT a.id AS \"id\", COALESCE(##global.name, devices.name) AS label FROM account a", sqlServer.selectFrom(
                Selection.builder(Account.class).tableAlias("a").includedPropNames(List.of("id", "COALESCE(##global.name, devices.name) AS label")).build())
                .build()
                .query());
        // Contrast: without a temp table identifier, devices.name pulls the device sub-entity table into FROM.
        assertEquals("SELECT a.id AS \"id\", COALESCE(a.first_name, device.name) AS label FROM account a, device", sqlServer.selectFrom(
                Selection.builder(Account.class).tableAlias("a").includedPropNames(List.of("id", "COALESCE(a.firstName, devices.name) AS label")).build())
                .build()
                .query());

        final Method containsTemp = AbstractQueryBuilder.class.getDeclaredMethod("containsSqlServerTempIdentifier", String.class);
        containsTemp.setAccessible(true);
        assertFalse((Boolean) containsTemp.invoke(null, "/* /* */ #tmp */"));
        assertFalse((Boolean) containsTemp.invoke(null, "###tmp"));
        assertTrue((Boolean) containsTemp.invoke(null, "### #tmp"));
        assertTrue((Boolean) containsTemp.invoke(null, "a # #tmp"));
        assertTrue((Boolean) containsTemp.invoke(null, "##tmp"));
        assertTrue((Boolean) containsTemp.invoke(null, "'C:\\' + #t.name"));
    }

    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }
}
