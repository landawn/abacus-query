/*
 * Copyright (C) 2022 HaiYang Li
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
package com.landawn.abacus.query;

import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.ImmutableSortedSet;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.Strings;

/**
 * Immutable selection specification for SQL queries, particularly useful for complex multi-table selections.
 * This class encapsulates information about which entity fields to select, table aliases, and property filtering.
 * A non-empty inclusion list defines the projection directly. Exclusions apply only when the
 * inclusion list is {@code null} or empty and the projection is derived from the entity class.
 *
 * <p>The {@code Selection} class is designed to work with {@link SqlBuilder} to generate SELECT clauses with support for:</p>
 * <ul>
 *   <li>Entity class mapping</li>
 *   <li>Table aliasing</li>
 *   <li>Class aliasing for result mapping</li>
 *   <li>Selective property inclusion</li>
 *   <li>Sub-entity property handling</li>
 *   <li>Property exclusion</li>
 * </ul>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * // Simple selection
 * Selection userSelection = Selection.builder(User.class)
 *     .includedPropNames(Arrays.asList("id", "name", "email"))
 *     .build();
 *
 * // Selection with aliases
 * Selection orderSelection = Selection.builder(Order.class)
 *     .tableAlias("o")
 *     .classAlias("order")
 *     .includeSubEntityProperties(true)
 *     .excludedPropNames(Set.of("internalNotes"))
 *     .build();
 *
 * // Multi-table selection: build one Selection per table and collect them into a List
 * List<Selection> selections = List.of(
 *     Selection.builder(User.class).tableAlias("u").classAlias("user")
 *         .includedPropNames(Arrays.asList("id", "name")).build(),
 *     Selection.builder(Order.class).tableAlias("o").classAlias("order").build());
 * // ... then pass to PSC.select(selections) / selectFrom(selections)
 * }</pre>
 *
 * <p>The entity class is required when the builder is created, so every built instance is complete.
 * Property collections are defensively copied during construction and exposed as immutable collections.
 * Instances can be shared between threads. A custom comparator on a sorted exclusion set is retained
 * by reference and must provide stable, thread-safe comparisons.</p>
 *
 * @see Dsl#select(java.util.List)
 * @see Dsl#selectFrom(java.util.List)
 * @see SqlBuilder
 */
public final class Selection {

    /** The entity class to select; never {@code null}. */
    private final Class<?> entityClass;
    /** The table alias, or {@code null} if none was specified. */
    private final String tableAlias;
    /** The result class alias, or {@code null} if none was specified. */
    private final String classAlias;
    /** The non-empty property names to include, or {@code null} to derive the projection from the entity class. */
    private final ImmutableList<String> includedPropNames;
    /** Whether properties from sub-entities are included. */
    private final boolean includeSubEntityProperties;
    /** The non-empty property names to exclude, or {@code null} for no exclusions. */
    private final ImmutableSet<String> excludedPropNames;
    /** The derived projection when exclusions require filtering the class-wide property list. */
    private volatile ImmutableList<String> filteredPropNames;

    /**
     * Creates an immutable {@code Selection} from the given builder,
     * defensively copying its property collections.
     *
     * @param builder the builder holding the selection settings
     */
    private Selection(final SelectionBuilder builder) {
        entityClass = builder.entityClass;
        // An empty string means no alias, just like null; normalize "" to null so equal selections compare equal.
        // Non-empty blank strings (e.g. " ") are intentionally preserved so Dsl validation rejects them at render time.
        tableAlias = Strings.isEmpty(builder.tableAlias) ? null : builder.tableAlias;
        classAlias = Strings.isEmpty(builder.classAlias) ? null : builder.classAlias;
        includeSubEntityProperties = builder.includeSubEntityProperties;

        // Alias resolution uses toBuilder(). Only reuse our own snapshots by identity. An arbitrary
        // ImmutableList or ImmutableSet supplied by a caller may wrap a mutable backing collection.
        final Selection source = builder.source;
        if (source != null && builder.includedPropNames == source.includedPropNames) {
            includedPropNames = source.includedPropNames;
        } else {
            // A live collection can report size zero even when its snapshot contains columns.
            final String[] included = QueryUtil.snapshotStrings(builder.includedPropNames, cs.includedPropNames);
            includedPropNames = included == null || included.length == 0 ? null : ImmutableList.wrap(Arrays.asList(included));
        }

        if (source != null && builder.excludedPropNames == source.excludedPropNames) {
            excludedPropNames = source.excludedPropNames;
            if (includedPropNames == null && includeSubEntityProperties == source.includeSubEntityProperties) {
                filteredPropNames = source.filteredPropNames;
            }
        } else {
            excludedPropNames = snapshotExcludedPropNames(builder.excludedPropNames);
        }
    }

    private static ImmutableSet<String> snapshotExcludedPropNames(final Set<String> names) {
        if (names == null) {
            return null;
        }

        // SortedSet bulk copies can trust a stale size. Inspect just one iterator and
        // retain the comparator used for property matching.
        final Iterator<?> elements = names.iterator();
        if (!elements.hasNext()) {
            return null;
        }

        final String first = checkedExcludedName(elements.next());
        if (names instanceof final SortedSet<String> sorted) {
            final TreeSet<String> sortedCopy = new TreeSet<>(sorted.comparator());
            try {
                sortedCopy.add(first);
                while (elements.hasNext()) {
                    sortedCopy.add(checkedExcludedName(elements.next()));
                }
            } catch (final NullPointerException | ClassCastException e) {
                throw new IllegalArgumentException("Elements in excludedPropNames must be compatible with the SortedSet comparator", e);
            }
            return ImmutableSortedSet.wrap(sortedCopy);
        }

        if (!elements.hasNext()) {
            return ImmutableSet.wrap(Collections.singleton(first));
        }

        final Set<String> copy = new LinkedHashSet<>();
        copy.add(first);
        while (elements.hasNext()) {
            copy.add(checkedExcludedName(elements.next()));
        }

        return ImmutableSet.wrap(copy);
    }

    private static String checkedExcludedName(final Object name) {
        N.checkArgument(name == null || name instanceof String, "Elements in excludedPropNames must be strings");
        return (String) name;
    }

    /**
     * Returns the entity class to select.
     *
     * @return the entity class, never {@code null}
     */
    public Class<?> entityClass() {
        return entityClass;
    }

    /**
     * Returns the table alias declaration as supplied to the builder. For {@code "AS a"},
     * a generated FROM clause includes {@code AS a} and column references use {@code a.}.
     *
     * <p>When no alias is specified and {@code Dsl.selectFrom(List)} / {@code Dsl.selectFrom(Selection)} list a
     * sub-entity table for this selection, the entity's {@code @Table} alias (if any) is used instead, so the
     * parent columns stay qualified next to the sub-entity columns.</p>
     *
     * <p><b>Usage Example</b></p>
     * <pre>{@code
     * Selection account = Selection.builder(Account.class).tableAlias("AS a").build();
     * account.tableAlias();   // "AS a"
     * }</pre>
     *
     * @return the table alias, or {@code null} if none (or an empty string) was specified
     */
    public String tableAlias() {
        return tableAlias;
    }

    /**
     * Returns the result class alias.
     *
     * @return the class alias, or {@code null} if none (or an empty string) was specified
     */
    public String classAlias() {
        return classAlias;
    }

    /**
     * Returns the property names to include in this selection.
     * When present, they take precedence over {@link #excludedPropNames()}.
     *
     * @return the immutable, non-empty list of included property names, or {@code null} (also for an empty collection
     *         supplied to the builder) if the projection is derived from the entity class
     */
    public ImmutableList<String> includedPropNames() {
        return includedPropNames;
    }

    /** Resolves the same projection for SELECT rendering, INSERT targets and sub-entity table discovery. */
    Collection<String> selectedPropNames() {
        if (includedPropNames != null) {
            return includedPropNames;
        }
        if (excludedPropNames == null) {
            return QueryUtil.selectPropNames(entityClass, includeSubEntityProperties, null);
        }

        // Validation, table discovery and rendering all consult this immutable descriptor. Avoid
        // rebuilding the same filtered list for each pass. Concurrent first callers may compute it twice.
        ImmutableList<String> names = filteredPropNames;
        if (names == null) {
            names = QueryUtil.selectPropNames(entityClass, includeSubEntityProperties, excludedPropNames);
            filteredPropNames = names;
        }
        return names;
    }

    /**
     * Returns whether properties from sub-entities are included.
     *
     * @return {@code true} if sub-entity properties are included
     */
    public boolean includesSubEntityProperties() {
        return includeSubEntityProperties;
    }

    /**
     * Returns the property names to exclude from this selection.
     *
     * @return the immutable, non-empty excluded property names (a {@link SortedSet} supplied to the builder keeps its
     *         comparator), or {@code null} (also for an empty set supplied to the builder) if no properties are excluded
     */
    public ImmutableSet<String> excludedPropNames() {
        return excludedPropNames;
    }

    /**
     * Creates a builder with the required entity class.
     *
     * <p><b>Usage example</b></p>
     * <pre>{@code
     * var account = Selection.builder(Account.class).tableAlias("a").classAlias("acc")
     *         .includedPropNames(List.of("id")).build();
     * Dsl.PSC.selectFrom(account).build().query(); // SELECT a.id AS "acc.id" FROM account a
     * }</pre>
     *
     * @param entityClass the entity class to select; must not be {@code null}
     * @return a new selection builder
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}
     */
    public static SelectionBuilder builder(final Class<?> entityClass) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        return new SelectionBuilder(entityClass, null);
    }

    /**
     * Creates a builder initialized with every attribute of this selection, so a copy that differs in a few
     * attributes can be built without restating the others. Changes to the builder do not affect this selection.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Selection account = Selection.builder(Account.class).classAlias("acc").includedPropNames(List.of("id", "name")).build();
     * Selection aliased = account.toBuilder().tableAlias("a").build();
     * // same entity class, class alias and included properties as account, with table alias "a"
     * }</pre>
     *
     * @return a new builder holding this selection's attributes
     */
    public SelectionBuilder toBuilder() {
        return new SelectionBuilder(entityClass, this).tableAlias(tableAlias)
                .classAlias(classAlias)
                .includedPropNames(includedPropNames)
                .includeSubEntityProperties(includeSubEntityProperties)
                .excludedPropNames(excludedPropNames);
    }

    /**
     * Returns the hash code of this selection.
     * The hash code is computed from all selection attributes: the entity class, table alias,
     * class alias, included property names, the sub-entity-properties flag, and excluded
     * property names.
     *
     * @return a hash code consistent with {@link #equals(Object)}
     */
    @Override
    public int hashCode() {
        int result = Objects.hashCode(entityClass);
        result = 31 * result + Objects.hashCode(tableAlias);
        result = 31 * result + Objects.hashCode(classAlias);
        result = 31 * result + Objects.hashCode(includedPropNames);
        result = 31 * result + Boolean.hashCode(includeSubEntityProperties);
        result = 31 * result + Objects.hashCode(excludedPropNames);
        return result;
    }

    /**
     * Compares this selection with another object for equality.
     * Two selections are equal only when every attribute is equal: the entity class, table alias,
     * class alias, included property names (compared in list order, including duplicates), the
     * sub-entity-properties flag, and excluded property names. An empty table or class alias string ({@code ""})
     * and an empty included or excluded collection supplied to the builder are stored as {@code null}, so they equal
     * unset ones. Excluded names kept in a sorted set with a comparator (such as a case-insensitive
     * {@code TreeSet}) equal only names kept with an equal comparator, in the same order.
     *
     * @param obj the object to compare with
     * @return {@code true} if {@code obj} is a {@code Selection} with equal attributes, {@code false} otherwise
     */
    @Override
    public boolean equals(final Object obj) {
        if (obj == this) {
            return true;
        }

        if (!(obj instanceof final Selection other)) {
            return false;
        }

        return includeSubEntityProperties == other.includeSubEntityProperties && Objects.equals(entityClass, other.entityClass)
                && Objects.equals(tableAlias, other.tableAlias) && Objects.equals(classAlias, other.classAlias)
                && Objects.equals(includedPropNames, other.includedPropNames) && excludedPropNamesEqual(excludedPropNames, other.excludedPropNames);
    }

    /**
     * Compares excluded-name sets symmetrically. A sorted set with a comparator matches names by that comparator, which can
     * disagree with {@code String.equals} ({@link String#CASE_INSENSITIVE_ORDER}), so {@code Set.equals} between it and a
     * hash set could depend on the direction. Such a set equals only another one with an equal comparator and the same
     * names in the same order; equal sets therefore hold the same names, which keeps {@link #hashCode()} consistent.
     */
    private static boolean excludedPropNamesEqual(final Set<String> a, final Set<String> b) {
        if (a == b) {
            return true;
        }

        if (a == null || b == null) {
            return false;
        }

        final Comparator<?> comparatorA = a instanceof final SortedSet<String> sortedA ? sortedA.comparator() : null;
        final Comparator<?> comparatorB = b instanceof final SortedSet<String> sortedB ? sortedB.comparator() : null;

        if (comparatorA == null && comparatorB == null) {
            return a.equals(b);
        }

        if (!Objects.equals(comparatorA, comparatorB) || a.size() != b.size()) {
            return false;
        }

        final Iterator<String> iterA = a.iterator();
        final Iterator<String> iterB = b.iterator();

        while (iterA.hasNext()) {
            if (!Objects.equals(iterA.next(), iterB.next())) {
                return false;
            }
        }

        return true;
    }

    /**
     * Returns a string representation of this selection listing all its attributes.
     *
     * @return a string of the form {@code "Selection(entityClass=..., tableAlias=..., classAlias=..., ...)"}
     */
    @Override
    public String toString() {
        return "Selection(entityClass=" + entityClass + ", tableAlias=" + tableAlias + ", classAlias=" + classAlias + ", includedPropNames=" + includedPropNames
                + ", includeSubEntityProperties=" + includeSubEntityProperties + ", excludedPropNames=" + excludedPropNames + ')';
    }

    /**
     * Builder for immutable {@link Selection} instances.
     */
    public static final class SelectionBuilder {
        /** Source of owned snapshots when this builder was created by {@link Selection#toBuilder()}. */
        private final Selection source;
        /** The entity class to select; never {@code null}. */
        private final Class<?> entityClass;
        /** The table alias, or {@code null} if none was specified. */
        private String tableAlias;
        /** The result class alias, or {@code null} if none was specified. */
        private String classAlias;
        /** The property names to include, or {@code null} to derive the projection from the entity class. */
        private Collection<String> includedPropNames;
        /** Whether properties from sub-entities are included. */
        private boolean includeSubEntityProperties;
        /** The property names to exclude, or {@code null} for no exclusions. */
        private Set<String> excludedPropNames;

        /**
         * Creates a builder for the given entity class.
         *
         * @param entityClass the entity class to select
         * @param source the original selection for a copy, otherwise {@code null}
         */
        private SelectionBuilder(final Class<?> entityClass, final Selection source) {
            this.entityClass = entityClass;
            this.source = source;
        }

        /**
         * Sets the table alias, optionally starting with the keyword {@code AS}. For example, both
         * {@code "a"} and {@code "AS a"} qualify a column as {@code a.id}. A {@code null} or empty
         * string means no alias. A non-empty alias is validated when the selection is rendered and
         * must name one identifier after a single optional {@code AS}. Additional identifiers, column
         * lists and table references cannot be used as column qualifiers. As with
         * {@link Dsl#selectFrom(Class, String)}, a delimited identifier such as {@code "\"Acct\""} qualifies the
         * columns with its delimiters. SQL Server, SQLite and the default dialect accept {@code AS [acct]}.
         * SQLite closes a bracketed identifier at the first {@code ]}. On ClickHouse and the default dialect,
         * write {@code AS FINAL} if the alias is {@code FINAL}, since the bare keyword is a table modifier.
         * Blank aliases, unquoted reserved keywords, single-quoted text, embedded line breaks and SQL comment
         * tokens are rejected. CR, LF and NEL are rejected even in padding.
         *
         * <p><b>Usage Example</b></p>
         * <pre>{@code
         * Selection account = Selection.builder(Account.class).tableAlias("AS a").includedPropNames(List.of("id")).build();
         * Dsl.PSC.selectFrom(account).build().query();   // SELECT a.id AS "id" FROM account AS a
         * }</pre>
         *
         * @param tableAlias the table alias
         * @return this builder
         */
        public SelectionBuilder tableAlias(final String tableAlias) {
            this.tableAlias = tableAlias;
            return this;
        }

        /**
         * Sets the result class alias. {@code null} or an empty string means no alias; a non-empty alias is
         * validated at render time. Outer space and control padding is stripped before prefixing
         * each column alias (e.g. {@code "acc.id"}). Blank or quoted names, SQL comment tokens
         * and embedded line breaks are rejected. CR, LF and NEL are rejected even in padding.
         *
         * @param classAlias the class alias
         * @return this builder
         */
        public SelectionBuilder classAlias(final String classAlias) {
            this.classAlias = classAlias;
            return this;
        }

        /**
         * Sets the property names to include. Passing {@code null} or an empty collection derives the
         * projection from the entity class and applies exclusions; a non-empty collection defines the
         * projection directly and takes precedence over exclusions.
         *
         * <p>When {@link Dsl#selectFrom(Selection)} renders a mapped sub-entity path inside an expression,
         * it also lists the sub-entity table in {@code FROM}. Supply the relationship predicate explicitly
         * to avoid a Cartesian product. Quoted text and unmapped qualified names do not select a property.</p>
         *
         * <p>For {@code INSERT ... SELECT}, each selection supplies its own column mapping when the
         * target is a table name. An explicit target class supplies the destination mapping instead.
         * Select scalar columns for this operation. A sub-entity expansion has no single destination column.</p>
         *
         * <p><b>Usage Examples:</b></p>
         * <pre>{@code
         * Selection selection = Selection.builder(Account.class).tableAlias("a")
         *     .includedPropNames(List.of("MAX(a.devices.name) AS latest")).build();   // selects the aggregate as latest
         * // If Account.devices maps to device, the projection uses MAX(device.name).
         * String sql = Dsl.PSC.selectFrom(selection).where("device.account_id = a.id").build().query();
         * }</pre>
         *
         * @param includedPropNames the included property names
         * @return this builder
         */
        public SelectionBuilder includedPropNames(final Collection<String> includedPropNames) {
            this.includedPropNames = includedPropNames;
            return this;
        }

        /**
         * Includes sub-entity properties when deriving the projection from the entity class.
         * A nonempty {@link #includedPropNames(Collection) explicit projection} takes precedence.
         * Supply the join predicates for any additional tables in the resulting FROM clause.
         *
         * @param includeSubEntityProperties the inclusion flag
         * @return this builder
         */
        public SelectionBuilder includeSubEntityProperties(final boolean includeSubEntityProperties) {
            this.includeSubEntityProperties = includeSubEntityProperties;
            return this;
        }

        /**
         * Sets the property names to exclude. Passing {@code null} or an empty set means no exclusions. The built selection's copy of
         * a {@link SortedSet} keeps its comparator, so, for example, a {@code TreeSet} ordered by
         * {@link String#CASE_INSENSITIVE_ORDER} excludes properties exactly as it does when passed directly to
         * {@code select(Class, Set)}. With {@link #includeSubEntityProperties(boolean) includeSubEntityProperties(true)},
         * the comparator also applies to each complete ancestor path. For example, excluding {@code "DEVICES"} with a
         * case-insensitive sorted set suppresses both {@code devices.id} and {@code devices.name}. Ordinary sets
         * match the exact spelling of each property or ancestor path.
         *
         * <p><b>Usage Example</b></p>
         * <pre>{@code
         * Set<String> excluded = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
         * excluded.add("FIRSTNAME");   // matches firstName under the set's comparator
         * Selection fields = Selection.builder(Account.class).excludedPropNames(excluded).build();
         * fields.excludedPropNames().contains("firstName");   // true
         * }</pre>
         *
         * @param excludedPropNames the excluded property names
         * @return this builder
         */
        public SelectionBuilder excludedPropNames(final Set<String> excludedPropNames) {
            this.excludedPropNames = excludedPropNames;
            return this;
        }

        /**
         * Builds an immutable selection, defensively copying its property collections, including
         * immutable wrappers over mutable backing collections. Later changes to the builder or the
         * supplied collections do not affect the built selection.
         *
         * @return the new selection
         * @throws IllegalArgumentException if either collection contains a non-null element other than a {@link String},
         *         or if a {@link SortedSet} of excluded property names yields an element incompatible with its comparator
         */
        public Selection build() {
            return new Selection(this);
        }
    }
}
