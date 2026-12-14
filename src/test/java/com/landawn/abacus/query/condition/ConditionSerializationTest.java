package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.NamingPolicy;

class ConditionSerializationTest {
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

    @Test
    void chainedJunctionsRoundTripBeforeAndAfterMaterialization() {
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
    void membershipListsRetainBindingOrderAndImmutableViews() {
        final SubQuery subQuery = new SubQuery("SELECT id FROM other_table WHERE active = ?", List.of(true));
        final List<Condition> membership = List.of(Filters.in("id", new int[] { 1, 2, 3 }), Filters.notIn("id", List.of(4, 5, 6)),
                new Binary("id", Operator.IN, List.of(7, 8)), new Binary("id", Operator.NOT_IN, List.of(9, 10)), Filters.in("id", subQuery),
                Filters.notIn("id", subQuery), Filters.in(List.of("id", "groupId"), List.of(List.of(1, 2), List.of(3, Filters.expr("NULL")))));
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
    void subQueriesRetainMutableBindingIsolationAndNamedParameterMetadata() {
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

    @Test
    void criteriaRebuildsTransientViewsAndKeepsClauseOrder() {
        final Criteria original = Criteria.builder().orderBy("t.id").where(Filters.eq("t.state", 1).and(Filters.eq("u.state", 2)).and(Filters.eq("t.id", 3)))
                .join(new Join("u", new On("t.id", "u.id"))).build();
        final SP expected = Dsl.PSC.select("*").from("t").append(original).build();
        final Criteria restored = roundTrip(original);
        assertEquals(1, restored.joins().size());
        assertTrue(restored.setOperations().isEmpty());
        assertEquals(List.of(1, 2, 3), restored.parameters());
        assertEquals(expected, Dsl.PSC.select("*").from("t").append(restored).build());
    }
}
