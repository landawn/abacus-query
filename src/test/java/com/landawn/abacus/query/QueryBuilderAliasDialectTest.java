package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertRejectedProjection;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.entity.Account;

class QueryBuilderAliasDialectTest {

    @Test
    void testSelectionAndEntityAliasesFollowTheSameBracketRules() {
        for (final Dsl dsl : List.of(dialect("PostgreSQL"), dialect("MySQL"), dialect("Oracle"))) {
            assertThrows(IllegalArgumentException.class, () -> dsl.selectFrom(account("AS [a]")));
            assertRejectedProjection(dsl.select(account("[a]")), builder -> builder.from("account [a]"));
        }

        final Dsl sqlite = dialect("SQLite");
        assertThrows(IllegalArgumentException.class, () -> sqlite.selectFrom(account("[a]]b]")));
        final SqlBuilder builder = sqlite.select("id");
        assertThrows(IllegalArgumentException.class, () -> builder.from(Account.class, "[a]]b]"));
        assertSql("SELECT [a].id AS \"id\" FROM account [a] WHERE [a].id = ?", List.of(1),
                builder.from(Account.class, "[a]").where(Filters.eq("id", 1)).build());
        assertSql("SELECT [a]]b].id AS \"id\" FROM account AS [a]]b] WHERE [a]]b].id = ?", List.of(1),
                dialect("SQL Server").selectFrom(account("AS [a]]b]")).where(Filters.eq("id", 1)).build());
    }

    @Test
    void testDelimitedTableQualifierStillIdentifiesASubEntityRoot() {
        for (final String alias : List.of("[a]", "\"a.b\"", "`a`", "U&\"a\"", "\"a,b\"")) {
            final String key = alias + ".devices";
            final String expected = PSC.select("id").from(Account.class, alias).groupBy("devices").orderByDesc("devices").build().query();
            final SqlBuilder builder = PSC.select("id").from(Account.class, alias);
            assertThrows(IllegalArgumentException.class, () -> builder.append(Filters.groupBy(key)));
            assertThrows(IllegalArgumentException.class, () -> builder.append(Filters.orderBy(key)));
            assertEquals(expected, builder.groupBy(key).orderBy("(" + alias + " . devices) DESC").build().query());
            assertRejectedProjection(PSC.select(key + " AS items"), query -> query.from(Account.class, alias));
        }
        assertEquals("SELECT \"a\".id AS \"id\" FROM account \"a\" ORDER BY \"devices\"",
                PSC.select("id").from(Account.class, "\"a\"").orderBy("\"devices\"").build().query());
    }

    @Test
    void testFinalTableModifierNeedsExplicitAsBeforeItCanQualifyColumns() {
        for (final Dsl dsl : List.of(PSC, dialect("ClickHouse"))) {
            assertThrows(IllegalArgumentException.class, () -> dsl.selectFrom(account("final")));
            assertSql("SELECT FINAL.id AS \"id\" FROM account AS FINAL WHERE FINAL.id = ?", List.of(1),
                    dsl.selectFrom(account("AS FINAL")).where(Filters.eq("id", 1)).build());

            final SqlBuilder child = dsl.select("id").from("account");
            final SqlBuilder parent = dsl.select("*");
            assertThrows(IllegalArgumentException.class, () -> parent.from(child, "FINAL"));
            assertEquals("SELECT * FROM (SELECT id FROM account) AS FINAL", parent.from(child, "AS FINAL").build().query());
        }
        assertSql("SELECT FINAL.id AS \"id\" FROM account FINAL WHERE FINAL.id = ?", List.of(1),
                dialect("PostgreSQL").selectFrom(account("FINAL")).where(Filters.eq("id", 1)).build());
    }

    private static Dsl dialect(final String product) {
        return Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static Selection account(final String alias) {
        return Selection.builder(Account.class).includedPropNames(List.of("id")).tableAlias(alias).build();
    }
}
