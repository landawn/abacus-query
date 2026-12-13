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

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.QueryUtil;
import com.landawn.abacus.query.cs;
import com.landawn.abacus.util.Beans;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Abstract base class for IN and NOT IN conditions in SQL queries.
 * This class provides all shared implementation for collection membership conditions,
 * similar to how {@link Binary} serves as the base for {@link Equal}, {@link NotEqual}, etc.
 *
 * <p>Two forms are supported:</p>
 * <ul>
 *   <li><b>Single-column</b> ({@link #AbstractIn(String, Operator, Collection)}): each value is a
 *       scalar, rendered as {@code propName IN (v1, v2, ...)}.</li>
 *   <li><b>Row value constructor</b>
 *       ({@link #AbstractIn(Collection, Operator, Collection)}): each value is itself a row whose
 *       width matches the number of property names, rendered as
 *       {@code (p1, p2) IN ((v1a, v1b), (v2a, v2b), ...)}. One-column row values are also allowed,
 *       for example {@code (p1) IN ((v1), (v2))}. This mirrors the subquery form provided by
 *       {@link AbstractInSubQuery}. A row may be supplied as a {@link Collection} or other
 *       {@link Iterable}, an object array, a {@link Map} (looked up by property name) or a bean (read
 *       by property name); see {@link #AbstractIn(Collection, Operator, Collection)} for details.</li>
 * </ul>
 *
 * <p><b>&#9888;&#65039;</b> The multi-column row value-list form is supported by MySQL, PostgreSQL,
 * Oracle and DB2, but <i>not</i> by SQL Server (rewrite the composite comparison with
 * {@code EXISTS}/{@code NOT EXISTS} or a join there).</p>
 *
 * <p>The only difference between {@link In} and {@link NotIn} is the operator
 * ({@code IN} vs {@code NOT IN}). All fields, getters, and methods
 * for parameters, string rendering, hashing, and equality are identical.</p>
 *
 * <p>Each subquery used as a scalar membership value or tuple element must select exactly one column
 * when its structured, non-wildcard projection is known. Raw SQL and wildcard projections have unknown
 * arity and are left to the database.</p>
 *
 * @see In
 * @see NotIn
 * @see InSubQuery
 * @see NotInSubQuery
 * @see AbstractInSubQuery
 * @see ComposableCondition
 */
public abstract class AbstractIn extends ComposableCondition {

    // For Kryo
    final ImmutableList<String> propNames;

    private final boolean rowValueConstructor;

    /**
     * The membership values (or, for a row value constructor, one unmodifiable tuple per row); {@code null} only for
     * an uninitialized instance created by a serialization framework like Kryo. Already immutable, so it is exposed
     * directly by {@link #values()} and {@link #parameters()} when no element needs a defensive copy.
     */
    private final ImmutableList<Object> values;

    /** Whether exposing the membership values requires defensive copies of array, Date or Calendar elements. */
    private final boolean copyValuesOnRead;

    /** A plain SQL expression occupies a membership slot but contributes no bound value. */
    private final boolean hasExpression;

    /**
     * A nested condition is exposed by reference in {@link #values()}, but its bindings can change on each
     * read. Keep the parameter cache separate so a list containing expressions can reuse its immutable tuples.
     */
    private final boolean rebuildPerCall;

    /** Lazily memoized parameters (performance only; unused when {@link #rebuildPerCall} is {@code true}). */
    private transient ImmutableList<Object> cachedParameters;

    /**
     * Default constructor for serialization frameworks like Kryo.
     * This constructor creates an uninitialized instance and should not be used
     * directly in application code. It exists solely for serialization/deserialization purposes.
     */
    AbstractIn() {
        propNames = ImmutableList.empty();
        values = null;
        rowValueConstructor = false;
        copyValuesOnRead = false;
        hasExpression = false;
        rebuildPerCall = false;
    }

    /**
     * Trusted package-private constructor for already-validated single-column plain scalar lists
     * (such as boxed primitive arrays from {@link com.landawn.abacus.query.Filters}), avoiding
     * redundant per-element null/condition/mutability checks and anonymous {@code AbstractList} wrappers.
     */
    AbstractIn(final String validatedPropName, final Operator validatedOperator, final List<Object> validatedPlainScalars,
            @SuppressWarnings("unused") final boolean trusted) {
        super(validatedOperator);
        this.propNames = ImmutableList.wrap(Collections.singletonList(validatedPropName));
        this.rowValueConstructor = false;
        this.copyValuesOnRead = false;
        this.hasExpression = false;
        this.rebuildPerCall = false;
        // Defensively copy into a fresh ArrayList so subsequent mutations to a caller-retained list cannot corrupt this condition.
        this.values = ImmutableList.wrap(new ArrayList<>(validatedPlainScalars));
    }

    /**
     * Creates a new single-column IN or NOT IN condition. The given values are copied into an internal
     * {@link ArrayList}, so later mutations to the supplied collection do not affect this
     * condition. Array, {@link java.util.Date} and {@link java.util.Calendar} elements are snapshotted
     * (deep-copied) at construction, exactly as {@link Binary} does for an {@code IN} membership list, so
     * later mutation of the caller's objects does not change this condition's SQL, parameters, hash code or
     * equality; {@link #values()} and {@link #parameters()} hand out defensive copies of such elements.
     * Other application-defined values are retained by reference. {@code null} elements are rejected because
     * SQL membership predicates do not treat {@code NULL} as an ordinary value. Individual elements may be
     * literal values, {@link SqlExpression}s or scalar {@link SubQuery}s; the latter two have their parameters
     * spliced into {@link #parameters()}. Any other {@link Condition} element is rejected.
     *
     * @param propName the property/column name (must not be {@code null}, empty, or blank)
     * @param operator the operator ({@link Operator#IN} or {@link Operator#NOT_IN})
     * @param values the collection of values to check membership against (must not be {@code null}, empty,
     *               or contain {@code null})
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is neither {@link Operator#IN} nor {@link Operator#NOT_IN},
     *                                  if {@code propName} is {@code null}, empty, blank, comment-only, or contains an unterminated block comment, if {@code values} is
     *                                  {@code null}/empty or contains {@code null}, if any element is a {@link NamedProperty}
     *                                  (use {@code Filters.expr("col")} for a column reference),
     *                                  or if any element is a {@link Condition} other than a {@link SqlExpression} containing a SQL token and no unterminated block comment
     *                                  or a scalar {@link SubQuery} (predicates, clauses, {@link Criteria}, JOIN/ON/USING
     *                                  connectors and {@link All}/{@link Any}/{@link Some} quantified operands are all rejected),
     *                                  if a scalar {@link SubQuery} has a known, non-wildcard projection with a column count
     *                                  other than one, or if an element is a cyclic object array
     */
    protected AbstractIn(final String propName, final Operator operator, final Collection<?> values) {
        super(validateMembershipOperator(operator));

        checkPropName(propName);
        N.checkArgNotNull(values, cs.values);

        final List<Object> valuesCopy = new ArrayList<>(values.size());
        boolean hasMutable = false;
        boolean hasDynamicCondition = false;
        boolean hasPlainExpression = false;
        int index = 0;

        // Snapshot array/Date/Calendar elements like Binary.IN so the caller's later mutations cannot
        // desync this condition's SQL/parameters/hashCode from its equality.
        for (final Object value : values) {
            if (value == null) {
                throw new IllegalArgumentException(cs.values + " must not contain null elements; null found at index " + index);
            }

            validateNonQuantifiedValueOperand(value, cs.values, index);

            if (isSnapshotMutableValue(value)) {
                hasMutable = true;
                valuesCopy.add(snapshotMutableValue(value));
            } else {
                // Subclasses can override parameters(), so only the exact class is known to be parameterless.
                if (value.getClass() == SqlExpression.class) {
                    hasPlainExpression = true;
                } else if (value instanceof Condition) {
                    hasDynamicCondition = true;
                }

                valuesCopy.add(value);
            }

            index++;
        }

        N.checkArgNotEmpty(valuesCopy, cs.values);

        this.propNames = ImmutableList.wrap(Collections.singletonList(propName));
        this.rowValueConstructor = false;
        this.copyValuesOnRead = hasMutable;
        this.hasExpression = hasPlainExpression;
        this.rebuildPerCall = hasMutable || hasDynamicCondition;
        this.values = ImmutableList.wrap(valuesCopy);
    }

    /**
     * Creates a new row value constructor IN or NOT IN condition, rendered as
     * {@code (p1, p2) IN ((v1a, v1b), (v2a, v2b), ...)}. Each element of {@code valueRows} is a row whose
     * width must equal {@code propNames.size()}. A singleton {@code propNames} collection is valid and
     * renders as {@code (p1) IN ((v1), (v2), ...)}. A row may be supplied in any of the following forms:
     * <ul>
     *   <li>a {@link Collection} or other {@link Iterable} of exactly {@code propNames.size()} elements,
     *       taken positionally;</li>
     *   <li>an object array ({@code Object[]}) of exactly {@code propNames.size()} elements, taken
     *       positionally;</li>
     *   <li>a {@link Map} containing every property name as a key, whose values are looked up by property name;
     *       or</li>
     *   <li>a bean whose property values are read by property name.</li>
     * </ul>
     * Both the property names and each row are copied internally, so later mutations to the supplied
     * collections do not affect this condition. Array, {@link java.util.Date} and {@link java.util.Calendar}
     * tuple elements are snapshotted (deep-copied) at construction and exposed as defensive copies by
     * {@link #values()} and {@link #parameters()}, as in the single-column form; other application-defined
     * values are retained by reference. Individual row values may be literal values, {@link SqlExpression}s
     * or scalar {@link SubQuery}s; the latter two have their parameters spliced into {@link #parameters()}.
     * Any other {@link Condition} element is rejected.
     *
     * <p>Every resolved tuple element must be non-{@code null}. Missing map keys are reported separately
     * from explicitly mapped {@code null} values so a property-name typo cannot silently change SQL
     * three-valued-logic behavior. A bean row that does not expose a requested property is rejected.</p>
     *
     * @param propNames the property/column names (must not be {@code null} or empty and must not contain
     *                  {@code null}, empty, or blank names)
     * @param operator the operator ({@link Operator#IN} or {@link Operator#NOT_IN})
     * @param valueRows the collection of value rows (must not be {@code null} or empty); each row must be
     *               non-{@code null} and resolve to exactly {@code propNames.size()} non-{@code null} values.
     *               A row may be a {@link Collection}, {@link Iterable}, object array,
     *               {@link Map} or bean
     * @throws IllegalArgumentException if {@code operator} is {@code null} or is neither {@link Operator#IN} nor {@link Operator#NOT_IN},
     *                                  if {@code propNames} is {@code null}/empty or contains any {@code null}, empty, blank, comment-only, or unclosed-comment name,
     *                                  if {@code valueRows} is {@code null}/empty, if any row is {@code null} or of an
     *                                  unsupported type, if a positional row's width does not match {@code propNames.size()},
     *                                  if a map row is missing a requested key, if a tuple element is {@code null},
     *                                  if a bean row does not expose a requested property, if any tuple element is a
     *                                  {@link NamedProperty} or a {@link Condition} other than a {@link SqlExpression} containing a SQL token and no unterminated block comment or a scalar
     *                                  {@link SubQuery} (predicates, clauses, {@link Criteria}, JOIN/ON/USING connectors
     *                                  and {@link All}/{@link Any}/{@link Some} quantified operands are all rejected),
     *                                  if a scalar {@link SubQuery} has a known, non-wildcard projection with a column count
     *                                  other than one, or if a tuple element is a cyclic object array
     * @throws RuntimeException if inspecting bean-row metadata or invoking a requested property getter fails
     */
    protected AbstractIn(final Collection<String> propNames, final Operator operator, final Collection<?> valueRows) {
        super(validateMembershipOperator(operator));

        final ImmutableList<String> validatedPropNames = copyAndValidateMembershipPropNames(propNames);
        N.checkArgNotNull(valueRows, cs.valueRows);

        final int arity = validatedPropNames.size();
        // Snapshot the outer rows before reading any of them: reading a row runs caller code (a Collection row's iterator,
        // a bean getter) that may modify valueRows, and an ArrayList whose last element is removed while its iterator sits
        // on the element before ends the loop early without a ConcurrentModificationException, silently dropping rows.
        final Object[] rows = valueRows.toArray();
        final List<List<Object>> copy = new ArrayList<>(rows.length);
        BeanRowReader cachedBeanReader = null;
        Map<Class<?>, BeanRowReader> beanReadersByClass = null;
        boolean hasMutable = false;
        boolean hasDynamicCondition = false;
        boolean hasPlainExpression = false;
        int rowIndex = 0;

        for (final Object row : rows) {
            if (row == null) {
                throw new IllegalArgumentException("valueRows[" + rowIndex + "] must not be null");
            }

            final List<Object> tuple;

            if (!(row instanceof Map) && !(row instanceof Object[]) && !(row instanceof Iterable) && Beans.isBeanClass(row.getClass())) {
                final Class<?> rowClass = row.getClass();
                BeanRowReader reader = cachedBeanReader;

                if (reader == null) {
                    reader = BeanRowReader.of(rowClass, validatedPropNames);
                    cachedBeanReader = reader;
                } else if (reader.beanClass != rowClass) {
                    if (beanReadersByClass == null) {
                        beanReadersByClass = HashMap.newHashMap(4);
                        beanReadersByClass.put(reader.beanClass, reader);
                    }
                    reader = beanReadersByClass.get(rowClass);
                    if (reader == null) {
                        reader = BeanRowReader.of(rowClass, validatedPropNames);
                        beanReadersByClass.put(rowClass, reader);
                    }
                    cachedBeanReader = reader;
                }

                tuple = reader.readTuple(row);
            } else {
                tuple = toRowTuple(row, validatedPropNames, arity);
            }

            // Snapshot array/Date/Calendar tuple elements like the single-column form and Binary.IN.
            for (int i = 0, n = tuple.size(); i < n; i++) {
                final Object element = tuple.get(i);

                if (element == null) {
                    throw new IllegalArgumentException("valueRows[" + rowIndex + "] must not contain null elements; null found at index " + i);
                }

                validateNonQuantifiedValueOperand(element, cs.valueRows, rowIndex, i);

                if (isSnapshotMutableValue(element)) {
                    hasMutable = true;
                    tuple.set(i, snapshotMutableValue(element));
                } else if (element.getClass() == SqlExpression.class) {
                    hasPlainExpression = true;
                } else if (element instanceof Condition) {
                    hasDynamicCondition = true;
                }
            }

            // List.copyOf wraps non-null elements in a compact unmodifiable List without an extra wrapper object.
            copy.add(List.copyOf(tuple));
            rowIndex++;
        }

        N.checkArgNotEmpty(copy, cs.valueRows);

        this.propNames = validatedPropNames;
        this.rowValueConstructor = true;
        this.copyValuesOnRead = hasMutable;
        this.hasExpression = hasPlainExpression;
        this.rebuildPerCall = hasMutable || hasDynamicCondition;
        this.values = ImmutableList.<Object> wrap(copy);
    }

    /**
     * Normalizes a single row-value row into a list of exactly {@code arity} values, ordered to
     * match {@code propNames}. See {@link #AbstractIn(Collection, Operator, Collection)} for the accepted
     * row forms.
     *
     * @param row the non-null row to read
     * @param propNames the validated property names, in tuple order
     * @param arity the required tuple width
     * @return the row values in property order
     * @throws IllegalArgumentException if the row type is unsupported, a positional row has the wrong width,
     *         or a map or bean row does not expose a requested property
     * @throws RuntimeException if inspecting bean-row metadata or invoking a requested property getter fails
     */
    private static List<Object> toRowTuple(final Object row, final Collection<String> propNames, final int arity) {
        if (row instanceof Map) {
            final Map<?, ?> map = (Map<?, ?>) row;
            final List<Object> tuple = new ArrayList<>(arity);

            for (final String propName : propNames) {
                final Object val = map.get(propName);

                if (val == null && !map.containsKey(propName)) {
                    throw new IllegalArgumentException("Map value row is missing required property key: " + propName);
                }

                tuple.add(val);
            }

            return tuple;
        } else if (row instanceof Object[]) {
            final Object[] array = (Object[]) row;
            checkRowWidth(array.length, arity, false);

            final List<Object> tuple = new ArrayList<>(arity);
            Collections.addAll(tuple, array);

            return tuple;
        } else if (row instanceof Iterable) {
            if (row instanceof Collection) {
                // A Collection knows its exact size, so fail fast before allocating/iterating and report the exact size.
                checkRowWidth(((Collection<?>) row).size(), arity, false);
            }

            final List<Object> tuple = new ArrayList<>(arity);
            final Iterator<?> iter = ((Iterable<?>) row).iterator();

            // Read at most one element beyond the expected width. This both detects an oversized
            // tuple and guarantees that an infinite Iterable fails promptly instead of hanging.
            while (tuple.size() <= arity && iter.hasNext()) {
                tuple.add(iter.next());
            }

            // The tuple was filled from the iterator, which a live or misbehaving Collection need not keep in
            // step with size(); the copied width is what gets rendered, so it must match the arity as well.
            // The loop above stops one element past the expected width, so an oversized count is a lower bound.
            checkRowWidth(tuple.size(), arity, tuple.size() > arity);

            return tuple;
        } else {
            throw new IllegalArgumentException(
                    "Each row-value row must be a Collection, Iterable, object array, Map or bean, but found: " + row.getClass().getName());
        }
    }

    /**
     * Pre-resolved bean property accessors for row-value IN construction, resolved in the order
     * {@link Beans#getPropValue(Object, String)} uses: a property (or mapped column name) matching the whole name first,
     * so a field mapped by {@code @Column("child.code")} wins over a nested {@code child.code} path; then a walkable
     * dotted path of property metadata; then a dotted path of getters resolved against each getter's declared return
     * type. Both paths are read hop-by-hop, so a {@code null} intermediate bean yields {@code null} (and is rejected as a
     * null tuple element) instead of a primitive leaf's default value (such as {@code 0L}). Any other name is read by
     * {@link Beans#getPropValue(Object, String)} itself, which reports it as an unknown property whatever the row holds.
     */
    private static final class BeanRowReader {
        final Class<?> beanClass;
        private final List<String> propNames;
        private final PropInfo[] directProps;
        private final List<PropInfo>[] propChains;
        /** For each dotted name only a getter walk resolves (as {@link Beans#getPropValue(Object, String)} does): its getters. */
        private final List<Method>[] getterChains;

        private BeanRowReader(final Class<?> beanClass, final List<String> propNames, final PropInfo[] directProps, final List<PropInfo>[] propChains,
                final List<Method>[] getterChains) {
            this.beanClass = beanClass;
            this.propNames = propNames;
            this.directProps = directProps;
            this.propChains = propChains;
            this.getterChains = getterChains;
        }

        @SuppressWarnings("unchecked")
        static BeanRowReader of(final Class<?> beanClass, final List<String> propNames) {
            final BeanInfo beanInfo = ParserUtil.getBeanInfo(beanClass);
            final int arity = propNames.size();
            final PropInfo[] directProps = new PropInfo[arity];
            List<PropInfo>[] propChains = null;
            List<Method>[] getterChains = null;

            for (int i = 0; i < arity; i++) {
                final String propName = propNames.get(i);
                final PropInfo direct = beanInfo.getPropInfo(propName);

                if (direct != null) {
                    directProps[i] = direct;
                    continue;
                }

                final List<PropInfo> chain = walkablePropInfoChain(beanInfo, propName);

                if (chain != null) {
                    if (propChains == null) {
                        propChains = (List<PropInfo>[]) new List<?>[arity];
                    }

                    propChains[i] = chain;
                    continue;
                }

                final List<Method> getterChain = getterChain(beanClass, propName);

                if (getterChain != null) {
                    if (getterChains == null) {
                        getterChains = (List<Method>[]) new List<?>[arity];
                    }

                    getterChains[i] = getterChain;
                }
            }

            return new BeanRowReader(beanClass, propNames, directProps, propChains, getterChains);
        }

        /**
         * The getters that walk a dotted {@code propName}, each segment resolved against the declared return type of the
         * getter before it, as the last lookup of {@link Beans#getPropValue(Object, String)} resolves it; or {@code null}
         * if the name has no dot, or a segment has no getter or follows a non-bean type. Resolving from the class (not
         * from the row's values) keeps the outcome independent of the data: a name such as {@code kids.code} through a
         * {@code List} property is unknown whether or not the list is {@code null}.
         */
        private static List<Method> getterChain(final Class<?> beanClass, final String propName) {
            if (propName.indexOf('.') < 0) {
                return null;
            }

            final List<Method> chain = new ArrayList<>();
            Class<?> currentClass = beanClass;
            int start = 0;

            while (true) {
                final int dot = propName.indexOf('.', start);
                final String segment = dot < 0 ? propName.substring(start) : propName.substring(start, dot);

                if (!Beans.isBeanClass(currentClass)) {
                    return null;
                }

                final Method getter = Beans.getPropGetter(currentClass, segment);

                if (getter == null) {
                    return null;
                }

                chain.add(getter);

                if (dot < 0) {
                    return chain;
                }

                currentClass = getter.getReturnType();
                start = dot + 1;
            }
        }

        /**
         * The chain of a dotted name that can be walked on a bean instance (at least two segments, no
         * {@code Collection}-typed segment before the last), or {@code null}, mirroring {@code Beans}.
         */
        private static List<PropInfo> walkablePropInfoChain(final BeanInfo beanInfo, final String propName) {
            if (propName.indexOf('.') < 0) {
                return null;
            }

            final List<PropInfo> chain = beanInfo.getPropInfoChain(propName);

            if (chain.size() < 2) {
                return null;
            }

            for (int i = 0, last = chain.size() - 1; i < last; i++) {
                if (chain.get(i).type.isCollection()) {
                    return null;
                }
            }

            return chain;
        }

        List<Object> readTuple(final Object bean) {
            final int arity = directProps.length;
            final List<Object> tuple = new ArrayList<>(arity);

            for (int i = 0; i < arity; i++) {
                final PropInfo direct = directProps[i];

                if (direct != null) {
                    tuple.add(direct.getPropValue(bean));
                } else if (propChains != null && propChains[i] != null) {
                    Object current = bean;

                    for (final PropInfo hop : propChains[i]) {
                        if (current == null) {
                            break;
                        }

                        current = hop.getPropValue(current);
                    }

                    tuple.add(current);
                } else if (getterChains != null && getterChains[i] != null) {
                    // Beans.getPropValue reads a path through a null intermediate bean as the leaf type's default value (0 for
                    // a primitive leaf), which would bind a value the row does not hold; walk the same getters instead.
                    Object current = bean;

                    for (final Method getter : getterChains[i]) {
                        if (current == null) {
                            break;
                        }

                        current = Beans.getPropValue(current, getter);
                    }

                    tuple.add(current);
                } else {
                    // Reports the unknown name ("No property method found ...").
                    tuple.add(Beans.getPropValue(bean, propNames.get(i)));
                }
            }

            return tuple;
        }
    }

    /**
     * Checks that a positional value row has the required width.
     *
     * @param actual the observed row width
     * @param arity the required row width
     * @param truncated {@code true} when {@code actual} is only a lower bound because the row was read from an
     *                  {@link Iterable} that was not consumed past {@code arity + 1} elements
     * @throws IllegalArgumentException if {@code actual} differs from {@code arity}
     */
    private static void checkRowWidth(final int actual, final int arity, final boolean truncated) {
        if (actual != arity) {
            final String actualDescription = truncated ? "at least " + actual : String.valueOf(actual);
            throw new IllegalArgumentException(
                    "Each value row must have exactly " + arity + " element(s) to match the number of property names, but found " + actualDescription);
        }
    }

    /**
     * Returns the property name being checked in this IN or NOT IN condition. For a row-value
     * condition this returns the first property name; prefer {@link #propNames()} in that case.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In inCond = new In("status", Arrays.asList("active", "pending"));
     * String prop = inCond.propName();   // "status"
     * }</pre>
     *
     * @return the (first) property name, or {@code null} for an uninitialized instance
     */
    public String propName() {
        return N.firstOrNullIfEmpty(propNames);
    }

    /**
     * Returns the property names checked in this IN or NOT IN condition. For a single-column condition
     * the returned collection holds exactly one name.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In single = new In("status", Arrays.asList("active", "pending"));
     * Collection<String> p1 = single.propNames();   // ["status"]
     *
     * In multi = new In(Arrays.asList("first_name", "last_name"),
     *                   Arrays.asList(Arrays.asList("John", "Doe"), Arrays.asList("Jane", "Roe")));
     * Collection<String> p2 = multi.propNames();   // ["first_name", "last_name"]
     * }</pre>
     *
     * @return non-null immutable collection of property names
     */
    public ImmutableList<String> propNames() {
        return propNames;
    }

    /**
     * Returns the values used by this IN or NOT IN condition. For a row-value condition each element
     * is itself a tuple (a list of values, one per property name).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In inCond = new In("status", Arrays.asList("active", "pending"));
     * List<?> values = inCond.values();   // ["active", "pending"]
     * }</pre>
     *
     * @return an immutable list of the values (or value tuples), or an empty immutable list for an uninitialized instance;
     *         arrays, {@code Date}s and {@code Calendar}s are copied on every read, including inside tuples.
     *         Other values, including nested conditions, are shared by reference. Their bindings are obtained
     *         separately by {@link #parameters()}.
     */
    public ImmutableList<?> values() { //NOSONAR
        if (values == null) {
            return ImmutableList.empty();
        }

        if (copyValuesOnRead) {
            return ImmutableList.wrap(copyValuesForExposure());
        }

        return values;
    }

    /** Mirrors {@code Binary.copyPropValueForExposure}: fresh copies of snapshot-mutable elements, identity for the rest. */
    private List<Object> copyValuesForExposure() {
        final List<Object> copy = new ArrayList<>(values.size());

        if (rowValueConstructor) {
            for (final Object tuple : values) {
                final List<?> row = (List<?>) tuple;
                List<Object> tupleCopy = null;

                for (int i = 0, size = row.size(); i < size; i++) {
                    final Object value = row.get(i);
                    if (isSnapshotMutableValue(value)) {
                        if (tupleCopy == null) {
                            tupleCopy = new ArrayList<>(row);
                        }
                        tupleCopy.set(i, snapshotMutableValue(value));
                    }
                }

                // One mutable value in a large IN list need not force a copy of every other immutable row.
                copy.add(tupleCopy == null ? row : Collections.unmodifiableList(tupleCopy));
            }
        } else {
            for (final Object value : values) {
                copy.add(snapshotMutableValue(value));
            }
        }

        return copy;
    }

    /**
     * Checks whether this condition was created in row value constructor form, i.e. via
     * {@link #AbstractIn(Collection, Operator, Collection)}, where each value is a tuple matched
     * positionally against the property names and rendered as {@code (p1, p2) IN ((v1a, v1b), ...)}.
     * A scalar condition created via {@link #AbstractIn(String, Operator, Collection)} returns {@code false}.
     *
     * <p>Note that the mode is independent of the number of property names: a single-property row value
     * condition renders as {@code (p1) IN ((v1), (v2))} and carries one-element tuples in
     * {@link #values()}, while a scalar condition renders as {@code p1 IN (v1, v2)} and carries
     * plain values.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In scalar = new In("status", Arrays.asList("active", "pending"));
     * boolean b1 = scalar.usesRowValueConstructor();   // false
     *
     * In rowValue = new In(Arrays.asList("firstName", "lastName"),
     *                      Arrays.asList(Arrays.asList("John", "Doe")));
     * boolean b2 = rowValue.usesRowValueConstructor(); // true
     * }</pre>
     *
     * @return {@code true} if this condition renders in row value constructor form, {@code false} for the scalar form
     */
    // Final so subclasses cannot desynchronize this flag from the internal scalar vs tuple layout of values.
    public final boolean usesRowValueConstructor() {
        return rowValueConstructor;
    }

    /**
     * Returns the parameter values for this condition, flattened in declaration order. For a single-column
     * scalar condition the parameters are the values from {@link #values()}; for a row-value
     * condition they are the row tuples flattened row by row, column within row. Any individual value
     * that is itself a {@link Condition} (a nested sub-condition) has its parameters spliced into the
     * result in place of that value; non-{@code Condition} values are included as-is.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // String values listed in order
     * In in = new In("status", Arrays.asList("active", "pending"));
     * List<Object> p1 = in.parameters();   // ["active", "pending"]
     *
     * // Numeric values
     * In nums = new In("id", Arrays.asList(1, 2, 3));
     * List<Object> p2 = nums.parameters();   // [1, 2, 3]
     * }</pre>
     *
     * <p>Plain scalar values and exact {@link SqlExpression} instances allow the result to be reused.
     * Arrays, dates, calendars, subqueries and expression subclasses require rebuilding the parameter
     * list on every call so that defensive copies and custom parameter providers stay independent.</p>
     *
     * @return an immutable list of parameter values, or an empty immutable list for an uninitialized instance
     *         (e.g. created via the no-arg constructor for deserialization); array, {@code Date} and
     *         {@code Calendar} values in the list are defensive copies (the list is rebuilt on every call in
     *         that case rather than memoized), so mutating one of these defensive copies never affects this condition
     *         or a later call. Other mutable values remain shared by reference
     */
    @Override
    public ImmutableList<Object> parameters() {
        if (rebuildPerCall) {
            return computeParameters();
        }

        ImmutableList<Object> result = cachedParameters;

        if (result == null) {
            result = computeParameters();
            cachedParameters = result;
        }

        return result;
    }

    /**
     * Appends this condition's flattened bound parameters to {@code out}, recursing into nested
     * {@link Condition} elements via {@link #appendParametersOf(Condition, List)}.
     *
     * @param out the list to append to (must not be {@code null})
     */
    @Override
    protected void appendParametersTo(final List<Object> out) {
        if (values == null) {
            return;
        }

        if (!rowValueConstructor && !rebuildPerCall && !hasExpression) {
            out.addAll(values);
            return;
        }

        appendValuesParameters(out);
    }

    /**
     * Builds the parameter list returned by {@link #parameters()}.
     */
    private ImmutableList<Object> computeParameters() {
        if (values == null) {
            return ImmutableList.empty();
        }

        if (!rowValueConstructor && !rebuildPerCall && !hasExpression) {
            return values;
        }

        final List<Object> parameters;

        if (hasExpression) {
            // An expression-only IN list, even a large one, needs no backing array for its parameters.
            parameters = new ArrayList<>();
        } else if (rowValueConstructor) {
            final long total = (long) values.size() * propNames.size();
            parameters = new ArrayList<>(total > Integer.MAX_VALUE - 8 ? values.size() : (int) total);
        } else {
            parameters = new ArrayList<>(values.size());
        }

        appendValuesParameters(parameters);

        return parameters.isEmpty() ? ImmutableList.empty() : ImmutableList.wrap(parameters);
    }

    private void appendValuesParameters(final List<Object> parameters) {
        if (rowValueConstructor) {
            for (final Object tuple : values) {
                for (final Object value : (Collection<?>) tuple) {
                    addParameter(parameters, value);
                }
            }
        } else {
            for (final Object value : values) {
                addParameter(parameters, value);
            }
        }
    }

    private static void addParameter(final List<Object> parameters, final Object value) {
        if (value instanceof Condition) {
            appendParametersOf((Condition) value, parameters);
        } else {
            parameters.add(snapshotMutableValue(value));
        }
    }

    /**
     * Converts this condition to its SQL representation.
     * The format is {@code propName IN (v1, v2, ...)} for {@link In}, or
     * {@code propName NOT IN (v1, v2, ...)} for {@link NotIn}; a row value constructor condition renders
     * as {@code (p1, p2) IN ((v1a, v1b), (v2a, v2b), ...)}. If the operator is {@code null}
     * (only possible for an uninitialized instance), the literal {@code "null"} is rendered
     * in place of the operator.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // String values are single-quoted
     * In in = new In("status", Arrays.asList("active", "pending"));
     * String s1 = in.toSql(NamingPolicy.NO_CHANGE);   // "status IN ('active', 'pending')"
     *
     * // NotIn uses the NOT IN operator
     * NotIn notIn = new NotIn("status", Arrays.asList("active", "pending"));
     * String s2 = notIn.toSql(NamingPolicy.NO_CHANGE);   // "status NOT IN ('active', 'pending')"
     *
     * // Numeric values are unquoted; a null naming policy uses NO_CHANGE
     * In nums = new In("id", Arrays.asList(1, 2, 3));
     * String s3 = nums.toSql(null);   // "id IN (1, 2, 3)"
     * }</pre>
     *
     * @param namingPolicy the naming policy to apply to the property name(s) (an expression property name is converted as
     *                     {@link QueryUtil#convertPropName(String, NamingPolicy)} describes);
     *                     if {@code null}, {@link com.landawn.abacus.util.NamingPolicy#NO_CHANGE} is used
     * @return the SQL representation, e.g., {@code "status IN ('active', 'pending')"} or, for a
     *         multi-column condition, {@code "(first_name, last_name) IN (('John', 'Doe'), ('Jane', 'Roe'))"}
     * @throws IllegalArgumentException if a scalar or row value is a {@code NaN} or infinite {@link Float}/{@link Double},
     *                                  or a {@link Number} whose text is not a valid numeric literal, or if a
     *                                  {@link SubQuery} value cannot be rendered, as documented for
     *                                  {@link SubQuery#toSql(NamingPolicy)}
     * @throws UnsupportedOperationException if a structured subquery inspects bean metadata that uses
     *         the {@code long} date format for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if a custom condition renderer or a value's string conversion throws an unchecked exception
     */
    @Override
    public String toSql(final NamingPolicy namingPolicy) {
        final NamingPolicy effectiveNamingPolicy = namingPolicy == null ? NamingPolicy.NO_CHANGE : namingPolicy;
        final Operator op = operator();
        final String opStr = op == null ? Strings.NULL : op.toString();

        final int size = values == null ? 0 : values.size();
        final long elementCount = rowValueConstructor ? (long) size * propNames.size() : size;
        final long estimatedCapacity = 16L + (elementCount << 3);
        final int initialCapacity = estimatedCapacity > Integer.MAX_VALUE - 8 ? 16 : (int) estimatedCapacity;
        final StringBuilder sb = new StringBuilder(initialCapacity);

        if (rowValueConstructor) {
            sb.append(SK._PARENTHESIS_L);
            int p = 0;
            for (final String propName : propNames) {
                if (p++ > 0) {
                    sb.append(SK.COMMA_SPACE);
                }
                sb.append(QueryUtil.terminateLineComment(String.valueOf(QueryUtil.convertPropName(propName, effectiveNamingPolicy))));
            }
            sb.append(SK._PARENTHESIS_R).append(SK._SPACE).append(opStr).append(SK.SPACE_PARENTHESIS_L);

            if (values != null) {
                for (int i = 0; i < size; i++) {
                    if (i > 0) {
                        sb.append(SK.COMMA_SPACE);
                    }
                    sb.append(SK._PARENTHESIS_L);
                    int c = 0;
                    for (final Object value : (Collection<?>) values.get(i)) {
                        if (c++ > 0) {
                            sb.append(SK.COMMA_SPACE);
                        }
                        sb.append(formatParameter(value, effectiveNamingPolicy));
                    }
                    sb.append(SK._PARENTHESIS_R);
                }
            }

            sb.append(SK._PARENTHESIS_R);
            return sb.toString();
        }

        sb.append(QueryUtil.terminateLineComment(String.valueOf(QueryUtil.convertPropName(N.firstOrNullIfEmpty(propNames), effectiveNamingPolicy))))
                .append(SK._SPACE)
                .append(opStr)
                .append(SK.SPACE_PARENTHESIS_L);

        if (values != null) {
            for (int i = 0; i < size; i++) {
                if (i > 0) {
                    sb.append(SK.COMMA_SPACE);
                }
                sb.append(formatParameter(values.get(i), effectiveNamingPolicy));
            }
        }

        sb.append(SK._PARENTHESIS_R);
        return sb.toString();
    }

    /**
     * Generates the hash code for this condition.
     * Array, {@code Date} and {@code Calendar} elements are snapshotted at construction, so their contribution
     * is stable; other application-defined elements are retained by reference, so the hash is recomputed on
     * every call rather than memoized, and a mutable element of that kind cannot leave this condition with a
     * stale hash that disagrees with an equal, newly constructed condition. Array elements hash by content.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Same property/operator/values -> equal hash codes
     * In a = new In("status", Arrays.asList("active", "pending"));
     * In b = new In("status", Arrays.asList("active", "pending"));
     * boolean same = a.hashCode() == b.hashCode();   // true
     * }</pre>
     *
     * @return the hash code based on property name(s), operator, row-value mode, and values
     */
    @Override
    public int hashCode() {
        final Operator op = operator();
        int h = 17;
        h = (h * 31) + N.hashCode(propNames);
        h = (h * 31) + ((op == null) ? 0 : op.hashCode());
        h = (h * 31) + (rowValueConstructor ? 1231 : 1237);
        // Traverse only the membership list and optional row tuples. Collections stored in scalar
        // positions retain their own contract, including order-independent Set equality and hashing.
        h = (h * 31) + ConditionValues.hash(values, rowValueConstructor ? 2 : 1);

        return h == 0 ? 1 : h;
    }

    /**
     * Checks if this condition is equal to another object.
     * Two conditions are equal if they have the exact same runtime class, property name(s),
     * operator, row-value mode, and values list.
     *
     * <p>Membership values are compared deeply: array elements use content equality (the same
     * contract as a scalar array RHS on {@link Binary}), and nested collections (row-value tuples)
     * are walked element-wise. Collections used as individual scalar values retain their own
     * equality contract, so a set value is independent of iteration order and differs from a list.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * In a = new In("status", Arrays.asList("active", "pending"));
     * In b = new In("status", Arrays.asList("active", "pending"));
     * boolean eq = a.equals(b);   // true
     *
     * // Different values -> not equal
     * boolean neValues = a.equals(new In("status", Arrays.asList("active")));   // false
     *
     * // Different operator (IN vs NOT IN) -> not equal
     * boolean neOp = a.equals(new NotIn("status", Arrays.asList("active", "pending")));   // false
     *
     * // Non-AbstractIn object -> not equal
     * boolean neType = a.equals("status");   // false
     * }</pre>
     *
     * @param obj the object to compare with
     * @return {@code true} if the objects are equal, {@code false} otherwise
     */
    @Override
    public boolean equals(final Object obj) {
        if (this == obj) {
            return true;
        }

        if (obj == null || getClass() != obj.getClass()) {
            return false;
        }

        final AbstractIn other = (AbstractIn) obj;
        return rowValueConstructor == other.rowValueConstructor && N.equals(propNames, other.propNames) && N.equals(operator(), other.operator())
                && ConditionValues.same(values, other.values, rowValueConstructor ? 2 : 1);
    }
}
