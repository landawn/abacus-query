package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class DslBindingInputTest {

    @Test
    void testDialectValueEqualityIncludesBindingPolicy() {
        final SqlDialect mysql = Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("MySQL")).build();
        final Dsl first = Dsl.forDialect(mysql);
        final Dsl copy = Dsl.forDialect(mysql.toBuilder().build());
        assertNotSame(first, copy);
        assertTrue(first.equals(first));
        assertEquals(first, copy);
        assertEquals(first.hashCode(), copy.hashCode());
        assertNotEquals(first, Dsl.forDialect(mysql.toBuilder().sqlPolicy(SqlDialect.SqlPolicy.NAMED_SQL).build()));
        assertNotEquals(first, mysql);
    }
}
