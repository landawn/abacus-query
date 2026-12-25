package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;

class QueryBuilderDollarQuoteTest {

    private static final Dsl POSTGRES = Dsl.forDialect(NSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("PostgreSQL")).build());

    private static final Dsl H2 = Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("H2")).build());

    @Test
    void testTrailingCommentAfterAdjacentLiteralsCannotHideTheNextClause() {
        for (final Dsl dsl : List.of(PSC, POSTGRES, H2)) {
            final String literals = dsl == H2 ? "$$x$$$$plain ' $$" : "$a$x$a$$b$plain ' $b$";
            final String where = "WHERE col = " + literals + " -- note '";
            assertEquals("SELECT id FROM t " + where + "\n ORDER BY id", dsl.select("id").from("t").append(where).orderBy("id").build().query());
            final String table = "f(" + literals + ") -- note '";
            assertEquals("SELECT id FROM " + table + "\n WHERE id = 1", dsl.select("id").from(table).where("id = 1").build().query());
        }
    }

    @Test
    void testLiteralContentsAreExcludedFromSortValidationAndParameterRenaming() {
        final SqlBuilder builder = POSTGRES.select("id").from("t");
        assertThrows(IllegalArgumentException.class, () -> builder.where("col = $a$x$a$$b$unfinished"));
        assertEquals("SELECT id FROM t ORDER BY $a$x$a$$b$a,,b$b$", builder.orderBy("$a$x$a$$b$a,,b$b$").build().query());

        final String tail = "AND col = $a$x$a$$b$ :id $b$";
        final SqlBuilder child = POSTGRES.select("id").from("a").where(Filters.eq("id", 2)).append(tail);
        assertSql("SELECT id FROM t WHERE id = :id UNION SELECT id FROM a WHERE id = :id_2 " + tail, List.of(1, 2),
                POSTGRES.select("id").from("t").where(Filters.eq("id", 1)).union(child).build());
    }

    @Test
    void testClosingTagStartsANewTokenEvenInLongRuns() {
        final String literals = "$$text$$".repeat(1000);
        assertEquals(literals.length(), SqlParser.dollarQuoteRunEnd(literals + "$1", 0, false));
        assertEquals(-1, SqlParser.dollarQuoteRunEnd(literals + "$b$unfinished", 0, false));
        assertEquals(-1, SqlParser.dollarQuoteRunEnd(literals + "$$unfinished", 0, true));
        assertEquals(0, SqlParser.dollarQuoteRunEnd("name$a$x$a$", 4, false));
        assertEquals(0, SqlParser.dollarQuoteRunEnd("$a$x$a$", 0, true));
    }
}
