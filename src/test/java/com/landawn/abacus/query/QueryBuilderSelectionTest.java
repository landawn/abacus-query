package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.OperationType;

class QueryBuilderSelectionTest {

    @Test
    void testFromOverloadsRetainTheCollectionHookForSubclasses() {
        class TrackingFrom extends SqlBuilder {
            int calls;

            TrackingFrom() {
                super(Dsl.PSC.sqlDialect());
                _op = OperationType.QUERY;
                _propOrColumnNames = List.of("*");
            }

            @Override
            public SqlBuilder from(final Collection<String> tables) {
                calls++;
                final List<String> rewritten = new ArrayList<>(tables);
                rewritten.set(0, "renamed");
                return super.from(rewritten);
            }
        }

        final TrackingFrom byArray = new TrackingFrom();
        final String[] tables = { "original", "second" };
        assertEquals("SELECT * FROM renamed, second", byArray.from(tables).build().query());
        assertEquals(1, byArray.calls);
        assertArrayEquals(new String[] { "original", "second" }, tables);

        final TrackingFrom byEntity = new TrackingFrom();
        assertEquals("SELECT * FROM renamed, second", byEntity.from(WideRoot.class, List.of(tables)).build().query());
        assertEquals(1, byEntity.calls);
    }

    @Test
    void testWideProjectionKeepsTheSmallProjectionRootSemanticsAndOrder() {
        final BeanInfo info = ParserUtil.getBeanInfo(WideRoot.class);
        assertTrue(info.subEntityPropNameList.size() >= 8);
        final List<String> candidates = Arrays.asList("id", "left", " left ", "LEFT", "left.id", "LEFT.id", "right", "RIGHT", "right.id", "right.id.deep",
                "\u2007right\u202F", "right AS r", "left + right", "*", "count(*)", "excluded", "self", " id ", null, "", ".");

        for (final NamingPolicy policy : NamingPolicy.values()) {
            for (final String first : candidates) {
                for (final String second : candidates) {
                    final List<String> narrow = Arrays.asList(first, second);
                    final List<String> wide = new ArrayList<>();
                    for (int repeat = 0; repeat < 16; repeat++) {
                        wide.addAll(narrow);
                    }
                    final Map<?, ?> expected = listedRoots(info, narrow, policy);
                    final Map<?, ?> actual = listedRoots(info, wide, policy);
                    assertEquals(expected, actual, () -> policy + ": " + narrow);
                    assertEquals(new ArrayList<>(expected.keySet()), new ArrayList<>(actual.keySet()), () -> policy + ": " + narrow);
                }
            }
        }
    }

    @Test
    void testWidePublicSelectionsKeepMappedRootsNestedDependenciesAndDuplicateTableRejection() {
        assertEquals("selection_root", fromClause("left"));
        assertEquals("selection_root", fromClause(" left\u3000"));
        assertEquals("selection_root, selection_child c", fromClause("LEFT"));
        assertEquals("selection_root, selection_child c", fromClause("left.id"));
        assertEquals("selection_root, selection_child c", fromClause("\u2007right\u202F"));
        assertEquals("selection_root, selection_child c", fromClause("excluded"));
        assertEquals("selection_root", fromClause("self"));

        final List<String> mixed = wide("left");
        mixed.add("left.id");
        assertEquals("selection_root, selection_child c",
                AbstractQueryBuilder.getFromClause(List.of(Selection.builder(WideRoot.class).includedPropNames(mixed).build()), NamingPolicy.SNAKE_CASE));

        final List<String> duplicates = wide("right");
        duplicates.add("other0.id");
        assertThrows(IllegalArgumentException.class, () -> AbstractQueryBuilder
                .getFromClause(List.of(Selection.builder(WideRoot.class).includedPropNames(duplicates).build()), NamingPolicy.SNAKE_CASE));

        final List<String> projected = wide("left");
        final String expectedColumns = String.join(", ", Collections.nCopies(31, "id AS \"id\"")) + ", left AS \"left\"";
        assertEquals("SELECT " + expectedColumns + " FROM selection_root",
                Dsl.PSC.selectFrom(Selection.builder(WideRoot.class).includedPropNames(projected).build()).build().query());
    }

    @Test
    void testDirectionalArraysKeepVirtualDispatchAndAnIndependentMutableArrayList() {
        for (int variant = 0; variant < 4; variant++) {
            final String[] input = { "first", "second" };
            final TrackingBuilder builder = new TrackingBuilder();
            builder.from("t");
            applyDirection(builder, input, variant);
            assertArrayEquals(new String[] { "first", "second" }, input);
            assertEquals(ArrayList.class, builder.received.getClass());
            assertEquals(1, builder.calls);
            final String clause = variant < 2 ? "GROUP BY" : "ORDER BY";
            final String direction = variant % 2 == 0 ? "ASC" : "DESC";
            assertEquals("SELECT * FROM t " + clause + " changed " + direction + ", second " + direction + ", extra " + direction, builder.build().query());
            builder.received.clear();
            assertThrows(IllegalStateException.class, () -> builder.orderByAsc((String[]) null));
            assertEquals(1, builder.calls);
        }
    }

    @Test
    void testNullDirectionalArraysRemainMutableForOverridesAndBuiltInValidationCanRetry() {
        for (int variant = 0; variant < 4; variant++) {
            final TrackingBuilder builder = new TrackingBuilder();
            builder.from("t");
            applyDirection(builder, null, variant);
            assertEquals(List.of("extra"), builder.received);
            builder.build();
        }

        final SqlBuilder builder = Dsl.PSC.select("*").from("t");
        assertThrows(IllegalArgumentException.class, () -> builder.orderByAsc((String[]) null));
        assertThrows(IllegalArgumentException.class, () -> builder.orderByAsc(new String[] { "id", null }));
        assertEquals("SELECT * FROM t ORDER BY id ASC, name ASC", builder.orderByAsc("id", "name").build().query());
    }

    private static Map<String, Class<?>> listedRoots(final BeanInfo info, final Collection<String> selections, final NamingPolicy policy) {
        return AbstractQueryBuilder.listedSubEntityProps(WideRoot.class, info, info.subEntityPropNameList, selections, policy, null, Dsl.PSC.sqlDialect(),
                true);
    }

    private static String fromClause(final String item) {
        return AbstractQueryBuilder.getFromClause(List.of(Selection.builder(WideRoot.class).includedPropNames(wide(item)).build()), NamingPolicy.SNAKE_CASE);
    }

    private static List<String> wide(final String item) {
        final List<String> values = new ArrayList<>(Collections.nCopies(31, "id"));
        values.add(item);
        return values;
    }

    private static void applyDirection(final SqlBuilder builder, final String[] values, final int variant) {
        switch (variant) {
            case 0 -> builder.groupByAsc(values);
            case 1 -> builder.groupByDesc(values);
            case 2 -> builder.orderByAsc(values);
            case 3 -> builder.orderByDesc(values);
            default -> throw new AssertionError(variant);
        }
    }

    private static final class TrackingBuilder extends SqlBuilder {
        private List<String> received;
        private int calls;

        TrackingBuilder() {
            super(Dsl.PSC.sqlDialect());
            _op = OperationType.QUERY;
            _propOrColumnNames = List.of("*");
        }

        private void inspect(final Collection<String> values) {
            received = (List<String>) values;
            calls++;
            if (!received.isEmpty()) {
                received.set(0, "changed");
            }
            received.add("extra");
        }

        @Override
        public SqlBuilder groupBy(final Collection<String> values, final SortDirection direction) {
            inspect(values);
            return super.groupBy(values, direction);
        }

        @Override
        public SqlBuilder orderBy(final Collection<String> values, final SortDirection direction) {
            inspect(values);
            return super.orderBy(values, direction);
        }
    }

    @Table(name = "selection_root", nonColumnFields = { "excluded" })
    public static class WideRoot {
        private int id;
        @Column("left")
        private int leftId;
        private Child left;
        private Child right;
        private Child other0;
        private Child other1;
        private Child other2;
        private Child other3;
        private Child excluded;
        private WideRoot self;

        public int getId() {
            return id;
        }

        public void setId(final int value) {
            id = value;
        }

        public int getLeftId() {
            return leftId;
        }

        public void setLeftId(final int value) {
            leftId = value;
        }

        public Child getLeft() {
            return left;
        }

        public void setLeft(final Child value) {
            left = value;
        }

        public Child getRight() {
            return right;
        }

        public void setRight(final Child value) {
            right = value;
        }

        public Child getOther0() {
            return other0;
        }

        public void setOther0(final Child value) {
            other0 = value;
        }

        public Child getOther1() {
            return other1;
        }

        public void setOther1(final Child value) {
            other1 = value;
        }

        public Child getOther2() {
            return other2;
        }

        public void setOther2(final Child value) {
            other2 = value;
        }

        public Child getOther3() {
            return other3;
        }

        public void setOther3(final Child value) {
            other3 = value;
        }

        public Child getExcluded() {
            return excluded;
        }

        public void setExcluded(final Child value) {
            excluded = value;
        }

        public WideRoot getSelf() {
            return self;
        }

        public void setSelf(final WideRoot value) {
            self = value;
        }
    }

    @Table(name = "selection_child", alias = "c")
    public static class Child {
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int value) {
            id = value;
        }
    }
}
