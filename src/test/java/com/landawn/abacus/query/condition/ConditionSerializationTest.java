package com.landawn.abacus.query.condition;

import static com.landawn.abacus.util.NamingPolicy.SNAKE_CASE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.SqlDialect.ProductInfo;
import com.landawn.abacus.util.NamingPolicy;

/** Kryo serialization round-trips, transient view rebuilds and defensive binding isolation across condition types. */
class ConditionSerializationTest extends TestBase {

    @Test
    void testUsingRoundTripPreservesColumnBoundariesAndDialectValidation() {
        final Using restored = roundTrip(new Using("[:a--b]", "tenantId"));
        assertEquals("USING ([:a--b], tenant_id)", restored.toSql(SNAKE_CASE));
        assertEquals("USING ([:a--b], tenantId)", restored.toSql(NamingPolicy.NO_CHANGE));

        final Dsl sqlite = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(ProductInfo.of("SQLite")).build());
        assertEquals("SELECT * FROM t JOIN s USING ([:a--b], tenant_id)", sqlite.select("*").from("t").join("s").on(restored).build().query());
        final Criteria criteria = Criteria.builder().innerJoin("s", restored).build();
        assertEquals("SELECT * FROM t INNER JOIN s USING ([:a--b], tenant_id)", sqlite.select("*").from("t").append(criteria).build().query());
        assertThrows(IllegalArgumentException.class, () -> Dsl.PSC.select("*").from("t").append(criteria));
    }

    @Test
    void testCriteriaRebuildsTransientViewsAndKeepsClauseOrder() {
        final Criteria original = Criteria.builder()
                .orderBy("t.id")
                .where(Filters.eq("t.state", 1).and(Filters.eq("u.state", 2)).and(Filters.eq("t.id", 3)))
                .join(new Join("u", new On("t.id", "u.id")))
                .build();
        final SP expected = Dsl.PSC.select("*").from("t").append(original).build();
        final Criteria restored = roundTrip(original);
        assertEquals(1, restored.joins().size());
        assertTrue(restored.setOperations().isEmpty());
        assertEquals(List.of(1, 2, 3), restored.parameters());
        assertEquals(expected, Dsl.PSC.select("*").from("t").append(restored).build());
    }

    @Test
    void testChainedJunctionsRoundTripBeforeAndAfterMaterialization() {
        final Equal one = Filters.eq("id", 1);
        final Equal two = Filters.eq("id", 2);
        final Or or = roundTrip(one.or(two).or(Filters.eq("id", 3)));
        assertEquals(List.of(1, 2, 3), or.parameters());
        assertEquals(List.of(1, 2, 3, 1), or.or(one).parameters());
        assertEquals(3, or.conditions().size());
        assertThrows(UnsupportedOperationException.class, () -> ((List<Condition>) or.conditions()).clear());

        And chain = one.and(two);
        for (int i = 3; i <= 2_000; i++) {
            chain = chain.and(Filters.eq("id", i));
        }
        final And restored = roundTrip(chain);
        assertEquals(2_000, restored.parameters().size());
        assertEquals(2_000, restored.conditions().size());
        assertEquals(2_001, roundTrip(restored.and(one)).conditions().size());
        assertEquals(2_000, restored.conditions().size());
    }

    @Test
    void testEmptyAndSingletonJunctionsRoundTrip() {
        // Inside this package new And() selects the uninitialized Kryo constructor.
        // Use the public collection constructor for a real empty AND and its singleton append.
        final And empty = roundTrip(new And(List.of()));
        assertTrue(empty.conditions().isEmpty());
        assertEquals("1 = 1", empty.toString());
        final And single = roundTrip(empty.and(Filters.eq("id", 1)));
        assertEquals(1, single.conditions().size());
        assertEquals(List.of(1), single.parameters());
        assertEquals(List.of(1, 2), single.and(Filters.eq("id", 2)).parameters());
        assertTrue(empty.conditions().isEmpty());
    }

    @Test
    void testMembershipListsRetainBindingOrderAndImmutableViews() {
        final SubQuery subQuery = new SubQuery("SELECT id FROM other_table WHERE active = ?", List.of(true));
        final List<Condition> membership = List.of(Filters.in("id", new int[] { 1, 2, 3 }), Filters.notIn("id", List.of(4, 5, 6)),
                new Binary("id", Operator.IN, List.of(7, 8)), new Binary("id", Operator.NOT_IN, List.of(9, 10)),
                new Binary("id", Operator.IN, List.of(7, Filters.expr("NULL"))), new Binary("id", Operator.NOT_IN, List.of(Filters.expr("NULL"), 8)),
                Filters.in("id", subQuery), Filters.notIn("id", subQuery),
                Filters.in(List.of("id", "groupId"), List.of(List.of(1, 2), List.of(3, Filters.expr("NULL")))));
        for (final Condition original : membership) {
            final SP expected = Dsl.PSC.select("*").from("t").where(original).build();
            final Condition restored = roundTrip(original);
            assertEquals(original.parameters(), restored.parameters());
            assertEquals(expected, Dsl.PSC.select("*").from("t").where(restored).build());
            if (restored instanceof final AbstractIn in) {
                assertThrows(UnsupportedOperationException.class, () -> ((List<?>) in.propNames()).clear());
                assertThrows(UnsupportedOperationException.class, () -> ((List<?>) in.values()).clear());
                if (in.usesRowValueConstructor()) {
                    assertThrows(UnsupportedOperationException.class, () -> ((List<?>) in.values().get(0)).clear());
                }
            } else if (restored instanceof final Binary binary) {
                assertThrows(UnsupportedOperationException.class, () -> ((List<?>) binary.propValue()).clear());
            }
        }
    }

    @Test
    void testMutableMembershipBindingsRemainIsolatedAfterDeserialization() {
        final List<Object> values = List.of(new Date(1234), new byte[] { 1, 2 });
        final List<String> columns = List.of("createdAt", "data");
        for (final Condition condition : List.of(new Binary("x", Operator.IN, values), new Binary("x", Operator.NOT_IN, values), Filters.in("x", values),
                Filters.notIn("x", values), Filters.in(columns, List.of(values)), Filters.notIn(columns, List.of(values)))) {
            final Condition restored = roundTrip(condition);
            final List<Object> exposed = restored.parameters();
            ((Date) exposed.get(0)).setTime(999);
            ((byte[]) exposed.get(1))[0] = 9;
            final List<Object> fresh = restored.parameters();
            assertEquals(new Date(1234), fresh.get(0));
            assertArrayEquals(new byte[] { 1, 2 }, (byte[]) fresh.get(1));
            assertEquals(condition, restored);
        }
    }

    @Test
    void testPartiallyInitializedNotFallsBackToCellSemantics() throws ReflectiveOperationException {
        // Simulate incomplete deserialization without relaxing the public constructor checks.
        final Field operator = AbstractCondition.class.getDeclaredField("operator");
        operator.setAccessible(true);
        final Not inner = new Not(Filters.eq("a", 1));
        final Not a = new Not(inner);
        final Not b = new Not(inner);
        operator.set(a, null);
        operator.set(b, null);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertEquals("null (NOT (a = 1))", a.toSql(SNAKE_CASE));

        final Not outer = new Not(inner);
        final And junction = new And(inner, Filters.eq("b", 2));
        final Field operand = ComposableCell.class.getDeclaredField("condition");
        operand.setAccessible(true);
        operand.set(inner, null);
        assertEquals("NOT (NOT ())", outer.toSql(SNAKE_CASE));
        assertTrue(junction.toSql(SNAKE_CASE).contains("NOT ()"));
    }

    @Test
    void testNamedSnapshotRetainsCustomTokensAndSetOperationIsolation() {
        final Dsl custom = Dsl
                .forDialect(Dsl.NSC.sqlDialect().toBuilder().namedParameterHandler((sb, name) -> sb.append("#{").append(name).append('}')).build());
        final SubQuery child = roundTrip(custom.select("id").from("u").where(Filters.eq("id", 2)).orderBy("id").limit(1).toSubQuery());
        final SP result = custom.select("id").from("t").where(Filters.and(Filters.eq("id", 1), Filters.in("id", child))).build();
        assertEquals("SELECT id FROM t WHERE (id = #{id}) AND (id IN (SELECT id FROM u WHERE id = #{id_2} ORDER BY id LIMIT 1))", result.query());
        assertEquals(List.of(1, 2), result.parameters());
        // The child's local ordering and pagination cannot escape into the compound query.
        final var parent = custom.select("id").from("t");
        assertThrows(IllegalArgumentException.class, () -> parent.append(new Union(child)));
        assertEquals("SELECT id FROM t", parent.build().query());
    }

    @Test
    void testSubQueriesRetainMutableBindingIsolationAndNamedParameterMetadata() {
        final byte[] value = { 1, 2 };
        final SubQuery raw = new SubQuery("SELECT id FROM t WHERE data = ?", List.of(value));
        final SubQuery restored = roundTrip(raw);
        ((byte[]) restored.parameters().get(0))[0] = 9;
        assertArrayEquals(value, (byte[]) restored.parameters().get(0));

        final SubQuery built = Dsl.NSC.select("id").from("u").where(Filters.eq("id", 2)).toSubQuery();
        final SubQuery snapshot = roundTrip(built);
        final SP result = Dsl.NSC.select("*").from("t").where(Filters.and(Filters.eq("id", 1), Filters.in("id", snapshot))).build();
        assertEquals(List.of("id", "id_2"), ParsedSql.parse(result.query()).namedParameters());
        assertEquals(List.of(1, 2), result.parameters());
        assertEquals(built.rawSql(), snapshot.rawSql());
    }

    private static Kryo serializer() {
        final Kryo kryo = new Kryo();
        kryo.setRegistrationRequired(false);
        return kryo;
    }

    private static <T extends Condition> T roundTrip(final T original) {
        final Output output = new Output(256, -1);
        serializer().writeClassAndObject(output, original);
        // A new reader cannot reuse the writer's class registrations or cached objects.
        @SuppressWarnings("unchecked")
        final T restored = (T) serializer().readClassAndObject(new Input(output.toBytes()));
        assertNotSame(original, restored);
        assertEquals(original, restored);
        assertEquals(original.hashCode(), restored.hashCode());
        assertEquals(original.toSql(NamingPolicy.SNAKE_CASE), restored.toSql(NamingPolicy.SNAKE_CASE));
        return restored;
    }
}
