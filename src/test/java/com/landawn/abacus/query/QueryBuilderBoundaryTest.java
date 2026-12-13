package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.query.condition.And;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.GroupBy;
import com.landawn.abacus.query.condition.Limit;
import com.landawn.abacus.query.condition.OrderBy;
import com.landawn.abacus.query.entity.Account;

class QueryBuilderBoundaryTest {
    @Test
    void duplicateMappedSetColumnsRollBackBeforeRetry() {
        final SqlBuilder builder = PSC.update("profile", AbstractQueryBuilderTest.DivergentColumnProfile.class);
        assertThrows(IllegalArgumentException.class, () -> builder.set(List.of("fullName", "f_name")));
        assertEquals("UPDATE profile SET f_name = ?, id = id + 1", builder.set(List.of("fullName", "id = id + 1")).build().query());
    }

    @Test
    void booleanRenderingPreservesSubclassDispatchAndSingleOperandJunctions() {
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
    void selfSeedingAndCollidingCustomTokens() {
        final SqlBuilder query = Dsl.NSC.select("*").from("u").where(Filters.eq("id", 1));
        assertThrows(IllegalArgumentException.class, () -> query.seedNamedParameterOccurrences(query));
        assertEquals("SELECT * FROM u WHERE id = :id", query.build().query());

        final Dsl custom = Dsl.forDialect(
                Dsl.NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> sql.append('@').append(name.endsWith("_2") ? name : "shared")).build());
        final var predicate = Filters.and(Filters.eq("a", 1), Filters.eq("b", 2));
        final String sql = custom.select("*").from("t").where(predicate).union(custom.select("*").from("u").where(predicate)).build().query();
        assertTrue(sql.endsWith("WHERE (a = @a_2) AND (b = @a_2)"), sql);
    }

    @Test
    void tableMappingsAreCheckedForImplicitAndExplicitQualifiers() {
        assertThrows(IllegalArgumentException.class, () -> PSC.select("child.id").from(Parent.class));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("p.child.id").from(Parent.class, "p"));
        assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(InvalidChild.class));
        assertThrows(IllegalArgumentException.class, () -> PSC.update(InvalidChild.class, java.util.Set.of()));
        assertThrows(IllegalArgumentException.class, () -> PSC.selectCountFrom(InvalidChild.class));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").innerJoin(PaddedTable.class, "p"));
        final SqlBuilder into = PSC.select("id", "a.devices.name").into(Account.class);
        try {
            assertThrows(IllegalArgumentException.class, () -> into.from("t a"));
        } finally {
            into.releaseResources();
        }
    }

    @Table(name = " addresses ")
    public static class PaddedTable {
        public int id;
    }

    @Table(name = "/* old */", alias = "c")
    public static class InvalidChild {
        public int id;
    }

    @Table(name = "parents")
    public static class Parent {
        public int id;
        public InvalidChild child;
    }

    private static Dsl dialect(final String product) {
        return Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static String rawClause(final Dsl dsl, final String clause) {
        return dsl.select("id").from("t").where(Filters.exists(Filters.subQuery("u", List.of("id"), clause))).build().query();
    }

    @Test
    void rawClausesRetainOnlyLiteralMarkers() {
        for (final String marker : List.of("?", ":id", "#{id}")) {
            for (final String product : List.of("MySQL", "MariaDB")) {
                assertThrows(IllegalArgumentException.class, () -> rawClause(dialect(product), "WHERE $$total = " + marker + " AND $$tax > 0"));
            }
            assertThrows(IllegalArgumentException.class, () -> rawClause(dialect("H2"), "WHERE $a$ = " + marker + " AND $a$ > 0"));
            assertThrows(IllegalArgumentException.class, () -> rawClause(dialect("Oracle"), "WHERE x=1 /* /* */ AND id = " + marker + " /* */"));
            assertThrows(IllegalArgumentException.class, () -> rawClause(dialect("PostgreSQL"), "WHERE a = q'!x' AND id = " + marker + " AND b = '!'"));
            assertTrue(rawClause(dialect("PostgreSQL"), "WHERE a = $$" + marker + "$$").contains("$$" + marker + "$$"));
        }
    }

    @Test
    void ambiguousDefaultRawClausesAreCheckedAcrossReadings() {
        for (final String clause : List.of("WHERE note = 'it\\'s' AND id = ?", "WHERE note = 'it\\'s') OR (1 = 1", "WHERE (a = 1 -- c\r)",
                "WHERE x = 1 /* outer /* inner */ -- */ ) OR (y = 2")) {
            assertThrows(IllegalArgumentException.class, () -> rawClause(PSC, clause), clause);
        }
        for (final String literal : List.of("q'[a'; SELECT 2 -- ]'", "q'[a'; SELECT 2")) {
            assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("t").where(Filters.exists(Filters.subQuery("SELECT " + literal))).build());
        }
        assertThrows(IllegalArgumentException.class, () -> PSC.update("t").set("a = q'[x' -- note").where(Filters.eq("id", 1)).build());
    }

    @Test
    void quotedBlockOpenersAreDataInExplicitDialects() {
        final Dsl pg = dialect("PostgreSQL");
        final Dsl ms = dialect("SQL Server");
        assertEquals("SELECT id FROM t WHERE path = $$/api/*$$", pg.select("id").from("t").where("path = $$/api/*$$").build().query());
        assertEquals("SELECT MAX([cost/*]) AS maxCost FROM t", ms.select("MAX([cost/*]) AS maxCost").from("t").build().query());
        for (final String name : List.of("[a/*b]", " [a/*b] ")) {
            assertTrue(ms.select("*").from("t").orderBy(name).build().query().contains("[a/*b]"));
            // Standalone condition constructors lack a dialect and reject ambiguous bracket text.
            assertTrue(ms.select("*").from("t").where(name + " = 1").build().query().contains("[a/*b]"));
            assertTrue(ms.update("t").set(name, 1).build().query().contains("[a/*b]"));
        }
        assertThrows(IllegalArgumentException.class, () -> pg.select("*").from("t").where("a = $$/*$$ /* open"));
        assertThrows(IllegalArgumentException.class, () -> ms.select("*").from("t").orderBy("[a/*b] /* open"));
    }

    @Test
    void mysqlHashCommentsPreserveLineBoundariesAndColumnMappings() {
        final Dsl my = dialect("MySQL");
        for (final String comment : List.of("# old", "## old")) {
            assertEquals("SELECT DISTINCT id FROM t", my.select("id").distinctOn(comment).from("t").build().query());
            assertEquals("SELECT DISTINCT ON (a " + comment + "\n) id FROM t", my.select("id").distinctOn("a " + comment).from("t").build().query());
        }
        assertEquals("SELECT * FROM t WHERE first_name=1 # note\nAND last_name=3 ## next\r\n AND middle_name=4",
                my.select("*").from("t").where("firstName=1 # note\nAND lastName=3 ## next\r\n AND middleName=4").build().query());
        assertTrue(my.select("*")
                .from("profile", AbstractQueryBuilderTest.DivergentColumnProfile.class)
                .where("id = 1 # note\nAND fullName = 'Ann'")
                .build()
                .query()
                .endsWith("AND f_name = 'Ann'"));
        assertEquals("SELECT * FROM t WHERE a = ? # note\nAND b = ?", my.select("*").from("t").where("a = ? /* c */# note\nAND b = ?").build().query());
        final String sql = my.select("*").from("t").where("active = 1 # old\rcontinued").orderBy("id").build().query();
        assertTrue(sql.contains("# old\rcontinued\n") && sql.endsWith("ORDER BY id"), sql);
        assertTrue(
                my.select("*").from("t").where("-- Keep comments\nactive = 1 # old\r/* open").orderBy("id").build().query().contains("/* open\n ORDER BY id"));
    }

    @Test
    void nestedPredicatesUseDialectComments() {
        for (final String product : List.of("MySQL", "H2")) {
            final Dsl dsl = dialect(product);
            final String prefix = ("H2".equals(product) ? "//" : "##") + " note\n";
            final var invalid = Filters.expr(prefix + "WHERE a = 1");
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").where(Filters.and(invalid, Filters.eq("b", 2))));
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").having(Filters.not(invalid)));
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").innerJoin("u").on(Filters.not(invalid)));
            assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").innerJoin("u").on(Filters.on(invalid)));
            for (final Criteria criteria : List.of(Criteria.builder().where(invalid).build(), Criteria.builder().having(invalid).build(),
                    Criteria.builder().join("u", Filters.not(invalid)).build())) {
                assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").append(criteria));
            }
            assertTrue(dsl.select("*").from("t").where(Filters.not(Filters.expr(prefix + "a = 1"))).build().query().contains("a = 1"));
        }
    }

    @Test
    void largeFetchInDmlUsesTheSameSyntaxAsIntSizedLimits() {
        for (final Dsl dsl : List.of(PSC, dialect("H2"))) {
            for (final String prefix : List.of("", "OFFSET 0 ROWS ")) {
                final Limit limit = new Limit(prefix + "FETCH FIRST 2147483648 ROWS ONLY");
                assertEquals("DELETE FROM t LIMIT 2147483648", dsl.deleteFrom("t").append(limit).build().query());
                assertEquals("UPDATE t SET id = ? LIMIT 2147483648", dsl.update("t").set("id", 1).append(limit).build().query());
            }
        }
        final SqlBuilder query = dialect("PostgreSQL").select("id").from("t").append(new Limit("FETCH FIRST 2147483648 ROWS ONLY"));
        assertThrows(IllegalStateException.class, () -> query.offset(5));
        assertTrue(query.build().query().endsWith("FETCH FIRST 2147483648 ROWS ONLY"));
    }

    @Test
    void defaultTableAndAliasValidationAccountsForComments() {
        final String nested = "/* outer /* inner */ still hidden */";
        assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from(nested));
        for (final String alias : List.of(nested, "-- note\r u", "## note", "AS ##comment", "\"a\\\"\" AS")) {
            assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from(PSC.select("id").from("t"), alias), alias);
        }
        for (final String fragment : List.of("u $$#$$ ON u.id = t.id", "u $$ -- $$ ON u.id = t.id")) {
            assertThrows(IllegalStateException.class, () -> PSC.select("*").from("t").innerJoin(fragment).where("t.id = 1").build());
        }
        for (final String comment : List.of("-- old\n", "/* old */")) {
            assertThrows(IllegalArgumentException.class, () -> PSC.update(comment));
            assertThrows(IllegalArgumentException.class, () -> PSC.update(comment, Account.class));
            assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(comment));
            assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(comment, Account.class));
            assertThrows(IllegalArgumentException.class, () -> PSC.selectCountFrom(comment));
            assertTrue(assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from(List.of(comment))).getMessage().contains("tableNames[0]"));
        }
    }

    @Test
    void compoundOrderingUsesTheExactEmittedLabel() {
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
    void arrayMarkersInRawSubqueriesMustHaveBindings() {
        for (final String product : List.of("PostgreSQL", "H2")) {
            final Dsl dsl = dialect(product);
            for (final String marker : List.of("?", ":id", "#{id}")) {
                assertThrows(IllegalArgumentException.class, () -> rawClause(dsl, "WHERE a = ARRAY [1, " + marker + "]"));
                assertThrows(IllegalArgumentException.class, () -> rawClause(dsl, "WHERE a = ARRAY [']'] AND id = " + marker + " AND b = ']'"));
                assertTrue(rawClause(dsl, "WHERE a = ARRAY ['" + marker + "']").contains("'" + marker + "'"));
            }
        }
    }

    @Test
    void commentsCannotConsumeFollowingClauses() {
        assertEquals("SELECT * FROM t WHERE first_name # other_col ORDER BY id",
                dialect("PostgreSQL").select("*").from("t").where("firstName # otherCol -- note").orderBy("id").build().query());
        assertTrue(PSC.select("*").from("t").orderBy(" [a/*b] ").build().query().contains("[a/*b]"));
        assertTrue(PSC.update("t").set(" [a/*b] ", 1).build().query().contains("[a/*b]"));
        assertThrows(IllegalArgumentException.class, () -> dialect("PostgreSQL").select("COUNT(*) AS [a b]").into("t").from("s"));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").orderBy("q'[a' -- evil"));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").crossJoin("b q'[x' ON 1=1"));
        for (final String expr : List.of("q'[x' -- note ]'", "Q'[x' # note ]'", "(arr)['a]'] -- [ --")) {
            final String sql = PSC.update("t").set("a = " + expr).where(Filters.eq("id", 1)).build().query();
            assertTrue(sql.endsWith("\n WHERE id = ?"), sql);
        }
        for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"))) {
            assertTrue(dsl.select("*").from("t").where("(arr)['a]'] = '[' -- c").orderBy("id").build().query().endsWith("\n ORDER BY id"));
        }
        assertTrue(PSC.select("*").from("t").orderBy("q'[x' -- note ]'").limit(5).build().query().endsWith("\n LIMIT 5"));
        for (final String table : List.of("-- note\r u", "# note\r u")) {
            assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from(table));
            assertThrows(IllegalArgumentException.class, () -> PSC.update(table));
            assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(table));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").innerJoin(table));
        }
        final SqlBuilder join = PSC.select("*").from("t").innerJoin("u /* /* */ ON u.id = t.id */");
        assertThrows(IllegalStateException.class, () -> join.where("t.id = 1"));
        assertTrue(join.on("u.id = t.id").build().query().endsWith("*/ ON u.id = t.id"));
    }

    @Test
    void standardProjectionStringsExposeOnlyTheCorrectDestinations() {
        assertTrue(PSC.select("DISTINCT ON ('C:\\' || 'x') id").into("target").from("t").build().query().startsWith("INSERT INTO target (id)"));
        assertTrue(PSC.select("t.arr['C:\\' || 'x']").into("target").from("t").build().query().startsWith("INSERT INTO target (arr['C:\\' || 'x'])"));
        assertTrue(PSC.select("'C:\\' AS p, E'a\\'b' AS q").into("target").from("t").build().query().startsWith("INSERT INTO target (p, q)"));
    }

    @Test
    void renderedSortKeysSurviveAsKeysOrFailBeforeBuild() {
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
    void mysqlCommentBoundariesRetainTypeNamesAndCommentPolicy() {
        final Dsl my = dialect("MySQL");
        final String expr = "-- Keep comments\n/* c1 */ a = 1 # note\n/* c2 */ AND firstName = 2";
        assertTrue(my.select("*").from("t").where(expr).build().query().endsWith("/* c1 */ a = 1 # note\n/* c2 */ AND first_name = 2"));
        for (final String part : List.of("CAST(x # note\nAS myCustomType)", "x :: # note\nmyCustomType", "x COLLATE # note\nmyCollation")) {
            final String sql = my.select("*").from("t").where(part + " = otherName").build().query();
            assertTrue(sql.contains(part.contains("COLLATE") ? "myCollation" : "myCustomType"), sql);
            assertTrue(sql.endsWith(" = other_name"), sql);
        }
    }

    @Test
    void aliasesAndCastsDoNotChangeTheMeaningOfProjectionItems() {
        final Dsl pg = dialect("PostgreSQL");
        assertTrue(pg.select("[1, 2] AS nums").into("t").from("s").build().query().startsWith("INSERT INTO t (nums)"));
        assertTrue(PSC.select("[:x, 1] AS outputAlias").into("archive").from("t").build().query().startsWith("INSERT INTO archive (output_alias)"));
        assertTrue(PSC.select("'C:\\' || 'x' AS path, id").into("target").from("t").build().query().startsWith("INSERT INTO target (path, id)"));
        assertThrows(IllegalArgumentException.class, () -> PSC.select("'C:\\' || 'x', t.*").into("target"));
        assertTrue(pg.select("\"a\\\" AS x", "firstName")
                .from("t")
                .union("SELECT 1, first_name FROM t2")
                .orderBy("firstName")
                .build()
                .query()
                .endsWith("ORDER BY \"firstName\""));
        assertTrue(pg.select("firstName")
                .from("account global /* outer /* inner */ JOIN */", Account.class)
                .where(Filters.eq("firstName", "Ada"))
                .build()
                .query()
                .endsWith("WHERE global.first_name = ?"));
        assertFalse(PSC.select("firstName").from("tbl[1] [2]", Account.class).build().query().contains("[2].first_name"));
    }

    @Test
    void resultAliasesDoNotSelectTablesAndSiblingPathsHaveAnOwner() {
        final Selection labeled = Selection.builder(Account.class)
                .tableAlias("a")
                .classAlias("acc")
                .includedPropNames(List.of("COUNT(*) AS devices.name"))
                .build();
        assertEquals("SELECT COUNT(*) AS \"acc.devices.name\" FROM account a", PSC.selectFrom(labeled).build().query());
        final Selection account = Selection.builder(Account.class).tableAlias("a").includedPropNames(List.of("id")).build();
        final Selection person = Selection.builder(Person.class).tableAlias("p").includedPropNames(List.of("a.devices.name")).build();
        assertThrows(IllegalArgumentException.class, () -> PSC.select(List.of(account, person)).into("archive"));
        final Selection first = person.toBuilder().includedPropNames(List.of("DISTINCT a.devices.name AS n")).build();
        assertThrows(IllegalArgumentException.class, () -> PSC.select(List.of(first, account)).into("archive"));
        final Selection both = Selection.builder(Person.class).includedPropNames(List.of("homeAddress.id", "workAddress.id")).build();
        assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(both));
    }

    @Test
    void operatorsAndDirectedKeysSurviveOnlyInTheIntendedDialect() {
        final Dsl pg = dialect("PostgreSQL");
        for (final String literal : List.of("'a'\n'b'", "$$a  b$$", "'C:\\'")) {
            assertEquals("SELECT * FROM t WHERE first_name # other_col = " + literal,
                    pg.select("*").from("t").where("firstName # otherCol = " + literal).build().query());
        }
        assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").append(new OrderBy("#tmp ## x", SortDirection.DESC)));
        assertEquals("SELECT * FROM t ORDER BY #temp.id DESC",
                dialect("SQL Server").select("*").from("t").append(new OrderBy("#temp.id", SortDirection.DESC)).build().query());
    }

    @Table(name = "address", alias = "address")
    public static class Home {
        public int id;
    }

    @Table(name = "address")
    public static class Work {
        public int id;
    }

    @Table(name = "people")
    public static class Person {
        public int id;
        public Home homeAddress;
        public Work workAddress;
    }
}
