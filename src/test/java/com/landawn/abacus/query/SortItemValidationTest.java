package com.landawn.abacus.query;

import static com.landawn.abacus.query.SortDirection.DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.GroupBy;
import com.landawn.abacus.query.condition.OrderBy;

class SortItemValidationTest extends TestBase {
    @Nested
    class FactoryArguments {
        @ParameterizedTest(name = "empty top-level item: {0}")
        @ValueSource(strings = { ",id", "id, /* no second key */", "id,,name" })
        void testGroupingAndOrderingFactoriesRejectEmptyTopLevelItems(final String name) {
            assertThrows(IllegalArgumentException.class, () -> Filters.groupByAsc(name));
            assertThrows(IllegalArgumentException.class, () -> Filters.orderBy(Map.of(name, SortDirection.DESC)));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy(List.of("tenantId", name), SortDirection.ASC));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy("tenantId", SortDirection.ASC, name, SortDirection.DESC));
        }

        @Test
        void testGroupingAndOrderingFactoriesAcceptCommasInsideExpressionsAndLiterals() {
            assertEquals("GROUP BY COALESCE(a, b) ASC", Filters.groupByAsc("COALESCE(a, b)").toString());
            assertEquals("ORDER BY 'a,,b' DESC", Filters.orderByDesc("'a,,b'").toString());
        }

        @Test
        void testSortDiagnosticsRetainExactMessagesAndPairOrder() {
            assertEquals("SortDirection for 'first' must not be null",
                    assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("first", null, " ", SortDirection.ASC)).getMessage());
            assertEquals("Property name must not be null, empty, or blank",
                    assertThrows(IllegalArgumentException.class, () -> Filters.groupBy(" ", null, "last", SortDirection.ASC)).getMessage());
            assertEquals("SortDirection for 'last' must not be null",
                    assertThrows(IllegalArgumentException.class, () -> Filters.groupBy("first", SortDirection.ASC, "last", null)).getMessage());
        }
    }

    @Nested
    class DialectRendering {
        @Test
        void testAffectedSortItemsKeepTheirPositionsAcrossCommentsAndNestedCalls() {
            final String first = "COALESCE(a, IF(b, '#', c)) /* #, */ -- #,\n";
            final String source = first + ", #lost\n DESC, lastName";
            final String rendered = first + ", DESC, last_name";
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> QueryUtil.checkRenderedSortItems(source, rendered, true));
            assertEquals("Each GROUP BY or ORDER BY item must contain more than comments: " + source, failure.getMessage());

            // A direction can itself be a column name in an item unaffected by stripping.
            QueryUtil.checkRenderedSortItems(first + ", DESC, name # tail", first + ", DESC, name", true);
            QueryUtil.checkRenderedSortItems("DESC, userName", "DESC, user_name");
        }

        @Test
        void testMySqlSortItemsRespectDashOperatorsHashCommentsAndDollarIdentifiers() {
            final Dsl mysql = dialect("MySQL");
            assertEquals("SELECT * FROM t ORDER BY a, - -1, b DESC", mysql.select("*").from("t").append(new OrderBy("a, --1, b", DESC)).build().query());
            assertEquals("SELECT * FROM t GROUP BY a,- -b DESC", mysql.select("*").from("t").append(new GroupBy("a,--b", DESC)).build().query());
            assertEquals("SELECT * FROM t ORDER BY a # old,\n,b DESC", mysql.select("*").from("t").append(new OrderBy("a # old,\n,b", DESC)).build().query());
            // A standard SQL comment hides the final comma. MySQL sees subtraction and an empty key.
            final SqlBuilder query = mysql.select("*").from("t");
            assertThrows(IllegalArgumentException.class, () -> query.append(new OrderBy("a, b--c,", DESC)));
            assertEquals("SELECT * FROM t ORDER BY a, b- -c DESC", query.append(new OrderBy("a, b--c", DESC)).build().query());
            for (final String bad : List.of("a, $$first, ", "a, $tag$, ", "a, -- comment\n, b", "a,--b,", "a, $tag$, , b")) {
                assertThrows(IllegalArgumentException.class, () -> new OrderBy(bad, DESC), bad);
                assertThrows(IllegalArgumentException.class, () -> new GroupBy(List.of(bad), DESC), bad);
            }
        }

        @Test
        void testMySqlSortModifiersSeparatedByCommentsStillNeedAKey() {
            for (final String trivia : List.of("/* note */", "-- note\n", "# note\n")) {
                final String rendered = "id, ASC NULLS " + trivia + " FIRST";
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems("id, #lost\n ASC NULLS FIRST", rendered, true), trivia);
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(null, "id, " + trivia + " DESC", true), trivia);
                QueryUtil.checkRenderedSortItems(null, "id, " + trivia + " lastName DESC", true);
            }
            for (final String comment : List.of("/* unfinished", "-- trailing", "# trailing")) {
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(null, "id, " + comment, true), comment);
            }
            QueryUtil.checkRenderedSortItems(null, "NULLS, NULLS + 1, NULLS other, col--1, #{x, jdbcType=INTEGER}", true);
        }

        @Test
        void testNonMySqlSortDirectionsCannotHideAnEmptyKey() {
            // Both forms have a valid MySQL reading at construction time. When rendered
            // for PostgreSQL, the second key disappears or a comma becomes visible.
            final SqlBuilder query = dialect("PostgreSQL").select("*").from("t");
            assertThrows(IllegalArgumentException.class, () -> query.append(new GroupBy("a,--b", DESC)));
            assertThrows(IllegalArgumentException.class, () -> query.append(new OrderBy("a # 1,", DESC)));
            assertThrows(IllegalArgumentException.class, () -> query.append(new OrderBy("a, --1, b", SortDirection.ASC)));
            // The line break would end the comment on MySQL. PostgreSQL reads it as white space.
            assertEquals("SELECT * FROM t ORDER BY a # 1, b\nDESC", query.append(new OrderBy("a # 1, b", DESC)).build().query());
        }

        @Test
        void testOnlyCompleteMyBatisMarkersProtectSortItemCommas() {
            for (final String marker : List.of("#{id}", "#{ id, jdbcType=INTEGER}", "#{x}#{y, jdbcType=VARCHAR}")) {
                QueryUtil.checkRenderedSortItems(marker + ", desc, name # tail", marker + ", desc, name");
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(marker + ", #gone\n DESC", marker + ", DESC"), marker);
            }
            for (final String malformed : List.of("#{id", "#{ ", "#{a, #{b}")) {
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(malformed + ", DESC"), malformed);
            }
        }

        @Test
        void testSortItemsDistinguishBracketedIdentifiersFromSubscripts() {
            final Dsl server = dialect("SQL Server");
            for (final String key : List.of("[a]],,b]", "[O'Brien]", "t.[O'Brien]", "[a--b]", "[a[b]")) {
                assertEquals("SELECT * FROM t ORDER BY " + key + " DESC", server.select("*").from("t").append(new OrderBy(key, DESC)).build().query());
                assertThrows(IllegalArgumentException.class, () -> new OrderBy(key + ",", DESC), key);
                assertThrows(IllegalArgumentException.class, () -> new GroupBy(Map.of(key + ", ", DESC)), key);
            }
            for (final String key : List.of("ARRAY[1, 2]", "arr['] , ,']", "arr[1]['] , ,']", "ARRAY[[1,2],[3,4]]")) {
                assertFalse(QueryUtil.hasEmptySortListItem(key), key);
                assertTrue(QueryUtil.hasEmptySortListItem(key + ","), key);
            }
        }

        @Test
        void testSortModifiersNeedAKeyButKeywordNamesCanStillBeKeys() {
            for (final String spec : List.of("DESC", "a, ASC", "NULLS LAST", "x, DESC NULLS FIRST")) {
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(spec));
            }
            QueryUtil.checkRenderedSortItems("first, last DESC, coalesce(a, b) NULLS FIRST");
            for (final String gap : List.of("/* a /* b */ c */", "\u00a0", "--x\n")) {
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems("NULLS " + gap + " LAST"));
            }
        }
    }

    private static Dsl dialect(final String name) {
        return Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(name)).build());
    }
}
