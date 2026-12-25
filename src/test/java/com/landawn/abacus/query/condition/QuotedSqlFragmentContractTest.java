package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.util.NamingPolicy;

/** How adjacent quoted literals affect raw bindings, projection aliases and join connectors. */
class QuotedSqlFragmentContractTest {

    @ParameterizedTest(name = "[{index}] prefix {0}")
    @ValueSource(strings = { "$$x$$$$", "$a$x$a$$b$" })
    void testAdjacentDollarQuotesProtectAliasesAndQuestionMarksButLeaveJoinConnectorsVisible(final String prefix) {
        final String close = prefix.endsWith("$$") ? "$$" : "$b$";
        final String raw = "FROM t SELECT " + prefix + "?" + close;
        assertEquals(raw, new SubQuery(raw).toString());
        assertThrows(IllegalArgumentException.class, () -> new SubQuery(raw + ", ?"));
        assertThrows(IllegalArgumentException.class, () -> new SubQuery("FROM t SELECT " + prefix + "unclosed ?"));

        final String item = prefix + "a  as  b" + close + " AS visible";
        assertEquals("SELECT " + item + " FROM t", new SubQuery("t", List.of(item), null).toSql(NamingPolicy.SNAKE_CASE));
        final String table = "f(" + prefix + "' " + close + ") o";
        assertThrows(IllegalArgumentException.class, () -> new CrossJoin(table + " ON o.id = t.id"));
        assertThrows(IllegalArgumentException.class, () -> new Join(table + " USING (id)", new Equal("o.id", 1)));
    }
}
