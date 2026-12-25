package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.SqlDialect.ProductInfo;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.entity.Account;

/** Projection labels, source tables and ordering in composed queries. */
public class QueryBuilderProjectionScopeTest extends TestBase {
    @Nested
    class ProjectionAndTargetColumns {
        @Test
        void testDistinctOnQuantifierIsNotAnInsertColumn() {
            final String plain = PSC.select("DISTINCT ON id").into("backup").from("source").build().query();
            assertTrue(plain.startsWith("INSERT INTO backup"), plain);
            assertTrue(plain.contains("DISTINCT ON id"), plain);

            final String unclosed = PSC.select("DISTINCT ON (a id").into("backup").from("source").build().query();
            assertTrue(unclosed.contains("DISTINCT ON (a id"), unclosed);

            final Dsl postgres = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(ProductInfo.of("PostgreSQL")).build());
            QueryTestSupport.assertRejectedProjection(postgres.select("DISTINCT ON ($tag$no-close id"), query -> query.into("backup"));
            assertEquals("INSERT INTO backup (id) SELECT DISTINCT ON ($tag$)$tag$) id FROM source",
                    postgres.select("DISTINCT ON ($tag$)$tag$) id").into("backup").from("source").build().query());
        }

        @Test
        void testDottedInsertSelectItemThatIsNotASubEntityIsKept() {
            final SqlBuilder builder = PSC.select("notAChild.id");
            builder.setEntityClass(Account.class);
            final String sql = builder.into("backup").from("account").build().query();
            assertTrue(sql.startsWith("INSERT INTO backup"), sql);
            assertTrue(sql.contains("notAChild.id") || sql.contains("not_a_child.id"), sql);
        }

        @Test
        void testH2DistinctOnKeepsAHashPairAndAnUnterminatedDollarQuote() {
            final Dsl h2 = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(ProductInfo.of("H2")).build());
            final String hashPair = h2.select("id").from("account").append(Criteria.builder().distinctOn("a ## b // c").build()).build().query();
            assertTrue(hashPair.contains("DISTINCT"), hashPair);
            assertTrue(hashPair.contains("##"), hashPair);

            final String dollar = h2.select("id").from("account").append(Criteria.builder().distinctOn("$$no-close // x").build()).build().query();
            assertTrue(dollar.contains("$$no-close"), dollar);
        }

        @Test
        void testIntoNullEntityClassRendersExplicitTable() {
            final String sql = PSC.insert("firstName").into("account_archive", (Class<?>) null).build().query();
            assertEquals("INSERT INTO account_archive (first_name) VALUES (?)", sql);
        }
    }

    @Nested
    class SourceTablesAndAliases {
        @Test
        void testFlatBeanContributesNoSubEntityTable() {
            // When no sub-entity table is listed, buildValidatedSubEntityFromTableRefs returns an empty list uniformly
            // (leaving the caller's single-table FROM path to validate and emit the primary table).
            assertEquals(List.of(),
                    PSC.select("id").buildValidatedSubEntityFromTableRefs(FlatRow.class, null, QueryUtil.selectPropNames(FlatRow.class, true, null)));
        }

        @Test
        void testFromRejectsControlOnlyTableName() {
            // U+0001 is not blank (Character.isWhitespace is false) but String.trim() drops it, so the
            // FROM list is empty after normalization and must be rejected.
            // reported by the control-or-space check, like a Unicode-space-only name.
            final IllegalArgumentException single = assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from("\u0001"));
            assertEquals("expr must not consist only of control or space characters", single.getMessage());

            final IllegalArgumentException indexed = assertThrows(IllegalArgumentException.class, () -> PSC.select("id").from(List.of("account", "\u0001")));
            assertEquals("tableNames[1] must not consist only of control or space characters", indexed.getMessage());
        }

        @Test
        void testReservedAliasAfterExplicitAsIsDiscarded() {
            final String sql = PSC.select("a").from("t AS FOR").build().query();
            assertEquals("SELECT a FROM t AS FOR", sql);
        }

        @Test
        void testUnicodeSpaceBeforeAnAliasIsNotPartOfTheName() {
            final String sql = PSC.select("a").from("account \u3000 alias").build().query();
            assertTrue(sql.contains("account") && sql.contains("alias"), sql);
            assertFalse(sql.contains("\u3000alias"), sql);
        }
    }

    @Nested
    class ResultOrdering {
        @Test
        void testCompoundOrderByScansDoubledQuotesLoneSignsAndAnExtraParenthesis() {
            final String doubled = PSC.select("\"a\"\"b\" AS label")
                    .from("account")
                    .union(PSC.select("c AS label").from("archive"))
                    .orderBy("label")
                    .build()
                    .query();
            assertTrue(doubled.contains("\"a\"\"b\""), doubled);
            assertTrue(doubled.contains("ORDER BY"), doubled);

            final String signed = PSC.select("-. AS label").from("account").union(PSC.select("c AS label").from("archive")).orderBy("label").build().query();
            assertTrue(signed.contains("-."), signed);

            final String extraParen = PSC.select("(a)) AS label")
                    .from("account")
                    .union(PSC.select("c AS label").from("archive"))
                    .orderBy("label")
                    .build()
                    .query();
            assertTrue(extraParen.contains("(a))"), extraParen);
        }

        @Test
        void testGluedSubscriptWithABareBracketStaysVerbatim() {
            final String sql = PSC.select("myTags[[#]").from("account").build().query();
            assertTrue(sql.contains("my_tags[[#]") || sql.contains("myTags[[#]"), sql);
        }

        @Test
        void testH2OrderByRejectsALineCommentAfterAHashPair() {
            final Dsl h2 = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(ProductInfo.of("H2")).build());
            final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> h2.select("id").from("account").orderBy("a ## b // c"));
            assertTrue(failure.getMessage().contains("comment"), failure.getMessage());
        }
    }

    @lombok.Data
    static class FlatRow {
        private long id;
        private String name;
    }
}
