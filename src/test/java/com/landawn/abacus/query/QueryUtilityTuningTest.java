package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.query.condition.Or;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.NamingPolicy;

class QueryUtilityTuningTest {
    @Test
    void testSnakeCaseColumnsMatchTheNamingPolicyAtWordBoundaries() {
        for (final String name : List.of("firstName", "line2Total", "firstName2", "userNameValue", "user_id", "aBcDef", "userID", "URLValue", "a_Bc",
                "code1aName", "a__b", "lastX", "aB2c", "a2bc", "schémaNum")) {
            final String converted = NamingPolicy.SNAKE_CASE.convert(name);
            assertEquals(converted, QueryUtil.convertIdentifier(name, NamingPolicy.SNAKE_CASE), name);
            assertEquals("schema2." + converted, QueryUtil.convertIdentifier("schema2." + name, NamingPolicy.SNAKE_CASE), name);
            final StringBuilder sql = new StringBuilder("SELECT ");
            QueryUtil.appendSnakeCaseColumn(sql, name);
            assertEquals("SELECT " + converted, sql.toString(), name);
        }
    }

    @Test
    void testQualifiedNamesWithDigitsAndUnchangedSegments() {
        final String unchanged = "db01.schema2._table_3_.column_4";
        assertEquals(unchanged, QueryUtil.convertIdentifier(unchanged, NamingPolicy.SNAKE_CASE));
        assertEquals("db01.schema2.user_id.other_column", QueryUtil.convertIdentifier("db01.schema2.userId.other__column", NamingPolicy.SNAKE_CASE));
        assertEquals("db01.\"A.2\".first_name._code_3", QueryUtil.convertIdentifier("db01.\"A.2\".firstName._code_3", NamingPolicy.SNAKE_CASE));
    }

    @Test
    void testLeadingContentAndCommentsWithCustomSeparators() {
        final var custom = SqlParser.tokenizer(SqlParser.TokenizerConfig.builder().withSeparator("name").withSeparator(" +").build());
        for (final var tokenizer : List.of(SqlParser.tokenizer(), custom)) {
            assertTrue(QueryUtil.hasSqlTokenOutsideComments(tokenizer, "\u0000\u00a0 name /* outer /* inner */ tail */"));
            assertTrue(QueryUtil.hasSqlTokenOutsideComments(tokenizer, " +"));
            assertTrue(QueryUtil.hasSqlTokenOutsideComments(tokenizer, "-- first\n/* second */value"));
            assertFalse(QueryUtil.hasSqlTokenOutsideComments(tokenizer, " /* outer /* inner */ tail */ -- comment"));
            assertFalse(QueryUtil.hasSqlTokenOutsideComments(tokenizer, "\u0000\u00a0\u007f"));
            assertFalse(QueryUtil.hasSqlTokenOutsideComments(tokenizer, "# only a comment"));
        }
    }

    @Test
    void testWideQueriesKeepEnoughCapacityForTheNextBuild() {
        // Start with both pool slots empty, regardless of the queries run by earlier tests.
        final StringBuilder first = QueryUtil.borrowSqlBuffer();
        final StringBuilder second = QueryUtil.borrowSqlBuffer();
        try {
            final String[] columns = java.util.stream.IntStream.range(0, 700).mapToObj(i -> "column_" + i).toArray(String[]::new);
            final String sql = Dsl.PSC.select(columns).from("users").build().query();
            assertEquals("SELECT " + String.join(", ", columns) + " FROM users", sql);
            assertTrue(sql.length() > 8254);
            assertReusableSqlBuffer(sql);

            // A long initial fragment can change the subsequent growth steps. The text
            // fits even when the final append doubles the backing array past the limit.
            final StringBuilder bulk = QueryUtil.borrowSqlBuffer();
            bulk.append("x".repeat(9000)).append('y');
            final String text = bulk.toString();
            QueryUtil.recycleSqlBuffer(bulk);
            assertReusableSqlBuffer(text);
        } finally {
            QueryUtil.recycleSqlBuffer(second);
            QueryUtil.recycleSqlBuffer(first);
        }
    }

    private static void assertReusableSqlBuffer(final String sql) {
        final StringBuilder next = QueryUtil.borrowSqlBuffer();
        assertTrue(next.isEmpty());
        assertTrue(next.capacity() >= sql.length(), () -> "Capacity " + next.capacity() + " for " + sql.length() + " characters");
        assertTrue(next.capacity() <= 16 * 1024);
        next.append(sql);
        QueryUtil.recycleSqlBuffer(next);
        QueryUtil.recycleSqlBuffer(null);
        assertSame(next, QueryUtil.borrowSqlBuffer());
    }

    @Test
    void testProjectionLargerThanThePoolLimitAvoidsDoublingTheBuffer() {
        final StringBuilder first = QueryUtil.borrowSqlBuffer();
        final StringBuilder second = QueryUtil.borrowSqlBuffer();
        try {
            // At 1345 columns the projection still fits and the SELECT and FROM text takes it over the limit.
            for (final int count : new int[] { 1345, 1350, 1500 }) {
                final List<String> columns = java.util.stream.IntStream.range(0, count).mapToObj(i -> "column_" + i).toList();
                final SqlBuilder builder = Dsl.PSC.select(columns).from("t");
                final int capacity = builder._sb.capacity();
                final String sql = builder.build().query();
                assertEquals("SELECT " + String.join(", ", columns) + " FROM t", sql);
                assertTrue(sql.length() > 16 * 1024);
                assertTrue(capacity < sql.length() * 3 / 2, () -> "Capacity " + capacity + " for " + sql.length() + " characters");
            }
        } finally {
            QueryUtil.recycleSqlBuffer(second);
            QueryUtil.recycleSqlBuffer(first);
        }
    }

    @Test
    void testOversizedSqlBuffersAreDiscarded() {
        final StringBuilder oversized = QueryUtil.borrowSqlBuffer();
        oversized.append("x".repeat(65536));
        QueryUtil.recycleSqlBuffer(oversized);

        final StringBuilder first = QueryUtil.borrowSqlBuffer();
        final StringBuilder second = QueryUtil.borrowSqlBuffer();
        try {
            assertTrue(first.isEmpty());
            assertTrue(second.isEmpty());
            assertNotSame(oversized, first);
            assertNotSame(oversized, second);
            assertNotSame(first, second);
        } finally {
            QueryUtil.recycleSqlBuffer(second);
            QueryUtil.recycleSqlBuffer(first);
        }
    }

    @Test
    void testNestedBuildersAndParsingKeepExclusiveBuffers() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            final List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < 160; i++) {
                final String table = "table" + i;
                results.add(executor.submit(() -> {
                    for (int j = 0; j < 8; j++) {
                        final var outer = Dsl.PSC.select("*").from(table);
                        final var dynamic = DynamicQuery.builder();
                        dynamic.select().append("id");
                        dynamic.from().append(table);
                        dynamic.where().append("n = :n");
                        final var parsed = ParsedSql.parse(dynamic.build(), null);
                        assertEquals("SELECT id FROM " + table + " WHERE n = ?", parsed.parameterizedSql());
                        assertEquals(List.of("n"), parsed.namedParameters());
                        assertEquals("SELECT * FROM " + table + " WHERE id = ?", outer.where(Filters.eq("id", j)).build().query());
                    }
                }));
            }
            for (final Future<?> result : results) {
                result.get();
            }
        }
    }

    @Test
    void testAffectedSortItemsKeepTheirPositionsAcrossCommentsAndNestedCalls() {
        final String first = "COALESCE(a, IF(b, '#', c)) /* #, */ -- #,\n";
        final String source = first + ", #lost\n DESC, lastName";
        final String rendered = first + ", DESC, last_name";
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(source, rendered, true));
        assertEquals("Each GROUP BY or ORDER BY item must contain more than comments: " + rendered, failure.getMessage());

        // A direction can itself be a column name in an item unaffected by stripping.
        QueryUtil.checkRenderedSortItems(first + ", DESC, name # tail", first + ", DESC, name", true);
        QueryUtil.checkRenderedSortItems("DESC, userName", "DESC, user_name");
    }

    @Test
    void testAllEqualMissingCollectionHasNoDefaultPrimitiveId() {
        for (final Account account : List.of(new Account(), new Account().setDevices(List.of()))) {
            final var predicate = Filters.allEqual(account, List.of("devices.id"));
            assertEquals("((devices.id IS NULL))", predicate.toString());
            assertTrue(predicate.parameters().isEmpty());
        }
    }

    @Test
    void testAllEqualRejectsAnEntityWithoutSelectableProperties() {
        final TransientRow row = new TransientRow();
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> Filters.allEqual(row));
        assertTrue(failure.getMessage().contains("no selectable property"), failure.getMessage());
        assertEquals(failure.getMessage(), assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(row))).getMessage());
    }

    @Test
    void testAlternativeQuotesDoNotHideAnOpenComment() {
        for (final String literal : List.of("q'[it's]'", "nQ'(it's)'", "'''it's'''", "\"\"\"a\"b\"\"\"")) {
            final String line = literal + " -- tail";
            final String block = literal + " /* tail " + literal.charAt(literal.length() - 1);
            assertEquals(line + "\n", QueryUtil.terminateLineComment(line));
            assertEquals(line + "\n", QueryUtil.terminateLineComment(line + "\n"));
            assertTrue(QueryUtil.hasUnterminatedBlockComment(block), block);
            assertFalse(QueryUtil.hasUnterminatedBlockComment(block + " */"), block);
        }
    }

    @Test
    void testBothOverloadsSnapshotExternalRowsOnce() {
        final SnapshotCollection<Object> inferredRows = new SnapshotCollection<>(Arrays.asList(null, new Row(7), null));
        final SnapshotCollection<Object> explicitRows = new SnapshotCollection<>(Arrays.asList(null, new Row(7), null));
        final SnapshotCollection<String> names = new SnapshotCollection<>(List.of("id"));

        assertEquals(List.of(7), Filters.anyOfAllEqual(inferredRows).parameters());
        assertEquals(List.of(7), Filters.anyOfAllEqual(explicitRows, names).parameters());
        assertEquals(1, inferredRows.snapshots);
        assertEquals(1, explicitRows.snapshots);
        assertEquals(1, names.snapshots);
    }

    @Test
    void testCastTypeModifiersAndSubscriptsDistinguishAliasesFromIndexes() {
        assertEquals("(scores:: numeric (10, 2)[])[my_index]", QueryUtil.convertPropName("(scores:: numeric (10, 2)[])[myIndex]", NamingPolicy.SNAKE_CASE));
        assertEquals("(scores:: myType[])[my_index]", QueryUtil.convertPropName("(scores:: myType[])[myIndex]", NamingPolicy.SNAKE_CASE));
        assertEquals("(foo(bar)[])[MyAlias]", QueryUtil.convertPropName("(foo(bar)[])[MyAlias]", NamingPolicy.SNAKE_CASE));
        assertEquals("\"Column\"x + first_name", QueryUtil.convertPropName("\"Column\"x + firstName", NamingPolicy.SNAKE_CASE));
    }

    @Test
    void testCommentReadingsIgnoreAnIrrelevantTailAfterTheLastOpener() {
        final String tail = "x".repeat(65_536);
        final String prefix = "/* \\ \r # [ --x $$x$$ */ /* done */ ";
        assertFalse(QueryUtil.hasUnterminatedBlockComment(prefix + tail));
        assertTrue(QueryUtil.hasUnterminatedBlockComment(prefix + tail + " /* unfinished"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("/* complete */ " + tail + " ' [ # -- $$"));
    }

    @Test
    void testEntityAndPropertyValidationRetainTheirPrecedence() {
        assertEquals("All specified entities/maps are null.",
                assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(null, null))).getMessage());
        assertEquals("All specified entities are null.",
                assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(null, null), null)).getMessage());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(), null)).getMessage().contains("entities"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(new Row(1), Map.of("id", 2)), null)).getMessage()
                .contains("maps require the map overload"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(List.of(new NoProperties(), Map.of("id", 2)))).getMessage()
                .contains("NoProperties"));
    }

    @Test
    void testEveryRowsMetadataIsCheckedBeforeAnyGetter() {
        final AtomicInteger reads = new AtomicInteger();
        final Row first = new Row(7);
        first.onRead = reads::incrementAndGet;
        assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(null, first, null, new MissingId()), List.of("id")));
        assertEquals(0, reads.get());
        assertThrows(IllegalArgumentException.class, () -> Filters.anyOfAllEqual(Arrays.asList(null, first, null, Map.of("id", 9))));
        assertEquals(0, reads.get());
        assertEquals(List.of(7), Filters.anyOfAllEqual(List.of(first), List.of("id")).parameters());
        assertEquals(1, reads.get());
    }

    @Test
    void testGetterCallbacksCannotChangeOwnedRowAndNameSnapshots() {
        final List<Object> rows = new ArrayList<>();
        final List<String> names = new ArrayList<>(List.of("id"));
        final Row first = new Row(7);
        first.onRead = () -> {
            rows.clear();
            rows.add(Map.of("invalid", 1));
            names.clear();
            names.add("missing");
        };
        rows.add(first);
        rows.add(null);
        rows.add(new OtherRow(9));

        assertEquals(List.of(7, 9), Filters.anyOfAllEqual(rows, names).parameters());
        assertEquals(List.of("missing"), names);
    }

    @Test
    void testLastOpenerInsideQuotedRegionsUsesDialectCommentRules() {
        assertTrue(QueryUtil.hasUnterminatedBlockComment("'a\\'/*'"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("$$'$$ /* x '"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("$$'a /* x '"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("/* a */ \"/*\""));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("[a/*b]"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("a # it's\n/* x 'y'"));
        // The apostrophe belongs to an H2 line comment or an Oracle literal. It cannot hide the next opener.
        assertTrue(QueryUtil.hasUnterminatedBlockComment("a // it's\n/* x 'y'"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("n = q'[it's]' /* x '"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("a // it's\n/* x 'y' */"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("n = q'[it's]' /* x ' */"));
    }

    @Test
    void testMisalignedDollarQuotedSubscriptIsCopiedVerbatim() {
        final String source = "items[$$a'b$$]";
        final StringBuilder rendered = new StringBuilder();
        // If custom tokens cannot be located, converting only a guessed prefix could corrupt the literal.
        final int start = QueryUtil.appendRawExpression(rendered, source, List.of("other[$$a'b$$]"), SqlParser.tokenizer(), false, word -> "converted",
                word -> "converted");
        assertEquals(0, start);
        assertEquals(source, rendered.toString());
    }

    @Test
    void testMySqlSortModifiersSeparatedByCommentsStillNeedAKey() {
        for (final String trivia : List.of("/* note */", "-- note\n", "# note\n")) {
            final String rendered = "id, ASC NULLS " + trivia + " FIRST";
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems("id, #lost\n ASC NULLS FIRST", rendered, true), trivia);
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(null, "id, " + trivia + " DESC", true), trivia);
            QueryUtil.checkRenderedSortItems(null, "id, " + trivia + " lastName DESC", true);
        }
        for (final String comment : List.of("/* unfinished", "-- trailing", "# trailing")) {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(null, "id, " + comment, true), comment);
        }
        QueryUtil.checkRenderedSortItems(null, "NULLS, NULLS + 1, NULLS other, col--1, #{x, jdbcType=INTEGER}", true);
    }

    @Test
    void testOnlyCompleteMyBatisMarkersProtectSortItemCommas() {
        for (final String marker : List.of("#{id}", "#{ id, jdbcType=INTEGER}", "#{x}#{y, jdbcType=VARCHAR}")) {
            QueryUtil.checkRenderedSortItems(marker + ", desc, name # tail", marker + ", desc, name");
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(marker + ", #gone\n DESC", marker + ", DESC"), marker);
        }
        for (final String malformed : List.of("#{id", "#{ ", "#{a, #{b}")) {
            assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkRenderedSortItems(malformed + ", DESC"), malformed);
        }
    }

    @Test
    void testPatternRequiresAValueForAValidProperty() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> Filters.contains("name", null)).getMessage().contains("propValue"));
    }

    @Test
    void testSkipsStillReadPastTheLastOpenerToFindClosers() {
        final String tail = "x".repeat(4096);
        assertFalse(QueryUtil.hasUnterminatedBlockComment("'/*" + tail + "'"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("'/*" + tail));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("\"/*" + tail + "\""));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("/* outer /* inner " + tail + " */ */"));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("/* outer /* inner " + tail + " */"));
        assertFalse(QueryUtil.hasUnterminatedBlockComment("-- /*" + tail));
        assertTrue(QueryUtil.hasUnterminatedBlockComment("--x /*" + tail));
    }

    @Test
    void testSortDiagnosticsRetainExactMessagesAndPairOrder() {
        assertEquals("SortDirection for 'first' must not be null",
                assertThrows(IllegalArgumentException.class, () -> Filters.orderBy("first", null, " ", SortDirection.ASC)).getMessage());
        assertEquals("Property name must not be null, empty, or blank",
                assertThrows(IllegalArgumentException.class, () -> Filters.groupBy(" ", null, "last", SortDirection.ASC)).getMessage());
        assertEquals("SortDirection for 'last' must not be null",
                assertThrows(IllegalArgumentException.class, () -> Filters.groupBy("first", SortDirection.ASC, "last", null)).getMessage());
    }

    @Test
    void testSparseEntityBatchesPreserveOrderAndMixedRuntimeClasses() {
        final List<Object> rows = new ArrayList<>(Collections.nCopies(65_536, null));
        rows.set(17, new Row(7));
        rows.set(65_535, new OtherRow(9));

        final Or inferred = Filters.anyOfAllEqual(rows);
        final Or explicit = Filters.anyOfAllEqual(rows, List.of("id"));
        assertEquals(List.of(7, 9), inferred.parameters());
        assertEquals(inferred.parameters(), explicit.parameters());
        assertEquals(inferred.toString(), explicit.toString());
        assertNull(rows.get(0));
    }

    public static class Row {
        private int value;
        private Runnable onRead;

        public Row() {
        }

        Row(final int id) {
            value = id;
        }

        public int getId() {
            if (onRead != null) {
                onRead.run();
            }
            return value;
        }

        public void setId(final int id) {
            value = id;
        }
    }

    public static class OtherRow {
        private int id;

        public OtherRow() {
        }

        OtherRow(final int id) {
            this.id = id;
        }

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    public static class MissingId {
        public int getOther() {
            return 1;
        }

        public void setOther(final int value) {
        }
    }

    public static class NoProperties {
    }

    public static class TransientRow {
        @Transient
        public int id;
    }

    private static final class SnapshotCollection<T> extends AbstractCollection<T> {
        private final List<T> values;
        private int snapshots;

        SnapshotCollection(final Collection<T> values) {
            this.values = new ArrayList<>(values);
        }

        @Override
        public Object[] toArray() {
            if (++snapshots != 1) {
                throw new AssertionError("External collection snapshotted more than once");
            }
            return values.toArray();
        }

        @Override
        public Iterator<T> iterator() {
            throw new AssertionError("Read the owned snapshot rather than revisiting the external collection");
        }

        @Override
        public int size() {
            return values.size();
        }
    }
}
