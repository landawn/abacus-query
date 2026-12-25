package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.util.NamingPolicy;

class ExpressionLiteralRenderingTest {
    @Nested
    class IdentifierConversion {
        @Test
        void testQualifiedNamesWithDigitsAndUnchangedSegments() {
            final String unchanged = "db01.schema2._table_3_.column_4";
            assertEquals(unchanged, QueryUtil.convertIdentifier(unchanged, NamingPolicy.SNAKE_CASE));
            assertEquals("db01.schema2.user_id.other_column", QueryUtil.convertIdentifier("db01.schema2.userId.other__column", NamingPolicy.SNAKE_CASE));
            assertEquals("db01.\"A.2\".first_name._code_3", QueryUtil.convertIdentifier("db01.\"A.2\".firstName._code_3", NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testSnakeCaseColumnsMatchTheNamingPolicyAtWordBoundaries() {
            for (final String name : List.of("firstName", "line2Total", "firstName2", "userNameValue", "user_id", "aBcDef", "userID", "URLValue", "a_Bc",
                    "code1aName", "a__b", "lastX", "aB2c", "a2bc", "schémaNum")) {
                final String converted = NamingPolicy.SNAKE_CASE.convert(name);
                assertEquals(converted, QueryUtil.convertIdentifier(name, NamingPolicy.SNAKE_CASE), name);
                assertEquals("schema2." + converted, QueryUtil.convertIdentifier("schema2." + name, NamingPolicy.SNAKE_CASE), name);
                final StringBuilder sql = new StringBuilder("SELECT ");
                QueryUtil.appendSnakeCaseColumn(sql, name);
                assertEquals("SELECT " + converted, sql.toString(), name);
            }
        }
    }

    @Nested
    class NumericLiterals {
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
        void testStandaloneNumericLiteralsKeepTheirSpellingAcrossNamingPolicies() {
            for (final String literal : List.of("0b101", "0B101", "0o17", "0O17", "0xDEad", "0XfF", "1.23E4", "5e9", ".7E2", "0xDE_AD", "0b11_00", "0o7_7",
                    "1_000", "1_234.5e6", "1.2_3E1_0", "1.", "1_000.", "1.2e+3", "1.2e-3", "1_2.3_4e+5_6")) {
                for (final NamingPolicy policy : NamingPolicy.values()) {
                    assertEquals(literal, QueryUtil.convertPropName(literal, policy), policy + " " + literal);
                    assertEquals(literal + " = 1", Filters.eq(literal, 1).toSql(policy), policy + " " + literal);
                }
                assertEquals(literal + " = ?", Dsl.PAC.renderCondition(Filters.eq(literal, 1)).build().query());
            }
            for (final String column : List.of("0b101Flag", "0o87Code", "0xAccountName", "1E3Price", "0xA__B", "0o7_8Code", "1_E2", "12_Year", "0x", "0b", "0o",
                    "0x1_", "0b1_", "._1", "1._2", "1_.2")) {
                assertEquals(QueryUtil.convertIdentifier(column, NamingPolicy.SNAKE_CASE), QueryUtil.convertPropName(column, NamingPolicy.SNAKE_CASE), column);
            }
        }
    }

    @Nested
    class DollarQuotesAndMarkers {
        @Test
        void testAdjacentAndPostMarkerDollarQuotesPreserveUnicodeSpacesAndUnmatchedTagsDoNotSwallowLaterTokens() {
            for (final String expression : List.of("$$one$$$$two\u00a0camelCase$$", "#{a}$$two\u00a0camelCase$$", "${a}$$two\u00a0camelCase$$",
                    "#{a, b}$$two\u00a0camelCase$$")) {
                assertEquals(expression, Filters.expr(expression).toSql(NamingPolicy.SNAKE_CASE), expression);
                assertEquals(expression, Dsl.PSC.renderCondition(Filters.expr(expression)).build().query(), expression);
            }

            assertEquals("$$one$$$$two\u00a0camelCase$$ AND team_name = 1",
                    Filters.expr("$$one$$$$two\u00a0camelCase$$\u00a0AND\u00a0teamName = 1").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("$$ y $$$$ z\u00a0camelCase $$ AND team_name = 1",
                    Filters.expr("$$ y $$$$ z\u00a0camelCase $$ AND teamName\u00a0= 1").toSql(NamingPolicy.SNAKE_CASE));

            // On MySQL (where $$ and $tag$ are identifiers rather than dollar quotes), an unclosed tag must not
            // prevent Unicode-space splitting and identifier conversion on subsequent tokens.
            final Dsl mysql = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("MySQL")).build());
            assertEquals("SELECT * FROM t WHERE $$ = 1 AND team_name = 2",
                    mysql.select("*").from("t").where(Filters.expr("$$ = 1 AND teamName\u00a0= 2")).build().query());
            assertEquals("SELECT * FROM t WHERE key_name = $tag$ AND team_name = 1",
                    mysql.select("*").from("t").where(Filters.expr("keyName = $tag$ AND teamName\u00a0= 1")).build().query());
            assertEquals("SELECT * FROM t WHERE a = $t1$ AND b = $t2$ AND team_name = 1",
                    mysql.select("*").from("t").where(Filters.expr("a = $t1$ AND b = $t2$ AND teamName\u00a0= 1")).build().query());
        }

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
        void testBracedMarkersWithQuotedClosingBracesPreserveUnicodeSpacesAndGluedSuffixes() {
            for (final String marker : List.of("${map['a}\u00a0camelCase']}", "${map[\"a}\u00a0camelCase\"]}", "${map['a''}\u00a0camelCase']}")) {
                assertEquals(marker, Filters.expr(marker).toSql(NamingPolicy.SNAKE_CASE), marker);
                assertEquals(marker + " AND team_name = 1", Filters.expr(marker + "\u00a0AND\u3000teamName\u00a0= 1").toSql(NamingPolicy.SNAKE_CASE), marker);
                assertEquals(marker + " AND team_name = 1", Dsl.PSC.renderCondition(Filters.expr(marker + "\u00a0AND\u3000teamName\u00a0= 1")).build().query(),
                        marker);
            }

            // Raw SqlExpression.toSql and hasEmptySortListItem also respect quoted closing braces inside #{...} markers.
            final String myBatisMarker = "#{map['a}\u00a0camelCase']}";
            assertEquals(myBatisMarker, Filters.expr(myBatisMarker).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals(myBatisMarker + " AND team_name = 1", Filters.expr(myBatisMarker + "\u00a0AND\u3000teamName\u00a0= 1").toSql(NamingPolicy.SNAKE_CASE));
            assertFalse(QueryUtil.hasEmptySortListItem("#{map['a}, ,b']}"));
            assertTrue(QueryUtil.hasEmptySortListItem("#{map['a}, ,b']}, "));

            assertEquals("log_${map['a}.camelCase']}.created_at", Filters.expr("log_${map['a}.camelCase']}.createdAt").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("log_${map['a}\u00a0camelCase']}.created_at",
                    Filters.expr("log_${map['a}\u00a0camelCase']}.createdAt").toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("log_${map['a}\u00a0camelCase']}.created_at",
                    Dsl.PSC.renderCondition(Filters.expr("log_${map['a}\u00a0camelCase']}.createdAt")).build().query());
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
                    dialect("PostgreSQL").select("*")
                            .from("t")
                            .where(Filters.expr("x = $abc$ teamName\u3000IS\u00a0NULL $abc$ AND lastName = 1"))
                            .build()
                            .query());
        }

        @Test
        void testUnicodeGapsAfterDollarMarkersAndLiteralsAreOutsideTheToken() {
            for (final String marker : List.of("$1", "${userName}", "#{userName,\u3000jdbcType=VARCHAR}", "$$A\u00a0B$$", "$tag$X\u3000Y$tag$",
                    "$tag$X \u3000 Y$tag$")) {
                final String expression = "keyName\u00a0= " + marker + "\u00a0AND\u3000teamName = 1";
                final String expected = "key_name = " + marker + " AND team_name = 1";
                assertEquals(expected, Filters.expr(expression).toSql(NamingPolicy.SNAKE_CASE));
                assertEquals(expected, Dsl.PSC.renderCondition(Filters.expr(expression)).build().query());
            }
            for (final String literal : List.of("$$payload${text$$", "$$payload ${text$$", "$tag$payload ${text$tag$")) {
                final String expression = "keyName = " + literal + " AND teamName\u3000IS\u00a0NULL OR id = ${id}";
                assertEquals("key_name = " + literal + " AND team_name IS NULL OR id = ${id}", Filters.expr(expression).toSql(NamingPolicy.SNAKE_CASE));
            }
        }

        @Test
        void testUnicodeSpacesBeforeAndAfterMultitokenDollarQuotes() {
            for (final String literal : List.of("$$ y $$", "$tag$ y $tag$", "$$x  y\u00a0z $$", "$$payload ${text$$")) {
                final String expression = "keyName =\u00a0" + literal + "\u00a0AND\u3000teamName = 1";
                final String expected = "key_name = " + literal + " AND team_name = 1";
                assertEquals(expected, Filters.expr(expression).toSql(NamingPolicy.SNAKE_CASE));
                assertEquals(expected, Dsl.PSC.renderCondition(Filters.expr(expression)).build().query());
            }
        }
    }

    @Nested
    class CastAndSubscriptBoundaries {
        @Test
        void testCastTypeModifiersAndSubscriptsDistinguishAliasesFromIndexes() {
            assertEquals("(scores:: numeric (10, 2)[])[my_index]", QueryUtil.convertPropName("(scores:: numeric (10, 2)[])[myIndex]", NamingPolicy.SNAKE_CASE));
            assertEquals("(scores:: myType[])[my_index]", QueryUtil.convertPropName("(scores:: myType[])[myIndex]", NamingPolicy.SNAKE_CASE));
            assertEquals("(foo(bar)[])[MyAlias]", QueryUtil.convertPropName("(foo(bar)[])[MyAlias]", NamingPolicy.SNAKE_CASE));
            assertEquals("\"Column\"x + first_name", QueryUtil.convertPropName("\"Column\"x + firstName", NamingPolicy.SNAKE_CASE));
        }

        @Test
        void testMisalignedDollarQuotedSubscriptIsCopiedVerbatim() {
            final String source = "items[$$a'b$$]";
            final StringBuilder rendered = new StringBuilder();
            // If custom tokens cannot be located, converting only a guessed prefix could corrupt the literal.
            final int start = QueryUtil.appendRawExpression(rendered, source, List.of("other[$$a'b$$]"), SqlParser.tokenizer(), false, word -> "converted",
                    word -> "converted");
            assertEquals(0, start);
            assertEquals(source, rendered.toString());
        }
    }

    private static Dsl dialect(final String name) {
        return Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(name)).build());
    }
}
