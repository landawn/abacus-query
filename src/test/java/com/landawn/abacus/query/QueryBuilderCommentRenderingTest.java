package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.NamingPolicy;

class QueryBuilderCommentRenderingTest {

    @Nested
    class TableReferences {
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
        void testCommentsCannotConsumeFollowingClauses() {
            assertEquals("SELECT * FROM t WHERE first_name # other_col ORDER BY id",
                    dialect("PostgreSQL").select("*").from("t").where("firstName # otherCol -- note").orderBy("id").build().query());
            assertTrue(PSC.select("*").from("t").orderBy(" [a/*b] ").build().query().contains("[a/*b]"));
            assertTrue(PSC.update("t").set(" [a/*b] ", 1).build().query().contains("[a/*b]"));
            assertThrows(IllegalArgumentException.class, () -> dialect("PostgreSQL").select("COUNT(*) AS [a b]").into("t").from("s"));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").orderBy("q'[a' -- evil"));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").crossJoin("b q'[x' ON 1=1"));
            for (final String expr : List.of("q'[x' -- note ]'", "Q'[x' # note ]'")) {
                final String sql = PSC.update("t").set("a = " + expr).where(Filters.eq("id", 1)).build().query();
                assertTrue(sql.endsWith("\n WHERE id = ?"), sql);
            }
            // Under ProjectionBrackets, (arr)['a]'] is recognized as a subscript so the trailing -- comment is rejected in SET
            // (matching arr['a]'] -- [ -- and PostgreSQL) and separated by a newline in WHERE where comments are allowed.
            assertThrows(IllegalArgumentException.class, () -> PSC.update("t").set("a = (arr)['a]'] -- [ --"));
            for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"))) {
                assertTrue(dsl.select("*").from("t").where("(arr)['a]'] = '[' -- c").orderBy("id").build().query().endsWith("\n ORDER BY id"));
                assertTrue(dsl.select("*").from("t").where("a = (arr)['a]'] -- [ --").orderBy("id").build().query().endsWith("\n ORDER BY id"));
            }
            assertTrue(PSC.select("*").from("t").orderBy("q'[x' -- note ]'").limit(5).build().query().endsWith("\n LIMIT 5"));
            for (final String table : List.of("-- note\r u", "# note\r u")) {
                assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from(table));
                assertThrows(IllegalArgumentException.class, () -> PSC.update(table));
                assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(table));
                assertThrows(IllegalArgumentException.class, () -> PSC.select("*").from("t").innerJoin(table));
            }
            final SqlBuilder join = PSC.select("*").from("t").innerJoin("u /* /* */ ON u.id = t.id */");
            assertThrows(IllegalStateException.class, () -> join.where("t.id = 1"));
            assertTrue(join.on("u.id = t.id").build().query().endsWith("*/ ON u.id = t.id"));
        }
    }

    @Nested
    class PredicateComments {
        @Test
        void testQuotedBlockOpenersAreDataInExplicitDialects() {
            final Dsl pg = dialect("PostgreSQL");
            final Dsl ms = dialect("SQL Server");
            assertEquals("SELECT id FROM t WHERE path = $$/api/*$$", pg.select("id").from("t").where("path = $$/api/*$$").build().query());
            assertEquals("SELECT MAX([cost/*]) AS maxCost FROM t", ms.select("MAX([cost/*]) AS maxCost").from("t").build().query());
            for (final String name : List.of("[a/*b]", " [a/*b] ")) {
                assertTrue(ms.select("*").from("t").orderBy(name).build().query().contains("[a/*b]"));
                // Standalone condition constructors lack a dialect and reject ambiguous bracket text.
                assertTrue(ms.select("*").from("t").where(name + " = 1").build().query().contains("[a/*b]"));
                assertTrue(ms.update("t").set(name, 1).build().query().contains("[a/*b]"));
            }
            assertThrows(IllegalArgumentException.class, () -> pg.select("*").from("t").where("a = $$/*$$ /* open"));
            assertThrows(IllegalArgumentException.class, () -> ms.select("*").from("t").orderBy("[a/*b] /* open"));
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
        void testH2LineCommentsCannotHideAnUnfinishedBlockOnTheNextLine() {
            final Dsl h2 = dialect(PSC, "H2");
            final SqlBuilder builder = h2.deleteFrom("t");
            assertThrows(IllegalArgumentException.class, () -> builder.where(Filters.expr("x = 1 // it's\n/* x 'y'")));
            assertSql("DELETE FROM t WHERE x = 1 // it's /*\nAND y = 2", List.of(), builder.where(Filters.expr("x = 1 // it's /*\nAND y = 2")).build());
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
            assertEquals("SELECT * FROM t WHERE x = 1 AND user_id = 42",
                    PSC.select("*").from("t").where("x = 1 /* ordinary */ AND userId = 42").build().query());
        }

        @Test
        void testMysqlHashCommentsPreserveLineBoundariesAndColumnMappings() {
            final Dsl my = dialect("MySQL");
            for (final String comment : List.of("# old", "## old")) {
                assertEquals("SELECT DISTINCT id FROM t", my.select("id").distinctOn(comment).from("t").build().query());
                assertEquals("SELECT DISTINCT ON (a " + comment + "\n) id FROM t", my.select("id").distinctOn("a " + comment).from("t").build().query());
            }
            assertEquals("SELECT * FROM t WHERE first_name=1 # note\nAND last_name=3 ## next\r\n AND middle_name=4",
                    my.select("*").from("t").where("firstName=1 # note\nAND lastName=3 ## next\r\n AND middleName=4").build().query());
            assertTrue(my.select("*")
                    .from("profile", AbstractQueryBuilderTest.DivergentColumnProfile.class)
                    .where("id = 1 # note\nAND fullName = 'Ann'")
                    .build()
                    .query()
                    .endsWith("AND f_name = 'Ann'"));
            assertEquals("SELECT * FROM t WHERE a = ? # note\nAND b = ?", my.select("*").from("t").where("a = ? /* c */# note\nAND b = ?").build().query());
            final String sql = my.select("*").from("t").where("active = 1 # old\rcontinued").orderBy("id").build().query();
            assertTrue(sql.contains("# old\rcontinued\n") && sql.endsWith("ORDER BY id"), sql);
            assertTrue(my.select("*")
                    .from("t")
                    .where("-- Keep comments\nactive = 1 # old\r/* open")
                    .orderBy("id")
                    .build()
                    .query()
                    .contains("/* open\n ORDER BY id"));
        }

        @Test
        void testNestedPredicatesUseDialectComments() {
            for (final String product : List.of("MySQL", "H2")) {
                final Dsl dsl = dialect(product);
                final String prefix = ("H2".equals(product) ? "//" : "##") + " note\n";
                final var invalid = Filters.expr(prefix + "WHERE a = 1");
                assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").where(Filters.and(invalid, Filters.eq("b", 2))));
                assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").having(Filters.not(invalid)));
                assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").innerJoin("u").on(Filters.not(invalid)));
                assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").innerJoin("u").on(Filters.on(invalid)));
                for (final Criteria criteria : List.of(Criteria.builder().where(invalid).build(), Criteria.builder().having(invalid).build(),
                        Criteria.builder().join("u", Filters.not(invalid)).build())) {
                    assertThrows(IllegalArgumentException.class, () -> dsl.select("*").from("t").append(criteria));
                }
                assertTrue(dsl.select("*").from("t").where(Filters.not(Filters.expr(prefix + "a = 1"))).build().query().contains("a = 1"));
            }
        }
    }

    @Nested
    class ExpressionComments {
        @Test
        void testRetainedCommentsPreserveExpressionContextAndTrailingCommentText() {
            final Dsl my = dialect("MySQL");

            // CAST, ::, COLLATE, and format.type preserve type names across retained hash and block comments.
            for (final String expr : List.of("CAST # note\n(x AS myCustomType)", "-- Keep comments\nCAST /* c */ (x AS myCustomType)",
                    "x :: mySchema # note\n. myType", "-- Keep comments\nx :: mySchema /* c */ . myType", "CAST(x AS format # note\n. myType)",
                    "-- Keep comments\nCAST(x AS format /* c */ . myType)")) {
                final String sql = my.select("*").from("t").where(expr + " = otherName").build().query();
                assertTrue(sql.contains(expr.contains("myCustomType") ? "myCustomType" : "myType"), sql);
                assertTrue(sql.endsWith(" = other_name"), sql);
            }

            // Qualified columns after retained comments must not be double-qualified with the entity alias.
            final String hashQualified = my.select("*").from(Account.class, "a").where("t. # note\nfirstName = 1").build().query();
            assertTrue(hashQualified.endsWith("WHERE t. # note\nfirst_name = 1"), hashQualified);
            final String blockQualified = my.select("*").from(Account.class, "a").where("-- Keep comments\nt. /* c */ firstName = 1").build().query();
            assertTrue(blockQualified.endsWith("WHERE t. /* c */ first_name = 1"), blockQualified);

            QueryTestSupport.assertSql("SELECT a.id AS \"id\" FROM account a WHERE a /* note */ .first_name = 1", List.of(),
                    PSC.select("id").from(Account.class, "a").where("-- Keep comments\na /* note */ .firstName = 1").build());

            // Delimited qualifiers followed by a retained comment still convert the unquoted column part.
            final String hashDelim = my.select("*").from("t").where("\"T\" # note\n.firstName = 1").build().query();
            assertTrue(hashDelim.endsWith("WHERE \"T\" # note\n.first_name = 1"), hashDelim);
            final String blockDelim = my.select("*").from("t").where("-- Keep comments\n\"T\"/* c */.firstName = 1").build().query();
            assertTrue(blockDelim.endsWith("WHERE \"T\"/* c */.first_name = 1"), blockDelim);

            // A function name separated from '(' by a retained MySQL hash comment stays a function name.
            final String hashFn = my.select("*").from("t").where("myFunc # note\n(firstName) = 1").build().query();
            assertTrue(hashFn.endsWith("WHERE myFunc # note\n(first_name) = 1"), hashFn);

            // Explicit @Column mappings still resolve across retained hash and block comments while preserving the comments.
            final String hashMapped = my.select("*")
                    .from("profile a", AbstractQueryBuilderTest.DivergentColumnProfile.class)
                    .where("a. # note\nfullName = 'Ann'")
                    .build()
                    .query();
            assertTrue(hashMapped.endsWith("WHERE a. # note\nf_name = 'Ann'"), hashMapped);
            final String spacedHashMapped = my.select("*")
                    .from("profile a", AbstractQueryBuilderTest.DivergentColumnProfile.class)
                    .where("a # note\n. # note2\nfullName = 'Ann'")
                    .build()
                    .query();
            assertTrue(spacedHashMapped.endsWith("WHERE a # note\n. # note2\nf_name = 'Ann'"), spacedHashMapped);
            final String blockMapped = my.select("*")
                    .from("profile a", AbstractQueryBuilderTest.DivergentColumnProfile.class)
                    .where("-- Keep comments\na. /* c */ fullName = 'Ann'")
                    .build()
                    .query();
            assertTrue(blockMapped.endsWith("WHERE a. /* c */ f_name = 'Ann'"), blockMapped);
            final String castMapped = my.select("*")
                    .from("profile a", AbstractQueryBuilderTest.DivergentColumnProfile.class)
                    .where("a. # note\nfullName::varchar(32) = 'Ann'")
                    .build()
                    .query();
            assertTrue(castMapped.endsWith("WHERE a. # note\nf_name::varchar(32) = 'Ann'"), castMapped);

            // Trailing MySQL hash comments with no line break (both after an earlier comment and standalone retained tokens
            // such as ##, #tmp, #{}, ?#) stay verbatim without converting identifiers inside them and get a trailing newline.
            final String trailing = my.select("*").from("t").where("a = 1 # first\nAND firstName = 2 # trailing\u00A0fooBar").orderBy("id").build().query();
            assertTrue(trailing.endsWith("WHERE a = 1 # first\nAND first_name = 2 # trailing\u00A0fooBar\n ORDER BY id"), trailing);
            for (final String comment : List.of("## trailing\u00A0fooBar", "## fooBar", "#tmp fooBar", "#{} fooBar", "?# fooBar")) {
                final String standalone = my.select("*").from("t").where("firstName = 1 " + comment).orderBy("id").build().query();
                assertTrue(standalone.endsWith("WHERE first_name = 1 " + comment + "\n ORDER BY id"), standalone);
            }
        }

        @Test
        void testDialectSpecificHashCommentsKeepColumnBoundaries() {
            final Dsl mysql = dialect("MySQL");
            QueryTestSupport.assertSql("SELECT id FROM t WHERE first_name #tail\n= 1 #more\n", List.of(),
                    mysql.select("id").from("t").where("firstName /* note */#tail\n= 1 /* note */#more").build());
            QueryTestSupport.assertSql("SELECT id FROM t WHERE first_name", List.of(), mysql.select("id").from("t").where("firstName #").build());
            QueryTestSupport.assertSql("SELECT id FROM t WHERE id # 2 = 1", List.of(),
                    dialect("PostgreSQL").select("id").from("t").where("id # 2 = 1 /* comment */").build());
        }

        @Test
        void testMysqlCommentBoundariesRetainTypeNamesAndCommentPolicy() {
            final Dsl my = dialect("MySQL");
            final String expr = "-- Keep comments\n/* c1 */ a = 1 # note\n/* c2 */ AND firstName = 2";
            assertTrue(my.select("*").from("t").where(expr).build().query().endsWith("/* c1 */ a = 1 # note\n/* c2 */ AND first_name = 2"));
            for (final String part : List.of("CAST(x # note\nAS myCustomType)", "x :: # note\nmyCustomType", "x COLLATE # note\nmyCollation")) {
                final String sql = my.select("*").from("t").where(part + " = otherName").build().query();
                assertTrue(sql.contains(part.contains("COLLATE") ? "myCollation" : "myCustomType"), sql);
                assertTrue(sql.endsWith(" = other_name"), sql);
            }
        }

        @Test
        void testManyRetainedCommentsInQualifiedCastTypeRenderLinearly() {
            final String expr = "-- Keep comments\nx :: mySchema " + "/* c */ ".repeat(16000) + ". myType = firstName";
            final String sql = assertTimeout(Duration.ofSeconds(2), () -> PSC.select("*").from("t").where(expr).build().query());
            assertTrue(sql.endsWith(". myType = first_name"), sql);
        }
    }

    private static Dsl dialect(final String product) {
        return Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }
}
