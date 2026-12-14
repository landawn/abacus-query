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
import java.sql.Timestamp;
import java.util.Calendar;
import java.util.Collection;
import java.util.Date;
import java.util.IdentityHashMap;
import java.util.Iterator;

import com.landawn.abacus.util.N;

/**
 * Shared value semantics for scalar bindings, membership lists and row tuples.
 * Arrays are compared by content at every depth. The structural depth counts only the surrounding
 * SQL lists (zero, one or two). A collection in a scalar position keeps its own equality contract.
 */
final class ConditionValues {
    private ConditionValues() {
    }

    // The returned array holds the only boxed copy, including when a byte[] is explicitly
    // passed to a typed membership overload. Reflect only once for the length, never per element.
    static Object[] boxPrimitiveArray(final Object array, final String argumentName) {
        if (array == null || !array.getClass().isArray() || array instanceof Object[]) {
            throw new IllegalArgumentException(argumentName + " must be a non-null primitive array");
        }

        final Object[] boxed = new Object[Array.getLength(array)];
        N.checkArgNotEmpty(boxed, argumentName);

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

        return boxed;
    }

    static Object snapshot(final Object value) {
        if (value == null) {
            return null;
        }

        if (value.getClass().isArray()) {
            return switch (value) {
                case final Object[] a -> copyArray(a);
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
        if (value instanceof final Date date) {
            return date.clone();
        }
        if (value instanceof final Calendar calendar) {
            return calendar.clone();
        }
        return value;
    }

    private static boolean needsElementCopies(final Object[] array) {
        final Class<?> component = array.getClass().getComponentType();
        // Final scalar components such as String cannot contain an array or another snapshot target.
        return array.length != 0 && (!Modifier.isFinal(component.getModifiers()) || component.isArray() || Date.class.isAssignableFrom(component)
                || Calendar.class.isAssignableFrom(component));
    }

    private static Object[] copyArray(final Object[] source) {
        final Object[] result = source.clone();
        if (!needsElementCopies(source)) {
            return result;
        }

        record Parent(Object[] original, Object[] copy, int next, Parent previous) {
        }

        // Track only the active path. Repeated references in sibling positions need independent
        // snapshots, whereas returning to an ancestor is a cycle. Flat arrays allocate no stack or map.
        IdentityHashMap<Object[], Boolean> active = null;
        Parent parent = null;
        Object[] original = source;
        Object[] copy = result;
        int index = 0;

        while (true) {
            if (index == copy.length) {
                if (parent == null) {
                    return result;
                }
                active.remove(original);
                original = parent.original();
                copy = parent.copy();
                index = parent.next();
                parent = parent.previous();
                continue;
            }

            final Object element = copy[index];
            if (element instanceof final Object[] nested) {
                if (!needsElementCopies(nested)) {
                    copy[index++] = nested.clone();
                    continue;
                }
                if (active == null) {
                    active = new IdentityHashMap<>();
                    active.put(source, Boolean.TRUE);
                }
                if (active.put(nested, Boolean.TRUE) != null) {
                    throw new IllegalArgumentException("Cyclic object arrays are not supported as condition values");
                }

                final Object[] nestedCopy = nested.clone();
                copy[index++] = nestedCopy;
                parent = new Parent(original, copy, index, parent);
                original = nested;
                copy = nestedCopy;
                index = 0;
            } else {
                copy[index++] = snapshot(element);
            }
        }
    }

    static boolean same(final Object left, final Object right, final int structuralDepth) {
        if (left == right) {
            return true;
        }
        if (structuralDepth > 0 && left instanceof final Collection<?> a && right instanceof final Collection<?> b) {
            if (a.size() != b.size()) {
                return false;
            }

            final Iterator<?> rightIterator = b.iterator();
            for (final Object value : a) {
                if (!same(value, rightIterator.next(), structuralDepth - 1)) {
                    return false;
                }
            }
            return true;
        }
        return left instanceof final Object[] a && right instanceof final Object[] b ? sameArrays(a, b) : sameLeaf(left, right);
    }

    private static boolean sameLeaf(final Object left, final Object right) {
        // Date.equals accepts a Timestamp at the same millisecond, but Timestamp.equals only accepts another Timestamp.
        return (left instanceof Timestamp) == (right instanceof Timestamp) && N.deepEquals(left, right);
    }

    // The snapshots are acyclic. Iterate through nested reference arrays instead of letting
    // Arrays.deepEquals recurse once per level. A final child needs no return frame.
    private static boolean sameArrays(Object[] a, Object[] b) {
        if (a.length != b.length) {
            return false;
        }

        record Parent(Object[] left, Object[] right, int next, Parent previous) {
        }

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
            if (left instanceof final Object[] nestedLeft && right instanceof final Object[] nestedRight) {
                if (nestedLeft.length != nestedRight.length) {
                    return false;
                }
                if (index < a.length) {
                    parent = new Parent(a, b, index, parent);
                }
                a = nestedLeft;
                b = nestedRight;
                index = 0;
            } else if (!sameLeaf(left, right)) {
                return false;
            }
        }
    }

    static int hash(final Object value, final int structuralDepth) {
        if (structuralDepth > 0 && value instanceof final Collection<?> values) {
            int hash = 1;
            for (final Object element : values) {
                hash = 31 * hash + hash(element, structuralDepth - 1);
            }
            return hash;
        }
        return value instanceof final Object[] array ? arrayHash(array) : N.deepHashCode(value);
    }

    private static int arrayHash(Object[] array) {
        record Parent(Object[] array, int next, int hash, Parent previous) {
        }

        Parent parent = null;
        int index = 0;
        int hash = 1;
        while (true) {
            if (index == array.length) {
                if (parent == null) {
                    return hash;
                }
                hash = 31 * parent.hash() + hash;
                array = parent.array();
                index = parent.next();
                parent = parent.previous();
                continue;
            }
            final Object value = array[index++];
            if (value instanceof final Object[] nested) {
                parent = new Parent(array, index, hash, parent);
                array = nested;
                index = 0;
                hash = 1;
            } else {
                hash = 31 * hash + N.deepHashCode(value);
            }
        }
    }
}
