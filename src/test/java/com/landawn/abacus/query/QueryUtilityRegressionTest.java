package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Date;
import java.util.GregorianCalendar;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SimpleTimeZone;
import java.util.TimeZone;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.NamingPolicy;

class QueryUtilityRegressionTest {
    @Test
    void testDeferredMapBindingsPreserveRowOrderAndSnapshotPlainValues() {
        final byte[] payload = { 42 };
        final var expression = new SqlExpression("CURRENT_DATE") {
            @Override
            public String literal() {
                payload[0] = 99;
                return super.literal();
            }
        };
        final var condition = Filters.anyOfAllEqual(
                List.of(Map.of("createdAt", expression), Map.of("payload", payload), Map.of("updatedAt", Filters.expr("CURRENT_TIMESTAMP")), Map.of("id", 7)));
        assertEquals(99, payload[0]);
        final var result = Dsl.PSC.renderCondition(condition).build();
        assertEquals("(created_at = CURRENT_DATE) OR (payload = ?) OR (updated_at = CURRENT_TIMESTAMP) OR (id = ?)", result.query());
        assertEquals(2, result.parameters().size());
        assertArrayEquals(new byte[] { 42 }, (byte[]) result.parameters().get(0));
        assertEquals(7, result.parameters().get(1));
    }

    @Test
    void testDynamicCollectionValidationKeepsTheWholeClauseUnchangedOnFailure() {
        final var builder = DynamicQuery.builder();
        builder.select().append("id");
        for (final String bad : List.of("name /*", "name = #{x, option='}")) {
            final var failure = assertThrows(IllegalArgumentException.class, () -> builder.select().append(List.of("other", bad)));
            assertTrue(failure.getMessage().startsWith("Element in columns must not contain"), failure.getMessage());
        }
        builder.where().append("user_id = #{userId}");
        assertEquals("SELECT id WHERE user_id = #{userId}", builder.build());
    }

    @Test
    void testIdBatchesCaptureLaterBindingsBeforeOperandCallbacks() {
        final Map<String, Object> later = new LinkedHashMap<>(Map.of("tenantId", 42));
        final EntityId first = EntityId.of("createdAt", replacingExpression(later));
        final EntityId second = (EntityId) Proxy.newProxyInstance(EntityId.class.getClassLoader(), new Class<?>[] { EntityId.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "entrySet" -> later.entrySet();
                    default -> throw new AssertionError(method);
                });
        final var condition = Filters.idToCond(List.of(first, second));
        assertEquals(99, later.get("tenantId"));
        assertEquals(List.of(42), condition.parameters());
    }

    @Test
    void testMapBatchesCaptureLaterBindingsBeforeOperandCallbacks() {
        final Map<String, Object> later = new LinkedHashMap<>();
        later.put("tenantId", 42);
        later.put("optional", null);
        final Map<String, Object> first = new LinkedHashMap<>();
        first.put("id", 8);
        first.put("createdAt", replacingExpression(later));

        final var condition = Filters.anyOfAllEqual(Arrays.asList(Map.of("id", 7), null, first, later, Map.of("id", 9)));
        assertEquals(99, later.get("tenantId"));
        assertEquals(4, condition.conditions().size());
        assertEquals(List.of(7, 8, 42, 9), condition.parameters());
        assertTrue(condition.toString().contains("optional IS NULL"));
    }

    @Test
    void testStandaloneNumericLiteralsKeepTheirSpellingAcrossNamingPolicies() {
        for (final String literal : List.of("0b101", "0B101", "0o17", "0O17", "0xDEad", "0XfF", "1.23E4", "5e9", ".7E2", "0xDE_AD", "0b11_00", "0o7_7", "1_000",
                "1_234.5e6", "1.2_3E1_0", "1.", "1_000.", "1.2e+3", "1.2e-3", "1_2.3_4e+5_6")) {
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
    void testBatchesSnapshotMutableDateCalendarArrayValuesAndFlushWhenFinalRowHasCallback() {
        final Date date = new Date(1_000L);
        final Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(2_000L);
        final Object[] array = { new Date(3_000L) };

        final Map<String, Object> middle = new LinkedHashMap<>();
        middle.put("d", date);
        middle.put("c", calendar);
        middle.put("a", array);

        final SqlExpression mutator = new SqlExpression("CURRENT_DATE") {
            @Override
            public String literal() {
                date.setTime(9_999L);
                calendar.setTimeInMillis(8_888L);
                ((Date) array[0]).setTime(7_777L);
                array[0] = "mutated";
                return super.literal();
            }
        };

        // Both the first row and the final row carry expression callbacks so the trailing flush path runs too.
        final var mapCondition = Filters.anyOfAllEqual(List.of(Map.of("t1", mutator), middle, Map.of("t2", Filters.expr("CURRENT_TIMESTAMP"))));
        assertEquals(9_999L, date.getTime());
        assertEquals(8_888L, calendar.getTimeInMillis());
        assertEquals("mutated", array[0]);

        final List<Object> mapParams = mapCondition.parameters();
        assertEquals(3, mapParams.size());
        assertEquals(new Date(1_000L), mapParams.get(0));
        assertEquals(2_000L, ((Calendar) mapParams.get(1)).getTimeInMillis());
        assertEquals(new Date(3_000L), ((Object[]) mapParams.get(2))[0]);

        final Date idDate = new Date(4_000L);
        final Calendar idCalendar = Calendar.getInstance();
        idCalendar.setTimeInMillis(5_000L);
        final Object[] idArray = { new Date(6_000L) };
        final SqlExpression idMutator = new SqlExpression("CURRENT_DATE") {
            @Override
            public String literal() {
                idDate.setTime(11_111L);
                idCalendar.setTimeInMillis(22_222L);
                ((Date) idArray[0]).setTime(33_333L);
                idArray[0] = "mutated";
                return super.literal();
            }
        };
        final EntityId first = EntityId.of("t1", idMutator);
        final EntityId second = EntityId.of("k1", idDate, "k2", idCalendar, "k3", idArray);
        final EntityId last = EntityId.of("t2", Filters.expr("CURRENT_TIMESTAMP"));
        final var idCondition = Filters.idToCond(List.of(first, second, last));
        final List<Object> idParams = idCondition.parameters();
        assertEquals(3, idParams.size());
        assertEquals(new Date(4_000L), idParams.get(0));
        assertEquals(5_000L, ((Calendar) idParams.get(1)).getTimeInMillis());
        assertEquals(new Date(6_000L), ((Object[]) idParams.get(2))[0]);
    }

    @Test
    void testBatchesDeferCustomDateCalendarAndObjectArrayCallbacksUntilLaterRowsAreCaptured() {
        final Map<String, Object> laterForDate = new LinkedHashMap<>(Map.of("tenantId", 10));
        final Date mutatingDate = new Date(1_000L) {
            @Override
            public Object clone() {
                laterForDate.put("tenantId", 99);
                return super.clone();
            }
        };
        final var dateCond = Filters.anyOfAllEqual(List.of(Map.of("d", mutatingDate), laterForDate));
        assertEquals(99, laterForDate.get("tenantId"));
        assertEquals(10, dateCond.parameters().get(1));

        final Map<String, Object> laterForCalendar = new LinkedHashMap<>(Map.of("tenantId", 20));
        final Calendar mutatingCalendar = new GregorianCalendar() {
            @Override
            public Object clone() {
                laterForCalendar.put("tenantId", 99);
                return super.clone();
            }
        };
        final var calCond = Filters.anyOfAllEqual(List.of(Map.of("c", mutatingCalendar), laterForCalendar));
        assertEquals(99, laterForCalendar.get("tenantId"));
        assertEquals(20, calCond.parameters().get(1));

        final Map<String, Object> laterForArray = new LinkedHashMap<>(Map.of("tenantId", 30));
        final Date nestedMutatingDate = new Date(2_000L) {
            @Override
            public Object clone() {
                laterForArray.put("tenantId", 99);
                return super.clone();
            }
        };
        final EntityId firstId = EntityId.of("arr", new Object[] { nestedMutatingDate });
        final EntityId secondId = (EntityId) Proxy.newProxyInstance(EntityId.class.getClassLoader(), new Class<?>[] { EntityId.class },
                (proxy, method, args) -> switch (method.getName()) {
                    case "entrySet" -> laterForArray.entrySet();
                    default -> throw new AssertionError(method);
                });
        final var arrayIdCond = Filters.idToCond(List.of(firstId, secondId));
        assertEquals(99, laterForArray.get("tenantId"));
        assertEquals(30, arrayIdCond.parameters().get(1));
    }

    @Test
    void testBatchesSnapshotObjectArraysContainingConditionsBeforeEarlierCallbacks() {
        final Date mapDate = new Date(1_000L);
        final SqlExpression mapElemExpr = SqlExpression.of("x");
        final Object[] mapArray = { mapElemExpr, mapDate };
        final SqlExpression mapMutator = new SqlExpression("CURRENT_DATE") {
            @Override
            public String literal() {
                mapDate.setTime(9_999L);
                mapArray[0] = "mutated";
                return super.literal();
            }
        };

        final var mapCondition = Filters.anyOfAllEqual(List.of(Map.of("t", mapMutator), Map.of("arr", mapArray)));
        assertEquals("mutated", mapArray[0]);
        assertEquals(9_999L, mapDate.getTime());
        final Object[] mapCaptured = (Object[]) mapCondition.parameters().get(0);
        assertEquals(mapElemExpr, mapCaptured[0]);
        assertEquals(new Date(1_000L), mapCaptured[1]);

        final Date idDate = new Date(2_000L);
        final SqlExpression idElemExpr = SqlExpression.of("y");
        final Object[] idArray = { idElemExpr, idDate };
        final SqlExpression idMutator = new SqlExpression("CURRENT_DATE") {
            @Override
            public String literal() {
                idDate.setTime(8_888L);
                idArray[0] = "mutated";
                return super.literal();
            }
        };

        final var idCondition = Filters.idToCond(List.of(EntityId.of("t", idMutator), EntityId.of("arr", idArray)));
        assertEquals("mutated", idArray[0]);
        assertEquals(8_888L, idDate.getTime());
        final Object[] idCaptured = (Object[]) idCondition.parameters().get(0);
        assertEquals(idElemExpr, idCaptured[0]);
        assertEquals(new Date(2_000L), idCaptured[1]);

        // An Object[] containing a Condition alongside a custom Date subclass must still defer the custom Date callback.
        final Map<String, Object> laterForMixedArray = new LinkedHashMap<>(Map.of("tenantId", 40));
        final Date customDate = new Date(3_000L) {
            @Override
            public Object clone() {
                laterForMixedArray.put("tenantId", 99);
                return super.clone();
            }
        };
        final var mixedCond = Filters.anyOfAllEqual(List.of(Map.of("arr", new Object[] { SqlExpression.of("z"), customDate }), laterForMixedArray));
        assertEquals(99, laterForMixedArray.get("tenantId"));
        assertEquals(40, mixedCond.parameters().get(1));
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
        assertEquals("log_${map['a}\u00a0camelCase']}.created_at", Filters.expr("log_${map['a}\u00a0camelCase']}.createdAt").toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("log_${map['a}\u00a0camelCase']}.created_at",
                Dsl.PSC.renderCondition(Filters.expr("log_${map['a}\u00a0camelCase']}.createdAt")).build().query());
    }

    @Test
    void testCalendarCopiesWaitForAllEntriesAndDoNotInspectCustomZones() {
        final GregorianCalendar nullTzCalendar = new GregorianCalendar();
        nullTzCalendar.setTimeZone(null);

        // A malformed later row must be detected before Calendar.clone() fails on its null zone.
        assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(Map.of("c", nullTzCalendar), Map.of())));
        assertThrows(IllegalArgumentException.class, () -> Filters.idToCond(Arrays.asList(EntityId.of("c", nullTzCalendar), null)));
        assertThrows(NullPointerException.class, () -> Filters.anyOfAllEqual(List.of(Map.of("c", nullTzCalendar), Map.of("id", 1))));
        assertThrows(NullPointerException.class, () -> Filters.idToCond(List.of(EntityId.of("c", nullTzCalendar), EntityId.of("id", 1))));

        final Map<String, Object> later = new LinkedHashMap<>(Map.of("tenantId", 50));
        final Calendar customTzCalendar = new GregorianCalendar() {
            @Override
            public TimeZone getTimeZone() {
                later.put("tenantId", 99);
                return super.getTimeZone();
            }
        };
        final var cond = Filters.anyOfAllEqual(List.of(Map.of("c", customTzCalendar), later));
        assertEquals(50, cond.parameters().get(1));
        assertEquals(50, later.get("tenantId"));
    }

    @Test
    void testGroupingAndOrderingFactoriesRejectEmptyTopLevelItems() {
        for (final String name : List.of(",id", "id, /* no second key */", "id,,name")) {
            assertThrows(IllegalArgumentException.class, () -> Filters.groupByAsc(name));
            assertThrows(IllegalArgumentException.class, () -> Filters.orderBy(Map.of(name, SortDirection.DESC)));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().groupBy(List.of("tenantId", name), SortDirection.ASC));
            assertThrows(IllegalArgumentException.class, () -> Criteria.builder().orderBy("tenantId", SortDirection.ASC, name, SortDirection.DESC));
        }
        assertEquals("GROUP BY COALESCE(a, b) ASC", Filters.groupByAsc("COALESCE(a, b)").toString());
        assertEquals("ORDER BY 'a,,b' DESC", Filters.orderByDesc("'a,,b'").toString());
    }

    @Test
    void testMixedRowSnapshotsMutableOperandsBeforeExpressionCallbacks() {
        final Calendar calendar = new GregorianCalendar();
        calendar.setTimeInMillis(1_000L);
        final Object[] array = { new Date(2_000L) };
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", 7);
        row.put("computed", new SqlExpression("CURRENT_DATE") {
            @Override
            public String literal() {
                calendar.setTimeInMillis(9_999L);
                array[0] = "mutated";
                return super.literal();
            }
        });
        row.put("timestamp", calendar);
        row.put("payload", array);
        row.put("optional", null);

        final var condition = Filters.allEqual(row);
        assertEquals("mutated", array[0]);
        assertEquals(9_999L, calendar.getTimeInMillis());
        final List<Object> params = condition.parameters();
        assertEquals(3, params.size());
        assertEquals(7, params.get(0));
        assertEquals(1_000L, ((Calendar) params.get(1)).getTimeInMillis());
        assertEquals(new Date(2_000L), ((Object[]) params.get(2))[0]);
    }

    @Test
    @ResourceLock(Resources.TIME_ZONE)
    void testSharedDefaultTimeZoneCloneCannotReplaceALaterBinding() {
        final Map<String, Object> later = new LinkedHashMap<>();
        final TimeZone original = TimeZone.getDefault();
        final GregorianCalendar direct;
        final GregorianCalendar nested;
        try {
            TimeZone.setDefault(new SimpleTimeZone(0, "Test/Shared") {
                @Override
                public Object clone() {
                    later.replace("tenantId", 99);
                    return super.clone();
                }
            });
            // The no-arg constructor shares the default zone until getTimeZone() clones it.
            direct = new GregorianCalendar();
            nested = new GregorianCalendar();
        } finally {
            TimeZone.setDefault(original);
        }

        later.put("tenantId", 42);
        final var maps = Filters.anyOfAllEqual(List.of(Map.of("createdAt", direct), later));
        assertEquals(42, maps.parameters().get(1));
        // Calendar.clone() can keep sharing the zone. Reading the original must still trigger its first clone.
        assertEquals(42, later.get("tenantId"));
        direct.getTimeZone();
        assertEquals(99, later.get("tenantId"));

        later.clear();
        later.put("events", new Object[] { new Object[] { nested } });
        later.put("tenantId", 43);
        final var single = Filters.allEqual(later);
        assertEquals(43, single.parameters().get(1));
        assertEquals(43, later.get("tenantId"));
        nested.getTimeZone();
        assertEquals(99, later.get("tenantId"));

        // With a private zone, Calendar.clone() itself now invokes the callback.
        later.clear();
        later.put("tenantId", 44);
        final var privateZone = Filters.anyOfAllEqual(List.of(Map.of("createdAt", direct), later));
        assertEquals(99, later.get("tenantId"));
        assertEquals(44, privateZone.parameters().get(1));
    }

    private static SqlExpression replacingExpression(final Map<String, Object> target) {
        return new SqlExpression("CURRENT_DATE") {
            @Override
            public String literal() {
                target.put("tenantId", 99);
                return super.literal();
            }
        };
    }
}
