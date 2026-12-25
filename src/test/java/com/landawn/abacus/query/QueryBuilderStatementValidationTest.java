package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Limit;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.OperationType;

class QueryBuilderStatementValidationTest {

    @Nested
    class InsertAndSelectProjections {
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
                    QueryTestSupport.assertSql("SELECT id FROM people WHERE status = ?", List.of(1), child.build());
                } finally {
                    parent.releaseResources();
                    child.releaseResources();
                }
            }
            QueryTestSupport.assertSql("SELECT p.*, COUNT(*) AS total FROM people p", List.of(),
                    PSC.select("p.*", "COUNT(*) AS total").from("people p").build());
            QueryTestSupport.assertSql("SELECT CAST(id AS varchar) AS \"label\" FROM people", List.of(),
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
    }

    @Nested
    class EntityAliases {
        @Test
        void testEntityAliasRequiresACompleteIndexHint() {
            final SqlBuilder builder = PSC.select("id");
            for (final String hint : List.of("USE HASH (idx)", "FORCE INDEX FOR GROUP (idx)", "IGNORE KEY FOR FILTER (idx)", "USE INDEX", "WITH NOLOCK")) {
                assertThrows(IllegalArgumentException.class, () -> builder.from(Account.class, "a " + hint), hint);
            }
            QueryTestSupport.assertSql("SELECT a.id AS \"id\" FROM account a USE INDEX FOR ORDER BY (idx)", List.of(),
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
    }

    @Nested
    class PaginationAndCriteria {
        @Test
        void testLimitAndOffsetCannotReplaceAnEarlierLimit() {
            final SqlBuilder builder = PSC.select("id").from("t").limit(2);
            assertEquals("'LIMIT' has already been set and cannot be set again",
                    assertThrows(IllegalStateException.class, () -> builder.limit(3, 4)).getMessage());
            QueryTestSupport.assertSql("SELECT id FROM t LIMIT 2", List.of(), builder.build());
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

            QueryTestSupport.assertSql("SELECT id FROM t WHERE id = ? ORDER BY name LIMIT 9999999999 OFFSET 3", List.of(7),
                    PSC.select("id").from("t").append(criteria).build());
        }
    }

    @Nested
    class UpdatesAndDeletes {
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
            for (final Dsl dsl : List.of(PSC, Dsl.NSC, Dsl.MSC)) {
                final List<String> columns = List.of("userId", "\"a=b\"", "amount = amount + 1");
                final var expected = dsl.update("orders").set(columns).where(Filters.eq("id", 4)).build();
                final SqlBuilder builder = dsl.update("orders").set(columns.get(0));
                assertThrows(IllegalArgumentException.class, () -> builder.set("bad--name"));
                QueryTestSupport.assertSql(expected.query(), expected.parameters(),
                        builder.set((Object) columns.get(1)).set(columns.get(2)).where(Filters.eq("id", 4)).build());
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
            QueryTestSupport.assertSql("UPDATE people SET override_name = ?", List.of(), custom.set("displayName").build());
        }

        @Test
        void testSetAssignmentSeparatesSubscriptsFromRightHandArrays() {
            final SqlBuilder builder = PSC.update("t");
            for (final String marker : List.of(":\uD800", "?\uDC00")) {
                assertThrows(IllegalArgumentException.class, () -> builder.set("items = [" + marker + "]"));
            }
            QueryTestSupport.assertSql("UPDATE t SET items = ARRAY[1,2,3], payload['='][event_count = 1] = ?, note = '[a=b]'", List.of(),
                    builder.set(List.of("items = ARRAY[1,2,3]", "payload['='][eventCount = 1]", "note = '[a=b]'")).build());
            QueryTestSupport.assertSql("UPDATE t SET payload['='][event_count = 1] = value WHERE id = ?", List.of(7),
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
    }

    private static Dsl dialect(final String product) {
        return Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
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
