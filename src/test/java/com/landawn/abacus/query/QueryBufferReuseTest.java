package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

class QueryBufferReuseTest extends TestBase {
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

    @ParameterizedTest(name = "{0} columns")
    @ValueSource(ints = { 1345, 1350, 1500 })
    void testProjectionLargerThanThePoolLimitAvoidsDoublingTheBuffer(final int count) {
        final StringBuilder first = QueryUtil.borrowSqlBuffer();
        final StringBuilder second = QueryUtil.borrowSqlBuffer();
        try {
            // At 1345 columns the projection still fits and the SELECT and FROM text takes it over the limit.
            final List<String> columns = IntStream.range(0, count).mapToObj(i -> "column_" + i).toList();
            final SqlBuilder builder = Dsl.PSC.select(columns).from("t");
            final int capacity = builder._sb.capacity();
            final String sql = builder.build().query();
            assertEquals("SELECT " + String.join(", ", columns) + " FROM t", sql);
            assertTrue(sql.length() > 16 * 1024);
            assertTrue(capacity < sql.length() * 3 / 2, () -> "Capacity " + capacity + " for " + sql.length() + " characters");
        } finally {
            QueryUtil.recycleSqlBuffer(second);
            QueryUtil.recycleSqlBuffer(first);
        }
    }

    @Test
    void testWideQueriesKeepEnoughCapacityForTheNextBuild() {
        // Start with both pool slots empty, regardless of the queries run by earlier tests.
        final StringBuilder first = QueryUtil.borrowSqlBuffer();
        final StringBuilder second = QueryUtil.borrowSqlBuffer();
        try {
            final String[] columns = IntStream.range(0, 700).mapToObj(i -> "column_" + i).toArray(String[]::new);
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

    @Test
    void testPlaceholderCapacityIncludesTheLineEndWithoutAllocatingTheBuffer() throws ReflectiveOperationException {
        final var length = DynamicQuery.ClauseBuilder.class.getDeclaredMethod("framedLength", String.class);
        length.setAccessible(true);
        final int maximum = Integer.MAX_VALUE - 8;
        final long surrounding = maximum - 4L - 3L;
        assertEquals(maximum, QueryUtil.checkPlaceholderLength(2, surrounding + (long) length.invoke(null, "abc")));
        assertThrows(IllegalArgumentException.class, () -> QueryUtil.checkPlaceholderLength(2, surrounding + (long) length.invoke(null, "--x")));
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
}
