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
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.NamingPolicy;

/** Dialect-aware comment rendering, quotes, expression lexing, and lexical reading plans. */
class QueryBuilderDialectLexicalTest extends TestBase {

    @Nested
    class TableAndClauseComments {
        @Test
        void testQuotedMapKeysAfterPostgreSqlArrayLiterals() {
            final Dsl pg = dialect("PostgreSQL");
            for (final String array : List.of("ARRAY['a']", "ARRAY['a]b']", "ARRAY[['a'],['b']]")) {
                final String predicate = "x = " + array + " AND v = #{map['k']}";
                assertEquals("SELECT 1 FROM t WHERE " + predicate, pg.select("1").from("t").where(predicate).build().query());
            }
            assertEquals("SELECT 1 FROM t WHERE x = ARRAY['a'] AND id = #{id} AND v = #{map['k']}",
                    pg.select("1").from("t").where("x = ARRAY['a'] AND id = #{id}").append("AND v = #{map['k']}").build().query());
            assertThrows(IllegalArgumentException.class, () -> pg.select("1").from("t").where("x = ARRAY['a #{map['k']}']"));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("1").from("t").where("x = ARRAY['a'] AND v = #{map['k']}"));
        }

        @Test
        void testQuotedMapKeysAfterClosedQuotesAndPlaceholders() {
            for (final Dsl dsl : List.of(PSC, dialect("MySQL"), dialect("PostgreSQL"))) {
                for (final String predicate : List.of("`a` = #{map['k']}", "tag = $1 AND a = #{map['k']}", "path LIKE 'a\\_b' AND a = #{map['k']}")) {
                    assertEquals("SELECT id FROM t WHERE " + predicate, dsl.select("id").from("t").where(predicate).build().query());
                    assertEquals("SELECT id FROM t WHERE " + predicate, dsl.select("id").from("t").where(Filters.expr(predicate)).build().query());
                }
                assertEquals("UPDATE t SET `a` = #{map['k']} WHERE id = 1", dsl.update("t").set("`a` = #{map['k']}").where("id = 1").build().query());
                final SqlBuilder open = dsl.select("id").from("t");
                assertThrows(IllegalArgumentException.class, () -> open.where("a = 'C:\\' AND b = #{map['k']}"));
                open.releaseResources();
            }
            // The names that the builder itself quotes with backticks count as closed too.
            final Dsl mysql = dialect("MySQL");
            assertEquals("SELECT `id` FROM `t` WHERE a = #{map['k']}", mysql.select("`id`").from("`t`").where("a = #{map['k']}").build().query());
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
                        dialect(product).select("*").from(table).where(Filters.eq("id", 2)).build());
            }
        }

        @Test
        void testTrailingCommentsAfterPostgresOperatorsAndSubscriptsEndBeforeWhere() {
            for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"))) {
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
            for (final Dsl dsl : List.of(PSC, dialect("Oracle"))) {
                for (final String suffix : List.of(" -- tail", " /* note */", " # note")) {
                    final SqlBuilder select = dsl.select("q'[it's]'" + suffix);
                    assertThrows(IllegalArgumentException.class, () -> select.from("t"));
                    select.releaseResources();
                }
            }
        }

        @Test
        void testH2LineCommentsCannotHideAnUnfinishedBlockOnTheNextLine() {
            final Dsl h2 = dialect("H2");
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
                final Dsl mysql = dialect(product);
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
                final Dsl mysql = dialect("MySQL");
                final String condition = "status = 0 " + marker + " stale\nAND id = 42";
                assertSql("DELETE FROM t WHERE " + condition + " LIMIT 1", List.of(), mysql.deleteFrom("t").where(condition).limit(1).build());
            }
        }

        @Test
        void testNestedCommentsKeepTheEntirePredicateAndCannotStandAlone() {
            for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"), dialect("SQL Server"), dialect("DB2"), dialect("H2"))) {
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

        @Test
        void testDefaultDialectQuoteScanRecognizesLineFeedOnlyCommentOpenerPastLoneCarriageReturn() {
            // Under DEFAULT, 'C:\' stops tokenization verbatim and preserves the lone '\r'.
            // The trailing open '"' closes only under the LF-only reading with '//' or '#' as a line comment opener.
            final String slashSql = PSC.select("id").from("t").where("a = 'C:\\' // c\r \"unclosed").build().query();
            assertTrue(slashSql.startsWith("SELECT id FROM t WHERE a = 'C:\\' // c\r \"unclosed"), slashSql);

            final String hashSql = PSC.select("id").from("t").where("a = 'C:\\' ## c\r \"unclosed").build().query();
            assertTrue(hashSql.startsWith("SELECT id FROM t WHERE a = 'C:\\' ## c\r \"unclosed"), hashSql);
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

            assertSql("SELECT a.id AS \"id\" FROM account a WHERE a /* note */ .first_name = 1", List.of(),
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
            assertSql("SELECT id FROM t WHERE first_name #tail\n= 1 #more\n", List.of(),
                    mysql.select("id").from("t").where("firstName /* note */#tail\n= 1 /* note */#more").build());
            assertSql("SELECT id FROM t WHERE first_name", List.of(), mysql.select("id").from("t").where("firstName #").build());
            assertSql("SELECT id FROM t WHERE id # 2 = 1", List.of(), dialect("PostgreSQL").select("id").from("t").where("id # 2 = 1 /* comment */").build());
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

        @Test
        void testMySqlDashOperatorScanStopsAtMultilineDollarBrace() {
            final Dsl mysql = dialect("MySQL");
            final String closed = mysql.select("id").from("t").where("a = 1--2 AND b = ${ok} AND c = 3--4").build().query();
            assertTrue(closed.contains("a = 1- -2") && closed.contains("c = 3- -4"), closed);

            final String lf = mysql.select("id").from("t").where("a = 1--2 AND b = ${foo\n} AND c = 3--4").build().query();
            assertTrue(lf.contains("a = 1- -2"), lf);
            assertFalse(lf.contains("3- -4"), lf);

            final String cr = mysql.select("id").from("t").where("a = 1--2 AND b = ${foo\r} AND c = 3--4").build().query();
            assertTrue(cr.contains("a = 1- -2"), cr);
            assertFalse(cr.contains("3- -4"), cr);

            final String withBlock = mysql.select("id").from("t").where("a = 1--2 /* note */ AND b = 3--4").build().query();
            assertTrue(withBlock.contains("a = 1- -2") && withBlock.contains("b = 3- -4"), withBlock);
        }

        @Test
        void testMysqlRetainedTrailingHashCommentsAndDashOperatorBoundaries() {
            final Dsl mysql = dialect("MySQL");
            for (final String comment : List.of("#> tail", "#- tail", "#_ tail", "#$ tail", "#1 tail", "# space")) {
                final String sql = mysql.select("id").from("t").where("firstName = 1 " + comment).orderBy("id").build().query();
                assertTrue(sql.startsWith("SELECT id FROM t WHERE first_name = 1"), sql);
                assertTrue(sql.endsWith("ORDER BY id"), sql);
            }

            final String trailingCr = mysql.select("id").from("t").where("firstName = 1 # tail\r").orderBy("id").build().query();
            assertTrue(trailingCr.endsWith("\n ORDER BY id"), trailingCr);

            final String leadingHash = mysql.select("id").from("t").where("# leading\nfirstName = 1").build().query();
            assertTrue(leadingHash.contains("first_name = 1"), leadingHash);

            for (final String expr : List.of("a = $1 AND b = 1--2", "a = x / y AND b = 1--2", "a = x - y AND b = 1--2", "a = 1--2 --", "a = 1--2 --\u007F")) {
                final String sql = mysql.select("id").from("t").where(expr).build().query();
                assertTrue(sql.contains("1- -2"), sql);
            }
        }
    }

    @Nested
    class DialectQuotesAndExpressions {
        @Test
        void testDefaultInsertSelectDetectsWildcardAfterAStandardString() {
            assertThrows(IllegalArgumentException.class, () -> PSC.select("'C:\\', t.*").into("target"));
        }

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
        void testOracleAlternativeQuotesKeepAliasesCommasAndCommentsInsideLiterals() {
            for (final Dsl dsl : List.of(PSC, dialect("Oracle"))) {
                for (final String literal : List.of("q'[it's   as   if firstName]'", "nQ'!don't -- as foo!'", "Q'{it's /* hi */ as foo}'",
                        "q'!can't, firstName!'", "q'[isn't #foo]'", "nq'<don't, AS lastName>'", "q''")) {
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
        void testTypedStringsPreserveAliasesAndExposeFollowingComments() {
            for (final Dsl dsl : List.of(PSC, dialect("PostgreSQL"))) {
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
        void testSkipAliasTriviaMysqlDoubleHashLoneCrAndPostgresHashOperator() {
            final Dsl mysql = dialect("MySQL");
            final Dsl sqlite = dialect("SQLite");
            final Dsl pg = dialect("PostgreSQL");

            // MySQL "## comment\n" is skipped as trivia before JOIN, so primary alias 'a' is inferred.
            assertEquals("SELECT a.first_name AS `firstName` FROM account a ANY ## comment\n JOIN orders o ON a.id = o.account_id",
                    mysql.select("firstName").from("account a ANY ## comment\n JOIN orders o ON a.id = o.account_id", Account.class).build().query());

            // Lone '\r' does not terminate MySQL '#' comments or SQLite '--' comments, so JOIN after '\r' stays inside the comment.
            assertEquals("SELECT first_name AS `firstName` FROM account AS a ANY # note\rJOIN\n, orders o",
                    mysql.select("firstName").from("account AS a ANY # note\rJOIN\n, orders o", Account.class).build().query());
            assertEquals("SELECT a.first_name AS `firstName` FROM account AS a ANY # note\nJOIN orders o ON a.id = o.account_id",
                    mysql.select("firstName").from("account AS a ANY # note\nJOIN orders o ON a.id = o.account_id", Account.class).build().query());

            assertEquals("SELECT first_name AS \"firstName\" FROM account AS a ANY -- note\rJOIN\n, orders o",
                    sqlite.select("firstName").from("account AS a ANY -- note\rJOIN\n, orders o", Account.class).build().query());
            assertEquals("SELECT a.first_name AS \"firstName\" FROM account AS a ANY -- note\nJOIN orders o ON a.id = o.account_id",
                    sqlite.select("firstName").from("account AS a ANY -- note\nJOIN orders o ON a.id = o.account_id", Account.class).build().query());

            // PostgreSQL treats '#' as an operator (never a comment), stopping JOIN lookahead before '#'.
            assertEquals("SELECT first_name AS \"firstName\" FROM account AS a ANY # note\nJOIN orders o ON a.id = o.account_id",
                    pg.select("firstName").from("account AS a ANY # note\nJOIN orders o ON a.id = o.account_id", Account.class).build().query());
            // Contrast: PostgreSQL terminates '--' at lone '\r', so JOIN is visible and alias 'a' is inferred
            // (appendSqlFragment still appends '\n' fail-safely because LIMIT_STYLE checks endsInDialectLineComment).
            assertEquals("SELECT a.first_name AS \"firstName\" FROM account AS a ANY -- note\rJOIN orders o ON a.id = o.account_id\n",
                    pg.select("firstName").from("account AS a ANY -- note\rJOIN orders o ON a.id = o.account_id", Account.class).build().query());
        }

        @Test
        void testCheckDialectPredicateRejectsSqlExpressionSubclassWithClauseOperator() {
            final Dsl h2 = dialect("H2");
            final Dsl mysql = dialect("MySQL");

            final SqlExpression h2WhereExpr = new SqlExpression("a = 1 // comment") {
                @Override
                public Operator operator() {
                    return Operator.WHERE;
                }
            };
            final SqlExpression mysqlWhereExpr = new SqlExpression("--1 = 1") {
                @Override
                public Operator operator() {
                    return Operator.WHERE;
                }
            };

            assertThrows(IllegalArgumentException.class, () -> h2.select("*").from("t").where(h2WhereExpr));
            assertThrows(IllegalArgumentException.class, () -> h2.select("*").from("t").join("u").on(h2WhereExpr));
            assertThrows(IllegalArgumentException.class, () -> mysql.select("*").from("t").where(mysqlWhereExpr));
            assertThrows(IllegalArgumentException.class, () -> mysql.select("*").from("t").join("u").on(mysqlWhereExpr));

            // Plain SqlExpression (Operator.EMPTY) with the same literals remains accepted on each dialect.
            assertEquals("SELECT * FROM t WHERE a = 1 // comment\n", h2.select("*").from("t").where(Filters.expr("a = 1 // comment")).build().query());
            assertEquals("SELECT * FROM t WHERE - -1 = 1", mysql.select("*").from("t").where(Filters.expr("--1 = 1")).build().query());
        }

        @Test
        void testSkipQuotedTextOrCommentHandlesTripleHashRunAndSqliteLoneCr() throws Exception {
            final Method skip = AbstractQueryBuilder.class.getDeclaredMethod("skipQuotedTextOrComment", String.class, int.class, SqlParser.QuoteScanMemo.class);
            skip.setAccessible(true);

            for (final Dsl dsl : List.of(PSC, dialect("Oracle"), dialect("H2"))) {
                final SqlBuilder b = dsl.select("1");
                try {
                    assertEquals(13, (Integer) skip.invoke(b, "a ### comment\nb", 2, null));
                    assertEquals(13, (Integer) skip.invoke(b, "a ### comment\rb\nc", 2, null));
                    // Exact "##" pair is consumed as a two-char unit rather than a hash line comment.
                    assertEquals(4, (Integer) skip.invoke(b, "a ## b", 2, null));
                } finally {
                    b.releaseResources();
                }
            }

            final SqlBuilder sqlite = dialect("SQLite").select("1");
            try {
                assertEquals(15, (Integer) skip.invoke(sqlite, "a ### comment\rb\nc", 2, null));
                assertEquals(15, (Integer) skip.invoke(sqlite, "a ### comment\rb", 2, null));
            } finally {
                sqlite.releaseResources();
            }

            final SqlBuilder pg = dialect("PostgreSQL").select("1");
            try {
                assertEquals(2, (Integer) skip.invoke(pg, "a ### comment\nb", 2, null));
            } finally {
                pg.releaseResources();
            }
        }

        @Test
        void testSqlServerTempIdentifierInVisitExpressionColumnsAndDetector() throws Exception {
            final Dsl sqlServer = dialect("SQL Server");

            // SQL Server expressions containing #tmp / ##global are emitted verbatim and must not pull sub-entity tables into FROM.
            assertEquals("SELECT a.id AS \"id\", COALESCE(#tmp.name, devices.name) AS label FROM account a", sqlServer.selectFrom(
                    Selection.builder(Account.class).tableAlias("a").includedPropNames(List.of("id", "COALESCE(#tmp.name, devices.name) AS label")).build())
                    .build()
                    .query());
            assertEquals("SELECT a.id AS \"id\", COALESCE(##global.name, devices.name) AS label FROM account a", sqlServer.selectFrom(
                    Selection.builder(Account.class).tableAlias("a").includedPropNames(List.of("id", "COALESCE(##global.name, devices.name) AS label")).build())
                    .build()
                    .query());
            // Contrast: without a temp table identifier, devices.name pulls the device sub-entity table into FROM.
            assertEquals("SELECT a.id AS \"id\", COALESCE(a.first_name, device.name) AS label FROM account a, device", sqlServer.selectFrom(
                    Selection.builder(Account.class).tableAlias("a").includedPropNames(List.of("id", "COALESCE(a.firstName, devices.name) AS label")).build())
                    .build()
                    .query());

            final Method containsTemp = AbstractQueryBuilder.class.getDeclaredMethod("containsSqlServerTempIdentifier", String.class);
            containsTemp.setAccessible(true);
            assertFalse((Boolean) containsTemp.invoke(null, "/* /* */ #tmp */"));
            assertFalse((Boolean) containsTemp.invoke(null, "###tmp"));
            assertTrue((Boolean) containsTemp.invoke(null, "### #tmp"));
            assertTrue((Boolean) containsTemp.invoke(null, "a # #tmp"));
            assertTrue((Boolean) containsTemp.invoke(null, "##tmp"));
            assertTrue((Boolean) containsTemp.invoke(null, "'C:\\' + #t.name"));
        }

        @Test
        void testTrailingCommentAfterAdjacentLiteralsCannotHideTheNextClause() {
            final Dsl postgres = dialect(NSC, "PostgreSQL");
            final Dsl h2 = dialect("H2");
            for (final Dsl dsl : List.of(PSC, postgres, h2)) {
                final String literals = dsl == h2 ? "$$x$$$$plain ' $$" : "$a$x$a$$b$plain ' $b$";
                final String where = "WHERE col = " + literals + " -- note '";
                assertEquals("SELECT id FROM t " + where + "\n ORDER BY id", dsl.select("id").from("t").append(where).orderBy("id").build().query());
                final String table = "f(" + literals + ") -- note '";
                assertEquals("SELECT id FROM " + table + "\n WHERE id = 1", dsl.select("id").from(table).where("id = 1").build().query());
            }
        }

        @Test
        void testLiteralContentsAreExcludedFromSortValidationAndParameterRenaming() {
            final Dsl postgres = dialect(NSC, "PostgreSQL");
            final SqlBuilder builder = postgres.select("id").from("t");
            assertThrows(IllegalArgumentException.class, () -> builder.where("col = $a$x$a$$b$unfinished"));
            assertEquals("SELECT id FROM t ORDER BY $a$x$a$$b$a,,b$b$", builder.orderBy("$a$x$a$$b$a,,b$b$").build().query());

            final String tail = "AND col = $a$x$a$$b$ :id $b$";
            final SqlBuilder child = postgres.select("id").from("a").where(Filters.eq("id", 2)).append(tail);
            assertSql("SELECT id FROM t WHERE id = :id UNION SELECT id FROM a WHERE id = :id_2 " + tail, List.of(1, 2),
                    postgres.select("id").from("t").where(Filters.eq("id", 1)).union(child).build());
        }

        @Test
        void testDialectAwareMyBatisMarkersAcceptedInFromJoinAndAppend() {
            final Dsl pg = dialect("PostgreSQL");
            assertSql("SELECT id FROM t WHERE ARRAY[#{ids[0]}, 'x'] IS NOT NULL", List.of(),
                    pg.select("id").from("t").append("WHERE ARRAY[#{ids[0]}, 'x'] IS NOT NULL").build());
            assertSql("SELECT id FROM fn(ARRAY[#{ids[0]}, 'x']) t", List.of(), pg.select("id").from("fn(ARRAY[#{ids[0]}, 'x']) t").build());

            final Dsl mysql = dialect("MySQL");
            assertSql("SELECT id FROM t WHERE a = #{a, typeHandler=p.$x$}", List.of(),
                    mysql.select("id").from("t").append("WHERE a = #{a, typeHandler=p.$x$}").build());
        }

        @Test
        void testAppendStringExprTerminatesTrailingCommentsAcrossDialectEdgeCases() {
            final Dsl pg = dialect("PostgreSQL");
            final Dsl mysql = dialect("MySQL");
            final Dsl oracle = dialect("Oracle");
            final Dsl sqlite = dialect("SQLite");

            // Non-Oracle q'...' splits at the apostrophe, exposing the trailing -- comment.
            assertTrue(pg.select("id").from("t").where("a = q'!x' -- c !'").orderBy("id").build().query().endsWith("\n ORDER BY id"));
            // Non-bracket dialect treats '[' as punctuation, exposing -- c inside [a -- c].
            assertTrue(pg.select("id").from("t").where("a = [x -- c]").orderBy("id").build().query().endsWith("\n ORDER BY id"));
            // Flat-comment dialects close /* /* */ at the first */, exposing the trailing -- comment that the nested tokenizer retained.
            for (final Dsl dsl : List.of(mysql, oracle, sqlite)) {
                assertTrue(dsl.select("id").from("t").where("a = 1 /* /* */ -- c */").orderBy("id").build().query().endsWith("\n ORDER BY id"));
            }
            // MySQL backtick identifier ending in backslash and NO_BACKSLASH_ESCAPES fallback terminate trailing comments.
            assertTrue(mysql.select("id").from("t").where("`a\\` = 1 -- c").orderBy("id").build().query().endsWith("\n ORDER BY id"));
            assertTrue(mysql.select("id").from("t").where("a = E'\\' -- c").orderBy("id").build().query().endsWith("\n ORDER BY id"));
        }

        @Test
        void testStripDialectIgnoredCommentsHandlesH2PlainEscapeAndHash() {
            final Dsl h2 = dialect("H2");
            final SqlBuilder h2Query = h2.select("id");
            try {
                // H2 reads E'\' as identifier E + literal '\', so // starts the comment tail and devices.name after it is ignored.
                assertEquals(List.of(), h2Query.buildValidatedSubEntityFromTableRefs(Account.class, "a", List.of("id", "E'\\' // ' AND devices.name = 'x'")));
                // H2 has no '#' line comments, so '#' must not swallow '//' and expose devices.name on the next line.
                assertEquals(List.of(),
                        h2Query.buildValidatedSubEntityFromTableRefs(Account.class, "a", List.of("id", "a.id = 1 # x // note\n AND devices.name = 'y'")));
                // Positive control: devices.name before the first H2 '//' comment still discovers the device sub-entity.
                assertEquals(List.of("account a", "device"),
                        h2Query.buildValidatedSubEntityFromTableRefs(Account.class, "a", List.of("id", "a.id = 1 AND devices.name = 'y' // trailing")));
            } finally {
                h2Query.releaseResources();
            }
        }

        @Test
        void testContainsSetAssignmentHandlesPlainEscapeStringsAndMysqlAnsiQuotes() {
            for (final Dsl dsl : List.of(PSC, dialect("SQL Server"), dialect("SQLite"))) {
                assertSql("UPDATE t SET E'\\' = 1", List.of(), dsl.update("t").set("E'\\' = 1").build());
            }
            final Dsl mysqlAnsi = Dsl.forDialect(PSC.sqlDialect()
                    .toBuilder()
                    .productInfo(SqlDialect.ProductInfo.of("MySQL"))
                    .identifierQuote(SqlDialect.IdentifierQuote.DOUBLE_QUOTE)
                    .build());
            assertSql("UPDATE t SET \"metric\\\" = 1", List.of(), mysqlAnsi.update("t").set("\"metric\\\" = 1").build());
        }

        @Test
        void testPlainEscapeStringVerbatimFallbackAfterRepeatedOccurrencesAndHints() {
            final Dsl oracle = dialect("Oracle");
            // Four earlier occurrences inside a kept optimizer hint exceed the attempt cap, falling back to verbatim from 0.
            final String fourHints = "/*+ E'\\' -- ' E'\\' -- ' E'\\' -- ' E'\\' -- ' */ firstName = E'\\' -- '";
            assertEquals("SELECT id FROM t WHERE " + fourHints + "\n", oracle.select("id").from("t").where(fourHints).build().query());

            // One earlier occurrence inside a kept hint finds the real token after the hint and preserves the space after */.
            final String oneHint = "firstName = 1 AND /*+ E'\\' -- ' */E'\\' -- '";
            final String oneHintSql = oracle.select("id").from("t").where(oneHint).build().query();
            assertTrue(oneHintSql.startsWith("SELECT id FROM t WHERE first_name = 1 AND"), oneHintSql);
            assertTrue(oneHintSql.endsWith("E'\\' -- '\n"), oneHintSql);

            // Quoted identifiers and MyBatis markers before E'...' are skipped by renderedEscapeStringQuote.
            final String withMarkerAndQuote = "\"col\" = #{x} AND firstName = E'\\' -- '";
            final String markerSql = oracle.select("id").from("t").where(withMarkerAndQuote).build().query();
            assertTrue(markerSql.contains("\"col\" = #{x} AND first_name = E'\\' -- '"), markerSql);

            // On H2, a '//' comment starting immediately after a token pulls plainEscapeStringFrom back and inserts a space.
            final String h2Sql = dialect("H2").select("id").from("t").where("firstName = 1// note\n AND b = E'\\' -- '").build().query();
            assertEquals("SELECT id FROM t WHERE first_name = 1 // note\n AND b = E'\\' -- '\n", h2Sql);
        }

        @Test
        void testCommentTokenDetectionAcrossDialectQuotesAndEscapeStrings() {
            final Dsl h2 = dialect("H2");
            assertRejectedProjection(h2.select("a // b"), q -> q.from("t"));
            assertRejectedProjection(h2.select("a /* b */"), q -> q.from("t"));

            final Dsl sqlServer = dialect("SQL Server");
            assertSql("SELECT ##tmp.first_name AS fn FROM ##tmp", List.of(), sqlServer.select("##tmp.firstName AS fn").from("##tmp").build());
            assertSql("SELECT id FROM t WHERE ##tmp.firstName = 1", List.of(), sqlServer.select("id").from("t").where("##tmp.firstName = 1").build());
            assertRejectedProjection(sqlServer.select("###bad"), q -> q.from("t"));

            assertRejectedProjection(PSC.select("$$x$$ || 'C:\\' -- note"), q -> q.from("t"));
            assertRejectedProjection(PSC.select("\"a\\\"\" -- note"), q -> q.from("t"));
            assertRejectedProjection(PSC.select("$$x$$ || E'\\' -- note"), q -> q.from("t"));
        }

        @Test
        void testDollarQuotedPlainEscapeStringCommentDetectionAndBlockCommentScan() {
            // $$'$$ hides the apostrophe from dollar-quote readings while E'\' closes under plain-E, exposing -- note.
            assertRejectedProjection(PSC.select("$$'$$ || E'\\' -- note"), q -> q.from("t"));
            assertRejectedProjection(dialect("H2").select("$$'$$ || E'\\' -- note"), q -> q.from("t"));

            // With -- safely inside the dollar quote and no comment after E'\', the same path returns false and accepts.
            assertSql("SELECT $$'--'$$ || E'\\' FROM t", List.of(), PSC.select("$$'--'$$ || E'\\'").from("t").build());
            assertSql("SELECT $$'--'$$ || E'\\' FROM t", List.of(), dialect("H2").select("$$'--'$$ || E'\\'").from("t").build());

            // Non-MySQL vs MySQL '#' handling inside leavesBlockCommentOpen.
            assertSql("SELECT id FROM t WHERE a = 'x'", List.of(), dialect("Oracle").select("id").from("t").where("a = 'x' # /* c */").build());
            assertSql("SELECT id FROM t WHERE a = #{x}", List.of(), dialect("MySQL").select("id").from("t").where("a = #{x} /* c */").build());

            // SQL Server temp-identifier boundary checks (short/trailing '#' and non-identifier char after '#').
            final SqlBuilder sqlServer = dialect("SQL Server").select("id").from("t");
            try {
                assertThrows(IllegalArgumentException.class, () -> sqlServer.where("#a + # + #+ = 1"));
            } finally {
                sqlServer.releaseResources();
            }
        }
    }

    @Nested
    class LexicalReadingPlans {
        @Test
        void testFiniteLexicalPlansKeepReadingOrderAndAllFailClosedVariants() throws Exception {
            final SqlBuilder owner = PSC.select("id").from("t");
            final SqlBuilder postgres = dialect("PostgreSQL").select("id").from("t");
            final SqlBuilder mysql = dialect("MySQL").select("id").from("t");
            try {
                final String allFlags = "##t 'C:\\x' $$v$$ \"q\\\"z\"\r x";
                final Object[] base = readings(owner, allFlags, true, true);
                assertArrayEquals(new int[] { 2, 0, 18, 7, 5, 23 }, flags(base));
                assertSame(base, readings(owner, "##other 'D:\\' $$other$$", true, true));
                final Method failClosed = method("withFailClosedVariants", base.getClass(), String.class);
                // Paths and escaped backslashes cannot change where a quoted token ends.
                assertArrayEquals(new int[] { 2, 0, 18 }, flags(readings(owner, "##other 'D:\\y' $$other$$", true, true)));
                assertArrayEquals(new int[] { 2 }, flags(readings(owner, "'C:\\\\' + \"x\"", true, true)));
                assertSame(base, failClosed.invoke(null, base, "\"C:\\x\""));
                final Object[] expanded = (Object[]) failClosed.invoke(null, base, allFlags);
                assertArrayEquals(new int[] { 2, 0, 18, 7, 3, 5, 1, 23, 19, 10, 8, 26, 15, 11, 13, 9, 31, 27 }, flags(expanded));
                assertArrayEquals(new int[] { 10, 8, 26, 15, 13, 31 },
                        flags((Object[]) method("withLineFeedOnlyLineComments", base.getClass()).invoke(null, (Object) base)));
                assertArrayEquals(new int[] { 2, 18 }, flags(readings(postgres, allFlags, false, true)));
                assertArrayEquals(new int[] { 2, 18, 3, 19 }, flags(readings(postgres, allFlags, true, true)));
                final Object[] mysqlBase = readings(mysql, allFlags, true, true);
                assertArrayEquals(new int[] { 5 }, flags(mysqlBase));
                assertArrayEquals(new int[] { 5, 1, 13, 9 }, flags((Object[]) failClosed.invoke(null, mysqlBase, allFlags)));
                final Object[] trailing = (Object[]) method("trailingLineCommentReadings", String.class, boolean.class).invoke(null, allFlags, false);
                assertArrayEquals(new int[] { 0, 2, 5, 1, 7, 3, 8, 10, 13, 9, 15, 11 }, flags(trailing));
                assertArrayEquals(new int[] { 2, 0, 18, 7, 5, 23 }, flags(base));
            } finally {
                owner.build();
                postgres.build();
                mysql.build();
            }
        }

        @Test
        void testLexicalHelpersWidenPlansWithoutChangingThem() throws Exception {
            final SqlBuilder owner = PSC.select("id").from("t");
            try {
                final Object[] base = readings(owner, "##t 'C:\\' $$v$$", true, true);
                final Object[] original = base.clone();
                final Method lfOnly = method("withLineFeedOnlyLineComments", base.getClass());
                final Method failClosed = method("withFailClosedVariants", base.getClass(), String.class);
                final String ansi = "\"C:\\\"";

                assertArrayEquals(new int[] { 10, 8, 26, 15, 13, 31 }, flags((Object[]) lfOnly.invoke(null, (Object) base)));
                assertArrayEquals(new int[] { 2, 0, 18, 7, 3, 5, 1, 23, 19 }, flags((Object[]) failClosed.invoke(null, base, ansi)));
                assertArrayEquals(new int[] { 2, 0, 18, 7, 5, 23, 10, 8, 26, 15, 13, 31 }, flags((Object[]) failClosed.invoke(null, base, "\r")));
                assertArrayEquals(new int[] { 2, 0, 18, 7, 3, 5, 1, 23, 19, 10, 8, 26, 15, 11, 13, 9, 31, 27 },
                        flags((Object[]) failClosed.invoke(null, base, ansi + '\r')));

                final Object[] empty = Arrays.copyOf(base, 0);
                assertEquals(0, ((Object[]) lfOnly.invoke(null, (Object) empty)).length);
                assertSame(empty, failClosed.invoke(null, empty, "plain"));
                for (final String sql : List.of(ansi, "\r", ansi + '\r')) {
                    assertEquals(0, ((Object[]) failClosed.invoke(null, empty, sql)).length);
                }
                assertArrayEquals(original, base);
            } finally {
                owner.build();
            }
        }

        @Test
        void testLexicalHelpersPreserveComposedPlanOrder() throws Exception {
            final SqlBuilder owner = dialect("MySQL").select("id").from("t");
            try {
                final Object[] base = readings(owner, "t", true, true);
                final Method lfOnly = method("withLineFeedOnlyLineComments", base.getClass());
                final Method failClosed = method("withFailClosedVariants", base.getClass(), String.class);
                final String ansi = "\"C:\\\"";
                final Object[] lf = (Object[]) lfOnly.invoke(null, (Object) base);
                final Object[] expanded = (Object[]) failClosed.invoke(null, base, ansi + '\r');
                final Object[] lfSnapshot = lf.clone();
                final Object[] expandedSnapshot = expanded.clone();

                assertArrayEquals(new int[] { 13 }, flags((Object[]) lfOnly.invoke(null, (Object) lf)));
                assertArrayEquals(new int[] { 13, 9, 13, 9 }, flags((Object[]) failClosed.invoke(null, lf, ansi + '\r')));
                assertArrayEquals(new int[] { 13, 9, 13, 9 }, flags((Object[]) lfOnly.invoke(null, (Object) expanded)));
                assertArrayEquals(new int[] { 5, 1, 1, 13, 9, 9 }, flags((Object[]) failClosed.invoke(null, expanded, ansi)));
                assertArrayEquals(new int[] { 5, 1, 13, 9, 13, 9, 13, 9 }, flags((Object[]) failClosed.invoke(null, expanded, "\r")));
                // Existing LF-only and ANSI variants are retained, including duplicates, when widening a derived plan again.
                assertArrayEquals(new int[] { 5, 1, 1, 13, 9, 9, 13, 9, 9, 13, 9, 9 }, flags((Object[]) failClosed.invoke(null, expanded, ansi + '\r')));

                assertArrayEquals(new int[] { 5 }, flags(base));
                assertArrayEquals(lfSnapshot, lf);
                assertArrayEquals(expandedSnapshot, expanded);
            } finally {
                owner.build();
            }
        }
    }

    private static Dsl dialect(final String product) {
        return dialect(PSC, product);
    }

    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static Object[] readings(final SqlBuilder owner, final String sql, final boolean explicitBackslash, final boolean defaultHash) throws Exception {
        return (Object[]) method("lexicalReadings", String.class, boolean.class, boolean.class).invoke(owner, sql, explicitBackslash, defaultHash);
    }

    private static int[] flags(final Object[] readings) throws Exception {
        final int[] result = new int[readings.length];
        final String[] accessors = { "backslashEscapes", "hashPairTokens", "doubleQuotedBackslashEscapes", "lineFeedOnlyLineComments", "dollarQuotes" };
        for (int i = 0; i < readings.length; i++) {
            for (int bit = 0; bit < accessors.length; bit++) {
                final Method accessor = readings[i].getClass().getDeclaredMethod(accessors[bit]);
                accessor.setAccessible(true);
                if ((boolean) accessor.invoke(readings[i])) {
                    result[i] |= 1 << bit;
                }
            }
        }
        return result;
    }

    private static Method method(final String name, final Class<?>... types) throws Exception {
        final Method method = AbstractQueryBuilder.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method;
    }
}
