package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.util.NamingPolicy;

class ExpressionKeywordTest {
    @Test
    void testDistinctCanIntroduceAComparisonOrAnAggregateArgument() {
        assertPredicate("e.event_day is distinct from e.origin", "day is distinct from from");
        assertPredicate("e.origin is not distinct from e.separate", "from is not distinct from distinct");
        assertPredicate("count(distinct e.event_day) > 0", "count(distinct day) > 0");
        assertPredicate("count(distinct e.origin) > 0", "count(distinct from) > 0");
        assertPredicate("count(distinct ?) > 0", "count(distinct ?) > 0");
        assertPredicate("sum(all e.all_rows) > 0", "sum(all all) > 0");
        assertPredicate("e.separate is not null and count(e.separate) > 0", "distinct is not null and count(distinct) > 0");
        assertPredicate("sum(e.separate + 1) > 0", "sum(distinct + 1) > 0");
        assertPredicate("(e.separate isnull) or sum(e.all_rows notnull) > 0", "(distinct isnull) or sum(all notnull) > 0");
        assertPredicate("(e.separate ? 'tag') or (e.all_rows regexp '[A-Z]')", "(distinct ? 'tag') or (all regexp '[A-Z]')");
    }

    @Test
    void testExtractPreservesTheFieldAndMapsTheSource() {
        assertPredicate("extract(day from e.created_on) = e.event_day", "extract(day from createdAt) = day");
        assertPredicate("ExTrAcT(day FrOm e.origin) = max(e.event_day)", "ExTrAcT(day FrOm from) = max(day)");
        assertPredicate("extract(e.event_day) = e.event_day", "extract(day) = day");
        assertEquals("extract(timezone_hour from createdAt)", Filters.expr("extract(timezone_hour from created_at)").toSql(NamingPolicy.CAMEL_CASE));
    }

    @Test
    void testIntervalDistinguishesQuantityAndUnitFromMappedProperties() {
        assertPredicate("e.created_on + interval e.event_day day > e.created_on", "createdAt + interval day day > createdAt");
        assertPredicate("e.created_on - interval :n day < e.created_on", "createdAt - interval :n day < createdAt");
        assertPredicate("e.created_on + interval e.event_day day_hour > e.created_on", "createdAt + interval day day_hour > createdAt");
        assertPredicate("e.duration > e.event_day", "interval > day");
    }

    @Test
    void testMixedCaseOperatorsDoNotAcquireUnderscores() {
        assertPredicate("e.event_day iS nOt DiStInCt fRoM e.created_on aNd COUNT(dIsTiNcT e.event_day) > 0",
                "day iS nOt DiStInCt fRoM createdAt aNd COUNT(dIsTiNcT day) > 0");
        assertEquals("event_day > 0 aNd created_at iS nOt null", Filters.expr("eventDay > 0 aNd createdAt iS nOt null").toSql(NamingPolicy.SNAKE_CASE));
    }

    @Table(name = "events")
    public record Event(@Column("event_day") int day, @Column("created_on") String createdAt, @Column("separate") boolean distinct,
            @Column("origin") String from, @Column("duration") int interval, @Column("all_rows") int all) {
    }

    private static void assertPredicate(final String expected, final String predicate) {
        assertEquals("SELECT 1 FROM events e WHERE " + expected, Dsl.PSC.select("1").from(Event.class, "e").where(predicate).build().query());
    }
}
