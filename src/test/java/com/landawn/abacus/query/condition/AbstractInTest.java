package com.landawn.abacus.query.condition;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.query.entity.AccountContact;
import com.landawn.abacus.util.NamingPolicy;

public class AbstractInTest extends TestBase {

    @Nested
    class Construction {
        @Test
        void testDefaultConstructor_EmptyState() {
            final EmptyAbstractIn left = new EmptyAbstractIn();
            final EmptyAbstractIn right = new EmptyAbstractIn();

            assertNull(left.propName());
            assertTrue(left.values().isEmpty());
            assertTrue(left.parameters().isEmpty());
            assertEquals(left, right);
            assertEquals(left.hashCode(), right.hashCode());
        }

        @Test
        void testConstructorsSnapshotMembersBeforeRunningCustomAccessors() {
            final List<Object> source = new ArrayList<>();
            final SqlExpression expression = new SqlExpression("col") {
                @Override
                public String literal() {
                    if (source.size() > 1) {
                        source.removeLast();
                    }
                    return super.literal();
                }
            };

            // Removing the last element can end an ArrayList iterator early without throwing.
            source.add(expression);
            source.add(7);
            assertEquals(List.of(7), new In("x", source).parameters());
            source.clear();
            source.add(expression);
            source.add(8);
            assertEquals(List.of(8), new Binary("x", Operator.NOT_IN, source).parameters());
            source.clear();
            source.add(expression);
            source.add(9);
            assertEquals(List.of(9), NamedProperty.of("x").equalsAny(source).parameters());

            final Object[] array = { null, 11 };
            array[0] = new SqlExpression("col") {
                @Override
                public String literal() {
                    array[1] = 99;
                    return super.literal();
                }
            };
            assertEquals(List.of(11), new Binary("x", Operator.IN, array).parameters());
        }

        @Test
        void testConstructorsValidateDefensiveSnapshotsAreNonEmpty() {
            final NominallyNonEmptyCollection<Object> emptySnapshot = new NominallyNonEmptyCollection<>();

            assertThrows(IllegalArgumentException.class, () -> new TestAbstractIn("status", emptySnapshot));
            assertThrows(IllegalArgumentException.class, () -> new TestRowAbstractIn(new NominallyNonEmptyCollection<>(), Arrays.asList(Arrays.asList(1))));
            assertThrows(IllegalArgumentException.class, () -> new TestRowAbstractIn(Arrays.asList("id"), emptySnapshot));
        }

        @Test
        void testRejectsPredicateValuedMembers() {
            assertThrows(IllegalArgumentException.class, () -> new TestAbstractIn("id", Arrays.asList(Filters.eq("status", "ACTIVE"), 2)));
        }

        @Test
        void testRejectsQuantifiedValueElements() {
            final SubQuery subQuery = Filters.subQuery("SELECT id FROM users");

            assertThrows(IllegalArgumentException.class, () -> new TestAbstractIn("x", Arrays.asList(1, new All(subQuery))));
            assertThrows(IllegalArgumentException.class, () -> new TestAbstractIn("x", Arrays.asList(new Any(subQuery))));
            assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(1, new Some(subQuery)))));
        }

        @Test
        void testRejectsQueryStructuralValueElements() {
            final Criteria criteria = Criteria.builder().where(Filters.eq("y", 1)).build();

            assertThrows(IllegalArgumentException.class, () -> new TestAbstractIn("x", Arrays.asList(1, new Where(Filters.eq("y", 1)))));
            assertThrows(IllegalArgumentException.class, () -> new TestAbstractIn("x", Arrays.asList(1, criteria)));
            assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(1, new On("a", "b")))));
            assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(new OrderBy("y"), 2))));
        }

        @Test
        void testRejectsUnsupportedOperator() {
            assertThrows(IllegalArgumentException.class, () -> new TestAbstractIn("status", Operator.EQUAL, Arrays.asList("A")));
            assertThrows(IllegalArgumentException.class, () -> new TestRowAbstractIn(Operator.EQUAL));
            // A null operator is an IllegalArgumentException (previously threw NullPointerException).
            assertThrows(IllegalArgumentException.class, () -> new TestAbstractIn("status", null, Arrays.asList("A")));
            assertThrows(IllegalArgumentException.class, () -> new TestRowAbstractIn((Operator) null));
        }

        @Test
        void testFirstInvalidElementInIterationOrderIsReported() {
            // Elements are validated one at a time in index order, so the earliest bad element wins even when a later
            // element has a different problem (an earlier phase-by-phase pass reported cyclic arrays before nulls).
            final Object[] cyclic = new Object[1];
            cyclic[0] = cyclic;

            final IllegalArgumentException nullFirst = assertThrows(IllegalArgumentException.class, () -> new In("x", Arrays.asList(null, cyclic)));
            assertTrue(nullFirst.getMessage().contains("null found at index 0"), nullFirst.getMessage());

            final IllegalArgumentException conditionFirst = assertThrows(IllegalArgumentException.class,
                    () -> new In("x", Arrays.asList(Filters.eq("a", 1), null)));
            assertTrue(conditionFirst.getMessage().startsWith("values[0]"), conditionFirst.getMessage());

            final IllegalArgumentException laterNull = assertThrows(IllegalArgumentException.class, () -> new In("x", Arrays.asList(1, null)));
            assertTrue(laterNull.getMessage().contains("null found at index 1"), laterNull.getMessage());
        }

        /**
         * Mirror of {@code BinaryTest.testInCollectionSnapshotsMutableElementsAndDefensivelyExposesThem}: array
         * elements are snapshotted at construction and exposed as defensive copies by values()/parameters().
         */
        @Test
        void testInCollectionSnapshotsMutableElementsAndDefensivelyExposesThem() {
            final byte[] member = { 1, 2 };
            final TestAbstractIn condition = new TestAbstractIn("payload", Arrays.asList(member));
            final TestAbstractIn originalSnapshot = new TestAbstractIn("payload", Arrays.asList(new byte[] { 1, 2 }));
            final int hashBeforeMutation = condition.hashCode();

            // Mutating the caller's array must not leak into the condition.
            member[0] = 9;
            assertEquals("payload IN ('[1, 2]')", condition.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(hashBeforeMutation, condition.hashCode());

            // The exposed elements are copies, never the internal snapshot.
            final byte[] exposedValue = (byte[]) condition.values().get(0);
            assertNotSame(member, exposedValue);
            exposedValue[0] = 7;
            assertNotSame(exposedValue, condition.values().get(0));

            final byte[] exposedParameter = (byte[]) condition.parameters().get(0);
            exposedParameter[1] = 8;
            assertNotSame(exposedParameter, condition.parameters().get(0));

            assertEquals("payload IN ('[1, 2]')", condition.toSql(NamingPolicy.NO_CHANGE));
            assertArrayEquals(new byte[] { 1, 2 }, (byte[]) condition.parameters().get(0));
            assertEquals(originalSnapshot, condition);
            assertEquals(originalSnapshot.hashCode(), condition.hashCode());
        }

        @Test
        void testPrimitiveFactoriesValidateArrayTypeAndOwnTheBoxedMembers() {
            for (final Object invalid : new Object[] { null, new int[0], 7, "text", new Integer[] { 3 }, new byte[][] { { 4 } } }) {
                assertThrows(IllegalArgumentException.class, () -> In.ofPrimitiveArray("x", invalid));
                assertThrows(IllegalArgumentException.class, () -> NotIn.ofPrimitiveArray("x", invalid));
            }

            final byte[] bytes = { 1, 2 };
            final In in = In.ofPrimitiveArray("x", bytes);
            final NotIn notIn = NotIn.ofPrimitiveArray("x", bytes);
            bytes[1] = 99;
            assertEquals(List.of((byte) 1, (byte) 2), in.values());
            assertEquals(in.values(), notIn.values());
            assertSame(in.values(), in.parameters());
            assertSame(notIn.values(), notIn.parameters());
        }
    }

    @Nested
    class RowValues {
        @Test
        void testRejectsNullScalarAndTupleMembers() {
            assertThrows(IllegalArgumentException.class, () -> new TestAbstractIn("status", Arrays.asList("A", null, "B")));
            assertThrows(IllegalArgumentException.class, () -> new TestRowAbstractIn(Arrays.asList("id", "tenant"), Arrays.asList(Arrays.asList(1, null))));
        }

        @Test
        void testRowValueNestedBeanRejectsNullIntermediateBeanInsteadOfZeroDefault() {
            final ParentBean missingChild = new ParentBean(10L, null);
            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> new In(List.of("id", "child.code"), List.of(missingChild)));
            assertTrue(error.getMessage().contains("null found at index 1"), error.getMessage());

            final ParentBean presentChild = new ParentBean(10L, new ChildBean(42));
            final In valid = new In(List.of("id", "child.code"), List.of(presentChild));
            assertEquals(List.of(10L, 42), valid.parameters());
        }

        // When the PropInfo chain cannot resolve a dotted name (Account.getContact() declares a stale @Type), the
        // Beans.getPropValue fallback read a null intermediate bean as the leaf's primitive default (contact.id -> 0).
        @Test
        void testRowValueFallbackLookupRejectsNullIntermediateBeanInsteadOfZeroDefault() {
            final Account noContact = new Account();
            noContact.setId(6);

            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> new In(List.of("id", "contact.id"), List.of(noContact)).parameters());
            assertEquals("valueRows[0] must not contain null elements; null found at index 1", error.getMessage());

            final Account withContact = new Account();
            withContact.setId(6);
            withContact.setContact(new AccountContact(9));
            assertEquals(List.of(6L, 9L), new In(List.of("id", "contact.id"), List.of(withContact)).parameters());

            // An unknown dotted name is still reported by the full lookup.
            assertThrows(IllegalArgumentException.class, () -> new In(List.of("id", "nope.id"), List.of(withContact)));
        }

        @Test
        void testRowValueSnapshotsKeepEachRowIndependentAcrossInputTypes() {
            final Object[] first = { 1, "one" };
            final List<Object> second = new ArrayList<>(List.of(2, "two"));
            final Map<String, Object> third = new LinkedHashMap<>(Map.of("id", 3, "name", "three"));
            final In in = new In(List.of("id", "name"), List.of(first, second, third));

            first[0] = 9;
            second.clear();
            third.clear();
            assertEquals(List.of(List.of(1, "one"), List.of(2, "two"), List.of(3, "three")), in.values());
            assertEquals(List.of(1, "one", 2, "two", 3, "three"), in.parameters());
            assertThrows(UnsupportedOperationException.class, () -> ((List<?>) in.values().get(0)).clear());
        }

        @Test
        void testRowValueTuplesSnapshotMutableElementsAndDefensivelyExposeThem() {
            final byte[] first = { 1 };
            final Date second = new Date(1000L);
            final TestRowAbstractIn condition = new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(first, second)));
            final TestRowAbstractIn originalSnapshot = new TestRowAbstractIn(Arrays.asList("a", "b"),
                    Arrays.asList(Arrays.asList(new byte[] { 1 }, new Date(1000L))));
            final int hashBeforeMutation = condition.hashCode();

            first[0] = 9;
            second.setTime(2000L);

            assertEquals(hashBeforeMutation, condition.hashCode());
            assertEquals(originalSnapshot, condition);

            final List<?> tuple = (List<?>) condition.values().get(0);
            assertNotSame(first, tuple.get(0));
            assertEquals(1, ((byte[]) tuple.get(0))[0]);
            assertNotSame(second, tuple.get(1));
            assertEquals(1000L, ((Date) tuple.get(1)).getTime());

            ((byte[]) condition.parameters().get(0))[0] = 5;
            assertEquals(1, ((byte[]) condition.parameters().get(0))[0]);
            assertEquals(1000L, ((Date) condition.parameters().get(1)).getTime());
        }

        @Test
        void testRowWidthMessageIsExactForObjectArrayRows() {
            final IllegalArgumentException oversizedArray = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList((Object) new Object[] { 1, 2, 3 })));
            assertTrue(oversizedArray.getMessage().endsWith("but found 3"), oversizedArray.getMessage());

            final IllegalArgumentException undersizedList = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(1))));
            assertTrue(undersizedList.getMessage().endsWith("but found 1"), undersizedList.getMessage());

            // A Collection row knows its exact size, so the message reports it (no "at least" lower bound).
            final IllegalArgumentException oversizedList = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(1, 2, 3, 4, 5))));
            assertTrue(oversizedList.getMessage().endsWith("but found 5"), oversizedList.getMessage());
            assertFalse(oversizedList.getMessage().contains("at least"), oversizedList.getMessage());

            // A non-Collection Iterable supplies only a lower bound once a further element is known.
            final Iterable<Integer> oversizedIterable = () -> Arrays.asList(1, 2, 3, 4, 5).iterator();
            final IllegalArgumentException oversizedIter = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(oversizedIterable)));
            assertTrue(oversizedIter.getMessage().endsWith("but found at least 3"), oversizedIter.getMessage());
        }

        @Test
        void testRowValueRowsAreSnapshotBeforeAnyRowIsRead() {
            // Regression: the outer rows were iterated while reading each row, and reading a row runs caller code. An
            // ArrayList whose last row is removed while its iterator sits on the row before ends the loop early without a
            // ConcurrentModificationException, so the predicate silently lost a row ([10, 20] instead of [10, 20, 30, 40]).
            final List<Collection<?>> rows = new ArrayList<>();
            final Collection<Integer> first = new AbstractCollection<>() {
                @Override
                public Iterator<Integer> iterator() {
                    if (rows.size() > 1) {
                        rows.remove(1);
                    }

                    return List.of(10, 20).iterator();
                }

                @Override
                public int size() {
                    return 2;
                }
            };
            rows.add(first);
            rows.add(List.of(30, 40));

            final In in = new In(List.of("a", "b"), rows);
            assertEquals(List.of(10, 20, 30, 40), in.parameters());
            assertEquals("(a, b) IN ((10, 20), (30, 40))", in.toString());

            rows.clear();
            rows.add(first);
            rows.add(List.of(30, 40));
            assertEquals(List.of(10, 20, 30, 40), new NotIn(List.of("a", "b"), rows).parameters());
        }

        @Test
        void testRowValueMapSnapshotsAcceptCovariantArraysAndAppendCachedBindings() {
            final Collection<Map<String, Object>> covariantMapRows = new AbstractCollection<>() {
                @SuppressWarnings("unchecked")
                private final Map<String, Object>[] rows = new Map[] { Map.of("a", 1, "b", 2), Map.of("a", 3, "b", 4) };

                @Override
                public Iterator<Map<String, Object>> iterator() {
                    return Arrays.asList(rows).iterator();
                }

                @Override
                public int size() {
                    return rows.length;
                }

                @Override
                public Object[] toArray() {
                    return rows.clone(); // returns Map[], not Object[]
                }
            };
            final In fromCovariantMaps = new In(List.of("a", "b"), covariantMapRows);
            assertEquals("(a, b) IN ((1, 2), (3, 4))", fromCovariantMaps.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(1, 2, 3, 4), fromCovariantMaps.parameters());

            final List<Object> out = new ArrayList<>();
            fromCovariantMaps.appendParametersTo(out);
            assertEquals(List.of(1, 2, 3, 4), out);
        }

        @Test
        void testRowValueBeanSnapshotsAcceptCovariantArrays() {
            final Collection<RowBeanA> covariantBeanRows = new AbstractCollection<>() {
                private final RowBeanA[] rows = { new RowBeanA(1, "X"), new RowBeanA(2, "Y") };

                @Override
                public Iterator<RowBeanA> iterator() {
                    return Arrays.asList(rows).iterator();
                }

                @Override
                public int size() {
                    return rows.length;
                }

                @Override
                public Object[] toArray() {
                    return rows.clone(); // returns RowBeanA[], not Object[]
                }
            };
            final NotIn fromCovariantBeans = new NotIn(List.of("tenantId", "userCode"), covariantBeanRows);
            assertEquals("(tenant_id, user_code) NOT IN ((1, 'X'), (2, 'Y'))", fromCovariantBeans.toSql(NamingPolicy.SNAKE_CASE));
            assertEquals(List.of(1, "X", 2, "Y"), fromCovariantBeans.parameters());
        }

        @Test
        void testMapRowsDistinguishMissingKeysFromExplicitNullValues() {
            final Map<String, Object> missing = new LinkedHashMap<>();
            missing.put("id", 1);

            final IllegalArgumentException missingError = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("id", "tenant"), Arrays.asList(missing)));
            assertTrue(missingError.getMessage().contains("missing required property key: tenant"));

            final Map<String, Object> explicitNull = new LinkedHashMap<>();
            explicitNull.put("id", 1);
            explicitNull.put("tenant", null);

            final IllegalArgumentException nullError = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("id", "tenant"), Arrays.asList(explicitNull)));
            assertTrue(nullError.getMessage().contains("null found at index 1"));
        }

        @Test
        void testOversizedIterableDoesNotReadTheExcessElement() {
            final int[] nextCalls = { 0 };
            final Iterable<Integer> unboundedRow = () -> new Iterator<>() {
                @Override
                public boolean hasNext() {
                    return true;
                }

                @Override
                public Integer next() {
                    if (nextCalls[0] == 2) {
                        throw new IllegalStateException("Unneeded cell was evaluated");
                    }
                    return nextCalls[0]++;
                }
            };

            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> Filters.notIn(List.of("a", "b"), List.of(unboundedRow)));

            assertEquals(2, nextCalls[0]);
            assertTrue(error.getMessage().contains("found at least 3"));
        }

        @Test
        void testMembershipValueClassificationKeepsTupleAndScalarLayoutsDistinct() {
            final List<String> keys = List.of("tenant", "id");
            final List<List<Integer>> rows = List.of(List.of(1, 2), List.of(3, 4));
            for (final AbstractIn tuples : List.of(new In(keys, rows), new NotIn(keys, rows))) {
                assertTrue(AbstractCondition.hasPlainMembershipValues(tuples));
                assertFalse(tuples.hasPlainScalarValues());
                assertEquals(rows, tuples.values());
                assertEquals(List.of(1, 2, 3, 4), tuples.parameters());
            }

            for (final Object value : List.of(new byte[] { 5 }, new Date(0), SqlExpression.of("ref"), new SubQuery("SELECT 1"))) {
                final List<?> mixed = List.of(rows.get(0), List.of(3, value));
                assertFalse(AbstractCondition.hasPlainMembershipValues(new In(keys, mixed)));
                assertFalse(AbstractCondition.hasPlainMembershipValues(new NotIn(keys, mixed)));
            }
            assertFalse(AbstractCondition.hasPlainMembershipValues(new In(keys, rows) {
            }));
            final In scalar = new In("id", List.of(1, 2));
            assertTrue(scalar.hasPlainScalarValues());
            assertTrue(AbstractCondition.hasPlainMembershipValues(scalar));
            assertTrue(AbstractCondition.hasPlainMembershipValues(new Binary("id", Operator.IN, List.of(1, 2))));
        }

        @Test
        void testRowValueBeanWithMissingPropertyFailsBeforeAnEarlierGetterRuns() {
            final IncompleteRowBean incomplete = new IncompleteRowBean(11);
            final List<String> properties = List.of("tenantId", "userCode");
            final RowBeanA first = new RowBeanA(10, "A");
            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> Filters.in(properties, List.of(first, incomplete)));
            assertTrue(error.getMessage().contains("userCode"), error.getMessage());
            assertTrue(error.getMessage().contains("IncompleteRowBean"), error.getMessage());
            assertEquals(0, incomplete.getterReads);
            assertEquals(List.of(11), Filters.in(List.of("tenantId"), List.of(incomplete)).parameters());
            assertEquals(1, incomplete.getterReads);

            final Iterable<Object> second = () -> List.<Object> of(12, "B").iterator();
            final var result = Dsl.PSC.select("id").from("users").where(Filters.notIn(properties, List.of(first, second))).build();
            assertEquals("SELECT id FROM users WHERE (tenant_id, user_code) NOT IN ((?, ?), (?, ?))", result.query());
            assertEquals(List.of(10, "A", 12, "B"), result.parameters());
        }

        @Test
        void testRowValueCollectionRowIsValidatedByCopiedWidthNotSize() {
            // A Collection row whose size() disagrees with its iterator: the tuple that gets rendered is the
            // iterated one, so its width (not size()) must match the arity.
            final Collection<Object> oversized = new AbstractCollection<>() {
                @Override
                public Iterator<Object> iterator() {
                    return Arrays.<Object> asList(1, 2, 3).iterator();
                }

                @Override
                public int size() {
                    return 2;
                }
            };

            // hasNext() proves there is at least one more element without consuming it.
            final IllegalArgumentException over = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(oversized)));
            assertEquals("Each value row must have exactly 2 element(s) to match the number of property names, but found at least 3", over.getMessage());

            final Collection<Object> undersized = new AbstractCollection<>() {
                @Override
                public Iterator<Object> iterator() {
                    return Arrays.<Object> asList(1).iterator();
                }

                @Override
                public int size() {
                    return 2;
                }
            };

            // the iterator was exhausted before the arity, so the exact copied width is reported
            final IllegalArgumentException under = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(undersized)));
            assertEquals("Each value row must have exactly 2 element(s) to match the number of property names, but found 1", under.getMessage());

            // size() == arity but nothing to iterate: used to render "(a, b) IN (())"
            final Collection<Object> emptyIterator = new AbstractCollection<>() {
                @Override
                public Iterator<Object> iterator() {
                    return Collections.emptyIterator();
                }

                @Override
                public int size() {
                    return 2;
                }
            };

            final IllegalArgumentException empty = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(emptyIterator)));
            assertEquals("Each value row must have exactly 2 element(s) to match the number of property names, but found 0", empty.getMessage());

            // an honest Collection row is unaffected
            assertEquals("(a, b) IN ((1, 2))", new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(1, 2))).toString());
        }

        @Test
        void testRowValueCollectionFailsFastBeforeIteratingWhenSizeDisagreesWithArity() {
            final boolean[] iteratorCalled = { false };
            final Collection<Object> wrongSized = new AbstractCollection<>() {
                @Override
                public Iterator<Object> iterator() {
                    iteratorCalled[0] = true;
                    return Arrays.<Object> asList(1, 2, 3).iterator();
                }

                @Override
                public int size() {
                    return 3;
                }
            };

            final IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(List.of("a", "b"), List.of(wrongSized)));
            assertTrue(error.getMessage().endsWith("but found 3"), error.getMessage());
            assertFalse(iteratorCalled[0], "Mismatched Collection.size() should fail before iterating");
        }

        @Test
        void testRowValueMapRowWithValidNonNullValuesAndMissingKeyCheck() {
            final Map<String, Object> validRow = new LinkedHashMap<>();
            validRow.put("a", 1);
            validRow.put("b", "two");
            final TestRowAbstractIn condition = new TestRowAbstractIn(List.of("a", "b"), List.of(validRow));

            assertEquals("(a, b) IN ((1, 'two'))", condition.toSql(NamingPolicy.NO_CHANGE));
            assertEquals(List.of(1, "two"), condition.parameters());
            assertCannotAppend(condition.values());
        }

        // An unknown dotted name through a List or Map property must always be reported as an unknown property
        // regardless of whether that intermediate property is null or populated.
        @Test
        void testRowValueUnknownDottedNameIsReportedAsUnknownWhateverTheRowHolds() {
            final List<ContainerBean> rows = List.of(new ContainerBean(1L, null, null), new ContainerBean(1L, List.of(new ChildBean(3)), Map.of("code", 4)));

            for (final ContainerBean row : rows) {
                for (final String name : List.of("kids.code", "attrs.code")) {
                    final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> new In(List.of("id", name), List.of(row)));
                    assertTrue(error.getMessage().startsWith("No property method found with property name: " + name), error.getMessage());
                }
            }
        }

        @Test
        void testHeterogeneousBeanRowsResolveAcrossAlternatingBeanTypes() {
            final List<String> propNames = List.of("tenantId", "userCode");
            final List<Object> rows = List.of(new RowBeanA(1, "A1"), new RowBeanB(2, "B1"), new RowBeanA(3, "A2"), new RowBeanC(4, "C1"),
                    new RowBeanC(5, "C2"));

            final In inCond = new In(propNames, rows);
            assertTrue(inCond.usesRowValueConstructor());
            assertEquals(List.of(1, "A1", 2, "B1", 3, "A2", 4, "C1", 5, "C2"), inCond.parameters());
            assertEquals(List.of(List.of(1, "A1"), List.of(2, "B1"), List.of(3, "A2"), List.of(4, "C1"), List.of(5, "C2")), inCond.values());
            assertEquals("(tenant_id, user_code) IN ((1, 'A1'), (2, 'B1'), (3, 'A2'), (4, 'C1'), (5, 'C2'))", inCond.toSql(NamingPolicy.SNAKE_CASE));

            final NotIn notInCond = new NotIn(propNames, rows);
            assertTrue(notInCond.usesRowValueConstructor());
            assertEquals(List.of(1, "A1", 2, "B1", 3, "A2", 4, "C1", 5, "C2"), notInCond.parameters());
            assertEquals("(tenant_id, user_code) NOT IN ((1, 'A1'), (2, 'B1'), (3, 'A2'), (4, 'C1'), (5, 'C2'))", notInCond.toSql(NamingPolicy.SNAKE_CASE));

            // A later bean class missing a requested property or carrying a null property value must still be rejected.
            assertThrows(IllegalArgumentException.class, () -> new In(propNames, List.of(new RowBeanA(1, "A1"), new IncompleteRowBean(2))));
            assertThrows(IllegalArgumentException.class, () -> new NotIn(propNames, List.of(new RowBeanA(1, "A1"), new RowBeanB(2, null))));
        }
    }

    @Nested
    class PropertiesAndValues {
        @Test
        void testGetPropName() {
            final TestAbstractIn condition = new TestAbstractIn("status", Arrays.asList("ACTIVE", "PENDING"));

            assertEquals("status", condition.propName());
        }

        @Test
        void testGetValues() {
            final TestAbstractIn condition = new TestAbstractIn("status", Arrays.asList("ACTIVE", "PENDING"));

            assertEquals(Arrays.asList("ACTIVE", "PENDING"), condition.values());
        }

        @Test
        void testGetValues_Unmodifiable() {
            final TestAbstractIn condition = new TestAbstractIn("status", Arrays.asList("ACTIVE", "PENDING"));

            assertCannotAppend(condition.values());
        }

        @Test
        void testOnlyTuplesContainingMutableValuesAreCopiedOnRead() {
            final In rows = new In(List.of("a", "b"), List.of(List.of(1, Filters.expr("CURRENT_DATE")), List.of(2, new byte[] { 3 })));
            final List<?> first = rows.values();
            final List<?> second = rows.values();

            assertSame(first.get(0), second.get(0));
            assertNotSame(first.get(1), second.get(1));
            assertThrows(UnsupportedOperationException.class, () -> ((List<?>) first.get(0)).clear());
            assertThrows(UnsupportedOperationException.class, () -> ((List<?>) first.get(1)).clear());
            ((byte[]) ((List<?>) first.get(1)).get(1))[0] = 4;
            assertEquals(3, ((byte[]) ((List<?>) second.get(1)).get(1))[0]);
            assertEquals(3, ((byte[]) rows.parameters().get(2))[0]);
        }

        @Test
        void testUsesRowValueConstructorIsAHardRename() throws NoSuchMethodException {
            final TestAbstractIn scalar = new TestAbstractIn("status", Arrays.asList("ACTIVE", "PENDING"));
            final TestRowAbstractIn rowValue = new TestRowAbstractIn(Operator.IN);

            assertFalse(scalar.usesRowValueConstructor());
            assertTrue(rowValue.usesRowValueConstructor());
            assertEquals(boolean.class, AbstractIn.class.getMethod("usesRowValueConstructor").getReturnType());
            assertThrows(NoSuchMethodException.class, () -> AbstractIn.class.getMethod("rowValueConstructor"));
        }

        @Test
        void testUsesRowValueConstructorIsFinalAndProtectedAgainstLayoutMismatch() throws Exception {
            assertTrue(Modifier.isFinal(AbstractIn.class.getMethod("usesRowValueConstructor").getModifiers()));

            final AbstractIn scalar = new In("id", List.of(1, 2));
            assertFalse(scalar.usesRowValueConstructor());
            assertEquals(List.of(1, 2), scalar.parameters());
            assertEquals("id IN (1, 2)", scalar.toSql(NamingPolicy.NO_CHANGE));

            final AbstractIn tuple = new In(List.of("a", "b"), List.of(List.of(1, 2), List.of(3, 4)));
            assertTrue(tuple.usesRowValueConstructor());
            assertEquals(List.of(1, 2, 3, 4), tuple.parameters());
            assertEquals("(a, b) IN ((1, 2), (3, 4))", tuple.toSql(NamingPolicy.NO_CHANGE));

            final AbstractIn empty = new EmptyAbstractIn();
            assertFalse(empty.usesRowValueConstructor());
            assertTrue(empty.parameters().isEmpty());
        }
    }

    @Nested
    class Parameters {
        @Test
        void testNonMutableValuesKeepMemoizedViews() {
            final TestAbstractIn condition = new TestAbstractIn("status", Arrays.asList("A", "B"));

            assertSame(condition.values(), condition.values());
            assertSame(condition.parameters(), condition.parameters());
        }

        @Test
        void testLargeScalarInReturnsMemoizedInstancesWhileArrayBearingInDoesNot() {
            final List<Integer> many = new ArrayList<>(10_000);

            for (int i = 0; i < 10_000; i++) {
                many.add(i);
            }

            // All-scalar membership list: the mutable-element flag is computed once at construction, so both
            // accessors hand out the same memoized instance on every call.
            final TestAbstractIn scalars = new TestAbstractIn("id", many);
            assertSame(scalars.values(), scalars.values());
            assertSame(scalars.parameters(), scalars.parameters());
            assertEquals(10_000, scalars.values().size());

            // An array element forces a fresh defensively-copied list on every call.
            final TestAbstractIn arrays = new TestAbstractIn("hash", Arrays.asList(new byte[] { 1 }, "x"));
            assertNotSame(arrays.values(), arrays.values());
            assertNotSame(arrays.parameters(), arrays.parameters());

            final TestRowAbstractIn rowArrays = new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(new byte[] { 1 }, 2)));
            assertNotSame(rowArrays.values(), rowArrays.values());
            assertNotSame(rowArrays.parameters(), rowArrays.parameters());

            final TestRowAbstractIn rowScalars = new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(1, 2)));
            assertSame(rowScalars.values(), rowScalars.values());
            assertSame(rowScalars.parameters(), rowScalars.parameters());
        }

        // Verifies direct values are exposed as parameters in encounter order.
        @Test
        void testParameters() {
            final TestAbstractIn condition = new TestAbstractIn("status", Arrays.asList("ACTIVE", "PENDING"));

            assertEquals(Arrays.asList("ACTIVE", "PENDING"), condition.parameters());
        }

        @Test
        void testParametersOfSubQueryElementAreNotSharedAcrossCalls() {
            // Filters.in(String, SubQuery) routes to InSubQuery (which delegates to SubQuery.parameters() on every call);
            // AbstractIn itself accepts a scalar SubQuery / SqlExpression as a membership element, and must not memoize
            // the inner Binary's per-call array copies, otherwise a mutation through the outer parameters() would leak.
            final SubQuery subQuery = Filters.subQuery("files", Arrays.asList("id"), Filters.eq("blob", new byte[] { 1, 2 }));
            final TestAbstractIn condition = new TestAbstractIn("fileId", Arrays.asList(subQuery, 3));
            assertSame(condition.values(), condition.values());

            final byte[] first = (byte[]) condition.parameters().get(0);
            assertEquals(2, first[1]);
            first[1] = 9;
            assertEquals(2, ((byte[]) condition.parameters().get(0))[1]);
            assertEquals(3, condition.parameters().get(1));
            assertNotSame(condition.parameters(), condition.parameters());

            // Row-value form with a sub-query tuple element.
            final TestRowAbstractIn rows = new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(subQuery, 3)));
            assertSame(rows.values(), rows.values());
            ((byte[]) rows.parameters().get(0))[0] = 7;
            assertEquals(1, ((byte[]) rows.parameters().get(0))[0]);
            assertNotSame(rows.parameters(), rows.parameters());

            // All-scalar membership lists keep the O(1) memoized instances.
            final TestAbstractIn scalars = new TestAbstractIn("id", Arrays.asList(1, 2));
            assertSame(scalars.parameters(), scalars.parameters());
            assertSame(scalars.values(), scalars.values());
        }

        @Test
        void testAppendParametersToCoversScalarRowValueMutableAndSubQueryForms() {
            final In scalar = new In("id", List.of(1, 2, 3));
            final List<Object> scalarOut = new ArrayList<>();
            scalar.appendParametersTo(scalarOut);
            assertEquals(List.of(1, 2, 3), scalarOut);
            assertEquals(List.of("a", 1, 2, 3, "b"), Filters.and(Filters.eq("x", "a"), scalar, Filters.eq("y", "b")).parameters());

            final In rowValue = new In(List.of("a", "b"), List.of(List.of(1, 2), List.of(3, 4)));
            final List<Object> rowOut = new ArrayList<>();
            rowValue.appendParametersTo(rowOut);
            assertEquals(List.of(1, 2, 3, 4), rowOut);
            assertEquals(List.of(0, 1, 2, 3, 4, 5), Filters.and(Filters.eq("k", 0), rowValue, Filters.eq("m", 5)).parameters());

            // Mutable arrays and nested SubQuery elements.
            final SubQuery sub = Filters.subQuery("t", List.of("id"), Filters.eq("tag", "v"));
            final In mixed = new In("col", List.of(new byte[] { 7 }, sub));
            final List<Object> mixedOut1 = new ArrayList<>();
            mixed.appendParametersTo(mixedOut1);
            ((byte[]) mixedOut1.get(0))[0] = 9;
            assertEquals("v", mixedOut1.get(1));

            final List<Object> mixedOut2 = new ArrayList<>();
            mixed.appendParametersTo(mixedOut2);
            assertArrayEquals(new byte[] { 7 }, (byte[]) mixedOut2.get(0));
            assertEquals("v", mixedOut2.get(1));

            // Uninitialized default-constructed instance appends nothing.
            final List<Object> emptyOut = new ArrayList<>();
            new EmptyAbstractIn().appendParametersTo(emptyOut);
            assertTrue(emptyOut.isEmpty());
        }

        @Test
        void testAppendParametersToFlattensUncachedRowsInOrder() {
            final In largeRowIn = new In(List.of("a", "b"), List.of(List.of(1, 2), List.of(3, 4), List.of(5, 6)));
            final List<Object> out2 = new ArrayList<>();
            largeRowIn.appendParametersTo(out2);
            assertEquals(List.of(1, 2, 3, 4, 5, 6), out2);
        }

        @Test
        void testMembershipExpressionsAreOmittedFromReusableParameters() {
            final SqlExpression expr = Filters.expr("otherId");
            final In scalar = new In("id", List.of(1, expr, 2));
            final NotIn rows = new NotIn(List.of("id", "code"), List.of(List.of(1, expr), List.of(expr, 2)));

            for (final AbstractIn membership : List.of(scalar, rows)) {
                assertEquals(List.of(1, 2), membership.parameters());
                assertSame(membership.parameters(), membership.parameters());
                assertEquals(List.of(0, 1, 2, 3), new And(new Equal("a", 0), membership, new Equal("b", 3)).parameters());
            }

            assertTrue(new In("id", Collections.nCopies(1_000, expr)).parameters().isEmpty());
            // SqlExpression.parameters() is final, so a subclass is as parameterless as the exact class.
            final SqlExpression subclass = new SqlExpression("CURRENT_DATE") {
            };

            final In mixed = new In("id", List.of(expr, subclass, 4));
            assertEquals(List.of(4), mixed.parameters());
            assertSame(mixed.parameters(), mixed.parameters());
            assertEquals(List.of(4), new And(mixed).parameters());
        }

        // Rejection messages keep their positional element names now that those are
        // built only for a rejected element, and an all-scalar single-column list exposes the membership values
        // themselves as the memoized, unmodifiable parameter list (the row-value form still flattens into a copy).
        @Test
        void testPositionalRejectionMessagesAndScalarParameterReuse() {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> new TestAbstractIn("id", Arrays.asList(1, 2, null)));
            assertEquals("values must not contain null elements; null found at index 2", ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class, () -> new TestAbstractIn("id", Arrays.asList(1, Filters.gt("a", 1), 3)));
            assertTrue(ex.getMessage().startsWith("values[1] must be a literal value, SqlExpression, or scalar SubQuery, not"), ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(1, 2), Arrays.asList(null, 4))));
            assertEquals("valueRows[1] must not contain null elements; null found at index 0", ex.getMessage());

            ex = assertThrows(IllegalArgumentException.class,
                    () -> new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(1, 2), Arrays.asList(3, Filters.gt("a", 1)))));
            assertTrue(ex.getMessage().startsWith("valueRows[1][1] must be a literal value, SqlExpression, or scalar SubQuery, not"), ex.getMessage());

            final TestAbstractIn scalars = new TestAbstractIn("id", Arrays.asList(1, 2));
            assertEquals(scalars.values(), scalars.parameters());
            assertSame(scalars.parameters(), scalars.parameters());
            assertThrows(UnsupportedOperationException.class, () -> scalars.parameters().add(3));

            final TestRowAbstractIn rows = new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(1, 2), Arrays.asList(3, 4)));
            assertEquals(Arrays.asList(1, 2, 3, 4), rows.parameters());
            assertSame(rows.parameters(), rows.parameters());
            assertThrows(UnsupportedOperationException.class, () -> rows.parameters().add(5));
        }

        @Test
        void testScalarModeSharesMemoizedImmutableListBetweenValuesAndParameters() {
            final In valuesFirst = new In("id", List.of(10, 20));
            assertSame(valuesFirst.values(), valuesFirst.parameters());

            final In paramsFirst = new In("id", List.of(10, 20));
            assertSame(paramsFirst.parameters(), paramsFirst.values());
        }

        // The membership list is already immutable, so it is exposed directly instead of through a second memoized view.
        @Test
        void testPlainScalarValuesAndParametersShareTheStoredList() {
            final In in = new In("id", List.of(1, 2, 3));

            assertSame(in.values(), in.values());
            assertSame(in.values(), in.parameters());
            assertEquals(List.of(1, 2, 3), in.values());
        }

        @Test
        void testRowValueSqlExpressionSubclassKeepsParametersMemoized() {
            // SqlExpression.parameters() is final and empty, so a subclass cell needs no per-call rebuild (as in the scalar form).
            final SqlExpression now = new SqlExpression("CURRENT_DATE") {
            };
            final In rows = new In(List.of("a", "b"), List.of(List.of(1, now), List.of(2, 3)));
            assertEquals(List.of(1, 2, 3), rows.parameters());
            assertSame(rows.parameters(), rows.parameters());

            final In scalar = new In("a", List.of(1, now));
            assertEquals(List.of(1), scalar.parameters());
            assertSame(scalar.parameters(), scalar.parameters());

            // Nested inside And so appendParametersTo runs directly (without cachedParameters) for both
            // non-plain row-value and non-plain scalar IN conditions.
            final In uncachedNonPlainRows = new In(List.of("a", "b"), List.of(List.of(1, SqlExpression.of("NOW()")), List.of(2, 3)));
            final In uncachedNonPlainScalar = new In("a", List.of(1, SqlExpression.of("NOW()")));
            assertEquals(List.of(1, 2, 3, 1), Filters.and(uncachedNonPlainRows, uncachedNonPlainScalar).parameters());
        }

        @Test
        void testRowValueBeanWithMultiplePropChainsAndGetterChains() {
            final HybridRowAccount bean = new HybridRowAccount();
            bean.setId(7L);
            bean.setChild(new ChildBean(42));
            bean.setContact(new AccountContact(99));

            // Two walkable PropInfo chains (reusing propChains) + two getter-fallback chains (reusing getterChains
            // and falling through propChains != null && propChains[i] == null in readTuple).
            final In in = new In(List.of("child.code", "child.code", "contact.id", "contact.id"), List.of(bean));
            assertEquals(List.of(42, 42, 99L, 99L), in.parameters());
        }
    }

    @Nested
    class Rendering {
        @Test
        void testDefaultConstructorToString() {
            final EmptyAbstractIn condition = new EmptyAbstractIn();

            final String sql = condition.toSql(NamingPolicy.NO_CHANGE);

            assertNotNull(sql);
        }

        @Test
        void testToSqlPreservesLeadingAndTrailingUnderscoreRuns() {
            // AbstractIn / AbstractInSubQuery / SubQuery must convert names through QueryUtil.convertIdentifier
            // so leading/trailing '_' runs survive instead of being stripped by NamingPolicy.
            assertEquals("_id IN (1, 2)", Filters.in("_id", Arrays.asList(1, 2)).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("first_name_ NOT IN (1, 2)", Filters.notIn("firstName_", Arrays.asList(1, 2)).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_ IN (1)", Filters.in("_", Arrays.asList(1)).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_1 IN (1)", Filters.in("_1", Arrays.asList(1)).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("t.__v IN (1)", Filters.in("t.__v", Arrays.asList(1)).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_ID IN (1, 2)", Filters.in("_id", Arrays.asList(1, 2)).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("FIRST_NAME_ NOT IN (1, 2)", Filters.notIn("firstName_", Arrays.asList(1, 2)).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));

            // multi-column (row-value) IN
            assertEquals("(_id, first_name_) IN ((1, 2))",
                    Filters.in(Arrays.asList("_id", "firstName_"), Arrays.asList(Arrays.asList(1, 2))).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("(_ID, FIRST_NAME_) IN ((1, 2))",
                    Filters.in(Arrays.asList("_id", "firstName_"), Arrays.asList(Arrays.asList(1, 2))).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));

            // InSubQuery: single and multi-column
            assertEquals("_id IN (SELECT 1)", Filters.in("_id", Filters.subQuery("SELECT 1")).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("_ID IN (SELECT 1)", Filters.in("_id", Filters.subQuery("SELECT 1")).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
            assertEquals("(_id, __v) IN (SELECT 1, 2)",
                    Filters.in(Arrays.asList("_id", "__v"), Filters.subQuery("SELECT 1, 2")).toSql(NamingPolicy.SNAKE_CASE));

            // structured SubQuery: selected prop names AND the table name keep their runs
            assertEquals("SELECT _id, first_name_ FROM _tbl WHERE _x = 1",
                    Filters.subQuery("_tbl", Arrays.asList("_id", "firstName_"), Filters.eq("_x", 1)).toSql(NamingPolicy.SNAKE_CASE));
            assertEquals("SELECT _ID, FIRST_NAME_ FROM _TBL WHERE _X = 1",
                    Filters.subQuery("_tbl", Arrays.asList("_id", "firstName_"), Filters.eq("_x", 1)).toSql(NamingPolicy.SCREAMING_SNAKE_CASE));
        }

        @Test
        void testToString() {
            final TestAbstractIn condition = new TestAbstractIn("orderStatus", Arrays.asList("ACTIVE", "PENDING"));

            final String sql = condition.toSql(NamingPolicy.SNAKE_CASE);

            assertTrue(sql.contains("order_status"));
            assertTrue(sql.contains("IN"));
            assertTrue(sql.contains("'ACTIVE'"));
        }

        /**
         * Regression: IN with {@link Date} values must render them as quoted
         * SQL date literals, not Java's {@code Date.toString()} form.
         */
        @Test
        void testToString_DateValuesAreQuoted() {
            final TestAbstractIn condition = new TestAbstractIn("orderDate", Arrays.asList(new Date(0L), new Date(86400000L)));
            final String sql = condition.toSql(NamingPolicy.NO_CHANGE);
            assertTrue(sql.contains("'"), "Date values must be quoted, got: " + sql);
            assertFalse(sql.contains("Wed Dec") || sql.contains("Thu Jan") || sql.contains("PST"),
                    "Output must not contain Java's Date.toString() form, got: " + sql);
        }

        /**
         * Regression: NaN must be rejected from IN values rather than silently emitted as
         * bare {@code NaN} tokens.
         */
        @Test
        void testToString_NaNValueIsRejected() {
            final TestAbstractIn condition = new TestAbstractIn("v", Arrays.asList(1.0, Double.NaN, 2.0));
            assertThrows(IllegalArgumentException.class, () -> condition.toSql(NamingPolicy.NO_CHANGE));
        }

        @Test
        void testToString_NullNamingPolicy() {
            final TestAbstractIn condition = new TestAbstractIn("status", Arrays.asList(1, 2, 3));

            final String sql = condition.toSql(null);

            assertTrue(sql.contains("status"));
            assertTrue(sql.contains("1"));
            assertTrue(sql.contains("3"));
        }

        @Test
        void testToString_WithSubQueryValue() {
            final TestAbstractIn condition = new TestAbstractIn("userId", Arrays.asList(Filters.subQuery("SELECT id FROM users")));

            final String sql = condition.toSql(NamingPolicy.NO_CHANGE);

            assertTrue(sql.contains("userId IN"));
            assertTrue(sql.contains("(SELECT id FROM users)"));
        }
    }

    @Nested
    class Equality {
        @Test
        void testNullMembershipListDiffersFromAPopulatedList() throws Exception {
            final In valued = new In("status", List.of("open"));
            final In cleared = new In("status", List.of("open"));
            final Field values = AbstractIn.class.getDeclaredField("values");
            values.setAccessible(true);
            values.set(cleared, null);

            assertFalse(valued.equals(cleared));
            assertFalse(cleared.equals(valued));
        }

        @Test
        void testHashCode() {
            final TestAbstractIn left = new TestAbstractIn("status", Arrays.asList("ACTIVE", "PENDING"));
            final TestAbstractIn right = new TestAbstractIn("status", Arrays.asList("ACTIVE", "PENDING"));

            assertEquals(left.hashCode(), right.hashCode());
        }

        @Test
        void testHashCode_DifferentValues() {
            final TestAbstractIn left = new TestAbstractIn("status", Arrays.asList("ACTIVE", "PENDING"));
            final TestAbstractIn right = new TestAbstractIn("status", Arrays.asList("ACTIVE"));

            assertNotEquals(left.hashCode(), right.hashCode());
        }

        @Test
        void testHashCodeTracksRetainedMutableValueElement() {
            final List<Integer> mutableValue = new ArrayList<>(List.of(1));
            final TestAbstractIn condition = new TestAbstractIn("payload", List.of(mutableValue));

            condition.hashCode();
            mutableValue.add(2);

            final TestAbstractIn equalAfterMutation = new TestAbstractIn("payload", List.of(List.of(1, 2)));
            assertEquals(condition, equalAfterMutation);
            assertEquals(condition.hashCode(), equalAfterMutation.hashCode());
        }

        @Test
        void testEquals() {
            final TestAbstractIn left = new TestAbstractIn("status", Arrays.asList("ACTIVE", "PENDING"));
            final TestAbstractIn right = new TestAbstractIn("status", Arrays.asList("ACTIVE", "PENDING"));

            assertEquals(left, right);
        }

        @Test
        void testEquals_ArrayMembershipDifferentContent() {
            final TestAbstractIn left = new TestAbstractIn("payload", Arrays.asList(new byte[] { 1, 2 }));
            final TestAbstractIn right = new TestAbstractIn("payload", Arrays.asList(new byte[] { 1, 3 }));

            assertNotEquals(left, right);
        }

        @Test
        void testEquals_DifferentValues() {
            final TestAbstractIn left = new TestAbstractIn("status", Arrays.asList("ACTIVE", "PENDING"));
            final TestAbstractIn right = new TestAbstractIn("status", Arrays.asList("ACTIVE"));

            assertNotEquals(left, right);
        }

        @Test
        void testEqualsAndHashCode_ArrayMembershipUsesContentEquality() {
            final TestAbstractIn left = new TestAbstractIn("payload", Arrays.asList(new byte[] { 1, 2 }));
            final TestAbstractIn right = new TestAbstractIn("payload", Arrays.asList(new byte[] { 1, 2 }));

            assertEquals(left, right);
            assertEquals(left.hashCode(), right.hashCode());
        }

        @Test
        void testEqualsAndHashCode_RowValueArrayMembershipUsesContentEquality() {
            final TestRowAbstractIn left = new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(new byte[] { 1 }, new byte[] { 2 })));
            final TestRowAbstractIn right = new TestRowAbstractIn(Arrays.asList("a", "b"), Arrays.asList(Arrays.asList(new byte[] { 1 }, new byte[] { 2 })));

            assertEquals(left, right);
            assertEquals(left.hashCode(), right.hashCode());
        }

        @Test
        void testScalarCollectionsInMembershipListsRetainTheirEqualityContract() {
            final Set<Integer> forward = new LinkedHashSet<>(List.of(1, 2));
            final Set<Integer> reverse = new LinkedHashSet<>(List.of(2, 1));
            final In first = new In("payload", List.of(forward));
            final In second = new In("payload", List.of(reverse));
            assertEquals(first, second);
            assertEquals(first.hashCode(), second.hashCode());
            assertNotEquals(first, new In("payload", List.of(List.of(1, 2))));

            final In rowFirst = new In(List.of("id", "payload"), List.of(List.of(1, forward)));
            final In rowSecond = new In(List.of("id", "payload"), List.of(List.of(1, reverse)));
            assertEquals(rowFirst, rowSecond);
            assertEquals(rowFirst.hashCode(), rowSecond.hashCode());
            assertNotEquals(rowFirst, new In(List.of("id", "payload"), List.of(List.of(1, List.of(1, 2)))));

            final NotIn notFirst = new NotIn("payload", List.of(forward));
            final NotIn notSecond = new NotIn("payload", List.of(reverse));
            assertEquals(notFirst, notSecond);
            assertEquals(notFirst.hashCode(), notSecond.hashCode());
        }
    }

    private static <T> void assertCannotAppend(final List<T> values) {
        final T element = values.getFirst();
        assertThrows(UnsupportedOperationException.class, () -> values.add(element));
    }

    public static final class ChildBean {
        private int code;

        public ChildBean() {
        }

        public ChildBean(final int code) {
            this.code = code;
        }

        public int getCode() {
            return code;
        }

        public void setCode(final int code) {
            this.code = code;
        }
    }

    public static final class ParentBean {
        private long id;
        private ChildBean child;

        public ParentBean() {
        }

        public ParentBean(final long id, final ChildBean child) {
            this.id = id;
            this.child = child;
        }

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public ChildBean getChild() {
            return child;
        }

        public void setChild(final ChildBean child) {
            this.child = child;
        }
    }

    public static final class ContainerBean {
        private long id;
        private List<ChildBean> kids;
        private Map<String, Object> attrs;

        public ContainerBean() {
        }

        public ContainerBean(final long id, final List<ChildBean> kids, final Map<String, Object> attrs) {
            this.id = id;
            this.kids = kids;
            this.attrs = attrs;
        }

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public List<ChildBean> getKids() {
            return kids;
        }

        public void setKids(final List<ChildBean> kids) {
            this.kids = kids;
        }

        public Map<String, Object> getAttrs() {
            return attrs;
        }

        public void setAttrs(final Map<String, Object> attrs) {
            this.attrs = attrs;
        }
    }

    private static final class TestAbstractIn extends AbstractIn {
        TestAbstractIn(final String propName, final Collection<?> values) {
            super(propName, Operator.IN, values);
        }

        TestAbstractIn(final String propName, final Operator operator, final Collection<?> values) {
            super(propName, operator, values);
        }
    }

    private static final class TestRowAbstractIn extends AbstractIn {
        TestRowAbstractIn(final Operator operator) {
            super(Arrays.asList("a", "b"), operator, Arrays.asList(Arrays.asList(1, 2)));
        }

        TestRowAbstractIn(final Collection<String> propNames, final Collection<?> valueRows) {
            super(propNames, Operator.IN, valueRows);
        }
    }

    private static final class NominallyNonEmptyCollection<E> extends AbstractCollection<E> {
        @Override
        public Iterator<E> iterator() {
            return Collections.emptyIterator();
        }

        @Override
        public int size() {
            return 1;
        }
    }

    private static final class EmptyAbstractIn extends AbstractIn {
        EmptyAbstractIn() {
            super();
        }
    }

    public static class RowBeanA {
        private int tenantId;
        private String userCode;

        public RowBeanA() {
        }

        public RowBeanA(final int tenantId, final String userCode) {
            this.tenantId = tenantId;
            this.userCode = userCode;
        }

        public int getTenantId() {
            return tenantId;
        }

        public void setTenantId(final int tenantId) {
            this.tenantId = tenantId;
        }

        public String getUserCode() {
            return userCode;
        }

        public void setUserCode(final String userCode) {
            this.userCode = userCode;
        }
    }

    public static class RowBeanB {
        private int tenantId;
        private String userCode;

        public RowBeanB() {
        }

        public RowBeanB(final int tenantId, final String userCode) {
            this.tenantId = tenantId;
            this.userCode = userCode;
        }

        public int getTenantId() {
            return tenantId;
        }

        public void setTenantId(final int tenantId) {
            this.tenantId = tenantId;
        }

        public String getUserCode() {
            return userCode;
        }

        public void setUserCode(final String userCode) {
            this.userCode = userCode;
        }
    }

    public static class RowBeanC {
        private int tenantId;
        private String userCode;

        public RowBeanC() {
        }

        public RowBeanC(final int tenantId, final String userCode) {
            this.tenantId = tenantId;
            this.userCode = userCode;
        }

        public int getTenantId() {
            return tenantId;
        }

        public void setTenantId(final int tenantId) {
            this.tenantId = tenantId;
        }

        public String getUserCode() {
            return userCode;
        }

        public void setUserCode(final String userCode) {
            this.userCode = userCode;
        }
    }

    public static class IncompleteRowBean {
        // Without a field named tenantId, the property reader must invoke the getter.
        private int storedTenant;
        private int getterReads;

        public IncompleteRowBean() {
        }

        public IncompleteRowBean(final int tenantId) {
            this.storedTenant = tenantId;
        }

        public int getTenantId() {
            getterReads++;
            return storedTenant;
        }

        public void setTenantId(final int tenantId) {
            this.storedTenant = tenantId;
        }
    }

    public static class HybridRowAccount extends Account {
        private ChildBean child;

        public HybridRowAccount() {
        }

        public ChildBean getChild() {
            return child;
        }

        public void setChild(final ChildBean child) {
            this.child = child;
        }
    }
}
