package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.SqlDialect.ProductInfo;
import com.landawn.abacus.query.SqlDialect.SqlPolicy;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Limit;
import com.landawn.abacus.util.NamingPolicy;

/** Pagination syntax, ordering rules and DML restrictions across SQL dialects. */
public class SqlDialectPaginationTest extends TestBase {
    @Nested
    class LimitAndOffset {
        @Test
        void testDb2UsesFetchPagination() {
            String sql = dslFor("DB2").select("*").from("users").limit(10).build().query();
            assertEquals("SELECT * FROM users FETCH FIRST 10 ROWS ONLY", sql);

            sql = dslFor("DB2/LINUXX8664").select("*").from("users").orderBy("id").limit(10, 20).build().query();
            assertEquals("SELECT * FROM users ORDER BY id OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY", sql);
        }

        @Test
        void testLimitConditionUsesDialectPagination() {
            // The Limit condition path (appendLimit) delegates to limit(int) / limit(int, int).
            String sql = dslFor("Oracle").select("*").from("users").append(Filters.limit(10)).build().query();
            assertEquals("SELECT * FROM users FETCH FIRST 10 ROWS ONLY", sql);

            sql = dslFor("Oracle").select("*").from("users").orderBy("id").append(Filters.limit(10, 20)).build().query();
            assertEquals("SELECT * FROM users ORDER BY id OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY", sql);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = { "PostgreSQL", "SQLite", "H2" })
        void testLimitStyleProductsKeepLimitSyntax(final String product) {
            final String sql = dslFor(product).select("*").from("users").limit(10).build().query();
            assertEquals("SELECT * FROM users LIMIT 10", sql, product);
        }

        @Test
        void testMySqlAndMariaDbKeepLimitSyntax() {
            String sql = dslFor("MySQL").select("*").from("users").limit(10, 20).build().query();
            assertEquals("SELECT * FROM users LIMIT 10 OFFSET 20", sql);

            sql = dslFor("MariaDB").select("*").from("users").limit(10).build().query();
            assertEquals("SELECT * FROM users LIMIT 10", sql);
        }

        @Test
        void testOracleLimit() {
            String sql = dslFor("Oracle").select("*").from("users").limit(10).build().query();
            assertEquals("SELECT * FROM users FETCH FIRST 10 ROWS ONLY", sql);

            // Raw JDBC product names are matched as case-insensitive substrings.
            sql = dslFor("Oracle Database 19c Enterprise Edition").select("*").from("users").limit(10).build().query();
            assertEquals("SELECT * FROM users FETCH FIRST 10 ROWS ONLY", sql);
        }

        @Test
        void testOracleLimitWithOffset() {
            final String sql = dslFor("Oracle").select("*").from("users").orderBy("id").limit(10, 20).build().query();
            assertEquals("SELECT * FROM users ORDER BY id OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY", sql);
        }

        @Test
        void testOracleOffsetThenLimit() {
            final String sql = dslFor("Oracle").select("*").from("users").orderBy("id").offset(20).limit(10).build().query();
            assertEquals("SELECT * FROM users ORDER BY id OFFSET 20 ROWS FETCH FIRST 10 ROWS ONLY", sql);
        }

        @Test
        void testSqlServerAppendCriteriaOrderByWithLimit() {
            // The criteria's own ORDER BY renders before its LIMIT, so it satisfies SQL Server's
            // OFFSET/FETCH ORDER BY prerequisite during the side-effect-free pre-validation.
            String sql = dslFor("Microsoft SQL Server").select("id").from("users").append(Criteria.builder().orderBy("id").limit(10).build()).build().query();
            assertEquals("SELECT id FROM users ORDER BY id OFFSET 0 ROWS FETCH NEXT 10 ROWS ONLY", sql);

            sql = dslFor("Microsoft SQL Server").select("id").from("users").append(Criteria.builder().orderBy("id").limit(10, 20).build()).build().query();
            assertEquals("SELECT id FROM users ORDER BY id OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY", sql);

            // A criteria LIMIT without any ORDER BY (neither on the builder nor in the criteria) is still rejected.
            final SqlBuilder noOrderBy = dslFor("Microsoft SQL Server").select("id").from("users");
            assertThrows(IllegalStateException.class, () -> noOrderBy.append(Criteria.builder().limit(10).build()));
            assertEquals("SELECT id FROM users ORDER BY id OFFSET 0 ROWS FETCH NEXT 10 ROWS ONLY", noOrderBy.orderBy("id").limit(10).build().query());
        }

        @Test
        void testSqlServerLimit() {
            // SQL Server has no FETCH FIRST without OFFSET, so a lone limit() emits OFFSET 0 ROWS.
            final String sql = dslFor("Microsoft SQL Server").select("*").from("users").orderBy("id").limit(10).build().query();
            assertEquals("SELECT * FROM users ORDER BY id OFFSET 0 ROWS FETCH NEXT 10 ROWS ONLY", sql);
        }

        @Test
        void testSqlServerLimitWithOffset() {
            final String sql = dslFor("Microsoft SQL Server").select("*").from("users").orderBy("id").limit(10, 20).build().query();
            assertEquals("SELECT * FROM users ORDER BY id OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY", sql);
        }

        @Test
        void testSqlServerOffsetThenLimitOmitsOffsetZero() {
            final String sql = dslFor("Microsoft SQL Server").select("*").from("users").orderBy("id").offset(20).limit(10).build().query();
            assertEquals("SELECT * FROM users ORDER BY id OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY", sql);
        }

        @Test
        void testUnrecognizedOrMissingProductInfoUsesDefaultSyntax() {
            String sql = dslFor("CockroachDB").select("*").from("users").limit(10).build().query();
            assertEquals("SELECT * FROM users LIMIT 10", sql);

            // Predefined DSL constants carry no product info and are unchanged.
            sql = PSC.select("*").from("users").limit(10).offset(20).build().query();
            assertEquals("SELECT * FROM users LIMIT 10 OFFSET 20", sql);

            assertThrows(IllegalArgumentException.class, () -> dslFor(" "));
        }
    }

    @Nested
    class PaginationClauseOrder {
        @Test
        void testFetchStyleStandaloneOffset() {
            final String sql = dslFor("Oracle").select("*").from("users").orderBy("id").offset(20).build().query();
            assertEquals("SELECT * FROM users ORDER BY id OFFSET 20 ROWS", sql);
        }

        @Test
        void testOracleLimitAndFetchRowsAreMutuallyExclusive() {
            final SqlBuilder limitFirst = dslFor("Oracle").select("*").from("users").limit(10);

            try {
                assertThrows(IllegalStateException.class, () -> limitFirst.fetchFirstRows(5));
            } finally {
                limitFirst.build();
            }

            final SqlBuilder fetchFirst = dslFor("Oracle").select("*").from("users").fetchFirstRows(5);

            try {
                assertThrows(IllegalStateException.class, () -> fetchFirst.limit(10));
            } finally {
                fetchFirst.build();
            }
        }

        @Test
        void testOracleLimitThenOffsetThrows() {
            // OFFSET must precede FETCH on FETCH-style dialects, so limit() consumes the OFFSET slot.
            final SqlBuilder builder = dslFor("Oracle").select("*").from("users").limit(10);

            try {
                assertThrows(IllegalStateException.class, () -> builder.offset(20));
            } finally {
                builder.build();
            }
        }

        @Test
        void testResolvedFetchLimitAfterOffsetRowsOnLimitStyleDialect() {
            final Dsl postgres = dslFor("PostgreSQL");
            assertEquals("SELECT * FROM users OFFSET 5 ROWS FETCH NEXT 10 ROWS ONLY",
                    postgres.select("*").from("users").offsetRows(5).fetchNextRows(10).build().query());
            assertEquals("SELECT * FROM users OFFSET 5 ROWS FETCH NEXT 99999999999 ROWS ONLY",
                    postgres.select("*").from("users").offsetRows(5).append(new Limit("FETCH NEXT 99999999999 ROWS ONLY")).build().query());
            assertEquals("SELECT * FROM users OFFSET 5 ROWS FETCH NEXT 10 ROWS ONLY",
                    postgres.select("*").from("users").offsetRows(5).append(new Limit("FETCH NEXT 10 ROWS ONLY")).build().query());
            assertEquals("SELECT * FROM users OFFSET 5 ROWS FETCH NEXT 10 ROWS ONLY",
                    postgres.select("*").from("users").offsetRows(5).append(Criteria.builder().limit("FETCH NEXT 10 ROWS ONLY").build()).build().query());
            assertEquals("SELECT * FROM users LIMIT 10", postgres.select("*").from("users").append(new Limit("FETCH NEXT 10 ROWS ONLY")).build().query());
            final SqlBuilder conflict = postgres.select("*").from("users").offset(5);
            try {
                assertThrows(IllegalStateException.class, () -> conflict.append(new Limit("FETCH NEXT 10 ROWS ONLY")));
            } finally {
                conflict.releaseResources();
            }
        }
    }

    @Nested
    class LimitExpressions {
        @Test
        void testFetchSyntaxRetainsLimitsLargerThanIntegerRange() {
            for (final String product : List.of("Oracle", "DB2", "Microsoft SQL Server")) {
                final Dsl dsl = dslFor(product);
                final String first = product.equals("Microsoft SQL Server") ? "OFFSET 0 ROWS FETCH NEXT" : "FETCH FIRST";
                assertSql("SELECT id FROM users ORDER BY id " + first + " 2147483648 ROWS ONLY", List.of(),
                        dsl.select("id").from("users").orderBy("id").append(new Limit("2147483648")).build());

                for (final String expression : List.of("2147483648 OFFSET 4294967296", "4294967296, 2147483648")) {
                    assertSql("SELECT id FROM users ORDER BY id OFFSET 4294967296 ROWS FETCH NEXT 2147483648 ROWS ONLY", List.of(),
                            dsl.select("id").from("users").orderBy("id").append(new Limit(expression)).build());
                }
            }
        }

        @Test
        void testFetchSyntaxRetainsUnresolvedFetchExpressions() {
            for (final String product : List.of("Oracle", "DB2", "Microsoft SQL Server")) {
                final Dsl dsl = dslFor(product);
                final String first = product.equals("Microsoft SQL Server") ? "OFFSET 0 ROWS FETCH NEXT" : "FETCH FIRST";
                assertSql("SELECT id FROM users ORDER BY id " + first + " 2147483648 ROWS ONLY", List.of(),
                        dsl.select("id").from("users").orderBy("id").append(new Limit("FETCH FIRST 2147483648 ROWS ONLY")).build());
                assertSql("SELECT id FROM users ORDER BY id OFFSET 4294967296 ROWS FETCH NEXT 2147483648 ROWS ONLY", List.of(),
                        dsl.select("id").from("users").orderBy("id").append(new Limit("OFFSET 4294967296 ROWS FETCH NEXT 2147483648 ROWS ONLY")).build());
            }
        }

        @Test
        void testFetchSyntaxRetainsZeroCountWithOffsetLargerThanIntegerRange() {
            final Limit limit = new Limit("0 OFFSET 2147483648");
            final Dsl oracle = dslFor("Oracle");
            final Dsl sqlServer = dslFor("Microsoft SQL Server");
            assertSql("SELECT id FROM users ORDER BY id OFFSET 2147483648 ROWS FETCH NEXT 0 ROWS ONLY", List.of(),
                    oracle.select("id").from("users").orderBy("id").append(limit).build());

            final SqlBuilder builder = sqlServer.select("id").from("users").orderBy("id");
            try {
                assertThrows(IllegalArgumentException.class, () -> builder.append(limit));
                assertSql("SELECT id FROM users ORDER BY id OFFSET 1 ROWS FETCH NEXT 2 ROWS ONLY", List.of(), builder.limit(2, 1).build());
            } finally {
                builder.releaseResources();
            }
        }

        @Test
        void testGenericExpressionLimitRerenderedOnFetchDialects() {
            String sql = dslFor("Oracle").select("*").from("users").append(Filters.limit("10")).build().query();
            assertEquals("SELECT * FROM users FETCH FIRST 10 ROWS ONLY", sql);

            sql = dslFor("Oracle").select("*").from("users").orderBy("id").append(Filters.limit("10 OFFSET 20")).build().query();
            assertEquals("SELECT * FROM users ORDER BY id OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY", sql);

            sql = dslFor("Microsoft SQL Server").select("*").from("users").orderBy("id").append(Filters.limit("10")).build().query();
            assertEquals("SELECT * FROM users ORDER BY id OFFSET 0 ROWS FETCH NEXT 10 ROWS ONLY", sql);

            // On LIMIT-style dialects the parsed count/offset render back to the same LIMIT/OFFSET text.
            sql = dslFor("MySQL").select("*").from("users").append(Filters.limit("10 OFFSET 20")).build().query();
            assertEquals("SELECT * FROM users LIMIT 10 OFFSET 20", sql);
        }

        @Test
        void testParsedExpressionLimitRerenderedPerDialect() {
            // MySQL's comma form (offset, count) is now parsed and re-rendered in the target dialect's syntax.
            String sql = dslFor("Oracle").select("*").from("users").append(Filters.limit("20, 10")).build().query();
            assertEquals("SELECT * FROM users OFFSET 20 ROWS FETCH NEXT 10 ROWS ONLY", sql);

            sql = dslFor("MySQL").select("*").from("users").append(Filters.limit("20, 10")).build().query();
            assertEquals("SELECT * FROM users LIMIT 10 OFFSET 20", sql);

            // A SQL:2008 OFFSET/FETCH form is parsed too: Oracle renders it equivalently, MySQL as LIMIT/OFFSET.
            sql = dslFor("Oracle").select("*").from("users").append(Filters.limit("OFFSET 5 ROWS FETCH NEXT 20 ROWS ONLY")).build().query();
            assertEquals("SELECT * FROM users OFFSET 5 ROWS FETCH NEXT 20 ROWS ONLY", sql);

            sql = dslFor("MySQL").select("*").from("users").append(Filters.limit("OFFSET 5 ROWS FETCH NEXT 20 ROWS ONLY")).build().query();
            assertEquals("SELECT * FROM users LIMIT 20 OFFSET 5", sql);

            // FETCH FIRST count ROWS ONLY (no offset).
            sql = dslFor("Oracle").select("*").from("users").append(Filters.limit("FETCH FIRST 5 ROWS ONLY")).build().query();
            assertEquals("SELECT * FROM users FETCH FIRST 5 ROWS ONLY", sql);

            sql = dslFor("MySQL").select("*").from("users").append(Filters.limit("FETCH FIRST 5 ROWS ONLY")).build().query();
            assertEquals("SELECT * FROM users LIMIT 5", sql);
        }

        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = { "? OFFSET ?", ":count", "#{count}" })
        void testPlaceholderExpressionLimitIsRejectedBeforeDialectRendering(final String expression) {
            assertThrows(IllegalArgumentException.class, () -> Filters.limit(expression));
        }

        // Regression: an out-of-int-range FETCH-form Limit was emitted verbatim on MySQL and SQLite, which have no FETCH clause
        // (a resolved one, and the comma form, were already rendered as LIMIT there).
        @Test
        void testUnresolvedFetchLimitRendersLimitSyntaxOnMySqlAndSqlite() {
            for (final String product : List.of("MySQL", "MariaDB", "SQLite")) {
                final Dsl dsl = dslFor(product);
                assertEquals("SELECT * FROM t LIMIT 99999999999",
                        dsl.select("*").from("t").append(new Limit("FETCH FIRST 99999999999 ROWS ONLY")).build().query(), product);
                assertEquals("SELECT * FROM t LIMIT 99999999999 OFFSET 5",
                        dsl.select("*").from("t").append(new Limit("OFFSET 5 ROWS FETCH NEXT 99999999999 ROWS ONLY")).build().query(), product);
                assertEquals("SELECT * FROM t LIMIT 10", dsl.select("*").from("t").append(new Limit("FETCH FIRST 10 ROWS ONLY")).build().query(), product);
            }

            // PostgreSQL supports the SQL-standard FETCH clause, so the expression is still emitted as written there.
            assertEquals("SELECT * FROM t FETCH FIRST 99999999999 ROWS ONLY",
                    dslFor("PostgreSQL").select("*").from("t").append(new Limit("FETCH FIRST 99999999999 ROWS ONLY")).build().query());
        }
    }

    @Nested
    class MutationStatements {
        @ParameterizedTest(name = "{0}")
        @ValueSource(strings = { "MySQL", "MariaDB", "SQLite" })
        void testExplicitFetchRejectedOnUpdateAndDeleteWithoutChangingBuilder(final String product) {
            final Dsl dsl = dslFor(product);
            final SqlBuilder delete = dsl.deleteFrom("t");
            assertThrows(IllegalStateException.class, () -> delete.fetchFirstRows(5), product);
            assertEquals("DELETE FROM t LIMIT 5", delete.limit(5).build().query(), product);

            final SqlBuilder update = dsl.update("t").set("a");
            assertThrows(IllegalStateException.class, () -> update.fetchFirstRows(5), product);
            assertEquals("UPDATE t SET a = ? LIMIT 5", update.limit(5).build().query(), product);
        }

        @ParameterizedTest(name = "{0}: {1}")
        @CsvSource({ "MySQL, 2147483648", "MySQL, 99999999999", "MariaDB, 2147483648", "MariaDB, 99999999999", "SQLite, 2147483648", "SQLite, 99999999999" })
        void testLargeFetchLimitOnUpdateAndDelete(final String product, final String count) {
            final Dsl dsl = dslFor(product);
            final String first = "FETCH FIRST " + count + " ROWS ONLY";
            final String next = "FETCH NEXT " + count + " ROWS ONLY";

            assertAll(product + ": " + count,
                    () -> assertSql("UPDATE t SET a = ? LIMIT " + count, List.of(1), dsl.update("t").set("a", 1).append(new Limit(first)).build()),
                    () -> assertSql("DELETE FROM t LIMIT " + count, List.of(), dsl.deleteFrom("t").append(new Limit(next)).build()),
                    () -> assertSql("UPDATE t SET a = ? WHERE b = ? LIMIT " + count, List.of(1, 2),
                            dsl.update("t").set("a", 1).append(Criteria.builder().where(Filters.eq("b", 2)).limit(next).build()).build()),
                    () -> assertSql("DELETE FROM t WHERE b = ? LIMIT " + count, List.of(2),
                            dsl.deleteFrom("t").append(Criteria.builder().where(Filters.eq("b", 2)).limit(first).build()).build()));
        }

        @ParameterizedTest(name = "{0}: {1}")
        @CsvSource({ "MySQL, 2147483648", "MariaDB, 99999999999", "SQLite, 2147483648" })
        void testLargeLimitsWithZeroOffsetDoNotClaimAnOffsetOnDml(final String product, final String count) {
            final Dsl dsl = dslFor(product);
            for (final String expression : List.of("LIMIT 0, " + count, "LIMIT " + count + " OFFSET 000",
                    "OFFSET 0 ROWS FETCH FIRST " + count + " ROWS ONLY")) {
                assertSql("DELETE FROM t LIMIT " + count, List.of(), dsl.deleteFrom("t").append(new Limit(expression)).build());
                assertSql("UPDATE t SET v = ? WHERE id = ? LIMIT " + count, List.of(1, 2),
                        dsl.update("t").set("v", 1).append(Criteria.builder().where(Filters.eq("id", 2)).limit(expression).build()).build());
            }

            final SqlBuilder delete = dsl.deleteFrom("t");
            assertThrows(IllegalStateException.class, () -> delete.append(new Limit("LIMIT 1, " + count)));
            assertSql("DELETE FROM t LIMIT 1", List.of(), delete.limit(1).build());
        }

        @Test
        void testResolvedFetchAndLargeNativeLimitsOnUpdateAndDelete() {
            for (final String product : List.of("MySQL", "MariaDB", "SQLite")) {
                final Dsl dsl = dslFor(product);
                // These controls distinguish explicit FETCH from a Limit expression that should convert to LIMIT.
                for (final String count : List.of("10", "2147483647")) {
                    assertSql("UPDATE t SET a = ? LIMIT " + count, List.of(1),
                            dsl.update("t").set("a", 1).append(new Limit("FETCH FIRST " + count + " ROWS ONLY")).build());
                    assertSql("DELETE FROM t LIMIT " + count, List.of(), dsl.deleteFrom("t").append(new Limit("FETCH NEXT " + count + " ROWS ONLY")).build());
                }
                assertSql("UPDATE t SET a = ? LIMIT 99999999999", List.of(1), dsl.update("t").set("a", 1).append(new Limit("LIMIT 99999999999")).build());
                assertSql("DELETE FROM t LIMIT 99999999999", List.of(), dsl.deleteFrom("t").append(new Limit("LIMIT 99999999999")).build());
            }
        }
    }

    private static Dsl dslFor(final String productName) {
        return Dsl.forDialect(SqlDialect.builder()
                .namingPolicy(NamingPolicy.SNAKE_CASE)
                .sqlPolicy(SqlPolicy.PARAMETERIZED_SQL)
                .productInfo(ProductInfo.of(productName))
                .build());
    }
}
