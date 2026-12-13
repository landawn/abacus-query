package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Junction;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.NamingPolicy;

class QueryBuilderDialectRegressionTest {
    @Test
    void testAliasedMapColumnsCannotSelectTwoAddressesFromTheSameRow() {
        final SqlBuilder query = PSC.select(Map.of("homeAddress.city", "home", "MAX(p.workAddress.city)", "office"));
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> query.from(AbstractQueryBuilderTest.SubEntityPerson.class, "p"));
        assertTrue(failure.getMessage().contains("homeAddress") && failure.getMessage().contains("workAddress"));
        assertEquals(0, query._sb.length());
        assertNull(query._entityClass);
        query.releaseResources();

        assertEquals("SELECT ad.city AS \"home\" FROM person p",
                PSC.select(Map.of("homeAddress.city", "home")).from(AbstractQueryBuilderTest.SubEntityPerson.class, "p").build().query());
    }

    @Test
    void testCommentReadingsPreserveTableNamesAndProtectPredicates() {
        assertSql("DELETE FROM account ##archived\n WHERE id = ?", List.of(2), PSC.deleteFrom("account ##archived").where(Filters.eq("id", 2)).build());
        assertSql("SELECT id FROM ##stage s WHERE id = ?", List.of(2), PSC.select("id").from("##stage s").where(Filters.eq("id", 2)).build());
        final SqlBuilder join = PSC.select("*").from("t").innerJoin("u ## ON u.id = t.id");
        assertThrows(IllegalStateException.class, () -> join.where("t.id = 1"));
        assertEquals("SELECT * FROM t INNER JOIN u ## ON u.id = t.id\n ON t.id = u.id", join.on("t.id = u.id").build().query());

        for (final String product : List.of("PostgreSQL", "SQL Server", "H2", "DB2")) {
            final String table = "t /* outer /* inner */ it's */ -- scope";
            assertSql("SELECT * FROM " + table + "\n WHERE id = ?", List.of(2),
                    dialect(PSC, product).select("*").from(table).where(Filters.eq("id", 2)).build());
        }
    }

    @SuppressWarnings("deprecation")
    @Test
    void testComposedQueriesRenameOnlyLiveBindingsPastDollarQuotedText() {
        for (final Dsl base : List.of(NSC, Dsl.MSC)) {
            final String first = base == NSC ? ":id" : "#{id}";
            final String second = base == NSC ? ":id_2" : "#{id_2}";
            for (final Dsl dsl : List.of(base, dialect(base, "PostgreSQL"), dialect(base, "H2"))) {
                for (final String literal : List.of("$$it's$$", "$$" + first + "$$", "$$a ' " + first + "$$")) {
                    final String child = "SELECT " + literal + " AS title FROM u WHERE id = " + second;
                    assertSql("SELECT title FROM t WHERE id = " + first + " UNION " + child, List.of(1, 2),
                            dsl.select("title")
                                    .from("t")
                                    .where(Filters.eq("id", 1))
                                    .union(dsl.select(literal + " AS title").from("u").where(Filters.eq("id", 2)))
                                    .build());

                    final SubQuery snapshot = dsl.select(literal + " AS title").from("u").where(Filters.eq("id", 2)).toSubQuery();
                    assertSql("SELECT title FROM t WHERE (id = " + first + ") AND (title IN (" + child + "))", List.of(1, 2),
                            dsl.select("title").from("t").where(Filters.and(Filters.eq("id", 1), Filters.in("title", snapshot))).build());
                    assertSql("SELECT title FROM t WHERE id = " + first + " UNION " + child, List.of(1, 2),
                            dsl.select("title").from("t").append(Criteria.builder().where(Filters.eq("id", 1)).union(snapshot).build()).build());
                }
            }
        }
    }

    @Test
    void testDefaultInsertSelectDetectsWildcardAfterAStandardString() {
        assertThrows(IllegalArgumentException.class, () -> PSC.select("'C:\\', t.*").into("target"));
    }

    @Test
    void testGrowingNameMapDuringAFailedMutationDoesNotChangeChildRenames() {
        for (final Dsl dsl : List.of(NSC, Dsl.MSC)) {
            final AbstractQueryBuilder.SP direct = composedWithOverlappingNames(dsl, false);
            final AbstractQueryBuilder.SP retried = composedWithOverlappingNames(dsl, true);
            assertEquals(direct.query(), retried.query());
            assertEquals(List.of(0, 1, 2, 3), retried.parameters());
            assertEquals(4, ParsedSql.parse(retried.query()).namedParameters().stream().distinct().count());
        }
    }

    @Test
    void testH2LineCommentsCannotHideAnUnfinishedBlockOnTheNextLine() {
        final Dsl h2 = dialect(PSC, "H2");
        final SqlBuilder builder = h2.deleteFrom("t");
        assertThrows(IllegalArgumentException.class, () -> builder.where(Filters.expr("x = 1 // it's\n/* x 'y'")));
        assertSql("DELETE FROM t WHERE x = 1 // it's /*\nAND y = 2", List.of(), builder.where(Filters.expr("x = 1 // it's /*\nAND y = 2")).build());
    }

    @Test
    void testHashOperatorsDoNotHideChildParameterRenames() {
        for (final Dsl base : List.of(NSC, Dsl.MSC)) {
            final String first = base == NSC ? ":id" : "#{id}";
            final String second = base == NSC ? ":id_2" : "#{id_2}";
            for (final Dsl dsl : List.of(base, dialect(base, "PostgreSQL"))) {
                final List<String> expressions = dsl == base ? List.of("p ## line")
                        : List.of("p ## line", "flags # 2", "flags#mask", "flags #mask", "flags # mask");
                for (final String expression : expressions) {
                    final Condition clause = Filters.and(Filters.expr(expression + " = 0"), Filters.eq("id", 2));
                    final String child = "SELECT id FROM u WHERE (" + expression + " = 0) AND (id = " + second + ")\n";
                    assertSql("SELECT id FROM t WHERE id = " + first + " UNION " + child, List.of(1, 2),
                            dsl.select("id").from("t").where(Filters.eq("id", 1)).union(dsl.select("id").from("u").where(clause)).build());
                    final SubQuery snapshot = dsl.select("id").from("u").where(clause).toSubQuery();
                    assertSql("SELECT id FROM t WHERE (id = " + first + ") AND (EXISTS (" + child + "))", List.of(1, 2),
                            dsl.select("id").from("t").where(Filters.and(Filters.eq("id", 1), Filters.exists(snapshot))).build());
                }
            }
        }
    }

    @Test
    void testInvalidEntityAliasCannotHideTheJoinPredicate() {
        final SqlBuilder builder = PSC.select("*").from("t");
        assertThrows(IllegalArgumentException.class, () -> builder.join(Account.class, "o ##"));
        assertEquals("SELECT * FROM t JOIN account o ON t.id = o.id", builder.join(Account.class, "o").on("t.id = o.id").build().query());
    }

    @Test
    void testMysqlHashCommentsCannotSupplyPredicatesOrOpenBlockComments() {
        for (final String product : List.of("MySQL", "MariaDB")) {
            final Dsl mysql = dialect(PSC, product);
            final SqlBuilder delete = mysql.deleteFrom("t");
            for (final String comment : List.of("## stale", "#> old", "#{}", "## first\n#- second", "## note\rid = 1")) {
                assertThrows(IllegalArgumentException.class, () -> delete.where(comment), comment);
                assertThrows(IllegalArgumentException.class, () -> delete.where(Filters.expr(comment)), comment);
            }
            assertThrows(IllegalArgumentException.class, () -> delete.where("x = 1 ## it's\n/* x 'y'"));
            final String condition = "status = 0 ## it's /*\nAND note = '# test' AND id = #{id}";
            assertSql("DELETE FROM t WHERE " + condition + " LIMIT 1", List.of(), delete.where(Filters.expr(condition)).limit(1).build());
        }
    }

    @Test
    void testMysqlKeepsPredicatesAfterHashCommentsAcrossNewlines() {
        for (final String marker : List.of("##", "#>", "#>>", "#-", "?#", "#{}", "#{")) {
            final Dsl mysql = dialect(PSC, "MySQL");
            final String condition = "status = 0 " + marker + " stale\nAND id = 42";
            assertSql("DELETE FROM t WHERE " + condition + " LIMIT 1", List.of(), mysql.deleteFrom("t").where(condition).limit(1).build());
        }
    }

    @Test
    void testNegationsAndJunctionsShareTheSameDepthSafeTraversal() {
        final int depth = 10_000;
        Condition tree = Filters.eq("id", 0);
        Condition chain = tree;
        for (int i = 1; i <= depth; i++) {
            tree = Filters.not(Filters.and(tree, Filters.eq("id", i)));
            chain = Filters.not(chain);
        }
        final String expected = "SELECT * FROM t WHERE " + "NOT ((".repeat(depth) + "id = ?" + ") AND (id = ?))".repeat(depth);
        assertSql(expected, IntStream.rangeClosed(0, depth).boxed().toList(), PSC.select("*").from("t").where(tree).build());
        assertSql("SELECT * FROM t WHERE " + "NOT (".repeat(depth) + "id = :id" + ")".repeat(depth), List.of(0),
                NSC.select("*").from("t").where(chain).build());

        final Condition singleton = new Junction(Operator.AND, Filters.not(Filters.not(new Junction(Operator.OR))));
        assertSql("SELECT * FROM t WHERE (NOT (NOT (1 = 0))) OR (NOT ((id = :id) AND (NOT (id = :id_2))))", List.of(1, 2),
                NSC.select("*")
                        .from("t")
                        .where(Filters.or(singleton, Filters.not(Filters.and(Filters.eq("id", 1), Filters.not(Filters.eq("id", 2))))))
                        .build());
    }

    @Test
    void testNestedCommentsKeepTheEntirePredicateAndCannotStandAlone() {
        for (final Dsl dsl : List.of(PSC, dialect(PSC, "PostgreSQL"), dialect(PSC, "SQL Server"), dialect(PSC, "DB2"), dialect(PSC, "H2"))) {
            for (final String comment : List.of("/* outer /* inner */ -- */", "/* one /* two /* three */ it's */ still inside */")) {
                final SqlBuilder delete = dsl.deleteFrom("t");
                assertThrows(IllegalArgumentException.class, () -> delete.where(comment));
                assertThrows(IllegalArgumentException.class, () -> delete.where(Filters.expr(comment)));
                final String condition = "active = 0 " + comment + " AND userId = 42";
                final String expected = "active = 0 " + comment + " AND user_id = 42";
                assertSql("DELETE FROM t WHERE " + expected, List.of(), delete.where(condition).build());
                assertSql("SELECT id FROM t WHERE " + expected + " ORDER BY id", List.of(),
                        dsl.select("id").from("t").where(Filters.expr(condition)).orderBy("id").build());
            }
        }
        final String leading = "/* a /* inner */ ' */";
        for (final String invalid : List.of("", " WHERE id = 1", " ON t.id = u.id", " ORDER BY id")) {
            assertThrows(IllegalArgumentException.class, () -> Filters.and(Filters.expr(leading + invalid), Filters.eq("id", 1)));
        }
        assertSql("SELECT * FROM t WHERE /* a /* b */ WHERE */ id = 1", List.of(),
                PSC.select("*").from("t").where(Filters.expr("/* a /* b */ WHERE */ id = 1")).build());
        assertEquals("active = 0 /* outer /* inner */ -- */ AND user_id = 42",
                Filters.expr("active = 0 /* outer /* inner */ -- */ AND userId = 42").toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("SELECT * FROM t WHERE x = 1 AND user_id = 42", PSC.select("*").from("t").where("x = 1 /* ordinary */ AND userId = 42").build().query());
    }

    @Test
    void testNestedJunctionsPreserveGroupingAndBindingOrderWithoutRecursion() {
        final int size = 10_000;
        Condition tree = Filters.eq("id", 0);
        final StringBuilder sql = new StringBuilder("SELECT * FROM t WHERE ").append("(".repeat(size - 1)).append("id = ?");
        for (int i = 1; i < size; i++) {
            final Condition next = Filters.eq("id", i);
            tree = i % 2 == 0 ? Filters.and(tree, next) : Filters.or(tree, next);
            sql.append(i % 2 == 0 ? ") AND (id = ?)" : ") OR (id = ?)");
        }
        assertSql(sql.toString(), IntStream.range(0, size).boxed().toList(), PSC.select("*").from("t").where(tree).build());

        final Junction nested = new Junction(Operator.AND, new Junction(Operator.OR), new Junction(Operator.AND, Filters.eq("k", 7)));
        assertSql("SELECT * FROM t WHERE (1 = 0) AND (k = :k)", List.of(7), NSC.select("*").from("t").where(nested).build());
    }

    @Test
    void testOracleAlternativeQuoteCannotConcealAFollowingComment() {
        for (final Dsl dsl : List.of(PSC, dialect(PSC, "Oracle"))) {
            for (final String suffix : List.of(" -- tail", " /* note */", " # note")) {
                final SqlBuilder select = dsl.select("q'[it's]'" + suffix);
                assertThrows(IllegalArgumentException.class, () -> select.from("t"));
                select.releaseResources();
            }
        }
    }

    @Test
    void testOracleAlternativeQuotesKeepAliasesCommasAndCommentsInsideLiterals() {
        for (final Dsl dsl : List.of(PSC, dialect(PSC, "Oracle"))) {
            for (final String literal : List.of("q'[it's   as   if firstName]'", "nQ'!don't -- as foo!'", "Q'{it's /* hi */ as foo}'", "q'!can't, firstName!'",
                    "q'[isn't #foo]'", "nq'<don't, AS lastName>'", "q''")) {
                final String item = literal + " AS label";
                assertSql("SELECT " + item + ", first_name AS fn FROM people", List.of(), dsl.select(item, "firstName AS fn").from("people").build());
                final SubQuery subQuery = Filters.subQuery("people", item, Filters.eq("isActive", 1));
                // The fallback ordinary-string reading can see a line comment after the apostrophe.
                // It protects the closing parenthesis with a newline outside the completed subquery.
                final String lineEnd = literal.contains("--") || literal.contains("#") ? "\n" : "";
                assertSql("SELECT id FROM t WHERE EXISTS (SELECT " + item + " FROM people WHERE is_active = ?" + lineEnd + ")", List.of(1),
                        dsl.select("id").from("t").where(Filters.exists(subQuery)).build());
            }
        }
    }

    @Test
    void testOracleAlternativeQuotesPreserveMarkerTextWhenRenamingNestedBindings() {
        for (final Dsl dsl : List.of(NSC, dialect(NSC, "Oracle"))) {
            // An ordinary quote scan would see both marker names between the two apostrophes.
            for (final String literal : List.of("q'[it's :param :label Jane's]'", "nQ'<it's :param :label Jane's>'")) {
                final SubQuery raw = new SubQuery("SELECT " + literal + " FROM details WHERE customer_id = ?", List.of(22));
                final SubQuery child = dsl.select("id").from("nested").where(Filters.and(Filters.exists(raw), Filters.eq("label", 33))).toSubQuery();
                final AbstractQueryBuilder.SP result = dsl.select("id")
                        .from("owner")
                        .where(Filters.and(Filters.eq("param", 11), Filters.eq("label", 14), Filters.exists(child)))
                        .build();

                assertSql("SELECT id FROM owner WHERE (param = :param) AND (label = :label) AND (EXISTS (SELECT id FROM nested WHERE (EXISTS (SELECT " + literal
                        + " FROM details WHERE customer_id = :param_2)) AND (label = :label_2)))", List.of(11, 14, 22, 33), result);
                assertEquals(List.of("param", "label", "param_2", "label_2"), ParsedSql.parse(result.query()).namedParameters());
            }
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
        assertSql("SELECT id FROM t WHERE flag_bits#mask_bits = 1", List.of(), pg.select("id").from("t").where(Filters.expr("flagBits#maskBits = 1")).build());
    }

    @Test
    void testRawPredicateCannotLoseItsTailInAnUnclosedComment() {
        final SqlBuilder delete = PSC.deleteFrom("account");
        assertThrows(IllegalArgumentException.class, () -> delete.where("status = 0 /* stale\nAND id = 42"));
        assertSql("DELETE FROM account WHERE id = ?", List.of(42), delete.where(Filters.eq("id", 42)).build());

        final SqlBuilder join = PSC.select("*").from("a").join("b");
        assertThrows(IllegalArgumentException.class, () -> join.on("a.id = b.id", "b.x = 0 /*"));
        assertSql("SELECT * FROM a JOIN b ON a.id = b.id WHERE note = '/*'", List.of(), join.on("a.id = b.id").where("note = '/*'").build());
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

    @Test
    void testSubqueryValidationDoesNotRetainUserCallbacks() {
        final Dsl custom = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> sql.append('@').append(name)).build());
        final SubQuerySnapshot snapshot = (SubQuerySnapshot) custom.select("id").from("u").toSubQuery();
        assertNull(snapshot.validatedDialect);
        assertSql("SELECT id FROM t WHERE id IN (SELECT id FROM u)", List.of(), custom.select("id").from("t").where(Filters.in("id", snapshot)).build());
        assertNull(snapshot.validatedDialect);
    }

    @Test
    void testTrailingCommentsAfterPostgresOperatorsAndSubscriptsEndBeforeWhere() {
        for (final Dsl dsl : List.of(PSC, dialect(PSC, "PostgreSQL"))) {
            for (final String join : List.of("u ON u.f # 1 = 0 AND u.n = 'a\nb' -- c", "u ON u.j['a]'] = 1 -- c")) {
                assertSql("SELECT * FROM t JOIN " + join + "\n WHERE id = ?", List.of(2),
                        dsl.select("*").from("t").join(join).where(Filters.eq("id", 2)).build());
            }
        }
    }

    @Test
    void testTypedStringsPreserveAliasesAndExposeFollowingComments() {
        for (final Dsl dsl : List.of(PSC, dialect(PSC, "PostgreSQL"))) {
            for (final String literal : List.of("q'ordinary'", "Nq'address'", "q'123'")) {
                assertSql("SELECT arr[" + literal + ", first_name] AS label FROM t", List.of(),
                        dsl.select("arr[" + literal + ", firstName] AS label").from("t").build());
                for (final String suffix : List.of(" -- tail", " /* note */")) {
                    final SqlBuilder builder = dsl.select(literal + suffix);
                    assertThrows(IllegalArgumentException.class, () -> builder.from("t"), literal + suffix);
                    builder.releaseResources();
                }
            }
        }

        final String prefix = "coalesce(" + "q'ordinary', ".repeat(2048);
        assertSql("SELECT " + prefix + "first_name) AS label FROM t", List.of(), PSC.select(prefix + "firstName) AS label").from("t").build());
    }

    @Test
    void testUsingChecksQuotedNamesSeparatelyBeforeCompletingTheJoin() {
        final SqlBuilder builder = PSC.select("*").from("a").join("b");
        assertThrows(IllegalArgumentException.class, () -> builder.using("\"left", "right\""));
        assertThrows(IllegalArgumentException.class, () -> builder.using("(\"broken)"));
        assertEquals("SELECT * FROM a JOIN b USING (\"left,right\", id)", builder.using("\"left,right\"", "id").build().query());
    }

    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static AbstractQueryBuilder.SP composedWithOverlappingNames(final Dsl dsl, final boolean retry) {
        // "val_2" can be the second occurrence of val or a base name in its own right.
        final SqlBuilder child = dsl.select("k").from("u").where(Filters.and(Filters.eq("val", 1), Filters.eq("val", 2), Filters.eq("val_2", 3)));
        if (retry) {
            assertThrows(IllegalStateException.class, () -> child.mutateAtomically(() -> {
                for (int i = 0; i < 512; i++) {
                    child.nextNamedParameterName("extra" + i);
                }
                throw new IllegalStateException("abort");
            }));
        }

        return dsl.select("k").from("t").where(Filters.eq("val_2", 0)).union(child).build();
    }
}
