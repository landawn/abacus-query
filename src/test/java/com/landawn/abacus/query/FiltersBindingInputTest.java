package com.landawn.abacus.query;

import static com.landawn.abacus.query.QueryTestSupport.assertSql;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class FiltersBindingInputTest {

    @Test
    void testEqualityBindsSqlTemporalTypesInEncounterOrder() {
        final Date date = Date.valueOf("2024-04-03");
        final Time time = Time.valueOf("10:12:13");
        final Timestamp stamp = Timestamp.valueOf("2024-04-03 10:12:13.123456789");
        final Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("eventDay", date);
        filters.put("eventTime", time);
        filters.put("updatedAt", stamp);
        filters.put("version", 5);
        final var condition = Filters.allEqual(filters);
        date.setTime(0);
        time.setTime(0);
        stamp.setTime(0);
        assertSql("SELECT id FROM events WHERE (event_day = ?) AND (event_time = ?) AND (updated_at = ?) AND (version = ?)",
                List.of(Date.valueOf("2024-04-03"), Time.valueOf("10:12:13"), Timestamp.valueOf("2024-04-03 10:12:13.123456789"), 5),
                Dsl.PSC.select("id").from("events").where(condition).build());
    }

    @Test
    void testMembershipRejectsASingleNullBinding() {
        assertThrows(IllegalArgumentException.class, () -> Filters.in("id", (Object) null));
        assertThrows(IllegalArgumentException.class, () -> Filters.notIn("id", (Object) null));
    }
}
