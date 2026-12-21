package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.SqlDialect.ProductInfo;

public class SqlDialectTest extends TestBase {

    @Nested
    class Validation {
        @Test
        void testDefaultNamedParameterHandlerRetainsStringBuilderNullSemantics() {
            assertThrows(NullPointerException.class, () -> SqlDialect.DEFAULT_NAMED_PARAMETER_HANDLER.accept(null, "id"));
            assertThrows(NullPointerException.class, () -> SqlDialect.DEFAULT_NAMED_PARAMETER_HANDLER.accept(null, null));

            final StringBuilder sql = new StringBuilder();
            SqlDialect.DEFAULT_NAMED_PARAMETER_HANDLER.accept(sql, null);
            assertEquals(":null", sql.toString());
            SqlDialect.DEFAULT_NAMED_PARAMETER_HANDLER.accept(sql, "id");
            assertEquals(":null:id", sql.toString());
        }

        @Test
        void testNullableEnumLookupsPreserveTheStandardValueOfContract() {

            // Compiler-generated valueOf methods retain Enum's required NullPointerException contract.
            assertThrows(NullPointerException.class, () -> SqlDialect.SqlPolicy.valueOf(null));
            assertThrows(NullPointerException.class, () -> SqlDialect.IdentifierQuote.valueOf(null));
        }

        @Test
        void testProductInfoRejectsControlAndUnicodeSpaceNamesAndHandlesUnicodeSpaceVersions() {
            for (final String badName : new String[] { "\0", "\u007F", "\u00A0", "\u2007", "\u202F" }) {
                assertThrows(IllegalArgumentException.class, () -> ProductInfo.of(badName), badName);
                assertThrows(IllegalArgumentException.class, () -> new ProductInfo(badName, "1.0"), badName);
            }

            final ProductInfo nbspPadded = ProductInfo.of("PostgreSQL", "\u00A016.2\u00A0");
            assertEquals("\u00A016.2\u00A0", nbspPadded.version());
            assertTrue(nbspPadded.isVersionAtLeast("\u00A016.0"));
            assertTrue(nbspPadded.isVersionAtMost("16.2\u00A0"));
        }

        @Test
        void testProductInfoValidatesEverySegmentBeforeComparingVersions() {
            final ProductInfo valid = ProductInfo.of("PostgreSQL", "16." + Long.MAX_VALUE);
            assertTrue(valid.isVersionAtLeast("16.9223372036854775806"));
            assertTrue(valid.isVersionAtMost("16.9223372036854775807.0-final"));
            for (final String invalid : new String[] { "1.9223372036854775808", "17.9223372036854775808", "1.2.", "17.4..2", "\uFF11.0", "1.\u0660" }) {
                assertFalse(valid.isVersionAtLeast(invalid));
                assertFalse(valid.isVersionAtMost(invalid));
                assertFalse(ProductInfo.of("Other", invalid).isVersionAtLeast("16"));
                assertFalse(ProductInfo.of("Other", invalid).isVersionAtMost("16"));
            }
        }

        @Test
        void testProductInfoVersionComparisonAndEdgeCases() {
            final ProductInfo mysql8032 = ProductInfo.of("MySQL", "8.0.32");
            assertTrue(mysql8032.isVersionAtLeast("8"));
            assertTrue(mysql8032.isVersionAtLeast("8.0"));
            assertTrue(mysql8032.isVersionAtLeast("8.0.32"));
            assertTrue(mysql8032.isVersionAtLeast("8.0.32.0"));
            assertFalse(mysql8032.isVersionAtLeast("8.0.33"));
            assertFalse(mysql8032.isVersionAtLeast("8.1"));

            assertTrue(mysql8032.isVersionAtMost("8.0.32"));
            assertTrue(mysql8032.isVersionAtMost("8.0.32.0"));
            assertTrue(mysql8032.isVersionAtMost("8.1"));
            assertFalse(mysql8032.isVersionAtMost("8.0"));
            assertFalse(mysql8032.isVersionAtMost("8.0.31"));

            // Trailing suffixes (including suffixes that themselves contain dots) stop numeric parsing cleanly.
            final ProductInfo oracle19c = ProductInfo.of("Oracle", "19c");
            assertTrue(oracle19c.isVersionAtLeast("19"));
            assertTrue(oracle19c.isVersionAtMost("19.0"));
            assertFalse(oracle19c.isVersionAtLeast("20"));

            final ProductInfo beta = ProductInfo.of("PostgreSQL", " 15.4.1-beta.2 ");
            assertTrue(beta.isVersionAtLeast("15.4.1"));
            assertTrue(beta.isVersionAtMost("15.4.1"));
            assertFalse(beta.isVersionAtLeast("15.4.2"));

            // Empty/unparseable receiver version short-circuits to false.
            for (final String bad : new String[] { null, "", "   ", "\0", "v8.0", "8.", "8..", "8..0", ".8", "8.0.", "19.c", "99999999999999999999999.0" }) {
                final ProductInfo unparseable = ProductInfo.of("MySQL", bad);
                assertFalse(unparseable.isVersionAtLeast("8.0"), String.valueOf(bad));
                assertFalse(unparseable.isVersionAtMost("8.0"), String.valueOf(bad));
                assertFalse(mysql8032.isVersionAtLeast(bad), String.valueOf(bad));
                assertFalse(mysql8032.isVersionAtMost(bad), String.valueOf(bad));
            }
        }

        @Test
        void testProductInfoTokenBoundariesAndAsciiMatchingAndDialectValidation() {
            // Token boundaries prevent substring false positives in isH2() and isDB2().
            assertTrue(ProductInfo.of("H2").isH2());
            assertTrue(ProductInfo.of("H2 Database").isH2());
            assertFalse(ProductInfo.of("PostgreSQL 16 (patch2)").isH2());
            assertFalse(ProductInfo.of("branch2").isH2());
            assertFalse(ProductInfo.of("oauth2").isH2());

            assertTrue(ProductInfo.of("DB2").isDB2());
            assertTrue(ProductInfo.of("IBM DB2").isDB2());
            assertTrue(ProductInfo.of("DB2/LINUXX8664").isDB2());
            assertFalse(ProductInfo.of("MariaDB2").isDB2());
            assertFalse(ProductInfo.of("DuckDB2").isDB2());
            assertFalse(ProductInfo.of("MySQLdb2").isDB2());

            // ASCII-only matching avoids Turkish/Unicode case-folding false positives.
            assertFalse(ProductInfo.of("my\u017Fql").isMySQL());
            assertFalse(ProductInfo.of("sql \u017Ferver").isSQLServer());
            assertFalse(ProductInfo.of("mar\u0131adb").isMariaDB());

            // KEBAB_CASE is rejected eagerly at SqlDialect construction.
            assertThrows(IllegalArgumentException.class, () -> SqlDialect.builder().namingPolicy(com.landawn.abacus.util.NamingPolicy.KEBAB_CASE).build());

            // Unset sqlPolicy resolves to PARAMETERIZED_SQL in builders.
            final Dsl defaultDsl = Dsl.forDialect(SqlDialect.builder().build());
            assertEquals("SELECT * FROM users WHERE id = ?", defaultDsl.select("*").from("users").where(Filters.eq("id", 1)).build().query());
        }

        @Test
        void testProductInfoSuffixNonAsciiBoundariesDelimitedFormsAndAsciiCaseFolding() {
            // Suffix-adjacent tokens must not match isH2() / isDB2().
            assertFalse(ProductInfo.of("H20").isH2());
            assertFalse(ProductInfo.of("H2a").isH2());
            assertFalse(ProductInfo.of("DB20").isDB2());
            assertFalse(ProductInfo.of("DB2X").isDB2());

            // Non-ASCII letters/digits (BMP and supplementary) adjacent to token must not match.
            assertFalse(ProductInfo.of("Caf\u00E9H2").isH2());
            assertFalse(ProductInfo.of("H2\u0660").isH2());
            assertFalse(ProductInfo.of("\u0660H2").isH2());
            assertFalse(ProductInfo.of("\uD835\uDC00H2").isH2());
            assertFalse(ProductInfo.of("H2\uD835\uDFCE").isH2());

            assertFalse(ProductInfo.of("Caf\u00E9DB2").isDB2());
            assertFalse(ProductInfo.of("DB2\u0660").isDB2());
            assertFalse(ProductInfo.of("\u0660DB2").isDB2());
            assertFalse(ProductInfo.of("\uD835\uDC00DB2").isDB2());
            assertFalse(ProductInfo.of("DB2\uD835\uDFCE").isDB2());

            // Lowercase and non-alphanumeric delimited forms ('_', '(', ')', '-', '/') DO match.
            assertTrue(ProductInfo.of("(H2)").isH2());
            assertTrue(ProductInfo.of("h2").isH2());
            assertTrue(ProductInfo.of("H2_Embedded").isH2());
            assertTrue(ProductInfo.of("db-h2-mem").isH2());

            assertTrue(ProductInfo.of("DB2_LUW").isDB2());
            assertTrue(ProductInfo.of("db2").isDB2());
            assertTrue(ProductInfo.of("(db2)").isDB2());
            assertTrue(ProductInfo.of("IBM-DB2").isDB2());

            // ASCII-only case folding works for standard ASCII case variants across all products...
            assertTrue(ProductInfo.of("MySQL").isMySQL());
            assertTrue(ProductInfo.of("MYSQL").isMySQL());
            assertTrue(ProductInfo.of("mysql").isMySQL());
            assertTrue(ProductInfo.of("MariaDB").isMariaDB());
            assertTrue(ProductInfo.of("MARIADB").isMariaDB());
            assertTrue(ProductInfo.of("PostgreSQL").isPostgreSQL());
            assertTrue(ProductInfo.of("POSTGRES").isPostgreSQL());
            assertTrue(ProductInfo.of("SQL Server").isSQLServer());
            assertTrue(ProductInfo.of("SQLSERVER").isSQLServer());
            assertTrue(ProductInfo.of("Oracle").isOracle());
            assertTrue(ProductInfo.of("ORACLE Database").isOracle());
            assertTrue(ProductInfo.of("SQLite").isSQLite());
            assertTrue(ProductInfo.of("SQLITE").isSQLite());

            // ...and rejects non-ASCII case-folding equivalents including Turkish U+0130 ('İ'), U+0131 ('ı'), and U+017F ('ſ').
            assertFalse(ProductInfo.of("SQL\u0130te").isSQLite());
            assertFalse(ProductInfo.of("SQL\u0131te").isSQLite());
            assertFalse(ProductInfo.of("\u017FQLite").isSQLite());
            assertFalse(ProductInfo.of("Oracl\u0130").isOracle());
            assertFalse(ProductInfo.of("Oracl\u00C9").isOracle());
            assertFalse(ProductInfo.of("Mar\u0130aDB").isMariaDB());
            assertFalse(ProductInfo.of("mar\u0131adb").isMariaDB());
            assertFalse(ProductInfo.of("My\u017FQL").isMySQL());
            assertFalse(ProductInfo.of("my\u017Fql").isMySQL());
            assertFalse(ProductInfo.of("Po\u017FtgreSQL").isPostgreSQL());
            assertFalse(ProductInfo.of("po\u017Ftgres").isPostgreSQL());
            assertFalse(ProductInfo.of("sql \u017Ferver").isSQLServer());
            assertFalse(ProductInfo.of("sql\u017Ferver").isSQLServer());
        }

        @Test
        void testIdentifierQuoteChar() {
            assertEquals('"', SqlDialect.IdentifierQuote.DOUBLE_QUOTE.quoteChar());
            assertEquals('`', SqlDialect.IdentifierQuote.BACKTICK.quoteChar());
        }
    }
}
