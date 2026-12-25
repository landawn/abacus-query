package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.query.condition.Exists;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.entity.Account;

class QueryBuilderTableReferenceTest {

    @Nested
    class InsertSelectTargets {
        @Test
        void testInsertSelectKeepsSubscriptCommasOutOfTheTargetColumnList() {
            for (final Dsl dsl : List.of(PSC, dialect(PSC, "PostgreSQL"))) {
                for (final String expression : List.of("arr['] ,  b']", "arr[1] ['] ,  b']", "arr[:\u2160, '] , b']")) {
                    final String projection = expression + " AS outputAlias, firstName AS name";
                    assertEquals("INSERT INTO archive (" + expression + ", first_name) SELECT " + expression + " AS outputAlias, first_name AS name FROM t",
                            dsl.select(projection).into("archive").from("t").build().query(), expression);
                }
                // The same marker-led group without a column is one expression. Its explicit alias supplies the destination.
                assertSql("INSERT INTO archive (output_alias, first_name) SELECT [:\u2160, '] , b'] AS outputAlias, first_name AS name FROM t", List.of(),
                        dsl.select("[:\u2160, '] , b'] AS outputAlias, firstName AS name").into("archive").from("t").build());
            }
        }
    }

    @Nested
    class FromAndColumnLists {
        @Test
        void testLeadingCommentsCanHideTheEntireTableReference() {
            final Dsl mysql = dialect(PSC, "MySQL");
            final Dsl h2 = dialect(PSC, "H2");
            final SqlBuilder select = mysql.select("*");
            assertThrows(IllegalArgumentException.class, () -> select.from("/* old */ #hidden\rt"));
            assertThrows(IllegalArgumentException.class, () -> h2.update("// old"));
            assertThrows(IllegalArgumentException.class, () -> mysql.deleteFrom("#old"));
            assertEquals("SELECT * FROM # old\nt", select.from("# old\nt").build().query());
            assertEquals("SELECT * FROM #temp", dialect(PSC, "SQL Server").select("*").from("#temp").build().query());
            assertEquals("SELECT * FROM /* source */ \"--\"", PSC.select("*").from("/* source */ \"--\"").build().query());
            assertEquals("SELECT * FROM /* old */ t -- note\n", PSC.select("*").from("/* old */ t -- note").build().query());

            final String nested = "/* outer /* inner */ still hidden */";
            for (final String product : List.of("PostgreSQL", "SQL Server", "H2", "DB2")) {
                final SqlBuilder query = dialect(PSC, product).select("id");
                assertThrows(IllegalArgumentException.class, () -> query.from(nested), product);
                assertSql("SELECT id FROM " + nested + " t", List.of(), query.from(nested + " t").build());
            }
        }

        @Test
        void testDerivedColumnListKeepsThePrimaryAliasForMappedProperties() {
            for (final String alias : List.of("d(id)", "AS d (id)", "/* source */ d /* cols */ (id)")) {
                final SqlBuilder parent = PSC.select(AbstractQueryBuilderTest.ExcludedChildParent.class);
                final SqlBuilder child = PSC.select("userId").from("users").where(Filters.eq("status", 1));
                assertSql(
                        "SELECT d.id AS \"id\" FROM (SELECT user_id AS \"userId\" FROM users WHERE status = ?) " + alias
                                + " JOIN orders o ON o.user_id = d.id WHERE d.id = ?",
                        List.of(1, 42), parent.from(child, alias + " JOIN orders o ON o.user_id = d.id").where(Filters.eq("id", 42)).build());
            }

            for (final String alias : List.of("d(id)", "AS d (id)", "d (id, \"a, b\") /* columns */")) {
                final String from = "(SELECT user_id, name FROM users) " + alias + " JOIN orders o ON o.user_id = d.id";
                assertSql("SELECT d.id AS \"id\" FROM " + from + " WHERE d.id = ?", List.of(42),
                        PSC.select("id").from(from, Account.class).where(Filters.eq("id", 42)).build());
            }
        }

        @Test
        void testDerivedTableAliasStartsAfterTheClosingParenthesis() {
            for (final String source : List.of("(SELECT id FROM t)d", "(SELECT id FROM t)d(id)", "/* table */ (SELECT id FROM t) d(id)",
                    "LATERAL (SELECT id FROM t) AS d(id)", "LATERAL (SELECT id FROM t) d (id)")) {
                final String from = source + " JOIN u ON d.id = u.id";
                assertSql("SELECT d.id AS \"id\" FROM " + from + " WHERE d.id = ?", List.of(7),
                        PSC.select("id").from(from, Account.class).where(Filters.eq("id", 7)).build());
            }

            assertSql("SELECT id AS \"id\" FROM unnest (items) WHERE id = ?", List.of(7),
                    PSC.select("id").from("unnest (items)", Account.class).where(Filters.eq("id", 7)).build());
        }

        @Test
        void testMixedDollarQuotesCannotHideAnH2CommentAfterATable() {
            // H2 treats $ as a parameter and name$ as its label. Only $$ opens a string there.
            final String from = "(SELECT 1 AS id, 1 + $name$, $$'$$ AS x) -- note '$name$";
            for (final Dsl dsl : List.of(PSC, dialect(PSC, "H2"))) {
                assertSql("SELECT id FROM " + from + "\n WHERE id = 42", List.of(), dsl.select("id").from(from).where("id = 42").build());
                final Selection mapped = Selection.builder(MixedDollarTable.class).tableAlias("t").build();
                assertThrows(IllegalArgumentException.class, () -> dsl.selectFrom(List.of(mapped)));
                assertThrows(IllegalArgumentException.class, () -> dsl.select("id").from(MixedDollarTable.class, "t"));
            }
        }

        @Test
        void testDoubledBracketCanExposeALineCommentUnderTheSqliteReading() {
            // This is a lexical boundary check. SQLite closes the identifier at the first ']'.
            final String fragment = "t.[a']] -- note ']";
            assertEquals(fragment + "\n", QueryUtil.terminateLineComment(fragment));
            assertEquals(fragment + "\n", QueryUtil.terminateLineComment(fragment + "\n"));
            for (final Dsl dsl : List.of(PSC, dialect(PSC, "SQLite"))) {
                assertSql("SELECT id FROM t WHERE " + fragment + "\n ORDER BY id", List.of(), dsl.select("id").from("t").where(fragment).orderBy("id").build());
            }
            assertSql("SELECT id FROM t WHERE " + fragment + " ORDER BY id", List.of(),
                    dialect(PSC, "SQL Server").select("id").from("t").where(fragment).orderBy("id").build());
            assertEquals("t.[a]]b]", QueryUtil.terminateLineComment("t.[a]]b]"));
            assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from(AmbiguousBracketTable.class, "t"));
            assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(List.of(Selection.builder(AmbiguousBracketTable.class).tableAlias("t").build())));
        }

        @Test
        void testWithOrdinalityIsNotATableAlias() {
            final Dsl h2 = dialect(PSC, "H2");
            for (final String suffix : List.of("WITH ORDINALITY", "with /* row number */ ordinality")) {
                final String source = "UNNEST(ARRAY[1, 2]) " + suffix;
                assertSql("SELECT c1 AS \"c1\" FROM " + source + " WHERE c1 = ?", List.of(2),
                        h2.select("c1").from(source, NumberRow.class).where(Filters.eq("c1", 2)).build());
                assertSql("SELECT d.id AS \"id\" FROM " + source + " d(id, row_id) WHERE d.id = ?", List.of(2),
                        h2.select("id").from(source + " d(id, row_id)", Account.class).where(Filters.eq("id", 2)).build());
            }
            assertSql("SELECT ordinality.id AS \"id\" FROM people ordinality", List.of(), h2.select("id").from("people ordinality", Account.class).build());
        }

        @Test
        void testGeneratedFromChecksLineBreaksBeforeChoosingTheEntityAlias() {
            for (final boolean includeChildren : List.of(false, true)) {
                for (final String alias : List.of("\r", " \n\t", "\r\n", "a\n")) {
                    assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(Account.class, alias, includeChildren).build());
                }
            }

            final var expected = PSC.selectFrom(Account.class, true).build();
            assertSql(expected.query(), expected.parameters(), PSC.selectFrom(Account.class, " \t\u00a0 ", true).build());
        }

        @Test
        void testBracketIdentifiersKeepAliasesOutsideQuotedNames() {
            final Dsl sqlServer = dialect(PSC, "SQL Server");
            for (final Dsl dsl : List.of(PSC, sqlServer)) {
                for (final String name : List.of("[a]]  as  b]", "[:$x]]  as  b]", "[?x]]  as  b]", "t.[?]]  as  b]", "t. [:\u2160]]  as  b]")) {
                    assertEquals("SELECT " + name + " AS outputName FROM t", dsl.select(name + " AS outputName").from("t").build().query(), name);
                }
            }

            // With an explicit bracket-identifier dialect even a marker-like prefix belongs to the name.
            for (final Dsl dsl : List.of(sqlServer, dialect(PSC, "SQLite"))) {
                for (final String name : List.of("[:x'  as  b]", "[? '  as  b]")) {
                    assertEquals("SELECT " + name + " AS outputName FROM t", dsl.select(name + " AS outputName").from("t").build().query(), name);
                }
            }
        }

        @Test
        void testCommentOnlyTablesAndAliasesAreRejectedBeforeConsumingTheQuery() {
            final SqlBuilder select = PSC.select("id");
            final SqlBuilder child = PSC.select("id").from("people").where(Filters.eq("active", 1));
            final SqlBuilder insert = NSC.insert("id");

            for (final String comment : List.of("-- old", " /* old */ ", "-- old\n/* table */")) {
                assertThrows(IllegalArgumentException.class, () -> select.from(comment));
                assertThrows(IllegalArgumentException.class, () -> select.from(List.of("users", comment)));
                assertThrows(IllegalArgumentException.class, () -> select.from(child, comment));
                assertThrows(IllegalArgumentException.class, () -> insert.into(comment));
                assertThrows(IllegalArgumentException.class, () -> PSC.deleteFrom(comment));
                assertThrows(IllegalArgumentException.class, () -> PSC.update(comment, Account.class));
            }

            assertSql("SELECT id FROM (SELECT id FROM people WHERE active = ?) p", List.of(1), select.from(child, "p").build());
            assertSql("INSERT INTO archive (id) VALUES (:id)", List.of(), insert.into("archive").build());
        }

        @Test
        void testColumnListInferenceLeavesFunctionsHintsAndIncompleteListsUnqualified() {
            for (final String source : List.of("LATERAL unnest (items)", "schema . unnest(items)", "people WITH (NOLOCK)", "people USE INDEX (by_id)",
                    "people PARTITION (p0)", "people TABLESAMPLE SYSTEM (10)", "people SAMPLE (5)", "(SELECT id FROM people) p(id,)")) {
                assertSql("SELECT id AS \"id\" FROM " + source, List.of(), PSC.select("id").from(source, Account.class).build());
            }
        }

        @Test
        void testPostgresRecordColumnsKeepTheirFunctionAlias() {
            for (final Dsl dsl : List.of(PSC, dialect(PSC, "PostgreSQL"))) {
                for (final String declarations : List.of("id integer, label text", "id /* type */ bigint, amount numeric(10, 2), names text[]",
                        "id int, \"item)\" varchar(10) /* ) */")) {
                    final String from = "jsonb_to_record('{\"id\":2}') AS p(" + declarations + ") JOIN orders o ON p.id = o.user_id";
                    assertSql("SELECT p.id AS \"id\" FROM " + from + " WHERE p.id = ?", List.of(2),
                            dsl.select("id").from(from, Account.class).where(Filters.eq("id", 2)).build());
                }
            }
        }

        @Test
        void testColumnListOnAnOrdinaryTableKeepsItsAliasAfterAJoin() {
            for (final Dsl dsl : List.of(PSC, dialect(PSC, "H2"), dialect(PSC, "HSQL Database Engine"), dialect(PSC, "PostgreSQL"))) {
                for (final String source : List.of("people AS p(id, reg)", "people p (id, reg)", "people /* label */ p(id, reg)",
                        "\"app\" . people p(id, \"other, column\") /* names */")) {
                    final String from = source + " JOIN people o ON p.id = o.id";
                    assertSql("SELECT p.id AS \"id\" FROM " + from + " WHERE p.id = ?", List.of(2),
                            dsl.select("id").from(from, Account.class).where(Filters.eq("id", 2)).build());
                }
                assertSql("SELECT \"p\".id AS \"id\" FROM people AS \"p\" (id, reg)", List.of(),
                        dsl.select("id").from("people AS \"p\" (id, reg)", Account.class).build());
            }
        }

        @Test
        void testDollarQuotedPunctuationDoesNotChangeThePrimaryTableOrCloseAJoin() {
            for (final String product : List.of("H2", "PostgreSQL")) {
                final Dsl dsl = dialect(PSC, product);
                final String tag = product.equals("H2") ? "$$" : "$note$";
                for (final String punctuation : List.of(") , x", ") JOIN fake", ") ON fake", ") USING (id)")) {
                    final String derived = "(SELECT id, " + tag + "abc" + punctuation + tag + " AS label FROM people) p";
                    final String from = derived + " JOIN orders o ON p.id = o.user_id";
                    assertSql("SELECT p.id AS \"id\" FROM " + from + " WHERE p.id = ?", List.of(1),
                            dsl.select("id").from(from, Account.class).where(Filters.eq("id", 1)).build());
                    assertSql("SELECT o.user_id AS \"o.userId\" FROM orders o JOIN " + derived + " ON p.id = o.user_id", List.of(),
                            dsl.select("o.userId").from("orders o").join(derived).on("p.id = o.user_id").build());
                    assertSql("SELECT * FROM orders CROSS JOIN " + derived, List.of(), dsl.select("*").from("orders").crossJoin(derived).build());

                    final SqlBuilder missing = dsl.select("*").from("orders").join(derived);
                    assertThrows(IllegalStateException.class, missing::build);
                }
            }
        }
    }

    @Nested
    class UnicodeAliases {
        @Test
        void testUnicodeTableAliasKeepsCommentsWithinItsEscapeClause() {
            for (final String product : List.of("H2", "PostgreSQL")) {
                final Dsl dsl = dialect(PSC, product);
                final String lineComment = product.equals("H2") ? "// label\n" : "-- label\n";
                for (final String alias : List.of("U&\"p!0072\" /* label */ UESCAPE /* value */ '!'", "U&\"p!0072\"" + lineComment + "UESCAPE-- value\n'!'")) {
                    for (final String declaration : List.of(alias, "AS " + alias)) {
                        final String from = "people " + declaration + " JOIN orders o ON " + alias + ".id = o.user_id";
                        assertSql("SELECT " + alias + ".id AS \"id\" FROM " + from + " WHERE " + alias + ".id = ?", List.of(1),
                                dsl.select("id").from(from, Account.class).where(Filters.eq("id", 1)).build());
                        assertSql("SELECT " + alias + ".id AS \"id\" FROM (SELECT id FROM people) " + declaration + "(id)", List.of(),
                                dsl.select(AbstractQueryBuilderTest.ExcludedChildParent.class)
                                        .from(dsl.select("id").from("people"), declaration + "(id)")
                                        .build());
                        // The entity alias overload accepts one identifier and disallows comments.
                        assertThrows(IllegalArgumentException.class, () -> dsl.select("id").from(Account.class, declaration));
                    }
                }
            }
        }

        @Test
        void testUnicodeQuotedAliasIncludesItsEscapeClause() {
            for (final Dsl dsl : List.of(PSC, dialect(PSC, "H2"), dialect(PSC, "PostgreSQL"))) {
                for (final String alias : List.of("U&\"pr\"", "U&\"p!0072\" UESCAPE '!'", "u&\"p!0072\" uescape'!'", "U&\"p\\0072\"")) {
                    for (final String declaration : List.of(alias, "AS " + alias)) {
                        final String from = "people " + declaration + " JOIN orders o ON " + alias + ".id = o.user_id";
                        assertSql("SELECT " + alias + ".id AS \"id\" FROM " + from + " WHERE " + alias + ".id = ?", List.of(1),
                                dsl.select("id").from(from, Account.class).where(Filters.eq("id", 1)).build());
                        assertSql("SELECT " + alias + ".id AS \"id\" FROM account " + declaration, List.of(),
                                dsl.select("id").from(Account.class, declaration).build());
                        assertSql("SELECT " + alias + ".id AS \"id\" FROM (SELECT id FROM people) " + declaration + "(id)", List.of(),
                                dsl.select(AbstractQueryBuilderTest.ExcludedChildParent.class)
                                        .from(dsl.select("id").from("people"), declaration + "(id)")
                                        .build());
                    }
                }
            }
        }

        @Test
        void testInvalidUnicodeAliasLeavesBothBuildersAvailable() {
            final SqlBuilder child = PSC.select("id").from("people");
            final SqlBuilder parent = PSC.select(AbstractQueryBuilderTest.ExcludedChildParent.class);
            for (final String malformed : List.of("U&\"\"", "U&\"unclosed", "U&\"name\" UESCAPE '+'", "U&\"name\" UESCAPE 'ab'",
                    "U&\"name\" /* label */ UESCAPE /* value */ 'ab'")) {
                assertThrows(IllegalArgumentException.class, () -> parent.from(child, "AS " + malformed), malformed);
                assertThrows(IllegalArgumentException.class, () -> parent.from(Account.class, malformed), malformed);
            }

            assertSql("SELECT U&\"p\"\"r\".id AS \"id\" FROM (SELECT id FROM people) AS U&\"p\"\"r\"", List.of(),
                    parent.from(child, "AS U&\"p\"\"r\"").build());
        }

        @Test
        void testSubscriptAliasesRespectUnicodeAndChainedGroups() {
            for (final String expression : List.of("\uD835\uDC00[']  as  b']", "e\u0301q[']  as  b']", "[:\u2160, ']  as  b']", "[?, ']  as  b']",
                    "matrix[1][']  as  b']", "matrix[1] [2] [']  as  b']")) {
                final String projection = expression + " AS outputName";
                final String select = "SELECT " + projection + " FROM t";
                assertEquals(select, PSC.select(projection).from("t").build().query(), expression);
                assertEquals(select, dialect(PSC, "PostgreSQL").select(projection).from("t").build().query(), expression);
                final SubQuery child = new SubQuery("t", projection, null);
                assertEquals("SELECT x FROM u WHERE EXISTS (" + select + ")", PSC.select("x").from("u").where(new Exists(child)).build().query(), expression);
            }
        }

        @Test
        void testUnicodeEscapeLiteralCanTouchJoin() {
            final String alias = "U&\"p!0072\" UESCAPE '!'";
            for (final Dsl dsl : List.of(PSC, dialect(PSC, "PostgreSQL"), dialect(PSC, "H2"))) {
                for (final String join : List.of("JOIN", "LEFT JOIN")) {
                    final String tail = alias + join + " orders o ON " + alias + ".id = o.user_id";
                    assertSql("SELECT " + alias + ".id AS \"id\" FROM account " + tail, List.of(),
                            dsl.select("id").from("account " + tail, Account.class).build());
                    assertSql("SELECT " + alias + ".id AS \"id\" FROM (SELECT id FROM account) " + tail, List.of(),
                            dsl.select(AbstractQueryBuilderTest.ExcludedChildParent.class).from(dsl.select("id").from("account"), tail).build());
                }
            }
        }
    }

    @Nested
    class JoinsAndBindingNames {
        @Test
        void testNestedCommentsCannotSupplyAJoinConnector() {
            final String table = "u /* outside /* inside */ ON ignored */";
            for (final String product : List.of("PostgreSQL", "SQL Server", "H2", "DB2")) {
                final SqlBuilder query = dialect(PSC, product).select("*").from("t").join(table);
                assertThrows(IllegalStateException.class, query::build);
                assertSql("SELECT * FROM t JOIN " + table + " ON t.id = u.id", List.of(), query.on("t.id = u.id").build());
            }
        }

        @Test
        void testQuotedAliasCanTouchAJoinKeyword() {
            for (final String alias : List.of("\"acct\"", "[a]]b]", "`a`", "\"a JOIN b\"")) {
                for (final String join : List.of("JOIN", "LEFT JOIN", "INNER JOIN")) {
                    final String from = "account " + alias + join + " people p ON " + alias + ".id = p.id";
                    assertSql("SELECT " + alias + ".first_name AS \"firstName\" FROM " + from + " WHERE " + alias + ".id = ?", List.of(7),
                            PSC.select("firstName").from(from, Account.class).where(Filters.eq("id", 7)).build());
                }
            }
        }

        @Test
        void testRenamesFollowDialectLineEndings() {
            for (final Dsl base : List.of(NSC, Dsl.MSC)) {
                final String token = base == NSC ? ":id" : "#{id}";
                for (final String product : List.of("MySQL", "MariaDB", "SQLite")) {
                    final Dsl dsl = dialect(base, product);
                    assertChildBinding(dsl, "u -- note\r keep " + token, "\n");
                }
            }
        }

        @Test
        void testMysqlSubtractionDoesNotHideAChildParameter() {
            for (final Dsl base : List.of(NSC, Dsl.MSC)) {
                assertChildBinding(dialect(base, "MySQL"), "u JOIN v ON u.n--1 = v.n", "");
            }
        }
    }

    private static Dsl dialect(final Dsl base, final String product) {
        return Dsl.forDialect(base.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(product)).build());
    }

    private static void assertChildBinding(final Dsl dsl, final String table, final String lineEnd) {
        final boolean named = dsl.sqlDialect().sqlPolicy() == SqlDialect.SqlPolicy.NAMED_SQL;
        final String first = named ? ":id" : "#{id}";
        final String second = named ? ":id_2" : "#{id_2}";
        final SqlBuilder child = dsl.select("id").from(table).where(Filters.eq("id", 2));
        assertSql("SELECT id FROM t WHERE id = " + first + " UNION SELECT id FROM " + table + lineEnd + " WHERE id = " + second, List.of(1, 2),
                dsl.select("id").from("t").where(Filters.eq("id", 1)).union(child).build());
    }

    @Table(name = "(SELECT 1 AS id, 1 + $name$, $$'$$ AS x) -- note '$name$")
    public static class MixedDollarTable {
        public int id;
    }

    @Table(name = "t.[a']] -- note ']")
    public static class AmbiguousBracketTable {
        public int id;
    }

    public static class NumberRow {
        public int c1;
    }
}
