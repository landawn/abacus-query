/*
 * Copyright (C) 2021 HaiYang Li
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

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.IntUnaryOperator;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.annotation.Immutable;
import com.landawn.abacus.annotation.Internal;
import com.landawn.abacus.annotation.NonColumn;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.ImmutableMap;
import com.landawn.abacus.util.ImmutableSet;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.NamingPolicy;
import com.landawn.abacus.util.SK;
import com.landawn.abacus.util.Strings;

/**
 * Utility class for handling database query operations, entity-column mappings, and SQL generation helpers.
 * This class provides methods to map between entity properties and database columns, handle insert/update/select
 * operations, and manage ID field names for entities.
 *
 * <p>The class maintains internal caches for performance optimization when dealing with entity-to-column mappings
 * and supports various naming policies for column name conversion.</p>
 *
 * @see SqlBuilder
 * @see NamingPolicy
 */
public final class QueryUtil {

    /**
     * Describes the database column associated with a property or column lookup key.
     *
     * @param columnName the mapped database column name
     * @param isUnqualified {@code true} if the mapped column name is a single unqualified identifier, and may
     *                      therefore still receive a table alias or sub-entity qualifier
     */
    public record ColumnInfo(String columnName, boolean isUnqualified) {
    }

    /**
     * Regular expression pattern for validating simple column names.
     * To match, a column name must be non-empty and consist solely of ASCII letters, ASCII digits, underscores, or hyphens.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * boolean isValid = SIMPLE_COLUMN_NAME_PATTERN.matcher("column_name").matches();
     * }</pre>
     *
     */
    public static final Pattern SIMPLE_COLUMN_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]+$");

    /**
     * Prevents instantiation; this is a static utility class.
     */
    private QueryUtil() {
        // utility class — no instances
    }

    // Keep the pool independent of thread lifetime, including for virtual threads. A second slot
    // covers the common nested-builder case. Collisions can only cost a cache miss: a borrower
    // atomically removes the buffer before using it, and a return never waits for a free slot.
    private static final AtomicReferenceArray<StringBuilder> SQL_BUFFERS = new AtomicReferenceArray<>(128);
    static final int MAX_SQL_BUFFER_CAPACITY = 16 * 1024;

    private static int sqlBufferSlot() {
        return ((int) Thread.currentThread().threadId() & (SQL_BUFFERS.length() / 2 - 1)) * 2;
    }

    static StringBuilder borrowSqlBuffer() {
        final int slot = sqlBufferSlot();
        StringBuilder buffer = SQL_BUFFERS.getAndSet(slot, null);
        if (buffer == null) {
            buffer = SQL_BUFFERS.getAndSet(slot + 1, null);
        }
        // A builder grows by 2 * capacity + 2. Starting two characters below a power of two
        // keeps the 16,382-character growth step inside the pool's retention bound.
        return buffer == null ? new StringBuilder(256 - 2) : buffer;
    }

    static void recycleSqlBuffer(final StringBuilder buffer) {
        if (buffer == null) {
            return;
        }

        final StringBuilder reusable;
        if (buffer.capacity() > MAX_SQL_BUFFER_CAPACITY) {
            // A bulk append can skip a growth step. Keep a bounded buffer for the next
            // similar query only if the completed text itself fits the pool.
            if (buffer.length() <= MAX_SQL_BUFFER_CAPACITY / 2 || buffer.length() > MAX_SQL_BUFFER_CAPACITY) {
                return;
            }
            reusable = new StringBuilder(MAX_SQL_BUFFER_CAPACITY);
        } else {
            buffer.setLength(0);
            reusable = buffer;
        }
        final int slot = sqlBufferSlot();
        if (!SQL_BUFFERS.compareAndSet(slot, null, reusable)) {
            SQL_BUFFERS.set(slot + 1, reusable);
        }
    }

    /**
     * Returns the immutable set of tokens excluded from SQL identifier conversion. Includes the
     * public strings in {@link SK} and their upper-case forms, plus dialect-specific keywords.
     * A lower-case identifier such as {@code current_user} can still name a real column.
     * Renderers also recognize {@link #isSqlLiteralKeyword(String) literal keywords} in any case.
     *
     * <p><b>Usage Examples</b></p>
     * <pre>{@code
     * QueryUtil.sqlKeywords().contains("CURRENT_USER");   // true
     * QueryUtil.sqlKeywords().contains("current_user");   // false
     * }</pre>
     *
     * @return case-sensitive SQL tokens shared by the expression and query renderers
     */
    @Internal
    public static Set<String> sqlKeywords() {
        return Keywords.TOKENS;
    }

    /**
     * Tests for a null or truth-value literal or the {@code DEFAULT} assignment keyword. Converting
     * a mixed-case spelling such as {@code DeFaUlT} to snake case would turn it into an identifier.
     *
     * <p><b>Usage Examples</b></p>
     * <pre>{@code
     * QueryUtil.isSqlLiteralKeyword("TrUe");        // true
     * QueryUtil.isSqlLiteralKeyword("trueValue");   // false
     * }</pre>
     *
     * @param token a single unquoted token, possibly {@code null}
     * @return whether the token spells {@code NULL}, {@code TRUE}, {@code FALSE}, {@code UNKNOWN} or {@code DEFAULT}, ignoring ASCII case
     */
    @Internal
    public static boolean isSqlLiteralKeyword(final String token) {
        // Java also folds the long s to S and the Kelvin sign to K. Those can be parts of column
        // names, so only exempt ASCII spellings from identifier conversion.
        return token != null && switch (token.length()) {
            case 4 -> equalsAsciiIgnoreCase(token, "NULL") || equalsAsciiIgnoreCase(token, "TRUE");
            case 5 -> equalsAsciiIgnoreCase(token, "FALSE");
            case 7 -> equalsAsciiIgnoreCase(token, "UNKNOWN") || equalsAsciiIgnoreCase(token, "DEFAULT");
            default -> false;
        };
    }

    /** Whether a single bare token, such as {@code CURRENT_TIMESTAMP}, denotes a computed value. */
    static boolean isSqlValueExpression(final String token) {
        return Keywords.VALUE_EXPRESSIONS.contains(token) || isSqlLiteralKeyword(token);
    }

    // Lazy initialization keeps the reflective scan off the metadata and placeholder-only paths.
    private static final class Keywords {
        private static final Set<String> COMPOUND_INTERVAL_UNITS = Set.of("DAY_HOUR", "DAY_MINUTE", "DAY_SECOND", "DAY_MICROSECOND", "HOUR_MINUTE",
                "HOUR_SECOND", "HOUR_MICROSECOND", "MINUTE_SECOND", "MINUTE_MICROSECOND", "SECOND_MICROSECOND", "YEAR_MONTH");

        private static final Set<String> VALUE_EXPRESSIONS = Set.of("NULL", "TRUE", "FALSE", "UNKNOWN", "DEFAULT", "CURRENT_CATALOG", "CURRENT_DATE",
                "CURRENT_PATH", "CURRENT_ROLE", "CURRENT_SCHEMA", "CURRENT_TIME", "CURRENT_TIMESTAMP", "CURRENT_USER", "LOCALTIME", "LOCALTIMESTAMP",
                "SESSION_USER", "SYSTEM_USER", "UTC_DATE", "UTC_TIME", "UTC_TIMESTAMP", "BINARY_FLOAT_NAN", "BINARY_FLOAT_INFINITY", "BINARY_DOUBLE_NAN",
                "BINARY_DOUBLE_INFINITY");

        private static final Set<String> TOKENS = load();

        private static Set<String> load() {
            final Set<String> tokens = N.newHashSet(256);
            for (final Field field : SK.class.getDeclaredFields()) {
                final int modifiers = field.getModifiers();
                if (field.getType() != String.class || !Modifier.isPublic(modifiers) || !Modifier.isStatic(modifiers) || !Modifier.isFinal(modifiers)) {
                    continue;
                }

                try {
                    for (final String part : Strings.split((String) field.get(null), ' ', true)) {
                        tokens.add(part);
                        tokens.add(part.toUpperCase(Locale.ROOT));
                    }
                } catch (final IllegalAccessException e) {
                    throw new ExceptionInInitializerError(e);
                }
            }

            // A naming policy would otherwise change the underscores in e.g. DAY_HOUR or CURRENT_USER.
            tokens.addAll(VALUE_EXPRESSIONS);
            tokens.addAll(COMPOUND_INTERVAL_UNITS);
            tokens.addAll(List.of("NAN", "INFINITE", "BINARY_DOUBLE", "BINARY_FLOAT", "TIMEZONE_HOUR", "TIMEZONE_MINUTE", "TIMEZONE_REGION", "TIMEZONE_ABBR",
                    "CONNECT_BY_ROOT", "CONNECT_BY_ISLEAF", "CONNECT_BY_ISCYCLE"));
            return ImmutableSet.wrap(tokens);
        }
    }

    /**
     * A live entry view can shrink between size() and iteration. Bound the initial allocation
     * (including twice this many slots for key/value pairs), then grow with the entries observed.
     */
    static int mapSnapshotSizeHint(final Set<?> entries) {
        // Size is only a hint. Even a broken view reporting a negative size may yield entries.
        return Math.clamp(entries.size(), 0, 4096);
    }

    /**
     * Snapshots a map in encounter order using value equality. Identity maps and maps with custom comparators
     * can expose distinct keys with the same spelling. Silently retaining only the last value loses a binding.
     */
    static <V> Map<String, V> copyDistinctKeys(final Map<?, ? extends V> source, final String argName) {
        return copyDistinctKeys(source, argName, null);
    }

    static <V> Map<String, V> copyDistinctKeys(final Map<?, ? extends V> source, final String argName, final String invalidKeyPrefix) {
        return copyDistinctKeys(source, argName, invalidKeyPrefix, false);
    }

    // Compact snapshots may use immutable empty and singleton maps. Other callers need a mutable copy.
    static <V> Map<String, V> copyDistinctKeys(final Map<?, ? extends V> source, final String argName, final String invalidKeyPrefix, final boolean compact) {
        // AbstractMap.size() can acquire a different entry view from the one being copied.
        final Set<? extends Map.Entry<?, ? extends V>> entries = source.entrySet();
        final int hint = mapSnapshotSizeHint(entries);
        final Iterator<? extends Map.Entry<?, ? extends V>> iterator = entries.iterator();
        Map<String, V> copy = compact ? null : LinkedHashMap.newLinkedHashMap(hint);

        while (iterator.hasNext()) {
            final Map.Entry<?, ? extends V> entry = iterator.next();
            if (entry == null) {
                throw new IllegalArgumentException(argName + " contains a null entry");
            }
            final Object rawKey = entry.getKey();

            if (!(rawKey instanceof final String key)) {
                final String message = invalidKeyPrefix == null ? argName + " keys must be non-blank strings, but found: " : invalidKeyPrefix;
                throw new IllegalArgumentException(message + rawKey);
            }

            final V value = entry.getValue();
            if (copy == null) {
                if (!iterator.hasNext()) {
                    return Collections.singletonMap(key, value);
                }
                copy = LinkedHashMap.newLinkedHashMap(hint);
            }

            final int size = copy.size();
            copy.put(key, value);

            // put() also returns null when replacing an existing null, so check the size.
            if (copy.size() == size) {
                throw new IllegalArgumentException(argName + " contains a duplicate key: " + key);
            }
        }

        return copy == null ? Collections.emptyMap() : copy;
    }

    /**
     * Default maximum depth for expanding nested bean properties into dot-notation column mappings,
     * used when the {@code abacus.query.maxNestedPropDepth} system property is not set.
     */
    private static final int DEFAULT_MAX_NESTED_PROP_DEPTH = 2;

    /**
     * Maximum number of nested bean-property hops expanded into dot-notation column mappings;
     * configurable via the {@code abacus.query.maxNestedPropDepth} system property
     * (default: {@value #DEFAULT_MAX_NESTED_PROP_DEPTH}, at least 1: selections that include sub-entity properties always
     * list one level of them, so that level must always be mapped to its table's columns).
     */
    private static final int MAX_NESTED_PROP_DEPTH = Math.max(1, Integer.getInteger("abacus.query.maxNestedPropDepth", DEFAULT_MAX_NESTED_PROP_DEPTH));

    /**
     * The metadata this class caches for one entity class. Every slot starts empty, is filled on first use and, once
     * published (by {@code compareAndSet}, or under the slot array's lock for {@link #propColumnInfoMaps}), is never
     * replaced: the builders' reference-identity fast paths compare a stored value with {@code ==} against a fresh call.
     * A build that fails publishes nothing, so a rejected class (a non-bean, a bean with invalid nested metadata) keeps
     * empty slots and is rejected again on the next call.
     */
    private static final class ClassMetadata {
        // ImmutableSet can be defined by a reloadable copy of abacus-common. Keep these
        // snapshots under the same loader ownership policy as column metadata.
        private final AtomicReference<ImmutableSet<String>> subEntityNames = new AtomicReference<>();
        private final AtomicReference<Set<String>[]> propertyNames = new AtomicReference<>();

        private static final int POLICY_COUNT = NamingPolicy.values().length;

        /** The map built by {@link QueryUtil#columnToPropNameMap(Class)}. */
        final AtomicReference<ImmutableMap<String, String>> columnToPropNameMap = new AtomicReference<>();

        /** The maps built by {@link QueryUtil#propToColumnNameMap(Class, NamingPolicy)}, one slot per {@code NamingPolicy.ordinal()}. */
        final AtomicReferenceArray<ImmutableMap<String, String>> propColumnNameMaps = new AtomicReferenceArray<>(POLICY_COUNT);

        /**
         * The maps built by {@link QueryUtil#propToColumnInfoMap(Class, NamingPolicy)}, one slot per {@code NamingPolicy.ordinal()}:
         * warm reads are a lock-free volatile element read (a synchronized EnumMap made every builder thread contend on one
         * monitor per entity class); first builds still publish under this array's lock.
         */
        final AtomicReferenceArray<ImmutableMap<String, ColumnInfo>> propColumnInfoMaps = new AtomicReferenceArray<>(POLICY_COUNT);

        /**
         * The {@link PropInfo} objects of the class's ID property names (in {@link QueryUtil#idPropNames(Class)} order), so an
         * insert-prop-name call does not repeat the reflective {@code BeanInfo.getPropInfo(name)} lookups. The array may
         * contain {@code null} elements where an id name does not resolve to a {@link PropInfo}.
         */
        final AtomicReference<PropInfo[]> idPropInfos = new AtomicReference<>();

        /**
         * The immutable lists returned by the no-exclusion ({@code excludedPropNames} null/empty) paths of the
         * {@code *PropNames} methods, indexed by the array slot of {@code SqlBuilder.loadPropNamesByClass(Class)}
         * ({@code 0}: select incl. sub-entities, {@code 1}: select top-level only, {@code 2}: insert with id,
         * {@code 3}: insert without id, {@code 4}: update). One stable instance per slot preserves the builders'
         * reference-identity fast paths while still handing back an immutable list.
         */
        final AtomicReferenceArray<ImmutableList<String>> noExclusionPropNames = new AtomicReferenceArray<>(5);

        /**
         * The {@link PropInfo} of each name of the no-exclusion INSERT lists in {@link #noExclusionPropNames} (slots
         * {@code 2} and {@code 3}, here {@code 0} and {@code 1}), in list order; see {@link QueryUtil#insertPropInfos(Class, Collection)}.
         * Those lists are published once and never replaced, so an array built for a slot stays parallel to it.
         */
        final AtomicReferenceArray<PropInfo[]> noExclusionInsertPropInfos = new AtomicReferenceArray<>(2);

        /**
         * The {@link PropInfo} of each top-level selectable property in {@link #noExclusionPropNames} slot {@code 1},
         * in list order; used by {@link Filters#anyEqual(Object)}, {@link Filters#allEqual(Object)}, and
         * {@link Filters#anyOfAllEqual(Collection)} to avoid repeated {@code BeanInfo.getPropInfo} lookups per call.
         */
        final AtomicReference<PropInfo[]> noExclusionSelectPropInfos = new AtomicReference<>();
    }

    private static final Object UNCACHED_METADATA = new Object();

    /**
     * Store metadata on a class only when its loader already retains this library's loader.
     * A parent can outlive this library, for example when a server shares entities between
     * plugins. Give it a plain JDK token and keep its metadata on the library side. Neither a
     * plugin nor a sibling plugin may keep the other alive through this cache.
     */
    private static final ClassValue<Object> CLASS_METADATA = new ClassValue<>() {
        @Override
        protected Object computeValue(final Class<?> type) {
            final ClassLoader owner = type.getClassLoader();
            final ClassLoader library = QueryUtil.class.getClassLoader();
            if (hasLoaderInChain(owner, library)) {
                return new ClassMetadata();
            }
            if (!hasLoaderInChain(library, owner)) {
                return UNCACHED_METADATA;
            }

            // A hidden class and its array types can unload before their defining loader.
            Class<?> component = type;
            while (component.isArray()) {
                component = component.getComponentType();
            }
            return component.isHidden() ? UNCACHED_METADATA : new Object();
        }
    };

    // Include the starting loader and the bootstrap loader (null) at the end of every chain.
    private static boolean hasLoaderInChain(ClassLoader loader, final ClassLoader target) {
        while (loader != null && loader != target) {
            loader = loader.getParent();
        }
        return loader == target;
    }

    private static final Map<Object, ClassMetadata> PARENT_METADATA = new ConcurrentHashMap<>();

    private static ClassMetadata metadataFor(final Class<?> entityClass) {
        final Object slot = CLASS_METADATA.get(entityClass);
        if (slot instanceof final ClassMetadata metadata) {
            return metadata;
        }
        // Only the published token is registered. ClassValue may discard a concurrent first computation.
        return slot == UNCACHED_METADATA ? new ClassMetadata() : PARENT_METADATA.computeIfAbsent(slot, key -> new ClassMetadata());
    }

    static AtomicReference<ImmutableSet<String>> subEntityNamesSlot(final Class<?> type) {
        return metadataFor(type).subEntityNames;
    }

    static AtomicReference<Set<String>[]> propertyNamesSlot(final Class<?> type) {
        return metadataFor(type).propertyNames;
    }

    /**
     * Returns an immutable snapshot of a property-name set from {@code SqlBuilder.loadPropNamesByClass(Class)}.
     * Identical property sets share a single list. Builders can recognize a cached list by reference
     * and otherwise resolve properties by name, including for classes with independent loader lifetimes.
     *
     * @param metadata the holder returned by {@link #metadataFor(Class)} for {@code entityClass}
     * @param entityClass the entity class whose prop-name list is requested
     * @param slot the {@code loadPropNamesByClass} array index (0, 1, 2, 3, or 4)
     * @return the immutable list for this metadata slot
     * @throws IllegalArgumentException if {@code entityClass} is not a valid entity bean class
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    private static ImmutableList<String> getNoExclusionPropNames(final ClassMetadata metadata, final Class<?> entityClass, final int slot) {
        final AtomicReferenceArray<ImmutableList<String>> cache = metadata.noExclusionPropNames;
        ImmutableList<String> result = cache.get(slot);

        if (result == null) {
            final Set<String>[] groups = AbstractQueryBuilder.loadPropNamesByClass(entityClass);
            final Set<String> names = groups[slot];

            // The builder reuses a set when a filter removes nothing. Publish through its first slot
            // so concurrent requests for SELECT, INSERT and UPDATE all observe the same ordered list.
            int first = 0;
            while (first < slot && groups[first] != names) { // NOSONAR - equal sets could have different iteration orders
                first++;
            }

            final ImmutableList<String> candidate = ImmutableList.copyOf(names);
            final ImmutableList<String> published = cache.compareAndExchange(first, null, candidate);
            result = published == null ? candidate : published;
            for (int i = first + 1; i < groups.length; i++) {
                if (groups[i] == names) { // NOSONAR - share only the same immutable set
                    cache.set(i, result);
                }
            }
        }

        return result;
    }

    /**
     * Returns the cached {@link PropInfo} array for the top-level selectable properties of {@code entityClass}
     * (parallel to {@code selectPropNames(entityClass, false, null)}), or {@code null} if it has none.
     *
     * @param entityClass the entity bean class
     * @return the shared non-empty {@code PropInfo[]} (must not be modified), or {@code null} when there are no
     *         selectable properties
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or not a bean class
     * @throws UnsupportedOperationException if bean metadata configures an unsupported date format
     */
    static PropInfo[] selectTopLevelPropInfos(final Class<?> entityClass) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        final ClassMetadata metadata = metadataFor(entityClass);
        PropInfo[] result = metadata.noExclusionSelectPropInfos.get();

        if (result != null) {
            return result;
        }

        final ImmutableList<String> propNames = getNoExclusionPropNames(metadata, entityClass, 1);

        if (propNames.isEmpty()) {
            return null;
        }

        final BeanInfo beanInfo = ParserUtil.getBeanInfo(entityClass);
        final PropInfo[] resolved = new PropInfo[propNames.size()];

        for (int i = 0, len = propNames.size(); i < len; i++) {
            resolved[i] = beanInfo.getPropInfo(propNames.get(i));
        }

        return metadata.noExclusionSelectPropInfos.compareAndSet(null, resolved) ? resolved : metadata.noExclusionSelectPropInfos.get();
    }

    /**
     * Returns the {@link PropInfo} of each name in {@code propNames}, in iteration order, when {@code propNames} is the
     * very list (by identity) that {@link #insertPropNames(Object, Set)} or {@link #insertPropNames(Class, Set)} returns
     * for {@code entityClass} when no exclusion removes a name. The cached list avoids repeating
     * {@link BeanInfo#getPropValue(Object, String)}'s lookup for each top-level property. The caller must
     * read values by name when the list is different or a name cannot be resolved directly.
     *
     * @param entityClass the bean class whose INSERT property list {@code propNames} may be
     * @param propNames the property names about to be read
     * @return the parallel {@code PropInfo} array (shared; must not be modified), or {@code null}
     */
    static PropInfo[] insertPropInfos(final Class<?> entityClass, final Collection<String> propNames) {
        if (propNames == null) {
            return null;
        }

        final ClassMetadata metadata = metadataFor(entityClass);
        final AtomicReferenceArray<ImmutableList<String>> namesCache = metadata.noExclusionPropNames;
        final int slot = namesCache.get(2) == propNames ? 0 : namesCache.get(3) == propNames ? 1 : -1;

        if (slot < 0) {
            return null; // a filtered list or a list from another class
        }

        final AtomicReferenceArray<PropInfo[]> cache = metadata.noExclusionInsertPropInfos;
        PropInfo[] result = cache.get(slot);

        if (result == null) {
            final BeanInfo beanInfo = ParserUtil.getBeanInfo(entityClass);
            final PropInfo[] resolved = new PropInfo[propNames.size()];
            int i = 0;

            for (final String propName : propNames) {
                final PropInfo propInfo = beanInfo.getPropInfo(propName);

                if (propInfo == null) {
                    return null; // not a plain property: keep the by-name read, which also resolves property paths
                }

                resolved[i++] = propInfo;
            }

            result = cache.compareAndSet(slot, null, resolved) ? resolved : cache.get(slot);
        }

        return result;
    }

    /**
     * Returns column information keyed by both property names and mapped column names.
     * The {@link ColumnInfo#isUnqualified()} flag describes the mapped column value: it is {@code true}
     * only when the column name is one bare identifier, so query builders may still prepend a table alias
     * or sub-entity qualifier to it. A dot inside a quoted identifier is part of the name, so {@code "a.b"}
     * is unqualified while {@code t."a.b"} is qualified. A mapping that is not a single identifier, such as
     * the expression {@code COALESCE(x, 'N.A')}, is never qualified by the builders and reports
     * {@code false} as well.
     * Unquoted identifiers may contain non-ASCII code points, including combining marks and supplementary
     * characters, in addition to ASCII letters, digits, {@code _}, {@code $}, {@code #}, {@code @}, and {@code -}.
     * This tests the identifier's shape, not whether a particular database accepts its spelling. PostgreSQL
     * {@code U&"..."} identifiers, including an optional {@code UESCAPE '...'} clause, retain their original text.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get property-to-column details
     * ImmutableMap<String, QueryUtil.ColumnInfo> columnInfoMap =
     *     QueryUtil.propToColumnInfoMap(User.class, NamingPolicy.SNAKE_CASE);
     *
     * QueryUtil.ColumnInfo result = columnInfoMap.get("firstName");
     * String columnName = result.columnName();      // "first_name"
     * boolean unqualified = result.isUnqualified(); // true
     *
     * // Nested property example
     * QueryUtil.ColumnInfo nested = columnInfoMap.get("address.street");
     * String nestedColumn = nested.columnName();          // e.g. "addr.street"
     * boolean nestedUnqualified = nested.isUnqualified(); // false
     * }</pre>
     *
     * <p><b>Note:</b> despite the similar name, this is a different method from
     * {@link #propToColumnNameMap(Class, NamingPolicy)}, which returns a plain
     * property-name-to-column-name map ({@code ImmutableMap<String, String>}) and is the one
     * intended for general use.</p>
     *
     * @param entityClass the entity class to analyze (must not be {@code null})
     * @param namingPolicy the naming policy to use for column name conversion. If {@code null}, defaults to {@code NamingPolicy.SNAKE_CASE}.
     * @return an immutable map containing property-name keys and, when a mapped column name is not
     *         already a property-name key, an additional column-name key. Each value contains the
     *         mapped column name and whether that column name is a single unqualified identifier.
     *         The map is empty if {@code entityClass} is a {@link Map} type.
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is neither a {@link Map} type nor a valid
     *         entity bean class, or if an expanded sub-entity is not a valid entity bean class or declares an invalid
     *         {@code @Table} alias (containing a line break, malformed {@code AS} prefix, or invalid identifier quotes)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @see #propToColumnNameMap(Class, NamingPolicy)
     */
    @Beta
    @Internal
    public static ImmutableMap<String, ColumnInfo> propToColumnInfoMap(final Class<?> entityClass, final NamingPolicy namingPolicy) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        // Map types have no entity metadata. Do not retain their classes (and class loaders)
        // just to cache an empty result, including anonymous or generated Map subclasses.
        if (Map.class.isAssignableFrom(entityClass)) {
            return ImmutableMap.empty();
        }

        final NamingPolicy effectiveNamingPolicy = namingPolicy == null ? NamingPolicy.SNAKE_CASE : namingPolicy;
        final int slot = effectiveNamingPolicy.ordinal();
        final ClassMetadata metadata = metadataFor(entityClass);
        final AtomicReferenceArray<ImmutableMap<String, ColumnInfo>> namingPropColumnInfoMap = metadata.propColumnInfoMaps;
        ImmutableMap<String, ColumnInfo> result = namingPropColumnInfoMap.get(slot);

        if (result == null) {
            final ImmutableMap<String, String> propToColumnNameMap = propToColumnNameMap(metadata, entityClass, effectiveNamingPolicy);

            // Lock only this class's policy array, and resolve recursive name metadata before taking it: ParserUtil may
            // run user code under its own global monitor, which must never be requested while holding this lock.
            // Publishing after an unguarded build would discard entire maps on concurrent first use.
            synchronized (namingPropColumnInfoMap) {
                result = namingPropColumnInfoMap.get(slot);

                if (result == null) {
                    if (propToColumnNameMap.isEmpty()) {
                        result = ImmutableMap.empty();
                    } else {
                        final Map<String, ColumnInfo> newPropColumnInfoMap = N.newHashMap(propToColumnNameMap.size() * 2);

                        for (final Map.Entry<String, String> entry : propToColumnNameMap.entrySet()) {
                            final ColumnInfo columnInfo = new ColumnInfo(entry.getValue(), isUnqualifiedColumnName(entry.getValue()));
                            newPropColumnInfoMap.put(entry.getKey(), columnInfo);

                            if (!propToColumnNameMap.containsKey(entry.getValue())) {
                                newPropColumnInfoMap.put(entry.getValue(), columnInfo);
                            }
                        }

                        result = ImmutableMap.wrap(newPropColumnInfoMap);
                        registerColumnInfoMapOwner(result, entityClass);
                    }

                    namingPropColumnInfoMap.set(slot, result);
                }
            }
        }

        return result;
    }

    /**
     * The entity class of each non-empty map published by {@link #propToColumnInfoMap(Class, NamingPolicy)}, keyed by
     * map identity, for {@link #beanInfoForColumnInfoMap(Map)}. Hold both class and column map weakly.
     * The class metadata owns the column map during normal use. After unloading, the potentially large
     * map can be reclaimed even if no new class is registered to drain the queue.
     */
    private static final Map<IdentityMapKey, ColumnInfoMapOwner> columnInfoMapOwners = new ConcurrentHashMap<>();

    /** Either referent can disappear first, especially when a hidden class outlives an uncached map. */
    private static final ReferenceQueue<Object> retiredColumnInfo = new ReferenceQueue<>();

    /** A weak reference to the entity class of a {@link ColumnInfo} map, which knows its own key for removal. */
    private static final class ColumnInfoMapOwner extends WeakReference<Class<?>> {
        final IdentityMapKey key;

        ColumnInfoMapOwner(final Class<?> entityClass, final IdentityMapKey key) {
            super(entityClass, retiredColumnInfo);
            this.key = key;
        }
    }

    private static void registerColumnInfoMapOwner(final ImmutableMap<String, ColumnInfo> columnInfoMap, final Class<?> entityClass) {
        for (Reference<?> retired; (retired = retiredColumnInfo.poll()) != null;) {
            if (retired instanceof final ColumnInfoMapOwner owner) {
                columnInfoMapOwners.remove(owner.key, owner);
            } else {
                // A cleared key only matches itself. Its identity hash remains stable after collection.
                columnInfoMapOwners.remove(retired);
            }
        }

        final IdentityMapKey key = new IdentityMapKey(columnInfoMap, retiredColumnInfo);
        columnInfoMapOwners.put(key, new ColumnInfoMapOwner(entityClass, key));
        // Do not let a concurrent drain consume either notification before publication.
        Reference.reachabilityFence(columnInfoMap);
        Reference.reachabilityFence(entityClass);
    }

    private static final class IdentityMapKey extends WeakReference<Map<String, ColumnInfo>> {
        private final int hash;

        IdentityMapKey(final Map<String, ColumnInfo> map) {
            this(map, null); // A temporary lookup key never needs a queue notification.
        }

        IdentityMapKey(final Map<String, ColumnInfo> map, final ReferenceQueue<Object> queue) {
            super(map, queue);
            hash = System.identityHashCode(map);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true; // The queue must still remove this exact key after it has been cleared.
            }

            final Map<String, ColumnInfo> map = get();
            return map != null && obj instanceof final IdentityMapKey other && other.refersTo(map);
        }
    }

    /**
     * Returns the {@code BeanInfo} of the entity class whose {@link #propToColumnInfoMap(Class, NamingPolicy)} result is
     * {@code columnInfoMap} (by identity), or {@code null} for an empty map or any other map.
     */
    static BeanInfo beanInfoForColumnInfoMap(final Map<String, ColumnInfo> columnInfoMap) {
        if (columnInfoMap == null || columnInfoMap.isEmpty()) {
            return null;
        }

        final ColumnInfoMapOwner owner = columnInfoMapOwners.get(new IdentityMapKey(columnInfoMap));
        // The temporary lookup key is also weak. Keep its referent live through the table lookup.
        Reference.reachabilityFence(columnInfoMap);
        final Class<?> entityClass = owner == null ? null : owner.get();

        // Looked up rather than retained: a BeanInfo kept here would outlive ParserUtil's own (evicting) pool.
        return entityClass == null ? null : ParserUtil.getBeanInfo(entityClass);
    }

    /**
     * Reports whether a mapped column may still receive a table alias or sub-entity qualifier, which is
     * true only when the mapping is one bare identifier: either unquoted, or a single quoted identifier
     * whose delimiters enclose the whole value. PostgreSQL {@code U&"..."} identifiers may also carry
     * an optional {@code UESCAPE} clause with an ordinary or {@code E'...'} escape-string literal.
     * A dot inside a quoted identifier belongs to the name
     * ({@code "a.b"}) and does not qualify it.
     *
     * <p>Testing the shape, rather than only scanning for a qualifying dot, is what keeps an expression
     * mapping safe. A qualifier may not be prepended to {@code COALESCE(x, 'N.A')} whatever punctuation
     * the expression happens to contain, and no dot-scan can decide that reliably. Identifier quoting
     * and the optional {@code UESCAPE} literal belong to a column reference; arbitrary expression
     * literals and comments do not. Reading the {@code [} of {@code COALESCE(x, '[')} as a quoted
     * identifier would swallow a genuine qualifier that follows it.</p>
     *
     * @param columnName the non-null mapped column name
     * @return {@code true} if the mapping is a single unqualified identifier
     */
    private static boolean isUnqualifiedColumnName(final String columnName) {
        if (columnName.isEmpty()) {
            return false;
        }

        final char first = columnName.charAt(0);

        if (isUnicodeQuotedIdentifierStart(columnName, 0)) {
            final int end = unicodeQuotedIdentifierEnd(columnName, 0);
            return end == columnName.length();
        }

        if (first == SK._DOUBLE_QUOTE || first == SK._BACKTICK || first == '[') {
            // One quoted identifier, and nothing after its closing delimiter.
            return skipQuotedIdentifier(columnName, 1, first == '[' ? ']' : first) == columnName.length() - 1;
        }

        for (int i = 0, len = columnName.length(); i < len;) {
            final int codePoint = columnName.codePointAt(i);

            if (!isUnquotedIdentifierCodePoint(codePoint)) {
                return false;
            }

            i += Character.charCount(codePoint);
        }

        return true;
    }

    /**
     * Returns whether {@code codePoint} may appear in the shape of an unquoted column identifier.
     * Non-ASCII code points are preserved, matching PostgreSQL's non-ASCII identifier range instead of
     * restricting names to Java's letter/digit categories. This includes combining marks, letter numbers,
     * connector punctuation and supplementary characters. ASCII letters and digits, database identifier
     * punctuation ({@code _}, {@code $}, {@code #}, {@code @}), and the hyphen permitted by
     * {@link #SIMPLE_COLUMN_NAME_PATTERN} are also accepted. ASCII expression syntax is excluded,
     * including the qualifier separator {@code .}; this is not dialect-specific identifier validation.
     *
     * @param codePoint the Unicode code point to classify
     * @return {@code true} if {@code codePoint} may appear in an unquoted identifier
     */
    private static boolean isUnquotedIdentifierCodePoint(final int codePoint) {
        return codePoint >= 0x80 || Character.isLetterOrDigit(codePoint) || codePoint == '_' || codePoint == '$' || codePoint == '#' || codePoint == '@'
                || codePoint == '-';
    }

    /** Recognizes the case-insensitive Unicode-quoted identifier prefix. */
    static boolean isUnicodeQuotedIdentifierStart(final String text, final int index) {
        return index + 2 < text.length() && (text.charAt(index) == 'U' || text.charAt(index) == 'u') && text.charAt(index + 1) == '&'
                && text.charAt(index + 2) == SK._DOUBLE_QUOTE;
    }

    /**
     * Returns the exclusive end of a {@code U&"..."} identifier and its optional {@code UESCAPE}
     * clause, or {@code -1} for an unterminated identifier or malformed escape clause. The escape
     * character is one non-hexadecimal, non-whitespace character other than {@code +}, {@code '},
     * or {@code "}. Escape-string literals are decoded only to validate that single character,
     * including the literal fallback for a backslash followed by a nonnumeric escape.
     * The {@code UESCAPE} keyword must remain a separate token; the identifier and its escape clause
     * are never rewritten.
     */
    private static int unicodeQuotedIdentifierEnd(final String text, final int startIndex) {
        return unicodeQuotedIdentifierEnd(text, startIndex, false, null);
    }

    /**
     * A table alias needs a name even if an escape clause follows the quotes. Raw SQL can have
     * dialect-specific comments on either side of UESCAPE. Mapped names allow only whitespace.
     */
    static int unicodeQuotedIdentifierEnd(final String text, final int startIndex, final boolean requireNonEmpty, final IntUnaryOperator skipTrivia) {
        final int closingQuote = skipQuotedIdentifier(text, startIndex + 3, SK._DOUBLE_QUOTE);

        if (closingQuote == text.length() || requireNonEmpty && closingQuote == startIndex + 3) {
            return -1;
        }

        final int identifierEnd = closingQuote + 1;
        int index = skipTrivia == null ? skipSqlWhitespace(text, identifierEnd) : skipTrivia.applyAsInt(identifierEnd);
        if (index < 0) {
            return -1;
        }

        if (!SqlParser.matchesAsciiKeyword(text, index, index + 7, "UESCAPE")) {
            return identifierEnd;
        }

        final int escapeKeywordEnd = index + 7;
        index = skipTrivia == null ? skipSqlWhitespace(text, escapeKeywordEnd) : skipTrivia.applyAsInt(escapeKeywordEnd);
        if (index < 0) {
            return -1;
        }
        if (index == escapeKeywordEnd && index < text.length() && isUnquotedIdentifierCodePoint(text.codePointAt(index))) {
            return identifierEnd;
        }

        final boolean escapeString = index < text.length() && (text.charAt(index) == 'E' || text.charAt(index) == 'e');

        // An 'E' glued to UESCAPE ("UESCAPEE'!'") cannot reach this point: it continues the keyword, which returned above.
        if (escapeString) {
            index++;
        }

        if (index + 1 >= text.length() || text.charAt(index) != SK._SINGLE_QUOTE) {
            return -1;
        }

        int escape = text.codePointAt(++index);
        index += Character.charCount(escape);

        if (escapeString && escape == '\\') {
            if (index >= text.length()) {
                return -1;
            }

            escape = text.codePointAt(index);
            index += Character.charCount(escape);

            if ((escape >= '0' && escape <= '7') || escape == 'x' || escape == 'u' || escape == 'U') {
                final boolean octal = escape >= '0' && escape <= '7';
                final int radix = octal ? 8 : 16;
                final int maxDigits = octal ? 3 : escape == 'x' ? 2 : escape == 'u' ? 4 : 8;
                final int minDigits = escape == 'u' || escape == 'U' ? maxDigits : escape == 'x' ? 0 : 1;

                if (octal) {
                    index--;
                }

                long decoded = 0;
                int digits = 0;

                while (index < text.length() && digits < maxDigits) {
                    final char ch = text.charAt(index);
                    final int digit = ch <= 0x7f ? Character.digit(ch, radix) : -1;

                    if (digit < 0) {
                        break;
                    }

                    decoded = decoded * radix + digit;
                    digits++;
                    index++;
                }

                if (digits < minDigits || decoded > Character.MAX_CODE_POINT) {
                    return -1;
                }

                // A hex introducer without a digit uses the ordinary literal 'x' fallback.
                // PostgreSQL octal escapes denote bytes; Unicode escapes denote code points.
                escape = digits == 0 ? 'x' : octal ? (int) decoded & 0xff : (int) decoded;
            } else {
                escape = switch (escape) {
                    case 'b' -> '\b';
                    case 'f' -> '\f';
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    case 't' -> '\t';
                    default -> escape;
                };
            }
        }

        if (index >= text.length() || text.charAt(index) != SK._SINGLE_QUOTE || (index + 1 < text.length() && text.charAt(index + 1) == SK._SINGLE_QUOTE)
                || escape == 0 || (escape >= 0xd800 && escape <= 0xdfff) || escape == '+' || escape == SK._SINGLE_QUOTE || escape == SK._DOUBLE_QUOTE
                || Character.isWhitespace(escape) || (escape >= '0' && escape <= '9') || (escape >= 'a' && escape <= 'f') || (escape >= 'A' && escape <= 'F')) {
            return -1;
        }

        return index + 1;
    }

    /** Skips the tokenizer's SQL whitespace without changing the rendered text. */
    private static int skipSqlWhitespace(final String text, int index) {
        while (index < text.length() && SqlParser.isTokenWhitespace(text.charAt(index))) {
            index++;
        }
        return index;
    }

    /**
     * Returns the index of the first dot of {@code text} that sits outside a quoted identifier, or
     * {@code -1} when {@code text} holds no such dot.
     *
     * <p>Only identifier quoting is recognized: a region opened by {@code "}, {@code `} or {@code [}
     * runs to its matching delimiter, and a doubled delimiter ({@code ""}, {@code ``}, {@code ]]}) is an
     * escaped delimiter rather than the end of the region. A PostgreSQL {@code U&"..."} identifier's
     * optional {@code UESCAPE} clause is also part of that identifier: an escape character of {@code '.'}
     * or {@code '['} must not be mistaken for a qualifier or another quoted region. Every other character &mdash; including a
     * single quote, a {@code #} and a backslash &mdash; is ordinary text. A mapped column name is a
     * rendered SQL identifier, not a SQL script, so a dot must not be hidden by a string literal, a
     * comment or an escape sequence that only a full SQL lexer would recognize: reading the {@code #} of
     * {@code #temp.column} as a comment, or the {@code \"} of {@code "a\".b} as an escaped quote, would
     * drop the qualifier that the rendered SQL actually carries. An unterminated quoted identifier
     * swallows the rest of the text, exactly as the renderer emits it.</p>
     *
     * @param text the non-null column name, or a rendered list of column names
     * @return the index of the first qualifying dot, or {@code -1} if there is none
     * @throws NullPointerException if {@code text} is {@code null}
     */
    static int indexOfQualifyingDot(final String text) {
        return indexOfQualifyingDot(text, 0);
    }

    /**
     * Scans from an unquoted segment boundary and returns an absolute index in {@code text}.
     * Callers resume immediately after a qualifying dot, so no open quote state needs to be carried into this scan.
     */
    private static int indexOfQualifyingDot(final String text, final int fromIndex) {
        for (int i = fromIndex, len = text.length(); i < len; i++) {
            final char ch = text.charAt(i);

            if (ch == SK._PERIOD) {
                return i;
            }

            if ((i == fromIndex || !isUnquotedIdentifierCodePoint(text.codePointBefore(i))) && isUnicodeQuotedIdentifierStart(text, i)) {
                final int end = unicodeQuotedIdentifierEnd(text, i);

                if (end >= 0) {
                    i = end - 1;
                    continue;
                }
            }

            if (ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK || ch == '[') {
                i = skipQuotedIdentifier(text, i + 1, ch == '[' ? ']' : ch);
            }
        }

        return -1;
    }

    private static final int BLOCK_SCAN_BACKSLASH_ESCAPES = 1;
    private static final int BLOCK_SCAN_CR_ENDS_LINE_COMMENT = 2;
    private static final int BLOCK_SCAN_HASH_COMMENTS = 4;
    private static final int BLOCK_SCAN_BRACKET_IDENTIFIERS = 8;
    private static final int BLOCK_SCAN_NESTED_COMMENTS = 16;
    private static final int BLOCK_SCAN_MYSQL_DASH_COMMENTS = 32;
    private static final int BLOCK_SCAN_DOLLAR_QUOTES = 64;
    private static final int BLOCK_SCAN_ESCAPE_STRINGS = 128;
    private static final int BLOCK_SCAN_SINGLE_ESCAPES = 256;
    private static final int BLOCK_SCAN_DOUBLE_ESCAPES = 512;
    private static final int BLOCK_SCAN_H2 = 1024;
    private static final int BLOCK_SCAN_ORACLE_QUOTES = 2048;
    private static final int BLOCK_SCAN_TRIPLE_QUOTES = 4096;
    private static final int BLOCK_SCAN_BYTE_STRINGS = 8192;
    private static final int BLOCK_SCAN_SQLITE = 16384;

    private static final int ORACLE_READING = BLOCK_SCAN_ORACLE_QUOTES | BLOCK_SCAN_CR_ENDS_LINE_COMMENT;
    private static final int POSTGRES_READING = BLOCK_SCAN_ESCAPE_STRINGS | BLOCK_SCAN_CR_ENDS_LINE_COMMENT | BLOCK_SCAN_NESTED_COMMENTS
            | BLOCK_SCAN_DOLLAR_QUOTES;
    private static final int TRIPLE_QUOTE_READING = BLOCK_SCAN_TRIPLE_QUOTES | BLOCK_SCAN_BACKSLASH_ESCAPES | BLOCK_SCAN_HASH_COMMENTS
            | BLOCK_SCAN_CR_ENDS_LINE_COMMENT;
    // CockroachDB terminates -- comments at '\n' only (not lone '\r'), unlike PostgreSQL.
    private static final int BYTE_STRING_READING = BLOCK_SCAN_BYTE_STRINGS | BLOCK_SCAN_ESCAPE_STRINGS | BLOCK_SCAN_NESTED_COMMENTS | BLOCK_SCAN_DOLLAR_QUOTES;

    private enum ScanEnd {
        TEXT, QUOTE, LINE_COMMENT, BLOCK_COMMENT
    }

    /**
     * Reports whether at least one plausible lexical reading of {@code sql} leaves a {@code /*} block comment open.
     * The scanner accounts for string literals with or without backslash escapes, a {@code --} comment ended by any line break or, as in
     * MySQL and SQLite, only by {@code '\n'}, a {@code #} that starts a line comment (MySQL) or not, {@code [...]} as a
     * quoted identifier (SQL Server) or not, block comments that nest (PostgreSQL, SQL Server, H2) or not, a {@code --}
     * that starts a comment wherever it occurs or, as in MySQL and MariaDB, only before whitespace, a control character or
     * the end of the text (there the {@code /*} of {@code t --/*} opens a block comment), and PostgreSQL dollar-quoted
     * strings ({@code $$...$$}, {@code $tag$...$tag$}) or none (in {@code $$'$$ /* x '} only the dollar-quote reading
     * leaves the comment open). It also checks PostgreSQL escape strings and MySQL string literals separately
     * from quoted identifiers. Additional readings recognize SQLite bracket identifiers, which end at the first
     * {@code ]}, H2 {@code //} comments and untagged dollar quotes, Oracle alternative quotes,
     * BigQuery triple-quoted literals and CockroachDB byte strings.
     * The text MyBatis sends, with each <code>#{...}</code> binding marker replaced by {@code ?}, is read as well. A marker
     * whose body could open or close a quote or comment (a quote character outside an OGNL index key such as
     * {@code map['k']}, a backtick, a backslash, a {@code #}, a {@code --} or other comment delimiter, ...) or a
     * backslash-escaped <code>\#{</code> also answers {@code true}: no reading of the text as written tells where the
     * quotes and comments of the substituted text end.
     * The scan is linear in the length of {@code sql} for each reading.
     *
     * <p><b>Usage Examples</b></p>
     * <pre>{@code
     * String close = "*" + "/";
     * QueryUtil.hasUnterminatedBlockComment("/* outer /* inner " + close);   // true
     * QueryUtil.hasUnterminatedBlockComment("SELECT '/*'");                  // false
     * }</pre>
     *
     * @param sql the text to scan (must not be {@code null})
     * @return {@code true} if text appended after {@code sql} could continue an open block comment
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     */
    @Internal
    public static boolean hasUnterminatedBlockComment(final String sql) {
        N.checkArgNotNull(sql, cs.sql);
        return hasUnterminatedBlockComment(sql, true);
    }

    /**
     * Given the first possible block opener, check whether every opener has a distinct closer.
     * Even if dialects disagree about the quotes around the opener, each can only skip it or
     * close the block. Nested and overlapping delimiters need the lexical scan.
     * Accept a StringBuilder so a growing statement need not be copied before every placeholder.
     */
    static boolean hasIndependentBlockClosers(final CharSequence sql, final int firstOpener) {
        if (firstOpener < 0) {
            return true;
        }

        boolean open = true;
        for (int i = firstOpener + 2, last = sql.length() - 1; i < last; i++) {
            final char ch = sql.charAt(i);
            if (ch == '/' && sql.charAt(i + 1) == '*') {
                if (open) {
                    return false;
                }
                open = true;
                i++;
            } else if (open && ch == '*' && sql.charAt(i + 1) == '/') {
                if (i + 1 < last && sql.charAt(i + 2) == '*') {
                    return false; // The closing slash could also start another block.
                }
                open = false;
                i++;
            }
        }
        return !open;
    }

    /** A dialect without bracket identifiers cannot end a quoted array key at a literal {@code ]}. */
    static boolean hasUnterminatedBlockComment(final String sql, final boolean bracketIdentifiers) {
        // The raw-fragment guards of append(String), FROM/JOIN text, DynamicQuery and the conditions funnel through here,
        // so a marker that hides a quote or comment delimiter from the line-comment and quote checks is rejected here too.
        if (hasAmbiguousMyBatisMarker(sql, 0, bracketIdentifiers, true)) {
            return true;
        }

        return hasUnterminatedBlockCommentAfterMarkerCheck(sql, bracketIdentifiers);
    }

    /**
     * {@link #hasUnterminatedBlockComment(String, boolean)} without its MyBatis marker check, for a caller that has already
     * run {@link #hasAmbiguousMyBatisMarker(CharSequence, int, boolean, boolean)} with its target's own readings.
     */
    static boolean hasUnterminatedBlockCommentAfterMarkerCheck(final String sql, final boolean bracketIdentifiers) {
        if (hasUnterminatedBlockCommentInSomeReading(sql, bracketIdentifiers)) {
            return true;
        }

        // MyBatis replaces every #{...} marker with '?' before the server reads the text, wherever the marker stands: in a
        // comment or a quote too, and on MySQL while every other '#' still starts a comment. The readings above take a marker
        // either for text or for a '#' comment, so they miss "# '\n#{x} /* '" (MySQL reads "# '\n? /* '", an open comment) and
        // "/* x #{b,jdbcTypeName=*/} " (a closer inside a marker). Read the substituted text as well. Substitution cannot
        // create a "/*", so text without one needs no second pass.
        if (sql.indexOf("#{") >= 0 && sql.indexOf("/*") >= 0) {
            final String substituted = withMyBatisMarkersReplaced(sql);
            return substituted != null && hasUnterminatedBlockCommentInSomeReading(substituted, bracketIdentifiers);
        }

        return false;
    }

    /**
     * Returns {@code sql} with each MyBatis binding marker (see {@link AbstractQueryBuilder#isMyBatisBindingMarker(String, int)})
     * replaced by {@code ?}, as MyBatis sends it to the server, or {@code null} if it has no marker.
     */
    private static String withMyBatisMarkersReplaced(final String sql) {
        StringBuilder sb = null;
        int copied = 0;

        for (int i = sql.indexOf("#{"); i >= 0; i = sql.indexOf("#{", i + 1)) {
            if (AbstractQueryBuilder.isMyBatisBindingMarker(sql, i)) {
                if (sb == null) {
                    sb = new StringBuilder(sql.length());
                }

                final int close = sql.indexOf('}', i + 2); // isMyBatisBindingMarker guarantees a '}'
                sb.append(sql, copied, i).append('?');
                copied = close + 1;
                i = close;
            }
        }

        return sb == null ? null : sb.append(sql, copied, sql.length()).toString();
    }

    /**
     * Whether {@code sql} holds a MyBatis <code>#{...}</code> binding marker whose substitution can change where a quote or
     * comment ends. MyBatis replaces each marker with {@code ?} before the server reads the text, wherever it stands (in a
     * quote or a comment too). It ends a marker at the first <code>'}'</code>, across line breaks, and sends a
     * backslash-escaped <code>\#{</code> as a literal <code>#{</code> (which MySQL reads as a comment). The comment and quote
     * checks read a marker's body as text, or its {@code '#'} as a MySQL comment. They agree with the substituted text only
     * while the body opens and closes nothing: {@code a = #{b,jdbcTypeName='} AND c = 1 -- '} looks like a closed string to
     * every reading, but MySQL receives {@code a = ? AND c = 1 -- '}, whose comment swallows the clause appended next.
     *
     * <p>Answers {@code true} for a <code>\#{</code>, and for a marker whose body holds any of:</p>
     * <ul>
     * <li>a backtick, a backslash, a {@code '#'}, a {@code --} or {@code //}, or a block-comment delimiter;</li>
     * <li>a quote outside an OGNL index key, a quoted OGNL index key when a quote or dialect-specific literal may already
     * be open before the marker, or unbalanced brackets ({@code #{map['k']}} and {@code #{list[0].name}} in ordinary SQL are fine);</li>
     * <li>a {@code $$} or {@code $tag$} that could open or close a dollar quote ({@code typeHandler=a.Outer$Inner$Deep} is fine);</li>
     * <li>a lone carriage return, or a line feed when a line comment may be open before the marker: MyBatis drops the line
     * feed, so the comment runs on;</li>
     * <li>a {@code ]} when a bracket identifier may be open before the marker, unless the text up to the next {@code ]}
     * opens nothing ({@code ARRAY[#{ids[0]}, #{ids[1]}]} is fine).</li>
     * </ul>
     * <p>Comment openers and brackets inside plain closed literals before the marker are ignored, and so are closed backtick
     * identifiers, a {@code $} that opens no dollar quote ({@code $1}), a backslash before anything but the closing quote
     * ({@code 'a\_b'}) and the text of a finished {@code -- } comment. Text whose literals some dialect reads differently
     * ({@code 'a\'}, {@code $$}, Oracle or BigQuery quotes, nested block comments) counts as open (fail closed). Linear in
     * the length of {@code sql}.</p>
     *
     * @param sql the text to inspect (must not be {@code null})
     * @return {@code true} if some marker's substitution may change the extent of a quote or comment
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     */
    @Internal
    public static boolean hasAmbiguousMyBatisMarker(final String sql) {
        N.checkArgNotNull(sql, cs.sql);
        return hasAmbiguousMyBatisMarker(sql, 0, true, true);
    }

    /**
     * {@link #hasAmbiguousMyBatisMarker(String)} under the readings of a known target, for the markers MyBatis opens at or
     * after {@code from}; the text before {@code from} is read only as context (a line comment, a bracket identifier or a
     * dollar quote that a marker after it may end). {@code from} must be {@code 0} or follow a <code>'}'</code>, where
     * MyBatis is never inside a marker.
     *
     * @param sql the text to inspect
     * @param from the index to look for markers from
     * @param bracketIdentifiers whether the target may read {@code [...]} as a quoted identifier (SQL Server, SQLite, the
     *        dialect-agnostic default); otherwise a {@code ]} in a body is a subscript ({@code ARRAY[#{ids[0]}, 'x']})
     * @param dollarQuotes whether the target may read a dollar-quoted string (PostgreSQL, H2, the default); otherwise a
     *        {@code '$'} in a body is plain text
     * @return {@code true} if some marker's substitution may change the extent of a quote or comment
     */
    static boolean hasAmbiguousMyBatisMarker(final CharSequence sql, final int from, final boolean bracketIdentifiers, final boolean dollarQuotes) {
        return hasAmbiguousMyBatisMarker(sql, from, bracketIdentifiers, dollarQuotes, null);
    }

    /** The optional prefix tracks only previously emitted text through a closing brace, never a tentative append. */
    static boolean hasAmbiguousMyBatisMarker(final CharSequence sql, final int from, final boolean bracketIdentifiers, final boolean dollarQuotes,
            final MyBatisMarkerContext prefix) {
        int start = indexOfMyBatisMarkerOpener(sql, from);

        if (start < 0) {
            return false;
        }

        if (prefix != null) {
            prefix.advance(sql, from, bracketIdentifiers);
        }
        final AmbiguousMyBatisMarkerScan scan = new AmbiguousMyBatisMarkerScan(sql, bracketIdentifiers, dollarQuotes, prefix);

        while (start >= 0) {
            if (start > 0 && sql.charAt(start - 1) == '\\') {
                return true;
            }

            final int close = indexOf(sql, '}', start + 2);

            if (close < 0) {
                return false; // MyBatis keeps an unclosed "#{" as text, as every reading here does
            }

            if (scan.isAmbiguous(start, close)) {
                return true;
            }

            // MyBatis resumes its search after the '}' that closed the marker, so the scans of successive markers are disjoint.
            start = indexOfMyBatisMarkerOpener(sql, close + 1);
        }

        return false;
    }

    /**
     * Whether a MyBatis <code>#{</code> stands in {@code sql} with no <code>'}'</code> after it: {@code 1} if so,
     * {@code 0} if a <code>'}'</code> comes after the last <code>#{</code>, {@code -1} if {@code sql} holds neither. Scans
     * backward from the end only to the last of the two.
     */
    static int unclosedMyBatisMarkerState(final CharSequence sql) {
        for (int i = sql.length() - 1; i >= 0; i--) {
            final char ch = sql.charAt(i);

            if (ch == '}') {
                return 0;
            }

            if (ch == '{' && i > 0 && sql.charAt(i - 1) == '#') {
                return 1;
            }
        }

        return -1;
    }

    private static int indexOfMyBatisMarkerOpener(final CharSequence sql, final int from) {
        if (sql instanceof final String text) {
            return text.indexOf("#{", from);
        }
        if (sql instanceof final StringBuilder buffer) {
            return buffer.indexOf("#{", from);
        }
        for (int i = Math.max(from, 0), last = sql.length() - 1; i < last; i++) {
            if (sql.charAt(i) == '#' && sql.charAt(i + 1) == '{') {
                return i;
            }
        }

        return -1;
    }

    private static int indexOf(final CharSequence sql, final char ch, final int from) {
        for (int i = from, len = sql.length(); i < len; i++) {
            if (sql.charAt(i) == ch) {
                return i;
            }
        }

        return -1;
    }

    /** An ASCII character that continues a name: a letter, a digit, {@code _} or {@code '$'}. */
    private static boolean isAsciiNameChar(final char ch) {
        return ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' || ch >= '0' && ch <= '9' || ch == '_' || ch == '$';
    }

    /**
     * Lexical state before a marker. Advancing only to a marker opener or past a closing brace means
     * neither a two-character delimiter nor a dollar tag can straddle the saved position. A builder
     * can reuse this small prefix across appends without retaining the SQL or rescanning the whole line.
     */
    static final class MyBatisMarkerContext {
        private static final int CODE = 0;
        private static final int QUOTE = 1;
        private static final int BRACKET = 2;
        private static final int LINE_COMMENT = 3;
        private static final int UNSURE = 4;
        private static final int BLOCK_COMMENT = 5;

        private int position;
        private int state = CODE;
        private char quote;
        private boolean bracketHides;
        private MyBatisMarkerContext bracketLineContext;
        private boolean dollarOpener;
        private boolean executableComment;
        private boolean plainLineComment; // LINE_COMMENT opened by "-- ", which no dialect reads as an operator
        private boolean commentHides; // a plain line comment held a delimiter: the line-comment checks stay conservative after it

        MyBatisMarkerContext() {
        }

        private MyBatisMarkerContext(final MyBatisMarkerContext prefix) {
            if (prefix != null) {
                position = prefix.position;
                state = prefix.state;
                quote = prefix.quote;
                bracketHides = prefix.bracketHides;
                if (prefix.bracketLineContext != null) {
                    bracketLineContext = new MyBatisMarkerContext(prefix.bracketLineContext);
                }
                dollarOpener = prefix.dollarOpener;
                executableComment = prefix.executableComment;
                plainLineComment = prefix.plainLineComment;
                commentHides = prefix.commentHides;
            }
        }

        /** Whether the {@code '$'} at {@code index} starts {@code $$} or {@code $tag$}. {@code $1} and {@code v$session} do not. */
        private static boolean opensDollarQuote(final CharSequence sql, final int index, final int end) {
            if (index > 0 && isAsciiNameChar(sql.charAt(index - 1))) {
                return false;
            }
            int tagEnd = index + 1;
            while (tagEnd < end
                    && (SqlParser.isDollarQuoteTagStart(sql.charAt(tagEnd)) || tagEnd > index + 1 && sql.charAt(tagEnd) >= '0' && sql.charAt(tagEnd) <= '9')) {
                tagEnd++;
            }
            return tagEnd < end && sql.charAt(tagEnd) == '$';
        }

        private void advance(final CharSequence sql, final int end, final boolean bracketIdentifiers) {
            for (int i = position; i < end; i++) {
                final char ch = sql.charAt(i);
                final char next = i + 1 < end ? sql.charAt(i + 1) : 0;

                if (ch == '#' && next == '{') {
                    final int close = indexOf(sql, '}', i + 2);
                    if (i > 0 && sql.charAt(i - 1) == '\\' || close < 0 || close >= end) {
                        state = UNSURE;
                    } else {
                        i = close; // MyBatis replaces the whole marker even within a quoted region.
                    }
                    continue;
                }

                final boolean opensDollarQuote = ch == '$' && opensDollarQuote(sql, i, end);
                dollarOpener |= opensDollarQuote;

                if (state == UNSURE) {
                    continue;
                }
                if (state == BLOCK_COMMENT) {
                    if (ch == '*' && next == '/') {
                        state = CODE;
                        i++;
                    } else if (ch == '/' && next == '*') {
                        // Nested block comments close at different "*/" tokens across dialects.
                        state = UNSURE;
                    }
                } else if (state == LINE_COMMENT) {
                    if (ch == '\n') {
                        state = CODE;
                    } else if (ch == '\r' && next != '\n') {
                        plainLineComment = false; // Most targets end the comment here, MySQL and SQLite at the line feed.
                    } else if (ch == '\'' || ch == '"' || ch == '`' || ch == '[' || ch == '$' || ch == '/' && next == '*') {
                        if (plainLineComment) {
                            commentHides = true;
                        } else {
                            // Some targets read #, // or -- as operators. A quote there can run into the next line.
                            state = UNSURE;
                        }
                    }
                } else if (state == QUOTE) {
                    if (ch == '\\') {
                        // Only a backslash before the closing quote ends the literal at another place without backslash
                        // escapes. Every reading passes over 'a\_b', and over '\\' as a pair.
                        if (next == quote || quote == '`') {
                            state = UNSURE;
                        } else if (next == '\\') {
                            i++;
                        }
                    } else if (quote == '`'
                            && (ch == '\'' || ch == '"' || ch == '[' || ch == '$' || ch == '-' && next == '-' || ch == '/' && (next == '/' || next == '*'))) {
                        // PostgreSQL has no backtick identifiers, so a delimiter in one is live there.
                        state = UNSURE;
                    } else if (ch == quote) {
                        if (next == quote) {
                            // A third quote: BigQuery ends 'a' there and opens a triple-quoted string ('a''''b' -> 'a' + '''b...).
                            if (i + 2 < end && sql.charAt(i + 2) == quote) {
                                state = UNSURE;
                            } else {
                                i++;
                            }
                        } else {
                            state = CODE;
                        }
                    }
                } else if (state == BRACKET) {
                    if (ch == ']') {
                        if (next == ']') {
                            i++;
                        } else {
                            state = CODE;
                        }
                    } else if (ch == '\'' || ch == '"' || ch == '`' || ch == '$' || ch == '[' || ch == '#' || (ch == '-' || ch == '/') && next == ch
                            || ch == '/' && next == '*' || ch == '*' && next == '/') {
                        // A subscript reading could expose a quote or comment hidden by a bracket identifier.
                        bracketHides = true;
                    }
                } else if (ch == '/' && next == '*') {
                    if (!executableComment && i + 2 < end && sql.charAt(i + 2) == '!') {
                        // MySQL executable comment: scan its SQL body in CODE so quotes/comments inside it are caught
                        // without falsely rejecting clean markers like "/*!50001 AND b = #{map['k']} */".
                        executableComment = true;
                        i++;
                    } else if (executableComment) {
                        state = UNSURE;
                    } else {
                        state = BLOCK_COMMENT;
                        i++;
                    }
                } else if (ch == '*' && next == '/') {
                    if (executableComment) {
                        executableComment = false;
                        i++;
                    } else {
                        state = UNSURE;
                    }
                } else if (opensDollarQuote || ch == '\\') {
                    state = UNSURE;
                } else if (ch == '\'' || ch == '"' || ch == '`') {
                    // Only a plain quote ends at the same place in every reading. Oracle reads q'[it's]' (also nq'..', Q'{..}')
                    // as one literal, BigQuery '''it's''' and """...""" as one triple-quoted string; the plain reading splits
                    // both, and a "-- '" after them would look quoted ("x = q'[it's]' -- ' AND d = #{x,\n jdbcType=INTEGER}").
                    if (ch == '\'' && i > 0 && (sql.charAt(i - 1) == 'q' || sql.charAt(i - 1) == 'Q') || next == ch && i + 2 < end && sql.charAt(i + 2) == ch) {
                        state = UNSURE;
                    } else {
                        state = QUOTE;
                        quote = ch;
                    }
                } else if (ch == '[') {
                    if (bracketIdentifiers) {
                        state = BRACKET;
                    } else if (bracketLineContext == null) {
                        // PostgreSQL array elements use ordinary SQL quotes. Keep the conservative
                        // bracket reading only for multiline markers, whose line-comment check is
                        // shared across dialects. Both readings resume from the committed prefix.
                        position = i;
                        bracketLineContext = new MyBatisMarkerContext(this);
                    }
                } else if (ch == '#' || (ch == '-' || ch == '/') && next == ch) {
                    state = LINE_COMMENT;
                    // MySQL reads "--" without whitespace after it as two minus signs.
                    plainLineComment = ch == '-' && i + 2 < end && sql.charAt(i + 2) <= ' ';
                }
            }
            if (bracketLineContext != null) {
                bracketLineContext.advance(sql, end, true);
            }
            position = end;
        }
    }

    /** Delimiters forbidden anywhere in a marker, including a quoted map key. */
    static boolean isMyBatisCommentOrEscape(final char ch, final char next) {
        return ch == '`' || ch == '\\' || ch == '#' || ch == '-' && next == '-' || ch == '/' && (next == '*' || next == '/') || ch == '*' && next == '/';
    }

    /** Reads markers in order. A clean bracket span is scanned just once, including any later markers in it. */
    private static final class AmbiguousMyBatisMarkerScan {
        private final CharSequence sql;
        private final boolean bracketIdentifiers;
        private final boolean dollarQuotes;
        private final MyBatisMarkerContext context;
        private int cleanBracketSpanEnd = -1;

        AmbiguousMyBatisMarkerScan(final CharSequence sql, final boolean bracketIdentifiers, final boolean dollarQuotes, final MyBatisMarkerContext prefix) {
            this.sql = sql;
            this.bracketIdentifiers = bracketIdentifiers;
            this.dollarQuotes = dollarQuotes;
            context = new MyBatisMarkerContext(prefix);
        }

        boolean isAmbiguous(final int start, final int close) {
            int depth = 0;
            char key = 0; // the quote of an open OGNL index key, as in #{map['k']}
            boolean afterOpenBracket = false; // only spaces/tabs seen since the opening '['
            boolean expectCloseBracket = false; // quoted index key just closed; only spaces/tabs may precede ']'
            boolean lineChecked = false;
            boolean bracketChecked = false;
            boolean quoteChecked = false;

            for (int i = start + 2; i < close; i++) {
                final char ch = sql.charAt(i);
                final char next = i + 1 < close ? sql.charAt(i + 1) : 0;

                if (key != 0) {
                    if (ch == key) {
                        if (next == key) {
                            // Reject BigQuery triple quotes (''' / """) inside a key while allowing doubled '' / "".
                            if (i + 2 < close && sql.charAt(i + 2) == key) {
                                return true;
                            }
                            i++;
                            continue;
                        }
                        key = 0;
                        expectCloseBracket = true;
                        continue;
                    }

                    if (ch == '[' || ch == ']' || ch == '\'' || ch == '"') {
                        return true;
                    }
                } else if (expectCloseBracket) {
                    if (ch == ']') {
                        expectCloseBracket = false;
                        if (--depth < 0) {
                            return true;
                        }
                    } else if (ch == ' ' || ch == '\t') {
                        continue;
                    } else {
                        // Reject dialect closers/extra quotes after a quoted index key (e.g. ['a')'b'], ['''']).
                        return true;
                    }
                } else if (ch == '[') {
                    depth++;
                    afterOpenBracket = true;
                } else if (ch == ']') {
                    afterOpenBracket = false;
                    if (--depth < 0) {
                        return true;
                    }
                } else if (ch == '\'' || ch == '"') {
                    // Enforce strict OGNL quoted-key placement immediately after '[' (plus optional spaces/tabs)
                    // so Oracle q'(' or arbitrary embedded quotes cannot desync raw SQL from MyBatis substitution.
                    if (depth == 0 || !afterOpenBracket || next == ch && i + 2 < close && sql.charAt(i + 2) == ch) {
                        return true;
                    }
                    // Also require ordinary SQL/line-comment/clean-bracket context before the marker: inside an open
                    // quote, dialect-specific literal (Oracle q'...', PostgreSQL E'...', etc.), or bracket-hidden
                    // delimiter, the quotes inside #{map['k']} alter literal boundaries once MyBatis substitutes '?'.
                    if (!quoteChecked) {
                        context.advance(sql, start, bracketIdentifiers);
                        if (context.state == MyBatisMarkerContext.QUOTE || context.state == MyBatisMarkerContext.UNSURE || context.bracketHides) {
                            return true;
                        }
                        quoteChecked = true;
                    }

                    afterOpenBracket = false;
                    key = ch;
                    continue;
                } else if (afterOpenBracket && ch != ' ' && ch != '\t') {
                    afterOpenBracket = false;
                }

                if (isMyBatisCommentOrEscape(ch, next) || ch == '$' && dollarQuotes && isDollarQuoteDelimiter(i, start, close)) {
                    return true;
                }

                // A line break ends a line comment opened before the marker, which MyBatis carries past it. MySQL, MariaDB,
                // SQLite and CockroachDB end a line comment only at '\n', the other targets at a lone '\r' too, so the
                // comment's line runs back to the previous '\n' ("-- c\r AND b = #{x,\n jdbcType=VARCHAR}" is one MySQL
                // comment once MyBatis drops the marker's '\n'). A lone '\r' in a body is rejected outright: no line feed
                // ends the backward scans, which would then stop disjoint only at the previous '\n'.
                if (ch == '\r' && next != '\n') {
                    return true;
                }

                if (ch == '\n' && !lineChecked) {
                    // The markers after this one start past this '\n', so the backward scans of successive markers are disjoint.
                    if (lineHoldsLineCommentOpener(start)) {
                        return true;
                    }

                    lineChecked = true;
                } else if (ch == ']' && bracketIdentifiers && !bracketChecked) {
                    if (closesOpenBracketIdentifier(start, close)) {
                        return true;
                    }

                    bracketChecked = true;
                }
            }

            return key != 0 || depth != 0 || expectCloseBracket;
        }

        /**
         * A closed plain literal on an earlier line does not affect a quoted URL on the marker's line. A quote that some
         * reading ends elsewhere (backslash, Oracle q-quote, triple quote, see {@link MyBatisMarkerContext}) keeps the
         * candidate (fail closed).
         */
        private boolean lineHoldsLineCommentOpener(final int index) {
            for (int i = index - 1; i >= 0 && sql.charAt(i) != '\n'; i--) {
                final char ch = sql.charAt(i);
                if (ch == '#' && sql.charAt(i + 1) != '{' || i > 0 && (ch == '-' || ch == '/') && sql.charAt(i - 1) == ch) {
                    context.advance(sql, index, bracketIdentifiers);
                    return mayHideLineComment(context) || context.bracketLineContext != null && mayHideLineComment(context.bracketLineContext);
                }
            }
            return false;
        }

        private static boolean mayHideLineComment(final MyBatisMarkerContext reading) {
            return reading.state == MyBatisMarkerContext.LINE_COMMENT || reading.state == MyBatisMarkerContext.BLOCK_COMMENT
                    || reading.state == MyBatisMarkerContext.UNSURE || reading.bracketHides || reading.commentHides;
        }

        /**
         * Whether a {@code ]} in the body of the marker {@code [start, close]} can end a bracket identifier opened before the
         * marker while the server's identifier runs on: in {@code [a #{m[0]} ' b] -- c} the checks read {@code ' b] -- c}
         * as a quote, the server reads the identifier {@code [a ? ' b]} and a comment. Harmless (and so {@code false})
         * when the text up to the next {@code ]} past the marker opens nothing: then both readings resume there, as in the
         * PostgreSQL array {@code ARRAY[#{ids[0]}, #{ids[1]}]} or the subscript {@code arr[#{p.list[1]}]}.
         */
        private boolean closesOpenBracketIdentifier(final int start, final int close) {
            // The body holds the '[' that its ']' closes, so a later marker's backward search stops at that '[' at the latest.
            int open = -1;
            int shut = -1;

            for (int i = start - 1; i >= 0; i--) {
                final char ch = sql.charAt(i);

                if (ch == '[') {
                    open = i;
                    break;
                }

                if (ch == ']' && shut < 0) {
                    shut = i;
                }
            }

            // A ']' after the last '[' closes it, unless it may be the escape "]]" inside a still-open identifier.
            if (open < 0 || shut > 0 && sql.charAt(shut - 1) != ']') {
                return false;
            }

            // Track completed literals across lines, including a quoted '[' on the current line.
            context.advance(sql, start, bracketIdentifiers);
            if ((context.state == MyBatisMarkerContext.CODE && !context.bracketHides) || (close < cleanBracketSpanEnd)) {
                return false; // the text from an earlier marker to the ']' at cleanBracketSpanEnd, this marker's included, is clean
            }

            for (int j = close + 1, len = sql.length(); j < len; j++) {
                final char ch = sql.charAt(j);
                final char next = j + 1 < len ? sql.charAt(j + 1) : 0;

                if (ch == ']') {
                    if (next == ']') {
                        return true; // "]]" escapes a bracket inside the identifier, which then runs on
                    }

                    cleanBracketSpanEnd = j;
                    return false;
                }

                if (ch == '#' && next == '{') {
                    // Another marker: MyBatis replaces it with '?'; its own body is checked when the main loop reaches it.
                    final int markerClose = indexOf(sql, '}', j + 2);

                    if (markerClose < 0) {
                        return true;
                    }

                    j = markerClose;
                } else if (ch == '\'' || ch == '"' || ch == '[' || ch == '$' || isMyBatisCommentOrEscape(ch, next)) {
                    return true;
                }
            }

            return true; // no ']' ends the server's identifier in this text
        }

        /**
         * Whether the {@code '$'} at {@code i} in the body of the marker {@code [start, close]} starts a {@code $$} or
         * {@code $tag$} delimiter that can open or close a dollar quote. A {@code '$'} glued to a name
         * ({@code Outer$Inner$Deep}) opens none, but its {@code $Inner$} could still close a quote opened before the marker.
         */
        private boolean isDollarQuoteDelimiter(final int i, final int start, final int close) {
            int tagEnd = i + 1;

            if (tagEnd < close && SqlParser.isDollarQuoteTagStart(sql.charAt(tagEnd))) {
                do {
                    tagEnd++;
                } while (tagEnd < close && (SqlParser.isDollarQuoteTagStart(sql.charAt(tagEnd)) || sql.charAt(tagEnd) >= '0' && sql.charAt(tagEnd) <= '9'));
            }

            if (tagEnd >= close || sql.charAt(tagEnd) != '$') {
                return false;
            }

            // A non-ASCII character before the '$' counts as a separator: H2 reads a Unicode space so (fail closed).
            context.advance(sql, start, bracketIdentifiers);
            return !isAsciiNameChar(sql.charAt(i - 1)) || context.dollarOpener;
        }
    }

    private static final String AMBIGUOUS_MYBATIS_MARKER_DEFECT = "a MyBatis #{...} marker whose body holds a quote, comment or escape character"
            + " (MyBatis replaces the marker with '?', which changes where quotes and comments end), or an escaped \\#{";

    /** The rejection message for text that {@link #hasAmbiguousMyBatisMarker(String)} reports. */
    static String ambiguousMyBatisMarkerMessage(final String what, final String sql) {
        return what + " must not contain " + AMBIGUOUS_MYBATIS_MARKER_DEFECT + ": " + sql;
    }

    /**
     * The defect that {@link #hasAmbiguousMyBatisMarker(String)} reports, worded for a {@code "... must not contain <defect>: <text>"}
     * message and starting with an article; the same wording as the query builders' and {@code DynamicQuery}'s rejections.
     *
     * @return the defect description
     */
    @Internal
    public static String ambiguousMyBatisMarkerDefect() {
        return AMBIGUOUS_MYBATIS_MARKER_DEFECT;
    }

    private static boolean hasUnterminatedBlockCommentInSomeReading(final String sql, final boolean bracketIdentifiers) {
        final int firstBlockCommentStart = sql.indexOf("/*");

        if (hasIndependentBlockClosers(sql, firstBlockCommentStart)) {
            return false;
        }

        final int lastBlockCommentStart = sql.lastIndexOf("/*");

        // Only readings that can differ for this text are run: a reading flag is irrelevant without its trigger character.
        final boolean hasBackslash = sql.indexOf('\\') >= 0;
        final boolean escapedSingle = hasBackslash && sql.contains("\\'");
        final boolean escapedDouble = hasBackslash && sql.contains("\\\"");
        final boolean escapedBacktick = hasBackslash && sql.contains("\\`");
        final boolean hasBackslashInQuote = escapedSingle || escapedDouble || escapedBacktick;
        final boolean hasHash = sql.indexOf('#') >= 0;
        final boolean hasLoneCrInLineComment = (hasHash || sql.indexOf("--") >= 0) && hasLoneCarriageReturn(sql, lastBlockCommentStart);
        final int relevant = (hasBackslashInQuote ? BLOCK_SCAN_BACKSLASH_ESCAPES : 0) | (hasLoneCrInLineComment ? BLOCK_SCAN_CR_ENDS_LINE_COMMENT : 0)
                | (hasHash ? BLOCK_SCAN_HASH_COMMENTS : 0) | (bracketIdentifiers && sql.indexOf('[') >= 0 ? BLOCK_SCAN_BRACKET_IDENTIFIERS : 0)
                | (firstBlockCommentStart < lastBlockCommentStart ? BLOCK_SCAN_NESTED_COMMENTS : 0)
                | (hasDashesNotStartingMySqlComment(sql) ? BLOCK_SCAN_MYSQL_DASH_COMMENTS : 0)
                | (SqlParser.containsDollarQuoteOpener(sql, false) ? BLOCK_SCAN_DOLLAR_QUOTES : 0);

        // Enumerate only the active submasks of 'relevant' instead of every integer in 0..relevant.
        for (int reading = 0;; reading = (reading - relevant) & relevant) {
            if (hasUnterminatedBlockComment(sql, reading, lastBlockCommentStart)) {
                return true;
            }

            if (reading == relevant) {
                break;
            }
        }

        // Run these dialects separately, so their syntax does not multiply the number of generic readings.
        // SQLite closes a bracketed identifier at the first ']' even in a SQL Server ']]' escape.
        if ((relevant & BLOCK_SCAN_BRACKET_IDENTIFIERS) != 0 && sql.contains("]]")
                && hasUnterminatedBlockComment(sql, BLOCK_SCAN_SQLITE, lastBlockCommentStart)) {
            return true;
        }

        // H2 skips bare $$ strings but does not hide them inside PostgreSQL's $tag$ delimiters.
        if (((sql.contains("//") || sql.contains("$$")) && hasUnterminatedBlockComment(sql,
                BLOCK_SCAN_H2 | BLOCK_SCAN_CR_ENDS_LINE_COMMENT | BLOCK_SCAN_NESTED_COMMENTS | BLOCK_SCAN_DOLLAR_QUOTES, lastBlockCommentStart))
                || hasDialectEnding(sql, lastBlockCommentStart, ScanEnd.BLOCK_COMMENT)) {
            return true;
        }

        // A single "all escapes" switch can let one quote hide the next opener.
        if (escapedSingle) {
            final int postgres = BLOCK_SCAN_CR_ENDS_LINE_COMMENT | BLOCK_SCAN_NESTED_COMMENTS | BLOCK_SCAN_DOLLAR_QUOTES;
            if ((sql.contains("E'") || sql.contains("e'")) && hasUnterminatedBlockComment(sql, postgres | BLOCK_SCAN_ESCAPE_STRINGS, lastBlockCommentStart)) {
                return true;
            }

            if ((escapedDouble || escapedBacktick) && hasUnterminatedBlockComment(sql, postgres | BLOCK_SCAN_SINGLE_ESCAPES, lastBlockCommentStart)) {
                return true;
            }
        }

        // ANSI_QUOTES changes double-quote handling without disabling escapes in string literals.
        if (escapedSingle && (escapedDouble || escapedBacktick) && hasUnterminatedBlockComment(sql,
                BLOCK_SCAN_HASH_COMMENTS | BLOCK_SCAN_MYSQL_DASH_COMMENTS | BLOCK_SCAN_SINGLE_ESCAPES, lastBlockCommentStart)) {
            return true;
        }

        if (escapedBacktick && (escapedSingle || escapedDouble)) {
            final int mysql = BLOCK_SCAN_HASH_COMMENTS | BLOCK_SCAN_MYSQL_DASH_COMMENTS | BLOCK_SCAN_SINGLE_ESCAPES | BLOCK_SCAN_DOUBLE_ESCAPES;
            return hasUnterminatedBlockComment(sql, mysql, lastBlockCommentStart);
        }

        return false;
    }

    private static boolean hasUnterminatedBlockComment(final String sql, final int reading, final int lastBlockCommentStart) {
        return scanComments(sql, reading, lastBlockCommentStart) == ScanEnd.BLOCK_COMMENT;
    }

    static boolean endsInDialectLineComment(final String sql) {
        // A hash operator or an array key containing ']' can misalign later quotes when
        // interpreted as a hash comment or bracketed identifier. Check the PostgreSQL reading too.
        if (hasDialectEnding(sql, -1, ScanEnd.LINE_COMMENT)) {
            return true;
        }

        // An unqualified bracket identifier such as [-- quoted] is still data. A delimiter
        // inside a subscript can affect how a *later* dash pair is interpreted.
        final int dash = sql.lastIndexOf("--");
        if (dash <= 0) {
            return false;
        }
        final int hash = sql.indexOf('#', 0, dash);
        final boolean hashOnEarlierLine = hash >= 0 && containsLineBreak(sql, hash, dash);
        // A later '[' may itself be quoted text or part of the comment. Look past it
        // for an earlier subscript, but leave consecutive bracket identifiers alone.
        int bracket = sql.lastIndexOf('[', dash);
        final int close = sql.lastIndexOf(']', dash);
        boolean bracketReading = bracket >= 0 && bracket < close;
        while (!bracketReading && bracket > 0 && close >= 0) {
            bracket = sql.lastIndexOf('[', bracket - 1);
            bracketReading = bracket >= 0 && bracket < close && mayStartArrayAccess(sql, bracket);
        }
        return (hashOnEarlierLine || bracketReading) && scanComments(sql, POSTGRES_READING, -1) == ScanEnd.LINE_COMMENT;
    }

    /**
     * Runs the Oracle, BigQuery and CockroachDB line-comment readings even though {@code sql} lacks their trigger
     * ({@code q'}, {@code '''}/{@code """}, or {@code b'} with {@code \'}). A later fragment can add that trigger and so
     * change how the text before it reads. For example, Oracle reads {@code x = e'\' -- c} as {@code e}, the closed
     * string {@code '\'} and a comment. A fragment-by-fragment check must therefore read each fragment as it will read
     * in the finished statement. To keep the common case cheap, each reading runs only for the text where it was seen to
     * differ from the other readings: Oracle's for a quote together with a backslash, {@code $}, {@code #} or {@code [};
     * BigQuery's for a backslash-escaped backtick, or a {@code #} with a {@code --} that MySQL takes for no comment;
     * CockroachDB's for a lone {@code '\r'}.
     */
    static boolean endsInUntriggeredDialectLineComment(final String sql) {
        final boolean hasBackslash = sql.indexOf('\\') >= 0;

        if (!(sql.contains("q'") || sql.contains("Q'")) && (hasBackslash || sql.indexOf('$') >= 0 || sql.indexOf('#') >= 0 || sql.indexOf('[') >= 0)
                && (sql.indexOf('\'') >= 0 || sql.indexOf('"') >= 0 || sql.indexOf('`') >= 0)
                && scanComments(sql, ORACLE_READING, -1) == ScanEnd.LINE_COMMENT) {
            return true;
        }

        // BigQuery escapes a backtick with a backslash, and, unlike MySQL, reads "#" comments together with a "--" that is
        // followed by a character other than whitespace ("--+").
        if ((hasBackslash && sql.contains("\\`") || sql.indexOf('#') >= 0 && hasDashesNotStartingMySqlComment(sql))
                && !(sql.contains("'''") || sql.contains("\"\"\"")) && scanComments(sql, TRIPLE_QUOTE_READING, -1) == ScanEnd.LINE_COMMENT) {
            return true;
        }

        // CockroachDB, read for a b'...' byte string, ends "--" only at '\n' and takes '#' for plain text.
        return hasLoneCarriageReturn(sql, sql.length()) && !((sql.contains("b'") || sql.contains("B'")) && sql.contains("\\'"))
                && scanComments(sql, BYTE_STRING_READING, -1) == ScanEnd.LINE_COMMENT;
    }

    /**
     * Returns {@code sql} with the delimiters of every MySQL/MariaDB executable comment ({@code /*!}, {@code /*M!} and an
     * optional version number, and the closing {@code *}{@code /}) replaced by spaces, or {@code null} if it has none. This is an
     * extra reading for a fail-closed check (MySQL runs the body of such a comment as SQL), so the text is read by MySQL's
     * lexical rules: a {@code /*!} inside a {@code '...'}, {@code "..."} or {@code `...`} quote (doubled quotes and, except
     * in backticks, backslash escapes), an ordinary block comment, or a {@code --}/{@code #} line comment (ended only by
     * {@code '\n'}) opens nothing. A MyBatis binding is replaced before the server sees it, so its hash does not start
     * a line comment. Inside an executable comment's body, quotes are still skipped and the first {@code *}{@code /}
     * outside them closes it.
     *
     * @param sql the SQL text (must not be {@code null})
     * @return the text with executable-comment delimiters blanked, or {@code null} if {@code sql} has no executable comment
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     */
    static String withExecutableCommentDelimitersBlanked(final String sql) {
        N.checkArgNotNull(sql, cs.sql);
        return withExecutableCommentDelimitersBlanked(sql, true, true);
    }

    /**
     * Tests SQL with executable comments exposed under MySQL's default quoting, ANSI_QUOTES and
     * NO_BACKSLASH_ESCAPES. A quote can hide the opener itself, so varying only the subsequent
     * connector scan would still miss a real executable comment.
     *
     * @param sql the non-null join fragment to scan
     * @param test the non-null check to run once per distinct exposed fragment until a match
     * @return whether any reading exposes a matching fragment
     * @throws IllegalArgumentException if either argument is null
     */
    @Internal
    public static boolean matchesExecutableComment(final String sql, final Predicate<String> test) {
        N.checkArgNotNull(sql, cs.sql);
        N.checkArgNotNull(test, cs.test);
        final String ordinary = withExecutableCommentDelimitersBlanked(sql);
        if (ordinary != null && test.test(ordinary)) {
            return true;
        }
        if (sql.indexOf('\\') < 0 || sql.indexOf("/*") < 0 || sql.indexOf('!') < 0) {
            return false;
        }

        final String ansi = sql.contains("\\\"") ? withExecutableCommentDelimitersBlanked(sql, true, false) : ordinary;
        if (ansi != null && !ansi.equals(ordinary) && test.test(ansi)) {
            return true;
        }
        if (sql.contains("\\'")) {
            final String standard = withExecutableCommentDelimitersBlanked(sql, false, false);
            return standard != null && !standard.equals(ordinary) && !standard.equals(ansi) && test.test(standard);
        }
        return false;
    }

    private static final String EXECUTABLE_COMMENT_DEFECT = "a MySQL executable comment (/*! ... */ or /*M! ... */) whose body holds a quote,"
            + " a comment or ';' (MySQL runs the body as SQL)";

    /**
     * Whether a MySQL/MariaDB executable comment ({@code /*!...*}{@code /}, {@code /*M!...*}{@code /}) in {@code sql} holds a
     * quote ({@code '}, {@code "}, a backtick), a comment opener ({@code --}, {@code '#'} outside a <code>#{...}</code>
     * binding marker, {@code /*}) or {@code ;} in its body. Query builders render such comments as written, since MySQL runs
     * their body, while their quote and comment checks read the whole comment as inert text. A body that opens a quote or
     * comment is read differently by MySQL: in {@code a = 1 /*! -- x *}{@code /} the line comment swallows the
     * {@code *}{@code /} and the clause appended next. Such text is rejected instead (fail closed); a body made of plain SQL
     * ({@code /*!50001 b = 2 AND *}{@code /}) passes. The text around the comments is read by MySQL's lexical rules, with and
     * without backslash escapes, so a {@code /*!} inside a quote or comment opens nothing. Linear in the length of
     * {@code sql}.
     *
     * @param sql the SQL text (must not be {@code null})
     * @return {@code true} if some executable comment's body holds such a character
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     */
    @Internal
    public static boolean hasExecutableCommentHidingDelimiter(final String sql) {
        N.checkArgNotNull(sql, cs.sql);

        if (sql.indexOf('!') < 0 || sql.indexOf("/*") < 0) {
            return false;
        }

        if (hasExecutableCommentHidingDelimiter(sql, true, true)) {
            return true;
        }

        return sql.indexOf('\\') >= 0 && (hasExecutableCommentHidingDelimiter(sql, true, false) || hasExecutableCommentHidingDelimiter(sql, false, false));
    }

    /**
     * The defect that {@link #hasExecutableCommentHidingDelimiter(String)} reports, worded for a
     * {@code "... must not contain <defect>: <text>"} message and starting with an article.
     *
     * @return the defect description
     */
    @Internal
    public static String executableCommentHidingDelimiterDefect() {
        return EXECUTABLE_COMMENT_DEFECT;
    }

    private static boolean hasExecutableCommentHidingDelimiter(final String sql, final boolean singleEscapes, final boolean doubleEscapes) {
        final int len = sql.length();

        for (int i = 0; i < len; i++) {
            final char ch = sql.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`') {
                i = endOfMySqlQuote(sql, i, ch == '\'' ? singleEscapes : ch == '"' && doubleEscapes) - 1;
            } else if (ch == '#' && AbstractQueryBuilder.isMyBatisBindingMarker(sql, i)) {
                i = sql.indexOf('}', i + 2);
            } else if (ch == '#' || ch == '-' && i + 2 < len && sql.charAt(i + 1) == '-' && (sql.charAt(i + 2) <= ' ' || sql.charAt(i + 2) == '\u007F')) {
                final int lineEnd = sql.indexOf('\n', i); // MySQL ends a line comment only at '\n'
                i = lineEnd < 0 ? len : lineEnd;
            } else if (ch == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                int bodyStart = i + 2;

                if (bodyStart < len && (sql.charAt(bodyStart) == 'M' || sql.charAt(bodyStart) == 'm')) {
                    bodyStart++;
                }

                // MySQL does not nest block comments: an ordinary one ends at the first "*/"; so does a clean executable body.
                final int close = sql.indexOf("*/", i + 2);
                final int end = close < 0 ? len : close;

                if (bodyStart < len && sql.charAt(bodyStart) == '!') {
                    for (int j = bodyStart + 1; j < end; j++) {
                        final char c = sql.charAt(j);
                        // Look ahead against len (not end) so an overlapping "/*/" right before the closing "*/"
                        // (which MySQL enters as an unterminated inner block comment) is detected.
                        final char next = j + 1 < len ? sql.charAt(j + 1) : 0;

                        // Do not skip an escaped "\#{...}": MyBatis strips '\' and sends "#{...}", opening a MySQL '#' comment.
                        if (c == '#' && !(j > bodyStart + 1 && sql.charAt(j - 1) == '\\') && AbstractQueryBuilder.isMyBatisBindingMarker(sql, j)) {
                            j = sql.indexOf('}', j + 2);

                            if (j >= end) {
                                return true; // the marker runs past the comment's end
                            }
                        } else if (c == '\'' || c == '"' || c == '`' || c == ';' || c == '#' || c == '-' && next == '-' || c == '/' && next == '*') {
                            return true;
                        }
                    }
                }

                i = close < 0 ? len : close + 1;
            }
        }

        return false;
    }

    static String withExecutableCommentDelimitersBlanked(final String sql, final boolean singleEscapes, final boolean doubleEscapes) {
        return exposeExecutableComments(sql, singleEscapes, doubleEscapes, false);
    }

    // A connector can complete a JOIN only when the target will execute it. Version-gated and
    // MariaDB-only comments still matter for rejection, but cannot prove completion on MySQL.
    static String exposeUnconditionalMySqlComments(final String sql) {
        return exposeExecutableComments(sql, true, true, true);
    }

    private static String exposeExecutableComments(final String sql, final boolean singleEscapes, final boolean doubleEscapes,
            final boolean unconditionalOnly) {
        if (sql.indexOf("/*") < 0 || sql.indexOf('!') < 0) {
            return null;
        }

        final int len = sql.length();
        char[] chars = null;
        boolean inExecutableComment = false;

        for (int i = 0; i < len; i++) {
            final char ch = sql.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`') {
                i = endOfMySqlQuote(sql, i, ch == '\'' ? singleEscapes : ch == '"' && doubleEscapes) - 1;
            } else if (inExecutableComment && ch == '*' && i + 1 < len && sql.charAt(i + 1) == '/') {
                chars[i] = ' ';
                chars[i + 1] = ' ';
                inExecutableComment = false;
                i++;
            } else if (ch == '#' && (!unconditionalOnly || !(i > 0 && sql.charAt(i - 1) == '\\')) && AbstractQueryBuilder.isMyBatisBindingMarker(sql, i)) {
                // The whole marker, including its mapping options, becomes a single JDBC parameter.
                // Under unconditionalOnly, an escaped "\#{...}" becomes literal "#{...}" in MySQL (a '#' comment).
                i = sql.indexOf('}', i + 2);
            } else if (ch == '#' || ch == '-' && i + 2 < len && sql.charAt(i + 1) == '-' && (sql.charAt(i + 2) <= ' ' || sql.charAt(i + 2) == '\u007F')) {
                // MySQL ends a line comment only at '\n' (a lone '\r' does not end it); inside an executable comment the line
                // comment cannot hide the closing "*/" from this fail-closed reading, so it is skipped only outside one.
                if (!inExecutableComment) {
                    final int lineEnd = sql.indexOf('\n', i);
                    i = lineEnd < 0 ? len : lineEnd;
                }
            } else if (ch == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                if (inExecutableComment) {
                    // MySQL skips an inner "/* ... */" (including overlapping "/*/") inside PRESERVE_COMMENT up to the
                    // next "*/" starting at i + 2, so the outer executable comment ends only at the subsequent "*/".
                    final int close = sql.indexOf("*/", i + 2);
                    i = close < 0 ? len : close + 1;
                } else {
                    int bodyStart = i + 2;

                    if (bodyStart < len && (sql.charAt(bodyStart) == 'M' || sql.charAt(bodyStart) == 'm')) {
                        bodyStart++;
                    }

                    if (bodyStart < len && sql.charAt(bodyStart) == '!'
                            && (!unconditionalOnly || bodyStart == i + 2 && (bodyStart + 1 == len || !SqlParser.isAsciiDigit(sql.charAt(bodyStart + 1))))) {
                        bodyStart++;

                        while (bodyStart < len && SqlParser.isAsciiDigit(sql.charAt(bodyStart))) {
                            bodyStart++;
                        }

                        if (chars == null) {
                            chars = sql.toCharArray();
                        }

                        Arrays.fill(chars, i, bodyStart, ' ');
                        inExecutableComment = true;
                        i = bodyStart - 1;
                    } else {
                        // An ordinary block comment: MySQL does not nest them, so it ends at the first "*/".
                        final int close = sql.indexOf("*/", i + 2);
                        i = close < 0 ? len : close + 1;
                    }
                }
            }
        }

        return chars == null ? null : new String(chars);
    }

    /**
     * Returns the index just past the MySQL quoted string or identifier that opens at {@code start} (or {@code sql.length()}
     * if it is unterminated). Doubled quotes stay inside. The active SQL mode determines backslash escaping.
     */
    static int endOfMySqlQuote(final String sql, final int start, final boolean backslashEscapes) {
        final char quote = sql.charAt(start);
        final int len = sql.length();

        for (int i = start + 1; i < len; i++) {
            final char ch = sql.charAt(i);

            if (ch == '\\' && backslashEscapes) {
                i++;
            } else if (ch == quote) {
                if (i + 1 < len && sql.charAt(i + 1) == quote) {
                    i++;
                } else {
                    return i + 1;
                }
            }
        }

        return len;
    }

    static boolean hasArrayAccess(final String sql) {
        for (int i = sql.indexOf('['); i >= 0; i = sql.indexOf('[', i + 1)) {
            if (mayStartArrayAccess(sql, i)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reports whether a {@code '['} at {@code openBracket} opens a PostgreSQL array subscript after a
     * parenthesized array expression (such as {@code (ARRAY[a])[1]}) or a spaced {@code ARRAY [...]}
     * constructor, while keeping scalar-function bracket aliases (such as {@code CARDINALITY(ARRAY[a])[ResultAlias]}
     * or {@code SUM(a)[Bob's total]}) as delimited identifiers.
     *
     * @param expr the expression text containing the opening bracket
     * @param openBracket the index of the {@code '['} character in {@code expr}
     * @return {@code true} if the bracket starts a PostgreSQL array subscript or spaced {@code ARRAY} constructor
     */
    @Internal
    public static boolean isExpressionArrayBracket(final String expr, final int openBracket) {
        return openBracket > 0 && openBracket < expr.length() && expr.charAt(openBracket) == '[' && SqlParser.expressionArrayBrackets(expr).get(openBracket);
    }

    /**
     * Scans projection tokens at their original offsets with the array boundaries used for expression rendering.
     *
     * @param sql the projection text, including any leading context
     * @return a cursor positioned before the first token
     */
    @Internal
    public static SqlParser.TokenCursor projectionCursor(final String sql) {
        return SqlParser.expressionCursor(sql);
    }

    /**
     * Reports whether the {@code '['} at {@code bracket} can open a PostgreSQL/standard array subscript or
     * {@code ARRAY[...]} constructor rather than a SQL Server/SQLite bracket-quoted identifier.
     *
     * @param sql the SQL text to inspect (must not be {@code null})
     * @param bracket the index of {@code '['} in {@code sql}
     * @return {@code true} if the preceding token indicates an array subscript or constructor
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     * @throws IndexOutOfBoundsException if {@code bracket} is negative or not less than {@code sql.length()}
     */
    @Internal
    public static boolean mayStartArrayAccess(final String sql, final int bracket) {
        N.checkArgNotNull(sql, cs.sql);
        Objects.checkIndex(bracket, sql.length());

        if (SqlParser.isGluedSubscript(sql, bracket)) {
            return true;
        }
        int end = bracket;
        while (end > 0 && Character.isWhitespace(sql.charAt(end - 1))) {
            end--;
        }
        return end > 0 && (sql.charAt(end - 1) == ')' || sql.charAt(end - 1) == '"' || sql.charAt(end - 1) == ']' && end == bracket || end >= 5
                && SqlParser.matchesAsciiKeyword(sql, end - 5, end, "ARRAY") && (end == 5 || !Character.isUnicodeIdentifierPart(sql.codePointBefore(end - 5))));
    }

    static boolean endsInPostgresQuote(final String sql) {
        return scanComments(sql, POSTGRES_READING, -1) == ScanEnd.QUOTE;
    }

    static boolean endsInPostgresLineComment(final String sql) {
        return scanComments(sql, POSTGRES_READING, -1) == ScanEnd.LINE_COMMENT;
    }

    static boolean endsInDialectQuote(final String sql) {
        // A later fragment can introduce Oracle q'...' syntax. In that reading an earlier
        // E'...' string has ordinary quotes, so a backslash may have left a quote open.
        return hasDialectEnding(sql, -1, ScanEnd.QUOTE)
                || sql.contains("\\'") && (sql.contains("E'") || sql.contains("e'")) && scanComments(sql, ORACLE_READING, -1) == ScanEnd.QUOTE;
    }

    /** A later fragment may introduce dialect syntax, so agreement at a merge point must include those readings too. */
    static boolean isClosedUnderDialectReadings(final String sql) {
        return scanComments(sql, ORACLE_READING, -1) == ScanEnd.TEXT && scanComments(sql, TRIPLE_QUOTE_READING, -1) == ScanEnd.TEXT
                && scanComments(sql, BYTE_STRING_READING, -1) == ScanEnd.TEXT;
    }

    // The same literal boundaries must be used when checking an open block, a trailing line comment,
    // and a quote that may be closed by the next fragment. Only run a dialect when its syntax is present.
    private static boolean hasDialectEnding(final String sql, final int lastBlockStart, final ScanEnd expected) {
        if ((sql.contains("q'") || sql.contains("Q'")) && scanComments(sql, ORACLE_READING, lastBlockStart) == expected) {
            return true;
        }

        if ((sql.contains("'''") || sql.contains("\"\"\"")) && scanComments(sql, TRIPLE_QUOTE_READING, lastBlockStart) == expected) {
            return true;
        }

        if ((sql.contains("b'") || sql.contains("B'")) && sql.contains("\\'")) {
            // Also check CR-terminated line comments when scanning for open block comments (fail-closed across dialects).
            if ((scanComments(sql, BYTE_STRING_READING, lastBlockStart) == expected) || (expected == ScanEnd.BLOCK_COMMENT
                    && scanComments(sql, BYTE_STRING_READING | BLOCK_SCAN_CR_ENDS_LINE_COMMENT, lastBlockStart) == expected)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Scans a single lexical reading. A nonnegative bound limits a block-comment check to the last possible
     * opener. In that mode an unmatched ordinary quote is also tried as plain text, since another reading
     * may have skipped it in an identifier or comment. A negative bound requests the actual final state.
     */
    private static ScanEnd scanComments(final String sql, final int reading, final int lastBlockStart) {
        final boolean backslashEscapes = (reading & BLOCK_SCAN_BACKSLASH_ESCAPES) != 0;
        final boolean singleEscapes = backslashEscapes || (reading & BLOCK_SCAN_SINGLE_ESCAPES) != 0;
        final boolean doubleEscapes = backslashEscapes || (reading & BLOCK_SCAN_DOUBLE_ESCAPES) != 0;
        final boolean carriageReturnEndsLineComment = (reading & BLOCK_SCAN_CR_ENDS_LINE_COMMENT) != 0;
        final boolean hashComments = (reading & BLOCK_SCAN_HASH_COMMENTS) != 0;
        final boolean bracketIdentifiers = (reading & (BLOCK_SCAN_BRACKET_IDENTIFIERS | BLOCK_SCAN_SQLITE)) != 0;
        final boolean nestedComments = (reading & BLOCK_SCAN_NESTED_COMMENTS) != 0;
        final boolean mysqlDashComments = (reading & BLOCK_SCAN_MYSQL_DASH_COMMENTS) != 0;
        final boolean dollarQuotes = (reading & BLOCK_SCAN_DOLLAR_QUOTES) != 0;
        final boolean h2 = (reading & BLOCK_SCAN_H2) != 0;

        // Treat later copies of an unterminated quote as plain text. This conservative fallback
        // avoids rescanning the remaining text for each quote in a run of malformed literals.
        boolean singleQuoteUnclosed = false;
        boolean doubleQuoteUnclosed = false;
        boolean backtickUnclosed = false;
        boolean bracketUnclosed = false;

        // Track the end of the last closed dollar-quoted string so immediately adjacent literals ("$$a$$$$'$$")
        // still open at a token boundary instead of being glued to the preceding closing '$'.
        int dollarBoundary = -1;

        // Once this reading has passed the last possible opener, the remaining text cannot start a block comment.
        // Skips still inspect the complete SQL: a quote or comment beginning earlier may close beyond this bound.
        final int limit = lastBlockStart < 0 ? sql.length() : lastBlockStart + 1;
        for (int i = 0, len = sql.length(); i < limit; i++) {
            final char ch = sql.charAt(i);

            if (ch == '\'' && (reading & BLOCK_SCAN_ORACLE_QUOTES) != 0 && SqlParser.isOracleAlternativeQuoteStart(sql, i)) {
                final int end = SqlParser.oracleAlternativeQuoteEnd(sql, i);
                if (end < 0) {
                    return ScanEnd.QUOTE;
                }
                i = end - 1;
            } else if ((reading & BLOCK_SCAN_TRIPLE_QUOTES) != 0 && (ch == '\'' || ch == '"') && i + 2 < len && sql.charAt(i + 1) == ch
                    && sql.charAt(i + 2) == ch) {
                final int end = tripleQuoteEnd(sql, i, ch);
                if (end < 0) {
                    return ScanEnd.QUOTE;
                }
                i = end - 1;
            } else if ((ch == '\'' && !singleQuoteUnclosed) || (ch == '"' && !doubleQuoteUnclosed) || (ch == '`' && !backtickUnclosed)
                    || (ch == '[' && bracketIdentifiers && !bracketUnclosed)) {
                final char close = ch == '[' ? ']' : ch;
                final boolean escapes = switch (ch) {
                    case '\'' -> singleEscapes || ((reading & BLOCK_SCAN_ESCAPE_STRINGS) != 0 && SqlParser.isSqlEscapeStringPrefix(sql, i))
                            || ((reading & BLOCK_SCAN_BYTE_STRINGS) != 0 && SqlParser.isSqlByteStringPrefix(sql, i));
                    case '"' -> doubleEscapes;
                    case '`' -> backslashEscapes;
                    default -> false;
                };
                final int j = ch == '[' && (reading & BLOCK_SCAN_SQLITE) != 0 ? sql.indexOf(close, i + 1)
                        : escapes ? backslashEscapedQuoteEnd(sql, i + 1, close) : skipQuotedIdentifier(sql, i + 1, close);

                if (j >= 0 && j < len) {
                    i = j;
                } else if (lastBlockStart < 0) {
                    return ScanEnd.QUOTE;
                } else if (ch == '\'') { // unterminated: resume right after the quote character, as plain text from now on
                    singleQuoteUnclosed = true;
                } else if (ch == '"') {
                    doubleQuoteUnclosed = true;
                } else if (ch == '`') {
                    backtickUnclosed = true;
                } else {
                    bracketUnclosed = true;
                }
            } else if (ch == '$' && dollarQuotes) {
                final int end = i == dollarBoundary ? SqlParser.dollarQuoteEndAtBoundary(sql, i, h2) : SqlParser.dollarQuoteEnd(sql, i, h2);

                if (end < 0) {
                    return ScanEnd.QUOTE;
                }

                if (end > 0) {
                    dollarBoundary = end;
                    i = end - 1;
                }
            } else if ((ch == '-' && i + 1 < len && sql.charAt(i + 1) == '-' && !(mysqlDashComments && isMySqlNonCommentDashes(sql, i)))
                    || (ch == '#' && hashComments && (lastBlockStart >= 0 || !AbstractQueryBuilder.isMyBatisBindingMarker(sql, i)))
                    || (h2 && ch == '/' && sql.startsWith("//", i))) {
                int lineEnd = i + 1;

                // A bounded walk (not indexOf over the rest of the text) keeps many comment lines linear.
                while (lineEnd < len && sql.charAt(lineEnd) != '\n' && !(carriageReturnEndsLineComment && sql.charAt(lineEnd) == '\r')) {
                    lineEnd++;
                }

                if (lineEnd >= len) {
                    return ScanEnd.LINE_COMMENT;
                }

                i = lineEnd;
            } else if (ch == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                final int commentEnd = nestedComments ? nestedBlockCommentEnd(sql, i + 2) : sql.indexOf("*/", i + 2);

                if (commentEnd < 0) {
                    return ScanEnd.BLOCK_COMMENT;
                }

                i = commentEnd + 1;
            }
        }

        return ScanEnd.TEXT;
    }

    /** BigQuery accepts single and double quote characters inside a matching triple-quoted string. */
    private static int tripleQuoteEnd(final String sql, final int start, final char quote) {
        for (int i = start + 3, last = sql.length() - 2; i < last; i++) {
            if (sql.charAt(i) == '\\') {
                i++;
            } else if (sql.charAt(i) == quote && sql.charAt(i + 1) == quote && sql.charAt(i + 2) == quote) {
                return i + 3;
            }
        }

        return -1;
    }

    /**
     * Returns the index just past the PostgreSQL dollar-quoted string ({@code $$...$$} or {@code $tag$...$tag$}) that opens
     * at {@code index}, {@code 0} if none opens there, or {@code -1} if it is never closed. A {@code $} that continues a
     * name ({@code a$$b}) or that is no opening tag ({@code $1}, <code>${x}</code>) opens none. As H2 reads it, a
     * {@code $} after a Unicode space (or another non-ASCII character that cannot be part of a name) opens one, although
     * PostgreSQL would read the two as one name.
     *
     * @param sql the text to scan (must not be {@code null})
     * @param index an index of {@code sql}
     * @return the index just past the closing tag, {@code 0}, or {@code -1}
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     * @throws IndexOutOfBoundsException if {@code index} is negative or not less than {@code sql.length()}
     */
    @Internal
    public static int dollarQuoteEnd(final String sql, final int index) {
        return dollarQuoteEnd(sql, index, false);
    }

    /**
     * Returns the index just past the closing tag of a dollar-quoted literal starting at {@code index},
     * {@code 0} if no dollar quote opens there, or {@code -1} if unterminated.
     *
     * @param sql the text to scan (must not be {@code null})
     * @param index an index of {@code sql}
     * @param h2 if {@code true}, H2's rules: only an untagged {@code $$} that does not continue an H2 name opens a literal;
     *           if {@code false}, PostgreSQL's rules ({@code $$} and {@code $tag$}), widened as described for
     *           {@link #dollarQuoteEnd(String, int)} so that a {@code $} after a Unicode space also opens one
     * @return the index just past the closing tag, {@code 0}, or {@code -1}
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     * @throws IndexOutOfBoundsException if {@code index} is negative or not less than {@code sql.length()}
     */
    @Internal
    public static int dollarQuoteEnd(final String sql, final int index, final boolean h2) {
        N.checkArgNotNull(sql, cs.sql);

        return sql.charAt(index) == '$' ? SqlParser.dollarQuoteEnd(sql, index, h2) : 0;
    }

    /**
     * Returns a predicate matching {@code '#'} positions in {@code sql} that {@link SqlParser} classifies as
     * SQL Server temporary-table identifiers (evaluated in synthetic {@code FROM} context) rather than MySQL
     * hash comments.
     *
     * @param sql the SQL fragment to inspect (must not be {@code null})
     * @return predicate accepting a zero-based index into {@code sql}
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     */
    @Internal
    public static IntPredicate hashPrefixedIdentifierMatcher(final String sql) {
        N.checkArgNotNull(sql, cs.sql);
        final int len = sql.length();
        final IntPredicate matcher = SqlParser.hashPrefixedIdentifierMatcher("FROM " + sql, SqlParser.tokenizer().tokenizerConfig());
        return index -> index >= 0 && index < len && matcher.test(index + 5);
    }

    /**
     * Quote boundaries for one subquery fragment. Alias detection and raw binding checks use
     * the same conventions as the builder, including escape strings and Oracle literals.
     * Create a separate instance for each fragment and scan it on one thread.
     */
    @Internal
    public static final class QuotedRegions {
        private final String sql;
        private final SqlParser.QuoteScanMemo quotes;
        private BitSet arrayBrackets;

        /**
         * Reports whether a bracket starts a spaced array constructor or a grouped array subscript.
         * All such positions, including those following comments, are indexed once per scan.
         *
         * @param opening the source offset of the bracket
         * @return whether this bracket belongs to an array expression
         */
        public boolean isExpressionArrayBracket(final int opening) {
            if (arrayBrackets == null) {
                arrayBrackets = SqlParser.expressionArrayBrackets(sql);
            }
            return opening >= 0 && arrayBrackets.get(opening);
        }

        /**
         * Starts a scan of {@code sql}.
         *
         * <p><b>Usage Examples</b></p>
         * <pre>{@code
         * QueryUtil.QuotedRegions quotes = new QueryUtil.QuotedRegions("'ok'");
         * quotes.closingIndex(0, false, false);   // 3
         * }</pre>
         *
         * @param sql the text to scan
         * @throws IllegalArgumentException if {@code sql} is {@code null}
         */
        public QuotedRegions(final String sql) {
            N.checkArgNotNull(sql, cs.sql);
            this.sql = sql;
            quotes = SqlParser.quoteMemoFor(sql);
        }

        /**
         * Skips adjacent dollar-quoted literals when looking for clause boundaries. A closing tag
         * allows another literal to begin immediately, even though a name can also contain a dollar sign.
         *
         * @param start the index of the possible opening dollar sign
         * @param h2 whether to recognize only untagged H2 literals
         * @return the exclusive end of the run, zero if none starts here, or -1 if a literal is unterminated
         * @throws IndexOutOfBoundsException if {@code start} is outside the string
         */
        public int dollarQuoteRunEnd(final int start, final boolean h2) {
            return sql.charAt(start) == '$' ? SqlParser.dollarQuoteRunEnd(sql, start, h2) : 0;
        }

        /**
         * Skips adjacent complete dollar-quoted literals when checking raw parameter markers.
         * An unmatched tag leaves the following text visible to the binding check.
         *
         * @param start the index of the possible opening dollar sign
         * @return the exclusive end of the last complete literal or zero if none starts here
         * @throws IndexOutOfBoundsException if {@code start} is outside the string
         */
        public int completeDollarQuoteRunEnd(final int start) {
            return sql.charAt(start) == '$' ? SqlParser.parameterDollarQuoteRunEnd(sql, start, quotes, true) : 0;
        }

        /**
         * Finds the inclusive end of a quoted region. Doubled quotes escape the delimiter,
         * and a standalone PostgreSQL {@code E} prefix always enables backslash escapes.
         *
         * <p><b>Usage Examples</b></p>
         * <pre>{@code
         * QueryUtil.QuotedRegions quotes = new QueryUtil.QuotedRegions("q'[it's]'");
         * quotes.closingIndex(1, false, true);    // 8, the end of the Oracle literal
         * quotes.closingIndex(1, false, false);   // 5, the apostrophe in it's
         * }</pre>
         *
         * @param open the index of an apostrophe, double quote or backtick following any prefix
         * @param backslashEscapes whether to honor backslash escapes in ordinary quoted text
         * @param oracleQuotes whether to recognize Oracle alternative quoting as in {@link ParsedSql}
         * @return the closing quote index, or {@code sql.length()} for an unterminated region
         * @throws IllegalArgumentException if the indexed character is not a supported quote
         * @throws IndexOutOfBoundsException if {@code open} is outside the string
         */
        public int closingIndex(final int open, final boolean backslashEscapes, final boolean oracleQuotes) {
            final char quote = sql.charAt(open);
            if (quote != '\'' && quote != '"' && quote != SK._BACKTICK) {
                throw new IllegalArgumentException("Expected an opening quote at index " + open);
            }

            final boolean escapes = backslashEscapes || quote == '\'' && SqlParser.isSqlEscapeStringPrefix(sql, open);
            return oracleQuotes && quote == '\'' ? SqlParser.parameterQuotedRegionEnd(sql, open, escapes, quotes)
                    : SqlParser.quotedTokenEndIndex(sql, open + 1, quote, escapes);
        }
    }

    /**
     * Whether {@code sql} contains a lone {@code '\r'} (not part of a {@code "\r\n"} pair) before {@code limit}.
     * A CRLF pair ends a line comment at the same effective position under both line-ending rules.
     * The block-comment scan can stop at the last possible opener. Other callers inspect the whole text.
     */
    static boolean hasLoneCarriageReturn(final String sql, final int limit) {
        final int len = sql.length();

        final int end = Math.max(0, Math.min(limit, len));

        for (int i = sql.indexOf('\r', 0, end); i >= 0; i = sql.indexOf('\r', i + 1, end)) {
            if (i + 1 >= len || sql.charAt(i + 1) != '\n') {
                return true;
            }
        }

        return false;
    }

    /**
     * Whether {@code sql} holds a {@code --} that MySQL/MariaDB would not read as a comment start (see
     * {@link #isMySqlNonCommentDashes(String, int)}); without one, the MySQL dash reading equals the default reading.
     */
    static boolean hasDashesNotStartingMySqlComment(final String sql) {
        for (int i = sql.indexOf("--"); i >= 0; i = sql.indexOf("--", i + 1)) {
            if (isMySqlNonCommentDashes(sql, i)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Whether the {@code --} at {@code index} is plain text to MySQL/MariaDB, which start a comment there only before ASCII
     * whitespace, a control character or the end of the text (the rule of {@code AbstractQueryBuilder}'s MySQL lexer).
     */
    private static boolean isMySqlNonCommentDashes(final String sql, final int index) {
        return index + 2 < sql.length() && sql.charAt(index + 2) > ' ' && sql.charAt(index + 2) != 0x7F;
    }

    /**
     * Returns the index of the closing star-slash of a block comment whose body starts at {@code fromIndex}, counting each
     * nested {@code /*} as another level (PostgreSQL, SQL Server and H2 nest block comments), or {@code -1} if the comment
     * never closes.
     *
     * @param sql the SQL text containing the comment (must not be {@code null})
     * @param fromIndex the position immediately after the opening slash-star; a position at or past the end of
     *        {@code sql} leaves the comment unterminated
     * @return the index of the outer closing star, or {@code -1} for an unterminated comment
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     * @throws IndexOutOfBoundsException if {@code fromIndex} is negative
     */
    @Internal
    public static int nestedBlockCommentEnd(final String sql, final int fromIndex) {
        N.checkArgNotNull(sql, cs.sql);

        if (fromIndex < 0) {
            throw new IndexOutOfBoundsException("fromIndex must not be negative: " + fromIndex);
        }

        int depth = 1;

        // A past-the-end index, even Integer.MAX_VALUE, must not overflow the lookahead check.
        for (int i = fromIndex, last = sql.length() - 1; i < last; i++) {
            final char ch = sql.charAt(i);

            if (ch == '/' && sql.charAt(i + 1) == '*') {
                depth++;
                i++;
            } else if (ch == '*' && sql.charAt(i + 1) == '/') {
                if (--depth == 0) {
                    return i;
                }

                i++;
            }
        }

        return -1;
    }

    /**
     * Terminates a trailing SQL line comment before a renderer appends a separator, keyword, or closing parenthesis.
     * Quoted text and block comments are skipped using the query builder's default lexical rules.
     * Complete fragments are checked with both standard and backslash-escaped string literals;
     * PostgreSQL {@code E'...'} literals retain their escape semantics in both readings. PostgreSQL dollar-quoted strings
     * are read both as quoted text and as plain text ({@code $$'$$ -- c} gets a newline). Additional readings cover
     * Oracle alternative quotes, BigQuery triple quotes, and CockroachDB byte strings. H2 {@code //} comments are
     * only recognized by dialect-aware builders and {@link DynamicQuery}.
     * This helper does not validate the SQL or change a fragment whose final line is outside a comment under every reading.
     *
     * <p><b>Usage Examples</b></p>
     * <pre>{@code
     * QueryUtil.terminateLineComment("id -- key");   // "id -- key\n"
     * QueryUtil.terminateLineComment("'--'");        // "'--'"
     * }</pre>
     *
     * @param sql the non-null SQL fragment to compose with generated syntax
     * @return {@code sql}, or {@code sql} followed by a newline when it ends inside a {@code --} or {@code #} comment
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     */
    @Internal
    public static String terminateLineComment(final String sql) {
        N.checkArgNotNull(sql, cs.sql);

        // The dialect-neutral endsInsideLineComment(String, boolean) used here never reads "//" as a comment (only an H2
        // builder does), so it can answer true only for a region opened by "--" or "#": a fragment without "--" and '#'
        // cannot end inside a line comment and never needs the multi-reading scan. Testing "--" rather than a single
        // '-' keeps date literals, negative numbers and subtraction on the fast path.
        if (sql.indexOf("--") < 0 && sql.indexOf('#') < 0) {
            return sql;
        }

        return AbstractQueryBuilder.endsInsideLineComment(sql, false) ? sql + '\n' : sql;
    }

    /**
     * Returns the ascending offsets of the positional bindings counted by {@link ParsedSql#parameterCount()}.
     * Offsets include leading whitespace in {@code sql}. The parser skips quoted question marks, comments
     * and the PostgreSQL JSON existence operator. Unrecognized statement types have no bindings.
     *
     * <p><b>Usage example</b></p>
     * <pre>{@code
     * String sql = "  SELECT '?', ?, doc ? 'key', ?";
     * int[] offsets = QueryUtil.positionalParameterOffsets(sql); // [14, 30]
     * }</pre>
     *
     * @param sql the non-blank SQL text to scan
     * @return a fresh array of offsets into {@code sql} (empty if it carries no positional placeholder)
     * @throws IllegalArgumentException if {@code sql} is {@code null}, empty, or blank, or is a recognized data operation
     *         statement that mixes parameter styles, contains malformed placeholder text or has an ambiguous {@code #} line (see {@link ParsedSql})
     * @throws IllegalStateException if the placeholders cannot be aligned back onto {@code sql} (defensive; not expected)
     */
    @Internal
    public static int[] positionalParameterOffsets(final String sql) {
        final ParsedSql parsedSql = ParsedSql.parse(sql);
        final int[] offsets = parsedSql.positionalParameterOffsets();
        if (sql == parsedSql.originalSql()) {
            return offsets;
        }

        // ParsedSql offsets refer to the trimmed text: add back the leading whitespace String.trim() dropped.
        int leadingWhitespace = 0;

        while (leadingWhitespace < sql.length() && sql.charAt(leadingWhitespace) <= ' ') {
            leadingWhitespace++;
        }

        if (!sql.startsWith(parsedSql.originalSql(), leadingWhitespace)) {
            throw new IllegalStateException("The parsed text does not match the raw text: " + sql);
        }

        if (leadingWhitespace > 0) {
            for (int i = 0; i < offsets.length; i++) {
                offsets[i] += leadingWhitespace;
            }
        }

        return offsets;
    }

    /**
     * Returns the index of the delimiter closing the quoted identifier that starts at {@code fromIndex},
     * or {@code text.length()} when the identifier is unterminated. A doubled delimiter is an escaped
     * delimiter and does not close the region.
     *
     * @param text the text being scanned
     * @param fromIndex the index of the first character inside the quoted identifier
     * @param closingQuote the delimiter that closes the region
     * @return the index of the closing delimiter, or {@code text.length()} if there is none
     */
    private static int skipQuotedIdentifier(final String text, final int fromIndex, final char closingQuote) {
        return SqlParser.quotedTokenEndIndex(text, fromIndex, closingQuote, false);
    }

    /**
     * Returns a mapping of column names to property names for the specified entity class.
     * The map includes variations of column names in lowercase and uppercase for case-insensitive lookups.
     * An explicitly declared column spelling takes precedence over a generated case-folded variation,
     * so distinct quoted columns such as {@code code} and {@code CODE} retain their exact mappings.
     * Only properties whose effective metadata exposes a column name (i.e.
     * {@link PropInfo#columnName} is present) are included. Metadata resolution also honors
     * {@link NonColumn} and {@link Table#columnFields()}/{@link Table#nonColumnFields()}, so an
     * otherwise annotated property excluded by the table mapping is not added.
     *
     * <p>This method is useful when you need to map database result set columns back to entity properties,
     * especially when dealing with case-insensitive database systems or when column names don't match
     * the exact case in your code.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Given an entity class with @Column annotations
     * ImmutableMap<String, String> columnToProp = QueryUtil.columnToPropNameMap(User.class);
     *
     * // If User has @Column("User_Name") on property "userName":
     * String propName  = columnToProp.get("User_Name");   // "userName" (looked up by original column name)
     * String propName2 = columnToProp.get("USER_NAME");   // "userName" (looked up by uppercase variant)
     * String propName3 = columnToProp.get("user_name");   // "userName" (looked up by lowercase variant)
     * }</pre>
     *
     * @param entityClass the entity class to analyze (must not be {@code null})
     * @return an immutable map of column names (including upper- and lower-case variations) to property names, or an
     *         empty immutable map if {@code entityClass} is a {@link Map} type
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is neither a {@link Map} type nor a valid
     *         entity bean class, or if an expanded sub-entity is not a valid entity bean class or declares an invalid
     *         {@code @Table} alias (containing a line break, malformed {@code AS} prefix, or invalid identifier quotes)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    @Internal
    public static ImmutableMap<String, String> columnToPropNameMap(final Class<?> entityClass) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        // Map types have no entity metadata, as in propToColumnNameMap and propToColumnInfoMap.
        if (Map.class.isAssignableFrom(entityClass)) {
            return ImmutableMap.empty();
        }

        final AtomicReference<ImmutableMap<String, String>> cache = metadataFor(entityClass).columnToPropNameMap;
        ImmutableMap<String, String> result = cache.get();

        if (result == null) {
            // ParserUtil may run user constructors or class initializers while holding its metadata lock. Build without
            // a query-cache lock (computeIfAbsent would hold this class's bin lock) so a callback into this method cannot
            // reverse the lock order or fail as a recursive update. Racing cold builds may duplicate work, but every
            // caller receives the published winner, and a failed build publishes nothing.
            final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);
            final Table tableAnno = entityClass.getAnnotation(Table.class);
            final Set<String> columnFields = fieldSet(tableAnno, Table::columnFields);
            final Set<String> nonColumnFields = fieldSet(tableAnno, Table::nonColumnFields);
            Map<String, String> map = null;

            // An exact spelling always replaces an earlier folded alias. A later alias never
            // replaces an exact spelling, so each field's column metadata need only be checked once.
            for (final PropInfo propInfo : entityInfo.propInfoList) {
                if (propInfo.columnName.isPresent() && !isNonColumn(columnFields, nonColumnFields, propInfo)) {
                    if (map == null) {
                        map = N.newHashMap(entityInfo.propInfoList.size() * 3);
                    }
                    final String columnName = propInfo.columnName.get();
                    map.put(columnName, propInfo.name);
                    map.putIfAbsent(columnName.toLowerCase(Locale.ROOT), propInfo.name);
                    map.putIfAbsent(columnName.toUpperCase(Locale.ROOT), propInfo.name);
                }
            }

            final ImmutableMap<String, String> built = map == null ? ImmutableMap.empty() : ImmutableMap.wrap(map);
            final ImmutableMap<String, String> cached = cache.compareAndExchange(null, built);
            result = cached == null ? built : cached;
        }

        return result;
    }

    /**
     * Returns a mapping of property names to column names for the specified entity class using the given naming policy.
     * This method handles nested properties and respects {@code @Table} annotations for column field configurations.
     *
     * <p>The naming policy determines how property names are converted to column names when no explicit
     * {@code @Column} annotation is present. For sub-entity properties (bean or bean-collection properties not
     * marked with {@code @Column}), the method recursively builds mappings with dot notation up to
     * {@code abacus.query.maxNestedPropDepth} bean hops (default: 2, minimum: 1): a nested property like
     * {@code "address.street"} resolves to a value of the form {@code "<sub-table-alias-or-name>.<column>"}
     * (e.g. {@code "addr.street"} when the {@code Address} entity declares an alias {@code "addr"}). A bean-typed
     * property annotated with {@code @Column} (for example, a JSON column) is treated as a plain column: it maps to
     * its own column name and is not expanded into nested paths. The sub-entity property itself (such as
     * {@code "address"}) has no entry. A nested path that would revisit a class already being expanded (a cyclic
     * reference, such as a {@code parent} property of the entity's own type) is left out, and a nested column mapping
     * that is not a single unqualified identifier (an explicitly qualified {@code @Column("x.q")}, for one) is used as
     * written, without the sub-table prefix.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Build property-to-column mapping with SNAKE_CASE naming policy
     * ImmutableMap<String, String> propToColumn = QueryUtil.propToColumnNameMap(User.class, NamingPolicy.SNAKE_CASE);
     *
     * // If User has property "firstName" without @Column annotation:
     * String columnName = propToColumn.get("firstName");   // "first_name"
     *
     * // With SCREAMING_SNAKE_CASE naming policy
     * ImmutableMap<String, String> propToColumnUpper =
     *     QueryUtil.propToColumnNameMap(User.class, NamingPolicy.SCREAMING_SNAKE_CASE);
     * String upperColumn = propToColumnUpper.get("firstName");   // "FIRST_NAME"
     * }</pre>
     *
     * @param entityClass the entity class to analyze (must not be {@code null})
     * @param namingPolicy the naming policy to use for column name conversion. If {@code null}, defaults to {@code NamingPolicy.SNAKE_CASE}.
     * @return an immutable map of property names to column names, or an empty immutable map if {@code entityClass} is a {@link Map} type
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, is neither a {@link Map} type nor a valid
     *         entity bean class, or if an expanded sub-entity is not a valid entity bean class or declares an invalid
     *         {@code @Table} alias (containing a line break, malformed {@code AS} prefix, or invalid identifier quotes)
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    @Internal
    public static ImmutableMap<String, String> propToColumnNameMap(final Class<?> entityClass, final NamingPolicy namingPolicy) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        if (Map.class.isAssignableFrom(entityClass)) {
            return ImmutableMap.empty();
        }

        return propToColumnNameMap(metadataFor(entityClass), entityClass, namingPolicy == null ? NamingPolicy.SNAKE_CASE : namingPolicy);
    }

    /**
     * Returns the cached {@link #propToColumnNameMap(Class, NamingPolicy)} result for a non-{@code Map} entity class and
     * a non-{@code null} naming policy, building and publishing it on first use.
     */
    private static ImmutableMap<String, String> propToColumnNameMap(final ClassMetadata metadata, final Class<?> entityClass, final NamingPolicy namingPolicy) {
        final int slot = namingPolicy.ordinal();
        final AtomicReferenceArray<ImmutableMap<String, String>> cache = metadata.propColumnNameMaps;
        final ImmutableMap<String, String> cached = cache.get(slot);

        if (cached != null) {
            return cached;
        }

        // ParserUtil may run user constructors or class initializers while holding its metadata lock.
        // Build without a query-cache lock so a callback into this method cannot reverse the lock order.
        // A failed build publishes nothing.
        final ImmutableMap<String, String> result = buildPropColumnNameMap(entityClass, namingPolicy, null, MAX_NESTED_PROP_DEPTH);

        // Racing cold builds may duplicate work, but every caller receives the completed published winner.
        return cache.compareAndSet(slot, null, result) ? result : cache.get(slot);
    }

    /**
     * Builds the property-name-to-column-name map of {@link #propToColumnNameMap(Class, NamingPolicy)}: nested bean
     * properties are expanded into dot-notation entries only while {@code remainingNestedPropDepth} is positive, and
     * never into a class already on the recursion stack (a cyclic reference).
     *
     * @param entityClass the entity class to analyze
     * @param namingPolicy the naming policy used to derive column names for properties without an explicit column name
     * @param registeringClasses the classes already on the recursion stack (the callers of this recursive call), or
     *        {@code null} for a top-level call
     * @param remainingNestedPropDepth the number of further nested bean hops to expand
     * @return an immutable map of property names to column names
     * @throws IllegalArgumentException if metadata inspection rejects {@code entityClass} as an entity bean class
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    private static ImmutableMap<String, String> buildPropColumnNameMap(final Class<?> entityClass, final NamingPolicy namingPolicy,
            final Set<Class<?>> registeringClasses, final int remainingNestedPropDepth) {
        final Table tableAnno = entityClass.getAnnotation(Table.class);
        final Set<String> columnFields = fieldSet(tableAnno, Table::columnFields);
        final Set<String> nonColumnFields = fieldSet(tableAnno, Table::nonColumnFields);
        final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);
        // Flat entities need one entry per property. Only nested paths can expand that count.
        final Map<String, String> propColumnNameMap = N.newHashMap(entityInfo.propInfoList.size());
        Set<Class<?>> childAncestors = null;

        for (final PropInfo propInfo : entityInfo.propInfoList) {
            if (isNonColumn(columnFields, nonColumnFields, propInfo)) {
                continue;
            }

            if (propInfo.columnName.isPresent()) {
                propColumnNameMap.put(propInfo.name, propInfo.columnName.get());
            } else if (propInfo.isSubEntity) {
                // A bean marked @Column is a plain column (e.g. JSON), so only inspect types that
                // the metadata explicitly classifies as nested entities.
                if (remainingNestedPropDepth <= 0) {
                    continue;
                }

                final Class<?> childClass = (propInfo.type.isCollection() ? propInfo.type.elementType() : propInfo.type).javaType();

                if (childClass == entityClass || (registeringClasses != null && registeringClasses.contains(childClass))) {
                    continue;
                }

                // All siblings have the same ancestors. Descendants extend their own copy on demand,
                // so each level needs one set even when it expands many nested properties.
                if (childAncestors == null) {
                    if (registeringClasses == null) {
                        childAncestors = Set.of(entityClass);
                    } else {
                        childAncestors = new HashSet<>(registeringClasses);
                        childAncestors.add(entityClass);
                    }
                }

                final Map<String, String> subColumns = buildPropColumnNameMap(childClass, namingPolicy, childAncestors, remainingNestedPropDepth - 1);

                if (!subColumns.isEmpty()) {
                    final String qualifier = AbstractQueryBuilder.tableAliasOrName(childClass, namingPolicy);

                    for (final Map.Entry<String, String> entry : subColumns.entrySet()) {
                        final String column = entry.getValue();
                        propColumnNameMap.put(propInfo.name + SK.PERIOD + entry.getKey(),
                                isUnqualifiedColumnName(column) ? qualifier + SK.PERIOD + column : column);
                    }
                }
            } else {
                propColumnNameMap.put(propInfo.name, AbstractQueryBuilder.normalizeColumnName(propInfo.name, namingPolicy));
            }
        }

        if (N.isEmpty(propColumnNameMap)) {
            return ImmutableMap.empty();
        }

        return ImmutableMap.wrap(propColumnNameMap);
    }

    /**
     * Returns the property names to be used for INSERT operations on the given entity instance.
     * This method considers ID fields and excludes non-insertable properties ({@code @ReadOnly}, read-only ID
     * ({@code @ReadOnlyId}), non-column and sub-entity properties).
     *
     * <p>The method intelligently handles ID fields:</p>
     * <ul>
     *   <li>If all ID fields have default values (e.g. {@code 0} for primitive numeric types,
     *       {@code null} for reference types) as determined by {@link SqlBuilder#isDefaultIdPropValue(Object)},
     *       they are excluded from the result.</li>
     *   <li>If any ID field has a non-default value, all insertable properties including IDs are returned.</li>
     *   <li>This allows both auto-generated IDs and manually-assigned IDs to work correctly.</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User();
     * user.setName("John");
     * user.setEmail("john@example.com");
     * // user.id is at its default value (e.g. null for Long, 0 for long primitive)
     * // so the "id" property will be excluded.
     *
     * Collection<String> insertProps = QueryUtil.insertPropNames(user, null);
     * // Returns: ["name", "email", ...] (excludes "id" since it has default value)
     *
     * // With excluded properties
     * Set<String> excluded = N.asSet("email");
     * Collection<String> filteredProps = QueryUtil.insertPropNames(user, excluded);
     * // Returns: ["name", ...] (excludes both "id" and "email")
     * }</pre>
     *
     * @param entity the entity instance to analyze (must not be {@code null})
     * @param excludedPropNames set of property names to exclude from the result (nullable; {@code null} or empty means no exclusions)
     * @return an immutable list of property names suitable for INSERT operations
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or its class is not a valid entity bean class
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @throws RuntimeException if reading an ID property of {@code entity} or invoking its getter fails
     */
    @Internal
    public static ImmutableList<String> insertPropNames(final Object entity, final Set<String> excludedPropNames) {
        return insertPropNames(entity, excludedPropNames, null);
    }

    /**
     * Optionally records the ID values read while choosing the property list, in ID metadata order. The list
     * can be shorter than the composite ID, since one assigned component suffices to keep every component.
     */
    static ImmutableList<String> insertPropNames(final Object entity, final Set<String> excludedPropNames, final List<Object> readIdValues) {
        N.checkArgNotNull(entity, cs.entity);

        final Class<?> entityClass = entity.getClass();
        final ClassMetadata metadata = metadataFor(entityClass);

        // Resolve the ID PropInfo array once per class (cached); on subsequent calls this
        // is just a value read instead of repeated reflective BeanInfo.getPropInfo lookups.
        // The array mirrors idPropNames(entityClass) order and may contain null
        // elements where an id name does not resolve, exactly as the original per-call code.
        PropInfo[] idPropInfos = metadata.idPropInfos.get();

        if (idPropInfos == null) {
            // Resolve outside any cache lock, then publish the winner: ParserUtil may run a user constructor holding its
            // metadata lock, and that constructor may call back into this method (see columnToPropNameMap).
            final BeanInfo entityInfo = ParserUtil.getBeanInfo(entityClass);
            final Collection<String> idPropNames = entityInfo.idPropNameList;
            final PropInfo[] resolved = new PropInfo[idPropNames.size()];
            int i = 0;

            for (final String idPropName : idPropNames) {
                resolved[i++] = entityInfo.getPropInfo(idPropName);
            }

            final PropInfo[] cached = metadata.idPropInfos.compareAndExchange(null, resolved);
            idPropInfos = cached == null ? resolved : cached;
        }

        // Determine the base property names based on whether ID fields have default values.
        // val[2] includes ID fields, val[3] excludes them.
        int baseSlot = 2;

        if (idPropInfos.length > 0) {
            boolean allDefault = true;

            for (final PropInfo propInfo : idPropInfos) {
                final Object propValue = propInfo == null ? null : propInfo.getPropValue(entity);

                if (readIdValues != null) {
                    readIdValues.add(propValue);
                }

                if (!AbstractQueryBuilder.isDefaultIdPropValue(propValue)) {
                    allDefault = false;
                    break;
                }
            }

            if (allDefault) {
                baseSlot = 3;
            }
        }

        return filteredPropNames(metadata, entityClass, baseSlot, excludedPropNames);
    }

    /**
     * Returns the property names to be used for INSERT operations on the given entity class.
     * This method returns all insertable properties (including writable ID fields) excluding those specified in {@code excludedPropNames}.
     * {@code @ReadOnly} and read-only ID ({@code @ReadOnlyId}) properties, as well as properties excluded from column
     * mapping and sub-entity properties, are never insertable.
     *
     * <p>Unlike the instance-based version, this method does not check for default ID values since no
     * entity instance is provided. It returns all insertable properties including IDs.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get all insertable property names for a class
     * Collection<String> insertProps = QueryUtil.insertPropNames(User.class, null);
     * // Returns: ["id", "name", "email", "createdDate", ...]
     *
     * // Exclude specific properties
     * Set<String> excluded = N.asSet("createdDate", "updatedDate");
     * Collection<String> filteredProps = QueryUtil.insertPropNames(User.class, excluded);
     * // Returns: ["id", "name", "email", ...]
     * }</pre>
     *
     * @param entityClass the entity class to analyze (must not be {@code null})
     * @param excludedPropNames set of property names to exclude from the result (nullable; {@code null} or empty means no exclusions)
     * @return an immutable list of property names suitable for INSERT operations
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    @Internal
    public static ImmutableList<String> insertPropNames(final Class<?> entityClass, final Set<String> excludedPropNames) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        return filteredPropNames(metadataFor(entityClass), entityClass, 2, excludedPropNames);
    }

    /**
     * Returns the property names to be used for SELECT operations on the given entity class.
     * This method can optionally include sub-entity properties for nested object retrieval.
     *
     * <p>When {@code includeSubEntityProperties} is {@code true}, the method returns nested properties using
     * dot notation (e.g., {@code "address.street"}). This is useful for building SELECT statements
     * that need to retrieve data for nested entity relationships. A sub-entity excluded by the parent's
     * {@code @Table} column configuration or non-column metadata contributes no nested properties. A sub-entity
     * property itself (such as {@code "address"}) is never listed: it is omitted when {@code includeSubEntityProperties}
     * is {@code false}, and only its nested properties are listed when it is {@code true}: the sub-entity's own
     * non-sub-entity properties, one level deep, and none for a sub-entity property of the entity's own type (a cyclic path).</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get top-level properties only
     * Collection<String> selectProps = QueryUtil.selectPropNames(User.class, false, null);
     * // Returns: ["id", "name", "email", ...]
     *
     * // Include sub-entity properties (e.g., nested Address)
     * Collection<String> allProps = QueryUtil.selectPropNames(User.class, true, null);
     * // Returns: ["id", "name", "email", "address.street", "address.city", ...]
     *
     * // Exclude specific properties
     * Set<String> excluded = N.asSet("email");
     * Collection<String> filteredProps = QueryUtil.selectPropNames(User.class, false, excluded);
     * // Returns: ["id", "name", ...]
     * }</pre>
     *
     * @param entityClass the entity class to analyze (must not be {@code null})
     * @param includeSubEntityProperties {@code true} to include nested entity properties, {@code false} for top-level only
     * @param excludedPropNames set of property names to exclude (nullable). When sub-entity properties
     *        are included, excluding a root such as {@code "address"} also excludes descendants such as
     *        {@code "address.street"}. A {@link SortedSet} applies its ordering to both complete names and
     *        their ancestors. Other sets match nested paths by exact spelling and ignore {@code null} entries.
     *        Top-level-only selection uses the supplied set's {@link Set#contains(Object)} semantics.
     * @return an immutable list of property names suitable for SELECT operations
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    @Internal
    public static ImmutableList<String> selectPropNames(final Class<?> entityClass, final boolean includeSubEntityProperties,
            final Set<String> excludedPropNames) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        return filteredPropNames(metadataFor(entityClass), entityClass, includeSubEntityProperties ? 0 : 1, excludedPropNames);
    }

    /** Whether {@code names} is of a type known to look names up by exact spelling, so that no copy is needed for that. */
    private static boolean comparesNamesExactly(final Set<String> names) {
        final Class<?> setClass = names.getClass();

        return setClass == HashSet.class || setClass == LinkedHashSet.class || setClass == IMMUTABLE_SET_CLASS || setClass == SMALL_IMMUTABLE_SET_CLASS;
    }

    // The classes of Set.of(...) and Set.copyOf(...).
    private static final Class<?> IMMUTABLE_SET_CLASS = Set.of().getClass();
    private static final Class<?> SMALL_IMMUTABLE_SET_CLASS = Set.of("").getClass();

    /** Keep the cached list and the builders' identity-based fast paths when no exclusion matches. */
    private static ImmutableList<String> filteredPropNames(final ClassMetadata metadata, final Class<?> entityClass, final int slot,
            final Set<String> excludedPropNames) {
        final ImmutableList<String> names = getNoExclusionPropNames(metadata, entityClass, slot);
        if (N.isEmpty(excludedPropNames) || names.isEmpty()) {
            return names;
        }

        // Only the expanded SELECT list admits ancestor exclusions, which match by exact spelling unless the set is sorted.
        final boolean nested = slot == 0;
        final Set<String> exclusions = !nested || excludedPropNames instanceof SortedSet || comparesNamesExactly(excludedPropNames) ? excludedPropNames
                : new HashSet<>(excludedPropNames);
        List<String> result = null;
        for (int i = 0, size = names.size(); i < size; i++) {
            final String name = names.get(i);
            if (nested ? isExcludedPath(name, exclusions) : exclusions.contains(name)) {
                if (result == null) {
                    result = new ArrayList<>(size - 1);
                    for (int j = 0; j < i; j++) {
                        result.add(names.get(j));
                    }
                }
            } else if (result != null) {
                result.add(name);
            }
        }
        if (result == null) {
            return names;
        }
        return result.isEmpty() ? ImmutableList.empty() : ImmutableList.wrap(result);
    }

    private static boolean isExcludedPath(final String name, final Set<String> exclusions) {
        if (exclusions.contains(name)) {
            return true;
        }
        for (int dot = name.indexOf(SK._PERIOD); dot >= 0; dot = name.indexOf(SK._PERIOD, dot + 1)) {
            if (exclusions.contains(name.substring(0, dot))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the property names to be used for SELECT operations on the given entity instance.
     * This is an instance-based convenience overload that derives the entity class via
     * {@code entity.getClass()} and delegates to {@link #selectPropNames(Class, boolean, Set)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * User user = new User();
     * Collection<String> selectProps = QueryUtil.selectPropNames(user, false, null);
     * // Returns: ["id", "name", "email", ...]
     * }</pre>
     *
     * @param entity the entity instance to analyze (must not be {@code null})
     * @param includeSubEntityProperties {@code true} to include nested entity properties, {@code false} for top-level only
     * @param excludedPropNames set of property names to exclude from the result (nullable; {@code null} or empty means no exclusions),
     *        matched as described by {@link #selectPropNames(Class, boolean, Set)} (with sub-entity properties included,
     *        excluding a root such as {@code "address"} also excludes {@code "address.street"})
     * @return an immutable list of property names suitable for SELECT operations
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or its class is not a valid entity bean class
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @see #selectPropNames(Class, boolean, Set)
     */
    @Internal
    public static ImmutableList<String> selectPropNames(final Object entity, final boolean includeSubEntityProperties, final Set<String> excludedPropNames) {
        N.checkArgNotNull(entity, cs.entity);

        return selectPropNames(entity.getClass(), includeSubEntityProperties, excludedPropNames);
    }

    /**
     * Returns the property names to be used for UPDATE operations on the given entity class.
     * This method excludes properties marked as non-updatable. Note that a plain read-write
     * {@code @Id} property is <i>not</i> excluded; only {@code @ReadOnly}/{@code @ReadOnlyId}
     * (read-only) id properties are.
     *
     * <p>Properties are considered non-updatable if they are:</p>
     * <ul>
     *   <li>Annotated with {@code @ReadOnly}, {@code @ReadOnlyId}, or otherwise marked as a read-only id property</li>
     *   <li>Annotated with {@code @NonUpdatable}</li>
     *   <li>Excluded from column mapping (e.g. {@code transient}, annotated with {@code @NonColumn},
     *       or filtered out by the {@code @Table} {@code columnFields}/{@code nonColumnFields} configuration)</li>
     *   <li>Sub-entity properties (bean or bean-collection properties not marked with {@code @Column})</li>
     *   <li>Listed in the {@code excludedPropNames} parameter</li>
     * </ul>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Account declares a plain read-write @Id "id", so it remains updatable.
     * Collection<String> updateProps = QueryUtil.updatePropNames(Account.class, null);
     * // returns ["id", "gui", "emailAddress", "firstName", ...] (a plain @Id is NOT excluded)
     *
     * // Exclude additional properties explicitly.
     * Collection<String> filteredProps = QueryUtil.updatePropNames(Account.class, N.asSet("createTime"));
     * // returns the same list without "createTime"
     * }</pre>
     *
     * @param entityClass the entity class to analyze (must not be {@code null})
     * @param excludedPropNames set of property names to exclude from the result (nullable; {@code null} or empty means no exclusions)
     * @return an immutable list of property names suitable for UPDATE operations
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    @Internal
    public static ImmutableList<String> updatePropNames(final Class<?> entityClass, final Set<String> excludedPropNames) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        return filteredPropNames(metadataFor(entityClass), entityClass, 4, excludedPropNames);
    }

    /**
     * Returns the property names to be used for UPDATE operations on the given entity instance.
     * This is an instance-based convenience overload that derives the entity class via
     * {@code entity.getClass()} and delegates to {@link #updatePropNames(Class, Set)}.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * Account account = new Account();
     * Collection<String> updateProps = QueryUtil.updatePropNames(account, null);
     * // Returns the same names as updatePropNames(Account.class, null)
     * }</pre>
     *
     * @param entity the entity instance to analyze (must not be {@code null})
     * @param excludedPropNames set of property names to exclude from the result (nullable; {@code null} or empty means no exclusions)
     * @return an immutable list of property names suitable for UPDATE operations
     * @throws IllegalArgumentException if {@code entity} is {@code null}, or its class is not a valid entity bean class
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @see #updatePropNames(Class, Set)
     */
    @Internal
    public static ImmutableList<String> updatePropNames(final Object entity, final Set<String> excludedPropNames) {
        N.checkArgNotNull(entity, cs.entity);

        return updatePropNames(entity.getClass(), excludedPropNames);
    }

    /**
     * Returns the ID property names for the specified entity class.
     * ID properties are those annotated with {@code @Id} or {@code @ReadOnlyId} (on the property, or listed in a
     * class-level {@code @Id}/{@code @ReadOnlyId} value), or with a JPA {@code javax.persistence}/{@code jakarta.persistence}
     * {@code @Id}; when no property is marked this way, a property named exactly {@code "id"} whose type is
     * {@code int}/{@code Integer}, {@code long}/{@code Long}, {@code String}, {@code java.sql.Timestamp} or
     * {@code java.util.UUID} is treated as the ID by convention.
     *
     * <p>For entities that mark no ID property and have no conventionally-typed property named
     * {@code "id"}, an empty list is returned.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Get ID property names for an entity with @Id annotation
     * List<String> idFields = QueryUtil.idPropNames(User.class);
     * // Returns: ["id"] for a class with @Id on the "id" property
     *
     * // Composite key example
     * List<String> compositeIds = QueryUtil.idPropNames(OrderItem.class);
     * // Returns: ["orderId", "itemId"] for a composite key entity
     *
     * // Entity without @Id returns empty list
     * List<String> noIds = QueryUtil.idPropNames(LogEntry.class);
     * // Returns: [] (no @Id/@ReadOnlyId and no conventionally-typed property named "id")
     * }</pre>
     *
     * @param entityClass the entity class to analyze (must not be {@code null})
     * @return an immutable list of ID property names, or an empty list if no ID properties are defined
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    @Internal
    @Immutable
    public static ImmutableList<String> idPropNames(final Class<?> entityClass) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        return ParserUtil.getBeanInfo(entityClass).idPropNameList;
    }

    /**
     * Determines whether a property should be excluded from database column mapping.
     * A property is not a column if it's {@code transient}, annotated with {@code @NonColumn}, or excluded by {@code @Table} configuration.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * BeanInfo beanInfo = ParserUtil.getBeanInfo(User.class);
     * PropInfo propInfo = beanInfo.getPropInfo("tempField");
     *
     * // Check if a property is excluded from column mapping
     * Set<String> columnFields = N.asSet("id", "name", "email");
     * Set<String> nonColumnFields = N.emptySet();
     * boolean excluded = QueryUtil.isNonColumn(columnFields, nonColumnFields, propInfo);
     * // Returns true if "tempField" is not in columnFields
     *
     * // Check with nonColumnFields
     * Set<String> nonColumns = N.asSet("tempField", "transientData");
     * boolean excluded2 = QueryUtil.isNonColumn(N.emptySet(), nonColumns, propInfo);
     * // Returns true if "tempField" is in nonColumnFields
     * }</pre>
     *
     * @param columnFields set of field names explicitly included as columns (typically derived from
     *                     {@link Table#columnFields()}; may be {@code null} or empty for no whitelist)
     * @param nonColumnFields set of field names explicitly excluded as columns (typically derived from
     *                        {@link Table#nonColumnFields()}; may be {@code null} or empty for no blacklist)
     * @param propInfo the property information to check (must not be {@code null})
     * @return {@code true} if the property should not be mapped to a database column
     * @throws IllegalArgumentException if {@code propInfo} is {@code null}
     */
    @Internal
    public static boolean isNonColumn(final Set<String> columnFields, final Set<String> nonColumnFields, final PropInfo propInfo) {
        N.checkArgNotNull(propInfo, cs.propInfo);

        return propInfo.isTransient || propInfo.isAnnotationPresent(NonColumn.class) || (N.notEmpty(columnFields) && !columnFields.contains(propInfo.name))
                || (N.notEmpty(nonColumnFields) && nonColumnFields.contains(propInfo.name));
    }

    /** The names one {@code @Table} attribute lists, such as {@code Table::columnFields}; empty without the annotation. */
    static Set<String> fieldSet(final Table tableAnno, final Function<Table, String[]> attribute) {
        final String[] names = tableAnno == null ? N.EMPTY_STRING_ARRAY : attribute.apply(tableAnno);
        return names.length == 0 ? N.emptySet() : N.toSet(names);
    }

    /**
     * Dense lookup of pre-built placeholder strings for the common counts {@code 0..30}.
     * Indexed directly by count so {@link #placeholders(int)} avoids both {@link Integer}
     * boxing and a hash lookup on the hot path; {@code QM_CACHE[i]} equals
     * {@code Strings.repeat("?", i, ", ")}.
     */
    private static final String[] QM_CACHE = new String[31];

    /** Placeholder string for 1000 parameters. {@link #placeholders(int)} cuts smaller counts out of it. */
    private static final String QM_1000 = Strings.repeat("?", 1000, ", ");

    static {
        for (int i = 0; i < QM_CACHE.length; i++) {
            QM_CACHE[i] = Strings.repeat("?", i, ", ");
        }
    }

    /**
     * Generates a string of question marks ({@code ?}) repeated {@code placeholderCount} times with comma-space delimiter ({@code ", "}).
     * This is commonly used for building parameterized SQL queries with multiple placeholders.
     * The strings for 0-30 and 1000 parameters are cached.
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * String placeholders = QueryUtil.placeholders(3);
     * // Returns: "?, ?, ?"
     * String sql = "INSERT INTO users (name, email, age) VALUES (" + placeholders + ")";
     * // Result: "INSERT INTO users (name, email, age) VALUES (?, ?, ?)"
     * }</pre>
     *
     * @param placeholderCount the number of question marks to generate (must not be negative)
     * @return a string containing {@code placeholderCount} question marks separated by {@code ", "}, or empty string if {@code placeholderCount} is 0
     * @throws IllegalArgumentException if {@code placeholderCount} is negative or the result would exceed the
     *         conservative array length limit of {@code Integer.MAX_VALUE - 8} characters
     */
    public static String placeholders(final int placeholderCount) {
        N.checkArgNotNegative(placeholderCount, cs.placeholderCount);

        if (placeholderCount < QM_CACHE.length) {
            return QM_CACHE[placeholderCount];
        }

        if (placeholderCount <= 1000) {
            return QM_1000.substring(0, 3 * placeholderCount - 2); // the whole string, not a copy, for 1000
        }

        final StringBuilder sb = new StringBuilder(checkPlaceholderLength(placeholderCount, 0));
        appendPlaceholders(sb, placeholderCount);
        return sb.toString();
    }

    /**
     * Appends a snapshot of already prepared bind values in iteration order. Internal callers pass
     * independent collections and handle copying of mutable values before calling this method.
     *
     * @param target the destination parameter buffer (must not be {@code null})
     * @param bindings the bindings to append, possibly containing nulls (must not be {@code null})
     * @throws IllegalArgumentException if {@code target} or {@code bindings} is {@code null}
     */
    @Internal
    public static void appendBindings(final List<Object> target, final Collection<?> bindings) {
        N.checkArgNotNull(target, cs.target);
        N.checkArgNotNull(bindings, cs.bindings);

        final int count = bindings.size();
        if (count == 0) {
            return;
        }

        if (count == 1 && bindings instanceof final List<?> single) {
            target.add(single.get(0));
        } else if (target.getClass() == ArrayList.class || target == bindings) {
            // Let ArrayList bulk-copy larger snapshots. Iterating wrapped bindings one at a time
            // avoids a temporary array but is substantially slower for large subqueries.
            target.addAll(bindings);
        } else {
            // An overridden addAll could retain a condition's private storage and mutate it later.
            for (final Object value : bindings) {
                target.add(value);
            }
        }
    }

    /**
     * Ensures {@code target} has enough backing capacity to append {@code additional} elements without repeated growth.
     *
     * @param target the target parameter list (must not be {@code null})
     * @param additional the expected number of elements to append (non-positive values are ignored)
     * @throws IllegalArgumentException if {@code target} is {@code null}
     */
    @Internal
    public static void ensureParameterCapacity(final List<?> target, final long additional) {
        N.checkArgNotNull(target, cs.target);

        if (additional > 0 && target instanceof final ArrayList<?> list && additional <= Integer.MAX_VALUE - list.size()) {
            list.ensureCapacity(list.size() + (int) additional);
        }
    }

    /** Checks a positive count before allocating a buffer or writing a prefix into a clause. */
    static int checkPlaceholderLength(final int count, final long surroundingLength) {
        // The first marker takes one character and every additional marker takes three (", ?").
        final long length = surroundingLength + 3L * count - 2;
        // Reserve the same header margin as the JDK's soft array length limit. In particular,
        // 715,827,883 markers fit in an int but require a backing array of Integer.MAX_VALUE bytes.
        if (length > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("SQL text would exceed the maximum string length for " + count + " placeholders");
        }
        return (int) length;
    }

    /** Appends a positive number of positional markers to a buffer sized by the caller. */
    static void appendPlaceholders(final StringBuilder sb, final int count) {
        if (count < QM_CACHE.length) {
            sb.append(QM_CACHE[count]);
            return;
        }

        // Every prefix ending on a marker is a complete sequence. Copy the final partial block
        // straight from the cached text so large IN lists need no temporary string.
        int remaining = count;
        while (remaining > 1000) {
            sb.append(QM_1000).append(", ");
            remaining -= 1000;
        }
        sb.append(QM_1000, 0, 3 * remaining - 2);
    }

    /**
     * Converts a SQL identifier (a column or property name, optionally qualified such as
     * {@code t.firstName}) with the given naming policy while preserving the leading and trailing
     * underscore runs of every dot-separated segment.
     *
     * <p>{@link NamingPolicy#convert(String)} treats leading and trailing {@code '_'} runs as
     * separators and drops them, which would silently rename a column literally called
     * {@code _id}, {@code _1} or {@code t.__v}. This helper splits the leading and trailing underscore
     * runs off each dot-separated segment, converts what is left with {@code namingPolicy} one segment
     * at a time (so a qualifier never acts as a word boundary of the segment that follows it:
     * {@code acc.Id} renders as {@code acc.id}, not {@code acc._id}), and re-attaches the runs unchanged.
     * An all-underscore identifier or segment is returned as-is. A quoted segment ({@code "..."}, {@code `...`},
     * {@code [...]}, {@code U&"..."}) is returned verbatim, and a dot inside it does not split segments.
     * Internal underscore runs are <i>not</i> preserved: they follow the
     * naming policy (abacus-common 8.0.0 collapses {@code a__b} to {@code a_b} under
     * {@link NamingPolicy#SNAKE_CASE}), because keeping them would defeat snake-to-camel conversion.</p>
     *
     * <p>{@code SqlExpression}, structured conditions and query builders share these conversion rules
     * for plain column names. Builders can write simple {@code SNAKE_CASE} names directly into the SQL
     * buffer without creating an intermediate string. This method itself does not preserve keywords:
     * {@code SqlExpression}, the builders, a {@code SubQuery}'s select list and structured conditions (through
     * {@link #convertPropName(String, NamingPolicy)}) check for registered SQL keywords such as {@code TRUE} first.</p>
     *
     * <p>The text must be an identifier. Conversion treats each segment as a whole and does not tokenize
     * expressions. Whitespace, operators, string literals and comments are converted with
     * the words around them ({@code COUNT(DISTINCT userId)} becomes {@code count(distinct_user_id)} and
     * {@code myJson->>'aB'} becomes {@code my_json_>>'a_b'} under {@code SNAKE_CASE}). A property name that may be an
     * expression must go through {@link #convertPropName(String, NamingPolicy)} instead, which renders such text with
     * the raw-expression token loop ({@link #appendRawExpression}), as {@code SqlExpression} and the builders do.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * QueryUtil.convertIdentifier("firstName", NamingPolicy.SNAKE_CASE);            // "first_name"
     * QueryUtil.convertIdentifier("_firstName", NamingPolicy.SNAKE_CASE);           // "_first_name"
     * QueryUtil.convertIdentifier("firstName_", NamingPolicy.SNAKE_CASE);           // "first_name_"
     * QueryUtil.convertIdentifier("__x", NamingPolicy.SNAKE_CASE);                  // "__x"
     * QueryUtil.convertIdentifier("_firstName", NamingPolicy.SCREAMING_SNAKE_CASE); // "_FIRST_NAME"
     * QueryUtil.convertIdentifier("_1", NamingPolicy.SNAKE_CASE);                   // "_1"
     * QueryUtil.convertIdentifier("__", NamingPolicy.SNAKE_CASE);                   // "__" (all underscores, returned as-is)
     * QueryUtil.convertIdentifier("t.__v", NamingPolicy.SNAKE_CASE);                // "t.__v" (runs preserved per segment)
     * QueryUtil.convertIdentifier("acc._id", NamingPolicy.SCREAMING_SNAKE_CASE);    // "ACC._ID"
     * QueryUtil.convertIdentifier("acc.Id", NamingPolicy.SNAKE_CASE);               // "acc.id" (segments converted independently)
     * QueryUtil.convertIdentifier("a__b", NamingPolicy.SNAKE_CASE);                 // "a_b" (internal runs follow the policy)
     * QueryUtil.convertIdentifier("t.\"First.Name\"", NamingPolicy.SNAKE_CASE);     // "t.\"First.Name\"" (quoted segment kept)
     * QueryUtil.convertIdentifier("_firstName", NamingPolicy.NO_CHANGE);            // "_firstName"
     * QueryUtil.convertIdentifier("", NamingPolicy.SNAKE_CASE);                     // ""
     * }</pre>
     *
     * <p>Qualified names consisting only of lowercase ASCII letters, digits, non-adjacent underscores, and dots are reused under
     * {@code SNAKE_CASE}, avoiding temporary segment strings when rendering common join predicates such as
     * {@code u.id = a.user_id}. Quoted names whose segments need no conversion also reuse their original string.</p>
     *
     * @param identifier the identifier to convert; {@code null} and empty strings are returned as-is
     * @param namingPolicy the naming policy to apply to the parts between the underscore runs;
     *                     {@code null} and {@link NamingPolicy#NO_CHANGE} return {@code identifier} as-is
     * @return the converted identifier with the leading and trailing underscore runs of every
     *         dot-separated segment preserved
     */
    public static String convertIdentifier(final String identifier, final NamingPolicy namingPolicy) {
        if (Strings.isEmpty(identifier) || namingPolicy == null || namingPolicy == NamingPolicy.NO_CHANGE) {
            return identifier;
        }

        if (namingPolicy == NamingPolicy.SNAKE_CASE) {
            final int change = simpleSnakeCaseChange(identifier, 0, identifier.length());
            if (change == identifier.length()) {
                return identifier;
            }
            if (change >= 0) {
                return appendSimpleSnakeCase(new StringBuilder(identifier.length() + 8), identifier, change).toString();
            }
        }

        final boolean quoted = containsIdentifierQuote(identifier);
        final int dot = quoted ? indexOfQualifyingDot(identifier, 0) : identifier.indexOf('.');
        if (!quoted && dot < 0) {
            return convertIdentifierSegment(identifier, namingPolicy);
        }

        // Convert each dot-separated segment on its own: the policy would treat the qualifier as a word boundary
        // ("acc.Id" -> "acc._id"). The qualifier is converted too, because a condition does not know the declared alias. A
        // mixed-case alias is therefore respelled ("myAcc.id" -> "my_acc.id") and no longer names the declaration.
        return convertQualifiedIdentifier(identifier, namingPolicy, quoted, dot);
    }

    /**
     * Converts the property name of a structured condition (such as {@code Binary}, {@code In} or {@code Between}) with
     * the given naming policy. Such a name may be a plain, possibly qualified identifier or a SQL expression, such as
     * {@code COUNT(DISTINCT userId)} in {@code Filters.gt("COUNT(DISTINCT userId)", 5)}.
     *
     * <p>A name that is shaped like an identifier goes through {@link #convertIdentifier(String, NamingPolicy)}: its
     * dot-separated segments each consist of either a quoted identifier ({@code "..."}, {@code `...`}, {@code [...]},
     * {@code U&"..."}) or a run of characters an unquoted identifier may contain other than {@code '-'}, {@code '@'} and
     * Unicode spaces (letters, digits, {@code _}, {@code $}, {@code #} and other non-ASCII characters) that does not start
     * with {@code $}. Complete dollar-quoted literals, numeric literals such as {@code 0b101}, {@code 0xDeadBeef}
     * and {@code 1.2E3}, and registered SQL keywords such as {@code CURRENT_USER} keep their original text
     * even when every character could occur in an identifier. A name holding a {@code @} variable or a {@code $}
     * marker ({@code @rowNum}, {@code $1}) takes the
     * expression path below, which keeps such tokens verbatim as the builders do (except a SQL Server global
     * temporary-table name starting with {@code ##@}, such as {@code ##@tmp.firstName}, which still goes through
     * {@link #convertIdentifier(String, NamingPolicy)}). Any other
     * name is rendered exactly as {@code SqlExpression.of(propName).toSql(namingPolicy)} renders it: tokenized, with
     * identifiers converted one by one while string literals, function names, recognized SQL keywords and markers are
     * kept, and comments stripped. Converting such a name as one identifier would rewrite its operators, literals and
     * whitespace ({@code convertIdentifier} turns {@code COUNT(DISTINCT userId)} into {@code count(distinct_user_id)}).
     * A {@code '#'} outside quoted text and <code>#{...}</code> markers is kept, together with the text after it,
     * because the dialect is not known here: it can start a SQL Server temporary-table name ({@code COUNT(#t.id)}) or be
     * PostgreSQL's XOR operator ({@code flags # 1}), and only MySQL reads it as a comment.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * QueryUtil.convertPropName("firstName", NamingPolicy.SNAKE_CASE);                 // "first_name"
     * QueryUtil.convertPropName("#temp.firstName", NamingPolicy.SNAKE_CASE);           // "#temp.first_name"
     * QueryUtil.convertPropName("t.\"First Name\"", NamingPolicy.SNAKE_CASE);          // "t.\"First Name\""
     * QueryUtil.convertPropName("COUNT(DISTINCT userId)", NamingPolicy.SNAKE_CASE);    // "COUNT(DISTINCT user_id)"
     * QueryUtil.convertPropName("COALESCE(nickName, 'N/A')", NamingPolicy.SNAKE_CASE); // "COALESCE(nick_name, 'N/A')"
     * QueryUtil.convertPropName("$$HelloWorld$$", NamingPolicy.SNAKE_CASE);            // "$$HelloWorld$$"
     * QueryUtil.convertPropName("0xDE_AD", NamingPolicy.CAMEL_CASE);                   // "0xDE_AD" (digit separators are preserved)
     * QueryUtil.convertPropName("0o_1_755", NamingPolicy.KEBAB_CASE);                  // "0o_1_755" (separator after the radix prefix)
     * QueryUtil.convertPropName("price-tax", NamingPolicy.SNAKE_CASE);                 // "price-tax" (a subtraction)
     * QueryUtil.convertPropName("COUNT(user#id)", NamingPolicy.SNAKE_CASE);            // "COUNT(user#id)"
     * QueryUtil.convertPropName("flagBits # 4", NamingPolicy.SNAKE_CASE);              // "flag_bits # 4"
     * QueryUtil.convertPropName("@rowNum", NamingPolicy.SNAKE_CASE);                   // "@rowNum" (a variable, kept)
     * QueryUtil.convertPropName("CURRENT_USER", NamingPolicy.CAMEL_CASE);              // "CURRENT_USER" (a keyword, kept)
     * QueryUtil.convertPropName("COUNT(DISTINCT userId)", NamingPolicy.NO_CHANGE);     // "COUNT(DISTINCT userId)"
     * }</pre>
     *
     * @param propName the property name or expression to convert; {@code null} and empty strings are returned as-is
     * @param namingPolicy the naming policy to apply; {@code null} and {@link NamingPolicy#NO_CHANGE} return
     *        {@code propName} as-is
     * @return the converted property name
     * @see #convertIdentifier(String, NamingPolicy)
     */
    @Internal
    public static String convertPropName(final String propName, final NamingPolicy namingPolicy) {
        if (Strings.isEmpty(propName) || namingPolicy == null || namingPolicy == NamingPolicy.NO_CHANGE) {
            return propName;
        }

        // These literal delimiters also pass the identifier-shape check. Applying a naming
        // policy to the payload would silently change the value compared by a condition.
        // A registered keyword (CURRENT_USER, DAY_HOUR, DEFAULT) keeps its spelling, as in the builders and SqlExpression.
        if (propName.charAt(0) == '$' && SqlParser.parameterDollarQuoteEnd(propName, 0) == propName.length() || isNumericLiteral(propName)
                || Keywords.TOKENS.contains(propName) || isSqlLiteralKeyword(propName)) {
            return propName;
        }

        if (isIdentifierShaped(propName)) {
            return convertIdentifier(propName, namingPolicy);
        }

        if (propName.indexOf('#') < 0) {
            return SqlExpression.of(propName).toSql(namingPolicy);
        }

        // The '@' of a global temporary table (##@tmp.firstName) does not start a variable.
        if (propName.startsWith("##@") && isIdentifierShaped(propName.substring(3))) {
            return convertIdentifier(propName, namingPolicy);
        }

        // SqlExpression reads '#' as a MySQL comment and would drop the rest of the line (#temp.firstName + 1, flags # 1).
        final SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
        final UnaryOperator<String> converter = word -> Keywords.TOKENS.contains(word) || isSqlLiteralKeyword(word) ? word
                : convertIdentifier(word, namingPolicy);
        final StringBuilder sb = new StringBuilder(propName.length() + 8);
        appendRawExpression(sb, propName, SqlParser.tokenizeExpression(propName, tokenizer, true), tokenizer, false, converter, converter, null,
                (name, nestedNames) -> true, false, false, true);
        return sb.toString();
    }

    /** Check the entire token so digit-led property names such as 0xAccountName still get converted. */
    private static boolean isNumericLiteral(final String token) {
        final char first = token.charAt(0);
        if (!SqlParser.isAsciiDigit(first) && (first != '.' || token.length() < 2 || !SqlParser.isAsciiDigit(token.charAt(1)))) {
            return false;
        }

        // The spelling of a radix prefix matters. MySQL reads 0b101 as a literal and 0B101 as a column name.
        final char prefix = first == '0' && token.length() > 1 ? token.charAt(1) : 0;
        final int radix = switch (prefix) {
            case 'b', 'B' -> 2;
            case 'o', 'O' -> 8;
            case 'x', 'X' -> 16;
            default -> 10;
        };
        if (radix != 10) {
            boolean digit = false;
            for (int i = 2; i < token.length(); i++) {
                final char ch = token.charAt(i);
                // PostgreSQL also allows one separator just after the prefix (0o_1_755).
                // Still require a digit after it, excluding 0x_, 0x__1 and trailing separators.
                if (ch == '_' && (digit || i == 2)) {
                    digit = false;
                } else if (ch < 128 && Character.digit(ch, radix) >= 0) {
                    digit = true;
                } else {
                    return false;
                }
            }
            return digit;
        }

        // Validate separators before removing them for the decimal scanner. Treat 1_E2 as a name.
        final int separator = token.indexOf('_');
        for (int i = separator; i >= 0; i = token.indexOf('_', i + 1)) {
            if (i + 1 == token.length() || !SqlParser.isAsciiDigit(token.charAt(i - 1)) || !SqlParser.isAsciiDigit(token.charAt(i + 1))) {
                return false;
            }
        }
        final String number = separator < 0 ? token : token.replace("_", "");
        return SqlParser.numericLiteralEnd(number, 0, false) == number.length();
    }

    /**
     * Whether {@code name} is a possibly qualified identifier, as {@link #convertPropName(String, NamingPolicy)} describes:
     * every dot-separated segment is one quoted identifier or a run of unquoted identifier characters other than
     * {@code '-'} and Unicode spaces. A quoted identifier that is never closed swallows the rest of the name, as
     * {@link #indexOfQualifyingDot(String)} reads it.
     */
    private static boolean isIdentifierShaped(final String name) {
        final int len = name.length();
        boolean segmentStart = true;

        for (int i = 0; i < len;) {
            final char ch = name.charAt(i);

            if (ch == SK._PERIOD) {
                segmentStart = true;
                i++;
                continue;
            }

            if (segmentStart && (isUnicodeQuotedIdentifierStart(name, i) || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK || ch == '[')) {
                final boolean unicodeQuoted = ch != SK._DOUBLE_QUOTE && ch != SK._BACKTICK && ch != '[';
                final int quoteStart = unicodeQuoted ? i + 2 : i;
                final int close = skipQuotedIdentifier(name, quoteStart + 1, name.charAt(quoteStart) == '[' ? ']' : name.charAt(quoteStart));

                if (close >= len) {
                    return true; // never closed: the quoted identifier runs to the end
                }

                // A U&"..." identifier may carry a UESCAPE clause, whitespace included; a malformed one is no identifier.
                final int end = unicodeQuoted ? unicodeQuotedIdentifierEnd(name, i) : close + 1;

                if (end < 0 || (end < len && name.charAt(end) != SK._PERIOD)) {
                    return false; // text glued after the closing delimiter: "T"x, [a](b)
                }

                segmentStart = false;
                i = end;
                continue;
            }

            final int codePoint = name.codePointAt(i);

            // '@' (a variable such as @rowNum, or x@y) and a segment-leading '$' (a marker such as $1 or $myVar) take the
            // expression path, which keeps them verbatim as the builders do: under SNAKE_CASE @rowNum and @row_num are
            // different variables.
            if (codePoint == '-' || codePoint == '@' || codePoint == '$' && segmentStart || !isUnquotedIdentifierCodePoint(codePoint)
                    || Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
                return false;
            }

            segmentStart = false;
            i += Character.charCount(codePoint);
        }

        return true;
    }

    private static boolean containsIdentifierQuote(final String identifier) {
        for (int i = 0, len = identifier.length(); i < len; i++) {
            final char ch = identifier.charAt(i);

            if (ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK || ch == '[') {
                return true;
            }
        }

        return false;
    }

    /**
     * Splits {@code identifier} only at dots outside quoted identifiers, keeps every segment that starts with a
     * delimiter ({@code "..."}, {@code `...`}, {@code [...]}, {@code U&"..."}) verbatim, and converts the others.
     * A delimited identifier is exact, case-sensitive text; converting inside it would target a different column.
     */
    private static String convertQualifiedIdentifier(final String identifier, final NamingPolicy namingPolicy, final boolean quoted, int dot) {
        StringBuilder sb = null;
        int copiedTo = 0;
        int start = 0;

        while (true) {
            final int end = dot < 0 ? identifier.length() : dot;
            if ((!quoted || !isDelimitedSegment(identifier, start, end))
                    && (namingPolicy != NamingPolicy.SNAKE_CASE || simpleSnakeCaseChange(identifier, start, end) != end)) {
                final String segment = identifier.substring(start, end);
                final String converted = convertIdentifierSegment(segment, namingPolicy);

                if (!segment.equals(converted)) {
                    // Most quoted names are already exact. Delay the output buffer until a segment
                    // actually changes, and copy unchanged spans directly from the original string.
                    if (sb == null) {
                        sb = new StringBuilder(identifier.length() + 8);
                    }

                    sb.append(identifier, copiedTo, start).append(converted);
                    copiedTo = end;
                }
            }

            if (dot < 0) {
                return sb == null ? identifier : sb.append(identifier, copiedTo, identifier.length()).toString();
            }

            start = end + 1;
            dot = quoted ? indexOfQualifyingDot(identifier, start) : identifier.indexOf('.', start);
        }
    }

    private static boolean isDelimitedSegment(final String identifier, final int start, final int end) {
        final int trimmedStart = skipSqlWhitespace(identifier, start);
        final char first = trimmedStart >= end ? 0 : identifier.charAt(trimmedStart);
        return first == SK._DOUBLE_QUOTE || first == SK._BACKTICK || first == '[' || isUnicodeQuotedIdentifierStart(identifier, trimmedStart);
    }

    // A simple column can be written straight into the query, avoiding a converted String per column.
    static void appendSnakeCaseColumn(final StringBuilder sb, final String column) {
        final int change = simpleSnakeCaseChange(column, 0, column.length());
        if (change < 0) {
            sb.append(convertIdentifierSegment(column, NamingPolicy.SNAKE_CASE));
        } else {
            appendSimpleSnakeCase(sb, column, change);
        }
    }

    // Return the first capital, end for an unchanged name, or -1 to delegate to the naming policy.
    // Only lower-to-upper-to-lower transitions are unambiguous. Acronyms, edge capitals, repeated
    // underscores and non-ASCII text use the general converter, separately for each qualifier.
    private static int simpleSnakeCaseChange(final String name, final int start, final int end) {
        int change = end;
        char prev = 0;
        for (int i = start; i < end; i++) {
            final char ch = name.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                if (prev < 'a' || prev > 'z' || i + 1 == end || name.charAt(i + 1) < 'a' || name.charAt(i + 1) > 'z') {
                    return -1;
                }
                change = Math.min(change, i);
            } else if ((ch < 'a' || ch > 'z') && (ch < '0' || ch > '9') && ch != '.' && (ch != '_' || prev == '_')) {
                return -1;
            }
            prev = ch;
        }
        return change;
    }

    private static StringBuilder appendSimpleSnakeCase(final StringBuilder sb, final String name, final int change) {
        sb.append(name, 0, change);
        for (int i = change; i < name.length(); i++) {
            final char ch = name.charAt(i);
            if (ch >= 'A' && ch <= 'Z') {
                sb.append('_').append((char) (ch + ('a' - 'A')));
            } else {
                sb.append(ch);
            }
        }
        return sb;
    }

    /**
     * Converts one dot-free identifier segment with {@code namingPolicy} while preserving its leading and
     * trailing underscore runs. Empty and all-underscore segments are returned as-is.
     */
    private static String convertIdentifierSegment(final String segment, final NamingPolicy namingPolicy) {
        final int segmentLen = segment.length();

        if (segmentLen == 0) {
            return segment;
        }

        int start = 0;

        while (start < segmentLen && segment.charAt(start) == '_') {
            start++;
        }

        if (start == segmentLen) {
            return segment; // all underscores: nothing to convert
        }

        int end = segmentLen;

        // No end > start guard is needed: the all-underscore early return above leaves a non-'_' at start, so the
        // scan always stops at or after start.
        while (segment.charAt(end - 1) == '_') {
            end--;
        }

        if (start == 0 && end == segmentLen) {
            return namingPolicy.convert(segment); // no edge runs: nothing to preserve
        }

        final String mid = segment.substring(start, end);
        final String converted = namingPolicy.convert(mid);
        return mid.equals(converted) ? segment : segment.substring(0, start) + converted + segment.substring(end);
    }

    /**
     * Renders the tokens of a raw SQL expression, converting the identifiers in it. {@code SqlExpression.toSql(NamingPolicy)}
     * and the query builders share this token loop, so an expression reads the same through a condition and a builder.
     *
     * <p>Converted: column names, also inside a subscript or array constructor ({@code arr[rowIdx]}, {@code ARRAY[aB]}),
     * after a delimited or spaced qualifier ({@code "T".firstName}, {@code t . firstName}), after a glued marker and dot
     * (<code>log_${month}.createdAt</code>), as a slice bound ({@code arr[lo:hi]}) and as a compact {@code JSON_OBJECT}
     * value ({@code 'k':firstName}).</p>
     *
     * <p>Copied as written:</p>
     * <ul>
     * <li>markers ({@code ?}, {@code :name}, {@code #{name}}, {@code ${name}}), {@code @variables}, literals and delimited
     * identifiers;</li>
     * <li>function names;</li>
     * <li>the field and {@code FROM} in {@code EXTRACT(field FROM source)}. The source expression still undergoes column conversion;</li>
     * <li>type and collation names: after {@code ::}, after {@code COLLATE}, and from {@code AS} to the end of the type in a
     * {@code CAST}, {@code TRY_CAST} or {@code SAFE_CAST} call;</li>
     * <li>a subscript interior that holds a comment, a {@code '#'} that is not a closed <code>#{...}</code> marker, or more
     * than 8 nested subscripts.</li>
     * </ul>
     *
     * <p>If {@code wordConverter} resolves entity properties, that is, if it is not the same object as
     * {@code qualifiedPartConverter}, two kinds of names go through {@code qualifiedPartConverter} instead:</p>
     * <ul>
     * <li>an unqualified name inside a nested {@code (SELECT ...)} or {@code (WITH ...)}, whose tables the properties do not
     * describe;</li>
     * <li>a word that can only be a keyword at its position, such as {@code desc} in {@code name desc}, {@code end} after a
     * {@code CASE} result, {@code order} before {@code by}, or {@code distinct} in {@code count(distinct day)}
     * and {@code x is distinct from y}. In {@code interval day day}, the first {@code day} supplies the quantity
     * and can name a mapped column. The second specifies the unit.</li>
     * </ul>
     *
     * <p>In a keyword position a naming policy may change letter case. If it would change the spelling
     * (for example, {@code aNd} to {@code a_nd}), the original word is kept.</p>
     *
     * <p>Whitespace and dropped comments become one space (a line break between two string literals is kept as
     * {@code "\n"}, because only then does standard SQL concatenate them). A trailing comment is dropped.</p>
     *
     * <p>Unless {@code backslashEscapesOnly} is {@code true}, rendering stops at the first token that servers read
     * differently: a backslash before the closing quote ({@code 'C:\'}), or a dollar-quoted string that is unclosed or holds a
     * quote, {@code [}, {@code #} or a comment opener. The rest of {@code expr} is appended unchanged and its start
     * returned. The caller must end a trailing line comment in that text before appending more SQL.</p>
     *
     * <p><b>Usage Example</b></p>
     * <pre>{@code
     * StringBuilder output = new StringBuilder();
     * String expression = "cost+tax";
     * SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
     * int from = QueryUtil.appendRawExpression(output, expression, tokenizer.tokenize(expression), tokenizer,
     *         false, String::toUpperCase, String::toUpperCase);   // -1, all tokens rendered
     * output.toString();   // "COST+TAX"
     * }</pre>
     *
     * @param sb the builder to append to
     * @param expr the raw expression {@code tokens} was produced from
     * @param tokens the tokens of {@code expr}, as {@code tokenizer} returns them
     * @param tokenizer the tokenizer that produced {@code tokens}; it also tokenizes the interior of array subscripts
     * @param backslashEscapesOnly {@code true} if the target server reads a backslash before a quote in a string
     *        literal as an escape and has no dollar-quoted strings (MySQL), so the tokenizer's reading is taken as
     *        authoritative and conversion never stops early. It matches MySQL only for string literals: MySQL applies
     *        no backslash escapes inside backtick identifiers, inside {@code "..."} identifiers under
     *        {@code ANSI_QUOTES}, or anywhere under {@code NO_BACKSLASH_ESCAPES}
     * @param wordConverter converts an identifier; it applies any SQL keyword exemption itself
     * @param qualifiedPartConverter converts a name following a delimited qualifier, a spaced qualification dot
     *        or a glued marker, such as {@code "T".firstName}, {@code t . firstName} or <code>log_${month}.createdAt</code>
     * @return the index in {@code expr} from which it was appended verbatim, or {@code -1} if every token was rendered
     * @throws IllegalArgumentException if any argument is {@code null}
     */
    @Internal
    public static int appendRawExpression(final StringBuilder sb, final String expr, final List<String> tokens, final SqlParser.Tokenizer tokenizer,
            final boolean backslashEscapesOnly, final UnaryOperator<String> wordConverter, final UnaryOperator<String> qualifiedPartConverter) {
        return appendRawExpression(sb, expr, tokens, tokenizer, backslashEscapesOnly, wordConverter, qualifiedPartConverter, null);
    }

    /**
     * Renders {@code tokens} like {@link #appendRawExpression(StringBuilder, String, List, SqlParser.Tokenizer, boolean, UnaryOperator, UnaryOperator)}
     * while resolving spaced qualified paths against {@code mappedPath} before converting individual parts.
     *
     * @param sb the builder to append to
     * @param expr the raw expression {@code tokens} was produced from
     * @param tokens the tokens of {@code expr}
     * @param tokenizer the tokenizer that produced {@code tokens}
     * @param backslashEscapesOnly whether backslash escapes are authoritative (MySQL)
     * @param wordConverter converts an identifier
     * @param qualifiedPartConverter converts a name following a delimited qualifier, spaced dot, or marker
     * @param mappedPath optional predicate testing whether a joined qualified path maps to an entity column
     * @return the index in {@code expr} from which it was appended verbatim, or {@code -1} if every token was rendered
     * @throws IllegalArgumentException if any required argument is {@code null}
     */
    @Internal
    public static int appendRawExpression(final StringBuilder sb, final String expr, final List<String> tokens, final SqlParser.Tokenizer tokenizer,
            final boolean backslashEscapesOnly, final UnaryOperator<String> wordConverter, final UnaryOperator<String> qualifiedPartConverter,
            final Predicate<String> mappedPath) {
        // This overload also accepts the public tokenizer's tokens. It reads a bracket after ')' as
        // a delimited identifier. Recover a split index once, before any conversion or alias discovery.
        final List<String> words = expr != null && tokens != null && tokenizer != null && expr.contains(")[") && SqlParser.hasSplitArrayIndex(tokens)
                ? SqlParser.tokenizeExpression(expr, tokenizer, false)
                : tokens;
        return appendRawExpression(sb, expr, words, tokenizer, backslashEscapesOnly, wordConverter, qualifiedPartConverter, mappedPath,
                (name, nestedNames) -> name.indexOf(SK._PERIOD) > 0, true, false, true);
    }

    /**
     * @param outerName whether a name inside a nested query can refer to an outer table. Rendering and column discovery
     *        both check local declarations before applying that table's property mappings.
     * @param spacedArrays whether {@code ARRAY [...]} can be an array constructor, as passed to
     *        {@link SqlParser#tokenizeExpression(String, SqlParser.Tokenizer, boolean, boolean)}
     */
    static int appendRawExpression(final StringBuilder sb, final String expr, final List<String> tokens, final SqlParser.Tokenizer tokenizer,
            final boolean backslashEscapesOnly, final UnaryOperator<String> wordConverter, final UnaryOperator<String> qualifiedPartConverter,
            final Predicate<String> mappedPath, final BiPredicate<String, NestedNames> outerName, final boolean hashComments, final boolean stopAtResultAlias,
            final boolean spacedArrays) {
        N.checkArgNotNull(sb, cs.sb);
        N.checkArgNotNull(expr, cs.expr);
        N.checkArgNotNull(tokens, cs.tokens);
        N.checkArgNotNull(tokenizer, cs.tokenizer);
        N.checkArgNotNull(wordConverter, cs.wordConverter);
        N.checkArgNotNull(qualifiedPartConverter, cs.qualifiedPartConverter);

        final PreparedExpression prepared = prepareRawExpressionTokens(expr, tokens, backslashEscapesOnly, hashComments);
        final int verbatimFrom = prepared.verbatimFrom();
        final ExpressionRendering rendering = new ExpressionRendering(tokenizer, wordConverter, qualifiedPartConverter, mappedPath, outerName, null,
                hashComments, stopAtResultAlias, backslashEscapesOnly, spacedArrays);
        appendRawExpressionTokens(sb, expr, prepared.words(), prepared.renderedTokenCount(), rendering, 0);

        if (verbatimFrom >= 0) {
            sb.append(expr, verbatimFrom, expr.length());
        }

        return verbatimFrom;
    }

    private record PreparedExpression(List<String> words, int renderedTokenCount, int verbatimFrom) {
    }

    /**
     * Splits non-ASCII whitespace, merges dollar-quoted literals, finds any escape-dependent verbatim cutoff,
     * and drops a trailing space left by a stripped comment.
     */
    private static PreparedExpression prepareRawExpressionTokens(final String expr, final List<String> tokens, final boolean backslashEscapesOnly,
            final boolean hashComments) {
        int verbatimFrom = -1;
        // Split first: a dollar quote can open right after a non-ASCII space glued to the word before it ("x ||" U+3000 "$$a  b$$").
        // Use the same dollar-quote rules in both passes. On MySQL, two occurrences of a
        // dollar-prefixed identifier must not hide Unicode spaces between them.
        List<String> words = splitAtNonSeparatorWhitespace(tokens, !backslashEscapesOnly);

        if (!backslashEscapesOnly && expr.indexOf('$') >= 0) {
            final int[] dollarVerbatimFrom = { -1 };
            words = mergeDollarQuotedStrings(expr, words, dollarVerbatimFrom, hashComments);
            verbatimFrom = dollarVerbatimFrom[0];
        }

        int renderedTokenCount = words.size();

        // The merged tokens end before a dollar-quoted string that stops conversion, so an escape-dependent token among
        // them comes before that string.
        if (!backslashEscapesOnly && expr.indexOf('\\') >= 0) {
            final int escapeDependentToken = firstEscapeDependentToken(words);

            if (escapeDependentToken >= 0) {
                final int tokenStart = tokenSourceStart(expr, words, escapeDependentToken, hashComments);
                // If the token cannot be located in expr, append all of expr as written. Never guess where the verbatim text begins.
                renderedTokenCount = tokenStart < 0 ? 0 : escapeDependentToken;
                verbatimFrom = Math.max(0, tokenStart);
            }
        }

        // The tokenizer leaves a space token where it strips a trailing comment ("c -- d" arrives as "c", " "). Rendered,
        // that space would end the expression and then double the one the caller appends next ("WHERE (id = 1 ) AND").
        if (verbatimFrom < 0 && strippedCommentGapStart(expr, words, hashComments) >= 0) {
            renderedTokenCount--;
        }

        return new PreparedExpression(words, renderedTokenCount, verbatimFrom);
    }

    /**
     * Returns the source start of the gap left by a stripped trailing comment, or -1 for
     * ordinary whitespace and tokens that cannot be located in the source.
     */
    private static int strippedCommentGapStart(final String expr, final List<String> tokens, final boolean hashComments) {
        final int size = tokens.size();

        if (size == 0 || !tokens.get(size - 1).isBlank() || (expr.indexOf('#') < 0 && !expr.contains("--") && !expr.contains("/*"))) {
            return -1;
        }

        int gapStart = 0;

        for (int i = size - 2; i >= 0; i--) {
            if (!tokens.get(i).isBlank()) {
                final int tokenStart = tokenSourceStart(expr, tokens, i, hashComments);

                if (tokenStart < 0) {
                    return -1;
                }

                gapStart = tokenStart + tokens.get(i).length();
                break;
            }
        }

        for (int i = gapStart, len = expr.length(); i < len; i++) {
            final char ch = expr.charAt(i);

            if (!Character.isWhitespace(ch) && !Character.isSpaceChar(ch)) {
                return gapStart;
            }
        }

        return -1;
    }

    /**
     * Merges each dollar-quoted string that starts a token of {@code expr} into one token holding its text as written (see
     * {@link #appendRawExpression}). A string that stops conversion ends the returned list: {@code verbatimFrom[0]}
     * receives its start in {@code expr}, or 0 (and the list is empty) if the token that opens it cannot be located.
     * Returns {@code tokens} itself if {@code expr} has no dollar-quoted string.
     */
    private static List<String> mergeDollarQuotedStrings(final String expr, final List<String> tokens, final int[] verbatimFrom, final boolean hashComments) {
        final int size = tokens.size();
        List<String> result = null;
        int[] offsets = null; // aligned at the first token that opens a dollar quote
        int stringEnd = -1; // the end in expr of the last merged string

        for (int i = 0; i < size; i++) {
            String token = tokens.get(i);
            int tokenStart = offsets == null ? -1 : offsets[i];
            int from = 0;

            if (stringEnd >= 0 && tokenStart < stringEnd) {
                // A token the tokenizer split off inside the last merged string. A whitespace token has no offset of its own: it
                // is inside the string if the next located token is.
                if (tokenStart < 0 ? nextLocatedTokenStart(tokens, offsets, i + 1) < stringEnd : tokenStart + token.length() <= stringEnd) {
                    continue;
                }

                if (tokenStart >= 0) {
                    // "b$$c": the text after the closing tag is a token of its own.
                    from = stringEnd - tokenStart;
                    tokenStart = stringEnd;
                }
            }

            // A top-level dollar quote must start a token. A '$' glued to a name continues it,
            // except directly after the closing tag of a preceding dollar-quoted literal ("$$a$$$$b$$").
            // Keep an offset into the original token. Copying the remaining suffix on each
            // iteration made a run of adjacent literals allocate quadratically.
            while (from < token.length() && token.charAt(from) == '$' && SqlParser.dollarQuoteTagEndAtBoundary(token, from) >= 0) {
                if (offsets == null) {
                    offsets = tokenSourceOffsets(expr, tokens, size - 1, hashComments);
                    tokenStart = offsets[i];
                }

                final int end = tokenStart < 0 ? -1
                        : from > 0 ? SqlParser.dollarQuoteEndAtBoundary(expr, tokenStart) : SqlParser.dollarQuoteEnd(expr, tokenStart, false);

                // 0: glued to a name in expr
                if (end == 0) {
                    break;
                }

                if (result == null) {
                    result = new ArrayList<>(size);
                    result.addAll(tokens.subList(0, i));
                }

                if (end < 0 || dependsOnDollarQuoting(expr, tokenStart, end)) {
                    // Unterminated, read differently without dollar quotes, or not located (then all of expr is appended as written).
                    if (tokenStart < 0) {
                        result.clear();
                    }

                    verbatimFrom[0] = Math.max(0, tokenStart);
                    return result;
                }

                result.add(expr.substring(tokenStart, end));
                stringEnd = end;
                from += end - tokenStart;
                tokenStart = end;
            }

            if (from >= token.length()) {
                continue;
            }
            if (from > 0) {
                token = token.substring(from);
            }

            // A subscript can hide a quote that remains open on a server without dollar
            // quoting. Render the subscript normally (including identifiers before the
            // quote), then keep the entire original suffix, even across other tokens.
            if (token.indexOf('$') >= 0 && token.indexOf('[') >= 0) {
                final int close = ambiguousSubscriptEnd(token, from == 0 && i > 0 && (tokens.get(i - 1).endsWith("]") || tokens.get(i - 1).equals(")")));
                if (close >= 0) {
                    if (offsets == null) {
                        tokenStart = tokenSourceStart(expr, tokens, i, hashComments);
                    }
                    if (tokenStart < 0) {
                        verbatimFrom[0] = 0;
                        return List.of();
                    }
                    if (result == null) {
                        result = new ArrayList<>(i + 1);
                        result.addAll(tokens.subList(0, i));
                    }
                    result.add(token.substring(0, close));
                    verbatimFrom[0] = tokenStart + close;
                    return result;
                }
            }

            if (result != null) {
                result.add(token);
            }
        }

        return result == null ? tokens : result;
    }

    /** Returns the exclusive end of an ambiguous subscript, including one followed by a glued cast or field. */
    private static int ambiguousSubscriptEnd(final String token, final boolean chained) {
        final int open = token.indexOf('[');
        if (open < 0 || !(open == 0 ? chained : SqlParser.isGluedSubscript(token, open)) || token.indexOf('$', open) < 0) {
            return -1;
        }

        // A closing quote ends the token. Any quote before '[' therefore encloses it,
        // even when the token starts with a literal prefix such as E or q.
        if (token.indexOf(SK._SINGLE_QUOTE, 0, open) >= 0 || token.indexOf(SK._DOUBLE_QUOTE, 0, open) >= 0 || token.indexOf(SK._BACKTICK, 0, open) >= 0
                || token.startsWith("/*") || token.startsWith("--") || SqlParser.isRetainedLineComment(token)) {
            return -1;
        }

        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(token);
        final int close = SqlParser.subscriptEndIndex(token, open + 1, false, quotes);
        int dollarBoundary = -1;
        for (int i = open + 1; i < close; i++) {
            if (token.charAt(i) == '$') {
                final int end = i == dollarBoundary ? SqlParser.dollarQuoteEndAtBoundary(token, i) : SqlParser.dollarQuoteEnd(token, i, false);
                // Both an unterminated dollar quote (end < 0) and a closed dollar quote holding delimiters
                // change how dialects without dollar quoting parse the rest of the expression.
                if (end < 0 || end > 0 && dependsOnDollarQuoting(token, i, end)) {
                    return Math.min(close + 1, token.length());
                }
                if (end > 0) {
                    dollarBoundary = end;
                    i = end - 1;
                }
            } else {
                i = subscriptRegionEnd(token, i, quotes, false, true);
            }
        }
        return -1;
    }

    /**
     * The start in the source of the first token at or after {@code from} that is not whitespace, or
     * {@link Integer#MAX_VALUE} if there is none or it has no known start.
     */
    private static int nextLocatedTokenStart(final List<String> tokens, final int[] offsets, final int from) {
        for (int i = from, size = tokens.size(); i < size; i++) {
            if (!tokens.get(i).isBlank()) {
                return offsets[i] < 0 ? Integer.MAX_VALUE : offsets[i];
            }
        }

        return Integer.MAX_VALUE;
    }

    /**
     * Whether the dollar-quoted string {@code expr[start, end)} is read differently by a server without dollar quotes,
     * which reads its text as SQL: the text holds a quote character, a {@code [} or a {@code #}, or opens a comment.
     */
    private static boolean dependsOnDollarQuoting(final String expr, final int start, final int end) {
        for (int i = start; i < end; i++) {
            final char ch = expr.charAt(i);

            if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK || ch == '[' || ch == '#'
                    || (ch == '-' || ch == '/') && i + 1 < end && expr.charAt(i + 1) == (ch == '-' ? '-' : '*')) {
                return true;
            }
        }

        return false;
    }

    /** The same conversion rules apply inside every nested subscript. */
    private record ExpressionRendering(SqlParser.Tokenizer tokenizer, UnaryOperator<String> wordConverter, UnaryOperator<String> qualifiedPartConverter,
            Predicate<String> mappedPath, BiPredicate<String, NestedNames> outerName, NestedNames nestedNames, boolean hashComments, boolean stopAtResultAlias,
            boolean backslashEscapesOnly, boolean spacedArrays) {

        /**
         * The rules inside {@code (SELECT ...)}. The property mapping describes the outer query's tables only: resolving
         * {@code id} in {@code id IN (SELECT id FROM blocked)} would correlate the sub-query with the outer row.
         *
         * @param tokens the tokens of the expression
         * @param index the shared locations of nested queries in these tokens
         * @param start the index of the nested query's first token
         * @param level the opening parenthesis level in this expression
         * @param previous the rendering to resume at the matching closing parenthesis
         */
        ExpressionRendering forNestedQuery(final List<String> tokens, final QueryIndex index, final int start, final int level,
                final ExpressionRendering previous) {
            final NestedNames names = new NestedNames(tokens, index, start, level, previous);
            return new ExpressionRendering(tokenizer, name -> {
                if (!outerName.test(name, names)) {
                    return qualifiedPartConverter.apply(name);
                }
                final String local = names.localQualifier(name);
                if (local == null) {
                    return wordConverter.apply(name);
                }
                // An alias followed by a column list keeps its spelling. Only its column follows the naming policy.
                final int dot = name.indexOf(SK._PERIOD);
                if (dot == local.length() && name.regionMatches(true, 0, local, 0, dot)) {
                    return name.substring(0, dot + 1) + qualifiedPartConverter.apply(name.substring(dot + 1));
                }
                return qualifiedPartConverter.apply(name);
            }, qualifiedPartConverter,
                    mappedPath == null ? null : name -> outerName.test(name, names) && names.localQualifier(name) == null && mappedPath.test(name), outerName,
                    names, hashComments, stopAtResultAlias, backslashEscapesOnly, spacedArrays);
        }
    }

    // All sibling and descendant queries in this token list share a single lazy parentheses index.
    // Absolute token offsets in a separate BitSet per query would also cost quadratic space.
    private static final class QueryIndex {
        private int[] closingParens;
        private final BitSet queryGroups = new BitSet();
        private final BitSet separateQueries = new BitSet();
        private final BitSet outerArguments = new BitSet();
    }

    /** The names in a nested query that can hide a table alias of the outer query. Each set is read from the tokens when first needed. */
    static final class NestedNames {
        private enum Position {
            /** A table name, function or derived table comes next. */
            NAME,
            /** An alias, with or without AS, can come next. */
            ALIAS,
            /** The rest of the table reference, such as its ON clause. */
            END
        }

        private final List<String> tokens;
        private final int start;
        private final int level;
        private final ExpressionRendering previous;
        private final QueryIndex index;
        private int currentToken;
        private JoinedTable group;
        private Map<String, GroupedDeclaration> groupedNames;

        // Giving an entire parenthesized join an alias hides its members outside the parentheses.
        private static final class JoinedTable {
            private final JoinedTable parent;
            private final int opening;
            private int aliasedClose = -1;

            JoinedTable(final JoinedTable parent, final int opening) {
                this.parent = parent;
                this.opening = opening;
            }
        }

        // One alias may be declared in multiple scopes (e.g. a top-level table and an aliased join group, or two
        // sibling join groups). Retain every declaration scope so a later grouped declaration never hides an earlier one.
        private static final class GroupedDeclaration {
            private final JoinedTable group; // null denotes a top-level (always visible) declaration
            private final GroupedDeclaration next;

            GroupedDeclaration(final JoinedTable group, final GroupedDeclaration next) {
                this.group = group;
                this.next = next;
            }
        }

        // Read from the tokens when a name is first looked up. All ignore case, as SQL does.
        private Map<String, String> localNames;
        private Set<String> declaredNames;
        private Set<String> unqualifiedWords;
        private boolean singleSelect; // no WITH clause and no set operator

        NestedNames(final List<String> tokens, final QueryIndex index, final int start, final int level, final ExpressionRendering previous) {
            this.tokens = tokens;
            this.index = index;
            this.start = start;
            this.level = level;
            this.previous = previous;
        }

        /**
         * Returns the end of the nested query that {@code opening} starts, or {@code opening} if it starts none. The matching
         * parentheses are indexed once per token list, so skipping a nested query costs nothing at any depth. While the index is
         * built, an opening slot links to the parenthesis around it. An unclosed query extends to the end of the tokens.
         */
        private int skipNestedQuery(final int opening) {
            final int next = findNextNonTriviaIndex(tokens, opening);
            if (next >= tokens.size() || !"(".equals(tokens.get(next)) && !startsNestedQuery(tokens.get(next), "(")) {
                return opening;
            }
            if (index.closingParens == null) {
                final int[] ends = new int[tokens.size()];
                int top = -1;
                for (int i = 0; i < ends.length; i++) {
                    if ("(".equals(tokens.get(i))) {
                        ends[i] = top;
                        top = i;
                    } else if (top >= 0 && ")".equals(tokens.get(i))) {
                        final int parent = ends[top];
                        ends[top] = i;
                        markQueryGroup(top, i, ends);
                        top = parent;
                    }
                }
                while (top >= 0) {
                    final int parent = ends[top];
                    ends[top] = ends.length;
                    markQueryGroup(top, ends.length, ends);
                    top = parent;
                }
                index.closingParens = ends;
            }
            return index.queryGroups.get(opening) ? index.closingParens[opening] : opening;
        }

        // Classify groups from the inside out. In ((SELECT ...) AS u JOIN ...), the alias
        // and JOIN belong to the current query. Only skip the wrapper if the inner query
        // stands alone, begins a set operation, or is followed by a query tail.
        private void markQueryGroup(final int opening, final int close, final int[] ends) {
            final int first = findNextNonTriviaIndex(tokens, opening);
            if (first >= close) {
                return;
            }
            if (startsNestedQuery(tokens.get(first), "(")) {
                index.queryGroups.set(opening);
            } else if (index.queryGroups.get(first)) {
                final int after = findNextNonTriviaIndex(tokens, ends[first]);
                if (after >= close || startsNestedQuery(tokens.get(after), ")") || equalsAsciiIgnoreCase(tokens.get(after), "ORDER")
                        || equalsAsciiIgnoreCase(tokens.get(after), "LIMIT") || equalsAsciiIgnoreCase(tokens.get(after), "OFFSET")
                        || equalsAsciiIgnoreCase(tokens.get(after), "FETCH") || equalsAsciiIgnoreCase(tokens.get(after), "FOR")) {
                    index.queryGroups.set(opening);
                }
            }
        }

        /**
         * Returns the innermost query around this one whose tables this one can refer to. A derived table and the body of a WITH
         * clause cannot refer to the tables of the query they are part of, only to those further out.
         */
        private NestedNames outerQuery() {
            NestedNames query = this;
            NestedNames outer;
            while ((outer = query.previous.nestedNames()) != null && outer.tokens == query.tokens) {
                outer.readNames();
                if (!index.separateQueries.get(query.start)) {
                    break;
                }
                query = outer;
            }
            return outer;
        }

        /**
         * Whether this query or an enclosing one uses the word by itself, or declares it as a table or an alias. Neither side of a
         * dotted column counts. The innermost query with the word decides. If its single SELECT declares the word and the naming
         * policy would give the use another spelling than the declaration (see {@link #localQualifier(String)}), the word does not count.
         */
        boolean usesUnqualified(final String word) {
            for (NestedNames query = this; query != null; query = query.outerQuery()) {
                query.readNames();
                if (!query.visibleAtCurrentToken(word)) {
                    continue;
                }
                final String rendered = query.localNames.get(word);
                if (rendered != null) {
                    return !query.singleSelect || !query.declaredNames.contains(word) && respelledAs(word, rendered);
                }
                if (query.unqualifiedWords.contains(word)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Returns the rendered qualifier of a locally declared column, or null for an outer reference. The nearest
         * declaration wins, including a table name without an alias. A WITH query or a set operation can give one
         * word multiple meanings, so leave those to the caller's outer-name policy.
         */
        private String localQualifier(final String name) {
            final int dot = name.indexOf(SK._PERIOD);
            if (dot <= 0) {
                return null;
            }
            final String word = name.substring(0, dot);
            for (NestedNames query = this; query != null; query = query.outerQuery()) {
                query.readNames();
                if (!query.visibleAtCurrentToken(word)) {
                    continue;
                }
                final String rendered = query.localNames.get(word);
                if (rendered != null) {
                    final boolean matches = respelledAs(word, rendered);
                    if (query.declaredNames.contains(word) && (word.equalsIgnoreCase(rendered) || matches)) {
                        return rendered;
                    }
                    if (!matches) {
                        break;
                    }
                }
            }
            return null;
        }

        private boolean visibleAtCurrentToken(final String word) {
            if (index.outerArguments.get(currentToken)) {
                return false;
            }
            GroupedDeclaration decl = groupedNames == null ? null : groupedNames.get(word);
            if (decl == null) {
                return true;
            }
            for (; decl != null; decl = decl.next) {
                boolean visible = true;
                for (JoinedTable table = decl.group; table != null; table = table.parent) {
                    if (table.aliasedClose >= 0 && (currentToken < table.opening || currentToken > table.aliasedClose)) {
                        visible = false;
                        break;
                    }
                }
                if (visible) {
                    return true;
                }
            }
            return false;
        }

        private boolean respelledAs(final String word, final String rendered) {
            return previous.qualifiedPartConverter().apply(word).equalsIgnoreCase(rendered);
        }

        private void readNames() {
            if (localNames != null) {
                return;
            }
            localNames = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            declaredNames = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            unqualifiedWords = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            singleSelect = true;
            boolean inWith = false;
            boolean inFrom = false;
            Position position = Position.END;
            String candidate = null; // declared unless an alias replaces it, or '(' makes it a function or an alias with a column list
            String last = "";
            int depth = 0;

            for (int i = start, size = tokens.size(); i < size; i++) {
                final String token = tokens.get(i);

                if (isExpressionTrivia(token)) {
                    continue;
                }

                if ("(".equals(token)) {
                    final int close = skipNestedQuery(i);

                    if (close > i) {
                        // In FROM, only a derived table after LATERAL or APPLY can refer to the tables before it. A query in the ON
                        // clause of a parenthesized join can too.
                        final boolean tableReference = inFrom && depth == 0 && position != Position.END;
                        if (inWith || tableReference && !"LATERAL".equalsIgnoreCase(last) && !"APPLY".equalsIgnoreCase(last)) {
                            final int firstInner = findNextNonTriviaIndex(tokens, i);
                            if (firstInner < close && "(".equals(tokens.get(firstInner))) {
                                // Mark each parenthesized branch of a compound derived table ((SELECT ...) UNION (SELECT ...)).
                                for (int p = firstInner; p < close; p++) {
                                    if ("(".equals(tokens.get(p))) {
                                        int branch = findNextNonTriviaIndex(tokens, p);
                                        while (branch < close && "(".equals(tokens.get(branch))) {
                                            branch = findNextNonTriviaIndex(tokens, branch);
                                        }
                                        if (branch < close && startsNestedQuery(tokens.get(branch), "(")) {
                                            index.separateQueries.set(branch);
                                        }
                                        p = Math.min(close, index.closingParens[p]);
                                    }
                                }
                            } else {
                                index.separateQueries.set(firstInner);
                            }
                        }
                        if (tableReference) {
                            candidate = null;
                            position = Position.ALIAS;
                        }
                        i = close;
                        last = ")";
                        continue;
                    }

                    if (depth == 0 && inFrom && position == Position.NAME) {
                        // Parentheses around joined tables do not start another SELECT. Read the enclosed
                        // table declarations, while still ignoring parentheses in ON expressions and functions.
                        group = new JoinedTable(group, i);
                    } else if (depth++ == 0) {
                        if (inFrom && position == Position.END && candidate != null) {
                            declare(candidate, true); // "uD(c1)" keeps its spelling
                        }
                        candidate = null;
                    }
                } else if (")".equals(token)) {
                    if (depth > 0) {
                        depth--;
                    } else if (group != null) {
                        declare(candidate);
                        candidate = null;
                        final int after = findNextNonTriviaIndex(tokens, i);
                        if (after < size && startsGroupAlias(tokens.get(after))) {
                            group.aliasedClose = i;
                        }
                        group = group.parent;
                        position = Position.ALIAS;
                    } else {
                        break;
                    }
                } else {
                    final int period = token.indexOf(SK._PERIOD);
                    final boolean word = isRawIdentifierStart(token, 0);

                    if (word && period < 0 && !last.endsWith(".") && !isFollowedByPeriod(i)) {
                        unqualifiedWords.add(token);
                    }

                    if (depth > 0) {
                        // A table function can use a preceding table (unnest(j.tags)). That reference must
                        // not cancel j's declaration. Its own alias, however, is invisible to its arguments.
                        if (inFrom && position == Position.ALIAS && word && (period > 0 || isFollowedByPeriod(i))) {
                            final String qualifier = period > 0 ? token.substring(0, period) : token;
                            if (!declaredNames.contains(qualifier)) {
                                // Only this argument sees the outer row. Later references see the function's alias.
                                index.outerArguments.set(i);
                            }
                        }
                        last = token;
                        continue;
                    }

                    switch (word || SK.COMMA.equals(token) ? token.toUpperCase(Locale.ROOT) : "") {
                        case "WITH" -> {
                            declare(candidate);
                            candidate = null;
                            inWith = last.isEmpty(); // not WITH ORDINALITY or a table hint
                            singleSelect &= !inWith;
                            position = Position.END;
                        }
                        case "UNION", "INTERSECT", "EXCEPT", "MINUS" -> {
                            declare(candidate);
                            candidate = null;
                            singleSelect = false;
                            inFrom = false;
                        }
                        case "SELECT", "WHERE", "GROUP", "HAVING", "WINDOW", "ORDER", "LIMIT", "OFFSET", "FETCH" -> {
                            declare(candidate);
                            candidate = null;
                            inFrom = false;
                            inWith = false;
                        }
                        case "FROM", "JOIN", "STRAIGHT_JOIN", "APPLY", SK.COMMA -> {
                            declare(candidate);
                            candidate = null;
                            position = Position.NAME;
                            inFrom |= "FROM".equalsIgnoreCase(token) && !"DISTINCT".equalsIgnoreCase(last); // not IS DISTINCT FROM
                        }
                        case "ON", "USING", "INNER", "LEFT", "RIGHT", "FULL", "CROSS", "NATURAL", "OUTER", "FOR" -> {
                            declare(candidate);
                            candidate = null;
                            position = Position.END;
                        }
                        case "AS" -> candidate = null;
                        case "LATERAL", "ONLY", "TABLE" -> {
                            // The name follows.
                        }
                        default -> {
                            if (inFrom && position == Position.NAME) {
                                candidate = word ? lastNamePart(token) : quotedName(token) ? token : null;
                                position = Position.ALIAS;
                            } else if (inFrom && position == Position.ALIAS) {
                                if (token.startsWith(SK.PERIOD)) {
                                    // Quoted schemas ("schema".t1 u, [dbo].u, [db]..u) emit the dot-prefixed tail as its own token.
                                    if (token.endsWith(SK.PERIOD)) {
                                        candidate = null;
                                        position = Position.NAME; // "schema . item" or "[db].."
                                    } else {
                                        final String tail = lastNamePart(token);
                                        candidate = isRawIdentifierStart(tail, 0) || quotedName(tail) ? tail : null;
                                        position = Position.ALIAS;
                                    }
                                } else {
                                    candidate = word || quotedName(token) ? token : null;
                                    position = Position.END;
                                }
                            } else {
                                declare(candidate);
                                candidate = null;
                                if (inFrom && word && "AS".equalsIgnoreCase(last)) {
                                    addLocalName(token); // "item FOR SYSTEM_TIME AS OF '2020' AS uD"
                                }
                            }
                        }
                    }
                }

                last = token;
            }

            declare(candidate);

            if (!singleSelect) {
                declaredNames.clear();
            }
        }

        private void declare(final String name) {
            declare(name, false);
        }

        private void declare(final String name, final boolean columnList) {
            if (name != null) {
                // A delimited alias is copied verbatim. Match its contents against an unquoted qualifier.
                final boolean quoted = quotedName(name);
                final String key = quoted ? name.substring(1, name.length() - 1) : name;
                final boolean alreadyDeclared = !declaredNames.add(key);
                if (group != null) {
                    if (groupedNames == null) {
                        groupedNames = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                    }
                    GroupedDeclaration existing = groupedNames.get(key);
                    if (existing == null && alreadyDeclared) {
                        // Preserve an earlier top-level declaration so this grouped declaration cannot shadow it.
                        existing = new GroupedDeclaration(null, null);
                    }
                    groupedNames.put(key, new GroupedDeclaration(group, existing));
                } else if (groupedNames != null && groupedNames.containsKey(key)) {
                    groupedNames.put(key, new GroupedDeclaration(null, groupedNames.get(key)));
                }
                addLocalName(key, quoted || columnList ? key : previous.qualifiedPartConverter().apply(key));
            }
        }

        private static boolean startsGroupAlias(final String token) {
            return SK.AS.equalsIgnoreCase(token) || quotedName(token)
                    || isRawIdentifierStart(token, 0) && !Keywords.TOKENS.contains(token.toUpperCase(Locale.ROOT));
        }

        private static boolean quotedName(final String token) {
            return token.length() > 1 && "\"[`".indexOf(token.charAt(0)) >= 0 && aliasIdentifierEnd(token, 0) == token.length();
        }

        private void addLocalName(final String name) {
            addLocalName(name, previous.qualifiedPartConverter().apply(name));
        }

        // An empty text stands for several renderings, such as those of "uD" and "UD" in two SELECTs of a UNION.
        private void addLocalName(final String name, final String rendered) {
            localNames.merge(name, rendered, (first, second) -> first.equalsIgnoreCase(second) ? first : "");
        }

        private boolean isFollowedByPeriod(final int index) {
            final int next = findNextNonTriviaIndex(tokens, index);
            return next < tokens.size() && tokens.get(next).startsWith(".");
        }

        private static String lastNamePart(final String token) {
            return token.substring(token.lastIndexOf(SK._PERIOD) + 1);
        }
    }

    private record JoinedName(String token, int lastIndex, boolean hasComment) {
    }

    /**
     * A space or retained comment around a dot splits a mapped name into several tokens. Resolve the entire path
     * before converting any prefix, since the mapped column may already carry its own qualifier.
     * Unmapped names retain their original token boundaries. Keep the original token list for
     * source offsets, function lookahead, and literal handling.
     */
    private static JoinedName joinMappedName(final List<String> tokens, final int start, final int end, final Predicate<String> mappedPath) {
        final String first = tokens.get(start);
        int last = start;
        boolean hasComment = false;
        boolean pendingComment = false;
        StringBuilder joined = null;
        for (int i = start + 1; i < end; i++) {
            final String part = tokens.get(i);
            if (part.isBlank()) {
                continue;
            }
            if (part.startsWith("/*") || SqlParser.isRetainedLineComment(part)) {
                pendingComment = true;
                continue;
            }
            if (tokens.get(last).endsWith(SK.PERIOD) ? !isRawIdentifierStart(part, 0) : !part.startsWith(SK.PERIOD)) {
                break;
            }
            if (joined == null) {
                if (identifierNameEnd(first, 0) != first.length()) {
                    return null;
                }
                joined = new StringBuilder(first);
            }
            // Only record comments that sat inside the joined path, not trailing comments after the final segment.
            hasComment |= pendingComment;
            pendingComment = false;
            joined.append(part);
            last = i;
            if (identifierNameEnd(part, 0) < part.length()) {
                break;
            }
        }

        if (joined == null || tokens.get(last).endsWith(SK.PERIOD)) {
            return null;
        }
        final String name = joined.toString();
        final int nameEnd = identifierNameEnd(name, 0);
        return mappedPath.test(name.substring(0, nameEnd)) ? new JoinedName(name, last, hasComment) : null;
    }

    /**
     * Restores retained comments that sat inside a joined mapped path after {@code appendIdentifierToken} rendered
     * the mapped name into {@code sb} starting at {@code start}. When the rendered qualifier matches the original
     * qualifier prefix, the original tokens and comments before the final segment stay in place; otherwise the
     * retained comments are emitted ahead of the rewritten column reference.
     */
    private static void restoreMappedPathComments(final StringBuilder sb, final int start, final List<String> tokens, final int first, final int last,
            final String joinedToken) {
        final String rendered = sb.substring(start);
        final int nameEnd = identifierNameEnd(joinedToken, 0);
        final int lastDot = joinedToken.lastIndexOf(SK._PERIOD, nameEnd - 1);

        if (lastDot >= 0) {
            final String prefix = joinedToken.substring(0, lastDot + 1);
            if (rendered.startsWith(prefix)) {
                final String lastToken = tokens.get(last);
                final int lastTokenNameEnd = lastToken.startsWith(SK.PERIOD) ? identifierNameEnd(lastToken, 1) : identifierNameEnd(lastToken, 0);
                final int lastDotInLastToken = lastToken.lastIndexOf(SK._PERIOD, lastTokenNameEnd - 1);
                sb.setLength(start);
                for (int j = first; j < last; j++) {
                    sb.append(tokens.get(j));
                }
                if (lastDotInLastToken >= 0) {
                    sb.append(lastToken, 0, lastDotInLastToken + 1);
                }
                sb.append(rendered, prefix.length(), rendered.length());
                return;
            }
        }

        sb.setLength(start);
        for (int j = first + 1; j < last; j++) {
            final String part = tokens.get(j);
            if (part.startsWith("/*") || SqlParser.isRetainedLineComment(part)) {
                sb.append(part);
                if (!Character.isWhitespace(part.charAt(part.length() - 1))) {
                    sb.append(SK._SPACE);
                }
            }
        }
        sb.append(rendered);
    }

    /**
     * Renders {@code tokens[0, end)} as {@link #appendRawExpression} describes. {@code expr} is the text the tokens
     * were produced from. It also identifies possible qualified names and line breaks between adjacent string literals.
     */
    private static void appendRawExpressionTokens(final StringBuilder sb, final String expr, final List<String> tokens, final int end,
            final ExpressionRendering outerRendering, final int depth) {
        final UnaryOperator<String> qualifiedPartConverter = outerRendering.qualifiedPartConverter();
        final boolean mapsProperties = outerRendering.wordConverter() != qualifiedPartConverter;
        final boolean qualifiedNames = outerRendering.mappedPath() != null && expr.indexOf(SK._PERIOD) >= 0;
        ExpressionRendering rendering = outerRendering; // replaced inside a nested query
        int nestedQueryLevel = 0; // innermost open SELECT in this token list
        QueryIndex queryIndex = null;
        boolean afterOperand = false; // the previous non-trivia token ends an operand, so a keyword cannot be a column here
        boolean callOpening = false; // the most recent '(' followed a function name, not a grouping operator
        int distinctFrom = -1; // index of FROM in IS [NOT] DISTINCT FROM
        int extractFrom = -1;
        int rowLimitLevel = 0; // the paren level of TOP (n) or DISTINCT ON (...), which a column follows directly
        boolean inBracedPlaceholder = false;
        int lastBracedPlaceholderEnd = -2; // index of the last token closing a braced marker, -2 until first needed
        boolean afterGluedSubscript = false;
        int[] sourceOffsets = null; // aligned lazily, at most once per slice
        // A type or collation names a database object, not a column: converting order_status to orderStatus under
        // CAMEL_CASE, or utf8mb4_bin to utf8mb4Bin, names one that does not exist. Such names are copied as written.
        int parenLevel = 0;
        BitSet castCallLevels = null; // the paren levels opened by a CAST(...) call, allocated at the first one
        BitSet jsonObjectLevels = null; // colons between compact object keys and values separate expressions only at these levels
        final BitSet arrayGroups = expr.contains(")[") ? new BitSet() : null;
        boolean previousArray = false;
        boolean afterStandaloneArray = false;
        boolean previousCastType = false; // a :: type can be followed by a length, ARRAY, or [] in a separate token
        int typeModifierLevel = 0; // parentheses in ::varchar(32), ::numeric(10, 2), etc.
        int castTypeLevel = 0; // the paren level of the CAST(x AS type) call whose type is being copied, or 0
        int castTypeAngleDepth = 0; // open '<' of the type being copied: STRUCT<a INT64, b STRING>
        int typeNameState = TYPE_NAME_NONE; // the name after a "::" cast or COLLATE
        String previousNonTrivia = ""; // nearest preceding non-trivia token (O(1) lookbehind)
        int nextNonTriviaIndex = -1; // monotonic index of the nearest following non-trivia token (O(n) total lookahead)
        // Tracks continued string literals across collapsed whitespace and retained block comments ("'a' /* /* c */ */\n'b'").
        boolean afterStringLiteral = false;
        boolean afterHash = false; // a '#' read as text here may start a comment for the database
        int nextAfterBlockCommentIndex = -1;
        boolean nextAfterBlockCommentIsSingleQuote = false;

        for (int i = 0; i < end; i++) {
            String token = tokens.get(i);
            boolean chainable = false; // a directly following "[...]" continues a subscript chain
            boolean standaloneArray = false;
            boolean closedTypeModifier = false;
            boolean endsOperand = false;

            if (token.startsWith("/*")) {
                sb.append(token);
                afterGluedSubscript = false;
                continue;
            }

            if (SqlParser.isRetainedLineComment(token)) {
                sb.append(token);
                afterGluedSubscript = false;
                afterStringLiteral = false;
                continue;
            }

            // Projection discovery visits source columns only. A result label can look exactly
            // like a child property, while CAST(... AS type) still belongs to the expression.
            if (rendering.stopAtResultAlias() && depth == 0 && parenLevel == 0 && !inBracedPlaceholder && equalsAsciiIgnoreCase(token, "AS")) {
                return;
            }

            if (!inBracedPlaceholder && token.length() == 1) {
                if (token.charAt(0) == '(') {
                    // A nested function can share a token with the key or lower bound, e.g. key:CAST(...).
                    final String function = depth > 0 || jsonObjectLevels != null && jsonObjectLevels.get(parenLevel)
                            ? previousNonTrivia.substring(previousNonTrivia.lastIndexOf(':') + 1)
                            : previousNonTrivia;
                    parenLevel++;
                    callOpening = afterOperand && !function.isEmpty() && isRawIdentifierStart(function, 0);

                    // A field such as timezone_hour is part of EXTRACT's syntax. Even the ordinary naming
                    // policy could change it. Check FROM so a one-argument function still maps its argument.
                    if (equalsAsciiIgnoreCase(function, "EXTRACT")) {
                        final int field = findNextNonTriviaIndex(tokens, i);
                        final int from = findNextNonTriviaIndex(tokens, field);
                        if (from < end && equalsAsciiIgnoreCase(tokens.get(from), "FROM")) {
                            extractFrom = from;
                        }
                    }

                    if (equalsAsciiIgnoreCase(previousNonTrivia, "TOP") || equalsAsciiIgnoreCase(previousNonTrivia, "ON")) {
                        rowLimitLevel = parenLevel;
                    }
                    if (arrayGroups != null) {
                        arrayGroups.set(parenLevel, preservesArrayResult(function));
                    }
                    if (previousCastType) {
                        typeModifierLevel = parenLevel;
                    }
                    if (isCastCall(function)) {
                        castCallLevels = castCallLevels == null ? new BitSet() : castCallLevels;
                        castCallLevels.set(parenLevel);
                    } else if (castCallLevels != null) {
                        castCallLevels.clear(parenLevel);
                    }
                    if (equalsAsciiIgnoreCase(function, "JSON_OBJECT") || equalsAsciiIgnoreCase(function, "JSON_OBJECTAGG")) {
                        jsonObjectLevels = jsonObjectLevels == null ? new BitSet() : jsonObjectLevels;
                        jsonObjectLevels.set(parenLevel);
                    } else if (jsonObjectLevels != null) {
                        jsonObjectLevels.clear(parenLevel);
                    }
                } else if (token.charAt(0) == ')' && parenLevel > 0) {
                    // An array argument does not by itself make a function's result indexable.
                    // Only the cast's own type, grouping or an array-preserving call carries it through ')'.
                    chainable = previousArray && (parenLevel == castTypeLevel || arrayGroups != null && arrayGroups.get(parenLevel));
                    if (parenLevel == typeModifierLevel) {
                        closedTypeModifier = true;
                        typeModifierLevel = 0;
                    }
                    if (parenLevel == castTypeLevel) {
                        castTypeLevel = 0; // the call's ')' ends the type, and is rendered like any other ')'
                    }
                    if (parenLevel == nestedQueryLevel) {
                        rendering = rendering.nestedNames().previous;
                        nestedQueryLevel = rendering == outerRendering ? 0 : rendering.nestedNames().level;
                    }

                    parenLevel--;
                }
            }

            if (castTypeLevel > 0 && parenLevel == castTypeLevel && !inBracedPlaceholder) {
                if (isAngleBracketToken(token)) {
                    castTypeAngleDepth += angleBracketBalance(token);
                } else if (castTypeAngleDepth <= 0) {
                    if (SK.COMMA.equals(token)) {
                        castTypeLevel = 0;
                    } else if (equalsAsciiIgnoreCase(token, "FORMAT") || equalsAsciiIgnoreCase(token, "AT") || equalsAsciiIgnoreCase(token, "DEFAULT")) {
                        if (nextNonTriviaIndex <= i) {
                            nextNonTriviaIndex = findNextNonTriviaIndex(tokens, i);
                        }
                        final String nextNonTrivia = nextNonTriviaIndex < tokens.size() ? tokens.get(nextNonTriviaIndex) : "";
                        if (isCastClauseAfterType(previousNonTrivia, nextNonTrivia)) {
                            // CAST(eventTime AS STRING FORMAT 'YYYY' AT TIME ZONE timeZone): the clause holds expressions, so
                            // the type ends and the clause, timeZone included, is rendered as usual.
                            castTypeLevel = 0;
                        }
                    }
                }
            }

            // The SQL tokenizer can split MyBatis bind names and attributes at spaces or operators.
            // Keep the entire marker out of identifier conversion, then resume after its closing brace.
            // An unterminated marker is not a binding, so the rest of the expression is converted normally.
            boolean placeholder = inBracedPlaceholder;

            if (!placeholder && (token.startsWith("#{") || token.startsWith("${"))) {
                // A marker closes iff some later token ends a brace; memoized because rescanning per unterminated marker is quadratic.
                if (lastBracedPlaceholderEnd == -2) {
                    lastBracedPlaceholderEnd = lastBracedPlaceholderEnd(tokens);
                }

                placeholder = i <= lastBracedPlaceholderEnd;
            }

            if (mapsProperties && parenLevel > nestedQueryLevel && !placeholder && startsNestedQuery(token, previousNonTrivia)) {
                nestedQueryLevel = parenLevel;
                // Use the original converters at every depth. The scope chain carries shadowing
                // and restores the enclosing query without recursively wrapping its converters.
                if (queryIndex == null) {
                    queryIndex = new QueryIndex();
                }
                rendering = outerRendering.forNestedQuery(tokens, queryIndex, i, parenLevel, rendering);
            }

            if (rendering != outerRendering) {
                rendering.nestedNames().currentToken = i;
            }
            final boolean typeNamePart;
            if (placeholder) {
                typeNamePart = typeNameState == TYPE_NAME_PART_EXPECTED;
            } else if (previousCastType && (equalsAsciiIgnoreCase(token, "ARRAY") || equalsAsciiIgnoreCase(token, "VARYING") || "[]".equals(token)
                    || previousArray && token.startsWith("[") && token.endsWith("]"))) {
                // H2 and PostgreSQL accept SQL-standard type suffixes in casts, e.g. ::CHARACTER VARYING ARRAY [10].
                typeNamePart = true;
            } else if (typeNameState == TYPE_NAME_NONE) {
                typeNamePart = false;
            } else if (token.isBlank()) {
                if (typeNameState == TYPE_NAME_PART_EXPECTED) {
                    typeNamePart = true;
                } else {
                    if (nextNonTriviaIndex <= i) {
                        nextNonTriviaIndex = findNextNonTriviaIndex(tokens, i);
                    }
                    typeNamePart = nextNonTriviaIndex < tokens.size() && tokens.get(nextNonTriviaIndex).startsWith(".");
                }
            } else {
                typeNamePart = isTypeNamePart(token, typeNameState);
            }

            final boolean colonSeparatesExpressions = depth > 0 || jsonObjectLevels != null && jsonObjectLevels.get(parenLevel);
            if (placeholder) {
                final int close = bracedPlaceholderEnd(token);
                inBracedPlaceholder = close < 0;

                // The tokenizer keeps a subscript attached to the closing brace. Only the
                // binding itself is opaque. Its index can refer to a mapped property.
                final int suffix = close + 1;

                if (castTypeLevel > 0 || typeNamePart) {
                    sb.append(token);
                } else if (!inBracedPlaceholder && suffix < token.length() && token.charAt(suffix) == '[') {
                    sb.append(token, 0, suffix);
                    appendGluedSuffix(sb, token, suffix, false, rendering, depth, colonSeparatesExpressions);
                    chainable = token.endsWith("]");
                } else if (!inBracedPlaceholder && suffix + 1 < token.length() && token.charAt(suffix) == '.' && isRawIdentifierStart(token, suffix + 1)) {
                    // A marker can supply the entire qualifier. Never prefix its column with the entity alias again.
                    sb.append(token, 0, suffix + 1);
                    appendIdentifierToken(sb, token.substring(suffix + 1), SqlParser.isFunctionName(tokens, i), qualifiedPartConverter, rendering, depth,
                            colonSeparatesExpressions);
                    chainable = endsWithGluedSubscript(token, suffix + 1);
                } else if (!inBracedPlaceholder && suffix < token.length()) {
                    // A marker can be followed by another marker before the actual column.
                    sb.append(token, 0, suffix);
                    appendGluedSuffix(sb, token, suffix, SqlParser.isFunctionName(tokens, i), rendering, depth, colonSeparatesExpressions);
                    chainable = token.endsWith("]");
                } else {
                    sb.append(token);
                }

                // "BY ${col} desc" reads the marker as an operand, "price ${op} cost" as an operator.
                endsOperand = !inBracedPlaceholder && !(afterOperand && token.startsWith("${") && suffix == token.length());

                // A cast after a closed marker belongs to the SQL, including a spaced or qualified type.
                if (!typeNamePart && castTypeLevel == 0) {
                    typeNameState = !inBracedPlaceholder && suffix < token.length() && token.indexOf("::", suffix) >= 0
                            ? typeNameStateAfter(token.substring(suffix))
                            : TYPE_NAME_NONE;
                }
            } else if (castTypeLevel > 0 || typeNamePart) {
                // The type of CAST(x AS numeric(10, 2)), or a part of the name after "::" or COLLATE ("types", '.', ' ',
                // order_status in id :: "types". order_status).
                sb.append(token);
                endsOperand = true;
            } else if (!token.isEmpty() && isRawIdentifierStart(token, 0)) {
                endsOperand = true;
                if (i <= extractFrom) {
                    sb.append(token);
                    endsOperand = i != extractFrom;
                } else if (isSqlVariable(tokens, i)) {
                    sb.append(token);
                } else {
                    // A space or retained comment after a qualification dot can split "t. id" into separate tokens.
                    // Applying the entity's table alias again would produce "t. t.id".
                    final boolean qualified = i > 0 && previousNonTrivia.endsWith(SK.PERIOD);
                    final String keyword = qualified ? null : expressionKeyword(token);
                    boolean keywordPosition = false;
                    if (keyword != null) {
                        if (nextNonTriviaIndex <= i) {
                            nextNonTriviaIndex = findNextNonTriviaIndex(tokens, i);
                        }
                        final String nextNonTrivia = nextNonTriviaIndex < tokens.size() ? tokens.get(nextNonTriviaIndex) : "";
                        // "x IS [NOT] DISTINCT FROM y", unlike a column in "COUNT(DISTINCT from)".
                        if ("DISTINCT".equals(keyword) && (equalsAsciiIgnoreCase(previousNonTrivia, "IS") || equalsAsciiIgnoreCase(previousNonTrivia, "NOT"))
                                && equalsAsciiIgnoreCase(nextNonTrivia, "FROM")) {
                            distinctFrom = nextNonTriviaIndex;
                            keywordPosition = true;
                        } else {
                            keywordPosition = i == distinctFrom || isKeywordPosition(keyword, afterOperand, previousNonTrivia, nextNonTrivia)
                                    || "INTERVAL".equals(keyword) && startsIntervalQuantity(tokens, nextNonTriviaIndex, end)
                                    || callOpening && "(".equals(previousNonTrivia) && ("DISTINCT".equals(keyword) || "ALL".equals(keyword))
                                            && startsAggregateArgument(tokens, nextNonTriviaIndex, end);
                        }
                        if (keywordPosition) {
                            endsOperand = afterOperand && (OPERAND_ENDING_KEYWORDS.contains(keyword) || Keywords.COMPOUND_INTERVAL_UNITS.contains(keyword));
                        } else {
                            endsOperand = !OPERAND_PREFIX_KEYWORDS.contains(keyword) || rendering.mappedPath() != null && rendering.mappedPath().test(token);
                        }
                    }

                    final int first = i;
                    JoinedName joined = null;
                    if (!qualified && qualifiedNames) {
                        joined = joinMappedName(tokens, i, end, rendering.mappedPath());
                        // appendIdentifierToken distinguishes a call from a cast with
                        // type arguments, such as p . fullName::varchar(32).
                        if (joined != null) {
                            token = joined.token();
                            i = joined.lastIndex();
                        }
                    }
                    final int start = sb.length();
                    final boolean functionName = SqlParser.isFunctionName(tokens, i);
                    // SQL Server and SQLite have no ARRAY constructor: in "array [firstName]" the word is a column or table
                    // name and the brackets quote its alias, so convert the one and copy the other.
                    if (rendering.spacedArrays() && !qualified && joined == null && !functionName && equalsAsciiIgnoreCase(token, "ARRAY")) {
                        if (nextNonTriviaIndex <= i) {
                            nextNonTriviaIndex = findNextNonTriviaIndex(tokens, i);
                        }
                        standaloneArray = nextNonTriviaIndex < end && tokens.get(nextNonTriviaIndex).startsWith("[");
                    }
                    if (standaloneArray || keywordPosition && joined == null && !functionName) {
                        // Keep mixed-case operators intact. A spaced ARRAY constructor is syntax even when
                        // an entity maps a property named array to another column.
                        final String converted = qualifiedPartConverter.apply(token);
                        sb.append(equalsAsciiIgnoreCase(converted, standaloneArray ? "ARRAY" : keyword) ? converted : token);
                    } else {
                        appendIdentifierToken(sb, token, functionName, qualified ? qualifiedPartConverter : rendering.wordConverter(), rendering, depth,
                                colonSeparatesExpressions);
                    }
                    if (first != i && sb.length() - start == token.length() && sb.indexOf(token, start) == start) {
                        // Joining was only for lookup. Keep the original spacing when the
                        // mapped spelling is unchanged, including for implicit result labels.
                        sb.setLength(start);
                        for (int j = first; j <= i; j++) {
                            sb.append(tokens.get(j));
                        }
                    } else if (joined != null && joined.hasComment()) {
                        restoreMappedPathComments(sb, start, tokens, first, i, token);
                    }
                    chainable = endsWithGluedSubscript(token, 0);
                }
            } else if (token.length() > 1 && token.charAt(0) == SK._PERIOD && isRawIdentifierStart(token, 1) && i > 0
                    && (endsWithDelimiter(tokens.get(i - 1)) || isExpressionTrivia(tokens.get(i - 1)))) {
                // The tokenizer ends a token at a closing delimiter. For U&"T" UESCAPE '!'.firstName
                // the closing delimiter just before .firstName belongs to the escape character.
                // The unquoted part is still a column name, as it is in t."firstName" (one token, converted above).
                sb.append(SK._PERIOD);
                appendIdentifierToken(sb, token.substring(1), SqlParser.isFunctionName(tokens, i), qualifiedPartConverter, rendering, depth,
                        colonSeparatesExpressions);
                endsOperand = true;
                chainable = endsWithGluedSubscript(token, 1);
            } else if ((afterGluedSubscript || afterStandaloneArray) && token.length() > 1 && token.charAt(0) == '[') {
                endsOperand = true;
                if (SqlParser.subscriptEndIndex(token, 1, false) == token.length() - 1) {
                    // The tokenizer emits matrix[rowIdx][colIdx] as matrix[rowIdx] and [colIdx] (and spaced ARRAY [a]
                    // as ARRAY, " ", [a]). A subscript or spaced ARRAY constructor holds column references like a glued
                    // subscript; on its own it would be copied like a bracket-quoted identifier. The interior must close
                    // exactly at the end of the token, as a subscript does.
                    sb.append('[');
                    final String interior = token.substring(1, token.length() - 1);
                    if (afterStandaloneArray) {
                        appendArrayElements(sb, interior, rendering, depth);
                    } else {
                        appendSubscriptInterior(sb, interior, rendering, depth);
                    }
                    sb.append(']');
                    chainable = true;
                } else {
                    sb.append(token);
                }
            } else {
                endsOperand = parenLevel + 1 != rowLimitLevel && endsOperand(token, afterOperand);
                final int colon = colonSeparatesExpressions ? expressionSeparatorColon(tokens, i, token) : -1;
                if (colon >= 0) {
                    sb.append(token, 0, colon + 1);
                    appendIdentifierToken(sb, token.substring(colon + 1), SqlParser.isFunctionName(tokens, i), rendering.wordConverter(), rendering, depth,
                            false);
                    // Propagate chainable so a chained subscript after the upper bound (e.g. arr[1:matrix[rowIdx][colIdx]])
                    // is recognized as continuing the subscript chain rather than copied as a bracket-quoted identifier.
                    chainable = endsWithGluedSubscript(token, colon + 1);
                } else if (SK.SPACE.equals(token) && (afterStringLiteral || afterHash) && i > 0 && i + 1 < tokens.size()) {
                    // The tokenizer collapses a whitespace run, line breaks and line comments included, into " ". Between two
                    // string literals (even with retained block comments in between) that changes the SQL: the standard (and PostgreSQL)
                    // concatenate adjacent literals only across a line break ('a'\n'b' is 'ab', 'a' 'b' is a syntax error),
                    // so keep a line break that the gap contained, as ParsedSql does. MySQL also needs the line break that ends
                    // "# note", or the comment would take in the rest of the expression.
                    if (afterStringLiteral && nextAfterBlockCommentIndex <= i) {
                        int k = i + 1;
                        while (k < tokens.size() && (SK.SPACE.equals(tokens.get(k)) || tokens.get(k).startsWith("/*"))) {
                            k++;
                        }
                        nextAfterBlockCommentIndex = k;
                        nextAfterBlockCommentIsSingleQuote = k < tokens.size() && tokens.get(k).startsWith("'");
                    }

                    if (afterHash || nextAfterBlockCommentIsSingleQuote) {
                        if (sourceOffsets == null) {
                            // Empty when the text has no line break at all, so most expressions are never aligned.
                            sourceOffsets = containsLineBreak(expr, 0, expr.length())
                                    ? tokenSourceOffsets(expr, tokens, Math.min(end, tokens.size() - 1), rendering.hashComments())
                                    : N.EMPTY_INT_ARRAY;
                        }

                        final boolean lineBreak = sourceOffsets.length > 0 && sourceOffsets[i - 1] >= 0 && sourceOffsets[i + 1] >= 0
                                && containsLineBreak(expr, sourceOffsets[i - 1] + tokens.get(i - 1).length(), sourceOffsets[i + 1]);

                        sb.append(lineBreak ? "\n" : token);
                        afterHash &= !lineBreak;
                    } else {
                        sb.append(token);
                    }
                } else {
                    sb.append(token);
                }
            }

            if (!SK.SPACE.equals(token)) {
                afterHash |= !rendering.hashComments() && token.indexOf('#') >= 0 && !token.contains("#{");
                afterStringLiteral = sb.length() > 0 && sb.charAt(sb.length() - 1) == SK._SINGLE_QUOTE && token.endsWith("'");
            }

            if (typeNamePart) {
                if (!inBracedPlaceholder && !token.isBlank()) {
                    // A part may glue another cast to the name: int:: in id :: int:: my_type.
                    final int afterGluedCast = typeNameStateAfter(token);
                    typeNameState = afterGluedCast != TYPE_NAME_NONE ? afterGluedCast : token.endsWith(".") ? TYPE_NAME_PART_EXPECTED : TYPE_NAME_PART_ENDED;
                    previousCastType |= afterGluedCast != TYPE_NAME_NONE;
                }
            } else if (!placeholder && castTypeLevel == 0) {
                typeNameState = typeNameStateAfter(token);

                if (castCallLevels != null && castCallLevels.get(parenLevel) && equalsAsciiIgnoreCase(token, "AS")) {
                    castTypeLevel = parenLevel;
                    castTypeAngleDepth = 0;
                }
            }

            // A token may end with a new opening marker, even if it follows a non-identifier prefix (":#{b",
            // "1:#{b", "::int#{b") or a closed quote/bracket ("#{map['k']}#{b", "arr[0]#{b"). Leave the option
            // names and values in subsequent tokens alone.
            if (!inBracedPlaceholder && token.length() > 2 && token.indexOf('{') > 0 && hasOpenBracedMarker(token)) {
                if (lastBracedPlaceholderEnd == -2) {
                    lastBracedPlaceholderEnd = lastBracedPlaceholderEnd(tokens);
                }
                inBracedPlaceholder = i < lastBracedPlaceholderEnd;
            }
            afterGluedSubscript = chainable;
            if (!token.isBlank()) {
                // Unlike adjacency, the result type survives trivia inside a group. Track the cast
                // as its name is consumed so that spaced, delimited and qualified types need no backward scan.
                if (!typeNamePart) {
                    previousCastType = closedTypeModifier || typeNameState != TYPE_NAME_NONE && !equalsAsciiIgnoreCase(token, "COLLATE");
                }
                if (arrayGroups != null) {
                    previousArray = chainable && ")".equals(token)
                            || token.endsWith("]") && token.startsWith("[", 5) && SqlParser.matchesAsciiKeyword(token, 0, 5, "ARRAY")
                            || afterStandaloneArray && token.startsWith("[") && token.endsWith("]")
                            || (castTypeLevel > 0 || previousCastType) && (token.endsWith("[]") || equalsAsciiIgnoreCase(token, "ARRAY")
                                    || previousArray && token.startsWith("[") && token.endsWith("]"));
                }
                afterStandaloneArray = standaloneArray;
                afterOperand = endsOperand && !equalsAsciiIgnoreCase(previousNonTrivia, "TOP"); // a column follows TOP 5
                if (")".equals(token) && parenLevel < rowLimitLevel) {
                    rowLimitLevel = 0;
                }
                previousNonTrivia = tokens.get(i);
            }
        }
    }

    /**
     * Whether {@code token} opens a nested query: a {@code SELECT} or {@code WITH} right after a {@code '('}, or the set operator
     * after a parenthesized first operand, as in {@code ((SELECT ...) UNION (SELECT ...) ORDER BY id)}.
     */
    private static boolean startsNestedQuery(final String token, final String previousNonTrivia) {
        return switch (previousNonTrivia) {
            case "(" -> equalsAsciiIgnoreCase(token, "SELECT") || equalsAsciiIgnoreCase(token, "WITH");
            case ")" -> equalsAsciiIgnoreCase(token, "UNION") || equalsAsciiIgnoreCase(token, "INTERSECT") || equalsAsciiIgnoreCase(token, "EXCEPT")
                    || equalsAsciiIgnoreCase(token, "MINUS");
            default -> false;
        };
    }

    /** Whether a token other than a word, marker or type name ends an operand. A {@code ?} after an operand is an operator. */
    private static boolean endsOperand(final String token, final boolean afterOperand) {
        if (token.isEmpty()) {
            return false;
        }
        final char first = token.charAt(0);
        return switch (first) {
            case ')' -> true;
            case '?' -> token.length() == 1 && !afterOperand;
            // :name, :1 or the cast in "(a + 1)::int"
            case ':' -> token.length() > 1 && (isRawIdentifierStart(token, 1) || SqlParser.isAsciiDigit(token.charAt(1)))
                    || token.length() > 2 && token.charAt(1) == ':';
            case '$' -> token.length() > 1;
            case '.' -> token.length() > 1 && SqlParser.isAsciiDigit(token.charAt(1));
            default -> SqlParser.isAsciiDigit(first) || endsWithDelimiter(token);
        };
    }

    // Keywords that an operand follows, so the word after one of them can be a column.
    private static final Set<String> OPERAND_PREFIX_KEYWORDS = Set.of("ALL", "AND", "ANY", "AS", "ASYMMETRIC", "AT", "BETWEEN", "BINARY", "BOTH", "BY", "CASE",
            "COLLATE", "CONNECT_BY_ROOT", "DISTINCT", "DISTINCTROW", "DIV", "ELSE", "ESCAPE", "EXCEPT", "EXISTS", "FETCH", "FILTER", "FROM", "GLOB", "HAVING",
            "HIGH_PRIORITY", "ILIKE", "IN", "INTERSECT", "INTERVAL", "IS", "LATERAL", "LEADING", "LIKE", "LIMIT", "MATCH", "MEMBER", "MINUS", "MOD", "NOT",
            "OF", "OFFSET", "ON", "OR", "OVER", "OVERLAPS", "PERCENT", "PLACING", "PRIOR", "REGEXP", "RLIKE", "SELECT", "SEPARATOR", "SET", "SIMILAR", "SOME",
            "SOUNDS", "SQL_CALC_FOUND_ROWS", "SQL_NO_CACHE", "STRAIGHT_JOIN", "SYMMETRIC", "THEN", "TIES", "TO", "TOP", "TRAILING", "UNION", "UNIQUE", "USING",
            "VALUES", "VARIADIC", "WHEN", "WHERE", "WITH", "WITHIN", "XOR");

    // Keywords after an operand that are followed by another keyword, never by a column: "END desc", "desc nulls last", "'1' day desc".
    private static final Set<String> OPERAND_ENDING_KEYWORDS = Set.of("ASC", "DAY", "DESC", "END", "HOUR", "ISNULL", "MICROSECOND", "MINUTE", "MONTH",
            "NOTNULL", "NULLS", "QUARTER", "SECOND", "WEEK", "YEAR");

    private static final Set<String> OTHER_EXPRESSION_KEYWORDS = Set.of("DATE", "GROUPS", "IGNORE", "LAST", "RANGE", "RESPECT", "RETURNING", "TIME",
            "TIMESTAMP", "VALUE", "WINDOW", "ZONE");

    private static final KeywordIndex EXPRESSION_KEYWORDS = expressionKeywords();

    private static KeywordIndex expressionKeywords() {
        final Set<String> words = new HashSet<>(Keywords.TOKENS);
        words.addAll(OPERAND_PREFIX_KEYWORDS);
        words.addAll(OPERAND_ENDING_KEYWORDS);
        words.addAll(OTHER_EXPRESSION_KEYWORDS);
        return new KeywordIndex(words);
    }

    /**
     * Groups uppercase SQL words by length and first letter. This keeps misses cheap for ordinary identifiers
     * and returns the existing keyword string without uppercasing every candidate in a SQL expression.
     */
    static final class KeywordIndex {
        private record Entry(String word, Entry next) {
        }

        private final Entry[] buckets;

        KeywordIndex(final Set<String> words) {
            int longest = 0;
            for (final String word : words) {
                longest = Math.max(longest, word.length());
            }
            buckets = new Entry[(longest + 1) * 32];
            for (final String word : words) {
                // Keywords.TOKENS also contains punctuation and mixed-case variants.
                if (isUppercaseWord(word)) {
                    final int bucket = bucket(word);
                    buckets[bucket] = new Entry(word, buckets[bucket]);
                }
            }
        }

        private static boolean isUppercaseWord(final String word) {
            for (int i = 0; i < word.length(); i++) {
                final char ch = word.charAt(i);
                if ((ch < 'A' || ch > 'Z') && ch != '_') {
                    return false;
                }
            }
            return !word.isEmpty();
        }

        private static int bucket(final String word) {
            return word.length() * 32 + (word.charAt(0) & 31); // 'A' & 31 and 'a' & 31 are equal.
        }

        String lookup(final String token) {
            if (token.isEmpty() || token.length() >= buckets.length / 32) {
                return null;
            }
            for (Entry entry = buckets[bucket(token)]; entry != null; entry = entry.next()) {
                if (equalsAsciiIgnoreCase(token, entry.word())) {
                    return entry.word();
                }
            }
            return null;
        }
    }

    /** The upper-case spelling of a bare word that SQL can read as a keyword, or {@code null} for any other token. */
    private static String expressionKeyword(final String token) {
        return EXPRESSION_KEYWORDS.lookup(token);
    }

    /**
     * Whether {@code keyword} can only be a keyword at its position. An entity property may have the same name: with
     * {@code @Column("description") String desc}, the {@code desc} of {@code name desc} must not become {@code description}.
     * A word that could be a column ({@code end > 1}) is not reported.
     */
    private static boolean isKeywordPosition(final String keyword, final boolean afterOperand, final String previous, final String next) {
        return afterOperand || switch (keyword) {
            case "ORDER", "GROUP", "PARTITION" -> equalsAsciiIgnoreCase(next, "BY");
            case "BY" -> equalsAsciiIgnoreCase(previous, "ORDER") || equalsAsciiIgnoreCase(previous, "GROUP") || equalsAsciiIgnoreCase(previous, "PARTITION");
            case "WHEN" -> equalsAsciiIgnoreCase(previous, "CASE");
            case "ZONE" -> equalsAsciiIgnoreCase(previous, "TIME");
            case "TO" -> equalsAsciiIgnoreCase(previous, "SIMILAR");
            case "OF" -> equalsAsciiIgnoreCase(previous, "MEMBER");
            case "NOT" -> equalsAsciiIgnoreCase(previous, "IS");
            case "DATE", "TIME", "TIMESTAMP", "INTERVAL" -> !next.isEmpty() && (next.charAt(0) == SK._SINGLE_QUOTE || SqlParser.isAsciiDigit(next.charAt(0)))
                    || "TIME".equals(keyword) && equalsAsciiIgnoreCase(previous, "AT");
            default -> false;
        };
    }

    // In count(distinct day), day starts the argument. In count(distinct), sum(distinct + 1)
    // or (distinct IS NULL), the same word can be a property in its own right.
    private static boolean startsAggregateArgument(final List<String> tokens, final int index, final int end) {
        if (index >= end) {
            return false;
        }
        final String token = tokens.get(index);
        if ("?".equals(token)) {
            // A marker can be the entire argument. With a right operand, '?' can instead test a JSON property.
            final int next = findNextNonTriviaIndex(tokens, index);
            return next < end && (")".equals(tokens.get(next)) || ",".equals(tokens.get(next)));
        }
        return startsModifierOperand(token);
    }

    private static boolean startsModifierOperand(final String token) {
        if (token.isEmpty()) {
            return false;
        }
        if (!isRawIdentifierStart(token, 0)) {
            return SqlParser.isAsciiDigit(token.charAt(0)) || "?".equals(token) || "'\"`[(:$#@".indexOf(token.charAt(0)) >= 0 && !token.startsWith("::");
        }
        return switch (token.toUpperCase(Locale.ROOT)) {
            case "IS", "ISNULL", "NOTNULL", "NOT", "IN", "AND", "OR", "XOR", "LIKE", "ILIKE", "BETWEEN", "COLLATE", "AS", "AT", "REGEXP", "RLIKE", "GLOB", "SIMILAR", "MATCH", "DIV", "MOD" -> false;
            default -> true;
        };
    }

    private static boolean startsIntervalQuantity(final List<String> tokens, final int quantity, final int end) {
        if (quantity >= end || !startsModifierOperand(tokens.get(quantity))) {
            return false;
        }
        final int unit = findNextNonTriviaIndex(tokens, quantity);
        if (unit >= end) {
            return false;
        }
        final String name = tokens.get(unit).toUpperCase(Locale.ROOT);
        return switch (name) {
            case "MICROSECOND", "SECOND", "MINUTE", "HOUR", "DAY", "WEEK", "MONTH", "QUARTER", "YEAR" -> true;
            default -> Keywords.COMPOUND_INTERVAL_UNITS.contains(name);
        };
    }

    // The states of the name after a "::" cast or COLLATE, which appendRawExpressionTokens copies as written.
    private static final int TYPE_NAME_NONE = 0;
    private static final int TYPE_NAME_PART_EXPECTED = 1; // after "::", COLLATE or a '.': a name part may follow
    private static final int TYPE_NAME_PART_ENDED = 2; // after a name part: a '.' may continue the name

    /** A grouping parenthesis preserves its value, as do a few calls when their last operand is an array. */
    static boolean preservesArrayResult(final String before) {
        return before.isEmpty() || !isRawIdentifierStart(before, 0) && !endsWithDelimiter(before) || equalsAsciiIgnoreCase(before, "THEN")
        // FROM also supplies the temporary-table context for a projection cursor. Like SELECT,
        // it must not turn a leading parenthesized expression into a scalar function call.
                || equalsAsciiIgnoreCase(before, "ELSE") || equalsAsciiIgnoreCase(before, "SELECT") || equalsAsciiIgnoreCase(before, "FROM")
                || equalsAsciiIgnoreCase(before, "COALESCE") || equalsAsciiIgnoreCase(before, "IFNULL") || equalsAsciiIgnoreCase(before, "NULLIF")
                || equalsAsciiIgnoreCase(before, "NVL") || equalsAsciiIgnoreCase(before, "LEAST") || equalsAsciiIgnoreCase(before, "GREATEST")
                || equalsAsciiIgnoreCase(before, "ARRAY_CAT") || equalsAsciiIgnoreCase(before, "ARRAY_CONCAT")
                || equalsAsciiIgnoreCase(before, "ARRAY_PREPEND");
    }

    /** Whether a '(' preceded by {@code previousNonTrivia} opens a {@code CAST}, {@code TRY_CAST} or {@code SAFE_CAST} call. */
    static boolean isCastCall(final String previousNonTrivia) {
        return equalsAsciiIgnoreCase(previousNonTrivia, "CAST") || equalsAsciiIgnoreCase(previousNonTrivia, "TRY_CAST")
                || equalsAsciiIgnoreCase(previousNonTrivia, "SAFE_CAST");
    }

    /**
     * Whether a {@code FORMAT}, {@code AT} or {@code DEFAULT} keyword starts a clause after the type of a {@code CAST}
     * call once the type has a complete name. A word right after {@code AS} or a {@code '.'}, or right before a {@code '.'},
     * is part of the type's name instead: the schema in {@code CAST(id AS format . order_status)}.
     */
    private static boolean isCastClauseAfterType(final String previousNonTrivia, final String nextNonTrivia) {
        return !equalsAsciiIgnoreCase(previousNonTrivia, "AS") && !previousNonTrivia.endsWith(".") && !nextNonTrivia.startsWith(".");
    }

    /** Index of the nearest non-trivia token after {@code tokens[index]}, or {@code tokens.size()} if none. */
    private static int findNextNonTriviaIndex(final List<String> tokens, final int index) {
        for (int i = index + 1, size = tokens.size(); i < size; i++) {
            if (!isExpressionTrivia(tokens.get(i))) {
                return i;
            }
        }

        return tokens.size();
    }

    private static boolean isExpressionTrivia(final String token) {
        return token.isBlank() || token.startsWith("/*") || SqlParser.isRetainedLineComment(token);
    }

    /** Whether {@code token} consists of {@code '<'} and {@code '>'} only, as the tokenizer emits them in {@code STRUCT<a INT64>}. */
    private static boolean isAngleBracketToken(final String token) {
        for (int i = 0, len = token.length(); i < len; i++) {
            final char ch = token.charAt(i);

            if (ch != '<' && ch != '>') {
                return false;
            }
        }

        return !token.isEmpty();
    }

    /** The number of {@code '<'} in {@code token} minus the number of {@code '>'}. */
    private static int angleBracketBalance(final String token) {
        int balance = 0;

        for (int i = 0, len = token.length(); i < len; i++) {
            balance += token.charAt(i) == '<' ? 1 : -1;
        }

        return balance;
    }

    /**
     * Whether non-blank {@code token} continues the name after a {@code ::} cast or {@code COLLATE}: a name part
     * (a word or a delimited identifier) where one is expected, or a {@code '.'} that continues the name after a part.
     */
    private static boolean isTypeNamePart(final String token, final int state) {
        final char first = token.charAt(0);

        return state == TYPE_NAME_PART_EXPECTED ? isRawIdentifierStart(token, 0) || first == SK._DOUBLE_QUOTE || first == SK._BACKTICK || first == '['
                : first == SK._PERIOD;
    }

    /**
     * The state after a token that was rendered as usual: a {@code ::} or {@code COLLATE} starts a name, and a token
     * that glues a type to a cast ({@code id::"types"}, {@code id::types.}) leaves its name open to more parts.
     */
    private static int typeNameStateAfter(final String token) {
        if (equalsAsciiIgnoreCase(token, "COLLATE")) {
            return TYPE_NAME_PART_EXPECTED;
        }

        final int typeStart = gluedCastTypeStart(token);

        if (typeStart < 0) {
            return TYPE_NAME_NONE;
        }

        return typeStart == token.length() || token.endsWith(".") ? TYPE_NAME_PART_EXPECTED : TYPE_NAME_PART_ENDED;
    }

    /** The index just past the last {@code ::} in {@code token} outside quoted regions and subscripts, or {@code -1}. */
    private static int gluedCastTypeStart(final String token) {
        if (token.length() < 2 || token.indexOf("::") < 0) {
            return -1;
        }

        int typeStart = -1;
        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(token);

        for (int i = 0, len = token.length(); i < len; i++) {
            final char ch = token.charAt(i);

            if ((ch == '#' || ch == '$') && i + 1 < len && token.charAt(i + 1) == '{') {
                final int close = bracedMarkerClose(token, i + 2, quotes);
                if (close < 0) {
                    break;
                }
                i = close;
            } else if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK) {
                i = SqlParser.parameterQuotedRegionEnd(token, i, true, quotes);
            } else if (ch == '[') {
                i = SqlParser.subscriptEndIndex(token, i + 1, false, quotes);
            } else if (ch == ':' && i + 1 < len && token.charAt(i + 1) == ':') {
                typeStart = i + 2;
                i++;
            }
        }

        return typeStart;
    }

    /**
     * Whether the identifier token that starts at {@code from} of {@code token} ends with a subscript or array
     * constructor glued to its name ({@code arr[1]}, {@code ARRAY[1, 2]}), rather than with a bracket-quoted part
     * of a qualified name ({@code t.[col]}).
     */
    private static boolean endsWithGluedSubscript(final String token, final int from) {
        return token.endsWith("]") && identifierNameEnd(token, from) < token.length() - 1;
    }

    /** Checks the half-open source range for an SQL line terminator (CR or LF). */
    static boolean containsLineBreak(final String text, final int fromIndex, final int toIndex) {
        for (int i = fromIndex; i < toIndex; i++) {
            final char ch = text.charAt(i);

            if (ch == '\n' || ch == '\r') {
                return true;
            }
        }

        return false;
    }

    /**
     * Appends a token that starts with an identifier character. A plain name goes through {@code nameConverter}
     * unless it names a function. When more text is glued to the name, only the name is converted and the rest
     * goes through {@link #appendGluedSuffix}.
     */
    private static void appendIdentifierToken(final StringBuilder sb, final String token, final boolean functionName, final UnaryOperator<String> nameConverter,
            final ExpressionRendering rendering, final int depth, final boolean colonSeparatesExpressions) {
        final int nameEnd = identifierNameEnd(token, 0);

        if (nameEnd == token.length()) {
            sb.append(functionName ? token : nameConverter.apply(token));
            return;
        }

        final char next = token.charAt(nameEnd);

        if (next == SK._SINGLE_QUOTE || next == SK._DOUBLE_QUOTE || next == SK._BACKTICK) {
            // A literal with an introducer, such as N'text', _utf8mb4'text', X'0F' or MySQL's _latin1"text".
            // Converting the prefix could change the literal's meaning.
            sb.append(token);
            return;
        }

        if (functionName && !containsGluedColon(token, nameEnd)) {
            // A function name with glued text, such as my_func_${ver}(x): the marker is part of the name, so converting
            // the leading part would call a different function. Only a ':' splits a function token into a column and
            // a trailing function or type: unitPrice::numeric(10, 2), or the slice arr[lo:fn(x)] inside a subscript.
            sb.append(token);
            return;
        }

        // Converting the whole token used to rename bind markers (myTags[:tagIndex] -> my_tags[:tag_index]), rewrite
        // quoted cast targets (::"OrderStatus"), rename functions inside a subscript, and turn spaces into '_'. A
        // function check on the whole token also skipped the column in unitPrice::numeric(10, 2). Convert only the
        // leading name. ARRAY[...] is the array constructor keyword, not a column.
        final String name = token.substring(0, nameEnd);
        sb.append(next == '[' && equalsAsciiIgnoreCase(name, "ARRAY") ? name : nameConverter.apply(name));

        appendGluedSuffix(sb, token, nameEnd, functionName, rendering, depth, colonSeparatesExpressions);
    }

    /**
     * Splits each token at the runs of non-ASCII spaces glued inside it (an IME's ideographic U+3000, NBSP, ...). The
     * tokenizer splits only at ASCII whitespace, so text such as {@code firstName}+U+3000+{@code =} or
     * {@code createTime::date}+U+3000 arrives as one token, and a database would read the space as part of an identifier,
     * naming a column that does not exist. Each run outside quoted regions, subscripts and braced markers becomes a plain
     * {@code " "} token, so the parts render exactly like separately written words (names converted, functions, keywords
     * and collations kept). Returns {@code tokens} itself when no token needs splitting.
     */
    private static List<String> splitAtNonSeparatorWhitespace(final List<String> tokens, final boolean dollarQuotes) {
        // Only a character above U+007F can be a non-separator space (see isNonSeparatorWhitespace): all-ASCII tokens,
        // the common case, need none of the quote- and marker-aware scanning below.
        if (allAscii(tokens)) {
            return tokens;
        }

        List<String> result = null;
        int lastSplitSpace = -1; // index in result of the most recent " " produced by a split
        String delimiter = null;
        int lastMarkerEnd = -2;
        Map<String, Integer> lastDollarTagEnds = null;
        final String[] openDelimiter = new String[1];
        final int[] openDelimiterEnd = new int[1];

        for (int i = 0, size = tokens.size(); i < size; i++) {
            final String token = tokens.get(i);
            // Both dollar quotes and braced markers can span tokens. Track their delimiter so a
            // marker-like sequence inside a dollar literal cannot hide spaces after the literal.
            int from = 0;
            boolean afterDollarClose = false;
            if (delimiter != null) {
                final int close = "}".equals(delimiter) ? bracedPlaceholderEnd(token) : token.indexOf(delimiter);
                if (close < 0) {
                    if (result != null) {
                        result.add(token);
                    }
                    continue;
                }
                from = close + delimiter.length();
                afterDollarClose = !"}".equals(delimiter);
                delimiter = null;
            }

            int start = 0;
            boolean markersClose = true;
            while (from < token.length()) {
                openDelimiter[0] = null;
                final int ws = indexOfSplittableWhitespace(token, from, dollarQuotes, afterDollarClose, markersClose, openDelimiter, openDelimiterEnd);
                afterDollarClose = false;
                if (ws < 0) {
                    final String opened = openDelimiter[0];
                    if ("}".equals(opened)) {
                        if (lastMarkerEnd == -2) {
                            lastMarkerEnd = lastBracedPlaceholderEnd(tokens);
                        }
                        if (i < lastMarkerEnd) {
                            delimiter = "}";
                            break;
                        }
                        // Unmatched "#{/${" with no closing brace anywhere later: advance past the 2-char opener
                        // so non-ASCII whitespace later in this same token is still split cleanly. No later opener in
                        // this token closes either; looking for its brace again each time would be quadratic.
                        markersClose = false;
                        from = openDelimiterEnd[0];
                        continue;
                    } else if (opened != null) {
                        // Only carry an unclosed dollar tag into later tokens when a matching closing tag exists
                        // later; otherwise a lone MySQL identifier such as $$ would swallow the rest of the SQL.
                        if (lastDollarTagEnds == null) {
                            if (hasLaterTokenContaining(tokens, i + 1, opened)) {
                                delimiter = opened;
                                break;
                            } else {
                                // Index all tags after the first failed lookup so repeated unmatched tags stay O(n).
                                lastDollarTagEnds = lastDollarTagTokenIndexes(tokens);
                            }
                        } else if (lastDollarTagEnds.getOrDefault(opened, -1) > i) {
                            delimiter = opened;
                            break;
                        }
                        from = openDelimiterEnd[0];
                        continue;
                    }
                    break;
                }

                if (result == null) {
                    result = new ArrayList<>(size + 8);
                    result.addAll(tokens.subList(0, i));
                }
                if (ws > start) {
                    result.add(token.substring(start, ws));
                }

                // A leading space carries no meaning, and consecutive spaces collapse into one, as the tokenizer does.
                if (!result.isEmpty() && !endsWithSpaceToken(result)) {
                    result.add(SK.SPACE);
                    lastSplitSpace = result.size() - 1;
                }

                start = ws + 1;

                while (start < token.length() && isNonSeparatorWhitespace(token.charAt(start))) {
                    start++;
                }
                from = start;
            }

            if (result != null && start < token.length()) {
                if (SK.SPACE.equals(token) && endsWithSpaceToken(result)) {
                    // An original ASCII space backs this split-off space, so keep it even at the end.
                    lastSplitSpace = -1;
                } else {
                    result.add(token.substring(start));
                }
            }
        }

        if (result != null && lastSplitSpace >= 0 && lastSplitSpace == result.size() - 1) {
            result.remove(lastSplitSpace); // a trailing space produced by a split
        }

        return result == null ? tokens : result;
    }

    private static boolean hasLaterTokenContaining(final List<String> tokens, final int fromIndex, final String tag) {
        for (int i = fromIndex, size = tokens.size(); i < size; i++) {
            if (tokens.get(i).contains(tag)) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Integer> lastDollarTagTokenIndexes(final List<String> tokens) {
        final Map<String, Integer> lastByTag = new HashMap<>();
        for (int i = 0, size = tokens.size(); i < size; i++) {
            final String token = tokens.get(i);
            for (int p = token.indexOf('$'); p >= 0;) {
                final int q = token.indexOf('$', p + 1);
                if (q < 0) {
                    break;
                }
                if (SqlParser.isDollarQuoteTagBody(token, p + 1, q)) {
                    lastByTag.put(q == p + 1 ? "$$" : token.substring(p, q + 1), i);
                }
                p = q;
            }
        }
        return lastByTag;
    }

    private static boolean endsWithSpaceToken(final List<String> tokens) {
        return !tokens.isEmpty() && SK.SPACE.equals(tokens.get(tokens.size() - 1));
    }

    /**
     * Returns the index of the first non-ASCII whitespace character in {@code token} at or after {@code from}
     * outside quoted regions, subscripts, braced markers, and dollar-quoted literals (using dialect-specific dollar
     * quoting), or {@code -1} if none. Braced markers are plain text unless {@code markersClose}. Reports an open marker or
     * dollar tag in {@code openDelimiter[0]} and the position just past its opener in {@code openDelimiterEnd[0]} so scanning
     * can either continue across tokens or resume past an unmatched opener.
     */
    private static int indexOfSplittableWhitespace(final String token, final int from, final boolean dollarQuotes, final boolean afterDollarClose,
            final boolean markersClose, final String[] openDelimiter, final int[] openDelimiterEnd) {
        final int len = token.length();

        if (from == 0 && (len == 0 || "'\"`[".indexOf(token.charAt(0)) >= 0 || token.startsWith("--") || token.startsWith("/*")
                || SqlParser.isRetainedLineComment(token))) {
            return -1;
        }

        SqlParser.QuoteScanMemo quotes = null;
        // A closing dollar tag ends with '$', which isByteLexerIdentifierChar treats as a name character.
        // Track the boundary index directly after a closed dollar quote so adjacent $$...$$$$...$$ still opens.
        int dollarBoundary = afterDollarClose ? from : -1;

        for (int i = from; i < len; i++) {
            final char ch = token.charAt(i);

            if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK) {
                quotes = SqlParser.quoteMemoAt(token, i, quotes);
                i = SqlParser.parameterQuotedRegionEnd(token, i, true, quotes);
            } else if (ch == '[') {
                // A ']' in a dollar quote or comment cannot expose a space inside a literal.
                i = SqlParser.subscriptEndIndex(token, i + 1, false, quotes);
            } else if (markersClose && (ch == '#' || ch == '$') && i + 1 < len && token.charAt(i + 1) == '{') {
                final int close = bracedMarkerClose(token, i + 2, quotes);

                if (close < 0) {
                    openDelimiter[0] = "}";
                    openDelimiterEnd[0] = i + 2;
                    return -1;
                }

                i = close;
            } else if (ch == '$' && dollarQuotes) {
                final int tagEnd = i == dollarBoundary ? SqlParser.dollarQuoteTagEndAtBoundary(token, i) : SqlParser.dollarQuoteTagEnd(token, i, true);
                if (tagEnd >= 0) {
                    final String tag = tagEnd == i + 1 ? "$$" : token.substring(i, tagEnd + 1);
                    final int close = token.indexOf(tag, tagEnd + 1);
                    if (close < 0) {
                        openDelimiter[0] = tag;
                        openDelimiterEnd[0] = tagEnd + 1;
                        return -1;
                    }
                    dollarBoundary = close + tag.length();
                    i = dollarBoundary - 1;
                }
            } else if (isNonSeparatorWhitespace(ch)) {
                return i;
            }
        }

        return -1;
    }

    /**
     * Like ParsedSql, distinguish a compact JSON or slice separator from a named binding.
     * Closing delimiters end the previous token, but the lower bound in {@code arr[2:hi]}
     * stays on the same token as its colon. A {@code ::} cast matches neither case.
     */
    private static int expressionSeparatorColon(final List<String> tokens, final int index, final String token) {
        final int len = token.length();
        if (index > 0 && len > 1 && token.charAt(0) == ':' && isRawIdentifierStart(token, 1)) {
            final String previous = tokens.get(index - 1);
            final boolean followsValue = ")".equals(previous) || endsWithDelimiter(previous)
                    || previous.startsWith("$") && SqlParser.parameterDollarQuoteEnd(previous, 0) == previous.length();
            return followsValue ? 0 : -1;
        }
        int i = 0;

        while (i < len && token.charAt(i) >= '0' && token.charAt(i) <= '9') {
            i++;
        }

        return i > 0 && i + 1 < len && token.charAt(i) == ':' && isRawIdentifierStart(token, i + 1) ? i : -1;
    }

    /** A Unicode space or whitespace character that the tokenizer keeps inside a word (it splits only at ASCII whitespace). */
    static boolean isNonSeparatorWhitespace(final char ch) {
        return ch > 0x7F && isWhitespaceOrSpaceChar(ch);
    }

    /** Whether every character of every token is at or below {@code U+007F}. */
    private static boolean allAscii(final List<String> tokens) {
        for (final String token : tokens) {
            for (int j = 0, len = token.length(); j < len; j++) {
                if (token.charAt(j) > 0x7F) {
                    return false;
                }
            }
        }

        return true;
    }

    /**
     * Whether {@code token} has a {@code ':'} at or after {@code from} outside glued markers, subscripts and quoted
     * regions, that is a cast ({@code ::}) or a slice separator.
     */
    private static boolean containsGluedColon(final String token, final int from) {
        final int len = token.length();
        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(token);

        for (int i = from; i < len; i++) {
            final char ch = token.charAt(i);

            if (ch == ':') {
                return true;
            } else if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK) {
                return false; // a quoted region always ends the token
            } else if ((ch == '#' || ch == '$') && i + 1 < len && token.charAt(i + 1) == '{') {
                final int close = bracedMarkerClose(token, i + 2, quotes);

                if (close < 0) {
                    return false;
                }

                i = close;
            } else if (ch == '[') {
                i = SqlParser.subscriptEndIndex(token, i + 1, false, quotes);
            }
        }

        return false;
    }

    /**
     * Returns where the name that starts at {@code from} of a raw-expression token ends. The name can contain letters,
     * digits, {@code '_'}, {@code '$'} (but not the start of a <code>${</code> marker), non-ASCII identifier
     * characters and qualifying dots. A delimited part that follows a dot ({@code t."firstName"}, {@code t.[col]})
     * also belongs to the name.
     */
    private static int identifierNameEnd(final String token, final int from) {
        final int len = token.length();
        int i = from;

        while (i < len) {
            final char ch = token.charAt(i);

            if (ch == SK._PERIOD) {
                final char following = i + 1 < len ? token.charAt(i + 1) : 0;

                if (following == SK._DOUBLE_QUOTE || following == SK._BACKTICK || following == '[') {
                    i = skipQuotedIdentifier(token, i + 2, following == '[' ? ']' : following) + 1;
                } else {
                    i++;
                }
            } else if (ch == '$' ? i + 1 == len || token.charAt(i + 1) != '{' : isIdentifierNameChar(ch)) {
                i++;
            } else {
                break;
            }
        }

        return Math.min(i, len);
    }

    private static boolean isIdentifierNameChar(final char ch) {
        return ch < 128 ? ch == '_' || (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z') || (ch >= '0' && ch <= '9')
                : Character.isUnicodeIdentifierPart(ch) || Character.isSurrogate(ch);
    }

    /**
     * Appends the text of {@code token} that follows its leading name (from {@code from} on). The text is copied
     * as written, for example a {@code ::type} cast, a glued <code>${...}</code> or <code>#{...}</code> marker, or a
     * quoted region, which always ends the token. The exceptions hold column references and are converted: the
     * interior of an array subscript or constructor glued to a name, rendered like a nested expression; a name
     * after a closed marker and a dot (<code>log_${month}.createdAt</code>), the upper bound of a
     * slice ({@code lo:hi}) and the value after a JSON object key ({@code keyName:columnName}).
     */
    private static void appendGluedSuffix(final StringBuilder sb, final String token, final int from, final boolean functionName,
            final ExpressionRendering rendering, final int depth, final boolean colonSeparatesExpressions) {
        final int len = token.length();
        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(token);
        int copiedTo = from;
        int i = from;
        // Start index of the name directly preceding '[', so both ARRAY[[a, b]] and JSON_OBJECT(k:ARRAY[[a, b]])
        // recognize ARRAY as an array constructor (while dotted names such as log_${m}.array[[a]] stay ordinary columns).
        int arrayNameStart = 0;

        while (i < len) {
            final char ch = token.charAt(i);

            if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK) {
                break;
            } else if ((ch == '#' || ch == '$') && i + 1 < len && token.charAt(i + 1) == '{') {
                final int close = bracedMarkerClose(token, i + 2, quotes);

                if (close < 0) {
                    break;
                }

                i = close + 1;
                arrayNameStart = -1;

                if (i + 1 < len && token.charAt(i) == SK._PERIOD && isRawIdentifierStart(token, i + 1)) {
                    // A marker that completes a table name (log_${yearMonth}.createdAt, a sharded table): the name after the
                    // dot is a column of that table, converted like the column after a delimited qualifier ("T".firstName).
                    sb.append(token, copiedTo, i + 1);
                    i = appendGluedName(sb, token, i + 1, functionName, rendering.qualifiedPartConverter(), false);
                    copiedTo = i;
                }
            } else if (ch == ':' && colonSeparatesExpressions && i + 1 < len && isRawIdentifierStart(token, i + 1)
                    && (SqlParser.isGluedSubscript(token, i) || token.charAt(i - 1) == ']')) {
                // A ':' glued after a name or ']' separates a key or lower bound from the following
                // expression. A "::" cast never matches because each colon is adjacent to the other.
                sb.append(token, copiedTo, i + 1);
                arrayNameStart = i + 1;
                i = appendGluedName(sb, token, i + 1, functionName, rendering.wordConverter(), true);
                copiedTo = i;
            } else if (ch == '[' && SqlParser.isGluedSubscript(token, i)) {
                final int close = SqlParser.subscriptEndIndex(token, i + 1, false, quotes);

                if (close >= len) {
                    break; // unterminated: copy the rest as written
                }

                sb.append(token, copiedTo, i).append('[');
                final String interior = token.substring(i + 1, close);
                if (arrayNameStart >= 0 && SqlParser.matchesAsciiKeyword(token, arrayNameStart, i, "ARRAY")) {
                    appendArrayElements(sb, interior, rendering, depth);
                } else {
                    appendSubscriptInterior(sb, interior, rendering, depth);
                }
                sb.append(']');
                i = close + 1;
                copiedTo = i;
                arrayNameStart = -1;
            } else {
                arrayNameStart = -1;
                i++;
            }
        }

        sb.append(token, copiedTo, len);
    }

    /**
     * Appends the name that starts at {@code nameStart} of {@code token} through {@code converter} and returns where
     * it ends. The name is copied as written when it is the function name that ends a function token, when it
     * introduces a quoted literal, or when {@code allowArrayConstructor} is {@code true} and it is {@code ARRAY} before {@code '['}.
     */
    private static int appendGluedName(final StringBuilder sb, final String token, final int nameStart, final boolean functionName,
            final UnaryOperator<String> converter, final boolean allowArrayConstructor) {
        final int nameEnd = identifierNameEnd(token, nameStart);
        final boolean keep;

        if (nameEnd == token.length()) {
            keep = functionName;
        } else {
            final char next = token.charAt(nameEnd);
            keep = next == SK._SINGLE_QUOTE || next == SK._DOUBLE_QUOTE || next == SK._BACKTICK
                    || allowArrayConstructor && next == '[' && SqlParser.matchesAsciiKeyword(token, nameStart, nameEnd, "ARRAY");
        }

        if (keep) {
            sb.append(token, nameStart, nameEnd);
        } else {
            sb.append(converter.apply(token.substring(nameStart, nameEnd)));
        }

        return nameEnd;
    }

    /**
     * Returns the index of the quote that closes the region whose content starts at {@code fromIndex}, reading
     * it as the tokenizer does. A quote after an odd run of backslashes is escaped, and a doubled quote is an
     * escaped quote. Returns {@code text.length()} if the region is unterminated.
     */
    static int backslashEscapedQuoteEnd(final String text, final int fromIndex, final char quote) {
        return SqlParser.quotedTokenEndIndex(text, fromIndex, quote, true);
    }

    /**
     * How many glued subscripts deep interiors are rendered as nested expressions. Each level re-tokenizes its
     * interior, so the bound keeps pathological nesting ({@code a[a[a[...]]]}) linear in time and stack depth.
     */
    private static final int MAX_RENDERED_SUBSCRIPT_DEPTH = 8;

    /**
     * In ARRAY[[a, b], ARRAY[c, d]] each bare row is an expression list. On its own it looks
     * like a bracket-quoted identifier to the tokenizer. Descend only at element boundaries,
     * leaving qualified names, function arguments and ordinary subscripts to the expression renderer.
     */
    private static void appendArrayElements(final StringBuilder sb, final String interior, final ExpressionRendering rendering, final int depth) {
        if (depth >= MAX_RENDERED_SUBSCRIPT_DEPTH || interior.indexOf('[') < 0) {
            appendSubscriptInterior(sb, interior, rendering, depth);
            return;
        }

        final boolean dollarQuotes = !rendering.backslashEscapesOnly();

        // A comment in a gap between rows makes the whole interior verbatim.
        if (containsUnquotedCommentOrHash(interior, true, dollarQuotes)) {
            sb.append(interior);
            return;
        }

        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(interior);
        final int len = interior.length();
        int element = skipSqlWhitespace(interior, 0);
        int copiedTo = 0;
        int parens = 0;
        int dollarBoundary = -1;
        for (int i = element; i < len; i++) {
            final char ch = interior.charAt(i);
            if (ch == '[') {
                final int close = SqlParser.subscriptEndIndex(interior, i + 1, false, quotes);
                if (i == element && close < len) {
                    appendArraySegment(sb, interior, copiedTo, i, rendering, depth);
                    sb.append('[');
                    appendArrayElements(sb, interior.substring(i + 1, close), rendering, depth + 1);
                    sb.append(']');
                    copiedTo = close + 1;
                }
                i = close;
            } else if (ch == '(') {
                parens++;
            } else if (ch == ')') {
                parens--;
            } else if (ch == ',' && parens == 0) {
                element = skipSqlWhitespace(interior, i + 1);
            } else {
                final int regionEnd = subscriptRegionEnd(interior, i, quotes, i == dollarBoundary, dollarQuotes);
                if (dollarQuotes && ch == '$' && regionEnd > i) {
                    dollarBoundary = regionEnd + 1;
                }
                i = regionEnd;
            }
        }
        appendArraySegment(sb, interior, copiedTo, len, rendering, depth);
    }

    /** Preserve the separators around bare rows and render any intervening expressions normally. */
    private static void appendArraySegment(final StringBuilder sb, final String text, final int start, final int end, final ExpressionRendering rendering,
            final int depth) {
        int first = start;
        while (first < end && (text.charAt(first) == ',' || SqlParser.isTokenWhitespace(text.charAt(first)))) {
            first++;
        }
        int last = end;
        while (last > first && (text.charAt(last - 1) == ',' || SqlParser.isTokenWhitespace(text.charAt(last - 1)))) {
            last--;
        }

        sb.append(text, start, first);
        if (first < last) {
            appendSubscriptInterior(sb, text.substring(first, last), rendering, depth);
        }
        sb.append(text, last, end);
    }

    /** Skip quotes and comments just as the subscript delimiter scan does. Dollar tags inside either are inert. */
    private static int subscriptRegionEnd(final String text, final int index, final SqlParser.QuoteScanMemo quotes, final boolean dollarBoundary,
            final boolean dollarQuotes) {
        return switch (text.charAt(index)) {
            case SK._SINGLE_QUOTE, SK._DOUBLE_QUOTE, SK._BACKTICK -> SqlParser.parameterQuotedRegionEnd(text, index, true, quotes);
            case '$' -> dollarQuotes ? Math.max(index,
                    (dollarBoundary ? SqlParser.parameterDollarQuoteEndAtBoundary(text, index, quotes) : SqlParser.parameterDollarQuoteEnd(text, index, quotes))
                            - 1)
                    : index;
            case '-' -> text.startsWith("--", index) ? lineEnd(text, index + 2) : index;
            case '/' -> {
                if (!text.startsWith("/*", index)) {
                    yield index;
                }
                final int close = nestedBlockCommentEnd(text, index + 2);
                yield close < 0 ? text.length() : close + 1;
            }
            default -> index;
        };
    }

    /**
     * Renders the interior of a glued array subscript or constructor. The outer tokenizer kept any comment or
     * {@code '#'} inside the brackets as part of the subscript. Tokenized on its own, that text would be
     * stripped as a comment, so an interior with a {@code '#'}, {@code --} or <code>/*</code> outside its quoted
     * regions and closed <code>#{...}</code> markers is copied as written instead. So is an interior nested deeper than
     * {@link #MAX_RENDERED_SUBSCRIPT_DEPTH}. A dollar-quoted string in the interior is copied as written, and the text
     * from one that stops conversion, as at the top level of {@link #appendRawExpression}.
     */
    private static void appendSubscriptInterior(final StringBuilder sb, final String interior, final ExpressionRendering rendering, final int depth) {
        final boolean dollarQuotes = !rendering.backslashEscapesOnly();
        if (depth >= MAX_RENDERED_SUBSCRIPT_DEPTH || interior.isBlank() || containsUnquotedCommentOrHash(interior, false, dollarQuotes)) {
            sb.append(interior);
            return;
        }

        // Preserve leading ASCII whitespace inside "[  'key' ]": the tokenizer skips leading trivia before its
        // first token, whereas internal/trailing whitespace is kept.
        int leadingSpaces = 0;
        while (leadingSpaces < interior.length() && SqlParser.isTokenWhitespace(interior.charAt(leadingSpaces))) {
            leadingSpaces++;
        }
        if (leadingSpaces > 0) {
            sb.append(interior, 0, leadingSpaces);
        }
        final String body = leadingSpaces == 0 ? interior : interior.substring(leadingSpaces);

        List<String> interiorTokens = splitAtNonSeparatorWhitespace(tokenizeSubscriptInterior(body, rendering.tokenizer(), dollarQuotes), dollarQuotes);
        int verbatimStart = -1;

        if (dollarQuotes && body.indexOf('$') >= 0) {
            final int[] verbatimFrom = { -1 };
            interiorTokens = mergeDollarQuotedStrings(body, interiorTokens, verbatimFrom, rendering.hashComments());
            verbatimStart = verbatimFrom[0];
        }

        appendRawExpressionTokens(sb, body, interiorTokens, interiorTokens.size(), rendering, depth + 1);

        if (verbatimStart >= 0) {
            sb.append(body, verbatimStart, body.length());
        }
    }

    /**
     * Keeps a nested bracket group intact if removing its enclosing subscript would cause the tokenizer to
     * stop at a quoted {@code ]}. For example, in {@code arr[['a]  as  b'] + rowIndex]} the inner group looks
     * like a bracket-quoted name in isolation. Splitting it at the first {@code ]} changes the literal and hides
     * {@code rowIndex}. Tokenize the surrounding expression normally, preserving its identifier conversions.
     */
    private static List<String> tokenizeSubscriptInterior(final String interior, final SqlParser.Tokenizer tokenizer, final boolean dollarQuotes) {
        if (interior.indexOf('[') < 0 || interior.indexOf(SK._SINGLE_QUOTE) < 0 && interior.indexOf(SK._DOUBLE_QUOTE) < 0 && interior.indexOf(SK._BACKTICK) < 0
                && (!dollarQuotes || interior.indexOf('$') < 0)) {
            return tokenizer.tokenize(interior);
        }

        final int len = interior.length();
        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(interior);
        List<String> tokens = null;
        int start = 0;
        int dollarBoundary = -1;

        for (int i = 0; i < len; i++) {
            final char ch = interior.charAt(i);

            if (ch == '[') {
                final int close = SqlParser.subscriptEndIndex(interior, i + 1, false, quotes);

                if (!SqlParser.isGluedSubscript(interior, i) && needsNestedBracketToken(interior, i, close, dollarQuotes)) {
                    if (i == 0 && close == len - 1) {
                        return List.of(interior);
                    }

                    if (tokens == null) {
                        tokens = new ArrayList<>();
                    }

                    appendSubscriptTokens(tokens, interior, start, i, tokenizer);
                    tokens.add(interior.substring(i, close + 1));
                    start = close + 1;
                }

                i = close;
            } else {
                final int regionEnd = subscriptRegionEnd(interior, i, quotes, i == dollarBoundary, dollarQuotes);
                if (dollarQuotes && ch == '$' && regionEnd > i) {
                    dollarBoundary = regionEnd + 1;
                }
                i = regionEnd;
            }
        }

        if (tokens == null) {
            return tokenizer.tokenize(interior);
        }

        appendSubscriptTokens(tokens, interior, start, len, tokenizer);
        return tokens;
    }

    private static boolean needsNestedBracketToken(final String interior, final int open, final int close, final boolean dollarQuotes) {
        // Leave ordinary bracket-quoted names and unquoted nested groups to the configured tokenizer.
        return close < interior.length() && interior.indexOf(']', open + 1) < close
                && (interior.indexOf(SK._SINGLE_QUOTE, open + 1, close) >= 0 || interior.indexOf(SK._DOUBLE_QUOTE, open + 1, close) >= 0
                        || interior.indexOf(SK._BACKTICK, open + 1, close) >= 0 || dollarQuotes && interior.indexOf('$', open + 1, close) >= 0);
    }

    private static void appendSubscriptTokens(final List<String> tokens, final String interior, final int start, final int end,
            final SqlParser.Tokenizer tokenizer) {
        if (start < end) {
            final String segment = interior.substring(start, end);
            final List<String> words = tokenizer.tokenize(segment);
            // Keep the gap after a retained bracket token unless a custom separator already includes it.
            if (start > 0 && SqlParser.isTokenWhitespace(segment.charAt(0)) && (words.isEmpty() || !segment.startsWith(words.get(0)))) {
                tokens.add(SK.SPACE);
            }
            tokens.addAll(words);
        }
    }

    private static boolean containsUnquotedCommentOrHash(final String interior, final boolean arrayDimensions, final boolean dollarQuotes) {
        if (interior.indexOf('#') < 0 && !interior.contains("--") && !interior.contains("/*")) {
            return false;
        }

        final int len = interior.length();
        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(interior);
        int dollarBoundary = -1;

        for (int i = 0; i < len; i++) {
            final char ch = interior.charAt(i);
            final char next = i + 1 < len ? interior.charAt(i + 1) : 0;

            if (ch == '#' && next == '{') {
                // The interior's tokens keep a closed marker intact, unless its body looks like a comment (#{x--y}).
                final int close = bracedMarkerClose(interior, i + 2, quotes);
                final String body = close < 0 ? "#" : interior.substring(i + 2, close);
                if (body.isBlank() || body.indexOf('#') >= 0 || body.contains("--") || body.contains("/*")) {
                    return true;
                }
                i = close;
            } else if (ch == '#' || (ch == '-' && next == '-') || (ch == '/' && next == '*')) {
                return true;
            } else if (ch == '[' && !arrayDimensions && !SqlParser.isGluedSubscript(interior, i)) {
                final int close = SqlParser.subscriptEndIndex(interior, i + 1, false, quotes);
                if (!needsNestedBracketToken(interior, i, close, dollarQuotes)) {
                    return true;
                }
                i = close;
            } else {
                final int regionEnd = subscriptRegionEnd(interior, i, quotes, i == dollarBoundary, dollarQuotes);
                if (dollarQuotes && ch == '$' && regionEnd > i) {
                    dollarBoundary = regionEnd + 1;
                }
                i = regionEnd;
            }
        }

        return false;
    }

    /** Whether {@code token} ends with the closing delimiter of quoted text or a subscript. */
    private static boolean endsWithDelimiter(final String token) {
        final int len = token.length();

        if (len < 2) {
            return false;
        }

        final char last = token.charAt(len - 1);

        return last == SK._SINGLE_QUOTE || last == SK._DOUBLE_QUOTE || last == SK._BACKTICK || last == ']';
    }

    /** A convertible identifier starts with an underscore or a Unicode identifier start code point. */
    private static boolean isRawIdentifierStart(final String token, final int index) {
        final char ch = token.charAt(index);
        return ch < 128 ? Strings.isAsciiAlpha(ch) || ch == '_' : Character.isUnicodeIdentifierStart(token.codePointAt(index));
    }

    /**
     * Whether {@code token} contains an unclosed braced marker ({@code #{...}} or {@code ${...}}) outside quoted
     * literals, subscripts, closed preceding markers, comments, or dollar-quoted strings.
     */
    private static boolean hasOpenBracedMarker(final String token) {
        final int len = token.length();
        if (len < 3) {
            return false;
        }
        final char first = token.charAt(0);
        if (first == SK._SINGLE_QUOTE || first == SK._DOUBLE_QUOTE || first == SK._BACKTICK || first == '[' || token.startsWith("/*") || token.startsWith("--")
                || SqlParser.isRetainedLineComment(token) || first == '$' && SqlParser.startsWithDollarQuoteOpener(token)) {
            return false;
        }

        SqlParser.QuoteScanMemo quotes = null;
        for (int i = 0; i < len; i++) {
            final char ch = token.charAt(i);
            if ((ch == '#' || ch == '$') && i + 1 < len && token.charAt(i + 1) == '{') {
                final int close = bracedMarkerClose(token, i + 2, quotes);
                if (close < 0) {
                    return true;
                }
                i = close;
            } else if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK) {
                quotes = SqlParser.quoteMemoAt(token, i, quotes);
                i = SqlParser.parameterQuotedRegionEnd(token, i, true, quotes);
            } else if (ch == '[') {
                i = SqlParser.subscriptEndIndex(token, i + 1, false, quotes);
            }
        }

        return false;
    }

    /**
     * Returns the index of the {@code '}'} that closes a braced marker whose body starts at {@code bodyStart},
     * skipping quoted map keys ({@code '}, {@code "}, {@code `}) so a {@code '}'} inside a quoted key such as
     * {@code #{map['a}b']}} does not close the marker early, or {@code -1} if unclosed.
     */
    private static int bracedMarkerClose(final String text, final int bodyStart, SqlParser.QuoteScanMemo quotes) {
        final int len = text.length();
        for (int i = bodyStart; i < len; i++) {
            final char ch = text.charAt(i);
            if (ch == '}') {
                return i;
            }
            if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK) {
                quotes = SqlParser.quoteMemoAt(text, i, quotes);
                i = SqlParser.parameterQuotedRegionEnd(text, i, true, quotes);
            }
        }
        return -1;
    }

    /** Index of the closing brace of a MyBatis marker, or -1 for an opaque literal/comment token or a token with no closing brace. */
    private static int bracedPlaceholderEnd(final String token) {
        if (token.isEmpty()) {
            return -1;
        }
        final char first = token.charAt(0);
        // Never treat '}' inside quotes, brackets, comments, or merged dollar-quoted strings as closing a braced marker.
        if (first == SK._SINGLE_QUOTE || first == SK._DOUBLE_QUOTE || first == SK._BACKTICK || first == '[' || token.startsWith("/*") || token.startsWith("--")
                || SqlParser.isRetainedLineComment(token) || first == '$' && SqlParser.parameterDollarQuoteEnd(token, 0) == token.length()) {
            return -1;
        }
        final int close = token.indexOf('}');
        if (close < 0) {
            return -1;
        }
        // Only scan quotes when a quote character appears before the first '}' (e.g. #{map['a}b']}).
        if (token.indexOf('\'', 0, close) < 0 && token.indexOf('"', 0, close) < 0 && token.indexOf('`', 0, close) < 0) {
            return close;
        }
        return bracedMarkerClose(token, 0, null);
    }

    /**
     * The index of the last token in {@code tokens} (the whole list, not only the rendered prefix) that closes a braced
     * marker, or -1 if none: a marker opened at index {@code i} is closed iff {@code i <= } that index.
     */
    private static int lastBracedPlaceholderEnd(final List<String> tokens) {
        for (int i = tokens.size() - 1; i >= 0; i--) {
            if (bracedPlaceholderEnd(tokens.get(i)) >= 0) {
                return i;
            }
        }

        return -1;
    }

    /**
     * Whether the token at {@code index} is a SQL Server or MySQL variable name, that is, the token right after a
     * bare {@code "@"} or {@code "@@"}. Whitespace is kept as its own token, so the operand of a PostgreSQL
     * {@code @} operator written with spaces ({@code a @ b}) is still converted. Only the space-less form
     * ({@code a @b}) is ambiguous, and it is also left unchanged.
     */
    private static boolean isSqlVariable(final List<String> tokens, final int index) {
        if (index == 0) {
            return false;
        }

        final String previous = tokens.get(index - 1);

        return "@".equals(previous) || "@@".equals(previous);
    }

    /**
     * Returns the index of the first token whose extent depends on whether a backslash escapes a quote, or
     * {@code -1} if there is none (see {@link #containsBackslashEscapedQuote(String)}). A retained block or hash comment
     * never depends on it.
     */
    private static int firstEscapeDependentToken(final List<String> tokens) {
        for (int i = 0, size = tokens.size(); i < size; i++) {
            final String token = tokens.get(i);

            if (token.length() > 2 && !token.startsWith("/*") && !SqlParser.isRetainedLineComment(token) && token.indexOf('\\') >= 0
                    && !isBackslashEscapeOperand(token) && containsBackslashEscapedQuote(token)) {
                return i;
            }
        }

        return -1;
    }

    /** {@code '\'}, which the tokenizer ends there only as the operand of {@code ESCAPE} or at the end of the text. */
    private static boolean isBackslashEscapeOperand(final String token) {
        return token.endsWith("'\\'") && (token.length() == 3 || token.length() == 9 && SqlParser.matchesAsciiKeyword(token, 0, 6, "ESCAPE"));
    }

    /**
     * Whether a backslash in {@code token} escapes the closing quote of the quoted region it is in, walking the
     * token's regions as the tokenizer reads them (a backslash escapes the next character). Only there do the
     * readings disagree: standard SQL ends the region at that quote, the tokenizer does not. A backslash before
     * any other character, including another kind of quote ({@code '{"k":"a\"b"}'}, {@code "it\'s"}), leaves the
     * region the same under both readings, and so does any backslash in a PostgreSQL {@code E'...'} string, which
     * honors backslash escapes under both. Comments inside a subscript are skipped as the tokenizer skips them.
     * Quotes inside a bracket-quoted identifier are plain characters, but they are walked like quoted regions,
     * which can only report a dependency that is not there.
     */
    private static boolean containsBackslashEscapedQuote(final String token) {
        final int len = token.length();
        final SqlParser.QuoteScanMemo quotes = SqlParser.quoteMemoFor(token);
        boolean oracleQuotes = true;

        for (int i = 0; i < len; i++) {
            final char ch = token.charAt(i);

            if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK) {
                if (oracleQuotes && ch == SK._SINGLE_QUOTE) {
                    final int after = SqlParser.parameterAlternativeQuoteEnd(token, i, true, quotes);
                    if (after > 0) {
                        i = after - 1;
                        continue;
                    }
                    // Retry an unterminated alternative literal as ordinary quoted text just once.
                    // A typed string returns zero and leaves later complete q/nq literals enabled.
                    oracleQuotes = after == 0;
                }

                // An E'...' string: E or e directly before the quote, not as the end of a longer name.
                final boolean escapeString = ch == SK._SINGLE_QUOTE && SqlParser.isSqlEscapeStringPrefix(token, i);

                for (i++; i < len; i++) {
                    final char c = token.charAt(i);

                    if (c == '\\') {
                        if (!escapeString && i + 1 < len && token.charAt(i + 1) == ch) {
                            return true;
                        }

                        i++; // the escaped character, a backslash included, is region content under both readings
                    } else if (c == ch) {
                        if (i + 1 < len && token.charAt(i + 1) == ch) {
                            i++; // a doubled quote
                        } else {
                            break;
                        }
                    }
                }
            } else if (ch == '/' && i + 1 < len && token.charAt(i + 1) == '*') {
                final int close = nestedBlockCommentEnd(token, i + 2);

                if (close < 0) {
                    return false;
                }

                i = close + 1;
            } else if (ch == '-' && i + 1 < len && token.charAt(i + 1) == '-') {
                i = lineEnd(token, i + 2);
            }
        }

        return false;
    }

    /**
     * Returns the index in {@code expr} where {@code tokens[index]} starts, or {@code -1} if it cannot be located.
     *
     * @see #tokenSourceOffsets(String, List, int, boolean)
     */
    private static int tokenSourceStart(final String expr, final List<String> tokens, final int index, final boolean hashComments) {
        return alignTokens(expr, tokens, index, null, hashComments);
    }

    private static int[] tokenSourceOffsets(final String expr, final List<String> tokens, final int last, final boolean hashComments) {
        final int[] offsets = new int[last + 1];
        alignTokens(expr, tokens, last, offsets, hashComments);
        return offsets;
    }

    /**
     * Returns the source position of the last requested token and optionally records all positions.
     * Locating one escape-dependent token or the token before a trailing comment needs no offset array.
     */
    private static int alignTokens(final String expr, final List<String> tokens, final int last, final int[] offsets, final boolean hashComments) {
        final int len = expr.length();
        int position = 0;

        for (int i = 0; i <= last; i++) {
            final String token = tokens.get(i);

            if (token.isBlank()) {
                if (offsets != null) {
                    offsets[i] = -1;
                }
                continue; // Match collapsed whitespace through the gap before the next token.
            }

            while (true) {
                if (position >= len) {
                    return markUnlocated(offsets, i);
                }

                final char ch = expr.charAt(position);
                final char next = position + 1 < len ? expr.charAt(position + 1) : 0;

                if (ch == '-' && next == '-' && token.startsWith("--") && expr.startsWith(token, position)) {
                    break; // A tokenizer that retains a compact "--x" comment copies it, line break included, as one token.
                } else if (ch == '-' && next == '-') {
                    position = lineEnd(expr, position + 2);
                } else if (ch == '/' && next == '*' && token.startsWith("/*") && expr.startsWith(token, position)) {
                    break; // A retained nested comment is one token, even across inner closers.
                } else if (ch == '/' && next == '*') {
                    final int close = expr.indexOf("*/", position + 2);
                    position = close < 0 ? len : close + 2;
                } else if (expr.regionMatches(true, position, token, 0, token.length())
                        && (!hashComments || !"#".equals(token) || expr.startsWith("##{", position))) {
                    // Only the '#' in '##{key}' is a separate token. A preceding hash comment was discarded.
                    break; // configured letter separators can match case-insensitively, the rest is copied text
                } else if (hashComments && ch == '#') {
                    position = lineEnd(expr, position + 1);
                } else if (isWhitespaceOrSpaceChar(ch)) {
                    position++;
                } else {
                    return markUnlocated(offsets, i);
                }
            }

            if (offsets != null) {
                offsets[i] = position;
            }
            if (i == last) {
                return position;
            }
            position += token.length();
        }

        return -1; // the requested token was blank
    }

    /** Marks the unlocated suffix when the caller requested all positions. */
    private static int markUnlocated(final int[] offsets, final int from) {
        if (offsets != null) {
            Arrays.fill(offsets, from, offsets.length, -1);
        }

        return -1;
    }

    /** Returns the index of the first line terminator at or after {@code fromIndex}, or {@code text.length()} if there is none. */
    static int lineEnd(final String text, final int fromIndex) {
        int i = fromIndex;

        while (i < text.length() && text.charAt(i) != '\n' && text.charAt(i) != '\r') {
            i++;
        }

        return i;
    }

    /**
     * Returns the column qualifier from the entity's {@code @Table} alias. For example, both
     * {@code alias = "u"} and {@code alias = "AS u"} return {@code "u"}. The optional {@code AS}
     * is retained in {@link #tableNameAndAlias(Class)}. Leading and trailing ASCII controls and
     * Unicode spaces are stripped, as for an explicit builder alias. A line break anywhere in the
     * declaration is invalid, and an unquoted {@code AS} must be followed by an identifier.
     * Table or index hints that follow the identifier in the declaration ({@code alias = "u USE INDEX (ix)"}) are
     * not part of the qualifier and are omitted; {@link #tableNameAndAlias(Class)} keeps them.
     *
     * <p>If no {@code @Table} annotation exists, this method returns {@code null}. If {@code @Table} is present
     * but the alias attribute is not specified, or is blank (whitespace only), this method returns an empty string,
     * as {@link #tableNameAndAlias(Class)} and the builders treat a blank alias as no alias.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Given: @Table(name = "users", alias = "u") on User class
     * String alias = QueryUtil.tableAlias(User.class);
     * // Returns: "u"
     *
     * // Given: @Table(name = "orders") on Order class (no alias)
     * String alias2 = QueryUtil.tableAlias(Order.class);
     * // Returns: "" (empty string when alias is not specified)
     *
     * // Given: no @Table annotation on LogEntry class
     * String alias3 = QueryUtil.tableAlias(LogEntry.class);
     * // Returns: null
     * }</pre>
     *
     * @param entityClass the entity class to check (must not be {@code null})
     * @return the table alias if defined in {@code @Table} annotation, empty string if {@code @Table} is present but alias is not set
     *         (or is blank), or {@code null} if no {@code @Table} annotation exists
     * @throws IllegalArgumentException if {@code entityClass} is {@code null}, or its alias contains a
     *         line break or lacks an identifier after a single optional {@code AS}
     */
    @Internal
    public static String tableAlias(final Class<?> entityClass) {
        final String qualifier = tableQualifier(tableAliasDeclaration(entityClass));
        if (Strings.isEmpty(qualifier)) {
            return qualifier;
        }

        // A declaration may carry table or index hints after the identifier ("a USE INDEX (i)", "a WITH (NOLOCK)"), which
        // the builders accept in FROM/JOIN. Only the identifier qualifies columns (tableQualifier keeps the whole tail
        // because the builders validate it).
        final int end = aliasIdentifierEnd(qualifier, 0);
        return end > 0 && end < qualifier.length() ? qualifier.substring(0, end) : qualifier;
    }

    /** The complete alias text used after a table name in FROM or JOIN. */
    static String tableAliasDeclaration(final Class<?> entityClass) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        final Table anno = entityClass.getAnnotation(Table.class);

        return anno == null ? null : normalizeTableAlias(anno.alias());
    }

    /** Table and selection aliases lose outer padding during normalization. */
    static boolean containsAliasLineBreak(final String alias) {
        return containsAliasLineBreak(alias, true);
    }

    // An alias emitted verbatim must be checked all the way to both ends.
    static boolean containsAliasLineBreak(final String alias, final boolean stripPadding) {
        // CR and LF were never allowed, including around the alias. NEXT LINE is not
        // recognized by Character.isWhitespace or Character.isSpaceChar.
        if (alias.indexOf('\r') >= 0 || alias.indexOf('\n') >= 0 || alias.indexOf('\u0085') >= 0) {
            return true;
        }
        for (int i = stripPadding ? skipControlAndSpacePadding(alias, 0) : 0; i < alias.length(); i++) {
            final char ch = alias.charAt(i);
            if (ch == '\u000b' || ch == '\f' || ch == '\u2028' || ch == '\u2029') {
                return !stripPadding || skipControlAndSpacePadding(alias, i + 1) < alias.length();
            }
        }
        return false;
    }

    /** Normalize explicit alias declarations before rendering and deriving their column qualifiers. */
    static String normalizeTableAlias(final String alias) {
        // Check before stripping padding so an @Table alias follows the same rule as an explicit alias.
        if (alias != null && containsAliasLineBreak(alias)) {
            throw new IllegalArgumentException("Table alias must not contain a line break: " + alias);
        }

        final String declaration = stripControlAndSpacePadding(alias);
        if (declaration == null || declaration.isEmpty()) {
            return declaration;
        }

        final int start = tableQualifierStart(declaration);
        // Validate the declaration before deriving the qualifier. Neither a second AS nor a
        // column list can supply the identifier used in a qualified column reference.
        final int end = aliasIdentifierEnd(declaration, start);
        if (end < 0 || isAliasKeyword(declaration, start, false) || isAliasKeyword(declaration, skipControlAndSpacePadding(declaration, end), false)) {
            throw new IllegalArgumentException("Table alias requires an identifier after an optional AS: " + alias);
        }

        for (int i = 2; i < start; i++) {
            // Several databases read a no-break space as part of an identifier. Keep ordinary
            // spaces and tabs verbatim, but separate AS and its identifier with a SQL space here.
            if (declaration.charAt(i) != ' ' && declaration.charAt(i) != '\t') {
                return declaration.substring(0, 2) + " " + declaration.substring(start);
            }
        }
        return declaration;
    }

    /** Extracts the identifier from a normalized declaration without changing its case or delimiter. */
    static String tableQualifier(final String declaration) {
        final int start = tableQualifierStart(declaration);
        return start == 0 ? declaration : declaration.substring(start);
    }

    /** Match the two ASCII letters only. The caller checks the surrounding token boundaries. */
    static boolean startsWithAs(final String text, final int offset) {
        return offset < text.length() - 1 && (text.charAt(offset) == 'A' || text.charAt(offset) == 'a')
                && (text.charAt(offset + 1) == 'S' || text.charAt(offset + 1) == 's');
    }

    /** MySQL reads AS#comment as a keyword and comment. SQL Server permits '#' within an identifier. */
    static boolean isAliasKeyword(final String text, final int start, final boolean hashComments) {
        return start >= 0 && startsWithAs(text, start)
                && (start + 2 == text.length() || !isAliasIdentifierChar(text.charAt(start + 2)) || hashComments && text.charAt(start + 2) == '#');
    }

    /** The exclusive end of a nonempty identifier in a dialect-neutral alias, or -1 for a missing identifier. */
    static int aliasIdentifierEnd(final String text, final int start) {
        if (isUnicodeQuotedIdentifierStart(text, start)) {
            return unicodeQuotedIdentifierEnd(text, start, true, null);
        }
        final char first = text.charAt(start);
        if (first == '"' || first == '`' || first == '\'' || first == '[') {
            final int close = skipQuotedIdentifier(text, start + 1, first == '[' ? ']' : first);
            return close == text.length() || close == start + 1 ? -1 : close + 1;
        }
        return unquotedAliasEnd(text, start);
    }

    static int unquotedAliasEnd(final String text, final int start) {
        int end = start;
        while (end < text.length() && isAliasIdentifierChar(text.charAt(end))) {
            end++;
        }
        return end == start ? -1 : end;
    }

    /** Preserve combining marks and surrogate pairs when finding the boundaries of an unquoted alias. */
    static boolean isAliasIdentifierChar(final char ch) {
        return (ch >= 0x80 && !isControlOrSpaceChar(ch)) || ch == '_' || ch == '$' || ch == '@' || ch == '#' || Character.isLetterOrDigit(ch);
    }

    /**
     * Checks whether a digit-led word can be a MySQL column name. Mixed names such as
     * {@code 1st_col} or bare {@code 0x}/{@code 0b} are legal, whereas integer, exponent, decimal-point,
     * hexadecimal ({@code 0x1F}), and binary ({@code 0b101}) literals are not. As in MySQL, the
     * {@code 0x} and {@code 0b} prefixes are lower-case only, so {@code 0X1F} and {@code 0B101} are names.
     *
     * @param text column list or name (must not be {@code null})
     * @param start index of the first character in {@code text}
     * @return whether the word starting at {@code start} is a digit-led MySQL identifier rather than a numeric literal
     * @throws IllegalArgumentException if {@code text} is {@code null}
     * @throws IndexOutOfBoundsException if {@code start} is negative or not less than {@code text.length()}
     */
    @Internal
    public static boolean isDigitLedColumnName(final String text, final int start) {
        N.checkArgNotNull(text, "text");
        final int len = text.length();
        Objects.checkIndex(start, len);

        if (!SqlParser.isAsciiDigit(text.charAt(start))) {
            return false;
        }
        // MySQL's 0x and 0b prefixes are case-sensitive: 0X1F, like 0B101, is a digit-led name, not a literal.
        if (text.startsWith("0X", start) || text.startsWith("0B", start)) {
            return true;
        }
        if (text.startsWith("0x", start)) {
            int end = start + 2;
            while (end < len && isAsciiHexDigit(text.charAt(end))) {
                end++;
            }
            // Bare "0x" (no hex digits) is a valid identifier in MySQL, not a hex literal.
            return end == start + 2 || end < len && isMySqlIdentifierChar(text.charAt(end));
        }
        if (text.startsWith("0b", start)) {
            int end = start + 2;
            while (end < len && (text.charAt(end) == '0' || text.charAt(end) == '1')) {
                end++;
            }
            // Bare "0b" (no binary digits) is a valid identifier in MySQL, not a bit literal.
            return end == start + 2 || end < len && isMySqlIdentifierChar(text.charAt(end));
        }

        // Do not consume '.' or signed exponent '+/-' (those end a numeric literal rather than continuing an identifier).
        int end = start;
        while (end < len && SqlParser.isAsciiDigit(text.charAt(end))) {
            end++;
        }
        if (end < len && (text.charAt(end) == 'e' || text.charAt(end) == 'E')) {
            if (end + 2 < len && (text.charAt(end + 1) == '+' || text.charAt(end + 1) == '-') && SqlParser.isAsciiDigit(text.charAt(end + 2))) {
                return false;
            }
            if (end + 1 < len && SqlParser.isAsciiDigit(text.charAt(end + 1))) {
                end++;
                while (end < len && SqlParser.isAsciiDigit(text.charAt(end))) {
                    end++;
                }
            }
        }
        return end < len && isMySqlIdentifierChar(text.charAt(end));
    }

    /** MySQL unquoted identifiers allow [0-9a-zA-Z_$] and non-ASCII chars, never '#' (comment) or '@' (variable). */
    private static boolean isMySqlIdentifierChar(final char ch) {
        return ch != '#' && ch != '@' && isAliasIdentifierChar(ch);
    }

    private static boolean isAsciiHexDigit(final char ch) {
        return ch >= '0' && ch <= '9' || ch >= 'a' && ch <= 'f' || ch >= 'A' && ch <= 'F';
    }

    private static int tableQualifierStart(final String declaration) {
        if (declaration == null || !isAliasKeyword(declaration, 0, false)) {
            return 0;
        }

        // AS must be a separate keyword. Aliases such as asset, asOf and AS_1 are complete names.
        final int start = skipControlAndSpacePadding(declaration, 2);
        // A bare AS would leave an unfinished FROM/JOIN clause and qualify columns with the keyword.
        if (start == declaration.length()) {
            throw new IllegalArgumentException("Table alias requires an identifier after AS");
        }
        return start;
    }

    private static int skipControlAndSpacePadding(final String text, int index) {
        while (index < text.length() && isControlOrSpaceChar(text.charAt(index))) {
            index++;
        }
        return index;
    }

    /**
     * Removes leading and trailing characters that {@link #isBlankOrControlOrSpaceOnly(String)} treats as
     * blank, including ASCII controls, DEL and nonbreaking spaces. Used for table names, aliases and modifiers.
     *
     * <p><b>Usage Examples</b></p>
     * <pre>{@code
     * QueryUtil.stripControlAndSpacePadding("\u005cu00a0AS t\t");   // "AS t"
     * QueryUtil.stripControlAndSpacePadding(null);             // null
     * }</pre>
     *
     * @param str the text to strip, possibly {@code null}
     * @return the stripped text, or the original reference if it is {@code null} or has no padding
     */
    @Internal
    public static String stripControlAndSpacePadding(final String str) {
        if (str == null) {
            return null;
        }

        final int start = skipControlAndSpacePadding(str, 0);
        int end = str.length();
        while (end > start && isControlOrSpaceChar(str.charAt(end - 1))) {
            end--;
        }
        return str.substring(start, end);
    }

    /** Snapshots a caller-owned collection once and reports the offending argument for raw, mixed-type collections. */
    static String[] snapshotStrings(final Collection<String> values, final String argName) {
        if (values == null) {
            return null;
        }

        try {
            return values.toArray(N.EMPTY_STRING_ARRAY);
        } catch (final ArrayStoreException e) {
            throw new IllegalArgumentException("Elements in " + argName + " must be strings", e);
        }
    }

    /**
     * Returns whether {@code str} is {@code null}, empty, or consists solely of ASCII control characters
     * ({@code <= ' '} and {@code DEL}, {@code U+007F}), Java whitespace ({@link Character#isWhitespace(char)}), or Unicode
     * space characters ({@link Character#isSpaceChar(char)}, including {@code U+00A0}, {@code U+2007}, and {@code U+202F}).
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * QueryUtil.isBlankOrControlOrSpaceOnly(" \u005cu00a0\t");   // true
     * QueryUtil.isBlankOrControlOrSpaceOnly(" id ");        // false
     * }</pre>
     *
     * @param str the text to inspect; may be {@code null}
     * @return {@code true} if {@code str} is {@code null}, empty, or contains only such characters
     */
    @Internal
    public static boolean isBlankOrControlOrSpaceOnly(final String str) {
        return str == null || skipControlAndSpacePadding(str, 0) == str.length();
    }

    /**
     * Includes the nonbreaking spaces U+00A0, U+2007 and U+202F that {@link Character#isWhitespace(char)}
     * excludes. Other control characters must reach binding name validation without being stripped.
     */
    static boolean isWhitespaceOrSpaceChar(final char ch) {
        return Character.isWhitespace(ch) || Character.isSpaceChar(ch);
    }

    /**
     * Whether {@code ch} is an ASCII control character ({@code <= ' '} or {@code DEL}), Java whitespace, or a Unicode space
     * character: the character class that {@link #isBlankOrControlOrSpaceOnly(String)} treats as blank.
     */
    static boolean isControlOrSpaceChar(final char ch) {
        return ch <= ' ' || ch == '\u007F' || isWhitespaceOrSpaceChar(ch);
    }

    /**
     * Tokenizes a condition for rendering with the default separators, keeping closed nested block comments
     * intact as single tokens so an internal quote or line comment cannot hide the following predicate. Comments that
     * are code to a database (MySQL/MariaDB executable comments {@code /*!...*}{@code /}, {@code /*M!...*}{@code /} and
     * optimizer hints {@code /*+...*}{@code /}), as well as ordinary block comments when {@code sql} begins
     * case-insensitively with {@code "-- Keep comments"}, are also kept as single tokens; other comments are dropped.
     *
     * <p><b>Usage Examples</b></p>
     * <pre>{@code
     * QueryUtil.tokenizeExpression("price+tax");   // ["price", "+", "tax"]
     * }</pre>
     *
     * @param sql the expression to render
     * @return tokens in source order
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     */
    @Internal
    public static List<String> tokenizeExpression(final String sql) {
        N.checkArgNotNull(sql, cs.sql);
        return SqlParser.tokenizeExpression(sql, SqlParser.tokenizer(), false);
    }

    /**
     * Tokenizes a structured projection while retaining ordinary comments, including H2 {@code //} comments.
     * A trailing line comment gets a terminator so generated syntax remains outside the comment.
     *
     * @param sql the projection expression
     * @return tokens in source order
     * @throws IllegalArgumentException if {@code sql} is {@code null}
     */
    @Internal
    public static List<String> tokenizeCommentedExpression(final String sql) {
        N.checkArgNotNull(sql, cs.sql);
        return SqlParser.tokenizeCommentedExpression(sql, SqlParser.tokenizer());
    }

    /**
     * Returns whether {@code sql} contains at least one non-whitespace, non-Unicode-space SQL token outside line,
     * hash, and block comments (including nested comments and the {@code "-- Keep comments"} marker), using the default tokenizer.
     * Unlike most public helpers, a {@code null} {@code sql} is accepted and reported as having no token, because
     * callers such as {@code distinctOn(null)} treat absent text exactly like blank text.
     *
     * <p><b>Usage Examples</b></p>
     * <pre>{@code
     * String close = "*" + "/";
     * String comment = "/* outer /* inner " + close + " ignored " + close;
     * QueryUtil.hasSqlTokenOutsideComments(comment);           // false
     * QueryUtil.hasSqlTokenOutsideComments(comment + " id");   // true
     * }</pre>
     *
     * @param sql the SQL text to inspect; may be {@code null}
     * @return {@code true} if {@code sql} has a token outside comments; {@code false} if it is {@code null}, blank,
     *         control/space-only, comment-only, or contains only an unterminated block comment
     */
    @Internal
    public static boolean hasSqlTokenOutsideComments(final String sql) {
        return hasSqlTokenOutsideComments(SqlParser.tokenizer(), sql);
    }

    /**
     * Returns whether {@code sql} contains at least one non-whitespace, non-Unicode-space SQL token outside line,
     * hash, and block comments (including nested comments and the {@code "-- Keep comments"} marker), using {@code tokenizer}.
     * A {@code null} {@code sql} is accepted and reported as having no token (see {@link #hasSqlTokenOutsideComments(String)}).
     *
     * <p><b>Usage Examples</b></p>
     * <pre>{@code
     * SqlParser.Tokenizer tokenizer = SqlParser.tokenizer();
     * QueryUtil.hasSqlTokenOutsideComments(tokenizer, "'--'");     // true
     * QueryUtil.hasSqlTokenOutsideComments(tokenizer, "-- old");   // false
     * }</pre>
     *
     * @param tokenizer the tokenizer whose comment rules apply (must not be {@code null})
     * @param sql the SQL text to inspect; may be {@code null}
     * @return {@code true} if {@code sql} has a token outside comments; {@code false} if it is {@code null}, blank,
     *         control/space-only, comment-only, or contains only an unterminated block comment
     * @throws IllegalArgumentException if {@code tokenizer} is {@code null}
     */
    @Internal
    public static boolean hasSqlTokenOutsideComments(final SqlParser.Tokenizer tokenizer, final String sql) {
        N.checkArgNotNull(tokenizer, cs.tokenizer);

        if (sql == null) {
            return false;
        }

        // Only a comment can discard the first non-padding character, even with custom separators.
        // Avoid creating a cursor and searching the rest of a long predicate for nested comments.
        final int first = skipControlAndSpacePadding(sql, 0);
        if (first == sql.length()) {
            return false;
        }
        final char ch = sql.charAt(first);
        if (ch != '-' && ch != '/' && ch != '#') {
            return true;
        }

        // The ordinary token cursor stops at the first closing delimiter. A word between
        // two closers cannot supply an otherwise missing predicate on a nesting dialect.
        if (SqlParser.containsNestedBlockCommentOpener(sql)) {
            return containsSqlToken(SqlParser.tokenizeForContent(sql, tokenizer));
        }

        final SqlParser.TokenCursor cursor = tokenizer.cursor(sql);

        while (cursor.next()) {
            for (int i = cursor.startIndex(), end = cursor.endIndex(); i < end; i++) {
                if (!isControlOrSpaceChar(sql.charAt(i))) {
                    return true;
                }
            }
        }

        return false;
    }

    static boolean containsSqlToken(final List<String> tokens) {
        for (final String token : tokens) {
            if (!token.startsWith("/*") && !isBlankOrControlOrSpaceOnly(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks that stripping comments did not leave an empty item or a direction without a sort key.
     * Quoted commas, including those in dollar-quoted strings, and commas inside functions belong to the item.
     *
     * <p><b>Usage Examples</b></p>
     * <pre>{@code
     * QueryUtil.checkRenderedSortItems("COALESCE(a, b), id");   // two valid sort items
     * QueryUtil.checkRenderedSortItems("a, ,b");                // throws IllegalArgumentException
     * }</pre>
     *
     * @param rendered the rendered sort or grouping expression
     * @throws IllegalArgumentException if {@code rendered} is {@code null} or any top-level item has no key
     */
    @Internal
    public static void checkRenderedSortItems(final String rendered) {
        checkRenderedSortItems(null, rendered);
    }

    /**
     * Validates sort items affected by hash comment removal. A direction-like column in a
     * different item must keep its meaning when a literal or an operator contains a hash.
     *
     * @param source original sort list, or {@code null} to check every item
     * @param rendered sort list after comment removal
     * @throws IllegalArgumentException if {@code rendered} is {@code null} or if a checked item has no key
     */
    @Internal
    public static void checkRenderedSortItems(final String source, final String rendered) {
        checkRenderedSortItems(source, rendered, false);
    }

    static void checkRenderedSortItems(final String source, final String rendered, final boolean mysqlHashComments) {
        N.checkArgNotNull(rendered, "rendered");
        // Do not compare countHashes(source) <= countHashes(rendered): column mapping can introduce a '#'
        // into rendered (e.g. a mapped "#col" or comment) while another sort item lost its key to hash stripping.
        if (source != null && source.indexOf('#') < 0) {
            return;
        }

        if (mysqlHashComments) {
            checkRenderedMySqlSortItems(source, rendered);
            return;
        }

        final BitSet affected = source == null ? null : sortItemsWithHashes(source);

        int depth = 0;
        int item = 0;
        boolean hasContent = false;
        boolean direction = false;
        final List<String> tokens = SqlParser.tokenizeForParameters(rendered);
        for (int i = 0; i < tokens.size(); i++) {
            final String token = tokens.get(i);
            if (isSortTrivia(token)) {
                continue;
            }
            if (depth == 0 && ",".equals(token)) {
                if (!hasContent) {
                    break;
                }
                item++;
                direction = false;
                hasContent = false;
            } else {
                // Keep MyBatis #{...} binding markers atomic so internal commas (e.g. #{x, jdbcType=VARCHAR})
                // never split a single sort item and shift indices relative to sortItemsWithHashes.
                final int markerEnd = skipMyBatisMarkerTokens(tokens, i);
                if (markerEnd > i) {
                    hasContent = true;
                    i = markerEnd;
                    continue;
                }
                // A lone FIRST or LAST may itself be a key. Only NULLS FIRST/LAST forms a modifier.
                if (!hasContent && depth == 0 && (affected == null || affected.get(item))) {
                    if (!direction && (equalsAsciiIgnoreCase(token, "ASC") || equalsAsciiIgnoreCase(token, "DESC"))) {
                        direction = true;
                        continue;
                    }
                    if (equalsAsciiIgnoreCase(token, "NULLS")) {
                        int next = i + 1;
                        while (next < tokens.size() && isSortTrivia(tokens.get(next))) {
                            next++;
                        }
                        if (next < tokens.size() && (equalsAsciiIgnoreCase(tokens.get(next), "FIRST") || equalsAsciiIgnoreCase(tokens.get(next), "LAST"))) {
                            i = next;
                            continue;
                        }
                    }
                }
                hasContent = true;
                if ("(".equals(token)) {
                    depth++;
                } else if (depth > 0 && ")".equals(token)) {
                    depth--;
                }
            }
        }
        if (!hasContent) {
            throw sortItemWithOnlyComments(source, rendered);
        }
    }

    /** Name the caller's text: the rendered text lost what the comments swallowed and is often empty. */
    private static IllegalArgumentException sortItemWithOnlyComments(final String source, final String rendered) {
        return new IllegalArgumentException("Each GROUP BY or ORDER BY item must contain more than comments: " + (source != null ? source : rendered));
    }

    /**
     * Reports whether a comma-separated sort or grouping key leaves any top-level item empty (only whitespace,
     * control characters, or SQL block/dash-line comments). Commas inside parentheses, quotes, brackets, dollar
     * quotes, braced markers, or comments do not split items. At construction time the dialect is unknown,
     * so a valid MySQL reading of {@code --} or {@code #} is also accepted. The builder checks the rendered
     * list with its configured dialect.
     *
     * @param expr the sort or grouping key expression to inspect; may be {@code null}
     * @return {@code true} if any top-level comma-separated item contains no non-comment content; {@code false} if
     *         {@code expr} is {@code null}, contains no comma, or every top-level item has non-comment content
     */
    @Internal
    public static boolean hasEmptySortListItem(final String expr) {
        if (expr == null || expr.indexOf(',') < 0) {
            return false;
        }

        SortListScan scan = scanSortList(expr, true, false);
        if (scan == SortListScan.EMPTY_ITEM_OPEN_QUOTE) {
            scan = SortListScan.EMPTY_ITEM;
        } else if (scan != SortListScan.EMPTY_ITEM && (SqlParser.hasBackslashEscapedQuote(expr) || expr.contains("\\`"))) {
            // A standard-SQL literal ending in a backslash ("'C:\\', , E'a\\'b'") can pair with a later quote
            // under backslash-escaping and hide an empty sort item. Check the standard reading too, but when
            // backslash-escaping already balanced all quotes (e.g. MySQL "'a\\', , b'"), only accept the standard
            // reading if its quotes also close cleanly (EMPTY_ITEM, not EMPTY_ITEM_OPEN_QUOTE).
            final SortListScan standard = scanSortList(expr, false, false);
            if (standard == SortListScan.EMPTY_ITEM || scan == SortListScan.OPEN_QUOTE) {
                scan = standard == SortListScan.EMPTY_ITEM_OPEN_QUOTE ? SortListScan.EMPTY_ITEM : standard;
            }
        }

        // A dollar-prefixed identifier has no closing tag in MySQL. Likewise, a comma may
        // belong to a hash comment, or "--1" may be two minus operators rather than a comment.
        if (scan == SortListScan.OPEN_DOLLAR || scan == SortListScan.EMPTY_ITEM && (expr.indexOf('#') >= 0 || expr.contains("--"))) {
            final SortListScan mysql = scanSortList(expr, true, true);
            final boolean mysqlEmpty = mysql == SortListScan.EMPTY_ITEM || mysql == SortListScan.EMPTY_ITEM_OPEN_QUOTE;
            return scan == SortListScan.OPEN_DOLLAR ? mysqlEmpty : mysql != SortListScan.COMPLETE;
        }
        return scan == SortListScan.EMPTY_ITEM;
    }

    private enum SortListScan {
        COMPLETE, EMPTY_ITEM, EMPTY_ITEM_OPEN_QUOTE, OPEN_QUOTE, OPEN_DOLLAR
    }

    private static SortListScan scanSortList(final String expr, final boolean backslashEscapes, final boolean mysql) {
        final int len = expr.length();
        SqlParser.QuoteScanMemo quotes = null;
        boolean itemHasContent = false;
        boolean hasEmptyItem = false;
        int depth = 0;
        // Track the index immediately after a closed dollar quote so adjacent $$...$$$$...$$ still opens.
        int dollarBoundary = -1;

        for (int i = 0; i < len; i++) {
            final char ch = expr.charAt(i);

            if (isControlOrSpaceChar(ch)) {
                continue;
            }

            if (ch == '/' && i + 1 < len && expr.charAt(i + 1) == '*') {
                final int close = nestedBlockCommentEnd(expr, i + 2);
                i = close < 0 ? len : close + 1;
                continue;
            }

            if (ch == '-' && i + 1 < len && expr.charAt(i + 1) == '-' && (!mysql || !isMySqlNonCommentDashes(expr, i))
                    || mysql && ch == '#' && !AbstractQueryBuilder.isMyBatisBindingMarker(expr, i)) {
                while (i + 1 < len && expr.charAt(i + 1) != '\n' && (mysql || expr.charAt(i + 1) != '\r')) {
                    i++;
                }
                continue;
            }

            if (ch == ',' && depth == 0) {
                if (!itemHasContent) {
                    hasEmptyItem = true;
                }
                itemHasContent = false;
                continue;
            }

            itemHasContent = true;

            if (ch == SK._SINGLE_QUOTE || ch == SK._DOUBLE_QUOTE || ch == SK._BACKTICK) {
                quotes = SqlParser.quoteMemoAt(expr, i, quotes);
                final boolean escapes = backslashEscapes || ch == SK._SINGLE_QUOTE && SqlParser.isSqlEscapeStringPrefix(expr, i);
                i = SqlParser.parameterQuotedRegionEnd(expr, i, escapes, quotes);
                if (i >= len) {
                    return hasEmptyItem ? SortListScan.EMPTY_ITEM_OPEN_QUOTE : SortListScan.OPEN_QUOTE;
                }
            } else if (ch == '[') {
                // In a bracketed identifier only ]] escapes the closer. An apostrophe or
                // "--" is part of the name. An array subscript has normal SQL expressions inside.
                i = mayStartArrayAccess(expr, i) ? SqlParser.subscriptEndIndex(expr, i + 1, false, quotes) : skipQuotedIdentifier(expr, i + 1, ']');
            } else if ((ch == '#' || ch == '$') && i + 1 < len && expr.charAt(i + 1) == '{') {
                final int close = bracedMarkerClose(expr, i + 2, quotes);
                if (close < 0) {
                    break;
                }
                i = close;
            } else if (ch == '$' && !mysql) {
                final int end = i == dollarBoundary ? SqlParser.dollarQuoteEndAtBoundary(expr, i) : SqlParser.dollarQuoteEnd(expr, i, false);
                if (end < 0) {
                    return hasEmptyItem ? SortListScan.EMPTY_ITEM : SortListScan.OPEN_DOLLAR;
                }
                if (end > 0) {
                    dollarBoundary = end;
                    i = end - 1;
                }
            } else if (ch == '(') {
                depth++;
            } else if (ch == ')' && depth > 0) {
                depth--;
            }
        }

        return hasEmptyItem || !itemHasContent ? SortListScan.EMPTY_ITEM : SortListScan.COMPLETE;
    }

    private static boolean isSortTrivia(final String token) {
        return isBlankOrControlOrSpaceOnly(token) || token.startsWith("/*") || token.startsWith("--");
    }

    /**
     * Checks rendered MySQL/MariaDB sort items using the same MySQL lexical rules as
     * {@link #sortItemsWithMySqlHashes(String)}, so dollar-prefixed identifiers ({@code $$first}, {@code $tag$first}),
     * adjacent markers ({@code ${prefix}#{x, jdbcType=INTEGER}}), brackets, and {@code q'...'} text cannot skew item
     * boundaries between {@code source} and {@code rendered}.
     */
    private static void checkRenderedMySqlSortItems(final String source, final String rendered) {
        final BitSet affected = source == null ? null : sortItemsWithMySqlHashes(source);
        if (affected != null && affected.isEmpty()) {
            return;
        }
        int depth = 0;
        int item = 0;
        boolean hasContent = false;
        boolean direction = false;

        for (int i = 0, len = rendered.length(); i < len; i++) {
            final char ch = rendered.charAt(i);

            if (isControlOrSpaceChar(ch)) {
                continue;
            }
            if (ch == '/' && i + 1 < len && rendered.charAt(i + 1) == '*') {
                final int close = rendered.indexOf("*/", i + 2);
                i = close < 0 ? len : close + 1;
                continue;
            }
            if (ch == '-' && i + 1 < len && rendered.charAt(i + 1) == '-' && !isMySqlNonCommentDashes(rendered, i)) {
                final int lf = rendered.indexOf('\n', i + 2);
                i = lf < 0 ? len : lf;
                continue;
            }
            if (ch == '#') {
                if (AbstractQueryBuilder.isMyBatisBindingMarker(rendered, i)) {
                    hasContent = true;
                    i = rendered.indexOf('}', i + 2);
                } else {
                    final int lf = rendered.indexOf('\n', i + 1);
                    i = lf < 0 ? len : lf;
                }
                continue;
            }
            if (depth == 0 && ch == ',') {
                if (!hasContent) {
                    break;
                }
                item++;
                direction = false;
                hasContent = false;
                continue;
            }
            if (ch == '\'' || ch == '"' || ch == '`') {
                hasContent = true;
                i = SqlParser.quotedTokenEndIndex(rendered, i + 1, ch, ch != '`');
                continue;
            }
            if (ch == '(') {
                hasContent = true;
                depth++;
                continue;
            }
            if (ch == ')') {
                hasContent = true;
                if (depth > 0) {
                    depth--;
                }
                continue;
            }

            if (isMySqlSortWordChar(ch)) {
                int wordEnd = i + 1;
                while (wordEnd < len && isMySqlSortWordChar(rendered.charAt(wordEnd))) {
                    wordEnd++;
                }

                // A lone FIRST or LAST may itself be a key. Only NULLS FIRST/LAST forms a modifier.
                if (!hasContent && depth == 0 && (affected == null || affected.get(item))) {
                    if (!direction
                            && (SqlParser.matchesAsciiKeyword(rendered, i, wordEnd, "ASC") || SqlParser.matchesAsciiKeyword(rendered, i, wordEnd, "DESC"))) {
                        direction = true;
                        i = wordEnd - 1;
                        continue;
                    }
                    if (SqlParser.matchesAsciiKeyword(rendered, i, wordEnd, "NULLS")) {
                        final int next = skipMySqlSortTrivia(rendered, wordEnd);
                        if (next < len && isMySqlSortWordChar(rendered.charAt(next))) {
                            int nextEnd = next + 1;
                            while (nextEnd < len && isMySqlSortWordChar(rendered.charAt(nextEnd))) {
                                nextEnd++;
                            }
                            if (SqlParser.matchesAsciiKeyword(rendered, next, nextEnd, "FIRST")
                                    || SqlParser.matchesAsciiKeyword(rendered, next, nextEnd, "LAST")) {
                                i = nextEnd - 1;
                                continue;
                            }
                        }
                    }
                }
                hasContent = true;
                i = wordEnd - 1;
            } else {
                hasContent = true;
            }
        }

        if (!hasContent) {
            throw sortItemWithOnlyComments(source, rendered);
        }
    }

    private static int skipMySqlSortTrivia(final String sql, final int from) {
        final int len = sql.length();
        int i = from;
        while (i < len) {
            final char ch = sql.charAt(i);
            if (isControlOrSpaceChar(ch)) {
                i++;
            } else if (ch == '/' && i + 1 < len && sql.charAt(i + 1) == '*') {
                final int close = sql.indexOf("*/", i + 2);
                i = close < 0 ? len : close + 2;
            } else if (ch == '-' && i + 1 < len && sql.charAt(i + 1) == '-' && !isMySqlNonCommentDashes(sql, i)) {
                final int lf = sql.indexOf('\n', i + 2);
                i = lf < 0 ? len : lf + 1;
            } else if (ch == '#' && !AbstractQueryBuilder.isMyBatisBindingMarker(sql, i)) {
                final int lf = sql.indexOf('\n', i + 1);
                i = lf < 0 ? len : lf + 1;
            } else {
                break;
            }
        }
        return i;
    }

    private static boolean isMySqlSortWordChar(final char ch) {
        return ch == '_' || ch == '$' || Character.isLetterOrDigit(ch);
    }

    // Strict ASCII case-insensitive comparison prevents Unicode equivalents (e.g. U+017F 'ſ', U+0130 'İ', U+0131 'ı')
    // from folding into SQL keywords like ASC, DESC, NULLS, FIRST, LAST, AS, CAST, or UESCAPE.
    static boolean equalsAsciiIgnoreCase(final String token, final String upperAsciiKeyword) {
        return token != null && SqlParser.matchesAsciiKeyword(token, 0, token.length(), upperAsciiKeyword);
    }

    /**
     * Tracks top-level sort items that hold a MySQL {@code #}/{@code ##} line comment, skipping commas
     * inside those comments so item indices stay aligned with {@code dialectComments(...).checked()}.
     */
    private static BitSet sortItemsWithMySqlHashes(final String source) {
        final BitSet items = new BitSet();
        int depth = 0;
        int item = 0;
        boolean hasHash = false;

        for (int i = 0, len = source.length(); i < len; i++) {
            final char ch = source.charAt(i);

            if (ch == '\'' || ch == '"' || ch == '`') {
                i = SqlParser.quotedTokenEndIndex(source, i + 1, ch, ch != '`');
            } else if (ch == '/' && i + 1 < len && source.charAt(i + 1) == '*') {
                final int close = source.indexOf("*/", i + 2);
                i = close < 0 ? len : close + 1;
            } else if (ch == '-' && i + 1 < len && source.charAt(i + 1) == '-' && !isMySqlNonCommentDashes(source, i)) {
                final int lf = source.indexOf('\n', i + 2);
                i = lf < 0 ? len : lf;
            } else if (ch == '#') {
                if (AbstractQueryBuilder.isMyBatisBindingMarker(source, i)) {
                    i = source.indexOf('}', i + 2);
                } else {
                    hasHash = true;
                    final int lf = source.indexOf('\n', i + 1);
                    i = lf < 0 ? len : lf;
                }
            } else if (ch == '(') {
                depth++;
            } else if (ch == ')' && depth > 0) {
                depth--;
            } else if (depth == 0 && ch == ',') {
                items.set(item++, hasHash);
                hasHash = false;
            }
        }

        items.set(item, hasHash);
        return items;
    }

    private static BitSet sortItemsWithHashes(final String source) {
        final BitSet items = new BitSet();
        final List<String> tokens = SqlParser.tokenizeForParameters(source);
        final int[] offsets = tokenSourceOffsets(source, tokens, tokens.size() - 1, true);
        int start = 0;
        int depth = 0;
        int item = 0;
        for (int i = 0; i < tokens.size(); i++) {
            final int markerEnd = skipMyBatisMarkerTokens(tokens, i);
            if (markerEnd > i) {
                i = markerEnd;
                continue;
            }
            final String token = tokens.get(i);
            if (depth == 0 && ",".equals(token)) {
                final int comma = offsets[i];
                if (comma < start) {
                    // Unaligned custom tokens cannot reliably identify the affected item.
                    return null;
                }
                items.set(item++, source.indexOf('#', start, comma) >= 0);
                start = comma + 1;
            }
            depth += "(".equals(token) ? 1 : depth > 0 && ")".equals(token) ? -1 : 0;
        }
        items.set(item, source.indexOf('#', start) >= 0);
        return items;
    }

    /**
     * When {@code tokens[start]} opens a valid MyBatis <code>#{...}</code> binding marker that spans multiple tokens
     * (such as <code>#{x, jdbcType=VARCHAR}</code>), returns the index of the token containing its closing
     * {@code '}'} (chaining through any adjacent marker opened in that same token); otherwise returns {@code start}.
     */
    private static int skipMyBatisMarkerTokens(final List<String> tokens, final int start) {
        int index = start;
        String token = tokens.get(index);
        if (token.isEmpty()) {
            return start;
        }
        final char first = token.charAt(0);
        if (first == '\'' || first == '"' || first == '`' || first == '[' || token.startsWith("/*") || token.startsWith("--")
                || first == '$' && SqlParser.startsWithDollarQuoteOpener(token)) {
            return start;
        }

        int searchFrom = 0;
        while (true) {
            final int open = token.indexOf("#{", searchFrom);
            if (open < 0 || token.indexOf('\'', searchFrom, open) >= 0 || token.indexOf('"', searchFrom, open) >= 0 || token.indexOf('`', searchFrom, open) >= 0
                    || token.indexOf('[', searchFrom, open) >= 0) {
                return index;
            }
            final int sameTokenClose = token.indexOf('}', open + 2);
            if (sameTokenClose >= 0) {
                searchFrom = sameTokenClose + 1;
                continue;
            }

            boolean hasNonWhitespace = false;
            for (int k = open + 2, len = token.length(); k < len; k++) {
                final char c = token.charAt(k);
                if (c == '\n' || c == '\r') {
                    return index;
                }
                if (!Character.isWhitespace(c)) {
                    hasNonWhitespace = true;
                }
            }

            int closeToken = -1;
            int closePos = -1;
            for (int j = index + 1, size = tokens.size(); j < size; j++) {
                final String next = tokens.get(j);
                for (int k = 0, len = next.length(); k < len; k++) {
                    final char c = next.charAt(k);
                    if (c == '}') {
                        if (hasNonWhitespace) {
                            closeToken = j;
                            closePos = k;
                        }
                        j = size;
                        break;
                    }
                    if (c == '\n' || c == '\r' || c == '#' && k + 1 < len && next.charAt(k + 1) == '{') {
                        return index;
                    }
                    if (!hasNonWhitespace && !Character.isWhitespace(c)) {
                        hasNonWhitespace = true;
                    }
                }
            }

            if (closeToken < 0) {
                return index;
            }
            index = closeToken;
            token = tokens.get(index);
            searchFrom = closePos + 1;
        }
    }

    /**
     * Returns whether {@code text}, after leading whitespace, Unicode spaces and control characters, starts with a
     * SQL Server {@code #name}/{@code ##name} temporary-table reference: a {@code '#'} (or {@code "##"}) directly
     * followed by a name character. Without a dialect such a name is ambiguous with a MySQL {@code #} line comment,
     * so the condition constructors keep it as a property name rather than rejecting it as comment-only.
     *
     * @param text the text to inspect; may be {@code null}
     * @return {@code true} if {@code text} starts with a temporary-table name
     */
    @Internal
    public static boolean startsWithTemporaryTableName(final String text) {
        if (text == null) {
            return false;
        }

        final int len = text.length();
        final int start = skipControlAndSpacePadding(text, 0);

        if (start >= len || text.charAt(start) != '#') {
            return false;
        }

        final int nameStart = start + 1 < len && text.charAt(start + 1) == '#' ? start + 2 : start + 1;

        // Reject 3+ leading '#' (e.g. "###") since isAliasIdentifierChar('#') is true; matches AbstractQueryBuilder.
        if (nameStart >= len || text.charAt(nameStart) == '#') {
            return false;
        }

        return isAliasIdentifierChar(text.charAt(nameStart));
    }

    /**
     * Returns the table name and optional alias for the entity class using the default naming policy.
     * If an annotated table name is present (via {@code @Table} or a JPA
     * {@code javax.persistence}/{@code jakarta.persistence} {@code @Table} annotation), it is used as-is;
     * otherwise the table name is derived from the class name using {@code NamingPolicy.SNAKE_CASE}.
     *
     * <p>The returned string is formatted as "tableName" or "tableName alias" depending on whether
     * an alias is defined.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Given: @Table(name = "users", alias = "u") on User class
     * String tableAndAlias = QueryUtil.tableNameAndAlias(User.class);
     * // Returns: "users u"
     *
     * // Given: @Table(name = "orders") on Order class (no alias)
     * String tableOnly = QueryUtil.tableNameAndAlias(Order.class);
     * // Returns: "orders"
     *
     * // Given: no @Table annotation on MyEntity class
     * String derived = QueryUtil.tableNameAndAlias(MyEntity.class);
     * // Returns: "my_entity" (derived from class name using SNAKE_CASE)
     * }</pre>
     *
     * @param entityClass the entity class to analyze (must not be {@code null})
     * @return the table name, optionally followed by space and alias
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class,
     *         or its alias contains a line break or lacks an identifier after a single optional {@code AS}
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     * @see #tableNameAndAlias(Class, NamingPolicy)
     */
    @Internal
    public static String tableNameAndAlias(final Class<?> entityClass) {
        return tableNameAndAlias(entityClass, NamingPolicy.SNAKE_CASE);
    }

    /**
     * Returns the table name and optional alias for the entity class using the specified naming policy.
     * The table name is resolved the same way the query builders resolve it: from the {@code @Table}
     * annotation ({@link Table#name() name} or its deprecated {@code value()} alias) or a JPA
     * {@code javax.persistence}/{@code jakarta.persistence} {@code @Table} annotation; only when no
     * annotated name exists is the table name derived from the class name using the provided naming
     * policy. A nonempty alias declaration follows the table name, retaining an optional {@code AS}
     * keyword, so {@code alias = "AS u"} produces {@code users AS u} for the table {@code users}.
     *
     * <p>Annotated names are used directly without any transformation; the naming policy is only applied
     * to a class-name-derived table name, and exactly as the query builders apply it: the class name is
     * converted for {@code SNAKE_CASE}, {@code SCREAMING_SNAKE_CASE} and {@code CAMEL_CASE}, and kept
     * unchanged for every other policy.</p>
     *
     * <p><b>Usage Examples:</b></p>
     * <pre>{@code
     * // Given: @Table(name = "users", alias = "u") - annotation takes priority
     * String tableAndAlias = QueryUtil.tableNameAndAlias(User.class, NamingPolicy.SCREAMING_SNAKE_CASE);
     * // Returns: "users u" (annotation values used as-is, naming policy ignored)
     *
     * // Given: no @Table annotation on MyEntity class
     * String snakeCase = QueryUtil.tableNameAndAlias(MyEntity.class, NamingPolicy.SNAKE_CASE);
     * // Returns: "my_entity"
     *
     * String upperCase = QueryUtil.tableNameAndAlias(MyEntity.class, NamingPolicy.SCREAMING_SNAKE_CASE);
     * // Returns: "MY_ENTITY"
     * }</pre>
     *
     * @param entityClass the entity class to analyze (must not be {@code null})
     * @param namingPolicy the naming policy used when no annotated table name exists. If {@code null},
     *        defaults to {@code NamingPolicy.SNAKE_CASE}.
     * @return the table name, optionally followed by space and alias
     * @throws IllegalArgumentException if {@code entityClass} is {@code null} or is not a valid entity bean class,
     *         or its alias contains a line break or lacks an identifier after a single optional {@code AS}
     * @throws UnsupportedOperationException if inspected bean metadata uses the {@code long} date format
     *         for a {@code LocalDate} or {@code LocalTime} property
     */
    @Internal
    public static String tableNameAndAlias(final Class<?> entityClass, final NamingPolicy namingPolicy) {
        N.checkArgNotNull(entityClass, cs.entityClass);

        // Delegate to the query builders' own resolver so this helper cannot diverge from the FROM clause
        // rendered for the same class. Applying NamingPolicy.convert() here directly used to diverge for
        // KEBAB_CASE and (acronym-bearing names under) UPPER_CAMEL_CASE, because the builders convert the
        // class name only for SNAKE_CASE / SCREAMING_SNAKE_CASE / CAMEL_CASE and otherwise keep it as-is.
        final String tableName = AbstractQueryBuilder.getTableName(entityClass, namingPolicy);
        final String alias = tableAliasDeclaration(entityClass);

        return Strings.isEmpty(alias) ? tableName : Strings.concat(tableName, SK.SPACE, alias);
    }
}
