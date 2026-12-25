package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertRejectedProjection;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Exists;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.OperationType;

/** Projection metadata, sub-entity dependencies, table references, aliases, and projection ordering. */
class QueryBuilderProjectionAndTableTest extends TestBase {

    @Nested
    class ProjectionMetadataAndTargets {
        @Test
        void testDistinctOnQuantifierIsNotAnInsertColumn() {
            final String plain = PSC.select("DISTINCT ON id").into("backup").from("source").build().query();
            assertTrue(plain.startsWith("INSERT INTO backup"), plain);
            assertTrue(plain.contains("DISTINCT ON id"), plain);

            final String unclosed = PSC.select("DISTINCT ON (a id").into("backup").from("source").build().query();
            assertTrue(unclosed.contains("DISTINCT ON (a id"), unclosed);

            final Dsl postgres = dialect("PostgreSQL");
            assertRejectedProjection(postgres.select("DISTINCT ON ($tag$no-close id"), query -> query.into("backup"));
            assertEquals("INSERT INTO backup (id) SELECT DISTINCT ON ($tag$)$tag$) id FROM source",
                    postgres.select("DISTINCT ON ($tag$)$tag$) id").into("backup").from("source").build().query());
        }

        @Test
        void testDottedInsertSelectItemThatIsNotASubEntityIsKept() {
            final SqlBuilder builder = PSC.select("notAChild.id");
            builder.setEntityClass(Account.class);
            final String sql = builder.into("backup").from("account").build().query();
            assertTrue(sql.startsWith("INSERT INTO backup"), sql);
            assertTrue(sql.contains("notAChild.id") || sql.contains("not_a_child.id"), sql);
        }

        @Test
        void testH2DistinctOnKeepsAHashPairAndAnUnterminatedDollarQuote() {
            final Dsl h2 = dialect("H2");
            final String hashPair = h2.select("id").from("account").append(Criteria.builder().distinctOn("a ## b // c").build()).build().query();
            assertTrue(hashPair.contains("DISTINCT"), hashPair);
            assertTrue(hashPair.contains("##"), hashPair);

            final String dollar = h2.select("id").from("account").append(Criteria.builder().distinctOn("$$no-close // x").build()).build().query();
            assertTrue(dollar.contains("$$no-close"), dollar);
        }

        @Test
        void testIntoNullEntityClassRendersExplicitTable() {
            final String sql = PSC.insert("firstName").into("account_archive", (Class<?>) null).build().query();
            assertEquals("INSERT INTO account_archive (first_name) VALUES (?)", sql);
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
        void testFullSelectCacheSeparatesNamingPoliciesAndQuotes() {
            final Dsl mysql = dialect("MySQL");
            final Class<?> type = AbstractQueryBuilderTest.WideSubEntityOwner.class;
            assertSame(AbstractQueryBuilder.loadPropNamesByClass(type), AbstractQueryBuilder.loadPropNamesByClass(type));
            for (final Dsl dsl : List.of(PSC, mysql, Dsl.PAC, Dsl.PSB, PSC)) {
                final List<String> explicit = new ArrayList<>(QueryUtil.selectPropNames(type, false, null));
                assertEquals(dsl.select(explicit).from(type).build().query(), dsl.select(type).from(type).build().query());
            }
        }

        @Test
        void testInsertSelectKeepsSubscriptCommasOutOfTheTargetColumnList() {
            for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"))) {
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
        void testImplicitAliasWhenEmittedWhitespaceOrLengthDiffersFromInput() {
            assertSql("SELECT id_val + 1 AS \"id + 1\" FROM prefixed_item", List.of(), PSC.select("id + 1").from(PrefixedColumnEntity.class).build());
            assertSql("SELECT code + 1 AS \"codeLong + 1\" FROM prefixed_item", List.of(), PSC.select("codeLong + 1").from(PrefixedColumnEntity.class).build());
            assertSql("SELECT 1 + id_val AS \"1 + id\" FROM prefixed_item", List.of(), PSC.select("1 + id").from(PrefixedColumnEntity.class).build());
            assertSql("SELECT 1 + code AS \"1 + codeLong\" FROM prefixed_item", List.of(), PSC.select("1 + codeLong").from(PrefixedColumnEntity.class).build());
        }

        @Test
        void testMapSelectionIdentifiersAndDialectPseudoColumns() {
            final Selection fields = Selection.builder(Map.class)
                    .tableAlias("m")
                    .includedPropNames(List.of("_id", "1bad", "a-b", "NULL", "rownum", "utc_timestamp", "user", "firstName AS fn"))
                    .build();
            assertSql("SELECT m._id AS \"_id\", 1bad, a-b, NULL, rownum, utc_timestamp, user, m.first_name AS fn FROM items m", List.of(),
                    PSC.select(fields).from("items m").build());
            assertSql("SELECT m._id AS \"_id\", 1bad, a-b, NULL, rownum, m.utc_timestamp AS \"utc_timestamp\", user, m.first_name AS fn FROM items m",
                    List.of(), dialect("Oracle").select(fields).from("items m").build());
            assertSql("SELECT m._id AS `_id`, 1bad, a-b, NULL, m.rownum AS `rownum`, utc_timestamp, m.user AS `user`, m.first_name AS fn FROM items m",
                    List.of(), dialect("MySQL").select(fields).from("items m").build());
            assertSql(
                    "SELECT m._id AS \"_id\", 1bad, a-b, NULL, m.rownum AS \"rownum\", m.utc_timestamp AS \"utc_timestamp\", user, m.first_name AS fn FROM items m",
                    List.of(), dialect("PostgreSQL").select(fields).from("items m").build());
            assertSql(
                    "SELECT m._id AS \"_id\", 1bad, a-b, NULL, m.rownum AS \"rownum\", m.utc_timestamp AS \"utc_timestamp\", m.user AS \"user\", m.first_name AS fn FROM items m",
                    List.of(), dialect("SQLite").select(fields).from("items m").build());

            final Selection unaliased = Selection.builder(Map.class).includedPropNames(List.of("firstName")).build();
            assertSql("SELECT first_name AS \"firstName\" FROM items", List.of(), PSC.select(unaliased).from("items").build());
        }

        @Test
        void testCamelCasePlainIdentifierNormalizationBranches() {
            final String plain = new String("firstName");
            final String withDigit = new String("id2");
            assertSame(plain, AbstractQueryBuilder.normalizeColumnName(plain, NamingPolicy.CAMEL_CASE));
            assertSame(withDigit, AbstractQueryBuilder.normalizeColumnName(withDigit, NamingPolicy.CAMEL_CASE));
            assertEquals("aB", AbstractQueryBuilder.normalizeColumnName("a_b", NamingPolicy.CAMEL_CASE));
            for (final String word : List.of("firstA", "aBC", "a2B", "aB_", "1abc", "aB~")) {
                assertEquals(QueryUtil.convertIdentifier(word, NamingPolicy.CAMEL_CASE),
                        AbstractQueryBuilder.normalizeColumnName(word, NamingPolicy.CAMEL_CASE), word);
            }
        }

        @Test
        void testDottedInlineAliasRetentionAndDroppingAcrossTableAliases() {
            assertSql("SELECT a.id AS a.id FROM account", List.of(), PSC.select("a.id AS a.id").from("account").build());
            assertSql("SELECT ab.id AS ab.id FROM account a", List.of(), PSC.select("ab.id AS ab.id").from("account a").build());
            assertSql("SELECT b.id AS b.id FROM account a", List.of(), PSC.select("b.id AS b.id").from("account a").build());
            assertSql("SELECT a.id FROM account a", List.of(), PSC.select("a.id AS a.id").from("account a").build());
            assertSql("SELECT a.id AS \"a.id\" FROM account a", List.of(), PSC.select(Map.of("a.id", "a.id")).from("account a").build());
            assertSql("SELECT id AS x.y FROM account a", List.of(), PSC.select("id AS x.y").from("account a").build());

            final SqlBuilder nonSelect = new SqlBuilder(PSC.sqlDialect()) {
            };
            try {
                nonSelect.appendColumnName(Account.class, ParserUtil.getBeanInfo(Account.class), null, "a", "id", "id", false, null, false, true);
                assertEquals("id", nonSelect._sb.toString());
            } finally {
                nonSelect.releaseResources();
            }
        }

        @Test
        void testH2SelectModifierDistinctOnVariantsAndTrailingWildcardPadding() {
            final Dsl h2 = dialect("H2");
            assertEquals("SELECT DISTINCT ON (a) // note\n id FROM t", h2.select("id").selectModifier("DISTINCT ON (a) // note").from("t").build().query());
            assertEquals("SELECT TOP (10 // c)\n id FROM t", h2.select("id").selectModifier("TOP (10 // c)").from("t").build().query());
            assertEquals("SELECT DISTINCT(a // c)\n id FROM t", h2.select("id").selectModifier("DISTINCT(a // c)").from("t").build().query());
            assertEquals("SELECT DISTINCT ALL (a // c)\n id FROM t", h2.select("id").selectModifier("DISTINCT ALL (a // c)").from("t").build().query());
            assertEquals("SELECT DISTINCT ON a // c)\n id FROM t", h2.select("id").selectModifier("DISTINCT ON a // c)").from("t").build().query());
            assertEquals("SELECT DISTINCT ON (a // c\n) id FROM t", h2.select("id").selectModifier("DISTINCT  ON  (a // c)").from("t").build().query());

            assertSql("INSERT INTO dst SELECT * FROM src", List.of(), PSC.select(" *  ").into("dst").from("src").build());
        }
    }

    @Nested
    class SubEntityDependenciesAndSelections {
        @Test
        void testH2DollarQuotedTextAndLineComments() {
            assertTables("H2", "// manager.id");
            assertTables("H2", "$$// manager.id$$ || name");
            assertTables("H2", "$$//$$ || manager.id", "employee e", "manager m");
            assertTables("H2", "name // manager.id");
            assertTables("H2", "$ + manager.id // supervisor.id", "employee e", "manager m");
        }

        @Test
        void testPlainEscapeStringsPreserveOnlyUnambiguousPrefix() {
            // The same backslash ends a plain string but escapes an apostrophe in a PostgreSQL E-string.
            assertTables("H2", "E'x\\' + manager.id + 'y'");
            assertTables("H2", "manager.id + E'x\\' + supervisor.id + 'y'", "employee e", "manager m");
            assertTables("H2", "/* E'x\\' + supervisor.id + 'y' */ manager.id + E'x\\' + supervisor.id + 'y'", "employee e", "manager m");
        }

        @Test
        void testLineCommentsPastCarriageReturns() {
            for (final String product : List.of("MySQL", "SQLite")) {
                assertTables(product, "id -- hidden\r + manager.id");
                assertTables(product, "id -- hidden\r + supervisor.id\n + manager.id", "employee e", "manager m");
                assertTables(product, "id /* supervisor.id */ -- hidden\r + supervisor.id\n + manager.id", "employee e", "manager m");
            }
        }

        @Test
        void testIncompleteLiteralsCannotIntroduceDependencies() {
            // Dependency discovery precedes validation of the complete SELECT item.
            assertTables("H2", "$$// manager.id");
            assertTables("MySQL", "'# manager.id");
            assertTables("SQLite", "[manager.id -- \r ");
        }

        @Test
        void testMySqlBindingsAndHashComments() {
            assertTables("MySQL", "#{manager.id} + id");
            assertTables("MySQL", "#{id} + manager.id", "employee e", "manager m");
            assertTables("MySQL", "id # manager.id\r + manager.id");
            assertTables("MySQL", "# supervisor.id\n manager.id # supervisor.id", "employee e", "manager m");
            assertTables("MySQL", "'#' + manager.id # supervisor.id", "employee e", "manager m");
        }

        @Test
        void testInsertSelectDistinguishesDottedLiteralsAndComposedNamesFromSiblingReferences() {
            final Selection names = Selection.builder(Employee.class)
                    .tableAlias("e")
                    .includedPropNames(List.of("'v.1.0' AS version", "catalog.staff.name"))
                    .build();
            final Selection keys = Selection.builder(Manager.class).tableAlias("m").includedPropNames(List.of("id")).build();
            assertSql(
                    "INSERT INTO archive (version, name, id) SELECT 'v.1.0' AS version, catalog.staff.name AS \"catalog.staff.name\", "
                            + "m.id AS \"id\" FROM employee e, manager m",
                    List.of(), PSC.select(List.of(names, keys)).into("archive").from("employee e, manager m").build());
        }

        @Test
        void testMultiSelectionLabelCanShadowSubEntity() {
            final Selection labels = Selection.builder(Employee.class).tableAlias("e").includedPropNames(List.of("id AS employee", "name AS manager")).build();
            assertSql("SELECT e.id AS employee, e.name AS manager FROM employee e ORDER BY manager DESC", List.of(),
                    PSC.select(labels).from(Employee.class, "e").orderByDesc("manager").build());
        }

        @Test
        void testQualifiedSiblingPathOnMapDoesNotAddSubEntityTable() {
            final Selection fields = Selection.builder(Map.class).tableAlias("p").includedPropNames(List.of("id")).build();
            final Selection names = Selection.builder(Employee.class)
                    .tableAlias("e")
                    .includedPropNames(List.of("p.manager.id AS managerId", "t.manager.id AS teamManager"))
                    .build();
            final Selection team = Selection.builder(Employee.class).tableAlias("t").includedPropNames(List.of("id")).build();
            final AbstractQueryBuilder.ListedSubEntityMemo memo = new AbstractQueryBuilder.ListedSubEntityMemo(List.of(names, fields, team),
                    NamingPolicy.SNAKE_CASE);
            memo.resolveSiblingReferences();
            assertEquals(Map.of(), memo.get(0));
            assertEquals(Map.of("manager", Manager.class), memo.get(2));
        }

        @Test
        void testExpandedSelectionExcludesNonColumnFields() {
            final Set<String>[] names = AbstractQueryBuilder.loadPropNamesByClass(Employee.class);
            assertEquals(Set.of("id", "name", "manager.id", "supervisor.id"), names[0]);
            assertEquals(Set.of("id", "name"), names[1]);
        }

        @Test
        void testMapSelectionsDistinguishPseudoColumnsFromLongIdentifiers() {
            final Selection fields = Selection.builder(Map.class)
                    .tableAlias("p")
                    .includedPropNames(List.of("user", "current_user", "customerReferenceNumber"))
                    .build();
            for (final String product : List.of("DB2", "SQL Server")) {
                assertSql("SELECT user, current_user, p.customer_reference_number AS \"customerReferenceNumber\" FROM people p", List.of(),
                        dialect(product).select(fields).from("people p").build());
            }
        }

        @Test
        void testStrippingTrailingLineEndMustNotExposeAnUnterminatedComment() {
            final Selection selection = Selection.builder(CommentedTable.class).includedPropNames(List.of("id")).build();
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> AbstractQueryBuilder.getFromClause(List.of(selection), NamingPolicy.SNAKE_CASE));
            assertTrue(failure.getMessage().contains("must not end inside a line comment"), failure::getMessage);
            assertRejectedProjection(PSC.select("id"), query -> query.from(CommentedTable.class));
        }

        @Test
        void testSortExpandsSubEntityWhenOtherResultLabelsArePresent() {
            final Selection names = Selection.builder(Employee.class).tableAlias("e").includedPropNames(List.of("id AS employee")).build();
            assertSql("SELECT e.id AS employee FROM employee e ORDER BY m.id DESC", List.of(),
                    PSC.select(names).from(Employee.class, "e").orderByDesc("manager").build());
            assertSql("SELECT e.id AS \"employee\" FROM employee e ORDER BY m.id DESC", List.of(),
                    PSC.select(Map.of("id", "employee")).from(Employee.class, "e").orderByDesc("manager").build());
        }

        @Test
        void testCompoundOrderByDottedLabelWithoutEntityInfoSkipsQualifierCheck() {
            assertSql("SELECT name AS \"devices.name\" FROM account UNION SELECT name FROM account ORDER BY \"devices.name\"", List.of(),
                    PSC.select(Map.of("name", "devices.name")).from("account").union("SELECT name FROM account").orderBy("devices.name").build());

            final ImmutableMap<String, QueryUtil.ColumnInfo> customColumns = ImmutableMap.of("x.y", new QueryUtil.ColumnInfo("x.y", false), "x",
                    new QueryUtil.ColumnInfo("x", true));
            final SqlBuilder helper = new SqlBuilder(PSC.sqlDialect()) {
            };
            try {
                helper._tableAlias = "a";
                assertEquals("x.y", helper.normalizeColumnName(customColumns, "x.y"));
                assertEquals("a.x", helper.normalizeColumnName(customColumns, "x"));
                helper._tableAlias = "";
                assertEquals("x", helper.normalizeColumnName(customColumns, "x"));
            } finally {
                helper.releaseResources();
            }
        }

        @Test
        void testSubEntityDiscoveryWithDialectCommentsQuotesAndCustomTokenizer() {
            final Dsl customTokenizer = Dsl
                    .forDialect(PSC.sqlDialect().toBuilder().tokenizerConfig(SqlParser.TokenizerConfig.builder().withSeparator("::").build()).build());
            final Selection customSel = Selection.builder(Employee.class).tableAlias("e").includedPropNames(List.of("  id  ", "manager.id + 1")).build();
            assertSql("SELECT e.id AS \"id\", m.id + 1 AS \"manager.id + 1\" FROM employee e, manager m", List.of(),
                    customTokenizer.selectFrom(customSel).build());

            assertTables("H2", "/* outer /* inner */ manager.id */ id // supervisor.id");
            assertTables("H2", "'a' || manager.id // supervisor.id", "employee e", "manager m");
            assertTables("MySQL", "`a` + \"b\" + 'c' # manager.id");
            assertTables("SQLite", "[a] + id -- c\r + manager.id");
            assertTables("SQLite", "[manager.id] + id");
        }

        @Test
        void testQualifiedSubEntityColumnExpansionAndUnquotedAliasBranch() {
            assertSql("SELECT q.label AS \"child.label\" FROM qualified_parent", List.of(), PSC.select("child").from(QualifiedParent.class).build());

            final SqlBuilder unquoted = new SqlBuilder(PSC.sqlDialect()) {
            };
            try {
                unquoted.appendColumnName(QualifiedParent.class, ParserUtil.getBeanInfo(QualifiedParent.class), null, null, "child", null, false, null, true,
                        false);
                assertEquals("q.label AS child.label", unquoted._sb.toString());
            } finally {
                unquoted.releaseResources();
            }
        }

        @Test
        void testCompoundOrderBySubEntityLabelResolutionBranches() {
            assertSql("SELECT a.id AS devices FROM account a UNION SELECT id FROM account ORDER BY devices", List.of(),
                    PSC.select("id AS devices").from(Account.class, "a").union("SELECT id FROM account").orderBy("devices").build());
            assertSql("SELECT a.id AS devices FROM account a UNION SELECT id FROM account ORDER BY devices", List.of(),
                    PSC.select("id AS devices").from(Account.class, "a").union("SELECT id FROM account").orderBy(" devices ").build());
            final String expanded = PSC.select("id AS other").from(Account.class, "a").union("SELECT id FROM account").orderBy("devices").build().query();
            assertTrue(expanded.contains("ORDER BY device."), expanded);

            assertSql("SELECT a.id AS \"id\" FROM account a ORDER BY a.id", List.of(), PSC.select("id").from(Account.class, "a").orderBy(" id ").build());
            assertSql("SELECT a.id AS \"id\" FROM account a JOIN other account ON account.id = a.id ORDER BY account.devices", List.of(),
                    PSC.select("id").from(Account.class, "a").join("other account").on("account.id = a.id").orderBy("account.devices").build());
        }

        @Test
        void testSortRejectsSubEntityInsideCompoundExpressionBeforeRendering() {
            final SqlBuilder query = PSC.select("id").from(Employee.class, "e");
            assertThrows(IllegalArgumentException.class, () -> query.orderBy(List.of("id, manager"), SortDirection.DESC));
            query.groupBy("id, name");
            assertSql("SELECT e.id AS \"id\" FROM employee e GROUP BY e.id, e.name ORDER BY e.\"manager\", -e.id", List.of(),
                    query.orderBy("e.\"manager\"", "-id").build());
        }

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
        void testNestedColumnCanBeTheOnlyUseOfTheDefaultAlias() {
            final Selection.SelectionBuilder selection = Selection.builder(Team.class);
            final Selection city = selection.includedPropNames(List.of("MAX(t.people.homeAddress.city) AS city")).build();
            assertEquals("SELECT MAX(ad.city) AS city FROM teams t, address ad", PSC.selectFrom(city).build().query());
            for (final String expression : List.of("'t.people.name' AS label", "MAX(t.people.unknown) AS val")) {
                assertEquals("SELECT " + expression + " FROM teams", PSC.selectFrom(selection.includedPropNames(List.of(expression)).build()).build().query());
            }
        }

        @Test
        void testExpressionDiscoveryUsesTheRenderingDialect() {
            final Dsl mysql = dialect("MySQL");
            // MySQL reads $$ as an identifier. The default renderer keeps the entire dollar-quoted value intact.
            final Selection selection = Selection.builder(Account.class)
                    .tableAlias("a")
                    .includedPropNames(List.of("CONCAT($$, a.devices.name, $$) AS label"))
                    .build();
            assertEquals("SELECT CONCAT($$, device.name, $$) AS label FROM account a, device", mysql.selectFrom(selection).build().query());
            assertEquals("SELECT CONCAT($$, a.devices.name, $$) AS label FROM account a", PSC.selectFrom(selection).build().query());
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
        void testWideProjectionKeepsTheSmallProjectionRootSemanticsAndOrder() {
            final BeanInfo info = ParserUtil.getBeanInfo(WideRoot.class);
            assertTrue(info.subEntityPropNameList.size() >= 8);
            final List<String> candidates = Arrays.asList("id", "left", " left ", "LEFT", "left.id", "LEFT.id", "right", "RIGHT", "right.id", "right.id.deep",
                    "\u2007right\u202F", "right AS r", "left + right", "*", "count(*)", "excluded", "self", " id ", null, "", ".");

            for (final NamingPolicy policy : NamingPolicy.values()) {
                for (final String first : candidates) {
                    for (final String second : candidates) {
                        final List<String> narrow = Arrays.asList(first, second);
                        final List<String> wide = new ArrayList<>();
                        for (int repeat = 0; repeat < 16; repeat++) {
                            wide.addAll(narrow);
                        }
                        final Map<?, ?> expected = listedRoots(info, narrow, policy);
                        final Map<?, ?> actual = listedRoots(info, wide, policy);
                        assertEquals(expected, actual, () -> policy + ": " + narrow);
                        assertEquals(new ArrayList<>(expected.keySet()), new ArrayList<>(actual.keySet()), () -> policy + ": " + narrow);
                    }
                }
            }
        }

        @Test
        void testWidePublicSelectionsKeepMappedRootsNestedDependenciesAndDuplicateTableRejection() {
            assertEquals("selection_root", fromClause("left"));
            assertEquals("selection_root", fromClause(" left\u3000"));
            assertEquals("selection_root, selection_child c", fromClause("LEFT"));
            assertEquals("selection_root, selection_child c", fromClause("left.id"));
            assertEquals("selection_root, selection_child c", fromClause("\u2007right\u202F"));
            assertEquals("selection_root, selection_child c", fromClause("excluded"));
            assertEquals("selection_root", fromClause("self"));

            final List<String> mixed = wide("left");
            mixed.add("left.id");
            assertEquals("selection_root, selection_child c",
                    AbstractQueryBuilder.getFromClause(List.of(Selection.builder(WideRoot.class).includedPropNames(mixed).build()), NamingPolicy.SNAKE_CASE));

            final List<String> duplicates = wide("right");
            duplicates.add("other0.id");
            assertThrows(IllegalArgumentException.class, () -> AbstractQueryBuilder
                    .getFromClause(List.of(Selection.builder(WideRoot.class).includedPropNames(duplicates).build()), NamingPolicy.SNAKE_CASE));

            final List<String> projected = wide("left");
            final String expectedColumns = String.join(", ", Collections.nCopies(31, "id AS \"id\"")) + ", left AS \"left\"";
            assertEquals("SELECT " + expectedColumns + " FROM selection_root",
                    PSC.selectFrom(Selection.builder(WideRoot.class).includedPropNames(projected).build()).build().query());
        }
    }

    @Nested
    class TableReferencesAndFromClauses {
        @Test
        void testFlatBeanContributesNoSubEntityTable() {
            // When no sub-entity table is listed, buildValidatedSubEntityFromTableRefs returns an empty list uniformly
            // (leaving the caller's single-table FROM path to validate and emit the primary table).
            assertEquals(List.of(),
                    PSC.select("id").buildValidatedSubEntityFromTableRefs(FlatRow.class, null, QueryUtil.selectPropNames(FlatRow.class, true, null)));
        }

        @Test
        void testFromRejectsControlOnlyTableName() {
            // U+0001 is not blank (Character.isWhitespace is false) but String.trim() drops it, so the
            // FROM list is empty after normalization and must be rejected.
            // reported by the control-or-space check, like a Unicode-space-only name.
            final IllegalArgumentException single = assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("\u0001"));
            assertEquals("expr must not consist only of control or space characters", single.getMessage());

            final IllegalArgumentException indexed = assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from(List.of("account", "\u0001")));
            assertEquals("tableNames[1] must not consist only of control or space characters", indexed.getMessage());
        }

        @Test
        void testReservedAliasAfterExplicitAsIsDiscarded() {
            final String sql = PSC.select("a").from("t AS FOR").build().query();
            assertEquals("SELECT a FROM t AS FOR", sql);
        }

        @Test
        void testUnicodeSpaceBeforeAnAliasIsNotPartOfTheName() {
            final String sql = PSC.select("a").from("account \u3000 alias").build().query();
            assertTrue(sql.contains("account") && sql.contains("alias"), sql);
            assertFalse(sql.contains("\u3000alias"), sql);
        }

        @Test
        void testFromOverloadsRetainTheCollectionHookForSubclasses() {
            class TrackingFrom extends SqlBuilder {
                int calls;

                TrackingFrom() {
                    super(PSC.sqlDialect());
                    _op = OperationType.QUERY;
                    _propOrColumnNames = List.of("*");
                }

                @Override
                public SqlBuilder from(final Collection<String> tables) {
                    calls++;
                    final List<String> rewritten = new ArrayList<>(tables);
                    rewritten.set(0, "renamed");
                    return super.from(rewritten);
                }
            }

            final TrackingFrom byArray = new TrackingFrom();
            final String[] tables = { "original", "second" };
            assertEquals("SELECT * FROM renamed, second", byArray.from(tables).build().query());
            assertEquals(1, byArray.calls);
            assertArrayEquals(new String[] { "original", "second" }, tables);

            final TrackingFrom byEntity = new TrackingFrom();
            assertEquals("SELECT * FROM renamed, second", byEntity.from(WideRoot.class, List.of(tables)).build().query());
            assertEquals(1, byEntity.calls);
        }

        @Test
        void testLeadingCommentsCanHideTheEntireTableReference() {
            final Dsl mysql = dialect("MySQL");
            final Dsl h2 = dialect("H2");
            final SqlBuilder select = mysql.select("*");
            assertThrows(IllegalArgumentException.class, () -> select.from("/* old */ #hidden\rt"));
            assertThrows(IllegalArgumentException.class, () -> h2.update("// old"));
            assertThrows(IllegalArgumentException.class, () -> mysql.deleteFrom("#old"));
            assertEquals("SELECT * FROM # old\nt", select.from("# old\nt").build().query());
            assertEquals("SELECT * FROM #temp", dialect("SQL Server").select("*").from("#temp").build().query());
            assertEquals("SELECT * FROM /* source */ \"--\"", PSC.select("*").from("/* source */ \"--\"").build().query());
            assertEquals("SELECT * FROM /* old */ t -- note\n", PSC.select("*").from("/* old */ t -- note").build().query());

            final String nested = "/* outer /* inner */ still hidden */";
            for (final String product : List.of("PostgreSQL", "SQL Server", "H2", "DB2")) {
                final SqlBuilder query = dialect(product).select("id");
                assertThrows(IllegalArgumentException.class, () -> query.from(nested), product);
                assertSql("SELECT id FROM " + nested + " t", List.of(), query.from(nested + " t").build());
            }
        }

        @Test
        void testDerivedColumnListKeepsThePrimaryAliasForMappedProperties() {
            for (final String alias : List.of("d(id)", "AS d (id)", "/* source */ d /* cols */ (id)")) {
                final SqlBuilder parent = PSC.select(AbstractQueryBuilderTest.ExcludedChildParent.class);
                final SqlBuilder child = PSC.select("userId").from("users").where(Filters.eq("status", 1));
                assertSql(
                        "SELECT d.id AS \"id\" FROM (SELECT user_id AS \"userId\" FROM users WHERE status = ?) " + alias
                                + " JOIN orders o ON o.user_id = d.id WHERE d.id = ?",
                        List.of(1, 42), parent.from(child, alias + " JOIN orders o ON o.user_id = d.id").where(Filters.eq("id", 42)).build());
            }

            for (final String alias : List.of("d(id)", "AS d (id)", "d (id, \"a, b\") /* columns */")) {
                final String from = "(SELECT user_id, name FROM users) " + alias + " JOIN orders o ON o.user_id = d.id";
                assertSql("SELECT d.id AS \"id\" FROM " + from + " WHERE d.id = ?", List.of(42),
                        PSC.select("id").from(from, Account.class).where(Filters.eq("id", 42)).build());
            }
        }

        @Test
        void testDerivedTableAliasStartsAfterTheClosingParenthesis() {
            for (final String source : List.of("(SELECT id FROM t)d", "(SELECT id FROM t)d(id)", "/* table */ (SELECT id FROM t) d(id)",
                    "LATERAL (SELECT id FROM t) AS d(id)", "LATERAL (SELECT id FROM t) d (id)")) {
                final String from = source + " JOIN u ON d.id = u.id";
                assertSql("SELECT d.id AS \"id\" FROM " + from + " WHERE d.id = ?", List.of(7),
                        PSC.select("id").from(from, Account.class).where(Filters.eq("id", 7)).build());
            }

            assertSql("SELECT id AS \"id\" FROM unnest (items) WHERE id = ?", List.of(7),
                    PSC.select("id").from("unnest (items)", Account.class).where(Filters.eq("id", 7)).build());
        }

        @Test
        void testMixedDollarQuotesCannotHideAnH2CommentAfterATable() {
            // H2 treats $ as a parameter and name$ as its label. Only $$ opens a string there.
            final String from = "(SELECT 1 AS id, 1 + $name$, $$'$$ AS x) -- note '$name$";
            for (final Dsl dsl : List.of(PSC, dialect("H2"))) {
                assertSql("SELECT id FROM " + from + "\n WHERE id = 42", List.of(), dsl.select("id").from(from).where("id = 42").build());
                final Selection mapped = Selection.builder(MixedDollarTable.class).tableAlias("t").build();
                assertThrows(IllegalArgumentException.class, () -> dsl.selectFrom(List.of(mapped)));
                assertThrows(IllegalArgumentException.class, () -> dsl.select("id").from(MixedDollarTable.class, "t"));
            }
        }

        @Test
        void testDoubledBracketCanExposeALineCommentUnderTheSqliteReading() {
            // This is a lexical boundary check. SQLite closes the identifier at the first ']'.
            final String fragment = "t.[a']] -- note ']";
            assertEquals(fragment + "\n", QueryUtil.terminateLineComment(fragment));
            assertEquals(fragment + "\n", QueryUtil.terminateLineComment(fragment + "\n"));
            for (final Dsl dsl : List.of(PSC, dialect("SQLite"))) {
                assertSql("SELECT id FROM t WHERE " + fragment + "\n ORDER BY id", List.of(), dsl.select("id").from("t").where(fragment).orderBy("id").build());
            }
            assertSql("SELECT id FROM t WHERE " + fragment + " ORDER BY id", List.of(),
                    dialect("SQL Server").select("id").from("t").where(fragment).orderBy("id").build());
            assertEquals("t.[a]]b]", QueryUtil.terminateLineComment("t.[a]]b]"));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from(AmbiguousBracketTable.class, "t"));
            assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(List.of(Selection.builder(AmbiguousBracketTable.class).tableAlias("t").build())));
        }

        @Test
        void testWithOrdinalityIsNotATableAlias() {
            final Dsl h2 = dialect("H2");
            for (final String suffix : List.of("WITH ORDINALITY", "with /* row number */ ordinality")) {
                final String source = "UNNEST(ARRAY[1, 2]) " + suffix;
                assertSql("SELECT c1 AS \"c1\" FROM " + source + " WHERE c1 = ?", List.of(2),
                        h2.select("c1").from(source, NumberRow.class).where(Filters.eq("c1", 2)).build());
                assertSql("SELECT d.id AS \"id\" FROM " + source + " d(id, row_id) WHERE d.id = ?", List.of(2),
                        h2.select("id").from(source + " d(id, row_id)", Account.class).where(Filters.eq("id", 2)).build());
            }
            assertSql("SELECT ordinality.id AS \"id\" FROM people ordinality", List.of(), h2.select("id").from("people ordinality", Account.class).build());
        }

        @Test
        void testGeneratedFromChecksLineBreaksBeforeChoosingTheEntityAlias() {
            for (final boolean includeChildren : List.of(false, true)) {
                for (final String alias : List.of("\r", " \n\t", "\r\n", "a\n")) {
                    assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(Account.class, alias, includeChildren).build());
                }
            }

            final var expected = PSC.selectFrom(Account.class, true).build();
            assertSql(expected.query(), expected.parameters(), PSC.selectFrom(Account.class, " \t\u00a0 ", true).build());
        }

        @Test
        void testBracketIdentifiersKeepAliasesOutsideQuotedNames() {
            final Dsl sqlServer = dialect("SQL Server");
            for (final Dsl dsl : List.of(PSC, sqlServer)) {
                for (final String name : List.of("[a]]  as  b]", "[:$x]]  as  b]", "[?x]]  as  b]", "t.[?]]  as  b]", "t. [:\u2160]]  as  b]")) {
                    assertEquals("SELECT " + name + " AS outputName FROM t", dsl.select(name + " AS outputName").from("t").build().query(), name);
                }
            }

            // With an explicit bracket-identifier dialect even a marker-like prefix belongs to the name.
            for (final Dsl dsl : List.of(sqlServer, dialect("SQLite"))) {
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
        void testColumnListInferenceLeavesFunctionsHintsAndIncompleteListsUnqualified() {
            for (final String source : List.of("LATERAL unnest (items)", "schema . unnest(items)", "people WITH (NOLOCK)", "people USE INDEX (by_id)",
                    "people PARTITION (p0)", "people TABLESAMPLE SYSTEM (10)", "people SAMPLE (5)", "(SELECT id FROM people) p(id,)")) {
                assertSql("SELECT id AS \"id\" FROM " + source, List.of(), PSC.select("id").from(source, Account.class).build());
            }
        }

        @Test
        void testPostgresRecordColumnsKeepTheirFunctionAlias() {
            for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"))) {
                for (final String declarations : List.of("id integer, label text", "id /* type */ bigint, amount numeric(10, 2), names text[]",
                        "id int, \"item)\" varchar(10) /* ) */")) {
                    final String from = "jsonb_to_record('{\"id\":2}') AS p(" + declarations + ") JOIN orders o ON p.id = o.user_id";
                    assertSql("SELECT p.id AS \"id\" FROM " + from + " WHERE p.id = ?", List.of(2),
                            dsl.select("id").from(from, Account.class).where(Filters.eq("id", 2)).build());
                }
            }
        }

        @Test
        void testColumnListOnAnOrdinaryTableKeepsItsAliasAfterAJoin() {
            for (final Dsl dsl : List.of(PSC, dialect("H2"), dialect("HSQL Database Engine"), dialect("PostgreSQL"))) {
                for (final String source : List.of("people AS p(id, reg)", "people p (id, reg)", "people /* label */ p(id, reg)",
                        "\"app\" . people p(id, \"other, column\") /* names */")) {
                    final String from = source + " JOIN people o ON p.id = o.id";
                    assertSql("SELECT p.id AS \"id\" FROM " + from + " WHERE p.id = ?", List.of(2),
                            dsl.select("id").from(from, Account.class).where(Filters.eq("id", 2)).build());
                }
                assertSql("SELECT \"p\".id AS \"id\" FROM people AS \"p\" (id, reg)", List.of(),
                        dsl.select("id").from("people AS \"p\" (id, reg)", Account.class).build());
            }
        }

        @Test
        void testDollarQuotedPunctuationDoesNotChangeThePrimaryTableOrCloseAJoin() {
            for (final String product : List.of("H2", "PostgreSQL")) {
                final Dsl dsl = dialect(product);
                final String tag = product.equals("H2") ? "$$" : "$note$";
                for (final String punctuation : List.of(") , x", ") JOIN fake", ") ON fake", ") USING (id)")) {
                    final String derived = "(SELECT id, " + tag + "abc" + punctuation + tag + " AS label FROM people) p";
                    final String from = derived + " JOIN orders o ON p.id = o.user_id";
                    assertSql("SELECT p.id AS \"id\" FROM " + from + " WHERE p.id = ?", List.of(1),
                            dsl.select("id").from(from, Account.class).where(Filters.eq("id", 1)).build());
                    assertSql("SELECT o.user_id AS \"o.userId\" FROM orders o JOIN " + derived + " ON p.id = o.user_id", List.of(),
                            dsl.select("o.userId").from("orders o").join(derived).on("p.id = o.user_id").build());
                    assertSql("SELECT * FROM orders CROSS JOIN " + derived, List.of(), dsl.select("*").from("orders").crossJoin(derived).build());

                    final SqlBuilder missing = dsl.select("*").from("orders").join(derived);
                    assertThrows(IllegalStateException.class, missing::build);
                }
            }
        }

        @Test
        void testNestedCommentsCannotSupplyAJoinConnector() {
            final String table = "u /* outside /* inside */ ON ignored */";
            for (final String product : List.of("PostgreSQL", "SQL Server", "H2", "DB2")) {
                final SqlBuilder query = dialect(product).select("*").from("t").join(table);
                assertThrows(IllegalStateException.class, query::build);
                assertSql("SELECT * FROM t JOIN " + table + " ON t.id = u.id", List.of(), query.on("t.id = u.id").build());
            }
        }

        @Test
        void testQuotedAliasCanTouchAJoinKeyword() {
            for (final String alias : List.of("\"acct\"", "[a]]b]", "`a`", "\"a JOIN b\"")) {
                for (final String join : List.of("JOIN", "LEFT JOIN", "INNER JOIN")) {
                    final String from = "account " + alias + join + " people p ON " + alias + ".id = p.id";
                    assertSql("SELECT " + alias + ".first_name AS \"firstName\" FROM " + from + " WHERE " + alias + ".id = ?", List.of(7),
                            PSC.select("firstName").from(from, Account.class).where(Filters.eq("id", 7)).build());
                }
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
        void testMysqlSubtractionDoesNotHideAChildParameter() {
            for (final Dsl base : List.of(NSC, Dsl.MSC)) {
                assertChildBinding(dialect(base, "MySQL"), "u JOIN v ON u.n--1 = v.n", "");
            }
        }
    }

    @Nested
    class TableAliasesAndDialectRules {
        @Test
        void testUnicodeTableAliasKeepsCommentsWithinItsEscapeClause() {
            for (final String product : List.of("H2", "PostgreSQL")) {
                final Dsl dsl = dialect(product);
                final String lineComment = product.equals("H2") ? "// label\n" : "-- label\n";
                for (final String alias : List.of("U&\"p!0072\" /* label */ UESCAPE /* value */ '!'", "U&\"p!0072\"" + lineComment + "UESCAPE-- value\n'!'")) {
                    for (final String declaration : List.of(alias, "AS " + alias)) {
                        final String from = "people " + declaration + " JOIN orders o ON " + alias + ".id = o.user_id";
                        assertSql("SELECT " + alias + ".id AS \"id\" FROM " + from + " WHERE " + alias + ".id = ?", List.of(1),
                                dsl.select("id").from(from, Account.class).where(Filters.eq("id", 1)).build());
                        assertSql("SELECT " + alias + ".id AS \"id\" FROM (SELECT id FROM people) " + declaration + "(id)", List.of(),
                                dsl.select(AbstractQueryBuilderTest.ExcludedChildParent.class)
                                        .from(dsl.select("id").from("people"), declaration + "(id)")
                                        .build());
                        // The entity alias overload accepts one identifier and disallows comments.
                        assertThrows(IllegalArgumentException.class, () -> dsl.select("id").from(Account.class, declaration));
                    }
                }
            }
        }

        @Test
        void testUnicodeQuotedAliasIncludesItsEscapeClause() {
            for (final Dsl dsl : List.of(PSC, dialect("H2"), dialect("PostgreSQL"))) {
                for (final String alias : List.of("U&\"pr\"", "U&\"p!0072\" UESCAPE '!'", "u&\"p!0072\" uescape'!'", "U&\"p\\0072\"")) {
                    for (final String declaration : List.of(alias, "AS " + alias)) {
                        final String from = "people " + declaration + " JOIN orders o ON " + alias + ".id = o.user_id";
                        assertSql("SELECT " + alias + ".id AS \"id\" FROM " + from + " WHERE " + alias + ".id = ?", List.of(1),
                                dsl.select("id").from(from, Account.class).where(Filters.eq("id", 1)).build());
                        assertSql("SELECT " + alias + ".id AS \"id\" FROM account " + declaration, List.of(),
                                dsl.select("id").from(Account.class, declaration).build());
                        assertSql("SELECT " + alias + ".id AS \"id\" FROM (SELECT id FROM people) " + declaration + "(id)", List.of(),
                                dsl.select(AbstractQueryBuilderTest.ExcludedChildParent.class)
                                        .from(dsl.select("id").from("people"), declaration + "(id)")
                                        .build());
                    }
                }
            }
        }

        @Test
        void testInvalidUnicodeAliasLeavesBothBuildersAvailable() {
            final SqlBuilder child = PSC.select("id").from("people");
            final SqlBuilder parent = PSC.select(AbstractQueryBuilderTest.ExcludedChildParent.class);
            for (final String malformed : List.of("U&\"\"", "U&\"unclosed", "U&\"name\" UESCAPE '+'", "U&\"name\" UESCAPE 'ab'",
                    "U&\"name\" /* label */ UESCAPE /* value */ 'ab'")) {
                assertThrows(IllegalArgumentException.class, () -> parent.from(child, "AS " + malformed), malformed);
                assertThrows(IllegalArgumentException.class, () -> parent.from(Account.class, malformed), malformed);
            }

            assertSql("SELECT U&\"p\"\"r\".id AS \"id\" FROM (SELECT id FROM people) AS U&\"p\"\"r\"", List.of(),
                    parent.from(child, "AS U&\"p\"\"r\"").build());
        }

        @Test
        void testSubscriptAliasesRespectUnicodeAndChainedGroups() {
            for (final String expression : List.of("\uD835\uDC00[']  as  b']", "e\u0301q[']  as  b']", "[:\u2160, ']  as  b']", "[?, ']  as  b']",
                    "matrix[1][']  as  b']", "matrix[1] [2] [']  as  b']")) {
                final String projection = expression + " AS outputName";
                final String select = "SELECT " + projection + " FROM t";
                assertEquals(select, PSC.select(projection).from("t").build().query(), expression);
                assertEquals(select, dialect("PostgreSQL").select(projection).from("t").build().query(), expression);
                final SubQuery child = new SubQuery("t", projection, null);
                assertEquals("SELECT x FROM u WHERE EXISTS (" + select + ")", PSC.select("x").from("u").where(new Exists(child)).build().query(), expression);
            }
        }

        @Test
        void testUnicodeEscapeLiteralCanTouchJoin() {
            final String alias = "U&\"p!0072\" UESCAPE '!'";
            for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"), dialect("H2"))) {
                for (final String join : List.of("JOIN", "LEFT JOIN")) {
                    final String tail = alias + join + " orders o ON " + alias + ".id = o.user_id";
                    assertSql("SELECT " + alias + ".id AS \"id\" FROM account " + tail, List.of(),
                            dsl.select("id").from("account " + tail, Account.class).build());
                    assertSql("SELECT " + alias + ".id AS \"id\" FROM (SELECT id FROM account) " + tail, List.of(),
                            dsl.select(AbstractQueryBuilderTest.ExcludedChildParent.class).from(dsl.select("id").from("account"), tail).build());
                }
            }
        }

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

        @Test
        void testMixedCaseKeywordTableAliasPreservedUnderSnakeCase() {
            assertSql("SELECT Value.id FROM orders Value", List.of(), PSC.select("Value.id").from("orders Value").build());
        }

        @Test
        void testSubpartitionAndNonIdentifierTrailingParensNotMistakenForAliasColumnList() {
            assertSql("SELECT o.id FROM orders SUBPARTITION (p0) o", List.of(), PSC.select("o.id").from("orders SUBPARTITION (p0) o").build());
            assertSql("SELECT id FROM fn('a')", List.of(), PSC.select("id").from("fn('a')").build());
            assertSql("SELECT id FROM t VERSION(1)", List.of(), PSC.select("id").from("t VERSION(1)").build());
        }

        @Test
        void testProtectedAppendOperationBeforeFromSkipsLeadingPaddingAtAliasBoundary() {
            for (final Map.Entry<String, String> testCase : List.of(Map.entry("  account a", "a"), Map.entry("\u00A0account a", "a"),
                    Map.entry("  account \u00A0a", ""), Map.entry("  account a\u00A0", ""))) {
                final SqlBuilder builder = new SqlBuilder(PSC.sqlDialect()) {
                };
                try {
                    builder._op = OperationType.QUERY;
                    builder._propOrColumnNames = List.of("firstName");
                    builder.setEntityClass(Account.class);
                    builder.appendOperationBeforeFrom(testCase.getKey());
                    if (testCase.getValue().isEmpty()) {
                        assertNull(builder._tableAlias, testCase.getKey());
                    } else {
                        assertEquals(testCase.getValue(), builder._tableAlias, testCase.getKey());
                    }
                } finally {
                    builder.releaseResources();
                }
            }
        }
    }

    @Nested
    class ProjectionOrderingAndDirectionHooks {
        @Test
        void testCompoundOrderByScansDoubledQuotesLoneSignsAndAnExtraParenthesis() {
            final String doubled = PSC.select("\"a\"\"b\" AS label")
                    .from("account")
                    .union(PSC.select("c AS label").from("archive"))
                    .orderBy("label")
                    .build()
                    .query();
            assertTrue(doubled.contains("\"a\"\"b\""), doubled);
            assertTrue(doubled.contains("ORDER BY"), doubled);

            final String signed = PSC.select("-. AS label").from("account").union(PSC.select("c AS label").from("archive")).orderBy("label").build().query();
            assertTrue(signed.contains("-."), signed);

            final String extraParen = PSC.select("(a)) AS label")
                    .from("account")
                    .union(PSC.select("c AS label").from("archive"))
                    .orderBy("label")
                    .build()
                    .query();
            assertTrue(extraParen.contains("(a))"), extraParen);
        }

        @Test
        void testGluedSubscriptWithABareBracketStaysVerbatim() {
            final String sql = PSC.select("myTags[[#]").from("account").build().query();
            assertTrue(sql.contains("my_tags[[#]") || sql.contains("myTags[[#]"), sql);
        }

        @Test
        void testH2OrderByRejectsALineCommentAfterAHashPair() {
            final Dsl h2 = dialect("H2");
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> h2.select("id").from("account").orderBy("a ## b // c"));
            assertTrue(failure.getMessage().contains("comment"), failure.getMessage());
        }

        @Test
        void testDirectionalArraysKeepVirtualDispatchAndAnIndependentMutableArrayList() {
            for (int variant = 0; variant < 4; variant++) {
                final String[] input = { "first", "second" };
                final TrackingBuilder builder = new TrackingBuilder();
                builder.from("t");
                applyDirection(builder, input, variant);
                assertArrayEquals(new String[] { "first", "second" }, input);
                assertEquals(ArrayList.class, builder.received.getClass());
                assertEquals(1, builder.calls);
                final String clause = variant < 2 ? "GROUP BY" : "ORDER BY";
                final String direction = variant % 2 == 0 ? "ASC" : "DESC";
                assertEquals("SELECT * FROM t " + clause + " changed " + direction + ", second " + direction + ", extra " + direction, builder.build().query());
                builder.received.clear();
                assertThrows(IllegalStateException.class, () -> builder.orderByAsc((String[]) null));
                assertEquals(1, builder.calls);
            }
        }

        @Test
        void testNullDirectionalArraysRemainMutableForOverridesAndBuiltInValidationCanRetry() {
            for (int variant = 0; variant < 4; variant++) {
                final TrackingBuilder builder = new TrackingBuilder();
                builder.from("t");
                applyDirection(builder, null, variant);
                assertEquals(List.of("extra"), builder.received);
                builder.build();
            }

            final SqlBuilder builder = PSC.select("*").from("t");
            assertThrows(IllegalArgumentException.class, () -> builder.orderByAsc((String[]) null));
            assertThrows(IllegalArgumentException.class, () -> builder.orderByAsc(new String[] { "id", null }));
            assertEquals("SELECT * FROM t ORDER BY id ASC, name ASC", builder.orderByAsc("id", "name").build().query());
        }

        @Test
        void testCompoundOrderBySubEntityWithoutFirstSelectLabelsFallsBackToColumns() {
            assertSql("SELECT id FROM employee UNION SELECT id FROM employee ORDER BY m.id DESC", List.of(),
                    Dsl.PSB.select("id").from(Employee.class).unionSelect(List.of("id")).from(Employee.class).orderByDesc("manager").build());
        }
    }

    private static Dsl dialect(final String product) {
        return dialect(PSC, product);
    }

    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static void assertTables(final String product, final String expression, final String... expected) {
        final SqlBuilder query = dialect(product).select("id");
        try {
            assertEquals(List.of(expected), query.buildValidatedSubEntityFromTableRefs(Employee.class, "e", List.of(expression)), expression);
        } finally {
            query.releaseResources();
        }
    }

    private static Selection account(final String alias) {
        return Selection.builder(Account.class).includedPropNames(List.of("id")).tableAlias(alias).build();
    }

    private static void assertChildBinding(final Dsl dsl, final String table, final String lineEnd) {
        final boolean named = dsl.sqlDialect().sqlPolicy() == SqlDialect.SqlPolicy.NAMED_SQL;
        final String first = named ? ":id" : "#{id}";
        final String second = named ? ":id_2" : "#{id_2}";
        final SqlBuilder child = dsl.select("id").from(table).where(Filters.eq("id", 2));
        assertSql("SELECT id FROM t WHERE id = " + first + " UNION SELECT id FROM " + table + lineEnd + " WHERE id = " + second, List.of(1, 2),
                dsl.select("id").from("t").where(Filters.eq("id", 1)).union(child).build());
    }

    private static Map<String, Class<?>> listedRoots(final BeanInfo info, final Collection<String> selections, final NamingPolicy policy) {
        return AbstractQueryBuilder.listedSubEntityProps(WideRoot.class, info, info.subEntityPropNameList, selections, policy, null, PSC.sqlDialect(), true);
    }

    private static String fromClause(final String item) {
        return AbstractQueryBuilder.getFromClause(List.of(Selection.builder(WideRoot.class).includedPropNames(wide(item)).build()), NamingPolicy.SNAKE_CASE);
    }

    private static List<String> wide(final String item) {
        final List<String> values = new ArrayList<>(Collections.nCopies(31, "id"));
        values.add(item);
        return values;
    }

    private static void applyDirection(final SqlBuilder builder, final String[] values, final int variant) {
        switch (variant) {
            case 0 -> builder.groupByAsc(values);
            case 1 -> builder.groupByDesc(values);
            case 2 -> builder.orderByAsc(values);
            case 3 -> builder.orderByDesc(values);
            default -> throw new AssertionError(variant);
        }
    }

    private static final class TrackingBuilder extends SqlBuilder {
        private List<String> received;
        private int calls;

        TrackingBuilder() {
            super(PSC.sqlDialect());
            _op = OperationType.QUERY;
            _propOrColumnNames = List.of("*");
        }

        private void inspect(final Collection<String> values) {
            received = (List<String>) values;
            calls++;
            if (!received.isEmpty()) {
                received.set(0, "changed");
            }
            received.add("extra");
        }

        @Override
        public SqlBuilder groupBy(final Collection<String> values, final SortDirection direction) {
            inspect(values);
            return super.groupBy(values, direction);
        }

        @Override
        public SqlBuilder orderBy(final Collection<String> values, final SortDirection direction) {
            inspect(values);
            return super.orderBy(values, direction);
        }
    }

    @lombok.Data
    static class FlatRow {
        private long id;
        private String name;
    }

    @Table(name = "employee", nonColumnFields = { "display" })
    public static class Employee {
        public long id;
        public String name;
        public String display;
        public Manager manager;
        public Manager supervisor;
    }

    @Table(name = "manager", alias = "m")
    public static class Manager {
        public long id;
    }

    @Table(name = "employee--source\n\u00a0")
    public static class CommentedTable {
        public long id;
    }

    @Table(name = "teams", alias = "t")
    public static class Team {
        public int id;
        public List<AbstractQueryBuilderTest.SubEntityPerson> people;
    }

    @Table(name = "(SELECT 1 AS id, 1 + $name$, $$'$$ AS x) -- note '$name$")
    public static class MixedDollarTable {
        public int id;
    }

    @Table(name = "t.[a']] -- note ']")
    public static class AmbiguousBracketTable {
        public int id;
    }

    public static class NumberRow {
        public int c1;
    }

    @Table(name = "selection_root", nonColumnFields = { "excluded" })
    public static class WideRoot {
        private int id;
        @Column("left")
        private int leftId;
        private Child left;
        private Child right;
        private Child other0;
        private Child other1;
        private Child other2;
        private Child other3;
        private Child excluded;
        private WideRoot self;

        public int getId() {
            return id;
        }

        public void setId(final int value) {
            id = value;
        }

        public int getLeftId() {
            return leftId;
        }

        public void setLeftId(final int value) {
            leftId = value;
        }

        public Child getLeft() {
            return left;
        }

        public void setLeft(final Child value) {
            left = value;
        }

        public Child getRight() {
            return right;
        }

        public void setRight(final Child value) {
            right = value;
        }

        public Child getOther0() {
            return other0;
        }

        public void setOther0(final Child value) {
            other0 = value;
        }

        public Child getOther1() {
            return other1;
        }

        public void setOther1(final Child value) {
            other1 = value;
        }

        public Child getOther2() {
            return other2;
        }

        public void setOther2(final Child value) {
            other2 = value;
        }

        public Child getOther3() {
            return other3;
        }

        public void setOther3(final Child value) {
            other3 = value;
        }

        public Child getExcluded() {
            return excluded;
        }

        public void setExcluded(final Child value) {
            excluded = value;
        }

        public WideRoot getSelf() {
            return self;
        }

        public void setSelf(final WideRoot value) {
            self = value;
        }
    }

    @Table(name = "selection_child", alias = "c")
    public static class Child {
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int value) {
            id = value;
        }
    }

    @Table(name = "prefixed_item")
    public static class PrefixedColumnEntity {
        @Column("id_val")
        private int id;
        @Column("code")
        private String codeLong;

        public int getId() {
            return id;
        }

        public void setId(final int value) {
            id = value;
        }

        public String getCodeLong() {
            return codeLong;
        }

        public void setCodeLong(final String value) {
            codeLong = value;
        }
    }

    @Table(name = "qualified_child")
    public static class QualifiedChild {
        @Column("q.label")
        private String label;

        public String getLabel() {
            return label;
        }

        public void setLabel(final String value) {
            label = value;
        }
    }

    @Table(name = "qualified_parent")
    public static class QualifiedParent {
        private int id;
        private QualifiedChild child;

        public int getId() {
            return id;
        }

        public void setId(final int value) {
            id = value;
        }

        public QualifiedChild getChild() {
            return child;
        }

        public void setChild(final QualifiedChild value) {
            child = value;
        }
    }
}
