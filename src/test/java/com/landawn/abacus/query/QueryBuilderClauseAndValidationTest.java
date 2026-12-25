package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.MSC;
import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertRejectedProjection;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.condition.Clause;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.CrossJoin;
import com.landawn.abacus.query.condition.GroupBy;
import com.landawn.abacus.query.condition.In;
import com.landawn.abacus.query.condition.Limit;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.OrderBy;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Using;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.OperationType;

/** Clause boundaries, sequencing, join/USING validation, ordering, pagination, and DML validation. */
class QueryBuilderClauseAndValidationTest extends TestBase {

    @Nested
    class ProjectionAndAliasValidation {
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

        @Test
        void testStandardProjectionStringsExposeOnlyTheCorrectDestinations() {
            assertTrue(PSC.select("DISTINCT ON ('C:\\' || 'x') id").into("target").from("t").build().query().startsWith("INSERT INTO target (id)"));
            assertTrue(PSC.select("t.arr['C:\\' || 'x']").into("target").from("t").build().query().startsWith("INSERT INTO target (arr['C:\\' || 'x'])"));
            assertTrue(PSC.select("'C:\\' AS p, E'a\\'b' AS q").into("target").from("t").build().query().startsWith("INSERT INTO target (p, q)"));
        }

        @Test
        void testAliasedWildcardsAndDuplicateAliasesRejectBeforeConsumingChild() {
            for (final SqlBuilder parent : List.of(PSC.select("* AS result"), PSC.select("p.* AS result"), PSC.select(Map.of("p.*", "result")),
                    PSC.select(Map.of("COUNT(*) AS n", "total")))) {
                final SqlBuilder child = PSC.select("id").from("people").where(Filters.eq("status", 1));
                try {
                    assertThrows(IllegalArgumentException.class, () -> parent.from(child, "p"));
                    assertEquals(0, parent._sb.length());
                    assertSql("SELECT id FROM people WHERE status = ?", List.of(1), child.build());
                } finally {
                    parent.releaseResources();
                    child.releaseResources();
                }
            }
            assertSql("SELECT p.*, COUNT(*) AS total FROM people p", List.of(), PSC.select("p.*", "COUNT(*) AS total").from("people p").build());
            assertSql("SELECT CAST(id AS varchar) AS \"label\" FROM people", List.of(),
                    PSC.select(Map.of("CAST(id AS varchar)", "label")).from("people").build());
        }

        @Test
        void testResultAliasesDoNotSelectTablesAndSiblingPathsHaveAnOwner() {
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
        void testTableMappingsAreCheckedForImplicitAndExplicitQualifiers() {
            assertThrows(IllegalArgumentException.class, () -> PSC.select("child.id").from(InvalidChildParent.class));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("p.child.id").from(InvalidChildParent.class, "p"));
            assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(InvalidChild.class));
            assertThrows(IllegalArgumentException.class, () -> PSC.update(InvalidChild.class, Set.of()));
            assertThrows(IllegalArgumentException.class, () -> PSC.selectCountFrom(InvalidChild.class));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").innerJoin(PaddedTable.class, "p"));
            final SqlBuilder into = PSC.select("id", "a.devices.name").into(Account.class);
            try {
                assertThrows(IllegalArgumentException.class, () -> into.from("t a"));
            } finally {
                into.releaseResources();
            }
        }

        @Test
        void testAliasesAndCastsDoNotChangeTheMeaningOfProjectionItems() {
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
        void testEntityAliasRequiresACompleteIndexHint() {
            final SqlBuilder builder = PSC.select("id");
            for (final String hint : List.of("USE HASH (idx)", "FORCE INDEX FOR GROUP (idx)", "IGNORE KEY FOR FILTER (idx)", "USE INDEX", "WITH NOLOCK")) {
                assertThrows(IllegalArgumentException.class, () -> builder.from(Account.class, "a " + hint), hint);
            }
            assertSql("SELECT a.id AS \"id\" FROM account a USE INDEX FOR ORDER BY (idx)", List.of(),
                    builder.from(Account.class, "a USE INDEX FOR ORDER BY (idx)").build());
        }

        @Test
        void testDefaultTableAndAliasValidationAccountsForComments() {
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
            final Dsl server = namedDialect("SQL Server");
            final Dsl postgres = namedDialect("PostgreSQL");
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
            for (final Dsl dsl : List.of(namedDialect("SQL Server"), namedDialect("SQLite"))) {
                for (final String item : List.of("id AS [bad", "id AS label, other AS [bad")) {
                    assertRejectedProjection(dsl.select(item), query -> query.from("t"));
                }
                // selectFrom owns its builder until it returns. A failed projection must release it on the caller's behalf.
                final Selection invalid = Selection.builder(Account.class).includedPropNames(List.of("id AS [bad")).build();
                assertThrows(IllegalArgumentException.class, () -> dsl.selectFrom(invalid));
                assertEquals(active, AbstractQueryBuilder.activeStringBuilderCounter.get());

                assertSql("SELECT id AS [myLabel] FROM t WHERE id = :id", List.of(1),
                        dsl.select("id AS [myLabel]").from("t").where(Filters.eq("id", 1)).build());
            }
            for (final Dsl dsl : List.of(namedDialect("PostgreSQL"), namedDialect("H2"))) {
                assertRejectedProjection(dsl.select("id AS $$bad"), query -> query.from("t"));
            }
            assertRejectedProjection(namedDialect("PostgreSQL").select("id AS $tag$bad"), query -> query.into("backup"));
            // The builder quotes a map alias itself. Its contents are label text, never SQL delimiters.
            assertEquals("SELECT id AS \"[myLabel\" FROM t", namedDialect("SQL Server").select(Map.of("id", "[myLabel")).from("t").build().query());
            assertRejectedProjection(PSC.select(Map.of("'bad", "label")), query -> query.from("t"));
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

            final SqlBuilder server = namedDialect("SQL Server").select("id").from("#temp");
            assertThrows(IllegalArgumentException.class, () -> server.orderBy("#temp.[bad"));
            assertEquals("SELECT id FROM #temp ORDER BY #temp.[good]", server.orderBy("#temp.[good]").build().query());

            assertRejectedProjection(PSC.insert("id", "'bad"), builder -> builder.into("t"));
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

            assertRejectedProjection(PSC.select("child"), builder -> builder.from(BrokenMappingParent.class));
            assertRejectedProjection(PSC.select("child.invalidName"), builder -> builder.from(BrokenMappingParent.class));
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
    }

    @Nested
    class ClauseStateAndSequencing {
        @Test
        void testAppendRejectsUnterminatedBlockCommentAndKeepsTheBuilder() {
            final SqlBuilder builder = PSC.select("id").from("account");
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> builder.append("frag /* open"));
            assertTrue(failure.getMessage().contains("unterminated block comment"), failure.getMessage());

            final String sql = builder.where(Filters.eq("id", 1)).build().query();
            assertEquals("SELECT id FROM account WHERE id = ?", sql);
        }

        @Test
        void testCriteriaClauseOrderAndLimitAfterOffset() {
            final var ordered = PSC.select("id").from("account").orderBy("id");
            final IllegalStateException whereAfterOrder = assertThrows(IllegalStateException.class,
                    () -> ordered.append(Criteria.builder().where(Filters.eq("status", 1)).build()));
            assertEquals("'WHERE' must be added before 'ORDER BY'", whereAfterOrder.getMessage());

            final var offset = PSC.select("id").from("account").offset(2);
            final IllegalStateException criteriaLimit = assertThrows(IllegalStateException.class,
                    () -> offset.append(Criteria.builder().limit("9999999999999999999").build()));
            assertTrue(criteriaLimit.getMessage().contains("'" + "LIMIT" + "' must be added before '" + "OFFSET" + "'"), criteriaLimit.getMessage());
        }

        @Test
        void testLimitExpressionAfterOffsetRequiresLimitFirst() {
            final var builder = PSC.select("id").from("account").offset(3);
            final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> builder.append(new Limit("9999999999999999999")));
            assertTrue(failure.getMessage().contains("LIMIT") && failure.getMessage().contains("OFFSET"), failure.getMessage());
        }

        @Test
        void testJournalGrowsWhenNestedCheckpointsExceedTheInitialCapacity() throws Exception {
            // Under a positional policy bindings alone roll back by length without a journal; a registered join alias is
            // journaled state, so every nested checkpoint opens a journal level.
            final SqlBuilder builder = PSC.select("a.id").from("account a").join(Account.class, "b").on("b.id = a.id").where(Filters.eq("a.id", 1));
            final String expected = PSC.select("a.id")
                    .from("account a")
                    .join(Account.class, "b")
                    .on("b.id = a.id")
                    .where(Filters.eq("a.id", 1))
                    .build()
                    .query();
            nestLibraryCheckpoints(builder, 5);

            final Field journalField = AbstractQueryBuilder.class.getDeclaredField("_mutationJournal");
            journalField.setAccessible(true);
            final Object journal = journalField.get(builder);
            final Field offsets = journal.getClass().getDeclaredField("offsets");
            offsets.setAccessible(true);
            assertTrue(((int[]) offsets.get(journal)).length >= 8, "the fifth nested checkpoint grows the journal arrays");

            assertEquals(expected, builder.build().query());
        }

        @Test
        void testMappedWhereNeedsAnOperatorAfterNot() {
            final SqlBuilder query = PSC.select("id").from(Flags.class);
            assertThrows(IllegalArgumentException.class, () -> query.where("where NOT enabled"));
            assertSql("SELECT id AS \"id\" FROM flags WHERE location NOT IN (1, 2)", List.of(), query.where("where NOT IN (1, 2)").build());
        }

        @Test
        void testMySqlCommentContainingNestedOpenerDoesNotMaskAClause() {
            final SqlBuilder query = dialect("MySQL").select("id").from("t");
            assertThrows(IllegalArgumentException.class, () -> query.where("/* /* */ WHERE active = 1"));
            assertSql("SELECT id FROM t WHERE active = ?", List.of(1), query.where(Filters.eq("active", 1)).build());
        }

        @Test
        void testPostgresHashOperatorPreservesAliasesAndJoinConnectors() {
            final Dsl pg = namedDialect("PostgreSQL");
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

            for (final Dsl dsl : List.of(PSC, namedDialect("MySQL"))) {
                final SqlBuilder other = dsl.select("*").from("t");
                assertThrows(IllegalArgumentException.class, () -> other.orderBy("flagBits # 2"));
                assertEquals("SELECT * FROM t", other.build().query());
            }
        }

        @Test
        void testStraddlingEscapedMyBatisMarkerWithoutClosingBraceIsRejected() {
            final SqlBuilder builder = new SqlBuilder(PSC.sqlDialect()) {
            };
            try {
                builder._op = OperationType.QUERY;
                builder._sb.append("SELECT id FROM t WHERE a = \\");
                final int lenBefore = builder._sb.length();
                assertThrows(IllegalArgumentException.class, () -> builder.appendStringExpr("#{x", false));
                assertEquals(lenBefore, builder._sb.length());
            } finally {
                builder.releaseResources();
            }
        }

        @Test
        void testAppendRawExprLeadingJoinConnectorAndLoneCarriageReturn() {
            assertSql("SELECT id FROM t JOIN orders o /* ok */ ON o.id = t.id WHERE t.id = ?", List.of(1),
                    PSC.select("id").from("t").join("orders o").append(" /* ok */ ON o.id = t.id").where(Filters.eq("t.id", 1)).build());

            final SqlBuilder hidden = PSC.select("id").from("t").join("orders o").append("ON o.id = t.id JOIN items i -- note\r ON i.id = o.id");
            try {
                final IllegalStateException ex = assertThrows(IllegalStateException.class, () -> hidden.where("t.id = 1"));
                assertTrue(ex.getMessage().contains("carriage return"), ex.getMessage());
            } finally {
                hidden.releaseResources();
            }

            final SqlBuilder leadingCommentCr = PSC.select("id").from("t").join("orders o").append("  -- note\r ON o.id = t.id");
            try {
                assertThrows(IllegalStateException.class, () -> leadingCommentCr.where("t.id = 1"));
            } finally {
                leadingCommentCr.releaseResources();
            }
        }

        @Test
        void testFreshBuilderAndCompatibleDialectChecks() throws ReflectiveOperationException {
            final SqlBuilder fresh = new SqlBuilder(PSC.sqlDialect()) {
            };
            final SqlBuilder sameDialect = new SqlBuilder(PSC.sqlDialect()) {
            };
            final SqlBuilder named = new SqlBuilder(NSC.sqlDialect()) {
            };
            final SqlBuilder noChange = new SqlBuilder(Dsl.PSB.sqlDialect()) {
            };
            final SqlBuilder quoted = new SqlBuilder(PSC.sqlDialect().toBuilder().identifierQuote(SqlDialect.IdentifierQuote.BACKTICK).build()) {
            };
            final SqlBuilder customHandler = new SqlBuilder(
                    NSC.sqlDialect().toBuilder().namedParameterHandler((sb, name) -> sb.append('@').append(name)).build()) {
            };
            final SqlBuilder mysql = new SqlBuilder(dialect("MySQL").sqlDialect()) {
            };
            final SqlBuilder customTok = new SqlBuilder(
                    PSC.sqlDialect().toBuilder().tokenizerConfig(SqlParser.TokenizerConfig.builder().withSeparator("::").build()).build()) {
            };
            try {
                assertTrue(fresh.isFreshUnusedBuilder());
                assertTrue(fresh.hasCompatibleSubQueryDialect(sameDialect));
                assertFalse(fresh.hasCompatibleSubQueryDialect(named));
                assertFalse(fresh.hasCompatibleSubQueryDialect(noChange));
                assertFalse(fresh.hasCompatibleSubQueryDialect(quoted));
                assertFalse(named.hasCompatibleSubQueryDialect(customHandler));
                assertFalse(fresh.hasCompatibleSubQueryDialect(mysql));
                assertFalse(fresh.hasCompatibleSubQueryDialect(customTok));

                final Field claimedSlots = AbstractQueryBuilder.class.getDeclaredField("_claimedSlots");
                claimedSlots.setAccessible(true);
                final Field owedJoinConnectors = AbstractQueryBuilder.class.getDeclaredField("_owedJoinConnectors");
                owedJoinConnectors.setAccessible(true);

                fresh._op = OperationType.QUERY;
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._op = null;

                fresh._sb.append('x');
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._sb.setLength(0);

                fresh._parameters.add(1);
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._parameters.clear();

                claimedSlots.setInt(fresh, 1);
                assertFalse(fresh.isFreshUnusedBuilder());
                claimedSlots.setInt(fresh, 0);

                fresh._renderedNamedParameterTokens = Map.of("x", "@x");
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._renderedNamedParameterTokens = null;

                fresh._hasGeneratedParameterPlaceholder = true;
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._hasGeneratedParameterPlaceholder = false;

                fresh._propOrColumnNames = List.of("id");
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._propOrColumnNames = null;

                fresh._propOrColumnNameAliases = Map.of("id", "i");
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._propOrColumnNameAliases = null;

                fresh._multiSelects = List.of(Selection.builder(Account.class).build());
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._multiSelects = null;

                fresh._props = Map.of("id", 1);
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._props = null;

                fresh._propsList = List.of(Map.of("id", 1));
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._propsList = null;

                fresh._selectModifier = "DISTINCT";
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._selectModifier = null;

                fresh._tableName = "t";
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._tableName = null;

                fresh._tableAlias = "a";
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._tableAlias = null;

                fresh._entityClass = Account.class;
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._entityClass = null;

                fresh._entityInfo = ParserUtil.getBeanInfo(Account.class);
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._entityInfo = null;

                fresh._propColumnNameMap = ImmutableMap.of("id", new QueryUtil.ColumnInfo("id", true));
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._propColumnNameMap = null;

                fresh._aliasPropColumnNameMap = Map.of("a", Map.of());
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._aliasPropColumnNameMap = null;

                fresh._isForConditionOnly = true;
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._isForConditionOnly = false;

                fresh._hasFromBeenSet = true;
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._hasFromBeenSet = false;

                fresh._joinConditionAllowed = true;
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._joinConditionAllowed = false;

                owedJoinConnectors.setInt(fresh, 1);
                assertFalse(fresh.isFreshUnusedBuilder());
                owedJoinConnectors.setInt(fresh, 0);

                fresh._selectKeywordEndIdx = 6;
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._selectKeywordEndIdx = -1;

                fresh._hasSetOperation = true;
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._hasSetOperation = false;

                fresh._hasCompletedSetOperation = true;
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._hasCompletedSetOperation = false;

                fresh._setListStarted = true;
                assertFalse(fresh.isFreshUnusedBuilder());
                fresh._setListStarted = false;

                assertTrue(fresh.isFreshUnusedBuilder());
            } finally {
                fresh.releaseResources();
                sameDialect.releaseResources();
                named.releaseResources();
                noChange.releaseResources();
                quoted.releaseResources();
                customHandler.releaseResources();
                mysql.releaseResources();
                customTok.releaseResources();
            }
        }

        @Test
        void testMultiLineMyBatisBindingMarkerEndValidationMatrix() {
            assertEquals(-1, AbstractQueryBuilder.multiLineMyBatisBindingMarkerEnd("#", 0));
            assertEquals(-1, AbstractQueryBuilder.multiLineMyBatisBindingMarkerEnd("#x", 0));
            assertEquals(-1, AbstractQueryBuilder.multiLineMyBatisBindingMarkerEnd("#{   }", 0));
            assertEquals(-1, AbstractQueryBuilder.multiLineMyBatisBindingMarkerEnd("#{a[0}", 0));
            assertEquals(-1, AbstractQueryBuilder.multiLineMyBatisBindingMarkerEnd("#{a['k}", 0));
            assertEquals(-1, AbstractQueryBuilder.multiLineMyBatisBindingMarkerEnd("#{a]}", 0));

            for (final String valid : List.of("#{a['k']}", "#{a[\"k\"]}", "#{a['x\r\ny']}", "#{a,\n\t jdbcType=VARCHAR}", "#{a,\r\n jdbcType=VARCHAR}",
                    "#{a.b, mode=IN, typeHandler=p.Outer$Inner(1:2)}")) {
                assertEquals(valid.length(), AbstractQueryBuilder.multiLineMyBatisBindingMarkerEnd(valid, 0), valid);
            }

            for (final String invalid : List.of("#{a['x[y']}", "#{a['x]y']}", "#{a['x\"y']}", "#{a[\"x'y\"]}", "#{a['x\ry']}", "#{a['x\r']}", "#{a['x--y']}",
                    "#{a['x\\y']}", "#{a['x", "#{a,\r jdbcType=VARCHAR}", "#{a\r", "#{$a}", "#{a\u00ADb}", "#{a!b}", "#{a'b}")) {
                assertEquals(-1, AbstractQueryBuilder.multiLineMyBatisBindingMarkerEnd(invalid, 0), invalid);
            }
        }
    }

    @Nested
    class JoinConnectorValidation {
        @Test
        void testJoinCannotDependOnAConnectorFromAnotherServerVersion() {
            // Expanding every comment at once hides the comma after the unconnected JOIN on older servers.
            final String table = "b /*!50000 JOIN c */ /*!60000 ON c.id = b.id */ /*!50000 , d */";
            final SqlBuilder query = dialect("MySQL").select("*").from("a");
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> query.crossJoin(table));
            assertTrue(failure.getMessage().contains("comma"), failure::getMessage);
            assertSql("SELECT * FROM a JOIN b ON b.id = a.id", List.of(), query.join("b").on("b.id = a.id").build());
        }

        @Test
        void testCrossJoinChecksForConnectorsAcrossMultipleComments() {
            final SqlBuilder builder = PSC.select("id").from("t");
            assertThrows(IllegalArgumentException.class, () -> builder.crossJoin("u /* one */ ON u.id = t.id /* two */"));
            assertSql("SELECT id FROM t CROSS JOIN u /* one */ other /* two */", List.of(), builder.crossJoin("u /* one */ other /* two */").build());
        }

        @Test
        void testJoinAfterCommaRequiresItsOwnConnector() {
            final String source = "orders o ON o.id = t.id, users u";
            assertSql("SELECT id FROM t JOIN " + source, List.of(), PSC.select("id").from("t").join(source).build());
            final String joined = "orders o ON o.id = t.id POSITIONAL JOIN items i ON i.id = o.id";
            assertSql("SELECT id FROM t JOIN " + joined, List.of(), PSC.select("id").from("t").join(joined).build());
            final SqlBuilder incomplete = PSC.select("id").from("t").join(source + " JOIN items i");
            assertThrows(IllegalStateException.class, incomplete::build);
        }

        @Test
        void testOnRejectsTooManyExecutableCommentVersionsAndKeepsConnectorOpen() {
            final String joins = IntStream.range(0, 17)
                    .mapToObj(i -> " /*!" + (50000 + i) + " JOIN c" + i + " ON c" + i + ".id = b.id */")
                    .collect(Collectors.joining());
            final SqlBuilder query = dialect("MySQL").select("*").from("a").join("b");
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> query.on("a.id = b.id" + joins));
            assertTrue(failure.getMessage().contains("more than 16 distinct server versions"), failure::getMessage);
            assertSql("SELECT * FROM a JOIN b ON a.id = b.id WHERE status = ?", List.of(1), query.on("a.id = b.id").where(Filters.eq("status", 1)).build());
        }

        @Test
        void testInvalidEntityAliasCannotHideTheJoinPredicate() {
            final SqlBuilder builder = PSC.select("*").from("t");
            assertThrows(IllegalArgumentException.class, () -> builder.join(Account.class, "o ##"));
            assertEquals("SELECT * FROM t JOIN account o ON t.id = o.id", builder.join(Account.class, "o").on("t.id = o.id").build().query());
        }

        @Test
        void testVersionLimitAccountsForAnsiQuotesAndNoBackslashEscapes() {
            final String joins = IntStream.range(0, 17).mapToObj(i -> " /*!" + (50000 + i) + " JOIN c" + i + " ON 1 = 1 */").collect(Collectors.joining());
            for (final String quote : List.of("\"", "'")) {
                // Under ANSI_QUOTES or NO_BACKSLASH_ESCAPES the quote after the backslash can expose the joins.
                final String table = "b ON b.x = " + quote + "\\" + quote + joins + quote;
                final SqlBuilder query = dialect("MySQL").select("*").from("a");
                final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> query.join(table));
                assertTrue(failure.getMessage().contains("more than 16 distinct server versions"), failure::getMessage);
                assertSql("SELECT * FROM a JOIN b ON b.id = a.id", List.of(), query.join("b").on("b.id = a.id").build());
            }
        }

        @Test
        void testCriteriaJoinDoesNotTreatBoundOrQuotedNamesAsConnectors() {
            for (final String table : List.of("fn(:on) f", "fn(#{using}) f", "\"on\" f", "(SELECT 'USING' AS x) f", "##events f")) {
                final Criteria criteria = Criteria.builder().join(table, Filters.expr("a.id = f.id")).build();
                assertSql("SELECT * FROM a JOIN " + table + " ON a.id = f.id", List.of(), PSC.select("*").from("a").append(criteria).build());
            }
        }

        @Test
        void testFromSeparatorDoesNotSplitAtQualifiedJoinIdentifier() {
            assertSql("SELECT * FROM schema. join a, other", List.of(), PSC.select("*").from("schema. join a, other").build());
        }

        @Test
        void testCrossJoinRejectsPlainEscapeStringConnectorOutsidePostgresAndMysql() {
            for (final Dsl dsl : List.of(PSC, dialect("SQL Server"), dialect("SQLite"), dialect("Oracle"))) {
                assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("a").crossJoin("(SELECT E'\\') t ON 1=1"));
            }
        }

        @Test
        void testJoinConnectorOwedFloorAndLoneCarriageReturnFlagLifecycle() {
            // Two joins owe two connectors; an ON with a second ON and a trailing comma is rejected immediately.
            final SqlBuilder doubleJoin = PSC.select("*").from("a").join("b JOIN c");
            assertThrows(IllegalArgumentException.class, () -> doubleJoin.on("c.id = b.id ON 1=1, d"));
            doubleJoin.releaseResources();

            // Paying a connector hidden behind a lone '\r' comment clears the lone-CR hint for later joins.
            final SqlBuilder cleared = PSC.select("*").from("a").join("b -- x\r ON 1=1").on("b.id = a.id").join("c");
            final IllegalStateException plainMissing = assertThrows(IllegalStateException.class, () -> cleared.where("a.id = 1"));
            assertFalse(plainMissing.getMessage().contains("lone carriage return"), plainMissing.getMessage());
            cleared.releaseResources();

            // A join opened inside on(...) whose own ON follows a retained lone '\r' comment sets the lone-CR hint.
            final SqlBuilder nestedHidden = dialect("SQLite").select("*").from("a").join("b").on("b.id = a.id JOIN c -- x\r ON c.id = b.id");
            final IllegalStateException hiddenErr = assertThrows(IllegalStateException.class, () -> nestedHidden.where("a.id = 1"));
            assertTrue(hiddenErr.getMessage().contains("lone carriage return"), hiddenErr.getMessage());
            nestedHidden.releaseResources();
        }

        @Test
        void testExecutableCommentsDetectCommaAndLineCommentsInJoinConnectors() {
            final Dsl mysql = dialect("MySQL");

            final SqlBuilder commaInComment = mysql.select("*").from("a");
            assertThrows(IllegalArgumentException.class, () -> commaInComment.join("b /*!50000 , c */ /*!99999 ON 1=1 */"));
            commaInComment.releaseResources();

            final SqlBuilder commentJoin = mysql.select("*").from("a").join("b /*!50000 -- it's\n JOIN c */ /*!99999 ON 1=1 */");
            assertThrows(IllegalStateException.class, () -> commentJoin.where("a.id = 1"));
            commentJoin.releaseResources();
        }

        @Test
        void testEntityAliasRejectsNbspInHintsAmbiguousMarkerAndClosingOpenMyBatisMarker() {
            assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from(Account.class, "a\u00A0USE INDEX (i)"));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from(Account.class, "a USE INDEX (#{x,y='})"));

            final SqlBuilder openJoin = PSC.select("*").from("t #{open");
            assertThrows(IllegalArgumentException.class, () -> openJoin.join("u} ON 1=1"));
            assertThrows(IllegalArgumentException.class, () -> openJoin.join(Account.class, "u USE INDEX (idx})"));
            openJoin.releaseResources();
        }
    }

    @Nested
    class JoinUsingValidation {
        @Test
        void testUsingRechecksCustomColumnRendererUnderSqliteBracketRules() {
            final SqlBuilder query = new SqlBuilder(dialect("SQLite").sqlDialect()) {
                @Override
                protected void appendColumnName(final String propName) {
                    switch (propName) {
                        case "missingQuote" -> _sb.append("\"user");
                        case "qualifier" -> _sb.append("[a]].id]");
                        case "invalidTail" -> _sb.append("[a]]\".id]");
                        default -> super.appendColumnName(propName);
                    }
                }
            };
            query._op = OperationType.QUERY;
            query._propOrColumnNames = List.of("*");
            query.from("a").join("b");
            for (final String column : List.of("missingQuote", "qualifier", "invalidTail")) {
                assertThrows(IllegalArgumentException.class, () -> query.using(column), column);
            }
            assertSql("SELECT * FROM a JOIN b USING (id)", List.of(), query.using("id").build());
        }

        @Test
        void testUsingRejectsIncompleteAndAdjacentDelimitedNames() {
            final SqlBuilder query = PSC.select("*").from("a").join("b");
            for (final String columns : List.of("\"id\" \"tenant\"", "(\"id\", \"tenant)", "id \"tenant\"")) {
                assertThrows(IllegalArgumentException.class, () -> query.using(columns), columns);
            }
            assertSql("SELECT * FROM a JOIN b USING (\"id\", \"tenant\")", List.of(), query.using("(\"id\", \"tenant\")").build());
        }

        @Test
        void testUsingParenthesizedListIsWrappedOnlyOnceAcrossOverloads() {
            final String columns = " (id, firstName, \"region, (old)\") ";
            for (final SqlBuilder builder : List.of(PSC.select("*").from(Account.class, "a").join("people p").using(columns),
                    PSC.select("*").from(Account.class, "a").join("people p").using(new String[] { columns }),
                    PSC.select("*").from(Account.class, "a").join("people p").using(List.of(columns)))) {
                assertSql("SELECT * FROM account a JOIN people p USING (id, first_name, \"region, (old)\") WHERE a.id = ?", List.of(42),
                        builder.where(Filters.eq("id", 42)).build());
            }
        }

        @Test
        void testUsingRechecksColumnsRenderedBySubclassBeforeCommitting() {
            final SqlBuilder builder = new SqlBuilder(PSC.sqlDialect()) {
                @Override
                protected void appendColumnName(final String name) {
                    switch (name) {
                        case "legacyId" -> _sb.append("legacy_id /* old */");
                        case "deleted" -> _sb.append("");
                        case "broken" -> _sb.append("a,,b");
                        default -> super.appendColumnName(name);
                    }
                }
            };
            builder._op = OperationType.QUERY;
            builder._propOrColumnNames = List.of("id");
            builder.from("orders").join("items");
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> builder.using("id", "legacyId"));
            assertTrue(failure.getMessage().contains("SQL comment token"), failure.getMessage());
            for (final String column : List.of("deleted", "broken")) {
                assertThrows(IllegalArgumentException.class, () -> builder.using("id", column));
                assertThrows(IllegalArgumentException.class, () -> builder.on(Filters.using("id", column)));
            }
            assertSql("SELECT id FROM orders JOIN items USING (id, user_id)", List.of(), builder.using("id", "userId").build());
        }

        @Test
        void testUsingRejectsMissingColumnsAndUnmatchedGroupsBeforeRetry() {
            final SqlBuilder builder = PSC.select("id").from("orders").join("items");
            for (final String malformed : List.of(",id", "id,", "id,,userId", "id,\u0001,userId", "(id,  ,userId)", "(id", "id)", "(id), (userId)")) {
                assertThrows(IllegalArgumentException.class, () -> builder.using(malformed), malformed);
                assertThrows(IllegalArgumentException.class, () -> builder.using(List.of(malformed)), malformed);
                assertThrows(IllegalArgumentException.class, () -> builder.using("region", malformed), malformed);
            }
            assertSql("SELECT id FROM orders JOIN items USING (id, \"a,,b\", [x)])", List.of(), builder.using("id", "\"a,,b\"", "[x)]").build());
        }

        @Test
        void testUsingRequiresParenthesesFromCustomConditionsAndHonorsDialectQuotes() {
            final Using bare = new Using("id") {
                @Override
                public Condition condition() {
                    return Filters.expr("id");
                }
            };
            final Dsl sqlite = dialect("SQLite");
            final SqlBuilder builder = sqlite.select("*").from("orders").join("items");
            assertThrows(IllegalArgumentException.class, () -> builder.on(bare));
            // SQL Server permits ]] in a bracketed name. SQLite closes the name at the first ].
            assertThrows(IllegalArgumentException.class, () -> builder.using("id, [x]]'quoted]"));
            assertSql("SELECT * FROM orders JOIN items USING (id, [a,b])", List.of(), builder.using("id, [a,b]").build());
        }

        @Test
        void testUsingValidationLeavesTheJoinAvailableAfterFailure() {
            final SqlBuilder builder = PSC.select("id").from("orders").join("items");
            assertThrows(IllegalArgumentException.class, () -> builder.using("( ( )  )"));
            assertThrows(IllegalArgumentException.class, () -> builder.using("id", " "));
            assertSql("SELECT id FROM orders JOIN items USING (id, user_id)", List.of(), builder.using("id", "userId").build());
        }

        @Test
        void testUsingChecksQuotedNamesSeparatelyBeforeCompletingTheJoin() {
            final SqlBuilder builder = PSC.select("*").from("a").join("b");
            assertThrows(IllegalArgumentException.class, () -> builder.using("\"left", "right\""));
            assertThrows(IllegalArgumentException.class, () -> builder.using("(\"broken)"));
            assertEquals("SELECT * FROM a JOIN b USING (\"left,right\", id)", builder.using("\"left,right\"", "id").build().query());
        }

        @Test
        void testUsingEnforcesStrictUescapeRules() {
            for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"), dialect("H2"))) {
                assertSql("SELECT * FROM a JOIN b USING (u&\"id\" uescape '!')", List.of(),
                        dsl.select("*").from("a").join("b").using("U&\"id\" UESCAPE '!'").build());
                for (final String invalid : List.of("U&\"id\" UESCAPE 'ab'", "U&\"id\" UESCAPE '\0'", "U&\"id\" UESCAPE 'a'", "U&\"id\" UESCAPE ' '",
                        "U&\"id\" UE\u017FCAPE '!'")) {
                    final SqlBuilder builder = dsl.select("*").from("a").join("b");
                    assertThrows(IllegalArgumentException.class, () -> builder.using(invalid), invalid);
                    builder.releaseResources();
                }
            }
        }
    }

    @Nested
    class OrderingAndGroupingValidation {
        @Test
        void testRendersEmptyListItemLoneCrOnMysqlSqliteAndDollarQuotesOnPostgresH2() {
            final Dsl mysql = dialect("MySQL");
            final Dsl sqlite = dialect("SQLite");
            final Dsl pg = dialect("PostgreSQL");
            final Dsl h2 = dialect("H2");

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
            final Map<String, SortDirection> keys = new LinkedHashMap<>();
            keys.put("COALESCE(col, '#none')", SortDirection.ASC);
            keys.put("desc", SortDirection.ASC);
            assertTrue(PSC.select("*").from("t").append(new OrderBy(keys)).build().query().endsWith(", desc ASC"));
        }

        @Test
        void testMysqlSortValidationAlignsItemsAcrossHashCommentCommas() {
            final Dsl my = dialect("MySQL");
            assertThrows(IllegalArgumentException.class, () -> my.select("*").from("t").append(new OrderBy(Filters.expr("a ## c1, b\n, ## c2\n DESC"))));
            assertThrows(IllegalArgumentException.class, () -> my.select("*").from("t").append(new OrderBy(Filters.expr("a # c1, b\n, # c2\n NULLS LAST"))));
            assertThrows(IllegalArgumentException.class,
                    () -> my.select("*").from("t").append(new OrderBy(Filters.expr("#{x, jdbcType=VARCHAR}, #gone\n DESC"))));
            assertThrows(IllegalArgumentException.class,
                    () -> my.select("*").from("t").append(new GroupBy(Filters.expr("#{x, jdbcType=VARCHAR}, #gone\n DESC"))));
            assertThrows(IllegalArgumentException.class,
                    () -> my.select("*").from("t").append(new OrderBy(Filters.expr("#{a, jdbcType=VARCHAR}#{b, jdbcType=INTEGER}, ## gone\n NULLS LAST"))));
            assertThrows(IllegalArgumentException.class,
                    () -> PSC.select("*").from("t").append(new OrderBy(Filters.expr("#{x, jdbcType=VARCHAR}, #gone\n DESC"))));
            assertTrue(my.select("*").from("t").append(new OrderBy(Filters.expr("a ## c1, b\n, desc"))).build().query().endsWith(", desc"));
            assertTrue(my.select("*").from("t").append(new OrderBy(Filters.expr("#{x, jdbcType=VARCHAR}, desc"))).build().query().endsWith(", desc"));
            assertTrue(my.select("*")
                    .from("t")
                    .append(new OrderBy(Filters.expr("a = #{x, jdbcType=VARCHAR} ## c1, b\n, desc")))
                    .build()
                    .query()
                    .endsWith(", desc"));

            // MySQL and MariaDB treat '$' as an identifier character (not dollar-quoting), and brackets/q'...' are not quotes.
            for (final String product : List.of("MySQL", "MariaDB")) {
                final Dsl dsl = dialect(product);
                assertThrows(IllegalArgumentException.class,
                        () -> dsl.select("*").from("t").append(new OrderBy(Filters.expr("$$first, $$second, #gone\n DESC"))), product);
                assertThrows(IllegalArgumentException.class,
                        () -> dsl.select("*").from("t").append(new GroupBy(Filters.expr("$tag$first, $tag$second, #gone\n ASC"))), product);
                assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").append(new OrderBy(Filters.expr("[a, b], #gone\n DESC"))),
                        product);
                assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").append(new OrderBy(Filters.expr("q'[a, b]', #gone\n DESC"))),
                        product);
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
            assertSql("SELECT acc.id AS devices FROM account acc UNION SELECT 1 ORDER BY devices DESC", List.of(),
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
            final Dsl mysql = dialect("MySQL");
            final Dsl h2 = dialect("H2");
            final Dsl sqlServer = dialect("SQL Server");
            final Dsl pg = dialect("PostgreSQL");
            final Dsl sqlite = dialect("SQLite");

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
                    pg.select("a AS myLabel")
                            .selectModifier("DISTINCT ON (a # b)")
                            .from("t")
                            .union(pg.select("1").from("t"))
                            .orderBy("myLabel")
                            .build()
                            .query());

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

        @Test
        void testPaddedDistinctSortKeysRetainDirectionsAndOrder() {
            final Map<String, SortDirection> keys = new LinkedHashMap<>();
            keys.put("\u00a0id", SortDirection.ASC);
            keys.put("name\u2007", SortDirection.DESC);
            assertSql("SELECT id FROM items ORDER BY id ASC, name DESC", List.of(), PSC.select("id").from("items").orderBy(keys).build());
        }

        @Test
        void testCompoundLabelAfterHashPairAndDollarQuotedLiteral() {
            // The default dialect also reads ## as a line comment. Preserve the line break protecting the label.
            assertSql("SELECT point ## line || $$x$$\n AS distance FROM t UNION SELECT 1 FROM archive ORDER BY distance", List.of(),
                    PSC.select("point ## line || $$x$$ AS distance").from("t").union("SELECT 1 FROM archive").orderBy("distance").build());
        }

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
            assertEquals("SELECT * FROM t ORDER BY c0 ASC, c1 ASC, c2 ASC, c3 ASC, c4 ASC, c5 ASC, c6 ASC, c7 ASC, c8 ASC",
                    builder.orderBy(order).build().query());
        }

        @Test
        void testCompoundOrderByUsesTheBracketedOutputLabel() {
            for (final Dsl dsl : List.of(PSC, namedDialect("SQL Server"), namedDialect("SQLite"))) {
                assertEquals("SELECT id AS [myLabel] FROM a UNION SELECT id FROM b ORDER BY [myLabel] DESC",
                        dsl.select("id AS [myLabel]").from("a").union("SELECT id FROM b").orderByDesc("myLabel").build().query());
            }
            assertEquals("SELECT id AS [my]]Label] FROM a UNION ALL SELECT id FROM b ORDER BY [my]]Label]",
                    namedDialect("SQL Server").select("id AS [my]]Label]")
                            .from("a")
                            .unionAllSelect(List.of("id"))
                            .from("b")
                            .orderBy("my]Label")
                            .build()
                            .query());

            // SQLite closes [...] at the first ']' (no ']]' escape), so [my]]Label] is not a valid single bracket label.
            assertEquals("SELECT id AS [my]]Label] FROM a UNION ALL SELECT id FROM b ORDER BY my]]Label",
                    namedDialect("SQLite").select("id AS [my]]Label]").from("a").unionAllSelect(List.of("id")).from("b").orderBy("my]]Label").build().query());
            assertEquals("SELECT id AS [my]]Label] FROM a UNION ALL SELECT id FROM b ORDER BY my]Label",
                    namedDialect("SQLite").select("id AS [my]]Label]").from("a").unionAllSelect(List.of("id")).from("b").orderBy("my]Label").build().query());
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

            final Dsl pg = namedDialect("PostgreSQL");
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
            custom._op = OperationType.QUERY;
            custom._propOrColumnNames = List.of("*");
            custom.from("t");
            assertThrows(IllegalArgumentException.class, () -> custom.orderByDesc("trailingComma"));
            assertEquals("SELECT * FROM t ORDER BY id DESC", custom.orderByDesc("id").build().query());
        }

        @Test
        void testBlankMyBatisMarkersAreCommentsOnMySql() {
            final SqlBuilder query = namedDialect("MySQL").select("*").from("t");
            for (final String space : List.of("\u00a0", "\u2007", "\u202f")) {
                assertThrows(IllegalArgumentException.class, () -> query.orderBy("id #{" + space + "}"));
            }
            assertEquals("SELECT * FROM t ORDER BY id", query.orderBy("id").build().query());
        }

        @Test
        void testSubclassOrderByRejectsSubEntityAndCompoundSortHandlesPaddedLabelAndGroupBy() {
            // Subclass orderBy(String, SortDirection) expands qualified sub-entity property and rejects conflicting inline direction.
            final SqlBuilder sub = new SqlBuilder(PSC.sqlDialect()) {
            };
            sub._op = OperationType.QUERY;
            sub._propOrColumnNames = List.of("id");
            sub.from(Account.class, "a");
            assertThrows(IllegalArgumentException.class, () -> sub.orderBy("a.devices ASC", SortDirection.DESC));
            final String expanded = sub.orderBy("a.devices", SortDirection.DESC).build().query();
            assertTrue(expanded.contains("ORDER BY device."), expanded);
            assertTrue(expanded.contains(" DESC"), expanded);

            // Padded result label on compound ORDER BY matches first-operand projection label.
            final String ordered = PSC.select("id AS devices").from(Account.class, "a").union("SELECT id FROM account").orderBy(" devices ").build().query();
            assertTrue(ordered.endsWith("ORDER BY devices"), ordered);

            // Post-UNION GROUP BY on the second operand is not a compound ORDER BY result-label slot, so it expands the
            // sub-entity property rather than treating "devices" as a first-operand result label.
            final String postUnionGroupBy = PSC.select("id AS devices")
                    .from(Account.class, "a")
                    .unionSelect(List.of("id"))
                    .from(Account.class, "a")
                    .groupBy("devices")
                    .build()
                    .query();
            assertTrue(postUnionGroupBy.contains("GROUP BY device."), postUnionGroupBy);
        }

        @Test
        void testSortSubEntityCheckSkipsNullSelectItemAndChecksParenthesesQualifiersAndDirectionAfterComment() {
            final SqlBuilder rejectNullList = new SqlBuilder(PSC.sqlDialect()) {
            };
            try {
                rejectNullList._op = OperationType.QUERY;
                rejectNullList._propOrColumnNames = Arrays.asList(null, "id");
                rejectNullList.setEntityClass(Account.class);
                rejectNullList._hasFromBeenSet = true;
                rejectNullList._sb.append("SELECT id FROM account");
                assertThrows(IllegalArgumentException.class, () -> rejectNullList.append(new OrderBy("devices")));
            } finally {
                rejectNullList.releaseResources();
            }

            final SqlBuilder allowLabeledNullList = new SqlBuilder(PSC.sqlDialect()) {
            };
            try {
                allowLabeledNullList._op = OperationType.QUERY;
                allowLabeledNullList._propOrColumnNames = Arrays.asList(null, "COUNT(*) AS devices");
                allowLabeledNullList.setEntityClass(Account.class);
                allowLabeledNullList._hasFromBeenSet = true;
                allowLabeledNullList._sb.append("SELECT COUNT(*) AS devices FROM account");
                assertSql("SELECT COUNT(*) AS devices FROM account ORDER BY devices", List.of(), allowLabeledNullList.append(new OrderBy("devices")).build());
            } finally {
                allowLabeledNullList.releaseResources();
            }

            final SqlBuilder subEntitySort = PSC.select("id").from(Account.class, "a");
            assertThrows(IllegalArgumentException.class, () -> subEntitySort.append(new OrderBy("((devices))")));
            assertThrows(IllegalArgumentException.class, () -> subEntitySort.append(new OrderBy("a.devices NULLS LAST")));
            assertThrows(IllegalArgumentException.class, () -> subEntitySort.append(new OrderBy("a.devices COLLATE utf8")));
            assertSql("SELECT a.id AS \"id\" FROM account a ORDER BY \"x\".devices", List.of(), subEntitySort.append(new OrderBy("\"x\".devices")).build());

            assertSql("SELECT COUNT(*) devices FROM account a ORDER BY devices", List.of(),
                    PSC.select("COUNT(*) devices").from(Account.class, "a").append(new OrderBy("devices")).build());

            for (final String spec : List.of("a,--b\n  ASC", "a,--b\n  DESC", "a, #b\n  ASC")) {
                final SqlBuilder emptyItem = PSC.select("id").from("t");
                try {
                    assertThrows(IllegalArgumentException.class, () -> emptyItem.append(new OrderBy(Filters.expr(spec))), spec);
                } finally {
                    emptyItem.releaseResources();
                }
            }
        }

        @Test
        void testSortSubEntityKeyEdgeCasesForUnclosedParensAndTrailingTokens() {
            assertSql("SELECT a.id AS \"id\" FROM account a ORDER BY (devices", List.of(),
                    PSC.select("id").from(Account.class, "a").append(new OrderBy("(devices")).build());
            assertSql("SELECT a.id AS \"id\" FROM account a ORDER BY a.devices + 1", List.of(),
                    PSC.select("id").from(Account.class, "a").append(new OrderBy("a.devices + 1")).build());
            assertSql("SELECT a.id AS \"id\" FROM account a ORDER BY a.123", List.of(),
                    PSC.select("id").from(Account.class, "a").append(new OrderBy("a.123")).build());
            assertSql("SELECT id FROM t ORDER BY a, 'x', \"y\", `z`, [w], $$d$$, (b))", List.of(),
                    PSC.select("id").from("t").append(new OrderBy("a, 'x', \"y\", `z`, [w], $$d$$, (b))")).build());
        }
    }

    @Nested
    class PaginationAndCriteriaValidation {
        @Test
        void testLimitAndOffsetCannotReplaceAnEarlierLimit() {
            final SqlBuilder builder = PSC.select("id").from("t").limit(2);
            assertEquals("'LIMIT' has already been set and cannot be set again",
                    assertThrows(IllegalStateException.class, () -> builder.limit(3, 4)).getMessage());
            assertSql("SELECT id FROM t LIMIT 2", List.of(), builder.build());
        }

        @Test
        void testLargeFetchInDmlUsesTheSameSyntaxAsIntSizedLimits() {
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
        void testCriteriaUsesTheValidatedPaginationThroughoutRendering() {
            final Limit page = new Limit("LIMIT 9999999999 OFFSET 3") {
                private int expressionReads;
                private int offsetReads;

                @Override
                public String expression() {
                    return ++expressionReads == 1 ? super.expression() : null;
                }

                @Override
                public String offsetLiteral() {
                    return ++offsetReads == 1 ? super.offsetLiteral() : null;
                }
            };
            final Criteria criteria = Criteria.builder().where(Filters.eq("id", 7)).orderBy("name").limit(page).build();

            assertSql("SELECT id FROM t WHERE id = ? ORDER BY name LIMIT 9999999999 OFFSET 3", List.of(7), PSC.select("id").from("t").append(criteria).build());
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
        void testOffsetRowsIsRejectedAfterLimit() {
            // H2 has no ROWS after LIMIT ... OFFSET. The rejection leaves the builder usable.
            final SqlBuilder query = dialect("H2").select("id").from("items").limit(5);
            assertThrows(IllegalStateException.class, () -> query.offsetRows(2));
            assertSql("SELECT id FROM items LIMIT 5 OFFSET 2", List.of(), query.offset(2).build());
            assertSql("SELECT id FROM items OFFSET 2 ROWS FETCH NEXT 5 ROWS ONLY", List.of(),
                    dialect("H2").select("id").from("items").offsetRows(2).fetchNextRows(5).build());

            // PostgreSQL, CockroachDB and DuckDB accept it, and the dialect-agnostic default does not know the target.
            for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"), dialect("CockroachDB"), dialect("DuckDB"))) {
                assertSql("SELECT id FROM items LIMIT 5 OFFSET 2 ROWS", List.of(), dsl.select("id").from("items").limit(5).offsetRows(2).build());
                final SqlBuilder twice = dsl.select("id").from("items").limit(5, 2);
                assertThrows(IllegalStateException.class, () -> twice.offsetRows(3));
                twice.releaseResources();
            }
        }

        @Test
        void testSqliteCriteriaJoinRejectsBracketEscapedTopLevelOnConnector() {
            // SQLite closes [...] at the first ']' (no ']]' escape), exposing ON 1=1 at top level.
            final Criteria criteria = Criteria.builder().join(new CrossJoin("orders [a]] ON 1=1 ]")).build();
            final SqlBuilder builder = dialect("SQLite").select("*").from("t");
            final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> builder.append(criteria));
            assertTrue(ex.getMessage().contains("A Criteria join entity must not contain a top-level ON or USING connector:"), ex.getMessage());
            assertSql("SELECT * FROM t", List.of(), builder.build());
        }

        @Test
        void testDmlPaginationForUpdateAndStandaloneSetOperationClauseGuards() {
            final SqlBuilder oracleUpdate = dialect("Oracle").update("t").set("id", 1);
            assertThrows(IllegalStateException.class, () -> oracleUpdate.offset(1));
            assertThrows(IllegalStateException.class, () -> oracleUpdate.fetchFirstRows(5));
            assertThrows(IllegalStateException.class, () -> oracleUpdate.fetchNextRows(5));
            assertThrows(IllegalStateException.class, () -> oracleUpdate.limit(5));
            assertSql("UPDATE t SET id = ?", List.of(1), oracleUpdate.build());

            final SqlBuilder conditionOnly = PSC.renderCondition(Filters.where(Filters.eq("id", 1)));
            assertThrows(IllegalStateException.class, conditionOnly::forUpdate);
            assertSql("WHERE id = ?", List.of(1), conditionOnly.build());

            final SqlBuilder offsetFirst = PSC.select("id").from("t").offset(2);
            assertThrows(IllegalStateException.class, () -> offsetFirst.append(new Limit(5)));
            assertSql("SELECT id FROM t OFFSET 2", List.of(), offsetFirst.build());

            final Clause badUnion = new Clause(Operator.UNION, Filters.subQuery("SELECT id FROM u")) {
                @Override
                public Condition condition() {
                    return Filters.eq("id", 1);
                }
            };
            final SqlBuilder query = PSC.select("id").from("t");
            assertThrows(IllegalArgumentException.class, () -> query.append(badUnion));
            assertSql("SELECT id FROM t", List.of(), query.build());
        }
    }

    @Nested
    class UpdateDeleteAndSubqueryValidation {
        @Test
        void testFragmentValidationIdentifiesTheOffendingMapKey() {
            final IllegalArgumentException nonString = assertThrows(IllegalArgumentException.class,
                    () -> AbstractQueryBuilder.checkSqlFragmentKeysNotBlank(Map.of(42, "value"), "columns"));
            assertEquals("columns keys must be non-blank strings, but found: 42", nonString.getMessage());
            final IllegalArgumentException blank = assertThrows(IllegalArgumentException.class,
                    () -> AbstractQueryBuilder.checkSqlFragmentKeysNotBlank(Map.of(" ", "value"), "columns"));
            assertEquals("Key in columns must not be null, empty, or blank", blank.getMessage());
        }

        @Test
        void testSingleSetColumnSharesCollectionRenderingAndKeepsSubclassHook() {
            for (final Dsl dsl : List.of(PSC, NSC, MSC)) {
                final List<String> columns = List.of("userId", "\"a=b\"", "amount = amount + 1");
                final var expected = dsl.update("orders").set(columns).where(Filters.eq("id", 4)).build();
                final SqlBuilder builder = dsl.update("orders").set(columns.get(0));
                assertThrows(IllegalArgumentException.class, () -> builder.set("bad--name"));
                assertSql(expected.query(), expected.parameters(), builder.set((Object) columns.get(1)).set(columns.get(2)).where(Filters.eq("id", 4)).build());
            }

            final SqlBuilder custom = new SqlBuilder(PSC.sqlDialect()) {
                @Override
                public SqlBuilder set(final Collection<String> columns) {
                    assertEquals(List.of("displayName"), columns);
                    return super.set(List.of("overrideName"));
                }
            };
            custom._op = OperationType.UPDATE;
            custom._tableName = "people";
            assertSql("UPDATE people SET override_name = ?", List.of(), custom.set("displayName").build());
        }

        @Test
        void testSetAssignmentSeparatesSubscriptsFromRightHandArrays() {
            final SqlBuilder builder = PSC.update("t");
            for (final String marker : List.of(":\uD800", "?\uDC00")) {
                assertThrows(IllegalArgumentException.class, () -> builder.set("items = [" + marker + "]"));
            }
            assertSql("UPDATE t SET items = ARRAY[1,2,3], payload['='][event_count = 1] = ?, note = '[a=b]'", List.of(),
                    builder.set(List.of("items = ARRAY[1,2,3]", "payload['='][eventCount = 1]", "note = '[a=b]'")).build());
            assertSql("UPDATE t SET payload['='][event_count = 1] = value WHERE id = ?", List.of(7),
                    PSC.update("t").set("payload['='][eventCount = 1] = value").where(Filters.eq("id", 7)).build());
        }

        @Test
        void testDuplicateMappedSetColumnsRollBackBeforeRetry() {
            final SqlBuilder builder = PSC.update("profile", AbstractQueryBuilderTest.DivergentColumnProfile.class);
            assertThrows(IllegalArgumentException.class, () -> builder.set(List.of("fullName", "f_name")));
            assertEquals("UPDATE profile SET f_name = ?, id = id + 1", builder.set(List.of("fullName", "id = id + 1")).build().query());
        }

        @Test
        void testStagedDeleteRevalidatesTheTargetWhenRendered() {
            // A subclass can supply the target directly, bypassing the DSL's factory checks.
            final SqlBuilder builder = new SqlBuilder(PSC.sqlDialect()) {
            };
            builder._op = OperationType.DELETE;
            builder._tableName = "/* missing table */";
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, builder::build);
            assertEquals("tableName must contain more than comments: /* missing table */", failure.getMessage());
        }

        @Test
        void testMappedColumnRejectionRollsBackAssignments() {
            final SqlBuilder update = NSC.update("t");
            assertThrows(IllegalArgumentException.class, () -> update.set(BrokenMapping.class));
            assertSql("UPDATE t SET name = :name WHERE id = :id", List.of("Bob", 1), update.set("name", "Bob").where(Filters.eq("id", 1)).build());

            final SqlBuilder mapped = NSC.update(BrokenMapping.class);
            assertThrows(IllegalArgumentException.class, () -> mapped.set("name", "Bob", "invalidName", "Alice"));
            assertSql("UPDATE broken_mapping SET name = :name", List.of("Carol"), mapped.set("name", "Carol").build());
            assertRejectedProjection(PSC.insert("invalidName"), builder -> builder.into(BrokenMapping.class));
        }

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

        @Test
        void testUpdateSetSubscriptPlaceholderAssignmentChainedMapAndParameterGuards() {
            assertSql("UPDATE t SET arr[:idx] = 1", List.of(), PSC.update("t").set(List.of("arr[:idx] = 1")).build());
            assertSql("UPDATE t SET arr[?] = 1", List.of(), PSC.update("t").set(List.of("arr[?] = 1")).build());
            final SqlBuilder rejectAssignKey = PSC.update("t");
            try {
                assertThrows(IllegalArgumentException.class, () -> rejectAssignKey.set("arr[:idx] = 1", 2));
            } finally {
                rejectAssignKey.releaseResources();
            }

            final Map<String, Object> secondBatch = new LinkedHashMap<>();
            secondBatch.put("b", 2);
            assertSql("UPDATE t SET a = ?, b = ?", List.of(1, 2), PSC.update("t").set("a", 1).set(secondBatch).build());

            final SubQuery sub = Filters.subQuery("SELECT id FROM u");
            final SqlBuilder quantified = PSC.update("t");
            try {
                assertThrows(IllegalArgumentException.class, () -> quantified.set("a", Filters.all(sub)));
                assertThrows(IllegalArgumentException.class, () -> quantified.set("a", Filters.any(sub)));
                assertThrows(IllegalArgumentException.class, () -> quantified.set("a", Filters.some(sub)));
            } finally {
                quantified.releaseResources();
            }

            final SqlBuilder paramGuard = new SqlBuilder(PSC.sqlDialect()) {
            };
            try {
                assertThrows(IllegalArgumentException.class, () -> paramGuard.appendConditionAsParameter(Criteria.builder().build()));
                assertThrows(IllegalArgumentException.class, () -> paramGuard.appendConditionAsParameter(new OrderBy("id")));
                assertThrows(IllegalArgumentException.class, () -> paramGuard.appendConditionAsParameter(new CrossJoin("u")));
                assertThrows(IllegalArgumentException.class, () -> paramGuard.appendConditionAsParameter(Filters.on(Filters.eq("a", 1))));
                assertThrows(IllegalArgumentException.class, () -> paramGuard.appendConditionAsParameter(new Using("id")));
            } finally {
                paramGuard.releaseResources();
            }
        }

        @Test
        void testSubclassSetObjectDispatchesMapAndBeanAndBuildTrimsLeadingSpace() {
            final SqlBuilder mapSub = new SqlBuilder(PSC.sqlDialect()) {
            };
            mapSub._op = OperationType.UPDATE;
            mapSub._tableName = "users";
            assertSql("UPDATE users SET first_name = ?", List.of("Ada"), mapSub.set((Object) Map.of("firstName", "Ada"), Set.of()).build());

            final SqlBuilder beanSub = new SqlBuilder(PSC.sqlDialect()) {
            };
            beanSub._op = OperationType.UPDATE;
            beanSub._tableName = "account";
            final Account account = new Account();
            account.setFirstName("Ada");
            assertSql(
                    "UPDATE account SET gui = ?, email_address = ?, first_name = ?, middle_name = ?, last_name = ?, birth_date = ?, status = ?, last_update_time = ?, create_time = ?, contact = ?",
                    java.util.Arrays.asList(null, null, "Ada", null, null, null, 0, null, null, null), beanSub.set((Object) account, Set.of("id")).build());

            final SqlBuilder leadingSpace = new SqlBuilder(PSC.sqlDialect()) {
            };
            leadingSpace._op = OperationType.QUERY;
            leadingSpace._isForConditionOnly = true;
            leadingSpace._sb.append(" id = 1");
            assertSql("id = 1", List.of(), leadingSpace.build());

            final SqlBuilder emptyCondition = new SqlBuilder(PSC.sqlDialect()) {
            };
            emptyCondition._op = OperationType.QUERY;
            emptyCondition._isForConditionOnly = true;
            assertSql("", List.of(), emptyCondition.build());
        }
    }

    private static Dsl dialect(final String product) {
        return dialect(PSC, product);
    }

    private static Dsl namedDialect(final String product) {
        return dialect(NSC, product);
    }

    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static void nestLibraryCheckpoints(final SqlBuilder builder, final int remaining) {
        if (remaining == 0) {
            return;
        }

        try {
            final Method mutateAtomically = AbstractQueryBuilder.class.getDeclaredMethod("mutateAtomically", boolean.class, Runnable.class);
            mutateAtomically.setAccessible(true);
            mutateAtomically.invoke(builder, false, (Runnable) () -> nestLibraryCheckpoints(builder, remaining - 1));
        } catch (final InvocationTargetException e) {
            if (e.getCause() instanceof final RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new AssertionError(e.getCause());
        } catch (final ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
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

    public static class BrokenMapping {
        public String name;
        @Column("\"oops")
        public String invalidName;
    }

    public static class BrokenMappingParent {
        public BrokenMapping child;
    }

    public static class QuotedColumn {
        @Column("[customer's name]")
        public String name;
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
    public static class InvalidChildParent {
        public int id;
        public InvalidChild child;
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
