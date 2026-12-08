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
            assertTrue(nbspPadded.isVersionAtLeast("\u00A016.0"));
            assertTrue(nbspPadded.isVersionAtMost("16.2\u00A0"));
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
    }
}
