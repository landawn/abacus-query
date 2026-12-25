package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.AbstractCollection;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.NamingPolicy;

/**
 * Comprehensive test class for NamedProperty.
 * Tests all public methods including factory method, condition creation methods, and utilities.
 */
public class NamedPropertyTest extends TestBase {

    @Nested
    class Construction {
        @Test
        void testConstructor() {
            NamedProperty prop = new NamedProperty("testProperty");
            assertEquals("testProperty", prop.toString());
        }

        @Test
        void testConstructorAndFactoryRejectBlankPropertyName() {
            assertThrows(IllegalArgumentException.class, () -> new NamedProperty("   "));
            assertThrows(IllegalArgumentException.class, () -> NamedProperty.of("   "));
        }

        @Test
        void testConstructorWithCamelCase() {
            NamedProperty np = new NamedProperty("firstName");

            assertEquals("firstName", np.propName());
        }

        @Test
        void testConstructorWithEmptyString() {
            assertThrows(IllegalArgumentException.class, () -> {
                new NamedProperty("");
            });
        }

        @Test
        void testConstructorWithNullThrowsIAE() {
            // Constructor rejects null with IllegalArgumentException, consistent with of(null) and the
            // rest of the name-validation surface (previously threw NullPointerException).
            assertThrows(IllegalArgumentException.class, () -> {
                new NamedProperty(null);
            });
        }

        @Test
        void testConstructorWithPropertyName() {
            NamedProperty np = new NamedProperty("age");

            assertNotNull(np);
            assertEquals("age", np.propName());
        }

        @Test
        void testConstructorWithUnderscore() {
            NamedProperty np = new NamedProperty("first_name");

            assertEquals("first_name", np.propName());
        }
    }

    @Nested
    class FactoriesAndCaching {
        @Test
        void testConstructorAndOfAreEqual() {
            NamedProperty viaCtor = new NamedProperty("uncached_prop_xyz");
            NamedProperty viaOf = NamedProperty.of("uncached_prop_xyz");
            // Value equality.
            assertEquals(viaCtor, viaOf);
            assertEquals(viaCtor.hashCode(), viaOf.hashCode());
        }

        @Test
        void testOfMethod() {
            NamedProperty np = NamedProperty.of("username");

            assertNotNull(np);
            assertEquals("username", np.propName());
        }

        // Of() cached every distinct name forever in an unbounded static pool; it now returns a new, equal instance.
        @Test
        void testOfMethodReturnsNewEqualInstancesWithoutAPool() {
            NamedProperty np1 = NamedProperty.of("age");
            NamedProperty np2 = NamedProperty.of("age");

            assertNotSame(np1, np2);
            assertEquals(np1, np2);
            assertEquals(np1.hashCode(), np2.hashCode());

            for (final java.lang.reflect.Field field : NamedProperty.class.getDeclaredFields()) {
                assertFalse(java.lang.reflect.Modifier.isStatic(field.getModifiers()) && java.util.Map.class.isAssignableFrom(field.getType()),
                        "NamedProperty must not retain names in a static map: " + field);
            }
        }

        @Test
        void testOfMethodIsSafeForConcurrentCallers() throws Exception {
            final int threadCount = 8;
            final int roundCount = 64;
            final String prefix = "concurrentProperty_" + UUID.randomUUID() + "_";
            final String[] propNames = new String[roundCount];

            for (int round = 0; round < roundCount; round++) {
                propNames[round] = prefix + round;
            }

            final ExecutorService executor = Executors.newFixedThreadPool(threadCount);
            final CyclicBarrier start = new CyclicBarrier(threadCount);
            final List<Future<NamedProperty[]>> futures = new java.util.ArrayList<>(threadCount);

            try {
                for (int i = 0; i < threadCount; i++) {
                    futures.add(executor.submit(() -> {
                        final NamedProperty[] properties = new NamedProperty[roundCount];

                        for (int round = 0; round < roundCount; round++) {
                            start.await(10, TimeUnit.SECONDS);
                            properties[round] = NamedProperty.of(propNames[round]);
                        }

                        return properties;
                    }));
                }

                final NamedProperty[] expected = futures.get(0).get(10, TimeUnit.SECONDS);

                for (final Future<NamedProperty[]> future : futures) {
                    final NamedProperty[] actual = future.get(10, TimeUnit.SECONDS);

                    for (int round = 0; round < roundCount; round++) {
                        assertEquals(expected[round], actual[round], "Racing callers must agree in round " + round);
                    }
                }

                for (int round = 0; round < roundCount; round++) {
                    assertEquals(propNames[round], expected[round].propName());
                    assertEquals(expected[round], NamedProperty.of(propNames[round]));
                }
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
            }
        }

        @Test
        void testOfMethodWithComplexName() {
            NamedProperty np = NamedProperty.of("user.address.city");

            assertEquals("user.address.city", np.propName());
        }

        @Test
        void testOfMethodWithEmptyStringThrowsException() {
            assertThrows(IllegalArgumentException.class, () -> {
                NamedProperty.of("");
            });
        }

        @Test
        void testOfMethodWithNullThrowsException() {
            assertThrows(IllegalArgumentException.class, () -> {
                NamedProperty.of(null);
            });
        }

        @Test
        void testReturnedConditionsAreFresh_notCached() {
            // After np.equal("x"), the returned Equal must be a fresh instance,
            // not a shared/cached one (otherwise a caller mutating it would break others).
            NamedProperty p = NamedProperty.of("col");
            Equal e1 = p.equal("x");
            Equal e2 = p.equal("x");
            assertNotSame(e1, e2, "Each equal() call must return a fresh Equal instance");
            // But they should be value-equal:
            assertEquals(e1, e2);
        }

        @Test
        void testUninitializedPropertyFailsBeforeEmptyEqualsAnyValues() {
            final NamedProperty uninit = new NamedProperty();
            assertThrows(IllegalArgumentException.class, () -> uninit.equal());
            assertThrows(IllegalArgumentException.class, () -> uninit.binary(Operator.EQUAL));
            assertThrows(IllegalArgumentException.class, () -> uninit.isNotTrue());
            final String expectedPropMsg = assertThrows(IllegalArgumentException.class, () -> uninit.in(new int[0])).getMessage();
            assertEquals(expectedPropMsg, assertThrows(IllegalArgumentException.class, () -> uninit.equalsAny()).getMessage());
            assertEquals(expectedPropMsg, assertThrows(IllegalArgumentException.class, () -> uninit.equalsAny(new int[0])).getMessage());
            assertEquals(expectedPropMsg, assertThrows(IllegalArgumentException.class, () -> uninit.equalsAny(List.of())).getMessage());
        }

        @Test
        void testPropName() {
            NamedProperty np = NamedProperty.of("email");

            assertEquals("email", np.propName());
        }
    }

    @Nested
    class BinaryComparisons {
        @Test
        void testBinaryAndComparisonPlaceholdersMatchFilters() {
            final NamedProperty age = NamedProperty.of("age");
            assertEquals(Filters.binary("age", Operator.NOT_EQUAL_ANSI, 0), age.binary(Operator.NOT_EQUAL_ANSI, 0));
            assertEquals(Filters.binary("age", Operator.GREATER_THAN), age.binary(Operator.GREATER_THAN));
            assertEquals(Filters.equal("age"), age.equal());
            assertEquals(Filters.eq("age"), age.eq());
            assertEquals(Filters.notEqual("age"), age.notEqual());
            assertEquals(Filters.ne("age"), age.ne());
            assertEquals(Filters.greaterThan("age"), age.greaterThan());
            assertEquals(Filters.gt("age"), age.gt());
            assertEquals(Filters.greaterThanOrEqual("age"), age.greaterThanOrEqual());
            assertEquals(Filters.ge("age"), age.ge());
            assertEquals(Filters.lessThan("age"), age.lessThan());
            assertEquals(Filters.lt("age"), age.lt());
            assertEquals(Filters.lessThanOrEqual("age"), age.lessThanOrEqual());
            assertEquals(Filters.le("age"), age.le());
        }

        @Test
        void testEqual() {
            NamedProperty np = NamedProperty.of("status");
            Equal equal = np.equal("active");

            assertNotNull(equal);
            assertEquals("status", equal.propName());
            assertEquals("active", equal.propValue());
        }

        @Test
        void testEqualWithNull_rendersIsNull() {
            // CRITICAL: equal(null) MUST render as "col IS NULL" not "col = NULL"
            NamedProperty p = NamedProperty.of("col");
            Equal eq = p.equal(null);
            assertTrue(eq.toString().contains("IS NULL"));
            assertFalse(eq.toString().contains("= NULL"));
        }

        @Test
        void testEq() {
            NamedProperty np = NamedProperty.of("status");
            Equal equal = np.eq("active");

            assertNotNull(equal);
            assertEquals("status", equal.propName());
            assertEquals("active", equal.propValue());
        }

        @Test
        void testEqWithNumber() {
            NamedProperty np = NamedProperty.of("count");
            Equal equal = np.eq(5);

            assertEquals("count", equal.propName());
            assertEquals(5, (Integer) equal.propValue());
        }

        @Test
        void testNotEqual() {
            final NamedProperty property = NamedProperty.of("status");
            final NotEqual condition = property.notEqual("deleted");

            assertEquals("status", condition.propName());
            assertEquals("deleted", condition.propValue());
        }

        @Test
        void testNe() {
            NamedProperty np = NamedProperty.of("status");
            NotEqual notEqual = np.ne("deleted");

            assertNotNull(notEqual);
            assertEquals("status", notEqual.propName());
            assertEquals("deleted", notEqual.propValue());
        }
    }

    @Nested
    class EqualsAny {
        @Test
        void testUninitializedEqualsAnyRejectsAllPrimitiveObjectAndCollectionOverloads() {
            final NamedProperty uninitialized = new NamedProperty();
            final String expectedMessage = "Property name must not be null, empty, or blank";

            assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> uninitialized.equalsAny(new boolean[] { true })).getMessage());
            assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> uninitialized.equalsAny(new char[] { 'a' })).getMessage());
            assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> uninitialized.equalsAny(new byte[] { 1 })).getMessage());
            assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> uninitialized.equalsAny(new short[] { 1 })).getMessage());
            assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> uninitialized.equalsAny(new int[] { 1 })).getMessage());
            assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> uninitialized.equalsAny(new long[] { 1L })).getMessage());
            assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> uninitialized.equalsAny(new float[] { 1.0f })).getMessage());
            assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> uninitialized.equalsAny(new double[] { 1.0d })).getMessage());
            assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> uninitialized.equalsAny(new Object[] { "a", "b" })).getMessage());
            assertEquals(expectedMessage, assertThrows(IllegalArgumentException.class, () -> uninitialized.equalsAny(List.of(1, 2))).getMessage());
        }

        @Test
        void testAnyEqual_DoubleArray() {
            final NamedProperty property = NamedProperty.of("rate");
            final Or condition = property.equalsAny(new double[] { 1.5, 2.0, 2.5 });

            assertNotNull(condition);
            assertEquals(3, condition.conditions().size());
            assertEquals(Double.valueOf(1.5), ((Equal) condition.conditions().get(0)).propValue());
            assertEquals(Double.valueOf(2.0), ((Equal) condition.conditions().get(1)).propValue());
            assertEquals(Double.valueOf(2.5), ((Equal) condition.conditions().get(2)).propValue());
        }

        @Test
        void testAnyEqual_DoubleArray_Empty() {
            final NamedProperty property = NamedProperty.of("score");

            assertThrows(IllegalArgumentException.class, () -> property.equalsAny(new double[0]));
        }

        @Test
        void testAnyEqual_DoubleArray_SingleElement() {
            final NamedProperty property = NamedProperty.of("score");
            final Or condition = property.equalsAny(new double[] { 99.9 });

            assertEquals(1, condition.conditions().size());
        }

        @Test
        void testAnyEqual_LongArray() {
            final NamedProperty property = NamedProperty.of("user_id");
            final Or condition = property.equalsAny(new long[] { 1001L, 1002L, 1003L });

            assertNotNull(condition);
            assertEquals(3, condition.conditions().size());
            assertEquals(Long.valueOf(1001L), ((Equal) condition.conditions().get(0)).propValue());
            assertEquals(Long.valueOf(1002L), ((Equal) condition.conditions().get(1)).propValue());
            assertEquals(Long.valueOf(1003L), ((Equal) condition.conditions().get(2)).propValue());
        }

        @Test
        void testAnyEqual_LongArray_Empty() {
            final NamedProperty property = NamedProperty.of("id");

            assertThrows(IllegalArgumentException.class, () -> property.equalsAny(new long[0]));
        }

        @Test
        void testAnyEqual_LongArray_SingleElement() {
            final NamedProperty property = NamedProperty.of("id");
            final Or condition = property.equalsAny(new long[] { 42L });

            assertEquals(1, condition.conditions().size());
        }

        @Test
        void testAnyEqualWithCollection() {
            NamedProperty np = NamedProperty.of("city");
            List<String> cities = Arrays.asList("New York", "Los Angeles", "Chicago");

            Or or = np.equalsAny(cities);

            assertNotNull(or);
            assertEquals(3, or.conditions().size());
        }

        @Test
        void testAnyEqualWithEmptyArray() {
            NamedProperty prop = NamedProperty.of("city");

            assertThrows(IllegalArgumentException.class, () -> {
                prop.equalsAny();
            });
        }

        @Test
        void testAnyEqualWithEmptyCollection() {
            NamedProperty status = NamedProperty.of("status");

            assertThrows(IllegalArgumentException.class, () -> {
                status.equalsAny(Arrays.asList());
            });
        }

        @Test
        void testAnyEqualWithPrimitiveArray() {
            NamedProperty prop = NamedProperty.of("priority");
            Or condition = prop.equalsAny(new int[] { 1, 2, 3 });

            assertEquals(3, condition.conditions().size());
            assertEquals(Integer.valueOf(1), ((Equal) condition.conditions().get(0)).propValue());
        }

        @Test
        void testAnyEqualWithSingleValue() {
            NamedProperty status = NamedProperty.of("status");

            Or or = status.equalsAny("active");

            assertNotNull(or);
            assertEquals(1, or.conditions().size());
        }

        @Test
        void testAnyEqualWithVarargs() {
            NamedProperty np = NamedProperty.of("color");
            Or or = np.equalsAny("red", "green", "blue");

            assertEquals(3, or.conditions().size());

            assertEquals(List.of("red", "green", "blue"), or.parameters());
            assertEquals("((color = 'red') OR (color = 'green') OR (color = 'blue'))", or.toString());
        }

        @Test
        void testEqualsAny_AllPrimitiveArrayTypes() {
            // Regression: boolean[], char[], byte[], short[] and float[] used to bind to equalsAny(Object...)
            // as a SINGLE element, producing a one-branch OR over a quoted string literal.
            assertEquals("((active = true) OR (active = false))", NamedProperty.of("active").equalsAny(new boolean[] { true, false }).toString());
            assertEquals("((grade = 'A') OR (grade = 'B') OR (grade = 'C'))", NamedProperty.of("grade").equalsAny(new char[] { 'A', 'B', 'C' }).toString());
            assertEquals("((flag = 0) OR (flag = 1) OR (flag = 2))", NamedProperty.of("flag").equalsAny(new byte[] { 0, 1, 2 }).toString());
            assertEquals("((level = 1) OR (level = 2) OR (level = 3))", NamedProperty.of("level").equalsAny(new short[] { 1, 2, 3 }).toString());
            assertEquals("((ratio = 0.25) OR (ratio = 0.5) OR (ratio = 0.75))",
                    NamedProperty.of("ratio").equalsAny(new float[] { 0.25f, 0.5f, 0.75f }).toString());

            // One OR branch per array element, each carrying the boxed primitive value.
            final Or byteOr = NamedProperty.of("flag").equalsAny(new byte[] { 0, 1, 2 });
            assertEquals(3, byteOr.conditions().size());
            assertEquals(Byte.valueOf((byte) 0), ((Equal) byteOr.conditions().get(0)).propValue());
            assertEquals(Byte.valueOf((byte) 2), ((Equal) byteOr.conditions().get(2)).propValue());

            final Or charOr = NamedProperty.of("grade").equalsAny(new char[] { 'A', 'B', 'C' });
            assertEquals(3, charOr.conditions().size());
            assertEquals(Character.valueOf('A'), ((Equal) charOr.conditions().get(0)).propValue());

            final NamedProperty p = NamedProperty.of("col");
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny((boolean[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny(new boolean[0]));
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny((char[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny(new char[0]));
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny((byte[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny(new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny((short[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny(new short[0]));
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny((float[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny(new float[0]));
        }

        @Test
        void testEqualsAnyAndNotInWithObjectTypedLoneCollectionUnpackValues() {
            // Regression: a collection statically typed Object selected equalsAny(Object...) and became ONE comparison against
            // the whole list ("((id = '[1, 2]'))"), unlike Filters.in(String, Object...).
            final NamedProperty id = NamedProperty.of("id");

            assertEquals("((id = 1) OR (id = 2))", id.equalsAny((Object) Arrays.asList(1, 2)).toString());
            assertEquals("((id = 1) OR (id = 2))", id.equalsAny((Object) new int[] { 1, 2 }).toString());
            assertEquals("((id = 1) OR (id = 2))", id.equalsAny((Object) new Integer[] { 1, 2 }).toString());
            assertEquals(id.equalsAny(Arrays.asList(1, 2)), id.equalsAny((Object) Arrays.asList(1, 2)));
            assertEquals("id NOT IN (1, 2)", id.notIn((Object) Arrays.asList(1, 2)).toString());
            assertEquals("id IN (1, 2)", id.in((Object) new long[] { 1L, 2L }).toString());

            // A lone null element behaves as in equalsAny(Collection): eq(p, null) renders IS NULL.
            assertEquals("((id = 1) OR (id IS NULL))", id.equalsAny((Object) Arrays.asList(1, null)).toString());

            // An empty lone collection or array is an empty value list.
            assertThrows(IllegalArgumentException.class, () -> id.equalsAny((Object) Collections.emptyList()));
            assertThrows(IllegalArgumentException.class, () -> id.equalsAny((Object) new int[0]));
            assertThrows(IllegalArgumentException.class, () -> id.notIn((Object) Collections.emptyList()));

            // Unchanged: a lone byte[] is one (binary) value, and several collection arguments are several values.
            assertEquals(1, id.equalsAny((Object) new byte[] { 1, 2 }).conditions().size());
            assertEquals("((id = '[1]') OR (id = '[2]'))", id.equalsAny(Arrays.asList(1), Arrays.asList(2)).toString());
        }

        @Test
        void testEqualsAnyPreservesOperandValidationAndBindingOrder() {
            final NamedProperty key = NamedProperty.of("id");
            final SubQuery active = Filters.subQuery("users", List.of("id"), Filters.eq("active", true));
            final Object[] mixed = { 1, null, SqlExpression.of("other_id"), active, 3 };

            for (final Or condition : List.of(key.equalsAny(mixed), key.equalsAny(Arrays.asList(mixed)))) {
                assertEquals(List.of(1, true, 3), condition.parameters());
                assertEquals("((id = 1) OR (id IS NULL) OR (id = other_id) OR (id = (SELECT id FROM users WHERE active = true)) OR (id = 3))",
                        condition.toString());
            }

            for (final Object invalid : List.of(NamedProperty.of("other"), Filters.eq("x", 1), SqlExpression.of("WHERE x = 1"))) {
                assertThrows(IllegalArgumentException.class, () -> key.equalsAny(1, invalid));
                assertThrows(IllegalArgumentException.class, () -> key.equalsAny(List.of(invalid, 2)));
            }
        }

        @Test
        void testEqualsAnyRejectsCollectionThatBecomesEmptyDuringIteration() {
            Collection<Object> unstableValues = new AbstractCollection<>() {
                @Override
                public Iterator<Object> iterator() {
                    return Collections.emptyIterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };

            assertThrows(IllegalArgumentException.class, () -> NamedProperty.of("status").equalsAny(unstableValues));
        }

        @Test
        void testEqualsAnyRejectsNullArray() {
            // equalsAny(null) - explicit null array
            NamedProperty p = NamedProperty.of("col");
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny((Object[]) null));
        }

        @Test
        void testEqualsAnyWithNullAndMutableElementsDefensivelyCopiesViaTrustedOr() {
            final java.util.Date mutableDate = new java.util.Date(1_700_000_000_000L);
            final Condition cond = NamedProperty.of("createdAt").equalsAny(Arrays.asList(mutableDate, null));
            assertTrue(cond instanceof Or);
            mutableDate.setTime(0L);
            assertEquals(List.of(new java.util.Date(1_700_000_000_000L)), cond.parameters());
        }

        @Test
        void testEqualsAnyEmptyArrayElementUsesStandardEmptyMessage() {
            // The single-array-element path must report the same wording as every other equalsAny overload.
            for (final Object emptyArray : new Object[] { new int[0], new Object[0], new String[0] }) {
                final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                        () -> NamedProperty.of("id").equalsAny(new Object[] { emptyArray }));
                assertEquals("'values' cannot be null or empty", e.getMessage());
            }

            assertEquals("'values' cannot be null or empty",
                    assertThrows(IllegalArgumentException.class, () -> NamedProperty.of("id").equalsAny(new int[0])).getMessage());
        }

        @Test
        void testEqualsAnyObjectOverloadUnwrapsPrimitiveAndReferenceArrays() {
            final NamedProperty property = NamedProperty.of("value");
            assertEquals(List.of(true, false), property.equalsAny((Object) new boolean[] { true, false }).parameters());
            assertEquals(List.of('a', 'b'), property.equalsAny((Object) new char[] { 'a', 'b' }).parameters());
            assertEquals(List.of((short) 1, (short) 2), property.equalsAny((Object) new short[] { 1, 2 }).parameters());
            assertEquals(List.of(1.5f, 2.5f), property.equalsAny((Object) new float[] { 1.5f, 2.5f }).parameters());
            assertEquals(List.of(1.5d, 2.5d), property.equalsAny((Object) new double[] { 1.5d, 2.5d }).parameters());

            final Or fromLongs = NamedProperty.of("id").equalsAny(new Object[] { new long[] { 1L, 2L } });
            assertEquals(List.of(1L, 2L), fromLongs.parameters());

            final Or fromStrings = NamedProperty.of("tag").equalsAny(new Object[] { new String[] { "a", "b" } });
            assertEquals(List.of("a", "b"), fromStrings.parameters());
        }

        @Test
        void testEqualsAnyReportsRejectedElementByPositionLikeIn() {
            final NamedProperty x = NamedProperty.of("x");

            final IllegalArgumentException varargs = assertThrows(IllegalArgumentException.class, () -> x.equalsAny(NamedProperty.of("y"), 1));
            assertTrue(varargs.getMessage().startsWith("values[0] "), varargs.getMessage());
            final IllegalArgumentException inEx = assertThrows(IllegalArgumentException.class, () -> x.in(NamedProperty.of("y"), 1));
            assertTrue(inEx.getMessage().startsWith("values[0] "), inEx.getMessage());

            final IllegalArgumentException collection = assertThrows(IllegalArgumentException.class, () -> x.equalsAny(List.of(1, Filters.eq("a", 1))));
            assertTrue(collection.getMessage().startsWith("values[1] "), collection.getMessage());

            // Valid condition-typed elements still build the same Equal as the public constructor.
            assertEquals(new Or(new Equal("x", 1), new Equal("x", Filters.expr("y + 1"))), x.equalsAny(1, Filters.expr("y + 1")));

            // The caller's array is read once and not retained: later mutation does not affect the result.
            final Object[] values = { 1, 2 };
            final Or or = x.equalsAny(values);
            values[0] = 99;
            assertEquals("((x = 1) OR (x = 2))", or.toString());
        }

        @Test
        void testEqualsAnySnapshotsCallerArrayBeforeValidatingElements() {
            final NamedProperty x = NamedProperty.of("x");
            final Object[] values = new Object[2];
            final int[] literalReads = { 0 };

            // Validating element 0 runs custom code that rewrites the caller's later slot.
            final SqlExpression rewriting = new SqlExpression("b") {
                @Override
                public String literal() {
                    literalReads[0]++;
                    values[1] = 77;
                    return "b";
                }
            };

            values[0] = rewriting;
            values[1] = 2;
            literalReads[0] = 0;

            final Or or = x.equalsAny(values);

            assertEquals(1, literalReads[0], "each element is validated once");
            assertEquals(List.of(2), or.parameters());

            // An Object[] passed as the single Object value list is snapshotted as well.
            values[1] = 2;
            assertEquals(List.of(2), x.equalsAny((Object) values).parameters());
        }

        @Test
        void testEqualsAnyValidatesOperandsAndSnapshotsMutableValues() {
            final NamedProperty age = NamedProperty.of("age");
            final java.util.Date d = new java.util.Date(1000L);
            final Or singleMutable = age.equalsAny(d);
            d.setTime(9999L);
            assertTrue(singleMutable.hasValidatedOperands());
            assertEquals(1000L, ((java.util.Date) singleMutable.parameters().get(0)).getTime());
            assertTrue(age.equalsAny(new int[] { 1, 2, 3 }).hasValidatedOperands());
            assertTrue(age.equalsAny(new long[] { 1L, 2L }).hasValidatedOperands());
            assertTrue(age.equalsAny(List.of(1, 2)).hasValidatedOperands());
        }

        @Test
        void testComplexAnyEqualWithMixedTypes() {
            NamedProperty type = NamedProperty.of("type");

            Or or = type.equalsAny("A", "B", "C", "D");

            assertEquals(4, or.conditions().size());
        }
    }

    @Nested
    class OrderingComparisons {
        @Test
        void testGreaterThan() {
            final NamedProperty property = NamedProperty.of("age");
            final GreaterThan condition = property.greaterThan(18);

            assertEquals("age", condition.propName());
            assertEquals(Integer.valueOf(18), condition.propValue());
        }

        @Test
        void testGt() {
            NamedProperty np = NamedProperty.of("age");
            GreaterThan gt = np.gt(18);

            assertNotNull(gt);
            assertEquals("age", gt.propName());
            assertEquals(18, (Integer) gt.propValue());
        }

        @Test
        void testGreaterThanOrEqual() {
            final NamedProperty property = NamedProperty.of("score");
            final GreaterThanOrEqual condition = property.greaterThanOrEqual(60);

            assertEquals("score", condition.propName());
            assertEquals(Integer.valueOf(60), condition.propValue());
        }

        @Test
        void testGe() {
            NamedProperty np = NamedProperty.of("score");
            GreaterThanOrEqual ge = np.ge(60);

            assertNotNull(ge);
            assertEquals("score", ge.propName());
            assertEquals(60, (Integer) ge.propValue());
        }

        @Test
        void testLessThan() {
            final NamedProperty property = NamedProperty.of("price");
            final LessThan condition = property.lessThan(100);

            assertEquals("price", condition.propName());
            assertEquals(Integer.valueOf(100), condition.propValue());
        }

        @Test
        void testLt() {
            NamedProperty np = NamedProperty.of("price");
            LessThan lt = np.lt(100);

            assertNotNull(lt);
            assertEquals("price", lt.propName());
            assertEquals(100, (Integer) lt.propValue());
        }

        @Test
        void testLessThanOrEqual() {
            final NamedProperty property = NamedProperty.of("quantity");
            final LessThanOrEqual condition = property.lessThanOrEqual(10);

            assertEquals("quantity", condition.propName());
            assertEquals(Integer.valueOf(10), condition.propValue());
        }

        @Test
        void testLe() {
            NamedProperty np = NamedProperty.of("quantity");
            LessThanOrEqual le = np.le(10);

            assertNotNull(le);
            assertEquals("quantity", le.propName());
            assertEquals(10, (Integer) le.propValue());
        }

        @Test
        void testComparison_nullValue_throwsIAE() {
            NamedProperty p = NamedProperty.of("age");
            assertThrows(IllegalArgumentException.class, () -> p.greaterThan(null));
            assertThrows(IllegalArgumentException.class, () -> p.gt(null));
            assertThrows(IllegalArgumentException.class, () -> p.greaterThanOrEqual(null));
            assertThrows(IllegalArgumentException.class, () -> p.ge(null));
            assertThrows(IllegalArgumentException.class, () -> p.lessThan(null));
            assertThrows(IllegalArgumentException.class, () -> p.lt(null));
            assertThrows(IllegalArgumentException.class, () -> p.lessThanOrEqual(null));
            assertThrows(IllegalArgumentException.class, () -> p.le(null));
            assertThrows(IllegalArgumentException.class, () -> p.gt(Filters.expr(" ")));
            assertThrows(IllegalArgumentException.class, () -> p.lt(Filters.eq("x", 1)));
            assertThrows(IllegalArgumentException.class, () -> p.eq(Filters.expr(" ")));
            assertThrows(IllegalArgumentException.class, () -> p.ne(Filters.eq("x", 1)));
            // the equality operators accept null and render it as IS [NOT] NULL instead of throwing
            assertEquals("age IS NULL", p.eq(null).toString());
            assertEquals("age IS NOT NULL", p.ne(null).toString());
        }

        @Test
        void testComparisonOperators() {
            NamedProperty value = NamedProperty.of("value");

            Equal eq = value.eq(100);
            NotEqual ne = value.ne(0);
            GreaterThan gt = value.gt(50);
            GreaterThanOrEqual ge = value.ge(50);
            LessThan lt = value.lt(150);
            LessThanOrEqual le = value.le(150);

            assertNotNull(eq);
            assertNotNull(ne);
            assertNotNull(gt);
            assertNotNull(ge);
            assertNotNull(lt);
            assertNotNull(le);
        }

        @Test
        void testEachComparatorMapsToCorrectOperator() {
            // Verify NO copy/paste bug in operator mapping for any comparator method.
            NamedProperty p = NamedProperty.of("col");
            assertEquals(Operator.EQUAL, p.equal(1).operator());
            assertEquals(Operator.EQUAL, p.eq(1).operator());
            assertEquals(Operator.NOT_EQUAL, p.notEqual(1).operator());
            assertEquals(Operator.NOT_EQUAL, p.ne(1).operator());
            assertEquals(Operator.GREATER_THAN, p.greaterThan(1).operator());
            assertEquals(Operator.GREATER_THAN, p.gt(1).operator());
            assertEquals(Operator.GREATER_THAN_OR_EQUAL, p.greaterThanOrEqual(1).operator());
            assertEquals(Operator.GREATER_THAN_OR_EQUAL, p.ge(1).operator());
            assertEquals(Operator.LESS_THAN, p.lessThan(1).operator());
            assertEquals(Operator.LESS_THAN, p.lt(1).operator());
            assertEquals(Operator.LESS_THAN_OR_EQUAL, p.lessThanOrEqual(1).operator());
            assertEquals(Operator.LESS_THAN_OR_EQUAL, p.le(1).operator());
        }
    }

    @Nested
    class IsPredicates {
        @Test
        void testNonFiniteNumbersAreRejectedOnlyWhenRenderedAsLiterals() {
            final NamedProperty ratio = NamedProperty.of("ratio");
            for (final Condition condition : List.of(ratio.eq(Double.NaN), ratio.equalsAny(new float[] { Float.NEGATIVE_INFINITY }),
                    ratio.in(new double[] { Double.POSITIVE_INFINITY }), ratio.between(0, Double.NaN))) {
                assertFalse(condition.parameters().isEmpty());
                assertThrows(IllegalArgumentException.class, condition::toString);
            }

            final NamedProperty other = NamedProperty.of("otherRatio");
            assertThrows(IllegalArgumentException.class, () -> ratio.eq(other));
            assertThrows(IllegalArgumentException.class, () -> ratio.in(List.of(other)));
            assertEquals("ratio = otherRatio", ratio.eq(Filters.expr(other.propName())).toString());
        }

        @Test
        void testNullChecks() {
            NamedProperty field = NamedProperty.of("optionalField");

            IsNull isNull = field.isNull();
            IsNotNull isNotNull = field.isNotNull();

            assertNotNull(isNull);
            assertNotNull(isNotNull);
        }

        @Test
        void testNullEmptySymmetry() {
            assertEquals(Filters.isNullOrEmpty("name"), NamedProperty.of("name").isNullOrEmpty());
            assertEquals(Filters.isNotNullAndNotEmpty("name"), NamedProperty.of("name").isNotNullAndNotEmpty());
        }

        @Test
        void testIsAndIsNotRenderBooleansAndNullAsKeywords() {
            final NamedProperty flag = NamedProperty.of("active");
            assertEquals("active IS TRUE", flag.isTrue().toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
            assertEquals("active IS FALSE", flag.isFalse().toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
            assertEquals("active IS NULL", flag.is(null).toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
            assertEquals("active IS NOT NULL", flag.isNot(null).toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
        }

        @Test
        void testIsAndIsNotWithBooleanNullSqlExpressionAndInvalidArguments() {
            final NamedProperty flag = NamedProperty.of("isActive");

            final Is isTrue = flag.is(Boolean.TRUE);
            final Is isFalse = flag.is(Boolean.FALSE);
            final Is isNull = flag.is(null);
            final Is isUnknown = flag.is(Filters.expr("UNKNOWN"));

            assertEquals("is_active IS TRUE", isTrue.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("is_active IS FALSE", isFalse.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("is_active IS NULL", isNull.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("is_active IS UNKNOWN", isUnknown.toSql(NamingPolicy.SNAKE_CASE));
            assertTrue(isTrue.parameters().isEmpty());
            assertTrue(isFalse.parameters().isEmpty());
            assertTrue(isNull.parameters().isEmpty());
            assertTrue(isUnknown.parameters().isEmpty());
            assertEquals(flag.isTrue(), isTrue);
            assertEquals(flag.isFalse(), isFalse);
            assertEquals(Filters.is("isActive", true), isTrue);
            assertEquals(Filters.is("isActive", Filters.expr("UNKNOWN")), isUnknown);

            final IsNot isNotTrue = flag.isNot(Boolean.TRUE);
            final IsNot isNotFalse = flag.isNot(Boolean.FALSE);
            final IsNot isNotNull = flag.isNot(null);
            final IsNot isNotUnknown = flag.isNot(Filters.expr("UNKNOWN"));

            assertEquals("is_active IS NOT TRUE", isNotTrue.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("is_active IS NOT FALSE", isNotFalse.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("is_active IS NOT NULL", isNotNull.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("is_active IS NOT UNKNOWN", isNotUnknown.toSql(NamingPolicy.SNAKE_CASE));
            assertTrue(isNotTrue.parameters().isEmpty());
            assertTrue(isNotFalse.parameters().isEmpty());
            assertTrue(isNotNull.parameters().isEmpty());
            assertTrue(isNotUnknown.parameters().isEmpty());
            assertEquals(Filters.isNot("isActive", false), isNotFalse);
            assertEquals(Filters.isNot("isActive", Filters.expr("UNKNOWN")), isNotUnknown);

            // Invalid arguments for IS / IS NOT (only null, Boolean, and valid SqlExpression are permitted).
            final List<Object> invalidOperands = List.of("TRUE", 1, Filters.eq("a", 1), Filters.subQuery("SELECT 1"), Filters.expr(" "),
                    Filters.expr("/* c */"), NamedProperty.of("other"));

            for (final Object invalid : invalidOperands) {
                assertThrows(IllegalArgumentException.class, () -> flag.is(invalid), String.valueOf(invalid));
                assertThrows(IllegalArgumentException.class, () -> flag.isNot(invalid), String.valueOf(invalid));
            }

            final NamedProperty uninitialized = new NamedProperty();
            assertThrows(IllegalArgumentException.class, () -> uninitialized.is(true));
            assertThrows(IllegalArgumentException.class, () -> uninitialized.isNot(false));
        }

        @Test
        void testIsNotTrueAndIsNotFalseMatchFiltersAndRenderBooleanKeywords() {
            final NamedProperty flag = NamedProperty.of("active");
            assertEquals(Filters.isNotTrue("active"), flag.isNotTrue());
            assertEquals(Filters.isNotFalse("active"), flag.isNotFalse());
            assertEquals("active IS NOT TRUE", flag.isNotTrue().toSql(NamingPolicy.NO_CHANGE));
            assertEquals("active IS NOT FALSE", flag.isNotFalse().toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testIsNull() {
            NamedProperty np = NamedProperty.of("deletedDate");
            IsNull isNull = np.isNull();

            assertNotNull(isNull);
            assertEquals("deletedDate", isNull.propName());
        }

        @Test
        void testIsNotNull() {
            NamedProperty np = NamedProperty.of("email");
            IsNotNull isNotNull = np.isNotNull();

            assertNotNull(isNotNull);
            assertEquals("email", isNotNull.propName());
        }

        @Test
        void testIsNullOrZeroAndIsNotNullAndNotZeroRenderAlternativePredicates() {
            final NamedProperty score = NamedProperty.of("score");
            assertEquals("((score IS NULL) OR (score = 0))", score.isNullOrZero().toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
            assertEquals("((score IS NOT NULL) AND (score != 0))", score.isNotNullAndNotZero().toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
        }

        @Test
        void testNaNAndInfinityFactories() {
            NamedProperty prop = NamedProperty.of("ratio");

            assertEquals("ratio IS NAN", prop.isNaN().toString());
            assertEquals("ratio IS NOT NAN", prop.isNotNaN().toString());
            assertEquals("ratio IS INFINITE", prop.isInfinite().toString());
            assertEquals("ratio IS NOT INFINITE", prop.isNotInfinite().toString());
        }
    }

    @Nested
    class Ranges {
        @Test
        void testBetween() {
            NamedProperty np = NamedProperty.of("age");
            Between between = np.between(18, 65);

            assertNotNull(between);
            assertEquals("age", between.propName());
            assertEquals(18, (Integer) between.minValue());
            assertEquals(65, (Integer) between.maxValue());
        }

        @Test
        void testBetween_nullBound_throwsIAE() {
            NamedProperty p = NamedProperty.of("age");
            assertThrows(IllegalArgumentException.class, () -> p.between(null, 65));
            assertThrows(IllegalArgumentException.class, () -> p.between(18, null));
            assertThrows(IllegalArgumentException.class, () -> p.notBetween(null, 65));
            assertThrows(IllegalArgumentException.class, () -> p.notBetween(18, null));
            assertThrows(IllegalArgumentException.class, () -> p.between(Filters.expr(" "), 65));
            assertThrows(IllegalArgumentException.class, () -> p.notBetween(18, Filters.eq("x", 1)));
            assertEquals("age BETWEEN 18 AND 65", p.between(18, 65).toString());
        }

        @Test
        void testBetweenRangeOrderPreserved() {
            // NamedProperty.between(min, max) must forward min and max in that order.
            NamedProperty p = NamedProperty.of("age");
            Between b = p.between(18, 65);
            assertEquals(Integer.valueOf(18), b.minValue());
            assertEquals(Integer.valueOf(65), b.maxValue());
        }

        @Test
        void testBetweenWithStrings() {
            NamedProperty code = NamedProperty.of("code");

            Between between = code.between("A", "Z");

            assertNotNull(between);
            assertEquals("code", between.propName());
            assertEquals("A", between.minValue());
            assertEquals("Z", between.maxValue());
        }

        @Test
        void testNotBetween() {
            final NamedProperty property = NamedProperty.of("age");
            final NotBetween condition = property.notBetween(18, 65);

            assertEquals("age", condition.propName());
            assertEquals(Integer.valueOf(18), condition.minValue());
            assertEquals(Integer.valueOf(65), condition.maxValue());
        }

        @Test
        void testRangeHelpersPreserveOpenAndClosedBounds() {
            final NamedProperty score = NamedProperty.of("score");
            assertEquals("((score > 1) AND (score < 10))", score.gtAndLt(1, 10).toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
            assertEquals("((score >= 1) AND (score < 10))", score.geAndLt(1, 10).toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
            assertEquals("((score >= 1) AND (score <= 10))", score.geAndLe(1, 10).toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
            assertEquals("((score > 1) AND (score <= 10))", score.gtAndLe(1, 10).toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
        }

        @Test
        void testRangeConvenienceMethodsParametersFiltersParityAndNegativeCases() {
            final NamedProperty score = NamedProperty.of("userScore");

            final And gtAndLt = score.gtAndLt(10, 90);
            final And geAndLt = score.geAndLt(10, 90);
            final And geAndLe = score.geAndLe(10, 90);
            final And gtAndLe = score.gtAndLe(10, 90);

            assertEquals(List.of(10, 90), gtAndLt.parameters());
            assertEquals(List.of(10, 90), geAndLt.parameters());
            assertEquals(List.of(10, 90), geAndLe.parameters());
            assertEquals(List.of(10, 90), gtAndLe.parameters());

            // Parity with Filters factory methods.
            assertEquals(Filters.gtAndLt("userScore", 10, 90), gtAndLt);
            assertEquals(Filters.gtAndLt("userScore", 10, 90).hashCode(), gtAndLt.hashCode());
            assertEquals(Filters.geAndLt("userScore", 10, 90), geAndLt);
            assertEquals(Filters.geAndLt("userScore", 10, 90).hashCode(), geAndLt.hashCode());
            assertEquals(Filters.geAndLe("userScore", 10, 90), geAndLe);
            assertEquals(Filters.geAndLe("userScore", 10, 90).hashCode(), geAndLe.hashCode());
            assertEquals(Filters.gtAndLe("userScore", 10, 90), gtAndLe);
            assertEquals(Filters.gtAndLe("userScore", 10, 90).hashCode(), gtAndLe.hashCode());

            // SubQuery bounds splice parameters in order.
            final SubQuery minSub = Filters.subQuery("bounds", List.of("lo"), Filters.eq("kind", "min"));
            final SubQuery maxSub = Filters.subQuery("bounds", List.of("hi"), Filters.eq("kind", "max"));
            assertEquals(List.of("min", "max"), score.geAndLt(minSub, maxSub).parameters());

            // Negative cases across all four range helpers: null bounds, invalid operands, and uninitialized property.
            final SubQuery multiColSub = Filters.subQuery("bounds", List.of("lo", "hi"), (Condition) null);
            final List<Object> invalidOperands = Arrays.asList(null, Filters.expr(" "), Filters.eq("a", 1), NamedProperty.of("other"), multiColSub);

            for (final Object invalid : invalidOperands) {
                assertThrows(IllegalArgumentException.class, () -> score.gtAndLt(invalid, 100), "gtAndLt min: " + invalid);
                assertThrows(IllegalArgumentException.class, () -> score.gtAndLt(0, invalid), "gtAndLt max: " + invalid);
                assertThrows(IllegalArgumentException.class, () -> score.geAndLt(invalid, 100), "geAndLt min: " + invalid);
                assertThrows(IllegalArgumentException.class, () -> score.geAndLt(0, invalid), "geAndLt max: " + invalid);
                assertThrows(IllegalArgumentException.class, () -> score.geAndLe(invalid, 100), "geAndLe min: " + invalid);
                assertThrows(IllegalArgumentException.class, () -> score.geAndLe(0, invalid), "geAndLe max: " + invalid);
                assertThrows(IllegalArgumentException.class, () -> score.gtAndLe(invalid, 100), "gtAndLe min: " + invalid);
                assertThrows(IllegalArgumentException.class, () -> score.gtAndLe(0, invalid), "gtAndLe max: " + invalid);
            }

            final NamedProperty uninitialized = new NamedProperty();
            assertThrows(IllegalArgumentException.class, () -> uninitialized.gtAndLt(1, 10));
            assertThrows(IllegalArgumentException.class, () -> uninitialized.geAndLt(1, 10));
            assertThrows(IllegalArgumentException.class, () -> uninitialized.geAndLe(1, 10));
            assertThrows(IllegalArgumentException.class, () -> uninitialized.gtAndLe(1, 10));
        }

        @Test
        void testRangeAndPatternPlaceholdersMatchFilters() {
            final NamedProperty age = NamedProperty.of("age");
            assertEquals(Filters.between("age"), age.between());
            assertEquals(Filters.notBetween("age"), age.notBetween());
            assertEquals(Filters.gtAndLt("age"), age.gtAndLt());
            assertEquals(Filters.geAndLt("age"), age.geAndLt());
            assertEquals(Filters.geAndLe("age"), age.geAndLe());
            assertEquals(Filters.gtAndLe("age"), age.gtAndLe());
            assertEquals(Filters.like("age"), age.like());
            assertEquals(Filters.notLike("age"), age.notLike());
        }
    }

    @Nested
    class Patterns {
        @Test
        void testLike() {
            NamedProperty np = NamedProperty.of("name");
            Like like = np.like("John%");

            assertNotNull(like);
            assertEquals("name", like.propName());
            // Like extends Binary which has getValue()
            assertEquals("John%", like.propValue());
        }

        // Removed: testBtDeprecatedMethod() - bt() method has been removed. Use between() instead.
        @Test
        void testLikePatterns() {
            NamedProperty name = NamedProperty.of("name");

            Like starts = name.startsWith("John");
            Like ends = name.endsWith("Smith");
            Like contains = name.contains("middle");
            Like custom = name.like("J%n");

            assertNotNull(starts);
            assertNotNull(ends);
            assertNotNull(contains);
            assertNotNull(custom);
        }

        @Test
        void testLikeWildcardsAreCorrectlyPlaced() {
            NamedProperty p = NamedProperty.of("col");
            assertEquals("foo%", p.startsWith("foo").propValue());
            assertEquals("%foo", p.endsWith("foo").propValue());
            assertEquals("%foo%", p.contains("foo").propValue());
            assertEquals("foo%", p.notStartsWith("foo").propValue());
            assertEquals("%foo", p.notEndsWith("foo").propValue());
            assertEquals("%foo%", p.notContains("foo").propValue());
        }

        @Test
        void testLikeAndNotLikeRenderExpressionPatternsWithoutQuoting() {
            final NamedProperty name = NamedProperty.of("name");

            assertEquals("name LIKE CONCAT(?, '%')", name.like(SqlExpression.of("CONCAT(?, '%')")).toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
            assertEquals("name NOT LIKE CONCAT(?, '%')",
                    name.notLike(SqlExpression.of("CONCAT(?, '%')")).toSql(com.landawn.abacus.util.NamingPolicy.NO_CHANGE));
        }

        @Test
        void testLikeAndNotLikeObjectOverloadsWithScalarSubQueryAndNegativeCases() {
            final NamedProperty name = NamedProperty.of("displayName");
            final SubQuery scalarPattern = Filters.subQuery("patterns", List.of("patternValue"), Filters.eq("active", true));

            final Like likeSub = name.like(scalarPattern);
            final NotLike notLikeSub = name.notLike(scalarPattern);

            assertEquals("display_name LIKE (SELECT pattern_value FROM patterns WHERE active = true)", likeSub.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("display_name NOT LIKE (SELECT pattern_value FROM patterns WHERE active = true)", notLikeSub.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals(List.of(true), likeSub.parameters());
            assertEquals(List.of(true), notLikeSub.parameters());
            assertEquals(Filters.like("displayName", scalarPattern), likeSub);
            assertEquals(Filters.notLike("displayName", scalarPattern), notLikeSub);

            // Negative cases: null, multi-column SubQuery, blank/comment-only SqlExpression, predicate, quantified, NamedProperty.
            final SubQuery multiColSub = Filters.subQuery("patterns", List.of("a", "b"), (Condition) null);
            assertThrows(IllegalArgumentException.class, () -> name.like((Object) null));
            assertThrows(IllegalArgumentException.class, () -> name.notLike((Object) null));
            assertThrows(IllegalArgumentException.class, () -> name.like((String) null));
            assertThrows(IllegalArgumentException.class, () -> name.notLike((String) null));

            for (final Object invalid : List.of(multiColSub, Filters.expr("   "), Filters.expr("/* comment */"), Filters.eq("a", 1), Filters.any(scalarPattern),
                    NamedProperty.of("other"))) {
                assertThrows(IllegalArgumentException.class, () -> name.like(invalid), String.valueOf(invalid));
                assertThrows(IllegalArgumentException.class, () -> name.notLike(invalid), String.valueOf(invalid));
            }

            final NamedProperty uninitialized = new NamedProperty();
            assertThrows(IllegalArgumentException.class, () -> uninitialized.like((Object) "A%"));
            assertThrows(IllegalArgumentException.class, () -> uninitialized.notLike((Object) "A%"));
        }

        @Test
        void testNotLike() {
            NamedProperty np = NamedProperty.of("email");
            NotLike notLike = np.notLike("%@temp.com");

            assertNotNull(notLike);
            assertEquals("email", notLike.propName());
            // NotLike extends Binary which has getValue()
            assertEquals("%@temp.com", notLike.propValue());
        }

        @Test
        void testStartsWith() {
            NamedProperty np = NamedProperty.of("code");
            Like startsWith = np.startsWith("PRD");

            assertNotNull(startsWith);
            assertEquals("code", startsWith.propName());
            assertTrue(startsWith.propValue().toString().endsWith("%"));
        }

        @Test
        void testNotStartsWith() {
            final NamedProperty property = NamedProperty.of("code");
            final NotLike condition = property.notStartsWith("TMP");

            assertEquals("code", condition.propName());
            assertEquals("TMP%", condition.propValue());
        }

        @Test
        void testEndsWith() {
            NamedProperty np = NamedProperty.of("filename");
            Like endsWith = np.endsWith(".pdf");

            assertNotNull(endsWith);
            assertEquals("filename", endsWith.propName());
            assertTrue(endsWith.propValue().toString().startsWith("%"));
        }

        @Test
        void testNotEndsWith() {
            final NamedProperty property = NamedProperty.of("email");
            final NotLike condition = property.notEndsWith("@temp.com");

            assertEquals("email", condition.propName());
            assertEquals("%@temp.com", condition.propValue());
        }

        @Test
        void testContains() {
            NamedProperty np = NamedProperty.of("description");
            Like contains = np.contains("important");

            assertNotNull(contains);
            assertEquals("description", contains.propName());
            String value = contains.propValue().toString();
            assertTrue(value.startsWith("%"));
            assertTrue(value.endsWith("%"));
        }

        @Test
        void testNotContains() {
            final NamedProperty property = NamedProperty.of("description");
            final NotLike condition = property.notContains("draft");

            assertEquals("description", condition.propName());
            assertEquals("%draft%", condition.propValue());
        }
    }

    @Nested
    class Membership {
        @Test
        void testIn_AllPrimitiveArrayTypes() {
            // Regression: boolean[], char[], byte[], short[] and float[] used to bind to in(Object...)
            // as a SINGLE element and render as one quoted string literal, e.g. "col IN ('[1, 2]')".
            assertEquals("active IN (true, false)", NamedProperty.of("active").in(new boolean[] { true, false }).toString());
            assertEquals("grade IN ('A', 'B', 'C')", NamedProperty.of("grade").in(new char[] { 'A', 'B', 'C' }).toString());
            assertEquals("flag IN (0, 1, 2)", NamedProperty.of("flag").in(new byte[] { 0, 1, 2 }).toString());
            assertEquals("level IN (1, 2, 3)", NamedProperty.of("level").in(new short[] { 1, 2, 3 }).toString());
            assertEquals("ratio IN (0.25, 0.5, 0.75)", NamedProperty.of("ratio").in(new float[] { 0.25f, 0.5f, 0.75f }).toString());

            // Parity with the Filters counterparts.
            assertEquals(Filters.in("active", new boolean[] { true, false }), NamedProperty.of("active").in(new boolean[] { true, false }));
            assertEquals(Filters.in("grade", new char[] { 'A', 'B' }), NamedProperty.of("grade").in(new char[] { 'A', 'B' }));
            assertEquals(Filters.in("flag", new byte[] { 0, 1 }), NamedProperty.of("flag").in(new byte[] { 0, 1 }));
            assertEquals(Filters.in("level", new short[] { 1, 2 }), NamedProperty.of("level").in(new short[] { 1, 2 }));
            assertEquals(Filters.in("ratio", new float[] { 0.5f, 1.5f }), NamedProperty.of("ratio").in(new float[] { 0.5f, 1.5f }));

            final NamedProperty p = NamedProperty.of("col");
            assertThrows(IllegalArgumentException.class, () -> p.in((boolean[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.in(new boolean[0]));
            assertThrows(IllegalArgumentException.class, () -> p.in((char[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.in(new char[0]));
            assertThrows(IllegalArgumentException.class, () -> p.in((byte[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.in(new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> p.in((short[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.in(new short[0]));
            assertThrows(IllegalArgumentException.class, () -> p.in((float[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.in(new float[0]));
        }

        @Test
        void testIn_DoubleArray() {
            final NamedProperty property = NamedProperty.of("rate");
            final In condition = property.in(new double[] { 1.5, 2.0, 2.5 });

            assertNotNull(condition);
            assertEquals("rate", condition.propName());
            assertEquals(3, condition.values().size());
        }

        @Test
        void testIn_DoubleArray_SingleElement() {
            final NamedProperty property = NamedProperty.of("score");
            final In condition = property.in(new double[] { 99.9 });

            assertEquals(1, condition.values().size());
        }

        @Test
        void testIn_LongArray() {
            final NamedProperty property = NamedProperty.of("user_id");
            final In condition = property.in(new long[] { 1001L, 1002L, 1003L });

            assertNotNull(condition);
            assertEquals("user_id", condition.propName());
            assertEquals(3, condition.values().size());
        }

        @Test
        void testIn_LongArray_SingleElement() {
            final NamedProperty property = NamedProperty.of("id");
            final In condition = property.in(new long[] { 42L });

            assertEquals(1, condition.values().size());
        }

        @Test
        void testIn_nullOrPredicateElement_throwsIAE() {
            NamedProperty p = NamedProperty.of("status");
            assertThrows(IllegalArgumentException.class, () -> p.in("a", null));
            assertThrows(IllegalArgumentException.class, () -> p.in(Arrays.asList("a", null)));
            assertThrows(IllegalArgumentException.class, () -> p.notIn("a", null));
            assertThrows(IllegalArgumentException.class, () -> p.notIn(Arrays.asList("a", null)));
            assertThrows(IllegalArgumentException.class, () -> p.in("a", Filters.eq("x", 1)));
            assertThrows(IllegalArgumentException.class, () -> p.notIn(Arrays.asList("a", Filters.eq("x", 1))));
            assertThrows(IllegalArgumentException.class, () -> p.in("a", Filters.expr(" ")));
            assertThrows(IllegalArgumentException.class, () -> p.notIn("a", Filters.expr(" ")));
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny("a", Filters.eq("x", 1)));
            assertThrows(IllegalArgumentException.class, () -> p.equalsAny(Arrays.asList("a", Filters.expr(" "))));
            assertEquals("status IN ('a', 'b')", p.in("a", "b").toString());
        }

        @Test
        void testInAndNotInWithSubQuery() {
            SubQuery subQuery = Filters.subQuery("SELECT id FROM active_users");

            InSubQuery inCondition = NamedProperty.of("user_id").in(subQuery);
            assertEquals("user_id IN (SELECT id FROM active_users)", inCondition.toString());

            NotInSubQuery notInCondition = NamedProperty.of("user_id").notIn(subQuery);
            assertEquals("user_id NOT IN (SELECT id FROM active_users)", notInCondition.toString());
        }

        @Test
        void testInEmptyArrayThrowsViaAbstractInCheck() {
            // Filters.in -> new In which checks notEmpty
            NamedProperty p = NamedProperty.of("col");
            assertThrows(IllegalArgumentException.class, () -> p.in(new int[] {}));
            assertThrows(IllegalArgumentException.class, () -> p.in(new long[] {}));
            assertThrows(IllegalArgumentException.class, () -> p.in(new double[] {}));
            assertThrows(IllegalArgumentException.class, () -> p.in(java.util.Collections.emptyList()));
        }

        @Test
        void testInWithArray() {
            NamedProperty prop = NamedProperty.of("status");
            In condition = prop.in("active", "pending", "approved");

            assertEquals("status", condition.propName());
            assertEquals(3, condition.values().size());
        }

        @Test
        void testInWithCollection() {
            NamedProperty np = NamedProperty.of("id");
            Set<Integer> ids = new HashSet<>(Arrays.asList(1, 2, 3, 4, 5));

            In in = np.in(ids);

            assertNotNull(in);
            assertEquals("id", in.propName());
            assertEquals(5, in.values().size());
        }

        @Test
        void testInWithPrimitiveArray() {
            NamedProperty prop = NamedProperty.of("id");
            In condition = prop.in(new int[] { 1, 2, 3 });

            assertEquals(Arrays.asList(1, 2, 3), condition.parameters());
        }

        @Test
        void testInWithSingleValue() {
            NamedProperty id = NamedProperty.of("id");

            In in = id.in(1);

            assertNotNull(in);
            assertEquals("id", in.propName());
            assertEquals(1, in.values().size());
        }

        @Test
        void testInWithVarargs() {
            NamedProperty np = NamedProperty.of("status");
            In in = np.in("active", "pending", "approved");

            assertNotNull(in);
            assertEquals("status", in.propName());
            assertEquals(3, in.values().size());
        }

        @Test
        void testNotIn_AllPrimitiveArrayTypes() {
            // Regression: boolean[], char[], byte[], short[] and float[] used to bind to notIn(Object...)
            // as a SINGLE element and render as one quoted string literal.
            assertEquals("active NOT IN (false)", NamedProperty.of("active").notIn(new boolean[] { false }).toString());
            assertEquals("grade NOT IN ('D', 'F')", NamedProperty.of("grade").notIn(new char[] { 'D', 'F' }).toString());
            assertEquals("flag NOT IN (0, 1)", NamedProperty.of("flag").notIn(new byte[] { 0, 1 }).toString());
            assertEquals("level NOT IN (0, 9)", NamedProperty.of("level").notIn(new short[] { 0, 9 }).toString());
            assertEquals("ratio NOT IN (0.0, 1.0)", NamedProperty.of("ratio").notIn(new float[] { 0.0f, 1.0f }).toString());

            // Parity with the Filters counterparts.
            assertEquals(Filters.notIn("active", new boolean[] { false }), NamedProperty.of("active").notIn(new boolean[] { false }));
            assertEquals(Filters.notIn("grade", new char[] { 'D', 'F' }), NamedProperty.of("grade").notIn(new char[] { 'D', 'F' }));
            assertEquals(Filters.notIn("flag", new byte[] { 0, 1 }), NamedProperty.of("flag").notIn(new byte[] { 0, 1 }));
            assertEquals(Filters.notIn("level", new short[] { 0, 9 }), NamedProperty.of("level").notIn(new short[] { 0, 9 }));
            assertEquals(Filters.notIn("ratio", new float[] { 0.0f, 1.0f }), NamedProperty.of("ratio").notIn(new float[] { 0.0f, 1.0f }));

            final NamedProperty p = NamedProperty.of("col");
            assertThrows(IllegalArgumentException.class, () -> p.notIn((boolean[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.notIn(new boolean[0]));
            assertThrows(IllegalArgumentException.class, () -> p.notIn((char[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.notIn(new char[0]));
            assertThrows(IllegalArgumentException.class, () -> p.notIn((byte[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.notIn(new byte[0]));
            assertThrows(IllegalArgumentException.class, () -> p.notIn((short[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.notIn(new short[0]));
            assertThrows(IllegalArgumentException.class, () -> p.notIn((float[]) null));
            assertThrows(IllegalArgumentException.class, () -> p.notIn(new float[0]));
        }

        @Test
        void testNotIn_Collection() {
            final NamedProperty property = NamedProperty.of("department");
            final NotIn condition = property.notIn(java.util.Arrays.asList("Temp", "Archived"));

            assertNotNull(condition);
            assertEquals("department", condition.propName());
            assertEquals(2, condition.values().size());
        }

        @Test
        void testNotIn_Collection_SingleElement() {
            final NamedProperty property = NamedProperty.of("type");
            final NotIn condition = property.notIn(java.util.Collections.singletonList("invalid"));

            assertEquals(1, condition.values().size());
        }

        @Test
        void testNotIn_DoubleArray() {
            final NamedProperty property = NamedProperty.of("rate");
            final NotIn condition = property.notIn(new double[] { 0.0, -1.0 });

            assertNotNull(condition);
            assertEquals("rate", condition.propName());
            assertEquals(2, condition.values().size());
        }

        @Test
        void testNotIn_DoubleArray_SingleElement() {
            final NamedProperty property = NamedProperty.of("score");
            final NotIn condition = property.notIn(new double[] { 0.0 });

            assertEquals(1, condition.values().size());
        }

        @Test
        void testNotIn_LongArray() {
            final NamedProperty property = NamedProperty.of("user_id");
            final NotIn condition = property.notIn(new long[] { 999L, 1000L });

            assertNotNull(condition);
            assertEquals("user_id", condition.propName());
            assertEquals(2, condition.values().size());
        }

        @Test
        void testNotIn_LongArray_SingleElement() {
            final NamedProperty property = NamedProperty.of("id");
            final NotIn condition = property.notIn(new long[] { 42L });

            assertEquals(1, condition.values().size());
        }

        @Test
        void testNotIn_ObjectVarargs() {
            final NamedProperty property = NamedProperty.of("status");
            final NotIn condition = property.notIn("deleted", "archived");

            assertNotNull(condition);
            assertEquals("status", condition.propName());
            assertEquals(2, condition.values().size());
        }

        @Test
        void testNotIn_ObjectVarargs_SingleValue() {
            final NamedProperty property = NamedProperty.of("type");
            final NotIn condition = property.notIn("invalid");

            assertEquals(1, condition.values().size());
        }

        @Test
        void testNotInWithPrimitiveArray() {
            NamedProperty prop = NamedProperty.of("id");
            NotIn condition = prop.notIn(new int[] { 4, 5, 6 });

            assertEquals(Arrays.asList(4, 5, 6), condition.parameters());
        }
    }

    @Nested
    class Identity {
        @Test
        void testHashCode() {
            NamedProperty np1 = NamedProperty.of("age");
            NamedProperty np2 = NamedProperty.of("age");

            assertEquals(np1.hashCode(), np2.hashCode());
        }

        @Test
        void testHashCodeDifferent() {
            NamedProperty np1 = NamedProperty.of("age");
            NamedProperty np2 = NamedProperty.of("name");

            assertNotEquals(np1.hashCode(), np2.hashCode());
        }

        @Test
        void testEqualityIsCaseSensitive() {
            NamedProperty lower = NamedProperty.of("CaseTest_zzz");
            NamedProperty upper = NamedProperty.of("casetest_zzz");
            // They should be distinct instances and not equal.
            assertNotSame(lower, upper);
            assertNotEquals(lower, upper);
        }

        @Test
        void testEqualityIsWhitespaceSensitive() {
            // " foo" vs "foo" must not be equal.
            NamedProperty noSpace = NamedProperty.of("zzz_uniq");
            NamedProperty leadSpace = NamedProperty.of(" zzz_uniq");
            assertNotSame(noSpace, leadSpace);
            assertNotEquals(noSpace, leadSpace);
        }

        @Test
        void testEquals() {
            NamedProperty np1 = NamedProperty.of("status");
            NamedProperty np2 = NamedProperty.of("status");

            assertEquals(np1, np2);
        }

        @Test
        void testEqualsDifferentProperty() {
            NamedProperty np1 = NamedProperty.of("age");
            NamedProperty np2 = NamedProperty.of("name");

            assertNotEquals(np1, np2);
        }

        @Test
        void testEqualsDifferentType() {
            NamedProperty np = NamedProperty.of("test");

            assertNotEquals(np, "not a named property");
        }

        @Test
        void testEqualsNull() {
            NamedProperty np = NamedProperty.of("test");

            assertNotEquals(np, null);
        }

        @Test
        void testEqualsSameInstance() {
            NamedProperty np = NamedProperty.of("test");

            assertEquals(np, np);
        }

        @Test
        void testUninitializedDefaultConstructorHashCodeAndInvalidPropertyNames() {
            final NamedProperty uninitialized = new NamedProperty();
            assertEquals(0, uninitialized.hashCode());
            assertEquals(uninitialized, new NamedProperty());

            for (final String bad : List.of("\u00A0", "\u0000", "/* comment */", "-- comment", "id /* unclosed")) {
                assertThrows(IllegalArgumentException.class, () -> new NamedProperty(bad), bad);
                assertThrows(IllegalArgumentException.class, () -> NamedProperty.of(bad), bad);
            }
        }

        @Test
        void testToString() {
            NamedProperty np = NamedProperty.of("username");

            assertEquals("username", np.toString());
        }

        @Test
        void testToStringForUninitializedProperty() {
            final NamedProperty uninitialized = new NamedProperty();
            assertEquals("null", uninitialized.toString());
        }
    }

    @Nested
    class Composition {
        @Test
        void testChainedConditions() {
            NamedProperty age = NamedProperty.of("age");

            Equal eq = age.eq(25);
            GreaterThan gt = age.gt(18);
            Between between = age.between(20, 30);

            assertNotNull(eq);
            assertNotNull(gt);
            assertNotNull(between);
        }

        @Test
        void testComplexUsageWithOr() {
            NamedProperty priority = NamedProperty.of("priority");

            Or or = priority.equalsAny(1, 2, 3, 4, 5);

            assertEquals(5, or.conditions().size());
        }

        @Test
        void testMultipleNamedProperties() {
            NamedProperty username = NamedProperty.of("username");
            NamedProperty email = NamedProperty.of("email");
            NamedProperty age = NamedProperty.of("age");

            assertNotNull(username);
            assertNotNull(email);
            assertNotNull(age);

            assertNotSame(username, email);
            assertNotSame(email, age);
        }
    }
}
