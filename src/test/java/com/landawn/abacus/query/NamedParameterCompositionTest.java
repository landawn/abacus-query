package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.condition.SubQuery;

public class NamedParameterCompositionTest extends TestBase {
    @Test
    void testCustomNamedHandlerSeedsChildParameterNames() {
        final Dsl custom = Dsl.forDialect(NSC.sqlDialect().toBuilder().namedParameterHandler((sql, name) -> sql.append(':').append(name)).build());
        final String sql = custom.select("id")
                .from("account")
                .where(Filters.and(Filters.eq("id", 1), Filters.exists(new SubQuery("account", List.of("id"), Filters.eq("id", 2)))))
                .build()
                .query();

        assertTrue(sql.contains("EXISTS"), sql);
        assertTrue(sql.contains(":id") && sql.contains(":id_2"), sql);
    }

    @Test
    void testNamedRewriteSkipsAColonGluedToAnIdentifier() {
        final String sql = NSC.select("id")
                .from("account")
                .where(Filters.eq("id", 1))
                .union(NSC.select("foo:bar").from("archive").where(Filters.eq("id", 2)))
                .build()
                .query();
        assertTrue(sql.contains("foo:bar"), sql);
        assertTrue(sql.contains(":id") && sql.contains(":id_2"), sql);
    }

    @Test
    void testNamedUnionLeavesCastColonsAndRenamesTheCollidingParameter() {
        final SqlBuilder left = NSC.select("id::text").from("account").where(Filters.eq("id", 1));
        final SqlBuilder right = NSC.select("id::text").from("archive").where(Filters.eq("id", 2));
        final String sql = left.union(right).build().query();

        assertTrue(sql.contains("::text"), sql);
        assertTrue(sql.contains(":id") && sql.contains(":id_2"), sql);
        assertTrue(sql.contains("UNION"), sql);
    }
}
