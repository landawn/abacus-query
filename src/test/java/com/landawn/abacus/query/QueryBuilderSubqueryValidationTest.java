package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.SubQuery;

class QueryBuilderSubqueryValidationTest {

    @Nested
    class RawClauses {
        @Test
        void testRawClauseChecksParenthesesAcrossCommentReadings() {
            final SqlBuilder builder = PSC.select("id").from("t");
            try {
                builder.checkRawClauseSubQuery("SELECT id FROM t WHERE (a = 1 /* one */ AND b = 2 /* two */)");
                assertThrows(IllegalArgumentException.class,
                        () -> builder.checkRawClauseSubQuery("SELECT id FROM t WHERE (a = 1 /* one */ AND b = 2 /* two */"));
            } finally {
                builder.releaseResources();
            }
        }

        @Test
        void testPostgresXorCannotHideRawClauseBindingsOrTheNextPredicate() {
            final Dsl pg = dialect(PSC, "PostgreSQL");
            final SqlBuilder query = pg.select("id").from("t");
            for (final String marker : List.of("?", ":id", "#{id}")) {
                final SubQuery incomplete = Filters.subQuery("u", List.of("id"), "WHERE flags # 2 = 0 AND id = " + marker);
                assertThrows(IllegalArgumentException.class, () -> query.where(Filters.exists(incomplete)), marker);
            }
            final SubQuery complete = Filters.subQuery("u", List.of("id"), "WHERE flags # 2 = 0 AND tag = ':id'");
            assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u WHERE flags # 2 = 0 AND tag = ':id'\n)", List.of(),
                    query.where(Filters.exists(complete)).build());
            assertSql("SELECT id FROM t WHERE flag_bits # 2 = 0 AND user_id = 42", List.of(),
                    pg.select("id").from("t").where("flagBits # 2 = 0 AND userId = 42").build());
            assertSql("SELECT id FROM t WHERE flag_bits#mask_bits = 1", List.of(),
                    pg.select("id").from("t").where(Filters.expr("flagBits#maskBits = 1")).build());
        }

        @Test
        void testSqlServerTempTableCannotMaskUnboundRawClauseParameters() {
            for (final String table : List.of("#tmp", "##tmp")) {
                final SqlBuilder parent = dialect(PSC, "SQL Server").select("id").from("t");
                for (final String marker : List.of("?", ":id", "#{id}")) {
                    final SubQuery incomplete = Filters.subQuery(table, List.of("id"), "WHERE " + table + ".id = " + marker);
                    assertThrows(IllegalArgumentException.class, () -> parent.where(Filters.exists(incomplete)), marker);
                }
                final String clause = "WHERE " + table + ".name = ':id'";
                assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM " + table + " " + clause + ")", List.of(),
                        parent.where(Filters.exists(Filters.subQuery(table, List.of("id"), clause))).build());
            }
        }

        @Test
        void testAmbiguousDefaultRawClausesAreCheckedAcrossReadings() {
            for (final String clause : List.of("WHERE note = 'it\\'s' AND id = ?", "WHERE note = 'it\\'s') OR (1 = 1", "WHERE (a = 1 -- c\r)",
                    "WHERE x = 1 /* outer /* inner */ -- */ ) OR (y = 2")) {
                assertThrows(IllegalArgumentException.class, () -> rawClause(PSC, clause), clause);
            }
            for (final String literal : List.of("q'[a'; SELECT 2 -- ]'", "q'[a'; SELECT 2")) {
                assertThrows(IllegalArgumentException.class,
                        () -> PSC.select("id").from("t").where(Filters.exists(Filters.subQuery("SELECT " + literal))).build());
            }
            assertThrows(IllegalArgumentException.class, () -> PSC.update("t").set("a = q'[x' -- note").where(Filters.eq("id", 1)).build());
        }

        @Test
        void testRawSubqueryMarkersAfterAStandardStringCannotHideBehindABackslash() {
            for (final String product : List.of("PostgreSQL", "SQL Server", "H2", "SQLite")) {
                final SqlBuilder parent = dialect(PSC, product).select("id").from("t");
                final String prefix = "WHERE path = 'C:\\' AND id = ";
                for (final String marker : List.of("?", ":id", "#{id}")) {
                    final SubQuery child = Filters.subQuery("u", List.of("id"), prefix + marker);
                    assertThrows(IllegalArgumentException.class, () -> parent.where(Filters.exists(child)), product + " " + marker);
                }
                final SubQuery child = Filters.subQuery("u", List.of("id"), prefix + "'?'");
                assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u " + prefix + "'?')", List.of(), parent.where(Filters.exists(child)).build());
            }

            final String tail = "WHERE note = 'it\\'s ?'";
            final SubQuery child = Filters.subQuery("u", List.of("id"), tail);
            assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u " + tail + ")", List.of(),
                    dialect(PSC, "MySQL").select("id").from("t").where(Filters.exists(child)).build());
        }

        @Test
        void testRawSubqueryMarkersFollowTheTargetCommentRules() {
            for (final String product : List.of("MySQL", "MariaDB")) {
                final SqlBuilder parent = dialect(NSC, product).select("id").from("t");
                for (final String marker : List.of("?", ":id", "#{id}")) {
                    final SubQuery child = Filters.subQuery("u", List.of("id"), "WHERE amount = credit--1 AND id = " + marker);
                    assertThrows(IllegalArgumentException.class, () -> parent.where(Filters.exists(child)), product + " " + marker);
                }
                assertSql("SELECT id FROM t WHERE id = :id", List.of(7), parent.where(Filters.eq("id", 7)).build());
            }

            for (final String product : List.of("MySQL", "MariaDB", "H2", "SQLite")) {
                final String comment = switch (product) {
                    case "H2" -> "// :hidden ? )";
                    case "SQLite" -> "-- note\r :hidden ? )";
                    default -> "# note\r :hidden ? )";
                };
                final String tail = "WHERE note = '--2 AND x=?' " + comment + "\nAND active = 1";
                final SubQuery child = Filters.subQuery("u", List.of("id"), tail);
                assertSql("SELECT id FROM t WHERE EXISTS (SELECT id FROM u " + tail + ")", List.of(),
                        dialect(PSC, product).select("id").from("t").where(Filters.exists(child)).build());
            }
        }

        @Test
        void testRawClausesRetainOnlyLiteralMarkers() {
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
        void testArrayMarkersInRawSubqueriesMustHaveBindings() {
            for (final String product : List.of("PostgreSQL", "H2")) {
                final Dsl dsl = dialect(product);
                for (final String marker : List.of("?", ":id", "#{id}")) {
                    assertThrows(IllegalArgumentException.class, () -> rawClause(dsl, "WHERE a = ARRAY [1, " + marker + "]"));
                    assertThrows(IllegalArgumentException.class, () -> rawClause(dsl, "WHERE a = ARRAY [']'] AND id = " + marker + " AND b = ']'"));
                    assertTrue(rawClause(dsl, "WHERE a = ARRAY ['" + marker + "']").contains("'" + marker + "'"));
                }
            }
        }
    }

    @Nested
    class SetOperands {
        @Test
        void testDefaultOperandDollarQuotesAfterTriviaAndInCtes() {
            for (final String literal : List.of("$$)$$", "$tag$)$tag$")) {
                for (final String operand : List.of("SELECT " + literal, "/* hint */ SELECT " + literal, "-- note\nSELECT " + literal,
                        "/* hint */ SELECT " + literal + " FROM t", "(WITH c AS (SELECT " + literal + ") SELECT * FROM c)",
                        "(SELECT " + literal + " FROM t)")) {
                    final SqlBuilder builder = PSC.select("id").from("a");
                    assertThrows(IllegalArgumentException.class, () -> builder.union(operand + ")"), operand);
                    assertSql("SELECT id FROM a UNION " + operand, List.of(), builder.union(operand).build());
                }
            }
            for (final String operand : List.of("/* hint */ SELECT $$($$", "(WITH c AS (SELECT 1) SELECT $tag$($tag$ FROM c)")) {
                assertSql("SELECT id FROM a UNION " + operand, List.of(), PSC.select("id").from("a").union(operand).build());
            }
            // A reusable operand must also pass the shared read-query check. Without dollar quoting
            // this opening parenthesis prevents that check from locating the main verb after the CTE.
            final String ambiguous = "WITH c AS (SELECT $tag$($tag$) SELECT * FROM c";
            assertFalse(SqlParser.isSyntacticallyReadQuery(ambiguous));
            final SqlBuilder builder = PSC.select("id").from("a");
            assertThrows(IllegalArgumentException.class, () -> builder.union(ambiguous));
            assertThrows(IllegalArgumentException.class, () -> builder.union("(" + ambiguous + ")"));
            assertSql("SELECT id FROM a", List.of(), builder.build());
        }

        @Test
        void testSetOperandRecognizesOnlyCompleteParenthesizedSelectsWithoutFrom() {
            for (final String query : List.of("SELECT 1", "(SELECT 1)", "/* lead */ ( -- comment\n SELECT f(')') /* ) */ ) -- tail", "(SELECT ##stage)")) {
                assertDoesNotThrow(() -> PSC.select("id").from("t").union(query), query);
            }
            for (final String fragment : List.of("prefix SELECT 1", "(SELECT 1", "((SELECT 1)", "(SELECT 1) + 2", "(SELECT 1) /* open")) {
                assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("t").union(fragment), fragment);
            }
        }

        @Test
        void testSetOperandsSkipCommentsAndNestedParenthesesInTheirOwnDialect() {
            final String operand = "(SELECT abs(1) /* ) */ + 2 -- )\n)";
            QueryTestSupport.assertSql("SELECT id FROM t UNION " + operand, List.of(), PSC.select("id").from("t").union(operand).build());
            final String temp = "(SELECT ##stage\n)";
            QueryTestSupport.assertSql("SELECT id FROM t UNION " + temp, List.of(), PSC.select("id").from("t").union(temp).build());
            final String xor = "(SELECT 5 # 2)";
            QueryTestSupport.assertSql("SELECT id FROM t UNION " + xor + "\n", List.of(), dialect("PostgreSQL").select("id").from("t").union(xor).build());

            final SqlBuilder builder = PSC.select("id").from("t");
            for (final String query : List.of("(SELECT 1 /* open)", "(/* open SELECT 1)", "(SELECT 1) /* open", "(SELECT 1 + (2)")) {
                assertThrows(IllegalArgumentException.class, () -> builder.union(query), query);
            }
            QueryTestSupport.assertSql("SELECT id FROM t UNION SELECT 2", List.of(), builder.union("SELECT 2").build());
        }

        @Test
        void testSetOperandsAllowLeadingCommentsAndFromlessSelects() {
            for (final String operand : List.of("/* hint */ SELECT 1", "-- a note\nSELECT 2", "/* SELECT ( */ -- )\nselect abs(-3)")) {
                assertSql("SELECT id FROM a UNION ALL " + operand, List.of(), PSC.select("id").from("a").unionAll(operand).build());
            }
            final String cte = "(WITH unused AS (SELECT 1) SELECT 2)";
            assertSql("SELECT id FROM a UNION " + cte, List.of(), PSC.select("id").from("a").union(cte).build());
            assertSql("SELECT id FROM a UNION (-- c\n(WITH unused AS (SELECT 1) SELECT 2))", List.of(),
                    PSC.select("id").from("a").union("(-- c\n(WITH unused AS (SELECT 1) SELECT 2))").build());
            // A bare WITH cannot follow a set operator in any mainstream dialect: it is accepted only inside parentheses.
            for (final String bare : List.of("WITH x AS (SELECT 1 AS id) SELECT id FROM x", "-- c\nWITH x AS (SELECT 1) SELECT 2",
                    "/* c */ with x AS (SELECT 1) SELECT 2")) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("a").union(bare), bare);
                assertTrue(e.getMessage().contains("a WITH clause only inside parentheses"), e.getMessage());
                assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("a").intersect(bare), bare);
                assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("a").append(Criteria.builder().union(Filters.subQuery(bare)).build()),
                        bare);
            }
            // The same text stays valid as an IN operand, which is not a set-operation slot.
            assertSql("SELECT id FROM a WHERE id IN (WITH x AS (SELECT 1 AS id) SELECT id FROM x)", List.of(),
                    PSC.select("id").from("a").where(Filters.in("id", Filters.subQuery("WITH x AS (SELECT 1 AS id) SELECT id FROM x"))).build());
            final String mysqlComment = "# explanation\nSELECT 2";
            assertSql("SELECT id FROM a UNION " + mysqlComment, List.of(), dialect(PSC, "MySQL").select("id").from("a").union(mysqlComment).build());
            final SqlBuilder pg = dialect(PSC, "PostgreSQL").select("id").from("a");
            assertThrows(IllegalArgumentException.class, () -> pg.union(mysqlComment));
            assertSql("SELECT id FROM a UNION SELECT $$)$$", List.of(), pg.union("SELECT $$)$$").build());
        }

        @Test
        void testDefaultSelectOperandsDistinguishSubscriptsFromBracketIdentifiers() {
            final String array = "ARRAY[']', ')']";
            final String query = "SELECT " + array + " FROM t";
            for (final Dsl dsl : List.of(PSC, NSC, Dsl.MSC)) {
                for (final String operand : List.of(query, "SELECT arr[']'] FROM t WHERE (id = 1)", "SELECT ARRAY[[']', ')']] FROM t",
                        "SELECT arr[1][']'] FROM t WHERE (id = 1)", "SELECT [a)b] FROM t", "SELECT t.[a]]b)] FROM t", "SELECT ARRAY [']', ')'] FROM t",
                        "SELECT (ARRAY[1])[']'] FROM t WHERE (id = 1)", "SELECT ARRAY[';', ')'] FROM t", "SELECT arr[1] /* c */ [']'] FROM t WHERE (id = 1)",
                        "SELECT SUM(id)[a)b] FROM t")) {
                    assertSql("SELECT id FROM a UNION " + operand, List.of(), dsl.select("id").from("a").union(operand).build());
                }
                assertEquals(query, dsl.select(array).from("t").toSubQuery().rawSql());
                assertSql("SELECT id FROM (" + query + ") d", List.of(), dsl.select("id").from(dsl.select(array).from("t"), "d").build());
                assertSql("SELECT id FROM a UNION " + query, List.of(), dsl.select("id").from("a").append(Filters.union(new SubQuery(query))).build());
            }
            final SqlBuilder builder = PSC.select("id").from("a");
            for (final String invalid : List.of("SELECT arr[(1] FROM t", "SELECT arr[1)] FROM t", query + ")", query + "; SELECT 1",
                    "SELECT arr[']'] FROM t WHERE (id = 1); SELECT 'bad'")) {
                assertThrows(IllegalArgumentException.class, () -> builder.union(invalid), invalid);
            }
            assertSql("SELECT id FROM a UNION " + query, List.of(), builder.union(query).build());

            final SqlBuilder outer = PSC.select("id").from("a");
            final String clause = "WHERE arr[']'] IS NOT NULL AND (id = 1)";
            assertThrows(IllegalArgumentException.class, () -> outer.where(Filters.exists(Filters.subQuery("t", List.of("id"), clause.replace("1", "?")))));
            assertSql("SELECT id FROM a WHERE EXISTS (SELECT id FROM t " + clause + ")", List.of(),
                    outer.where(Filters.exists(Filters.subQuery("t", List.of("id"), clause))).build());
        }

        @Test
        void testSetOperandsCheckParenthesesEvenWhenTheyContainFrom() {
            final SqlBuilder query = PSC.select("id").from("a").where(Filters.eq("status", 1));
            for (final String operand : List.of("(SELECT id FROM items", "SELECT id FROM items)", "SELECT round(id FROM items", "(SELECT id FROM items) + 2",
                    "/* note */ (SELECT id FROM items) 'suffix'", "SELECT id FROM items) UNION (SELECT 2")) {
                assertThrows(IllegalArgumentException.class, () -> query.union(operand), operand);
                assertThrows(IllegalArgumentException.class, () -> query.append(Filters.union(new SubQuery(operand))), operand);
            }
            final String valid = "((SELECT count(*) FROM items WHERE name = ')') UNION ALL SELECT 1 /* ) */)";
            assertSql("SELECT id FROM a WHERE status = ? UNION " + valid + " ORDER BY id", List.of(1), query.union(valid).orderBy("id").build());

            final String compound = "(SELECT id FROM items) INTERSECT (SELECT id FROM orders)";
            assertSql("SELECT id FROM a UNION " + compound, List.of(), PSC.select("id").from("a").union(compound).build());
            final String ordered = "(SELECT id FROM items) ORDER BY id";
            assertSql("SELECT id FROM a UNION " + ordered, List.of(), PSC.select("id").from("a").union(ordered).build());
        }

        @Test
        void testIsInlineQueryForDialectAndUnionDialectCases() throws Exception {
            final Dsl pg = dialect(PSC, "PostgreSQL");
            final Dsl mysql = dialect(PSC, "MySQL");
            final Dsl h2 = dialect(PSC, "H2");

            // PostgreSQL '#' is an operator, never a comment: reject live '#' before or after a parenthesized SELECT.
            assertFalse(invokeIsInlineQueryForDialect(pg, "(SELECT 1) # 2"));
            assertThrows(IllegalArgumentException.class, () -> pg.select("1").from("t").union("(SELECT 1) # 2"));
            assertFalse(invokeIsInlineQueryForDialect(pg, "(# 1\nSELECT 1)"));
            assertThrows(IllegalArgumentException.class, () -> pg.select("1").from("t").union("(# 1\nSELECT 1)"));

            // PostgreSQL nests block comments, whereas MySQL does not.
            assertTrue(invokeIsInlineQueryForDialect(pg, "(/* outer /* inner */ don't */ SELECT 1)"));
            assertFalse(invokeIsInlineQueryForDialect(mysql, "(/* outer /* inner */ don't */ SELECT 1)"));

            // DEFAULT fails closed when any complete reading sees trailing live tokens, while an unterminated reading does not veto.
            assertFalse(invokeIsInlineQueryForDialect(PSC, "(SELECT 1) -- c\r + 2"));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("1").from("t").union("(SELECT 1) -- c\r + 2"));
            assertFalse(invokeIsInlineQueryForDialect(PSC, "(SELECT 'a\\') + 2 -- ')"));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("1").from("t").union("(SELECT 'a\\') + 2 -- ')"));
            assertTrue(invokeIsInlineQueryForDialect(PSC, "(SELECT 'C:\\')"));
            assertEquals("SELECT 1 FROM t UNION (SELECT 'C:\\')", PSC.select("1").from("t").union("(SELECT 'C:\\')").build().query());

            // H2 '//' line comments before SELECT are accepted by isInlineQueryForDialect on H2 and rejected on PostgreSQL.
            assertTrue(invokeIsInlineQueryForDialect(h2, "(// select\nSELECT 1)"));
            assertTrue(invokeIsInlineQueryForDialect(h2, "(// don't\nSELECT 1)"));
            assertFalse(invokeIsInlineQueryForDialect(pg, "(// select\nSELECT 1)"));
            assertFalse(invokeIsInlineQueryForDialect(pg, "(// don't\nSELECT 1)"));
        }
    }

    @Nested
    class StructuredSubqueries {
        @Test
        void testRejectedSubqueryClausesLeaveParentStateIntact() {
            final SqlBuilder builder = NSC.select("id").from("t");
            for (final String clause : List.of("WHERE id = ?", "ORDER BY id; SELECT 1", "WHERE id = :id", "WHERE id = #{id}", "WHERE id = 1) OR (id = 2",
                    "WHERE (id = 1", "WHERE id = 1)")) {
                final SubQuery child = Filters.subQuery("u", List.of("id"), clause);
                assertThrows(IllegalArgumentException.class, () -> builder.where(Filters.exists(child)));
            }
            final SubQuery ordered = Filters.subQuery("u", List.of("id"), "WHERE active = 1 ORDER BY id LIMIT 2");
            assertThrows(IllegalArgumentException.class, () -> builder.append(Criteria.builder().union(ordered).build()));
            assertSql("SELECT id FROM t WHERE id = :id", List.of(3), builder.where(Filters.eq("id", 3)).build());
        }

        @Test
        void testSubqueryValidationDoesNotRetainUserCallbacks() {
            final Dsl custom = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> sql.append('@').append(name)).build());
            final SubQuerySnapshot snapshot = (SubQuerySnapshot) custom.select("id").from("u").toSubQuery();
            assertNull(snapshot.validatedDialect);
            assertSql("SELECT id FROM t WHERE id IN (SELECT id FROM u)", List.of(), custom.select("id").from("t").where(Filters.in("id", snapshot)).build());
            assertNull(snapshot.validatedDialect);
        }

        @Test
        void testStructuredSubqueriesKeepClausesAndJoinBindingsInTheirOwnScope() {
            for (final String clause : List.of("ORDER BY id DESC", "WHERE note = 'a;b'", "WHERE active = 1 ORDER BY id LIMIT 2",
                    "WHERE (note = ')' OR note = '(') /* ) */", "WHERE note = $$)$$", "WHERE note = 'x' -- )\nORDER BY id")) {
                final SubQuery child = Filters.subQuery("u", List.of("id"), clause);
                assertSql("SELECT id FROM t WHERE id IN (SELECT id FROM u " + clause + ")", List.of(),
                        PSC.select("id").from("t").where(Filters.in("id", child)).build());
            }

            final SubQuery joined = Filters.subQuery("u", List.of("u.id"), Filters.innerJoin("v", Filters.on(Filters.eq("id", 2))));
            assertSql("SELECT id FROM t WHERE (id = :id) AND (EXISTS (SELECT u.id AS \"u.id\" FROM u INNER JOIN v ON (id = :id_2)))", List.of(1, 2),
                    NSC.select("id").from("t").where(Filters.and(Filters.eq("id", 1), Filters.exists(joined))).build());
        }
    }

    private static String rawClause(final Dsl dsl, final String clause) {
        return dsl.select("id").from("t").where(Filters.exists(Filters.subQuery("u", List.of("id"), clause))).build().query();
    }

    private static boolean invokeIsInlineQueryForDialect(final Dsl dsl, final String query) throws Exception {
        final Method method = AbstractQueryBuilder.class.getDeclaredMethod("isInlineQueryForDialect", String.class);
        method.setAccessible(true);
        final SqlBuilder builder = dsl.select("1");
        try {
            return (Boolean) method.invoke(builder, query);
        } finally {
            builder.releaseResources();
        }
    }

    private static Dsl dialect(final String product) {
        return Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }
}
