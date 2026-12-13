package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.query.entity.Account;

class QueryBuilderRenderingTest {
    @Test
    void testAliasQualifiedChildInAnotherSelectionAddsItsTableOnlyOnce() {
        final Selection account = Selection.builder(Account.class).tableAlias("AS a").includedPropNames(List.of("id")).build();
        final Selection.SelectionBuilder address = Selection.builder(AbstractQueryBuilderTest.SubEntityAddress.class).tableAlias("b");

        for (final String item : List.of("MAX(a.devices.name) AS latest", "MAX(a . devices . name) AS latest")) {
            final Selection aggregate = address.includedPropNames(List.of(item)).build();
            assertEquals("SELECT a.id AS \"id\", MAX(device.name) AS latest FROM account AS a, device, address b",
                    PSC.selectFrom(List.of(account, aggregate)).build().query());
            assertEquals("SELECT MAX(device.name) AS latest, a.id AS \"id\" FROM address b, account AS a, device",
                    PSC.selectFrom(List.of(aggregate, account)).build().query());
        }

        final Selection columns = address.includedPropNames(List.of("a.devices.id", "a.devices.name AS label")).build();
        assertEquals("SELECT a.id AS \"id\", device.id AS \"a.devices.id\", device.name AS label FROM account AS a, device, address b",
                PSC.selectFrom(List.of(account, columns)).build().query());
        for (final String item : List.of("'a.devices.name' AS label", "MAX(a.devices.unknown) AS label", "a.devices.name() AS label",
                "CAST(1 AS a.devices.name) AS label", "MAX(a.firstName) AS label", "MAX(a.id + b.id) AS label", "schema.devices.name AS label")) {
            final String sql = PSC.selectFrom(List.of(account, address.includedPropNames(List.of(item)).build())).build().query();
            assertTrue(sql.endsWith(" FROM account AS a, address b"), sql);
        }

        final Selection defaults = Selection.builder(Account.class).tableAlias("a").build();
        assertTrue(PSC.selectFrom(List.of(defaults, columns)).build().query().endsWith(" FROM account a, device, address b"));
        final Selection own = account.toBuilder().includedPropNames(List.of("a.devices.name")).build();
        assertTrue(PSC.selectFrom(List.of(own, columns)).build().query().endsWith(" FROM account AS a, device, address b"));

        // Unregistered qualifiers can be schema names. They must not pull in a matching child by accident.
        final Selection raw = address.tableAlias(null).includedPropNames(List.of("schema.devices.name AS label")).build();
        assertTrue(PSC.selectFrom(List.of(account.toBuilder().tableAlias(null).build(), raw)).build().query().endsWith(" FROM account, address"));
    }

    @Test
    void testDirectChildPathsWithDelimitedTableAliases() {
        for (final String alias : List.of("[a]", "[acct user]", "$acct")) {
            final Selection account = Selection.builder(Account.class).tableAlias("AS " + alias).includedPropNames(List.of("id")).build();
            final String path = alias + ".devices.name";
            final String table = "account AS " + alias;
            assertEquals("SELECT device.name AS \"" + path + "\" FROM " + table + ", device",
                    PSC.selectFrom(account.toBuilder().includedPropNames(List.of(path)).build()).build().query());
            final Selection other = Selection.builder(AbstractQueryBuilderTest.SubEntityAddress.class)
                    .tableAlias("b")
                    .includedPropNames(List.of(path + " \taS label"))
                    .build();
            assertEquals("SELECT " + alias + ".id AS \"id\", device.name AS label FROM " + table + ", device, address b",
                    PSC.selectFrom(List.of(account, other)).build().query());

            // A qualifier inside an expression stays literal when the tokenizer preserves it.
            final Selection literal = other.toBuilder().includedPropNames(List.of("MAX(" + path + ") AS label")).build();
            assertEquals("SELECT " + alias + ".id AS \"id\", MAX(" + path + ") AS label FROM " + table + ", address b",
                    PSC.selectFrom(List.of(account, literal)).build().query());
        }
    }

    @Test
    void testSeparateSelectionsCannotMergeDistinctChildPropertiesOntoOneRow() {
        final Selection home = Selection.builder(AbstractQueryBuilderTest.SubEntityPerson.class)
                .tableAlias("p")
                .includedPropNames(List.of("homeAddress.city"))
                .build();
        final Selection other = home.toBuilder().tableAlias("AS p").includedPropNames(List.of("workAddress.id")).build();
        final Selection expression = Selection.builder(Account.class).tableAlias("a").includedPropNames(List.of("MAX(p.workAddress.id) AS office")).build();
        for (final Selection work : List.of(other, expression)) {
            final List<Selection> selections = List.of(home, work);
            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(selections));
            assertTrue(error.getMessage().contains("homeAddress") && error.getMessage().contains("workAddress"), error.getMessage());
            final SqlBuilder manual = PSC.select(selections);
            try {
                assertThrows(IllegalArgumentException.class, () -> manual.from("person p, address ad, account a"));
                assertEquals(0, manual._sb.length());
            } finally {
                manual.releaseResources();
            }
        }

        final Selection same = other.toBuilder().includedPropNames(List.of("homeAddress.id")).build();
        assertEquals("SELECT ad.city AS \"homeAddress.city\", ad.id AS \"homeAddress.id\" FROM person p, address ad",
                PSC.selectFrom(List.of(home, same)).build().query());
    }

    @Test
    void testAliasNamedLikeAChildAddsOnlyTheTableUsedByTheMapping() {
        final Selection base = Selection.builder(AbstractQueryBuilderTest.WideSubEntityOwner.class).tableAlias("address").build();
        for (final int size : List.of(2, 32)) {
            for (final String expression : List.of("address.review.value", "MAX(address.review.value) AS latest")) {
                final List<String> items = new ArrayList<>(List.of(expression, "$$ address.customer.id $$ AS label"));
                for (int i = 2; i < size; i++) {
                    items.add(i + " AS c" + i);
                }
                final String sql = PSC.selectFrom(base.toBuilder().includedPropNames(items).build()).build().query();
                assertTrue(sql.contains("review_child.stored_value"), sql);
                assertTrue(sql.endsWith(" FROM wide_sub_entity_owner address, review_child"), sql);
            }
        }

        // Direct child mappings take precedence over the alias, including inside expressions.
        final Selection direct = base.toBuilder().includedPropNames(List.of("MAX(address.id) AS latest")).build();
        assertEquals("SELECT MAX(ad.id) AS latest FROM wide_sub_entity_owner address, address ad", PSC.selectFrom(direct).build().query());
    }

    @Test
    void testCachedPropertySetsShareOnlyUnchangedProjections() {
        final Set<String>[] scalar = AbstractQueryBuilder.loadPropNamesByClass(AbstractQueryBuilderTest.SubEntityAddress.class);
        assertSame(scalar[0], scalar[1]);
        assertSame(scalar[1], scalar[2]);
        assertSame(scalar[2], scalar[4]);

        final Set<String>[] account = AbstractQueryBuilder.loadPropNamesByClass(Account.class);
        assertTrue(account[0].contains("devices.name"));
        assertFalse(account[1].contains("devices.name"));
        assertSame(account[1], account[2]);
        assertTrue(account[2].contains("id"));
        final List<String> withoutId = new ArrayList<>(account[2]);
        withoutId.remove("id");
        assertEquals(withoutId, new ArrayList<>(account[3]));
        assertThrows(UnsupportedOperationException.class, () -> account[2].remove("id"));
    }

    @Test
    void testControlAndSpaceOnlyFragmentsCannotClaimBuilderState() {
        final SqlBuilder query = PSC.select("id");
        final SqlBuilder update = PSC.update("orders");
        for (final String blank : List.of("\u0001", "\u007f", "\u00a0", " \u202f\t")) {
            assertThrows(IllegalArgumentException.class, () -> query.selectModifier(blank));
            assertThrows(IllegalArgumentException.class, () -> update.set(Map.of(blank, 1)));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("id", blank));
            assertThrows(IllegalArgumentException.class, () -> PSC.select(List.of("id", blank)));
        }
        query.from("orders");
        assertThrows(IllegalArgumentException.class, () -> query.append("\u0001"));
        assertEquals("SELECT DISTINCT id FROM orders", query.distinct().build().query());
        assertEquals("UPDATE orders SET id = ?", update.set("id", 1).build().query());
    }

    @Test
    void testExpressionDiscoveryUsesTheRenderingDialect() {
        final Dsl mysql = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("MySQL")).build());
        // MySQL reads $$ as an identifier. The default renderer keeps the entire dollar-quoted value intact.
        final Selection selection = Selection.builder(Account.class)
                .tableAlias("a")
                .includedPropNames(List.of("CONCAT($$, a.devices.name, $$) AS label"))
                .build();
        assertEquals("SELECT CONCAT($$, device.name, $$) AS label FROM account a, device", mysql.selectFrom(selection).build().query());
        assertEquals("SELECT CONCAT($$, a.devices.name, $$) AS label FROM account a", PSC.selectFrom(selection).build().query());
    }

    @Test
    void testExpressionsListTablesForAliasQualifiedSubEntityColumns() {
        final Selection aggregate = Selection.builder(Account.class).tableAlias("a").includedPropNames(List.of("MAX(a.devices.name) AS latest")).build();
        for (final String path : List.of("a . devices . name", "a. devices.name", "devices .name")) {
            final Selection spaced = aggregate.toBuilder().includedPropNames(List.of("MAX(" + path + ") AS latest")).build();
            assertEquals(PSC.selectFrom(aggregate).build(), PSC.selectFrom(spaced).build(), path);
        }
        assertEquals("SELECT MAX(device.name) AS latest FROM account a, device", PSC.selectFrom(aggregate).build().query());

        final Selection literal = aggregate.toBuilder().includedPropNames(List.of("'a.devices.name' AS label")).build();
        assertEquals("SELECT 'a.devices.name' AS label FROM account a", PSC.selectFrom(literal).build().query());
        final Selection scalar = aggregate.toBuilder().includedPropNames(List.of("a.firstName")).build();
        assertEquals("SELECT a.first_name AS \"a.firstName\" FROM account a", PSC.selectFrom(scalar).build().query());
    }

    @Test
    void testFallbackAliasReevaluatesExpressionsBeforeValidatingDuplicateTables() {
        // Resolving homeAddress adds the @Table alias p. The expression then resolves to a second
        // property mapped to the very same table, which must be rejected before generating SQL.
        final Selection selection = Selection.builder(AbstractQueryBuilderTest.SubEntityPerson.class)
                .includedPropNames(List.of("homeAddress.city", "MAX(p.workAddress.city) AS office"))
                .build();
        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(selection));
        assertTrue(error.getMessage().contains("homeAddress") && error.getMessage().contains("workAddress"), error.getMessage());
    }

    @Test
    void testFullSelectCacheSeparatesNamingPoliciesAndQuotes() {
        final Dsl mysql = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("MySQL")).build());
        final Class<?> type = AbstractQueryBuilderTest.WideSubEntityOwner.class;
        assertSame(AbstractQueryBuilder.loadPropNamesByClass(type), AbstractQueryBuilder.loadPropNamesByClass(type));
        for (final Dsl dsl : List.of(PSC, mysql, Dsl.PAC, Dsl.PSB, PSC)) {
            final List<String> explicit = new ArrayList<>(QueryUtil.selectPropNames(type, false, null));
            assertEquals(dsl.select(explicit).from(type).build().query(), dsl.select(type).from(type).build().query());
        }
    }

    @Test
    void testGeneratedFromRejectsTheSameAliasForDifferentTables() {
        final Selection teams = Selection.builder(Team.class).tableAlias("AS x").includedPropNames(List.of("id", "people.name")).build();
        final Selection.SelectionBuilder address = Selection.builder(AbstractQueryBuilderTest.SubEntityAddress.class).includedPropNames(List.of("city"));
        for (final String alias : List.of("x", "AS x", "AS p")) {
            assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(List.of(teams, address.tableAlias(alias).build())), alias);
        }
        assertEquals("SELECT x.id AS \"id\", p.name AS \"people.name\", a.city AS \"city\" FROM teams AS x, person p, address a",
                PSC.selectFrom(List.of(teams, address.tableAlias("a").build())).build().query());
    }

    @Test
    void testNestedColumnCanBeTheOnlyUseOfTheDefaultAlias() {
        final Selection.SelectionBuilder selection = Selection.builder(Team.class);
        final Selection city = selection.includedPropNames(List.of("MAX(t.people.homeAddress.city) AS city")).build();
        assertEquals("SELECT MAX(ad.city) AS city FROM teams t, address ad", PSC.selectFrom(city).build().query());
        for (final String expression : List.of("'t.people.name' AS label", "MAX(t.people.unknown) AS val")) {
            assertEquals("SELECT " + expression + " FROM teams", PSC.selectFrom(selection.includedPropNames(List.of(expression)).build()).build().query());
        }
    }

    @Test
    void testNestedColumnsListOnlyTheirOwningTablesInMetadataOrder() {
        final Selection.SelectionBuilder selection = Selection.builder(Team.class);
        final Selection city = selection.includedPropNames(List.of("people.homeAddress.city")).build();
        assertEquals("SELECT ad.city AS \"people.homeAddress.city\" FROM teams t, address ad", PSC.selectFrom(city).build().query());

        // Selecting a person as well requires both tables. Repeated uses of the same address share one reference.
        final Selection both = selection.tableAlias("AS x")
                .includedPropNames(List.of("MAX(x.people.homeAddress.id) AS lastId", "people.homeAddress.city", "people.name"))
                .build();
        assertEquals(
                "SELECT MAX(ad.id) AS lastId, ad.city AS \"people.homeAddress.city\", p.name AS \"people.name\"" + " FROM teams AS x, person p, address ad",
                PSC.selectFrom(both).build().query());
        assertEquals("SELECT 'people.homeAddress.city' AS label FROM teams AS x",
                PSC.selectFrom(selection.includedPropNames(List.of("'people.homeAddress.city' AS label")).build()).build().query());
    }

    @Test
    void testNestedColumnsRejectTwoPropertiesReadingTheSameRow() {
        final String home = "people.homeAddress.city";
        final String work = "MAX(people.workAddress.city)";
        final Selection selection = Selection.builder(Team.class).includedPropNames(List.of(home, work)).build();
        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(selection));
        assertTrue(error.getMessage().contains("people.homeAddress") && error.getMessage().contains("people.workAddress"), error.getMessage());
        assertThrows(IllegalArgumentException.class, () -> PSC.select(selection).from("teams, address ad"));
        assertThrows(IllegalArgumentException.class, () -> PSC.select(home, work).from(Team.class));
        assertThrows(IllegalArgumentException.class, () -> PSC.select(Map.of(home, "home", work, "work")).from(Team.class));
    }

    @Test
    void testOnlyRenderedColumnReferencesContributeTables() {
        final Selection.SelectionBuilder selection = Selection.builder(Account.class).tableAlias("a");
        for (final String expression : List.of("$$ a.devices.name $$", "$tag$ a.devices.name $tag$", "a.devices.name()", "MAX(a.devices.unknown)",
                "MAX(devices.unknown)", "devices.unknown", "CAST(1 AS a.devices.name)", "a . devices . name()", "CAST(1 AS a . devices . name)",
                "$$ a . devices . name $$", "a . devices . unknown", "'a . devices . name'")) {
            final Selection projection = selection.includedPropNames(List.of(expression + " AS label")).build();
            assertEquals("SELECT " + expression + " AS label FROM account a", PSC.selectFrom(projection).build().query());
        }

        final Selection mixed = selection.includedPropNames(List.of("COALESCE(a.devices.name, $$ a.devices.name $$) AS label")).build();
        assertEquals("SELECT COALESCE(device.name, $$ a.devices.name $$) AS label FROM account a, device", PSC.selectFrom(mixed).build().query());

        final Selection array = selection.includedPropNames(List.of("ARRAY[a.devices.id] AS ids")).build();
        assertEquals("SELECT ARRAY[device.id] AS ids FROM account a, device", PSC.selectFrom(array).build().query());

        final Selection indexed = selection.includedPropNames(List.of("#{myItems}[a.devices.id] AS item")).build();
        assertEquals("SELECT #{myItems}[device.id] AS item FROM account a, device", PSC.selectFrom(indexed).build().query());
    }

    @Test
    void testPositionalRunsPreserveOrderAcrossChunkAndExpressionBoundaries() {
        final List<Object> values = new ArrayList<>(Collections.nCopies(1000, 1));
        values.add(Filters.expr("NULL"));
        values.addAll(Collections.nCopies(1001, 2));
        final AbstractQueryBuilder.SP result = PSC.select("id").from("orders").where(Filters.in("id", values)).build();
        assertEquals("SELECT id FROM orders WHERE id IN (" + "?, ".repeat(1000) + "NULL" + ", ?".repeat(1001) + ")", result.query());
        values.remove(1000);
        assertEquals(values, result.parameters());
    }

    @Test
    @SuppressWarnings("deprecation")
    void testProtectedCachesExposeThePublishedMetadataAndProjections() {
        // Subclasses compiled against the earlier Map fields still need their original JVM descriptors.
        final Class<?> type = AbstractQueryBuilderTest.WideSubEntityOwner.class;
        assertSame(AbstractQueryBuilder.loadPropNamesByClass(type), AbstractQueryBuilder.defaultPropNamesPool.get(type));
        assertSame(AbstractQueryBuilder.getSubEntityPropNames(type), AbstractQueryBuilder.subEntityPropNamesPool.get(type));
        assertEquals(AbstractQueryBuilder.tableAlias(type), AbstractQueryBuilder.classTableAliasMap.get(type));
        assertEquals(AbstractQueryBuilder.getTableName(type, null), AbstractQueryBuilder.classTableNameMap.get(type)[0]);

        final Dsl mysql = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("MySQL")).build());
        final String standard = PSC.select(type).from(type).build().query();
        final String backtick = mysql.select(type).from(type).build().query();
        assertEquals(standard.substring(7, standard.indexOf(" FROM ")),
                AbstractQueryBuilder.fullSelectPartsPool.get(PSC.sqlDialect().namingPolicy()).get(type));
        assertEquals(backtick.substring(7, backtick.indexOf(" FROM ")),
                AbstractQueryBuilder.fullSelectPartsPoolForBacktick.get(PSC.sqlDialect().namingPolicy()).get(type));
    }

    @Test
    void testWideProjectionsFindAliasedSubEntityColumnsInsideExpressions() {
        final List<String> items = new ArrayList<>(List.of("MAX(w.review.value) AS latest"));
        for (int i = 1; i < 32; i++) {
            items.add(i + " AS c" + i);
        }
        final Selection projection = Selection.builder(AbstractQueryBuilderTest.WideSubEntityOwner.class).tableAlias("w").includedPropNames(items).build();
        final String sql = PSC.selectFrom(projection).build().query();
        assertTrue(sql.startsWith("SELECT MAX(review_child.stored_value) AS latest,"), sql);
        assertTrue(sql.endsWith(" FROM wide_sub_entity_owner w, review_child"), sql);
    }

    @Table(name = "teams", alias = "t")
    public static class Team {
        public int id;
        public List<AbstractQueryBuilderTest.SubEntityPerson> people;
    }
}
