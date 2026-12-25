package com.landawn.abacus.query;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

class QueryBuilderLexicalReadingTest {

    @Test
    void testFiniteLexicalPlansKeepReadingOrderAndAllFailClosedVariants() throws Exception {
        final SqlBuilder owner = Dsl.PSC.select("id").from("t");
        final SqlBuilder postgres = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("PostgreSQL")).build())
                .select("id")
                .from("t");
        final SqlBuilder mysql = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("MySQL")).build())
                .select("id")
                .from("t");
        try {
            final String allFlags = "##t 'C:\\x' $$v$$ \"q\\\"z\"\r x";
            final Object[] base = readings(owner, allFlags, true, true);
            assertArrayEquals(new int[] { 2, 0, 18, 7, 5, 23 }, flags(base));
            assertSame(base, readings(owner, "##other 'D:\\' $$other$$", true, true));
            final Method failClosed = method("withFailClosedVariants", base.getClass(), String.class);
            // Paths and escaped backslashes cannot change where a quoted token ends.
            assertArrayEquals(new int[] { 2, 0, 18 }, flags(readings(owner, "##other 'D:\\y' $$other$$", true, true)));
            assertArrayEquals(new int[] { 2 }, flags(readings(owner, "'C:\\\\' + \"x\"", true, true)));
            assertSame(base, failClosed.invoke(null, base, "\"C:\\x\""));
            final Object[] expanded = (Object[]) failClosed.invoke(null, base, allFlags);
            assertArrayEquals(new int[] { 2, 0, 18, 7, 3, 5, 1, 23, 19, 10, 8, 26, 15, 11, 13, 9, 31, 27 }, flags(expanded));
            assertArrayEquals(new int[] { 10, 8, 26, 15, 13, 31 },
                    flags((Object[]) method("withLineFeedOnlyLineComments", base.getClass()).invoke(null, (Object) base)));
            assertArrayEquals(new int[] { 2, 18 }, flags(readings(postgres, allFlags, false, true)));
            assertArrayEquals(new int[] { 2, 18, 3, 19 }, flags(readings(postgres, allFlags, true, true)));
            final Object[] mysqlBase = readings(mysql, allFlags, true, true);
            assertArrayEquals(new int[] { 5 }, flags(mysqlBase));
            assertArrayEquals(new int[] { 5, 1, 13, 9 }, flags((Object[]) failClosed.invoke(null, mysqlBase, allFlags)));
            final Object[] trailing = (Object[]) method("trailingLineCommentReadings", String.class, boolean.class).invoke(null, allFlags, false);
            assertArrayEquals(new int[] { 0, 2, 5, 1, 7, 3, 8, 10, 13, 9, 15, 11 }, flags(trailing));
            assertArrayEquals(new int[] { 2, 0, 18, 7, 5, 23 }, flags(base));
        } finally {
            owner.build();
            postgres.build();
            mysql.build();
        }
    }

    @Test
    void testLexicalHelpersWidenPlansWithoutChangingThem() throws Exception {
        final SqlBuilder owner = Dsl.PSC.select("id").from("t");
        try {
            final Object[] base = readings(owner, "##t 'C:\\' $$v$$", true, true);
            final Object[] original = base.clone();
            final Method lfOnly = method("withLineFeedOnlyLineComments", base.getClass());
            final Method failClosed = method("withFailClosedVariants", base.getClass(), String.class);
            final String ansi = "\"C:\\\"";

            assertArrayEquals(new int[] { 10, 8, 26, 15, 13, 31 }, flags((Object[]) lfOnly.invoke(null, (Object) base)));
            assertArrayEquals(new int[] { 2, 0, 18, 7, 3, 5, 1, 23, 19 }, flags((Object[]) failClosed.invoke(null, base, ansi)));
            assertArrayEquals(new int[] { 2, 0, 18, 7, 5, 23, 10, 8, 26, 15, 13, 31 }, flags((Object[]) failClosed.invoke(null, base, "\r")));
            assertArrayEquals(new int[] { 2, 0, 18, 7, 3, 5, 1, 23, 19, 10, 8, 26, 15, 11, 13, 9, 31, 27 },
                    flags((Object[]) failClosed.invoke(null, base, ansi + '\r')));

            final Object[] empty = Arrays.copyOf(base, 0);
            assertEquals(0, ((Object[]) lfOnly.invoke(null, (Object) empty)).length);
            assertSame(empty, failClosed.invoke(null, empty, "plain"));
            for (final String sql : List.of(ansi, "\r", ansi + '\r')) {
                assertEquals(0, ((Object[]) failClosed.invoke(null, empty, sql)).length);
            }
            assertArrayEquals(original, base);
        } finally {
            owner.build();
        }
    }

    @Test
    void testLexicalHelpersPreserveComposedPlanOrder() throws Exception {
        final SqlBuilder owner = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("MySQL")).build())
                .select("id")
                .from("t");
        try {
            final Object[] base = readings(owner, "t", true, true);
            final Method lfOnly = method("withLineFeedOnlyLineComments", base.getClass());
            final Method failClosed = method("withFailClosedVariants", base.getClass(), String.class);
            final String ansi = "\"C:\\\"";
            final Object[] lf = (Object[]) lfOnly.invoke(null, (Object) base);
            final Object[] expanded = (Object[]) failClosed.invoke(null, base, ansi + '\r');
            final Object[] lfSnapshot = lf.clone();
            final Object[] expandedSnapshot = expanded.clone();

            assertArrayEquals(new int[] { 13 }, flags((Object[]) lfOnly.invoke(null, (Object) lf)));
            assertArrayEquals(new int[] { 13, 9, 13, 9 }, flags((Object[]) failClosed.invoke(null, lf, ansi + '\r')));
            assertArrayEquals(new int[] { 13, 9, 13, 9 }, flags((Object[]) lfOnly.invoke(null, (Object) expanded)));
            assertArrayEquals(new int[] { 5, 1, 1, 13, 9, 9 }, flags((Object[]) failClosed.invoke(null, expanded, ansi)));
            assertArrayEquals(new int[] { 5, 1, 13, 9, 13, 9, 13, 9 }, flags((Object[]) failClosed.invoke(null, expanded, "\r")));
            // Existing LF-only and ANSI variants are retained, including duplicates, when widening a derived plan again.
            assertArrayEquals(new int[] { 5, 1, 1, 13, 9, 9, 13, 9, 9, 13, 9, 9 }, flags((Object[]) failClosed.invoke(null, expanded, ansi + '\r')));

            assertArrayEquals(new int[] { 5 }, flags(base));
            assertArrayEquals(lfSnapshot, lf);
            assertArrayEquals(expandedSnapshot, expanded);
        } finally {
            owner.build();
        }
    }

    private static Object[] readings(final SqlBuilder owner, final String sql, final boolean explicitBackslash, final boolean defaultHash) throws Exception {
        return (Object[]) method("lexicalReadings", String.class, boolean.class, boolean.class).invoke(owner, sql, explicitBackslash, defaultHash);
    }

    private static int[] flags(final Object[] readings) throws Exception {
        final int[] result = new int[readings.length];
        final String[] accessors = { "backslashEscapes", "hashPairTokens", "doubleQuotedBackslashEscapes", "lineFeedOnlyLineComments", "dollarQuotes" };
        for (int i = 0; i < readings.length; i++) {
            for (int bit = 0; bit < accessors.length; bit++) {
                final Method accessor = readings[i].getClass().getDeclaredMethod(accessors[bit]);
                accessor.setAccessible(true);
                if ((boolean) accessor.invoke(readings[i])) {
                    result[i] |= 1 << bit;
                }
            }
        }
        return result;
    }

    private static Method method(final String name, final Class<?>... types) throws Exception {
        final Method method = AbstractQueryBuilder.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method;
    }
}
