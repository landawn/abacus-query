package com.landawn.abacus.query;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.query.entity.Account;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableSet;

public class SelectionTest extends TestBase {

    @Nested
    class PropertySnapshots {

        @Test
        void testNullPropertyCollectionsPreserveDefaultSemantics() {
            final Selection selection = Selection.builder(Account.class).includedPropNames(null).excludedPropNames(null).build();

            assertNull(selection.includedPropNames());
            assertNull(selection.excludedPropNames());
        }

        @Test
        void testPropertyCollectionsAreDefensivelyCopiedAndImmutable() {
            final List<String> included = new ArrayList<>(Arrays.asList("id", "firstName"));
            final Set<String> excluded = new LinkedHashSet<>(Arrays.asList("status"));
            final Selection.SelectionBuilder builder = Selection.builder(Account.class).includedPropNames(included).excludedPropNames(excluded);
            final Selection selection = builder.build();

            included.add("lastName");
            excluded.add("createTime");
            builder.includedPropNames(List.of("changed")).excludedPropNames(Set.of("changed"));

            assertEquals(Arrays.asList("id", "firstName"), selection.includedPropNames());
            assertEquals(Set.of("status"), selection.excludedPropNames());
            assertThrows(UnsupportedOperationException.class, () -> selection.includedPropNames().add("other"));
            assertThrows(UnsupportedOperationException.class, () -> selection.excludedPropNames().add("other"));
        }

        @Test
        void testImmutableWrappersOverMutableCollectionsAreCopiedToo() {
            // ImmutableList.wrap(...) / ImmutableSet.wrap(...) are live views: the build must copy them, not adopt
            // them, or a later change to the backing collection would reach through into the built selection.
            final List<String> includedBacking = new ArrayList<>(Arrays.asList("id", "firstName"));
            final Set<String> excludedBacking = new LinkedHashSet<>(Arrays.asList("status"));
            final Selection selection = Selection.builder(Account.class)
                    .includedPropNames(ImmutableList.wrap(includedBacking))
                    .excludedPropNames(ImmutableSet.wrap(excludedBacking))
                    .build();

            includedBacking.add("lastName");
            excludedBacking.add("createTime");

            assertEquals(Arrays.asList("id", "firstName"), selection.includedPropNames());
            assertEquals(Set.of("status"), selection.excludedPropNames());
            assertThrows(UnsupportedOperationException.class, () -> selection.includedPropNames().add("other"));
            assertThrows(UnsupportedOperationException.class, () -> selection.excludedPropNames().add("other"));
        }

        @Test
        void testLivePropertySnapshotsUseIteratorEvenWhenReportedEmpty() {
            final Set<String> names = new java.util.AbstractSet<>() {
                @Override
                public Iterator<String> iterator() {
                    return List.of("firstName").iterator();
                }

                @Override
                public int size() {
                    return 0;
                }
            };
            final Selection explicit = Selection.builder(Account.class).includedPropNames(names).build();
            assertEquals(List.of("firstName"), explicit.includedPropNames());
            assertEquals("SELECT first_name AS \"firstName\" FROM account", PSC.selectFrom(explicit).build().query());

            final Selection filtered = Selection.builder(Account.class).excludedPropNames(names).build();
            assertEquals(Set.of("firstName"), filtered.excludedPropNames());
            assertFalse(filtered.selectedPropNames().contains("firstName"));
            assertSame(filtered.selectedPropNames(), filtered.selectedPropNames());
            assertTrue(filtered.toBuilder().excludedPropNames(null).build().selectedPropNames().contains("firstName"));

            final Set<String> sorted = new TreeSet<>(String.CASE_INSENSITIVE_ORDER) {
                @Override
                public boolean isEmpty() {
                    return true;
                }
            };
            sorted.add("FIRSTNAME");
            assertFalse(Selection.builder(Account.class).excludedPropNames(sorted).build().selectedPropNames().contains("firstName"));
        }

        @Test
        @SuppressWarnings("unchecked")
        void testRawPropertyCollectionsRejectNonStringElementsAtSnapshotTime() {
            final Set<String> names = (Set<String>) (Set<?>) Set.of("firstName", 2);
            assertThrows(IllegalArgumentException.class, () -> Selection.builder(Account.class).includedPropNames(names).build());
            assertThrows(IllegalArgumentException.class, () -> Selection.builder(Account.class).excludedPropNames(names).build());
        }

        @Test
        void testSortedExcludedPropNamesKeepComparator() {
            final Set<String> excluded = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            excluded.add("FIRSTNAME");
            excluded.add("CONTACT");
            final Selection selection = Selection.builder(Account.class).excludedPropNames(excluded).build();

            // A case-insensitive TreeSet excludes the same properties through a Selection as through select(Class, Set).
            final String expected = "SELECT id AS \"id\", gui AS \"gui\", email_address AS \"emailAddress\", middle_name AS \"middleName\", "
                    + "last_name AS \"lastName\", birth_date AS \"birthDate\", status AS \"status\", last_update_time AS \"lastUpdateTime\", "
                    + "create_time AS \"createTime\" FROM account";
            assertEquals(expected, PSC.select(Account.class, excluded).from("account").build().query());
            assertEquals(expected, PSC.select(selection).from("account").build().query());
            assertTrue(selection.excludedPropNames().contains("firstName"));
            assertThrows(UnsupportedOperationException.class, () -> selection.excludedPropNames().add("other"));

            // A plain hash set still matches property names exactly, so it excludes other properties and is not equal.
            final Selection hashed = Selection.builder(Account.class).excludedPropNames(Set.of("CONTACT", "FIRSTNAME")).build();
            assertNotEquals(hashed, selection);
            assertNotEquals(selection, hashed);
            assertTrue(PSC.select(hashed).from("account").build().query().contains("first_name AS \"firstName\""));
        }

        @Test
        void testDisappearingIncludedPropertiesNormalizeToNull() {
            final Selection withNullAliases = Selection.builder(Account.class).build();
            // Live collection reporting non-zero size() while iterating empty still normalizes to null.
            final java.util.Collection<String> disappearingIncluded = new java.util.AbstractCollection<>() {
                @Override
                public java.util.Iterator<String> iterator() {
                    return java.util.Collections.emptyIterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };
            final Selection fromDisappearing = Selection.builder(Account.class).includedPropNames(disappearingIncluded).build();
            assertNull(fromDisappearing.includedPropNames());
            assertEquals(withNullAliases, fromDisappearing);
        }

        @Test
        void testDisappearingExcludedSetsAndSortedSetsEqualUnsetExclusions() {
            final Selection unset = Selection.builder(Account.class).build();
            // Disappearing Set (size() == 1, iterator() empty) normalizes excludedPropNames to null.
            final Set<String> disappearingSet = new java.util.AbstractSet<>() {
                @Override
                public Iterator<String> iterator() {
                    return java.util.Collections.emptyIterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };
            final Selection fromDisappearingSet = Selection.builder(Account.class).excludedPropNames(disappearingSet).build();
            assertNull(fromDisappearingSet.excludedPropNames());
            assertEquals(unset, fromDisappearingSet);
            assertEquals(unset.hashCode(), fromDisappearingSet.hashCode());

            // The live sorted set disappears when its elements are first observed. A snapshot
            // must use that iterator even if the size would have indicated a non-empty set.
            final TreeSet<String> disappearingSortedSet = new TreeSet<>(String.CASE_INSENSITIVE_ORDER) {
                @Override
                public Iterator<String> iterator() {
                    super.clear();
                    return super.iterator();
                }
            };
            disappearingSortedSet.add("status");
            final Selection fromDisappearingSortedSet = Selection.builder(Account.class).excludedPropNames(disappearingSortedSet).build();
            assertNull(fromDisappearingSortedSet.excludedPropNames());
            assertEquals(unset, fromDisappearingSortedSet);
            assertEquals(unset.hashCode(), fromDisappearingSortedSet.hashCode());
        }

        @Test
        void testChangingExcludedSetsAreReadOnceAndKeepTheirComparator() {
            // Mutable Set / SortedSet whose elements change after first read is snapshotted once.
            final Set<String> changingSet = new java.util.AbstractSet<>() {
                private int reads;

                @Override
                public Iterator<String> iterator() {
                    return (++reads == 1 ? List.of("status") : List.<String> of()).iterator();
                }

                @Override
                public int size() {
                    return reads == 0 ? 1 : 0;
                }
            };
            final Selection fromChangingSet = Selection.builder(Account.class).excludedPropNames(changingSet).build();
            assertEquals(Set.of("status"), fromChangingSet.excludedPropNames());
            assertEquals(Selection.builder(Account.class).excludedPropNames(Set.of("status")).build(), fromChangingSet);

            final TreeSet<String> changingSortedSet = new TreeSet<>(String.CASE_INSENSITIVE_ORDER) {
                private int reads;

                @Override
                public boolean isEmpty() {
                    throw new AssertionError("Snapshotting should inspect the iterator only");
                }

                @Override
                public Iterator<String> iterator() {
                    return (++reads == 1 ? List.of("STATUS") : List.of("email")).iterator();
                }

                @Override
                public int size() {
                    return 1;
                }
            };
            final Selection fromChangingSortedSet = Selection.builder(Account.class).excludedPropNames(changingSortedSet).build();
            assertEquals(Set.of("STATUS"), fromChangingSortedSet.excludedPropNames());
            assertTrue(fromChangingSortedSet.excludedPropNames().contains("status"), "SortedSet comparator must be preserved");
            assertFalse(fromChangingSortedSet.excludedPropNames().contains("email"));
        }

        @Test
        void testIncludedPropertiesUseAnImmutableListAndStableHash() {
            final Selection selection = Selection.builder(Account.class).includedPropNames(List.of("id", "firstName")).build();
            final ImmutableList<String> included = selection.includedPropNames();
            assertEquals(List.of("id", "firstName"), included);
            assertEquals(selection.hashCode(), Selection.builder(Account.class).includedPropNames(List.of("id", "firstName")).build().hashCode());
        }

        @Test
        void testExcludedSetComparatorFailuresBecomeIllegalArguments() {
            // Custom SortedSet whose comparator throws NullPointerException or ClassCastException during snapshot
            final java.util.SortedSet<String> npeSortedSet = new TreeSet<>((a, b) -> {
                if (a == null || b == null) {
                    throw new NullPointerException("null not allowed");
                }
                return a.compareTo(b);
            }) {
                @Override
                public Iterator<String> iterator() {
                    return Arrays.asList("id", null).iterator();
                }
            };
            assertThrows(IllegalArgumentException.class, () -> Selection.builder(Account.class).excludedPropNames(npeSortedSet).build());

            final java.util.SortedSet<String> cceSortedSet = new TreeSet<>((a, b) -> {
                throw new ClassCastException("incompatible");
            }) {
                @Override
                public Iterator<String> iterator() {
                    return List.of("id", "status").iterator();
                }
            };
            assertThrows(IllegalArgumentException.class, () -> Selection.builder(Account.class).excludedPropNames(cceSortedSet).build());
        }
    }

    @Nested
    class AccessorsAndBuilders {

        @Test
        void testSelectionDeclaresExplicitReadOnlyAccessors() throws NoSuchMethodException {
            assertEquals(Class.class, Selection.class.getMethod("entityClass").getReturnType());
            assertEquals(String.class, Selection.class.getMethod("tableAlias").getReturnType());
            assertEquals(String.class, Selection.class.getMethod("classAlias").getReturnType());
            assertEquals(boolean.class, Selection.class.getMethod("includesSubEntityProperties").getReturnType());
            assertThrows(NoSuchMethodException.class, () -> Selection.class.getMethod("entityClass", Class.class));
            assertThrows(NoSuchMethodException.class, () -> Selection.class.getMethod("tableAlias", String.class));
            assertThrows(NoSuchMethodException.class, () -> Selection.class.getMethod("classAlias", String.class));
            assertThrows(NoSuchMethodException.class, () -> Selection.class.getMethod("includeSubEntityProperties", boolean.class));
            assertThrows(NoSuchMethodException.class, () -> Selection.class.getMethod("includedPropNames", Collection.class));
            assertThrows(NoSuchMethodException.class, () -> Selection.class.getMethod("excludedPropNames", Set.class));
        }

        @Test
        void testBuilderRequiresEntityClassAtCreation() throws NoSuchMethodException {
            assertThrows(IllegalArgumentException.class, () -> Selection.builder(null));
            assertThrows(NoSuchMethodException.class, () -> Selection.class.getMethod("builder"));
            assertEquals(0, Selection.class.getConstructors().length);
        }

        @Test
        void testBuilderDefaults() {
            final Selection selection = Selection.builder(Account.class).build();

            assertEquals(Account.class, selection.entityClass());
            assertNull(selection.tableAlias());
            assertNull(selection.classAlias());
            assertNull(selection.includedPropNames());
            assertNull(selection.excludedPropNames());
            assertFalse(selection.includesSubEntityProperties());
        }

        @Test
        void testBuilderFullyPopulated() {
            final Selection selection = Selection.builder(Account.class)
                    .tableAlias("a")
                    .classAlias("account")
                    .includedPropNames(Arrays.asList("id", "firstName"))
                    .includeSubEntityProperties(true)
                    .excludedPropNames(new LinkedHashSet<>(Arrays.asList("status")))
                    .build();

            assertEquals(Account.class, selection.entityClass());
            assertEquals("a", selection.tableAlias());
            assertEquals("account", selection.classAlias());
            assertEquals(Arrays.asList("id", "firstName"), selection.includedPropNames());
            assertTrue(selection.includesSubEntityProperties());
            assertEquals(Set.of("status"), selection.excludedPropNames());
        }

        @Test
        void testBuilderMethodsChainOnBuilder() {
            final Selection.SelectionBuilder builder = Selection.builder(Account.class);

            assertTrue(builder == builder.tableAlias("a"));
            assertTrue(builder == builder.classAlias("account"));
            assertTrue(builder == builder.includeSubEntityProperties(true));
            assertTrue(builder == builder.includedPropNames(List.of("id")));
            assertTrue(builder == builder.excludedPropNames(Set.of("status")));
        }

        // ToBuilder() copies every attribute, so a selection differing in one attribute needs no restating of the others.
        @Test
        void testToBuilderCopiesEveryAttribute() {
            final Set<String> excluded = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            excluded.add("STATUS");
            final Selection original = Selection.builder(Account.class)
                    .classAlias("account")
                    .includedPropNames(Arrays.asList("id", "firstName"))
                    .includeSubEntityProperties(true)
                    .excludedPropNames(excluded)
                    .build();

            final Selection aliased = original.toBuilder().tableAlias("x").build();
            final Selection expected = Selection.builder(Account.class)
                    .tableAlias("x")
                    .classAlias("account")
                    .includedPropNames(Arrays.asList("id", "firstName"))
                    .includeSubEntityProperties(true)
                    .excludedPropNames(excluded)
                    .build();

            assertEquals(expected, aliased);
            assertEquals(expected.hashCode(), aliased.hashCode());
            assertEquals(original, original.toBuilder().build());
            assertTrue(aliased.excludedPropNames().contains("status"), "the sorted set's comparator is kept");
            assertNull(original.tableAlias(), "changing the builder does not affect the source selection");

            final Selection minimal = Selection.builder(Account.class).build();
            assertEquals(minimal, minimal.toBuilder().build());
        }

        @Test
        void testToBuilderReusesOnlyUnchangedPropertySnapshots() {
            final Set<String> sorted = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            sorted.add("FIRSTNAME");
            final Selection original = Selection.builder(Account.class).excludedPropNames(sorted).build();
            final Collection<String> columns = original.selectedPropNames();
            final Selection aliased = original.toBuilder().tableAlias("a").build();
            assertSame(original.excludedPropNames(), aliased.excludedPropNames());
            assertSame(columns, aliased.selectedPropNames());
            assertFalse(aliased.selectedPropNames().contains("firstName"));

            // Equal contents do not imply the same matching rules. A replacement set must be copied,
            // and an earlier projection filtered with a different comparator cannot be reused.
            final Set<String> replacement = new LinkedHashSet<>(sorted);
            final Selection changed = original.toBuilder().excludedPropNames(ImmutableSet.wrap(replacement)).build();
            replacement.add("firstName");
            assertEquals(Set.of("FIRSTNAME"), changed.excludedPropNames());
            assertTrue(changed.selectedPropNames().contains("firstName"));
            final Selection nested = original.toBuilder().includeSubEntityProperties(true).build();
            assertEquals(QueryUtil.selectPropNames(Account.class, true, sorted), nested.selectedPropNames());

            final List<String> names = new ArrayList<>(List.of("firstName"));
            final Selection explicit = original.toBuilder().includedPropNames(ImmutableList.wrap(names)).build();
            final Selection copy = explicit.toBuilder().classAlias("user").build();
            names.clear();
            assertSame(explicit.includedPropNames(), copy.includedPropNames());
            assertEquals(List.of("firstName"), copy.selectedPropNames());
            assertEquals(columns, copy.toBuilder().includedPropNames(null).build().selectedPropNames());
        }
    }

    @Nested
    class EqualityAndStringRepresentation {

        @Test
        void testEqualsAndHashCode() {
            final Selection first = Selection.builder(Account.class)
                    .tableAlias("a")
                    .classAlias("account")
                    .includedPropNames(Arrays.asList("id", "firstName"))
                    .excludedPropNames(Set.of("status"))
                    .build();
            final Selection equal = Selection.builder(Account.class)
                    .tableAlias("a")
                    .classAlias("account")
                    .includedPropNames(Arrays.asList("id", "firstName"))
                    .excludedPropNames(Set.of("status"))
                    .build();

            assertEquals(first, first);
            assertEquals(first, equal);
            assertEquals(first.hashCode(), equal.hashCode());
            assertNotEquals(first, null);
            assertNotEquals(first, "not a selection");
            assertNotEquals(first, Selection.builder(Account.class).tableAlias("b").classAlias("account").build());
            assertNotEquals(first, Selection.builder(Account.class).tableAlias("a").classAlias("acct").build());
            assertNotEquals(first, Selection.builder(Account.class).tableAlias("a").classAlias("account").includeSubEntityProperties(true).build());
            assertNotEquals(first, first.toBuilder().includedPropNames(List.of("firstName", "id")).build());
            assertNotEquals(first, first.toBuilder().excludedPropNames(Set.of("lastName")).build());
            assertNotEquals(Selection.builder(NestedRefParent.class).build(), Selection.builder(NestedRefChild.class).build());
        }

        // Null and empty include/exclude collections mean the same (and render the same SQL), but were stored as given,
        // so the selections compared unequal; empty collections are now stored as null.
        @Test
        void testEmptyPropertyCollectionsEqualUnsetOnes() {
            final Selection unset = Selection.builder(Account.class).tableAlias("a").build();
            final Set<String> emptyCaseInsensitive = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);

            for (final Selection empty : List.of(Selection.builder(Account.class).tableAlias("a").includedPropNames(List.of()).build(),
                    Selection.builder(Account.class).tableAlias("a").excludedPropNames(Set.of()).build(),
                    Selection.builder(Account.class).tableAlias("a").excludedPropNames(emptyCaseInsensitive).build(),
                    Selection.builder(Account.class).tableAlias("a").includedPropNames(new ArrayList<>()).excludedPropNames(new LinkedHashSet<>()).build())) {
                assertEquals(unset, empty);
                assertEquals(empty, unset);
                assertEquals(unset.hashCode(), empty.hashCode());
                assertNull(empty.includedPropNames());
                assertNull(empty.excludedPropNames());
                assertEquals(PSC.selectFrom(unset).build().query(), PSC.selectFrom(empty).build().query());
            }
        }

        @Test
        void testUnsetExcludedPropNamesAreEqual() {
            final Selection first = Selection.builder(Account.class).build();
            final Selection second = Selection.builder(Account.class).build();

            assertEquals(first, second);
            assertEquals(first.hashCode(), second.hashCode());
        }

        @Test
        void testExcludedPropNamesNullDoesNotEqualASet() {
            final Selection unset = Selection.builder(Account.class).build();
            final Selection excluded = Selection.builder(Account.class).excludedPropNames(Set.of("status")).build();

            assertNotEquals(unset, excluded);
            assertNotEquals(excluded, unset);
        }

        // Keeping a sorted set's comparator made equals asymmetric: a case-insensitive {"FIRSTNAME"} equaled a hash
        // set {"firstName"} (TreeSet.equals asks the tree), but not the other way round, and their hash codes differed.
        @Test
        void testSortedExcludedPropNamesEqualityIsSymmetricAndHashConsistent() {
            final Set<String> caseInsensitive = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            caseInsensitive.add("FIRSTNAME");
            final Selection sorted = Selection.builder(Account.class).excludedPropNames(caseInsensitive).build();
            final Selection hashed = Selection.builder(Account.class).excludedPropNames(Set.of("firstName")).build();

            assertNotEquals(sorted, hashed);
            assertNotEquals(hashed, sorted);

            // Same comparator and names: equal both ways, with equal hash codes.
            final Set<String> sameNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            sameNames.add("FIRSTNAME");
            final Selection sortedCopy = Selection.builder(Account.class).excludedPropNames(sameNames).build();
            assertEquals(sorted, sortedCopy);
            assertEquals(sortedCopy, sorted);
            assertEquals(sorted.hashCode(), sortedCopy.hashCode());

            // Names that the comparator alone treats as equal still differ, as their hash codes do.
            final Set<String> otherSpelling = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            otherSpelling.add("firstName");
            assertNotEquals(sorted, Selection.builder(Account.class).excludedPropNames(otherSpelling).build());

            // A natural-order sorted set matches names exactly, like a hash set, so the two compare as plain sets.
            final Selection natural = Selection.builder(Account.class).excludedPropNames(new TreeSet<>(Set.of("firstName"))).build();
            assertEquals(natural, hashed);
            assertEquals(hashed, natural);
            assertEquals(natural.hashCode(), hashed.hashCode());
        }

        @Test
        void testSortedExcludedNamesWithTheSameComparatorAndDifferentSizesAreNotEqual() {
            final Set<String> one = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            one.add("status");
            final Set<String> two = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            two.add("status");
            two.add("email");
            final Selection smaller = Selection.builder(Account.class).excludedPropNames(one).build();
            final Selection larger = Selection.builder(Account.class).excludedPropNames(two).build();

            assertNotEquals(smaller, larger);
            assertNotEquals(larger, smaller);
        }

        @Test
        void testToStringContainsFieldValues() {
            final String str = Selection.builder(Account.class).tableAlias("a").classAlias("account").build().toString();

            assertNotNull(str);
            assertTrue(str.contains("Selection("));
            assertTrue(str.contains("tableAlias=a"));
            assertTrue(str.contains("classAlias=account"));
        }
    }

    @Nested
    class TableAliases {

        @Test
        void testEmptyAliasesEqualUnsetAliases() {
            final Selection withEmptyAliases = Selection.builder(Account.class).tableAlias("").classAlias("").build();
            final Selection withNullAliases = Selection.builder(Account.class).build();
            assertNull(withEmptyAliases.tableAlias());
            assertNull(withEmptyAliases.classAlias());
            assertEquals(withNullAliases, withEmptyAliases);
            assertEquals(withNullAliases.hashCode(), withEmptyAliases.hashCode());
        }

        @Test
        void testSingleSpaceAliasesArePreservedAndRejectedBeforeRendering() {
            final Selection unset = Selection.builder(Account.class).build();

            // Single-space " " aliases are preserved (unlike "") so Dsl rejects blank aliases at render time.
            final Selection spaceTableAlias = Selection.builder(Account.class).tableAlias(" ").build();
            final Selection spaceClassAlias = Selection.builder(Account.class).classAlias(" ").build();
            final Selection spaceBothAliases = Selection.builder(Account.class).tableAlias(" ").classAlias(" ").build();
            assertEquals(" ", spaceTableAlias.tableAlias());
            assertNull(spaceTableAlias.classAlias());
            assertNull(spaceClassAlias.tableAlias());
            assertEquals(" ", spaceClassAlias.classAlias());
            assertEquals(" ", spaceBothAliases.tableAlias());
            assertEquals(" ", spaceBothAliases.classAlias());
            assertEquals(spaceBothAliases, spaceBothAliases.toBuilder().build());
            assertNotEquals(unset, spaceTableAlias);
            assertNotEquals(unset, spaceClassAlias);

            final int activeBefore = AbstractQueryBuilder.activeStringBuilderCounter.get();
            final IllegalArgumentException tableErr = assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(spaceTableAlias));
            assertTrue(tableErr.getMessage().contains("Table alias"), tableErr.getMessage());
            assertThrows(IllegalArgumentException.class, () -> PSC.select(spaceTableAlias));
            final IllegalArgumentException classErr = assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(spaceClassAlias));
            assertTrue(classErr.getMessage().contains("Column alias"), classErr.getMessage());
            assertThrows(IllegalArgumentException.class, () -> PSC.select(spaceClassAlias));
            assertEquals(activeBefore, AbstractQueryBuilder.activeStringBuilderCounter.get());
        }

        @Test
        void testAliasKeywordBelongsOnlyToTheTableDeclaration() {
            final Selection first = Selection.builder(Account.class).tableAlias(" \u00A0aS\t  a\u2007").includedPropNames(List.of("firstName")).build();
            final String expected = "SELECT a.first_name AS \"firstName\" FROM account aS\t  a WHERE a.first_name = ?";
            assertEquals(expected, PSC.selectFrom(first).where(Filters.eq("firstName", "x")).build().query());
            assertEquals(expected, PSC.select(first).from("account aS\t  a").where(Filters.eq("a.firstName", "x")).build().query());
            assertEquals(" \u00A0aS\t  a\u2007", first.tableAlias());

            final Selection spaced = first.toBuilder().tableAlias("AS\u00A0a").build();
            assertEquals("SELECT a.first_name AS \"firstName\" FROM account AS a", PSC.selectFrom(spaced).build().query());
            assertEquals("SELECT [acct].first_name AS \"firstName\" FROM account AS[acct]",
                    PSC.selectFrom(first.toBuilder().tableAlias("AS[acct]").build()).build().query());
            final Selection sameTable = first.toBuilder().tableAlias("a").includedPropNames(List.of("lastName")).build();
            assertEquals("SELECT a.first_name AS \"firstName\", a.last_name AS \"lastName\" FROM account AS a",
                    PSC.selectFrom(List.of(spaced, sameTable)).build().query());
            for (final String alias : List.of("asset", "asOf", "AS_1", "AS2", "AS名")) {
                assertEquals("SELECT " + alias + ".first_name AS \"firstName\" FROM account " + alias,
                        PSC.selectFrom(first.toBuilder().tableAlias(alias).build()).build().query());
            }
            for (final String alias : List.of("AS\n a", "AS 'a'", "\"a", "\"\"", "\"a\nb\"", "AS /*skip*/ a", "AS -- a", "AS AS a", "AS AS", "a AS", "AS (id)",
                    "AS .a", "AS a AS b", "a AS b", "(id)", "AS [a]]", "AS []", "a.b", "AS a b", "AS a;", "a,b", "AS a(id)", "[a]b", "a//x,b", "a//")) {
                assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(first.toBuilder().tableAlias(alias).build()), alias);
            }

            final int activeBefore = AbstractQueryBuilder.activeStringBuilderCounter.get();
            assertThrows(IllegalArgumentException.class, () -> PSC.select(first.toBuilder().tableAlias("AS a b").build()));
            assertEquals(activeBefore, AbstractQueryBuilder.activeStringBuilderCounter.get());
        }

        // A delimited alias follows the same rule in every overload, whether it is explicit or the @Table fallback.
        @Test
        void testDelimitedTableAliasMatchesTheClassOverloads() {
            for (final String alias : List.of("\"Acc\"", "`Acc`", "[Acc]", "AS \"Acc\"", "\"a,b\"", "\"a--b\"")) {
                final Selection selection = Selection.builder(QuotedAliasChild.class).tableAlias(alias).build();
                final String expected = PSC.selectFrom(QuotedAliasChild.class, alias).where(Filters.eq("id", 1)).build().query();
                assertEquals(expected, PSC.selectFrom(selection).where(Filters.eq("id", 1)).build().query());
                assertEquals(expected, PSC.select(selection).from("child " + alias).where(Filters.eq("id", 1)).build().query());
            }
            assertEquals("SELECT \"Acc\".id AS \"id\" FROM child \"Acc\" WHERE \"Acc\".id = ?",
                    PSC.selectFrom(Selection.builder(QuotedAliasChild.class).tableAlias("\"Acc\"").build()).where(Filters.eq("id", 1)).build().query());

            final String expected = "SELECT \"Usr\".id AS \"id\", child.id AS \"child.id\" FROM parent \"Usr\", child WHERE \"Usr\".id = ?";
            assertEquals(expected, PSC.selectFrom(QuotedAliasParent.class, true).where(Filters.eq("id", 1)).build().query());
            assertEquals(expected,
                    PSC.selectFrom(Selection.builder(QuotedAliasParent.class).includeSubEntityProperties(true).build())
                            .where(Filters.eq("id", 1))
                            .build()
                            .query());

            // The comment check depends on the dialect and runs when the projection is rendered. It must release the builder.
            final int activeBefore = AbstractQueryBuilder.activeStringBuilderCounter.get();
            assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(Selection.builder(QuotedAliasChild.class).tableAlias("#a").build()));
            assertEquals(activeBefore, AbstractQueryBuilder.activeStringBuilderCounter.get());
        }

        // Validate the complete alias declaration, including any text before the identifier.
        @Test
        void testBlankOrUnsafeTableAliasIsRejected() {
            assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(Selection.builder(Account.class).tableAlias("  ").classAlias("acc").build()));
            assertThrows(IllegalArgumentException.class, () -> PSC.select(Selection.builder(Account.class).tableAlias(" ").build()));
            assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(Selection.builder(Account.class).tableAlias("a -- x").classAlias("acc").build()));
            assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(Selection.builder(Account.class).tableAlias("a\" x").build()));

            // null / empty mean "no alias"; a plain alias still renders.
            assertEquals(PSC.selectFrom(Selection.builder(Account.class).build()).build().query(),
                    PSC.selectFrom(Selection.builder(Account.class).tableAlias("").build()).build().query());
            assertTrue(PSC.selectFrom(Selection.builder(Account.class).tableAlias("a").classAlias("acc").build()).build().query().endsWith("FROM account a"));
        }

        @Test
        void testAliasLineBreaksRejectEmbeddedSeparatorsAndRetainPadding() {
            final Selection base = Selection.builder(Account.class).includedPropNames(List.of("id")).build();
            for (final String separator : List.of("\n", "\r", "\u000b", "\f", "\u0085", "\u2028", "\u2029")) {
                final String alias = "a" + separator + "b";
                assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom(base.toBuilder().tableAlias(alias).build()));
                assertThrows(IllegalArgumentException.class, () -> PSC.select(base.toBuilder().classAlias(alias).build()));
                assertThrows(IllegalArgumentException.class, () -> PSC.select(java.util.Map.of("id", alias)));
                assertThrows(IllegalArgumentException.class, () -> QueryUtil.normalizeTableAlias("[" + alias + "]"));
            }

            for (final String padding : List.of("\u000b", "\f", "\u2028", "\u2029", "\u2007", "\u00a0")) {
                final Selection padded = base.toBuilder().tableAlias(padding + "a" + padding).classAlias(padding + "acc" + padding).build();
                assertEquals("SELECT a.id AS \"acc.id\" FROM account a", PSC.selectFrom(padded).build().query());
            }
        }
    }

    @Nested
    class DslSelections {

        @SuppressWarnings("deprecation")
        @Test
        void testDeprecatedTwoEntitySelectionValidatesBothEntityClassesConsistently() {
            final IllegalArgumentException selectFirst = assertThrows(IllegalArgumentException.class,
                    () -> PSC.select(null, "a", "first", null, Account.class, "b", "second", null));
            final IllegalArgumentException selectSecond = assertThrows(IllegalArgumentException.class,
                    () -> PSC.select(Account.class, "a", "first", null, null, "b", "second", null));
            final IllegalArgumentException selectFromFirst = assertThrows(IllegalArgumentException.class,
                    () -> PSC.selectFrom(null, "a", "first", null, Account.class, "b", "second", null));
            final IllegalArgumentException selectFromSecond = assertThrows(IllegalArgumentException.class,
                    () -> PSC.selectFrom(Account.class, "a", "first", null, null, "b", "second", null));

            assertEquals(selectFirst.getMessage(), selectSecond.getMessage());
            assertEquals(selectFirst.getMessage(), selectFromFirst.getMessage());
            assertEquals(selectFirst.getMessage(), selectFromSecond.getMessage());
        }

        @Test
        void testDslSelectSingleSelectionThenFrom() {
            final Selection selection = Selection.builder(Account.class).tableAlias("a").classAlias("account").build();
            final String sql = PSC.select(selection).from("account a").build().query();

            assertNotNull(sql);
            assertTrue(sql.startsWith("SELECT"));
        }

        @Test
        void testDslSelectNullSelectionThrows() {
            assertThrows(IllegalArgumentException.class, () -> PSC.select((Selection) null));
            assertThrows(IllegalArgumentException.class, () -> PSC.selectFrom((Selection) null));
        }

        @Test
        void testDslSelectUsesOneListSnapshotForValidationAndRendering() {
            final Selection firstPass = Selection.builder(Account.class).tableAlias("a").classAlias("account").includedPropNames(List.of("id")).build();
            final Selection laterPass = Selection.builder(Account.class).tableAlias("a").classAlias("account").includedPropNames(List.of("firstName")).build();

            assertEquals("SELECT a.id AS \"account.id\" FROM account a",
                    PSC.select(changingSelectionList(firstPass, laterPass)).from("account a").build().query());
            assertEquals("SELECT a.id AS \"account.id\" FROM account a", PSC.selectFrom(changingSelectionList(firstPass, laterPass)).build().query());
        }

        @Test
        void testDslSelectFromSingleSelection() {
            final Selection selection = Selection.builder(Account.class).tableAlias("a").classAlias("account").build();
            final String sql = PSC.selectFrom(selection).build().query();

            assertNotNull(sql);
            assertTrue(sql.startsWith("SELECT"));
            assertTrue(sql.contains("account"));
        }

        @Test
        void testDslSelectFromMultipleSelections() {
            final List<Selection> selections = List.of(Selection.builder(Account.class).tableAlias("a").classAlias("account").build(),
                    Selection.builder(Account.class).tableAlias("b").classAlias("account2").build());
            final String sql = PSC.selectFrom(selections).build().query();

            assertNotNull(sql);
            assertTrue(sql.startsWith("SELECT"));
            assertTrue(sql.contains("account"));
        }

        // A nested query in the select list can use a sub-entity's column, so FROM must list the sub-entity's table.
        @Test
        void testSubEntityPathInsideNestedQueryAddsItsTable() {
            final String nested = "(SELECT max(x.id) FROM x WHERE x.name = a.child.childName) AS m";
            final Selection parent = Selection.builder(NestedRefParent.class).tableAlias("a").includedPropNames(List.of("id", nested)).build();
            assertEquals("SELECT a.id AS \"id\", (SELECT max(x.id) FROM x WHERE x.name = nested_ref_child.child_name) AS m"
                    + " FROM nested_ref_parent a, nested_ref_child", PSC.selectFrom(parent).build().query());

            final Selection first = Selection.builder(NestedRefParent.class).tableAlias("a").includedPropNames(List.of("id")).build();
            final Selection sibling = Selection.builder(NestedRefChild.class).tableAlias("d").includedPropNames(List.of("id", nested)).build();
            final String sql = PSC.selectFrom(List.of(first, sibling)).build().query();
            assertTrue(sql.endsWith(" FROM nested_ref_parent a, nested_ref_child, nested_ref_child d"), sql);
        }
    }

    @Table(name = "nested_ref_parent")
    public static class NestedRefParent {
        private long id;
        private NestedRefChild child;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public NestedRefChild getChild() {
            return child;
        }

        public void setChild(final NestedRefChild child) {
            this.child = child;
        }
    }

    @Table(name = "nested_ref_child")
    public static class NestedRefChild {
        private long id;
        private String childName;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getChildName() {
            return childName;
        }

        public void setChildName(final String childName) {
            this.childName = childName;
        }
    }

    @Table(name = "parent", alias = "\"Usr\"")
    public static class QuotedAliasParent {
        private long id;
        private QuotedAliasChild child;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public QuotedAliasChild getChild() {
            return child;
        }

        public void setChild(final QuotedAliasChild child) {
            this.child = child;
        }
    }

    @Table(name = "child")
    public static class QuotedAliasChild {
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    private static List<Selection> changingSelectionList(final Selection firstPass, final Selection laterPass) {
        return new AbstractList<>() {
            private int iteratorCount;

            @Override
            public Iterator<Selection> iterator() {
                return List.of(++iteratorCount == 1 ? firstPass : laterPass).iterator();
            }

            @Override
            public Selection get(final int index) {
                if (index != 0) {
                    throw new IndexOutOfBoundsException(index);
                }

                return firstPass;
            }

            @Override
            public int size() {
                return 1;
            }
        };
    }
}
