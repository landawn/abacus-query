package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.NamingPolicy;

public class AbstractBetweenTest extends TestBase {

    /**
     * A blank SqlExpression bound would render a truncated {@code p BETWEEN  AND 5}; it is rejected at construction.
     */
    @Test
    void testBlankSqlExpressionBoundIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("p", Filters.expr(""), 5));
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("p", 1, Filters.expr("   ")));
        assertThrows(IllegalArgumentException.class, () -> Filters.between("p", Filters.expr(" "), 5));

        assertEquals("p BETWEEN CURRENT_DATE AND 5", new TestAbstractBetween("p", Filters.expr("CURRENT_DATE"), 5).toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testConstructorRejectsNullBounds() {
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("score", null, 100));
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("score", 0, null));
    }

    @Test
    void testDefaultConstructor_EmptyState() {
        final EmptyAbstractBetween left = new EmptyAbstractBetween();
        final EmptyAbstractBetween right = new EmptyAbstractBetween();

        assertNull(left.propName());
        assertNull(left.minValue());
        assertNull(left.maxValue());
        assertTrue(left.parameters().isEmpty());
        assertEquals(left, right);
        assertEquals(left.hashCode(), right.hashCode());
    }

    @Test
    void testDefaultConstructorToString() {
        final EmptyAbstractBetween condition = new EmptyAbstractBetween();

        final String sql = condition.toSql(NamingPolicy.NO_CHANGE);

        assertNotNull(sql);
    }

    @Test
    void testEquals() {
        final TestAbstractBetween left = new TestAbstractBetween("age", 18, 65);
        final TestAbstractBetween right = new TestAbstractBetween("age", 18, 65);

        assertEquals(left, right);
    }

    @Test
    void testEquals_DifferentValues() {
        final TestAbstractBetween left = new TestAbstractBetween("age", 18, 65);
        final TestAbstractBetween right = new TestAbstractBetween("age", 18, 70);

        assertNotEquals(left, right);
    }

    /**
     * Array bounds compare by content (N.deepEquals), consistent with the N.deepHashCode-based hash. Each
     * constructor snapshots its bounds, so even the same array instance reused across two conditions must
     * still compare equal. Fails on a shallow, identity-based equals.
     */
    @Test
    void testEquals_SameArrayInstanceReusedAcrossConditions() {
        final byte[] shared = { 1 };
        final TestAbstractBetween a = new TestAbstractBetween("p", shared, shared);
        final TestAbstractBetween b = new TestAbstractBetween("p", shared, shared);

        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(new TestAbstractBetween("p", new byte[] { 1 }, new byte[] { 2 }), new TestAbstractBetween("p", new byte[] { 1 }, new byte[] { 3 }));

        final TestAbstractBetween nested1 = new TestAbstractBetween("p", new Object[] { new int[] { 1 } }, new Object[] { new int[] { 2 } });
        final TestAbstractBetween nested2 = new TestAbstractBetween("p", new Object[] { new int[] { 1 } }, new Object[] { new int[] { 2 } });
        assertEquals(nested1, nested2);
        assertEquals(nested1.hashCode(), nested2.hashCode());
    }

    @Test
    void testGetMaxValue() {
        final TestAbstractBetween condition = new TestAbstractBetween("age", 18, 65);

        assertEquals(Integer.valueOf(65), condition.maxValue());
    }

    @Test
    void testGetMinValue() {
        final TestAbstractBetween condition = new TestAbstractBetween("age", 18, 65);

        assertEquals(Integer.valueOf(18), condition.minValue());
    }

    @Test
    void testGetPropName() {
        final TestAbstractBetween condition = new TestAbstractBetween("age", 18, 65);

        assertEquals("age", condition.propName());
    }

    @Test
    void testHashCode() {
        final TestAbstractBetween left = new TestAbstractBetween("age", 18, 65);
        final TestAbstractBetween right = new TestAbstractBetween("age", 18, 65);

        assertEquals(left.hashCode(), right.hashCode());
    }

    @Test
    void testHashCode_ArrayBoundsMatchEquals() {
        final TestAbstractBetween left = new TestAbstractBetween("payload", new byte[] { 1 }, new byte[] { 2 });
        final TestAbstractBetween right = new TestAbstractBetween("payload", new byte[] { 1 }, new byte[] { 2 });

        assertEquals(left, right);
        assertEquals(left.hashCode(), right.hashCode());
    }

    @Test
    void testHashCode_DifferentValues() {
        final TestAbstractBetween left = new TestAbstractBetween("age", 18, 65);
        final TestAbstractBetween right = new TestAbstractBetween("age", 21, 65);

        assertNotEquals(left.hashCode(), right.hashCode());
    }

    @Test
    void testMutableArrayBoundsAreSnapshottedAndDefensivelyExposed() {
        final byte[] min = { 1 };
        final byte[] max = { 2 };
        final TestAbstractBetween condition = new TestAbstractBetween("payload", min, max);
        final int hash = condition.hashCode();

        min[0] = 3;
        max[0] = 4;
        ((byte[]) condition.minValue())[0] = 5;
        ((byte[]) condition.maxValue())[0] = 6;
        ((byte[]) condition.parameters().get(0))[0] = 7;
        ((byte[]) condition.parameters().get(1))[0] = 8;

        final TestAbstractBetween originalSnapshot = new TestAbstractBetween("payload", new byte[] { 1 }, new byte[] { 2 });
        assertEquals(originalSnapshot, condition);
        assertEquals(hash, condition.hashCode());
        assertEquals(1, ((byte[]) condition.minValue())[0]);
        assertEquals(2, ((byte[]) condition.maxValue())[0]);
        assertEquals(1, ((byte[]) condition.parameters().get(0))[0]);
        assertEquals(2, ((byte[]) condition.parameters().get(1))[0]);
    }

    @Test
    void testMutableDateBoundsAreSnapshottedAndDefensivelyExposed() {
        final java.util.Date min = new java.util.Date(0L);
        final java.util.Date max = new java.util.Date(1_000L);
        final TestAbstractBetween condition = new TestAbstractBetween("createdAt", min, max);
        final int hash = condition.hashCode();

        min.setTime(2_000L);
        max.setTime(3_000L);
        ((java.util.Date) condition.minValue()).setTime(4_000L);
        ((java.util.Date) condition.parameters().get(1)).setTime(5_000L);

        assertEquals(new TestAbstractBetween("createdAt", new java.util.Date(0L), new java.util.Date(1_000L)), condition);
        assertEquals(hash, condition.hashCode());
        assertEquals(0L, ((java.util.Date) condition.minValue()).getTime());
        assertEquals(1_000L, ((java.util.Date) condition.parameters().get(1)).getTime());
    }

    // Verifies literal and nested-condition parameter expansion.
    @Test
    void testParameters() {
        final TestAbstractBetween condition = new TestAbstractBetween("age", 18, 65);

        assertEquals(Arrays.asList(18, 65), condition.parameters());
    }

    @Test
    void testParameters_ConditionValues() {
        final SubQuery minValue = Filters.subQuery("scores", Arrays.asList("min_score"), Filters.eq("status", "ACTIVE"));
        final SubQuery maxValue = Filters.subQuery("scores", Arrays.asList("max_score"), Filters.eq("status", "INACTIVE"));
        final TestAbstractBetween condition = new TestAbstractBetween("score", minValue, maxValue);

        final List<Object> parameters = condition.parameters();

        assertEquals(Arrays.asList("ACTIVE", "INACTIVE"), parameters);
    }

    @Test
    void testParametersOfSubQueryBoundAreNotSharedAcrossCalls() {
        // A sub-query bound splices the inner Binary's per-call array copies into parameters(); the outer condition
        // must not memoize them, otherwise a mutation through the outer parameters() would leak into later calls.
        final SubQuery subQuery = Filters.subQuery("config", Arrays.asList("minAge"), Filters.eq("blob", new byte[] { 1, 2 }));
        final TestAbstractBetween lower = new TestAbstractBetween("age", subQuery, 65);

        final byte[] first = (byte[]) lower.parameters().get(0);
        assertEquals(2, first[1]);
        first[1] = 9;
        assertEquals(2, ((byte[]) lower.parameters().get(0))[1]);
        assertEquals(65, lower.parameters().get(1));
        assertNotSame(lower.parameters(), lower.parameters());

        // Same guarantee when the sub-query is the upper bound.
        final TestAbstractBetween upper = new TestAbstractBetween("age", 18, subQuery);
        ((byte[]) upper.parameters().get(1))[0] = 7;
        assertEquals(1, ((byte[]) upper.parameters().get(1))[0]);
        assertEquals(18, upper.parameters().get(0));

        // All-scalar bounds keep the O(1) memoized instance.
        final TestAbstractBetween scalars = new TestAbstractBetween("age", 18, 65);
        assertSame(scalars.parameters(), scalars.parameters());
    }

    @Test
    void testRejectsQuantifiedBounds() {
        final SubQuery subQuery = Filters.subQuery("SELECT score FROM results");

        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("x", new All(subQuery), 10));
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("x", 1, new Any(subQuery)));
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("x", new Some(subQuery), 10));
    }

    @Test
    void testRejectsQueryStructuralBounds() {
        final Where where = new Where(Filters.eq("y", 1));
        final Criteria criteria = Criteria.builder().where(Filters.eq("y", 1)).build();

        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("x", where, 10));
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("x", 1, criteria));
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("x", new On("a", "b"), 10));
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("x", 1, new OrderBy("y")));
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("x", Filters.eq("y", 1), 10));
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("x", 1, Filters.exists(Filters.subQuery("SELECT 1"))));
    }

    @Test
    void testRejectsUnsupportedOperator() {
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("age", Operator.EQUAL, 18, 65));
        // A null operator is an IllegalArgumentException (previously threw NullPointerException).
        assertThrows(IllegalArgumentException.class, () -> new TestAbstractBetween("age", null, 18, 65));
    }

    @Test
    void testToSqlPreservesLeadingAndTrailingUnderscoreRuns() {
        // AbstractBetween.toSql must convert the property name through QueryUtil.convertIdentifier
        // so leading/trailing '_' runs survive instead of being stripped by NamingPolicy.
        assertEquals("_id BETWEEN 1 AND 2", Filters.between("_id", 1, 2).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("first_name_ NOT BETWEEN 1 AND 2", Filters.notBetween("firstName_", 1, 2).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("_ BETWEEN 1 AND 2", Filters.between("_", 1, 2).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("_1 BETWEEN 1 AND 2", Filters.between("_1", 1, 2).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("t.__v BETWEEN 1 AND 2", Filters.between("t.__v", 1, 2).toSql(NamingPolicy.SNAKE_CASE));
        assertEquals("_ID BETWEEN 1 AND 2", Filters.between("_id", 1, 2).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
        assertEquals("FIRST_NAME_ NOT BETWEEN 1 AND 2", Filters.notBetween("firstName_", 1, 2).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
        assertEquals("T.__V BETWEEN 1 AND 2", Filters.between("t.__v", 1, 2).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
        assertEquals("__v BETWEEN 1 AND 2", new TestAbstractBetween("__v", 1, 2).toSql(NamingPolicy.SNAKE_CASE));
    }

    @Test
    void testToString() {
        final TestAbstractBetween condition = new TestAbstractBetween("userAge", 18, 65);

        final String sql = condition.toSql(NamingPolicy.SNAKE_CASE);

        assertTrue(sql.contains("user_age"));
        assertTrue(sql.contains("BETWEEN"));
        assertTrue(sql.contains("18"));
        assertTrue(sql.contains("65"));
    }

    /**
     * Pass-3 regression: BETWEEN with {@link java.util.Date} bounds must render them as
     * quoted SQL date literals, not Java's {@code Date.toString()} form.
     */
    @Test
    void testToString_DateBoundsAreQuoted() {
        final TestAbstractBetween condition = new TestAbstractBetween("orderDate", new java.util.Date(0L), new java.util.Date(86400000L));
        final String sql = condition.toSql(NamingPolicy.NO_CHANGE);
        assertTrue(sql.contains("'"), "Date bounds must be quoted, got: " + sql);
        assertTrue(!sql.contains("Wed Dec") && !sql.contains("Thu Jan") && !sql.contains("PST"),
                "Output must not contain Java's Date.toString() form, got: " + sql);
    }

    /**
     * Pass-3 regression: NaN / Infinity must be rejected from BETWEEN bounds rather than
     * silently emitted as bare {@code NaN} / {@code Infinity} tokens.
     */
    @Test
    void testToString_NaNBoundIsRejected() {
        final TestAbstractBetween condition = new TestAbstractBetween("v", Double.NaN, 100.0);
        assertThrows(IllegalArgumentException.class, () -> condition.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    void testToString_NullNamingPolicy() {
        final TestAbstractBetween condition = new TestAbstractBetween("userAge", "A", "Z");

        final String sql = condition.toSql(null);

        assertTrue(sql.contains("userAge"));
        assertTrue(sql.contains("'A'"));
        assertTrue(sql.contains("'Z'"));
    }

    @Test
    void testToString_WithSubQueryBounds() {
        final TestAbstractBetween condition = new TestAbstractBetween("score", Filters.subQuery("SELECT MIN(score) FROM results"),
                Filters.subQuery("SELECT MAX(score) FROM results"));

        final String sql = condition.toSql(NamingPolicy.NO_CHANGE);

        assertTrue(sql.contains("score BETWEEN"));
        assertTrue(sql.contains("(SELECT MIN(score) FROM results)"));
        assertTrue(sql.contains("(SELECT MAX(score) FROM results)"));
    }

    @Nested
    class Validation {
        @Test
        void testRangeChecksEntireMinimumBeforeMaximum() {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> new Between("age", SqlExpression.of(""), null)).getMessage()
                    .contains("minValue must not be a blank SqlExpression"));

            final Object[] cyclicMinimum = new Object[1];
            cyclicMinimum[0] = cyclicMinimum;
            assertTrue(assertThrows(IllegalArgumentException.class, () -> new NotBetween("age", cyclicMinimum, null)).getMessage()
                    .contains("Cyclic object arrays"));
        }
    }

    @Nested
    class UncoveredPaths {
        @Test
        void testHashCollapsesAZeroSumToOne() {
            final String propName = "age";
            int prefix = 17;
            prefix = (prefix * 31) + propName.hashCode();
            prefix = (prefix * 31) + Operator.BETWEEN.hashCode();
            final int minValue = 0;
            prefix = (prefix * 31) + minValue;

            assertEquals(1, new Between(propName, minValue, -(prefix * 31)).hashCode());
        }

        @Test
        void testAppendParametersToCoversScalarsMutableArraysAndSubQueries() {
            final Between scalar = new Between("age", 18, 65);
            final List<Object> scalarOut = new java.util.ArrayList<>();
            scalar.appendParametersTo(scalarOut);
            assertEquals(List.of(18, 65), scalarOut);
            assertEquals(List.of("x", 18, 65, "y"), Filters.and(Filters.eq("a", "x"), scalar, Filters.eq("b", "y")).parameters());

            // Mutable array bounds produce fresh copies per appendParametersTo call.
            final Between arrayBounds = new Between("bin", new byte[] { 1 }, new byte[] { 2 });
            final List<Object> arrayOut1 = new java.util.ArrayList<>();
            arrayBounds.appendParametersTo(arrayOut1);
            ((byte[]) arrayOut1.get(0))[0] = 9;
            final List<Object> arrayOut2 = new java.util.ArrayList<>();
            arrayBounds.appendParametersTo(arrayOut2);
            assertTrue(Arrays.equals(new byte[] { 1 }, (byte[]) arrayOut2.get(0)));
            assertTrue(Arrays.equals(new byte[] { 2 }, (byte[]) arrayOut2.get(1)));

            // SubQuery bounds recurse through appendParametersOf.
            final SubQuery minSub = Filters.subQuery("t", List.of("lo"), Filters.eq("k", "min"));
            final SubQuery maxSub = Filters.subQuery("t", List.of("hi"), Filters.eq("k", "max"));
            final Between subBounds = new Between("score", minSub, maxSub);
            final List<Object> subOut = new java.util.ArrayList<>();
            subBounds.appendParametersTo(subOut);
            assertEquals(List.of("min", "max"), subOut);
            assertEquals(List.of(0, "min", "max", 1), Filters.and(Filters.eq("a", 0), subBounds, Filters.eq("b", 1)).parameters());

            // Uninitialized default-constructed instance appends no parameters, matching parameters().
            final List<Object> emptyOut = new java.util.ArrayList<>();
            new EmptyAbstractBetween().appendParametersTo(emptyOut);
            assertTrue(emptyOut.isEmpty());
        }
    }

    private static final class TestAbstractBetween extends AbstractBetween {
        TestAbstractBetween(final String propName, final Object minValue, final Object maxValue) {
            super(propName, Operator.BETWEEN, minValue, maxValue);
        }

        TestAbstractBetween(final String propName, final Operator operator, final Object minValue, final Object maxValue) {
            super(propName, operator, minValue, maxValue);
        }
    }

    private static final class EmptyAbstractBetween extends AbstractBetween {
        EmptyAbstractBetween() {
            super();
        }
    }

    @Test
    void testUninitializedParametersAreEmptyAndTypedAccessorsValidateType() {
        final EmptyAbstractBetween empty = new EmptyAbstractBetween();
        assertTrue(empty.parameters().isEmpty());
        final java.util.List<Object> out = new java.util.ArrayList<>();
        empty.appendParametersTo(out);
        assertTrue(out.isEmpty());

        final TestAbstractBetween range = new TestAbstractBetween("age", 18, 65);
        assertEquals(18, range.minValue());
        assertEquals(65, range.maxValue());
        assertEquals(Integer.valueOf(18), range.minValueAs(Integer.class));
        assertEquals(Integer.valueOf(65), range.maxValueAs(Integer.class));
        assertEquals(18, range.minValueAs(int.class));
        assertEquals(65, range.maxValueAs(int.class));
        assertEquals(Long.valueOf(18L), range.minValueAs(Long.class));
        assertEquals(Long.valueOf(65L), range.maxValueAs(Long.class));
        assertEquals("18", range.minValueAs(String.class));
        assertEquals("65", range.maxValueAs(String.class));
        assertThrows(IllegalArgumentException.class, () -> range.minValueAs(SubQuery.class));
        assertThrows(IllegalArgumentException.class, () -> range.maxValueAs(SubQuery.class));
        assertThrows(IllegalArgumentException.class, () -> range.minValueAs(null));
        assertThrows(IllegalArgumentException.class, () -> range.maxValueAs(null));

        final TestAbstractBetween textRange = new TestAbstractBetween("code", "abc", "xyz");
        assertThrows(NumberFormatException.class, () -> textRange.minValueAs(Integer.class));
        assertThrows(NumberFormatException.class, () -> textRange.maxValueAs(Integer.class));
    }

    @Test
    void testMinMaxValueAsOnUninitializedBetweenAndNotBetweenReturnNull() {
        final Between emptyBetween = new Between();
        final NotBetween emptyNotBetween = new NotBetween();

        assertNull(emptyBetween.minValueAs(Integer.class));
        assertNull(emptyBetween.maxValueAs(String.class));
        assertNull(emptyNotBetween.minValueAs(Date.class));
        assertNull(emptyNotBetween.maxValueAs(byte[].class));
        assertEquals(0, emptyBetween.minValueAs(int.class));
        assertEquals(0L, emptyBetween.maxValueAs(long.class));
        assertEquals(false, emptyNotBetween.minValueAs(boolean.class));
        assertEquals(0.0, emptyNotBetween.maxValueAs(double.class));

        assertThrows(IllegalArgumentException.class, () -> emptyBetween.minValueAs(null));
        assertThrows(IllegalArgumentException.class, () -> emptyBetween.maxValueAs(null));
        assertThrows(IllegalArgumentException.class, () -> emptyNotBetween.minValueAs(null));
        assertThrows(IllegalArgumentException.class, () -> emptyNotBetween.maxValueAs(null));
    }

    @Test
    void testDefensiveCopyOnByteArrayAndDateValuesAcrossBetweenAndNotBetween() {
        // byte[] defensive copies on input and on every read/parameter path
        final byte[] callerMinBytes = { 1, 2, 3 };
        final byte[] callerMaxBytes = { 4, 5, 6 };
        final Between bytesBetween = new Between("payload", callerMinBytes, callerMaxBytes);
        final NotBetween bytesNotBetween = new NotBetween("payload", callerMinBytes, callerMaxBytes);

        // Mutating caller arrays after construction must not affect stored values or parameters.
        callerMinBytes[0] = 99;
        callerMaxBytes[0] = 88;

        for (final AbstractBetween cond : List.of(bytesBetween, bytesNotBetween)) {
            final int originalHash = cond.hashCode();

            final byte[] minDirect = (byte[]) cond.minValue();
            final byte[] maxDirect = (byte[]) cond.maxValue();
            assertArrayEquals(new byte[] { 1, 2, 3 }, minDirect);
            assertArrayEquals(new byte[] { 4, 5, 6 }, maxDirect);
            minDirect[0] = 77;
            maxDirect[0] = 66;

            final byte[] minTyped = cond.minValueAs(byte[].class);
            final byte[] maxTyped = cond.maxValueAs(byte[].class);
            assertArrayEquals(new byte[] { 1, 2, 3 }, minTyped);
            assertArrayEquals(new byte[] { 4, 5, 6 }, maxTyped);
            minTyped[1] = 55;
            maxTyped[1] = 44;

            final ImmutableList<Object> params = cond.parameters();
            assertArrayEquals(new byte[] { 1, 2, 3 }, (byte[]) params.get(0));
            assertArrayEquals(new byte[] { 4, 5, 6 }, (byte[]) params.get(1));
            ((byte[]) params.get(0))[2] = 33;
            ((byte[]) params.get(1))[2] = 22;

            final List<Object> appended = new ArrayList<>();
            cond.appendParametersTo(appended);
            assertArrayEquals(new byte[] { 1, 2, 3 }, (byte[]) appended.get(0));
            assertArrayEquals(new byte[] { 4, 5, 6 }, (byte[]) appended.get(1));
            ((byte[]) appended.get(0))[0] = 11;
            ((byte[]) appended.get(1))[0] = 12;

            assertArrayEquals(new byte[] { 1, 2, 3 }, cond.minValueAs(byte[].class));
            assertArrayEquals(new byte[] { 4, 5, 6 }, cond.maxValueAs(byte[].class));
            assertEquals(originalHash, cond.hashCode());
        }

        // java.util.Date defensive copies on input and on every read/parameter path
        final Date callerMinDate = new Date(1_700_000_000_000L);
        final Date callerMaxDate = new Date(1_800_000_000_000L);
        final Between dateBetween = new Between("createdAt", callerMinDate, callerMaxDate);
        final NotBetween dateNotBetween = new NotBetween("createdAt", callerMinDate, callerMaxDate);

        callerMinDate.setTime(0L);
        callerMaxDate.setTime(1L);

        for (final AbstractBetween cond : List.of(dateBetween, dateNotBetween)) {
            final int originalHash = cond.hashCode();

            final Date minDirect = (Date) cond.minValue();
            final Date maxDirect = (Date) cond.maxValue();
            assertEquals(1_700_000_000_000L, minDirect.getTime());
            assertEquals(1_800_000_000_000L, maxDirect.getTime());
            assertNotSame(callerMinDate, minDirect);
            assertNotSame(callerMaxDate, maxDirect);
            minDirect.setTime(100L);
            maxDirect.setTime(200L);

            final Date minTyped = cond.minValueAs(Date.class);
            final Date maxTyped = cond.maxValueAs(Date.class);
            assertEquals(1_700_000_000_000L, minTyped.getTime());
            assertEquals(1_800_000_000_000L, maxTyped.getTime());
            minTyped.setTime(300L);
            maxTyped.setTime(400L);

            final ImmutableList<Object> params = cond.parameters();
            assertEquals(1_700_000_000_000L, ((Date) params.get(0)).getTime());
            assertEquals(1_800_000_000_000L, ((Date) params.get(1)).getTime());
            ((Date) params.get(0)).setTime(500L);
            ((Date) params.get(1)).setTime(600L);

            final List<Object> appended = new ArrayList<>();
            cond.appendParametersTo(appended);
            assertEquals(1_700_000_000_000L, ((Date) appended.get(0)).getTime());
            assertEquals(1_800_000_000_000L, ((Date) appended.get(1)).getTime());
            ((Date) appended.get(0)).setTime(700L);
            ((Date) appended.get(1)).setTime(800L);

            assertEquals(1_700_000_000_000L, cond.minValueAs(Date.class).getTime());
            assertEquals(1_800_000_000_000L, cond.maxValueAs(Date.class).getTime());
            assertEquals(originalHash, cond.hashCode());
        }
    }

    @Test
    void testUninitializedSubclassOverridingOperatorReturnsEmptyParametersWithoutNpe() {
        final AbstractBetween reportingBetween = new AbstractBetween() {
            @Override
            public Operator operator() {
                return Operator.BETWEEN;
            }
        };
        final NotBetween reportingNotBetween = new NotBetween() {
            @Override
            public Operator operator() {
                return Operator.NOT_BETWEEN;
            }
        };

        for (final AbstractBetween cond : List.of(reportingBetween, reportingNotBetween)) {
            assertSame(ImmutableList.empty(), cond.parameters());

            final List<Object> out = new ArrayList<>();
            cond.appendParametersTo(out);
            assertTrue(out.isEmpty());

            // Enclosing composite calls appendParametersTo and must also skip null bounds cleanly.
            assertEquals(List.of(42), Filters.and(cond, Filters.eq("id", 42)).parameters());
        }

        assertEquals("null BETWEEN null AND null", reportingBetween.toSql(NamingPolicy.NO_CHANGE));
        assertEquals("null NOT BETWEEN null AND null", reportingNotBetween.toSql(NamingPolicy.NO_CHANGE));
    }

    @Test
    public void testSqlExpressionSubclassBoundKeepsParametersMemoized() {
        // SqlExpression.parameters() is final and empty, so a subclass bound needs no per-call rebuild.
        final SqlExpression upper = new SqlExpression("CURRENT_DATE") {
        };
        final Between between = new Between("day", 1, upper);
        assertEquals(List.of(1), between.parameters());
        assertSame(between.parameters(), between.parameters());
    }

    @Test
    void testDeepReviewBetweenFixes() {
        // JBP-F1: operator() toggling between BETWEEN and null must not serve stale cached parameters.
        final Operator[] currentOp = { Operator.BETWEEN };
        final Between toggling = new Between("age", 10, 20) {
            @Override
            public Operator operator() {
                return currentOp[0];
            }
        };
        assertEquals(List.of(10, 20), toggling.parameters());
        currentOp[0] = null;
        assertSame(ImmutableList.empty(), toggling.parameters());
        currentOp[0] = Operator.BETWEEN;
        assertEquals(List.of(10, 20), toggling.parameters());

        // JBP-F7: SqlExpression bounds fast-path avoids unnecessary ArrayList allocations.
        final Between qmeBetween = Filters.between("price");
        assertSame(ImmutableList.empty(), qmeBetween.parameters());
        assertSame(ImmutableList.empty(), new Between("price", Filters.expr("min_p"), Filters.expr("max_p")).parameters());
        final Between leftExpr = new Between("price", Filters.expr("min_p"), 99);
        assertEquals(List.of(99), leftExpr.parameters());
        assertSame(leftExpr.parameters(), leftExpr.parameters());
        final Between rightExpr = new Between("price", 10, Filters.expr("max_p"));
        assertEquals(List.of(10), rightExpr.parameters());
        assertSame(rightExpr.parameters(), rightExpr.parameters());

        // JBP-F9: subclass overriding propName() is honored by toSql, hashCode, and equals.
        final class DynamicPropBetween extends Between {
            private final String dynamicProp;

            DynamicPropBetween(final String dynamicProp) {
                super("placeholder", 1, 5);
                this.dynamicProp = dynamicProp;
            }

            @Override
            public String propName() {
                return dynamicProp;
            }
        }
        final DynamicPropBetween b1 = new DynamicPropBetween("orderTotal");
        final DynamicPropBetween b2 = new DynamicPropBetween("orderTotal");
        final DynamicPropBetween b3 = new DynamicPropBetween("taxTotal");
        assertEquals("order_total BETWEEN 1 AND 5", b1.toSql(NamingPolicy.SNAKE_CASE));
        assertEquals(b1, b2);
        assertEquals(b1.hashCode(), b2.hashCode());
        assertNotEquals(b1, b3);
    }
}
