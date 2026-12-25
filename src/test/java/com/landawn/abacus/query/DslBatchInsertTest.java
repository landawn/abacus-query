package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.NSC;
import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.NonColumn;
import com.landawn.abacus.annotation.ReadOnlyId;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.condition.SubQuery;

class DslBatchInsertTest extends TestBase {

    @Nested
    class RowValidation {

        @Test
        void testInvalidRowsUseTheSameValidationForSmallAndSharedLayouts() {
            final Map<String, Integer> first = Map.of("id", 1);
            for (final int count : List.of(2, 3)) {
                final List<Object> rows = new ArrayList<>(Collections.nCopies(count, first));
                rows.set(count - 1, Map.of(7, 1));
                assertEquals("All keys in batch INSERT maps must be String: 7",
                        assertThrows(IllegalArgumentException.class, () -> PSC.batchInsert(rows)).getMessage());
                rows.set(count - 1, new AbstractMap<String, Object>() {
                    @Override
                    public Set<Entry<String, Object>> entrySet() {
                        return Collections.singleton(null);
                    }
                });
                assertEquals("Batch INSERT map contains a null entry", assertThrows(IllegalArgumentException.class, () -> PSC.batchInsert(rows)).getMessage());
                for (final Map<String, Integer> invalid : List.of(Map.of("other", 2), Map.<String, Integer> of())) {
                    rows.set(count - 1, new AbstractMap<String, Integer>() {
                        private int reads;

                        @Override
                        public Set<Entry<String, Integer>> entrySet() {
                            assertEquals(1, ++reads);
                            return invalid.entrySet();
                        }
                    });
                    assertTrue(assertThrows(IllegalArgumentException.class, () -> PSC.batchInsert(rows)).getMessage().contains("same key set"));
                }
            }
        }

        @Test
        void testRejectsHeterogeneousBatchesBeforeInvokingAComputedGetter() {
            final ComputedId row = new ComputedId();
            assertThrows(IllegalArgumentException.class, () -> PSC.batchInsert(Arrays.asList(row, null, new CompositeKey())));
            assertEquals(0, row.reads);

            final SqlBuilder builder = PSC.batchInsert(List.of(row, row));
            assertEquals(2, row.reads);
            final SP result = builder.into("items").build();
            assertEquals(List.of(1L, 2L), result.parameters());
            assertEquals(2, row.reads);
        }

        @Test
        void testPositionalBatchValidatesUnresolvedPropertiesInCompactRows() {
            final Object property = Filters.namedProperty("amount");
            final List<Map<String, Object>> rows = List.of(Map.of("qty", 1), Map.of("qty", property), Map.of("qty", 2));
            assertThrows(IllegalArgumentException.class, () -> PSC.batchInsert(rows).into("items"));

            final Quantity first = new Quantity();
            first.setQty(1);
            final Quantity second = new Quantity();
            second.setQty(property);
            assertThrows(IllegalArgumentException.class, () -> PSC.batchInsert(List.of(first, second, first)).into("items"));
        }

        @Test
        void testDuplicateKeysAreDetectedEvenWhenTheirValuesAreNull() {
            final Map<String, Object> first = Map.of("userId", 1, "label", "a");
            final Map<String, Object> second = new IdentityHashMap<>();
            second.put(new String("userId"), null);
            second.put(new String("userId"), null);
            for (final List<Map<String, Object>> rows : List.of(List.of(first, second), List.of(first, first, second))) {
                final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> PSC.batchInsert(rows));
                assertTrue(error.getMessage().contains("duplicate key"), error.getMessage());
            }
            assertThrows(IllegalArgumentException.class, () -> PSC.batchInsert(List.of(first, first, Map.of("userId", 3))));
            assertThrows(IllegalArgumentException.class, () -> PSC.batchInsert(List.of(first, first, Map.of("userId", 3, "other", "x"))));
        }
    }

    @Nested
    class BeanColumns {

        @Test
        void testAssignedNonInsertableIdComponentsRetainTheWritableComponent() {
            for (final CompositeKey row : List.of(new CompositeKey(7, 0, "tenant"), new CompositeKey(0, 4, "partition"))) {
                final SP single = PSC.insert(row).into("items").build();
                assertEquals("INSERT INTO items (local_id, label) VALUES (?, ?)", single.query());
                assertEquals(List.of(0L, row.label), single.parameters());
                assertEquals(single, PSC.batchInsert(List.of(row)).into("items").build());
            }

            final CompositeKey unset = new CompositeKey(0, 0, "unset");
            final CompositeKey assigned = new CompositeKey(8, 0, "assigned");
            final SP both = PSC.batchInsert(Arrays.asList(null, unset, null, assigned)).into("items").build();
            assertEquals("INSERT INTO items (local_id, label) VALUES (?, ?), (?, ?)", both.query());
            assertEquals(List.of(0L, "unset", 0L, "assigned"), both.parameters());
            assertEquals("INSERT INTO items (label) VALUES (?), (?)", PSC.batchInsert(List.of(unset, unset)).into("items").build().query());
        }

        @Test
        void testPositionalBatchKeepsSparseBeanColumnsAndMixedRowsInOrder() {
            final CompositeKey omitted = new CompositeKey(0, 0, "unset");
            final SP sparse = PSC.batchInsert(Collections.nCopies(80, omitted)).into("items").build();
            assertEquals("INSERT INTO items (label) VALUES (?)" + ", (?)".repeat(79), sparse.query());
            assertEquals(Collections.nCopies(80, "unset"), sparse.parameters());

            final CompositeKey assigned = new CompositeKey(0, 0, "assigned");
            assigned.setLocalId(3);
            final SP dense = PSC.batchInsert(List.of(omitted, assigned, omitted)).into("items").build();
            assertEquals("INSERT INTO items (local_id, label) VALUES (?, ?), (?, ?), (?, ?)", dense.query());
            assertEquals(List.of(0L, "unset", 3L, "assigned", 0L, "unset"), dense.parameters());

            final Map<String, Object> first = new LinkedHashMap<>();
            first.put("userId", 1);
            first.put("label", null);
            final List<Map<String, Object>> rows = List.of(first, Map.of("label", "two", "userId", 2),
                    Map.of("userId", Filters.QME, "label", Filters.expr("DEFAULT")),
                    Map.of("userId", new SubQuery("SELECT id FROM names WHERE name = ?", List.of("Bo")), "label", "three"), first);
            final SP mixed = PSC.batchInsert(rows).into("accounts").build();
            assertEquals("INSERT INTO accounts (user_id, label) VALUES (?, ?), (?, ?), (?, DEFAULT), ((SELECT id FROM names WHERE name = ?), ?), (?, ?)",
                    mixed.query());
            assertEquals(Arrays.asList(1, null, 2, "two", "Bo", "three", 1, null), mixed.parameters());
        }
    }

    @Nested
    class MapColumns {

        @Test
        void testMapRowsKeepFirstColumnOrderAndSnapshotNullsAndExpressions() {
            final Map<String, Object> first = new LinkedHashMap<>();
            first.put("userId", 1);
            first.put("roleId", Filters.expr("4 + 2"));
            first.put("label", "a");

            final Map<String, Object> second = new LinkedHashMap<>();
            second.put("label", null);
            second.put("roleId", new SubQuery("SELECT id FROM roles WHERE label = ?", List.of("guest")));
            second.put("userId", 2);

            final SqlBuilder builder = PSC.batchInsert(Arrays.asList(first, null, second, first));
            first.clear();
            second.clear();

            final SP result = builder.into("accounts").build();
            assertEquals("INSERT INTO accounts (user_id, role_id, label) VALUES (?, 4 + 2, ?), (?, (SELECT id FROM roles WHERE label = ?), ?), (?, 4 + 2, ?)",
                    result.query());
            assertEquals(Arrays.asList(1, "a", 2, "guest", null, 1, "a"), result.parameters());
        }

        @Test
        void testReadOnlyBatchRowsDistinguishNullValuesFromAbsentKeys() {
            final Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", 1);
            row.put("note", null);
            final SqlBuilder insert = PSC.batchInsert(List.of(row, row, row));
            final Map<String, Object> snapshot = new ArrayList<>(insert._propsList).getLast();
            assertEquals(row, snapshot);
            assertEquals(row.entrySet(), snapshot.entrySet());
            assertEquals(2, snapshot.size());
            assertTrue(snapshot.containsKey("note"));
            assertEquals("default", snapshot.getOrDefault("missing", "default"));
            assertThrows(UnsupportedOperationException.class, () -> snapshot.entrySet().iterator().next().setValue(0));
            row.clear();
            assertEquals(Arrays.asList(1, null, 1, null, 1, null), insert.into("t").build().parameters());
        }
    }

    @Nested
    class Bindings {

        @Test
        void testMixedFirstRowAndAllExpressionRowsKeepTheirParameterPositions() {
            final Map<String, Object> first = new LinkedHashMap<>();
            first.put("id", Filters.expr("DEFAULT"));
            first.put("value", new SubQuery("SELECT val FROM src WHERE id = ?", List.of(3)));
            final Map<String, Object> expressions = Map.of("value", Filters.QME, "id", Filters.expr("DEFAULT"));
            final Map<String, Object> bindings = Map.of("value", "last", "id", 9);
            final SP result = PSC.batchInsert(List.of(first, expressions, expressions, expressions, expressions, bindings)).into("items").build();

            assertEquals("INSERT INTO items (id, value) VALUES (DEFAULT, (SELECT val FROM src WHERE id = ?))" + ", (DEFAULT, ?)".repeat(4) + ", (?, ?)",
                    result.query());
            assertEquals(List.of(3, 9, "last"), result.parameters());

            final SP onlyExpressions = PSC.batchInsert(Collections.nCopies(10, expressions)).into("items").build();
            assertEquals(10, onlyExpressions.query().chars().filter(ch -> ch == '?').count());
            assertEquals(List.of(), onlyExpressions.parameters());
        }

        @Test
        void testWidePositionalBatchSpansPlaceholderCacheBlocks() {
            final Map<String, Object> row = new LinkedHashMap<>();
            final List<Object> bindings = new ArrayList<>();
            for (int i = 0; i < 1_003; i++) {
                row.put("v" + i, i);
            }
            for (int i = 0; i < 3; i++) {
                bindings.addAll(row.values());
            }
            final SP result = PSC.batchInsert(List.of(row, row, row)).into("t").build();
            final String markers = "(?" + ", ?".repeat(row.size() - 1) + ")";
            assertEquals("INSERT INTO t (" + String.join(", ", row.keySet()) + ") VALUES " + markers + (", " + markers).repeat(2), result.query());
            assertEquals(bindings, result.parameters());
        }

        @Test
        void testNamedParametersRetainRowNumbersAndColumnOrderAcrossLargeBatches() {
            final List<Map<String, Object>> rows = new ArrayList<>();
            final List<Object> bindings = new ArrayList<>();
            for (int i = 0; i < 1_000; i++) {
                final Map<String, Object> row = new LinkedHashMap<>();
                final String label = i % 3 == 0 ? null : "user" + i;
                if (i % 2 == 0) {
                    row.put("userId", i);
                    row.put("label", label);
                } else {
                    row.put("label", label);
                    row.put("userId", i);
                }
                rows.add(row);
                bindings.add(i);
                bindings.add(label);
            }
            final SP result = NSC.batchInsert(rows).into("accounts").build();
            assertTrue(result.query().startsWith("INSERT INTO accounts (user_id, label) VALUES (:userId_0, :label_0), (:userId_1, :label_1)"));
            assertTrue(result.query().endsWith("(:userId_999, :label_999)"));
            assertEquals(bindings, result.parameters());

            final SP positional = PSC.batchInsert(rows).into("accounts").build();
            assertEquals("INSERT INTO accounts (user_id, label) VALUES (?, ?)" + ", (?, ?)".repeat(rows.size() - 1), positional.query());
            assertEquals(bindings, positional.parameters());
        }
    }

    public static class CompositeKey {
        @ReadOnlyId
        private long tenantId;
        @Id
        @NonColumn
        private long partitionId;
        @Id
        private long localId;
        private String label;

        public CompositeKey() {
        }

        CompositeKey(final long tenantId, final long partitionId, final String label) {
            this.tenantId = tenantId;
            this.partitionId = partitionId;
            this.label = label;
        }

        public long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final long tenantId) {
            this.tenantId = tenantId;
        }

        public long getPartitionId() {
            return partitionId;
        }

        public void setPartitionId(final long partitionId) {
            this.partitionId = partitionId;
        }

        public long getLocalId() {
            return localId;
        }

        public void setLocalId(final long localId) {
            this.localId = localId;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    public static class Quantity {
        private Object qty;

        public Object getQty() {
            return qty;
        }

        public void setQty(final Object qty) {
            this.qty = qty;
        }
    }

    public static class ComputedId {
        private long reads;

        public long getId() {
            return ++reads;
        }

        public void setId(final long id) {
            reads = id;
        }
    }
}
