/*
 * Copyright (C) 2015 HaiYang Li
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.landawn.abacus.query.condition;

import java.lang.reflect.Array;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.landawn.abacus.util.N;

/**
 * Shared value semantics for scalar bindings, membership lists and row tuples.
 * Arrays are compared by content at every depth. The structural depth counts only the surrounding
 * SQL lists (zero, one or two). A collection in a scalar position keeps its own equality contract,
 * except that {@link Date} values (in any value or array position, and as elements of {@link List}s, nested ones
 * included) are equal only to a value of the exact same class, because {@code java.util.Date}, {@code java.sql.Date},
 * {@code java.sql.Time} and {@code java.sql.Timestamp} of the same instant render and bind differently. Inside a
 * {@link java.util.Set}, {@link Map} or other non-{@code List} collection, elements keep their own {@code equals} (a
 * {@code java.util.Date} and a {@code java.sql.Date} of the same instant match there), but such containers must be equal
 * in both directions, so the comparison stays symmetric ({@code Set<Date>} vs {@code Set<Timestamp>}).
 */
final class ConditionValues {
    private ConditionValues() {
    }

    // The returned array holds the only boxed copy, including when a byte[] is explicitly
    // passed to a typed membership overload. Reflect only once for the length, never per element.
    static Object[] boxPrimitiveArray(final Object array, final String argumentName) {
        if (array != null && (!array.getClass().isArray() || array instanceof Object[])) {
            throw new IllegalArgumentException(argumentName + " must be a primitive array");
        }

        final int len = array == null ? 0 : Array.getLength(array);
        if (len == 0) {
            N.checkArgNotEmpty(N.EMPTY_OBJECT_ARRAY, argumentName);
        }

        final Object[] boxed = new Object[len];
        boxPrimitiveArrayInto(array, boxed);
        return boxed;
    }

    // Both callers have checked the primitive array's width. Row-value IN can write
    // directly into its reusable tuple instead of allocating a second array per row.
    static void boxPrimitiveArrayInto(final Object array, final Object[] boxed) {
        switch (array) {
            case final boolean[] a -> {
                for (int i = 0; i < a.length; i++) {
                    boxed[i] = a[i];
                }
            }
            case final char[] a -> {
                for (int i = 0; i < a.length; i++) {
                    boxed[i] = a[i];
                }
            }
            case final byte[] a -> {
                for (int i = 0; i < a.length; i++) {
                    boxed[i] = a[i];
                }
            }
            case final short[] a -> {
                for (int i = 0; i < a.length; i++) {
                    boxed[i] = a[i];
                }
            }
            case final int[] a -> {
                for (int i = 0; i < a.length; i++) {
                    boxed[i] = a[i];
                }
            }
            case final long[] a -> {
                for (int i = 0; i < a.length; i++) {
                    boxed[i] = a[i];
                }
            }
            case final float[] a -> {
                for (int i = 0; i < a.length; i++) {
                    boxed[i] = a[i];
                }
            }
            case final double[] a -> {
                for (int i = 0; i < a.length; i++) {
                    boxed[i] = a[i];
                }
            }
            default -> throw new AssertionError("Unexpected array type: " + array.getClass().getName());
        }
    }

    static Object snapshot(final Object value) {
        if (value == null) {
            return null;
        }

        if (value.getClass().isArray()) {
            if (value instanceof final Object[] a) {
                return needsElementCopies(a) ? (Object[]) copyArrayCore(a, false) : a.clone();
            }
            return clonePrimitiveArray(value);
        }
        if (value instanceof final Date date) {
            return date.clone();
        }
        if (value instanceof final Calendar calendar) {
            return calendar.clone();
        }
        return value;
    }

    private static Object clonePrimitiveArray(final Object value) {
        return switch (value) {
            case final byte[] a -> a.clone();
            case final int[] a -> a.clone();
            case final long[] a -> a.clone();
            case final char[] a -> a.clone();
            case final boolean[] a -> a.clone();
            case final double[] a -> a.clone();
            case final float[] a -> a.clone();
            case final short[] a -> a.clone();
            default -> throw new AssertionError("Unexpected array type: " + value.getClass().getName());
        };
    }

    private static boolean needsElementCopies(final Object[] array) {
        final Class<?> component = array.getClass().getComponentType();
        // Final scalar components such as String cannot contain an array or another snapshot target.
        return array.length != 0 && (!Modifier.isFinal(component.getModifiers()) || component.isArray() || Date.class.isAssignableFrom(component)
                || Calendar.class.isAssignableFrom(component));
    }

    // The copy already checks every child identity. Retain that result for the owning
    // condition so a wide array of distinct primitive leaves needs no per-call map.
    record ArraySnapshot(Object[] values, boolean shared) {
    }

    private static final Object COPYING = new Object();

    static ArraySnapshot copyArray(final Object[] source) {
        if (!needsElementCopies(source)) {
            return new ArraySnapshot(source.clone(), false);
        }
        return (ArraySnapshot) copyArrayCore(source, true);
    }

    // Shared iterative DAG/cycle-safe copier: returns ArraySnapshot when construction tracks sharing,
    // or the copied Object[] directly on read snapshots to avoid allocating throwaway records.
    private static Object copyArrayCore(final Object[] source, final boolean returnSnapshot) {
        record Parent(Object[] original, Object[] copy, int slot, Parent previous) {
        }

        // Returning to an ancestor on the active path is a cycle. A nested array that is merely shared (a DAG), or a
        // primitive / final-component array repeated in several slots, is copied once and its finished copy reused,
        // so the snapshot keeps the input's sharing and stays linear in size instead of expanding into a tree
        // (exponential in depth) or into one copy per slot. Reads copy the snapshot again, so a caller only ever sees
        // the same aliasing its own input had, never an array shared with this condition.
        // The same identity table tracks the active path (COPYING) and completed arrays.
        // Arrays without nested arrays allocate no stack or map.
        IdentityHashMap<Object, Object> copies = null;
        Parent parent = null;
        Object[] original = source;
        Object[] copy = source.clone();
        int index = 0;
        boolean shared = false;

        while (true) {
            if (index == copy.length) {
                if (parent == null) {
                    return returnSnapshot ? new ArraySnapshot(copy, shared) : copy;
                }
                copies.put(original, copy);
                original = parent.original();
                // Store a completed child only now. A clone in that child may have widened its array.
                copy = storeSnapshot(parent.copy(), parent.slot(), copy);
                index = parent.slot() + 1;
                parent = parent.previous();
                continue;
            }

            final Object element = copy[index];
            if (element == null || !element.getClass().isArray()) {
                // Only write back when cloning a mutable Date/Calendar to avoid store checks/write barriers on scalars.
                if (element instanceof final Date date) {
                    copy = storeSnapshot(copy, index, date.clone());
                } else if (element instanceof final Calendar calendar) {
                    copy = storeSnapshot(copy, index, calendar.clone());
                }
                index++;
                continue;
            }

            if (copies == null) {
                copies = new IdentityHashMap<>(4);
                copies.put(source, COPYING);
            }
            final Object previous = copies.get(element);
            if (previous == COPYING) {
                throw new IllegalArgumentException("Cyclic object arrays are not supported as condition values");
            } else if (previous != null) {
                shared = true;
                copy = storeSnapshot(copy, index++, previous);
            } else if (element instanceof final Object[] nested && needsElementCopies(nested)) {
                copies.put(nested, COPYING);
                parent = new Parent(original, copy, index, parent);
                original = nested;
                copy = nested.clone();
                index = 0;
            } else {
                final Object elementCopy = element instanceof final Object[] shallow ? shallow.clone() : clonePrimitiveArray(element);
                copies.put(element, elementCopy);
                copy[index++] = elementCopy;
            }
        }
    }

    // A Date or Calendar subclass can clone itself as its base class. Retain the input array's
    // runtime type whenever possible, widening only the arrays that cannot store the snapshot.
    private static Object[] storeSnapshot(Object[] copy, final int index, final Object value) {
        if (value != null && copy.getClass() != Object[].class && !copy.getClass().getComponentType().isInstance(value)) {
            copy = Arrays.copyOf(copy, copy.length, Object[].class);
        }
        copy[index] = value;
        return copy;
    }

    static boolean same(final Object left, final Object right, final int structuralDepth, final boolean unshared) {
        if (left == right) {
            return true;
        }
        if (structuralDepth > 0 && left instanceof final Collection<?> a && right instanceof final Collection<?> b) {
            if (a.size() != b.size()) {
                return false;
            }

            final Iterator<?> rightIterator = b.iterator();
            for (final Object value : a) {
                if (!same(value, rightIterator.next(), structuralDepth - 1, unshared)) {
                    return false;
                }
            }
            return true;
        }
        return left instanceof final Object[] a && right instanceof final Object[] b ? sameArrays(a, b, unshared) : sameLeaf(left, right);
    }

    private static boolean sameLeaf(final Object left, final Object right) {
        if (left instanceof final List<?> a && right instanceof final List<?> b) {
            return sameListElements(a, b);
        }

        if (isUnorderedContainer(left) || isUnorderedContainer(right)) {
            return sameUnorderedContainers(left, right);
        }

        return sameDateKind(left, right) && N.deepEquals(left, right);
    }

    // A Set, Map or other non-List collection keeps its own equals (so its hashCode stays consistent), and so does a Date
    // inside it. That equals can be asymmetric (Set<Date> vs Set<Timestamp>: Date.equals accepts a Timestamp,
    // Timestamp.equals does not), so equality is required in both directions, which keeps the comparison symmetric.
    private static boolean isUnorderedContainer(final Object value) {
        return value instanceof Map || value instanceof Collection && !(value instanceof List);
    }

    private static boolean sameUnorderedContainers(final Object left, final Object right) {
        return left != null && right != null && left.equals(right) && right.equals(left);
    }

    // java.util.Date, java.sql.Date, java.sql.Time and java.sql.Timestamp at the same millisecond compare equal
    // through Date.equals (Timestamp.equals even asymmetrically), yet they render and bind differently. Requiring
    // the exact class keeps equality symmetric and type-aware; hashCode stays consistent because it only narrows
    // equality.
    private static boolean sameDateKind(final Object left, final Object right) {
        return !(left instanceof Date || right instanceof Date) || (left != null && right != null && left.getClass() == right.getClass());
    }

    // A list in a scalar position keeps List.equals semantics (element equals, so List.hashCode stays consistent),
    // except that Date-typed elements must also have the same class, so the comparison is symmetric. Nested lists
    // are compared the same way, and Sets/Maps inside a list in both directions (see sameUnorderedContainers).
    // Every narrowing implies List.equals, so equal values still hash alike.
    private static boolean sameListElements(final List<?> a, final List<?> b) {
        if (a.size() != b.size()) {
            return false;
        }

        final Iterator<?> rightIterator = b.iterator();
        for (final Object left : a) {
            final Object right = rightIterator.next();
            if (left == right) {
                continue;
            }
            if (left instanceof final List<?> nestedLeft && right instanceof final List<?> nestedRight) {
                if (!sameListElements(nestedLeft, nestedRight)) {
                    return false;
                }
            } else if (isUnorderedContainer(left) || isUnorderedContainer(right)) {
                if (!sameUnorderedContainers(left, right)) {
                    return false;
                }
            } else if (!(sameDateKind(left, right) && Objects.equals(left, right))) {
                return false;
            }
        }
        return true;
    }

    // Tiny primitive leaves cost less to process directly than to record in a map.
    private static final int DIRECT_LEAF_LIMIT = 64;
    private static final int MAX_SHARING_LOOKAHEAD = 16;

    // For shared or unclassified snapshots, a short flat array can still rule out sharing
    // with a few identity checks. Bound the lookahead so wide arrays still take linear time.
    // A nested array may contain the same leaf, and an existing map may already hold it.
    private static boolean needsPrimitiveMemo(final Object[] array, final int next, final Object value, final boolean hasMemo) {
        if (Array.getLength(value) <= DIRECT_LEAF_LIMIT) {
            return false;
        }
        if (hasMemo || array.length - next > MAX_SHARING_LOOKAHEAD) {
            return true;
        }
        for (int i = next; i < array.length; i++) {
            if (array[i] == value || array[i] instanceof Object[]) {
                return true;
            }
        }
        return false;
    }

    // Pair of two arrays under comparison. Arrays inherit Object.equals/hashCode, so the record's generated
    // equals/hashCode are identity-based, as the memo below requires.
    private record IdentityPair(Object left, Object right) {
    }

    // The snapshots are acyclic. Iterate through nested reference arrays instead of letting
    // Arrays.deepEquals recurse once per level. A final child needs no return frame.
    // Snapshots keep their input's sharing (a DAG), so each nontrivial array pair already entered is remembered and skipped
    // when met again: otherwise a shared sub-array would be compared once per path to it (exponential in depth).
    // Skipping is sound because any mismatch inside an entered pair already returns false for the whole comparison;
    // a pair can only be met again while still in progress through a cycle, which snapshots reject.
    // When the left snapshot is unshared it holds each array once, so no pair can recur and nothing is remembered.
    private static boolean sameArrays(Object[] a, Object[] b, final boolean unshared) {
        if (a.length != b.length) {
            return false;
        }

        record Parent(Object[] left, Object[] right, int next, Parent previous) {
        }

        Set<IdentityPair> entered = null;
        Parent parent = null;
        int index = 0;
        while (true) {
            if (index == a.length) {
                if (parent == null) {
                    return true;
                }
                a = parent.left();
                b = parent.right();
                index = parent.next();
                parent = parent.previous();
                continue;
            }

            final Object left = a[index];
            final Object right = b[index++];
            if (left == right) {
                continue;
            }
            if (left instanceof final Object[] nestedLeft) {
                // Fast-fail mismatched array kind or length before allocating DAG memo state.
                if (!(right instanceof final Object[] nestedRight) || nestedLeft.length != nestedRight.length) {
                    return false;
                }
                if (!unshared) {
                    if (entered == null) {
                        entered = new HashSet<>();
                    }
                    if (!entered.add(new IdentityPair(nestedLeft, nestedRight))) {
                        continue;
                    }
                }
                if (index < a.length) {
                    parent = new Parent(a, b, index, parent);
                }
                a = nestedLeft;
                b = nestedRight;
                index = 0;
            } else if (left != null && right != null && left.getClass().isArray() && right.getClass().isArray()) {
                if (left.getClass() != right.getClass()) {
                    return false;
                }
                if (!unshared && needsPrimitiveMemo(a, index, left, entered != null)) {
                    if (entered == null) {
                        entered = new HashSet<>();
                    }
                    if (!entered.add(new IdentityPair(left, right))) {
                        continue;
                    }
                }
                if (!sameLeaf(left, right)) {
                    return false;
                }
            } else if (!sameLeaf(left, right)) {
                return false;
            }
        }
    }

    static int hash(final Object value, final int structuralDepth, final boolean unshared) {
        if (structuralDepth > 0 && value instanceof final Collection<?> values) {
            int hash = 1;
            for (final Object element : values) {
                hash = 31 * hash + hash(element, structuralDepth - 1, unshared);
            }
            return hash;
        }
        return value instanceof final Object[] array ? arrayHash(array, unshared) : N.deepHashCode(value);
    }

    // Same value as Arrays.deepHashCode. Each nontrivial nested array's finished hash is memoized by identity, so a sub-array
    // shared by many slots of a snapshot DAG is hashed once instead of once per path to it (exponential in depth).
    // An unshared snapshot holds each array once and needs no memo.
    private static int arrayHash(Object[] array, final boolean unshared) {
        record Parent(Object[] array, int next, int hash, Parent previous) {
        }

        IdentityHashMap<Object, Integer> finished = null;
        Parent parent = null;
        int index = 0;
        int hash = 1;
        while (true) {
            if (index == array.length) {
                if (parent == null) {
                    return hash;
                }
                if (!unshared) {
                    finished.put(array, hash);
                }
                hash = 31 * parent.hash() + hash;
                array = parent.array();
                index = parent.next();
                parent = parent.previous();
                continue;
            }
            final Object value = array[index++];
            if (!(value instanceof Object[])
                    && (unshared || value == null || !value.getClass().isArray() || !needsPrimitiveMemo(array, index, value, finished != null))) {
                hash = 31 * hash + N.deepHashCode(value);
                continue;
            }
            if (!unshared) {
                if (finished == null) {
                    finished = new IdentityHashMap<>();
                } else {
                    final Integer known = finished.get(value);
                    if (known != null) {
                        hash = 31 * hash + known;
                        continue;
                    }
                }
            }
            if (value instanceof final Object[] nested) {
                parent = new Parent(array, index, hash, parent);
                array = nested;
                index = 0;
                hash = 1;
            } else {
                final int leafHash = N.deepHashCode(value);
                finished.put(value, leafHash);
                hash = 31 * hash + leafHash;
            }
        }
    }
}
