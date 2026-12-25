package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Using;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.OperationType;

class QueryBuilderJoinValidationTest {

    @Nested
    class JoinConnectors {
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
            QueryTestSupport.assertSql("SELECT id FROM t CROSS JOIN u /* one */ other /* two */", List.of(),
                    builder.crossJoin("u /* one */ other /* two */").build());
        }

        @Test
        void testJoinAfterCommaRequiresItsOwnConnector() {
            final String source = "orders o ON o.id = t.id, users u";
            QueryTestSupport.assertSql("SELECT id FROM t JOIN " + source, List.of(), PSC.select("id").from("t").join(source).build());
            final String joined = "orders o ON o.id = t.id POSITIONAL JOIN items i ON i.id = o.id";
            QueryTestSupport.assertSql("SELECT id FROM t JOIN " + joined, List.of(), PSC.select("id").from("t").join(joined).build());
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
    }

    @Nested
    class UsingColumns {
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
                QueryTestSupport.assertSql("SELECT * FROM account a JOIN people p USING (id, first_name, \"region, (old)\") WHERE a.id = ?", List.of(42),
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
            QueryTestSupport.assertSql("SELECT id FROM orders JOIN items USING (id, user_id)", List.of(), builder.using("id", "userId").build());
        }

        @Test
        void testUsingRejectsMissingColumnsAndUnmatchedGroupsBeforeRetry() {
            final SqlBuilder builder = PSC.select("id").from("orders").join("items");
            for (final String malformed : List.of(",id", "id,", "id,,userId", "id,\u0001,userId", "(id,  ,userId)", "(id", "id)", "(id), (userId)")) {
                assertThrows(IllegalArgumentException.class, () -> builder.using(malformed), malformed);
                assertThrows(IllegalArgumentException.class, () -> builder.using(List.of(malformed)), malformed);
                assertThrows(IllegalArgumentException.class, () -> builder.using("region", malformed), malformed);
            }
            QueryTestSupport.assertSql("SELECT id FROM orders JOIN items USING (id, \"a,,b\", [x)])", List.of(),
                    builder.using("id", "\"a,,b\"", "[x)]").build());
        }

        @Test
        void testUsingRequiresParenthesesFromCustomConditionsAndHonorsDialectQuotes() {
            final Using bare = new Using("id") {
                @Override
                public Condition condition() {
                    return Filters.expr("id");
                }
            };
            final Dsl sqlite = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("SQLite")).build());
            final SqlBuilder builder = sqlite.select("*").from("orders").join("items");
            assertThrows(IllegalArgumentException.class, () -> builder.on(bare));
            // SQL Server permits ]] in a bracketed name. SQLite closes the name at the first ].
            assertThrows(IllegalArgumentException.class, () -> builder.using("id, [x]]'quoted]"));
            QueryTestSupport.assertSql("SELECT * FROM orders JOIN items USING (id, [a,b])", List.of(), builder.using("id, [a,b]").build());
        }

        @Test
        void testUsingValidationLeavesTheJoinAvailableAfterFailure() {
            final SqlBuilder builder = PSC.select("id").from("orders").join("items");
            assertThrows(IllegalArgumentException.class, () -> builder.using("( ( )  )"));
            assertThrows(IllegalArgumentException.class, () -> builder.using("id", " "));
            QueryTestSupport.assertSql("SELECT id FROM orders JOIN items USING (id, user_id)", List.of(), builder.using("id", "userId").build());
        }

        @Test
        void testUsingChecksQuotedNamesSeparatelyBeforeCompletingTheJoin() {
            final SqlBuilder builder = PSC.select("*").from("a").join("b");
            assertThrows(IllegalArgumentException.class, () -> builder.using("\"left", "right\""));
            assertThrows(IllegalArgumentException.class, () -> builder.using("(\"broken)"));
            assertEquals("SELECT * FROM a JOIN b USING (\"left,right\", id)", builder.using("\"left,right\"", "id").build().query());
        }
    }

    private static Dsl dialect(final String name) {
        return Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(name)).build());
    }
}
