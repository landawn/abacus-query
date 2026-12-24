package com.landawn.abacus.query;

import static com.landawn.abacus.query.SortDirection.DESC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.condition.GroupBy;
import com.landawn.abacus.query.condition.OrderBy;
import com.landawn.abacus.util.NamingPolicy;

class QueryLexicalRegressionTest {
    @Test
    void testAdjacentDollarQuotesKeepTheirBoundariesAndFinalSuffix() {
        final String many = "$$x$$".repeat(8_000);
        for (final String literals : List.of(many, "$tag$a b$tag$" + many, many + "$tag$c d$tag$", "$$a$$$$b$$")) {
            assertEquals(literals + "::text AND first_name = 1", Filters.expr(literals + "::text AND firstName = 1").toSql(NamingPolicy.SNAKE_CASE));
        }
        assertEquals("$$a$$$$b$$tail_name", Filters.expr("$$a$$$$b$$tailName").toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("$$a$$$$unclosed firstName", Filters.expr("$$a$$$$unclosed firstName").toSql(NamingPolicy.SNAKE_CASE));
    }

    @Test
    void testMySqlDollarIdentifiersDoNotHideUnicodeSpaces() {
        for (final String product : List.of("MySQL", "MariaDB")) {
            final Dsl mysql = dialect(product);
            for (final String suffix : List.of("$abc$", "'$abc$'")) {
                final String expression = "x = $abc$ AND teamName\u3000IS\u00a0NULL OR y = " + suffix;
                assertEquals("SELECT * FROM t WHERE x = $abc$ AND team_name IS NULL OR y = " + suffix,
                        mysql.select("*").from("t").where(Filters.expr(expression)).build().query());
            }
            assertEquals("SELECT * FROM t WHERE $$ = 1 AND team_name IS NULL OR x = '$$'",
                    mysql.select("*").from("t").where(Filters.expr("$$ = 1 AND teamName\u3000IS\u00a0NULL OR x = '$$'")).build().query());
        }
        assertEquals("SELECT * FROM t WHERE x = $abc$ teamName\u3000IS\u00a0NULL $abc$ AND last_name = 1",
                dialect("PostgreSQL").select("*").from("t").where(Filters.expr("x = $abc$ teamName\u3000IS\u00a0NULL $abc$ AND lastName = 1")).build().query());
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
    void testRadixSeparatorsAfterPrefixesArePreserved() {
        for (final String literal : List.of("0o_1_755", "0O_7", "0x_1", "0X_FFFF_FFFF", "0b_1_0", "0B_1010")) {
            for (final NamingPolicy policy : NamingPolicy.values()) {
                assertEquals(literal, QueryUtil.convertPropName(literal, policy), policy + " " + literal);
                assertEquals(literal + " = 1", Filters.eq(literal, 1).toSql(policy));
            }
        }
        for (final String column : List.of("0b_", "0x__a", "0o_8", "0b_2", "0x_DE_", "0x_1AccountName")) {
            assertEquals(QueryUtil.convertIdentifier(column, NamingPolicy.KEBAB_CASE), QueryUtil.convertPropName(column, NamingPolicy.KEBAB_CASE));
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

    private static Dsl dialect(final String name) {
        return Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(name)).build());
    }
}
